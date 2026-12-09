package com.streamarr.transcode.worker;

import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engine;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engineBuilderWhoseFfmpegLacksTheDecoders;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.startVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import build.buf.gen.streamarr.transcode.v1.BurnedInSubtitle;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest.EventCase;
import build.buf.gen.streamarr.transcode.v1.ImageSubtitleFormat;
import build.buf.gen.streamarr.transcode.v1.JobAttemptFailure;
import build.buf.gen.streamarr.transcode.v1.SubtitleDecision;
import build.buf.gen.streamarr.transcode.v1.SubtitleMode;
import build.buf.gen.streamarr.transcode.v1.TranscodeMode;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.engine.FfmpegTranscodeEngine;
import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.fixtures.RemoteWorkerFixtures;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Registers a worker and runs jobs that burn in an image subtitle (streamarr/streamarr-server#506,
 * ADR 0097) through it, and reads the formats it advertises, the FFmpeg command it launches, or the
 * failure it reports for a job that the contract forbids.
 */
@Tag("UnitTest")
@DisplayName("Transcode Worker Subtitle Burn-In Tests")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class TranscodeWorkerSubtitleBurnInTest {

  private static final Duration EVENT_LIMIT = Duration.ofSeconds(10);
  private static final int SUBTITLE_STREAM = 3;

  @TempDir Path tempDir;

  private final ScriptedWorkerRuntime runtime = new ScriptedWorkerRuntime();

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(tempDir.resolve("movie.mkv"), "media");
  }

  @Test
  @DisplayName(
      "Should advertise PGS, VobSub and DVB burn-in when its FFmpeg passes the burn-in tests and"
          + " lists every decoder")
  void shouldAdvertisePgsVobSubAndDvbBurnInWhenItsFfmpegPassesTheBurnInTests() throws Exception {
    var launcher = ScriptedProcessLauncher.running();

    try (var worker = worker(engine(launcher))) {
      worker.start("localhost", 1);

      assertThat(advertisedFormats())
          .containsExactlyInAnyOrder(
              ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS,
              ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_VOBSUB,
              ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_DVB);
    }
  }

  @ParameterizedTest(name = "an FFmpeg without {0}")
  @MethodSource("missingDecoders")
  @DisplayName("Should advertise burn-in only for the formats that its FFmpeg decodes")
  void shouldAdvertiseBurnInOnlyForTheFormatsThatItsFfmpegDecodes(
      Set<String> missingDecoders, List<ImageSubtitleFormat> advertised) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var engine = engineBuilderWhoseFfmpegLacksTheDecoders(launcher, missingDecoders).build();

    try (var worker = worker(engine)) {
      worker.start("localhost", 1);

      assertThat(advertisedFormats()).containsExactlyInAnyOrderElementsOf(advertised);
    }
  }

  static Stream<Arguments> missingDecoders() {
    return Stream.of(
        Arguments.of(
            Set.of("pgssub"),
            List.of(
                ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_VOBSUB,
                ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_DVB)),
        Arguments.of(Set.of("pgssub", "dvdsub", "dvbsub"), List.of()));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = ImageSubtitleFormat.class,
      names = {
        "IMAGE_SUBTITLE_FORMAT_PGS",
        "IMAGE_SUBTITLE_FORMAT_VOBSUB",
        "IMAGE_SUBTITLE_FORMAT_DVB"
      })
  @DisplayName(
      "Should draw the named stream of a second input of the source on the encode's pictures when a"
          + " job burns in a subtitle")
  void shouldDrawTheNamedStreamOfASecondInputOnTheEncodesPicturesWhenAJobBurnsInASubtitle(
      ImageSubtitleFormat format) throws Exception {
    var job = burnInJob(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getBurnedInSubtitleBuilder().setFormat(format);

    var command = commandOf(job);

    var source = tempDir.resolve("movie.mkv").toString();
    assertThat(command).containsSubsequence("-i", source, "-isync", "0", "-i", source);
    assertThat(command).containsSubsequence("-map", "[burned_video]").doesNotContain("-vf");
    assertThat(command.get(command.indexOf("-filter_complex") + 1))
        .contains("[1:" + SUBTITLE_STREAM + "]")
        .endsWith("[burned_video]");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("forbiddenBurnIns")
  @DisplayName(
      "Should refuse the job as an invalid specification when it burns in a subtitle in a way that"
          + " the contract forbids")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenItBurnsInASubtitleInAForbiddenWay(
      String burnIn, VariantJob.Builder job) throws Exception {
    assertRefusedAsAnInvalidSpecification(job, RemoteWorkerFixtures::engine);
  }

  static Stream<Arguments> forbiddenBurnIns() {
    var encode = TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE;
    return Stream.of(
        forbidden("no stream", burnInJob(encode), BurnedInSubtitle.Builder::clearStreamIndex),
        forbidden(
            "a stream index past FFmpeg's integer range",
            burnInJob(encode),
            subtitle -> subtitle.setStreamIndex(-1)),
        forbidden(
            "the stream that the job encodes as its video",
            burnInJob(encode),
            subtitle -> subtitle.setStreamIndex(0)),
        forbidden("no format", burnInJob(encode), BurnedInSubtitle.Builder::clearFormat),
        forbidden(
            "a format that this worker's contract does not name",
            burnInJob(encode),
            subtitle -> subtitle.setFormatValue(99)),
        forbidden(
            "a stream copy",
            burnInJob(TranscodeMode.TRANSCODE_MODE_REMUX),
            UnaryOperator.identity()),
        forbidden(
            "a video copy beside an audio encode",
            burnInJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE),
            UnaryOperator.identity()));
  }

  // ADR 0075: the server sends a burn-in only to a worker that advertises its format. A worker that
  // receives another one refuses it rather than fail in FFmpeg.
  @Test
  @DisplayName(
      "Should refuse the job as an invalid specification when it burns in a format that the worker"
          + " does not advertise")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenItBurnsInAFormatTheWorkerDoesNotAdvertise()
      throws Exception {
    assertRefusedAsAnInvalidSpecification(
        burnInJob(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE),
        launcher -> engineBuilderWhoseFfmpegLacksTheDecoders(launcher, Set.of("pgssub")).build());
  }

  // The older subtitle decision names no format, and the worker never burned in for it.
  @Test
  @DisplayName(
      "Should refuse the job as an invalid specification when its subtitle decision asks for"
          + " burn-in without a burned-in subtitle")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenItsSubtitleDecisionAsksForBurnIn()
      throws Exception {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder()
        .setSubtitle(
            SubtitleDecision.newBuilder()
                .setMode(SubtitleMode.SUBTITLE_MODE_BURN_IN)
                .setStreamIndex(SUBTITLE_STREAM));

    assertRefusedAsAnInvalidSpecification(job, RemoteWorkerFixtures::engine);
  }

  private static Arguments forbidden(
      String burnIn, VariantJob.Builder job, UnaryOperator<BurnedInSubtitle.Builder> change) {
    change.apply(job.getDecisionBuilder().getBurnedInSubtitleBuilder());
    return Arguments.of(burnIn, job);
  }

  // A job in the mode that burns the PGS stream after the video and two audio streams into its
  // video.
  private static VariantJob.Builder burnInJob(TranscodeMode mode) {
    var job = variantJobBuilder(mode);
    job.getDecisionBuilder()
        .setBurnedInSubtitle(
            BurnedInSubtitle.newBuilder()
                .setStreamIndex(SUBTITLE_STREAM)
                .setFormat(ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS));
    return job;
  }

  private List<ImageSubtitleFormat> advertisedFormats() {
    return runtime.connection().registration().getCapabilities().getBurnInSubtitleFormatsList();
  }

  private void assertRefusedAsAnInvalidSpecification(
      VariantJob.Builder job, Function<ProcessLauncher, FfmpegTranscodeEngine> engine)
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();

    try (var worker = worker(engine.apply(launcher))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(
              connection.events().stream()
                  .filter(EstablishWorkerSessionRequest::hasJobAttemptFailed)
                  .findFirst()
                  .orElseThrow()
                  .getJobAttemptFailed()
                  .getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
      assertThat(launcher.hasLaunchedAny()).isFalse();
    }
  }

  private List<String> commandOf(VariantJob.Builder job) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var built = job.build();

    try (var worker = worker(engine(launcher))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, built);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED);
      return launcher.command(fromProto(built.getJobAttemptId()));
    }
  }

  private TranscodeWorker worker(FfmpegTranscodeEngine engine) {
    return workerBuilder(tempDir).runtime(runtime).engine(engine).build();
  }

  private static void awaitEvents(
      ScriptedWorkerRuntime.Connection connection, EventCase... expected) {
    await()
        .atMost(EVENT_LIMIT)
        .untilAsserted(
            () ->
                assertThat(
                        connection.events().stream()
                            .map(EstablishWorkerSessionRequest::getEventCase)
                            .filter(
                                eventCase ->
                                    eventCase != EventCase.REGISTRATION
                                        && eventCase != EventCase.PROBE_CAPACITY_CHANGED))
                    .containsExactly(expected));
  }
}
