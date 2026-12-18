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
import build.buf.gen.streamarr.transcode.v1.HoldBackCommand;
import build.buf.gen.streamarr.transcode.v1.HoldBackJobAttempts;
import build.buf.gen.streamarr.transcode.v1.PauseJobAttempts;
import build.buf.gen.streamarr.transcode.v1.ReleaseHeldBackJobAttempts;
import build.buf.gen.streamarr.transcode.v1.ResumePausedJobAttempts;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.WorkerIdentity;
import build.buf.gen.streamarr.transcode.v1.YieldToSeekCommand;
import com.streamarr.transcode.engine.FfmpegTranscodeEngine;
import com.streamarr.transcode.fakes.ManualScheduledExecutor;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
@DisplayName("Transcode Worker Hold-Back Tests")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class TranscodeWorkerHoldBackTest {

  private static final Duration EVENT_LIMIT = Duration.ofSeconds(10);
  private static final Duration LONG_HOLD = Duration.ofMinutes(5);

  @TempDir Path tempDir;

  private final ScriptedWorkerRuntime runtime = new ScriptedWorkerRuntime();
  private final VariantJob ahead = variantJobBuilder().build();
  private final VariantJob fartherAhead = variantJobBuilder().build();
  private final VariantJob behind = variantJobBuilder().build();
  private final ScriptedProcessLauncher launcher = ScriptedProcessLauncher.running();
  private final FfmpegTranscodeEngine engine = engine(launcher);
  private final MeterRegistry meters = new SimpleMeterRegistry();
  private final IgnoredCommands ignoredCommands = new IgnoredCommands();

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(tempDir.resolve("movie.mkv"), "media");
    ProducerPauseMeters.bind(meters, engine.producerPauses());
    ignoredCommands.bindTo(meters);
  }

  @Test
  @DisplayName(
      "Should hold back only the listed job attempts and resume each one that a later hold-back"
          + " leaves out")
  void shouldHoldBackOnlyTheListedJobAttemptsAndResumeEachOneThatALaterHoldBackLeavesOut()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);

      holdBack(connection, Map.of(ahead, LONG_HOLD, fartherAhead, LONG_HOLD));
      promptly().until(() -> heldAttempts().equals(List.of(ahead, fartherAhead)));
      holdBack(connection, Map.of(fartherAhead, LONG_HOLD));

      promptly().until(() -> heldAttempts().equals(List.of(fartherAhead)));
      release(connection);
      promptly().until(() -> heldAttempts().isEmpty());
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should resume a job attempt that another worker session held back when that session ends")
  void shouldResumeAJobAttemptThatAnotherWorkerSessionHeldBackWhenThatSessionEnds()
      throws Exception {
    runtime.resolveTo(serverInstance(1), serverInstance(2));

    try (var worker = worker()) {
      worker.start("localhost", 1);
      var holding = runtime.connection(serverInstance(1));
      var dispatching = runtime.connection(serverInstance(2));
      startThreeAttemptsOn(dispatching);
      holdBack(holding, Map.of(ahead, LONG_HOLD));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));

      holding.fail("the server instance went away");

      promptly().until(() -> heldAttempts().isEmpty());
      assertThat(eventsOf(dispatching)).doesNotContain(EventCase.JOB_ATTEMPT_STOPPED);
      assertThat(List.of(ahead, fartherAhead, behind)).allMatch(job -> processOf(job).isAlive());
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should resume a held job attempt at its release time when no later hold-back arrives")
  void shouldResumeAHeldJobAttemptAtItsReleaseTimeWhenNoLaterHoldBackArrives() throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);

      holdBack(connection, Map.of(ahead, Duration.ofMillis(300)));

      promptly().until(() -> heldAttempts().equals(List.of(ahead)));
      promptly().until(() -> heldAttempts().isEmpty());
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should move a held job attempt's release to the time that a later hold-back listing it sets")
  void shouldMoveAHeldJobAttemptsReleaseToTheTimeThatALaterHoldBackListingItSets()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, LONG_HOLD));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));

      holdBack(connection, Map.of(ahead, Duration.ofMillis(300)));

      promptly().until(() -> heldAttempts().isEmpty());
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should keep a held job attempt's earlier release when a later hold-back lists it with a later"
          + " one, so that a late command never extends a hold")
  void shouldKeepAHeldJobAttemptsEarlierReleaseWhenALaterHoldBackListsItWithALaterOne()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, Duration.ofSeconds(3)));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));

      holdBack(connection, Map.of(ahead, LONG_HOLD));

      promptly().until(() -> heldAttempts().isEmpty());
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should ignore a listing of a job attempt whose hold ended at its release time until a"
          + " hold-back leaves it out, then hold it again with none of a seek's rest")
  void shouldIgnoreAListingOfAJobAttemptWhoseHoldEndedAtItsReleaseTimeUntilAHoldBackLeavesItOut()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, Duration.ofMillis(300)));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));
      promptly().until(() -> heldAttempts().isEmpty());

      // A listing that the server sent before the release time; holding the other attempt shows
      // that the worker applied it.
      holdBack(connection, Map.of(ahead, LONG_HOLD, behind, LONG_HOLD));
      await()
          .during(Duration.ofMillis(300))
          .atMost(EVENT_LIMIT)
          .until(() -> heldAttempts().equals(List.of(behind)));
      holdBack(connection, Map.of(behind, LONG_HOLD));
      holdBack(connection, Map.of(ahead, LONG_HOLD, behind, LONG_HOLD));

      promptly().until(() -> heldAttempts().equals(List.of(ahead, behind)));
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should hold a job attempt whose hold ended at its release time again when a release came"
          + " between")
  void shouldHoldAJobAttemptWhoseHoldEndedAtItsReleaseTimeAgainWhenAReleaseCameBetween()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, Duration.ofMillis(300)));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));
      promptly().until(() -> heldAttempts().isEmpty());

      release(connection);
      holdBack(connection, Map.of(ahead, LONG_HOLD));

      promptly().until(() -> heldAttempts().equals(List.of(ahead)));
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should keep a held job attempt paused for a seek's yield that lists it after the hold-back"
          + " leaves it out")
  void shouldKeepAHeldJobAttemptPausedForASeeksYieldThatListsItAfterTheHoldBackLeavesItOut()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, LONG_HOLD));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));
      yieldToSeek(connection, ahead);

      // Holding the other attempt shows that the worker applied the hold-back that leaves it out.
      holdBack(connection, Map.of(behind, LONG_HOLD));

      promptly().until(() -> heldAttempts().equals(List.of(ahead, behind)));
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should keep a job attempt paused while either a seek's yield or a hold-back lists it")
  void shouldKeepAJobAttemptPausedWhileEitherASeeksYieldOrAHoldBackListsIt() throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      yieldToSeek(connection, ahead);
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));
      holdBack(connection, Map.of(ahead, LONG_HOLD));

      // The yield's own pause of the other attempt shows that the worker applied it.
      yieldToSeek(connection, behind);
      promptly().until(() -> heldAttempts().equals(List.of(ahead, behind)));
      release(connection);

      promptly().until(() -> heldAttempts().equals(List.of(behind)));
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should hold nothing back and count nothing when the job attempt is unknown or the hold-back"
          + " targets another worker")
  void
      shouldHoldNothingBackAndCountNothingWhenTheJobAttemptIsUnknownOrTheHoldBackTargetsAnotherWorker()
          throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      var unknown = variantJobBuilder().build();
      connection.deliver(holdBackCommand(anotherWorker(connection), Map.of(behind, LONG_HOLD)));

      holdBack(connection, Map.of(unknown, LONG_HOLD, fartherAhead, LONG_HOLD));

      promptly().until(() -> heldAttempts().equals(List.of(fartherAhead)));
      assertThat(eventsOf(connection)).containsOnly(EventCase.JOB_ATTEMPT_STARTED).hasSize(3);
      assertThat(meters.get("streamarr.worker.ignored_commands").functionCounters())
          .allSatisfy(counter -> assertThat(counter.count()).isZero());
      exitAll();
    }
  }

  @ParameterizedTest
  @MethodSource("releaseTimesThatAreNotPositive")
  @DisplayName(
      "Should keep the held job attempts and count the hold when it lists a release time that is"
          + " not positive")
  void shouldKeepTheHeldJobAttemptsAndCountTheHoldWhenItListsAReleaseTimeThatIsNotPositive(
      Duration releaseAfter) throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, LONG_HOLD));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));

      holdBack(connection, Map.of(ahead, releaseAfter, fartherAhead, LONG_HOLD));

      promptly().until(() -> ignored("release_time_not_positive") == 1);
      assertThat(ignoredForAnyReason()).isEqualTo(1);
      assertThat(heldAttempts()).containsExactly(ahead);
      exitAll();
    }
  }

  static Stream<Duration> releaseTimesThatAreNotPositive() {
    return Stream.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofNanos(-1));
  }

  @ParameterizedTest
  @MethodSource("releaseTimesTooLongToSchedule")
  @DisplayName(
      "Should keep the held job attempts and count the hold when it lists a release time too long"
          + " to schedule")
  void shouldKeepTheHeldJobAttemptsAndCountTheHoldWhenItListsAReleaseTimeTooLongToSchedule(
      Duration releaseAfter) throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, LONG_HOLD));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));

      holdBack(connection, Map.of(fartherAhead, releaseAfter));

      promptly().until(() -> ignored("release_time_too_long") == 1);
      assertThat(ignoredForAnyReason()).isEqualTo(1);
      assertThat(heldAttempts()).containsExactly(ahead);
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should keep a held job attempt's hold and release and count the hold when the hold lists it"
          + " with a release time too long to schedule")
  void shouldKeepAHeldJobAttemptsHoldAndReleaseAndCountTheHoldWhenItListsItWithATooLongReleaseTime()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, LONG_HOLD));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));

      holdBack(connection, Map.of(ahead, Duration.ofSeconds(10_000_000_000L)));

      promptly().until(() -> ignored("release_time_too_long") == 1);
      assertThat(ignoredForAnyReason()).isEqualTo(1);
      assertThat(heldAttempts()).containsExactly(ahead);
      // Moving the release earlier shows that the hold kept the release it had.
      holdBack(connection, Map.of(ahead, Duration.ofMillis(300)));
      promptly().until(() -> heldAttempts().isEmpty());
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should resume a held job attempt at its own release time when an ignored hold lists it with a"
          + " release time too long to schedule")
  void shouldResumeAHeldJobAttemptAtItsOwnReleaseTimeWhenAnIgnoredHoldListsItWithATooLongOne()
      throws Exception {
    var releases = new ManualScheduledExecutor();
    try (var worker = holdBackWorkerBuilder().holdBackReleases(() -> releases).build()) {
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, Duration.ofSeconds(1)));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));
      holdBack(connection, Map.of(ahead, Duration.ofSeconds(10_000_000_000L)));
      promptly().until(() -> ignored("release_time_too_long") == 1);
      releases.advance(Duration.ofSeconds(1).minusNanos(1));
      assertThat(heldAttempts()).containsExactly(ahead);

      releases.advance(Duration.ofNanos(1));

      promptly().until(() -> heldAttempts().isEmpty());
      exitAll();
    }
  }

  // A release is scheduled in nanoseconds, so a release time can be at most what a long counts.
  static Stream<Duration> releaseTimesTooLongToSchedule() {
    return Stream.of(
        Duration.ofNanos(Long.MAX_VALUE).plusNanos(1),
        Duration.ofSeconds(10_000_000_000L),
        Duration.ofSeconds(Long.MAX_VALUE, 999_999_999));
  }

  @Test
  @DisplayName(
      "Should hold a listed job attempt back when its release time is the longest that the worker"
          + " can schedule")
  void shouldHoldAListedJobAttemptBackWhenItsReleaseTimeIsTheLongestThatTheWorkerCanSchedule()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);

      holdBack(connection, Map.of(ahead, Duration.ofNanos(Long.MAX_VALUE)));

      promptly().until(() -> heldAttempts().equals(List.of(ahead)));
      assertThat(ignoredForAnyReason()).isZero();
      exitAll();
    }
  }

  @Test
  @DisplayName("Should keep the held job attempts and count the hold when it lists no job attempt")
  void shouldKeepTheHeldJobAttemptsAndCountTheHoldWhenItListsNoJobAttempt() throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, LONG_HOLD));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));

      holdBack(connection, Map.of());

      promptly().until(() -> ignored("no_job_attempts") == 1);
      assertThat(ignoredForAnyReason()).isEqualTo(1);
      assertThat(heldAttempts()).containsExactly(ahead);
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should keep the held job attempts and count the hold-back when it sets no action, like the"
          + " old hold-back that released every one")
  void
      shouldKeepTheHeldJobAttemptsAndCountTheHoldBackWhenItSetsNoActionLikeTheOldReleaseOfEveryOne()
          throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, LONG_HOLD));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));

      connection.deliver(
          EstablishWorkerSessionResponse.newBuilder()
              .setHoldBack(
                  HoldBackCommand.newBuilder().setTarget(connection.registration().getWorker()))
              .build());

      promptly().until(() -> ignored("no_action") == 1);
      assertThat(ignoredForAnyReason()).isEqualTo(1);
      assertThat(heldAttempts()).containsExactly(ahead);
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should leave the held job attempts alone when a hold-back arrives on an earlier session's"
          + " connection")
  void shouldLeaveTheHeldJobAttemptsAloneWhenAHoldBackArrivesOnAnEarlierSessionsConnection()
      throws Exception {
    try (var worker = worker()) {
      worker.start("localhost", 1);
      var earlier = runtime.connection();
      worker.close();
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, LONG_HOLD));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));

      release(earlier);

      assertThat(heldAttempts()).containsExactly(ahead);
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should resume a held job attempt before asking its FFmpeg to quit when the server stops it")
  void shouldResumeAHeldJobAttemptBeforeAskingItsFfmpegToQuitWhenTheServerStopsIt()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, LONG_HOLD));
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));

      stopVariant(connection, ahead);

      promptly().until(() -> eventsOf(connection).contains(EventCase.JOB_ATTEMPT_STOPPED));
      var stopped = processOf(ahead);
      assertThat(stopped.stdinText()).isEqualTo("q");
      assertThat(stopped.quitArrivedWhilePausedBySignal()).isFalse();
      assertThat(stopped.isPausedBySignal()).isFalse();
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should count each pause, resume, hold and release and gauge the paused producers when seeks'"
          + " yields and hold-backs stop and continue job attempts")
  void shouldCountEachPauseResumeHoldAndReleaseAndGaugeThePausedProducersWhenYieldsAndHoldsAct()
      throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);

      yieldToSeek(connection, ahead);
      promptly().until(() -> heldAttempts().equals(List.of(ahead)));
      holdBack(connection, Map.of(ahead, LONG_HOLD, behind, LONG_HOLD));
      promptly().until(() -> heldAttempts().equals(List.of(ahead, behind)));
      promptly()
          .untilAsserted(
              () -> assertThat(meterReadings()).isEqualTo(new MeterReadings(1, 0, 2, 0, 2)));

      resume(connection);
      promptly()
          .untilAsserted(
              () -> assertThat(meterReadings()).isEqualTo(new MeterReadings(1, 1, 2, 0, 2)));

      release(connection);
      promptly().until(() -> heldAttempts().isEmpty());
      promptly()
          .untilAsserted(
              () -> assertThat(meterReadings()).isEqualTo(new MeterReadings(1, 1, 2, 2, 0)));
      exitAll();
    }
  }

  @Test
  @DisplayName(
      "Should stop gauging a held producer as paused when the server stops its job attempt")
  void shouldStopGaugingAHeldProducerAsPausedWhenTheServerStopsItsJobAttempt() throws Exception {
    try (var worker = worker()) {
      var connection = startThreeAttempts(worker);
      holdBack(connection, Map.of(ahead, LONG_HOLD));
      promptly().until(() -> pausedProducers() == 1);

      stopVariant(connection, ahead);

      promptly().until(() -> eventsOf(connection).contains(EventCase.JOB_ATTEMPT_STOPPED));
      promptly()
          .untilAsserted(
              () -> assertThat(meterReadings()).isEqualTo(new MeterReadings(0, 0, 1, 1, 0)));
      exitAll();
    }
  }

  private TranscodeWorker worker() {
    return holdBackWorkerBuilder().build();
  }

  private TranscodeWorker.TranscodeWorkerBuilder holdBackWorkerBuilder() {
    return workerBuilder(tempDir)
        .configuration(
            workerConfigurationBuilder()
                .availableSlots(4)
                .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, tempDir))
                .build())
        .runtime(runtime)
        .engine(engine)
        .ignoredCommands(ignoredCommands);
  }

  private ScriptedWorkerRuntime.Connection startThreeAttempts(TranscodeWorker worker)
      throws Exception {
    worker.start("localhost", 1);
    var connection = runtime.connection();
    startThreeAttemptsOn(connection);
    return connection;
  }

  private void startThreeAttemptsOn(ScriptedWorkerRuntime.Connection connection) {
    startVariant(connection, ahead);
    startVariant(connection, fartherAhead);
    startVariant(connection, behind);
    promptly()
        .until(() ->
            eventsOf(connection)
                .equals(
                    List.of(
                        EventCase.JOB_ATTEMPT_STARTED,
                        EventCase.JOB_ATTEMPT_STARTED,
                        EventCase.JOB_ATTEMPT_STARTED)));
  }

  private static void holdBack(
      ScriptedWorkerRuntime.Connection connection, Map<VariantJob, Duration> releaseAfter) {
    connection.deliver(holdBackCommand(connection.registration().getWorker(), releaseAfter));
  }

  private static void release(ScriptedWorkerRuntime.Connection connection) {
    connection.deliver(
        EstablishWorkerSessionResponse.newBuilder()
            .setHoldBack(
                HoldBackCommand.newBuilder()
                    .setTarget(connection.registration().getWorker())
                    .setRelease(ReleaseHeldBackJobAttempts.getDefaultInstance()))
            .build());
  }

  private static EstablishWorkerSessionResponse holdBackCommand(
      WorkerIdentity target, Map<VariantJob, Duration> releaseAfter) {
    var hold = HoldBackJobAttempts.newBuilder();
    releaseAfter.forEach((job, after) ->
        hold.addJobAttemptsBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .getReleaseAfterBuilder()
            .setSeconds(after.getSeconds())
            .setNanos(after.getNano()));
    return EstablishWorkerSessionResponse.newBuilder()
        .setHoldBack(HoldBackCommand.newBuilder().setTarget(target).setHold(hold))
        .build();
  }

  private static void yieldToSeek(
      ScriptedWorkerRuntime.Connection connection, VariantJob... paused) {
    var pause =
        PauseJobAttempts.newBuilder()
            .addAllJobAttemptIds(
                List.of(paused).stream().map(VariantJob::getJobAttemptId).toList());
    pause.getHoldLimitBuilder().setSeconds(LONG_HOLD.getSeconds());
    connection.deliver(
        EstablishWorkerSessionResponse.newBuilder()
            .setYieldToSeek(
                YieldToSeekCommand.newBuilder()
                    .setTarget(connection.registration().getWorker())
                    .setPause(pause))
            .build());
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
            .tags("command", "hold_back", "reason", reason)
            .functionCounter()
            .count();
  }

  private static WorkerIdentity anotherWorker(ScriptedWorkerRuntime.Connection connection) {
    return connection.registration().getWorker().toBuilder()
        .setBootId(toProto(UUID.randomUUID()))
        .build();
  }

  private List<VariantJob> heldAttempts() {
    return List.of(ahead, fartherAhead, behind).stream()
        .filter(job -> processOf(job).isPausedBySignal())
        .toList();
  }

  private ScriptedProcess processOf(VariantJob job) {
    return launcher.process(fromProto(job.getJobAttemptId()));
  }

  private void exitAll() {
    List.of(ahead, fartherAhead, behind).forEach(job -> processOf(job).exit());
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

  private MeterReadings meterReadings() {
    return new MeterReadings(
        counted("streamarr.worker.seek_yield_pauses"),
        counted("streamarr.worker.seek_yield_resumes"),
        counted("streamarr.worker.hold_backs"),
        counted("streamarr.worker.hold_back_releases"),
        pausedProducers());
  }

  private long counted(String name) {
    return (long) meters.get(name).functionCounter().count();
  }

  private long pausedProducers() {
    return (long) meters.get("streamarr.worker.paused_producers").gauge().value();
  }

  private record MeterReadings(
      long pauses, long resumes, long holds, long releases, long pausedProducers) {}

  private static ConditionFactory promptly() {
    return await().atMost(EVENT_LIMIT).pollInterval(Duration.ofMillis(5));
  }
}
