package com.streamarr.transcode.worker;

import static com.streamarr.transcode.engine.FfmpegRecordings.bytesOf;
import static com.streamarr.transcode.fixtures.RecordingFixtures.ENCODED_RECORDING;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.acceptanceThatSendsViewerStatus;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.leftVariant;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.neededVariant;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.startThatMayStopALeftVariant;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.startWithViewerStatus;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.fileContentsProducer;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.serverInstance;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.startVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.stopVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.subtitleExtractor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import build.buf.gen.streamarr.transcode.v1.EncoderKind;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest.EventCase;
import build.buf.gen.streamarr.transcode.v1.JobAttemptFailure;
import build.buf.gen.streamarr.transcode.v1.TranscodeMode;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.VideoCodecFamily;
import build.buf.gen.streamarr.transcode.v1.VideoEncoderBackend;
import com.streamarr.transcode.engine.FfmpegTranscodeEngine;
import com.streamarr.transcode.engine.MonotonicClock;
import com.streamarr.transcode.engine.TranscodeCapabilityService;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import com.streamarr.transcode.fakes.ScriptedKeyframeSource;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.fixtures.FfmpegMuxerHelpFixtures;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.Thread.State;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

// ADR 0044 and streamarr/streamarr-transcode-worker#56: what the worker does when NVENC fails
// during
// a stream. No GPU runs here: the scripted FFmpeg prints the errors that FFmpeg's nvenc.c prints.
@Tag("UnitTest")
@DisplayName("Transcode Worker Hardware Encoder Failure Tests")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class TranscodeWorkerHardwareEncoderFailureTest {

  private static final String H264_NVENC_ENCODERS =
      "V....D h264_nvenc           NVIDIA NVENC H.264 encoder (codec h264)\n";
  private static final String DEVICE_LOST =
      """
      [h264_nvenc @ 0x55d0c8a4e1c0] Failed locking bitstream buffer: device lost (40)
      Error submitting video frame to the encoder
      """;
  private static final String SESSION_LIMIT =
      """
      [h264_nvenc @ 0x55d0c8a4e1c0] OpenEncodeSessionEx failed: incompatible client key (21): \
      (no details)
      [h264_nvenc @ 0x55d0c8a4e1c0] No capable devices found
      """;
  // FFmpeg's error output after the stream mapping when NVDEC fails to start, from the pinned
  // FFmpeg
  // on an RTX 5090, with NVDEC's reason in place of %s. FFmpeg then decodes in software, and the
  // GPU
  // filters, which take only CUDA frames, fail. The list of pixel formats pushes NVDEC's reason
  // more than 2000 characters before the end.
  private static final String NVDEC_START_FAILURE =
      """
      Stream mapping:
        Stream #0:0 -> #0:0 (hevc (native) -> hevc (hevc_nvenc))
      %s
      [hevc @ 0x56489279cf00] Failed setup for format cuda: hwaccel initialisation returned \
      error.
      Impossible to convert between the formats supported by the filter 'graph -1 input from \
      stream 0:0' and the filter 'auto_scale_0'
      Link 'graph -1 input from stream 0:0.default' -> 'auto_scale_0.default':
        Pixel formats:
          src: yuv420p10le
          dst: yuv420p10le
      Link 'auto_scale_0.default' -> 'Parsed_scale_cuda_0.default':
        Pixel formats:
          src: yuv420p yuyv422 rgb24 bgr24 yuv422p yuv444p yuv410p yuv411p gray monow monob \
      pal8 yuvj420p yuvj422p yuvj444p uyvy422 bgr8 bgr4 bgr4_byte rgb8 rgb4 rgb4_byte nv12 \
      nv21 argb rgba abgr bgra gray16be gray16le yuv440p yuvj440p yuva420p rgb48be rgb48le \
      rgb565be rgb565le rgb555be rgb555le bgr565be bgr565le bgr555be bgr555le yuv420p16le \
      yuv420p16be yuv422p16le yuv422p16be yuv444p16le yuv444p16be rgb444le rgb444be bgr444le \
      bgr444be ya8 bgr48be bgr48le yuv420p9be yuv420p9le yuv420p10be yuv420p10le yuv422p10be \
      yuv422p10le yuv444p9be yuv444p9le yuv444p10be yuv444p10le yuv422p9be yuv422p9le gbrp \
      gbrp9be gbrp9le gbrp10be gbrp10le gbrp16be gbrp16le yuva422p yuva444p yuva420p9be \
      yuva420p9le yuva422p9be yuva422p9le yuva444p9be yuva444p9le yuva420p10be yuva420p10le \
      yuva422p10be yuva422p10le yuva444p10be yuva444p10le yuva420p16be yuva420p16le \
      yuva422p16be yuva422p16le yuva444p16be yuva444p16le xyz12le xyz12be nv16 nv20le nv20be \
      rgba64be rgba64le bgra64be bgra64le yvyu422 ya16be ya16le gbrap gbrap16be gbrap16le 0rgb \
      rgb0 0bgr bgr0 yuv420p12be yuv420p12le yuv420p14be yuv420p14le yuv422p12be yuv422p12le \
      yuv422p14be yuv422p14le yuv444p12be yuv444p12le yuv444p14be yuv444p14le gbrp12be \
      gbrp12le gbrp14be gbrp14le yuvj411p yuv440p10le yuv440p10be yuv440p12le yuv440p12be \
      ayuv64le ayuv64be p010le p010be gbrap12be gbrap12le gbrap10be gbrap10le gray12be \
      gray12le gray10be gray10le p016le p016be gray9be gray9le gbrpf32be gbrpf32le gbrapf32be \
      gbrapf32le gray14be gray14le grayf32be grayf32le yuva422p12be yuva422p12le yuva444p12be \
      yuva444p12le nv24 nv42 y210le x2rgb10le x2bgr10le p210be p210le p410be p410le p216be \
      p216le p416be p416le vuya vuyx p012le p012be y212le xv30le xv36be xv36le p212be p212le \
      p412be p412le gbrap14be gbrap14le ayuv uyva vyu444 v30xle y216le xv48be xv48le \
      yuv444p10msbbe yuv444p10msble yuv444p12msbbe yuv444p12msble gbrp10msbbe gbrp10msble \
      gbrp12msbbe gbrp12msble
          dst: cuda
      [vf#0:0 @ 0x5648916cac80] Error reinitializing filters!
      [vf#0:0 @ 0x5648916cac80] Task finished with error code: -38 (Function not implemented)
      [vf#0:0 @ 0x5648916cac80] Terminating thread with return code -38 (Function not \
      implemented)
      [vost#0:0/hevc_nvenc @ 0x5648916ef040] [enc:hevc_nvenc @ 0x5648916ef2c0] Could not open \
      encoder before EOF
      [vost#0:0/hevc_nvenc @ 0x5648916ef040] Task finished with error code: -22 (Invalid \
      argument)
      [vost#0:0/hevc_nvenc @ 0x5648916ef040] Terminating thread with return code -22 (Invalid \
      argument)
      [out#0/null @ 0x5648916ca280] Nothing was written into output file, because at least one \
      of its streams received no packets.
      Conversion failed!
      """;
  // NVDEC refuses a picture smaller than 144x144.
  private static final String DECODER_REFUSAL =
      NVDEC_START_FAILURE.formatted(
          "[hevc @ 0x56489279cf00] Video width 64 not within range from 144 to 8192");
  // The line that FFmpeg's CHECK_CU prints when cuvidCreateDecoder fails, as after a driver reset
  // that takes the hardware decoder down.
  private static final String DECODER_FAILURE =
      "[hevc @ 0x56489279cf00] decoder->cvdl->cuvidCreateDecoder(&decoder->decoder, params)"
          + " failed -> CUDA_ERROR_UNKNOWN: unknown error";
  private static final Duration EVENT_LIMIT = Duration.ofSeconds(10);
  private static final Set<State> WAITS_FOR_THE_WORKER = Set.of(State.BLOCKED);
  private static final Set<State> WAITS_FOR_THE_WORKER_OR_HAS_ENDED =
      Set.of(State.BLOCKED, State.TERMINATED);
  private static final InetSocketAddress FIRST_INSTANCE = serverInstance(1);
  private static final InetSocketAddress SECOND_INSTANCE = serverInstance(2);

  @TempDir Path tempDir;

  private final ScriptedWorkerRuntime runtime =
      ScriptedWorkerRuntime.accepting(acceptanceThatSendsViewerStatus());
  // Whether NVENC passes its test encode, which the worker runs at startup and while NVENC is
  // withdrawn.
  private final AtomicBoolean nvencPassesItsTestEncode = new AtomicBoolean(true);
  private final AtomicInteger failedNvencTestEncodes = new AtomicInteger();

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(tempDir.resolve("movie.mkv"), "media");
  }

  @Test
  @DisplayName(
      "Should stop offering NVENC before it reports the hardware encoder failure when NVENC fails"
          + " during a stream")
  void shouldStopOfferingNvencBeforeItReportsTheHardwareEncoderFailureWhenNvencFailsDuringAStream()
      throws Exception {
    var launcher = launcherFailingNvencWith(DEVICE_LOST);
    var failed = encodeJob();

    try (var worker = worker(launcher, Duration.ofHours(1))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, failed);

      awaitEvents(
          connection,
          EventCase.JOB_ATTEMPT_STARTED,
          EventCase.VIDEO_ENCODERS_CHANGED,
          EventCase.JOB_ATTEMPT_FAILED);
      assertThat(started(connection, failed).getEncoder()).isEqualTo("h264_nvenc");
      assertThat(lastEncodersChange(connection)).contains("libx264").doesNotContain("h264_nvenc");
      assertThat(event(connection, EventCase.JOB_ATTEMPT_FAILED).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
    }
  }

  @Test
  @DisplayName(
      "Should encode the next job and its seeks with libx264 decoding in software when NVENC"
          + " failed")
  void shouldEncodeTheNextJobWithLibx264DecodingInSoftwareWhenNvencFailed() throws Exception {
    var launcher = launcherFailingNvencWith(DEVICE_LOST);
    var failed = encodeJob();
    var next = encodeJob().toBuilder();
    next.getExecutionBuilder().setStartSequenceNumber(5);
    next.getExecutionBuilder().getSeekPositionBuilder().setSeconds(28);
    next.getExecutionBuilder()
        .getReadFromLastKeyframePresentingAtOrBeforeBuilder()
        .setSeconds(29)
        .setNanos(500_000_000);

    try (var worker = worker(launcher, Duration.ofHours(1))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, failed);
      awaitEventCount(connection, EventCase.JOB_ATTEMPT_FAILED, 1);

      startVariant(connection, next.build());

      awaitEventCount(connection, EventCase.JOB_ATTEMPT_STARTED, 2);
      assertThat(started(connection, next.build()))
          .isEqualTo(backend("libx264", EncoderKind.ENCODER_KIND_SOFTWARE));
      assertThat(launcher.mediaCommand(fromProto(next.getJobAttemptId())))
          .containsSubsequence("-c:v", "libx264")
          .doesNotContain("-hwaccel", "h264_nvenc");
    }
  }

  @Test
  @DisplayName(
      "Should keep offering NVENC and give the next job NVENC when the driver refuses a session at"
          + " its limit")
  void shouldKeepOfferingNvencAndGiveTheNextJobNvencWhenTheDriverRefusesASessionAtItsLimit()
      throws Exception {
    var launcher = launcherFailingNvencOnceWith(SESSION_LIMIT);
    var refused = encodeJob();
    var next = encodeJob();

    try (var worker = worker(launcher, Duration.ofHours(1))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, refused);
      awaitEventCount(connection, EventCase.JOB_ATTEMPT_FAILED, 1);

      startVariant(connection, next);

      awaitEventCount(connection, EventCase.JOB_ATTEMPT_STARTED, 2);
      assertThat(event(connection, EventCase.JOB_ATTEMPT_FAILED).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
      assertThat(eventsOf(connection)).doesNotContain(EventCase.VIDEO_ENCODERS_CHANGED);
      assertThat(started(connection, next).getEncoder()).isEqualTo("h264_nvenc");
    }
  }

  // The server places the fallback on the software encoder, whose command decodes in software.
  @ParameterizedTest(name = "{0}")
  @MethodSource("refusedSources")
  @DisplayName(
      "Should keep offering NVENC and report the hardware encoder failure of that job alone when"
          + " the hardware decoder refuses the job's source")
  void shouldKeepOfferingNvencAndReportTheFailureOfThatJobWhenTheHardwareDecoderRefusesItsSource(
      String errorOutput) throws Exception {
    var launcher = launcherFailingNvencOnceWith(errorOutput);
    var refused = encodeJob();
    var next = encodeJob();

    try (var worker = worker(launcher, Duration.ofHours(1))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, refused);
      awaitEventCount(connection, EventCase.JOB_ATTEMPT_FAILED, 1);

      startVariant(connection, next);

      awaitEventCount(connection, EventCase.JOB_ATTEMPT_STARTED, 2);
      assertThat(event(connection, EventCase.JOB_ATTEMPT_FAILED).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
      assertThat(eventsOf(connection)).doesNotContain(EventCase.VIDEO_ENCODERS_CHANGED);
      assertThat(started(connection, next).getEncoder()).isEqualTo("h264_nvenc");
    }
  }

  // FFmpeg prints the source's path and metadata ahead of the stream mapping, and prints a line
  // break in a metadata key as it is. Text there that reads like an NVENC or CUDA error is not an
  // error of the GPU.
  static Stream<Named<String>> refusedSources() {
    return Stream.of(
        Named.of("a picture smaller than 144x144", DECODER_REFUSAL),
        Named.of(
            "a picture smaller than 144x144, in a source whose metadata reads like CUDA errors",
            """
            Input #0, mov,mp4,m4a,3gp,3g2,mj2, from '/media/barracuda failed.mp4':
              Metadata:
                title           : [hevc_nvenc @ 0x0] encode failed: CUDA_ERROR_UNKNOWN
                x
            [hevc @ 0x0] cuvidCreateDecoder failed -> CUDA_ERROR_UNKNOWN: unknown error
              Duration: 00:00:06.00, start: 0.000000, bitrate: 71 kb/s
            """
                + DECODER_REFUSAL));
  }

  // ADR 0044: a driver reset that takes down the hardware encoder can take down the hardware
  // decoder on the same device too, so the worker withdraws the encoder before it reports the
  // failure.
  @DisplayName(
      "Should stop offering NVENC before it reports the hardware encoder failure when a CUDA error"
          + " stops the hardware decoder from starting")
  @ParameterizedTest(name = "{0}")
  @MethodSource("decoderFailures")
  void shouldStopOfferingNvencBeforeItReportsTheFailureWhenACudaErrorStopsTheHardwareDecoder(
      String decoderFailure) throws Exception {
    var launcher = launcherFailingNvencWith(NVDEC_START_FAILURE.formatted(decoderFailure));
    var failed = encodeJob();

    try (var worker = worker(launcher, Duration.ofHours(1))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, failed);

      awaitEvents(
          connection,
          EventCase.JOB_ATTEMPT_STARTED,
          EventCase.VIDEO_ENCODERS_CHANGED,
          EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEncodersChange(connection)).contains("libx264").doesNotContain("h264_nvenc");
      assertThat(event(connection, EventCase.JOB_ATTEMPT_FAILED).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
    }
  }

  // FFmpeg's CHECK_CU prints a failed call and its CUDA error in separate writes, and the framecrc
  // of the source streams, which FFmpeg writes to the same error output, can land between them.
  static Stream<Named<String>> decoderFailures() {
    return Stream.of(
        Named.of("in one line", DECODER_FAILURE),
        Named.of(
            "split by a framecrc record",
            "[hevc @ 0x56489279cf00] decoder->cvdl->cuvidCreateDecoder(&decoder->decoder, params)"
                + " failed0,          0,          0,      512,      517, 0x2e5b1c4a, F=0x1\n"
                + " -> CUDA_ERROR_UNKNOWN: unknown error"));
  }

  @Test
  @DisplayName(
      "Should run the software encoder of the family when the job asks for it while NVENC is"
          + " offered")
  void shouldRunTheSoftwareEncoderOfTheFamilyWhenTheJobAsksForItWhileNvencIsOffered()
      throws Exception {
    var launcher = ScriptedProcessLauncher.writing(ENCODED_RECORDING);
    var software = encodeJob().toBuilder();
    software.getDecisionBuilder().getVideoBuilder().setSoftwareEncoder(true);

    try (var worker = worker(launcher, Duration.ofHours(1))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, software.build());

      awaitEventCount(connection, EventCase.JOB_ATTEMPT_COMPLETED, 1);
      assertThat(connection.registration().getCapabilities().getSoftwareVideoEncodersList())
          .extracting(encoder -> encoder.getBackend().getEncoder())
          .contains("libx264");
      assertThat(started(connection, software.build()))
          .isEqualTo(backend("libx264", EncoderKind.ENCODER_KIND_SOFTWARE));
      assertThat(launcher.command(fromProto(software.getJobAttemptId())))
          .containsSubsequence("-c:v", "libx264");
    }
  }

  @ParameterizedTest
  @EnumSource(Claim.class)
  @DisplayName(
      "Should stop offering NVENC before it reports the hardware encoder failure when the job"
          + " attempt was claimed just after NVENC had failed")
  void shouldStopOfferingNvencBeforeItReportsTheFailureWhenTheJobAttemptWasClaimedAfterNvencFailed(
      Claim claim) throws Exception {
    var failed = encodeJob();
    var launcher = launcherFailingNvencWhenResumed(failed);
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);

    try (var worker = worker(launcher, Duration.ofHours(1))) {
      worker.start("localhost", 1);

      onceNvencHasFailed(launcher, failed, () -> claim.of(failed, runtime));

      var owner = runtime.connection(SECOND_INSTANCE);
      assertThat(awaitFailureOf(owner, failed))
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
      assertThat(eventsOf(owner))
          .containsExactly(
              EventCase.JOB_ATTEMPT_STARTED,
              EventCase.VIDEO_ENCODERS_CHANGED,
              EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEncodersChange(owner)).contains("libx264").doesNotContain("h264_nvenc");
    }
  }

  @ParameterizedTest
  @EnumSource(Claim.class)
  @DisplayName(
      "Should tell the other server instance that it stops offering NVENC when the failed job"
          + " attempt's worker session has ended")
  void shouldTellTheOtherInstanceThatItStopsOfferingNvencWhenTheFailedAttemptsSessionHasEnded(
      Claim claim) throws Exception {
    var failed = encodeJob();
    var launcher = launcherFailingNvencWhenResumed(failed);
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);

    try (var worker = worker(launcher, Duration.ofHours(1))) {
      worker.start("localhost", 1);

      onceNvencHasFailed(
          launcher,
          failed,
          () -> {
            claim.of(failed, runtime);
            runtime.connection(SECOND_INSTANCE).fail("the server instance went away");
          });

      var other = runtime.connection(FIRST_INSTANCE);
      other.awaitEvent(EstablishWorkerSessionRequest::hasVideoEncodersChanged);
      assertThat(lastEncodersChange(other)).contains("libx264").doesNotContain("h264_nvenc");
    }
  }

  @Test
  @DisplayName(
      "Should run the next encode in software when the worker session of the failed one ends while"
          + " its other FFmpeg still exits")
  void shouldRunTheNextEncodeInSoftwareWhenTheSessionOfTheFailedOneEndsWhileItsOtherFfmpegExits()
      throws Exception {
    var failed = encodeJob();
    var slow = encodeJob();
    var next = encodeJob();
    var slowFfmpeg = ffmpegThatExitsWhenTold();
    var launcher =
        launcherOf(
            Map.of(attemptIdOf(failed), ffmpegThatLosesNvenc(), attemptIdOf(slow), slowFfmpeg));
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);

    try (var worker = worker(launcher, Duration.ofHours(1))) {
      worker.start("localhost", 1);
      var owner = runtime.connection(SECOND_INSTANCE);
      startVariant(owner, failed);
      startVariant(owner, slow);
      owner.runWhenTheWorkerShutsDown(
          () -> failNvenc(launcher.process(attemptIdOf(failed)), WAITS_FOR_THE_WORKER));
      var ending = CompletableFuture.runAsync(() -> owner.fail("the server instance went away"));
      slowFfmpeg.exitAwaited().get(EVENT_LIMIT.toSeconds(), TimeUnit.SECONDS);

      var other = runtime.connection(FIRST_INSTANCE);
      startVariant(other, next);

      slowFfmpeg.exit();
      ending.get(EVENT_LIMIT.toSeconds(), TimeUnit.SECONDS);
      assertThat(started(other, next).getEncoder()).isEqualTo("libx264");
      assertThat(eventsOf(other))
          .containsExactly(EventCase.VIDEO_ENCODERS_CHANGED, EventCase.JOB_ATTEMPT_STARTED);
    }
  }

  @Test
  @DisplayName(
      "Should run the next encode in software when NVENC failed before the worker could report the"
          + " start of the failed one")
  void shouldRunTheNextEncodeInSoftwareWhenNvencFailedBeforeTheWorkerCouldReportTheStart()
      throws Exception {
    var failed = encodeJob();
    var next = encodeJob();
    var launcher = launcherFailingNvencWhenResumed(failed);
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);

    try (var worker = worker(launcher, Duration.ofHours(1))) {
      worker.start("localhost", 1);
      var owner = runtime.connection(SECOND_INSTANCE);
      owner.runWhenTheWorkerSends(
          EstablishWorkerSessionRequest::hasJobAttemptStarted,
          () -> {
            failNvenc(launcher.process(attemptIdOf(failed)), WAITS_FOR_THE_WORKER_OR_HAS_ENDED);
            throw new IllegalStateException("call was cancelled");
          });
      startVariant(owner, failed);

      var other = runtime.connection(FIRST_INSTANCE);
      startVariant(other, next);

      assertThat(started(other, next).getEncoder()).isEqualTo("libx264");
      assertThat(eventsOf(other))
          .containsExactly(EventCase.VIDEO_ENCODERS_CHANGED, EventCase.JOB_ATTEMPT_STARTED);
      assertThat(event(owner, EventCase.JOB_ATTEMPT_FAILED).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
    }
  }

  @Test
  @DisplayName("Should offer NVENC again once its test encode passes after it failed")
  void shouldOfferNvencAgainOnceItsTestEncodePassesAfterItFailed() throws Exception {
    var launcher = launcherFailingNvencWith(DEVICE_LOST);

    try (var worker = worker(launcher, Duration.ofMillis(10))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      nvencPassesItsTestEncode.set(false);
      startVariant(connection, encodeJob());
      awaitEventCount(connection, EventCase.VIDEO_ENCODERS_CHANGED, 1);

      nvencPassesItsTestEncode.set(true);

      awaitEventCount(connection, EventCase.VIDEO_ENCODERS_CHANGED, 2);
      assertThat(lastEncodersChange(connection)).contains("h264_nvenc");
    }
  }

  // ADR 0044: the encoder stays withdrawn while its test encode fails.
  @Test
  @DisplayName("Should keep NVENC withdrawn while its test encode fails")
  void shouldKeepNvencWithdrawnWhileItsTestEncodeFails() throws Exception {
    var launcher = launcherFailingNvencWith(DEVICE_LOST);

    try (var worker = worker(launcher, Duration.ofMillis(10))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      nvencPassesItsTestEncode.set(false);
      startVariant(connection, encodeJob());
      awaitEventCount(connection, EventCase.JOB_ATTEMPT_FAILED, 1);
      var rechecked = failedNvencTestEncodes.get() + 2;
      await().atMost(EVENT_LIMIT).until(() -> failedNvencTestEncodes.get() >= rechecked);
      var next = encodeJob();

      startVariant(connection, next);

      awaitEventCount(connection, EventCase.JOB_ATTEMPT_STARTED, 2);
      assertThat(started(connection, next).getEncoder()).isEqualTo("libx264");
      assertThat(eventsOf(connection).stream().filter(EventCase.VIDEO_ENCODERS_CHANGED::equals))
          .hasSize(1);
    }
  }

  // The second server instance starts the job attempt as a left variant, and the first one takes
  // the other slot. The worker holds its monitor while it reports that start, so the job attempt
  // whose NVENC encode fails meanwhile cannot settle before the action has run.
  private void onceNvencHasFailed(
      ScriptedProcessLauncher launcher, VariantJob left, Runnable action) {
    startWithViewerStatus(runtime.connection(SECOND_INSTANCE), left, leftVariant());
    var first = runtime.connection(FIRST_INSTANCE);
    var ran = new AtomicBoolean();
    first.runWhenTheWorkerSends(
        EstablishWorkerSessionRequest::hasJobAttemptStarted,
        () -> {
          failNvenc(launcher.process(attemptIdOf(left)), WAITS_FOR_THE_WORKER);
          action.run();
          ran.set(true);
        });

    startWithViewerStatus(first, encodeJob(), neededVariant());

    // The worker takes an exception that the send throws as a failed start.
    assertThat(ran).as("the action ran after NVENC had failed").isTrue();
  }

  // Returns once the producer has settled the failure. Its thread then waits for the worker's
  // monitor, or has ended when the worker does not listen yet. A thread that waits for a monitor
  // offers no hook but its state.
  private static void failNvenc(ScriptedProcess ffmpeg, Set<State> settled) {
    ffmpeg.resume();
    ffmpeg.onExit().join();
    var producer = ffmpeg.reader().orElseThrow();
    await().atMost(EVENT_LIMIT).until(producer::getState, settled::contains);
  }

  private static JobAttemptFailure awaitFailureOf(
      ScriptedWorkerRuntime.Connection connection, VariantJob job) throws InterruptedException {
    return connection
        .awaitEvent(event ->
            event.hasJobAttemptFailed()
                && event.getJobAttemptFailed().getJobAttemptId().equals(job.getJobAttemptId()))
        .getJobAttemptFailed()
        .getFailure();
  }

  private TranscodeWorker worker(ScriptedProcessLauncher launcher, Duration recheckInterval) {
    var capabilities =
        new TranscodeCapabilityService(
            "ffmpeg",
            command ->
                new FinishedFfmpeg(
                    stdoutOf(command.command()), testEncodeExitCode(command.command())));
    capabilities.detectCapabilities();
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
                .hardwareEncoderRecheckInterval(recheckInterval)
                .build())
        .engine(engine)
        .ffprobe(fileContentsProducer())
        .subtitleExtractor(subtitleExtractor(ScriptedProcessLauncher.running()))
        .runtime(runtime)
        .clock(MonotonicClock.system())
        .build();
  }

  private static String stdoutOf(List<String> arguments) {
    if (arguments.contains("muxer=mp4")) {
      return FfmpegMuxerHelpFixtures.FRAGMENTED_MP4_MUXER_HELP;
    }

    if (arguments.contains("-encoders")) {
      return H264_NVENC_ENCODERS;
    }

    return "";
  }

  private int testEncodeExitCode(List<String> arguments) {
    if (arguments.contains("h264_nvenc") && !nvencPassesItsTestEncode.get()) {
      failedNvencTestEncodes.incrementAndGet();
      return 1;
    }

    return 0;
  }

  // Every NVENC encode fails with the error output; every software encode writes the recording.
  private static ScriptedProcessLauncher launcherFailingNvencWith(String errorOutput) {
    return ScriptedProcessLauncher.forCommands((command, _) -> {
      if (ScriptedKeyframeSource.isReadCheck(command)) {
        return ScriptedKeyframeSource.keyframeAtTheSeekOf(command);
      }

      if (command.contains("h264_nvenc")) {
        return ScriptedProcess.builder()
            .output(new byte[0])
            .exitCode(1)
            .stderr(errorOutput)
            .build();
      }

      return ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    });
  }

  private static ScriptedProcessLauncher launcherFailingNvencWhenResumed(VariantJob job) {
    return launcherOf(Map.of(attemptIdOf(job), ffmpegThatLosesNvenc()));
  }

  // Every other job attempt's FFmpeg runs until it is asked to quit.
  private static ScriptedProcessLauncher launcherOf(Map<UUID, ScriptedProcess> scripted) {
    return new ScriptedProcessLauncher(jobAttemptId ->
        Optional.ofNullable(scripted.get(jobAttemptId))
            .orElseGet(() -> ScriptedProcessLauncher.runningProcessBuilder().build()));
  }

  // NVENC fails inside the first box once the test resumes the process.
  private static ScriptedProcess ffmpegThatLosesNvenc() {
    return ScriptedProcess.builder()
        .output(new byte[1])
        .pauseAfter(0)
        .exitCode(1)
        .stderr(DEVICE_LOST)
        .build();
  }

  private static ScriptedProcess ffmpegThatExitsWhenTold() {
    return ScriptedProcessLauncher.runningProcessBuilder()
        .exitTiming(ExitTiming.WHEN_TEST_EXITS)
        .build();
  }

  // The first NVENC encode fails with the error output, and every later encode succeeds.
  private static ScriptedProcessLauncher launcherFailingNvencOnceWith(String errorOutput) {
    var failed = new AtomicBoolean();
    return ScriptedProcessLauncher.forCommands((command, _) -> {
      if (command.contains("h264_nvenc") && failed.compareAndSet(false, true)) {
        return ScriptedProcess.builder()
            .output(new byte[0])
            .exitCode(1)
            .stderr(errorOutput)
            .build();
      }

      return ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    });
  }

  private static UUID attemptIdOf(VariantJob job) {
    return fromProto(job.getJobAttemptId());
  }

  private static VariantJob encodeJob() {
    return variantJobBuilder(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE)
        .setJobAttemptId(toProto(UUID.randomUUID()))
        .build();
  }

  private static VideoEncoderBackend backend(String encoder, EncoderKind kind) {
    return VideoEncoderBackend.newBuilder()
        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264)
        .setEncoder(encoder)
        .setKind(kind)
        .build();
  }

  private static VideoEncoderBackend started(
      ScriptedWorkerRuntime.Connection connection, VariantJob job) {
    return connection.events().stream()
        .filter(EstablishWorkerSessionRequest::hasJobAttemptStarted)
        .map(EstablishWorkerSessionRequest::getJobAttemptStarted)
        .filter(started -> started.getJobAttemptId().equals(job.getJobAttemptId()))
        .findFirst()
        .orElseThrow()
        .getEncoderBackend();
  }

  private static EstablishWorkerSessionRequest event(
      ScriptedWorkerRuntime.Connection connection, EventCase eventCase) {
    return connection.events().stream()
        .filter(event -> event.getEventCase() == eventCase)
        .findFirst()
        .orElseThrow();
  }

  private static List<String> lastEncodersChange(ScriptedWorkerRuntime.Connection connection) {
    return connection.events().stream()
        .filter(EstablishWorkerSessionRequest::hasVideoEncodersChanged)
        .reduce((_, later) -> later)
        .orElseThrow()
        .getVideoEncodersChanged()
        .getVideoEncodersList()
        .stream()
        .map(encoder -> encoder.getBackend().getEncoder())
        .toList();
  }

  private static List<EventCase> eventsOf(ScriptedWorkerRuntime.Connection connection) {
    return connection.events().stream()
        .map(EstablishWorkerSessionRequest::getEventCase)
        .filter(eventCase ->
            eventCase != EventCase.REGISTRATION
                && eventCase != EventCase.PROBE_CAPACITY_CHANGED
                && eventCase != EventCase.JOB_ATTEMPT_PROGRESS)
        .toList();
  }

  private static void awaitEvents(
      ScriptedWorkerRuntime.Connection connection, EventCase... expected) {
    await()
        .atMost(EVENT_LIMIT)
        .untilAsserted(() -> assertThat(eventsOf(connection)).containsExactly(expected));
  }

  private static void awaitEventCount(
      ScriptedWorkerRuntime.Connection connection, EventCase eventCase, int count) {
    await()
        .atMost(EVENT_LIMIT)
        .untilAsserted(() ->
            assertThat(eventsOf(connection).stream().filter(eventCase::equals))
                .hasSizeGreaterThanOrEqualTo(count));
  }

  /** What takes a job attempt from the worker before the worker has settled its failure. */
  private enum Claim {
    A_START_NEEDS_ITS_ROOM {
      @Override
      void of(VariantJob failed, ScriptedWorkerRuntime runtime) {
        startThatMayStopALeftVariant(runtime.connection(FIRST_INSTANCE), encodeJob());
      }
    },
    THE_SERVER_STOPS_IT {
      @Override
      void of(VariantJob failed, ScriptedWorkerRuntime runtime) {
        stopVariant(runtime.connection(SECOND_INSTANCE), failed);
      }
    };

    abstract void of(VariantJob failed, ScriptedWorkerRuntime runtime);
  }

  // An FFmpeg run that has already exited with the exit code after writing the standard output.
  private static final class FinishedFfmpeg extends Process {

    private final InputStream standardOutput;
    private final int exitCode;

    private FinishedFfmpeg(String standardOutput, int exitCode) {
      this.standardOutput =
          new ByteArrayInputStream(standardOutput.getBytes(StandardCharsets.UTF_8));
      this.exitCode = exitCode;
    }

    @Override
    public OutputStream getOutputStream() {
      return OutputStream.nullOutputStream();
    }

    @Override
    public InputStream getInputStream() {
      return standardOutput;
    }

    @Override
    public InputStream getErrorStream() {
      return InputStream.nullInputStream();
    }

    @Override
    public int waitFor() {
      return exitCode;
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) {
      return true;
    }

    @Override
    public int exitValue() {
      return exitCode;
    }

    @Override
    public boolean isAlive() {
      return false;
    }

    @Override
    public void destroy() {
      // It has already exited.
    }
  }
}
