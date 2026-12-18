package com.streamarr.transcode.worker;

import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engine;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.serverInstance;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.startVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.stopVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest.EventCase;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import build.buf.gen.streamarr.transcode.v1.PauseJobAttempts;
import build.buf.gen.streamarr.transcode.v1.ResumePausedJobAttempts;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.WorkerIdentity;
import build.buf.gen.streamarr.transcode.v1.YieldToSeekCommand;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.UnknownFieldSet;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.awaitility.core.ConditionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Transcode Worker Seek Yield Tests")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class TranscodeWorkerSeekYieldTest {

  private static final Duration EVENT_LIMIT = Duration.ofSeconds(10);
  private static final Duration LONG_HOLD = Duration.ofMinutes(5);

  @TempDir Path tempDir;

  private final ScriptedWorkerRuntime runtime = new ScriptedWorkerRuntime();
  private final VariantJob steady = variantJobBuilder().build();
  private final VariantJob otherSteady = variantJobBuilder().build();
  private final VariantJob seek = variantJobBuilder().build();
  private final VariantJob slowStart = variantJobBuilder().build();
  private final CountDownLatch slowLaunchEntered = new CountDownLatch(1);
  private final CountDownLatch slowLaunchReleased = new CountDownLatch(1);
  private final ScriptedProcessLauncher launcher = new ScriptedProcessLauncher(this::launch);
  private final IgnoredCommands ignoredCommands = new IgnoredCommands();
  private final MeterRegistry meters = new SimpleMeterRegistry();

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(tempDir.resolve("movie.mkv"), "media");
    ignoredCommands.bindTo(meters);
  }

  @Test
  @DisplayName(
      "Should pause only the listed job attempts while the seek's first segment is pending and"
          + " resume them when the yield ends")
  void
      shouldPauseOnlyTheListedJobAttemptsWhileTheSeeksFirstSegmentIsPendingAndResumeThemWhenTheYieldEnds()
          throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);

      yieldToSeek(connection, LONG_HOLD, steady, otherSteady);

      promptly().until(() -> pausedAttempts().equals(List.of(steady, otherSteady)));
      resume(connection);
      promptly().until(() -> pausedAttempts().isEmpty());
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should resume a job attempt that a later yield leaves out and keep the one it lists again")
  void shouldResumeAJobAttemptThatALaterYieldLeavesOutAndKeepTheOneItListsAgain() throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      yieldToSeek(connection, LONG_HOLD, steady, otherSteady);
      promptly().until(() -> pausedAttempts().equals(List.of(steady, otherSteady)));

      yieldToSeek(connection, LONG_HOLD, otherSteady);

      promptly().until(() -> pausedAttempts().equals(List.of(otherSteady)));
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should resume a paused job attempt once the hold limit passes when no later yield arrives")
  void shouldResumeAPausedJobAttemptOnceTheHoldLimitPassesWhenNoLaterYieldArrives()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);

      yieldToSeek(connection, Duration.ofMillis(300), steady);

      promptly().until(() -> pausedAttempts().equals(List.of(steady)));
      promptly().until(() -> pausedAttempts().isEmpty());
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should resume a job attempt at its first hold limit when a later yield lists it again while"
          + " it is paused")
  void shouldResumeAJobAttemptAtItsFirstHoldLimitWhenALaterYieldListsItAgainWhileItIsPaused()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      yieldToSeek(connection, Duration.ofMillis(300), steady, otherSteady);
      promptly().until(() -> pausedAttempts().equals(List.of(steady, otherSteady)));

      yieldToSeek(connection, LONG_HOLD, steady, otherSteady);

      promptly().until(() -> pausedAttempts().isEmpty());
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should keep a job attempt that a yield resumed running when a later yield lists it before it"
          + " delivers another media segment")
  void shouldKeepAJobAttemptThatAYieldResumedRunningWhenALaterYieldListsItBeforeItsNextSegment()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      yieldToSeek(connection, LONG_HOLD, steady);
      promptly().until(() -> pausedAttempts().equals(List.of(steady)));
      resume(connection);
      promptly().until(() -> pausedAttempts().isEmpty());

      yieldToSeek(connection, LONG_HOLD, steady, otherSteady);

      promptly().until(() -> pausedAttempts().equals(List.of(otherSteady)));
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should keep a job attempt whose hold limit passed running when a later yield lists it before"
          + " it delivers another media segment")
  void shouldKeepAJobAttemptWhoseHoldLimitPassedRunningWhenALaterYieldListsItBeforeItsNextSegment()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      yieldToSeek(connection, Duration.ofMillis(300), steady);
      promptly().until(() -> pausedAttempts().equals(List.of(steady)));
      promptly().until(() -> pausedAttempts().isEmpty());

      yieldToSeek(connection, LONG_HOLD, steady, otherSteady);

      promptly().until(() -> pausedAttempts().equals(List.of(otherSteady)));
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should leave the paused job attempts alone when a yield arrives on an earlier session's"
          + " connection")
  void shouldLeaveThePausedJobAttemptsAloneWhenAYieldArrivesOnAnEarlierSessionsConnection()
      throws Exception {
    try (var worker = worker()) {
      worker.start("localhost", 1);
      var earlier = runtime.connection();
      worker.close();
      var connection = startThreeAttempts(worker);
      yieldToSeek(connection, LONG_HOLD, steady);
      promptly().until(() -> pausedAttempts().equals(List.of(steady)));

      resume(earlier);

      assertThat(pausedAttempts()).containsExactly(steady);
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should resume a job attempt that another worker session paused when that session ends")
  void shouldResumeAJobAttemptThatAnotherWorkerSessionPausedWhenThatSessionEnds() throws Exception {
    runtime.resolveTo(serverInstance(1), serverInstance(2));

    try (var worker = worker()) {
      worker.start("localhost", 1);
      var pausing = runtime.connection(serverInstance(1));
      var dispatching = runtime.connection(serverInstance(2));
      startThreeAttemptsOn(dispatching);
      yieldToSeek(pausing, LONG_HOLD, steady);
      promptly().until(() -> pausedAttempts().equals(List.of(steady)));

      pausing.fail("the server instance went away");

      promptly().until(() -> pausedAttempts().isEmpty());
      assertThat(eventsOf(dispatching)).doesNotContain(EventCase.JOB_ATTEMPT_STOPPED);
      assertThat(List.of(steady, otherSteady, seek)).allMatch(job -> processOf(job).isAlive());
      exitAll();
    }
  }

  @ParameterizedTest
  @MethodSource("holdLimitsThatAreNotPositive")
  @DisplayName(
      "Should keep the paused job attempts and count the pause when its hold limit is not positive")
  void shouldKeepThePausedJobAttemptsAndCountThePauseWhenItsHoldLimitIsNotPositive(
      Duration holdLimit) throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      yieldToSeek(connection, LONG_HOLD, otherSteady);
      promptly().until(() -> pausedAttempts().equals(List.of(otherSteady)));

      yieldToSeek(connection, holdLimit, steady, otherSteady);

      promptly().until(() -> ignored("hold_limit_not_positive") == 1);
      assertThat(ignoredForAnyReason()).isEqualTo(1);
      assertThat(pausedAttempts()).containsExactly(otherSteady);
      exitAll();
    }
  }

  static Stream<Duration> holdLimitsThatAreNotPositive() {
    return Stream.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofNanos(-1));
  }

  @ParameterizedTest
  @MethodSource("holdLimitsTooLongToSchedule")
  @DisplayName(
      "Should keep the paused job attempts and count the pause when its hold limit is too long to"
          + " schedule")
  void shouldKeepThePausedJobAttemptsAndCountThePauseWhenItsHoldLimitIsTooLongToSchedule(
      Duration holdLimit) throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      yieldToSeek(connection, LONG_HOLD, otherSteady);
      promptly().until(() -> pausedAttempts().equals(List.of(otherSteady)));

      yieldToSeek(connection, holdLimit, steady);

      promptly().until(() -> ignored("hold_limit_too_long") == 1);
      assertThat(ignoredForAnyReason()).isEqualTo(1);
      assertThat(pausedAttempts()).containsExactly(otherSteady);
      exitAll();
    }
  }

  // A release is scheduled in nanoseconds, so a hold limit can be at most what a long counts.
  static Stream<Duration> holdLimitsTooLongToSchedule() {
    return Stream.of(
        Duration.ofNanos(Long.MAX_VALUE).plusNanos(1),
        Duration.ofSeconds(10_000_000_000L),
        Duration.ofSeconds(Long.MAX_VALUE, 999_999_999));
  }

  @Test
  @DisplayName(
      "Should pause a listed job attempt when the hold limit is the longest that the worker can"
          + " schedule")
  void shouldPauseAListedJobAttemptWhenTheHoldLimitIsTheLongestThatTheWorkerCanSchedule()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);

      yieldToSeek(connection, Duration.ofNanos(Long.MAX_VALUE), steady);

      promptly().until(() -> pausedAttempts().equals(List.of(steady)));
      assertThat(ignoredForAnyReason()).isZero();
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should keep the paused job attempts and count the pause when it lists no job attempt")
  void shouldKeepThePausedJobAttemptsAndCountThePauseWhenItListsNoJobAttempt() throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      yieldToSeek(connection, LONG_HOLD, otherSteady);
      promptly().until(() -> pausedAttempts().equals(List.of(otherSteady)));

      yieldToSeek(connection, LONG_HOLD);

      promptly().until(() -> ignored("no_job_attempts") == 1);
      assertThat(ignoredForAnyReason()).isEqualTo(1);
      assertThat(pausedAttempts()).containsExactly(otherSteady);
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should keep the paused job attempts and count the yield when it sets no action, like the old"
          + " yield that resumed every one")
  void shouldKeepThePausedJobAttemptsAndCountTheYieldWhenItSetsNoActionLikeTheOldResumeOfEveryOne()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      yieldToSeek(connection, LONG_HOLD, otherSteady);
      promptly().until(() -> pausedAttempts().equals(List.of(otherSteady)));

      connection.deliver(
          EstablishWorkerSessionResponse.newBuilder()
              .setYieldToSeek(oldResumeOfEveryOne(connection.registration().getWorker()))
              .build());

      promptly().until(() -> ignored("no_action") == 1);
      assertThat(ignoredForAnyReason()).isEqualTo(1);
      assertThat(pausedAttempts()).containsExactly(otherSteady);
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should ignore a listed job attempt that the worker does not run and a yield for another"
          + " worker")
  void shouldIgnoreAListedJobAttemptThatTheWorkerDoesNotRunAndAYieldForAnotherWorker()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      var unknown = variantJobBuilder().build();
      connection.deliver(
          yieldCommand(anotherWorker(connection), LONG_HOLD, List.of(steady, otherSteady, seek)));

      yieldToSeek(connection, LONG_HOLD, unknown, steady);

      promptly().until(() -> pausedAttempts().equals(List.of(steady)));
      assertThat(eventsOf(connection)).containsOnly(EventCase.JOB_ATTEMPT_STARTED).hasSize(3);
      assertThat(meters.get("streamarr.worker.ignored_commands").functionCounters())
          .allSatisfy(counter -> assertThat(counter.count()).isZero());
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should resume a paused job attempt before asking its FFmpeg to quit when the server stops it")
  void shouldResumeAPausedJobAttemptBeforeAskingItsFfmpegToQuitWhenTheServerStopsIt()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      yieldToSeek(connection, LONG_HOLD, steady);
      promptly().until(() -> pausedAttempts().equals(List.of(steady)));

      stopVariant(connection, steady);

      promptly().until(() -> eventsOf(connection).contains(EventCase.JOB_ATTEMPT_STOPPED));
      var stopped = processOf(steady);
      assertThat(stopped.stdinText()).isEqualTo("q");
      assertThat(stopped.quitArrivedWhilePausedBySignal()).isFalse();
      assertThat(stopped.wasTerminated()).isFalse();
      assertThat(stopped.isPausedBySignal()).isFalse();
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should resume a paused job attempt once the hold limit passes when another job attempt's"
          + " start holds the worker")
  void
      shouldResumeAPausedJobAttemptOnceTheHoldLimitPassesWhenAnotherJobAttemptsStartHoldsTheWorker()
          throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      yieldToSeek(connection, Duration.ofSeconds(2), steady);
      promptly().until(() -> pausedAttempts().equals(List.of(steady)));
      var starting = Thread.ofVirtual().start(() -> startVariant(connection, slowStart));
      try {
        assertThat(slowLaunchEntered.await(EVENT_LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

        promptly().until(() -> pausedAttempts().isEmpty());

        assertThat(starting.isAlive()).as("the slow start still holds the worker").isTrue();
      } finally {
        slowLaunchReleased.countDown();
        starting.join();
      }

      processOf(slowStart).exit();
      exitAll();
    }
  }

  private ScriptedProcess launch(UUID jobAttemptId) throws IOException {
    if (jobAttemptId.equals(fromProto(slowStart.getJobAttemptId()))) {
      slowLaunchEntered.countDown();
      awaitSlowLaunchRelease();
    }

    return ScriptedProcessLauncher.runningProcessBuilder().build();
  }

  private void awaitSlowLaunchRelease() throws InterruptedIOException {
    try {
      slowLaunchReleased.await();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("the slow launch was interrupted");
    }
  }

  private TranscodeWorker worker() {
    return workerBuilder(tempDir)
        .configuration(
            workerConfigurationBuilder()
                .availableSlots(4)
                .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, tempDir))
                .build())
        .runtime(runtime)
        .engine(engine(launcher))
        .ignoredCommands(ignoredCommands)
        .build();
  }

  private ScriptedWorkerRuntime.Connection startThreeAttempts(TranscodeWorker worker)
      throws Exception {
    worker.start("localhost", 1);
    var connection = runtime.connection();
    startThreeAttemptsOn(connection);
    return connection;
  }

  private void startThreeAttemptsOn(ScriptedWorkerRuntime.Connection connection) {
    startVariant(connection, steady);
    startVariant(connection, otherSteady);
    startVariant(connection, seek);
    promptly()
        .until(() ->
            eventsOf(connection)
                .equals(
                    List.of(
                        EventCase.JOB_ATTEMPT_STARTED,
                        EventCase.JOB_ATTEMPT_STARTED,
                        EventCase.JOB_ATTEMPT_STARTED)));
  }

  private static void yieldToSeek(
      ScriptedWorkerRuntime.Connection connection, Duration holdLimit, VariantJob... paused) {
    connection.deliver(
        yieldCommand(connection.registration().getWorker(), holdLimit, List.of(paused)));
  }

  private static void resume(ScriptedWorkerRuntime.Connection connection) {
    connection.deliver(
        EstablishWorkerSessionResponse.newBuilder()
            .setYieldToSeek(
                YieldToSeekCommand.newBuilder()
                    .setTarget(connection.registration().getWorker())
                    .setResume(ResumePausedJobAttempts.getDefaultInstance()))
            .build());
  }

  private static EstablishWorkerSessionResponse yieldCommand(
      WorkerIdentity target, Duration holdLimit, List<VariantJob> paused) {
    var pause =
        PauseJobAttempts.newBuilder()
            .addAllJobAttemptIds(paused.stream().map(VariantJob::getJobAttemptId).toList());
    pause.getHoldLimitBuilder().setSeconds(holdLimit.getSeconds()).setNanos(holdLimit.getNano());
    return EstablishWorkerSessionResponse.newBuilder()
        .setYieldToSeek(YieldToSeekCommand.newBuilder().setTarget(target).setPause(pause))
        .build();
  }

  // A yield as the server encoded it before the action, resuming every paused job attempt: an
  // empty list puts nothing on the wire, and the hold limit is field 3. The field is written as
  // unknown bytes so that this test outlives it.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static YieldToSeekCommand oldResumeOfEveryOne(WorkerIdentity target)
      throws InvalidProtocolBufferException {
    var holdLimit =
        com.google.protobuf.Duration.newBuilder().setSeconds(LONG_HOLD.getSeconds()).build();
    var oldFields =
        UnknownFieldSet.newBuilder()
            .addField(
                3,
                UnknownFieldSet.Field.newBuilder()
                    .addLengthDelimited(holdLimit.toByteString())
                    .build())
            .build();
    return YieldToSeekCommand.parseFrom(
        YieldToSeekCommand.newBuilder()
            .setTarget(target)
            .build()
            .toByteString()
            .concat(oldFields.toByteString()));
  }

  private long ignoredForAnyReason() {
    return (long)
        meters.get("streamarr.worker.ignored_commands").functionCounters().stream()
            .mapToDouble(FunctionCounter::count)
            .sum();
  }

  private long ignored(String reason) {
    return (long)
        meters
            .get("streamarr.worker.ignored_commands")
            .tags("command", "yield_to_seek", "reason", reason)
            .functionCounter()
            .count();
  }

  private static WorkerIdentity anotherWorker(ScriptedWorkerRuntime.Connection connection) {
    return connection.registration().getWorker().toBuilder()
        .setBootId(toProto(UUID.randomUUID()))
        .build();
  }

  private List<VariantJob> pausedAttempts() {
    return List.of(steady, otherSteady, seek).stream()
        .filter(job -> processOf(job).isPausedBySignal())
        .toList();
  }

  private ScriptedProcess processOf(VariantJob job) {
    return launcher.process(fromProto(job.getJobAttemptId()));
  }

  private void exitAll() {
    List.of(steady, otherSteady, seek).forEach(job -> processOf(job).exit());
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

  private static ConditionFactory promptly() {
    return await().atMost(EVENT_LIMIT).pollInterval(Duration.ofMillis(5));
  }
}
