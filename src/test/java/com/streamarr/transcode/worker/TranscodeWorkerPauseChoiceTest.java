package com.streamarr.transcode.worker;

import static com.streamarr.transcode.engine.FfmpegRecordings.bytesOf;
import static com.streamarr.transcode.fixtures.RecordingFixtures.ENCODED_RECORDING;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engineBuilder;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.worker.support.JobAttemptDescriptions.describe;
import static com.streamarr.transcode.worker.support.JobAttemptDescriptions.describingAcceptance;
import static com.streamarr.transcode.worker.support.JobAttemptDescriptions.neededVariant;
import static com.streamarr.transcode.worker.support.JobAttemptDescriptions.pausedAt;
import static com.streamarr.transcode.worker.support.JobAttemptDescriptions.playingFrom;
import static com.streamarr.transcode.worker.support.JobAttemptDescriptions.seekingTo;
import static com.streamarr.transcode.worker.support.JobAttemptDescriptions.startDescribed;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.serverInstance;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.startVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.stopVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.AudioChannelLayout;
import build.buf.gen.streamarr.transcode.v1.AudioMode;
import build.buf.gen.streamarr.transcode.v1.DescribeJobAttemptCommand;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import build.buf.gen.streamarr.transcode.v1.Fraction;
import build.buf.gen.streamarr.transcode.v1.JobAttemptDescription;
import build.buf.gen.streamarr.transcode.v1.JobAttemptPurpose;
import build.buf.gen.streamarr.transcode.v1.TranscodeMode;
import build.buf.gen.streamarr.transcode.v1.Uuid;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.fakes.ManualScheduledExecutor;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.worker.support.Gate;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime.Connection;
import com.streamarr.transcode.worker.support.SilentFfprobe;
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
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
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
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The pauses that the worker chooses itself, for two server instances that describe their job
 * attempts. The same clock moves the worker, its producers and their time limits, and each media
 * segment of a job attempt lasts 6 s. The timeout abandons the test's thread, because an interrupt
 * ends no wait for a monitor.
 */
@Tag("UnitTest")
@DisplayName("Transcode Worker Pause Choice Tests")
@Timeout(value = 20, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TranscodeWorkerPauseChoiceTest {

  private static final InetSocketAddress FIRST_INSTANCE = serverInstance(1);
  private static final InetSocketAddress SECOND_INSTANCE = serverInstance(2);
  private static final Duration HOLD_LIMIT = Duration.ofSeconds(3);
  private static final Duration FAR_POSITION = Duration.ofMinutes(30);
  private static final Fraction WHOLE_SECONDS =
      Fraction.newBuilder().setNumerator(1).setDenominator(1).build();

  @TempDir Path tempDir;

  private final ScriptedWorkerRuntime runtime =
      ScriptedWorkerRuntime.accepting(describingAcceptance());
  private final VariantJob ofFirst = variantJobBuilder().build();
  private final VariantJob otherOfFirst = variantJobBuilder().build();
  private final VariantJob ofSecond = variantJobBuilder().build();
  private final VariantJob slowStart = variantJobBuilder().build();
  private final VariantJob failingStart = variantJobBuilder().build();
  private final Gate slowLaunch = new Gate();
  private final Set<Uuid> initialized = new HashSet<>();
  private final SilentFfprobe ffprobe = new SilentFfprobe();
  private final ScriptedProcessLauncher launcher = new ScriptedProcessLauncher(this::launch);
  private final ManualScheduledExecutor time = new ManualScheduledExecutor();

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(tempDir.resolve("movie.mkv"), "media");
    runtime.resolveTo(FIRST_INSTANCE, SECOND_INSTANCE);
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

      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));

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
      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));
      startDescribed(second(), ofSecond, pausedAt(Duration.ZERO));
      store(second(), ofSecond, 2);
      assertThat(isPaused(ofSecond)).as("a lead of 12 s is not longer than 12 s").isFalse();

      second().acknowledgeNextUpload(ofSecond.getJobAttemptId());

      processOf(ofSecond).awaitPauseBySignal();
    }
  }

  @Test
  @DisplayName(
      "Should run a paused job attempt as soon as a description says that its viewer skipped past"
          + " its lead when the seek still waits")
  void shouldRunAPausedJobAttemptAsSoonAsItsViewerSkippedPastItsLeadWhenTheSeekStillWaits()
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));
      assertThat(isPaused(ofSecond)).isTrue();

      describe(second(), ofSecond, playingFrom(Duration.ofSeconds(40)).setRevision(2));

      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should end each pause for a seek after 3 s when the description that ends the seek arrives"
          + " 8 s late")
  void shouldEndEachPauseForASeekAfter3SWhenTheDescriptionThatEndsTheSeekArrives8SLate()
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 6);

      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));

      assertPausedForExactly(HOLD_LIMIT, ofSecond);
      time.advance(HOLD_LIMIT);
      storeTheUploadThatBeganBeforeThePauseEnded(second(), ofSecond);
      second().acknowledgeNextUpload(ofSecond.getJobAttemptId());
      processOf(ofSecond).awaitPauseBySignal();
      time.advance(Duration.ofSeconds(2));
      assertThat(isPaused(ofSecond)).isTrue();
      describe(first(), ofFirst, playingFrom(FAR_POSITION).setRevision(2));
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
      startDescribed(second(), ofSecond, playingFrom(Duration.ofSeconds(5)));
      store(second(), ofSecond, 3);
      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));
      time.advance(Duration.ofSeconds(2));

      describe(first(), ofFirst, seekingTo(FAR_POSITION).setRevision(2));

      assertThat(isPaused(ofSecond)).as("13 s of lead covered the whole pause").isTrue();
      time.advance(Duration.ofSeconds(1));
      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should run every paused job attempt at once when a description says that the seek no longer"
          + " waits")
  void shouldRunEveryPausedJobAttemptAtOnceWhenADescriptionSaysThatTheSeekNoLongerWaits()
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(first(), otherOfFirst, 3);
      startAndStore(second(), ofSecond, 3);
      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));
      assertThat(isPaused(otherOfFirst)).isTrue();
      assertThat(isPaused(ofSecond)).isTrue();

      describe(first(), ofFirst, playingFrom(FAR_POSITION).setRevision(2));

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
      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));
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

      startDescribed(first(), reading, seekingTo(FAR_POSITION));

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

      startDescribed(first(), failingStart, seekingTo(FAR_POSITION));

      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  @Test
  @DisplayName("Should pause for no seek when its worker session has ended")
  void shouldPauseForNoSeekWhenItsWorkerSessionHasEnded() throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));
      first().fail("the server instance went away");
      time.advance(HOLD_LIMIT);

      store(second(), ofSecond, 1);

      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("descriptionsWithoutALead")
  @DisplayName("Should never pause a job attempt for a seek when its viewer's lead is unknown")
  void shouldNeverPauseAJobAttemptForASeekWhenItsViewersLeadIsUnknown(
      String missing, JobAttemptDescription.Builder description) throws Exception {
    try (var _ = startedWorker()) {
      startDescribed(second(), ofSecond, description);
      store(second(), ofSecond, 6);

      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));
      store(second(), ofSecond, 1);

      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  static Stream<Arguments> descriptionsWithoutALead() {
    var impossibleNanos = pausedAt(Duration.ZERO);
    impossibleNanos.getStandingMediaTimeBuilder().setNanos(1_000_000_000);
    var impossibleSeconds = playingFrom(Duration.ZERO);
    impossibleSeconds.getAdvancingMediaTimeBuilder().setSeconds(Long.MAX_VALUE);
    return Stream.of(
        Arguments.of("no position", neededVariant()),
        Arguments.of("no description", JobAttemptDescription.newBuilder()),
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
      startDescribed(second(), relocated.build(), pausedAt(Duration.ofMillis(5_999)));
      store(second(), relocated.build(), 4);
      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));
      assertThat(isPaused(ofSecond)).isFalse();

      describe(second(), ofSecond, pausedAt(Duration.ofSeconds(6)).setRevision(2));

      assertThat(isPaused(ofSecond)).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should keep a job attempt's next long media segment in its lead when it pauses for a seek")
  void shouldKeepAJobAttemptsNextLongMediaSegmentInItsLeadWhenItPausesForASeek() throws Exception {
    var merged = ofSecond.toBuilder();
    merged
        .getExecutionBuilder()
        .setMediaSegmentCount(6)
        .addAllSegmentStartTicks(List.of(0L, 6L, 12L, 18L, 24L, 36L))
        .setSegmentStartTimeBase(WHOLE_SECONDS)
        .setAdvertisedEnd(ProtoDuration.protoDuration(Duration.ofSeconds(42)));
    try (var _ = startedWorker()) {
      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));
      startDescribed(second(), merged.build(), pausedAt(Duration.ZERO));

      store(second(), merged.build(), 3);

      assertThat(isPaused(ofSecond)).as("18 s of lead before a segment of 12 s").isFalse();
      second().acknowledgeNextUpload(ofSecond.getJobAttemptId());
      processOf(ofSecond).awaitPauseBySignal();
    }
  }

  @Test
  @DisplayName("Should keep both job attempts running when a seek waits for each of them")
  void shouldKeepBothJobAttemptsRunningWhenASeekWaitsForEachOfThem() throws Exception {
    try (var _ = startedWorker()) {
      startDescribed(second(), ofSecond, seekingTo(Duration.ZERO));
      store(second(), ofSecond, 3);

      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));

      assertThat(isPaused(ofSecond)).isFalse();
      assertThat(isPaused(ofFirst)).isFalse();
    }
  }

  @ParameterizedTest(name = "revision {0}")
  @ValueSource(longs = {1, 2})
  @DisplayName("Should change nothing when a description arrives twice or after a newer one")
  void shouldChangeNothingWhenADescriptionArrivesTwiceOrAfterANewerOne(long revision)
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startDescribed(first(), ofFirst, playingFrom(FAR_POSITION));
      describe(first(), ofFirst, seekingTo(FAR_POSITION).setRevision(2));
      assertThat(isPaused(ofSecond)).isTrue();

      describe(first(), ofFirst, playingFrom(FAR_POSITION).setRevision(revision));

      assertThat(isPaused(ofSecond)).isTrue();
    }
  }

  @Test
  @DisplayName("Should take a description when its revision is past the highest signed number")
  void shouldTakeADescriptionWhenItsRevisionIsPastTheHighestSignedNumber() throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startDescribed(first(), ofFirst, playingFrom(FAR_POSITION).setRevision(Long.MAX_VALUE));

      describe(first(), ofFirst, seekingTo(FAR_POSITION).setRevision(Long.MAX_VALUE + 1));

      assertThat(isPaused(ofSecond)).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should ignore a description when it names another server instance's job attempt or another"
          + " worker")
  void shouldIgnoreADescriptionWhenItNamesAnotherInstancesJobAttemptOrAnotherWorker()
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startDescribed(first(), ofFirst, playingFrom(FAR_POSITION));

      describe(second(), ofFirst, seekingTo(FAR_POSITION).setRevision(9));
      first()
          .deliver(
              EstablishWorkerSessionResponse.newBuilder()
                  .setDescribeJobAttempt(
                      DescribeJobAttemptCommand.newBuilder()
                          .setTarget(anotherBootOf(first().registration().getWorker()))
                          .setJobAttemptId(ofFirst.getJobAttemptId())
                          .setDescription(seekingTo(FAR_POSITION).setRevision(9)))
                  .build());

      assertThat(isPaused(ofSecond)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should run a paused job attempt when its description arrives while another start holds the"
          + " worker")
  void shouldRunAPausedJobAttemptWhenItsDescriptionArrivesWhileAnotherStartHoldsTheWorker()
      throws Exception {
    try (var _ = startedWorker()) {
      startAndStore(second(), ofSecond, 3);
      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));
      var starting = Thread.ofPlatform().start(() -> startVariant(first(), slowStart));
      try {
        slowLaunch.awaitArrival();

        describe(second(), ofSecond, playingFrom(Duration.ofSeconds(40)).setRevision(2));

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
      startDescribed(first(), otherOfFirst, pausedAt(Duration.ZERO));
      store(first(), otherOfFirst, 2);
      startDescribed(first(), ofFirst, seekingTo(FAR_POSITION));
      time.advance(HOLD_LIMIT);
      time.advance(Duration.ofSeconds(1));
      storeTheUploadThatBeganBeforeThePauseEnded(second(), ofSecond);
      store(second(), ofSecond, 1);
      assertThat(isPaused(ofSecond)).as("it has run for 1 s after a pause of 3 s").isFalse();
      first().acknowledgeNextUpload(otherOfFirst.getJobAttemptId());
      processOf(otherOfFirst).awaitPauseBySignal();

      time.advance(HOLD_LIMIT);

      assertThat(isPaused(otherOfFirst)).isFalse();
      assertThat(isPaused(ofSecond)).isTrue();
    }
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

  // The viewer plays from the start, so each stored media segment adds 6 s to the lead.
  private void startAndStore(Connection connection, VariantJob job, int mediaSegments)
      throws InterruptedException {
    startDescribed(connection, job, playingFrom(Duration.ZERO));
    store(connection, job, mediaSegments);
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

    return ffmpegThatRunsUntilItQuits();
  }

  // Writes everything but the last byte of its last media segment, so it stays alive until it is
  // asked to quit.
  private static ScriptedProcess ffmpegThatRunsUntilItQuits() {
    var output = bytesOf(ENCODED_RECORDING);
    return ScriptedProcess.builder()
        .output(output)
        .pauseAfter(output.length - 1)
        .resumesOnQuit(true)
        .exitTiming(ExitTiming.AT_QUIT)
        .build();
  }

  private TranscodeWorker startedWorker() throws Exception {
    var worker =
        workerBuilder(tempDir)
            .configuration(
                workerConfigurationBuilder()
                    .availableSlots(4)
                    .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, tempDir))
                    .build())
            .runtime(runtime)
            .ffprobe(ffprobe.executor())
            .engine(engineBuilder(launcher).clock(time).build())
            .clock(time)
            .pauseReleases(() -> time)
            .build();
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

  /** How the job attempt that a seek waits for ends once it runs. */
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
        // The producer reads on, and finds that FFmpeg has ended, once its uploads are accepted.
        connection.releaseAcknowledgements();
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
