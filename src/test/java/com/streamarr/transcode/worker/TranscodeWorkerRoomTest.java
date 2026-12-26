package com.streamarr.transcode.worker;

import static com.streamarr.transcode.engine.FfmpegRecordings.bytesOf;
import static com.streamarr.transcode.fakes.ScriptedProcessLauncher.runningProcessBuilder;
import static com.streamarr.transcode.fixtures.RecordingFixtures.ENCODED_RECORDING;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engineBuilder;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.acceptanceThatSendsViewerStatus;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.leftVariant;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.neededVariant;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.playingFrom;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.seekingTo;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.start;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.startCommand;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.startThatMayStopALeftVariant;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.startWithViewerStatus;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.updateViewerStatus;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.serverInstance;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.stopVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest.EventCase;
import build.buf.gen.streamarr.transcode.v1.JobAttemptFailure;
import build.buf.gen.streamarr.transcode.v1.JobAttemptPurpose;
import build.buf.gen.streamarr.transcode.v1.JobAttemptStopReason;
import build.buf.gen.streamarr.transcode.v1.JobAttemptStopped;
import build.buf.gen.streamarr.transcode.v1.PreemptionPolicy;
import build.buf.gen.streamarr.transcode.v1.StartVariantCommand;
import build.buf.gen.streamarr.transcode.v1.TranscodeMode;
import build.buf.gen.streamarr.transcode.v1.Uuid;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.WorkerSessionAccepted;
import com.streamarr.transcode.fakes.ManualScheduledExecutor;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime.Connection;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * How a full worker makes room for a start by stopping a left variant, for two server instances
 * that send viewer status. The timeout abandons the test's thread, because an interrupt ends no
 * wait for a monitor.
 */
@Tag("UnitTest")
@DisplayName("Transcode Worker Room Tests")
@Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TranscodeWorkerRoomTest {

  private static final InetSocketAddress FIRST_INSTANCE = serverInstance(1);
  private static final InetSocketAddress SECOND_INSTANCE = serverInstance(2);
  // The heap that the worker keeps for itself, and what each job attempt holds of the rest.
  private static final long HEAP_RESERVE_BYTES = 512L * 1024 * 1024;
  private static final long PRODUCER_BYTES = 256L * 1024 * 1024;
  private static final JobAttemptStopReason MADE_ROOM =
      JobAttemptStopReason.JOB_ATTEMPT_STOP_REASON_MADE_ROOM;
  private static final JobAttemptFailure ENCODE_CAP_REACHED =
      JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED;
  private static final int A_LATER_PURPOSE = 99;
  private static final int A_LATER_POLICY = 99;
  private static final Duration FAR_POSITION = Duration.ofMinutes(30);
  private static final Duration LONGEST_WAIT = Duration.ofSeconds(5);

  @TempDir Path tempDir;

  private final ScriptedWorkerRuntime runtime =
      ScriptedWorkerRuntime.accepting(acceptanceThatSendsViewerStatus());
  private final ScriptedProcessLauncher launcher = new ScriptedProcessLauncher(this::launch);
  private final ManualScheduledExecutor time = new ManualScheduledExecutor();
  private final VariantJob left = encode();
  private final VariantJob needed = encode();
  private final VariantJob next = encode();
  // Its FFmpeg takes the quit command and exits when the test says so.
  private final VariantJob slowlyLeft = encode();
  private final VariantJob failingStart = encode();
  private final VariantJob writing = encode();
  // Its FFmpeg writes nothing and ignores its termination.
  private final VariantJob stalled = encode();

  private Duration stallTimeout = Duration.ofMinutes(1);

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(tempDir.resolve("movie.mkv"), "media");
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);
  }

  @Test
  @DisplayName("Should say that it chooses pauses and makes room when it registers")
  void shouldSayThatItChoosesPausesAndMakesRoomWhenItRegisters() throws Exception {
    try (var _ = startedWorker(1)) {
      assertThat(first().registration().getCapabilities().getChoosesPausesAndMakesRoom()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should stop another server instance's left variant and tell it why when a start needs the"
          + " room")
  void shouldStopAnotherServerInstancesLeftVariantAndTellItWhyWhenAStartNeedsTheRoom()
      throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), left, leftVariant());

      startThatMayStopALeftVariant(first(), needed);

      assertThat(awaitStopReason(second(), left)).isEqualTo(MADE_ROOM);
      awaitStarted(first(), needed);
      assertThat(processOf(left).isAlive()).isFalse();
      assertThat(processOf(needed).isAlive()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should give the room to one start and refuse the other when two server instances ask for it"
          + " at the same time")
  void shouldGiveTheRoomToOneStartAndRefuseTheOtherWhenTwoServerInstancesAskForItAtTheSameTime()
      throws Exception {
    var together = new CyclicBarrier(2);
    try (var _ = startedWorker(1);
        var servers = Executors.newVirtualThreadPerTaskExecutor()) {
      startWithViewerStatus(second(), slowlyLeft, leftVariant());

      var starts =
          List.of(
              servers.submit(() -> {
                together.await();
                startThatMayStopALeftVariant(first(), needed);
                return null;
              }),
              servers.submit(() -> {
                together.await();
                startThatMayStopALeftVariant(second(), next);
                return null;
              }));
      for (var delivered : starts) {
        delivered.get();
      }

      processOf(slowlyLeft).exit();
      assertThat(List.of(awaitAnswer(first(), needed), awaitAnswer(second(), next)))
          .containsExactlyInAnyOrder(EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
    }
  }

  @Test
  @DisplayName(
      "Should refuse a start at once when another start already waits for the only left variant's"
          + " room")
  void shouldRefuseAStartAtOnceWhenAnotherStartAlreadyWaitsForTheOnlyLeftVariantsRoom()
      throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), slowlyLeft, leftVariant());
      startThatMayStopALeftVariant(first(), needed);

      startThatMayStopALeftVariant(second(), next);

      assertRefused(second(), next, ENCODE_CAP_REACHED);
      processOf(slowlyLeft).exit();
      awaitStarted(first(), needed);
    }
  }

  @Test
  @DisplayName(
      "Should keep a left variant running when its stream session's requested variant does not run"
          + " yet")
  void shouldKeepALeftVariantRunningWhenItsStreamSessionsRequestedVariantDoesNotRunYet()
      throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), left, leftVariant().setRequestedVariantRuns(false));

      startThatMayStopALeftVariant(first(), needed);

      assertRefused(first(), needed, ENCODE_CAP_REACHED);
      assertThat(processOf(left).isAlive()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should stop the left variant for its own stream session's requested variant when that one"
          + " does not run yet")
  void shouldStopTheLeftVariantForItsOwnStreamSessionsRequestedVariantWhenThatOneDoesNotRunYet()
      throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(first(), left, leftVariant().setRequestedVariantRuns(false));

      startThatMayStopALeftVariant(first(), ofTheStreamSessionOf(left));

      assertThat(awaitStopReason(first(), left)).isEqualTo(MADE_ROOM);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @DisplayName(
      "Should stop the left variant of the start's own stream session when another left variant"
          + " could make room too")
  void shouldStopTheLeftVariantOfTheStartsOwnStreamSessionWhenAnotherOneCouldMakeRoomToo(
      boolean ownIdComesFirst) throws Exception {
    // The worker may look at its job attempts in the order of their ids, so each comes first once.
    var own = withId(ownIdComesFirst ? 1 : 2);
    var another = withId(ownIdComesFirst ? 2 : 1);
    try (var _ = startedWorker(2)) {
      startWithViewerStatus(first(), own, leftVariant());
      startWithViewerStatus(second(), another, leftVariant());

      startThatMayStopALeftVariant(first(), ofTheStreamSessionOf(own));

      assertThat(awaitStopReason(first(), own)).isEqualTo(MADE_ROOM);
      assertThat(processOf(another).isAlive()).isTrue();
    }
  }

  @Test
  @DisplayName("Should refuse an encode and keep a left copy running when only the copy is left")
  void shouldRefuseAnEncodeAndKeepALeftCopyRunningWhenOnlyTheCopyIsLeft() throws Exception {
    var leftCopy = variantJobBuilder().build();
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), leftCopy, leftVariant());
      startWithViewerStatus(second(), next, neededVariant());

      startThatMayStopALeftVariant(first(), needed);

      assertRefused(first(), needed, ENCODE_CAP_REACHED);
      assertThat(processOf(leftCopy).isAlive()).isTrue();
      assertThat(processOf(next).isAlive()).isTrue();
    }
  }

  @Test
  @DisplayName("Should refuse a copy and keep a left encode running when only the encode is left")
  void shouldRefuseACopyAndKeepALeftEncodeRunningWhenOnlyTheEncodeIsLeft() throws Exception {
    var runningCopy = variantJobBuilder().build();
    var neededCopy = variantJobBuilder().build();
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), left, leftVariant());
      startWithViewerStatus(second(), runningCopy, neededVariant());

      startThatMayStopALeftVariant(first(), neededCopy);

      assertRefused(first(), neededCopy, JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED);
      assertThat(processOf(left).isAlive()).isTrue();
      assertThat(processOf(runningCopy).isAlive()).isTrue();
    }
  }

  @Test
  @DisplayName("Should stop a left copy when a copy needs its memory")
  void shouldStopALeftCopyWhenACopyNeedsItsMemory() throws Exception {
    var leftCopy = variantJobBuilder().build();
    var neededCopy = variantJobBuilder().build();
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), leftCopy, leftVariant());

      startThatMayStopALeftVariant(first(), neededCopy);

      assertThat(awaitStopReason(second(), leftCopy)).isEqualTo(MADE_ROOM);
      awaitStarted(first(), neededCopy);
    }
  }

  @ParameterizedTest
  @ValueSource(
      ints = {
        PreemptionPolicy.PREEMPTION_POLICY_NEVER_VALUE,
        PreemptionPolicy.PREEMPTION_POLICY_UNSPECIFIED_VALUE,
        A_LATER_POLICY
      })
  @DisplayName("Should stop no left variant when the start does not allow it")
  void shouldStopNoLeftVariantWhenTheStartDoesNotAllowIt(int policy) throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), left, leftVariant());

      start(
          first(),
          StartVariantCommand.newBuilder()
              .setJob(needed)
              .setViewerStatus(neededVariant())
              .setPreemptionPolicyValue(policy));

      assertRefused(first(), needed, ENCODE_CAP_REACHED);
      assertThat(processOf(left).isAlive()).isTrue();
    }
  }

  @Test
  @DisplayName("Should stop no left variant when a place is free")
  void shouldStopNoLeftVariantWhenAPlaceIsFree() throws Exception {
    try (var _ = startedWorker(2)) {
      startWithViewerStatus(second(), left, leftVariant());

      startThatMayStopALeftVariant(first(), needed);

      assertThat(processOf(needed).isAlive()).isTrue();
      assertThat(processOf(left).isAlive()).isTrue();
    }
  }

  @ParameterizedTest
  @ValueSource(
      ints = {
        JobAttemptPurpose.JOB_ATTEMPT_PURPOSE_NEEDED_VARIANT_VALUE,
        JobAttemptPurpose.JOB_ATTEMPT_PURPOSE_UNSPECIFIED_VALUE,
        A_LATER_PURPOSE
      })
  @DisplayName("Should refuse the start when no job attempt is said to be a left variant")
  void shouldRefuseTheStartWhenNoJobAttemptIsSaidToBeALeftVariant(int purpose) throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), next, neededVariant().setPurposeValue(purpose));

      startThatMayStopALeftVariant(first(), needed);

      assertRefused(first(), needed, ENCODE_CAP_REACHED);
      assertThat(processOf(next).isAlive()).isTrue();
    }
  }

  @Test
  @DisplayName("Should keep a job attempt running when its viewer status has revision 0")
  void shouldKeepAJobAttemptRunningWhenItsViewerStatusHasRevision0() throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), left, leftVariant().setRevision(0));

      startThatMayStopALeftVariant(first(), needed);

      assertRefused(first(), needed, ENCODE_CAP_REACHED);
      assertThat(processOf(left).isAlive()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should stop a left variant when a viewer status with a positive revision follows one with"
          + " revision 0")
  void shouldStopALeftVariantWhenAViewerStatusWithAPositiveRevisionFollowsOneWithRevision0()
      throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), left, neededVariant().setRevision(0));
      updateViewerStatus(second(), left, leftVariant().setRevision(1));

      startThatMayStopALeftVariant(first(), needed);

      assertThat(awaitStopReason(second(), left)).isEqualTo(MADE_ROOM);
    }
  }

  @Test
  @DisplayName("Should keep a job attempt running when its server instance sends no viewer status")
  void shouldKeepAJobAttemptRunningWhenItsServerInstanceSendsNoViewerStatus() throws Exception {
    runtime.acceptAt(SECOND_INSTANCE, WorkerSessionAccepted.newBuilder());
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), left, leftVariant());

      startThatMayStopALeftVariant(first(), needed);

      assertRefused(first(), needed, ENCODE_CAP_REACHED);
      assertThat(processOf(left).isAlive()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should keep a left variant running when its player asked for it again before the start"
          + " arrives")
  void shouldKeepALeftVariantRunningWhenItsPlayerAskedForItAgainBeforeTheStartArrives()
      throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), left, leftVariant());
      updateViewerStatus(second(), left, neededVariant().setRevision(2));

      startThatMayStopALeftVariant(first(), needed);

      assertRefused(first(), needed, ENCODE_CAP_REACHED);
      assertThat(processOf(left).isAlive()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should still report that a left variant made room when its player asks for it again while it"
          + " stops")
  void shouldStillReportThatALeftVariantMadeRoomWhenItsPlayerAsksForItAgainWhileItStops()
      throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), slowlyLeft, leftVariant());
      startThatMayStopALeftVariant(first(), needed);

      updateViewerStatus(second(), slowlyLeft, neededVariant().setRevision(2));

      processOf(slowlyLeft).exit();
      assertThat(awaitStopReason(second(), slowlyLeft)).isEqualTo(MADE_ROOM);
      awaitStarted(first(), needed);
    }
  }

  @Test
  @DisplayName(
      "Should report a left variant once when its server instance stops it while it makes room")
  void shouldReportALeftVariantOnceWhenItsServerInstanceStopsItWhileItMakesRoom() throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), slowlyLeft, leftVariant());
      startThatMayStopALeftVariant(first(), needed);

      stopVariant(second(), slowlyLeft);

      processOf(slowlyLeft).exit();
      awaitStarted(first(), needed);
      assertThat(stopsOf(second(), slowlyLeft))
          .extracting(JobAttemptStopped::getReason)
          .containsExactly(MADE_ROOM);
    }
  }

  @Test
  @DisplayName("Should keep the start waiting when the left variant's FFmpeg has not exited yet")
  void shouldKeepTheStartWaitingWhenTheLeftVariantsFfmpegHasNotExitedYet() throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), slowlyLeft, leftVariant());

      startThatMayStopALeftVariant(first(), needed);

      assertThat(launcher.hasLaunched(idOf(needed))).isFalse();
      assertThat(stopsOf(second(), slowlyLeft)).isEmpty();
      processOf(slowlyLeft).exit();
      awaitStarted(first(), needed);
    }
  }

  @Test
  @DisplayName(
      "Should store media segments and start a copy of another server instance when a start waits"
          + " for room")
  void shouldStoreMediaSegmentsAndStartACopyOfAnotherServerInstanceWhenAStartWaitsForRoom()
      throws Exception {
    var copy = variantJobBuilder().build();
    try (var _ = startedWorker(2)) {
      second().withholdAcknowledgements();
      startWithViewerStatus(second(), writing, neededVariant());
      startWithViewerStatus(second(), slowlyLeft, leftVariant());
      startThatMayStopALeftVariant(first(), needed);

      second().acknowledgeNextUploads(writing.getJobAttemptId(), 3);
      startWithViewerStatus(second(), copy, neededVariant());

      assertThat(processOf(copy).isAlive()).isTrue();
      assertThat(launcher.hasLaunched(idOf(needed))).isFalse();
      processOf(slowlyLeft).exit();
      awaitStarted(first(), needed);
    }
  }

  @ParameterizedTest
  @EnumSource(WaitEnd.class)
  @DisplayName(
      "Should free the room and still say that the left variant made it when the start stops"
          + " waiting")
  void shouldFreeTheRoomAndStillSayThatTheLeftVariantMadeItWhenTheStartStopsWaiting(WaitEnd end)
      throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), slowlyLeft, leftVariant());
      startThatMayStopALeftVariant(first(), needed);

      end.of(first(), needed);

      processOf(slowlyLeft).exit();
      assertThat(awaitStopReason(second(), slowlyLeft)).isEqualTo(MADE_ROOM);
      startWithViewerStatus(second(), next, neededVariant());
      assertThat(processOf(next).isAlive()).isTrue();
      assertThat(launcher.hasLaunched(idOf(needed))).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should report a stop without a reason when the server stops a start that waits for room")
  void shouldReportAStopWithoutAReasonWhenTheServerStopsAStartThatWaitsForRoom() throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), slowlyLeft, leftVariant());
      startThatMayStopALeftVariant(first(), needed);

      stopVariant(first(), needed);

      assertThat(stopsOf(first(), needed))
          .extracting(JobAttemptStopped::getReason)
          .containsExactly(JobAttemptStopReason.JOB_ATTEMPT_STOP_REASON_UNSPECIFIED);
      processOf(slowlyLeft).exit();
    }
  }

  @Test
  @DisplayName("Should refuse the waiting start when the left variant has not made room after 5 s")
  void shouldRefuseTheWaitingStartWhenTheLeftVariantHasNotMadeRoomAfter5S() throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), slowlyLeft, leftVariant());
      startThatMayStopALeftVariant(first(), needed);

      runtime.roomTimer().advance(LONGEST_WAIT.minusNanos(1));
      assertThat(first().events()).noneMatch(event -> isAbout(event, needed));
      runtime.roomTimer().advance(Duration.ofNanos(1));

      assertRefused(first(), needed, ENCODE_CAP_REACHED);
      processOf(slowlyLeft).exit();
      assertThat(awaitStopReason(second(), slowlyLeft)).isEqualTo(MADE_ROOM);
      assertThat(launcher.hasLaunched(idOf(needed))).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should keep the room taken when the start was refused and the left variant's FFmpeg still"
          + " runs")
  void shouldKeepTheRoomTakenWhenTheStartWasRefusedAndTheLeftVariantsFfmpegStillRuns()
      throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), slowlyLeft, leftVariant());
      startThatMayStopALeftVariant(first(), needed);
      runtime.roomTimer().advance(LONGEST_WAIT);

      startWithViewerStatus(second(), next, neededVariant());

      assertRefused(second(), next, ENCODE_CAP_REACHED);
      processOf(slowlyLeft).exit();
    }
  }

  @Test
  @DisplayName("Should keep a start running past 5 s when its room was free in time")
  void shouldKeepAStartRunningPast5SWhenItsRoomWasFreeInTime() throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), left, leftVariant());
      startThatMayStopALeftVariant(first(), needed);
      awaitStarted(first(), needed);

      runtime.roomTimer().advance(LONGEST_WAIT);

      assertThat(processOf(needed).isAlive()).isTrue();
      assertThat(first().events()).noneMatch(EstablishWorkerSessionRequest::hasJobAttemptFailed);
    }
  }

  @Test
  @DisplayName(
      "Should give the room to the next start when the start that it was made for stops waiting")
  void shouldGiveTheRoomToTheNextStartWhenTheStartThatItWasMadeForStopsWaiting() throws Exception {
    try (var _ = startedWorker(2)) {
      startWithViewerStatus(second(), left, neededVariant());
      startWithViewerStatus(second(), slowlyLeft, leftVariant());
      startThatMayStopALeftVariant(first(), needed);
      updateViewerStatus(second(), left, leftVariant().setRevision(2));
      stopVariant(first(), needed);

      startThatMayStopALeftVariant(first(), next);

      processOf(slowlyLeft).exit();
      awaitStarted(first(), next);
      assertThat(processOf(left).isAlive()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should let the next start wait 5 s of its own when it takes the room of a start that stopped"
          + " waiting")
  void shouldLetTheNextStartWait5SOfItsOwnWhenItTakesTheRoomOfAStartThatStoppedWaiting()
      throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), slowlyLeft, leftVariant());
      startThatMayStopALeftVariant(first(), needed);
      runtime.roomTimer().advance(Duration.ofSeconds(4));
      stopVariant(first(), needed);
      startThatMayStopALeftVariant(first(), next);

      runtime.roomTimer().advance(LONGEST_WAIT.minusNanos(1));
      assertThat(first().events()).noneMatch(event -> isAbout(event, next));
      runtime.roomTimer().advance(Duration.ofNanos(1));

      assertRefused(first(), next, ENCODE_CAP_REACHED);
      processOf(slowlyLeft).exit();
    }
  }

  @Test
  @DisplayName(
      "Should have a free place when the server answers the report of a left variant's stop with"
          + " another start")
  void shouldHaveAFreePlaceWhenTheServerAnswersTheReportOfALeftVariantsStopWithAnotherStart()
      throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), slowlyLeft, leftVariant());
      startThatMayStopALeftVariant(first(), needed);
      stopVariant(first(), needed);
      second()
          .deliverWhenTheWorkerSends(
              event -> event.hasJobAttemptStopped() && isAbout(event, slowlyLeft),
              startCommand(second(), StartVariantCommand.newBuilder().setJob(next)));

      processOf(slowlyLeft).exit();

      awaitStarted(second(), next);
      assertThat(processOf(next).isAlive()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should keep a left variant running when the start's worker session has already ended")
  void shouldKeepALeftVariantRunningWhenTheStartsWorkerSessionHasAlreadyEnded() throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), left, leftVariant());
      first().fail("the server instance went away");

      startThatMayStopALeftVariant(first(), needed);

      assertThat(processOf(left).isAlive()).isTrue();
      assertThat(launcher.hasLaunched(idOf(needed))).isFalse();
    }
  }

  @Test
  @DisplayName("Should free the room when the start that waited for it fails")
  void shouldFreeTheRoomWhenTheStartThatWaitedForItFails() throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), left, leftVariant());

      startThatMayStopALeftVariant(first(), failingStart);

      assertThat(awaitStopReason(second(), left)).isEqualTo(MADE_ROOM);
      assertThat(awaitFailure(first(), failingStart))
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
      startWithViewerStatus(second(), next, neededVariant());
      assertThat(processOf(next).isAlive()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should begin the waiting start when the left variant's worker session ends while it stops")
  void shouldBeginTheWaitingStartWhenTheLeftVariantsWorkerSessionEndsWhileItStops()
      throws Exception {
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), slowlyLeft, leftVariant());
      startThatMayStopALeftVariant(first(), needed);

      second().fail("the server instance went away");

      processOf(slowlyLeft).exit();
      awaitStarted(first(), needed);
    }
  }

  @Test
  @DisplayName("Should never begin a waiting start when the worker closes")
  void shouldNeverBeginAWaitingStartWhenTheWorkerCloses() throws Exception {
    var worker = startedWorker(2);
    startWithViewerStatus(second(), next, neededVariant());
    startWithViewerStatus(second(), slowlyLeft, leftVariant());
    startThatMayStopALeftVariant(first(), needed);

    var closed = CompletableFuture.runAsync(worker::close, Thread.ofVirtual()::start);
    // The close has ended every wait before it asks another job attempt's FFmpeg to quit.
    processOf(next).onExit().join();
    processOf(slowlyLeft).exit();

    closed.join();
    assertThat(launcher.hasLaunched(idOf(needed))).isFalse();
  }

  @Test
  @DisplayName(
      "Should report the failure of a left variant that had failed when the worker chose it to make"
          + " room")
  void shouldReportTheFailureOfALeftVariantThatHadFailedWhenTheWorkerChoseItToMakeRoom()
      throws Exception {
    stallTimeout = Duration.ofMillis(1);
    try (var _ = startedWorker(1)) {
      startWithViewerStatus(second(), stalled, leftVariant());
      // The producer has recorded the stall, and waits for the exit of the FFmpeg that it ends.
      processOf(stalled).exitAwaitedWithinABound().join();

      startThatMayStopALeftVariant(first(), needed);

      processOf(stalled).exit();
      assertThat(awaitFailure(second(), stalled))
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      awaitStarted(first(), needed);
      assertThat(stopsOf(second(), stalled)).isEmpty();
    }
  }

  @Test
  @DisplayName("Should stop a left variant that is paused when a start needs its room")
  void shouldStopALeftVariantThatIsPausedWhenAStartNeedsItsRoom() throws Exception {
    try (var _ = startedWorker(2)) {
      second().withholdAcknowledgements();
      startWithViewerStatus(
          second(),
          writing,
          leftVariant().setAdvancingMediaTime(ProtoDuration.protoDuration(Duration.ZERO)));
      storeThreeMediaSegments(second(), writing);
      startWithViewerStatus(first(), next, seekingTo(FAR_POSITION));
      assertThat(processOf(writing).isPausedBySignal()).isTrue();

      startThatMayStopALeftVariant(first(), needed);

      assertThat(awaitStopReason(second(), writing)).isEqualTo(MADE_ROOM);
      awaitStarted(first(), needed);
    }
  }

  @Test
  @DisplayName(
      "Should pause a job attempt for a seek only as long as its start waits when the server then"
          + " stops the start")
  void shouldPauseAJobAttemptForASeekOnlyAsLongAsItsStartWaitsWhenTheServerThenStopsTheStart()
      throws Exception {
    try (var _ = startedWorker(2)) {
      second().withholdAcknowledgements();
      startWithViewerStatus(second(), writing, playingFrom(Duration.ZERO));
      storeThreeMediaSegments(second(), writing);
      startWithViewerStatus(second(), slowlyLeft, leftVariant());

      start(
          first(),
          StartVariantCommand.newBuilder()
              .setJob(needed)
              .setViewerStatus(seekingTo(FAR_POSITION))
              .setPreemptionPolicy(PreemptionPolicy.PREEMPTION_POLICY_LEFT_VARIANT));

      assertThat(processOf(writing).isPausedBySignal()).isTrue();
      stopVariant(first(), needed);
      assertThat(processOf(writing).isPausedBySignal()).isFalse();
      processOf(slowlyLeft).exit();
    }
  }

  // The initialization segment comes before the first media segment.
  private static void storeThreeMediaSegments(Connection connection, VariantJob job)
      throws InterruptedException {
    connection.acknowledgeNextUploads(job.getJobAttemptId(), 4);
  }

  // The worker has refused the start already, without a wait.
  private void assertRefused(Connection connection, VariantJob job, JobAttemptFailure failure) {
    assertThat(connection.events())
        .filteredOn(event -> isAbout(event, job))
        .extracting(event -> event.getJobAttemptFailed().getFailure())
        .containsExactly(failure);
    assertThat(launcher.hasLaunched(idOf(job))).isFalse();
  }

  private static JobAttemptStopReason awaitStopReason(Connection connection, VariantJob job)
      throws InterruptedException {
    return connection
        .awaitEvent(event -> event.hasJobAttemptStopped() && isAbout(event, job))
        .getJobAttemptStopped()
        .getReason();
  }

  private static JobAttemptFailure awaitFailure(Connection connection, VariantJob job)
      throws InterruptedException {
    return connection
        .awaitEvent(event -> event.hasJobAttemptFailed() && isAbout(event, job))
        .getJobAttemptFailed()
        .getFailure();
  }

  private static void awaitStarted(Connection connection, VariantJob job)
      throws InterruptedException {
    connection.awaitEvent(event -> event.hasJobAttemptStarted() && isAbout(event, job));
  }

  // The first thing that the worker says about the job attempt.
  private static EventCase awaitAnswer(Connection connection, VariantJob job)
      throws InterruptedException {
    return connection.awaitEvent(event -> isAbout(event, job)).getEventCase();
  }

  private static List<JobAttemptStopped> stopsOf(Connection connection, VariantJob job) {
    return connection.events().stream()
        .filter(EstablishWorkerSessionRequest::hasJobAttemptStopped)
        .filter(event -> isAbout(event, job))
        .map(EstablishWorkerSessionRequest::getJobAttemptStopped)
        .toList();
  }

  private static boolean isAbout(EstablishWorkerSessionRequest event, VariantJob job) {
    return switch (event.getEventCase()) {
      case JOB_ATTEMPT_STARTED -> names(event.getJobAttemptStarted().getJobAttemptId(), job);
      case JOB_ATTEMPT_STOPPED -> names(event.getJobAttemptStopped().getJobAttemptId(), job);
      case JOB_ATTEMPT_FAILED -> names(event.getJobAttemptFailed().getJobAttemptId(), job);
      default -> false;
    };
  }

  private static boolean names(Uuid jobAttemptId, VariantJob job) {
    return jobAttemptId.equals(job.getJobAttemptId());
  }

  private static VariantJob encode() {
    return variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE).build();
  }

  private static VariantJob withId(long number) {
    return encode().toBuilder().setJobAttemptId(toProto(new UUID(0, number))).build();
  }

  private static VariantJob ofTheStreamSessionOf(VariantJob job) {
    return encode().toBuilder().setStreamSessionId(job.getStreamSessionId()).build();
  }

  private static UUID idOf(VariantJob job) {
    return fromProto(job.getJobAttemptId());
  }

  private ScriptedProcess launch(UUID jobAttemptId) throws IOException {
    if (jobAttemptId.equals(idOf(failingStart))) {
      throw new IOException("FFmpeg cannot start");
    }

    if (jobAttemptId.equals(idOf(slowlyLeft))) {
      return runningProcessBuilder().exitTiming(ExitTiming.WHEN_TEST_EXITS).build();
    }

    if (jobAttemptId.equals(idOf(stalled))) {
      return runningProcessBuilder()
          .exitTiming(ExitTiming.WHEN_TEST_EXITS)
          .ignoresTermination(true)
          .build();
    }

    if (jobAttemptId.equals(idOf(writing))) {
      return ffmpegThatWritesUntilItQuits();
    }

    return runningProcessBuilder().build();
  }

  // Writes everything but the last byte of its last media segment, so it stays alive until it is
  // asked to quit.
  private static ScriptedProcess ffmpegThatWritesUntilItQuits() {
    var output = bytesOf(ENCODED_RECORDING);
    return runningProcessBuilder().output(output).pauseAfter(output.length - 1).build();
  }

  private TranscodeWorker startedWorker(int slots) throws Exception {
    var worker =
        workerBuilder(tempDir)
            .configuration(
                workerConfigurationBuilder()
                    .availableSlots(slots)
                    .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, tempDir))
                    .build())
            .maximumHeapBytes(HEAP_RESERVE_BYTES + (slots + 1) * PRODUCER_BYTES)
            .runtime(runtime)
            .engine(engineBuilder(launcher).clock(time).encoderStallTimeout(stallTimeout).build())
            .clock(time)
            .pauseReleases(() -> time)
            .build();
    worker.start("localhost", 1);
    return worker;
  }

  private Connection first() {
    return runtime.connection(FIRST_INSTANCE);
  }

  private Connection second() {
    return runtime.connection(SECOND_INSTANCE);
  }

  private ScriptedProcess processOf(VariantJob job) {
    return launcher.process(idOf(job));
  }

  /** How a start stops waiting for room before the room is free. */
  private enum WaitEnd {
    THE_SERVER_STOPS_IT {
      @Override
      void of(Connection connection, VariantJob job) {
        stopVariant(connection, job);
      }
    },
    ITS_WORKER_SESSION_ENDS {
      @Override
      void of(Connection connection, VariantJob job) {
        connection.fail("the server instance went away");
      }
    };

    abstract void of(Connection connection, VariantJob job);
  }
}
