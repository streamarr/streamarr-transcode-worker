package com.streamarr.transcode.fixtures;

import com.streamarr.transcode.engine.FfmpegTranscodeEngine;
import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.engine.TranscodeCapabilityService;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import com.streamarr.transcode.worker.BackgroundProbeCapacity;
import com.streamarr.transcode.worker.TranscodeWorkerConfiguration;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

public final class RemoteWorkerFixtures {

  public static final UUID WORKER_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  public static final UUID SOURCE_NAMESPACE_ID =
      UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");

  private static final String IMAGE_SUBTITLE_DECODERS =
      """
       S..... dvbsub               DVB subtitles (codec dvb_subtitle)
       S..... dvdsub               DVD subtitles (codec dvd_subtitle)
       S..... pgssub               HDMV Presentation Graphic Stream subtitles (codec hdmv_pgs_subtitle)
      """;

  private RemoteWorkerFixtures() {}

  public static TranscodeWorkerConfiguration.TranscodeWorkerConfigurationBuilder
      workerConfigurationBuilder() {
    return TranscodeWorkerConfiguration.builder()
        .workerId(WORKER_ID)
        .bootId(UUID.randomUUID())
        .backgroundProbeCapacity(new BackgroundProbeCapacity.Adaptive(8));
  }

  /** An engine with a compatible FFmpeg that launches FFmpeg through the launcher. */
  public static FfmpegTranscodeEngine engine(ProcessLauncher launcher) {
    return engineBuilder(launcher).build();
  }

  /** A builder for an engine with a compatible FFmpeg that launches FFmpeg through the launcher. */
  public static FfmpegTranscodeEngine.FfmpegTranscodeEngineBuilder engineBuilder(
      ProcessLauncher launcher) {
    return engineBuilder(launcher, "");
  }

  /**
   * A builder for an engine whose compatible FFmpeg lists the encoders in {@code encodersOutput},
   * in the format of {@code ffmpeg -encoders}, passes every test encode, and burns in every image
   * subtitle format.
   */
  public static FfmpegTranscodeEngine.FfmpegTranscodeEngineBuilder engineBuilder(
      ProcessLauncher launcher, String encodersOutput) {
    return engineBuilder(launcher, new FfmpegListings(encodersOutput, IMAGE_SUBTITLE_DECODERS));
  }

  /**
   * A builder for an engine whose compatible FFmpeg lists no hardware encoder and passes the
   * burn-in tests, but lacks the image subtitle decoders of these names.
   */
  public static FfmpegTranscodeEngine.FfmpegTranscodeEngineBuilder
      engineBuilderWhoseFfmpegLacksTheDecoders(
          ProcessLauncher launcher, Set<String> missingDecoders) {
    var decoders =
        IMAGE_SUBTITLE_DECODERS
            .lines()
            .filter(line -> missingDecoders.stream().noneMatch(line::contains))
            .collect(Collectors.joining("\n"));
    return engineBuilder(launcher, new FfmpegListings("", decoders));
  }

  // What the FFmpeg prints for -encoders and for -decoders.
  private record FfmpegListings(String encoders, String decoders) {}

  private static FfmpegTranscodeEngine.FfmpegTranscodeEngineBuilder engineBuilder(
      ProcessLauncher launcher, FfmpegListings listings) {
    var capabilityService =
        new TranscodeCapabilityService(
            "ffmpeg", command -> new CompatibleFfmpegProcess(stdoutOf(command, listings)));
    capabilityService.detectCapabilities();

    return FfmpegTranscodeEngine.builder()
        .commandBuilder(new FfmpegCommandBuilder("ffmpeg", Duration.ofSeconds(1)))
        .capabilityService(capabilityService)
        .launcher(launcher)
        .encoderStallTimeout(FfmpegTranscodeEngine.DEFAULT_ENCODER_STALL_TIMEOUT);
  }

  private static byte[] stdoutOf(ProcessBuilder command, FfmpegListings listings) {
    var arguments = command.command();
    if (arguments.contains("muxer=mp4")) {
      return FfmpegMuxerHelpFixtures.FRAGMENTED_MP4_MUXER_HELP.getBytes(StandardCharsets.UTF_8);
    }

    if (arguments.contains("-encoders")) {
      return listings.encoders().getBytes(StandardCharsets.UTF_8);
    }

    if (arguments.contains("-decoders")) {
      return listings.decoders().getBytes(StandardCharsets.UTF_8);
    }

    return SubtitleBurnInTestFrames.pictureOf(arguments)
        .map(picture -> SubtitleBurnInTestFrames.burnedIn(picture).build().bytes())
        .orElseGet(() -> new byte[0]);
  }

  private static class CompatibleFfmpegProcess extends Process {

    private final InputStream inputStream;

    CompatibleFfmpegProcess(byte[] stdout) {
      inputStream = new ByteArrayInputStream(stdout);
    }

    @Override
    public OutputStream getOutputStream() {
      return OutputStream.nullOutputStream();
    }

    @Override
    public InputStream getInputStream() {
      return inputStream;
    }

    @Override
    public InputStream getErrorStream() {
      return InputStream.nullInputStream();
    }

    @Override
    public int waitFor() {
      return 0;
    }

    @Override
    public int exitValue() {
      return 0;
    }

    @Override
    public void destroy() {
      // no-op for test fake
    }
  }
}
