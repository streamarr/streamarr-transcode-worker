package com.streamarr.transcode.engine;

import static com.streamarr.transcode.engine.FfmpegRecordings.bytesOf;
import static com.streamarr.transcode.engine.FfmpegRecordings.recording;
import static com.streamarr.transcode.engine.fmp4.InitializationSegmentFixtures.bytesOfInitializationSegment;
import static com.streamarr.transcode.engine.fmp4.InitializationSegmentFixtures.completeArrayTypes;
import static com.streamarr.transcode.fixtures.DeliveredSamples.assertCarriesTheRecordedSamples;
import static com.streamarr.transcode.fixtures.DeliveredSamples.audioSamplesOfTheDeliveredSegments;
import static com.streamarr.transcode.fixtures.Races.awaitStart;
import static com.streamarr.transcode.fixtures.RecordingFixtures.ENCODED_RECORDING;
import static com.streamarr.transcode.fixtures.RecordingFixtures.uploadNames;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

import com.streamarr.transcode.engine.AttemptOutcome.Completed;
import com.streamarr.transcode.engine.AttemptOutcome.Failed;
import com.streamarr.transcode.engine.AttemptOutcome.Stopped;
import com.streamarr.transcode.engine.AttemptOutcome.StreamsWithoutSamples;
import com.streamarr.transcode.engine.FfmpegRecordings.Recording;
import com.streamarr.transcode.engine.FfmpegRecordings.SegmentSummary;
import com.streamarr.transcode.engine.SourceEnd.EndedEarly;
import com.streamarr.transcode.engine.SourceEnd.StreamEnd;
import com.streamarr.transcode.engine.SourceEnd.StreamWithoutSamples;
import com.streamarr.transcode.engine.fmp4.HevcCopies;
import com.streamarr.transcode.engine.fmp4.IsoBoxes;
import com.streamarr.transcode.engine.fmp4.PlannedCopyOutputs;
import com.streamarr.transcode.engine.fmp4.ProducedSegment;
import com.streamarr.transcode.engine.fmp4.SyntheticRpus;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.fixtures.AudioInterval;
import com.streamarr.transcode.fixtures.Mp4Samples;
import com.streamarr.transcode.fixtures.Mp4Samples.Movie;
import com.streamarr.transcode.fixtures.Mp4Samples.MovieFragment;
import com.streamarr.transcode.fixtures.Mp4Samples.Sample;
import com.streamarr.transcode.fixtures.RecordingFixtures;
import com.streamarr.transcode.fixtures.SteppedClock;
import com.streamarr.transcode.fixtures.TopLevelBoxes;
import com.streamarr.transcode.fixtures.TopLevelBoxes.Box;
import java.io.ByteArrayOutputStream;
import java.lang.Thread.State;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.awaitility.core.ConditionFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Producer Tests")
class ProducerTest {

  // A scripted FFmpeg writes no framecrc of the source's streams.
  private static final SourceEnd NOTHING_READ_FROM_THE_SOURCE =
      new SourceEnd(List.of(), Optional.empty());
  // Earlier muxers left the moov unsized when the AC-3 or E-AC-3 sample entry lacked a packet.
  private static final byte[] UNSIZED_MOOV =
      IsoBoxes.concat(IsoBoxes.ftyp(), IsoBoxes.header(0, "moov"));
  private static final String REPLACEMENT_COPY_RECORDING = "07-copy-seek30.fmp4";
  private static final long AUDIO_SAMPLE_AT_25_SECONDS = 1_200_000;
  private static final long AUDIO_SAMPLE_AT_30_SECONDS = 1_440_000;
  private static final String AV1_RECORDING = "09-svtav1-vfr.fmp4";

  private static final Duration OUTCOME_LIMIT = Duration.ofSeconds(10);
  // An FFmpeg that writes nothing while its audio's input reads ahead, as a copy that encodes its
  // audio does.
  private static final FfmpegPipeline READING_AHEAD =
      new FfmpegPipeline.SingleProcess(List.of("ffmpeg"), true);
  private static final Duration POLL_INTERVAL = Duration.ofMillis(5);
  private static final UUID JOB_ATTEMPT_ID =
      UUID.fromString("0f6a3a9e-4c6b-4f59-9d0e-1c2b3a4d5e6f");
  private static final long SERVER_SEGMENT_CAP_BYTES = 128L * 1024 * 1024;
  private static final int NEARLY_CAPPED_FRAGMENT_PAYLOAD = 40 * 1024 * 1024;
  // The producer reserves 128 bytes of heap per sample in addition to the fragment's bytes.
  private static final long HEAP_BYTES_PER_SAMPLE = 128;
  private static final long ONE_SLOT_CAPACITY = 2 * SERVER_SEGMENT_CAP_BYTES;
  private static final int RACE_ITERATIONS = 200;
  // The exit code of a process that SIGKILL ended: 128 plus the signal's number, 9.
  private static final int KILLED_EXIT_CODE = 137;
  private static final int BURSTS = 12;
  private static final int BURST_SLOTS = 3;

  // The fields of an hvcC up to its array count, for HEVC Main at level 3.0: hvc1.1.6.L90.90.
  private static final String HVCC_FIELDS = "0101600000009000000000005AF000FCFDF8F800000F";
  private static final String HVCC_VPS_ARRAY = "A0000100024001";
  private static final String HVCC_SPS_PPS_ARRAYS = "A1000100024201" + "A2000100024401";
  private static final String HVC1_RECORD_CODEC_STRING = "hvc1.1.6.L90.90";
  // Dolby Vision configuration records (Dolby's ISO BMFF spec 3.2): version 1.0, then the profile
  // (7 bits), level (6 bits), RPU, enhancement-layer and base-layer flags,
  // bl_signal_compatibility_id (4 bits) and dv_md_compression (2 bits), then reserved zeros.
  private static final String RECORD_RESERVED = "00".repeat(19);
  // Profile 5, level 6, an RPU and a base layer, compatibility 0, compression 0.
  private static final String PROFILE_5_LEVEL_6_RECORD = "01000A3500" + RECORD_RESERVED;
  // Profile 8, level 6, an RPU and a base layer, compatibility 1, compression 0.
  private static final String PROFILE_8_LEVEL_6_PQ_RECORD = "0100103510" + RECORD_RESERVED;
  // Profile 8, level 6, an RPU and a base layer, compatibility 6, compression 3 (extended).
  private static final String PROFILE_8_COMPATIBILITY_6_RECORD = "010010356C" + RECORD_RESERVED;
  private static final byte[] HVC1_PARAMETER_SET_RECORD =
      HexFormat.of().parseHex(HVCC_FIELDS + "03" + HVCC_VPS_ARRAY + HVCC_SPS_PPS_ARRAYS);

  // Where the reader of nearlyCappedSegments() stops while the first segment awaits acceptance:
  // before the body of the third segment's first mdat, which the budget cannot admit.
  private static final int NEARLY_CAPPED_BUDGET_STOP =
      IsoBoxes.ftyp().length
          + videoOnlyMoov().length
          + 6 * keyframeFragment(0).length
          + keyframeMoof(48_000).length
          + 8;

  // Where the reader of nearlyCappedSegments() stops on a one-slot worker while a stopped attempt's
  // cancelled delivery of its first segment still holds three fragments: before the body of the
  // second segment's first mdat, which the worker's budget cannot admit.
  private static final int BEHIND_A_HELD_STOP =
      IsoBoxes.ftyp().length
          + videoOnlyMoov().length
          + 3 * keyframeFragment(0).length
          + keyframeMoof(24_000).length
          + 8;

  private final RecordingSegmentSink sink = new RecordingSegmentSink();

  @ParameterizedTest(name = "{0}")
  @MethodSource("producersLackingARequiredArgument")
  @DisplayName("Should refuse to start a producer when it lacks a required argument")
  void shouldRefuseToStartAProducerWhenItLacksARequiredArgument(
      String argument, Producer.ProducerBuilder builder) {
    assertThatNullPointerException().isThrownBy(builder::start).withMessageContaining(argument);
  }

  // The builder's setters refuse null themselves, so each producer leaves its argument unset.
  static Stream<Arguments> producersLackingARequiredArgument() {
    return Stream.of(
        Arguments.of(
            "encodedFrameRate",
            producerThatMustNotLaunch()
                .videoDecision(VideoDecisionFixtures.encodeBuilder().build())
                .clock(MonotonicClock.system())),
        Arguments.of(
            "videoDecision",
            producerThatMustNotLaunch()
                .encodedFrameRate(Optional.<OutputFrameRate>empty())
                .clock(MonotonicClock.system())),
        Arguments.of(
            "paddedAudioEnd",
            producerThatMustNotLaunch()
                .encodedFrameRate(Optional.<OutputFrameRate>empty())
                .videoDecision(VideoDecisionFixtures.encodeBuilder().build())
                .clock(MonotonicClock.system())),
        Arguments.of(
            "clock",
            producerThatMustNotLaunch()
                .encodedFrameRate(Optional.<OutputFrameRate>empty())
                .videoDecision(VideoDecisionFixtures.encodeBuilder().build())
                .paddedAudioEnd(Optional.empty())));
  }

  private static Producer.ProducerBuilder producerThatMustNotLaunch() {
    return Producer.builder()
        .launcher((command, jobAttemptId) -> {
          throw new AssertionError("FFmpeg must not start");
        })
        .pipeline(new FfmpegPipeline.SingleProcess(List.of("ffmpeg")))
        .jobAttemptId(JOB_ATTEMPT_ID)
        .intervals(SegmentIntervals.onPlainGrid(6))
        .gracePeriod(Duration.ofSeconds(5))
        .stallTimeout(Duration.ofMinutes(1))
        .memoryBudget(SegmentMemoryBudget.forSlots(1))
        .pauses(new ProducerPauses())
        .sink(new RecordingSegmentSink());
  }

  static Stream<Recording> recordingsThatComplete() {
    return recordingsWhoseAudioArrivesInTime().filter(recording -> recording.failure().isEmpty());
  }

  // The producer fails the others before it delivers every segment that expected.json lists.
  static Stream<Recording> recordingsWhoseAudioArrivesInTime() {
    return recordings().filter(recording -> recording.lateAudioSamples().isEmpty());
  }

  static Stream<Recording> recordingsWhoseAudioArrivesLate() {
    return recordings().filter(recording -> !recording.lateAudioSamples().isEmpty());
  }

  static Stream<Recording> recordings() {
    return FfmpegRecordings.recordings().stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("recordings")
  @DisplayName(
      "Should deliver each media segment as one moof and one mdat when FFmpeg writes several"
          + " fragments for it")
  void shouldDeliverEachMediaSegmentAsOneMoofAndOneMdatWhenFfmpegWritesSeveralFragmentsForIt(
      Recording recording) {
    assertThat(recording.segments())
        .anySatisfy(segment -> assertThat(segment.fragmentCount()).isGreaterThan(1));

    deliverEverySegmentOf(recording);

    assertThat(mediaSegmentNames())
        .isNotEmpty()
        .allSatisfy(name ->
            assertThat(TopLevelBoxes.of(sink.contentOf(name)))
                .extracting(Box::type)
                .containsExactly("moof", "mdat"));
  }

  // worker_session.proto pins this layout: the server adds a copy's framing to its measured bytes.
  @ParameterizedTest(name = "{0}")
  @MethodSource("recordings")
  @DisplayName(
      "Should frame each media segment with 32 bytes, 64 bytes for each track and 16 bytes for each"
          + " sample when it rebuilds the media segments")
  void shouldFrameEachMediaSegmentWithFixedBytesPerSegmentTrackAndSampleWhenItRebuildsSegments(
      Recording recording) {
    deliverEverySegmentOf(recording);

    assertThat(mediaSegmentNames())
        .isNotEmpty()
        .allSatisfy(name -> assertPinnedSegmentLayout(sink.contentOf(name)));
  }

  private static void assertPinnedSegmentLayout(byte[] segment) {
    var boxes = TopLevelBoxes.of(segment);
    assertThat(boxes).extracting(Box::type).containsExactly("moof", "mdat");
    var moof = childrenOf(segment, boxes.getFirst());
    assertThat(moof.getFirst().type()).isEqualTo("mfhd");
    assertThat(moof.getFirst().size()).isEqualTo(16);
    var trafs = moof.subList(1, moof.size());
    assertThat(trafs).isNotEmpty().hasSizeLessThanOrEqualTo(2);
    var samples = 0L;
    for (var traf : trafs) {
      assertThat(traf.type()).isEqualTo("traf");
      var children = childrenOf(segment, traf);
      assertThat(children).extracting(Box::type).containsExactly("tfhd", "tfdt", "trun");
      var buffer = ByteBuffer.wrap(segment);
      assertThat(children.get(0).size()).isEqualTo(16);
      assertThat(buffer.getInt(children.get(0).start() + 8)).isEqualTo(0x02_0000);
      assertThat(children.get(1).size()).isEqualTo(20);
      assertThat(buffer.getInt(children.get(1).start() + 8)).isEqualTo(0x0100_0000);
      var trun = children.get(2);
      assertThat(buffer.getInt(trun.start() + 8)).isEqualTo(0x0100_0F01);
      var sampleCount = Integer.toUnsignedLong(buffer.getInt(trun.start() + 12));
      assertThat(trun.size()).isEqualTo(20 + 16 * sampleCount);
      samples += sampleCount;
    }

    var mediaData = boxes.get(1).size() - 8;
    assertThat(segment.length - mediaData).isEqualTo(32 + 64L * trafs.size() + 16 * samples);
  }

  private static List<Box> childrenOf(byte[] output, Box parent) {
    return TopLevelBoxes.of(Arrays.copyOfRange(output, parent.start() + 8, parent.end())).stream()
        .map(child -> new Box(parent.start() + 8 + child.start(), child.size(), child.type()))
        .toList();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("recordingsWhoseAudioArrivesInTime")
  @DisplayName("Should deliver FFmpeg's own samples when it rebuilds the media segments")
  void shouldDeliverFfmpegsOwnSamplesWhenItRebuildsTheMediaSegments(Recording recording) {
    deliverEverySegmentOf(recording);

    assertCarriesTheRecordedSamples(sink.acceptedBytes(), recording);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("recordings")
  @DisplayName(
      "Should deliver each audio sample in the media segment whose interval holds its start, apart"
          + " from segment zero's priming frame, when FFmpeg writes it in another segment's"
          + " fragment")
  void
      shouldDeliverEachAudioSampleInTheMediaSegmentWhoseIntervalHoldsItsStartApartFromSegmentZerosPrimingFrameWhenFfmpegWritesItInAnotherSegmentsFragment(
          Recording recording) {
    deliverEverySegmentOf(recording);

    assertThat(mediaSegmentNames())
        .isNotEmpty()
        .allSatisfy(name -> {
          var segment = mediaSegmentOf(sink, name);
          var periodTicks = recording.period() * segment.audioTrack().timescale();
          var interval = AudioInterval.ofDeliveredSegment(numberOf(name), periodTicks);

          assertThat(segment.samplesOf(segment.audioTrack()))
              .extracting(Sample::presentationTime)
              .allMatch(interval::holds, name + " starts every audio sample inside " + interval);
        });
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("recordings")
  @DisplayName(
      "Should deliver exactly once every audio sample FFmpeg writes inside a delivered segment's"
          + " interval before that segment was delivered when it rebuilds the media segments")
  void shouldDeliverEveryAudioSampleFfmpegWritesInTimeExactlyOnceWhenItRebuildsTheMediaSegments(
      Recording recording) {
    deliverEverySegmentOf(recording);

    var delivered = Mp4Samples.read(sink.acceptedBytes());
    assertThat(delivered.samplesOf(delivered.audioTrack()))
        .isNotEmpty()
        .containsExactlyElementsOf(audioSamplesOfTheDeliveredSegments(recording));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("recordings")
  @DisplayName(
      "Should number each media segment's movie fragment one past the segment's sequence number"
          + " when it rebuilds the media segments")
  void shouldNumberEachMediaSegmentsMovieFragmentOnePastItsSequenceNumberWhenItRebuildsTheSegments(
      Recording recording) {
    deliverEverySegmentOf(recording);

    assertThat(mediaSegmentNames())
        .isNotEmpty()
        .allSatisfy(name ->
            assertThat(mediaSegmentOf(sink, name).fragments())
                .extracting(MovieFragment::sequenceNumber)
                .containsExactly(numberOf(name) + 1L));
  }

  // An hvc1 record whose parameter set arrays are complete promises that no sample holds a
  // parameter set of those types (ISO/IEC 14496-15).
  @Test
  @DisplayName(
      "Should deliver no sample that repeats a parameter set of the complete hvc1 record when the"
          + " HEVC copy keeps every packet's bytes")
  void
      shouldDeliverNoSampleThatRepeatsAParameterSetOfTheCompleteRecordWhenTheCopyKeepsPacketBytes() {
    var deliveries = deliveredBy(recording("18-copy-hevc-keeping-packet-bytes.fmp4"));

    assertThat(completeArrayTypes(deliveries.contentOf("init.mp4")))
        .as("the parameter set arrays that the delivered hvc1 record declares complete")
        .containsExactlyInAnyOrder(HevcCopies.VPS, HevcCopies.SPS, HevcCopies.PPS);
    assertThat(deliveredVideoSamplesOf(deliveries))
        .as("delivered video samples")
        .isNotEmpty()
        .noneMatch(sample -> holdsParameterSet(sample.data()));
  }

  // The Annex B filter puts the record's VPS, SPS and PPS in front of every keyframe sample; this
  // copy shows that the parameter set reader above finds them when they are there.
  @Test
  @DisplayName(
      "Should deliver keyframe samples that repeat the hvc1 record's parameter sets when the HEVC"
          + " copy runs the Annex B filter")
  void
      shouldDeliverKeyframeSamplesThatRepeatTheRecordsParameterSetsWhenTheCopyRunsTheAnnexBFilter() {
    var deliveries = deliveredBy(recording("18-copy-hevc-annex-b.fmp4"));

    assertThat(deliveredVideoSamplesOf(deliveries))
        .filteredOn(Sample::isSync)
        .as("delivered keyframe samples")
        .isNotEmpty()
        .allMatch(keyframe -> holdsParameterSet(keyframe.data()));
  }

  // Stream copies of an MP4 source: FFmpeg writes the same packets at the same decode times in
  // both attempts, so only the producer could make a shared segment's bytes differ.
  @Test
  @DisplayName(
      "Should deliver the start-0 attempt's bytes for every media segment a stream-copy replacement"
          + " attempt delivers when both copy the same packets")
  void shouldDeliverTheStartZeroAttemptsBytesForEveryMediaSegmentWhenBothCopyTheSamePackets() {
    var startZero = deliveredBy(recording("07-copy-start0.fmp4"));
    var replacement = deliveredBy(recording("07-copy-seek30.fmp4"));

    assertThat(replacement.acceptedNames())
        .filteredOn(name -> name.startsWith("segment"))
        .isNotEmpty()
        .allSatisfy(name ->
            assertThat(replacement.contentOf(name)).as(name).isEqualTo(startZero.contentOf(name)));
  }

  // A stream copy writes the same video packets at the same decode times whatever its seek. A
  // replacement attempt that encodes its audio reads from one period early, so everything before
  // the keyframe at 30.030 s is preroll, including a first fragment that runs past a keyframe.
  @Test
  @DisplayName(
      "Should deliver the start-0 attempt's video samples for every media segment when a"
          + " stream-copy replacement attempt that encodes its audio reads from one period early")
  void
      shouldDeliverTheStartZeroAttemptsVideoSamplesWhenACopyReplacementEncodingItsAudioReadsFromOnePeriodEarly() {
    var startZero = deliveredBy(recording("16-copy-encode-audio.fmp4"));
    var replacement = deliveredBy(recording("16-copy-encode-audio-seek30.fmp4"));

    assertThat(videoSamplesOf(replacement, "segment5.m4s").getFirst().presentationTime())
        .isEqualTo(720_720);
    assertThat(replacement.acceptedNames())
        .filteredOn(name -> name.startsWith("segment"))
        .startsWith("segment5.m4s")
        .allSatisfy(name ->
            assertThat(videoSamplesOf(replacement, name))
                .as(name)
                .isEqualTo(videoSamplesOf(startZero, name)));
  }

  @ParameterizedTest(name = "{1} after {0}")
  @CsvSource({
    "05-copy-late-start.fmp4, 05-copy-late-start-seek12.fmp4",
    "07-copy-start0.fmp4, 07-copy-seek30.fmp4"
  })
  @DisplayName(
      "Should start a stream-copy replacement attempt's audio where the start-0 attempt's segment"
          + " ends when its first segment follows that segment")
  void
      shouldStartAStreamCopyReplacementAttemptsAudioWhereTheStartZeroAttemptsSegmentEndsWhenItsFirstSegmentFollowsThatSegment(
          String startZeroAttempt, String replacementAttempt) {
    var replacement = recording(replacementAttempt);
    var junction = replacement.startSequenceNumber();

    var before =
        audioSamplesOf(
            deliveredBy(recording(startZeroAttempt)), "segment" + (junction - 1) + ".m4s");
    var after = audioSamplesOf(deliveredBy(replacement), "segment" + junction + ".m4s");

    assertThat(after.getFirst().decodeTime()).isEqualTo(before.getLast().end());
  }

  @Test
  @DisplayName(
      "Should take how far the output reached once, and again only after it advances, when the"
          + " producer reads video inside a segment that has not closed")
  void shouldTakeHowFarTheOutputReachedOnceAndAgainOnlyAfterItAdvancesWhenTheSegmentIsOpen() {
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0).videoDuration(12_000).build(),
            TimedFragment.frameAt(12_000).videoDuration(12_000).build());
    var process =
        ScriptedProcess.builder().output(output.bytes()).pauseAfter(output.endOf(0)).build();

    var producer = producerOfOneSecondSegments(process).start();

    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(producer.takeAdvancedOutputEnd())
        .as("the first fragment's video sample ends at 0.5 s")
        .contains(Duration.ofMillis(500));
    assertThat(producer.takeAdvancedOutputEnd()).as("the output has not advanced").isEmpty();
    process.resume();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(producer.takeAdvancedOutputEnd())
        .as("the second fragment's video sample ends at 1 s")
        .contains(Duration.ofSeconds(1));
  }

  // 20 s of video and 23.5 s of audio, encoded: four audio-only fragments end the output.
  @Test
  @DisplayName(
      "Should take the end of the latest audio sample as how far the output reached when FFmpeg"
          + " writes audio alone after the video ends")
  void shouldTakeTheLatestAudioSampleEndAsHowFarTheOutputReachedWhenAudioOutlastsTheVideo() {
    var recording = recording("06-encode-audio-tail.fmp4");
    var output = bytesOf(recording.file());
    var beforeTheLastFragment = startOfTheLastFragment(output);
    var process =
        ScriptedProcess.builder().output(output).pauseAfter(beforeTheLastFragment).build();

    var producer = producerFor(process, recording).start();

    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(producer.takeAdvancedOutputEnd())
        .as("three audio-only fragments past the video's end at 20 s")
        .contains(Mp4Samples.read(Arrays.copyOf(output, beforeTheLastFragment)).latestSampleEnd());
    process.resume();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(producer.takeAdvancedOutputEnd())
        .as("the last audio-only fragment ends at the audio's end")
        .contains(Mp4Samples.read(output).latestSampleEnd());
  }

  @Test
  @DisplayName(
      "Should take nothing for how far the output reached when the producer has read no sample")
  void shouldTakeNothingForHowFarTheOutputReachedWhenTheProducerHasReadNoSample() {
    var initializationSegment = IsoBoxes.concat(IsoBoxes.ftyp(), IsoBoxes.videoAndAudioMoov());
    var output =
        IsoBoxes.concat(
            initializationSegment,
            TimedFragment.keyframeAt(0).videoDuration(12_000).build().bytes());
    var process =
        ScriptedProcess.builder().output(output).pauseAfter(initializationSegment.length).build();

    var producer = producerOfOneSecondSegments(process).start();

    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(producer.takeAdvancedOutputEnd()).isEmpty();
    process.resume();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT);
  }

  @Test
  @DisplayName(
      "Should hold a media segment until an audio sample at or after its end arrives when the audio"
          + " lags the keyframe that opens the next segment")
  void shouldHoldAMediaSegmentUntilAnAudioSampleAtOrAfterItsEndArrivesWhenTheAudioLags() {
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0).videoDuration(12_000).audioFrom(0, 12_000, 12_000).build(),
            TimedFragment.keyframeAt(24_000)
                .videoDuration(12_000)
                .audioFrom(24_000, 12_000, 9_600)
                .build(),
            TimedFragment.frameAt(36_000)
                .videoDuration(12_000)
                .audioFrom(45_600, 2_400, 48_000)
                .build());
    var process =
        ScriptedProcess.builder().output(output.bytes()).pauseAfter(output.endOf(1)).build();
    sink.holding(0);

    var producer = producerOfOneSecondSegments(process).start();

    // Closing segment 0 would keep the reader from reading on until the held initialization
    // segment returns.
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    sink.release();
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
    assertThat(audioDecodeTimesOf("segment0.m4s"))
        .containsExactly(0L, 12_000L, 24_000L, 36_000L, 45_600L);
    assertThat(audioDecodeTimesOf("segment1.m4s")).containsExactly(48_000L);
  }

  @Test
  @DisplayName(
      "Should hold a media segment until an audio sample at or after its end arrives when the"
          + " keyframe that opens the next segment carries no audio")
  void
      shouldHoldAMediaSegmentUntilAnAudioSampleAtOrAfterItsEndArrivesWhenTheKeyframeOpeningTheNextCarriesNoAudio() {
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0)
                .videoDuration(12_000)
                .audioFrom(0, 12_000, 12_000, 12_000, 10_000)
                .build(),
            TimedFragment.keyframeAt(24_000).videoDuration(12_000).build(),
            TimedFragment.frameAt(36_000)
                .videoDuration(12_000)
                .audioFrom(46_000, 2_000, 48_000)
                .build());
    var process = ScriptedProcess.builder().output(output.bytes()).build();

    var producer = producerOfOneSecondSegments(process).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
    assertThat(audioDecodeTimesOf("segment0.m4s"))
        .containsExactly(0L, 12_000L, 24_000L, 36_000L, 46_000L);
    assertThat(audioDecodeTimesOf("segment1.m4s")).containsExactly(48_000L);
  }

  @Test
  @DisplayName(
      "Should deliver the video samples before a keyframe inside a fragment in the segment that"
          + " keyframe closes and the rest in the segment it opens when both segments are delivered")
  void
      shouldDeliverTheVideoSamplesBeforeAKeyframeInsideAFragmentInTheSegmentItClosesAndTheRestInTheSegmentItOpens() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0).videoDuration(12_000).audioFrom(0, 24_000).build(),
            TimedFragment.frameAt(12_000)
                .videoDuration(12_000)
                .videoSampleCount(3)
                .keyframeInside(OptionalInt.of(1))
                .audioFrom(24_000, 24_000, 24_000, 24_000)
                .build(),
            TimedFragment.keyframeAt(48_000).audioFrom(96_000, 48_000).build());
    var process = ScriptedProcess.builder().output(output.bytes()).build();

    var producer = producerOfOneSecondSegments(process).memoryBudget(workerBudget).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames())
        .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s", "segment2.m4s");
    assertThat(videoDecodeTimesOf("segment0.m4s")).containsExactly(0L, 12_000L);
    assertThat(videoDecodeTimesOf("segment1.m4s")).containsExactly(24_000L, 36_000L);
    assertThat(videoDecodeTimesOf("segment2.m4s")).containsExactly(48_000L);
    assertThat(audioDecodeTimesOf("segment0.m4s")).containsExactly(0L, 24_000L);
    assertThat(audioDecodeTimesOf("segment1.m4s")).containsExactly(48_000L, 72_000L);
    assertReleasesEveryReservedByte(workerBudget);
  }

  @Test
  @DisplayName(
      "Should deliver a media segment after the audio's end once the video runs a second past its"
          + " end when the audio ends before the video")
  void shouldDeliverAMediaSegmentAfterTheAudiosEndOnceTheVideoRunsASecondPastItsEnd() {
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0).audioFrom(0, 12_000, 12_000).build(),
            TimedFragment.keyframeAt(24_000).build(),
            TimedFragment.keyframeAt(48_000).build(),
            TimedFragment.keyframeAt(72_000).build());
    var process =
        ScriptedProcess.builder().output(output.bytes()).pauseAfter(output.endOf(2)).build();

    var producer = producerOfOneSecondSegments(process).start();

    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    awaiting()
        .untilAsserted(() ->
            assertThat(sink.acceptedNames())
                .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s"));
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames())
        .containsExactly(
            "init.mp4", "segment0.m4s", "segment1.m4s", "segment2.m4s", "segment3.m4s");
    assertThat(audioDecodeTimesOf("segment0.m4s")).containsExactly(0L, 12_000L);
  }

  // A stream copy at one frame per second with B-frames: FFmpeg writes each audio sample beside the
  // video whose decode time runs seconds ahead of it.
  @Test
  @DisplayName(
      "Should deliver every audio sample in its media segment when the video's decode time runs"
          + " more than a second ahead of the audio that arrives beside it")
  void
      shouldDeliverEveryAudioSampleInItsMediaSegmentWhenTheVideosDecodeTimeRunsMoreThanASecondAhead() {
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0).audioFrom(0, 12_000).build(),
            TimedFragment.keyframeAt(24_000).audioFrom(12_000, 12_000).build(),
            TimedFragment.keyframeAt(48_000).audioFrom(24_000, 12_000).build(),
            TimedFragment.keyframeAt(72_000).audioFrom(36_000, 12_000).build(),
            TimedFragment.keyframeAt(96_000).audioFrom(48_000, 12_000).build());
    var process = ScriptedProcess.builder().output(output.bytes()).build();

    var producer = producerOfOneSecondSegments(process).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(audioDecodeTimesOf("segment0.m4s")).containsExactly(0L, 12_000L, 24_000L, 36_000L);
    assertThat(audioDecodeTimesOf("segment1.m4s")).containsExactly(48_000L);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "17-copy-audio-ends-long-before-video.fmp4",
        "17-encode-audio-ends-long-before-video.fmp4"
      })
  @DisplayName(
      "Should deliver each media segment after the audio's end while FFmpeg's output continues when"
          + " the audio ends long before the video")
  void shouldDeliverEachMediaSegmentAfterTheAudiosEndWhileFfmpegsOutputContinues(String file) {
    var recording = recording(file);
    // Inside segment 10's first fragment: the video has reached 60 s, a second past segment 8's end
    // and not yet past segment 9's, and the audio ended at 20 s.
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(file))
            .pauseAfter(offsetOfMediaSegment(recording, 10) + 10)
            .resumesOnQuit(true)
            .exitCode(255)
            .build();

    var producer = producerFor(process, recording).start();

    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    awaiting()
        .untilAsserted(() ->
            assertThat(sink.acceptedNames())
                .containsExactly(
                    "init.mp4",
                    "segment0.m4s",
                    "segment1.m4s",
                    "segment2.m4s",
                    "segment3.m4s",
                    "segment4.m4s",
                    "segment5.m4s",
                    "segment6.m4s",
                    "segment7.m4s",
                    "segment8.m4s"));
    producer.stop();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
  }

  @Test
  @DisplayName("Should finish and stop FFmpeg when the advertised end has been delivered")
  void shouldFinishAndStopFfmpegWhenTheAdvertisedEndHasBeenDelivered() {
    var recording = recording("06-encode-audio-tail.fmp4");
    var bytes = bytesOf(recording.file());
    var process =
        ScriptedProcess.builder()
            .output(bytes)
            .pauseAfter(bytes.length)
            .exitTiming(ExitTiming.AT_QUIT)
            .resumesOnQuit(true)
            .build();
    var producer = producerEndingAtTwelveSeconds(process, recording).start();

    try {
      assertThat(producer.outcome())
          .succeedsWithin(OUTCOME_LIMIT)
          .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
      assertThat(process.isAlive()).isFalse();
      assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
    } finally {
      producer.stop();
    }
  }

  @Test
  @DisplayName("Should wait for acceptance when the last advertised segment is still uploading")
  void shouldWaitForAcceptanceWhenTheLastAdvertisedSegmentIsStillUploading() {
    var recording = recording("06-encode-audio-tail.fmp4");
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(recording.file()))
            .exitTiming(ExitTiming.AT_QUIT)
            .build();
    sink.holding(2);
    var producer = producerEndingAtTwelveSeconds(process, recording).start();

    try {
      sink.awaitHeldDelivery();
      assertThat(producer.outcome()).isNotDone();
      assertThat(process.isAlive()).isTrue();
      sink.release();
      assertThat(producer.outcome())
          .succeedsWithin(OUTCOME_LIMIT)
          .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
      assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
      assertThat(process.isAlive()).isFalse();
    } finally {
      producer.stop();
    }
  }

  @Test
  @DisplayName("Should fail delivery when the last advertised segment is refused")
  void shouldFailDeliveryWhenTheLastAdvertisedSegmentIsRefused() {
    var recording = recording("06-encode-audio-tail.fmp4");
    var process = ScriptedProcess.builder().output(bytesOf(recording.file())).build();
    sink.refusing(2);
    var producer = producerEndingAtTwelveSeconds(process, recording).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.SEGMENT_NOT_ACCEPTED);
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
    assertThat(process.isAlive()).isFalse();
  }

  @Test
  @DisplayName("Should settle only the stop when stopped during the last advertised segment upload")
  void shouldSettleOnlyTheStopWhenStoppedDuringTheLastAdvertisedSegmentUpload() {
    var recording = recording("06-encode-audio-tail.fmp4");
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(recording.file()))
            .exitTiming(ExitTiming.AT_QUIT)
            .build();
    sink.holding(2);
    var producer = producerEndingAtTwelveSeconds(process, recording).start();
    sink.awaitHeldDelivery();

    producer.stop();

    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
    assertThat(sink.wasCancelled()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
    assertThat(process.isAlive()).isFalse();
  }

  // FFmpeg writes the framecrc records that its muxer holds as it exits, after a termination
  // request too. A forced end loses those records, so the records that remain do not show the
  // streams that the attempt read.
  @Test
  @DisplayName(
      "Should complete reporting nothing read from the source when FFmpeg outlives the grace period"
          + " after the advertised end")
  void shouldReportNothingReadWhenFfmpegOutlivesTheGracePeriodAfterTheAdvertisedEnd() {
    var recording = recording("06-encode-audio-tail.fmp4");
    var process =
        awaitingTheStopWithRecordsOfTheVideoAlone(recording).ignoresTermination(true).build();
    var producer =
        producerEndingAtTwelveSeconds(process, recording)
            .gracePeriod(Duration.ofMillis(200))
            .start();

    try {
      assertThat(producer.outcome())
          .succeedsWithin(OUTCOME_LIMIT)
          .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
      assertThat(process.wasDestroyedForcibly()).isTrue();
    } finally {
      producer.stop();
    }
  }

  @Test
  @DisplayName(
      "Should fail the attempt as a stream without samples when FFmpeg exits at the stop at the"
          + " advertised end without a sample of the audio from the first segment's start")
  void shouldFailAsAStreamWithoutSamplesWhenFfmpegExitsAtTheStopWithoutAnAudioSample() {
    var recording = recording("06-encode-audio-tail.fmp4");
    var process = awaitingTheStopWithRecordsOfTheVideoAlone(recording).build();
    var producer = producerEndingAtTwelveSeconds(process, recording).start();

    try {
      assertThat(producer.outcome())
          .succeedsWithin(OUTCOME_LIMIT)
          .isEqualTo(
              new StreamsWithoutSamples(List.of(new StreamWithoutSamples(1, Duration.ZERO))));
    } finally {
      producer.stop();
    }
  }

  @Test
  @DisplayName(
      "Should complete and list the padded audio when FFmpeg exits at the stop at the advertised"
          + " end without a sample of the audio from the first segment's start")
  void shouldCompleteAndListThePaddedAudioWhenFfmpegExitsAtTheStopWithoutAnAudioSample() {
    var recording = recording("06-encode-audio-tail.fmp4");
    var process = awaitingTheStopWithRecordsOfTheVideoAlone(recording).build();
    var producer =
        producerEndingAtTwelveSeconds(process, recording)
            .paddedAudioEnd(Optional.of(Duration.ofSeconds(12)))
            .start();

    try {
      assertThat(producer.outcome())
          .succeedsWithin(OUTCOME_LIMIT)
          .isEqualTo(
              new Completed(
                  new SourceEnd(
                      List.of(),
                      Optional.empty(),
                      List.of(new StreamWithoutSamples(1, Duration.ZERO)))));
    } finally {
      producer.stop();
    }
  }

  // A child of FFmpeg that holds FFmpeg's error output keeps that output open after FFmpeg exits.
  // The worker may then not have read the last records of the framecrc.
  @Test
  @DisplayName(
      "Should complete reporting nothing read from the source when FFmpeg's error output stays open"
          + " after FFmpeg exits at the stop at the advertised end")
  void shouldReportNothingReadWhenTheErrorOutputStaysOpenAfterFfmpegExitsAtTheStop() {
    var recording = recording("06-encode-audio-tail.fmp4");
    var process =
        awaitingTheStopWithRecordsOfTheVideoAlone(recording).errorOutputOutlivesExit(true).build();

    var producer = producerEndingAtTwelveSeconds(process, recording).start();

    try {
      assertThat(producer.outcome())
          .succeedsWithin(OUTCOME_LIMIT)
          .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    } finally {
      process.destroyForcibly();
    }
  }

  // The job advertises one media segment more than FFmpeg writes. Without the framecrc, the worker
  // does not know whether a stream runs on, so the report must not say that the source ended
  // early.
  @Test
  @DisplayName(
      "Should complete reporting nothing read from the source when FFmpeg's error output stays open"
          + " after FFmpeg exits on its own before the advertised end")
  void shouldReportNothingReadWhenTheErrorOutputStaysOpenAfterFfmpegExitsBeforeTheAdvertisedEnd() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .errorOutputOutlivesExit(true)
            .build();

    var producer =
        producerFor(process, recording)
            .mediaSegmentCount(recording.startSequenceNumber() + recording.segments().size() + 1)
            .start();

    try {
      assertThat(producer.outcome())
          .succeedsWithin(OUTCOME_LIMIT)
          .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    } finally {
      process.destroyForcibly();
    }
  }

  // FFmpeg's log runs into the framecrc's one record of audio stream 10, so the record's digits
  // also
  // name stream 0. The worker cannot tell that stream 10 lacks a sample.
  @Test
  @DisplayName(
      "Should complete reporting nothing read from the source when FFmpeg exits at the stop at the"
          + " advertised end and a log line runs into a stream's one framecrc record")
  void shouldReportNothingReadWhenFfmpegExitsAtTheStopAndALogLineRunsIntoAStreamsOneRecord() {
    var recording = recording("06-encode-audio-tail.fmp4");
    var bytes = bytesOf(recording.file());
    var process =
        ScriptedProcess.builder()
            .output(bytes)
            .pauseAfter(bytes.length)
            .stderr(
                FramecrcFixtures.ELEVEN_STREAMS_WITHOUT_A_RECORD_OF_STREAM_10
                    + FramecrcFixtures.RECORD_OF_STREAM_10_AFTER_A_LOG_LINE)
            .build();

    var producer = producerEndingAtTwelveSeconds(process, recording).start();

    try {
      assertThat(producer.outcome())
          .succeedsWithin(OUTCOME_LIMIT)
          .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    } finally {
      producer.stop();
    }
  }

  // FFmpeg ignores the termination request, so the reader waits for FFmpeg's exit when the stop
  // arrives. The framecrc shows no audio sample, so the attempt would otherwise fail.
  @Test
  @DisplayName(
      "Should settle only the stop when stopped while the worker awaits FFmpeg's exit at the"
          + " advertised end")
  void shouldSettleOnlyTheStopWhenStoppedWhileTheWorkerAwaitsFfmpegsExitAtTheAdvertisedEnd() {
    var recording = recording("06-encode-audio-tail.fmp4");
    var process =
        awaitingTheStopWithRecordsOfTheVideoAlone(recording).ignoresTermination(true).build();
    var producer = producerEndingAtTwelveSeconds(process, recording).start();
    assertThat(process.exitAwaitedWithinABound()).succeedsWithin(OUTCOME_LIMIT);

    producer.requestStop();
    process.exit();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
  }

  // FFmpeg writes the whole recording and then runs until the worker stops it.
  private static ScriptedProcess.ScriptedProcessBuilder awaitingTheStopWithRecordsOfTheVideoAlone(
      Recording recording) {
    var bytes = bytesOf(recording.file());
    return ScriptedProcess.builder()
        .output(bytes)
        .pauseAfter(bytes.length)
        .stderr(FramecrcFixtures.VIDEO_AND_AUDIO_WITH_RECORDS_OF_THE_VIDEO_ALONE);
  }

  private Producer.ProducerBuilder producerEndingAtTwelveSeconds(
      ScriptedProcess process, Recording recording) {
    return producerFor(process, recording)
        .intervals(
            SegmentIntervals.onExactStarts(6, new ExactSegmentStarts(List.of(0L, 6L), 1, 1))
                .withAdvertisedEnd(Duration.ofSeconds(12)))
        .mediaSegmentCount(2);
  }

  // Recorded from one input: FFmpeg flushes an audio encoder only once the whole input has ended,
  // so the encoder's last frames of audio that ends long before the video arrive after their
  // segment was delivered.
  @ParameterizedTest(name = "{0}")
  @MethodSource("recordingsWhoseAudioArrivesLate")
  @DisplayName(
      "Should fail the attempt, after the segments it delivered, when the audio encoder's last"
          + " frames arrive after their segment was delivered")
  void shouldFailTheAttemptWhenTheAudioEncodersLastFramesArriveAfterTheirSegmentWasDelivered(
      Recording recording) {
    var outcome = deliverEverySegmentOf(recording);

    assertThat(outcome)
        .asInstanceOf(InstanceOfAssertFactories.type(Failed.class))
        .extracting(Failed::reason)
        .isEqualTo(ProducerFailure.AUDIO_ARRIVED_AFTER_ITS_SEGMENT);
    var everySegment = recording.segments().stream().map(SegmentSummary::number).toList();
    var delivered = mediaSegmentNames().stream().map(ProducerTest::numberOf).toList();
    assertThat(delivered)
        .as("the segments delivered before the first late sample arrived, its own among them")
        .contains(recording.lateAudioSamples().getFirst().segmentNumber())
        .hasSizeLessThan(everySegment.size())
        .isEqualTo(everySegment.subList(0, delivered.size()));
  }

  @Test
  @DisplayName(
      "Should deliver every media segment within the budget when segments after the audio's end"
          + " would outgrow it together")
  void shouldDeliverEveryMediaSegmentWithinTheBudgetWhenSegmentsAfterTheAudiosEndWouldOutgrowIt() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var seventyMebibytes = 70 * 1024 * 1024;
    // Held until the output ends, segments 1 to 3 and segment 4's fragment would take 280 MiB.
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0).audioFrom(0, 1024).build(),
            TimedFragment.keyframeAt(24_000).paddingBytes(seventyMebibytes).build(),
            TimedFragment.keyframeAt(48_000).paddingBytes(seventyMebibytes).build(),
            TimedFragment.keyframeAt(72_000).paddingBytes(seventyMebibytes).build(),
            TimedFragment.keyframeAt(96_000).paddingBytes(seventyMebibytes).build());
    var process = ScriptedProcess.builder().output(output.bytes()).build();

    var producer = producerOfOneSecondSegments(process).memoryBudget(workerBudget).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames())
        .containsExactly(
            "init.mp4",
            "segment0.m4s",
            "segment1.m4s",
            "segment2.m4s",
            "segment3.m4s",
            "segment4.m4s");
    assertReleasesEveryReservedByte(workerBudget);
  }

  @Test
  @DisplayName(
      "Should close a media segment at the keyframe that opens the next one when the movie has no"
          + " sound track")
  void shouldCloseAMediaSegmentAtTheKeyframeThatOpensTheNextOneWhenTheMovieHasNoSoundTrack() {
    var output =
        OneSecondSegments.of(
            videoOnlyMoov(),
            TimedFragment.keyframeAt(0).build(),
            TimedFragment.keyframeAt(24_000).build(),
            TimedFragment.keyframeAt(48_000).build());
    var process = ScriptedProcess.builder().output(output.bytes()).build();
    sink.holding(0);

    var producer = producerOfOneSecondSegments(process).start();

    // Segment 0 closes at the second fragment, and its delivery waits for the held initialization
    // segment, so the reader reads nothing further meanwhile.
    assertReaderStopsAt(process, output.endOf(1));
    sink.release();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames())
        .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s", "segment2.m4s");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("moviesWithoutTheSoundTrackOfAnAudioStream")
  @DisplayName(
      "Should fail the attempt as not an audio stream and deliver nothing when the movie lacks the"
          + " sound track that the job's named audio stream gives it")
  void
      shouldFailTheAttemptAsNotAnAudioStreamAndDeliverNothingWhenTheMovieLacksTheSoundTrackThatTheJobsNamedAudioStreamGivesIt(
          String description, byte[] moov) {
    var output =
        OneSecondSegments.of(
            moov, TimedFragment.keyframeAt(0).build(), TimedFragment.keyframeAt(24_000).build());
    var process = ScriptedProcess.builder().output(output.bytes()).build();

    var producer = producerOfOneSecondSegments(process).requiresSoundTrack(true).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.NOT_AN_AUDIO_STREAM);
    assertThat(sink.acceptedNames()).isEmpty();
  }

  // FFmpeg maps nothing for a named stream that the source lacks, and maps a named video stream as
  // a second video track.
  static Stream<Arguments> moviesWithoutTheSoundTrackOfAnAudioStream() {
    var secondVideoTrack = IsoBoxes.Track.video().trackId(3).build();
    return Stream.of(
        Arguments.of("no sound track", videoOnlyMoov()),
        Arguments.of(
            "a second video track",
            IsoBoxes.moov(IsoBoxes.Track.video().build(), secondVideoTrack)));
  }

  @Test
  @DisplayName("Should deliver a media segment still waiting for audio when the output ends")
  void shouldDeliverAMediaSegmentStillWaitingForAudioWhenTheOutputEnds() {
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0).audioFrom(0, 12_000, 12_000).build(),
            TimedFragment.keyframeAt(24_000).audioFrom(24_000, 12_000, 9_600).build());
    var process = ScriptedProcess.builder().output(output.bytes()).build();

    var producer = producerOfOneSecondSegments(process).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
    assertThat(audioDecodeTimesOf("segment0.m4s")).containsExactly(0L, 12_000L, 24_000L, 36_000L);
    assertThat(audioDecodeTimesOf("segment1.m4s")).isEmpty();
  }

  // The video runs a margin past segment 0's end before its last audio sample arrives.
  @Test
  @DisplayName(
      "Should fail the attempt, after the segments it delivered, when an audio sample arrives"
          + " after the segment whose interval holds its start was delivered")
  void shouldFailTheAttemptWhenAnAudioSampleArrivesAfterItsSegmentWasDelivered() {
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0).audioFrom(0, 12_000, 12_000).build(),
            TimedFragment.keyframeAt(24_000).build(),
            TimedFragment.keyframeAt(48_000).audioFrom(24_000, 12_000).build());
    var process = ScriptedProcess.builder().output(output.bytes()).build();

    var producer = producerOfOneSecondSegments(process).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.AUDIO_ARRIVED_AFTER_ITS_SEGMENT);
    assertThat(failure.detail()).contains("media segment 0");
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
    assertThat(audioDecodeTimesOf("segment0.m4s")).containsExactly(0L, 12_000L);
  }

  @Test
  @DisplayName(
      "Should fail the attempt as malformed output when an audio sample's presentation time runs"
          + " back into a segment that was delivered")
  void shouldFailTheAttemptAsMalformedOutputWhenAnAudioSampleRunsBackIntoADeliveredSegment() {
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0).audioFrom(0, 12_000, 12_000).build(),
            TimedFragment.keyframeAt(24_000).audioFrom(48_000, 12_000).build(),
            TimedFragment.frameAt(48_000).audioFrom(24_000, 12_000).build());
    var process = ScriptedProcess.builder().output(output.bytes()).build();

    var producer = producerOfOneSecondSegments(process).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.MALFORMED_OUTPUT);
    assertThat(failure.detail()).contains("PRESENTATION_TIME_REGRESSED");
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
  }

  @Test
  @DisplayName(
      "Should fail the attempt as malformed output when an audio sample's presentation time runs"
          + " back inside a segment still being assembled")
  void shouldFailTheAttemptAsMalformedOutputWhenAnAudioSampleRunsBackInsideAnOpenSegment() {
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0).audioFrom(12_000, 12_000).build(),
            TimedFragment.frameAt(24_000).audioFrom(0, 12_000).build(),
            TimedFragment.keyframeAt(48_000).audioFrom(48_000, 12_000).build());
    var process = ScriptedProcess.builder().output(output.bytes()).build();

    var producer = producerOfOneSecondSegments(process).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.MALFORMED_OUTPUT);
    assertThat(failure.detail()).contains("PRESENTATION_TIME_REGRESSED");
    assertThat(mediaSegmentNames()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("recordingsThatComplete")
  @DisplayName(
      "Should deliver the initialization segment and then each media segment in order when FFmpeg"
          + " exits cleanly")
  void shouldDeliverTheInitializationSegmentAndThenEachMediaSegmentInOrderWhenFfmpegExitsCleanly(
      Recording recording) {
    var process = ScriptedProcess.builder().output(bytesOf(recording.file())).build();

    var producer = producerFor(process, recording).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertDeliveredInOrder(recording);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "01-encode-cfr-seek30.fmp4",
        "09-svtav1-vfr-seek30.fmp4",
        "13-x265-cfr-seek30.fmp4"
      })
  @DisplayName(
      "Should deliver the first segment from its boundary with nothing discarded when an encoded"
          + " replacement attempt decodes from one period early")
  void
      shouldDeliverTheFirstSegmentFromItsBoundaryWithNothingDiscardedWhenAnEncodedReplacementAttemptDecodesFromOnePeriodEarly(
          String file) {
    var recording = recording(file);
    var process = ScriptedProcess.builder().output(bytesOf(file)).build();

    var producer = producerFor(process, recording).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(recording.discardedPreroll()).isEmpty();
    assertThat(sink.acceptedNames())
        .startsWith("init.mp4", "segment5.m4s")
        .doesNotContain("segment4.m4s");
    var delivered = Mp4Samples.read(sink.acceptedBytes());
    var video = delivered.videoTrack();
    var firstPicture =
        delivered.fragments().getFirst().samples().stream()
            .filter(sample -> sample.trackId() == video.trackId())
            .findFirst()
            .orElseThrow();
    // 30.030 s: frame 720, the first frame at or after 30 s on the 23.976 fps grid from zero.
    assertThat(video.timescale()).isEqualTo(24_000);
    assertThat(firstPicture.presentationTime()).isEqualTo(720_720);
    assertThat(firstPicture.isSync()).isTrue();
  }

  @Test
  @DisplayName("Should not complete the attempt when the last media segment awaits acceptance")
  void shouldNotCompleteTheAttemptWhenTheLastMediaSegmentAwaitsAcceptance() {
    var recording = recording(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    sink.holding(recording.segments().size());

    var producer = producerFor(process, recording).start();

    awaiting().until(sink::isHolding);
    assertThat(process.isAlive()).isFalse();
    assertThat(producer.outcome()).isNotDone();
    sink.release();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should assemble the next segment while one awaits acceptance and stop reading when that"
          + " segment closes")
  void shouldAssembleTheNextSegmentWhileOneAwaitsAcceptanceAndStopReadingWhenThatSegmentCloses() {
    var recording = recording(ENCODED_RECORDING);
    var recorded = bytesOf(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(recorded).build();
    sink.holding(1);
    var firstThirdSegmentFragment = offsetOfMediaSegment(recording, 2);
    var closingFragmentEnd = endOfFragmentAt(recorded, firstThirdSegmentFragment);

    var producer = producerFor(process, recording).start();

    assertReaderStopsAt(process, closingFragmentEnd);
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
    sink.release();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertDeliveredInOrder(recording);
  }

  @Test
  @DisplayName(
      "Should leave the wait for an earlier segment's acceptance out of a media segment's"
          + " production time")
  void shouldLeaveTheWaitForAnEarlierSegmentsAcceptanceOutOfAMediaSegmentsProductionTime() {
    var recording = recording(ENCODED_RECORDING);
    var recorded = bytesOf(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(recorded).build();
    var clock = new SteppedClock();
    sink.holding(1);
    var closingFragmentEnd = endOfFragmentAt(recorded, offsetOfMediaSegment(recording, 2));

    var producer = producerFor(process, recording).clock(clock).start();

    assertReaderStopsAt(process, closingFragmentEnd);
    awaiting().until(() -> process.reader().map(Thread::getState).orElseThrow() == State.WAITING);
    clock.advance(Duration.ofSeconds(10));
    sink.release();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.mediaTimings())
        .hasSize(recording.segments().size())
        .extracting(ProductionTiming::productionTime)
        .containsOnly(Duration.ZERO);
  }

  @Test
  @DisplayName(
      "Should leave the wait for FFmpeg's exit out of the last media segment's production time"
          + " when FFmpeg exits after its output ends")
  void
      shouldLeaveTheWaitForFfmpegsExitOutOfTheLastMediaSegmentsProductionTimeWhenFfmpegExitsAfterItsOutputEnds() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var clock = new SteppedClock();
    var producer = producerFor(process, recording).clock(clock).start();
    assertThat(process.exitAwaitedWithinABound()).succeedsWithin(OUTCOME_LIMIT);

    clock.advance(Duration.ofSeconds(3));
    process.exit();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.mediaTimings())
        .hasSize(recording.segments().size())
        .extracting(ProductionTiming::productionTime)
        .containsOnly(Duration.ZERO);
  }

  @Test
  @DisplayName(
      "Should leave the time the worker pauses FFmpeg for a seek out of a media segment's"
          + " production time")
  void shouldLeaveTheTimeTheWorkerPausesFfmpegForASeekOutOfAMediaSegmentsProductionTime() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(offsetOfMediaSegment(recording, 0))
            .build();
    var clock = new SteppedClock();
    var producer = producerFor(process, recording).clock(clock).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);

    producer.pauseFfmpeg();
    var pausedBySignal = process.isPausedBySignal();
    clock.advance(Duration.ofSeconds(5));
    producer.resumeFfmpeg();
    clock.advance(Duration.ofSeconds(2));
    process.resume();

    assertThat(pausedBySignal).isTrue();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.mediaTimings())
        .extracting(ProductionTiming::productionTime)
        .startsWith(Duration.ofSeconds(2))
        .containsOnly(Duration.ofSeconds(2), Duration.ZERO);
    assertThat(process.isPausedBySignal()).isFalse();
  }

  @Test
  @DisplayName(
      "Should keep timing a media segment's production when the worker pauses FFmpeg and no"
          + " process stops")
  void shouldKeepTimingAMediaSegmentsProductionWhenTheWorkerPausesFfmpegAndNoProcessStops() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(offsetOfMediaSegment(recording, 0))
            .keepsRunningWhenPaused(true)
            .build();
    var clock = new SteppedClock();
    var producer = producerFor(process, recording).clock(clock).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);

    var paused = producer.pauseFfmpeg();
    clock.advance(Duration.ofSeconds(5));
    producer.resumeFfmpeg();
    clock.advance(Duration.ofSeconds(2));
    process.resume();

    assertThat(paused).isFalse();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.mediaTimings())
        .extracting(ProductionTiming::productionTime)
        .startsWith(Duration.ofSeconds(7));
  }

  @Test
  @DisplayName("Should not fail the attempt as an encoder stall while the worker pauses FFmpeg")
  void shouldNotFailTheAttemptAsAnEncoderStallWhileTheWorkerPausesFfmpeg() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    var producer = producerFor(process, recording).stallTimeout(Duration.ofMillis(100)).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);

    producer.pauseFfmpeg();

    await()
        .during(Duration.ofMillis(500))
        .atMost(OUTCOME_LIMIT)
        .until(() -> !producer.outcome().isDone() && !process.wasTerminated());
    producer.resumeFfmpeg();
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should count neither a pause nor a stopped producer when the worker pauses FFmpeg again"
          + " during its rest after a resume")
  void shouldCountNeitherAPauseNorAStoppedProducerWhenTheWorkerPausesFfmpegAgainDuringItsRest() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    var clock = new SteppedClock();
    var pauses = new ProducerPauses();
    var producer = producerFor(process, recording).clock(clock).pauses(pauses).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(producer.pauseFfmpeg()).isTrue();
    clock.advance(Duration.ofSeconds(2));
    producer.resumeFfmpeg();
    clock.advance(Duration.ofSeconds(1));

    var pausedDuringTheRest = producer.pauseFfmpeg();

    assertThat(pausedDuringTheRest).isFalse();
    assertThat(pauses.seekPauses()).isOne();
    assertThat(pauses.seekResumes()).isOne();
    assertThat(pauses.stoppedProducers()).isZero();
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should leave FFmpeg running when the worker pauses it again before it delivers another media"
          + " segment, and pause it once it has")
  void shouldLeaveFfmpegRunningWhenTheWorkerPausesItAgainBeforeItDeliversAnotherMediaSegment() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideMediaSegment(recording, 3))
            .build();
    var clock = new SteppedClock();
    sink.holding(1);
    var producer = producerFor(process, recording).clock(clock).start();
    awaiting().until(sink::isHolding);
    assertThat(producer.pauseFfmpeg()).isTrue();
    clock.advance(Duration.ofSeconds(2));
    producer.resumeFfmpeg();
    clock.advance(Duration.ofSeconds(5));

    var pausedBeforeADelivery = producer.pauseFfmpeg();

    assertThat(pausedBeforeADelivery).isFalse();
    assertThat(process.isPausedBySignal()).isFalse();
    sink.release();
    awaiting().until(producer::pauseFfmpeg);
    assertThat(process.isPausedBySignal()).isTrue();
    producer.resumeFfmpeg();
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should leave FFmpeg running when the worker pauses it again after only a delivery that began"
          + " before its resume")
  void
      shouldLeaveFfmpegRunningWhenTheWorkerPausesItAgainAfterOnlyADeliveryThatBeganBeforeItsResume() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideMediaSegment(recording, 3))
            .build();
    var clock = new SteppedClock();
    sink.holding(2);
    var producer = producerFor(process, recording).clock(clock).start();
    awaiting().until(sink::isHolding);
    assertThat(producer.pauseFfmpeg()).isTrue();
    clock.advance(Duration.ofSeconds(5));
    producer.resumeFfmpeg();
    clock.advance(Duration.ofSeconds(5));

    sink.release();

    awaiting().until(() -> sink.returnedNames().size() == 3);
    await()
        .during(Duration.ofMillis(300))
        .atMost(OUTCOME_LIMIT)
        .until(() -> !producer.pauseFfmpeg() && !process.isPausedBySignal());
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should tell the sink of each delivered segment before the next delivery starts when it"
          + " delivers a recording")
  void shouldTellTheSinkOfEachDeliveredSegmentBeforeTheNextDeliveryStartsWhenItDelivers() {
    var recording = recording(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    var listening = new ListeningSink(sink, _ -> {});

    var producer = producerFor(process, recording).sink(listening).start();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(listening.calls())
        .isNotEmpty()
        .isEqualTo(
            sink.acceptedNames().stream()
                .flatMap(name -> Stream.of("deliver " + name, "delivered " + name))
                .toList());
  }

  @Test
  @DisplayName(
      "Should pause FFmpeg when the sink pauses it as it hears of the first media segment after a"
          + " resume")
  void shouldPauseFfmpegWhenTheSinkPausesItAsItHearsOfTheFirstMediaSegmentAfterAResume() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideMediaSegment(recording, 3))
            .build();
    var pausing = new AtomicReference<Producer>();
    var paused = new CompletableFuture<String>();
    var listening =
        new ListeningSink(
            sink.holding(1),
            segment -> {
              var attempt = pausing.get();
              if (attempt != null && attempt.pauseFfmpeg()) {
                paused.complete(segment.name());
              }
            });
    var producer =
        producerFor(process, recording).clock(new SteppedClock()).sink(listening).start();
    sink.awaitHeldDelivery();
    assertThat(producer.pauseFfmpeg()).isTrue();
    producer.resumeFfmpeg();
    pausing.set(producer);

    sink.release();

    assertThat(paused).succeedsWithin(OUTCOME_LIMIT).isEqualTo(sink.startedNames().get(2));
    assertThat(process.isPausedBySignal()).isTrue();
    producer.stop();
  }

  @Test
  @DisplayName(
      "Should leave FFmpeg running when the worker pauses it again before it has run for as long as"
          + " it was paused, and pause it once it has")
  void shouldLeaveFfmpegRunningWhenTheWorkerPausesItAgainBeforeItHasRunForAsLongAsItWasPaused() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideMediaSegment(recording, 4))
            .build();
    var clock = new SteppedClock();
    sink.holding(1);
    var producer = producerFor(process, recording).clock(clock).start();
    awaiting().until(sink::isHolding);
    assertThat(producer.pauseFfmpeg()).isTrue();
    clock.advance(Duration.ofSeconds(5));
    producer.resumeFfmpeg();
    sink.release();
    // The sink starts the third media segment only after the producer took the second one back,
    // the first that began after the resume.
    awaiting().until(() -> sink.startedNames().size() == 4);
    clock.advance(Duration.ofSeconds(4));

    var pausedWithinItsRest = producer.pauseFfmpeg();

    assertThat(pausedWithinItsRest).isFalse();
    assertThat(process.isPausedBySignal()).isFalse();
    clock.advance(Duration.ofSeconds(1));
    assertThat(producer.pauseFfmpeg()).isTrue();
    assertThat(process.isPausedBySignal()).isTrue();
    producer.resumeFfmpeg();
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName("Should not fail the attempt as an encoder stall while the worker holds FFmpeg back")
  void shouldNotFailTheAttemptAsAnEncoderStallWhileTheWorkerHoldsFfmpegBack() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    var producer = producerFor(process, recording).stallTimeout(Duration.ofMillis(100)).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);

    assertThat(producer.holdBackFfmpeg()).isTrue();

    await()
        .during(Duration.ofMillis(500))
        .atMost(OUTCOME_LIMIT)
        .until(() -> !producer.outcome().isDone() && process.isPausedBySignal());
    producer.releaseHeldFfmpeg();
    assertThat(process.isPausedBySignal()).isFalse();
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should stop counting a held producer as stopped when its FFmpeg exits while the sink holds a"
          + " segment")
  void shouldStopCountingAHeldProducerAsStoppedWhenItsFfmpegExitsWhileTheSinkHoldsASegment() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    var pauses = new ProducerPauses();
    sink.holding(1);
    var producer = producerFor(process, recording).pauses(pauses).start();
    awaiting().until(sink::isHolding);
    assertThat(producer.holdBackFfmpeg()).isTrue();
    assertThat(pauses.stoppedProducers()).isOne();

    process.exit();

    awaiting().until(() -> pauses.stoppedProducers() == 0);
    producer.releaseHeldFfmpeg();
    assertThat(pauses.stoppedProducers()).isZero();
    sink.release();
    process.resume();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT);
  }

  @Test
  @DisplayName(
      "Should pause FFmpeg for a seek right after the worker releases a hold-back, with no rest"
          + " after the hold")
  void shouldPauseFfmpegForASeekRightAfterTheWorkerReleasesAHoldBack() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    var clock = new SteppedClock();
    var producer = producerFor(process, recording).clock(clock).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(producer.holdBackFfmpeg()).isTrue();
    clock.advance(Duration.ofSeconds(30));
    producer.releaseHeldFfmpeg();

    var pausedForASeek = producer.pauseFfmpeg();

    assertThat(pausedForASeek).isTrue();
    assertThat(process.isPausedBySignal()).isTrue();
    producer.resumeFfmpeg();
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should keep FFmpeg stopped until both a seek's pause and a hold-back that overlap it end")
  void shouldKeepFfmpegStoppedUntilBothASeeksPauseAndAHoldBackThatOverlapItEnd() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    var producer = producerFor(process, recording).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(producer.pauseFfmpeg()).isTrue();
    assertThat(producer.holdBackFfmpeg()).isTrue();

    producer.resumeFfmpeg();
    var stoppedWhileHeld = process.isPausedBySignal();
    var pausedAgainWhileHeld = producer.pauseFfmpeg();
    producer.releaseHeldFfmpeg();

    assertThat(stoppedWhileHeld).isTrue();
    assertThat(pausedAgainWhileHeld).as("a seek's pause that ended owes its run first").isFalse();
    assertThat(process.isPausedBySignal()).isFalse();
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should keep FFmpeg stopped for a seek's pause that arrives during a hold-back until that"
          + " pause ends, when the hold-back ends first")
  void shouldKeepFfmpegStoppedForASeeksPauseThatArrivesDuringAHoldBackUntilThatPauseEnds() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    var producer = producerFor(process, recording).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(producer.holdBackFfmpeg()).isTrue();

    var pausedForASeek = producer.pauseFfmpeg();
    producer.releaseHeldFfmpeg();
    var stoppedAfterTheHold = process.isPausedBySignal();
    producer.resumeFfmpeg();

    assertThat(pausedForASeek).isTrue();
    assertThat(stoppedAfterTheHold).isTrue();
    assertThat(process.isPausedBySignal()).isFalse();
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should count no held time toward the run that a seek's pause owes when a hold-back stops"
          + " FFmpeg within that run")
  void shouldCountNoHeldTimeTowardTheRunThatASeeksPauseOwesWhenAHoldBackStopsFfmpegWithinIt() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideMediaSegment(recording, 4))
            .build();
    var clock = new SteppedClock();
    sink.holding(1);
    var producer = producerFor(process, recording).clock(clock).start();
    awaiting().until(sink::isHolding);
    assertThat(producer.pauseFfmpeg()).isTrue();
    clock.advance(Duration.ofSeconds(5));
    producer.resumeFfmpeg();
    sink.release();
    awaiting().until(() -> sink.startedNames().size() == 4);
    clock.advance(Duration.ofSeconds(1));
    assertThat(producer.holdBackFfmpeg()).isTrue();
    clock.advance(Duration.ofSeconds(30));
    producer.releaseHeldFfmpeg();
    clock.advance(Duration.ofSeconds(3));

    var pausedWithinItsRun = producer.pauseFfmpeg();

    assertThat(pausedWithinItsRun).as("4 s of the 5 s run remained at the hold").isFalse();
    clock.advance(Duration.ofSeconds(1));
    assertThat(producer.pauseFfmpeg()).isTrue();
    producer.resumeFfmpeg();
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should start the run that a seek's pause owes only once FFmpeg runs again, when that pause"
          + " ends during a hold-back")
  void
      shouldStartTheRunThatASeeksPauseOwesOnlyOnceFfmpegRunsAgainWhenThatPauseEndsDuringAHoldBack() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideMediaSegment(recording, 4))
            .build();
    var clock = new SteppedClock();
    sink.holding(1);
    var producer = producerFor(process, recording).clock(clock).start();
    awaiting().until(sink::isHolding);
    assertThat(producer.pauseFfmpeg()).isTrue();
    assertThat(producer.holdBackFfmpeg()).isTrue();
    clock.advance(Duration.ofSeconds(5));
    producer.resumeFfmpeg();
    clock.advance(Duration.ofSeconds(30));
    producer.releaseHeldFfmpeg();
    sink.release();
    awaiting().until(() -> sink.startedNames().size() == 4);
    clock.advance(Duration.ofSeconds(4));

    var pausedWithinItsRun = producer.pauseFfmpeg();

    assertThat(pausedWithinItsRun).as("FFmpeg has run 4 s of the 5 s it owes").isFalse();
    clock.advance(Duration.ofSeconds(1));
    assertThat(producer.pauseFfmpeg()).isTrue();
    producer.resumeFfmpeg();
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName("Should hold nothing back when the attempt has an outcome")
  void shouldHoldNothingBackWhenTheAttemptHasAnOutcome() {
    var recording = recording(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    var producer = producerFor(process, recording).start();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));

    var held = producer.holdBackFfmpeg();

    assertThat(held).isFalse();
    assertThat(process.isPausedBySignal()).isFalse();
  }

  @Test
  @DisplayName("Should leave FFmpeg running when the worker pauses an attempt that has an outcome")
  void shouldLeaveFfmpegRunningWhenTheWorkerPausesAnAttemptThatHasAnOutcome() {
    var recording = recording(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    var producer = producerFor(process, recording).start();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));

    producer.pauseFfmpeg();

    assertThat(process.isPausedBySignal()).isFalse();
  }

  @Test
  @DisplayName(
      "Should leave FFmpeg running when the worker holds it back after its output has ended and"
          + " before it has exited")
  void
      shouldLeaveFfmpegRunningWhenTheWorkerHoldsItBackAfterItsOutputHasEndedAndBeforeItHasExited() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var producer = producerFor(process, recording).start();
    assertThat(process.exitAwaitedWithinABound()).succeedsWithin(OUTCOME_LIMIT);

    var held = producer.holdBackFfmpeg();

    assertThat(held).isFalse();
    assertThat(process.isPausedBySignal()).isFalse();
    process.exit();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should time the first media segment from FFmpeg's start and each segment's media duration"
          + " from its video")
  void shouldTimeTheFirstMediaSegmentFromFfmpegsStartAndEachSegmentsMediaDurationFromItsVideo() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(offsetOfMediaSegment(recording, 0))
            .build();
    var clock = new SteppedClock();

    var producer = producerFor(process, recording).clock(clock).start();

    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    clock.advance(Duration.ofSeconds(5));
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    var timings = sink.mediaTimings();
    assertThat(timings)
        .extracting(ProductionTiming::productionTime)
        .startsWith(Duration.ofSeconds(5))
        .containsOnly(Duration.ofSeconds(5), Duration.ZERO);
    assertThat(timings.subList(0, timings.size() - 1))
        .extracting(timing -> timing.mediaDuration().toNanos() / 1e9)
        .allSatisfy(seconds ->
            assertThat(seconds)
                .as("A whole grid interval at the recording's frame rate")
                .isCloseTo(recording.period(), within(0.1)));
  }

  @Test
  @DisplayName("Should hold no more than two segment caps and block FFmpeg when the budget is full")
  void shouldHoldNoMoreThanTwoSegmentCapsAndBlockFfmpegWhenTheBudgetIsFull() {
    var process = ScriptedProcess.builder().output(nearlyCappedSegments()).build();
    sink.holding(1);

    var producer = producerOfOneSecondSegments(process).start();

    assertReaderStopsAt(process, NEARLY_CAPPED_BUDGET_STOP);
    assertThat((long) process.bytesTaken() - IsoBoxes.ftyp().length - videoOnlyMoov().length)
        .isLessThanOrEqualTo(2 * SERVER_SEGMENT_CAP_BYTES);
    sink.release();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames())
        .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s", "segment2.m4s");
  }

  @Test
  @DisplayName(
      "Should discard the rest of the output and let FFmpeg exit when stopped while the budget is"
          + " full")
  void shouldDiscardTheRestOfTheOutputAndLetFfmpegExitWhenStoppedWhileTheBudgetIsFull() {
    var process = ScriptedProcess.builder().output(nearlyCappedSegments()).build();
    sink.holding(1);
    var producer = producerOfOneSecondSegments(process).gracePeriod(Duration.ofMinutes(10)).start();
    awaiting().until(() -> process.bytesTaken() == NEARLY_CAPPED_BUDGET_STOP);

    producer.stop();

    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
    assertThat(process.hasReadToEndOfOutput()).isTrue();
    assertThat(process.wasDestroyedForcibly()).isFalse();
    assertThat(sink.wasCancelled()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @Test
  @DisplayName(
      "Should hold another attempt's reader only until a stopped attempt's cancelled delivery"
          + " returns when both share the worker's budget")
  void
      shouldHoldAnotherAttemptsReaderOnlyUntilAStoppedAttemptsCancelledDeliveryReturnsWhenBothShareTheWorkersBudget() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var stopped = stopHoldingItsCancelledDelivery(workerBudget);
    var nextProcess = ScriptedProcess.builder().output(nearlyCappedSegments()).build();

    var next = producerOfOneSecondSegments(nextProcess).memoryBudget(workerBudget).start();

    // The stop released the segment the stopped attempt was assembling, but not its cancelled
    // delivery.
    assertReaderStopsAt(nextProcess, BEHIND_A_HELD_STOP);
    stopped.sink().release();
    assertThat(next.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(stopped.process().isAlive()).isTrue();
    stopped.process().exit();
    assertThat(stopped.producer().outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
  }

  @Test
  @DisplayName(
      "Should admit a reader waiting for the worker's memory before a later attempt's reader whose"
          + " boxes would fit when both share the worker's budget")
  void
      shouldAdmitAReaderWaitingForTheWorkersMemoryBeforeALaterAttemptsReaderWhoseBoxesWouldFitWhenBothShareTheWorkersBudget() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var stopped = stopHoldingItsCancelledDelivery(workerBudget);
    var waitingProcess = ScriptedProcess.builder().output(nearlyCappedSegments()).build();
    var waiting = producerOfOneSecondSegments(waitingProcess).memoryBudget(workerBudget).start();
    assertReaderStopsAt(waitingProcess, BEHIND_A_HELD_STOP);
    var laterProcess = ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    var laterSink = new RecordingSegmentSink();

    var later =
        producerFor(laterProcess, recording(ENCODED_RECORDING))
            .sink(laterSink)
            .memoryBudget(workerBudget)
            .start();

    // The whole recording would fit in what the waiting reader leaves free, but the later reader
    // takes only its first box header until the waiting reader has its memory.
    assertReaderStopsAt(laterProcess, 8);
    stopped.sink().release();
    assertThat(waiting.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(later.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(laterSink.acceptedNames()).contains("init.mp4");
    stopped.process().exit();
    assertThat(stopped.producer().outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
  }

  @Test
  @DisplayName(
      "Should keep within the worker's budget and let every new attempt proceed when stops and"
          + " starts arrive in bursts")
  void
      shouldKeepWithinTheWorkersBudgetAndLetEveryNewAttemptProceedWhenStopsAndStartsArriveInBursts()
          throws InterruptedException {
    var output = nearlyCappedSegments();
    var layout = TopLevelBoxes.of(output);
    var workerBudget = SegmentMemoryBudget.forSlots(BURST_SLOTS);
    var capacity = BURST_SLOTS * 2 * SERVER_SEGMENT_CAP_BYTES;
    var attempts = new CopyOnWriteArrayList<BurstAttempt>();
    var highestCharge = new AtomicLong();

    try (var sampler = Executors.newSingleThreadScheduledExecutor()) {
      var sampling =
          sampler.scheduleAtFixedRate(
              () -> highestCharge.accumulateAndGet(chargedAtLeast(attempts, layout), Math::max),
              0,
              1,
              TimeUnit.MILLISECONDS);
      var running =
          startBurst(BurstStart.builder().output(output).budget(workerBudget).burst(0).build());
      attempts.addAll(running);
      awaitEachReaderAtItsBudget(running);
      for (var burst = 1; burst <= BURSTS; burst++) {
        var stopped = running;
        var next = BurstStart.builder().output(output).budget(workerBudget).burst(burst).build();
        running = stopAndStartTogether(stopped, () -> startBurst(next));
        attempts.addAll(running);

        awaitReadersWaiting(running);
        assertThat(chargedAtLeast(attempts, layout)).isLessThanOrEqualTo(capacity);
        assertThat(running)
            .as("a cancelled delivery still held keeps some new reader waiting for memory")
            .anySatisfy(attempt ->
                assertThat(attempt.process().bytesTaken()).isLessThan(NEARLY_CAPPED_BUDGET_STOP));
        stopped.forEach(attempt -> attempt.sink().release());
        awaitEachReaderAtItsBudget(running);
        assertThat(stopped).allSatisfy(attempt -> assertThat(attempt.process().isAlive()).isTrue());
        endStoppedAttempts(stopped);
        attempts.removeAll(stopped);
      }

      running.forEach(BurstAttempt::stop);
      running.forEach(attempt -> attempt.sink().release());
      endStoppedAttempts(running);
      assertThat(sampling.isDone()).as("the sampler never failed").isFalse();
    }

    assertThat(highestCharge.get()).isPositive().isLessThanOrEqualTo(capacity);
  }

  @Test
  @DisplayName(
      "Should start a media segment's delivery only once the worker's budget also holds the moof"
          + " it writes when another attempt's reservations leave room for the fragments alone")
  void
      shouldStartAMediaSegmentsDeliveryOnlyOnceTheWorkersBudgetAlsoHoldsTheMoofItWritesWhenOnlyTheFragmentsFit() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var output = OneKeyframePerSecond.of(3);
    var process = ScriptedProcess.builder().output(output.bytes()).build();
    var otherAttempts = output.leavingRoomForTheFirstTwoFragmentsIn(workerBudget);

    var producer = producerOfOneSecondSegments(process).memoryBudget(workerBudget).start();

    assertReaderStopsAt(process, output.endOf(1));
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
    workerBudget.release(otherAttempts);
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames())
        .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s", "segment2.m4s");
    assertReleasesEveryReservedByte(workerBudget);
  }

  @Test
  @DisplayName(
      "Should release every byte it reserved in the worker's budget when stopped while waiting for"
          + " that budget to hold the moof it writes")
  void
      shouldReleaseEveryByteItReservedInTheWorkersBudgetWhenStoppedWhileWaitingForItToHoldTheMoofItWrites() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var output = OneKeyframePerSecond.of(3);
    var process = ScriptedProcess.builder().output(output.bytes()).build();
    var otherAttempts = output.leavingRoomForTheFirstTwoFragmentsIn(workerBudget);
    var producer = producerOfOneSecondSegments(process).memoryBudget(workerBudget).start();
    assertReaderStopsAt(process, output.endOf(1));

    producer.stop();

    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
    workerBudget.release(otherAttempts);
    assertReleasesEveryReservedByte(workerBudget);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("recordings")
  @DisplayName(
      "Should release every byte it reserved in the worker's budget when the attempt settles")
  void shouldReleaseEveryByteItReservedInTheWorkersBudgetWhenTheAttemptSettles(
      Recording recording) {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var process = ScriptedProcess.builder().output(bytesOf(recording.file())).build();

    var producer = producerFor(process, recording).memoryBudget(workerBudget).start();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT);
    assertReleasesEveryReservedByte(workerBudget);
  }

  @Test
  @DisplayName(
      "Should free the segment it was assembling at the stop when a hung FFmpeg leaves the reader"
          + " waiting inside a fragment")
  void
      shouldFreeTheSegmentItWasAssemblingAtTheStopWhenAHungFfmpegLeavesTheReaderWaitingInsideAFragment() {
    // Segment 0's three 40 MiB fragments and the first MiB of the next fragment's mdat, after which
    // FFmpeg writes nothing more and ignores the quit.
    var hangOffset =
        IsoBoxes.ftyp().length
            + videoOnlyMoov().length
            + 3 * keyframeFragment(0).length
            + keyframeMoof(24_000).length
            + 8
            + 1024 * 1024;
    var process =
        ScriptedProcess.builder()
            .output(nearlyCappedSegments())
            .pauseAfter(hangOffset)
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var heldBeforeReading = liveHeapBytes();
    var producer = producerOfOneSecondSegments(process).gracePeriod(Duration.ofMinutes(10)).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(liveHeapBytes())
        .as("the reader holds three fragments and all of the next fragment's mdat")
        .isGreaterThan(heldBeforeReading + 150L * 1024 * 1024);

    producer.requestStop();

    await()
        .atMost(OUTCOME_LIMIT)
        .pollInterval(Duration.ofMillis(100))
        .until(() -> liveHeapBytes() <= heldBeforeReading + 2L * 1024 * 1024);
    assertThat(process.bytesTaken()).isEqualTo(hangOffset);
    assertThat(process.isAlive()).isTrue();
    process.resume();
    process.exit();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
  }

  @Test
  @DisplayName(
      "Should hold none of the discarded preroll against the budget when the preroll of a"
          + " replacement attempt outgrows the segment cap")
  void
      shouldHoldNoneOfTheDiscardedPrerollAgainstTheBudgetWhenThePrerollOfAReplacementAttemptOutgrowsTheSegmentCap() {
    // Four 40 MiB keyframe fragments in segment 0, which an attempt from segment 1 discards.
    var preroll =
        IsoBoxes.concat(
            keyframeFragment(0),
            keyframeFragment(6_000),
            keyframeFragment(12_000),
            keyframeFragment(18_000));
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(), videoOnlyMoov(), preroll, nearlyCappedFragmentsFrom(24_000));
    var process = ScriptedProcess.builder().output(output).build();
    sink.holding(1);

    var producer = producerOfOneSecondSegments(process).startSequenceNumber(1).start();

    var budgetStop = preroll.length + NEARLY_CAPPED_BUDGET_STOP;
    assertReaderStopsAt(process, budgetStop);
    sink.release();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames())
        .containsExactly("init.mp4", "segment1.m4s", "segment2.m4s", "segment3.m4s");
  }

  @Test
  @DisplayName(
      "Should deliver the last media segment and complete the attempt only once FFmpeg has exited"
          + " cleanly when the output has ended")
  void
      shouldDeliverTheLastMediaSegmentAndCompleteTheAttemptOnlyOnceFfmpegHasExitedCleanlyWhenTheOutputHasEnded() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();

    var producer = producerFor(process, recording).start();

    assertThat(process.exitAwaitedWithinABound()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(process.hasReadToEndOfOutput()).isTrue();
    assertThat(sink.startedNames()).containsExactlyElementsOf(allButTheLast(recording));
    assertThat(producer.outcome()).isNotDone();
    process.exit();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertDeliveredInOrder(recording);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = ExitTiming.class,
      names = {"AT_LAUNCH", "AT_END_OF_OUTPUT"})
  @DisplayName(
      "Should deliver every media segment when FFmpeg exits before or after its output ends")
  void shouldDeliverEveryMediaSegmentWhenFfmpegExitsBeforeOrAfterItsOutputEnds(
      ExitTiming exitTiming) {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).exitTiming(exitTiming).build();

    var producer = producerFor(process, recording).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertDeliveredInOrder(recording);
  }

  @Test
  @DisplayName("Should fail the attempt with FFmpeg's last error output when FFmpeg exits non-zero")
  void shouldFailTheAttemptWithFfmpegsLastErrorOutputWhenFfmpegExitsNonZero() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .exitCode(1)
            .stderr("frame=  264 fps=0.0 q=-1.0 size=N/A\nConversion failed!\n")
            .build();

    var producer = producerFor(process, recording).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.PROCESS_EXITED_WITH_ERROR);
    assertThat(failure.detail()).contains("exit code 1").endsWith("Conversion failed!");
  }

  @Test
  @DisplayName(
      "Should deliver no media segment that the end of the output leaves open when FFmpeg exits"
          + " non-zero after its output ends inside a media segment")
  void
      shouldDeliverNoMediaSegmentThatTheEndOfTheOutputLeavesOpenWhenFfmpegExitsNonZeroAfterItsOutputEndsInsideAMediaSegment() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(outputEndingInsideTheThirdMediaSegment(recording))
            .exitCode(KILLED_EXIT_CODE)
            .build();

    var producer = producerFor(process, recording).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.PROCESS_EXITED_WITH_ERROR);
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
  }

  @Test
  @DisplayName(
      "Should deliver the media segment that the end of the output leaves open when FFmpeg exits"
          + " cleanly after its output ends inside a media segment")
  void
      shouldDeliverTheMediaSegmentThatTheEndOfTheOutputLeavesOpenWhenFfmpegExitsCleanlyAfterItsOutputEndsInsideAMediaSegment() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder().output(outputEndingInsideTheThirdMediaSegment(recording)).build();

    var producer = producerFor(process, recording).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames())
        .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s", "segment2.m4s");
  }

  // Segment 1's keyframe arrives before any audio at or after segment 0's end, so the end of the
  // output finds segment 0 awaiting its audio and segment 1 open.
  @Test
  @DisplayName(
      "Should deliver no media segment that awaits its audio at the end of the output when FFmpeg"
          + " exits non-zero")
  void shouldDeliverNoMediaSegmentThatAwaitsItsAudioAtTheEndOfTheOutputWhenFfmpegExitsNonZero() {
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0).videoDuration(12_000).audioFrom(0, 12_000, 12_000).build(),
            TimedFragment.keyframeAt(24_000)
                .videoDuration(12_000)
                .audioFrom(24_000, 12_000, 9_600)
                .build());
    var process =
        ScriptedProcess.builder().output(output.bytes()).exitCode(KILLED_EXIT_CODE).build();

    var producer = producerOfOneSecondSegments(process).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.PROCESS_EXITED_WITH_ERROR);
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @Test
  @DisplayName("Should fail the attempt when the output ends inside a box and FFmpeg exits cleanly")
  void shouldFailTheAttemptWhenTheOutputEndsInsideABoxAndFfmpegExitsCleanly() {
    var recording = recording(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(truncated(bytesOf(ENCODED_RECORDING))).build();

    var producer = producerFor(process, recording).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.TRUNCATED_OUTPUT);
    assertThat(failure.detail()).contains("END_OF_FILE_IN_BOX_BODY");
    assertThat(sink.acceptedNames())
        .hasSize(recording.segments().size())
        .doesNotContain("segment10.m4s");
  }

  @Test
  @DisplayName(
      "Should report FFmpeg's exit when the output ends inside a box and FFmpeg exits non-zero")
  void shouldReportFfmpegsExitWhenTheOutputEndsInsideABoxAndFfmpegExitsNonZero() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(truncated(bytesOf(ENCODED_RECORDING)))
            .exitCode(234)
            .stderr("Error writing trailer of pipe:1: Broken pipe")
            .build();

    var producer = producerFor(process, recording).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.PROCESS_EXITED_WITH_ERROR);
    assertThat(failure.detail()).contains("exit code 234");
  }

  @Test
  @DisplayName("Should fail the attempt and end FFmpeg when a box exceeds the segment cap")
  void shouldFailTheAttemptAndEndFfmpegWhenABoxExceedsTheSegmentCap() {
    var recording = recording(ENCODED_RECORDING);
    var recorded = bytesOf(ENCODED_RECORDING);
    var output =
        IsoBoxes.concat(
            Arrays.copyOf(recorded, recording.initializationSegment().byteLength()),
            IsoBoxes.header(SERVER_SEGMENT_CAP_BYTES + 1, "moof"),
            new byte[64]);
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerFor(process, recording).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.SEGMENT_CAP_EXCEEDED);
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @Test
  @DisplayName(
      "Should fail the attempt and end FFmpeg when fragments under the segment cap add up to a"
          + " media segment over it")
  void shouldFailTheAttemptAndEndFfmpegWhenFragmentsUnderTheSegmentCapAddUpToAMediaSegmentOverIt() {
    var mediaDataBytes = Math.toIntExact(SERVER_SEGMENT_CAP_BYTES / 3 + 1);
    // The encoded recording's producer checks sample durations, so each video sample lasts a
    // frame at 24000/1001 frames per second.
    var oneFrameVideo = IsoBoxes.Track.video().defaultSampleDuration(1001).build();
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.moov(oneFrameVideo, IsoBoxes.Track.audio().build()),
            IsoBoxes.moof(
                IsoBoxes.videoTraf()
                    .baseMediaDecodeTime(0L)
                    .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
                    .build()),
            IsoBoxes.mdat(mediaDataBytes),
            IsoBoxes.moof(IsoBoxes.videoTraf().baseMediaDecodeTime(24_000L).build()),
            IsoBoxes.mdat(mediaDataBytes),
            IsoBoxes.moof(IsoBoxes.videoTraf().baseMediaDecodeTime(48_000L).build()),
            IsoBoxes.mdat(mediaDataBytes));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerFor(process, recording(ENCODED_RECORDING)).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.SEGMENT_CAP_EXCEEDED);
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @Test
  @DisplayName(
      "Should deliver the last media segment and release its memory when its last fragment also"
          + " carries audio past its interval and the segment's fragments fill most of the budget")
  void shouldDeliverTheLastMediaSegmentWhenItsLastFragmentAlsoCarriesAudioPastItsInterval() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    // Segment 0's two fragments hold 120 MiB, and audio of segment 1, which no keyframe opens,
    // 50 MiB more. The second fragment also carries an audio sample of segment 1: counted once
    // more for the delivery, its 100 MiB would not fit beside the 170 MiB the reader holds.
    var tailAudio = audioOnlyFragment(72_000, 50 * 1024 * 1024);
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0)
                .videoDuration(12_000)
                .audioFrom(0, 24_000)
                .paddingBytes(20 * 1024 * 1024)
                .build()
                .bytes(),
            TimedFragment.frameAt(12_000)
                .videoDuration(12_000)
                .audioFrom(24_000, 24_000, 24_000)
                .paddingBytes(100 * 1024 * 1024)
                .build()
                .bytes(),
            tailAudio);
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerOfOneSecondSegments(process).memoryBudget(workerBudget).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
    var segment = mediaSegmentOf(sink, "segment0.m4s");
    assertThat(segment.samplesOf(segment.audioTrack()))
        .extracting(Sample::presentationTime)
        .containsExactly(0L, 24_000L);
    assertReleasesEveryReservedByte(workerBudget);
  }

  @Test
  @DisplayName(
      "Should deliver the last media segment and release its memory when the audio after it fills"
          + " the producer's budget to within a byte")
  void shouldDeliverTheLastMediaSegmentWhenTheAudioAfterItFillsTheBudgetToWithinAByte() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var hundredMebibytes = 100 * 1024 * 1024;
    var keyframe =
        TimedFragment.keyframeAt(0)
            .videoDuration(12_000)
            .audioFrom(0, 24_000)
            .paddingBytes(hundredMebibytes)
            .build()
            .bytes();
    var frame = TimedFragment.frameAt(12_000).videoDuration(12_000).audioFrom(24_000, 24_000);
    var firstAfter = audioOnlyFragment(48_000, hundredMebibytes);
    var held =
        heldBytesOf(keyframe, 2)
            + heldBytesOf(frame.build().bytes(), 2)
            + heldBytesOf(firstAfter, 1)
            + heldBytesOf(audioOnlyFragment(72_000, 0), 1);
    // Segment 1's audio, which no keyframe opens, leaves one byte of the producer's budget, too
    // little for the header of segment 0's moof and mdat unless the dropped audio is released.
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.videoAndAudioMoov(),
            keyframe,
            frame.build().bytes(),
            firstAfter,
            audioOnlyFragment(72_000, Math.toIntExact(ONE_SLOT_CAPACITY - 1 - held)));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerOfOneSecondSegments(process).memoryBudget(workerBudget).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
    assertReleasesEveryReservedByte(workerBudget);
  }

  @Test
  @DisplayName(
      "Should keep a segment reserved in the worker's budget until its delivery ends when the unit"
          + " that passes the advertised end closes it")
  void shouldKeepASegmentReservedUntilItsDeliveryEndsWhenTheUnitThatPassesTheEndClosesIt() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var twentyMebibytes = 20 * 1024 * 1024;
    // The last fragment's two frames close segment 1, which holds a 20 MiB fragment, and run the
    // video past the end of 3 s.
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0).audioFrom(0, 24_000).build(),
            TimedFragment.keyframeAt(24_000)
                .audioFrom(48_000, 24_000)
                .paddingBytes(twentyMebibytes)
                .build(),
            TimedFragment.keyframeAt(48_000).videoSampleCount(2).build());
    var process = ScriptedProcess.builder().output(output.bytes()).build();
    sink.holding(2);

    var producer =
        producerOfOneSecondSegments(process)
            .intervals(SegmentIntervals.onPlainGrid(1).withAdvertisedEnd(Duration.ofSeconds(3)))
            .mediaSegmentCount(3)
            .memoryBudget(workerBudget)
            .start();

    sink.awaitHeldDelivery();
    assertThat(workerBudget.tryReserveAtOnce(ONE_SLOT_CAPACITY - twentyMebibytes + 1))
        .as("a byte of segment 1 in delivery")
        .isFalse();
    sink.release();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(sink.acceptedNames())
        .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s", "segment2.m4s");
    assertReleasesEveryReservedByte(workerBudget);
  }

  @Test
  @DisplayName(
      "Should keep charging a fragment that the last delivered segments still share when the"
          + " output ends while an earlier delivery is in flight")
  void shouldKeepChargingAFragmentTheLastSegmentsStillShareWhenTheOutputEndsDuringADelivery() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var initializationSegment = IsoBoxes.concat(IsoBoxes.ftyp(), IsoBoxes.videoAndAudioMoov());
    var first = TimedFragment.keyframeAt(0).videoDuration(12_000).audioFrom(0, 24_000).build();
    var second = TimedFragment.keyframeAt(24_000).videoDuration(12_000).build();
    // Segment 0's second audio sample arrives after the keyframe that opens segment 1, in a
    // fragment that segment 0 takes samples from and segment 1 holds but takes nothing from.
    var lateAudio = audioOnlyFragment(24_000, 1024 * 1024);
    var output = IsoBoxes.concat(initializationSegment, first.bytes(), second.bytes(), lateAudio);
    var held =
        initializationSegment.length
            + heldBytesOf(first.bytes(), 2)
            + heldBytesOf(second.bytes(), 1)
            + heldBytesOf(lateAudio, 1);
    var process = ScriptedProcess.builder().output(output).build();
    sink.holding(0);

    var producer = producerOfOneSecondSegments(process).memoryBudget(workerBudget).start();

    awaiting().until(() -> process.reader().map(Thread::getState).orElseThrow() == State.WAITING);
    assertThat(workerBudget.tryReserveAtOnce(ONE_SLOT_CAPACITY - held + 1))
        .as("a byte of what the attempt still holds")
        .isFalse();
    assertThat(workerBudget.tryReserveAtOnce(ONE_SLOT_CAPACITY - held))
        .as("all that the attempt does not hold")
        .isTrue();
    workerBudget.release(ONE_SLOT_CAPACITY - held);
    sink.release();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
    assertReleasesEveryReservedByte(workerBudget);
  }

  @Test
  @DisplayName(
      "Should neither charge nor keep a delivered segment's audio fragment when a later segment"
          + " awaiting its audio grouped that fragment")
  void
      shouldNeitherChargeNorKeepADeliveredSegmentsAudioFragmentWhenALaterSegmentAwaitingItsAudioGroupedThatFragment() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var output = LateAudioOfADeliveredSegment.build();
    var process =
        ScriptedProcess.builder().output(output.bytes()).pauseAfter(output.pauseOffset()).build();
    var heldBeforeReading = liveHeapBytes();

    var producer = producerOfOneSecondSegments(process).memoryBudget(workerBudget).start();

    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    awaiting().until(() -> workerBudget.tryReserveAtOnce(ONE_SLOT_CAPACITY - output.heldAtPause()));
    assertThat(workerBudget.tryReserveAtOnce(1))
        .as("a byte of the fragments segments 1 and 2 still take")
        .isFalse();
    workerBudget.release(ONE_SLOT_CAPACITY - output.heldAtPause());
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
    await()
        .alias("the delivered audio's fragment is freed")
        .atMost(OUTCOME_LIMIT)
        .pollInterval(Duration.ofMillis(100))
        .until(() ->
            liveHeapBytes() <= heldBeforeReading + LateAudioOfADeliveredSegment.PADDING_BYTES / 2);
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames())
        .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s", "segment2.m4s");
    assertReleasesEveryReservedByte(workerBudget);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ThreeSegmentsClosedTogether.class)
  @DisplayName(
      "Should free the fragments a delivered segment took samples from when later segments it"
          + " closed with are still to be delivered")
  void
      shouldFreeTheFragmentsADeliveredSegmentTookSamplesFromWhenLaterSegmentsItClosedWithAreStillToBeDelivered(
          ThreeSegmentsClosedTogether output) {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var process = ScriptedProcess.builder().output(output.bytes()).build();
    sink.holding(2);
    var heldBeforeReading = liveHeapBytes();

    var producer = producerOfOneSecondSegments(process).memoryBudget(workerBudget).start();

    awaiting().until(sink::isHolding);
    awaiting().until(() -> process.reader().map(Thread::getState).orElseThrow() == State.WAITING);
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
    await()
        .alias("the fragments segment 0 took samples from are freed")
        .atMost(OUTCOME_LIMIT)
        .pollInterval(Duration.ofMillis(100))
        .until(() ->
            liveHeapBytes() <= heldBeforeReading + ThreeSegmentsClosedTogether.PADDING_BYTES / 2);
    sink.release();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(sink.acceptedNames())
        .startsWith("init.mp4", "segment0.m4s", "segment1.m4s", "segment2.m4s");
    assertReleasesEveryReservedByte(workerBudget);
  }

  @Test
  @DisplayName(
      "Should fail the attempt with the segment cap and release its memory when segments awaiting"
          + " their audio leave the producer's budget no room for the next box")
  void
      shouldFailTheAttemptWithTheSegmentCapWhenSegmentsAwaitingTheirAudioLeaveTheBudgetNoRoomForTheNextBox() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var fiftyMebibytes = 50 * 1024 * 1024;
    // Segment 0's 100 MiB awaits audio at or after its end while the video stays within a second
    // of it, and segment 1's 100 MiB leave no room for its next 60 MiB fragment.
    var output =
        OneSecondSegments.of(
            IsoBoxes.videoAndAudioMoov(),
            TimedFragment.keyframeAt(0)
                .videoDuration(12_000)
                .audioFrom(0, 1024)
                .paddingBytes(fiftyMebibytes)
                .build(),
            TimedFragment.frameAt(12_000)
                .videoDuration(12_000)
                .paddingBytes(fiftyMebibytes)
                .build(),
            TimedFragment.keyframeAt(24_000)
                .videoDuration(6_000)
                .paddingBytes(fiftyMebibytes)
                .build(),
            TimedFragment.frameAt(30_000).videoDuration(6_000).paddingBytes(fiftyMebibytes).build(),
            TimedFragment.frameAt(36_000)
                .videoDuration(6_000)
                .paddingBytes(60 * 1024 * 1024)
                .build());
    var process = ScriptedProcess.builder().output(output.bytes()).build();

    var producer = producerOfOneSecondSegments(process).memoryBudget(workerBudget).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.SEGMENT_CAP_EXCEEDED);
    assertThat(failure.detail()).contains("no delivery in flight can free");
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
    assertReleasesEveryReservedByte(workerBudget);
  }

  @Test
  @DisplayName(
      "Should fail the attempt with the segment cap when a media segment rebuilt as one moof and"
          + " mdat outgrows the cap although its fragments fit")
  void
      shouldFailTheAttemptWithTheSegmentCapWhenAMediaSegmentRebuiltAsOneMoofAndMdatOutgrowsTheCap() {
    // Each sample of this size takes 4 bytes more in a fragment and 16 more in the rebuilt segment,
    // so two fragments of this many samples fit the cap and their rebuilt segment does not.
    var sampleSize = 200;
    var samplesPerFragment = Math.toIntExact(SERVER_SEGMENT_CAP_BYTES / (2 * (sampleSize + 10)));
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.moov(IsoBoxes.Track.video().build()),
            manySampleFragment(
                IsoBoxes.videoTraf()
                    .baseMediaDecodeTime(0L)
                    .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
                    .sampleCount(samplesPerFragment)
                    .sampleSize(sampleSize)),
            manySampleFragment(
                IsoBoxes.videoTraf()
                    .baseMediaDecodeTime(12_000L)
                    .firstSampleFlags(IsoBoxes.NON_SYNC_SAMPLE_FLAGS)
                    .sampleCount(samplesPerFragment)
                    .sampleSize(sampleSize)),
            keyframeFragment(24_000, 1));
    assertThat((long) output.length).isLessThan(SERVER_SEGMENT_CAP_BYTES);
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerOfOneSecondSegments(process).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.SEGMENT_CAP_EXCEEDED);
    assertThat(failure.detail()).contains("as one moof and mdat");
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @Test
  @DisplayName(
      "Should fail the attempt with the segment cap when a fragment holds more samples than a"
          + " media segment under the cap can describe")
  void
      shouldFailTheAttemptWithTheSegmentCapWhenAFragmentHoldsMoreSamplesThanAMediaSegmentCanDescribe() {
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.moov(IsoBoxes.Track.video().build()),
            manySampleFragment(
                0, Math.toIntExact(SERVER_SEGMENT_CAP_BYTES / 16 + 1), IsoBoxes.SYNC_SAMPLE_FLAGS));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerOfOneSecondSegments(process).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.SEGMENT_CAP_EXCEEDED);
    assertThat(failure.detail()).contains("samples needs more than the segment cap");
  }

  @Test
  @DisplayName(
      "Should fail the attempt with the segment cap when the producer's budget cannot hold a"
          + " fragment's samples beside its bytes although the fragment fits the cap")
  void shouldFailTheAttemptWithTheSegmentCapWhenTheProducersBudgetCannotHoldAFragmentsSamples() {
    // Each one-byte sample takes 5 bytes of the fragment besides the heap it takes once built.
    var samples = Math.toIntExact(ONE_SLOT_CAPACITY / (5 + HEAP_BYTES_PER_SAMPLE) + 1);
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.moov(IsoBoxes.Track.video().build()),
            manySampleFragment(0, samples, IsoBoxes.SYNC_SAMPLE_FLAGS),
            keyframeFragment(24_000, 1));
    assertThat((long) output.length).isLessThan(SERVER_SEGMENT_CAP_BYTES);
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerOfOneSecondSegments(process).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.SEGMENT_CAP_EXCEEDED);
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @Test
  @DisplayName(
      "Should build a fragment's samples only once the worker's budget also holds their heap when"
          + " another attempt's reservations leave room for the fragment's bytes alone")
  void
      shouldBuildAFragmentsSamplesOnlyOnceTheWorkersBudgetAlsoHoldsTheirHeapWhenOtherReservationsLeaveRoomForItsBytesAlone() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var samples = 1_000;
    var initializationSegment =
        IsoBoxes.concat(IsoBoxes.ftyp(), IsoBoxes.moov(IsoBoxes.Track.video().build()));
    var manySamples = manySampleFragment(0, samples, IsoBoxes.SYNC_SAMPLE_FLAGS);
    var output = IsoBoxes.concat(initializationSegment, manySamples, keyframeFragment(24_000, 1));
    var process = ScriptedProcess.builder().output(output).build();
    var otherAttempts =
        ONE_SLOT_CAPACITY
            - initializationSegment.length
            - manySamples.length
            - samples * HEAP_BYTES_PER_SAMPLE / 2;
    assertThat(workerBudget.tryReserveAtOnce(otherAttempts)).isTrue();

    var producer = producerOfOneSecondSegments(process).memoryBudget(workerBudget).start();

    assertReaderStopsAt(process, initializationSegment.length + manySamples.length);
    workerBudget.release(otherAttempts);
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
    assertReleasesEveryReservedByte(workerBudget);
  }

  @Test
  @DisplayName(
      "Should fail the attempt with the segment cap when the producer's budget cannot also hold the"
          + " moof it writes for a media segment")
  void shouldFailTheAttemptWithTheSegmentCapWhenTheProducersBudgetCannotAlsoHoldTheMoofItWrites() {
    // A segment 0 and a fragment that opens segment 1, each holding the cap with its sample's heap,
    // fill the budget exactly, so nothing is left for segment 0's new moof.
    var cappedFragmentPayload =
        Math.toIntExact(
            SERVER_SEGMENT_CAP_BYTES - keyframeMoof(0).length - 8 - HEAP_BYTES_PER_SAMPLE);
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            videoOnlyMoov(),
            keyframeFragment(0, cappedFragmentPayload),
            keyframeFragment(24_000, cappedFragmentPayload));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerOfOneSecondSegments(process).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.SEGMENT_CAP_EXCEEDED);
    assertThat(failure.detail()).contains("writing a media segment needs");
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("outputsThatCannotBeRebuilt")
  @DisplayName(
      "Should fail the attempt as malformed output when a media segment's samples cannot be"
          + " rebuilt as one moof and mdat")
  void shouldFailTheAttemptAsMalformedOutputWhenAMediaSegmentsSamplesCannotBeRebuilt(
      String description, byte[] output, String detail) {
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerOfOneSecondSegments(process).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.MALFORMED_OUTPUT);
    assertThat(failure.detail()).contains(detail);
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  static Stream<Arguments> outputsThatCannotBeRebuilt() {
    var videoOnly = videoOnlyMoov();
    return Stream.of(
        Arguments.of(
            "an audio presentation time beyond a signed 64-bit value in the video's timescale",
            IsoBoxes.concat(
                OneSecondSegments.of(
                        IsoBoxes.videoAndAudioMoov(),
                        TimedFragment.keyframeAt(0).audioFrom(0, 12_000).build())
                    .bytes(),
                IsoBoxes.moof(
                    IsoBoxes.videoTraf()
                        .baseMediaDecodeTime(24_000L)
                        .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
                        .sampleDurations(List.of(24_000))
                        .build(),
                    IsoBoxes.audioTraf()
                        .baseMediaDecodeTime(Long.MAX_VALUE / 4)
                        .decodeTimeVersion(1)
                        .sampleDurations(List.of(12_000))
                        .build()),
                IsoBoxes.mdat(2)),
            "overflows a signed 64-bit value in the video's timescale"),
        Arguments.of(
            "decode times that run backwards",
            IsoBoxes.concat(
                IsoBoxes.ftyp(),
                videoOnly,
                keyframeFragment(6_000, 1),
                IsoBoxes.moof(IsoBoxes.videoTraf().baseMediaDecodeTime(3_000L).build()),
                IsoBoxes.mdat(1),
                keyframeFragment(24_000, 1)),
            "decodes a sample at 3000 after one at 6000"),
        Arguments.of(
            "a composition offset beyond a signed 32-bit value",
            IsoBoxes.concat(
                IsoBoxes.ftyp(),
                videoOnly,
                keyframeFragment(0, 1),
                IsoBoxes.moof(
                    IsoBoxes.videoTraf()
                        .baseMediaDecodeTime(6_000L)
                        .compositionOffset(Integer.MIN_VALUE)
                        .build()),
                IsoBoxes.mdat(1),
                keyframeFragment(24_000, 1)),
            "offsets a sample's composition by 2147483648"),
        Arguments.of(
            "a decode time beyond a signed 64-bit value",
            IsoBoxes.concat(
                IsoBoxes.ftyp(),
                videoOnly,
                IsoBoxes.moof(
                    IsoBoxes.videoTraf()
                        .baseMediaDecodeTime(Long.MAX_VALUE)
                        .decodeTimeVersion(1)
                        .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
                        .sampleDurations(List.of(1))
                        .build()),
                IsoBoxes.mdat(1)),
            "a decode time overflows a signed 64-bit value"),
        Arguments.of(
            "samples of a track the movie does not declare",
            IsoBoxes.concat(
                IsoBoxes.ftyp(),
                videoOnly,
                IsoBoxes.moof(
                    IsoBoxes.videoTraf()
                        .baseMediaDecodeTime(0L)
                        .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
                        .build(),
                    IsoBoxes.audioTraf()
                        .baseMediaDecodeTime(0L)
                        .sampleDurations(List.of(1024))
                        .build()),
                IsoBoxes.mdat(2)),
            "neither the movie's video track nor one of its sound tracks"),
        Arguments.of(
            "an audio traf with samples but no tfdt",
            IsoBoxes.concat(
                IsoBoxes.ftyp(),
                IsoBoxes.videoAndAudioMoov(),
                IsoBoxes.moof(
                    IsoBoxes.videoTraf()
                        .baseMediaDecodeTime(0L)
                        .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
                        .build(),
                    IsoBoxes.audioTraf().build()),
                IsoBoxes.mdat(2)),
            "traf holds no tfdt"),
        Arguments.of(
            "an audio sample that needs a default duration no box declares",
            IsoBoxes.concat(
                IsoBoxes.ftyp(),
                IsoBoxes.box(
                    "moov",
                    IsoBoxes.fullBox("mvhd", 0, new byte[96]),
                    IsoBoxes.Track.video().build().trak(),
                    IsoBoxes.Track.audio().build().trak(),
                    IsoBoxes.box("mvex", IsoBoxes.Track.video().build().trex())),
                IsoBoxes.moof(
                    IsoBoxes.videoTraf()
                        .baseMediaDecodeTime(0L)
                        .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
                        .build(),
                    IsoBoxes.audioTraf().baseMediaDecodeTime(0L).build()),
                IsoBoxes.mdat(2)),
            "needs a default sample field, and no trex declares one"));
  }

  @Test
  @DisplayName(
      "Should fail a replacement attempt as malformed output when an audio sample's presentation"
          + " time overflows a signed 64-bit value")
  void shouldFailAReplacementAttemptAsMalformedOutputWhenAnAudioSamplesPresentationTimeOverflows() {
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.videoAndAudioMoov(),
            IsoBoxes.moof(
                IsoBoxes.videoTraf()
                    .baseMediaDecodeTime(24_000L)
                    .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
                    .build(),
                IsoBoxes.audioTraf()
                    .decodeTimeVersion(1)
                    .baseMediaDecodeTime(Long.MAX_VALUE - 1024)
                    .sampleDurations(List.of(1024))
                    .compositionOffset(2048)
                    .build()),
            IsoBoxes.mdat(2),
            keyframeFragment(48_000, 1));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerOfOneSecondSegments(process).startSequenceNumber(1).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.MALFORMED_OUTPUT);
    assertThat(failure.detail()).contains("presentation time overflows");
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @Test
  @DisplayName(
      "Should deliver the closed segment, then fail the attempt and end FFmpeg, when source"
          + " keyframes are further apart than the period")
  void
      shouldDeliverTheClosedSegmentThenFailTheAttemptAndEndFfmpegWhenSourceKeyframesAreFurtherApartThanThePeriod() {
    var recording = recording("10-copy-gop-exceeds-period.fmp4");
    var process = ScriptedProcess.builder().output(bytesOf(recording.file())).build();

    var producer = producerFor(process, recording).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.SKIPPED_SEGMENT_NUMBER);
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertDeliveredInOrder(recording);
  }

  @Test
  @DisplayName(
      "Should deliver every merged segment and complete when source keyframes further apart than"
          + " the period open the job's listed segments")
  void shouldDeliverEveryMergedSegmentAndCompleteWhenSourceKeyframesOpenTheJobsListedSegments() {
    var recording = recording("10-copy-gop-exceeds-period.fmp4");
    var process = ScriptedProcess.builder().output(bytesOf(recording.file())).build();

    // Keyframes at 0 s, 10.01 s and 20.02 s on 6 s slots: slots 2 and 4 merge, so the segments
    // start at 0 s, 6 s and 18 s.
    var producer =
        producerFor(process, recording)
            .intervals(
                SegmentIntervals.onExactStarts(
                    6, new ExactSegmentStarts(List.of(0L, 6L, 18L), 1, 1)))
            .mediaSegmentCount(3)
            .start();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(sink.acceptedNames())
        .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s", "segment2.m4s");
  }

  // ADR 0037: a skip lets the segment it closed finish delivery before the skip is recorded, but
  // a failed upload is recorded at once.
  @Test
  @DisplayName(
      "Should report the refused segment when the sink does not accept the segment a skipping"
          + " keyframe closed")
  void shouldReportTheRefusedSegmentWhenTheSinkDoesNotAcceptTheSegmentASkippingKeyframeClosed() {
    var recording = recording("10-copy-gop-exceeds-period.fmp4");
    var process = ScriptedProcess.builder().output(bytesOf(recording.file())).build();
    sink.refusing(2);

    var producer = producerFor(process, recording).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.SEGMENT_NOT_ACCEPTED);
    assertThat(failure.detail()).contains("segment1.m4s");
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
  }

  @Test
  @DisplayName(
      "Should settle only the stop and cancel the delivery when stopped while the sink holds the"
          + " segment a skipping keyframe closed")
  void
      shouldSettleOnlyTheStopAndCancelTheDeliveryWhenStoppedWhileTheSinkHoldsTheSegmentASkippingKeyframeClosed() {
    var recording = recording("10-copy-gop-exceeds-period.fmp4");
    var process = ScriptedProcess.builder().output(bytesOf(recording.file())).build();
    sink.holding(2);
    var producer = producerFor(process, recording).gracePeriod(Duration.ofMillis(100)).start();
    awaiting().until(sink::isHolding);

    producer.stop();

    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
    assertThat(sink.wasCancelled()).isTrue();
    await()
        .during(Duration.ofMillis(200))
        .atMost(OUTCOME_LIMIT)
        .until(() -> sink.acceptedNames().equals(List.of("init.mp4", "segment0.m4s")));
  }

  @Test
  @DisplayName("Should fail the attempt and end FFmpeg when the output does not begin with a movie")
  void shouldFailTheAttemptAndEndFfmpegWhenTheOutputDoesNotBeginWithAMovie() {
    var output = IsoBoxes.concat(IsoBoxes.box("free", new byte[16]), bytesOf(ENCODED_RECORDING));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerFor(process, recording(ENCODED_RECORDING)).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.MALFORMED_OUTPUT);
    assertThat(failure.detail()).contains("MISSING_INITIALIZATION_SEGMENT");
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(sink.acceptedNames()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should fail the attempt as an output mismatch, deliver nothing and end FFmpeg when an"
          + " encode's initialization segment declares another level")
  void
      shouldFailTheAttemptAsAnOutputMismatchDeliverNothingAndEndFfmpegWhenAnEncodesInitializationSegmentDeclaresAnotherLevel() {
    var recording = recording(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    var levelFourTwo = VideoDecisionFixtures.encodeBuilder().level(42).codecString("avc1.64002A");

    var producer = producerFor(process, recording).videoDecision(levelFourTwo.build()).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.OUTPUT_MISMATCH);
    assertThat(failure.detail()).contains("avc1.64000A", "avc1.64002A");
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(sink.acceptedNames()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should fail the attempt as an output mismatch and deliver nothing when a copy's codec"
          + " string differs from the job's")
  void
      shouldFailTheAttemptAsAnOutputMismatchAndDeliverNothingWhenACopysCodecStringDiffersFromTheJobs() {
    var recording = recording("07-copy-start0.fmp4");
    var process = ScriptedProcess.builder().output(bytesOf(recording.file())).build();

    var producer =
        producerFor(process, recording)
            .videoDecision(VideoDecisionFixtures.copyOf("avc1.640028"))
            .start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.OUTPUT_MISMATCH);
    assertThat(sink.acceptedNames()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should fail the attempt as an output mismatch when an encode's output is not 8-bit 4:2:0")
  void shouldFailTheAttemptAsAnOutputMismatchWhenAnEncodesOutputIsNotEightBitFourTwoZero() {
    var recording = recording("07-copy-start0.fmp4");
    var process = ScriptedProcess.builder().output(bytesOf(recording.file())).build();
    var highFourFourFour =
        VideoDecisionFixtures.encodeBuilder().codecString(recording.videoCodecString());

    var producer = producerFor(process, recording).videoDecision(highFourFourFour.build()).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.OUTPUT_MISMATCH);
    assertThat(failure.detail()).contains("4:4:4");
    assertThat(sink.acceptedNames()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "libx264-1080i-field-coded.mp4, avc1.640028",
    "libx265-1080i-woven.mp4, hvc1.1.6.L120.90",
    "libsvtav1-1080i-woven.mp4, av01.0.08M.08"
  })
  @DisplayName(
      "Should fail the attempt as an output mismatch, deliver nothing and end FFmpeg when an"
          + " encode's initialization segment declares interlaced video")
  void
      shouldFailTheAttemptAsAnOutputMismatchDeliverNothingAndEndFfmpegWhenAnEncodesInitializationSegmentDeclaresInterlacedVideo(
          String file, String codecString) {
    var process = ScriptedProcess.builder().output(bytesOfInitializationSegment(file)).build();
    var encode = VideoDecisionFixtures.encodeBuilder().codecString(codecString);

    var producer =
        producerLaunching(process)
            .intervals(SegmentIntervals.onPlainGrid(6))
            .videoDecision(encode.build())
            .start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.OUTPUT_MISMATCH);
    assertThat(failure.detail()).contains("interlaced");
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(sink.acceptedNames()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "10-bit 4:2:0, 6E000A, FDFAFA00",
    "10-bit 4:2:2, 7A000A, FEFAFA00",
    "8-bit 4:0:0, 64000A, FCF8F800"
  })
  @DisplayName(
      "Should name the declared picture format in the output mismatch when an encode's output is"
          + " not 8-bit 4:2:0")
  void
      shouldNameTheDeclaredPictureFormatInTheOutputMismatchWhenAnEncodesOutputIsNotEightBitFourTwoZero(
          String pictureFormat, String profileConstraintsAndLevel, String formatExtension) {
    var avcC =
        IsoBoxes.box(
            "avcC",
            HexFormat.of()
                .parseHex(
                    "01"
                        + profileConstraintsAndLevel
                        + "FFE100026742010002"
                        + "68CE"
                        + formatExtension));
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.moov(
                IsoBoxes.Track.video()
                    .sampleEntry(IsoBoxes.box("avc1", new byte[78], avcC))
                    .build()));
    var process = ScriptedProcess.builder().output(output).build();
    var encode =
        VideoDecisionFixtures.encodeBuilder().codecString("avc1." + profileConstraintsAndLevel);

    var producer =
        producerLaunching(process)
            .intervals(SegmentIntervals.onPlainGrid(6))
            .videoDecision(encode.build())
            .start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.OUTPUT_MISMATCH);
    assertThat(failure.detail()).contains("declares " + pictureFormat + " where");
    assertThat(sink.acceptedNames()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should deliver a copy's initialization segment whatever its picture format when its codec"
          + " string matches the job's")
  void
      shouldDeliverACopysInitializationSegmentWhateverItsPictureFormatWhenItsCodecStringMatchesTheJobs() {
    var recording = recording("07-copy-start0.fmp4");
    var process = ScriptedProcess.builder().output(bytesOf(recording.file())).build();

    var producer = producerFor(process, recording).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames()).first().isEqualTo("init.mp4");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"13-x265-cfr.fmp4", "09-svtav1-vfr.fmp4", ENCODED_RECORDING})
  @ResourceLock(Resources.LOCALE)
  @DisplayName(
      "Should deliver every segment of an encode that matches the job when the default format"
          + " locale writes other digits")
  void
      shouldDeliverEverySegmentOfAnEncodeThatMatchesTheJobWhenTheDefaultFormatLocaleWritesOtherDigits(
          String file) {
    var recording = recording(file);
    var process = ScriptedProcess.builder().output(bytesOf(file)).build();
    var formatLocale = Locale.getDefault(Locale.Category.FORMAT);
    Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG"));
    try {
      var producer = producerFor(process, recording).start();

      assertThat(producer.outcome())
          .succeedsWithin(OUTCOME_LIMIT)
          .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
      assertThat(sink.acceptedNames()).first().isEqualTo("init.mp4");
    } finally {
      Locale.setDefault(Locale.Category.FORMAT, formatLocale);
    }
  }

  @Test
  @DisplayName(
      "Should fail the attempt as an output mismatch when the initialization segment's video"
          + " codec configuration cannot be read")
  void
      shouldFailTheAttemptAsAnOutputMismatchWhenTheInitializationSegmentsVideoCodecConfigurationCannotBeRead() {
    var emptyHvcc = IsoBoxes.box("hvc1", new byte[78], IsoBoxes.box("hvcC"));
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(), IsoBoxes.moov(IsoBoxes.Track.video().sampleEntry(emptyHvcc).build()));
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        producerLaunching(process)
            .intervals(SegmentIntervals.onPlainGrid(6))
            .videoDecision(VideoDecisionFixtures.copyOf("hvc1.1.6.L93.90"))
            .start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.OUTPUT_MISMATCH);
    assertThat(sink.acceptedNames()).isEmpty();
  }

  // Records that declare the copy's codec string but none of the parameter sets that their sample
  // entry promises, as FFmpeg writes them when the source carries its parameter sets only in its
  // samples.
  @ParameterizedTest(name = "{0}")
  @MethodSource("recordsWithoutParameterSets")
  @DisplayName(
      "Should fail the attempt as an output mismatch when the record holds none of the parameter"
          + " sets that its sample entry promises")
  void
      shouldFailTheAttemptAsAnOutputMismatchWhenTheRecordHoldsNoneOfTheParameterSetsThatItsSampleEntryPromises(
          RecordWithoutParameterSets recordWithoutParameterSets) {
    var sampleEntry =
        IsoBoxes.box(
            recordWithoutParameterSets.sampleEntryType(),
            new byte[78],
            IsoBoxes.box(
                recordWithoutParameterSets.recordType(),
                HexFormat.of().parseHex(recordWithoutParameterSets.recordHex())));
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.moov(IsoBoxes.Track.video().sampleEntry(sampleEntry).build()));
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        producerLaunching(process)
            .intervals(SegmentIntervals.onPlainGrid(6))
            .videoDecision(VideoDecisionFixtures.copyOf(recordWithoutParameterSets.codecString()))
            .start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.OUTPUT_MISMATCH);
    assertThat(failure.detail()).contains("parameter sets");
    assertThat(sink.acceptedNames()).isEmpty();
  }

  static Stream<RecordWithoutParameterSets> recordsWithoutParameterSets() {
    return Stream.of(
        RecordWithoutParameterSets.builder()
            .sampleEntryType("hvc1")
            .recordType("hvcC")
            .recordHex("0101600000009000000000005AF000FCFDF8F800000F00")
            .codecString("hvc1.1.6.L90.90")
            .build(),
        RecordWithoutParameterSets.builder()
            .sampleEntryType("avc1")
            .recordType("avcC")
            .recordHex("0142C00AFFE000")
            .codecString("avc1.42C00A")
            .build());
  }

  // A record that declares the codec string of the job's copy and holds no parameter set.
  @Builder
  private record RecordWithoutParameterSets(
      String sampleEntryType, String recordType, String recordHex, String codecString) {

    @Override
    public String toString() {
      return sampleEntryType;
    }
  }

  @Test
  @DisplayName(
      "Should fail the attempt as an output mismatch when the record ends inside a parameter set")
  void shouldFailTheAttemptAsAnOutputMismatchWhenTheRecordEndsInsideAParameterSet() {
    var truncatedArray =
        HexFormat.of().parseHex("0101600000009000000000005AF000FCFDF8F800000F01A0000100094001");
    var sampleEntry = IsoBoxes.box("hvc1", new byte[78], IsoBoxes.box("hvcC", truncatedArray));
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.moov(IsoBoxes.Track.video().sampleEntry(sampleEntry).build()));
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        producerLaunching(process)
            .intervals(SegmentIntervals.onPlainGrid(6))
            .videoDecision(VideoDecisionFixtures.copyOf("hvc1.1.6.L90.90"))
            .start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.OUTPUT_MISMATCH);
    assertThat(sink.acceptedNames()).isEmpty();
  }

  // FFmpeg copies every SEI message of the first sample into the record when it builds the record
  // from the samples, so two attempts of one copy can write different records.
  @ParameterizedTest(name = "NAL unit type {0}")
  @ValueSource(ints = {39, 40})
  @DisplayName(
      "Should deliver the hvc1 record without its SEI messages when FFmpeg writes SEI messages into"
          + " the record")
  void shouldDeliverTheHvc1RecordWithoutItsSeiMessagesWhenFfmpegWritesSeiMessagesIntoTheRecord(
      int seiNalUnitType) {
    var fragment = keyframeFragment(0, 1);
    var output =
        IsoBoxes.concat(
            hevcInitializationSegment(hvc1Entry(recordWithSeiArray(seiNalUnitType))), fragment);
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        producerOfOneSecondSegments(process)
            .videoDecision(VideoDecisionFixtures.copyOf(HVC1_RECORD_CODEC_STRING))
            .start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.contentOf("init.mp4"))
        .isEqualTo(hevcInitializationSegment(hvc1Entry(HVC1_PARAMETER_SET_RECORD)));
  }

  @Test
  @DisplayName(
      "Should keep the 64-bit header of the box that holds the hvc1 record when the producer"
          + " removes the record's SEI messages")
  void
      shouldKeepThe64BitHeaderOfTheBoxThatHoldsTheHvc1RecordWhenTheProducerRemovesTheRecordsSeiMessages() {
    var largeEntry =
        IsoBoxes.largeSizeBox(
            "hvc1", IsoBoxes.concat(new byte[78], IsoBoxes.box("hvcC", recordWithSeiArray(39))));
    var fragment = keyframeFragment(0, 1);
    var process =
        ScriptedProcess.builder()
            .output(IsoBoxes.concat(hevcInitializationSegment(largeEntry), fragment))
            .build();

    var producer =
        producerOfOneSecondSegments(process)
            .videoDecision(VideoDecisionFixtures.copyOf(HVC1_RECORD_CODEC_STRING))
            .start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    var expectedEntry =
        IsoBoxes.largeSizeBox(
            "hvc1", IsoBoxes.concat(new byte[78], IsoBoxes.box("hvcC", HVC1_PARAMETER_SET_RECORD)));
    assertThat(sink.contentOf("init.mp4")).isEqualTo(hevcInitializationSegment(expectedEntry));
  }

  // FFmpeg writes neither message into the record of an HDR10 copy whose source keeps them in its
  // samples, and the record it builds from a first sample holds that sample's own SEI message.
  @ParameterizedTest(name = "{0}")
  @MethodSource("plannedStaticMetadata")
  @DisplayName(
      "Should deliver each static HDR message that the copy plans as its own SEI NAL unit in the"
          + " hvc1 record, and no other SEI message, when the copy plans static HDR metadata")
  void shouldDeliverEachPlannedStaticHdrMessageAsItsOwnSeiNalUnitInTheHvc1Record(
      PlannedStaticMetadata planned) {
    var output =
        IsoBoxes.concat(
            hevcInitializationSegment(hvc1Entry(recordWithSeiArray(39))), keyframeFragment(0, 1));
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        producerOfOneSecondSegments(process).videoDecision(hdr10Copy(planned.output())).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.contentOf("init.mp4"))
        .isEqualTo(hevcInitializationSegment(hvc1Entry(recordWithStaticSei(planned.seiUnits()))));
  }

  static Stream<PlannedStaticMetadata> plannedStaticMetadata() {
    var both =
        PlannedCopyOutputs.pqOutputBuilder()
            .masteringDisplay(Optional.of(PlannedCopyOutputs.MASTERING_DISPLAY))
            .contentLightLevel(Optional.of(PlannedCopyOutputs.CONTENT_LIGHT_LEVEL))
            .build();
    return Stream.of(
        new PlannedStaticMetadata(
            "both messages",
            both,
            List.of(
                PlannedCopyOutputs.masteringDisplaySei(),
                PlannedCopyOutputs.contentLightLevelSei())),
        new PlannedStaticMetadata(
            "only the mastering display",
            PlannedCopyOutputs.pqOutputBuilder()
                .masteringDisplay(Optional.of(PlannedCopyOutputs.MASTERING_DISPLAY))
                .build(),
            List.of(PlannedCopyOutputs.masteringDisplaySei())),
        new PlannedStaticMetadata(
            "only the content light level",
            PlannedCopyOutputs.pqOutputBuilder()
                .contentLightLevel(Optional.of(PlannedCopyOutputs.CONTENT_LIGHT_LEVEL))
                .build(),
            List.of(PlannedCopyOutputs.contentLightLevelSei())),
        new PlannedStaticMetadata(
            "neither message", PlannedCopyOutputs.pqOutputBuilder().build(), List.of()));
  }

  // The planned output of an HDR10 copy and the SEI NAL units its record holds, in order.
  record PlannedStaticMetadata(String name, PlannedCopyOutput output, List<byte[]> seiUnits) {

    @Override
    public String toString() {
      return name;
    }
  }

  @Test
  @DisplayName(
      "Should deliver the same initialization segment from attempts whose FFmpeg records hold"
          + " different SEI messages when the copy plans static HDR metadata")
  void shouldDeliverTheSameInitializationSegmentWhenTheFfmpegRecordsHoldDifferentSeiMessages() {
    var planned =
        PlannedCopyOutputs.pqOutputBuilder()
            .masteringDisplay(Optional.of(PlannedCopyOutputs.MASTERING_DISPLAY))
            .contentLightLevel(Optional.of(PlannedCopyOutputs.CONTENT_LIGHT_LEVEL))
            .build();
    var delivered = new ArrayList<byte[]>();
    for (var seiNalUnitType : List.of(39, 40)) {
      var attemptSink = new RecordingSegmentSink();
      var output =
          IsoBoxes.concat(
              hevcInitializationSegment(hvc1Entry(recordWithSeiArray(seiNalUnitType))),
              keyframeFragment(0, 1));
      var producer =
          producerOfOneSecondSegments(ScriptedProcess.builder().output(output).build())
              .sink(attemptSink)
              .videoDecision(hdr10Copy(planned))
              .start();
      assertThat(producer.outcome())
          .succeedsWithin(OUTCOME_LIMIT)
          .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
      delivered.add(attemptSink.contentOf("init.mp4"));
    }

    assertThat(delivered.getFirst()).isEqualTo(delivered.getLast());
  }

  // The pinned FFmpeg writes no record into the hvc1 entry of a profile 5 copy, whatever the
  // source's sample entry.
  @Test
  @DisplayName(
      "Should deliver a dvh1 sample entry with the planned profile 5 record when the copy plans a"
          + " dvh1 output and normalizes the record")
  void shouldDeliverADvh1SampleEntryWithThePlannedProfile5RecordWhenTheCopyNormalizesTheRecord() {
    var output =
        IsoBoxes.concat(
            hevcInitializationSegment(hvc1Entry(HVC1_PARAMETER_SET_RECORD)),
            keyframeFragment(0, 1));
    var process = ScriptedProcess.builder().output(output).build();
    var copy =
        dolbyVisionCopy(
                "dvh1.05.06",
                PlannedCopyOutput.DolbyVisionOutput.builder()
                    .profile(5)
                    .level(6)
                    .baseLayerCompatibilityId(0)
                    .sampleEntry(PlannedCopyOutput.SampleEntry.DVH1)
                    .build())
            .bitstreamRewrites(Set.of(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD))
            .build();

    var producer = producerOfOneSecondSegments(process).videoDecision(copy).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.contentOf("init.mp4"))
        .isEqualTo(
            hevcInitializationSegment(
                hevcEntryWithRecord("dvh1", "dvcC", PROFILE_5_LEVEL_6_RECORD)));
  }

  @Test
  @DisplayName(
      "Should replace the source's record with compatibility 1 and compression 0 when the copy"
          + " normalizes a profile 8 record with compatibility 6")
  void shouldReplaceTheSourcesRecordWhenTheCopyNormalizesAProfile8RecordWithCompatibility6() {
    assertProfile81CopyKeepsSamples(
        PROFILE_8_COMPATIBILITY_6_RECORD, Set.of(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD));
  }

  @Test
  @DisplayName(
      "Should deliver the source's record unchanged when the copy plans a Dolby Vision output"
          + " without normalizing the record")
  void shouldDeliverTheSourcesRecordUnchangedWhenTheCopyPlansDolbyVisionWithoutNormalizing() {
    assertProfile81CopyKeepsSamples(PROFILE_8_LEVEL_6_PQ_RECORD, Set.of());
  }

  private void assertProfile81CopyKeepsSamples(
      String sourceRecord, Set<BitstreamRewrite> rewrites) {
    var entry = hevcEntryWithRecord("hvc1", "dvvC", sourceRecord);
    var sample = HevcCopies.sample(HevcCopies.aud(), HevcCopies.slice(0), HevcCopies.rpu(0));
    var fragment = HevcCopies.fragmentBuilder().startsWithKeyframe(true).video(0, sample).build();
    var output = IsoBoxes.concat(hevcInitializationSegment(entry), fragment);
    var process = ScriptedProcess.builder().output(output).build();
    var copy =
        dolbyVisionCopy(HVC1_RECORD_CODEC_STRING, PlannedCopyOutputs.profile81Output())
            .bitstreamRewrites(rewrites)
            .build();

    var producer = producerOfOneSecondSegments(process).videoDecision(copy).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.contentOf("init.mp4"))
        .isEqualTo(
            hevcInitializationSegment(
                hevcEntryWithRecord("hvc1", "dvvC", PROFILE_8_LEVEL_6_PQ_RECORD)));
    assertThat(videoSamplesOf(sink, "segment0.m4s"))
        .extracting(Sample::data)
        .containsExactly(ByteBuffer.wrap(sample));
  }

  // The rewrite can make the initialization segment longer than the bytes that the reader reserved
  // for it, so the delivery must reserve the growth before it releases the whole segment.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesWhoseInitializationSegmentGrows")
  @DisplayName(
      "Should release every byte it reserved when the rewrite makes the initialization segment"
          + " longer than FFmpeg wrote it")
  void shouldReleaseEveryReservedByteWhenTheRewriteMakesTheInitializationSegmentLonger(
      GrowingCopy growingCopy) {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var output =
        IsoBoxes.concat(
            hevcInitializationSegment(hvc1Entry(HVC1_PARAMETER_SET_RECORD)),
            keyframeFragment(0, 1));
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        producerOfOneSecondSegments(process)
            .memoryBudget(workerBudget)
            .videoDecision(growingCopy.copy())
            .start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.contentOf("init.mp4"))
        .as("the delivered initialization segment")
        .hasSizeGreaterThan(hevcInitializationSegment(hvc1Entry(HVC1_PARAMETER_SET_RECORD)).length);
    assertReleasesEveryReservedByte(workerBudget);
  }

  // The conversion can make a fragment longer than the bytes that the reader reserved for it, so
  // the reader reserves the growth and the delivery releases the whole fragment.
  @Test
  @DisplayName(
      "Should release every byte it reserved when the conversion makes a fragment longer than"
          + " FFmpeg wrote it")
  void shouldReleaseEveryReservedByteWhenTheConversionMakesAFragmentLonger() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    // A profile 8 RPU, whose curves the conversion keeps, grows by the emulation prevention bytes
    // that the profile 8.1 colour matrices take.
    var source = SyntheticRpus.profile7().withoutResidual();
    var converted = SyntheticRpus.convertedProfile8();
    assertThat(converted).hasSizeGreaterThan(source.escaped().length);
    var fragment =
        HevcCopies.fragmentBuilder()
            .startsWithKeyframe(true)
            .video(0, HevcCopies.sample(HevcCopies.aud(), HevcCopies.slice(0), source.nalUnit()))
            .build();
    var output =
        IsoBoxes.concat(hevcInitializationSegment(hvc1Entry(HVC1_PARAMETER_SET_RECORD)), fragment);
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        producerOfOneSecondSegments(process)
            .memoryBudget(workerBudget)
            .videoDecision(
                dolbyVisionCopy(HVC1_RECORD_CODEC_STRING, PlannedCopyOutputs.profile81Output())
                    .bitstreamRewrites(
                        Set.of(
                            BitstreamRewrite.CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1,
                            BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD))
                    .build())
            .start();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(HexFormat.of().formatHex(sink.contentOf("segment0.m4s")))
        .as("the delivered media segment")
        .contains(HexFormat.of().formatHex(converted));
    assertReleasesEveryReservedByte(workerBudget);
  }

  static Stream<GrowingCopy> copiesWhoseInitializationSegmentGrows() {
    return Stream.of(
        new GrowingCopy(
            "static HDR metadata",
            hdr10Copy(
                PlannedCopyOutputs.pqOutputBuilder()
                    .masteringDisplay(Optional.of(PlannedCopyOutputs.MASTERING_DISPLAY))
                    .contentLightLevel(Optional.of(PlannedCopyOutputs.CONTENT_LIGHT_LEVEL))
                    .build())),
        new GrowingCopy(
            "a normalized Dolby Vision record",
            dolbyVisionCopy(
                    HVC1_RECORD_CODEC_STRING,
                    PlannedCopyOutput.DolbyVisionOutput.builder()
                        .profile(8)
                        .level(6)
                        .baseLayerCompatibilityId(1)
                        .sampleEntry(PlannedCopyOutput.SampleEntry.HVC1)
                        .build())
                .bitstreamRewrites(Set.of(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD))
                .build()));
  }

  // A copy whose rewritten initialization segment is longer than FFmpeg's.
  record GrowingCopy(String name, VideoDecision.Copy copy) {

    @Override
    public String toString() {
      return name;
    }
  }

  private static VideoDecision.Copy.CopyBuilder dolbyVisionCopy(
      String codecString, PlannedCopyOutput.DolbyVisionOutput dolbyVision) {
    return VideoDecisionFixtures.copyBuilder()
        .codecString(codecString)
        .plannedOutput(
            Optional.of(
                PlannedCopyOutputs.pqOutputBuilder()
                    .dolbyVision(Optional.of(dolbyVision))
                    .build()));
  }

  // An HEVC sample entry of the type, with the parameter-set record, a pasp box and the Dolby
  // Vision record.
  private static byte[] hevcEntryWithRecord(String type, String recordType, String recordHex) {
    return IsoBoxes.box(
        type,
        new byte[78],
        IsoBoxes.box("hvcC", HVC1_PARAMETER_SET_RECORD),
        IsoBoxes.box("pasp", IsoBoxes.u32(1), IsoBoxes.u32(1)),
        IsoBoxes.box(recordType, HexFormat.of().parseHex(recordHex)));
  }

  private static VideoDecision.Copy hdr10Copy(PlannedCopyOutput planned) {
    return VideoDecisionFixtures.copyBuilder()
        .codecString(HVC1_RECORD_CODEC_STRING)
        .plannedOutput(Optional.of(planned))
        .build();
  }

  // The parameter-set record followed by one prefix SEI array that holds the NAL units, if any.
  private static byte[] recordWithStaticSei(List<byte[]> seiUnits) {
    if (seiUnits.isEmpty()) {
      return HVC1_PARAMETER_SET_RECORD;
    }

    var array = new ByteArrayOutputStream();
    array.write(39);
    array.writeBytes(IsoBoxes.u16(seiUnits.size()));
    for (var unit : seiUnits) {
      array.writeBytes(IsoBoxes.u16(unit.length));
      array.writeBytes(unit);
    }

    return IsoBoxes.concat(
        HexFormat.of().parseHex(HVCC_FIELDS + "04" + HVCC_VPS_ARRAY + HVCC_SPS_PPS_ARRAYS),
        array.toByteArray());
  }

  // The audio sample entry declares fewer bytes than its own header, or more than its stsd holds.
  @ParameterizedTest(name = "{0} bytes")
  @ValueSource(longs = {4, 10_000})
  @DisplayName(
      "Should fail the attempt as malformed output when a box in another track declares a size that"
          + " its parent cannot hold")
  void
      shouldFailTheAttemptAsMalformedOutputWhenABoxInAnotherTrackDeclaresASizeThatItsParentCannotHold(
          long declaredBytes) {
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.moov(
                IsoBoxes.Track.video().sampleEntry(hvc1Entry(HVC1_PARAMETER_SET_RECORD)).build(),
                IsoBoxes.Track.audio()
                    .sampleEntry(IsoBoxes.header(declaredBytes, "mp4a"))
                    .build()));
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        producerOfOneSecondSegments(process)
            .videoDecision(VideoDecisionFixtures.copyOf(HVC1_RECORD_CODEC_STRING))
            .start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.MALFORMED_OUTPUT);
    assertThat(sink.acceptedNames()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should deliver the attempt when the reader cannot parse the codec configuration of an audio"
          + " track")
  void shouldDeliverTheAttemptWhenTheReaderCannotParseTheCodecConfigurationOfAnAudioTrack() {
    var misplacedDescriptor =
        IsoBoxes.box(
            "mp4a",
            new byte[28],
            IsoBoxes.fullBox("esds", 0, HexFormat.of().parseHex("0480808000")));
    var moov =
        IsoBoxes.moov(
            IsoBoxes.Track.video().build(),
            IsoBoxes.Track.audio().sampleEntry(misplacedDescriptor).build());
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            moov,
            IsoBoxes.moof(
                IsoBoxes.videoTraf()
                    .baseMediaDecodeTime(0L)
                    .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
                    .sampleDurations(List.of(1001))
                    .build()),
            IsoBoxes.mdat(1));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerOfOneSecondSegments(process).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
  }

  @Test
  @DisplayName(
      "Should fail the attempt as malformed output when the video track's stsd holds no sample"
          + " entry")
  void shouldFailTheAttemptAsMalformedOutputWhenTheVideoTracksStsdHoldsNoSampleEntry() {
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.moov(IsoBoxes.Track.video().sampleEntry(new byte[0]).build()));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerLaunching(process).intervals(SegmentIntervals.onPlainGrid(6)).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.MALFORMED_OUTPUT);
    assertThat(sink.acceptedNames()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"AC3 packets", "EAC3 packets parsed"})
  @DisplayName(
      "Should report the missing audio sample when FFmpeg cannot write the movie after ftyp")
  void shouldReportTheMissingAudioSampleWhenFfmpegCannotWriteTheMovieAfterFtyp(String packet) {
    var process =
        missingMovie()
            .stderr(
                FramecrcFixtures.VIDEO_AND_AUDIO_WITH_RECORDS_OF_THE_VIDEO_ALONE
                    + """
                    [mp4 @ 0xabc] Cannot write moov atom before %s.
                    [out#0/mp4 @ 0xdef] Error writing trailer: Invalid argument
                    """
                        .formatted(packet))
            .build();

    assertMissingAudioWithoutDelivery(process);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("missingMoviesWithoutEvidenceOfMissingAudio")
  @DisplayName("Should reject malformed output when a missing movie does not prove missing audio")
  void shouldRejectMalformedOutputWhenAMissingMovieDoesNotProveMissingAudio(
      String description, ScriptedProcess.ScriptedProcessBuilder builder) {
    assertMalformedOutputWithoutDelivery(builder.build());
  }

  static Stream<Arguments> missingMoviesWithoutEvidenceOfMissingAudio() {
    var noPacket = "[mp4 @ 0xabc] Cannot write moov atom before AC3 packets.";
    var videoAlone = FramecrcFixtures.VIDEO_AND_AUDIO_WITH_RECORDS_OF_THE_VIDEO_ALONE;
    var noAudio = videoAlone + noPacket;
    return Stream.of(
        Arguments.of("other exit", missingMovie().exitCode(1).stderr(noAudio)),
        Arguments.of(
            "another muxing error",
            missingMovie().stderr(videoAlone + "[mp4 @ 0xabc] Invalid argument")),
        Arguments.of("no framecrc", missingMovie().stderr(noPacket)),
        Arguments.of(
            "missing audio time base despite a packet",
            missingMovie()
                .stderr(
                    FramecrcFixtures.VIDEO_AND_AUDIO_WITH_A_RECORD_OF_EACH.replace(
                            "#tb 1: 1/48000\n", "")
                        + noPacket)),
        Arguments.of(
            "only an audio mapping",
            missingMovie()
                .stderr(
                    """
                    Stream mapping:
                      Stream #0:1 -> #1:1 (copy)
                    """
                        + noPacket)),
        Arguments.of(
            "no video samples",
            missingMovie()
                .stderr(
                    """
                    Stream mapping:
                      Stream #0:0 -> #1:0 (copy)
                      Stream #0:1 -> #1:1 (copy)
                    #tb 0: 1/1000
                    #tb 1: 1/48000
                    """
                        + noPacket)),
        Arguments.of(
            "message outside the muxer", missingMovie().stderr(videoAlone + "title: " + noPacket)),
        Arguments.of(
            "incomplete drain", missingMovie().stderr(noAudio).errorOutputOutlivesExit(true)),
        Arguments.of(
            "both have samples",
            missingMovie()
                .stderr(FramecrcFixtures.VIDEO_AND_AUDIO_WITH_A_RECORD_OF_EACH + noPacket)),
        Arguments.of(
            "another box follows ftyp",
            missingMovie()
                .output(IsoBoxes.concat(IsoBoxes.ftyp(), IsoBoxes.box("free")))
                .stderr(noAudio)));
  }

  private static ScriptedProcess.ScriptedProcessBuilder missingMovie() {
    return ScriptedProcess.builder().output(IsoBoxes.ftyp()).exitCode(234);
  }

  @Test
  @DisplayName("Should terminate FFmpeg when it closes output after ftyp and fails to exit")
  void shouldTerminateFfmpegWhenItClosesOutputAfterFtypAndFailsToExit() {
    var process = missingMovie().exitTiming(ExitTiming.WHEN_TEST_EXITS).build();

    assertMalformedOutputAndTermination(process);
    assertThat(sink.acceptedNames()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unsizedMoovsThatShowNoStreamWithoutSamples")
  @DisplayName(
      "Should fail the attempt as malformed output and deliver nothing when FFmpeg writes a moov"
          + " with no size and does not show a chosen stream without a sample")
  void shouldFailAsMalformedOutputWhenFfmpegWritesAnUnsizedMoovAndShowsNoStreamWithoutSamples(
      String description, ScriptedProcess.ScriptedProcessBuilder builder) {
    var process = builder.output(UNSIZED_MOOV).exitTiming(ExitTiming.AT_LAUNCH).build();

    assertMalformedOutputWithoutDelivery(process);
  }

  private void assertMalformedOutputWithoutDelivery(ScriptedProcess process) {
    var producer = producerLaunching(process).intervals(SegmentIntervals.onPlainGrid(6)).start();

    try {
      assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.MALFORMED_OUTPUT);
      assertThat(sink.acceptedNames()).isEmpty();
    } finally {
      process.destroyForcibly();
    }
  }

  static Stream<Arguments> unsizedMoovsThatShowNoStreamWithoutSamples() {
    return Stream.of(
        Arguments.of(
            "FFmpeg exits with an error",
            ScriptedProcess.builder()
                .exitCode(1)
                .stderr(FramecrcFixtures.VIDEO_AND_AUDIO_WITH_RECORDS_OF_THE_VIDEO_ALONE)),
        Arguments.of(
            "the framecrc shows a sample of each chosen stream",
            ScriptedProcess.builder()
                .stderr(FramecrcFixtures.VIDEO_AND_AUDIO_WITH_A_RECORD_OF_EACH)),
        Arguments.of(
            "FFmpeg's error output stays open after FFmpeg exits",
            ScriptedProcess.builder()
                .errorOutputOutlivesExit(true)
                .stderr(FramecrcFixtures.VIDEO_AND_AUDIO_WITH_RECORDS_OF_THE_VIDEO_ALONE)));
  }

  @Test
  @DisplayName(
      "Should fail the attempt as malformed output and end FFmpeg when FFmpeg writes a moov with no"
          + " size and then outlives the grace period")
  void shouldFailAsMalformedOutputAndEndFfmpegWhenItWritesAnUnsizedMoovAndOutlivesTheGracePeriod() {
    var process =
        ScriptedProcess.builder()
            .output(UNSIZED_MOOV)
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .stderr(FramecrcFixtures.VIDEO_AND_AUDIO_WITH_RECORDS_OF_THE_VIDEO_ALONE)
            .build();

    assertMalformedOutputAndTermination(process);
  }

  private void assertMalformedOutputAndTermination(ScriptedProcess process) {
    var producer =
        producerLaunching(process)
            .intervals(SegmentIntervals.onPlainGrid(6))
            .gracePeriod(Duration.ofMillis(200))
            .start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.MALFORMED_OUTPUT);
    assertThat(process.wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName(
      "Should fail the attempt as a stream without samples and deliver nothing when FFmpeg writes a"
          + " moov with no size, exits cleanly and shows no sample of a chosen stream")
  void shouldFailAsAStreamWithoutSamplesWhenFfmpegWritesAnUnsizedMoovAndShowsNoAudioSample() {
    var process =
        ScriptedProcess.builder()
            .output(UNSIZED_MOOV)
            .exitTiming(ExitTiming.AT_LAUNCH)
            .stderr(FramecrcFixtures.VIDEO_AND_AUDIO_WITH_RECORDS_OF_THE_VIDEO_ALONE)
            .build();

    assertMissingAudioWithoutDelivery(process);
  }

  private void assertMissingAudioWithoutDelivery(ScriptedProcess process) {
    var producer = producerLaunching(process).intervals(SegmentIntervals.onPlainGrid(6)).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new StreamsWithoutSamples(List.of(new StreamWithoutSamples(1, Duration.ZERO))));
    assertThat(sink.acceptedNames()).isEmpty();
  }

  // FFmpeg writes a box with no size after the fragment that opens media segment 1, and exits
  // cleanly, while the sink holds media segment 0.
  @Test
  @DisplayName(
      "Should await the acceptance of the media segment in flight before it fails the attempt as"
          + " malformed output when FFmpeg writes a box with no size after a media segment")
  void shouldAwaitTheSegmentInFlightBeforeFailingAsMalformedOutputWhenFfmpegWritesAnUnsizedBox() {
    var recording = recording(ENCODED_RECORDING);
    var output = unsizedBoxAfterTheFragmentOpeningSegment1(recording);
    var process = exitingCleanlyWithARecordOfEachStream(output);
    sink.holding(1);

    var producer = producerFor(process, recording).start();

    assertReaderStopsAt(process, output.length);
    awaiting().until(() -> process.reader().map(Thread::getState).orElseThrow() == State.WAITING);
    assertThat(producer.outcome()).isNotDone();
    sink.release();
    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.MALFORMED_OUTPUT);
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
  }

  // FFmpeg writes a box with no size after the fragment that opens media segment 1, and exits
  // cleanly. The stop arrives while the reader waits for the sink to accept media segment 0.
  @Test
  @DisplayName(
      "Should settle only the stop and cancel the media segment in flight when stopped while the"
          + " worker awaits its acceptance after a box with no size")
  void shouldSettleOnlyTheStopWhenStoppedWhileTheWorkerAwaitsTheSegmentInFlightAfterAnUnsizedBox() {
    var recording = recording(ENCODED_RECORDING);
    var output = unsizedBoxAfterTheFragmentOpeningSegment1(recording);
    var process = exitingCleanlyWithARecordOfEachStream(output);
    sink.holding(1);
    var producer = producerFor(process, recording).start();
    assertReaderStopsAt(process, output.length);
    awaiting().until(() -> process.reader().map(Thread::getState).orElseThrow() == State.WAITING);

    producer.stop();

    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
    assertThat(sink.wasCancelled()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  // FFmpeg writes a moov with no size and runs on, so the reader waits for FFmpeg's exit when the
  // stop arrives. The framecrc shows no audio sample, so the attempt would otherwise fail.
  @Test
  @DisplayName(
      "Should settle only the stop when stopped while the worker awaits FFmpeg's exit after a moov"
          + " with no size")
  void shouldSettleOnlyTheStopWhenStoppedWhileTheWorkerAwaitsFfmpegsExitAfterAnUnsizedMoov() {
    var process =
        ScriptedProcess.builder()
            .output(UNSIZED_MOOV)
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .stderr(FramecrcFixtures.VIDEO_AND_AUDIO_WITH_RECORDS_OF_THE_VIDEO_ALONE)
            .build();
    var producer = producerLaunching(process).intervals(SegmentIntervals.onPlainGrid(6)).start();
    assertThat(process.exitAwaitedWithinABound()).succeedsWithin(OUTCOME_LIMIT);

    producer.requestStop();
    process.exit();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
  }

  @Test
  @DisplayName(
      "Should fail the attempt as an output mismatch when the initialization segment declares no"
          + " video track")
  void shouldFailTheAttemptAsAnOutputMismatchWhenTheInitializationSegmentDeclaresNoVideoTrack() {
    var output = IsoBoxes.concat(IsoBoxes.ftyp(), IsoBoxes.moov(IsoBoxes.Track.audio().build()));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerLaunching(process).intervals(SegmentIntervals.onPlainGrid(6)).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.OUTPUT_MISMATCH);
    assertThat(sink.acceptedNames()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("outputsWithoutAMediaSegment")
  @DisplayName(
      "Should fail the attempt and release every byte it reserved when FFmpeg exits cleanly"
          + " without a media segment")
  void shouldFailTheAttemptWhenFfmpegExitsCleanlyWithoutAMediaSegment(
      String description, byte[] output, Recording recording) {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var process = ScriptedProcess.builder().output(output).build();

    var producer = producerFor(process, recording).memoryBudget(workerBudget).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.NO_MEDIA_SEGMENT);
    assertThat(sink.accepted()).noneMatch(accepted -> accepted.name().startsWith("segment"));
    assertReleasesEveryReservedByte(workerBudget);
  }

  static Stream<Arguments> outputsWithoutAMediaSegment() {
    var encoded = recording(ENCODED_RECORDING);
    var av1 = recording(AV1_RECORDING);
    var replacementAttempt = recording(REPLACEMENT_COPY_RECORDING);
    return Stream.of(
        Arguments.of("no output", new byte[0], encoded),
        Arguments.of(
            "an initialization segment alone",
            Arrays.copyOf(bytesOf(ENCODED_RECORDING), encoded.initializationSegment().byteLength()),
            encoded),
        Arguments.of(
            "an AV1 encode's initialization segment alone",
            Arrays.copyOf(bytesOf(AV1_RECORDING), av1.initializationSegment().byteLength()),
            av1),
        Arguments.of("preroll alone", prerollAloneOf(replacementAttempt), replacementAttempt));
  }

  // The replacement attempt starts at segment 5, at 30 s, and writes only the preroll before it.
  // The framecrc shows the source's video, stream 0, with its last keyframe at 20 s, in segment 3,
  // and its audio, stream 1, running on to a frame that starts at 25 s, in segment 4.
  @Test
  @DisplayName(
      "Should complete reporting where the source ended when FFmpeg exits cleanly without a media"
          + " segment because the source ends before the attempt's first segment")
  void shouldCompleteReportingWhereTheSourceEndedWhenItEndsBeforeTheAttemptsFirstSegment() {
    var recording = recording(REPLACEMENT_COPY_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(prerollAloneOf(recording))
            .stderr(framecrcOfSourceStreamsEndingAt(20_000, AUDIO_SAMPLE_AT_25_SECONDS))
            .build();

    var producer = producerFor(process, recording).mediaSegmentCount(10).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(
            new Completed(
                new SourceEnd(
                    List.of(
                        new StreamEnd(0, Duration.ofMillis(20_040)),
                        new StreamEnd(1, Duration.ofNanos(25_021_333_333L))),
                    Optional.of(new EndedEarly(3, List.of(1))))));
    assertThat(sink.accepted()).noneMatch(accepted -> accepted.name().startsWith("segment"));
  }

  @Test
  @DisplayName(
      "Should fail the attempt when FFmpeg exits cleanly without a media segment although the"
          + " source's media reaches the attempt's first segment")
  void shouldFailTheAttemptWhenTheSourcesMediaReachesTheFirstSegmentButNoneIsDelivered() {
    var recording = recording(REPLACEMENT_COPY_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(prerollAloneOf(recording))
            .stderr(framecrcOfSourceStreamsEndingAt(30_000, AUDIO_SAMPLE_AT_30_SECONDS))
            .build();

    var producer = producerFor(process, recording).mediaSegmentCount(10).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.NO_MEDIA_SEGMENT);
  }

  // The video reaches the attempt's first segment, at 30 s, and the audio's last packet starts at
  // 25 s. Every attempt from that segment reads no sample of the audio.
  @Test
  @DisplayName(
      "Should fail the attempt as a stream without samples when FFmpeg exits cleanly without a"
          + " media segment and the audio ends before the attempt's first segment")
  void shouldFailAsAStreamWithoutSamplesWhenNoneIsDeliveredAndTheAudioEndsBeforeTheFirstSegment() {
    var recording = recording(REPLACEMENT_COPY_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(prerollAloneOf(recording))
            .stderr(framecrcOfSourceStreamsEndingAt(30_000, AUDIO_SAMPLE_AT_25_SECONDS))
            .build();

    var producer = producerFor(process, recording).mediaSegmentCount(10).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(
            new StreamsWithoutSamples(
                List.of(new StreamWithoutSamples(1, Duration.ofSeconds(30)))));
  }

  private static byte[] prerollAloneOf(Recording recording) {
    var prerollEnd =
        recording.initializationSegment().byteLength()
            + recording.discardedPreroll().stream().mapToLong(SegmentSummary::byteLength).sum();
    return Arrays.copyOf(bytesOf(recording.file()), Math.toIntExact(prerollEnd));
  }

  // The video's last packet is a keyframe at the millisecond, and the audio's last packet starts
  // at the sample of 48 kHz.
  private static String framecrcOfSourceStreamsEndingAt(long videoMillis, long audioSample) {
    return """
    Stream mapping:
      Stream #0:0 -> #1:0 (copy)
      Stream #0:1 -> #1:1 (copy)
    #tb 0: 1/1000
    #tb 1: 1/48000
    """
        + "0, "
        + videoMillis
        + ", "
        + videoMillis
        + ", 40, 1000, 0x0a1b2c3d\n"
        + "1, "
        + audioSample
        + ", "
        + audioSample
        + ", 1024, 300, 0x0a1b2c3d\n";
  }

  @Test
  @DisplayName(
      "Should fail the attempt and deliver nothing further when the sink does not accept a"
          + " segment")
  void shouldFailTheAttemptAndDeliverNothingFurtherWhenTheSinkDoesNotAcceptASegment() {
    var recording = recording(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    sink.refusing(3);

    var producer = producerFor(process, recording).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.SEGMENT_NOT_ACCEPTED);
    assertThat(failure.detail()).contains("segment2.m4s");
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
  }

  @Test
  @DisplayName("Should fail the attempt and end FFmpeg when its output cannot be read")
  void shouldFailTheAttemptAndEndFfmpegWhenItsOutputCannotBeRead() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .failReadAfter(recording.initializationSegment().byteLength() + 100)
            .build();

    var producer = producerFor(process, recording).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.OUTPUT_UNREADABLE);
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @Test
  @DisplayName("Should fail the attempt and end FFmpeg when reading its output throws unexpectedly")
  void shouldFailTheAttemptAndEndFfmpegWhenReadingItsOutputThrowsUnexpectedly() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .failReadAfter(recording.initializationSegment().byteLength() + 100)
            .failReadWith(new IllegalStateException("scripted defect"))
            .build();

    var producer = producerFor(process, recording).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.UNEXPECTED_ERROR);
    assertThat(failure.detail()).contains("scripted defect");
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @Test
  @DisplayName(
      "Should fail the attempt and end FFmpeg when the wait for FFmpeg's exit at the advertised end"
          + " throws unexpectedly")
  void shouldFailTheAttemptAndEndFfmpegWhenTheWaitForItsExitAtTheAdvertisedEndThrows() {
    var recording = recording("06-encode-audio-tail.fmp4");
    var bytes = bytesOf(recording.file());
    var process =
        ScriptedProcess.builder()
            .output(bytes)
            .pauseAfter(bytes.length)
            .failExitWaitWith(new IllegalStateException("scripted defect"))
            .build();

    var producer = producerEndingAtTwelveSeconds(process, recording).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.UNEXPECTED_ERROR);
    assertThat(failure.detail()).contains("scripted defect");
    assertThat(process.wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName("Should fail the attempt and end FFmpeg when the sink throws an error")
  void shouldFailTheAttemptAndEndFfmpegWhenTheSinkThrowsAnError() {
    var recording = recording(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    sink.failing(2, new OutOfMemoryError("scripted exhaustion"));

    var producer = producerFor(process, recording).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.UNEXPECTED_ERROR);
    assertThat(failure.detail()).contains("scripted exhaustion");
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
  }

  @Test
  @DisplayName(
      "Should settle only the stop and deliver nothing further when stopped while FFmpeg is"
          + " writing")
  void shouldSettleOnlyTheStopAndDeliverNothingFurtherWhenStoppedWhileFfmpegIsWriting() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(truncated(bytesOf(ENCODED_RECORDING)))
            .pauseAfter(insideThirdMediaSegment(recording))
            .resumesOnQuit(true)
            .exitCode(255)
            .build();
    var producer = producerFor(process, recording).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);

    producer.stop();

    assertThat(process.stdinText()).isEqualTo("q");
    assertThat(process.hasReadToEndOfOutput()).isTrue();
    assertThat(process.wasDestroyedForcibly()).isFalse();
    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
  }

  @Test
  @DisplayName("Should let FFmpeg finish quitting when its output breaks after a stop")
  void shouldLetFfmpegFinishQuittingWhenItsOutputBreaksAfterAStop() {
    var recording = recording(ENCODED_RECORDING);
    var recorded = bytesOf(ENCODED_RECORDING);
    var firstTwoSegmentsEnd = insideThirdMediaSegment(recording) - 10;
    var output =
        IsoBoxes.concat(
            Arrays.copyOf(recorded, firstTwoSegmentsEnd),
            IsoBoxes.box("free", new byte[16]),
            Arrays.copyOfRange(recorded, firstTwoSegmentsEnd, recorded.length));
    var process =
        ScriptedProcess.builder()
            .output(output)
            .pauseAfter(firstTwoSegmentsEnd)
            .resumesOnQuit(true)
            .build();
    var producer = producerFor(process, recording).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);

    producer.stop();

    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
    assertThat(process.hasReadToEndOfOutput()).isTrue();
    assertThat(process.wasDestroyedForcibly()).isFalse();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
  }

  @Test
  @DisplayName("Should settle only the stop when the output cannot be read after a stop")
  void shouldSettleOnlyTheStopWhenTheOutputCannotBeReadAfterAStop() {
    var recording = recording(ENCODED_RECORDING);
    var pause = insideThirdMediaSegment(recording);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(pause)
            .failReadAfter(pause + 100)
            .resumesOnQuit(true)
            .build();
    var producer = producerFor(process, recording).gracePeriod(Duration.ofMillis(100)).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);

    producer.stop();

    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
    assertThat(process.wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName(
      "Should destroy FFmpeg after the grace period when stopped and FFmpeg ignores the quit")
  void shouldDestroyFfmpegAfterTheGracePeriodWhenStoppedAndFfmpegIgnoresTheQuit() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    var producer = producerFor(process, recording).gracePeriod(Duration.ofMillis(100)).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);

    producer.stop();

    assertThat(process.stdinText()).isEqualTo("q");
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
  }

  @Test
  @DisplayName("Should destroy FFmpeg at once when the thread stopping the attempt is interrupted")
  void shouldDestroyFfmpegAtOnceWhenTheThreadStoppingTheAttemptIsInterrupted() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    var producer = producerFor(process, recording).gracePeriod(Duration.ofMinutes(10)).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    var stopping = Thread.ofVirtual().start(producer::stop);
    awaiting().until(() -> process.stdinText().equals("q"));

    stopping.interrupt();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
    assertThat(process.wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName(
      "Should cancel the delivery in flight and let FFmpeg exit when stopped while the sink holds a"
          + " segment")
  void shouldCancelTheDeliveryInFlightAndLetFfmpegExitWhenStoppedWhileTheSinkHoldsASegment()
      throws InterruptedException {
    var recording = recording(ENCODED_RECORDING);
    var output = bytesOf(ENCODED_RECORDING);
    // FFmpeg writes its last byte only once asked to quit and exits only once the reader has read
    // everything it wrote, as FFmpeg blocked on a full pipe does.
    var process =
        ScriptedProcess.builder()
            .output(output)
            .pauseAfter(output.length - 1)
            .resumesOnQuit(true)
            .build();
    sink.holding(2);
    var producer = producerFor(process, recording).gracePeriod(Duration.ofMinutes(10)).start();
    awaiting().until(sink::isHolding);

    var stopping = Thread.ofVirtual().start(producer::stop);

    assertThat(stopping.join(OUTCOME_LIMIT)).isTrue();
    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
    assertThat(process.stdinText()).isEqualTo("q");
    assertThat(process.hasReadToEndOfOutput()).isTrue();
    assertThat(process.wasDestroyedForcibly()).isFalse();
    assertThat(sink.wasCancelled()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
  }

  @RepeatedTest(50)
  @DisplayName(
      "Should settle only the stop when FFmpeg exits after its output ended while a stop awaits"
          + " the exit")
  void shouldSettleOnlyTheStopWhenFfmpegExitsAfterItsOutputEndedWhileAStopAwaitsTheExit()
      throws InterruptedException {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var producer = producerFor(process, recording).start();
    awaiting().until(process::hasReadToEndOfOutput);
    var stopping = Thread.ofVirtual().start(producer::stop);
    awaiting().until(() -> process.stdinText().equals("q"));

    process.exit();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
    assertThat(stopping.join(OUTCOME_LIMIT)).isTrue();
  }

  @Test
  @DisplayName("Should keep the completed outcome when stopped after the attempt completed")
  void shouldKeepTheCompletedOutcomeWhenStoppedAfterTheAttemptCompleted() {
    var recording = recording(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    var producer = producerFor(process, recording).start();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT);

    producer.stop();

    assertThat(process.stdinText()).isEmpty();
    assertThat(producer.outcome())
        .isCompletedWithValue(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName("Should ask FFmpeg to quit once when stopped twice")
  void shouldAskFfmpegToQuitOnceWhenStoppedTwice() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .resumesOnQuit(true)
            .build();
    var producer = producerFor(process, recording).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);

    producer.stop();
    producer.stop();

    assertThat(process.stdinText()).isEqualTo("q");
    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
  }

  @Test
  @DisplayName(
      "Should record the stop at once and settle it only once FFmpeg exits when a stop is"
          + " requested")
  void shouldRecordTheStopAtOnceAndSettleItOnlyOnceFfmpegExitsWhenAStopIsRequested()
      throws InterruptedException {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    sink.holding(2);
    var producer = producerFor(process, recording).gracePeriod(Duration.ofMinutes(10)).start();
    awaiting().until(sink::isHolding);

    var requesting = Thread.ofVirtual().start(producer::requestStop);

    assertThat(requesting.join(OUTCOME_LIMIT)).isTrue();
    awaiting().until(() -> sink.wasCancelled() && process.hasReadToEndOfOutput());
    assertThat(producer.outcome()).isNotDone();
    process.exit();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
    assertThat(process.stdinText()).isEqualTo("q");
    assertThat(process.wasDestroyedForcibly()).isFalse();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
  }

  @Test
  @DisplayName(
      "Should settle the stop and end FFmpeg when cancelling the delivery in flight throws"
          + " unexpectedly")
  void shouldSettleTheStopAndEndFfmpegWhenCancellingTheDeliveryInFlightThrowsUnexpectedly() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var held = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    SegmentSink brokenCancellation =
        (segment, cancellation) -> {
          if (!segment.name().equals("segment0.m4s")) {
            return;
          }

          cancellation.onCancel(() -> {
            throw new IllegalStateException("the cancellation broke");
          });
          held.countDown();
          awaitLatch(release);
        };
    var producer =
        producerFor(process, recording)
            .sink(brokenCancellation)
            .gracePeriod(Duration.ofMinutes(10))
            .start();
    awaitLatch(held);

    producer.requestStop();

    awaiting().until(process::wasDestroyedForcibly);
    release.countDown();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
  }

  @Test
  @DisplayName(
      "Should keep the recorded failure without asking FFmpeg to quit when stopped before the"
          + " failure settles")
  void shouldKeepTheRecordedFailureWithoutAskingFfmpegToQuitWhenStoppedBeforeTheFailureSettles()
      throws InterruptedException {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .lingersAfterKill(true)
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    sink.refusing(1);
    var producer = producerFor(process, recording).start();
    awaiting().until(process::wasDestroyedForcibly);

    var stopping = Thread.ofVirtual().start(producer::stop);

    assertThat(stopping.join(Duration.ofMillis(200))).isFalse();
    process.exit();
    assertThat(stopping.join(OUTCOME_LIMIT)).isTrue();
    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.SEGMENT_NOT_ACCEPTED);
    assertThat(process.stdinText()).isEmpty();
  }

  @Test
  @DisplayName("Should settle whichever of a stop and a failure is recorded first when they race")
  void shouldSettleWhicheverOfAStopAndAFailureIsRecordedFirstWhenTheyRace() throws Exception {
    var recording = recording(ENCODED_RECORDING);

    for (var iteration = 0; iteration < RACE_ITERATIONS; iteration++) {
      var process =
          ScriptedProcess.builder()
              .output(bytesOf(ENCODED_RECORDING))
              .pauseAfter(insideThirdMediaSegment(recording))
              .resumesOnQuit(true)
              .build();
      var start = new CyclicBarrier(2);
      var producer =
          producerFor(process, recording).sink(refusingTheFirstMediaSegmentAt(start)).start();

      awaitStart(start);
      producer.stop();

      var outcome = producer.outcome().get(OUTCOME_LIMIT.toSeconds(), TimeUnit.SECONDS);
      var stoppedFirst = outcome instanceof Stopped;
      assertThat(process.stdinText().equals("q"))
          .as("the stop asked FFmpeg to quit")
          .isEqualTo(stoppedFirst);
      assertThat(process.wasDestroyedForcibly())
          .as("the failure destroyed FFmpeg")
          .isEqualTo(!stoppedFirst);
      if (!stoppedFirst) {
        assertThat(outcome)
            .asInstanceOf(InstanceOfAssertFactories.type(Failed.class))
            .extracting(Failed::reason)
            .isEqualTo(ProducerFailure.SEGMENT_NOT_ACCEPTED);
      }
    }
  }

  // A sink that refuses the first media segment once the race's other side is ready.
  private static SegmentSink refusingTheFirstMediaSegmentAt(CyclicBarrier start) {
    return (segment, _) -> {
      if (!segment.name().equals("segment0.m4s")) {
        return;
      }

      awaitStart(start);
      throw new IllegalStateException("the server refused " + segment.name());
    };
  }

  @Test
  @DisplayName(
      "Should fail an encoded attempt as a short video sample when a video sample lasts less than"
          + " half a frame")
  void shouldFailAnEncodedAttemptAsAShortVideoSampleWhenAVideoSampleLastsLessThanHalfAFrame() {
    var process = ScriptedProcess.builder().output(outputWithAOneTickVideoSample()).build();

    var producer =
        producerOfOneSecondSegments(process)
            .encodedFrameRate(Optional.of(new OutputFrameRate(24_000, 1001)))
            .start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.SHORT_VIDEO_SAMPLE);
    assertThat(failure.detail()).contains("sample of 1 ticks");
    assertThat(process.wasDestroyedForcibly()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @Test
  @DisplayName("Should deliver a short video sample when the attempt copies the video")
  void shouldDeliverAShortVideoSampleWhenTheAttemptCopiesTheVideo() {
    var process = ScriptedProcess.builder().output(outputWithAOneTickVideoSample()).build();

    var producer = producerOfOneSecondSegments(process).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames())
        .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s", "segment2.m4s");
  }

  @Test
  @DisplayName(
      "Should complete an encoded attempt when its shortest video sample lasts half a frame")
  void shouldCompleteAnEncodedAttemptWhenItsShortestVideoSampleLastsHalfAFrame() {
    var output =
        IsoBoxes.oneSecondKeyframeFragments(
            List.of(List.of(1001, 1001), List.of(1001, 501, 1001), List.of(1001)));
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        producerOfOneSecondSegments(process)
            .encodedFrameRate(Optional.of(new OutputFrameRate(24_000, 1001)))
            .start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @ParameterizedTest(name = "FFmpeg ignores termination: {0}")
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should fail the attempt as an encoder stall when FFmpeg writes nothing while the producer"
          + " reads")
  void shouldFailTheAttemptAsAnEncoderStallWhenFfmpegWritesNothingWhileTheProducerReads(
      boolean ignoresTermination) {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .ignoresTermination(ignoresTermination)
            .build();

    var producer =
        producerFor(process, recording)
            .stallTimeout(Duration.ofMillis(200))
            .gracePeriod(Duration.ofMillis(200))
            .start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.ENCODER_STALLED);
    assertThat(process.wasTerminated()).isTrue();
    assertThat(process.wasDestroyedForcibly()).isEqualTo(ignoresTermination);
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
  }

  // The scripted FFmpeg has read one more byte at every count while it reads, and the watchdog
  // counts ten times within a stall timeout: thirty counts span three stall timeouts.
  @Test
  @DisplayName(
      "Should keep the attempt running when FFmpeg writes nothing for three stall timeouts while"
          + " its audio's input reads ahead and FFmpeg reads")
  void shouldKeepTheAttemptRunningWhenFfmpegWritesNothingWhileItsAudiosInputReadsAheadAndItReads() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    process.startReading();
    var stallTimeout = Duration.ofMillis(200);
    var producer =
        producerFor(process, recording).pipeline(READING_AHEAD).stallTimeout(stallTimeout).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    var pausedAt = System.nanoTime();
    var readAtThePause = process.bytesRead();

    awaiting().until(() -> process.bytesRead() >= readAtThePause + 30);

    assertThat(Duration.ofNanos(System.nanoTime() - pausedAt))
        .as("how long FFmpeg has written nothing")
        .isGreaterThan(stallTimeout.multipliedBy(2));
    assertThat(producer.outcome()).isNotDone();
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  // The watchdog dates the bytes that a count finds to that count, so it never fails an FFmpeg
  // that a count found reading within the stall timeout. The watchdog counts ten times within the
  // stall timeout, every 200 ms here, and an FFmpeg that stops reading is caught within one count
  // interval more than the stall timeout. That interval leaves the producer 200 ms to end FFmpeg
  // once the stall is decided.
  @Test
  @DisplayName(
      "Should fail the attempt as an encoder stall no sooner than the stall timeout after the count"
          + " that found FFmpeg's last read, and within one count interval more, when FFmpeg stops"
          + " reading while its audio's input reads ahead")
  void
      shouldFailTheAttemptOneStallTimeoutAfterTheCountThatFoundTheLastReadWhenFfmpegStopsReading() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    process.startReading();
    var stallTimeout = Duration.ofSeconds(2);
    var producer =
        producerFor(process, recording).pipeline(READING_AHEAD).stallTimeout(stallTimeout).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    var readAtThePause = process.bytesRead();
    awaiting().until(() -> process.bytesRead() >= readAtThePause + 3);

    process.stopReading();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.ENCODER_STALLED);
    assertThat(failure.detail())
        .isEqualTo(
            "FFmpeg wrote no output, and the worker counted no bytes that it read, for PT2S while"
                + " the producer read it");
    var fromTheCountThatFoundTheLastRead =
        Duration.ofNanos(
            process.terminatedAtNanos().orElseThrow() - process.lastReadCountedAtNanos());
    assertThat(fromTheCountThatFoundTheLastRead)
        .as("from the count that found FFmpeg's last read to the stall")
        .isGreaterThanOrEqualTo(stallTimeout)
        .isLessThan(stallTimeout.plus(stallTimeout.dividedBy(10)));
  }

  // A count that comes two stall timeouts after the one before it, as when the system does not run
  // the watchdog meanwhile, finds that the scripted FFmpeg read, as does every count after it. The
  // watchdog counts every 20 ms here.
  @Test
  @DisplayName(
      "Should keep the attempt running when a count of the bytes that FFmpeg has read comes later"
          + " than the stall timeout and finds that FFmpeg read, while its audio's input reads"
          + " ahead")
  void shouldKeepTheAttemptRunningWhenACountThatComesLaterThanTheStallTimeoutFindsThatFfmpegRead() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    process.startReading();
    var stallTimeout = Duration.ofMillis(200);
    var producer =
        producerFor(process, recording).pipeline(READING_AHEAD).stallTimeout(stallTimeout).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    process.delayNextCount(stallTimeout.multipliedBy(2));
    var readBeforeTheDelayedCount = process.bytesRead();

    awaiting()
        .until(() ->
            process.bytesRead() >= readBeforeTheDelayedCount + 3 || producer.outcome().isDone());

    assertThat(producer.outcome())
        .as("the attempt, after the delayed count and two more")
        .isNotDone();
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  // The scripted FFmpeg reads one more byte at every count, so a count taken while the worker
  // pauses FFmpeg would show in its bytes read. The watchdog counts every 200 ms here.
  @Test
  @DisplayName(
      "Should count none of the bytes that FFmpeg reads while the worker pauses it, and count them"
          + " again once it continues, when its audio's input reads ahead")
  void shouldCountNoBytesReadWhileTheWorkerPausesFfmpegWhenItsAudiosInputReadsAhead() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    var producer =
        producerFor(process, recording)
            .pipeline(READING_AHEAD)
            .stallTimeout(Duration.ofSeconds(2))
            .start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    awaiting().until(producer::pauseFfmpeg);

    process.startReading();

    await("no count of the bytes that FFmpeg read while the worker paused it")
        .during(Duration.ofMillis(600))
        .atMost(OUTCOME_LIMIT)
        .until(() -> process.bytesRead() == 0);
    producer.resumeFfmpeg();
    awaiting().until(() -> process.bytesRead() > 0);
    process.resume();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should fail the attempt as an encoder stall, without counting the bytes that FFmpeg reads,"
          + " when FFmpeg writes nothing and no input of its reads ahead")
  void shouldFailTheAttemptAsAnEncoderStallWithoutCountingReadsWhenNoInputReadsAhead() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    process.startReading();

    var producer = producerFor(process, recording).stallTimeout(Duration.ofMillis(200)).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.ENCODER_STALLED);
    assertThat(failure.detail())
        .isEqualTo("FFmpeg wrote no output for PT0.2S while the producer read it");
    assertThat(process.bytesRead()).as("the counts of the bytes that FFmpeg read").isZero();
    assertThat(producer.takeAdvancedBytesRead()).isEmpty();
  }

  // Outside Linux no count of the bytes that a process has read exists, so only output shows that
  // FFmpeg works.
  @Test
  @DisplayName(
      "Should fail the attempt as an encoder stall when FFmpeg writes nothing while its audio's"
          + " input reads ahead and the system counts no bytes read")
  void shouldFailTheAttemptAsAnEncoderStallWhenTheSystemCountsNoBytesReadWhileReadingAhead() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    var countingNoBytesRead =
        new ProcessLauncher() {
          @Override
          public Process launch(List<String> command, UUID jobAttemptId) {
            return process;
          }

          @Override
          public OptionalLong bytesRead(Process launched) {
            return OptionalLong.empty();
          }
        };

    var producer =
        producerFor(process, recording)
            .launcher(countingNoBytesRead)
            .pipeline(READING_AHEAD)
            .stallTimeout(Duration.ofMillis(200))
            .start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.ENCODER_STALLED);
    assertThat(producer.takeAdvancedBytesRead()).isEmpty();
  }

  // A launcher may hand the producer a process without a handle, as a wrapper of the JDK's process
  // does unless it passes the handle on. The system's count of its reads then names no process.
  @Test
  @DisplayName(
      "Should complete the attempt when its audio's input reads ahead and FFmpeg's process has no"
          + " handle to count its reads by")
  void shouldCompleteTheAttemptWhenFfmpegsProcessHasNoHandleToCountItsReadsBy() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).hasNoHandle(true).build();
    ProcessLauncher countingThroughTheSystem = (_, _) -> process;

    var producer =
        producerFor(process, recording)
            .launcher(countingThroughTheSystem)
            .pipeline(READING_AHEAD)
            .start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(producer.takeAdvancedBytesRead()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should complete the attempt and terminate FFmpeg at the advertised end when FFmpeg's process"
          + " has no handle")
  void shouldCompleteAndTerminateFfmpegAtTheAdvertisedEndWhenItsProcessHasNoHandle() {
    var recording = recording("06-encode-audio-tail.fmp4");
    var bytes = bytesOf(recording.file());
    var process =
        ScriptedProcess.builder().output(bytes).pauseAfter(bytes.length).hasNoHandle(true).build();

    var producer = producerEndingAtTwelveSeconds(process, recording).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(process.wasTerminated()).isTrue();
  }

  @Test
  @DisplayName(
      "Should fail the attempt as an encoder stall and terminate FFmpeg when FFmpeg's process has no"
          + " handle")
  void shouldFailAsAnEncoderStallAndTerminateFfmpegWhenItsProcessHasNoHandle() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .hasNoHandle(true)
            .build();

    var producer = producerFor(process, recording).stallTimeout(Duration.ofMillis(200)).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.ENCODER_STALLED);
    assertThat(process.wasTerminated()).isTrue();
  }

  @Test
  @DisplayName(
      "Should give the bytes that FFmpeg has read once they have grown, and nothing once FFmpeg"
          + " has stopped reading, when its audio's input reads ahead")
  void shouldGiveTheBytesThatFfmpegHasReadOnceTheyHaveGrownWhenItsAudiosInputReadsAhead() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    process.startReading();
    var producer = producerFor(process, recording).pipeline(READING_AHEAD).start();
    awaiting().until(() -> process.bytesRead() >= 3);

    var first = producer.takeAdvancedBytesRead();
    process.stopReading();
    var read = process.bytesRead();

    assertThat(first).isPresent();
    assertThat(first.getAsLong()).isBetween(1L, read);
    awaiting().until(() -> latestBytesRead(producer, first.getAsLong()) == read);
    assertThat(producer.takeAdvancedBytesRead()).as("the bytes read have not grown").isEmpty();
    process.resume();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT);
  }

  // The bytes read that the producer gives now, or those it gave before when none have grown.
  private static long latestBytesRead(Producer producer, long before) {
    return producer.takeAdvancedBytesRead().orElse(before);
  }

  @Test
  @DisplayName(
      "Should fail the attempt as an encoder stall when FFmpeg writes nothing while the producer"
          + " discards the preroll of a stream-copy replacement attempt")
  void
      shouldFailTheAttemptAsAnEncoderStallWhenFfmpegWritesNothingWhileTheProducerDiscardsThePrerollOfAStreamCopyReplacementAttempt() {
    var recording = recording("07-copy-seek30.fmp4");
    var recorded = bytesOf(recording.file());
    var process =
        ScriptedProcess.builder()
            .output(recorded)
            .pauseAfter(insideSecondPrerollFragment(recording, recorded))
            .build();

    var producer =
        producerFor(process, recording)
            .stallTimeout(Duration.ofMillis(200))
            .gracePeriod(Duration.ofMillis(200))
            .start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.ENCODER_STALLED);
    assertThat(process.wasTerminated()).isTrue();
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @Test
  @DisplayName(
      "Should cancel the delivery in flight before FFmpeg exits when FFmpeg stalls while the next"
          + " segment assembles")
  void
      shouldCancelTheDeliveryInFlightBeforeFfmpegExitsWhenFfmpegStallsWhileTheNextSegmentAssembles() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .ignoresTermination(true)
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    sink.holding(1);
    var producer =
        producerFor(process, recording)
            .stallTimeout(Duration.ofMillis(200))
            .gracePeriod(Duration.ofMinutes(10))
            .start();

    awaiting().until(sink::wasCancelled);

    assertThat(process.isAlive()).isTrue();
    awaiting().until(process::wasTerminated);
    process.exit();
    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.ENCODER_STALLED);
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @Test
  @DisplayName(
      "Should cancel the delivery in flight before FFmpeg exits when reading its output throws"
          + " unexpectedly")
  void shouldCancelTheDeliveryInFlightBeforeFfmpegExitsWhenReadingItsOutputThrowsUnexpectedly() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .failReadAfter(insideThirdMediaSegment(recording))
            .failReadWith(new IllegalStateException("scripted defect"))
            .lingersAfterKill(true)
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    sink.holding(1);
    var producer = producerFor(process, recording).start();

    awaiting().until(sink::wasCancelled);

    assertThat(process.isAlive()).isTrue();
    awaiting().until(process::wasDestroyedForcibly);
    process.exit();
    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.UNEXPECTED_ERROR);
    assertThat(sink.acceptedNames()).containsExactly("init.mp4");
  }

  @Test
  @DisplayName("Should not fail the attempt as an encoder stall while a segment awaits acceptance")
  void shouldNotFailTheAttemptAsAnEncoderStallWhileASegmentAwaitsAcceptance() {
    var recording = recording(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    sink.holding(1);
    var producer = producerFor(process, recording).stallTimeout(Duration.ofMillis(100)).start();
    awaiting().until(sink::isHolding);

    await()
        .during(Duration.ofMillis(500))
        .atMost(OUTCOME_LIMIT)
        .until(() -> !producer.outcome().isDone() && !process.wasTerminated());
    sink.release();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should complete the attempt when FFmpeg exits later than the stall timeout after its output"
          + " ends")
  void shouldCompleteTheAttemptWhenFfmpegExitsLaterThanTheStallTimeoutAfterItsOutputEnds() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var producer = producerFor(process, recording).stallTimeout(Duration.ofMillis(100)).start();
    awaiting().until(process::hasReadToEndOfOutput);

    await()
        .during(Duration.ofMillis(500))
        .atMost(OUTCOME_LIMIT)
        .until(() -> !producer.outcome().isDone() && !process.wasTerminated());
    process.exit();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  @Test
  @DisplayName(
      "Should fail the attempt, terminate FFmpeg and deliver no media segment that the end of the"
          + " output leaves open when FFmpeg does not exit within the grace period after its"
          + " output ends")
  void
      shouldFailTheAttemptTerminateFfmpegAndDeliverNoMediaSegmentThatTheEndOfTheOutputLeavesOpenWhenFfmpegDoesNotExitWithinTheGracePeriodAfterItsOutputEnds() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();

    var producer = producerFor(process, recording).gracePeriod(Duration.ofMillis(100)).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.PROCESS_DID_NOT_EXIT);
    assertThat(failure.detail()).contains("after its output ended");
    assertThat(process.wasTerminated()).isTrue();
    assertThat(process.wasDestroyedForcibly()).isFalse();
    assertThat(sink.acceptedNames()).containsExactlyElementsOf(allButTheLast(recording));
  }

  @Test
  @DisplayName(
      "Should fail the attempt as a truncated output and terminate FFmpeg when FFmpeg does not"
          + " exit within the grace period after its output ends inside a box")
  void
      shouldFailTheAttemptAsATruncatedOutputAndTerminateFfmpegWhenFfmpegDoesNotExitWithinTheGracePeriodAfterItsOutputEndsInsideABox() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(truncated(bytesOf(ENCODED_RECORDING)))
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();

    var producer = producerFor(process, recording).gracePeriod(Duration.ofMillis(100)).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.TRUNCATED_OUTPUT);
    assertThat(failure.detail()).contains("END_OF_FILE_IN_BOX_BODY");
    assertThat(process.wasTerminated()).isTrue();
    assertThat(process.wasDestroyedForcibly()).isFalse();
  }

  @Test
  @DisplayName(
      "Should destroy FFmpeg and settle the failure only once it has exited when FFmpeg ignores"
          + " termination after its output ends")
  void
      shouldDestroyFfmpegAndSettleTheFailureOnlyOnceItHasExitedWhenFfmpegIgnoresTerminationAfterItsOutputEnds() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .ignoresTermination(true)
            .lingersAfterKill(true)
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();

    var producer = producerFor(process, recording).gracePeriod(Duration.ofMillis(100)).start();

    awaiting().until(process::wasDestroyedForcibly);
    assertThat(process.wasTerminated()).isTrue();
    assertThat(producer.outcome()).isNotDone();
    process.exit();
    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.PROCESS_DID_NOT_EXIT);
  }

  @Test
  @DisplayName(
      "Should settle only the stop without terminating FFmpeg when a stop arrives while FFmpeg"
          + " outlives the grace period after its output ended")
  void
      shouldSettleOnlyTheStopWithoutTerminatingFfmpegWhenAStopArrivesWhileFfmpegOutlivesTheGracePeriodAfterItsOutputEnded() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .lingersAfterKill(true)
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var producer = producerFor(process, recording).gracePeriod(Duration.ofMillis(200)).start();
    awaiting().until(process::hasReadToEndOfOutput);

    producer.requestStop();

    // The exit wait that began when the output ended expires before the stop's forced kill.
    awaiting().until(process::wasDestroyedForcibly);
    await()
        .atMost(OUTCOME_LIMIT)
        .during(Duration.ofMillis(200))
        .until(() -> !process.wasTerminated());
    process.exit();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
    assertThat(process.stdinText()).isEqualTo("q");
  }

  @Test
  @DisplayName("Should not fail the attempt as an encoder stall once it is stopped")
  void shouldNotFailTheAttemptAsAnEncoderStallOnceItIsStopped() throws InterruptedException {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var producer =
        producerFor(process, recording)
            .stallTimeout(Duration.ofMillis(300))
            .gracePeriod(Duration.ofMinutes(10))
            .start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    var stopping = Thread.ofVirtual().start(producer::stop);
    awaiting().until(() -> process.stdinText().equals("q"));

    await()
        .during(Duration.ofMillis(600))
        .atMost(OUTCOME_LIMIT)
        .until(() -> !process.wasTerminated() && !process.wasDestroyedForcibly());
    process.exit();

    assertThat(stopping.join(OUTCOME_LIMIT)).isTrue();
    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
  }

  @Test
  @DisplayName("Should settle the stop only once FFmpeg has exited after a forced kill")
  void shouldSettleTheStopOnlyOnceFfmpegHasExitedAfterAForcedKill() throws InterruptedException {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .lingersAfterKill(true)
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var producer = producerFor(process, recording).gracePeriod(Duration.ofMillis(100)).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);

    var stopping = Thread.ofVirtual().start(producer::stop);

    awaiting().until(process::wasDestroyedForcibly);
    assertThat(stopping.join(Duration.ofMillis(200))).isFalse();
    assertThat(producer.outcome()).isNotDone();
    process.exit();
    assertThat(stopping.join(OUTCOME_LIMIT)).isTrue();
    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
  }

  @Test
  @DisplayName(
      "Should return from a second stop only after the first settles when stopped twice"
          + " concurrently")
  void shouldReturnFromASecondStopOnlyAfterTheFirstSettlesWhenStoppedTwiceConcurrently()
      throws InterruptedException {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(bytesOf(ENCODED_RECORDING))
            .pauseAfter(insideThirdMediaSegment(recording))
            .build();
    var producer = producerFor(process, recording).gracePeriod(Duration.ofMinutes(10)).start();
    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    var firstStop = Thread.ofVirtual().start(producer::stop);
    awaiting().until(() -> process.stdinText().equals("q"));
    var secondStop = Thread.ofVirtual().start(producer::stop);

    assertThat(secondStop.join(Duration.ofMillis(200))).isFalse();
    firstStop.interrupt();

    assertThat(secondStop.join(OUTCOME_LIMIT)).isTrue();
    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
    assertThat(process.stdinText()).isEqualTo("q");
  }

  // A thread that joins a future also runs what waits for that future. Two listeners wait here, so
  // the thread that settles the stop cannot take both from the thread that stops the producer.
  @Test
  @DisplayName("Should return from a stop when what listens for the outcome has not finished")
  void shouldReturnFromAStopWhenWhatListensForTheOutcomeHasNotFinished()
      throws InterruptedException {
    var process = ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    sink.holdingPastCancellation(0);
    var producer = producerFor(process, recording(ENCODED_RECORDING)).start();
    sink.awaitHeldDelivery();
    var listenersMayFinish = new Semaphore(0);
    producer.outcome().thenRun(listenersMayFinish::acquireUninterruptibly);
    producer.outcome().thenRun(listenersMayFinish::acquireUninterruptibly);
    process.exit();
    var stopping = Thread.ofVirtual().start(producer::stop);
    awaiting().until(() -> stopping.getState() == State.WAITING);

    sink.release();

    try {
      assertThat(stopping.join(OUTCOME_LIMIT)).isTrue();
    } finally {
      listenersMayFinish.release(2);
    }
  }

  @Test
  @DisplayName(
      "Should settle the stop when stopped while the sink holds the last segment of an exited"
          + " FFmpeg")
  void shouldSettleTheStopWhenStoppedWhileTheSinkHoldsTheLastSegmentOfAnExitedFfmpeg() {
    var recording = recording(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    sink.holding(recording.segments().size());
    var producer = producerFor(process, recording).start();
    awaiting().until(sink::isHolding);

    producer.stop();
    sink.release();

    assertThat(process.stdinText()).isEmpty();
    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
  }

  // The sink holds the media segment before the last, so the reader reads the last segment's
  // fragments to the end of the output while that delivery awaits acceptance.
  @Test
  @DisplayName(
      "Should settle the stop and deliver no further media segment when stopped while the end of"
          + " the output awaits the acceptance of the media segment in delivery")
  void
      shouldSettleTheStopAndDeliverNoFurtherMediaSegmentWhenStoppedWhileTheEndOfTheOutputAwaitsTheAcceptanceOfTheMediaSegmentInDelivery() {
    var recording = recording(ENCODED_RECORDING);
    var process = ScriptedProcess.builder().output(bytesOf(ENCODED_RECORDING)).build();
    var deliveryBeforeTheLast = recording.segments().size() - 1;
    sink.holding(deliveryBeforeTheLast);
    var producer = producerFor(process, recording).start();
    awaiting().until(process::hasReadToEndOfOutput);
    awaiting().until(() -> process.reader().map(Thread::getState).orElseThrow() == State.WAITING);

    producer.stop();
    sink.release();

    assertThat(producer.outcome()).isCompletedWithValue(new Stopped());
    assertThat(sink.startedNames())
        .containsExactlyElementsOf(uploadNames(recording).subList(0, deliveryBeforeTheLast + 1));
  }

  @Test
  @DisplayName(
      "Should settle only the stop when stopped while FFmpeg has not exited after its output ends"
          + " and FFmpeg then exits non-zero")
  void
      shouldSettleOnlyTheStopWhenStoppedWhileFfmpegHasNotExitedAfterItsOutputEndsAndFfmpegThenExitsNonZero() {
    var recording = recording(ENCODED_RECORDING);
    var process =
        ScriptedProcess.builder()
            .output(outputEndingInsideTheThirdMediaSegment(recording))
            .exitCode(KILLED_EXIT_CODE)
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var producer = producerFor(process, recording).start();
    assertThat(process.exitAwaitedWithinABound()).succeedsWithin(OUTCOME_LIMIT);

    producer.requestStop();
    process.exit();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      assertThat(latch.await(OUTCOME_LIMIT.toSeconds(), TimeUnit.SECONDS))
          .as("the latch opened")
          .isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while awaiting a latch", e);
    }
  }

  // The reader takes FFmpeg's output up to this offset and no further, so FFmpeg blocks on the
  // pipe.
  private static void assertReaderStopsAt(ScriptedProcess process, int offset) {
    awaiting().until(() -> process.bytesTaken() == offset);
    await()
        .during(Duration.ofMillis(200))
        .atMost(OUTCOME_LIMIT)
        .until(() -> process.bytesTaken() == offset);
  }

  // Stops an attempt of nearlyCappedSegments() that has filled its own budget while its sink holds
  // its first media segment past the cancellation, as an upload slow to abandon would.
  private HeldStop stopHoldingItsCancelledDelivery(SegmentMemoryBudget workerBudget) {
    var process =
        ScriptedProcess.builder()
            .output(nearlyCappedSegments())
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var heldSink = new RecordingSegmentSink().holdingPastCancellation(1);
    var producer =
        producerOfOneSecondSegments(process)
            .sink(heldSink)
            .memoryBudget(workerBudget)
            .gracePeriod(Duration.ofMinutes(10))
            .start();
    awaiting().until(() -> process.bytesTaken() == NEARLY_CAPPED_BUDGET_STOP);
    producer.requestStop();
    awaiting().until(heldSink::wasCancelled);
    return new HeldStop(process, heldSink, producer);
  }

  // Starts one attempt per slot, each filling its own budget while its sink holds its first media
  // segment.
  private List<BurstAttempt> startBurst(BurstStart burst) {
    return IntStream.range(0, BURST_SLOTS).mapToObj(slot -> startAttempt(burst, slot)).toList();
  }

  private BurstAttempt startAttempt(BurstStart burst, int slot) {
    var process =
        ScriptedProcess.builder()
            .output(burst.output())
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var attemptSink = sinkHoldingTheFirstMediaSegment(burst, slot);
    var producer =
        producerOfOneSecondSegments(process)
            .sink(attemptSink)
            .memoryBudget(burst.budget())
            .gracePeriod(Duration.ofMinutes(10))
            .start();
    return BurstAttempt.builder().process(process).sink(attemptSink).producer(producer).build();
  }

  // Alternate attempts hold that delivery past its cancellation, as an upload slow to abandon
  // would, when a later burst stops them.
  private static RecordingSegmentSink sinkHoldingTheFirstMediaSegment(BurstStart burst, int slot) {
    var attemptSink = new RecordingSegmentSink();
    if ((burst.burst() + slot) % 2 == 0) {
      return attemptSink.holdingPastCancellation(1);
    }

    return attemptSink.holding(1);
  }

  // Stops the attempts on another thread while the next ones start, as a burst of seeks does.
  private static List<BurstAttempt> stopAndStartTogether(
      List<BurstAttempt> stopping, Supplier<List<BurstAttempt>> starting)
      throws InterruptedException {
    var start = new CyclicBarrier(2);
    var stops =
        Thread.ofVirtual()
            .start(() -> {
              awaitStart(start);
              stopping.forEach(BurstAttempt::stop);
            });
    awaitStart(start);
    var started = starting.get();
    assertThat(stops.join(OUTCOME_LIMIT)).isTrue();
    return started;
  }

  // Each reader takes FFmpeg's output up to its own budget while its first media segment awaits
  // acceptance.
  private static void awaitEachReaderAtItsBudget(List<BurstAttempt> attempts) {
    attempts.forEach(attempt ->
        awaiting().until(() -> attempt.process().bytesTaken() == NEARLY_CAPPED_BUDGET_STOP));
  }

  // Returns once no reader has taken a byte for a while, as when each waits for memory.
  private static void awaitReadersWaiting(List<BurstAttempt> attempts) {
    var lastTaken = new AtomicReference<List<Integer>>(List.of());
    await()
        .atMost(OUTCOME_LIMIT)
        .pollInterval(POLL_INTERVAL)
        .during(Duration.ofMillis(200))
        .until(() -> {
          var taken = attempts.stream().map(attempt -> attempt.process().bytesTaken()).toList();
          return taken.equals(lastTaken.getAndSet(taken));
        });
  }

  private static void endStoppedAttempts(List<BurstAttempt> stopped) {
    stopped.forEach(attempt -> attempt.process().exit());
    assertThat(stopped)
        .allSatisfy(attempt ->
            assertThat(attempt.producer().outcome())
                .succeedsWithin(OUTCOME_LIMIT)
                .isEqualTo(new Stopped()));
  }

  // A lower bound of what the attempts charge the worker's budget at the moment between reading
  // every reader's progress and reading any stop flag. An active attempt's reader holds every box
  // it has begun to read that no returned delivery carried; a stopped attempt holds only its
  // deliveries that have not returned. A flag still clear after that moment means the attempt was
  // active at it, and returns counted later only lower the bound.
  private static long chargedAtLeast(List<BurstAttempt> attempts, List<Box> layout) {
    var progress =
        List.copyOf(attempts).stream()
            .map(attempt -> new ReaderProgress(attempt, attempt.process().bytesTaken()))
            .toList();
    var charged = progress.stream().mapToLong(read -> read.chargedBefore(layout)).sum();
    var released =
        progress.stream()
            .mapToLong(read -> heldByDeliveries(read.attempt().sink().returnedNames(), layout))
            .sum();
    return charged - released;
  }

  // The bytes of FFmpeg's output that deliveries of these segments of nearlyCappedSegments() hold:
  // each rebuilt media segment views the bytes of the fragments it was assembled from.
  private static long heldByDeliveries(List<String> names, List<Box> layout) {
    var boxesOfEachDelivery =
        Map.of(
            "init.mp4", layout.subList(0, 2),
            "segment0.m4s", layout.subList(2, 8),
            "segment1.m4s", layout.subList(8, 14),
            "segment2.m4s", layout.subList(14, 16));
    return names.stream()
        .flatMap(name -> boxesOfEachDelivery.get(name).stream())
        .mapToLong(Box::size)
        .sum();
  }

  // Nothing the producer reserved in the worker's budget is still reserved, and it released
  // nothing it did not reserve: the whole capacity is reservable at once, and not one byte more.
  // The last delivery releases its bytes just after the outcome can settle, hence the wait.
  private static void assertReleasesEveryReservedByte(SegmentMemoryBudget workerBudget) {
    awaiting().until(() -> workerBudget.tryReserveAtOnce(ONE_SLOT_CAPACITY));
    assertThat(workerBudget.tryReserveAtOnce(1)).as("a byte beyond the capacity").isFalse();
    workerBudget.release(ONE_SLOT_CAPACITY);
  }

  // The heap that live objects occupy once a full collection has freed every unreachable one.
  private static long liveHeapBytes() {
    var memory = ManagementFactory.getMemoryMXBean();
    memory.gc();
    return memory.getHeapMemoryUsage().getUsed();
  }

  private static ConditionFactory awaiting() {
    return await().atMost(OUTCOME_LIMIT).pollInterval(POLL_INTERVAL);
  }

  // An encoded recording's producer checks its video samples against the frame rate it forced.
  private Producer.ProducerBuilder producerFor(ScriptedProcess process, Recording recording) {
    var encodedFrameRate = Optional.<OutputFrameRate>empty();
    if (recording.encoder().isPresent()) {
      encodedFrameRate = Optional.of(recording.source().videoFrameRate());
    }

    return producerLaunching(process)
        .encodedFrameRate(encodedFrameRate)
        .videoDecision(VideoDecisionFixtures.forRecording(recording))
        .intervals(SegmentIntervals.onPlainGrid(recording.period()))
        .startSequenceNumber(recording.startSequenceNumber());
  }

  // A producer of this process's output, with its own budget and generous bounds, to adjust.
  private Producer.ProducerBuilder producerLaunching(ScriptedProcess process) {
    return Producer.builder()
        .launcher(new ScriptedProcessLauncher(_ -> process))
        .pipeline(new FfmpegPipeline.SingleProcess(List.of("ffmpeg")))
        .jobAttemptId(JOB_ATTEMPT_ID)
        .gracePeriod(Duration.ofSeconds(5))
        .stallTimeout(Duration.ofMinutes(1))
        .encodedFrameRate(Optional.<OutputFrameRate>empty())
        .videoDecision(
            VideoDecisionFixtures.copyOf(RecordingFixtures.ENCODED_RECORDING_CODEC_STRING))
        .paddedAudioEnd(Optional.empty())
        .memoryBudget(SegmentMemoryBudget.forSlots(1))
        .pauses(new ProducerPauses())
        .sink(sink)
        .clock(MonotonicClock.system());
  }

  // Replays the recording through a producer and waits for its outcome, whichever it is.
  private AttemptOutcome deliverEverySegmentOf(Recording recording) {
    var process = ScriptedProcess.builder().output(bytesOf(recording.file())).build();
    var producer = producerFor(process, recording).start();
    return assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).actual();
  }

  // Replays the recording through a producer of its own and returns what its sink accepted.
  private RecordingSegmentSink deliveredBy(Recording recording) {
    var deliveries = new RecordingSegmentSink();
    var process = ScriptedProcess.builder().output(bytesOf(recording.file())).build();
    var producer = producerFor(process, recording).sink(deliveries).start();
    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    return deliveries;
  }

  private static List<Sample> deliveredVideoSamplesOf(RecordingSegmentSink deliveries) {
    return deliveries.acceptedNames().stream()
        .filter(name -> name.startsWith("segment"))
        .flatMap(name -> videoSamplesOf(deliveries, name).stream())
        .toList();
  }

  // Whether a sample of 4-byte length-prefixed HEVC NAL units holds a VPS, an SPS or a PPS.
  private static boolean holdsParameterSet(ByteBuffer sample) {
    var data = sample.duplicate();
    while (data.remaining() >= Integer.BYTES) {
      var length = data.getInt();
      var type = (data.get(data.position()) >> 1) & 0x3F;
      if (type == HevcCopies.VPS || type == HevcCopies.SPS || type == HevcCopies.PPS) {
        return true;
      }

      data.position(data.position() + length);
    }

    return false;
  }

  // The samples of the delivered media segment, read after the initialization segment.
  // A fragment of one audio sample of 0.5 s and this many bytes of mdat beyond the sample.
  private static byte[] audioOnlyFragment(long audioTime, int paddingBytes) {
    return IsoBoxes.concat(
        IsoBoxes.moof(
            IsoBoxes.audioTraf()
                .baseMediaDecodeTime(audioTime)
                .sampleDurations(List.of(24_000))
                .build()),
        IsoBoxes.mdat(1 + paddingBytes));
  }

  // What the reader admits for a fragment: its bytes and the heap of its samples.
  private static long heldBytesOf(byte[] fragment, int sampleCount) {
    return fragment.length + sampleCount * HEAP_BYTES_PER_SAMPLE;
  }

  private static Movie mediaSegmentOf(RecordingSegmentSink deliveries, String name) {
    return Mp4Samples.read(
        IsoBoxes.concat(deliveries.contentOf("init.mp4"), deliveries.contentOf(name)));
  }

  private static List<Sample> videoSamplesOf(RecordingSegmentSink deliveries, String name) {
    var segment = mediaSegmentOf(deliveries, name);
    return segment.samplesOf(segment.videoTrack());
  }

  private static List<Sample> audioSamplesOf(RecordingSegmentSink deliveries, String name) {
    var segment = mediaSegmentOf(deliveries, name);
    if (!segment.hasAudio()) {
      return List.of();
    }

    return segment.samplesOf(segment.audioTrack());
  }

  private List<Long> videoDecodeTimesOf(String name) {
    return videoSamplesOf(sink, name).stream().map(Sample::decodeTime).toList();
  }

  private List<Long> audioDecodeTimesOf(String name) {
    return audioSamplesOf(sink, name).stream().map(Sample::decodeTime).toList();
  }

  private static int numberOf(String mediaSegmentName) {
    return Integer.parseInt(
        mediaSegmentName.substring("segment".length(), mediaSegmentName.indexOf(".")));
  }

  private List<String> mediaSegmentNames() {
    return sink.acceptedNames().stream().filter(name -> name.startsWith("segment")).toList();
  }

  private static Failed failureOf(Producer producer) {
    return assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .asInstanceOf(InstanceOfAssertFactories.type(Failed.class))
        .actual();
  }

  // An offset inside the first fragment of the third media segment, before it is complete.
  private static int insideThirdMediaSegment(Recording recording) {
    return offsetOfMediaSegment(recording, 2) + 10;
  }

  // Ten bytes into the media segment at this position, so the segment before it has closed.
  private static int insideMediaSegment(Recording recording, int position) {
    return offsetOfMediaSegment(recording, position) + 10;
  }

  private static byte[] unsizedBoxAfterTheFragmentOpeningSegment1(Recording recording) {
    var recorded = bytesOf(recording.file());
    var openingSegment1 = endOfFragmentAt(recorded, offsetOfMediaSegment(recording, 1));
    return IsoBoxes.concat(Arrays.copyOf(recorded, openingSegment1), IsoBoxes.header(0, "moof"));
  }

  private static ScriptedProcess exitingCleanlyWithARecordOfEachStream(byte[] output) {
    return ScriptedProcess.builder()
        .output(output)
        .exitTiming(ExitTiming.AT_LAUNCH)
        .stderr(FramecrcFixtures.VIDEO_AND_AUDIO_WITH_A_RECORD_OF_EACH)
        .build();
  }

  // Where the media segment at this position starts in a recording without preroll.
  private static int offsetOfMediaSegment(Recording recording, int position) {
    var earlierSegments =
        recording.segments().stream().limit(position).mapToLong(SegmentSummary::byteLength).sum();
    return Math.toIntExact(recording.initializationSegment().byteLength() + earlierSegments);
  }

  // The recording up to the end of the second fragment of its third media segment, so that the
  // output ends on a box boundary inside that segment, as it does when FFmpeg is killed there.
  private static byte[] outputEndingInsideTheThirdMediaSegment(Recording recording) {
    var output = bytesOf(recording.file());
    var endOfItsFirstFragment = endOfFragmentAt(output, offsetOfMediaSegment(recording, 2));
    return Arrays.copyOf(output, endOfFragmentAt(output, endOfItsFirstFragment));
  }

  // An offset inside the second fragment of a recording whose preroll follows its initialization
  // segment.
  private static int insideSecondPrerollFragment(Recording recording, byte[] recorded) {
    assertThat(recording.discardedPreroll())
        .singleElement()
        .satisfies(preroll -> {
          assertThat(preroll.firstFragmentIndex()).isZero();
          assertThat(preroll.fragmentCount()).isGreaterThanOrEqualTo(2);
        });
    var firstPrerollFragment = Math.toIntExact(recording.initializationSegment().byteLength());
    return endOfFragmentAt(recorded, firstPrerollFragment) + 10;
  }

  private static int startOfTheLastFragment(byte[] output) {
    return TopLevelBoxes.of(output).stream()
        .filter(box -> box.type().equals("moof"))
        .reduce((_, later) -> later)
        .orElseThrow()
        .start();
  }

  // Where the mdat that follows the moof at this offset ends.
  private static int endOfFragmentAt(byte[] output, int moofOffset) {
    return TopLevelBoxes.of(output).stream()
        .filter(box -> box.start() > moofOffset && box.type().equals("mdat"))
        .findFirst()
        .orElseThrow()
        .end();
  }

  // Three 1 s segments of 23.976 fps video in which the second segment's first fragment holds a
  // 1-tick sample, as FFmpeg writes after SVT-AV1 emits packets out of decode order.
  private static byte[] outputWithAOneTickVideoSample() {
    return IsoBoxes.oneSecondKeyframeFragments(
        List.of(List.of(1001, 1001), List.of(1001, 1, 1001), List.of(1001)));
  }

  // A movie without a sound track, whose segments close at the keyframe that opens the next.
  private static byte[] videoOnlyMoov() {
    return IsoBoxes.moov(IsoBoxes.Track.video().build());
  }

  // Three 1 s segments of three 40 MiB keyframe fragments each, nearly the segment cap: while the
  // first awaits acceptance, the second fills the rest of the budget.
  private static byte[] nearlyCappedSegments() {
    return IsoBoxes.concat(IsoBoxes.ftyp(), videoOnlyMoov(), nearlyCappedFragmentsFrom(0));
  }

  // The fragments of nearlyCappedSegments() from this media time in the 24 kHz video timescale.
  private static byte[] nearlyCappedFragmentsFrom(long startTime) {
    return IsoBoxes.concat(
        keyframeFragment(startTime),
        keyframeFragment(startTime + 6_000),
        keyframeFragment(startTime + 12_000),
        keyframeFragment(startTime + 24_000),
        keyframeFragment(startTime + 30_000),
        keyframeFragment(startTime + 36_000),
        keyframeFragment(startTime + 48_000));
  }

  private Producer.ProducerBuilder producerOfOneSecondSegments(ScriptedProcess process) {
    return producerLaunching(process)
        .intervals(SegmentIntervals.onPlainGrid(1))
        .startSequenceNumber(0);
  }

  // The parameter-set record with an array of one SEI message between its VPS and its SPS.
  private static byte[] recordWithSeiArray(int seiNalUnitType) {
    var seiArray = "%02X0001000%d%02X0105".formatted(seiNalUnitType, 3, seiNalUnitType << 1);
    return HexFormat.of()
        .parseHex(HVCC_FIELDS + "04" + HVCC_VPS_ARRAY + seiArray + HVCC_SPS_PPS_ARRAYS);
  }

  // An hvc1 sample entry whose record is followed by a pasp box.
  private static byte[] hvc1Entry(byte[] hvcCBody) {
    return IsoBoxes.box(
        "hvc1",
        new byte[78],
        IsoBoxes.box("hvcC", hvcCBody),
        IsoBoxes.box("pasp", IsoBoxes.u32(1), IsoBoxes.u32(1)));
  }

  private static byte[] hevcInitializationSegment(byte[] videoSampleEntry) {
    return IsoBoxes.concat(
        IsoBoxes.ftyp(),
        IsoBoxes.moov(
            IsoBoxes.Track.video().sampleEntry(videoSampleEntry).build(),
            IsoBoxes.Track.audio().build()));
  }

  /**
   * One fragment of a 1 s period: one-byte video samples back to back from this time in the 24 kHz
   * video timescale, one unless given, each lasting one second unless given, the first a keyframe
   * or not, and a keyframe at the given position after it, if any; then one-byte audio samples back
   * to back from their start in the 48 kHz audio timescale, lasting as given, followed in the mdat
   * by any padding given.
   */
  @Builder
  private record TimedFragment(
      long videoTime,
      long videoDuration,
      int videoSampleCount,
      boolean keyframe,
      OptionalInt keyframeInside,
      long audioStart,
      List<Integer> audioDurations,
      int paddingBytes) {

    static TimedFragmentBuilder keyframeAt(long videoTime) {
      return frameAt(videoTime).keyframe(true);
    }

    static TimedFragmentBuilder frameAt(long videoTime) {
      return builder()
          .videoTime(videoTime)
          .videoDuration(24_000)
          .videoSampleCount(1)
          .keyframe(false)
          .keyframeInside(OptionalInt.empty())
          .audioDurations(List.of());
    }

    byte[] bytes() {
      var video =
          IsoBoxes.videoTraf()
              .baseMediaDecodeTime(videoTime)
              .sampleDurations(
                  Collections.nCopies(videoSampleCount, Math.toIntExact(videoDuration)));
      if (keyframeInside.isPresent()) {
        video.flagsOfEachSample(
            IntStream.range(0, videoSampleCount).mapToObj(this::flagsOfVideoSample).toList());
      }

      if (keyframeInside.isEmpty() && keyframe) {
        video.firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS);
      }

      if (audioDurations.isEmpty()) {
        return IsoBoxes.concat(
            IsoBoxes.moof(video.build()), IsoBoxes.mdat(videoSampleCount + paddingBytes));
      }

      var audio =
          IsoBoxes.audioTraf().baseMediaDecodeTime(audioStart).sampleDurations(audioDurations);
      return IsoBoxes.concat(
          IsoBoxes.moof(video.build(), audio.build()),
          IsoBoxes.mdat(videoSampleCount + audioDurations.size() + paddingBytes));
    }

    private int flagsOfVideoSample(int sample) {
      if ((sample == 0 && keyframe) || keyframeInside.equals(OptionalInt.of(sample))) {
        return IsoBoxes.SYNC_SAMPLE_FLAGS;
      }

      return IsoBoxes.NON_SYNC_SAMPLE_FLAGS;
    }

    static final class TimedFragmentBuilder {

      TimedFragmentBuilder audioFrom(long start, Integer... durations) {
        return audioStart(start).audioDurations(List.of(durations));
      }
    }
  }

  /**
   * Outputs of 1 s segments in which one unit closes segments 0, 1 and 2 together, and a fragment
   * that segment 0 takes samples from carries a large mdat. Segment 0's first audio sample arrives
   * after segment 1's keyframe, so that the video's lead keeps segments 0 and 1 awaiting audio
   * until segment 2 has closed.
   */
  private enum ThreeSegmentsClosedTogether {
    BY_THE_END_OF_THE_OUTPUT,
    BY_A_LATER_SEGMENTS_AUDIO,
    // The skipping fragment also carries segment 0's second audio sample, beside a large mdat.
    BY_A_KEYFRAME_THAT_SKIPS_A_SEGMENT;

    static final int PADDING_BYTES = 32 * 1024 * 1024;

    // Builds the output on each call, so that the scripted process holds its only copy.
    byte[] bytes() {
      var segmentsZeroToTwo =
          IsoBoxes.concat(
              IsoBoxes.ftyp(),
              IsoBoxes.videoAndAudioMoov(),
              TimedFragment.keyframeAt(0)
                  .videoDuration(12_000)
                  .paddingBytes(PADDING_BYTES)
                  .build()
                  .bytes(),
              TimedFragment.keyframeAt(24_000).videoDuration(12_000).build().bytes(),
              audioOnlyFragment(0, 0),
              TimedFragment.keyframeAt(48_000).videoDuration(12_000).build().bytes());
      return switch (this) {
        case BY_THE_END_OF_THE_OUTPUT -> segmentsZeroToTwo;
        case BY_A_LATER_SEGMENTS_AUDIO ->
            IsoBoxes.concat(
                segmentsZeroToTwo,
                TimedFragment.keyframeAt(72_000).videoDuration(6_000).build().bytes(),
                audioOnlyFragment(144_000, 0));
        case BY_A_KEYFRAME_THAT_SKIPS_A_SEGMENT ->
            IsoBoxes.concat(
                segmentsZeroToTwo,
                TimedFragment.keyframeAt(96_000)
                    .videoDuration(6_000)
                    .audioFrom(24_000, 24_000)
                    .paddingBytes(PADDING_BYTES)
                    .build()
                    .bytes());
      };
    }
  }

  /**
   * An output of 1 s segments in which segment 0's second audio sample arrives in an audio-only
   * fragment with a large mdat after segment 1's keyframe, so that segment 1 holds that fragment
   * but takes nothing from it. It pauses once segment 1's first audio sample has closed segment 0,
   * while segment 1 still awaits its audio and segment 2 is open.
   *
   * @param heldAtPause what the fragments segments 1 and 2 take hold, their bytes and their
   *     samples' heap
   */
  private record LateAudioOfADeliveredSegment(byte[] bytes, int pauseOffset, long heldAtPause) {

    static final int PADDING_BYTES = 32 * 1024 * 1024;

    // Builds the output here so that the scripted process holds its only copy.
    static LateAudioOfADeliveredSegment build() {
      var segmentOneKeyframe = TimedFragment.keyframeAt(24_000).videoDuration(12_000).build();
      var segmentTwoKeyframe = TimedFragment.keyframeAt(48_000).videoDuration(12_000).build();
      var segmentOneAudio = audioOnlyFragment(48_000, 0);
      var beforePause =
          IsoBoxes.concat(
              IsoBoxes.ftyp(),
              IsoBoxes.videoAndAudioMoov(),
              TimedFragment.keyframeAt(0)
                  .videoDuration(12_000)
                  .audioFrom(0, 24_000)
                  .build()
                  .bytes(),
              segmentOneKeyframe.bytes(),
              audioOnlyFragment(24_000, PADDING_BYTES),
              segmentTwoKeyframe.bytes(),
              segmentOneAudio);
      return new LateAudioOfADeliveredSegment(
          IsoBoxes.concat(beforePause, audioOnlyFragment(72_000, 0)),
          beforePause.length,
          heldBytesOf(segmentOneKeyframe.bytes(), 1)
              + heldBytesOf(segmentTwoKeyframe.bytes(), 1)
              + heldBytesOf(segmentOneAudio, 1));
    }
  }

  /**
   * An output of a movie without a sound track whose fragments each hold one keyframe a second, so
   * that each fragment opens a segment of a 1 s period.
   */
  private record OneKeyframePerSecond(byte[] bytes, int initializationSegmentBytes, int fragments) {

    private static final int PAYLOAD_BYTES = 4096;

    static OneKeyframePerSecond of(int fragments) {
      var initializationSegment = IsoBoxes.concat(IsoBoxes.ftyp(), videoOnlyMoov());
      var output = new ByteArrayOutputStream();
      output.writeBytes(initializationSegment);
      for (var fragment = 0; fragment < fragments; fragment++) {
        output.writeBytes(keyframeFragment(fragment * 24_000L, PAYLOAD_BYTES));
      }

      return new OneKeyframePerSecond(
          output.toByteArray(), initializationSegment.length, fragments);
    }

    int endOf(int fragment) {
      return initializationSegmentBytes + (fragment + 1) * fragmentBytes();
    }

    // Reserves, as other attempts would, all of the budget but room for the first two fragments and
    // their one sample each, whose second closes segment 0; returns the bytes to release for those
    // attempts.
    long leavingRoomForTheFirstTwoFragmentsIn(SegmentMemoryBudget workerBudget) {
      var reserved = ONE_SLOT_CAPACITY - 2L * (fragmentBytes() + HEAP_BYTES_PER_SAMPLE);
      assertThat(workerBudget.tryReserveAtOnce(reserved)).isTrue();
      return reserved;
    }

    private int fragmentBytes() {
      return (bytes.length - initializationSegmentBytes) / fragments;
    }

    @Override
    public String toString() {
      return "OneKeyframePerSecond[" + fragments + " fragments]";
    }
  }

  /** An output of 1 s segments and where each of its fragments ends. */
  private record OneSecondSegments(byte[] bytes, List<Integer> fragmentEnds) {

    static OneSecondSegments of(byte[] moov, TimedFragment... fragments) {
      var output = new ByteArrayOutputStream();
      output.writeBytes(IsoBoxes.ftyp());
      output.writeBytes(moov);
      var ends = new ArrayList<Integer>();
      for (var fragment : fragments) {
        output.writeBytes(fragment.bytes());
        ends.add(output.size());
      }

      return new OneSecondSegments(output.toByteArray(), List.copyOf(ends));
    }

    int endOf(int fragment) {
      return fragmentEnds.get(fragment);
    }

    @Override
    public String toString() {
      return "OneSecondSegments[" + bytes.length + " bytes]";
    }
  }

  @Builder
  private record BurstStart(byte[] output, SegmentMemoryBudget budget, int burst) {}

  /** Hands each segment to another sink, and keeps the calls that the producer made, in order. */
  private record ListeningSink(
      RecordingSegmentSink sink, Consumer<ProducedSegment> onDelivered, List<String> calls)
      implements SegmentSink {

    private ListeningSink(RecordingSegmentSink sink, Consumer<ProducedSegment> onDelivered) {
      this(sink, onDelivered, new CopyOnWriteArrayList<>());
    }

    @Override
    public void deliver(ProducedSegment segment, DeliveryCancellation cancellation) {
      calls.add("deliver " + segment.name());
      sink.deliver(segment, cancellation);
    }

    @Override
    public void delivered(ProducedSegment segment) {
      calls.add("delivered " + segment.name());
      onDelivered.accept(segment);
    }
  }

  private record HeldStop(ScriptedProcess process, RecordingSegmentSink sink, Producer producer) {}

  // How many bytes of FFmpeg's output an attempt's reader had taken when the sampler read it.
  private record ReaderProgress(BurstAttempt attempt, int bytesTaken) {

    // What the attempt charges before its returned deliveries are subtracted.
    long chargedBefore(List<Box> layout) {
      if (attempt.isStopped()) {
        return heldByDeliveries(attempt.sink().startedNames(), layout);
      }

      return layout.stream()
          .filter(box -> box.hasBodyBegunAfter(bytesTaken))
          .mapToLong(Box::size)
          .sum();
    }
  }

  // An attempt of the burst test. The test marks it stopped before it asks the producer to stop, so
  // that the lower bound stops counting the reader's share no later than the producer releases it.
  private static final class BurstAttempt {

    private final ScriptedProcess process;
    private final RecordingSegmentSink sink;
    private final Producer producer;
    private final AtomicBoolean stopped = new AtomicBoolean();

    @Builder
    private BurstAttempt(ScriptedProcess process, RecordingSegmentSink sink, Producer producer) {
      this.process = process;
      this.sink = sink;
      this.producer = producer;
    }

    ScriptedProcess process() {
      return process;
    }

    RecordingSegmentSink sink() {
      return sink;
    }

    Producer producer() {
      return producer;
    }

    void stop() {
      stopped.set(true);
      producer.requestStop();
    }

    boolean isStopped() {
      return stopped.get();
    }
  }

  // A fragment of one-byte video samples of one tick each, the first with these flags, at this
  // time in the 24 kHz video timescale.
  private static byte[] manySampleFragment(long decodeTime, int samples, int firstSampleFlags) {
    return manySampleFragment(
        IsoBoxes.videoTraf()
            .baseMediaDecodeTime(decodeTime)
            .firstSampleFlags(firstSampleFlags)
            .sampleCount(samples));
  }

  // A fragment of the traf's video samples, of one tick each, and an mdat that holds their bytes.
  private static byte[] manySampleFragment(IsoBoxes.TrackFragment.TrackFragmentBuilder videoTraf) {
    var trackFragment = videoTraf.build();
    return IsoBoxes.concat(
        IsoBoxes.moof(trackFragment), IsoBoxes.mdat(trackFragment.sampleBytes()));
  }

  private static byte[] keyframeFragment(long presentationTime) {
    return keyframeFragment(presentationTime, NEARLY_CAPPED_FRAGMENT_PAYLOAD);
  }

  private static byte[] keyframeFragment(long presentationTime, int mediaDataPayload) {
    return IsoBoxes.concat(keyframeMoof(presentationTime), IsoBoxes.mdat(mediaDataPayload));
  }

  // A moof whose single video sample is a keyframe at this time in the 24 kHz video timescale.
  private static byte[] keyframeMoof(long presentationTime) {
    return IsoBoxes.moof(
        IsoBoxes.videoTraf()
            .baseMediaDecodeTime(presentationTime)
            .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
            .build());
  }

  // The output without the last bytes of its final box.
  private static byte[] truncated(byte[] output) {
    return Arrays.copyOf(output, output.length - 100);
  }

  // The names of the recording's segments without its last media segment, which is still open when
  // the output ends.
  private static List<String> allButTheLast(Recording recording) {
    var names = uploadNames(recording);
    return names.subList(0, names.size() - 1);
  }

  // Every segment the recording groups, in order, each with the length its delivery declared.
  private void assertDeliveredInOrder(Recording recording) {
    assertThat(sink.acceptedNames()).containsExactlyElementsOf(uploadNames(recording));
    assertThat(sink.accepted())
        .allSatisfy(
            accepted -> assertThat(accepted.contentLength()).isEqualTo(accepted.declaredLength()));
  }
}
