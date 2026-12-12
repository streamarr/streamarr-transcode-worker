package com.streamarr.transcode.worker;

import com.streamarr.transcode.engine.FfmpegTranscodeEngine;
import com.streamarr.transcode.engine.MonotonicClock;
import com.streamarr.transcode.engine.ProcessBuilderLauncher;
import com.streamarr.transcode.engine.TranscodeCapabilityService;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import com.streamarr.transcode.engine.subtitle.SubtitleExtractor;
import com.streamarr.transcode.probe.FfprobeExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Path;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.NestedExceptionUtils;

@Slf4j
@SpringBootApplication(proxyBeanMethods = false)
public class TranscodeWorkerApplication {

  public static void main(String[] args) throws InterruptedException {
    // Settings parse path-bearing variables, which fail under a non-UTF-8 locale.
    new NativeFilenameEncodingCheck(System.getProperty("sun.jnu.encoding", ""), System.getenv())
        .warnUnlessUtf8();
    try (var application = SpringApplication.run(TranscodeWorkerApplication.class, args)) {
      application.getBean(TranscodeWorker.class).awaitDisconnection();
    } catch (RuntimeException failure) {
      if (NestedExceptionUtils.getMostSpecificCause(failure)
          instanceof InterruptedException interruption) {
        Thread.currentThread().interrupt();
        throw interruption;
      }

      throw failure;
    }
  }

  @Bean
  TranscodeWorkerSettings workerSettings() {
    var settings = TranscodeWorkerSettings.fromEnvironment(System.getenv());
    var worker = settings.workerConfiguration();
    log.info(
        "The worker runs {} job attempts, {} playback probes, {} and one keyframe packet scan"
            + " at once, and no keyframe packet scan while a job attempt runs",
        worker.availableSlots(),
        ProbeCapacities.PLAYBACK_PROBE_CAPACITY,
        switch (worker.backgroundProbeCapacity()) {
          case BackgroundProbeCapacity.Adaptive(var maximum) ->
              "an adaptive number of background probes, starting at "
                  + Math.min(ProbeCapacities.STARTING_BACKGROUND_PROBE_CAPACITY, maximum)
                  + " and kept from 1 to "
                  + maximum;
          case BackgroundProbeCapacity.Fixed(var capacity) ->
              capacity + " background probes, as TRANSCODE_WORKER_PROBE_CAPACITY fixes";
        });
    return settings;
  }

  @Bean(destroyMethod = "close")
  TranscodeWorker transcodeWorker(TranscodeWorkerSettings settings, MeterRegistry meterRegistry)
      throws IOException, InterruptedException {
    var capabilities = new TranscodeCapabilityService(settings.ffmpegPath(), ProcessBuilder::start);
    capabilities.detectCapabilities();
    if (!capabilities.isFfmpegAvailable()) {
      throw new IllegalStateException(
          "FFmpeg is not available to the transcode worker: "
              + capabilities.getUnavailableReason());
    }

    requireFfprobe(settings.ffprobePath());
    var engine =
        FfmpegTranscodeEngine.builder()
            .commandBuilder(
                new FfmpegCommandBuilder(settings.ffmpegPath(), settings.fragmentationTarget()))
            .capabilityService(capabilities)
            .launcher(new ProcessBuilderLauncher())
            .encoderStallTimeout(settings.encoderStallTimeout())
            .build();
    ProducerPauseMeters.bind(meterRegistry, engine.producerPauses());
    var ignoredCommands = new IgnoredCommands();
    ignoredCommands.bindTo(meterRegistry);
    var subtitleLostLines = new SubtitleLostLines();
    subtitleLostLines.bindTo(meterRegistry);
    return TranscodeWorker.builder()
        .configuration(settings.workerConfiguration())
        .engine(engine)
        .ignoredCommands(ignoredCommands)
        .subtitleLostLines(subtitleLostLines)
        .ffprobe(
            FfprobeExecutor.forBinaries(
                Path.of(settings.ffprobePath()), Path.of(settings.ffmpegPath())))
        .subtitleExtractor(
            SubtitleExtractor.builder()
                .launcher(new ProcessBuilderLauncher())
                .ffmpegPath(settings.ffmpegPath())
                .ffprobePath(settings.ffprobePath())
                .build())
        .clock(MonotonicClock.system())
        .build();
  }

  @Bean
  ApplicationRunner workerConnection(TranscodeWorker worker, TranscodeWorkerSettings settings) {
    return _ -> worker.start(settings.controlPlaneHost(), settings.controlPlanePort());
  }

  private static void requireFfprobe(String ffprobePath) throws IOException, InterruptedException {
    Process process;
    try {
      process =
          new ProcessBuilder(ffprobePath, "-version")
              .redirectOutput(Redirect.DISCARD)
              .redirectError(Redirect.DISCARD)
              .start();
    } catch (IOException exception) {
      throw new IOException(
          "ffprobe is not available to the transcode worker: " + ffprobePath, exception);
    }

    try {
      var exitCode = process.waitFor();
      if (exitCode != 0) {
        throw new IllegalStateException(
            "ffprobe is not available to the transcode worker: "
                + ffprobePath
                + " exited with code "
                + exitCode);
      }
    } catch (InterruptedException exception) {
      process.destroyForcibly();
      process.onExit().join();
      Thread.currentThread().interrupt();
      throw exception;
    }
  }
}
