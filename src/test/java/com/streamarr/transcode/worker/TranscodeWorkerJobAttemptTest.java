package com.streamarr.transcode.worker;

import static com.streamarr.transcode.engine.FfmpegRecordings.bytesOf;
import static com.streamarr.transcode.engine.FfmpegRecordings.recording;
import static com.streamarr.transcode.fixtures.DeliveredSamples.assertCarriesTheRecordedSamples;
import static com.streamarr.transcode.fixtures.DeliveredSamples.audioSamplesOfTheDeliveredSegments;
import static com.streamarr.transcode.fixtures.Races.awaitStart;
import static com.streamarr.transcode.fixtures.RecordingEdits.withBytesAfterTheFirstVideoSample;
import static com.streamarr.transcode.fixtures.RecordingEdits.withSoundTrackHandledAs;
import static com.streamarr.transcode.fixtures.RecordingFixtures.ENCODED_RECORDING;
import static com.streamarr.transcode.fixtures.RecordingFixtures.uploadNames;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engine;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engineBuilder;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.copyJobBuilderFor;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.serverInstance;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.startVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.stopVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import build.buf.gen.streamarr.transcode.v1.AudioMode;
import build.buf.gen.streamarr.transcode.v1.CompatibleBase;
import build.buf.gen.streamarr.transcode.v1.Deinterlace;
import build.buf.gen.streamarr.transcode.v1.DeinterlaceOutput;
import build.buf.gen.streamarr.transcode.v1.DolbyVisionAbsent;
import build.buf.gen.streamarr.transcode.v1.DolbyVisionConfiguration;
import build.buf.gen.streamarr.transcode.v1.DolbyVisionPresent;
import build.buf.gen.streamarr.transcode.v1.DolbyVisionRpuPlacement;
import build.buf.gen.streamarr.transcode.v1.EncoderPreset;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest.EventCase;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import build.buf.gen.streamarr.transcode.v1.FieldOrder;
import build.buf.gen.streamarr.transcode.v1.Fraction;
import build.buf.gen.streamarr.transcode.v1.JobAttemptCompleted;
import build.buf.gen.streamarr.transcode.v1.JobAttemptFailed;
import build.buf.gen.streamarr.transcode.v1.JobAttemptFailure;
import build.buf.gen.streamarr.transcode.v1.JobAttemptProgress;
import build.buf.gen.streamarr.transcode.v1.Presence;
import build.buf.gen.streamarr.transcode.v1.SegmentContentType;
import build.buf.gen.streamarr.transcode.v1.SourceEndedEarly;
import build.buf.gen.streamarr.transcode.v1.SourceStreamEnd;
import build.buf.gen.streamarr.transcode.v1.StartVariantCommand;
import build.buf.gen.streamarr.transcode.v1.SubtitleMode;
import build.buf.gen.streamarr.transcode.v1.TranscodeDecision;
import build.buf.gen.streamarr.transcode.v1.TranscodeExecution;
import build.buf.gen.streamarr.transcode.v1.TranscodeMode;
import build.buf.gen.streamarr.transcode.v1.Uuid;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.VideoCodecFamily;
import build.buf.gen.streamarr.transcode.v1.VideoCodecProfile;
import build.buf.gen.streamarr.transcode.v1.VideoCodecTier;
import build.buf.gen.streamarr.transcode.v1.VideoDecision;
import build.buf.gen.streamarr.transcode.v1.VideoDynamicRange;
import build.buf.gen.streamarr.transcode.v1.VideoMode;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.UnknownFieldSet;
import com.streamarr.transcode.engine.CopiedVideoTiming;
import com.streamarr.transcode.engine.fmp4.RpuMovingCopies;
import com.streamarr.transcode.fakes.ScriptedKeyframeSource;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.fixtures.Mp4Samples;
import com.streamarr.transcode.fixtures.SteppedClock;
import com.streamarr.transcode.fixtures.TopLevelBoxes;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.awaitility.core.ConditionFactory;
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

@Tag("UnitTest")
@DisplayName("Transcode Worker Job Attempt Tests")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class TranscodeWorkerJobAttemptTest {

  // The 10.01 s keyframes of the recording 10-copy-gop-exceeds-period in its 1/24000 time base.
  private static final List<Long> TEN_SECOND_KEYFRAME_TICKS = List.of(0L, 240_240L, 480_480L);
  // 20 s of video and 23.5 s of audio, with keyframes at 0 s, 6 s, 12 s and 18 s.
  private static final String AUDIO_TAIL_RECORDING = "06-encode-audio-tail.fmp4";
  private static final String HELD_ENCODE_RECORDING = "01-encode-cfr-seek30.fmp4";
  // The server lists an encode's segment starts in whole seconds.
  private static final Fraction WHOLE_SECONDS =
      Fraction.newBuilder().setNumerator(1).setDenominator(1).build();

  private static final Duration EVENT_LIMIT = Duration.ofSeconds(10);
  private static final int UPLOAD_MESSAGE_BYTES = 64 * 1024;
  private static final int RACE_ITERATIONS = 100;
  private static final int BURSTS = 10;
  private static final int BURST_SLOTS = 2;
  private static final long MIB = 1024 * 1024;
  private static final int ONE_COPY_HEAP_MIB = 1280;

  @TempDir Path tempDir;

  private final ScriptedWorkerRuntime runtime = new ScriptedWorkerRuntime();

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(tempDir.resolve("movie.mkv"), "media");
  }

  // The recording's last segment holds the source's last video frame; the source's audio, stream
  // 1, runs on two segments further, and the job advertises three segments more than it delivers.
  @Test
  @DisplayName(
      "Should report each chosen stream's end and the last delivered segment, with the audio after"
          + " it, when the FFmpeg that reads the source shows its audio running past the video")
  void shouldReportEachStreamsEndAndTheLastDeliveredSegmentWhenTheAudioRunsPastTheVideo()
      throws Exception {
    var recording = recording(ENCODED_RECORDING);
    var lastSegment = recording.segments().getLast().number();
    var audioStartTicks = (lastSegment + 2) * 6 * 48_000L;
    var launcher =
        ScriptedProcessLauncher.forCommands((_, _) ->
            ScriptedProcess.builder()
                .output(bytesOf(ENCODED_RECORDING))
                .stderr(
                    """
                    Stream mapping:
                      Stream #0:0 -> #1:0 (copy)
                      Stream #0:1 -> #1:1 (copy)
                    #tb 0: 1/1000
                    #tb 1: 1/48000
                    0, %d, %d, 40, 1000, 0x0a1b2c3d
                    1, %d, %d, 1024, 300, 0x0a1b2c3d
                    """
                        .formatted(
                            lastSegment * 6_000L,
                            lastSegment * 6_000L,
                            audioStartTicks,
                            audioStartTicks))
                .build());
    var job = copyJobBuilderFor(recording);
    job.getExecutionBuilder().setMediaSegmentCount(lastSegment + 4);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      var completed = lastEvent(connection).getJobAttemptCompleted();
      assertThat(completed.getSourceEndedEarly())
          .isEqualTo(
              SourceEndedEarly.newBuilder()
                  .setLastSegmentWithSourceMedia(lastSegment)
                  .addStreamIndexesWithMediaAfterLastSegment(1)
                  .build());
      assertThat(completed.getStreamEndsList())
          .containsExactly(
              streamEnd(0, Duration.ofMillis(lastSegment * 6_000L + 40)),
              streamEnd(1, Duration.ofSeconds((lastSegment + 2) * 6L).plusNanos(21_333_333)));
    }
  }

  @Test
  @DisplayName(
      "Should report no stream end and no early end when the FFmpeg that reads the source shows"
          + " none of its streams")
  void shouldReportNoStreamEndAndNoEarlyEndWhenTheSourceShowsNoneOfItsStreams() throws Exception {
    var job = variantJobBuilder().build();

    try (var worker = worker(ScriptedProcessLauncher.writing(ENCODED_RECORDING))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      var completed = lastEvent(connection).getJobAttemptCompleted();
      assertThat(completed.hasSourceEndedEarly()).isFalse();
      assertThat(completed.getStreamEndsList()).isEmpty();
    }
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({"TRANSCODE_MODE_REMUX, copy", "TRANSCODE_MODE_VIDEO_TRANSCODE, libx264"})
  @DisplayName(
      "Should upload every segment as fragmented MP4 without a hold when a copy or an unheld encode"
          + " completes")
  void shouldUploadEverySegmentAsFragmentedMp4WithoutAHoldWhenACopyOrUnheldEncodeCompletes(
      TranscodeMode mode, String videoEncoder) throws Exception {
    var recording = recording(ENCODED_RECORDING);
    var launcher = ScriptedProcessLauncher.writing(ENCODED_RECORDING);
    var job = variantJobBuilder(mode).build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      assertThat(launcher.mediaCommand(fromProto(job.getJobAttemptId())))
          .containsSequence("-c:v", videoEncoder)
          .as("a job that holds no picture pads none")
          .noneMatch(argument -> argument.contains("tpad="));
      assertThat(connection.uploads())
          .extracting(upload -> upload.metadata().getSegmentName())
          .containsExactlyElementsOf(uploadNames(recording));
      assertThat(connection.uploads())
          .allSatisfy(upload -> {
            var metadata = upload.metadata();
            assertThat(metadata.getContentType())
                .isEqualTo(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4);
            assertThat(metadata.getContentLengthBytes()).isEqualTo(upload.content().length);
            assertThat(metadata.getJobAttemptId()).isEqualTo(job.getJobAttemptId());
            assertThat(metadata.getJobId()).isEqualTo(job.getJobId());
            assertThat(metadata.getStreamSessionId()).isEqualTo(job.getStreamSessionId());
            assertThat(metadata.getVariantLabel()).isEqualTo(job.getVariant().getVariantLabel());
            assertThat(metadata.getWorker()).isEqualTo(connection.registration().getWorker());
          });
      assertCarriesTheRecordedSamples(uploadedBytes(connection), recording);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidFirstMediaData")
  @DisplayName("Should fail without uploading a media segment when the first mdat is invalid")
  void shouldFailWithoutUploadingAMediaSegmentWhenTheFirstMdatIsInvalid(
      String damage, byte[] output) throws Exception {
    var launcher =
        new ScriptedProcessLauncher(_ -> ScriptedProcess.builder().output(output).build());
    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, variantJobBuilder().build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      assertThat(connection.uploads())
          .extracting(upload -> upload.metadata().getSegmentName())
          .containsExactly("init.mp4");
    }
  }

  static Stream<Arguments> invalidFirstMediaData() {
    var recording = bytesOf(ENCODED_RECORDING);
    var mdat =
        TopLevelBoxes.of(recording).stream()
            .filter(box -> box.type().equals("mdat"))
            .findFirst()
            .orElseThrow();
    var unsized = Arrays.copyOf(recording, mdat.end());
    ByteBuffer.wrap(unsized).putInt(mdat.start(), 0);
    return Stream.of(
        Arguments.of("size zero with all sample bytes present", unsized),
        Arguments.of("one byte missing", Arrays.copyOf(recording, mdat.end() - 1)));
  }

  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "TRANSCODE_MODE_REMUX, SUBTITLE_MODE_EXCLUDE, true",
    "TRANSCODE_MODE_FULL_TRANSCODE, SUBTITLE_MODE_EXCLUDE, true",
    "TRANSCODE_MODE_REMUX, SUBTITLE_MODE_SIDECAR, false",
    "TRANSCODE_MODE_FULL_TRANSCODE, SUBTITLE_MODE_SIDECAR, false"
  })
  @DisplayName("Should map the absolute chosen video stream index when a job starts")
  void shouldMapTheAbsoluteChosenVideoStreamIndexWhenAJobStarts(
      TranscodeMode mode, SubtitleMode subtitleMode, boolean excludesSubtitles) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder(mode);
    job.getDecisionBuilder().getVideoBuilder().setStreamIndex(2);
    job.getDecisionBuilder().getSubtitleBuilder().setMode(subtitleMode);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      var command = launcher.command(fromProto(job.getJobAttemptId()));
      assertThat(command).containsSequence("-map", "0:2").doesNotContain("0:v:0", "0:v:2");
      assertThat(command.contains("-0:s")).isEqualTo(excludesSubtitles);
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_REMUX", "TRANSCODE_MODE_FULL_TRANSCODE"})
  @DisplayName("Should refuse the job when the chosen video stream index is missing")
  void shouldRefuseTheJobWhenTheChosenVideoStreamIndexIsMissing(TranscodeMode mode)
      throws Exception {
    var job = variantJobBuilder(mode);
    job.getDecisionBuilder().getVideoBuilder().clearStreamIndex();

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  @ParameterizedTest
  @CsvSource({"24000/1001, 145", "30000/1001, 181", "4294967295/4294967295, 7"})
  @DisplayName(
      "Should pass the exact output frame rate to FFmpeg when the job states it as a fraction")
  void shouldPassTheExactOutputFrameRateToFfmpegWhenTheJobStatesItAsAFraction(
      String exactRate, String expectedGop) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    var terms = exactRate.split("/");
    job.getExecutionBuilder()
        .setOutputFrameRate(
            Fraction.newBuilder()
                .setNumerator(Integer.parseUnsignedInt(terms[0]))
                .setDenominator(Integer.parseUnsignedInt(terms[1])));

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.command(fromProto(job.getJobAttemptId())))
          .containsSequence("-r:v:0", exactRate)
          .containsSequence("-g:v:0", expectedGop);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, Integer.MIN_VALUE})
  @DisplayName("Should refuse the job when the chosen video stream index exceeds FFmpeg's range")
  void shouldRefuseTheJobWhenTheChosenVideoStreamIndexExceedsFfmpegsRange(int streamIndex)
      throws Exception {
    var job = variantJobBuilder();
    job.getDecisionBuilder().getVideoBuilder().setStreamIndex(streamIndex);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 17, 128})
  @DisplayName(
      "Should upload a segment in full-sized data messages when it is larger than one message")
  void shouldUploadASegmentInFullSizedDataMessagesWhenItIsLargerThanOneMessage(int segmentMiB)
      throws Exception {
    var segmentBytes = segmentMiB * 1024 * 1024;
    var output = new AtomicReference<>(bytesOf(ENCODED_RECORDING));
    var launcher =
        new ScriptedProcessLauncher(_ -> ScriptedProcess.builder().output(output.get()).build());
    var recorded = variantJobBuilder().build();
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, recorded);
      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      // The worker rebuilds the first media segment, so only an attempt measures its length before
      // the grown first video sample brings it to the size under test.
      var recordedSegmentBytes = uploadsOf(connection, recorded).get(1).content().length;
      output.set(
          withBytesAfterTheFirstVideoSample(
              bytesOf(ENCODED_RECORDING), new byte[segmentBytes - recordedSegmentBytes]));
      startVariant(connection, job);

      awaitEvents(
          connection,
          EventCase.JOB_ATTEMPT_STARTED,
          EventCase.JOB_ATTEMPT_COMPLETED,
          EventCase.JOB_ATTEMPT_STARTED,
          EventCase.JOB_ATTEMPT_COMPLETED);
      var uploads = uploadsOf(connection, job);
      var firstMediaSegment = uploads.get(1);
      assertThat(firstMediaSegment.dataMessageLengths())
          .hasSizeGreaterThan(2)
          .last()
          .satisfies(
              length -> assertThat(length).isPositive().isLessThanOrEqualTo(UPLOAD_MESSAGE_BYTES));
      assertThat(firstMediaSegment.dataMessageLengths().subList(0, 2))
          .containsOnly(UPLOAD_MESSAGE_BYTES);
      assertThat(firstMediaSegment.metadata().getContentLengthBytes()).isEqualTo(segmentBytes);
      assertThat(firstMediaSegment.content()).hasSize(segmentBytes);
      var uploaded = uploadedBytes(uploads);
      assertCarriesTheRecordedSamples(uploaded, recording(ENCODED_RECORDING), output.get());
      var uploadedMovie = Mp4Samples.read(uploaded);
      assertThat(uploadedMovie.samplesOf(uploadedMovie.audioTrack()))
          .containsExactlyElementsOf(
              audioSamplesOfTheDeliveredSegments(recording(ENCODED_RECORDING)));
    }
  }

  @Test
  @DisplayName("Should ask FFmpeg to quit when the worker cannot report that the attempt started")
  void shouldAskFfmpegToQuitWhenTheWorkerCannotReportThatTheAttemptStarted() throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.registration();
      connection.refuseMessages();

      startVariant(connection, job);

      var process = processOf(launcher, job);
      assertThat(process.isAlive()).isFalse();
      assertThat(process.stdinText()).isEqualTo("q");
      assertThat(eventsOf(connection)).isEmpty();
    }
  }

  @Test
  @DisplayName("Should send each upload message only when the upload call is ready for it")
  void shouldSendEachUploadMessageOnlyWhenTheUploadCallIsReadyForIt() throws Exception {
    var recording = recording(ENCODED_RECORDING);
    var job = variantJobBuilder().build();

    try (var worker = worker(ScriptedProcessLauncher.writing(ENCODED_RECORDING))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.withholdUploadReadiness();
      startVariant(connection, job);

      // The metadata and one data message for the initialization segment and each segment.
      var expectedMessages = 2 * (recording.segments().size() + 1);
      for (var granted = 1; granted <= expectedMessages; granted++) {
        connection.grantUploadMessage();
        var sent = granted;
        await()
            .pollInterval(Duration.ofMillis(5))
            .atMost(EVENT_LIMIT)
            .until(() -> connection.uploadMessageCount() >= sent);
      }

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      assertThat(connection.uploadMessagesSentWhileNotReady()).isZero();
      assertThat(connection.uploadMessageCount()).isEqualTo(expectedMessages);
    }
  }

  @Test
  @DisplayName(
      "Should refuse an encode as a full encode cap without launching FFmpeg when every slot runs"
          + " an encode")
  void shouldRefuseAnEncodeAsAFullEncodeCapWithoutLaunchingFfmpegWhenEverySlotRunsAnEncode()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var first = encodeJobBuilder().build();
    var second = encodeJobBuilder().build();
    var beyond = encodeJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      assertThat(connection.registration().getAvailableSlots()).isEqualTo(2);
      startVariant(connection, first);
      startVariant(connection, second);

      startVariant(connection, beyond);

      assertThat(eventsOf(connection))
          .containsExactly(
              EventCase.JOB_ATTEMPT_STARTED,
              EventCase.JOB_ATTEMPT_STARTED,
              EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getJobAttemptId())
          .isEqualTo(beyond.getJobAttemptId());
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED);
      assertThat(launcher.hasLaunched(fromProto(beyond.getJobAttemptId()))).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should refuse an encode from another worker session as a full encode cap when every slot"
          + " runs an encode")
  void shouldRefuseAnEncodeFromAnotherWorkerSessionAsAFullEncodeCapWhenEverySlotRunsAnEncode()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var beyond = encodeJobBuilder().build();
    runtime.resolveTo(serverInstance(1), serverInstance(2));

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var first = runtime.connection(serverInstance(1));
      var second = runtime.connection(serverInstance(2));
      startVariant(first, encodeJobBuilder().build());
      startVariant(second, encodeJobBuilder().build());

      startVariant(second, beyond);

      assertThat(failureOf(second, beyond))
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED);
      assertThat(launcher.hasLaunched(fromProto(beyond.getJobAttemptId()))).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should refuse a copy from another worker session as a full copy cap when the worker's heap"
          + " holds no more copies")
  void shouldRefuseACopyFromAnotherWorkerSessionAsAFullCopyCapWhenTheHeapHoldsNoMoreCopies()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var beyond = variantJobBuilder().build();
    runtime.resolveTo(serverInstance(1), serverInstance(2));

    try (var worker = workerWithHeap(launcher, ONE_COPY_HEAP_MIB)) {
      worker.start("localhost", 1);
      var first = runtime.connection(serverInstance(1));
      var second = runtime.connection(serverInstance(2));
      startVariant(first, variantJobBuilder().build());

      startVariant(second, beyond);

      assertThat(failureOf(second, beyond))
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED);
      assertThat(launcher.hasLaunched(fromProto(beyond.getJobAttemptId()))).isFalse();
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {TranscodeMode.TRANSCODE_MODE_UNSPECIFIED_VALUE, Integer.MAX_VALUE})
  @DisplayName(
      "Should reject an invalid transcode mode as a specification error when a slot is free")
  void shouldRejectAnInvalidModeAsASpecificationErrorWhenASlotIsFree(int mode) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var invalid = jobWithInvalidMode(mode);

    try (var worker = workerWithHeap(launcher, ONE_COPY_HEAP_MIB)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, invalid);

      assertThat(failureOf(connection, invalid))
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
      assertThat(launcher.hasLaunchedAny()).isFalse();
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {TranscodeMode.TRANSCODE_MODE_UNSPECIFIED_VALUE, Integer.MAX_VALUE})
  @DisplayName(
      "Should report a full encode cap before rejecting an invalid transcode mode when slots are"
          + " full")
  void shouldReportAFullEncodeCapBeforeRejectingAnInvalidModeWhenSlotsAreFull(int mode)
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var invalid = jobWithInvalidMode(mode);

    try (var worker = workerWithHeap(launcher, ONE_COPY_HEAP_MIB)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startJobs(connection);
      startVariant(connection, invalid);

      assertThat(failureOf(connection, invalid))
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED);
      assertThat(launcher.hasLaunched(fromProto(invalid.getJobAttemptId()))).isFalse();
      assertThat(worker.copyFullness()).isZero();
    }
  }

  // An unknown mode does not require a video encoder's preset or frame rate.
  private static VariantJob jobWithInvalidMode(int mode) {
    var job = variantJobBuilder();
    job.getDecisionBuilder().setModeValue(mode);
    job.getVariantBuilder().clearEncoderPreset();
    job.getExecutionBuilder().clearOutputFrameRate();
    return job.build();
  }

  @Test
  @DisplayName("Should reject an encode without a preset as invalid even when slots are full")
  void shouldRejectAnEncodeWithoutAPresetAsInvalidEvenWhenSlotsAreFull() throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var encode = encodeJobBuilder();
    encode.getVariantBuilder().clearEncoderPreset();
    var invalid = encode.build();

    try (var worker = workerWithHeap(launcher, ONE_COPY_HEAP_MIB)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startJobs(connection);
      startVariant(connection, invalid);

      assertThat(failureOf(connection, invalid))
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
      assertThat(launcher.hasLaunched(fromProto(invalid.getJobAttemptId()))).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should run a job in the slot a stopped attempt freed while its FFmpeg is still quitting")
  void shouldRunAJobInTheSlotAStoppedAttemptFreedWhileItsFfmpegIsStillQuitting() throws Exception {
    var launcher =
        new ScriptedProcessLauncher(_ ->
            ScriptedProcessLauncher.runningProcessBuilder()
                .exitTiming(ExitTiming.WHEN_TEST_EXITS)
                .build());
    var stopped = encodeJobBuilder().build();
    var running = encodeJobBuilder().build();
    var next = encodeJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, stopped);
      startVariant(connection, running);
      var quitting = processOf(launcher, stopped);
      stopVariant(connection, stopped);
      await().atMost(EVENT_LIMIT).until(() -> quitting.stdinText().equals("q"));

      startVariant(connection, next);

      assertThat(quitting.isAlive()).isTrue();
      assertThat(eventsOf(connection))
          .containsExactly(
              EventCase.JOB_ATTEMPT_STARTED,
              EventCase.JOB_ATTEMPT_STARTED,
              EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.hasLaunched(fromProto(next.getJobAttemptId()))).isTrue();
      quitting.exit();
      processOf(launcher, running).exit();
      processOf(launcher, next).exit();
    }
  }

  @Test
  @DisplayName("Should reuse freed slots when stops and starts arrive in bursts")
  void shouldReuseFreedSlotsWhenStopsAndStartsArriveInBursts() throws Exception {
    var recording = recording(ENCODED_RECORDING);
    var firstFragmentOfSegment1 = recording.segments().get(1).firstFragmentIndex();
    var output = bytesOf(ENCODED_RECORDING);
    var readerWaits = endOfFragment(output, firstFragmentOfSegment1);
    var launcher =
        new ScriptedProcessLauncher(_ ->
            ScriptedProcess.builder()
                .output(Arrays.copyOf(output, endOfFragment(output, firstFragmentOfSegment1 + 2)))
                .exitTiming(ExitTiming.WHEN_TEST_EXITS)
                .build());
    var started = new ArrayList<VariantJob>();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.withholdAcknowledgements();
      var running = startJobs(connection);
      started.addAll(running);
      awaitEachReaderAt(launcher, running, readerWaits);
      for (var burst = 0; burst < BURSTS; burst++) {
        var stopped = running;
        stopJobs(connection, stopped);
        running = startJobs(connection);
        started.addAll(running);

        awaitEachReaderAt(launcher, running, readerWaits);
        assertThat(stopped)
            .allSatisfy(job -> {
              assertThat(processOf(launcher, job).isAlive()).isTrue();
              assertThat(terminalEventsOf(connection, job)).isEmpty();
            });
        stopped.forEach(job -> processOf(launcher, job).exit());
        stopped.forEach(job -> awaitTerminalEvent(connection, job));
      }

      stopJobs(connection, running);
      running.forEach(job -> processOf(launcher, job).exit());
      running.forEach(job -> awaitTerminalEvent(connection, job));
      assertThat(started)
          .hasSize((BURSTS + 1) * BURST_SLOTS)
          .allSatisfy(job ->
              assertThat(terminalEventsOf(connection, job))
                  .containsExactly(EventCase.JOB_ATTEMPT_STOPPED));
      assertThat(eventsOf(connection)).doesNotContain(EventCase.JOB_ATTEMPT_FAILED);
    }
  }

  // Each copy holds up to 256 MiB of FFmpeg's output in the heap, beside a 512 MiB reserve and the
  // 256 MiB of each of the worker's two slots.
  @ParameterizedTest
  @CsvSource({"1279, 0", "1280, 1", "1535, 1", "1536, 2"})
  @DisplayName(
      "Should refuse a copy as a full copy cap and still start an encode when the worker's heap"
          + " holds no more copies")
  void shouldRefuseACopyAsAFullCopyCapAndStillStartAnEncodeWhenTheWorkersHeapHoldsNoMoreCopies(
      int heapMiB, int heldCopies) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var held = IntStream.range(0, heldCopies).mapToObj(_ -> variantJobBuilder().build()).toList();
    var beyond = variantJobBuilder().build();
    var encode = encodeJobBuilder().build();

    try (var worker = workerWithHeap(launcher, heapMiB)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      held.forEach(job -> startVariant(connection, job));

      startVariant(connection, beyond);
      startVariant(connection, encode);

      var expected =
          new ArrayList<>(Collections.nCopies(heldCopies, EventCase.JOB_ATTEMPT_STARTED));
      expected.add(EventCase.JOB_ATTEMPT_FAILED);
      expected.add(EventCase.JOB_ATTEMPT_STARTED);
      assertThat(eventsOf(connection)).containsExactlyElementsOf(expected);
      var refusal = failureOf(connection, beyond);
      assertThat(refusal).isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED);
      assertThat(launcher.hasLaunched(fromProto(beyond.getJobAttemptId()))).isFalse();
      assertThat(launcher.hasLaunched(fromProto(encode.getJobAttemptId()))).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should hold the copy place until an audio transcode exits when both encode slots are full")
  void shouldHoldTheCopyPlaceUntilAnAudioTranscodeExitsWhenBothEncodeSlotsAreFull()
      throws Exception {
    var launcher =
        new ScriptedProcessLauncher(_ ->
            ScriptedProcessLauncher.runningProcessBuilder()
                .exitTiming(ExitTiming.AT_END_OF_OUTPUT)
                .build());
    var copy = copyThatEncodesItsAudioJobBuilder().build();
    var beyond = variantJobBuilder().build();
    var next = variantJobBuilder().build();

    try (var worker = workerWithHeap(launcher, ONE_COPY_HEAP_MIB)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      var encodes = startJobs(connection);
      startVariant(connection, copy);
      var process = processOf(launcher, copy);
      assertThat(worker.copyFullness()).isEqualTo(1.0);

      startVariant(connection, beyond);

      assertThat(failureOf(connection, beyond))
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED);
      assertThat(launcher.hasLaunched(fromProto(beyond.getJobAttemptId()))).isFalse();
      process.resume();
      assertThat(awaitTerminalEvent(connection, copy)).isEqualTo(EventCase.JOB_ATTEMPT_COMPLETED);
      assertThat(process.isAlive()).isFalse();
      assertThat(worker.copyFullness()).isZero();
      startVariant(connection, next);
      assertThat(processOf(launcher, next).isAlive()).isTrue();
      assertThat(encodes)
          .hasSize(2)
          .allSatisfy(job -> assertThat(processOf(launcher, job).isAlive()).isTrue());
    }
  }

  @Test
  @DisplayName(
      "Should run a copy in the place that a stopped copy freed while its FFmpeg is still quitting")
  void shouldRunACopyInThePlaceThatAStoppedCopyFreedWhileItsFfmpegIsStillQuitting()
      throws Exception {
    var launcher =
        new ScriptedProcessLauncher(_ ->
            ScriptedProcessLauncher.runningProcessBuilder()
                .exitTiming(ExitTiming.WHEN_TEST_EXITS)
                .build());
    var stopped = variantJobBuilder().build();
    var next = variantJobBuilder().build();

    try (var worker = workerWithHeap(launcher, ONE_COPY_HEAP_MIB)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, stopped);
      var quitting = processOf(launcher, stopped);
      stopVariant(connection, stopped);
      await().atMost(EVENT_LIMIT).until(() -> quitting.stdinText().equals("q"));

      startVariant(connection, next);

      assertThat(quitting.isAlive()).isTrue();
      assertThat(eventsOf(connection))
          .containsExactly(EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.hasLaunched(fromProto(next.getJobAttemptId()))).isTrue();
      quitting.exit();
      processOf(launcher, next).exit();
    }
  }

  private TranscodeWorker workerWithHeap(ScriptedProcessLauncher launcher, int heapMiB) {
    return workerBuilder(tempDir)
        .runtime(runtime)
        .engine(engine(launcher))
        .maximumHeapBytes(heapMiB * MIB)
        .build();
  }

  private static JobAttemptFailure failureOf(
      ScriptedWorkerRuntime.Connection connection, VariantJob job) {
    return connection.events().stream()
        .filter(EstablishWorkerSessionRequest::hasJobAttemptFailed)
        .map(EstablishWorkerSessionRequest::getJobAttemptFailed)
        .filter(failed -> failed.getJobAttemptId().equals(job.getJobAttemptId()))
        .map(JobAttemptFailed::getFailure)
        .findFirst()
        .orElseThrow();
  }

  // A job attempt that encodes the video, which takes one of the worker's slots.
  private static VariantJob.Builder encodeJobBuilder() {
    return variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
  }

  private static List<VariantJob> startJobs(ScriptedWorkerRuntime.Connection connection) {
    var jobs = IntStream.range(0, BURST_SLOTS).mapToObj(_ -> encodeJobBuilder().build()).toList();
    for (var job : jobs) {
      startVariant(connection, job);
    }

    return jobs;
  }

  private static void stopJobs(ScriptedWorkerRuntime.Connection connection, List<VariantJob> jobs) {
    for (var job : jobs) {
      stopVariant(connection, job);
    }
  }

  private static void awaitEachReaderAt(
      ScriptedProcessLauncher launcher, List<VariantJob> jobs, int offset) {
    jobs.forEach(job -> promptly().until(() -> processOf(launcher, job).bytesTaken() == offset));
  }

  private static ScriptedProcess processOf(ScriptedProcessLauncher launcher, VariantJob job) {
    return launcher.process(fromProto(job.getJobAttemptId()));
  }

  // Where the fragment at this position after the initialization segment ends.
  private static int endOfFragment(byte[] output, int fragmentIndex) {
    return TopLevelBoxes.of(output).stream()
        .filter(box -> box.type().equals("mdat"))
        .skip(fragmentIndex)
        .findFirst()
        .orElseThrow()
        .end();
  }

  @Test
  @DisplayName(
      "Should hold the last frame and pad the audio up to the job's advertised end when a job"
          + " encodes both chosen streams with the early-end instructions")
  void shouldHoldTheLastFrameAndPadTheAudioUpToTheAdvertisedEndWhenAJobCarriesBothInstructions()
      throws Exception {
    var launcher = ScriptedProcessLauncher.runningFromAKeyframeAtEachSeek();
    var job = heldAndPaddedJob();
    job.getExecutionBuilder().setStartSequenceNumber(10);
    fromAStoredKeyframe(job, 54);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED);
      var command = launcher.mediaCommand(fromProto(job.getJobAttemptId()));
      assertThat(command).containsSequence("-ss", "54", "-noaccurate_seek");
      assertThat(command.get(command.lastIndexOf("-filter_complex") + 1))
          .contains(
              ",fps=24/1:eof_action=pass,tpad=stop=-1:stop_mode=clone,trim=start_pts=1296:end_pts=2028"
                  + "[held_video];");
      assertThat(command.get(command.indexOf("-filter_complex") + 1))
          .endsWith(
              "apad,asetpts='if(isnan(PTS),60/TB+N/SR/TB,PTS)',atrim=start=60"
                  + ",asetpts='PTS-round((0+floor(5*SR/(1024))*(1024))/SR/TB)',atrim=end=85.5"
                  + ",aformat=sample_fmts=fltp:sample_rates="
                  + "96000|88200|64000|48000|44100|32000|24000|22050|16000|12000|11025|8000|7350"
                  + ":channel_layouts=stereo[filtered_held_audio]");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("earlyEndInstructionsThatTheJobContradicts")
  @DisplayName(
      "Should refuse the job as an invalid specification when it holds the last frame or pads"
          + " the audio of a stream it does not encode, or without a positive advertised end")
  void shouldRefuseTheJobWhenAnEarlyEndInstructionLacksAnEncodeOrAPositiveAdvertisedEnd(
      String contradiction, UnaryOperator<VariantJob.Builder> change) throws Exception {
    assertRefusedAsAnInvalidSpecification(change.apply(heldAndPaddedJob()).build());
  }

  static Stream<Arguments> earlyEndInstructionsThatTheJobContradicts() {
    return Stream.of(
        Arguments.of(
            "a stream copy holds the last frame",
            (UnaryOperator<VariantJob.Builder>)
                job -> {
                  var copy = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
                  copy.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
                  copy.setExecution(job.getExecution());
                  return copy;
                }),
        Arguments.of(
            "copied audio is padded",
            (UnaryOperator<VariantJob.Builder>)
                job -> {
                  job.getDecisionBuilder().getAudioBuilder().setMode(AudioMode.AUDIO_MODE_COPY);
                  return job;
                }),
        Arguments.of(
            "the advertised end is missing",
            (UnaryOperator<VariantJob.Builder>)
                job -> {
                  job.getExecutionBuilder().clearAdvertisedEnd();
                  return job;
                }),
        Arguments.of(
            "the advertised end is missing for padding alone",
            (UnaryOperator<VariantJob.Builder>)
                job -> {
                  job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(false);
                  job.getExecutionBuilder().clearAdvertisedEnd();
                  return job;
                }),
        Arguments.of(
            "the advertised end is zero",
            (UnaryOperator<VariantJob.Builder>)
                job -> {
                  job.getExecutionBuilder().getAdvertisedEndBuilder().setSeconds(0).setNanos(0);
                  return job;
                }));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("readsThatTheJobContradicts")
  @DisplayName(
      "Should refuse the job as an invalid specification, before any search, when where it reads"
          + " from breaks the contract")
  void shouldRefuseTheJobBeforeAnySearchWhenWhereItReadsFromBreaksTheContract(
      String contradiction, VariantJob.Builder job) throws Exception {
    var launcher = ScriptedProcessLauncher.running();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
      assertThat(launcher.hasLaunchedAny()).as("no keyframe scan and no encode").isFalse();
    }
  }

  static Stream<Arguments> readsThatTheJobContradicts() {
    var copy = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_REMUX);
    copy.getExecutionBuilder().setStartSequenceNumber(3);
    copy.getExecutionBuilder().getSeekPositionBuilder().setSeconds(18);
    copy.getExecutionBuilder().getReadFromLastKeyframePresentingAtOrBeforeBuilder().setSeconds(17);
    var fromSegmentZero = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    fromSegmentZero
        .getExecutionBuilder()
        .getReadFromLastKeyframePresentingAtOrBeforeBuilder()
        .setSeconds(17);
    var storedAlone = encodeFromSegment3();
    storedAlone.getExecutionBuilder().getSeekPositionBuilder().setSeconds(16);
    var negative = encodeFromSegment3();
    negative
        .getExecutionBuilder()
        .getReadFromLastKeyframePresentingAtOrBeforeBuilder()
        .setSeconds(-1);
    var negativeVideoEnd = encodeFromSegment3();
    negativeVideoEnd
        .getExecutionBuilder()
        .getReadFromLastKeyframePresentingAtOrBeforeBuilder()
        .setSeconds(17)
        .setNanos(500_000_000);
    negativeVideoEnd.getExecutionBuilder().getVideoEndBuilder().setSeconds(-1);
    return Stream.of(
        Arguments.of(
            "an encode from a later segment carries no keyframe search time", encodeFromSegment3()),
        Arguments.of(
            "an encode from a later segment carries a stored seek position alone", storedAlone),
        Arguments.of("a stream copy carries a keyframe search time", copy),
        Arguments.of("an encode from segment 0 carries a keyframe search time", fromSegmentZero),
        Arguments.of("the keyframe search time is negative", negative),
        Arguments.of("the video's end is negative", negativeVideoEnd));
  }

  private static VariantJob.Builder encodeFromSegment3() {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getExecutionBuilder().setStartSequenceNumber(3);
    return job;
  }

  // What the server sends a job from a later segment of a source whose keyframes it stores: the
  // stored keyframe's seek position and, for an encode, the search time half a second before the
  // first segment's start on the plain grid (ADR 0037, seek).
  private static void fromAStoredKeyframe(VariantJob.Builder job, long seekSeconds) {
    var execution = job.getExecutionBuilder();
    execution.getSeekPositionBuilder().setSeconds(seekSeconds);
    var mode = job.getDecisionBuilder().getMode();
    if (mode != TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE
        && mode != TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE) {
      return;
    }

    var firstSegmentStart =
        Duration.ofSeconds(
            (long) execution.getStartSequenceNumber()
                * execution.getTargetSegmentDurationSeconds());
    var searchTime = firstSegmentStart.minusMillis(500);
    execution
        .getReadFromLastKeyframePresentingAtOrBeforeBuilder()
        .setSeconds(searchTime.getSeconds())
        .setNanos(searchTime.getNano());
  }

  // A full transcode that holds the last frame and pads its encoded AAC up to an advertised end
  // of 84.5 s, inside the last of 15 segments of 6 s.
  private static VariantJob.Builder heldAndPaddedJob() {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
        .setCodec("aac")
        .setChannels(2)
        .setBitrateBitsPerSecond(128_000)
        .setPadWithSilenceToAdvertisedEnd(true);
    job.getExecutionBuilder().setMediaSegmentCount(15);
    job.getExecutionBuilder().getAdvertisedEndBuilder().setSeconds(84).setNanos(500_000_000);
    return job;
  }

  // A copy holds no frame and pads no audio, and the worker still checks the advertised end that
  // its job carries. Its segments start at 0 s, 6 s and 12 s.
  @ParameterizedTest(name = "{0}")
  @MethodSource("advertisedEndsThatAStreamCopyCannotCarry")
  @DisplayName(
      "Should refuse a stream copy as an invalid specification when its advertised end is not"
          + " positive or does not follow its last listed segment's start")
  void shouldRefuseAStreamCopyWhenItsAdvertisedEndIsNotPositiveOrDoesNotFollowItsLastListedStart(
      String contradiction, long advertisedEndSeconds) throws Exception {
    var copy = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_REMUX);
    copy.getExecutionBuilder()
        .setMediaSegmentCount(3)
        .addAllSegmentStartTicks(List.of(0L, 6L, 12L))
        .setSegmentStartTimeBase(WHOLE_SECONDS)
        .getAdvertisedEndBuilder()
        .setSeconds(advertisedEndSeconds);

    assertRefusedAsAnInvalidSpecification(copy.build());
  }

  static Stream<Arguments> advertisedEndsThatAStreamCopyCannotCarry() {
    return Stream.of(
        Arguments.of("the advertised end is zero", 0L),
        Arguments.of("the advertised end lies at the last listed segment's start", 12L));
  }

  @Test
  @DisplayName(
      "Should refuse the job as an invalid specification when it carries no video decision")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenItCarriesNoVideoDecision() throws Exception {
    var job = variantJobBuilder();
    job.getDecisionBuilder().clearVideo();

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("videoDecisionsThatTheTranscodeModeContradicts")
  @DisplayName(
      "Should refuse the job as an invalid specification when its video decision contradicts the"
          + " transcode mode")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenItsVideoDecisionContradictsTheTranscodeMode(
      TranscodeMode mode, VideoMode videoMode) throws Exception {
    var job = variantJobBuilder(mode);
    job.getDecisionBuilder().getVideoBuilder().setMode(videoMode);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  static Stream<Arguments> videoDecisionsThatTheTranscodeModeContradicts() {
    return Stream.of(
        Arguments.of(TranscodeMode.TRANSCODE_MODE_REMUX, VideoMode.VIDEO_MODE_ENCODE),
        Arguments.of(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, VideoMode.VIDEO_MODE_ENCODE),
        Arguments.of(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE, VideoMode.VIDEO_MODE_COPY),
        Arguments.of(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE, VideoMode.VIDEO_MODE_COPY),
        Arguments.of(TranscodeMode.TRANSCODE_MODE_REMUX, VideoMode.VIDEO_MODE_UNSPECIFIED),
        Arguments.of(
            TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE, VideoMode.VIDEO_MODE_UNSPECIFIED));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("incompleteEncodes")
  @DisplayName(
      "Should refuse the job as an invalid specification when its encode lacks a value that the"
          + " worker forces or checks")
  void
      shouldRefuseTheJobAsAnInvalidSpecificationWhenItsEncodeLacksAValueThatTheWorkerForcesOrChecks(
          String lacking, UnaryOperator<VideoDecision.Builder> incomplete) throws Exception {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    incomplete.apply(job.getDecisionBuilder().getVideoBuilder());

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  static Stream<Arguments> incompleteEncodes() {
    return Stream.of(
        Arguments.of("codec family", unary(VideoDecision.Builder::clearCodecFamily)),
        Arguments.of("codec profile", unary(VideoDecision.Builder::clearCodecProfile)),
        Arguments.of("level", unary(VideoDecision.Builder::clearLevel)),
        Arguments.of("codec string", unary(VideoDecision.Builder::clearCodecString)),
        Arguments.of("source dynamic range", unary(VideoDecision.Builder::clearSourceDynamicRange)),
        Arguments.of(
            "output dynamic range", unary(VideoDecision.Builder::clearOutputDynamicRange)));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = CompatibleBase.class,
      names = {"COMPATIBLE_BASE_SDR", "UNRECOGNIZED"},
      mode = EnumSource.Mode.EXCLUDE)
  @DisplayName(
      "Should refuse the job when an encode requests an unsupported output compatible base")
  void shouldRefuseTheJobWhenAnEncodeRequestsAnUnsupportedOutputCompatibleBase(
      CompatibleBase compatibleBase) throws Exception {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder()
        .getVideoBuilder()
        .setSourceDynamicRange(VideoDynamicRange.getDefaultInstance())
        .setOutputDynamicRange(
            VideoDynamicRange.newBuilder()
                .setCompatibleBase(compatibleBase)
                .setHdr10Plus(Presence.PRESENCE_ABSENT)
                .setDolbyVisionAbsent(DolbyVisionAbsent.getDefaultInstance()));

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  @ParameterizedTest
  @MethodSource("unsupportedSdrOutputs")
  @DisplayName("Should refuse the job when SDR output does not exclude HDR enhancements")
  void shouldRefuseTheJobWhenSdrOutputDoesNotExcludeHdrEnhancements(VideoDynamicRange output)
      throws Exception {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getVideoBuilder().setOutputDynamicRange(output);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  static Stream<VideoDynamicRange> unsupportedSdrOutputs() {
    var sdr =
        VideoDynamicRange.newBuilder()
            .setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_SDR)
            .setHdr10Plus(Presence.PRESENCE_ABSENT)
            .setDolbyVisionAbsent(DolbyVisionAbsent.getDefaultInstance());
    return Stream.of(
        sdr.clone().clearHdr10Plus().build(),
        sdr.clone().setHdr10Plus(Presence.PRESENCE_PRESENT).build(),
        sdr.clone().clearDolbyVision().build(),
        sdr.clone().setDolbyVisionPresent(DolbyVisionPresent.getDefaultInstance()).build());
  }

  @ParameterizedTest(name = "{0} with Dolby Vision {1}")
  @MethodSource("sourcesWithoutABaseOrDolbyVision")
  @DisplayName(
      "Should refuse the job as an invalid specification when its source has no compatible base"
          + " and no Dolby Vision")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenItsSourceHasNoCompatibleBaseAndNoDolbyVision(
      TranscodeMode mode, String dolbyVision, VideoDynamicRange source) throws Exception {
    var job = variantJobBuilder(mode);
    job.getDecisionBuilder().getVideoBuilder().setSourceDynamicRange(source);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  static Stream<Arguments> sourcesWithoutABaseOrDolbyVision() {
    var none =
        VideoDynamicRange.newBuilder()
            .setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_NONE)
            .setHdr10Plus(Presence.PRESENCE_ABSENT);
    var absent = none.clone().setDolbyVisionAbsent(DolbyVisionAbsent.getDefaultInstance()).build();
    var unspecified = none.build();
    return Stream.of(
            TranscodeMode.TRANSCODE_MODE_REMUX, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
        .flatMap(mode ->
            Stream.of(
                Arguments.of(mode, "absent", absent),
                Arguments.of(mode, "unspecified", unspecified)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sourceDynamicRanges")
  @DisplayName("Should follow the server's compatible base when an encode carries HDR details")
  void shouldFollowTheServersCompatibleBaseWhenAnEncodeCarriesHdrDetails(
      String description, VideoDynamicRange source, boolean toneMapped) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getVideoBuilder().setSourceDynamicRange(source);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      var command = launcher.command(fromProto(job.getJobAttemptId()));
      var filter = command.get(command.indexOf("-vf") + 1);
      assertThat(filter.contains("tonemapx=")).as(description).isEqualTo(toneMapped);
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = DolbyVisionRpuPlacement.class,
      names = {
        "DOLBY_VISION_RPU_PLACEMENT_STARTS_SAMPLE",
        "DOLBY_VISION_RPU_PLACEMENT_UNSPECIFIED"
      })
  @DisplayName(
      "Should launch an FFmpeg that copies the source and an FFmpeg that encodes the copy when the"
          + " encode's Dolby Vision profile 5 source may start samples with RPUs")
  void
      shouldLaunchAnFfmpegThatCopiesTheSourceAndAnFfmpegThatEncodesTheCopyWhenTheEncodesDolbyVisionProfile5SourceMayStartSamplesWithRpus(
          DolbyVisionRpuPlacement placement) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = profile5SourceJobBuilder(placement).build();

    var commands = launchedCommands(launcher, job);

    assertThat(commands).hasSize(2);
    assertThat(commands.getFirst()).contains("pipe:1");
    assertThat(commands.getFirst().getLast()).startsWith("unix:");
    assertThat(commands.getLast()).containsSequence("-f", "mp4", "-i", "pipe:0");
  }

  @Test
  @DisplayName(
      "Should upload the encoding FFmpeg's segments of the copy with its RPUs moved when the"
          + " encode's Dolby Vision profile 5 source starts samples with RPUs")
  void
      shouldUploadTheEncodingFfmpegsSegmentsOfTheCopyWithItsRpusMovedWhenTheEncodesDolbyVisionProfile5SourceStartsSamplesWithRpus()
          throws Exception {
    var recording = recording(ENCODED_RECORDING);
    var launcher =
        ScriptedProcessLauncher.forCommands((command, _) -> {
          if (!command.getLast().startsWith("unix:")) {
            return ScriptedProcess.builder()
                .output(bytesOf(ENCODED_RECORDING))
                .readsMediaFromStdin(true)
                .exitTiming(ExitTiming.AT_END_OF_INPUT)
                .build();
          }

          CopiedVideoTiming.writeTo(command, RpuMovingCopies.copiedTiming());
          return ScriptedProcess.builder().output(RpuMovingCopies.copied()).build();
        });
    var job =
        profile5SourceJobBuilder(DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_STARTS_SAMPLE)
            .build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      assertThat(launcher.commands(fromProto(job.getJobAttemptId()))).hasSize(2);
      assertThat(
              RpuMovingCopies.videoSamplesOf(
                  launcher.process(fromProto(job.getJobAttemptId())).stdinBytes()))
          .isEqualTo(RpuMovingCopies.videoSamplesOf(RpuMovingCopies.moved()));
      assertThat(connection.uploads())
          .extracting(upload -> upload.metadata().getSegmentName())
          .containsExactlyElementsOf(uploadNames(recording));
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = DolbyVisionRpuPlacement.class,
      names = {
        "DOLBY_VISION_RPU_PLACEMENT_STARTS_SAMPLE",
        "DOLBY_VISION_RPU_PLACEMENT_UNSPECIFIED"
      })
  @DisplayName(
      "Should launch one FFmpeg when the packets of the encode's Dolby Vision profile 5 source, which"
          + " may start samples with RPUs, carry no presentation times")
  void
      shouldLaunchOneFfmpegWhenThePacketsOfTheEncodesDolbyVisionProfile5SourceWhichMayStartSamplesWithRpusCarryNoPresentationTimes(
          DolbyVisionRpuPlacement placement) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = profile5SourceJobBuilder(placement);
    job.getDecisionBuilder().getVideoBuilder().setSourcePacketsCarryPresentationTimes(false);

    assertThat(launchedCommands(launcher, job.build())).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should launch one FFmpeg when every RPU of the encode's Dolby Vision profile 5 source follows"
          + " its picture")
  void shouldLaunchOneFfmpegWhenEveryRpuOfTheEncodesDolbyVisionProfile5SourceFollowsItsPicture()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job =
        profile5SourceJobBuilder(
                DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_AFTER_OWN_PICTURE)
            .build();

    assertThat(launchedCommands(launcher, job)).hasSize(1);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = VideoCodecFamily.class,
      names = {
        "VIDEO_CODEC_FAMILY_UNSPECIFIED",
        "VIDEO_CODEC_FAMILY_H264",
        "VIDEO_CODEC_FAMILY_AV1"
      })
  @DisplayName(
      "Should launch one FFmpeg when the encode's Dolby Vision profile 5 source starts samples with"
          + " RPUs and is not HEVC")
  void
      shouldLaunchOneFfmpegWhenTheEncodesDolbyVisionProfile5SourceStartsSamplesWithRpusAndIsNotHevc(
          VideoCodecFamily sourceCodecFamily) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job =
        profile5SourceJobBuilder(DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_STARTS_SAMPLE);
    job.getDecisionBuilder().getVideoBuilder().setSourceCodecFamily(sourceCodecFamily);

    assertThat(launchedCommands(launcher, job.build())).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should launch one FFmpeg that copies the video when a stream copy carries the source facts"
          + " of a Dolby Vision profile 5 source whose RPUs start their samples")
  void
      shouldLaunchOneFfmpegThatCopiesTheVideoWhenAStreamCopyCarriesTheSourceFactsOfADolbyVisionProfile5SourceWhoseRpusStartTheirSamples()
          throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder();
    job.getDecisionBuilder()
        .clearVideoCodecFamily()
        .getVideoBuilder()
        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC)
        .setCodecString("hvc1.2.4.L120.90")
        .setSourceCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC)
        .setSourcePacketsCarryPresentationTimes(true)
        .setSourceDynamicRange(
            profile5DynamicRange(DolbyVisionRpuPlacement.DOLBY_VISION_RPU_PLACEMENT_STARTS_SAMPLE));

    var commands = launchedCommands(launcher, job.build());

    assertThat(commands)
        .singleElement()
        .satisfies(command -> assertThat(command).containsSequence("-c:v", "copy"));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"avc1.640028", "hvc1.1.6.L93.90"})
  @DisplayName(
      "Should keep the Annex B filter on a video copy when the job does not say that the copy keeps"
          + " every packet's bytes")
  void shouldKeepTheAnnexBFilterOnAVideoCopyWhenTheJobDoesNotSayThatTheCopyKeepsEveryPacketsBytes(
      String codecString) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder();
    job.getDecisionBuilder().getVideoBuilder().setCodecString(codecString);

    var commands = launchedCommands(launcher, job.build());

    assertThat(commands)
        .singleElement()
        .satisfies(command -> assertThat(command).containsSequence("-c:v", "copy", "-bsf:v"));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({"avc1.640028, avc1", "hvc1.1.6.L93.90, hvc1"})
  @DisplayName(
      "Should copy the video without the Annex B filter when the job says that the copy keeps every"
          + " packet's bytes")
  void shouldCopyTheVideoWithoutTheAnnexBFilterWhenTheJobSaysThatTheCopyKeepsEveryPacketsBytes(
      String codecString, String sampleEntry) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder();
    job.getDecisionBuilder()
        .getVideoBuilder()
        .setCodecString(codecString)
        .setCopyKeepsPacketBytes(true);

    var commands = launchedCommands(launcher, job.build());

    assertThat(commands)
        .singleElement()
        .satisfies(command ->
            assertThat(command)
                .containsSequence("-c:v", "copy", "-tag:v", sampleEntry)
                .doesNotContain("-bsf:v"));
  }

  // An HEVC encode of a Dolby Vision profile 5 source, which meets every condition of ADR 0013 for
  // moving the RPUs that may start samples whenever the placement is not AFTER_OWN_PICTURE.
  private static VariantJob.Builder profile5SourceJobBuilder(DolbyVisionRpuPlacement placement) {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder()
        .getVideoBuilder()
        .setSourceCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC)
        .setSourcePacketsCarryPresentationTimes(true)
        .setSourceDynamicRange(profile5DynamicRange(placement));
    job.getDecisionBuilder().getAudioBuilder().setCodec("eac3");
    return job;
  }

  private static VideoDynamicRange profile5DynamicRange(DolbyVisionRpuPlacement placement) {
    return VideoDynamicRange.newBuilder()
        .setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_NONE)
        .setHdr10Plus(Presence.PRESENCE_ABSENT)
        .setDolbyVisionPresent(
            DolbyVisionPresent.newBuilder()
                .setObservedRpu(Presence.PRESENCE_PRESENT)
                .setRpuPlacement(placement))
        .build();
  }

  // The worker launches every FFmpeg of an attempt before it reports the attempt started, and it
  // reports the start before the delivery of the command returns.
  private List<List<String>> launchedCommands(ScriptedProcessLauncher launcher, VariantJob job)
      throws Exception {
    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      return launcher.commands(fromProto(job.getJobAttemptId()));
    }
  }

  static Stream<Arguments> sourceDynamicRanges() {
    var pq = VideoDynamicRange.newBuilder().setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_PQ);
    var declared =
        DolbyVisionConfiguration.newBuilder()
            .setProfile(5)
            .setLevel(6)
            .setBaseLayerCompatibilityId(0)
            .setBaseLayer(true)
            .setRpu(true);
    var dolbyVision =
        VideoDynamicRange.newBuilder()
            .setHdr10Plus(Presence.PRESENCE_ABSENT)
            .setDolbyVisionPresent(
                DolbyVisionPresent.newBuilder()
                    .setDeclared(declared)
                    .setObservedRpu(Presence.PRESENCE_PRESENT));
    return Stream.of(
        Arguments.of("unspecified", VideoDynamicRange.getDefaultInstance(), false),
        Arguments.of("PQ", pq.build(), true),
        Arguments.of("HDR10+", pq.clone().setHdr10Plus(Presence.PRESENCE_PRESENT).build(), true),
        Arguments.of(
            "profile 5",
            dolbyVision.clone().setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_NONE).build(),
            true),
        Arguments.of(
            "profile 8.2",
            dolbyVision
                .clone()
                .setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_SDR)
                .setDolbyVisionPresent(
                    DolbyVisionPresent.newBuilder()
                        .setDeclared(declared.clone().setProfile(8).setBaseLayerCompatibilityId(2))
                        .setObservedRpu(Presence.PRESENCE_ABSENT))
                .build(),
            false),
        Arguments.of(
            "RPU without declared configuration",
            pq.clone()
                .setDolbyVisionPresent(
                    DolbyVisionPresent.newBuilder().setObservedRpu(Presence.PRESENCE_PRESENT))
                .build(),
            true),
        Arguments.of(
            "incomplete declared configuration",
            pq.clone()
                .setDolbyVisionPresent(
                    DolbyVisionPresent.newBuilder()
                        .setDeclared(DolbyVisionConfiguration.getDefaultInstance()))
                .build(),
            true),
        Arguments.of(
            "HLG without enhancements",
            VideoDynamicRange.newBuilder()
                .setCompatibleBase(CompatibleBase.COMPATIBLE_BASE_HLG)
                .setHdr10Plus(Presence.PRESENCE_ABSENT)
                .setDolbyVisionAbsent(DolbyVisionAbsent.getDefaultInstance())
                .build(),
            true));
  }

  @ParameterizedTest
  @MethodSource("unknownSourceDynamicRangeValues")
  @DisplayName("Should refuse the job when source dynamic range carries an unknown enum value")
  void shouldRefuseTheJobWhenSourceDynamicRangeCarriesAnUnknownEnumValue(VideoDynamicRange source)
      throws Exception {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getVideoBuilder().setSourceDynamicRange(source);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  static Stream<VideoDynamicRange> unknownSourceDynamicRangeValues() {
    return Stream.of(
        VideoDynamicRange.newBuilder().setCompatibleBaseValue(100).build(),
        VideoDynamicRange.newBuilder().setHdr10PlusValue(100).build(),
        VideoDynamicRange.newBuilder()
            .setDolbyVisionPresent(DolbyVisionPresent.newBuilder().setObservedRpuValue(100))
            .build(),
        VideoDynamicRange.newBuilder()
            .setDolbyVisionPresent(DolbyVisionPresent.newBuilder().setRpuPlacementValue(100))
            .build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("jobsWithoutAMode")
  @DisplayName(
      "Should refuse the job as an invalid specification when it names no transcode, audio or"
          + " subtitle mode")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenItNamesNoTranscodeAudioOrSubtitleMode(
      String lacking, UnaryOperator<TranscodeDecision.Builder> withoutMode) throws Exception {
    var job = variantJobBuilder();
    withoutMode.apply(job.getDecisionBuilder());

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  static Stream<Arguments> jobsWithoutAMode() {
    return Stream.of(
        Arguments.of(
            "transcode mode",
            decisionChange(decision -> decision.setMode(TranscodeMode.TRANSCODE_MODE_UNSPECIFIED))),
        Arguments.of(
            "audio mode",
            decisionChange(decision -> {
              decision.getAudioBuilder().setMode(AudioMode.AUDIO_MODE_UNSPECIFIED);
              return decision;
            })),
        Arguments.of(
            "subtitle mode",
            decisionChange(decision -> {
              decision.getSubtitleBuilder().setMode(SubtitleMode.SUBTITLE_MODE_UNSPECIFIED);
              return decision;
            })));
  }

  private static UnaryOperator<TranscodeDecision.Builder> decisionChange(
      UnaryOperator<TranscodeDecision.Builder> change) {
    return change;
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = VideoCodecFamily.class,
      names = {"VIDEO_CODEC_FAMILY_HEVC", "VIDEO_CODEC_FAMILY_AV1"})
  @DisplayName(
      "Should refuse the job as an invalid specification when an HEVC or AV1 encode carries no"
          + " tier")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenAnHevcOrAv1EncodeCarriesNoTier(
      VideoCodecFamily family) throws Exception {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder()
        .clearVideoCodecFamily()
        .getVideoBuilder()
        .setCodecFamily(family)
        .setCodecProfile(mainProfileOf(family))
        .clearTier();

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  @Test
  @DisplayName(
      "Should refuse the job as an invalid specification when an H.264 encode carries a tier")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenAnH264EncodeCarriesATier() throws Exception {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getVideoBuilder().setTier(VideoCodecTier.VIDEO_CODEC_TIER_MAIN);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesWithEncodeValues")
  @DisplayName(
      "Should refuse the job as an invalid specification when a stream copy carries encode values")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenAStreamCopyCarriesEncodeValues(
      String carrying, UnaryOperator<VideoDecision.Builder> withValue) throws Exception {
    var job = variantJobBuilder();
    withValue.apply(job.getDecisionBuilder().getVideoBuilder());

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  static Stream<Arguments> copiesWithEncodeValues() {
    return Stream.of(
        Arguments.of(
            "codec profile",
            unary(video -> video.setCodecProfile(VideoCodecProfile.VIDEO_CODEC_PROFILE_H264_HIGH))),
        Arguments.of("tier", unary(video -> video.setTier(VideoCodecTier.VIDEO_CODEC_TIER_MAIN))),
        Arguments.of("level", unary(video -> video.setLevel(10))),
        Arguments.of(
            "deinterlace instruction",
            unary(video ->
                video.setDeinterlace(
                    deinterlace(
                        FieldOrder.FIELD_ORDER_TT,
                        DeinterlaceOutput.DEINTERLACE_OUTPUT_ONE_FRAME_PER_FIELD)))));
  }

  @ParameterizedTest(name = "{0}, {1}")
  @CsvSource({
    "FIELD_ORDER_TT, DEINTERLACE_OUTPUT_ONE_FRAME_PER_FIELD, send_field, tff",
    "FIELD_ORDER_BT, DEINTERLACE_OUTPUT_ONE_FRAME_PER_FIELD, send_field, tff",
    "FIELD_ORDER_BB, DEINTERLACE_OUTPUT_ONE_FRAME_PER_FIELD, send_field, bff",
    "FIELD_ORDER_TB, DEINTERLACE_OUTPUT_ONE_FRAME_PER_FRAME, send_frame, bff"
  })
  @DisplayName(
      "Should deinterlace first with the field displayed first and write the job's output frame rate when an encode carries a deinterlace instruction")
  void
      shouldDeinterlaceFirstWithTheFieldDisplayedFirstAndWriteTheJobsOutputFrameRateWhenAnEncodeCarriesADeinterlaceInstruction(
          FieldOrder fieldOrder, DeinterlaceOutput output, String mode, String parity)
          throws Exception {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getVideoBuilder().setDeinterlace(deinterlace(fieldOrder, output));
    job.getVariantBuilder().setWidth(1280).setHeight(720).setBitrateBitsPerSecond(3_000_000);
    job.getExecutionBuilder()
        .setOutputFrameRate(Fraction.newBuilder().setNumerator(60000).setDenominator(1001));

    var command = launchedCommands(ScriptedProcessLauncher.running(), job.build()).getFirst();

    var videoFilter = command.get(command.indexOf("-vf") + 1);
    assertThat(videoFilter)
        .startsWith("bwdif=mode=" + mode + ":parity=" + parity + ":deint=all,scale=-2:720");
    assertThat(command.get(command.indexOf("-r:v:0") + 1)).isEqualTo("60000/1001");
  }

  @Test
  @DisplayName("Should run no deinterlacer when an encode carries no deinterlace instruction")
  void shouldRunNoDeinterlacerWhenAnEncodeCarriesNoDeinterlaceInstruction() throws Exception {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE).build();

    var command = launchedCommands(ScriptedProcessLauncher.running(), job).getFirst();

    assertThat(command.get(command.indexOf("-vf") + 1)).doesNotContain("bwdif");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("deinterlaceInstructionsWithoutAnAcceptedValue")
  @DisplayName(
      "Should refuse the job as an invalid specification when a deinterlace instruction names a value the contract does not accept")
  void
      shouldRefuseTheJobAsAnInvalidSpecificationWhenADeinterlaceInstructionNamesAValueTheContractDoesNotAccept(
          String naming, Deinterlace.Builder instruction) throws Exception {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getVideoBuilder().setDeinterlace(instruction);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  static Stream<Arguments> deinterlaceInstructionsWithoutAnAcceptedValue() {
    var perField = DeinterlaceOutput.DEINTERLACE_OUTPUT_ONE_FRAME_PER_FIELD;
    return Stream.of(
        Arguments.of(
            "an unspecified field order",
            deinterlace(FieldOrder.FIELD_ORDER_UNSPECIFIED, perField)),
        Arguments.of(
            "a progressive field order", deinterlace(FieldOrder.FIELD_ORDER_PROGRESSIVE, perField)),
        Arguments.of(
            "an undefined field order",
            Deinterlace.newBuilder().setFieldOrderValue(99).setOutput(perField)),
        Arguments.of(
            "an unspecified output",
            deinterlace(
                FieldOrder.FIELD_ORDER_TT, DeinterlaceOutput.DEINTERLACE_OUTPUT_UNSPECIFIED)),
        Arguments.of(
            "an undefined output",
            Deinterlace.newBuilder().setFieldOrder(FieldOrder.FIELD_ORDER_TT).setOutputValue(99)));
  }

  private static Deinterlace.Builder deinterlace(FieldOrder fieldOrder, DeinterlaceOutput output) {
    return Deinterlace.newBuilder().setFieldOrder(fieldOrder).setOutput(output);
  }

  private static VideoCodecProfile mainProfileOf(VideoCodecFamily family) {
    return switch (family) {
      case VIDEO_CODEC_FAMILY_HEVC -> VideoCodecProfile.VIDEO_CODEC_PROFILE_HEVC_MAIN;
      case VIDEO_CODEC_FAMILY_AV1 -> VideoCodecProfile.VIDEO_CODEC_PROFILE_AV1_MAIN;
      default -> throw new AssertionError("No Main profile is listed for " + family);
    };
  }

  @Test
  @DisplayName(
      "Should refuse the job as an invalid specification when a stream copy carries no codec"
          + " string")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenAStreamCopyCarriesNoCodecString()
      throws Exception {
    var job = variantJobBuilder();
    job.getDecisionBuilder().getVideoBuilder().clearCodecString();

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = VideoCodecProfile.class,
      names = {"VIDEO_CODEC_PROFILE_HEVC_MAIN", "VIDEO_CODEC_PROFILE_AV1_MAIN"})
  @DisplayName(
      "Should refuse the job as an invalid specification when its codec profile belongs to another"
          + " codec family")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenItsCodecProfileBelongsToAnotherCodecFamily(
      VideoCodecProfile profile) throws Exception {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getVideoBuilder().setCodecProfile(profile);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = VideoCodecProfile.class,
      names = {
        "VIDEO_CODEC_PROFILE_UNSPECIFIED",
        "VIDEO_CODEC_PROFILE_H264_HIGH",
        "VIDEO_CODEC_PROFILE_HEVC_MAIN",
        "VIDEO_CODEC_PROFILE_AV1_MAIN",
        "UNRECOGNIZED"
      },
      mode = EnumSource.Mode.EXCLUDE)
  @DisplayName(
      "Should refuse the job as an invalid specification when an encode carries a codec profile"
          + " that only a probe reports")
  void
      shouldRefuseTheJobAsAnInvalidSpecificationWhenAnEncodeCarriesACodecProfileThatOnlyAProbeReports(
          VideoCodecProfile profile) throws Exception {
    var family = familyOfProbeOnly(profile);
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    var video = job.getDecisionBuilder().clearVideoCodecFamily().getVideoBuilder();
    video.setCodecFamily(family).setCodecProfile(profile);
    if (family != VideoCodecFamily.VIDEO_CODEC_FAMILY_H264) {
      video.setTier(VideoCodecTier.VIDEO_CODEC_TIER_MAIN);
    }

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  // Each profile names its own codec family, so that only the profile can refuse the encode.
  private static VideoCodecFamily familyOfProbeOnly(VideoCodecProfile profile) {
    return switch (profile) {
      case VIDEO_CODEC_PROFILE_HEVC_MAIN_10,
          VIDEO_CODEC_PROFILE_HEVC_MAIN_STILL_PICTURE,
          VIDEO_CODEC_PROFILE_HEVC_FORMAT_RANGE_EXTENSIONS ->
          VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC;
      case VIDEO_CODEC_PROFILE_AV1_HIGH, VIDEO_CODEC_PROFILE_AV1_PROFESSIONAL ->
          VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1;
      default -> VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
    };
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_REMUX", "TRANSCODE_MODE_FULL_TRANSCODE"})
  @DisplayName(
      "Should refuse the job as an invalid specification when its video decision and its codec"
          + " family string name different codec families")
  void
      shouldRefuseTheJobAsAnInvalidSpecificationWhenItsVideoDecisionAndItsCodecFamilyStringNameDifferentCodecFamilies(
          TranscodeMode mode) throws Exception {
    var job = variantJobBuilder(mode);
    job.getDecisionBuilder().setVideoCodecFamily("av1");

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  @Test
  @DisplayName(
      "Should encode the codec family that the video decision names when the job sends no codec"
          + " family string")
  void shouldEncodeTheCodecFamilyThatTheVideoDecisionNamesWhenTheJobSendsNoCodecFamilyString()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder()
        .clearVideoCodecFamily()
        .getVideoBuilder()
        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1)
        .setCodecProfile(VideoCodecProfile.VIDEO_CODEC_PROFILE_AV1_MAIN)
        .setTier(VideoCodecTier.VIDEO_CODEC_TIER_MAIN);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.command(fromProto(job.getJobAttemptId())))
          .containsSequence("-c:v", "libsvtav1");
    }
  }

  @Test
  @DisplayName("Should force the High tier when an HEVC encode carries the High tier")
  void shouldForceTheHighTierWhenAnHevcEncodeCarriesTheHighTier() throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder()
        .clearVideoCodecFamily()
        .getVideoBuilder()
        .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_HEVC)
        .setCodecProfile(VideoCodecProfile.VIDEO_CODEC_PROFILE_HEVC_MAIN)
        .setTier(VideoCodecTier.VIDEO_CODEC_TIER_HIGH)
        .setLevel(41)
        .setCodecString("hvc1.1.6.H123.90");

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.command(fromProto(job.getJobAttemptId())))
          .containsSequence("-c:v", "libx265")
          .containsSequence("-profile:v", "main")
          .containsSequence("-x265-params", "no-scenecut=1:no-open-gop=1:level-idc=41:high-tier=1");
    }
  }

  @Test
  @DisplayName(
      "Should start FFmpeg with its muxer at experimental compliance when the job copies a TrueHD"
          + " track")
  void shouldStartFfmpegWithItsMuxerAtExperimentalComplianceWhenTheJobCopiesATrueHdTrack()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_REMUX);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_COPY)
        .setCodec("truehd")
        .setChannels(8);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.command(fromProto(job.getJobAttemptId())))
          .containsSequence("-f_strict", "experimental")
          .doesNotContain("-strict");
    }
  }

  // A copy that encodes its audio reads it from a second input of the source.
  @ParameterizedTest(name = "{0} with {1} from input {2}")
  @CsvSource({
    "TRANSCODE_MODE_REMUX, AUDIO_MODE_COPY, 0",
    "TRANSCODE_MODE_AUDIO_TRANSCODE, AUDIO_MODE_TRANSCODE, 1",
    "TRANSCODE_MODE_VIDEO_TRANSCODE, AUDIO_MODE_COPY, 0",
    "TRANSCODE_MODE_FULL_TRANSCODE, AUDIO_MODE_TRANSCODE, 0"
  })
  @DisplayName(
      "Should map the audio stream that the job names when a replacement attempt copies or encodes"
          + " it")
  void shouldMapTheAudioStreamThatTheJobNamesWhenAReplacementAttemptCopiesOrEncodesIt(
      TranscodeMode mode, AudioMode audioMode, int audioInput) throws Exception {
    var launcher = ScriptedProcessLauncher.runningFromAKeyframeAtEachSeek();
    var job = variantJobBuilder(mode);
    job.getExecutionBuilder().setStartSequenceNumber(3);
    fromAStoredKeyframe(job, 12);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setMode(audioMode)
        .setCodec("aac")
        .setChannels(2)
        .setBitrateBitsPerSecond(128_000)
        .setStreamIndex(2);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.mediaCommand(fromProto(job.getJobAttemptId())))
          .containsSequence("-map", "0:0", "-map", audioInput + ":2?")
          .doesNotContain("0:a:0", "1:a:0");
    }
  }

  @Test
  @DisplayName(
      "Should refuse the job as an invalid specification and upload nothing when the output holds"
          + " no sound track of the audio stream that the job names")
  void
      shouldRefuseTheJobAsAnInvalidSpecificationAndUploadNothingWhenTheOutputHoldsNoSoundTrackOfTheAudioStreamThatTheJobNames()
          throws Exception {
    var output = withSoundTrackHandledAs(bytesOf(ENCODED_RECORDING), "sbtl");
    var launcher =
        new ScriptedProcessLauncher(_ -> ScriptedProcess.builder().output(output).build());
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getAudioBuilder().setStreamIndex(3);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
      assertThat(connection.uploads()).isEmpty();
    }
  }

  @Test
  @DisplayName("Should map the first audio stream when the job names no audio stream")
  void shouldMapTheFirstAudioStreamWhenTheJobNamesNoAudioStream() throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_REMUX).build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.command(fromProto(job.getJobAttemptId())))
          .containsSequence("-map", "0:0", "-map", "0:a:0");
    }
  }

  @Test
  @DisplayName("Should force the job's codec profile and level when the job encodes H.264")
  void shouldForceTheJobsCodecProfileAndLevelWhenTheJobEncodesH264() throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getVideoBuilder().setLevel(42).setCodecString("avc1.64002A");

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.command(fromProto(job.getJobAttemptId())))
          .containsSequence("-c:v", "libx264")
          .containsSequence("-profile:v", "high", "-level:v", "42");
    }
  }

  @Test
  @DisplayName(
      "Should report an output mismatch and upload nothing when the initialization segment declares"
          + " another level than the job forces")
  void
      shouldReportAnOutputMismatchAndUploadNothingWhenTheInitializationSegmentDeclaresAnotherLevelThanTheJobForces()
          throws Exception {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getVideoBuilder().setLevel(42).setCodecString("avc1.64002A");

    try (var worker = worker(ScriptedProcessLauncher.writing(ENCODED_RECORDING))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH);
      assertThat(connection.uploads()).isEmpty();
    }
  }

  private static UnaryOperator<VideoDecision.Builder> unary(
      UnaryOperator<VideoDecision.Builder> operator) {
    return operator;
  }

  @ParameterizedTest(name = "container value {0}")
  @ValueSource(ints = {0, 1, Integer.MAX_VALUE})
  @DisplayName(
      "Should refuse the job as an invalid specification when it asks for another container")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenItAsksForAnotherContainer(int container)
      throws Exception {
    var job = variantJobBuilder();
    job.getDecisionBuilder().setContainerValue(container);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  @ParameterizedTest(name = "{0} at {1} fps")
  @MethodSource("videoEncodingsWithoutAUsableFrameRate")
  @DisplayName(
      "Should refuse the job as an invalid specification when it encodes video without a usable"
          + " frame rate")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenItEncodesVideoWithoutAUsableFrameRate(
      TranscodeMode mode, Optional<Fraction> frameRate) throws Exception {
    var job = variantJobBuilder(mode);
    job.getExecutionBuilder().clearOutputFrameRate();
    frameRate.ifPresent(job.getExecutionBuilder()::setOutputFrameRate);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  static Stream<Arguments> videoEncodingsWithoutAUsableFrameRate() {
    return Stream.of(
            TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE,
            TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
        .flatMap(mode ->
            Stream.of(
                    Optional.<Fraction>empty(),
                    Optional.of(Fraction.getDefaultInstance()),
                    Optional.of(Fraction.newBuilder().setNumerator(24).build()),
                    Optional.of(Fraction.newBuilder().setDenominator(1).build()))
                .map(frameRate -> Arguments.of(mode, frameRate)));
  }

  @ParameterizedTest(name = "{0}, {1} media segments from segment {2}")
  @MethodSource("jobsAdvertisingNoMediaSegmentFromTheirStart")
  @DisplayName(
      "Should refuse the job as an invalid specification when no advertised media segment follows"
          + " its start")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenNoAdvertisedMediaSegmentFollowsItsStart(
      TranscodeMode mode, int mediaSegmentCount, int startSequenceNumber) throws Exception {
    var job = variantJobBuilder(mode);
    job.getExecutionBuilder()
        .setMediaSegmentCount(mediaSegmentCount)
        .setStartSequenceNumber(startSequenceNumber);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  static Stream<Arguments> jobsAdvertisingNoMediaSegmentFromTheirStart() {
    return Stream.of(
            TranscodeMode.TRANSCODE_MODE_REMUX, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
        .flatMap(mode ->
            Stream.of(
                Arguments.of(mode, 0, 0), Arguments.of(mode, 5, 5), Arguments.of(mode, 4, 5)));
  }

  @ParameterizedTest(name = "{0} is {1}")
  @MethodSource("encoderPresetNames")
  @DisplayName("Should map the encoder preset when the job carries one")
  void shouldMapEncoderPresetWhenJobCarriesOne(EncoderPreset preset, String presetName)
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getVariantBuilder().setEncoderPreset(preset);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.command(fromProto(job.getJobAttemptId())))
          .containsSequence("-c:v", "libx264", "-preset", presetName);
    }
  }

  static Stream<Arguments> encoderPresetNames() {
    return Stream.of(
        Arguments.of(EncoderPreset.ENCODER_PRESET_SUPERFAST, "superfast"),
        Arguments.of(EncoderPreset.ENCODER_PRESET_VERYFAST, "veryfast"),
        Arguments.of(EncoderPreset.ENCODER_PRESET_FASTER, "faster"),
        Arguments.of(EncoderPreset.ENCODER_PRESET_FAST, "fast"),
        Arguments.of(EncoderPreset.ENCODER_PRESET_MEDIUM, "medium"),
        Arguments.of(EncoderPreset.ENCODER_PRESET_SLOW, "slow"),
        Arguments.of(EncoderPreset.ENCODER_PRESET_SLOWER, "slower"),
        Arguments.of(EncoderPreset.ENCODER_PRESET_VERYSLOW, "veryslow"));
  }

  @ParameterizedTest(name = "{0}, preset value {1}")
  @MethodSource("videoEncodingsWithoutAPreset")
  @DisplayName(
      "Should refuse the video job as an invalid specification when its preset is unspecified")
  void shouldRefuseVideoJobWhenPresetIsUnspecified(TranscodeMode mode, int presetValue)
      throws Exception {
    var job = variantJobBuilder();
    job.getDecisionBuilder().setMode(mode);
    job.getVariantBuilder().setEncoderPresetValue(presetValue);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  static Stream<Arguments> videoEncodingsWithoutAPreset() {
    return Stream.of(
            TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE,
            TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
        .flatMap(mode ->
            IntStream.of(EncoderPreset.ENCODER_PRESET_UNSPECIFIED_VALUE, Integer.MAX_VALUE)
                .mapToObj(presetValue -> Arguments.of(mode, presetValue)));
  }

  // ADR 0044 leaves ultrafast off the preset scale: libx264 writes Constrained Baseline at
  // ultrafast, whatever profile the job asks for.
  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_VIDEO_TRANSCODE", "TRANSCODE_MODE_FULL_TRANSCODE"})
  @DisplayName(
      "Should refuse the video job as an invalid specification when its preset is ultrafast")
  void shouldRefuseVideoJobWhenPresetIsUltrafast(TranscodeMode mode) throws Exception {
    var job = variantJobBuilder(mode);
    job.getVariantBuilder().setEncoderPreset(EncoderPreset.ENCODER_PRESET_ULTRAFAST);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_REMUX", "TRANSCODE_MODE_AUDIO_TRANSCODE"})
  @DisplayName("Should run the job without a preset when it copies the video")
  void shouldRunTheJobWithoutAPresetWhenItCopiesTheVideo(TranscodeMode mode) throws Exception {
    var launcher = ScriptedProcessLauncher.writing(ENCODED_RECORDING);
    var job = variantJobBuilder();
    job.getDecisionBuilder().setMode(mode);
    job.getVariantBuilder().setEncoderPreset(EncoderPreset.ENCODER_PRESET_UNSPECIFIED);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      assertThat(launcher.command(fromProto(job.getJobAttemptId()))).doesNotContain("-preset");
    }
  }

  @Test
  @DisplayName(
      "Should pass the job's own preset to every attempt when a replacement attempt runs the same"
          + " job")
  void shouldPassTheJobsOwnPresetToEveryAttemptWhenAReplacementAttemptRunsTheSameJob()
      throws Exception {
    var launcher = ScriptedProcessLauncher.runningFromAKeyframeAtEachSeek();
    var first = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    first.getVariantBuilder().setEncoderPreset(EncoderPreset.ENCODER_PRESET_SLOW);
    var replacement = first.clone().setJobAttemptId(toProto(UUID.randomUUID()));
    replacement.getExecutionBuilder().setStartSequenceNumber(5);
    fromAStoredKeyframe(replacement, 24);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, first.build());
      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      startVariant(connection, replacement.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_STARTED);
      assertThat(List.of(first, replacement))
          .extracting(job -> launcher.mediaCommand(fromProto(job.getJobAttemptId())))
          .allSatisfy(command -> assertThat(command).containsSequence("-preset", "slow"));
    }
  }

  @Test
  @DisplayName(
      "Should force keyframes from the job's start to its last advertised media segment when the"
          + " job encodes video")
  void shouldForceKeyframesFromTheJobsStartToItsLastAdvertisedMediaSegmentWhenTheJobEncodesVideo()
      throws Exception {
    var launcher = ScriptedProcessLauncher.runningFromAKeyframeAtEachSeek();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(4)
        .setStartSequenceNumber(2)
        .setMediaSegmentCount(5);
    fromAStoredKeyframe(job, 4);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.mediaCommand(fromProto(job.getJobAttemptId())))
          .containsSequence("-force_key_frames:0", "8,12,16");
    }
  }

  // A copy that encodes its audio reads from one period earlier, for its audio encoder's lead.
  @ParameterizedTest(name = "{0}")
  @CsvSource({"TRANSCODE_MODE_REMUX, 30", "TRANSCODE_MODE_AUDIO_TRANSCODE, 24"})
  @DisplayName(
      "Should seek a stream copy from its start sequence number's boundary when the job lists no"
          + " segment starts")
  void shouldSeekAStreamCopyFromItsStartSequenceNumbersBoundaryWhenTheJobListsNoSegmentStarts(
      TranscodeMode mode, String expectedSeek) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder(mode);
    job.getExecutionBuilder().setTargetSegmentDurationSeconds(6).setStartSequenceNumber(5);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.command(fromProto(job.getJobAttemptId())))
          .containsSubsequence("-ss", expectedSeek, "-i");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("jobsOfARecordingWhoseAudioOutlastsItsVideo")
  @DisplayName(
      "Should close the last listed segment's audio at the job's advertised end when the attempt's"
          + " audio outlasts the video and that end")
  void shouldCloseTheLastListedSegmentsAudioAtTheAdvertisedEndWhenTheAudioOutlastsIt(
      String attempt, VariantJob.Builder job) throws Exception {
    var recording = recording(AUDIO_TAIL_RECORDING);
    // Segment 1 runs from 6 s to 18 s, twice the period, and segment 2 from 18 s to 21 s.
    job.getExecutionBuilder()
        .setMediaSegmentCount(3)
        .addAllSegmentStartTicks(List.of(0L, 6L, 18L))
        .setSegmentStartTimeBase(WHOLE_SECONDS)
        .getAdvertisedEndBuilder()
        .setSeconds(21);

    try (var worker = worker(ScriptedProcessLauncher.writing(recording.file()))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      var uploads = uploadsOf(connection, job.build());
      assertThat(uploads)
          .extracting(upload -> upload.metadata().getSegmentName())
          .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s", "segment2.m4s");
      var lastSegment =
          Mp4Samples.read(uploadedBytes(List.of(uploads.getFirst(), uploads.getLast())));
      var audioTimescale = lastSegment.audioTrack().timescale();
      assertThat(lastSegment.samplesOf(lastSegment.audioTrack()))
          .extracting(Mp4Samples.Sample::presentationTime)
          .as("segment 2's audio starts from 18 s and before the advertised end")
          .isNotEmpty()
          .allMatch(start -> start >= 18 * audioTimescale && start < 21 * audioTimescale);
    }
  }

  @ParameterizedTest(name = "exact segment starts: {0}")
  @ValueSource(booleans = {true, false})
  @DisplayName("Should end copied video at the advertised end when the source continues past it")
  void shouldEndCopiedVideoAtTheAdvertisedEndWhenTheSourceContinuesPastIt(boolean exactStarts)
      throws Exception {
    var recording = recording(AUDIO_TAIL_RECORDING);
    var job = copyJobBuilderFor(recording);
    job.getExecutionBuilder()
        .setMediaSegmentCount(2)
        .addAllSegmentStartTicks(List.of(0L, 6L))
        .setSegmentStartTimeBase(WHOLE_SECONDS)
        .getAdvertisedEndBuilder()
        .setSeconds(12);

    if (!exactStarts) {
      job.getExecutionBuilder().clearSegmentStartTicks().clearSegmentStartTimeBase();
    }

    try (var worker = worker(ScriptedProcessLauncher.writing(recording.file()))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      var uploads = uploadsOf(connection, job.build());
      assertThat(uploads)
          .extracting(upload -> upload.metadata().getSegmentName())
          .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
      var delivered = Mp4Samples.read(uploadedBytes(uploads));
      assertThat(delivered.samplesOf(delivered.videoTrack()))
          .extracting(Mp4Samples.Sample::presentationTime)
          .isNotEmpty()
          .allMatch(start -> start < 12 * delivered.videoTrack().timescale());
      var source = Mp4Samples.read(bytesOf(recording.file()));
      assertThat(delivered.samplesOf(delivered.audioTrack()))
          .containsExactlyElementsOf(
              source.samplesOf(source.audioTrack()).stream()
                  .filter(
                      sample -> sample.presentationTime() < 12 * source.audioTrack().timescale())
                  .toList());
    }
  }

  @Test
  @DisplayName("Should complete at the advertised end when the source continues producing video")
  void shouldCompleteAtTheAdvertisedEndWhenTheSourceContinuesProducingVideo() throws Exception {
    var recording = recording(AUDIO_TAIL_RECORDING);
    var bytes = bytesOf(recording.file());
    var process =
        ScriptedProcess.builder()
            .output(bytes)
            .pauseAfter(bytes.length)
            .exitTiming(ExitTiming.AT_QUIT)
            .resumesOnQuit(true)
            .stderr(
                """
                Stream mapping:
                  Stream #0:0 -> #1:0 (copy)
                  Stream #0:1 -> #1:1 (copy)
                #tb 0: 1/1000
                #tb 1: 1/1000
                0, 19000, 19000, 40, 1000, 0x0a1b2c3d
                1, 11000, 11000, 20, 300, 0x0a1b2c3d
                """)
            .build();
    var job = copyJobBuilderFor(recording);
    job.getExecutionBuilder()
        .setMediaSegmentCount(2)
        .addAllSegmentStartTicks(List.of(0L, 6L))
        .setSegmentStartTimeBase(WHOLE_SECONDS)
        .getAdvertisedEndBuilder()
        .setSeconds(12);

    try (var worker = worker(new ScriptedProcessLauncher(_ -> process))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      assertThat(process.isAlive()).isFalse();
      assertThat(uploadsOf(connection, job.build()))
          .extracting(upload -> upload.metadata().getSegmentName())
          .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
      var completed = lastEvent(connection).getJobAttemptCompleted();
      assertThat(completed.hasSourceEndedEarly()).isFalse();
      assertThat(completed.getStreamEndsList()).isEmpty();
    }
  }

  static Stream<Arguments> jobsOfARecordingWhoseAudioOutlastsItsVideo() {
    var heldEncode = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE);
    heldEncode.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    heldEncode
        .getExecutionBuilder()
        .setOutputFrameRate(Fraction.newBuilder().setNumerator(24_000).setDenominator(1001));
    // A copy holds no frame and pads no audio, and its job still carries the advertised end.
    var copy = copyJobBuilderFor(recording(AUDIO_TAIL_RECORDING));
    return Stream.of(
        Arguments.of("a held encode", heldEncode), Arguments.of("a copy of video and audio", copy));
  }

  @Test
  @DisplayName(
      "Should seek a stream copy to its first segment's listed start when the job carries exact"
          + " segment starts")
  void shouldSeekAStreamCopyToItsFirstSegmentsListedStartWhenTheJobCarriesExactSegmentStarts()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder();
    // Keyframes 10 s apart, in ticks of a 1/1000 time base, on a 3 s period.
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(3)
        .setMediaSegmentCount(4)
        .addAllSegmentStartTicks(List.of(0L, 10_000L, 20_000L, 30_000L))
        .setSegmentStartTimeBase(Fraction.newBuilder().setNumerator(1).setDenominator(1000))
        .setStartSequenceNumber(3);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.command(fromProto(job.getJobAttemptId())))
          .as("segment 3 starts at its keyframe, 30 s, and at 9 s on the plain grid")
          .containsSubsequence("-ss", "30", "-i");
    }
  }

  @Test
  @DisplayName(
      "Should seek a stream copy from the plain grid's boundary when the job carries a slot list"
          + " and no exact segment starts")
  void shouldSeekAStreamCopyFromThePlainGridsBoundaryWhenTheJobCarriesASlotListAndNoExactStarts()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder();
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(3)
        .setMediaSegmentCount(4)
        .setStartSequenceNumber(3);
    job.setExecution(withSlotList(job.getExecution(), List.of(0, 3, 6, 10)));

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.command(fromProto(job.getJobAttemptId())))
          .as("segment 3 starts at 9 s on the plain grid, and at slot 10 on the slot list")
          .containsSubsequence("-ss", "9", "-i");
    }
  }

  // The execution as a server encodes it that still lists each segment's start slot in field 9,
  // which the contract has reserved. Each slot here fits one varint byte.
  private static TranscodeExecution withSlotList(TranscodeExecution execution, List<Integer> slots)
      throws InvalidProtocolBufferException {
    var packed = new byte[slots.size()];
    for (var index = 0; index < packed.length; index++) {
      packed[index] = slots.get(index).byteValue();
    }

    var slotList =
        UnknownFieldSet.newBuilder()
            .addField(
                9,
                UnknownFieldSet.Field.newBuilder()
                    .addLengthDelimited(ByteString.copyFrom(packed))
                    .build())
            .build();
    return TranscodeExecution.parseFrom(execution.toByteString().concat(slotList.toByteString()));
  }

  @Test
  @DisplayName(
      "Should split the copy's audio at each segment's exact start when the job carries exact"
          + " segment starts")
  void shouldSplitTheCopysAudioAtEachSegmentsExactStartWhenTheJobCarriesExactSegmentStarts()
      throws Exception {
    var recording = recording("10-copy-gop-exceeds-period.fmp4");
    var jobBuilder = copyJobBuilderFor(recording);
    // Keyframes at 0 s, 10.01 s and 20.02 s, in ticks of the copy's 1/24000 time base, further
    // apart than the 6 s period.
    jobBuilder
        .getExecutionBuilder()
        .setTargetSegmentDurationSeconds(recording.period())
        .setMediaSegmentCount(3)
        .addAllSegmentStartTicks(TEN_SECOND_KEYFRAME_TICKS)
        .setSegmentStartTimeBase(Fraction.newBuilder().setNumerator(1).setDenominator(24_000));
    var job = jobBuilder.build();

    try (var worker = worker(ScriptedProcessLauncher.writing(recording.file()))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      var uploads = uploadsOf(connection, job);
      assertThat(uploads)
          .extracting(upload -> upload.metadata().getSegmentName())
          .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s", "segment2.m4s");
      var first = Mp4Samples.read(uploadedBytes(List.of(uploads.getFirst(), uploads.get(1))));
      assertThat(first.samplesOf(first.audioTrack()))
          .extracting(Mp4Samples.Sample::presentationTime)
          .as("segment 0's audio runs past one period up to segment 1's exact start, 10.01 s")
          .anyMatch(start -> start >= 6 * 48_000)
          .allMatch(start -> start < 480_480);
      var second = Mp4Samples.read(uploadedBytes(List.of(uploads.getFirst(), uploads.get(2))));
      assertThat(second.samplesOf(second.videoTrack()).getFirst().presentationTime())
          .as("segment 1 opens at its keyframe")
          .isEqualTo(TEN_SECOND_KEYFRAME_TICKS.get(1));
      assertThat(second.samplesOf(second.audioTrack()))
          .extracting(Mp4Samples.Sample::presentationTime)
          .as("segment 1's audio starts from 10.01 s and before 20.02 s")
          .isNotEmpty()
          .allMatch(start -> start >= 480_480 && start < 960_960);
    }
  }

  @Test
  @DisplayName(
      "Should force an encode's keyframes on the output frames at or after the exact starts when"
          + " the job carries exact segment starts")
  void shouldForceAnEncodesKeyframesOnTheOutputFramesAtOrAfterTheExactStartsOfTheJob()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE);
    // Frame 100 at 30000/1001 fps presents at the MPEG-TS tick 300,300, 3.3366666... s.
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(3)
        .setOutputFrameRate(Fraction.newBuilder().setNumerator(30_000).setDenominator(1001))
        .setMediaSegmentCount(2)
        .addAllSegmentStartTicks(List.of(0L, 300_300L))
        .setSegmentStartTimeBase(Fraction.newBuilder().setNumerator(1).setDenominator(90_000));

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.command(fromProto(job.getJobAttemptId())))
          .containsSequence("-force_key_frames:0", "0,3.336666");
    }
  }

  // The server sends a plain grid's starts as whole seconds in time base 1/1. Each row names one
  // argument that the starts decide: the seek, the forced keyframes and the GOP.
  @ParameterizedTest(name = "{0}: {1} {2}")
  @CsvSource({
    "TRANSCODE_MODE_REMUX, -ss, 6",
    "TRANSCODE_MODE_VIDEO_TRANSCODE, -ss, 3",
    "TRANSCODE_MODE_VIDEO_TRANSCODE, -force_key_frames:0, '6,9'",
    "TRANSCODE_MODE_VIDEO_TRANSCODE, -g:v:0, 73"
  })
  @DisplayName(
      "Should seek, force keyframes and size the GOP on the listed starts when the job carries a"
          + " plain grid's starts in whole seconds")
  void shouldSeekForceKeyframesAndSizeTheGopOnTheListedStartsWhenTheJobCarriesAPlainGridsStarts(
      TranscodeMode mode, String option, String value) throws Exception {
    var launcher = ScriptedProcessLauncher.runningFromAKeyframeAtEachSeek();
    var job = laterSegmentJobOnAThreeSecondGrid(mode);
    job.getExecutionBuilder()
        .addAllSegmentStartTicks(List.of(0L, 3L, 6L, 9L))
        .setSegmentStartTimeBase(WHOLE_SECONDS);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.mediaCommand(fromProto(job.getJobAttemptId())))
          .containsSequence(option, value);
    }
  }

  // An encode from a later segment carries the server's keyframe position and search time; a
  // stream copy without a keyframe position seeks to its first segment's start.
  private static VariantJob.Builder laterSegmentJobOnAThreeSecondGrid(TranscodeMode mode) {
    var job = variantJobBuilder(mode);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(3)
        .setMediaSegmentCount(4)
        .setStartSequenceNumber(2);
    if (mode == TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE) {
      fromAStoredKeyframe(job, 3);
    }

    return job;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("exactSegmentStartsThatBreakTheContract")
  @DisplayName(
      "Should refuse the job as an invalid specification when its exact segment starts break the"
          + " contract")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenItsExactSegmentStartsBreakTheContract(
      String breach, List<Long> ticks, Optional<Fraction> timeBase) throws Exception {
    var job = variantJobBuilder();
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(6)
        .setMediaSegmentCount(3)
        .addAllSegmentStartTicks(ticks);
    timeBase.ifPresent(job.getExecutionBuilder()::setSegmentStartTimeBase);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  static Stream<Arguments> exactSegmentStartsThatBreakTheContract() {
    var ticks = TEN_SECOND_KEYFRAME_TICKS;
    var timeBase =
        Optional.of(Fraction.newBuilder().setNumerator(1).setDenominator(24_000).build());
    return Stream.of(
        Arguments.of("starts without a time base", ticks, Optional.empty()),
        Arguments.of("a time base without starts", List.of(), timeBase),
        Arguments.of(
            "a time base with a zero numerator",
            ticks,
            Optional.of(Fraction.newBuilder().setDenominator(24_000).build())),
        Arguments.of(
            "a time base with a zero denominator",
            ticks,
            Optional.of(Fraction.newBuilder().setNumerator(1).build())),
        Arguments.of("fewer entries than media segments", List.of(0L, 240_240L), timeBase),
        Arguments.of(
            "more entries than media segments",
            List.of(0L, 240_240L, 480_480L, 720_720L),
            timeBase),
        Arguments.of("a first entry after 0", List.of(1L, 240_240L, 480_480L), timeBase),
        Arguments.of("a repeated entry", List.of(0L, 240_240L, 240_240L), timeBase),
        Arguments.of("a decreasing entry", List.of(0L, 480_480L, 240_240L), timeBase),
        Arguments.of(
            "an entry beyond a signed 64-bit count", List.of(0L, 240_240L, -1L), timeBase));
  }

  @ParameterizedTest(name = "advertised end at 20 s and {0} ns")
  @ValueSource(ints = {19_999_999, 20_000_000})
  @DisplayName(
      "Should refuse the job as an invalid specification when its advertised end does not lie"
          + " after the last exact segment start")
  void shouldRefuseTheJobWhenItsAdvertisedEndDoesNotLieAfterTheLastExactSegmentStart(
      int advertisedEndNanos) throws Exception {
    var job = heldAndPaddedJob();
    // Segment 2 starts at 20.02 s.
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(6)
        .setMediaSegmentCount(3)
        .addAllSegmentStartTicks(TEN_SECOND_KEYFRAME_TICKS)
        .setSegmentStartTimeBase(Fraction.newBuilder().setNumerator(1).setDenominator(24_000))
        .getAdvertisedEndBuilder()
        .setSeconds(20)
        .setNanos(advertisedEndNanos);

    assertRefusedAsAnInvalidSpecification(job.build());
  }

  // A copy that encodes its audio reads from one period before the position, for its audio
  // encoder's lead.
  @ParameterizedTest(name = "{0}")
  @CsvSource({"TRANSCODE_MODE_REMUX, 31.28125", "TRANSCODE_MODE_AUDIO_TRANSCODE, 25.28125"})
  @DisplayName(
      "Should seek a stream copy from the server's keyframe position when the job carries one")
  void shouldSeekAStreamCopyFromTheServersKeyframePositionWhenTheJobCarriesOne(
      TranscodeMode mode, String expectedSeek) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder();
    job.getDecisionBuilder().setMode(mode);
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(6)
        .setStartSequenceNumber(5)
        .getSeekPositionBuilder()
        .setSeconds(31)
        .setNanos(281_250_000);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.command(fromProto(job.getJobAttemptId())))
          .containsSubsequence("-ss", expectedSeek, "-i");
    }
  }

  @Test
  @DisplayName(
      "Should report a failed transcode, after the segments it uploaded, when the attempt's"
          + " encoded audio's last frames arrive after their media segment was delivered")
  void shouldReportAFailedTranscodeWhenItsEncodedAudiosLastFramesArriveAfterTheirMediaSegment()
      throws Exception {
    var recording = recording("17-encode-audio-ends-long-before-video.fmp4");
    var lateSample = recording.lateAudioSamples().getFirst();
    var job = variantJobBuilder();
    job.getExecutionBuilder().setMediaSegmentCount(recording.mediaSegmentCount());

    try (var worker = worker(ScriptedProcessLauncher.writing(recording.file()))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      var uploaded =
          connection.uploads().stream().map(upload -> upload.metadata().getSegmentName()).toList();
      assertThat(uploaded)
          .as("the segments uploaded before the first late sample arrived, its own among them")
          .contains("segment" + lateSample.segmentNumber() + ".m4s")
          .hasSizeLessThan(uploadNames(recording).size())
          .isEqualTo(uploadNames(recording).subList(0, uploaded.size()));
    }
  }

  @Test
  @DisplayName("Should run the job when the last advertised media segment is the one it starts at")
  void shouldRunTheJobWhenTheLastAdvertisedMediaSegmentIsTheOneItStartsAt() throws Exception {
    var recording = recording("07-copy-seek30.fmp4");
    var job = copyJobBuilderFor(recording);
    job.getExecutionBuilder()
        .setStartSequenceNumber(recording.startSequenceNumber())
        .setMediaSegmentCount(recording.startSequenceNumber() + 1);

    try (var worker = worker(ScriptedProcessLauncher.writing(recording.file()))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_REMUX", "TRANSCODE_MODE_AUDIO_TRANSCODE"})
  @DisplayName("Should run the job when it copies the video without a probed frame rate")
  void shouldRunTheJobWhenItCopiesTheVideoWithoutAProbedFrameRate(TranscodeMode mode)
      throws Exception {
    var job = variantJobBuilder(mode);
    job.getExecutionBuilder().clearOutputFrameRate();

    try (var worker = worker(ScriptedProcessLauncher.writing(ENCODED_RECORDING))) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    }
  }

  @Test
  @DisplayName("Should fail the attempt as a transcode failure when FFmpeg exits with an error")
  void shouldFailTheAttemptAsATranscodeFailureWhenFfmpegExitsWithAnError() throws Exception {
    var launcher =
        new ScriptedProcessLauncher(
            _ -> ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).exitCode(1).build());
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getJobAttemptId())
          .isEqualTo(job.getJobAttemptId());
    }
  }

  // Segments 0 and 1 and two of segment 2's six fragments, then exit code 137, as the system
  // reports a process that SIGKILL ended.
  @Test
  @DisplayName(
      "Should upload no media segment that FFmpeg's end cut short when FFmpeg is killed in the"
          + " middle of a media segment")
  void
      shouldUploadNoMediaSegmentThatFfmpegsEndCutShortWhenFfmpegIsKilledInTheMiddleOfAMediaSegment()
          throws Exception {
    var output = bytesOf(ENCODED_RECORDING);
    var killedInsideSegmentTwo = Arrays.copyOf(output, endOfFragment(output, 13));
    var launcher =
        new ScriptedProcessLauncher(
            _ -> ScriptedProcess.builder().output(killedInsideSegmentTwo).exitCode(137).build());
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      assertThat(connection.uploads())
          .extracting(upload -> upload.metadata().getSegmentName())
          .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
    }
  }

  @Test
  @DisplayName(
      "Should report how far the attempt's output reached when FFmpeg pauses inside a media"
          + " segment that has not closed")
  void shouldReportHowFarTheAttemptsOutputReachedWhenFfmpegPausesInsideAnOpenMediaSegment()
      throws Exception {
    var output = bytesOf(ENCODED_RECORDING);
    var pause = endOfFragment(output, 1);
    // The paused FFmpeg goes on reading, as one that reads its source while it writes nothing.
    var launcher =
        new ScriptedProcessLauncher(_ -> {
          var process = ScriptedProcess.builder().output(output).pauseAfter(pause).build();
          process.startReading();
          return process;
        });
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      await().atMost(EVENT_LIMIT).until(() -> !progressReportsOf(connection).isEmpty());
      assertThat(progressReportsOf(connection))
          .singleElement()
          .satisfies(progress -> {
            assertThat(progress.getJobAttemptId()).isEqualTo(job.getJobAttemptId());
            assertThat(progress.getOutputEnd())
                .isEqualTo(latestSampleEndIn(Arrays.copyOf(output, pause)));
            assertThat(progress.hasKeyframeSearchBytesRead()).isFalse();
            assertThat(progress.hasFfmpegBytesRead())
                .as("an attempt whose audio's input does not read ahead")
                .isFalse();
          });
      assertThat(connection.uploads())
          .extracting(upload -> upload.metadata().getSegmentName())
          .as("segment 0 has not closed")
          .containsExactly("init.mp4");
    }
  }

  // FFmpeg has written the first fragment and writes nothing more, as while a copy's audio input
  // reads on after the audio's last packet, and it has read one more byte at every count.
  @Test
  @DisplayName(
      "Should report the bytes that FFmpeg has read, each time they have grown, and no further"
          + " output end while a copy that encodes its audio reads ahead and writes nothing")
  void shouldReportTheBytesThatFfmpegHasReadWhileACopyThatEncodesItsAudioReadsAhead()
      throws Exception {
    var output = bytesOf(ENCODED_RECORDING);
    var pause = endOfFragment(output, 1);
    var launcher = new ScriptedProcessLauncher(_ -> readingProcess(output, pause));
    var job = copyThatEncodesItsAudioJobBuilder();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitProgressReports(connection, 3);
      var reports = progressReportsOf(connection);
      assertThat(reports)
          .extracting(JobAttemptProgress::getJobAttemptId)
          .containsOnly(job.getJobAttemptId());
      assertThat(reports.stream().flatMapToLong(TranscodeWorkerJobAttemptTest::ffmpegBytesRead))
          .as("the bytes read that the reports carry")
          .hasSizeGreaterThanOrEqualTo(2)
          .doesNotHaveDuplicates()
          .isSorted();
      assertThat(reports.stream().filter(JobAttemptProgress::hasOutputEnd))
          .as("the reports that the output's end grew: it grew once, in the first fragment")
          .hasSize(1);
    }
  }

  // A count that comes two stall timeouts after the one before it, as when the system does not run
  // the worker's watchdog meanwhile, finds that FFmpeg read, as does every count after it.
  @Test
  @DisplayName(
      "Should keep the attempt running when a count of the bytes that FFmpeg has read comes later"
          + " than the stall timeout and finds that FFmpeg read, while a copy that encodes its"
          + " audio reads ahead")
  void shouldKeepTheAttemptRunningWhenACountThatComesLaterThanTheStallTimeoutFindsThatFfmpegRead()
      throws Exception {
    var output = bytesOf(ENCODED_RECORDING);
    var pause = endOfFragment(output, 1);
    var launcher = new ScriptedProcessLauncher(_ -> readingProcess(output, pause));
    var job = copyThatEncodesItsAudioJobBuilder().build();
    var stallTimeout = Duration.ofMillis(200);
    var engine = engineBuilder(launcher).encoderStallTimeout(stallTimeout).build();

    try (var worker = workerBuilder(tempDir).runtime(runtime).engine(engine).build()) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);
      awaitProgressReports(connection, 2);
      var process = processOf(launcher, job);
      process.delayNextCount(stallTimeout.multipliedBy(2));
      var readBeforeTheDelayedCount = process.bytesRead();

      promptly()
          .until(() ->
              process.bytesRead() >= readBeforeTheDelayedCount + 3
                  || !terminalEventsOf(connection, job).isEmpty());

      assertThat(eventsOf(connection))
          .as("the attempt's events, after the delayed count and two more")
          .containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      process.resume();
      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    }
  }

  // A job that copies its video and encodes its audio, whose audio's input reads ahead.
  private static VariantJob.Builder copyThatEncodesItsAudioJobBuilder() {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
        .setCodec("aac")
        .setChannels(2)
        .setBitrateBitsPerSecond(128_000);
    return job;
  }

  private static ScriptedProcess readingProcess(byte[] output, int pause) {
    var process = ScriptedProcess.builder().output(output).pauseAfter(pause).build();
    process.startReading();
    return process;
  }

  private static LongStream ffmpegBytesRead(JobAttemptProgress progress) {
    return progress.hasFfmpegBytesRead()
        ? LongStream.of(progress.getFfmpegBytesRead())
        : LongStream.empty();
  }

  @Test
  @DisplayName(
      "Should read from the last keyframe at least 0.5 s before the video's last keyframe when a"
          + " held encode's first segment starts after the video's end")
  void shouldReadFromTheKeyframeAtLeastHalfASecondBeforeTheLastWhenAHeldEncodeStartsAfterTheVideo()
      throws Exception {
    var attempt = heldEncodeStartingAfterTheVideosEnd();

    assertThat(attempt.command())
        .as(
            "the search time 9.5 s, 0.5 s before the last keyframe at 10 s, selects the keyframe at"
                + " 8 s, which decodes at 7.917 s")
        .containsSubsequence("-ss", "7.917", "-i");
    assertThat(attempt.command()).containsSequence("-map", "0:2");
  }

  @Test
  @DisplayName(
      "Should hold the last picture from the seek to the advertised end when a held encode's first"
          + " segment starts after the video's end")
  void shouldHoldTheLastPictureFromTheSeekToTheAdvertisedEndWhenAHeldEncodeStartsAfterTheVideosEnd()
      throws Exception {
    var attempt = heldEncodeStartingAfterTheVideosEnd();

    assertThat(attempt.command().get(attempt.command().indexOf("-vf") + 1))
        .as(
            "at 24000/1001 frames per second the seek at 7.917 s is frame 190 and the advertised"
                + " end at 66 s is frame 1583")
        .endsWith("tpad=stop=-1:stop_mode=clone,trim=start_pts=190:end_pts=1583");
    assertThat(attempt.uploadedSegmentNames())
        .containsExactlyElementsOf(uploadNames(recording(HELD_ENCODE_RECORDING)));
    assertThat(attempt.completed().hasSourceEndedEarly()).isFalse();
    assertThat(attempt.completed().getStreamEndsList())
        .containsExactlyInAnyOrder(
            streamEnd(2, Duration.ofSeconds(20)), streamEnd(1, Duration.ofSeconds(66)));
  }

  private record HeldEncodeAttempt(
      List<String> command, List<String> uploadedSegmentNames, JobAttemptCompleted completed) {}

  // The video's keyframes stop at 10 s and its pictures at 20 s, before segment 5's start at 30 s.
  private HeldEncodeAttempt heldEncodeStartingAfterTheVideosEnd() throws Exception {
    var source =
        new ScriptedKeyframeSource(ScriptedKeyframeSource.keyframesEveryTwoSecondsUpTo(10), 20);
    var encode =
        ScriptedProcess.builder()
            .output(bytesOf(recording(HELD_ENCODE_RECORDING).file()))
            .stderr(
                """
                Stream mapping:
                  Stream #0:2 -> #1:0 (copy)
                  Stream #0:1 -> #1:1 (copy)
                #tb 0: 1/1000
                #tb 1: 1/1000
                0, 19960, 19960, 40, 1000, 0x0a1b2c3d, F=0x0
                1, 65980, 65980, 20, 300, 0x0a1b2c3d
                """)
            .build();
    var launcher =
        ScriptedProcessLauncher.forCommands(
            (command, _) -> isKeyframeScan(command) ? source.scan(command) : encode);
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE);
    job.getDecisionBuilder()
        .getVideoBuilder()
        .setStreamIndex(2)
        .setHoldLastFrameToAdvertisedEnd(true);
    job.getDecisionBuilder().getAudioBuilder().setStreamIndex(1);
    job.getExecutionBuilder()
        .setStartSequenceNumber(5)
        .setOutputFrameRate(Fraction.newBuilder().setNumerator(24_000).setDenominator(1001))
        .getReadFromLastKeyframePresentingAtOrBeforeBuilder()
        .setSeconds(29)
        .setNanos(500_000_000);
    job.getExecutionBuilder().getAdvertisedEndBuilder().setSeconds(66);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      return new HeldEncodeAttempt(
          launcher.mediaCommand(fromProto(job.getJobAttemptId())),
          connection.uploads().stream().map(upload -> upload.metadata().getSegmentName()).toList(),
          lastEvent(connection).getJobAttemptCompleted());
    }
  }

  @Test
  @DisplayName(
      "Should start FFmpeg reading from the source's start when the search finds no keyframe that"
          + " presents at or before the search time")
  void shouldStartFfmpegReadingFromTheSourcesStartWhenTheSearchFindsNoKeyframe() throws Exception {
    var source = new ScriptedKeyframeSource(List.of(), 20);
    var launcher =
        ScriptedProcessLauncher.forCommands((command, _) ->
            isKeyframeScan(command)
                ? source.scan(command)
                : ScriptedProcessLauncher.runningProcessBuilder().build());
    var job = heldJobSearchingForItsKeyframe().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED);
      assertThat(launcher.commands(fromProto(job.getJobAttemptId())).getLast())
          .as("the encode reads from the source's start")
          .doesNotContain("-ss");
    }
  }

  @Test
  @DisplayName(
      "Should fail the attempt as a startup failure, without starting its encode, when a held"
          + " encode's keyframe scan exits with an error")
  void shouldFailTheAttemptAsAStartupFailureWhenAHeldEncodesKeyframeScanExitsWithAnError()
      throws Exception {
    var launcher =
        ScriptedProcessLauncher.forCommands(
            (_, _) -> ScriptedProcess.builder().output(new byte[0]).exitCode(1).build());
    var job = heldJobSearchingForItsKeyframe().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
      assertThat(launcher.commands(fromProto(job.getJobAttemptId())))
          .allMatch(TranscodeWorkerJobAttemptTest::isKeyframeScan);
    }
  }

  @Test
  @DisplayName(
      "Should refuse a held encode from a seek as an invalid specification, without a keyframe"
          + " scan, when the job breaks the contract")
  void shouldRefuseAHeldEncodeFromASeekWithoutAKeyframeScanWhenTheJobBreaksTheContract()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = heldJobSearchingForItsKeyframe();
    job.getExecutionBuilder().clearAdvertisedEnd();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
      assertThat(launcher.hasLaunchedAny()).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should report the source bytes that the search has read, and no output end, while an"
          + " encode searches for the keyframe that it reads from")
  void shouldReportTheSourceBytesThatTheSearchHasReadWhileAHeldEncodeSearches() throws Exception {
    var launcher = ScriptedProcessLauncher.forCommands((_, _) -> searchPausedAfterTwoPackets());
    var job = heldJobSearchingForItsKeyframe().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      await().atMost(EVENT_LIMIT).until(() -> !progressReportsOf(connection).isEmpty());
      assertThat(progressReportsOf(connection).getFirst())
          .satisfies(progress -> {
            assertThat(progress.getJobAttemptId()).isEqualTo(job.getJobAttemptId());
            assertThat(progress.hasKeyframeSearchBytesRead()).isTrue();
            assertThat(progress.hasFfmpegBytesRead()).isFalse();
            assertThat(progress.getKeyframeSearchBytesRead())
                .as("a 1,000-byte video packet and a 300-byte audio packet")
                .isEqualTo(1_300);
            assertThat(progress.hasOutputEnd()).isFalse();
          });
      assertThat(eventsOf(connection)).isEmpty();
    }
  }

  // The server stores the keyframe at 22 s, which decodes at 21.917 s. Its first picture check has
  // copied two packets, and its decoder has shown no picture yet.
  @Test
  @DisplayName(
      "Should report the bytes that a stored seek position's first picture check has copied while"
          + " its decoder shows no picture")
  void shouldReportTheBytesThatAStoredPositionsFirstPictureCheckCopiedWhileItShowsNoPicture()
      throws Exception {
    var copies =
        """
        #tb 0: 1/1000
        #tb 1: 1/1000
        0, 21917, 22000, 250, 1000, 0x0a1b2c3d
        1, 21917, 21917, 250, 300, 0x0a1b2c3d
        """;
    var picture = "#tb 0: 1/1000\n0, 22000, 22000, 1, 500, 0x0a1b2c3d\n".getBytes(US_ASCII);
    var launcher =
        ScriptedProcessLauncher.forCommands((_, _) ->
            ScriptedProcess.builder().output(picture).pauseAfter(0).stderr(copies).build());
    var job = heldJobSearchingForItsKeyframe();
    job.getExecutionBuilder().getSeekPositionBuilder().setSeconds(21).setNanos(917_000_000);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      await().atMost(EVENT_LIMIT).until(() -> !progressReportsOf(connection).isEmpty());
      assertThat(progressReportsOf(connection).getFirst())
          .satisfies(progress -> {
            assertThat(progress.hasKeyframeSearchBytesRead()).isTrue();
            assertThat(progress.hasFfmpegBytesRead()).isFalse();
            assertThat(progress.getKeyframeSearchBytesRead())
                .as("a 1,000-byte video packet and a 300-byte audio packet")
                .isEqualTo(1_300);
            assertThat(progress.hasOutputEnd()).isFalse();
          });
      assertThat(launcher.commands(fromProto(job.getJobAttemptId())))
          .singleElement()
          .satisfies(command -> assertThat(command).contains("wrapped_avframe"));
    }
  }

  // The video ends at 22 s, before 24.5 s, a second past the search time, and the server sends
  // that end. The server's stored position, 21.8 s, reads inside the GOP from 20 s, so the check's
  // decoder shows no picture, and its copies run on through the audio to 600 s. That FFmpeg quits
  // only on q, as a real one ends only at the source's end.
  @Test
  @DisplayName(
      "Should stop a stored seek position's first picture check at the video's end, and start the"
          + " encode, when the video ends without a picture before a second past the search time")
  void shouldStartTheEncodeWhenAFirstPictureCheckStopsAtTheVideosEndBeforeItsReadEnd()
      throws Exception {
    var copies =
        """
        #tb 0: 1/1000
        #tb 1: 1/1000
        0, 21792, 21875, 42, 1000, 0x0a1b2c3d, F=0x0
        1, 21800, 21800, 250, 300, 0x0a1b2c3d
        0, 21875, 21958, 42, 1000, 0x0a1b2c3d, F=0x0
        1, 22050, 22050, 250, 300, 0x0a1b2c3d
        1, 60000, 60000, 250, 300, 0x0a1b2c3d
        1, 600000, 600000, 250, 300, 0x0a1b2c3d
        """;
    var storedCheck =
        ScriptedProcess.builder()
            .output(new byte[0])
            .stderr(copies)
            .exitTiming(ScriptedProcess.ExitTiming.AT_QUIT)
            .build();
    var source =
        new ScriptedKeyframeSource(ScriptedKeyframeSource.keyframesEveryTwoSecondsUpTo(20), 22);
    var launcher =
        ScriptedProcessLauncher.forCommands((command, _) -> {
          if (ScriptedKeyframeSource.isFirstPictureCheck(command) && command.contains("21.8")) {
            return storedCheck;
          }

          return isKeyframeScan(command)
              ? source.scan(command)
              : ScriptedProcessLauncher.runningProcessBuilder().build();
        });
    var job = heldJobSearchingForItsKeyframe();
    job.getExecutionBuilder().getSeekPositionBuilder().setSeconds(21).setNanos(800_000_000);
    job.getExecutionBuilder().getVideoEndBuilder().setSeconds(22);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED);
      assertThat(storedCheck.stdinText())
          .as("the q that ends the stored position's check")
          .isEqualTo("q");
    }
  }

  @Test
  @DisplayName(
      "Should report the attempt stopped and end the scan's FFmpeg when a stop arrives while an"
          + " encode searches for the keyframe that it reads from")
  void shouldReportTheAttemptStoppedAndEndTheScanWhenAStopArrivesDuringTheSearch()
      throws Exception {
    var launcher = ScriptedProcessLauncher.forCommands((_, _) -> searchPausedAfterTwoPackets());
    var job = heldJobSearchingForItsKeyframe().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);
      var scan = launcher.process(awaitLaunch(launcher, job));
      scan.pauseReached().get(EVENT_LIMIT.toSeconds(), TimeUnit.SECONDS);

      stopVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STOPPED);
      await().atMost(EVENT_LIMIT).until(scan::wasDestroyedForcibly);
      assertThat(launcher.commands(fromProto(job.getJobAttemptId()))).hasSize(1);
    }
  }

  @Test
  @DisplayName(
      "Should start a job attempt on its own session when another session ends while the job"
          + " attempt searches for its keyframe")
  void shouldStartAJobAttemptOnItsOwnSessionWhenAnotherSessionEndsWhileItSearchesForItsKeyframe()
      throws Exception {
    var source = new ScriptedKeyframeSource(List.of(), 20);
    var firstScan = new AtomicBoolean(true);
    var launcher =
        ScriptedProcessLauncher.forCommands((command, _) -> {
          if (!isKeyframeScan(command)) {
            return ScriptedProcessLauncher.runningProcessBuilder().build();
          }

          var scan = source.scan(command);
          if (!firstScan.getAndSet(false)) {
            return scan;
          }

          // The first scan waits for more source before it writes its packets.
          return ScriptedProcess.builder()
              .output(scan.getInputStream().readAllBytes())
              .pauseAfter(0)
              .build();
        });
    var job = heldJobSearchingForItsKeyframe().build();
    runtime.resolveTo(serverInstance(1), serverInstance(2));

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var second = runtime.connection(serverInstance(2));
      startVariant(second, job);
      var scan = launcher.process(awaitLaunch(launcher, job));
      scan.pauseReached().get(EVENT_LIMIT.toSeconds(), TimeUnit.SECONDS);

      runtime.connection(serverInstance(1)).fail("the first server instance went away");

      assertThat(scan.isAlive()).isTrue();
      assertThat(eventsOf(second)).isEmpty();
      scan.resume();
      awaitEvents(second, EventCase.JOB_ATTEMPT_STARTED);
    }
  }

  @Test
  @DisplayName(
      "Should refuse another encode and allow a copy when a keyframe search holds the last slot")
  void shouldRefuseAnotherEncodeAndAllowACopyWhenAKeyframeSearchHoldsTheLastSlot()
      throws Exception {
    var launcher =
        ScriptedProcessLauncher.forCommands((command, _) ->
            isKeyframeScan(command)
                ? searchPausedAfterTwoPackets()
                : ScriptedProcessLauncher.runningProcessBuilder().build());
    var searching = heldJobSearchingForItsKeyframe().build();
    var beyond = encodeJobBuilder().build();
    var copy = variantJobBuilder().build();

    try (var worker = workerWithHeap(launcher, ONE_COPY_HEAP_MIB)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, encodeJobBuilder().build());
      startVariant(connection, searching);
      var scan = launcher.process(awaitLaunch(launcher, searching));
      scan.pauseReached().get(EVENT_LIMIT.toSeconds(), TimeUnit.SECONDS);

      startVariant(connection, beyond);
      startVariant(connection, copy);

      assertThat(failureOf(connection, beyond))
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED);
      assertThat(launcher.hasLaunched(fromProto(beyond.getJobAttemptId()))).isFalse();
      assertThat(processOf(launcher, copy).isAlive()).isTrue();
      stopVariant(connection, searching);
      assertThat(awaitTerminalEvent(connection, searching))
          .isEqualTo(EventCase.JOB_ATTEMPT_STOPPED);
      var next = encodeJobBuilder().build();
      startVariant(connection, next);
      assertThat(processOf(launcher, next).isAlive()).isTrue();
    }
  }

  // The search reads the source like the encode that follows it, so it is playback work.
  @Test
  @DisplayName(
      "Should close keyframe packet scans while an encode searches for the keyframe that it reads"
          + " from, and reopen them 30 s after a stop ends the search")
  void shouldCloseKeyframePacketScansWhileAHeldEncodeSearchesAndReopenThem30SAfterAStop()
      throws Exception {
    var clock = new SteppedClock();
    var launcher = ScriptedProcessLauncher.forCommands((_, _) -> searchPausedAfterTwoPackets());
    var job = heldJobSearchingForItsKeyframe().build();

    try (var worker = worker(launcher, clock)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);
      launcher
          .process(awaitLaunch(launcher, job))
          .pauseReached()
          .get(EVENT_LIMIT.toSeconds(), TimeUnit.SECONDS);

      await()
          .atMost(EVENT_LIMIT)
          .untilAsserted(
              () -> assertThat(keyframePacketScanCapacitiesSentTo(connection)).containsExactly(0));
      stopVariant(connection, job);
      awaitEvents(connection, EventCase.JOB_ATTEMPT_STOPPED);
      clock.advance(Duration.ofSeconds(30));

      await()
          .atMost(EVENT_LIMIT)
          .untilAsserted(() ->
              assertThat(keyframePacketScanCapacitiesSentTo(connection)).containsExactly(0, 1));
    }
  }

  @Test
  @DisplayName(
      "Should reopen keyframe packet scans 30 s later when an encode's search for its keyframe"
          + " fails")
  void shouldReopenKeyframePacketScans30SLaterWhenAnEncodesSearchForItsKeyframeFails()
      throws Exception {
    var clock = new SteppedClock();
    var launcher =
        ScriptedProcessLauncher.forCommands(
            (_, _) -> ScriptedProcess.builder().output(new byte[0]).exitCode(1).build());
    var job = heldJobSearchingForItsKeyframe().build();

    try (var worker = worker(launcher, clock)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);
      awaitEvents(connection, EventCase.JOB_ATTEMPT_FAILED);

      clock.advance(Duration.ofSeconds(30));

      await()
          .atMost(EVENT_LIMIT)
          .untilAsserted(() ->
              assertThat(keyframePacketScanCapacitiesSentTo(connection)).containsExactly(0, 1));
    }
  }

  @Test
  @DisplayName(
      "Should reopen keyframe packet scans in the next session 30 s after the session ends while an"
          + " encode searches for the keyframe that it reads from")
  void shouldReopenKeyframePacketScansInTheNextSession30SAfterTheSessionEndsDuringTheSearch()
      throws Exception {
    var clock = new SteppedClock();
    var launcher = ScriptedProcessLauncher.forCommands((_, _) -> searchPausedAfterTwoPackets());
    var job = heldJobSearchingForItsKeyframe().build();

    try (var worker = worker(launcher, clock)) {
      worker.start("localhost", 1);
      startVariant(runtime.connection(), job);
      launcher
          .process(awaitLaunch(launcher, job))
          .pauseReached()
          .get(EVENT_LIMIT.toSeconds(), TimeUnit.SECONDS);
      worker.close();
      worker.start("localhost", 1);
      var nextSession = runtime.connection();
      nextSession.registration();

      clock.advance(Duration.ofSeconds(30));

      await()
          .atMost(EVENT_LIMIT)
          .untilAsserted(
              () -> assertThat(keyframePacketScanCapacitiesSentTo(nextSession)).containsExactly(1));
    }
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"worker", "boot"})
  @DisplayName(
      "Should refuse a held encode as an invalid specification, before any search or capacity"
          + " change, when its start names another worker or boot")
  void shouldRefuseAHeldEncodeBeforeAnySearchWhenItsStartNamesAnotherWorkerOrBoot(String other)
      throws Exception {
    var source =
        new ScriptedKeyframeSource(ScriptedKeyframeSource.keyframesEveryTwoSecondsUpTo(10), 20);
    var launcher = ScriptedProcessLauncher.forCommands((command, _) -> source.scan(command));
    var job = heldJobSearchingForItsKeyframe().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      var target = connection.registration().getWorker().toBuilder();
      if (other.equals("worker")) {
        target.setWorkerId(toProto(UUID.randomUUID()));
      } else {
        target.setBootId(toProto(UUID.randomUUID()));
      }

      connection.deliver(
          EstablishWorkerSessionResponse.newBuilder()
              .setStartVariant(StartVariantCommand.newBuilder().setTarget(target).setJob(job))
              .build());

      awaitEvents(connection, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
      assertThat(launcher.hasLaunched(fromProto(job.getJobAttemptId()))).isFalse();
      assertThat(keyframePacketScanCapacitiesSentTo(connection)).isEmpty();
    }
  }

  // A start that the ended session's stream still delivers arrives after that session's cleanup,
  // which nothing repeats: a failed stream's cleanup runs once, and close() ends the worker's
  // reads before the session's start.
  @ParameterizedTest(name = "the session {0}")
  @ValueSource(strings = {"closed", "failed"})
  @DisplayName(
      "Should launch no search and hold no probe capacity when a held encode's start arrives after"
          + " its session ended")
  void shouldLaunchNoSearchAndHoldNoCapacityWhenAHeldEncodesStartArrivesAfterItsSessionEnded(
      String ending) throws Exception {
    var launcher = ScriptedProcessLauncher.forCommands((_, _) -> searchPausedAfterTwoPackets());
    var job = heldJobSearchingForItsKeyframe().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var endedSession = runtime.connection();
      endedSession.registration();
      if (ending.equals("failed")) {
        endedSession.fail("the server went away");
      } else {
        worker.close();
      }

      startVariant(endedSession, job);
      worker.close();
      worker.start("localhost", 1);

      assertThat(runtime.connection().registration().getKeyframePacketScanCapacity())
          .as("the idle keyframe packet scan capacity")
          .isEqualTo(1);
      assertThat(launcher.hasLaunchedAny()).isFalse();
    }
  }

  private static List<Integer> keyframePacketScanCapacitiesSentTo(
      ScriptedWorkerRuntime.Connection connection) {
    return connection.events().stream()
        .filter(EstablishWorkerSessionRequest::hasProbeCapacityChanged)
        .map(event -> event.getProbeCapacityChanged().getKeyframePacketScanCapacity())
        .toList();
  }

  // A held encode for segment 4, at 24 s, that searches for the last keyframe that presents at or
  // before 23.5 s.
  private static VariantJob.Builder heldJobSearchingForItsKeyframe() {
    var job = heldAndPaddedJob();
    job.getExecutionBuilder()
        .setStartSequenceNumber(4)
        .getReadFromLastKeyframePresentingAtOrBeforeBuilder()
        .setSeconds(23)
        .setNanos(500_000_000);
    return job;
  }

  private static boolean isKeyframeScan(List<String> command) {
    return command.contains("-copyinkf");
  }

  // A scan that reads a non-key video packet and an audio packet, then waits for more source.
  private static ScriptedProcess searchPausedAfterTwoPackets() {
    var read =
        """
        #tb 0: 1/1000
        #tb 1: 1/1000
        0, 13917, 14000, 250, 1000, 0x0a1b2c3d, F=0x0
        1, 14000, 14000, 250, 300, 0x0a1b2c3d
        """
            .getBytes(US_ASCII);
    var held = "0, 14167, 14250, 250, 1000, 0x0a1b2c3d, F=0x0\n".getBytes(US_ASCII);
    var output = Arrays.copyOf(read, read.length + held.length);
    System.arraycopy(held, 0, output, read.length, held.length);
    return ScriptedProcess.builder().output(output).pauseAfter(read.length).build();
  }

  private static UUID awaitLaunch(ScriptedProcessLauncher launcher, VariantJob job) {
    var jobAttemptId = fromProto(job.getJobAttemptId());
    await().atMost(EVENT_LIMIT).until(() -> launcher.hasLaunched(jobAttemptId));
    return jobAttemptId;
  }

  // 20 s of video and 23.5 s of audio, with keyframes at 0 s, 6 s, 12 s and 18 s: the audio-only
  // fragments 20 to 23 end the output.
  @Test
  @DisplayName(
      "Should report how far the attempt's output reached when FFmpeg writes audio alone after the"
          + " video ends")
  void shouldReportHowFarTheAttemptsOutputReachedWhenFfmpegWritesAudioAloneAfterTheVideoEnds()
      throws Exception {
    var output = bytesOf("06-encode-audio-tail.fmp4");
    var pause = endOfFragment(output, 22);
    var launcher =
        new ScriptedProcessLauncher(
            _ -> ScriptedProcess.builder().output(output).pauseAfter(pause).build());
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE);
    job.getExecutionBuilder()
        .setOutputFrameRate(Fraction.newBuilder().setNumerator(24_000).setDenominator(1001))
        .setMediaSegmentCount(4);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job.build());

      var audioEnd = latestSampleEndIn(Arrays.copyOf(output, pause));
      await()
          .atMost(EVENT_LIMIT)
          .untilAsserted(() ->
              assertThat(progressReportsOf(connection))
                  .last()
                  .extracting(JobAttemptProgress::getOutputEnd)
                  .as("the third audio-only fragment ends past the video's end at 20 s")
                  .isEqualTo(audioEnd));
    }
  }

  // The test holds the worker's monitor, which the progress timer takes before each report, for
  // 1.5 s after the first report, so a report falls due while it waits. FFmpeg's output advances
  // during the wait and again once the monitor is free. A timer that keeps its original times
  // sends the next report half a second after the delayed one.
  @Test
  @DisplayName(
      "Should leave at least a second between an attempt's progress reports when the worker delays"
          + " a report")
  void shouldLeaveAtLeastASecondBetweenAnAttemptsProgressReportsWhenTheWorkerDelaysAReport()
      throws Exception {
    var output = bytesOf(ENCODED_RECORDING);
    var launcher =
        new ScriptedProcessLauncher(_ ->
            ScriptedProcess.builder()
                .output(output)
                .pauseAfter(endOfFragment(output, 1))
                .exitTiming(ExitTiming.WHEN_TEST_EXITS)
                .build());
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);
      awaitProgressReports(connection, 1);

      synchronized (worker) {
        launcher.process(fromProto(job.getJobAttemptId())).resume();
        await().pollDelay(Duration.ofMillis(1_500)).atMost(EVENT_LIMIT).until(() -> true);
      }

      var delayed = awaitProgressReports(connection, 2);
      var next = awaitProgressReports(connection, 3);
      assertThat(Duration.ofNanos(next - delayed))
          .as("the time between the delayed report and the next one")
          .isGreaterThanOrEqualTo(Duration.ofMillis(900));
      launcher.process(fromProto(job.getJobAttemptId())).exit();
    }
  }

  // When the connection held this many progress reports, read every 5 ms.
  private static long awaitProgressReports(ScriptedWorkerRuntime.Connection connection, int count) {
    await()
        .pollInterval(Duration.ofMillis(5))
        .atMost(EVENT_LIMIT)
        .until(() -> progressReportsOf(connection).size() >= count);
    return System.nanoTime();
  }

  private static List<JobAttemptProgress> progressReportsOf(
      ScriptedWorkerRuntime.Connection connection) {
    return connection.events().stream()
        .filter(EstablishWorkerSessionRequest::hasJobAttemptProgress)
        .map(EstablishWorkerSessionRequest::getJobAttemptProgress)
        .toList();
  }

  // The latest presentation time plus duration among the output's video and audio samples, as a
  // contract Duration.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.google.protobuf.Duration latestSampleEndIn(byte[] output) {
    var end = Mp4Samples.read(output).latestSampleEnd();
    return com.google.protobuf.Duration.newBuilder()
        .setSeconds(end.getSeconds())
        .setNanos(end.getNano())
        .build();
  }

  @Test
  @DisplayName(
      "Should fail the attempt as over the segment cap and end FFmpeg when FFmpeg writes a"
          + " fragment larger than the segment cap")
  void
      shouldFailTheAttemptAsOverTheSegmentCapAndEndFfmpegWhenFfmpegWritesAFragmentLargerThanTheCap()
          throws Exception {
    var initializationSegment =
        Arrays.copyOf(
            bytesOf(ENCODED_RECORDING),
            recording(ENCODED_RECORDING).initializationSegment().byteLength());
    // A moof whose header claims one byte more than the contract's segment cap of 128 MiB.
    var output =
        ByteBuffer.allocate(initializationSegment.length + 8)
            .put(initializationSegment)
            .putInt(134_217_728 + 1)
            .put("moof".getBytes(US_ASCII))
            .array();
    var launcher =
        new ScriptedProcessLauncher(_ -> ScriptedProcess.builder().output(output).build());
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_SEGMENT_CAP_EXCEEDED);
      assertThat(processOf(launcher, job).wasDestroyedForcibly()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should fail the attempt as a transcode failure and end FFmpeg when reading its output"
          + " throws unexpectedly")
  void shouldFailTheAttemptAsATranscodeFailureAndEndFfmpegWhenReadingItsOutputThrowsUnexpectedly()
      throws Exception {
    var failureOffset = recording(ENCODED_RECORDING).initializationSegment().byteLength() + 100;
    var launcher =
        new ScriptedProcessLauncher(_ ->
            ScriptedProcess.builder()
                .output(bytesOf(ENCODED_RECORDING))
                .failReadAfter(failureOffset)
                .failReadWith(new IllegalStateException("scripted defect"))
                .build());
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      assertThat(processOf(launcher, job).wasDestroyedForcibly()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should upload the segments before the skipped number, then fail the attempt and end FFmpeg,"
          + " when source keyframes are further apart than the period")
  void
      shouldUploadTheSegmentsBeforeTheSkippedNumberThenFailTheAttemptAndEndFfmpegWhenSourceKeyframesAreFurtherApartThanThePeriod()
          throws Exception {
    var recording = recording("10-copy-gop-exceeds-period.fmp4");
    var launcher = ScriptedProcessLauncher.writing(recording.file());
    var jobBuilder = copyJobBuilderFor(recording);
    jobBuilder
        .getExecutionBuilder()
        .setTargetSegmentDurationSeconds(recording.period())
        .setStartSequenceNumber(recording.startSequenceNumber());
    var job = jobBuilder.build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      assertThat(connection.uploads())
          .extracting(upload -> upload.metadata().getSegmentName())
          .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
      assertCarriesTheRecordedSamples(uploadedBytes(connection), recording);
      assertThat(processOf(launcher, job).wasDestroyedForcibly()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should return to the control stream and report the stop only after FFmpeg has exited when"
          + " stopped")
  void shouldReturnToTheControlStreamAndReportTheStopOnlyAfterFfmpegHasExitedWhenStopped()
      throws Exception {
    var launcher =
        new ScriptedProcessLauncher(_ ->
            ScriptedProcessLauncher.runningProcessBuilder()
                .exitTiming(ExitTiming.WHEN_TEST_EXITS)
                .build());
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);
      var process = processOf(launcher, job);

      stopVariant(connection, job);

      assertThat(process.isAlive()).isTrue();
      await().atMost(EVENT_LIMIT).until(() -> process.stdinText().equals("q"));
      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
      process.exit();
      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_STOPPED);
      assertThat(process.wasDestroyedForcibly()).isFalse();
    }
  }

  @Test
  @DisplayName("Should wait for a stopping FFmpeg to exit when the worker closes")
  void shouldWaitForAStoppingFfmpegToExitWhenTheWorkerCloses() throws Exception {
    var launcher =
        new ScriptedProcessLauncher(_ ->
            ScriptedProcessLauncher.runningProcessBuilder()
                .exitTiming(ExitTiming.WHEN_TEST_EXITS)
                .build());
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);
      var process = processOf(launcher, job);
      stopVariant(connection, job);
      await().atMost(EVENT_LIMIT).until(() -> process.stdinText().equals("q"));

      var closing = CompletableFuture.runAsync(worker::close);

      await().during(Duration.ofMillis(200)).atMost(EVENT_LIMIT).until(() -> !closing.isDone());
      process.exit();
      assertThat(closing).succeedsWithin(EVENT_LIMIT);
      assertThat(process.wasDestroyedForcibly()).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should let FFmpeg exit and send no further upload message when stopped while an upload"
          + " awaits readiness")
  void shouldLetFfmpegExitAndSendNoFurtherUploadMessageWhenStoppedWhileAnUploadAwaitsReadiness()
      throws Exception {
    var launcher = writingUntilTheTestExits();
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.withholdUploadReadiness();
      startVariant(connection, job);
      await().atMost(EVENT_LIMIT).until(() -> connection.uploads().size() == 1);
      var process = processOf(launcher, job);

      stopVariant(connection, job);

      assertStopReportedOnlyOnceFfmpegExits(connection, process);
      connection.grantUploadMessage();
      await()
          .during(Duration.ofMillis(200))
          .atMost(EVENT_LIMIT)
          .until(() -> connection.uploadMessageCount() == 0);
      assertThat(connection.uploads())
          .singleElement()
          .satisfies(upload -> assertThat(upload.endsCancelled()).isTrue());
      assertThat(process.hasReadToEndOfOutput()).isTrue();
      assertThat(process.wasDestroyedForcibly()).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should let FFmpeg exit and report the stop when stopped while an upload awaits"
          + " acknowledgement")
  void shouldLetFfmpegExitAndReportTheStopWhenStoppedWhileAnUploadAwaitsAcknowledgement()
      throws Exception {
    var launcher = writingUntilTheTestExits();
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.withholdAcknowledgements();
      startVariant(connection, job);
      await()
          .atMost(EVENT_LIMIT)
          .until(() ->
              connection.uploads().size() == 1
                  && connection.uploads().getFirst().awaitsAcknowledgement());
      var process = processOf(launcher, job);

      stopVariant(connection, job);

      assertStopReportedOnlyOnceFfmpegExits(connection, process);
      assertThat(connection.uploads())
          .singleElement()
          .satisfies(upload -> assertThat(upload.endsCancelled()).isTrue());
      assertThat(process.hasReadToEndOfOutput()).isTrue();
      assertThat(process.wasDestroyedForcibly()).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should fail the attempt as a transcode failure when the server reads none of the segment"
          + " upload within the upload deadline")
  void shouldFailTheAttemptWhenTheServerReadsNoneOfTheSegmentUploadWithinTheUploadDeadline()
      throws Exception {
    var launcher = ScriptedProcessLauncher.writing(ENCODED_RECORDING);
    var job = variantJobBuilder().build();
    var configuration = configurationBuilder().uploadDeadline(Duration.ofMillis(200)).build();

    try (var worker =
        workerBuilder(tempDir)
            .runtime(runtime)
            .engine(engine(launcher))
            .configuration(configuration)
            .build()) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.withholdUploadReadiness();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      assertThat(connection.uploadMessageCount()).isZero();
      assertThat(connection.uploads())
          .singleElement()
          .satisfies(upload -> assertThat(upload.endsCancelled()).isTrue());
    }
  }

  @Test
  @DisplayName(
      "Should complete the attempt when each segment upload fails after the server's answer")
  void shouldCompleteTheAttemptWhenEachSegmentUploadFailsAfterTheServersAnswer() throws Exception {
    var launcher = ScriptedProcessLauncher.writing(ENCODED_RECORDING);
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.failUploadsAfterTheirAnswers();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      assertThat(connection.uploads())
          .extracting(upload -> upload.metadata().getSegmentName())
          .containsExactlyElementsOf(uploadNames(recording(ENCODED_RECORDING)));
    }
  }

  @Test
  @DisplayName(
      "Should fail the attempt as a transcode failure when the server does not answer the segment"
          + " upload within the upload deadline")
  void shouldFailTheAttemptWhenTheServerDoesNotAnswerTheSegmentUploadWithinTheUploadDeadline()
      throws Exception {
    var launcher = ScriptedProcessLauncher.writing(ENCODED_RECORDING);
    var job = variantJobBuilder().build();
    var configuration = configurationBuilder().uploadDeadline(Duration.ofMillis(200)).build();

    try (var worker =
        workerBuilder(tempDir)
            .runtime(runtime)
            .engine(engine(launcher))
            .configuration(configuration)
            .build()) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.withholdAcknowledgements();
      startVariant(connection, job);

      await()
          .atMost(Duration.ofSeconds(2))
          .untilAsserted(() ->
              assertThat(eventsOf(connection))
                  .containsExactly(EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED));
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      assertThat(connection.uploads())
          .singleElement()
          .satisfies(upload -> {
            assertThat(upload.wasSentWhole()).isTrue();
            assertThat(upload.endsCancelled()).isTrue();
          });
    }
  }

  @Test
  @DisplayName(
      "Should fail the attempt when its segment upload keeps advancing for longer than the upload"
          + " deadline")
  void shouldFailTheAttemptWhenItsSegmentUploadKeepsAdvancingForLongerThanTheUploadDeadline()
      throws Exception {
    var output =
        withBytesAfterTheFirstVideoSample(
            bytesOf(ENCODED_RECORDING), new byte[3 * UPLOAD_MESSAGE_BYTES]);
    var launcher =
        new ScriptedProcessLauncher(_ -> ScriptedProcess.builder().output(output).build());
    var job = variantJobBuilder().build();
    var configuration = configurationBuilder().uploadDeadline(Duration.ofMillis(300)).build();

    try (var worker =
            workerBuilder(tempDir)
                .runtime(runtime)
                .engine(engine(launcher))
                .configuration(configuration)
                .build();
        var receiver = Executors.newSingleThreadScheduledExecutor()) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.withholdUploadReadiness();
      startVariant(connection, job);

      // Each message waits 100 ms for readiness; the first media segment's messages need longer
      // than the upload deadline in all.
      receiver.scheduleAtFixedRate(connection::grantUploadMessage, 0, 100, TimeUnit.MILLISECONDS);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(connection.uploads())
          .extracting(upload -> upload.metadata().getSegmentName())
          .containsExactly("init.mp4", "segment0.m4s");
      assertThat(connection.uploads().getLast().endsCancelled()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should fail the attempt and terminate FFmpeg when FFmpeg writes nothing for the stall"
          + " timeout")
  void shouldFailTheAttemptAndTerminateFfmpegWhenFfmpegWritesNothingForTheStallTimeout()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = variantJobBuilder().build();
    var engine = engineBuilder(launcher).encoderStallTimeout(Duration.ofMillis(200)).build();

    try (var worker = workerBuilder(tempDir).runtime(runtime).engine(engine).build()) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      assertThat(processOf(launcher, job).wasTerminated()).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should fail the attempt as a transcode failure, terminate FFmpeg and upload no media segment"
          + " that the end of the output leaves open when FFmpeg does not exit within the grace"
          + " period after its output ends")
  void
      shouldFailTheAttemptAsATranscodeFailureTerminateFfmpegAndUploadNoMediaSegmentThatTheEndOfTheOutputLeavesOpenWhenFfmpegDoesNotExitWithinTheGracePeriodAfterItsOutputEnds()
          throws Exception {
    var recording = recording(ENCODED_RECORDING);
    var namesWithoutTheLastSegment = uploadNames(recording).subList(0, recording.segments().size());
    var launcher = writingUntilTheTestExits();
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      assertThat(connection.uploads())
          .extracting(upload -> upload.metadata().getSegmentName())
          .containsExactlyElementsOf(namesWithoutTheLastSegment);
      var process = processOf(launcher, job);
      assertThat(process.wasTerminated()).isTrue();
      assertThat(process.wasDestroyedForcibly()).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should complete the attempt when the receiver withholds readiness longer than the stall"
          + " timeout")
  void shouldCompleteTheAttemptWhenTheReceiverWithholdsReadinessLongerThanTheStallTimeout()
      throws Exception {
    var job = variantJobBuilder().build();
    var engine =
        engineBuilder(ScriptedProcessLauncher.writing(ENCODED_RECORDING))
            .encoderStallTimeout(Duration.ofMillis(100))
            .build();

    try (var worker = workerBuilder(tempDir).runtime(runtime).engine(engine).build()) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.withholdUploadReadiness();
      startVariant(connection, job);
      await().atMost(EVENT_LIMIT).until(() -> connection.uploads().size() == 1);

      await()
          .during(Duration.ofMillis(500))
          .atMost(EVENT_LIMIT)
          .until(() -> eventsOf(connection).equals(List.of(EventCase.JOB_ATTEMPT_STARTED)));
      for (var granted = 0; granted < 100; granted++) {
        connection.grantUploadMessage();
      }

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    }
  }

  @Test
  @DisplayName(
      "Should report the stop to its own session and not to the next when the worker reconnects")
  void shouldReportTheStopToItsOwnSessionAndNotToTheNextWhenTheWorkerReconnects() throws Exception {
    var launcher =
        new ScriptedProcessLauncher(_ ->
            ScriptedProcessLauncher.runningProcessBuilder()
                .exitTiming(ExitTiming.WHEN_TEST_EXITS)
                .build());
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var firstSession = runtime.connection();
      startVariant(firstSession, job);
      var process = processOf(launcher, job);
      stopVariant(firstSession, job);
      await().atMost(EVENT_LIMIT).until(() -> process.stdinText().equals("q"));
      var closing = CompletableFuture.runAsync(worker::close);
      process.exit();
      assertThat(closing).succeedsWithin(EVENT_LIMIT);

      worker.start("localhost", 1);
      var nextSession = runtime.connection();
      nextSession.registration();

      assertThat(process.wasDestroyedForcibly()).isFalse();
      assertThat(eventsOf(firstSession))
          .containsExactly(EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_STOPPED);
      assertThat(eventsOf(nextSession)).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should report the stop without a forced kill when FFmpeg's output breaks after the stop")
  void shouldReportTheStopWithoutAForcedKillWhenFfmpegsOutputBreaksAfterTheStop() throws Exception {
    var failureOffset = recording(ENCODED_RECORDING).initializationSegment().byteLength() + 100;
    var launcher =
        new ScriptedProcessLauncher(_ ->
            ScriptedProcess.builder()
                .output(bytesOf(ENCODED_RECORDING))
                .pauseAfter(failureOffset)
                .failReadAfter(failureOffset)
                .exitTiming(ExitTiming.WHEN_TEST_EXITS)
                .build());
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);
      var process = processOf(launcher, job);
      assertThat(process.pauseReached()).succeedsWithin(EVENT_LIMIT);
      stopVariant(connection, job);
      promptly().until(() -> process.stdinText().equals("q"));

      process.resume();

      await()
          .during(Duration.ofMillis(200))
          .atMost(EVENT_LIMIT)
          .until(() -> eventsOf(connection).equals(List.of(EventCase.JOB_ATTEMPT_STARTED)));
      process.exit();
      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_STOPPED);
      assertThat(process.wasDestroyedForcibly()).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should report the recorded failure without asking FFmpeg to quit when stopped before the"
          + " failure settles")
  void shouldReportTheRecordedFailureWithoutAskingFfmpegToQuitWhenStoppedBeforeTheFailureSettles()
      throws Exception {
    var failureOffset = recording(ENCODED_RECORDING).initializationSegment().byteLength() + 100;
    var launcher =
        new ScriptedProcessLauncher(_ ->
            ScriptedProcess.builder()
                .output(bytesOf(ENCODED_RECORDING))
                .failReadAfter(failureOffset)
                .lingersAfterKill(true)
                .exitTiming(ExitTiming.WHEN_TEST_EXITS)
                .build());
    var job = variantJobBuilder().build();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);
      var process = processOf(launcher, job);
      promptly().until(process::wasDestroyedForcibly);

      stopVariant(connection, job);

      await()
          .during(Duration.ofMillis(200))
          .atMost(EVENT_LIMIT)
          .until(() -> eventsOf(connection).equals(List.of(EventCase.JOB_ATTEMPT_STARTED)));
      process.exit();
      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      assertThat(process.stdinText()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should report once as whichever the producer recorded first when a stop races a failure")
  void shouldReportOnceAsWhicheverTheProducerRecordedFirstWhenAStopRacesAFailure()
      throws Exception {
    // FFmpeg's output breaks at this offset once the test lets the reader past its pause, and
    // FFmpeg exits when asked to quit.
    var failureOffset = recording(ENCODED_RECORDING).initializationSegment().byteLength() + 100;
    var launcher =
        new ScriptedProcessLauncher(_ ->
            ScriptedProcess.builder()
                .output(bytesOf(ENCODED_RECORDING))
                .pauseAfter(failureOffset)
                .failReadAfter(failureOffset)
                .exitTiming(ExitTiming.AT_QUIT)
                .build());
    var jobs = new ArrayList<VariantJob>();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      for (var iteration = 0; iteration < RACE_ITERATIONS; iteration++) {
        var job = variantJobBuilder().build();
        jobs.add(job);
        startVariant(connection, job);
        var process = processOf(launcher, job);
        assertThat(process.pauseReached()).succeedsWithin(EVENT_LIMIT);
        var start = new CyclicBarrier(2);
        var failing = Thread.ofVirtual().start(() -> resumeAt(start, process));

        awaitStart(start);
        stopVariant(connection, job);

        assertThat(failing.join(EVENT_LIMIT)).isTrue();
        var reported = awaitTerminalEvent(connection, job);
        assertThat(reported == EventCase.JOB_ATTEMPT_STOPPED)
            .as("the stop was recorded first, so it asked FFmpeg to quit")
            .isEqualTo(process.stdinText().equals("q"));
      }

      assertThat(jobs).allSatisfy(job -> assertThat(terminalEventsOf(connection, job)).hasSize(1));
    }
  }

  // Lets the paused FFmpeg's output continue into its failure once the race's other side is ready.
  private static void resumeAt(CyclicBarrier start, ScriptedProcess process) {
    awaitStart(start);
    process.resume();
  }

  @Test
  @DisplayName(
      "Should report the stop and let FFmpeg quit when the stop arrives while the first upload"
          + " opens")
  void shouldReportTheStopAndLetFfmpegQuitWhenTheStopArrivesWhileTheFirstUploadOpens()
      throws Exception {
    // FFmpeg writes at once and exits only when asked to quit, so every attempt ends in its stop.
    var launcher =
        new ScriptedProcessLauncher(_ ->
            ScriptedProcess.builder()
                .output(bytesOf(ENCODED_RECORDING))
                .exitTiming(ExitTiming.AT_QUIT)
                .build());
    var jobs = new ArrayList<VariantJob>();

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      for (var iteration = 0; iteration < RACE_ITERATIONS; iteration++) {
        var job = variantJobBuilder().build();
        jobs.add(job);
        startVariant(connection, job);
        stopVariant(connection, job);
        awaitTerminalEvent(connection, job);
      }

      assertThat(jobs)
          .allSatisfy(job -> {
            assertThat(terminalEventsOf(connection, job))
                .containsExactly(EventCase.JOB_ATTEMPT_STOPPED);
            assertThat(processOf(launcher, job).wasDestroyedForcibly()).isFalse();
          });
    }
  }

  // FFmpeg that writes the recording at once and exits only when the test lets it.
  private static ScriptedProcessLauncher writingUntilTheTestExits() {
    return new ScriptedProcessLauncher(_ ->
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build());
  }

  // The worker asks FFmpeg to quit, reports nothing while FFmpeg lives, and reports the stop once
  // it
  // has exited.
  private static void assertStopReportedOnlyOnceFfmpegExits(
      ScriptedWorkerRuntime.Connection connection, ScriptedProcess process) {
    promptly().until(() -> process.stdinText().equals("q"));
    await()
        .during(Duration.ofMillis(200))
        .atMost(EVENT_LIMIT)
        .until(() -> eventsOf(connection).equals(List.of(EventCase.JOB_ATTEMPT_STARTED)));
    process.exit();
    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_STOPPED);
  }

  // The worker reports the job attempt failed as an invalid specification and never starts FFmpeg.
  private void assertRefusedAsAnInvalidSpecification(VariantJob job) throws Exception {
    var launcher = ScriptedProcessLauncher.writing(ENCODED_RECORDING);

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_FAILED);
      assertThat(lastEvent(connection).getJobAttemptFailed().getFailure())
          .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
      assertThat(launcher.hasLaunchedAny()).isFalse();
    }
  }

  // The worker configuration the fixture worker uses, to adjust.
  private TranscodeWorkerConfiguration.TranscodeWorkerConfigurationBuilder configurationBuilder() {
    return workerConfigurationBuilder()
        .availableSlots(2)
        .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, tempDir));
  }

  private TranscodeWorker worker(ScriptedProcessLauncher launcher) {
    return workerBuilder(tempDir).runtime(runtime).engine(engine(launcher)).build();
  }

  private TranscodeWorker worker(ScriptedProcessLauncher launcher, SteppedClock clock) {
    return workerBuilder(tempDir).runtime(runtime).engine(engine(launcher)).clock(clock).build();
  }

  private static EventCase awaitTerminalEvent(
      ScriptedWorkerRuntime.Connection connection, VariantJob job) {
    promptly().until(() -> !terminalEventsOf(connection, job).isEmpty());
    return terminalEventsOf(connection, job).getFirst();
  }

  // How the worker reported the end of the job's attempt: completed, failed or stopped.
  private static List<EventCase> terminalEventsOf(
      ScriptedWorkerRuntime.Connection connection, VariantJob job) {
    return connection.events().stream()
        .filter(event -> endedAttemptOf(event).equals(Optional.of(job.getJobAttemptId())))
        .map(EstablishWorkerSessionRequest::getEventCase)
        .toList();
  }

  private static Optional<Uuid> endedAttemptOf(EstablishWorkerSessionRequest event) {
    return switch (event.getEventCase()) {
      case JOB_ATTEMPT_COMPLETED -> Optional.of(event.getJobAttemptCompleted().getJobAttemptId());
      case JOB_ATTEMPT_FAILED -> Optional.of(event.getJobAttemptFailed().getJobAttemptId());
      case JOB_ATTEMPT_STOPPED -> Optional.of(event.getJobAttemptStopped().getJobAttemptId());
      default -> Optional.empty();
    };
  }

  private static ConditionFactory promptly() {
    return await().atMost(EVENT_LIMIT).pollInterval(Duration.ofMillis(5));
  }

  private static SourceStreamEnd streamEnd(int streamIndex, Duration endTime) {
    var streamEnd = SourceStreamEnd.newBuilder().setStreamIndex(streamIndex);
    streamEnd.getEndTimeBuilder().setSeconds(endTime.getSeconds()).setNanos(endTime.getNano());
    return streamEnd.build();
  }

  private static void awaitEvents(
      ScriptedWorkerRuntime.Connection connection, EventCase... expected) {
    await()
        .atMost(EVENT_LIMIT)
        .untilAsserted(() -> assertThat(eventsOf(connection)).containsExactly(expected));
  }

  // The job attempt events, without the registration and the probe capacity changes.
  private static List<EventCase> eventsOf(ScriptedWorkerRuntime.Connection connection) {
    return connection.events().stream()
        .map(EstablishWorkerSessionRequest::getEventCase)
        .filter(eventCase ->
            eventCase != EventCase.REGISTRATION
                && eventCase != EventCase.PROBE_CAPACITY_CHANGED
                && eventCase != EventCase.JOB_ATTEMPT_PROGRESS)
        .toList();
  }

  private static EstablishWorkerSessionRequest lastEvent(
      ScriptedWorkerRuntime.Connection connection) {
    return connection.events().stream()
        .filter(event -> !event.hasProbeCapacityChanged() && !event.hasJobAttemptProgress())
        .toList()
        .getLast();
  }

  private static byte[] uploadedBytes(ScriptedWorkerRuntime.Connection connection) {
    return uploadedBytes(connection.uploads());
  }

  private static byte[] uploadedBytes(List<ScriptedWorkerRuntime.UploadCall> uploads) {
    var uploaded = new ByteArrayOutputStream();
    uploads.forEach(upload -> uploaded.writeBytes(upload.content()));
    return uploaded.toByteArray();
  }

  private static List<ScriptedWorkerRuntime.UploadCall> uploadsOf(
      ScriptedWorkerRuntime.Connection connection, VariantJob job) {
    return connection.uploadsOf(job.getJobAttemptId());
  }
}
