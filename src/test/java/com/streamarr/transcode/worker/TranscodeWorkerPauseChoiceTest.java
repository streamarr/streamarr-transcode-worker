package com.streamarr.transcode.worker;

import static com.streamarr.transcode.engine.FfmpegRecordings.bytesOf;
import static com.streamarr.transcode.fixtures.RecordingFixtures.ENCODED_RECORDING;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engineBuilder;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.acceptanceThatSendsViewerStatus;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.neededVariant;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.pausedAt;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.playingFrom;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.seekingTo;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.startWithViewerStatus;
import static com.streamarr.transcode.worker.support.ViewerStatusFixtures.updateViewerStatus;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.serverInstance;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.startVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.stopVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import build.buf.gen.streamarr.transcode.v1.AudioChannelLayout;
import build.buf.gen.streamarr.transcode.v1.AudioMode;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import build.buf.gen.streamarr.transcode.v1.Fraction;
import build.buf.gen.streamarr.transcode.v1.JobAttemptPurpose;
import build.buf.gen.streamarr.transcode.v1.TranscodeMode;
import build.buf.gen.streamarr.transcode.v1.UpdateViewerStatusCommand;
import build.buf.gen.streamarr.transcode.v1.Uuid;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.ViewerStatus;
import build.buf.gen.streamarr.transcode.v1.WorkerIdentity;
import build.buf.gen.streamarr.transcode.v1.WorkerSessionAccepted;
import com.streamarr.transcode.fakes.ManualScheduledExecutor;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.worker.support.Gate;
import com.streamarr.transcode.worker.support.ListedReason;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime.Connection;
import com.streamarr.transcode.worker.support.SilentFfprobe;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The pauses that the worker chooses itself, for two server instances that send viewer status. The
 * same clock moves the worker, its producers and their time limits. A media segment lasts 6 s
 * unless a test chooses another length. The timeout abandons the test's thread, because an
 * interrupt ends no wait for a monitor.
 */
@Tag("UnitTest")
@DisplayName("Transcode Worker Pause Choice Tests")
@Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TranscodeWorkerPauseChoiceTest {

  private static final InetSocketAddress FIRST_INSTANCE = serverInstance(1);
  private static final InetSocketAddress SECOND_INSTANCE = serverInstance(2);
  private static final Duration HOLD_LIMIT = Duration.ofSeconds(3);
  private static final Duration FAR_POSITION = Duration.ofMinutes(30);
  // Marks that the recording's ten whole media segments can pass.
  private static final PauseSettings LOW_MARKS =
      PauseSettings.builder()
          .holdBackHighWater(Duration.ofSeconds(30))
          .holdBackLowWater(Duration.ofSeconds(12))
          .build();
  // With a lead of 36 s, each time limit is longer than a test may take.
  private static final PauseSettings LONG_LIMITS =
      PauseSettings.builder()
          .seekPriorityHoldLimit(Duration.ofSeconds(15))
          .seekPriorityPositionMargin(Duration.ZERO)
          .holdBackHighWater(Duration.ofSeconds(30))
          .holdBackLowWater(Duration.ofSeconds(15))
          .build();
  private static final Duration LOOKUP_INTERVAL = Duration.ofSeconds(5);
  private static final Fraction WHOLE_SECONDS =
      Fraction.newBuilder().setNumerator(1).setDenominator(1).build();

  @TempDir Path tempDir;

  private final ScriptedWorkerRuntime runtime =
      ScriptedWorkerRuntime.accepting(acceptanceThatSendsViewerStatus());
  private final VariantJob ofFirst = variantJobBuilder().build();
  private final VariantJob otherOfFirst = variantJobBuilder().build();
  private final VariantJob ofSecond = variantJobBuilder().build();
  private final VariantJob slowStart = variantJobBuilder().build();
  private final VariantJob slowlyEnding = variantJobBuilder().build();
  private final VariantJob failingStart = variantJobBuilder().build();
  private final Gate slowLaunch = new Gate();
  private final Set<Uuid> initialized = new HashSet<>();
  private final SilentFfprobe ffprobe = new SilentFfprobe();
  private final IgnoredCommands ignoredCommands = new IgnoredCommands();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final ScriptedProcessLauncher launcher = new ScriptedProcessLauncher(this::launch);
  private final ManualScheduledExecutor time = new ManualScheduledExecutor();

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(tempDir.resolve("movie.mkv"), "media");
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);
    ignoredCommands.bindTo(meters);
  }

  @AfterEach
  void tearDown() {
    ffprobe.close();
  }

  @Test
  @DisplayName(
      "Should pause a job attempt that has enough lead when a viewer of another server instance"
          + " seeks")
  void shouldPauseAJobAttemptThatHasEnoughLeadWhenAViewerOfAnotherServerInstanceSeeks()
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);

      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));

      assertThat(isPaused(ofSecond)).isTrue();
      assertThat(isPaused(ofFirst)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should pause a job attempt once it has stored enough lead when it started while a seek"
          + " waits")
  void shouldPauseAJobAttemptOnceItHasStoredEnoughLeadWhenItStartedWhileASeekWaits()
      throws Exception {
    try (var _ = startedWorker()) {
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      startWithViewerStatus(second(), ofSecond, pausedAt(Duration.ZERO));
      store(second(), ofSecond, 2);
      assertThat(isPaused(ofSecond)).as("a lead of 12 s is not longer than 12 s").isFalse();

      storeWhatPauses(second(), ofSecond);
    }
  }

  @Test
  @DisplayName(
      "Should run a paused job attempt as soon as a viewer status says that its viewer skipped past"
          + " its lead when the seek still waits")
  void shouldRunAPausedJobAttemptAsSoonAsItsViewerSkippedPastItsLeadWhenTheSeekStillWaits()
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      assertThat(isPaused(ofSecond)).isTrue();

      updateViewerStatus(second(), ofSecond, playingFrom(Duration.ofSeconds(40)).setRevision(2));

      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should run a paused job attempt before its time limit when its viewer skips ahead and leaves"
          + " too little lead")
  void shouldRunAPausedJobAttemptBeforeItsLimitWhenItsViewerSkipsAheadAndLeavesTooLittleLead()
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      time.advance(Duration.ofSeconds(1));
      updateViewerStatus(second(), ofSecond, playingFrom(Duration.ofSeconds(6)).setRevision(2));
      assertThat(isPaused(ofSecond)).as("a lead of 12 s is longer than 2 + 6 + 3 s").isTrue();

      updateViewerStatus(second(), ofSecond, playingFrom(Duration.ofSeconds(7)).setRevision(3));

      assertThat(isPaused(ofSecond)).as("a lead of 11 s is not longer than 2 + 6 + 3 s").isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should end each pause for a seek after 3 s when the viewer status that ends the seek arrives"
          + " 8 s late")
  void shouldEndEachPauseForASeekAfter3SWhenTheViewerStatusThatEndsTheSeekArrives8SLate()
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 6);

      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));

      assertPausedForExactly(HOLD_LIMIT, ofSecond);
      time.advance(HOLD_LIMIT);
      storeTheUploadThatBeganBeforeThePauseEnded(second(), ofSecond);
      storeWhatPauses(second(), ofSecond);
      time.advance(Duration.ofSeconds(2));
      assertThat(isPaused(ofSecond)).isTrue();
      updateViewerStatus(first(), ofFirst, playingFrom(FAR_POSITION).setRevision(2));
      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should keep a job attempt paused until its time limit when the time that passes shortens its"
          + " lead")
  void shouldKeepAJobAttemptPausedUntilItsTimeLimitWhenTheTimeThatPassesShortensItsLead()
      throws Exception {
    try (var _ = startedWorker()) {
      startWithViewerStatus(second(), ofSecond, playingFrom(Duration.ofSeconds(5)));
      store(second(), ofSecond, 3);
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      time.advance(Duration.ofSeconds(2));

      updateViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION).setRevision(2));

      assertThat(isPaused(ofSecond)).as("13 s of lead covered the whole pause").isTrue();
      time.advance(Duration.ofSeconds(1));
      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should run every paused job attempt at once when a viewer status says that the seek no"
          + " longer waits")
  void shouldRunEveryPausedJobAttemptAtOnceWhenAViewerStatusSaysThatTheSeekNoLongerWaits()
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(first(), otherOfFirst, 3);
      startAndStore(second(), ofSecond, 3);
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      assertThat(isPaused(otherOfFirst)).isTrue();
      assertThat(isPaused(ofSecond)).isTrue();

      updateViewerStatus(first(), ofFirst, playingFrom(FAR_POSITION).setRevision(2));

      assertThat(isPaused(otherOfFirst)).isFalse();
      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  @ParameterizedTest
  @EnumSource(AttemptEnd.class)
  @DisplayName(
      "Should run another server instance's paused job attempt when the job attempt that the seek"
          + " waits for ends")
  void shouldRunAnotherServerInstancesPausedJobAttemptWhenTheJobAttemptThatTheSeekWaitsForEnds(
      AttemptEnd end) throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      assertThat(isPaused(ofSecond)).isTrue();

      end.of(first(), ofFirst, processOf(ofFirst));

      processOf(ofSecond).awaitRunning();
      assertThat(processOf(ofSecond).isAlive()).isTrue();
    }
  }

  @ParameterizedTest
  @EnumSource(ReadEnd.class)
  @DisplayName(
      "Should pause another job attempt only until the start ends when the seek's job attempt still"
          + " reads its source")
  void shouldPauseAnotherJobAttemptOnlyUntilTheStartEndsWhenTheSeeksJobAttemptStillReadsItsSource(
      ReadEnd end) throws Exception {
    var reading = jobThatReadsItsAudio();
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);

      startWithViewerStatus(first(), reading, seekingTo(FAR_POSITION));

      assertThat(isPaused(ofSecond)).isTrue();
      ffprobe.awaitLaunched();
      end.of(first(), reading, ffprobe);
      processOf(ofSecond).awaitRunning();
      assertThat(launcher.hasLaunched(fromProto(reading.getJobAttemptId()))).isFalse();
    }
  }

  @Test
  @DisplayName("Should pause for no seek when the worker could not start its job attempt")
  void shouldPauseForNoSeekWhenTheWorkerCouldNotStartItsJobAttempt() throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);

      startWithViewerStatus(first(), failingStart, seekingTo(FAR_POSITION));

      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  @Test
  @DisplayName("Should pause for no seek when its worker session has ended")
  void shouldPauseForNoSeekWhenItsWorkerSessionHasEnded() throws Exception {
    var neverPaused = variantJobBuilder().build();
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      assertThat(isPaused(ofSecond)).isTrue();

      first().fail("the server instance went away");

      assertThat(isPaused(ofSecond)).isFalse();
      // Only a seek is missing for this one to pause.
      startAndStore(second(), neverPaused, 3);
      assertThat(isPaused(neverPaused)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should pause for a seek when a closed worker session delivered a start for another seek"
          + " before it")
  void shouldPauseForASeekWhenAClosedWorkerSessionDeliveredAStartForAnotherSeekBeforeIt()
      throws Exception {
    var seeking = variantJobBuilder().build();
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      first().fail("the server instance went away");
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));

      startWithViewerStatus(second(), seeking, seekingTo(FAR_POSITION));

      assertThat(isPaused(ofSecond)).isTrue();
      assertThat(launcher.hasLaunched(fromProto(ofFirst.getJobAttemptId()))).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should pause for a seek only from revision 1 on when the start that says it waits has"
          + " revision 0")
  void shouldPauseForASeekOnlyFromRevision1OnWhenTheStartThatSaysItWaitsHasRevision0()
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION).setRevision(0));
      assertThat(isPaused(ofSecond)).isFalse();

      updateViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION).setRevision(1));

      assertThat(isPaused(ofSecond)).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should pause for a seek by the configured hold limit and margin when they are shorter than"
          + " the defaults")
  void shouldPauseForASeekByTheConfiguredLimitAndMarginWhenTheyAreShorterThanTheDefaults()
      throws Exception {
    var shorter =
        PauseSettings.builder()
            .seekPriorityHoldLimit(Duration.ofSeconds(2))
            .seekPriorityPositionMargin(Duration.ofSeconds(1))
            .build();
    try (var _ = startedWorker(shorter)) {
      startWithViewerStatus(second(), ofSecond, pausedAt(Duration.ofSeconds(3)));
      store(second(), ofSecond, 2);
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      assertThat(isPaused(ofSecond)).as("a lead of 9 s is not longer than 2 + 6 + 1 s").isFalse();

      updateViewerStatus(second(), ofSecond, pausedAt(Duration.ofSeconds(2)).setRevision(2));

      assertPausedForExactly(Duration.ofSeconds(2), ofSecond);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("viewerStatusesWithoutALead")
  @DisplayName(
      "Should neither pause a job attempt for a seek nor hold it back when its lead is unknown")
  void shouldNeitherPauseAJobAttemptForASeekNorHoldItBackWhenItsLeadIsUnknown(
      String missing, ViewerStatus.Builder viewerStatus) throws Exception {
    try (var _ = startedWorker(LOW_MARKS)) {
      startWithViewerStatus(second(), ofSecond, viewerStatus);
      store(second(), ofSecond, 6);

      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      store(second(), ofSecond, 1);

      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  static Stream<Arguments> viewerStatusesWithoutALead() {
    var impossibleNanos = pausedAt(Duration.ZERO);
    impossibleNanos.getStandingMediaTimeBuilder().setNanos(1_000_000_000);
    var impossibleSeconds = playingFrom(Duration.ZERO);
    impossibleSeconds.getAdvancingMediaTimeBuilder().setSeconds(Long.MAX_VALUE);
    return Stream.of(
        Arguments.of("no position", neededVariant()),
        Arguments.of("no viewer status", ViewerStatus.newBuilder()),
        Arguments.of("revision 0", pausedAt(Duration.ZERO).setRevision(0)),
        Arguments.of(
            "no purpose",
            pausedAt(Duration.ZERO).setPurpose(JobAttemptPurpose.JOB_ATTEMPT_PURPOSE_UNSPECIFIED)),
        Arguments.of("an unknown purpose", pausedAt(Duration.ZERO).setPurposeValue(99)),
        Arguments.of("a negative position", pausedAt(Duration.ofSeconds(-1))),
        Arguments.of("impossible nanoseconds", impossibleNanos),
        Arguments.of("impossible seconds", impossibleSeconds));
  }

  @Test
  @DisplayName(
      "Should not pause a job attempt for a seek when its viewer is before its first media segment")
  void shouldNotPauseAJobAttemptForASeekWhenItsViewerIsBeforeItsFirstMediaSegment()
      throws Exception {
    var relocated = ofSecond.toBuilder();
    relocated.getExecutionBuilder().setStartSequenceNumber(1);
    try (var _ = startedWorker()) {
      startWithViewerStatus(second(), relocated.build(), pausedAt(Duration.ofMillis(5_999)));
      store(second(), relocated.build(), 4);
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      assertThat(isPaused(ofSecond)).isFalse();

      updateViewerStatus(second(), ofSecond, pausedAt(Duration.ofSeconds(6)).setRevision(2));

      assertThat(isPaused(ofSecond)).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should keep a job attempt's next long media segment in its lead when it pauses for a seek")
  void shouldKeepAJobAttemptsNextLongMediaSegmentInItsLeadWhenItPausesForASeek() throws Exception {
    var merged = withSegmentStarts(ofSecond, List.of(0L, 6L, 12L, 18L, 24L, 36L, 42L, 48L, 54L));
    try (var _ = startedWorker()) {
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      startWithViewerStatus(second(), merged, pausedAt(Duration.ZERO));

      store(second(), merged, 3);

      assertThat(isPaused(ofSecond)).as("18 s of lead before a segment of 12 s").isFalse();
      storeWhatPauses(second(), ofSecond);
    }
  }

  @Test
  @DisplayName("Should keep both job attempts running when a seek waits for each of them")
  void shouldKeepBothJobAttemptsRunningWhenASeekWaitsForEachOfThem() throws Exception {
    try (var _ = startedWorker()) {
      startWithViewerStatus(second(), ofSecond, seekingTo(Duration.ZERO));
      store(second(), ofSecond, 3);

      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));

      assertThat(isPaused(ofSecond)).isFalse();
      assertThat(isPaused(ofFirst)).isFalse();
    }
  }

  @ParameterizedTest(name = "revision {0}")
  @ValueSource(longs = {1, 2})
  @DisplayName("Should change nothing when a viewer status arrives twice or after a newer one")
  void shouldChangeNothingWhenAViewerStatusArrivesTwiceOrAfterANewerOne(long revision)
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startWithViewerStatus(first(), ofFirst, playingFrom(FAR_POSITION));
      updateViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION).setRevision(2));
      assertThat(isPaused(ofSecond)).isTrue();

      updateViewerStatus(first(), ofFirst, playingFrom(FAR_POSITION).setRevision(revision));

      assertThat(isPaused(ofSecond)).isTrue();
    }
  }

  @Test
  @DisplayName("Should take a viewer status when its revision is past the highest signed number")
  void shouldTakeAViewerStatusWhenItsRevisionIsPastTheHighestSignedNumber() throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startWithViewerStatus(
          first(), ofFirst, playingFrom(FAR_POSITION).setRevision(Long.MAX_VALUE));

      updateViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION).setRevision(Long.MAX_VALUE + 1));

      assertThat(isPaused(ofSecond)).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should ignore a viewer status when it names another server instance's job attempt or another"
          + " worker")
  void shouldIgnoreAViewerStatusWhenItNamesAnotherInstancesJobAttemptOrAnotherWorker()
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startWithViewerStatus(first(), ofFirst, playingFrom(FAR_POSITION));

      updateViewerStatus(second(), ofFirst, seekingTo(FAR_POSITION).setRevision(9));
      first()
          .deliver(
              EstablishWorkerSessionResponse.newBuilder()
                  .setUpdateViewerStatus(
                      UpdateViewerStatusCommand.newBuilder()
                          .setTarget(anotherBootOf(first().registration().getWorker()))
                          .setJobAttemptId(ofFirst.getJobAttemptId())
                          .setViewerStatus(seekingTo(FAR_POSITION).setRevision(9)))
                  .build());

      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should run a paused job attempt when its viewer status arrives while another start holds the"
          + " worker")
  void shouldRunAPausedJobAttemptWhenItsViewerStatusArrivesWhileAnotherStartHoldsTheWorker()
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      var starting = Thread.ofPlatform().start(() -> startVariant(first(), slowStart));
      try {
        slowLaunch.awaitArrival();

        updateViewerStatus(second(), ofSecond, playingFrom(Duration.ofSeconds(40)).setRevision(2));

        assertThat(isPaused(ofSecond)).isFalse();
        assertThat(starting.isAlive()).as("the slow start still holds the worker").isTrue();
      } finally {
        slowLaunch.open();
        starting.join();
      }
    }
  }

  @Test
  @DisplayName(
      "Should pause another job attempt when a time limit ends and it has run for long enough")
  void shouldPauseAnotherJobAttemptWhenATimeLimitEndsAndItHasRunForLongEnough() throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 6);
      startWithViewerStatus(first(), otherOfFirst, pausedAt(Duration.ZERO));
      store(first(), otherOfFirst, 2);
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      time.advance(HOLD_LIMIT);
      time.advance(Duration.ofSeconds(1));
      storeTheUploadThatBeganBeforeThePauseEnded(second(), ofSecond);
      store(second(), ofSecond, 1);
      assertThat(isPaused(ofSecond)).as("it has run for 1 s after a pause of 3 s").isFalse();
      storeWhatPauses(first(), otherOfFirst);

      time.advance(HOLD_LIMIT);

      assertThat(isPaused(otherOfFirst)).isFalse();
      assertThat(isPaused(ofSecond)).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should hold a job attempt back until its viewer is at the low mark when its lead exceeds the"
          + " high mark")
  void shouldHoldAJobAttemptBackUntilItsViewerIsAtTheLowMarkWhenItsLeadExceedsTheHighMark()
      throws Exception {
    try (var _ = startedWorker(LOW_MARKS)) {
      startAndStore(first(), ofFirst, 5);
      assertThat(isPaused(ofFirst)).as("a lead of 30 s does not exceed 30 s").isFalse();

      storeWhatPauses(first(), ofFirst);
      assertPausedForExactly(Duration.ofSeconds(36 - 12), ofFirst);
    }
  }

  @Test
  @DisplayName(
      "Should hold a job attempt back again when its lead exceeds the high mark after an earlier"
          + " hold ended")
  void shouldHoldAJobAttemptBackAgainWhenItsLeadExceedsTheHighMarkAfterAnEarlierHoldEnded()
      throws Exception {
    try (var _ = startedWorker(LOW_MARKS)) {
      startHeldBack(first(), ofFirst);
      time.advance(Duration.ofSeconds(36 - 12));
      assertThat(isPaused(ofFirst)).isFalse();
      store(first(), ofFirst, 3);
      assertThat(isPaused(ofFirst)).as("a lead of 30 s does not exceed 30 s").isFalse();

      storeWhatPauses(first(), ofFirst);
    }
  }

  @Test
  @DisplayName(
      "Should raise both marks by what a media segment ahead lasts longer than the target when it"
          + " holds a job attempt back")
  void shouldRaiseBothMarksByWhatAMediaSegmentAheadLastsLongerThanTheTargetWhenItHoldsBack()
      throws Exception {
    var merged = withSegmentStarts(ofFirst, List.of(0L, 6L, 12L, 18L, 24L, 30L, 36L, 42L, 54L));
    try (var _ = startedWorker(LOW_MARKS)) {
      startAndStore(first(), merged, 6);
      assertThat(isPaused(ofFirst)).as("a lead of 36 s does not exceed 36 s").isFalse();

      storeWhatPauses(first(), ofFirst);
      assertPausedForExactly(Duration.ofSeconds(42 - (12 + 6)), ofFirst);
    }
  }

  @Test
  @DisplayName(
      "Should leave a held job attempt's viewer the hold limit, the margin and a target segment when"
          + " the low mark is shorter")
  void shouldLeaveAHeldJobAttemptsViewerTheLimitTheMarginAndATargetSegmentWhenTheLowMarkIsShorter()
      throws Exception {
    var longSegments = withTargetSegmentDuration(ofFirst, 12);
    try (var _ = startedWorker(LOW_MARKS)) {
      startAndStore(first(), longSegments, 2);

      storeWhatPauses(first(), longSegments);

      assertPausedForExactly(Duration.ofSeconds(36 - (3 + 3 + 12)), ofFirst);
    }
  }

  @Test
  @DisplayName(
      "Should add the excess of a longer media segment to the low mark when the mark covers a target"
          + " segment")
  void shouldAddTheExcessOfALongerMediaSegmentToTheLowMarkWhenTheMarkCoversATargetSegment()
      throws Exception {
    var merged =
        withSegmentStarts(withTargetSegmentDuration(ofFirst, 12), List.of(0L, 12L, 24L, 36L, 42L));
    try (var _ = startedWorker(LOW_MARKS)) {
      startAndStore(first(), merged, 3);
      assertThat(isPaused(ofFirst)).as("a lead of 36 s does not exceed 30 + 6 s").isFalse();

      storeWhatPauses(first(), merged);

      assertPausedForExactly(Duration.ofSeconds(42 - (3 + 3 + 12 + 6)), ofFirst);
    }
  }

  @Test
  @DisplayName(
      "Should run a held job attempt when its viewer stands still at the low mark that applies to"
          + " it")
  void shouldRunAHeldJobAttemptWhenItsViewerStandsStillAtTheLowMarkThatAppliesToIt()
      throws Exception {
    var longSegments = withTargetSegmentDuration(ofFirst, 12);
    try (var _ = startedWorker(LOW_MARKS)) {
      startAndStore(first(), longSegments, 2);
      storeWhatPauses(first(), longSegments);

      updateViewerStatus(
          first(), longSegments, pausedAt(Duration.ofSeconds(36 - (3 + 3 + 12))).setRevision(2));

      assertThat(isPaused(ofFirst)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should hold a job attempt back only above the low mark that applies to it when the high mark"
          + " is lower")
  void shouldHoldAJobAttemptBackOnlyAboveTheLowMarkThatAppliesToItWhenTheHighMarkIsLower()
      throws Exception {
    var longSegments = withTargetSegmentDuration(ofFirst, 24);
    var lowerMarks =
        PauseSettings.builder()
            .holdBackHighWater(Duration.ofSeconds(20))
            .holdBackLowWater(Duration.ofSeconds(12))
            .build();
    try (var _ = startedWorker(lowerMarks)) {
      startAndStore(first(), longSegments, 1);
      assertThat(isPaused(ofFirst)).as("a lead of 24 s does not exceed 3 + 3 + 24 s").isFalse();

      storeWhatPauses(first(), longSegments);

      assertPausedForExactly(Duration.ofSeconds(48 - (3 + 3 + 24)), ofFirst);
    }
  }

  @Test
  @DisplayName(
      "Should hold a job attempt back until its viewer plays on when the viewer stands still")
  void shouldHoldAJobAttemptBackUntilItsViewerPlaysOnWhenTheViewerStandsStill() throws Exception {
    try (var _ = startedWorker(LOW_MARKS)) {
      startHeldBack(first(), ofFirst);
      // A lead of 26 s, which would not hold the job attempt back if it ran.
      updateViewerStatus(first(), ofFirst, pausedAt(Duration.ofSeconds(10)).setRevision(2));

      time.advance(Duration.ofHours(1));

      assertThat(isPaused(ofFirst)).isTrue();
      updateViewerStatus(first(), ofFirst, playingFrom(Duration.ofSeconds(10)).setRevision(3));
      assertPausedForExactly(Duration.ofSeconds(26 - 12), ofFirst);
    }
  }

  @ParameterizedTest(name = "at {0} s: {1} s more")
  @CsvSource({"20, 4", "4, 20", "10, 14"})
  @DisplayName("Should move the end of a hold when a viewer status corrects the viewer's position")
  void shouldMoveTheEndOfAHoldWhenAViewerStatusCorrectsTheViewersPosition(
      long position, long secondsUntilTheLowMark) throws Exception {
    try (var _ = startedWorker(LOW_MARKS)) {
      startHeldBack(first(), ofFirst);
      time.advance(Duration.ofSeconds(10));

      updateViewerStatus(
          first(), ofFirst, playingFrom(Duration.ofSeconds(position)).setRevision(2));

      assertPausedForExactly(Duration.ofSeconds(secondsUntilTheLowMark), ofFirst);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("viewerStatusesThatEndAHold")
  @DisplayName("Should run a held job attempt when a viewer status says that its viewer needs it")
  void shouldRunAHeldJobAttemptWhenAViewerStatusSaysThatItsViewerNeedsIt(
      String need, ViewerStatus.Builder viewerStatus) throws Exception {
    try (var _ = startedWorker(LOW_MARKS)) {
      startHeldBack(first(), ofFirst);

      updateViewerStatus(first(), ofFirst, viewerStatus.setRevision(2));

      assertThat(isPaused(ofFirst)).isFalse();
    }
  }

  static Stream<Arguments> viewerStatusesThatEndAHold() {
    return Stream.of(
        Arguments.of("at the low mark", pausedAt(Duration.ofSeconds(36 - 12))),
        Arguments.of("past the stored media", playingFrom(Duration.ofSeconds(40))),
        Arguments.of("without a position", neededVariant()),
        Arguments.of("with a seek that waits", seekingTo(Duration.ZERO)));
  }

  @Test
  @DisplayName(
      "Should run a job attempt that is held back and pauses for a seek when the hold ends last")
  void shouldRunAJobAttemptThatIsHeldBackAndPausesForASeekWhenTheHoldEndsLast() throws Exception {
    try (var _ = startedWorker(LOW_MARKS)) {
      startHeldBack(first(), ofFirst);

      startWithViewerStatus(second(), ofSecond, seekingTo(FAR_POSITION));

      time.advance(HOLD_LIMIT);
      updateViewerStatus(second(), ofSecond, playingFrom(FAR_POSITION).setRevision(2));
      assertPausedForExactly(Duration.ofSeconds(36 - 12).minus(HOLD_LIMIT), ofFirst);
    }
  }

  @Test
  @DisplayName(
      "Should run a job attempt that is held back and pauses for a seek when the pause for the seek"
          + " ends last")
  void shouldRunAJobAttemptThatIsHeldBackAndPausesForASeekWhenThePauseForTheSeekEndsLast()
      throws Exception {
    try (var _ = startedWorker(LOW_MARKS)) {
      startHeldBack(first(), ofFirst);
      startWithViewerStatus(second(), ofSecond, seekingTo(FAR_POSITION));
      time.advance(Duration.ofSeconds(1));

      updateViewerStatus(first(), ofFirst, pausedAt(Duration.ofSeconds(36 - 12)).setRevision(2));

      assertPausedForExactly(HOLD_LIMIT.minusSeconds(1), ofFirst);
    }
  }

  @Test
  @DisplayName(
      "Should keep a job attempt held back when a viewer status puts another one below the low mark")
  void shouldKeepAJobAttemptHeldBackWhenAViewerStatusPutsAnotherOneBelowTheLowMark()
      throws Exception {
    try (var _ = startedWorker(LOW_MARKS)) {
      startHeldBack(first(), ofFirst);
      startHeldBack(second(), ofSecond);
      // A lead of 26 s, which would not hold a job attempt back that runs.
      time.advance(Duration.ofSeconds(10));

      updateViewerStatus(first(), ofFirst, playingFrom(Duration.ofSeconds(25)).setRevision(2));

      assertThat(isPaused(ofFirst)).isFalse();
      assertPausedForExactly(Duration.ofSeconds(26 - 12), ofSecond);
    }
  }

  @Test
  @DisplayName(
      "Should keep a job attempt held back until its own viewer is at the low mark when another"
          + " one's viewer gets there first")
  void shouldKeepAJobAttemptHeldBackUntilItsOwnViewerIsAtTheLowMarkWhenAnotherOnesGetsThereFirst()
      throws Exception {
    try (var _ = startedWorker(LOW_MARKS)) {
      startHeldBack(first(), ofFirst);
      time.advance(Duration.ofSeconds(10));
      startHeldBack(second(), ofSecond);

      assertPausedForExactly(Duration.ofSeconds(36 - 12 - 10), ofFirst);

      assertPausedForExactly(Duration.ofSeconds(10), ofSecond);
    }
  }

  @ParameterizedTest
  @EnumSource(AttemptEnd.class)
  @DisplayName(
      "Should leave no time limit behind when a job attempt that is held back and pauses for a seek"
          + " ends")
  void shouldLeaveNoTimeLimitBehindWhenAJobAttemptThatIsHeldBackAndPausesForASeekEnds(
      AttemptEnd end) throws Exception {
    var releases = JobAttemptPauses.releaseThread();
    try (var _ = started(workerBuilderFor(LONG_LIMITS).pauseReleases(() -> releases))) {
      startHeldBack(second(), ofSecond);
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      assertThat(releases.getQueue()).hasSize(2);

      end.of(second(), ofSecond, processOf(ofSecond));

      assertThat(releases.getQueue()).isEmpty();
    }
  }

  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "FOR_A_SEEK, THE_SERVER_STOPS_IT",
    "FOR_A_SEEK, ITS_WORKER_SESSION_ENDS",
    "HELD_BACK, THE_SERVER_STOPS_IT",
    "HELD_BACK, ITS_WORKER_SESSION_ENDS"
  })
  @DisplayName(
      "Should pause a variant's new job attempt only by its own lead and time limit when the upload"
          + " and the end of the old one arrive late")
  void shouldPauseANewJobAttemptOnlyByItsOwnLeadAndLimitWhenTheUploadAndEndOfTheOldOneArriveLate(
      OwnPause pause, LateEnd end) throws Exception {
    var startedAgain = slowlyEnding.toBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    try (var _ = startedWorker(LOW_MARKS)) {
      startWithViewerStatus(second(), slowlyEnding, playingFrom(Duration.ofSeconds(6)));
      store(second(), slowlyEnding, 6);
      begin(pause, slowlyEnding);
      assertThat(isPaused(slowlyEnding)).isTrue();
      var lateUpload = LateUpload.acceptedOf(second(), slowlyEnding);
      time.advance(Duration.ofSeconds(1));
      var ended = end.begin(second(), slowlyEnding);
      processOf(slowlyEnding).awaitRunning();
      openMissingWorkerSessions();
      startWithViewerStatus(second(), startedAgain, playingFrom(Duration.ZERO));

      lateUpload.arrive();

      updateViewerStatus(second(), startedAgain, playingFrom(Duration.ZERO).setRevision(2));
      assertThat(isPaused(slowlyEnding)).as("no pause of the old one comes back").isFalse();
      assertThat(isPaused(startedAgain)).as("it has stored nothing itself").isFalse();
      store(second(), startedAgain, pause.mediaSegments() - 1);
      assertThat(isPaused(startedAgain)).as("its lead is one media segment short").isFalse();
      storeWhatPauses(second(), startedAgain);
      processOf(slowlyEnding).exit();
      ended.join();
      assertPausedForExactly(pause.timeLimit(), startedAgain);
    }
  }

  @Test
  @DisplayName(
      "Should choose only among the job attempts of the server instance that sends viewer status"
          + " when an older one shares the worker")
  void shouldChooseOnlyAmongTheJobAttemptsOfTheInstanceThatSendsViewerStatusWhenAnOlderOneShares()
      throws Exception {
    runtime.acceptAt(SECOND_INSTANCE, WorkerSessionAccepted.newBuilder());
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startAndStore(first(), otherOfFirst, 3);

      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));

      assertThat(isPaused(otherOfFirst)).isTrue();
      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  @ParameterizedTest
  @EnumSource(ListedReason.class)
  @DisplayName(
      "Should obey the list of an older server instance when the worker also chooses for another"
          + " one")
  void shouldObeyTheListOfAnOlderServerInstanceWhenTheWorkerAlsoChoosesForAnotherOne(
      ListedReason reason) throws Exception {
    runtime.acceptAt(SECOND_INSTANCE, WorkerSessionAccepted.newBuilder());
    try (var _ = startedWorker()) {
      startVariant(second(), ofSecond);
      startAndStore(first(), otherOfFirst, 3);
      startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));

      reason.pause(second(), Duration.ofSeconds(5), ofSecond);

      updateViewerStatus(first(), ofFirst, playingFrom(FAR_POSITION).setRevision(2));
      assertThat(isPaused(otherOfFirst)).isFalse();
      assertPausedForExactly(Duration.ofSeconds(5), ofSecond);
    }
  }

  @ParameterizedTest
  @CsvSource({"SEEK_WAITS, yield_to_seek", "FAR_AHEAD, hold_back"})
  @DisplayName(
      "Should ignore a list and count its command when its server instance sends viewer status")
  void shouldIgnoreAListAndCountItsCommandWhenItsServerInstanceSendsViewerStatus(
      ListedReason reason, String command) throws Exception {
    try (var _ = startedWorker()) {
      startWithViewerStatus(first(), ofFirst, playingFrom(Duration.ZERO));

      reason.pause(first(), HOLD_LIMIT, ofFirst);

      assertThat(isPaused(ofFirst)).isFalse();
      assertThat(
              meters
                  .get("streamarr.worker.ignored_commands")
                  .tag("reason", "worker_chooses_pauses")
                  .functionCounters())
          .filteredOn(counter -> counter.count() > 0)
          .extracting(counter -> counter.getId().getTag("command"), FunctionCounter::count)
          .containsExactly(tuple(command, 1.0));
    }
  }

  // The viewer plays from the start, and the job attempt is held back at a lead of 36 s.
  private void startHeldBack(Connection connection, VariantJob job) throws InterruptedException {
    startAndStore(connection, job, 5);
    storeWhatPauses(connection, job);
  }

  // The job attempt's viewer is 30 s behind, so it pauses for a seek but is not held back yet.
  private void begin(OwnPause pause, VariantJob job) {
    switch (pause) {
      case FOR_A_SEEK -> startWithViewerStatus(first(), ofFirst, seekingTo(FAR_POSITION));
      case HELD_BACK ->
          updateViewerStatus(second(), job, playingFrom(Duration.ZERO).setRevision(2));
    }
  }

  private void openMissingWorkerSessions() {
    runtime.lookupTimer().advance(LOOKUP_INTERVAL);
    second().withholdAcknowledgements();
  }

  private void assertPausedForExactly(Duration limit, VariantJob job) {
    time.advance(limit.minusNanos(1));
    assertThat(isPaused(job)).isTrue();
    time.advance(Duration.ofNanos(1));
    assertThat(isPaused(job)).isFalse();
  }

  private static WorkerIdentity.Builder anotherBootOf(WorkerIdentity worker) {
    return worker.toBuilder().setBootId(toProto(UUID.randomUUID()));
  }

  // The viewer plays from the start, so each stored media segment adds its length to the lead.
  private void startAndStore(Connection connection, VariantJob job, int mediaSegments)
      throws InterruptedException {
    startWithViewerStatus(connection, job, playingFrom(Duration.ZERO));
    store(connection, job, mediaSegments);
  }

  // Stores the media segment that lets the job attempt pause. The worker already knows the
  // viewer status, which waits until the worker has made its whole choice and changes nothing.
  private void storeWhatPauses(Connection connection, VariantJob job) throws InterruptedException {
    connection.acknowledgeNextUpload(job.getJobAttemptId());
    processOf(job).awaitPauseBySignal();
    updateViewerStatus(connection, job, neededVariant());
  }

  // Such a media segment does not let the job attempt pause again yet.
  private void storeTheUploadThatBeganBeforeThePauseEnded(Connection connection, VariantJob job)
      throws InterruptedException {
    store(connection, job, 1);
  }

  // The initialization segment comes before the first media segment.
  private void store(Connection connection, VariantJob job, int mediaSegments)
      throws InterruptedException {
    var initializationSegments = initialized.add(job.getJobAttemptId()) ? 1 : 0;
    connection.acknowledgeNextUploads(
        job.getJobAttemptId(), initializationSegments + mediaSegments);
  }

  // A copy with a media segment from each of these seconds to the next, and the last one to 60 s.
  private static VariantJob withSegmentStarts(VariantJob copy, List<Long> starts) {
    var job = copy.toBuilder();
    job.getExecutionBuilder()
        .setMediaSegmentCount(starts.size())
        .addAllSegmentStartTicks(starts)
        .setSegmentStartTimeBase(WHOLE_SECONDS)
        .setAdvertisedEnd(ProtoDuration.protoDuration(Duration.ofSeconds(60)));
    return job.build();
  }

  // A copy of 60 s whose media segments each last this many seconds, except a shorter last one.
  private static VariantJob withTargetSegmentDuration(VariantJob copy, int seconds) {
    var job = copy.toBuilder();
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(seconds)
        .setMediaSegmentCount(Math.ceilDiv(60, seconds));
    return job.build();
  }

  // Encodes its audio in a layout that it names, so the worker reads the source's audio first.
  private static VariantJob jobThatReadsItsAudio() {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
        .setCodec("aac")
        .setChannels(2)
        .setBitrateBitsPerSecond(384_000)
        .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    return job.build();
  }

  private ScriptedProcess launch(UUID jobAttemptId) throws IOException {
    if (jobAttemptId.equals(fromProto(failingStart.getJobAttemptId()))) {
      throw new IOException("FFmpeg cannot start");
    }

    if (jobAttemptId.equals(fromProto(slowStart.getJobAttemptId()))) {
      slowLaunch.pass();
    }

    if (jobAttemptId.equals(fromProto(slowlyEnding.getJobAttemptId()))) {
      return ffmpegThatRunsUntilItQuits().exitTiming(ExitTiming.WHEN_TEST_EXITS).build();
    }

    return ffmpegThatRunsUntilItQuits().build();
  }

  // Writes everything but the last byte of its last media segment, so it stays alive until it is
  // asked to quit.
  private static ScriptedProcess.ScriptedProcessBuilder ffmpegThatRunsUntilItQuits() {
    var output = bytesOf(ENCODED_RECORDING);
    return ScriptedProcess.builder()
        .output(output)
        .pauseAfter(output.length - 1)
        .resumesOnQuit(true)
        .exitTiming(ExitTiming.AT_QUIT);
  }

  private TranscodeWorker startedWorker() throws Exception {
    return startedWorker(PauseSettings.builder().build());
  }

  private TranscodeWorker startedWorker(PauseSettings pauseSettings) throws Exception {
    return started(workerBuilderFor(pauseSettings).pauseReleases(() -> time));
  }

  private TranscodeWorker.TranscodeWorkerBuilder workerBuilderFor(PauseSettings pauseSettings) {
    return workerBuilder(tempDir)
        .configuration(
            workerConfigurationBuilder()
                .availableSlots(4)
                .pauseSettings(pauseSettings)
                .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, tempDir))
                .build())
        .runtime(runtime)
        .ffprobe(ffprobe.executor())
        .ignoredCommands(ignoredCommands)
        .engine(engineBuilder(launcher).clock(time).build())
        .clock(time);
  }

  private TranscodeWorker started(TranscodeWorker.TranscodeWorkerBuilder builder) throws Exception {
    var worker = builder.build();
    worker.start("localhost", 1);
    first().withholdAcknowledgements();
    second().withholdAcknowledgements();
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

  /** How a job attempt ends once it runs. Each returns once the worker has forgotten its pauses. */
  private enum AttemptEnd {
    THE_SERVER_STOPS_IT {
      @Override
      void of(Connection connection, VariantJob job, ScriptedProcess ffmpeg) {
        stopVariant(connection, job);
      }
    },
    ITS_FFMPEG_IS_KILLED {
      @Override
      void of(Connection connection, VariantJob job, ScriptedProcess ffmpeg)
          throws InterruptedException {
        // The producer reads on, and finds that FFmpeg has ended, once its uploads are accepted.
        connection.releaseAcknowledgements();
        ffmpeg.destroyForcibly();
        connection.awaitEvent(EstablishWorkerSessionRequest::hasJobAttemptFailed);
      }
    },
    ITS_WORKER_SESSION_ENDS {
      @Override
      void of(Connection connection, VariantJob job, ScriptedProcess ffmpeg) {
        connection.fail("the server instance went away");
      }
    };

    abstract void of(Connection connection, VariantJob job, ScriptedProcess ffmpeg)
        throws InterruptedException;
  }

  /** What ends a job attempt whose FFmpeg takes its time to exit. */
  private enum LateEnd {
    THE_SERVER_STOPS_IT {
      @Override
      CompletableFuture<Void> begin(Connection connection, VariantJob job) {
        var reported = new CompletableFuture<Void>();
        connection.runWhenTheWorkerSends(
            EstablishWorkerSessionRequest::hasJobAttemptStopped, () -> reported.complete(null));
        stopVariant(connection, job);
        return reported;
      }
    },
    ITS_WORKER_SESSION_ENDS {
      @Override
      CompletableFuture<Void> begin(Connection connection, VariantJob job) {
        return CompletableFuture.runAsync(
            () -> connection.fail("the server instance went away"), Thread::startVirtualThread);
      }
    };

    // The result completes once FFmpeg has exited and the worker has then reported the stop or
    // finished the end of the session.
    abstract CompletableFuture<Void> begin(Connection connection, VariantJob job);
  }

  /**
   * Why the worker pauses a job attempt under {@link #LOW_MARKS}.
   *
   * @param mediaSegments how many media segments it stores first when its viewer plays from the
   *     start
   * @param timeLimit how long it then pauses
   */
  @Getter
  @Accessors(fluent = true)
  @RequiredArgsConstructor
  private enum OwnPause {
    FOR_A_SEEK(3, HOLD_LIMIT),
    HELD_BACK(6, Duration.ofSeconds(36 - 12));

    private final int mediaSegments;
    private final Duration timeLimit;
  }

  /** An upload that the server has accepted, while the worker has not counted it as stored yet. */
  private record LateUpload(Gate gate, CompletableFuture<Thread> delivery) {

    // Takes the upload that the worker has sent last and that awaits its answer.
    static LateUpload acceptedOf(Connection connection, VariantJob job)
        throws InterruptedException {
      var late = new LateUpload(new Gate(), new CompletableFuture<>());
      connection
          .uploadsOf(job.getJobAttemptId())
          .getLast()
          .whenTheWorkerLearnsTheCallEnded(() -> {
            late.delivery().complete(Thread.currentThread());
            late.gate().pass();
          });
      connection.acknowledgeNextUpload(job.getJobAttemptId());
      late.gate().awaitArrival();
      return late;
    }

    /** Returns once the worker has done everything that it does after an upload. */
    void arrive() throws InterruptedException {
      gate.open();
      delivery.join().join();
    }
  }

  /** How the job attempt that a seek waits for ends while it reads its source. */
  private enum ReadEnd {
    THE_SERVER_STOPS_IT {
      @Override
      void of(Connection connection, VariantJob job, SilentFfprobe ffprobe) {
        stopVariant(connection, job);
      }
    },
    THE_READ_FAILS {
      @Override
      void of(Connection connection, VariantJob job, SilentFfprobe ffprobe) {
        ffprobe.close();
      }
    },
    ITS_WORKER_SESSION_ENDS {
      @Override
      void of(Connection connection, VariantJob job, SilentFfprobe ffprobe) {
        connection.fail("the server instance went away");
      }
    };

    abstract void of(Connection connection, VariantJob job, SilentFfprobe ffprobe);
  }
}
