package com.streamarr.transcode.worker;

import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engine;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engineBuilder;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.copyThatEncodesItsAudioJobBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.serverInstance;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.startVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.stopVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import build.buf.gen.streamarr.transcode.v1.HoldBackCommand;
import build.buf.gen.streamarr.transcode.v1.HoldBackJobAttempts;
import build.buf.gen.streamarr.transcode.v1.PauseJobAttempts;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.WorkerIdentity;
import build.buf.gen.streamarr.transcode.v1.YieldToSeekCommand;
import com.streamarr.transcode.engine.PausedProcess;
import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.fakes.ManualScheduledExecutor;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime.Connection;
import java.io.IOException;
import java.lang.Thread.State;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The reasons to pause a job attempt, given by two server instances that share the worker. Each
 * command and each time limit takes effect on the thread that delivers it, so the tests read the
 * scripted processes at once. The timeout abandons the test's thread, because an interrupt ends no
 * wait for a monitor.
 */
@Tag("UnitTest")
@DisplayName("Transcode Worker Pause Reason Tests")
@Timeout(value = 1, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TranscodeWorkerPauseReasonTest {

  private static final InetSocketAddress FIRST_INSTANCE = serverInstance(1);
  private static final InetSocketAddress SECOND_INSTANCE = serverInstance(2);
  private static final Duration ONE_NANOSECOND = Duration.ofNanos(1);
  private static final Duration LIMIT = Duration.ofSeconds(3);
  private static final Duration LONGER_LIMIT = Duration.ofSeconds(5);
  // Never passes during a test.
  private static final Duration FAR_OFF_LIMIT = Duration.ofMinutes(5);
  private static final Duration STALL_TIMEOUT = Duration.ofMillis(200);
  private static final Duration EVENT_LIMIT = Duration.ofSeconds(10);

  @TempDir Path tempDir;

  private final ScriptedWorkerRuntime runtime = new ScriptedWorkerRuntime();
  private final VariantJob ofFirst = variantJobBuilder().build();
  private final VariantJob otherOfFirst = variantJobBuilder().build();
  private final VariantJob ofSecond = variantJobBuilder().build();
  private final VariantJob otherOfSecond = variantJobBuilder().build();
  private final VariantJob readingAhead = copyThatEncodesItsAudioJobBuilder().build();
  private final VariantJob slowStart = variantJobBuilder().build();
  private final Gate slowLaunch = new Gate();
  private final Gate slowResume = new Gate();
  private final Gate slowCount = new Gate();
  private final ScriptedProcessLauncher launcher = new ScriptedProcessLauncher(this::launch);
  private final ManualScheduledExecutor timeLimits = new ManualScheduledExecutor();

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(tempDir.resolve("movie.mkv"), "media");
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);
  }

  @ParameterizedTest
  @EnumSource(Reason.class)
  @DisplayName(
      "Should keep a server instance's job attempt paused until its own time limit when another"
          + " server instance's worker session ends")
  void shouldKeepAServerInstancesJobAttemptPausedUntilItsLimitWhenAnotherOnesWorkerSessionEnds(
      Reason reason) throws Exception {
    try (var _ = startedWorker(launcher)) {
      startVariant(first(), ofFirst);
      startVariant(second(), ofSecond);
      reason.pause(first(), LIMIT, ofFirst);
      reason.pause(second(), LIMIT, ofSecond);

      first().fail("the server instance went away");

      assertThat(processOf(ofFirst).isAlive()).isFalse();
      timeLimits.advance(LIMIT.minus(ONE_NANOSECOND));
      assertThat(isPaused(ofSecond)).isTrue();
      timeLimits.advance(ONE_NANOSECOND);
      assertThat(isPaused(ofSecond)).isFalse();
      assertThat(processOf(ofSecond).isAlive()).isTrue();
    }
  }

  @ParameterizedTest
  @EnumSource(Reason.class)
  @DisplayName(
      "Should keep a server instance's job attempt paused when another server instance's new list"
          + " leaves it out")
  void shouldKeepAServerInstancesJobAttemptPausedWhenAnotherServerInstancesNewListLeavesItOut(
      Reason reason) throws Exception {
    try (var _ = startedWorker(launcher)) {
      startVariant(first(), ofFirst);
      startVariant(second(), ofSecond);
      reason.pause(second(), LIMIT, ofSecond);

      reason.pause(first(), LIMIT, ofFirst);

      assertThat(isPaused(ofFirst)).isTrue();
      assertThat(isPaused(ofSecond)).isTrue();
    }
  }

  @ParameterizedTest
  @EnumSource(Reason.class)
  @DisplayName(
      "Should run a job attempt that is paused for both reasons only after the second time limit"
          + " when each reason has its own")
  void shouldRunAJobAttemptPausedForBothReasonsOnlyAfterTheSecondLimitWhenEachReasonHasItsOwn(
      Reason endingFirst) throws Exception {
    try (var _ = startedWorker(launcher)) {
      startVariant(first(), ofFirst);
      endingFirst.pause(first(), LIMIT, ofFirst);
      endingFirst.other().pause(first(), LONGER_LIMIT, ofFirst);

      timeLimits.advance(LONGER_LIMIT.minus(ONE_NANOSECOND));

      assertThat(isPaused(ofFirst)).isTrue();
      timeLimits.advance(ONE_NANOSECOND);
      assertThat(isPaused(ofFirst)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should resume a job attempt at the first hold limit when a later list for the seek names it"
          + " with a shorter one")
  void shouldResumeAJobAttemptAtTheFirstHoldLimitWhenALaterListForTheSeekNamesItWithAShorterOne()
      throws Exception {
    try (var _ = startedWorker(launcher)) {
      startVariant(first(), ofFirst);
      Reason.SEEK_WAITS.pause(first(), LONGER_LIMIT, ofFirst);

      Reason.SEEK_WAITS.pause(first(), LIMIT, ofFirst);

      timeLimits.advance(LONGER_LIMIT.minus(ONE_NANOSECOND));
      assertThat(isPaused(ofFirst)).isTrue();
      timeLimits.advance(ONE_NANOSECOND);
      assertThat(isPaused(ofFirst)).isFalse();
    }
  }

  @ParameterizedTest
  @EnumSource(Reason.class)
  @DisplayName(
      "Should end a pause at its time limit when a start of another server instance holds the"
          + " worker")
  void shouldEndAPauseAtItsTimeLimitWhenAStartOfAnotherServerInstanceHoldsTheWorker(Reason reason)
      throws Exception {
    try (var _ = startedWorker(launcher)) {
      startVariant(first(), ofFirst);
      reason.pause(first(), LIMIT, ofFirst);
      var starting = Thread.ofPlatform().start(() -> startVariant(second(), slowStart));
      try {
        slowLaunch.awaitArrival();

        timeLimits.advance(LIMIT);

        assertThat(isPaused(ofFirst)).isFalse();
        assertThat(starting.isAlive()).as("the slow start still holds the worker").isTrue();
      } finally {
        slowLaunch.open();
        starting.join();
      }
    }
  }

  @ParameterizedTest
  @EnumSource(Reason.class)
  @DisplayName(
      "Should end a pause at its time limit when the count of the bytes that another server"
          + " instance's FFmpeg has read is stuck")
  void shouldEndAPauseAtItsTimeLimitWhenTheCountOfAnotherServerInstancesReadBytesIsStuck(
      Reason reason) throws Exception {
    try (var _ = startedWorker(new SlowLauncher(launcher, Gate.standingOpen(), slowCount))) {
      startVariant(first(), ofFirst);
      reason.pause(first(), LIMIT, ofFirst);
      startVariant(second(), readingAhead);
      slowCount.awaitArrival();
      var pausing =
          Thread.ofPlatform().start(() -> reason.pause(second(), LONGER_LIMIT, readingAhead));
      try {
        awaitBlockedOrDone(pausing);

        var ending = Thread.ofPlatform().start(() -> timeLimits.advance(LIMIT));

        assertThat(ending.join(EVENT_LIMIT)).as("the time limit ended the pause").isTrue();
        assertThat(isPaused(ofFirst)).isFalse();
        assertThat(isPaused(readingAhead)).isTrue();
      } finally {
        slowCount.open();
        pausing.join();
      }
    }
  }

  // The count finds nothing new, and FFmpeg reads on after the count. A job attempt that starts
  // after the pause and stalls shows that the stall timeout has passed since the pause.
  @Test
  @DisplayName(
      "Should keep a job attempt running when a count of its read bytes from before a pause arrives"
          + " later than the stall timeout after that pause")
  void shouldKeepAJobAttemptRunningWhenACountFromBeforeAPauseArrivesLaterThanTheStallTimeout()
      throws Exception {
    var slow = new SlowLauncher(launcher, Gate.standingOpen(), slowCount);
    var engine = engineBuilder(slow).encoderStallTimeout(STALL_TIMEOUT).build();
    try (var _ = started(workerBuilderFor(slow).engine(engine).pauseReleases(() -> timeLimits))) {
      startVariant(first(), readingAhead);
      slowCount.awaitArrival();
      processOf(readingAhead).startReading();
      Reason.SEEK_WAITS.pause(first(), LIMIT, readingAhead);
      timeLimits.advance(LIMIT);
      startVariant(second(), ofSecond);
      second().awaitEvent(EstablishWorkerSessionRequest::hasJobAttemptFailed);

      slowCount.open();

      var next =
          first().awaitEvent(event -> event.hasJobAttemptProgress() || event.hasJobAttemptFailed());
      assertThat(next.getJobAttemptProgress().getFfmpegBytesRead()).isPositive();
    }
  }

  @ParameterizedTest
  @EnumSource(Reason.class)
  @DisplayName(
      "Should stop a job attempt when the server stops it while a time limit ends its pause")
  void shouldStopAJobAttemptWhenTheServerStopsItWhileATimeLimitEndsItsPause(Reason reason)
      throws Exception {
    try (var _ = startedWorker(new SlowLauncher(launcher, slowResume, Gate.standingOpen()))) {
      startVariant(first(), ofFirst);
      reason.pause(first(), LIMIT, ofFirst);

      whileATimeLimitEndsAPause(() -> stopVariant(first(), ofFirst));

      assertThat(processOf(ofFirst).onExit()).succeedsWithin(EVENT_LIMIT);
      assertThat(processOf(ofFirst).quitArrivedWhilePausedBySignal()).isFalse();
    }
  }

  @ParameterizedTest
  @EnumSource(Reason.class)
  @DisplayName(
      "Should stop only the ended worker session's job attempts when it ends while a time limit"
          + " ends a pause of another one")
  void shouldStopOnlyTheEndedSessionsJobAttemptsWhenItEndsWhileALimitEndsAPauseOfAnotherOne(
      Reason reason) throws Exception {
    try (var _ = startedWorker(new SlowLauncher(launcher, slowResume, Gate.standingOpen()))) {
      startVariant(first(), ofFirst);
      startVariant(second(), ofSecond);
      reason.pause(second(), LIMIT, ofSecond);
      reason.pause(first(), LONGER_LIMIT, ofFirst);

      whileATimeLimitEndsAPause(() -> first().fail("the server instance went away"));

      assertThat(processOf(ofFirst).isAlive()).isFalse();
      assertThat(processOf(ofSecond).isAlive()).isTrue();
      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  @ParameterizedTest
  @EnumSource(Reason.class)
  @DisplayName(
      "Should pause the job attempts of a new list when it arrives while a time limit ends a pause")
  void shouldPauseTheJobAttemptsOfANewListWhenItArrivesWhileATimeLimitEndsAPause(Reason reason)
      throws Exception {
    try (var _ = startedWorker(new SlowLauncher(launcher, slowResume, Gate.standingOpen()))) {
      startVariant(second(), ofSecond);
      startVariant(second(), otherOfSecond);
      reason.pause(second(), LIMIT, ofSecond);

      whileATimeLimitEndsAPause(() -> reason.pause(second(), LIMIT, otherOfSecond));

      assertThat(isPaused(ofSecond)).isFalse();
      assertThat(isPaused(otherOfSecond)).isTrue();
    }
  }

  @ParameterizedTest
  @CsvSource({"3, 5", "5, 3"})
  @DisplayName(
      "Should run a job attempt only after the later time limit when two worker sessions hold it"
          + " back")
  void shouldRunAJobAttemptOnlyAfterTheLaterTimeLimitWhenTwoWorkerSessionsHoldItBack(
      long firstSeconds, long secondSeconds) throws Exception {
    try (var _ = startedWorker(launcher)) {
      startVariant(first(), ofFirst);
      Reason.FAR_AHEAD.pause(first(), Duration.ofSeconds(firstSeconds), ofFirst);
      Reason.FAR_AHEAD.pause(second(), Duration.ofSeconds(secondSeconds), ofFirst);

      timeLimits.advance(LONGER_LIMIT.minus(ONE_NANOSECOND));

      assertThat(isPaused(ofFirst)).isTrue();
      timeLimits.advance(ONE_NANOSECOND);
      assertThat(isPaused(ofFirst)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should keep a job attempt held back when only one of the two worker sessions that hold it"
          + " back ends")
  void shouldKeepAJobAttemptHeldBackWhenOnlyOneOfTheTwoWorkerSessionsThatHoldItBackEnds()
      throws Exception {
    try (var _ = startedWorker(launcher)) {
      startVariant(first(), ofFirst);
      Reason.FAR_AHEAD.pause(first(), LIMIT, ofFirst);
      Reason.FAR_AHEAD.pause(second(), LIMIT, ofFirst);

      second().fail("the server instance went away");

      assertThat(isPaused(ofFirst)).isTrue();
      timeLimits.advance(LIMIT);
      assertThat(isPaused(ofFirst)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should keep a job attempt held back when the time limit of its earlier hold takes effect"
          + " late")
  void shouldKeepAJobAttemptHeldBackWhenTheTimeLimitOfItsEarlierHoldTakesEffectLate()
      throws Exception {
    var late = new Gate();
    var releases = new LateReleases(late);
    try (var _ = started(workerBuilderFor(launcher).pauseReleases(() -> releases))) {
      startVariant(first(), ofFirst);
      startVariant(first(), otherOfFirst);
      Reason.FAR_AHEAD.pause(first(), ONE_NANOSECOND, ofFirst);
      late.awaitArrival();
      Reason.FAR_AHEAD.pause(first(), FAR_OFF_LIMIT, otherOfFirst);
      assertThat(isPaused(ofFirst)).isFalse();
      Reason.FAR_AHEAD.pause(first(), FAR_OFF_LIMIT, ofFirst);

      late.open();

      assertThat(releases.submit(() -> {})).succeedsWithin(EVENT_LIMIT);
      assertThat(isPaused(ofFirst)).isTrue();
    }
  }

  @ParameterizedTest
  @EnumSource(AttemptEnd.class)
  @DisplayName(
      "Should leave no time limit behind when a job attempt that is paused for both reasons ends")
  void shouldLeaveNoTimeLimitBehindWhenAJobAttemptThatIsPausedForBothReasonsEnds(AttemptEnd end)
      throws Exception {
    var releases = JobAttemptPauses.releaseThread();
    try (var _ = started(workerBuilderFor(launcher).pauseReleases(() -> releases))) {
      startVariant(first(), ofFirst);
      Reason.SEEK_WAITS.pause(first(), FAR_OFF_LIMIT, ofFirst);
      Reason.FAR_AHEAD.pause(first(), FAR_OFF_LIMIT, ofFirst);
      assertThat(releases.getQueue()).hasSize(2);

      end.of(first(), ofFirst, processOf(ofFirst));

      // The worker settles a killed FFmpeg on a thread that offers no hook.
      await().atMost(EVENT_LIMIT).until(releases.getQueue()::isEmpty);
    }
  }

  @ParameterizedTest
  @EnumSource(Reason.class)
  @DisplayName(
      "Should pause a job attempt that starts again when the server stopped it during a pause")
  void shouldPauseAJobAttemptThatStartsAgainWhenTheServerStoppedItDuringAPause(Reason reason)
      throws Exception {
    try (var _ = startedWorker(launcher)) {
      startVariant(first(), ofFirst);
      reason.pause(first(), LIMIT, ofFirst);
      stopVariant(first(), ofFirst);
      startVariant(first(), ofFirst);

      reason.pause(first(), LIMIT, ofFirst);

      assertThat(isPaused(ofFirst)).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should hold back a job attempt that starts again when its earlier hold had ended at its time"
          + " limit")
  void shouldHoldBackAJobAttemptThatStartsAgainWhenItsEarlierHoldHadEndedAtItsTimeLimit()
      throws Exception {
    try (var _ = startedWorker(launcher)) {
      startVariant(first(), ofFirst);
      Reason.FAR_AHEAD.pause(first(), LIMIT, ofFirst);
      timeLimits.advance(LIMIT);
      stopVariant(first(), ofFirst);
      startVariant(first(), ofFirst);

      Reason.FAR_AHEAD.pause(first(), LIMIT, ofFirst);

      assertThat(isPaused(ofFirst)).isTrue();
    }
  }

  // Delivers the command while the thread that ends the pause still continues FFmpeg, and returns
  // once both are done.
  private void whileATimeLimitEndsAPause(Runnable command) throws Exception {
    var ending = Thread.ofPlatform().start(() -> timeLimits.advance(LIMIT));
    slowResume.awaitArrival();
    var delivering = Thread.ofPlatform().start(command);
    try {
      awaitBlockedOrDone(delivering);
    } finally {
      slowResume.open();
    }

    assertThat(ending.join(EVENT_LIMIT)).as("the time limit ended the pause").isTrue();
    assertThat(delivering.join(EVENT_LIMIT)).as("the worker handled the command").isTrue();
  }

  // A thread that waits for a monitor offers no hook but its state.
  private static void awaitBlockedOrDone(Thread thread) {
    await()
        .atMost(EVENT_LIMIT)
        .until(thread::getState, Set.of(State.BLOCKED, State.TERMINATED)::contains);
  }

  private ScriptedProcess launch(UUID jobAttemptId) {
    if (jobAttemptId.equals(fromProto(slowStart.getJobAttemptId()))) {
      slowLaunch.pass();
    }

    return ScriptedProcessLauncher.runningProcessBuilder().build();
  }

  private TranscodeWorker startedWorker(ProcessLauncher processes) throws Exception {
    return started(workerBuilderFor(processes).pauseReleases(() -> timeLimits));
  }

  private TranscodeWorker.TranscodeWorkerBuilder workerBuilderFor(ProcessLauncher processes) {
    return workerBuilder(tempDir)
        .configuration(
            workerConfigurationBuilder()
                .availableSlots(4)
                .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, tempDir))
                .build())
        .runtime(runtime)
        .engine(engine(processes));
  }

  private static TranscodeWorker started(TranscodeWorker.TranscodeWorkerBuilder builder)
      throws Exception {
    var worker = builder.build();
    worker.start("localhost", 1);
    return worker;
  }

  private Connection first() {
    return runtime.connection(FIRST_INSTANCE);
  }

  private Connection second() {
    return runtime.connection(SECOND_INSTANCE);
  }

  private boolean isPaused(VariantJob job) {
    return processOf(job).isPausedBySignal();
  }

  private ScriptedProcess processOf(VariantJob job) {
    return launcher.process(fromProto(job.getJobAttemptId()));
  }

  /** Why the worker pauses a job attempt, and the command with which a server instance says so. */
  private enum Reason {
    SEEK_WAITS {
      @Override
      EstablishWorkerSessionResponse command(
          WorkerIdentity target, Duration limit, List<VariantJob> listed) {
        var pause = PauseJobAttempts.newBuilder();
        listed.stream().map(VariantJob::getJobAttemptId).forEach(pause::addJobAttemptIds);
        pause.getHoldLimitBuilder().setSeconds(limit.toSeconds()).setNanos(limit.getNano());
        return EstablishWorkerSessionResponse.newBuilder()
            .setYieldToSeek(YieldToSeekCommand.newBuilder().setTarget(target).setPause(pause))
            .build();
      }
    },
    FAR_AHEAD {
      @Override
      EstablishWorkerSessionResponse command(
          WorkerIdentity target, Duration limit, List<VariantJob> listed) {
        var hold = HoldBackJobAttempts.newBuilder();
        listed.forEach(job ->
            hold.addJobAttemptsBuilder()
                .setJobAttemptId(job.getJobAttemptId())
                .getReleaseAfterBuilder()
                .setSeconds(limit.toSeconds())
                .setNanos(limit.getNano()));
        return EstablishWorkerSessionResponse.newBuilder()
            .setHoldBack(HoldBackCommand.newBuilder().setTarget(target).setHold(hold))
            .build();
      }
    };

    abstract EstablishWorkerSessionResponse command(
        WorkerIdentity target, Duration limit, List<VariantJob> listed);

    void pause(Connection connection, Duration limit, VariantJob... listed) {
      connection.deliver(command(connection.registration().getWorker(), limit, List.of(listed)));
    }

    Reason other() {
      return this == SEEK_WAITS ? FAR_AHEAD : SEEK_WAITS;
    }
  }

  /** How a job attempt of a server instance ends. */
  private enum AttemptEnd {
    THE_SERVER_STOPS_IT {
      @Override
      void of(Connection connection, VariantJob job, ScriptedProcess ffmpeg) {
        stopVariant(connection, job);
      }
    },
    ITS_FFMPEG_IS_KILLED {
      @Override
      void of(Connection connection, VariantJob job, ScriptedProcess ffmpeg) {
        ffmpeg.destroyForcibly();
      }
    },
    ITS_WORKER_SESSION_ENDS {
      @Override
      void of(Connection connection, VariantJob job, ScriptedProcess ffmpeg) {
        connection.fail("the server instance went away");
      }
    };

    abstract void of(Connection connection, VariantJob job, ScriptedProcess ffmpeg);
  }

  /** A place where the first thread that arrives waits until the test opens it. */
  private static final class Gate {

    private final AtomicBoolean passed = new AtomicBoolean();
    private final CountDownLatch arrived = new CountDownLatch(1);
    private final CountDownLatch opened = new CountDownLatch(1);

    static Gate standingOpen() {
      var gate = new Gate();
      gate.open();
      return gate;
    }

    void pass() {
      if (passed.getAndSet(true)) {
        return;
      }

      arrived.countDown();
      try {
        opened.await();
      } catch (InterruptedException interruption) {
        Thread.currentThread().interrupt();
        throw new AssertionError("Interrupted at the closed gate", interruption);
      }
    }

    void awaitArrival() throws InterruptedException {
      assertThat(arrived.await(EVENT_LIMIT.toSeconds(), TimeUnit.SECONDS))
          .as("a thread reached the gate")
          .isTrue();
    }

    void open() {
      opened.countDown();
    }
  }

  /**
   * Ends pauses on one thread, whose first task starts at its time and takes effect only once the
   * gate is open. A task that has started no longer sees that it is cancelled.
   */
  private static final class LateReleases extends ScheduledThreadPoolExecutor {

    private final Gate gate;

    private LateReleases(Gate gate) {
      super(1);
      this.gate = gate;
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
      return super.schedule(
          () -> {
            gate.pass();
            command.run();
          },
          delay,
          unit);
    }
  }

  /**
   * Continues the first paused FFmpeg, and answers the first count of the bytes that an FFmpeg has
   * read, only once the gate of each is open.
   */
  private record SlowLauncher(ScriptedProcessLauncher launcher, Gate resume, Gate count)
      implements ProcessLauncher {

    @Override
    public Process launch(List<String> command, UUID jobAttemptId) throws IOException {
      return launcher.launch(command, jobAttemptId);
    }

    @Override
    public Optional<PausedProcess> pause(Process process) {
      return launcher
          .pause(process)
          .map(paused ->
              () -> {
                resume.pass();
                paused.resume();
              });
    }

    @Override
    public OptionalLong bytesRead(Process process) {
      var counted = launcher.bytesRead(process);
      count.pass();
      return counted;
    }
  }
}
