package com.streamarr.transcode.worker;

import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.fileContentsProducer;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.startVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.subtitleExtractor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import build.buf.gen.streamarr.transcode.v1.ChromaSubsampling;
import build.buf.gen.streamarr.transcode.v1.ChromaticityCoordinates;
import build.buf.gen.streamarr.transcode.v1.CompatibleBase;
import build.buf.gen.streamarr.transcode.v1.ContentLightLevel;
import build.buf.gen.streamarr.transcode.v1.DolbyVisionAbsent;
import build.buf.gen.streamarr.transcode.v1.DolbyVisionConfiguration;
import build.buf.gen.streamarr.transcode.v1.DolbyVisionPresent;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.MasteringDisplayColorVolume;
import build.buf.gen.streamarr.transcode.v1.Presence;
import build.buf.gen.streamarr.transcode.v1.TranscodeMode;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.VideoCodecFamily;
import build.buf.gen.streamarr.transcode.v1.VideoCodecProfile;
import build.buf.gen.streamarr.transcode.v1.VideoCodecTier;
import build.buf.gen.streamarr.transcode.v1.VideoDynamicRange;
import com.streamarr.transcode.engine.FfmpegTranscodeEngine;
import com.streamarr.transcode.engine.MonotonicClock;
import com.streamarr.transcode.engine.TranscodeCapabilityService;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.fixtures.FfmpegMuxerHelpFixtures;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

// The first GPU reshape test encode in a fresh container waits while the NVIDIA driver compiles
// FFmpeg's CUDA filters, which can outlast the test's deadline on a busy host. hevc_nvenc's test
// encodes replay what it wrote under the worker's recipe (src/test/resources/nvenc).
@Tag("UnitTest")
@DisplayName("Transcode Worker GPU Reshape Retest Tests")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class TranscodeWorkerGpuReshapeRetestTest {

  private static final String HEVC_NVENC_ENCODERS =
      "V....D hevc_nvenc           NVIDIA NVENC hevc encoder (codec hevc)\n";
  private static final Duration EVENT_LIMIT = Duration.ofSeconds(10);
  // Well inside the retest's deadline, after which the retest ends its test encode on its own.
  private static final Duration STOP_LIMIT = Duration.ofSeconds(5);

  @TempDir Path tempDir;

  private final ScriptedWorkerRuntime runtime = new ScriptedWorkerRuntime();
  private final List<ScriptedProcess> outlastingGpuReshapeTests =
      Collections.synchronizedList(new ArrayList<>());
  private Function<List<String>, ScriptedProcess> gpuReshapeTests =
      this::outlastingTheFirstDeadline;

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(tempDir.resolve("movie.mkv"), "media");
  }

  @Test
  @DisplayName(
      "Should launch a profile 5 to PQ job with the GPU filters when hevc_nvenc's GPU reshape test"
          + " encode, which outlasted its deadline at startup, passes its retest")
  void
      shouldLaunchAProfile5JobWithTheGpuFiltersWhenTheGpuReshapeTestThatOutlastedItsDeadlinePasses()
          throws Exception {
    var capabilities =
        new TranscodeCapabilityService("ffmpeg", command -> capabilityCheck(command.command()));
    capabilities.detectCapabilities();
    var reshapedOnTheGpuAtStartup = capabilities.reshapesDolbyVisionOnTheGpu("hevc_nvenc");
    var launcher = ScriptedProcessLauncher.running();
    var job = profile5ToPqJob();

    try (var worker = worker(capabilities, launcher)) {
      worker.start("localhost", 1);
      // Nothing signals that the retest's verdict is stored, so the test polls for it.
      await()
          .atMost(EVENT_LIMIT)
          .until(() -> capabilities.reshapesDolbyVisionOnTheGpu("hevc_nvenc"));
      startVariant(runtime.connection(), job);
      var command = encodeLaunchedFor(launcher, job);

      assertThat(reshapedOnTheGpuAtStartup).isFalse();
      assertThat(outlastingGpuReshapeTests.getFirst().isAlive())
          .as("the test encode that outlasted its deadline was stopped")
          .isFalse();
      assertThat(command)
          .containsSubsequence("-hwaccel", "cuda", "-hwaccel_output_format", "cuda", "-i")
          .containsSubsequence("-c:v", "hevc_nvenc");
      assertThat(command.get(command.indexOf("-vf") + 1))
          .contains(",scale_cuda=", ",tonemap_cuda=")
          .doesNotContain("tonemapx");
    }
  }

  // The NVIDIA driver's compile of FFmpeg's CUDA filters can take the GPU reshape test encode
  // past its 10 s deadline at startup on a busy host, and as long again at each retest, which
  // gives it longer.
  @Test
  @DisplayName(
      "Should launch a profile 5 to PQ job with the GPU filters when every GPU reshape test encode"
          + " of hevc_nvenc runs longer than its deadline at startup")
  void shouldLaunchAProfile5JobWithTheGpuFiltersWhenEveryGpuReshapeTestOutlastsTheStartupDeadline()
      throws Exception {
    gpuReshapeTests =
        arguments ->
            ScriptedProcess.builder()
                .output(recordedTestEncode(arguments))
                .exitTiming(ExitTiming.AFTER_ITS_RUN_TIME)
                .runTime(Duration.ofSeconds(30))
                .build();
    var capabilities =
        new TranscodeCapabilityService("ffmpeg", command -> capabilityCheck(command.command()));
    capabilities.detectCapabilities();
    var reshapedOnTheGpuAtStartup = capabilities.reshapesDolbyVisionOnTheGpu("hevc_nvenc");
    var launcher = ScriptedProcessLauncher.running();
    var job = profile5ToPqJob();

    try (var worker = worker(capabilities, launcher)) {
      worker.start("localhost", 1);
      // Nothing signals that the retest's verdict is stored, so the test polls for it.
      await()
          .atMost(EVENT_LIMIT)
          .until(() -> capabilities.reshapesDolbyVisionOnTheGpu("hevc_nvenc"));
      startVariant(runtime.connection(), job);
      var command = encodeLaunchedFor(launcher, job);

      assertThat(reshapedOnTheGpuAtStartup).isFalse();
      assertThat(command.get(command.indexOf("-vf") + 1))
          .contains(",scale_cuda=", ",tonemap_cuda=")
          .doesNotContain("tonemapx");
    }
  }

  // Every session path ends in close(), so the close is what keeps a retest, whose deadline is
  // longer than the startup test encode's, from outliving its session.
  @Test
  @DisplayName("Should stop the running GPU reshape retest of hevc_nvenc when the worker closes")
  void shouldStopTheRunningGpuReshapeRetestWhenTheWorkerCloses() throws Exception {
    var runningRetest = new CompletableFuture<ScriptedProcess>();
    gpuReshapeTests = arguments -> outlastingTheFirstDeadlineThenRunning(arguments, runningRetest);
    var capabilities =
        new TranscodeCapabilityService("ffmpeg", command -> capabilityCheck(command.command()));
    capabilities.detectCapabilities();
    ScriptedProcess retest;

    try (var worker = worker(capabilities, ScriptedProcessLauncher.running())) {
      worker.start("localhost", 1);
      retest = runningRetest.get(EVENT_LIMIT.toMillis(), TimeUnit.MILLISECONDS);
      assertThat(retest.exitAwaitedWithinABound()).succeedsWithin(EVENT_LIMIT);
    }

    assertThat(retest.onExit())
        .as("the retest ended within %s of the close, before its own deadline", STOP_LIMIT)
        .succeedsWithin(STOP_LIMIT);
  }

  // The job pipes the source's packets, with each RPU moved behind its picture, into the FFmpeg
  // that decodes and encodes them.
  private List<String> encodeLaunchedFor(ScriptedProcessLauncher launcher, VariantJob job) {
    await()
        .atMost(EVENT_LIMIT)
        .until(
            () ->
                runtime.connection().events().stream()
                    .anyMatch(EstablishWorkerSessionRequest::hasJobAttemptStarted));
    return launcher.commands(fromProto(job.getJobAttemptId())).stream()
        .filter(command -> command.contains("hevc_nvenc"))
        .findFirst()
        .orElseThrow();
  }

  private TranscodeWorker worker(
      TranscodeCapabilityService capabilities, ScriptedProcessLauncher launcher) {
    var engine =
        FfmpegTranscodeEngine.builder()
            .commandBuilder(new FfmpegCommandBuilder("ffmpeg", Duration.ofSeconds(1)))
            .capabilityService(capabilities)
            .launcher(launcher)
            .encoderStallTimeout(FfmpegTranscodeEngine.DEFAULT_ENCODER_STALL_TIMEOUT)
            .build();
    return TranscodeWorker.builder()
        .configuration(
            workerConfigurationBuilder()
                .availableSlots(2)
                .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, tempDir))
                .hardwareEncoderRecheckInterval(Duration.ofMillis(10))
                .build())
        .engine(engine)
        .ffprobe(fileContentsProducer())
        .subtitleExtractor(subtitleExtractor(ScriptedProcessLauncher.running()))
        .runtime(runtime)
        .clock(MonotonicClock.system())
        .build();
  }

  // hevc_nvenc passes each test encode with what it recorded, and runs its GPU reshape test
  // encodes as the test says. Every other test encode writes nothing.
  private ScriptedProcess capabilityCheck(List<String> arguments) {
    if (arguments.contains("-hwaccel")) {
      return gpuReshapeTests.apply(arguments);
    }

    if (arguments.contains("pipe:1") && arguments.contains("hevc_nvenc")) {
      return passingTestEncode(arguments);
    }

    return ScriptedProcess.builder()
        .output(stdoutOf(arguments).getBytes(StandardCharsets.UTF_8))
        .exitTiming(ExitTiming.AT_LAUNCH)
        .build();
  }

  // hevc_nvenc's first GPU reshape test encode is still at work when the deadline passes.
  // The startup test encode outlasts its deadline; every later one runs until the test ends it.
  private ScriptedProcess outlastingTheFirstDeadlineThenRunning(
      List<String> arguments, CompletableFuture<ScriptedProcess> runningRetest) {
    if (outlastingGpuReshapeTests.isEmpty()) {
      return outlastingTheFirstDeadline(arguments);
    }

    var retest =
        ScriptedProcess.builder()
            .output(new byte[0])
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    runningRetest.complete(retest);
    return retest;
  }

  private ScriptedProcess outlastingTheFirstDeadline(List<String> arguments) {
    if (!outlastingGpuReshapeTests.isEmpty()) {
      return passingTestEncode(arguments);
    }

    var outlasting =
        ScriptedProcess.builder()
            .output(new byte[0])
            .exitTiming(ExitTiming.AFTER_ANY_DEADLINE)
            .build();
    outlastingGpuReshapeTests.add(outlasting);
    return outlasting;
  }

  private static ScriptedProcess passingTestEncode(List<String> arguments) {
    return ScriptedProcess.builder().output(recordedTestEncode(arguments)).build();
  }

  private static byte[] recordedTestEncode(List<String> arguments) {
    var filters = arguments.get(arguments.indexOf("-vf") + 1);
    return nvencRecording(
        "hevc_nvenc-360p-" + recordedRangeOf(filters) + "-extended-first.init.mp4");
  }

  // The range of the recording whose output the test encode with these filters checks for.
  private static String recordedRangeOf(String filters) {
    if (filters.contains("tonemap")) {
      return "dolby-vision";
    }

    if (filters.contains("arib-std-b67")) {
      return "hlg";
    }

    if (filters.contains("smpte2084")) {
      return "pq";
    }

    return "sdr10";
  }

  private static byte[] nvencRecording(String file) {
    try (var stream =
        TranscodeWorkerGpuReshapeRetestTest.class.getResourceAsStream("/nvenc/" + file)) {
      assertThat(stream).as("the NVENC recording %s", file).isNotNull();
      return stream.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String stdoutOf(List<String> arguments) {
    if (arguments.contains("muxer=mp4")) {
      return FfmpegMuxerHelpFixtures.FRAGMENTED_MP4_MUXER_HELP;
    }

    if (arguments.contains("-encoders")) {
      return HEVC_NVENC_ENCODERS;
    }

    return "";
  }

  private static VariantJob profile5ToPqJob() {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder()
        .clearVideoCodecFamily()
        .getVideoBuilder()
        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC)
        .setCodecProfile(VideoCodecProfile.VIDEO_CODEC_PROFILE_HEVC_MAIN_10)
        .setTier(VideoCodecTier.VIDEO_CODEC_TIER_MAIN)
        .setLevel(120)
        .setCodecString("hvc1.2.4.L120.90")
        .setSourceCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC)
        .setSourcePacketsCarryPresentationTimes(true)
        .setSourceDynamicRange(profile5())
        .setOutputDynamicRange(
            VideoDynamicRange.newBuilder()
                .setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_PQ)
                .setHdr10Plus(Presence.PRESENCE_ABSENT)
                .setDolbyVisionAbsent(DolbyVisionAbsent.getDefaultInstance()))
        .setOutputBitDepth(10)
        .setOutputChromaSubsampling(ChromaSubsampling.CHROMA_SUBSAMPLING_420)
        .setMasteringDisplay(
            MasteringDisplayColorVolume.newBuilder()
                .setRed(coordinates(34000, 16000))
                .setGreen(coordinates(13250, 34500))
                .setBlue(coordinates(7500, 3000))
                .setWhitePoint(coordinates(15635, 16450))
                .setMaxLuminance(10_000_000)
                .setMinLuminance(1))
        .setContentLightLevel(
            ContentLightLevel.newBuilder()
                .setMaxContentLightLevel(1000)
                .setMaxFrameAverageLightLevel(400));
    return job.build();
  }

  private static ChromaticityCoordinates coordinates(int x, int y) {
    return ChromaticityCoordinates.newBuilder().setX(x).setY(y).build();
  }

  private static VideoDynamicRange profile5() {
    return VideoDynamicRange.newBuilder()
        .setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_NONE)
        .setHdr10Plus(Presence.PRESENCE_ABSENT)
        .setDolbyVisionPresent(
            DolbyVisionPresent.newBuilder()
                .setDeclared(
                    DolbyVisionConfiguration.newBuilder()
                        .setProfile(5)
                        .setLevel(1)
                        .setBaseLayerCompatibilityId(0)
                        .setBaseLayer(true)
                        .setRpu(true))
                .setObservedRpu(Presence.PRESENCE_PRESENT))
        .build();
  }
}
