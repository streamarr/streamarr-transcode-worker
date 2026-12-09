package com.streamarr.transcode.worker;

import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.extractionRequestBuilder;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.startExtraction;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.streamTrack;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.subtitleExtractor;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.subtitleLimits;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionRequest;
import build.buf.gen.streamarr.transcode.v1.SubtitleTrackResult;
import build.buf.gen.streamarr.transcode.v1.Uuid;
import build.buf.gen.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools;
import com.streamarr.transcode.worker.support.ControlledProbeProcess;
import com.streamarr.transcode.worker.support.ReceivedSubtitleReport;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime.Connection;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime.SubtitleReportCall;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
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

@Tag("UnitTest")
@DisplayName("Transcode Worker Subtitle Extraction Attempt Tests")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class TranscodeWorkerSubtitleExtractionAttemptTest {

  private static final int WEBVTT = 1;

  private static final String STREAMS =
      """
      {"streams": [
        {"index": 0, "codec_name": "h264", "codec_type": "video"},
        {"index": 1, "codec_name": "webvtt", "codec_type": "subtitle"}
      ]}
      """;

  private static final String ONE_CUE = "WEBVTT\n\n00:01.000 --> 00:02.000\nOne\n";

  // Never completes: a parked ffprobe that never starts fails the test at its timeout.
  private static final CompletableFuture<Void> UNTIL_THE_TIMEOUT = new CompletableFuture<>();

  @TempDir Path root;

  private final ScriptedWorkerRuntime runtime = ScriptedWorkerRuntime.accepting(subtitleLimits());

  @BeforeEach
  void createMediaFile() throws Exception {
    Files.createFile(root.resolve("movie.mkv"));
  }

  @Test
  @DisplayName("Should ignore a second start of an attempt when the attempt runs")
  void shouldIgnoreASecondStartOfAnAttemptWhenTheAttemptRuns() throws Exception {
    var request = request();
    var parked = parkedFfprobe();

    try (var worker = worker(parking(request, parked))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.deliver(startExtraction(targetOf(connection), request));
      parked.awaitStarted(UNTIL_THE_TIMEOUT);

      connection.deliver(startExtraction(targetOf(connection), request));
      parked.finish();

      assertExtracted(answered(connection.awaitSubtitleReportCalls(1).getFirst()));
      worker.close();
      assertThat(connection.subtitleReportCalls()).hasSize(1);
    } finally {
      parked.finish();
    }
  }

  @ParameterizedTest(name = "the worker session {0}")
  @EnumSource(SessionEnd.class)
  @DisplayName("Should stop the extraction and send no report when the worker session ends")
  void shouldStopTheExtractionAndSendNoReportWhenTheWorkerSessionEnds(SessionEnd end)
      throws Exception {
    var request = request();
    var parked = parkedFfprobe();

    try (var worker = worker(parking(request, parked))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.deliver(startExtraction(targetOf(connection), request));
      parked.awaitStarted(UNTIL_THE_TIMEOUT);

      end.end(connection, worker);
      worker.close();

      assertThat(parked.isAlive()).as("the session's end stopped ffprobe").isFalse();
      assertThat(connection.subtitleReportCalls()).isEmpty();
    } finally {
      parked.finish();
    }
  }

  @ParameterizedTest(name = "the worker session {0}")
  @EnumSource(SessionEnd.class)
  @DisplayName(
      "Should end the open report call when the worker session ends while the report awaits its"
          + " answer")
  void shouldEndTheOpenReportCallWhenTheWorkerSessionEndsWhileTheReportAwaitsIt(SessionEnd end)
      throws Exception {
    var request = request();

    try (var worker = worker(tools().launcher())) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.withholdSubtitleReportAnswers();
      connection.deliver(startExtraction(targetOf(connection), request));
      var call = connection.awaitSubtitleReportCalls(1).getFirst();
      call.awaitSentWhole();

      end.end(connection, worker);
      worker.close();

      assertThat(call.endsCancelled()).isTrue();
    }
  }

  @ParameterizedTest(name = "the worker session {0}")
  @EnumSource(SessionEnd.class)
  @DisplayName(
      "Should start no extraction when a start command arrives after its worker session ended")
  void shouldStartNoExtractionWhenAStartCommandArrivesAfterItsWorkerSessionEnded(SessionEnd end)
      throws Exception {
    var launches = new AtomicInteger();

    try (var worker = worker(counting(launches))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      end.end(connection, worker);

      connection.deliver(startExtraction(targetOf(connection), request()));

      worker.close();
      assertThat(launches).as("ffprobe and FFmpeg launches").hasValue(0);
      assertThat(connection.subtitleReportCalls()).isEmpty();
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("attemptsThatHaveYetToRun")
  @DisplayName(
      "Should launch no process and send no report when the worker session is lost before the"
          + " attempt runs")
  void shouldLaunchNoProcessAndSendNoReportWhenTheWorkerSessionIsLostBeforeTheAttemptRuns(
      SubtitleExtractionRequest.Builder request) throws Exception {
    var launches = new AtomicInteger();

    try (var worker = worker(counting(launches))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.holdSubtitleAttemptThreads();
      connection.deliver(startExtraction(targetOf(connection), request));

      connection.fail("The control plane went away");
      connection.releaseSubtitleAttemptThreads();
      worker.close();

      assertThat(launches).as("ffprobe and FFmpeg launches").hasValue(0);
      assertThat(connection.subtitleReportCalls()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should send no report to either worker session when the attempt's session is replaced"
          + " before the attempt runs")
  void shouldSendNoReportToEitherWorkerSessionWhenTheAttemptsSessionIsReplacedBeforeTheAttemptRuns()
      throws Exception {
    try (var worker = worker(tools().launcher());
        var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
      worker.start("localhost", 1);
      var closed = runtime.connection();
      closed.holdSubtitleAttemptThreads();
      closed.deliver(startExtraction(targetOf(closed), refusedRequest()));
      var closing = CompletableFuture.runAsync(worker::close, tasks);
      worker.awaitDisconnection();

      worker.start("localhost", 1);
      var next = runtime.connection();
      closed.releaseSubtitleAttemptThreads();
      closing.get();

      assertThat(closed.subtitleReportCalls()).isEmpty();
      assertThat(next.subtitleReportCalls()).isEmpty();
    }
  }

  private static Stream<Named<SubtitleExtractionRequest.Builder>> attemptsThatHaveYetToRun() {
    return Stream.of(
        Named.of("an extraction", request()), Named.of("a refused request", refusedRequest()));
  }

  // Refused without any process, so its attempt goes straight to its report call.
  private static SubtitleExtractionRequest.Builder refusedRequest() {
    return request().setSubtitleExtractionVersion(2);
  }

  private static SubtitleExtractionRequest.Builder request() {
    return extractionRequestBuilder().addTracks(streamTrack(WEBVTT));
  }

  private static Uuid attemptIdOf(SubtitleExtractionRequest.Builder request) {
    return request.getSubtitleExtractionAttemptId();
  }

  private static WorkerIdentity targetOf(Connection connection) {
    return connection.registration().getWorker();
  }

  private static ScriptedSubtitleTools tools() {
    return new ScriptedSubtitleTools().probing(STREAMS).document(WEBVTT, ONE_CUE.getBytes(UTF_8));
  }

  // An ffprobe that lists the media file's streams once the test finishes it.
  private static ControlledProbeProcess parkedFfprobe() {
    return ControlledProbeProcess.builder().stdout(STREAMS).running(true).build();
  }

  private static ProcessLauncher counting(AtomicInteger launches) {
    var scripted = tools().launcher();
    return (command, attemptId) -> {
      launches.incrementAndGet();
      return scripted.launch(command, attemptId);
    };
  }

  // The attempt's first ffprobe is the parked process; every other run is scripted.
  private static ProcessLauncher parking(
      SubtitleExtractionRequest.Builder request, ControlledProbeProcess parked) {
    var attemptId = fromProto(attemptIdOf(request));
    var scripted = tools().launcher();
    var launched = new AtomicBoolean();
    return (command, launchedFor) ->
        launchedFor.equals(attemptId)
                && command.contains(ScriptedSubtitleTools.FFPROBE)
                && launched.compareAndSet(false, true)
            ? parked
            : scripted.launch(command, launchedFor);
  }

  private TranscodeWorkerConfiguration.TranscodeWorkerConfigurationBuilder configurationBuilder() {
    return workerConfigurationBuilder()
        .availableSlots(2)
        .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, root));
  }

  private TranscodeWorker worker(ProcessLauncher launcher) {
    return worker(configurationBuilder().build(), launcher);
  }

  private TranscodeWorker worker(
      TranscodeWorkerConfiguration configuration, ProcessLauncher launcher) {
    return workerBuilder(root)
        .configuration(configuration)
        .subtitleExtractor(subtitleExtractor(launcher))
        .runtime(runtime)
        .build();
  }

  private static ReceivedSubtitleReport answered(SubtitleReportCall call) {
    assertThat(call.endsCancelled()).as("the server answered the report call").isFalse();
    return call.report();
  }

  private static void assertExtracted(ReceivedSubtitleReport report) {
    assertThat(report.result().getTracks().getTracksList())
        .extracting(SubtitleTrackResult::hasExtracted)
        .containsExactly(true);
  }

  @RequiredArgsConstructor
  private enum SessionEnd {
    IS_LOST((connection, _) -> connection.fail("The control plane went away")),
    CLOSES_WITH_THE_WORKER((_, worker) -> worker.close());

    private final BiConsumer<Connection, TranscodeWorker> ending;

    void end(Connection connection, TranscodeWorker worker) {
      ending.accept(connection, worker);
    }
  }
}
