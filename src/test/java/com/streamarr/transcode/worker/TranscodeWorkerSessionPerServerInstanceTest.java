package com.streamarr.transcode.worker;

import static com.streamarr.transcode.fixtures.RecordingFixtures.ENCODED_RECORDING;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engine;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.serverInstance;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.startVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest.EventCase;
import build.buf.gen.streamarr.transcode.v1.Uuid;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.worker.support.Gate;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime.Connection;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Transcode Worker Session per Server Instance Tests")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class TranscodeWorkerSessionPerServerInstanceTest {

  private static final String SERVER = "streamarr-server";
  private static final int SERVER_PORT = 9090;
  private static final InetSocketAddress FIRST_INSTANCE = serverInstance(1);
  private static final InetSocketAddress SECOND_INSTANCE = serverInstance(2);
  // The worker looks the server's host name up again every five seconds.
  private static final Duration LOOKUP_INTERVAL = Duration.ofSeconds(5);
  private static final Duration ACCEPTANCE_TIMEOUT = Duration.ofMinutes(1);
  private static final Duration EVENT_LIMIT = Duration.ofSeconds(10);
  // Two copies fit beside the reserve and the 256 MiB of each of the worker's two slots.
  private static final long TWO_COPIES_HEAP_BYTES = 1536L * 1024 * 1024;

  @TempDir Path tempDir;

  private final ScriptedWorkerRuntime runtime = new ScriptedWorkerRuntime();
  private final ScriptedProcessLauncher launcher = ScriptedProcessLauncher.running();

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(tempDir.resolve("movie.mkv"), "media");
  }

  @Test
  @DisplayName(
      "Should open a session that registers the worker's full capacities when a lookup finds a new"
          + " address")
  void shouldOpenASessionThatRegistersTheWorkersFullCapacitiesWhenALookupFindsANewAddress()
      throws Exception {
    runtime.resolveTo(FIRST_INSTANCE);
    try (var worker = worker(launcher)) {
      worker.start(SERVER, SERVER_PORT);
      runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);

      runtime.lookupTimer().advance(LOOKUP_INTERVAL);

      var first = runtime.connection(FIRST_INSTANCE);
      var second = runtime.connection(SECOND_INSTANCE);
      assertThat(second.registration()).isEqualTo(first.registration());
      assertThat(second.registration().getAvailableSlots()).isEqualTo(2);
      assertThat(second.workerSessionId()).isNotEqualTo(first.workerSessionId());
      assertThat(first.isShutdown()).isFalse();
    }
  }

  @Test
  @DisplayName("Should keep every session when a lookup fails")
  void shouldKeepEverySessionWhenALookupFails() throws Exception {
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);
    try (var worker = worker(launcher)) {
      worker.start(SERVER, SERVER_PORT);
      runtime.failLookups();

      runtime.lookupTimer().advance(LOOKUP_INTERVAL);

      assertThat(List.of(runtime.connection(FIRST_INSTANCE), runtime.connection(SECOND_INSTANCE)))
          .noneMatch(Connection::isShutdown);
      assertThat(worker.hasAcceptedSession()).isTrue();
    }
  }

  @Test
  @DisplayName("Should open a session for a new address when a lookup succeeds after one failed")
  void shouldOpenASessionForANewAddressWhenALookupSucceedsAfterOneFailed() throws Exception {
    runtime.resolveTo(FIRST_INSTANCE);
    try (var worker = worker(launcher)) {
      worker.start(SERVER, SERVER_PORT);
      runtime.failLookups();
      runtime.lookupTimer().advance(LOOKUP_INTERVAL);
      runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);

      runtime.lookupTimer().advance(LOOKUP_INTERVAL);

      assertThat(runtime.connection(SECOND_INSTANCE).registration())
          .isEqualTo(runtime.connection(FIRST_INSTANCE).registration());
    }
  }

  @Test
  @DisplayName(
      "Should keep the session of an address until the session ends when the address leaves the"
          + " lookup")
  void shouldKeepTheSessionOfAnAddressUntilTheSessionEndsWhenTheAddressLeavesTheLookup()
      throws Exception {
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);
    var job = variantJobBuilder().build();
    try (var worker = worker(launcher)) {
      worker.start(SERVER, SERVER_PORT);
      var second = runtime.connection(SECOND_INSTANCE);
      startVariant(second, job);
      runtime.resolveTo(FIRST_INSTANCE);

      runtime.lookupTimer().advance(LOOKUP_INTERVAL);

      assertThat(second.isShutdown()).isFalse();
      assertThat(processOf(job).isAlive()).isTrue();
      second.complete();
      runtime.lookupTimer().advance(LOOKUP_INTERVAL);
      assertThat(runtime.connection(SECOND_INSTANCE)).isSameAs(second);
    }
  }

  @ParameterizedTest
  @EnumSource(SessionEnd.class)
  @DisplayName(
      "Should stop only the job attempts of the session that ends when another session remains")
  void shouldStopOnlyTheJobAttemptsOfTheSessionThatEndsWhenAnotherSessionRemains(SessionEnd end)
      throws Exception {
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);
    var lost = variantJobBuilder().build();
    var kept = variantJobBuilder().build();
    try (var worker = worker(launcher)) {
      worker.start(SERVER, SERVER_PORT);
      startVariant(runtime.connection(FIRST_INSTANCE), lost);
      startVariant(runtime.connection(SECOND_INSTANCE), kept);

      end.of(runtime.connection(FIRST_INSTANCE));

      assertThat(processOf(lost).stdinText()).isEqualTo("q");
      assertThat(processOf(lost).isAlive()).isFalse();
      assertThat(processOf(kept).isAlive()).isTrue();
      assertThat(runtime.connection(FIRST_INSTANCE).isShutdown()).isTrue();
      assertThat(worker.hasAcceptedSession()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should finish the end of a session when FFmpeg launches slowly for another server instance")
  void shouldFinishTheEndOfASessionWhenFfmpegLaunchesSlowlyForAnotherServerInstance()
      throws Exception {
    var ending = variantJobBuilder().build();
    var slowLaunch = new Gate();
    var slowExit =
        ScriptedProcessLauncher.runningProcessBuilder()
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var slowLauncher =
        new ScriptedProcessLauncher(jobAttemptId -> {
          if (jobAttemptId.equals(fromProto(ending.getJobAttemptId()))) {
            return slowExit;
          }

          slowLaunch.pass();
          return ScriptedProcessLauncher.runningProcessBuilder().build();
        });
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);
    try (var worker = worker(slowLauncher)) {
      worker.start(SERVER, SERVER_PORT);
      startVariant(runtime.connection(SECOND_INSTANCE), ending);
      var end =
          CompletableFuture.runAsync(
              () -> runtime.connection(SECOND_INSTANCE).fail("the server instance went away"));
      slowExit.exitAwaited().get(EVENT_LIMIT.toSeconds(), TimeUnit.SECONDS);
      var start =
          CompletableFuture.runAsync(
              () -> startVariant(runtime.connection(FIRST_INSTANCE), variantJobBuilder().build()));
      slowLaunch.awaitArrival();

      slowExit.exit();

      try {
        assertThat(end).succeedsWithin(EVENT_LIMIT);
        assertThat(start).isNotDone();
      } finally {
        slowLaunch.open();
      }
    }
  }

  @Test
  @DisplayName(
      "Should upload and report a job attempt's segments through its own session when the worker"
          + " holds two sessions")
  void shouldUploadAndReportAJobAttemptsSegmentsThroughItsOwnSessionWhenTheWorkerHoldsTwoSessions()
      throws Exception {
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);
    var firstJob = variantJobBuilder().build();
    var secondJob = variantJobBuilder().build();
    try (var worker = worker(ScriptedProcessLauncher.writing(ENCODED_RECORDING))) {
      worker.start(SERVER, SERVER_PORT);
      var first = runtime.connection(FIRST_INSTANCE);
      var second = runtime.connection(SECOND_INSTANCE);

      startVariant(first, firstJob);
      startVariant(second, secondJob);

      // The producers upload and complete on their own threads, which offer no hook.
      await()
          .atMost(EVENT_LIMIT)
          .until(() ->
              eventsOf(first).contains(EventCase.JOB_ATTEMPT_COMPLETED)
                  && eventsOf(second).contains(EventCase.JOB_ATTEMPT_COMPLETED));
      assertCarriesOnly(first, firstJob);
      assertCarriesOnly(second, secondJob);
    }
  }

  @Test
  @DisplayName("Should exit with the last session's end when every session has ended")
  void shouldExitWithTheLastSessionsEndWhenEverySessionHasEnded() throws Exception {
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);
    try (var worker = worker(launcher)) {
      worker.start(SERVER, SERVER_PORT);
      runtime.connection(FIRST_INSTANCE).fail("the first server instance went away");
      runtime.connection(SECOND_INSTANCE).fail("the second server instance went away");

      assertThatThrownBy(worker::awaitDisconnection)
          .isInstanceOf(WorkerJobException.class)
          .hasRootCauseMessage("UNAVAILABLE: the second server instance went away");
      assertThat(worker.hasAcceptedSession()).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should reopen the session of an address that still resolves when its session has ended")
  void shouldReopenTheSessionOfAnAddressThatStillResolvesWhenItsSessionHasEnded() throws Exception {
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);
    try (var worker = worker(launcher)) {
      worker.start(SERVER, SERVER_PORT);
      var ended = runtime.connection(FIRST_INSTANCE);
      ended.fail("the first server instance restarted");

      runtime.lookupTimer().advance(LOOKUP_INTERVAL);

      var reopened = runtime.connection(FIRST_INSTANCE);
      assertThat(reopened).isNotSameAs(ended);
      assertThat(reopened.workerSessionId()).isNotNull();
      runtime.connection(SECOND_INSTANCE).complete();
      assertThat(worker.hasAcceptedSession()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should exit when no accepted session remains and the server does not accept a waiting"
          + " session in time")
  void shouldExitWhenNoAcceptedSessionRemainsAndTheServerDoesNotAcceptAWaitingSessionInTime()
      throws Exception {
    runtime.resolveTo(FIRST_INSTANCE);
    runtime.withholdAcceptanceAt(SECOND_INSTANCE);
    try (var worker = worker(launcher)) {
      worker.start(SERVER, SERVER_PORT);
      runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);
      runtime.lookupTimer().advance(LOOKUP_INTERVAL);
      runtime.resolveTo(SECOND_INSTANCE);
      runtime.connection(FIRST_INSTANCE).fail("the first server instance went away");
      assertThat(worker.hasAcceptedSession()).isFalse();
      assertThat(runtime.connection(SECOND_INSTANCE).isShutdown()).isFalse();

      runtime.lookupTimer().advance(ACCEPTANCE_TIMEOUT);

      assertThatThrownBy(worker::awaitDisconnection)
          .isInstanceOf(WorkerJobException.class)
          .hasRootCauseInstanceOf(SessionAcceptanceTimeoutException.class);
      assertThat(runtime.connection(SECOND_INSTANCE).isShutdown()).isTrue();
    }
  }

  @Test
  @DisplayName("Should become ready again when the server accepts a waiting session in time")
  void shouldBecomeReadyAgainWhenTheServerAcceptsAWaitingSessionInTime() throws Exception {
    runtime.resolveTo(FIRST_INSTANCE);
    runtime.withholdAcceptanceAt(SECOND_INSTANCE);
    try (var worker = worker(launcher)) {
      worker.start(SERVER, SERVER_PORT);
      runtime.resolveTo(SECOND_INSTANCE);
      runtime.lookupTimer().advance(LOOKUP_INTERVAL);
      runtime.connection(FIRST_INSTANCE).fail("the first server instance went away");

      runtime.connection(SECOND_INSTANCE).accept();
      runtime.lookupTimer().advance(ACCEPTANCE_TIMEOUT);

      assertThat(worker.hasAcceptedSession()).isTrue();
      assertThat(runtime.connection(SECOND_INSTANCE).isShutdown()).isFalse();
    }
  }

  @Test
  @DisplayName("Should keep waiting for acceptance when the first lookup fails at startup")
  void shouldKeepWaitingForAcceptanceWhenTheFirstLookupFailsAtStartup() throws Exception {
    runtime.failLookups();
    try (var worker = worker(launcher);
        var starts = Executors.newVirtualThreadPerTaskExecutor()) {
      var start =
          starts.submit(() -> {
            worker.start(SERVER, SERVER_PORT);
            return null;
          });
      runtime.awaitLookups(1);
      runtime.withholdAcceptanceAt(FIRST_INSTANCE);
      runtime.resolveTo(FIRST_INSTANCE);
      runtime.lookupTimer().advance(LOOKUP_INTERVAL);
      var opened = runtime.connection(FIRST_INSTANCE);
      assertThat(opened.registration().getAvailableSlots()).isEqualTo(2);
      assertThat(start).isNotDone();

      opened.accept();

      start.get();
      assertThat(worker.hasAcceptedSession()).isTrue();
    }
  }

  private TranscodeWorker worker(ScriptedProcessLauncher launcher) {
    return workerBuilder(tempDir)
        .configuration(
            workerConfigurationBuilder()
                .availableSlots(2)
                .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, tempDir))
                .sessionAcceptanceTimeout(ACCEPTANCE_TIMEOUT)
                .build())
        .runtime(runtime)
        .engine(engine(launcher))
        .maximumHeapBytes(TWO_COPIES_HEAP_BYTES)
        .build();
  }

  private ScriptedProcess processOf(VariantJob job) {
    return launcher.process(fromProto(job.getJobAttemptId()));
  }

  private static void assertCarriesOnly(Connection connection, VariantJob job) {
    assertThat(connection.uploads())
        .isNotEmpty()
        .allSatisfy(upload -> {
          assertThat(upload.metadata().getJobAttemptId()).isEqualTo(job.getJobAttemptId());
          assertThat(upload.metadata().getWorkerSessionId())
              .isEqualTo(connection.workerSessionId());
        });
    assertThat(eventsOf(connection))
        .containsExactly(EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    assertThat(
            connection.events().stream()
                .map(TranscodeWorkerSessionPerServerInstanceTest::jobAttemptOf)
                .flatMap(Optional::stream))
        .containsOnly(job.getJobAttemptId());
  }

  private static Optional<Uuid> jobAttemptOf(EstablishWorkerSessionRequest event) {
    return switch (event.getEventCase()) {
      case JOB_ATTEMPT_STARTED -> Optional.of(event.getJobAttemptStarted().getJobAttemptId());
      case JOB_ATTEMPT_COMPLETED -> Optional.of(event.getJobAttemptCompleted().getJobAttemptId());
      case JOB_ATTEMPT_FAILED -> Optional.of(event.getJobAttemptFailed().getJobAttemptId());
      case JOB_ATTEMPT_STOPPED -> Optional.of(event.getJobAttemptStopped().getJobAttemptId());
      default -> Optional.empty();
    };
  }

  private static List<EventCase> eventsOf(Connection connection) {
    return connection.events().stream()
        .map(EstablishWorkerSessionRequest::getEventCase)
        .filter(eventCase ->
            eventCase != EventCase.REGISTRATION
                && eventCase != EventCase.PROBE_CAPACITY_CHANGED
                && eventCase != EventCase.JOB_ATTEMPT_PROGRESS)
        .toList();
  }

  private enum SessionEnd {
    COMPLETED,
    FAILED;

    private void of(Connection connection) {
      Consumer<Connection> ending =
          switch (this) {
            case COMPLETED -> Connection::complete;
            case FAILED -> ended -> ended.fail("the server instance went away");
          };
      ending.accept(connection);
    }
  }
}
