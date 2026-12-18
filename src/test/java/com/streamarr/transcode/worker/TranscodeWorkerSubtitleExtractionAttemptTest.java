package com.streamarr.transcode.worker;

import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.serverInstance;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.cancelExtraction;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.extractionRequestBuilder;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.startExtraction;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.streamTrack;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.subtitleExtractor;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.subtitleLimits;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionAttemptResult;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionFailure;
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
import io.grpc.Status;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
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
  @DisplayName(
      "Should stop the extraction and send one event without a report call when the server cancels"
          + " a running attempt")
  void shouldStopTheExtractionAndSendOneEventWithoutAReportCallWhenTheServerCancelsARunningAttempt()
      throws Exception {
    var request = request();
    var parked = parkedFfprobe();

    try (var worker = worker(parking(request, parked))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.deliver(startExtraction(targetOf(connection), request));
      parked.awaitStarted(UNTIL_THE_TIMEOUT);

      connection.deliver(cancelExtraction(targetOf(connection), attemptIdOf(request)));

      assertThat(connection.awaitSubtitleAttemptsEndedWithoutReport(1))
          .containsExactly(attemptIdOf(request));
      assertThat(parked.isAlive()).as("the cancel stopped ffprobe").isFalse();
      connection.awaitSubtitleAttemptThreads();
      assertThat(connection.subtitleReportCalls()).isEmpty();
      assertThat(connection.subtitleAttemptsEndedWithoutReport()).hasSize(1);
    } finally {
      parked.finish();
    }
  }

  @Test
  @DisplayName(
      "Should end the open report call and send one event when the server cancels an attempt whose"
          + " report awaits its answer")
  void shouldEndTheOpenReportCallAndSendOneEventWhenTheServerCancelsAnAttemptWhoseReportAwaitsIt()
      throws Exception {
    var request = request();

    try (var worker = worker(tools().launcher())) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.withholdSubtitleReportAnswers();
      connection.deliver(startExtraction(targetOf(connection), request));
      var call = connection.awaitSubtitleReportCalls(1).getFirst();
      call.awaitSentWhole();

      connection.deliver(cancelExtraction(targetOf(connection), attemptIdOf(request)));

      assertThat(call.endsCancelled()).isTrue();
      assertThat(connection.awaitSubtitleAttemptsEndedWithoutReport(1))
          .containsExactly(attemptIdOf(request));
      connection.awaitSubtitleAttemptThreads();
      assertThat(connection.subtitleReportCalls()).containsExactly(call);
      assertThat(connection.subtitleAttemptsEndedWithoutReport()).hasSize(1);
    }
  }

  @ParameterizedTest(name = "an attempt that {0}")
  @EnumSource(EndedAttempt.class)
  @DisplayName("Should send one event when the server cancels an attempt that no longer runs")
  void shouldSendOneEventWhenTheServerCancelsAnAttemptThatNoLongerRuns(EndedAttempt attempt)
      throws Exception {
    var request = request();

    try (var worker = worker(tools().launcher())) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      attempt.end(connection, request);

      connection.deliver(cancelExtraction(targetOf(connection), attemptIdOf(request)));

      assertThat(connection.awaitSubtitleAttemptsEndedWithoutReport(1))
          .containsExactly(attemptIdOf(request));
      connection.awaitSubtitleAttemptThreads();
      assertThat(connection.subtitleAttemptsEndedWithoutReport()).hasSize(1);
    }
  }

  // The server ends an attempt's open report call before it sends the cancel, so the cancel can
  // arrive while the attempt sends the event that the call's end calls for.
  @Test
  @DisplayName("Should send one event when a cancel arrives while the attempt sends its event")
  void shouldSendOneEventWhenACancelArrivesWhileTheAttemptSendsItsEvent() throws Exception {
    var request = request();

    try (var worker = worker(tools().launcher())) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.withholdSubtitleReportAnswers();
      connection.deliverWhenTheWorkerSends(
          EstablishWorkerSessionRequest::hasSubtitleExtractionAttemptEndedWithoutReport,
          cancelExtraction(targetOf(connection), attemptIdOf(request)));
      connection.deliver(startExtraction(targetOf(connection), request));
      var call = connection.awaitSubtitleReportCalls(1).getFirst();
      call.awaitSentWhole();

      call.failWith(Status.CANCELLED);

      connection.awaitSubtitleAttemptThreads();
      assertThat(connection.subtitleAttemptsEndedWithoutReport())
          .containsExactly(attemptIdOf(request));
    }
  }

  @ParameterizedTest(name = "a report call that {0}")
  @EnumSource(EndWithoutAnswer.class)
  @DisplayName(
      "Should send one event and open no second report call when the report call ends without the"
          + " server's answer")
  void shouldSendOneEventAndOpenNoSecondReportCallWhenTheReportCallEndsWithoutTheServersAnswer(
      EndWithoutAnswer end) throws Exception {
    var request = request();
    var configuration = end.bounds.apply(configurationBuilder()).build();

    try (var worker = worker(configuration, tools().launcher())) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      end.preparation.accept(connection);
      connection.deliver(startExtraction(targetOf(connection), request));
      end.ending.end(connection.awaitSubtitleReportCalls(1).getFirst());

      assertThat(connection.awaitSubtitleAttemptsEndedWithoutReport(1))
          .containsExactly(attemptIdOf(request));
      connection.awaitSubtitleAttemptThreads();
      assertThat(connection.subtitleReportCalls()).hasSize(1);
      assertThat(connection.subtitleAttemptsEndedWithoutReport()).hasSize(1);
    }
  }

  @Test
  @DisplayName("Should send no event when the server answers the report call")
  void shouldSendNoEventWhenTheServerAnswersTheReportCall() throws Exception {
    var request = request();

    try (var worker = worker(tools().launcher())) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.deliver(startExtraction(targetOf(connection), request));
      connection.awaitAnsweredSubtitleReportCall();

      connection.awaitSubtitleAttemptThreads();

      assertThat(connection.subtitleAttemptsEndedWithoutReport()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should advertise subtitle extraction versions 1, 2 and 3 and the worker's capacity when the"
          + " worker registers")
  void shouldAdvertiseSubtitleExtractionVersions1To3AndTheWorkersCapacityWhenTheWorkerRegisters()
      throws Exception {
    try (var worker =
        worker(configurationBuilder().subtitleExtractionCapacity(3).build(), tools().launcher())) {
      worker.start("localhost", 1);

      var registration = runtime.connection().registration();

      assertThat(registration.getCapabilities().getSubtitleExtractionVersionsList())
          .containsExactly(1, 2, 3);
      assertThat(registration.getSubtitleExtractionCapacity()).isEqualTo(3);
    }
  }

  @Test
  @DisplayName(
      "Should refuse an attempt as having no free capacity when every unit runs an extraction")
  void shouldRefuseAnAttemptAsHavingNoFreeCapacityWhenEveryUnitRunsAnExtraction() throws Exception {
    var running = request();
    var refused = request();
    var parked = parkedFfprobe();

    try (var worker =
        worker(
            configurationBuilder().subtitleExtractionCapacity(1).build(),
            parking(running, parked))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.deliver(startExtraction(targetOf(connection), running));
      parked.awaitStarted(UNTIL_THE_TIMEOUT);

      connection.deliver(startExtraction(targetOf(connection), refused));

      var refusal = answered(connection.awaitSubtitleReportCalls(1).getFirst());
      assertThat(refusal.metadata().getSubtitleExtractionAttemptId())
          .isEqualTo(attemptIdOf(refused));
      assertThat(refusal.documents()).isEmpty();
      assertThat(refusal.result())
          .isEqualTo(
              SubtitleExtractionAttemptResult.newBuilder()
                  .setFailure(
                      SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_NO_FREE_CAPACITY)
                  .build());
      parked.finish();
      assertExtracted(answered(connection.awaitSubtitleReportCalls(2).getLast()));
    } finally {
      parked.finish();
    }
  }

  @Test
  @DisplayName(
      "Should refuse an attempt from another worker session as having no free capacity when every"
          + " unit runs an extraction")
  void shouldRefuseAnAttemptFromAnotherWorkerSessionAsHavingNoFreeCapacityWhenEveryUnitIsInUse()
      throws Exception {
    var running = request();
    var refused = request();
    var parked = parkedFfprobe();
    runtime.resolveTo(serverInstance(1), serverInstance(2));

    try (var worker =
        worker(
            configurationBuilder().subtitleExtractionCapacity(1).build(),
            parking(running, parked))) {
      worker.start("localhost", 1);
      var first = runtime.connection(serverInstance(1));
      var second = runtime.connection(serverInstance(2));
      first.deliver(startExtraction(targetOf(first), running));
      parked.awaitStarted(UNTIL_THE_TIMEOUT);

      second.deliver(startExtraction(targetOf(second), refused));

      var refusal = answered(second.awaitSubtitleReportCalls(1).getFirst());
      assertThat(refusal.metadata().getSubtitleExtractionAttemptId())
          .isEqualTo(attemptIdOf(refused));
      assertThat(refusal.result())
          .isEqualTo(
              SubtitleExtractionAttemptResult.newBuilder()
                  .setFailure(
                      SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_NO_FREE_CAPACITY)
                  .build());
      parked.finish();
      assertExtracted(answered(first.awaitSubtitleReportCalls(1).getFirst()));
    } finally {
      parked.finish();
    }
  }

  // The server counts the attempt until its report call ends, so the worker's count never exceeds
  // the server's when the unit frees once the extraction ends.
  @Test
  @DisplayName(
      "Should extract a new attempt on the only unit when an earlier attempt's report awaits its"
          + " answer")
  void shouldExtractANewAttemptOnTheOnlyUnitWhenAnEarlierAttemptsReportAwaitsItsAnswer()
      throws Exception {
    var earlier = request();
    var later = request();

    try (var worker =
        worker(configurationBuilder().subtitleExtractionCapacity(1).build(), tools().launcher())) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.withholdSubtitleReportAnswers();
      connection.deliver(startExtraction(targetOf(connection), earlier));
      connection.awaitSubtitleReportCalls(1).getFirst().awaitSentWhole();

      connection.deliver(startExtraction(targetOf(connection), later));
      var laterCall = connection.awaitSubtitleReportCalls(2).getLast();
      laterCall.awaitSentWhole();
      connection.releaseSubtitleReportAnswers();

      var report = answered(laterCall);
      assertThat(report.metadata().getSubtitleExtractionAttemptId()).isEqualTo(attemptIdOf(later));
      assertExtracted(report);
    }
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

  @ParameterizedTest(name = "the cancel targets {0}")
  @MethodSource("otherTargets")
  @DisplayName(
      "Should ignore a cancel command when it targets another worker or another boot of this"
          + " worker")
  void shouldIgnoreACancelCommandWhenItTargetsAnotherWorkerOrAnotherBootOfThisWorker(
      Consumer<WorkerIdentity.Builder> retarget) throws Exception {
    var request = request();
    var parked = parkedFfprobe();

    try (var worker = worker(parking(request, parked))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.deliver(startExtraction(targetOf(connection), request));
      parked.awaitStarted(UNTIL_THE_TIMEOUT);
      var target = targetOf(connection).toBuilder();
      retarget.accept(target);

      connection.deliver(cancelExtraction(target.build(), attemptIdOf(request)));
      parked.finish();

      assertExtracted(answered(connection.awaitSubtitleReportCalls(1).getFirst()));
      connection.awaitSubtitleAttemptThreads();
      assertThat(connection.subtitleAttemptsEndedWithoutReport()).isEmpty();
    } finally {
      parked.finish();
    }
  }

  @ParameterizedTest(name = "the worker session {0}")
  @EnumSource(SessionEnd.class)
  @DisplayName(
      "Should stop the extraction and send neither a report nor an event when the worker session"
          + " ends")
  void shouldStopTheExtractionAndSendNeitherAReportNorAnEventWhenTheWorkerSessionEnds(
      SessionEnd end) throws Exception {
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
      assertThat(connection.subtitleAttemptsEndedWithoutReport()).isEmpty();
    } finally {
      parked.finish();
    }
  }

  @ParameterizedTest(name = "the worker session {0}")
  @EnumSource(SessionEnd.class)
  @DisplayName(
      "Should end the open report call and send no event when the worker session ends while the"
          + " report awaits its answer")
  void shouldEndTheOpenReportCallAndSendNoEventWhenTheWorkerSessionEndsWhileTheReportAwaitsIt(
      SessionEnd end) throws Exception {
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
      assertThat(connection.subtitleAttemptsEndedWithoutReport()).isEmpty();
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
      assertThat(connection.subtitleAttemptsEndedWithoutReport()).isEmpty();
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
      assertThat(connection.subtitleAttemptsEndedWithoutReport()).isEmpty();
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
      assertThat(closed.subtitleAttemptsEndedWithoutReport()).isEmpty();
      assertThat(next.subtitleAttemptsEndedWithoutReport()).isEmpty();
    }
  }

  private static Stream<Named<SubtitleExtractionRequest.Builder>> attemptsThatHaveYetToRun() {
    return Stream.of(
        Named.of("an extraction", request()), Named.of("a refused request", refusedRequest()));
  }

  // Refused without any process, so its attempt goes straight to its report call.
  private static SubtitleExtractionRequest.Builder refusedRequest() {
    return request().setSubtitleExtractionVersion(4);
  }

  @Test
  @DisplayName(
      "Should send no event on a later worker session when an attempt ends after its worker"
          + " session was replaced")
  void shouldSendNoEventOnALaterWorkerSessionWhenAnAttemptEndsAfterItsSessionWasReplaced()
      throws Exception {
    var request = request();
    var launching = new CompletableFuture<Void>();
    var release = new CompletableFuture<Void>();
    var scripted = tools().launcher();
    // Holds the attempt's thread until the session that replaces its own has started. The wait
    // ignores the interrupt with which the session's end stops the extraction.
    ProcessLauncher held =
        (command, attemptId) -> {
          launching.complete(null);
          release.join();
          return scripted.launch(command, attemptId);
        };

    try (var worker = worker(held);
        var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        worker.start("localhost", 1);
        var old = runtime.connection();
        old.deliver(startExtraction(targetOf(old), request));
        launching.get();
        var closing = CompletableFuture.runAsync(worker::close, tasks);
        worker.awaitDisconnection();

        worker.start("localhost", 1);
        var replacement = runtime.connection();
        release.complete(null);
        closing.get();

        assertThat(old.subtitleAttemptsEndedWithoutReport()).isEmpty();
        assertThat(replacement.subtitleAttemptsEndedWithoutReport()).isEmpty();
      } finally {
        release.complete(null);
      }
    }
  }

  static Stream<Named<Consumer<WorkerIdentity.Builder>>> otherTargets() {
    return TranscodeWorkerSubtitleExtractionTest.otherTargets();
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
  private enum EndedAttempt {
    THE_WORKER_NEVER_STARTED((_, _) -> {}),
    THE_SERVER_HAS_ANSWERED((connection, request) -> {
      connection.deliver(startExtraction(targetOf(connection), request));
      connection.awaitAnsweredSubtitleReportCall();
      connection.awaitSubtitleAttemptThreads();
    });

    private final Ending ending;

    void end(Connection connection, SubtitleExtractionRequest.Builder request) throws Exception {
      ending.end(connection, request);
    }

    @FunctionalInterface
    private interface Ending {
      void end(Connection connection, SubtitleExtractionRequest.Builder request) throws Exception;
    }
  }

  @RequiredArgsConstructor
  private enum EndWithoutAnswer {
    IS_REFUSED_WITH_INVALID_ARGUMENT(
        UnaryOperator.identity(),
        connection -> connection.refuseNextSubtitleReport(Status.INVALID_ARGUMENT),
        _ -> {}),
    IS_REFUSED_WITH_RESOURCE_EXHAUSTED(
        UnaryOperator.identity(),
        connection -> connection.refuseNextSubtitleReport(Status.RESOURCE_EXHAUSTED),
        _ -> {}),
    LOSES_ITS_TRANSPORT_BEFORE_THE_ANSWER(
        UnaryOperator.identity(),
        Connection::withholdSubtitleReportAnswers,
        call -> {
          call.awaitSentWhole();
          call.failWith(Status.UNAVAILABLE);
        }),
    ENDS_WITH_A_STATUS_BUT_OK_AFTER_THE_ANSWER(
        UnaryOperator.identity(), Connection::failSubtitleReportCallsAfterTheirAnswers, _ -> {}),
    IS_ANSWERED_WITH_ANOTHER_LENGTH(
        UnaryOperator.identity(),
        Connection::withholdSubtitleReportAnswers,
        call -> {
          call.awaitSentWhole();
          call.answerWithAcceptedLength(call.content().length - 1L);
        }),
    IS_NOT_ANSWERED_WITHIN_THE_UPLOAD_DEADLINE(
        configuration -> configuration.uploadDeadline(Duration.ofMillis(200)),
        Connection::withholdSubtitleReportAnswers,
        _ -> {});

    private final UnaryOperator<TranscodeWorkerConfiguration.TranscodeWorkerConfigurationBuilder>
        bounds;
    private final Consumer<Connection> preparation;
    private final Ending ending;

    @FunctionalInterface
    private interface Ending {
      void end(SubtitleReportCall call) throws Exception;
    }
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
