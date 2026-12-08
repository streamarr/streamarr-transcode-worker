package com.streamarr.transcode.engine;

import static com.streamarr.transcode.engine.InitializationSegmentFixtures.bytesOfInitializationSegment;
import static com.streamarr.transcode.engine.IsoBoxes.SYNC_SAMPLE_FLAGS;
import static com.streamarr.transcode.engine.IsoBoxes.concat;
import static com.streamarr.transcode.engine.IsoBoxes.ftyp;
import static com.streamarr.transcode.engine.IsoBoxes.moof;
import static com.streamarr.transcode.engine.IsoBoxes.moov;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.transcode.engine.AttemptOutcome.Completed;
import com.streamarr.transcode.engine.AttemptOutcome.Failed;
import com.streamarr.transcode.engine.IsoBoxes.Track;
import com.streamarr.transcode.engine.IsoBoxes.TrackFragment;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.fixtures.Mp4Samples;
import com.streamarr.transcode.fixtures.Mp4Samples.Movie;
import com.streamarr.transcode.fixtures.Mp4Samples.MovieFragment;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.With;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A rendition job's producer: one FFmpeg output holds the variant's video and every rendition's
 * audio, and the producer delivers each rendition's initialization segment beside the variant's.
 */
@Tag("UnitTest")
@DisplayName("Producer Rendition Tests")
class ProducerRenditionTest {

  private static final Duration OUTCOME_LIMIT = Duration.ofSeconds(10);
  private static final Duration POLL_INTERVAL = Duration.ofMillis(5);
  private static final UUID JOB_ATTEMPT_ID =
      UUID.fromString("5d3c6f1e-2b4a-4c8d-9e7f-0a1b2c3d4e5f");
  private static final SourceEnd NOTHING_READ_FROM_THE_SOURCE =
      new SourceEnd(List.of(), Optional.empty());
  private static final long SERVER_SEGMENT_CAP_BYTES = 128L * 1024 * 1024;
  private static final long ONE_SLOT_CAPACITY = 2 * SERVER_SEGMENT_CAP_BYTES;

  // The recorded rendition output: libx264 at a 12 288 Hz timescale, then AAC and AC-3 at 48 kHz
  // and FLAC at 44.1 kHz, each with FFmpeg's own output of that track alone.
  private static final String RENDITION_OUTPUT = "renditions-libx264-aac-ac3-flac.mp4";
  private static final String VIDEO_ALONE = "track-libx264.mp4";
  private static final List<Rendition> RENDITIONS =
      List.of(
          new Rendition("aac-stereo", 48_000, "track-aac.mp4"),
          new Rendition("ac3-surround", 48_000, "track-ac3.mp4"),
          new Rendition("flac-lossless", 44_100, "track-flac.mp4"));
  private static final List<String> LABELS = RENDITIONS.stream().map(Rendition::label).toList();
  private static final long VIDEO_TIMESCALE = 12_288;
  private static final int SECONDS = 3;
  private static final List<Integer> LATER_SEGMENTS = List.of(5, 6, 7, 8);

  // A one-rendition job's output: IsoBoxes' 24 kHz H.264 video and a 48 kHz sound track.
  private static final String STEREO = "stereo";
  private static final int STEREO_TRACK = 2;
  private static final int STEREO_VIDEO_TIMESCALE = 24_000;
  private static final int SOUND_TIMESCALE = 48_000;
  private static final int MEBIBYTE = 1024 * 1024;
  private static final String COMMENTARY = "commentary";
  private static final String DESCRIPTION = "description";
  // AAC frames of 1,024 samples at 48 kHz, 47 of whose grid times fall in each 1 s segment from
  // a start before 512.
  private static final long AAC_FRAME = 1_024;
  private static final int AAC_FRAMES_PER_SEGMENT = 47;
  // A copy whose Matroska source starts it at 10 ms.
  private static final long COMMENTARY_START = 480;
  // FLAC frames of 4,608 samples at 44.1 kHz, ten of whose grid times fall in each 1 s segment.
  private static final long FLAC_FRAME = 4_608;
  private static final int FLAC_FRAMES_PER_SEGMENT = 10;
  private static final int FLAC_RATE = 44_100;
  // A dfLa's STREAMINFO block: 4,608-sample blocks of 16-bit stereo at 44.1 kHz.
  private static final String FLAC_STREAMINFO =
      "80000022" + "12001200" + "000000000000" + "0AC442F000000000" + "00".repeat(16);
  // A fixed block size frame's header: block size code 5 (4,608), frame number 0 and a CRC-8.
  private static final String FLAC_FRAME_HEADER = "FFF850180042";

  // The synthetic AV1 encode of SegmentAssemblerAv1SequenceHeaderTest: av01.0.08M.08, whose
  // in-band sequence header the av1C already holds.
  private static final String AV1_CODEC_STRING = "av01.0.08M.08";
  private static final String AV1C_FIELDS = "81080C00";
  private static final String TEMPORAL_DELIMITER = "1200";
  private static final String FRAME = "3203102030";

  private final RecordingSegmentSink sink = new RecordingSegmentSink();

  @ParameterizedTest(name = "{0}")
  @MethodSource("renditions")
  @DisplayName(
      "Should deliver each rendition the initialization segment that FFmpeg writes for its track"
          + " alone when the job names renditions")
  void shouldDeliverEachRenditionFfmpegsInitializationSegmentOfItsTrackWhenTheJobNamesRenditions(
      Rendition rendition) {
    var process = ScriptedProcess.builder().output(renditionOutput()).build();

    var producer = renditionProducer(process).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.contentOf(rendition.label() + "/init.mp4"))
        .inHexadecimal()
        .isEqualTo(bytesOfInitializationSegment(rendition.alone()));
  }

  static Stream<Rendition> renditions() {
    return RENDITIONS.stream();
  }

  @Test
  @DisplayName(
      "Should deliver the variant the segments that a job of the video alone delivers when the job"
          + " names renditions")
  void shouldDeliverTheVariantAVideoAloneJobsSegmentsWhenTheJobNamesRenditions() {
    var videoAloneSink = new RecordingSegmentSink();
    var videoAlone =
        producerLaunching(ScriptedProcess.builder().output(videoAloneOutput()).build())
            .sink(videoAloneSink)
            .start();
    assertThat(videoAlone.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));

    var producer =
        renditionProducer(ScriptedProcess.builder().output(renditionOutput()).build()).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    var variantPaths = sink.acceptedPaths().stream().filter(path -> !path.contains("/")).toList();
    assertThat(variantPaths)
        .containsExactlyElementsOf(videoAloneSink.acceptedPaths())
        .allSatisfy(
            path ->
                assertThat(sink.contentOf(path))
                    .as(path)
                    .inHexadecimal()
                    .isEqualTo(videoAloneSink.contentOf(path)));
  }

  @Test
  @DisplayName(
      "Should deliver the variant's initialization segment, then each rendition's in the job's"
          + " order, before any media segment when the job names renditions")
  void shouldDeliverEveryInitializationSegmentBeforeAnyMediaSegmentWhenTheJobNamesRenditions() {
    var producer =
        renditionProducer(ScriptedProcess.builder().output(renditionOutput()).build()).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedPaths())
        .startsWith(
            "init.mp4", "aac-stereo/init.mp4", "ac3-surround/init.mp4", "flac-lossless/init.mp4")
        .contains("segment0.m4s");
  }

  // An AV1 encode's initialization segment waits for the first video sample's sequence header.
  @Test
  @DisplayName(
      "Should deliver every rendition's initialization segment right after the variant's, before"
          + " any rendition's media segment, when an AV1 encode holds the variant's until its first"
          + " video sample")
  void shouldDeliverEveryRenditionsInitializationSegmentAfterTheVariantsWhenAnAv1EncodeHoldsIt() {
    // The audio of segment 1 closes each rendition's segment 0 before the first video sample.
    var output = av1RenditionOutput(av1KeyframeFragment(0), av1KeyframeFragment(24_000));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = av1RenditionProducer(process).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedPaths())
        .startsWith("init.mp4", "opus-stereo/init.mp4", "alac-lossless/init.mp4")
        .contains(
            "segment0.m4s",
            "opus-stereo/segment0.m4s",
            "opus-stereo/segment1.m4s",
            "alac-lossless/segment0.m4s",
            "alac-lossless/segment1.m4s");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("outputsThatDoNotMatchTheRenditions")
  @DisplayName(
      "Should fail the attempt as an output mismatch and deliver nothing when the output's tracks"
          + " are not the video followed by one sound track for each rendition")
  void shouldFailAsAnOutputMismatchAndDeliverNothingWhenTheTracksDoNotMatchTheRenditions(
      Layout layout) {
    var process = ScriptedProcess.builder().output(layout.output()).build();

    var producer = renditionProducer(process).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.OUTPUT_MISMATCH);
    assertThat(sink.startedNames()).isEmpty();
  }

  static Stream<Layout> outputsThatDoNotMatchTheRenditions() {
    return Stream.of(
        Layout.builder()
            .description("two sound tracks for three renditions")
            .tracks(List.of(video(1), sound(2), sound(3)))
            .build(),
        Layout.builder()
            .description("four sound tracks for three renditions")
            .tracks(List.of(video(1), sound(2), sound(3), sound(4), sound(5)))
            .build(),
        Layout.builder()
            .description("the video after a sound track")
            .tracks(List.of(sound(1), video(2), sound(3), sound(4)))
            .build(),
        Layout.builder()
            .description("no video")
            .tracks(List.of(sound(1), sound(2), sound(3)))
            .build(),
        Layout.builder().description("only the video").tracks(List.of(video(1))).build(),
        Layout.builder()
            .description("a text track among the sound tracks")
            .tracks(
                List.of(
                    video(1), sound(2), Track.audio().trackId(3).handler("text").build(), sound(4)))
            .build());
  }

  @Test
  @DisplayName(
      "Should fail the attempt as not an audio stream and deliver nothing when a rendition job's"
          + " output holds a second video track")
  void shouldFailAsNotAnAudioStreamWhenARenditionJobsOutputHoldsASecondVideoTrack() {
    var output = concat(ftyp(), moov(video(1), sound(2), video(3), sound(4)));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = renditionProducer(process).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.NOT_AN_AUDIO_STREAM);
    assertThat(sink.startedNames()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should refuse to start before it launches FFmpeg when a rendition job also requires a sound"
          + " track")
  void shouldRefuseToStartBeforeLaunchingFfmpegWhenARenditionJobAlsoRequiresASoundTrack() {
    var process = ScriptedProcess.builder().output(renditionOutput()).build();
    var launcher = new ScriptedProcessLauncher(_ -> process);
    var producer = renditionProducer(process).launcher(launcher).requiresSoundTrack(true);

    assertThatThrownBy(producer::start).isInstanceOf(IllegalArgumentException.class);
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName(
      "Should fail the attempt as an output mismatch and deliver nothing when a job whose variant"
          + " carries its audio gets an output of two sound tracks")
  void shouldFailAsAnOutputMismatchWhenAJobWhoseVariantCarriesItsAudioGetsTwoSoundTracks() {
    var output =
        concat(
            ftyp(),
            moov(video(1), sound(2), sound(3)),
            fragmentOf(videoTraf(0), audioTraf(2, 0, 48_000), audioTraf(3, 0, 48_000)));
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        producerLaunching(process)
            .videoDecision(VideoDecisionFixtures.copyOf("avc1.64000A"))
            .requiresSoundTrack(true)
            .start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.OUTPUT_MISMATCH);
    assertThat(sink.startedNames()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should release every byte it reserved in the worker's budget when a rendition attempt"
          + " completes")
  void shouldReleaseEveryByteItReservedWhenARenditionAttemptCompletes() {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var process = ScriptedProcess.builder().output(renditionOutput()).build();

    var producer = renditionProducer(process).memoryBudget(workerBudget).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedPaths())
        .containsAll(
            RENDITIONS.stream().map(rendition -> rendition.pathOf("segment2.m4s")).toList());
    assertReleasesEveryReservedByte(workerBudget);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("av1VideoAfterTheRenditionsSegments")
  @DisplayName(
      "Should release every byte it reserved in the worker's budget when an AV1 encode holds the"
          + " renditions' media segments behind its initialization segment")
  void shouldReleaseEveryByteItReservedWhenAnAv1EncodeHoldsTheRenditionsMediaSegments(
      Av1Video video) {
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    var output = av1RenditionOutput(video.fragments().toArray(byte[][]::new));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = av1RenditionProducer(process).memoryBudget(workerBudget).start();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT);
    assertReleasesEveryReservedByte(workerBudget);
  }

  static Stream<Av1Video> av1VideoAfterTheRenditionsSegments() {
    return Stream.of(
        new Av1Video("a first video sample", List.of(av1KeyframeFragment(0))),
        new Av1Video("no video sample", List.of()));
  }

  @Test
  @DisplayName(
      "Should name the rendition's segment in the failure when the sink refuses a rendition's"
          + " segment")
  void shouldNameTheRenditionsSegmentInTheFailureWhenTheSinkRefusesIt() {
    var process = ScriptedProcess.builder().output(renditionOutput()).build();
    sink.refusing(1);

    var producer = renditionProducer(process).start();

    var failure = failureOf(producer);
    assertThat(failure.reason()).isEqualTo(ProducerFailure.SEGMENT_NOT_ACCEPTED);
    assertThat(failure.detail()).contains("init.mp4 of rendition aac-stereo");
  }

  private static void assertReleasesEveryReservedByte(SegmentMemoryBudget workerBudget) {
    await()
        .atMost(OUTCOME_LIMIT)
        .pollInterval(POLL_INTERVAL)
        .until(() -> workerBudget.tryReserveAtOnce(ONE_SLOT_CAPACITY));
    assertThat(workerBudget.tryReserveAtOnce(1)).as("a byte beyond the capacity").isFalse();
  }

  // An AV1 encode of two renditions whose audio of segments 0 and 1 precedes this video.
  private static byte[] av1RenditionOutput(byte[]... videoFragments) {
    var audio =
        Stream.of(
            concat(
                ftyp(),
                moov(
                    Track.video().sampleEntry(av01Entry()).build(),
                    Track.audio().build(),
                    Track.audio().trackId(3).timescale(44_100).build())),
            fragmentOf(audioTraf(2, 0, 48_000), audioTraf(3, 0, 44_100)),
            fragmentOf(audioTraf(2, 1, 48_000), audioTraf(3, 1, 44_100)));
    return concat(Stream.concat(audio, Stream.of(videoFragments)).toArray(byte[][]::new));
  }

  private Producer.ProducerBuilder av1RenditionProducer(ScriptedProcess process) {
    return producerLaunching(process)
        .videoDecision(av1Encode())
        .renditionLabel("opus-stereo")
        .renditionLabel("alac-lossless");
  }

  @Test
  @DisplayName(
      "Should take a rendition's latest sample end as how far the output reached when that"
          + " rendition's audio runs past the video")
  void shouldTakeARenditionsLatestSampleEndAsHowFarTheOutputReachedWhenItRunsPastTheVideo() {
    var initialization = bytesOfInitializationSegment(RENDITION_OUTPUT);
    var output =
        concat(
            initialization,
            fragmentOf(
                videoTraf(0),
                audioTraf(2, 0, 48_000),
                audioTraf(3, 0, 48_000),
                TrackFragment.builder()
                    .trackId(4)
                    .defaultSampleFlags(SYNC_SAMPLE_FLAGS)
                    .baseMediaDecodeTime(0L)
                    .sampleDurations(List.of(66_150, 44_100))
                    .build()),
            fragmentOf(videoTraf(1)));
    var firstFragmentEnd = output.length - fragmentOf(videoTraf(1)).length;
    var process = ScriptedProcess.builder().output(output).pauseAfter(firstFragmentEnd).build();

    var producer = renditionProducer(process).start();

    assertThat(process.pauseReached()).succeedsWithin(OUTCOME_LIMIT);
    assertThat(producer.takeAdvancedOutputEnd())
        .as("the FLAC rendition's samples end at 2.5 s, past the video's 1 s")
        .contains(Duration.ofMillis(2_500));
    process.resume();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("renditions")
  @DisplayName(
      "Should deliver each rendition, segment by segment, the samples of its track that start in"
          + " the segment's interval when the job names renditions")
  void shouldDeliverEachRenditionItsSamplesOfEachSegmentsIntervalWhenTheJobNamesRenditions(
      Rendition rendition) {
    var output = renditionOutput();

    var producer = renditionProducer(ScriptedProcess.builder().output(output).build()).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    var segmentNumbers = IntStream.range(0, SECONDS).boxed().toList();
    assertThat(renditionPaths(rendition.label()))
        .containsExactlyElementsOf(
            Stream.concat(
                    Stream.of(rendition.pathOf("init.mp4")),
                    segmentNumbers.stream()
                        .map(number -> rendition.pathOf("segment" + number + ".m4s")))
                .toList());
    var source = Mp4Samples.read(output);
    assertThat(segmentNumbers)
        .allSatisfy(
            number -> {
              var segment = renditionSegment(rendition.label(), number);
              assertThat(segment.fragments())
                  .extracting(MovieFragment::sequenceNumber)
                  .containsExactly(number + 1L);
              assertThat(segment.samplesOf(segment.audioTrack()))
                  .containsExactlyElementsOf(sourceSamplesOf(source, rendition, number));
            });
  }

  // streamarr/streamarr-server#503: a rendition's segment closes on its own track's samples only.
  @ParameterizedTest(name = "{0}")
  @MethodSource("arrivalsOfTheRenditionsAudio")
  @DisplayName(
      "Should deliver every rendition sample in the segment whose interval holds its start when the"
          + " renditions' audio arrives ahead of the video or behind it")
  void shouldDeliverEveryRenditionSampleInItsIntervalsSegmentWhenTheAudioArrivesAheadOrBehind(
      Arrival arrival) {
    var process = ScriptedProcess.builder().output(arrival.output()).build();

    var producer =
        renditionProducer(process).startSequenceNumber(LATER_SEGMENTS.getFirst()).start();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    var halfSecondStarts =
        RENDITIONS.stream().map(ProducerRenditionTest::halfSecondStartsOfTheLaterSegments).toList();
    assertThat(RENDITIONS.stream().map(this::sampleStartsOfTheLaterSegments).toList())
        .isEqualTo(halfSecondStarts);
    var source = Mp4Samples.read(arrival.output());
    var sourceSamples =
        RENDITIONS.stream()
            .map(
                rendition ->
                    LATER_SEGMENTS.stream()
                        .map(number -> sourceSamplesOf(source, rendition, number))
                        .toList())
            .toList();
    assertThat(RENDITIONS.stream().map(this::samplesOfTheLaterSegments).toList())
        .as("the samples, bytes included, of segments joined from several copies")
        .isEqualTo(sourceSamples);
  }

  static Stream<Arrival> arrivalsOfTheRenditionsAudio() {
    return Stream.of(
        Arrival.builder()
            .description(
                "audio ahead of a 1 fps video up to the first segment's end, then behind it")
            .fragments(
                List.of(
                    keyframeWithRenditions(5, new HalfSeconds(10, 2)),
                    keyframeWithRenditions(6, new HalfSeconds(12, 1)),
                    keyframeWithRenditions(7, new HalfSeconds(13, 2)),
                    keyframeWithRenditions(8, new HalfSeconds(15, 3))))
            .build(),
        Arrival.builder()
            .description("the whole video before any audio")
            .fragments(
                List.of(
                    fragmentOf(videoTraf(5)),
                    fragmentOf(videoTraf(6)),
                    fragmentOf(videoTraf(7)),
                    fragmentOf(videoTraf(8)),
                    fragmentOf(renditionTrafs(new HalfSeconds(10, 8)))))
            .build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("primings")
  @DisplayName(
      "Should drop each rendition sample that starts before media time zero when the rendition's"
          + " encoder primes it")
  void shouldDropEachRenditionSampleBeforeMediaTimeZeroWhenTheRenditionsEncoderPrimesIt(
      Priming priming) {
    var output = stereoOutput(fragmentOf(keyframeAt(0), priming.firstSecond()));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = stereoProducer(process).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(presentationTimesOf(STEREO, 0)).isEqualTo(priming.startsFromZero());
  }

  // The pinned FFmpeg's priming at 48 kHz: one AAC frame, the AC-3 and E-AC-3 encoders' 256
  // samples, and libopus's pre-skip of 312 samples.
  static Stream<Priming> primings() {
    return Stream.of(
        new Priming("AAC", 1024, 1024),
        new Priming("AC-3", 256, 1536),
        new Priming("E-AC-3", 256, 1536),
        new Priming("Opus", 312, 960));
  }

  @Test
  @DisplayName(
      "Should deliver a rendition no media segment for an interval when the interval holds none of"
          + " its samples")
  void shouldDeliverARenditionNoMediaSegmentForAnIntervalWhenItHoldsNoneOfItsSamples() {
    var output =
        stereoOutput(
            fragmentOf(keyframeAt(0), stereoTraf(HalfSeconds.ofSecond(0))),
            fragmentOf(keyframeAt(1)),
            fragmentOf(keyframeAt(2), stereoTraf(HalfSeconds.ofSecond(2))));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = stereoProducer(process).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedPaths()).contains("segment1.m4s");
    assertThat(renditionPaths(STEREO))
        .containsExactly("stereo/init.mp4", "stereo/segment0.m4s", "stereo/segment2.m4s");
  }

  @Test
  @DisplayName(
      "Should number a rendition's media segments on the job's exact segment starts and drop its"
          + " samples before the attempt's first segment when the attempt starts at a later one")
  void shouldNumberARenditionsMediaSegmentsOnTheExactStartsWhenTheAttemptStartsAtALaterOne() {
    // Segments start at 0 s, 1.5 s, 2.5 s and 4 s. The attempt starts at segment 1, and its sound
    // track at 1 s.
    var output =
        stereoOutput(
            fragmentOf(keyframe(36_000, 24_000), stereoTraf(new HalfSeconds(2, 4))),
            fragmentOf(keyframe(60_000, 36_000), stereoTraf(new HalfSeconds(6, 2))),
            fragmentOf(keyframe(96_000, 24_000), stereoTraf(new HalfSeconds(8, 2))));
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        stereoProducer(process)
            .intervals(
                SegmentIntervals.onExactStarts(
                    1, new ExactSegmentStarts(List.of(0L, 3L, 5L, 8L), 1, 2)))
            .mediaSegmentCount(4)
            .startSequenceNumber(1)
            .start();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(renditionPaths(STEREO))
        .containsExactly(
            "stereo/init.mp4", "stereo/segment1.m4s", "stereo/segment2.m4s", "stereo/segment3.m4s");
    assertThat(List.of(1, 2, 3))
        .map(number -> presentationTimesOf(STEREO, number))
        .containsExactly(
            List.of(72_000L, 96_000L),
            List.of(120_000L, 144_000L, 168_000L),
            List.of(192_000L, 216_000L));
  }

  // streamarr/streamarr-server#511: FFmpeg runs a padded rendition past the advertised end.
  @Test
  @DisplayName(
      "Should stop at the advertised end only once every rendition has passed the final segment,"
          + " and drop each rendition sample that starts at or after that end, when the video passes"
          + " it first")
  void shouldStopAtTheAdvertisedEndOnlyOnceEveryRenditionHasPassedItWhenTheVideoPassesItFirst() {
    // The video passes the final segment at 2 s, before the rendition's audio of segment 1. The
    // output then ends inside a fragment, which an attempt that reads on fails at.
    var output =
        concat(
            stereoOutput(
                fragmentOf(keyframeAt(0), stereoTraf(HalfSeconds.ofSecond(0))),
                fragmentOf(keyframeAt(1)),
                fragmentOf(keyframeAt(2)),
                fragmentOf(stereoTraf(new HalfSeconds(2, 3)))),
            truncated(fragmentOf(keyframeAt(3))));
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        stereoProducer(process)
            .intervals(
                SegmentIntervals.onExactStarts(1, new ExactSegmentStarts(List.of(0L, 1L), 1, 1))
                    .withAdvertisedEnd(Duration.ofSeconds(2)))
            .mediaSegmentCount(2)
            .start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(renditionPaths(STEREO))
        .containsExactly("stereo/init.mp4", "stereo/segment0.m4s", "stereo/segment1.m4s");
    assertThat(presentationTimesOf(STEREO, 1)).containsExactly(48_000L, 72_000L);
  }

  @Test
  @DisplayName(
      "Should deliver a rendition's last segment when its own track passes the advertised end"
          + " while the video still trails it")
  void shouldDeliverARenditionsLastSegmentWhenItsOwnTrackPassesTheAdvertisedEndBeforeTheVideo() {
    // The rendition's sample at 2 s passes the end of 2 s; FFmpeg then pauses before the video's
    // keyframe at 1 s, which would close the video's first segment.
    var videoAfterThePause = concat(fragmentOf(keyframeAt(1)), fragmentOf(keyframeAt(2)));
    var output =
        concat(
            stereoOutput(fragmentOf(keyframeAt(0), stereoTraf(new HalfSeconds(0, 5)))),
            videoAfterThePause);
    var process =
        ScriptedProcess.builder()
            .output(output)
            .pauseAfter(output.length - videoAfterThePause.length)
            .build();
    sink.holding(3);

    var producer = advertisingTheEndAtTwoSeconds(stereoProducer(process)).start();

    sink.awaitHeldDelivery();
    assertThat(sink.startedNames())
        .containsExactly("init.mp4", "init.mp4", "segment0.m4s", "segment1.m4s");
    sink.release();
    process.resume();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(renditionPaths(STEREO))
        .containsExactly("stereo/init.mp4", "stereo/segment0.m4s", "stereo/segment1.m4s");
  }

  @Test
  @DisplayName(
      "Should keep a segment reserved in the worker's budget until its delivery ends when the unit"
          + " that passes the advertised end closes it")
  void shouldKeepASegmentReservedUntilItsDeliveryEndsWhenTheUnitThatPassesTheEndClosesIt() {
    // The last fragment closes the rendition's segment 0 of 20 MiB, and its segment 1, which its
    // sample at 2 s ends.
    var output =
        stereoOutput(
            fragmentOf(keyframeAt(0), largeSoundSamples(STEREO_TRACK, new HalfSeconds(0, 1), 20)),
            fragmentOf(keyframeAt(1)),
            fragmentOf(keyframeAt(2)),
            fragmentOf(stereoTraf(new HalfSeconds(2, 3))));
    var process = ScriptedProcess.builder().output(output).build();
    var workerBudget = SegmentMemoryBudget.forSlots(1);
    sink.holding(3);

    var producer =
        advertisingTheEndAtTwoSeconds(stereoProducer(process)).memoryBudget(workerBudget).start();

    sink.awaitHeldDelivery();
    assertThat(sink.startedNames())
        .as("the video's segment 1 closes with the last segments, after the rendition's")
        .containsExactly("init.mp4", "init.mp4", "segment0.m4s", "segment0.m4s");
    assertThat(workerBudget.tryReserveAtOnce(ONE_SLOT_CAPACITY - 20L * MEBIBYTE + 1))
        .as("a byte of segment 0 in delivery")
        .isFalse();
    sink.release();
    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertReleasesEveryReservedByte(workerBudget);
  }

  // Segments [0, 1) and [1, 2) of a source the server advertises to end at 2 s.
  private static Producer.ProducerBuilder advertisingTheEndAtTwoSeconds(
      Producer.ProducerBuilder producer) {
    return producer
        .intervals(
            SegmentIntervals.onExactStarts(1, new ExactSegmentStarts(List.of(0L, 1L), 1, 1))
                .withAdvertisedEnd(Duration.ofSeconds(2)))
        .mediaSegmentCount(2);
  }

  @Test
  @DisplayName(
      "Should fail the attempt as malformed output when a rendition's sample starts before the"
          + " sample before it")
  void shouldFailAsMalformedOutputWhenARenditionsSampleStartsBeforeTheSampleBeforeIt() {
    var output =
        stereoOutput(
            fragmentOf(keyframeAt(0), stereoTraf(new HalfSeconds(1, 2))),
            fragmentOf(keyframeAt(1), stereoTraf(new HalfSeconds(0, 1))));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = stereoProducer(process).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.MALFORMED_OUTPUT);
  }

  @Test
  @DisplayName("Should time only the variant's media segments when the job names renditions")
  void shouldTimeOnlyTheVariantsMediaSegmentsWhenTheJobNamesRenditions() {
    var process = ScriptedProcess.builder().output(renditionOutput()).build();

    var producer = renditionProducer(process).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedPaths()).contains("aac-stereo/segment0.m4s");
    assertThat(sink.mediaTimings()).hasSize(SECONDS);
  }

  @Test
  @DisplayName(
      "Should fail the attempt as exceeding the segment cap when the renditions' open segments and"
          + " the next fragment outgrow the worker's budget")
  void shouldFailAsExceedingTheSegmentCapWhenTheRenditionsOpenSegmentsOutgrowTheBudget() {
    // Once the variant delivers its segment 1, the renditions' open segments 0 still hold 160 MiB,
    // so a keyframe of 100 MiB does not fit the budget of 256 MiB beside them.
    var output =
        concat(
            ftyp(),
            moov(video(1), sound(2), sound(3)),
            fragmentOf(keyframeAt(0), largeSoundSamples(2, new HalfSeconds(0, 1), 80)),
            fragmentOf(keyframeAt(1)),
            fragmentOf(largeSoundSamples(3, new HalfSeconds(0, 1), 80)),
            fragmentOf(keyframeAt(2)),
            fragmentOf(
                IsoBoxes.videoTraf()
                    .baseMediaDecodeTime(3L * STEREO_VIDEO_TIMESCALE)
                    .firstSampleFlags(SYNC_SAMPLE_FLAGS)
                    .sampleDurations(List.of(STEREO_VIDEO_TIMESCALE))
                    .sampleSize(100 * MEBIBYTE)
                    .build()));
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        producerLaunching(process)
            .renditionLabel("first")
            .renditionLabel("second")
            .memoryBudget(SegmentMemoryBudget.forSlots(1))
            .start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.SEGMENT_CAP_EXCEEDED);
  }

  @Test
  @DisplayName(
      "Should fail the attempt as exceeding the segment cap when a rendition's media segment"
          + " outgrows the cap")
  void shouldFailAsExceedingTheSegmentCapWhenARenditionsMediaSegmentOutgrowsIt() {
    // Two 65 MiB samples of segment 0 make a segment over the cap of 128 MiB, while the budget of
    // 256 MiB holds them and the fragment that carries the second.
    var output =
        stereoOutput(
            fragmentOf(keyframeAt(0), largeSoundSamples(STEREO_TRACK, new HalfSeconds(0, 1), 65)),
            fragmentOf(keyframeAt(1)),
            fragmentOf(largeSoundSamples(STEREO_TRACK, new HalfSeconds(1, 1), 65)),
            fragmentOf(stereoTraf(new HalfSeconds(2, 1))));
    var process = ScriptedProcess.builder().output(output).build();

    var producer = stereoProducer(process).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.SEGMENT_CAP_EXCEEDED);
  }

  // Samples of this sound track at 48 kHz, one for each of these half seconds, each taking these
  // MiB.
  private static TrackFragment largeSoundSamples(int trackId, HalfSeconds halves, int mebibytes) {
    return TrackFragment.builder()
        .trackId(trackId)
        .defaultSampleFlags(SYNC_SAMPLE_FLAGS)
        .baseMediaDecodeTime((long) halves.first() * SOUND_TIMESCALE / 2)
        .sampleDurations(Collections.nCopies(halves.count(), SOUND_TIMESCALE / 2))
        .sampleSize(mebibytes * MEBIBYTE)
        .build();
  }

  @Test
  @DisplayName(
      "Should place a copied rendition's samples at the running sum of their frames' sample counts"
          + " when the source rounds their times to 1 ms")
  void shouldPlaceACopiedRenditionsSamplesAtTheRunningSumWhenTheSourceRoundsTheirTimes() {
    var process = ScriptedProcess.builder().output(copiedStereoOutput(0)).build();

    var producer = copiedStereoProducer(process).start();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(roundedAacTime(0, 1)).as("the source's times").isNotEqualTo(AAC_FRAME);
    assertThat(timingsOfEachSegment(STEREO)).isEqualTo(aacGridOfEachSegment(0));
  }

  @Test
  @DisplayName(
      "Should place a replacement attempt's copied samples as the first attempt places them when"
          + " the replacement's first sample lies between two grid points")
  void
      shouldPlaceAReplacementAttemptsCopiedSamplesAsTheFirstAttemptWhenItStartsBetweenGridPoints() {
    var firstSink = new RecordingSegmentSink();
    var first =
        copiedStereoProducer(ScriptedProcess.builder().output(copiedStereoOutput(0)).build())
            .sink(firstSink)
            .start();
    var replacement =
        copiedStereoProducer(ScriptedProcess.builder().output(copiedStereoOutput(1)).build())
            .startSequenceNumber(1)
            .start();

    assertThat(first.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(replacement.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(roundedAacTime(0, AAC_FRAMES_PER_SEGMENT))
        .as("the replacement's first sample")
        .isNotEqualTo(AAC_FRAMES_PER_SEGMENT * AAC_FRAME);
    assertThat(timingsOf(STEREO, 1)).isEqualTo(aacGrid(0, 1));
    assertThat(sink.contentOf("stereo/segment1.m4s"))
        .isEqualTo(firstSink.contentOf("stereo/segment1.m4s"));
  }

  @Test
  @DisplayName(
      "Should place each copied rendition on the grid of its own first sample and leave an encoded"
          + " rendition's samples where FFmpeg wrote them when the renditions start at different"
          + " times")
  void
      shouldPlaceEachCopiedRenditionOnItsOwnGridAndLeaveAnEncodedOneWhenTheyStartAtDifferentTimes() {
    var fragments =
        IntStream.range(0, SECONDS)
            .mapToObj(
                second ->
                    fragmentOf(
                        keyframeAt(second),
                        roundedAacTraf(2, 0, second),
                        roundedAacTraf(3, COMMENTARY_START, second),
                        roundedAacTraf(4, 0, second)));
    var output = outputOf(List.of(sound(2), sound(3), sound(4)), fragments.toArray(byte[][]::new));
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        producerLaunching(process)
            .renditionLabels(List.of(STEREO, COMMENTARY, DESCRIPTION))
            .copiedRenditionOrigin(STEREO, atSoundTick(0))
            .copiedRenditionOrigin(COMMENTARY, atSoundTick(COMMENTARY_START))
            .start();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(timingsOfEachSegment(STEREO)).isEqualTo(aacGridOfEachSegment(0));
    assertThat(timingsOfEachSegment(COMMENTARY)).isEqualTo(aacGridOfEachSegment(COMMENTARY_START));
    assertThat(timingsOfEachSegment(DESCRIPTION))
        .isEqualTo(
            IntStream.range(0, SECONDS).mapToObj(second -> roundedAacTimings(0, second)).toList());
  }

  @Test
  @DisplayName(
      "Should rebuild a copied FLAC rendition's durations from its frame headers when its Matroska"
          + " source rounds them")
  void shouldRebuildACopiedFlacRenditionsDurationsFromItsFrameHeadersWhenItsSourceRoundsThem() {
    var process =
        ScriptedProcess.builder()
            .output(outputOf(List.of(flacTrack()), flacFragment(0), flacFragment(1)))
            .build();

    var producer = stereoProducer(process).copiedRenditionOrigin(STEREO, atFlacTick(0)).start();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(roundedFlacTime(1)).as("the source's times").isNotEqualTo(FLAC_FRAME);
    assertThat(List.of(timingsOf(STEREO, 0), timingsOf(STEREO, 1)))
        .isEqualTo(
            IntStream.range(0, 2)
                .mapToObj(
                    second ->
                        LongStream.range(0, FLAC_FRAMES_PER_SEGMENT)
                            .map(index -> second * FLAC_FRAMES_PER_SEGMENT + index)
                            .mapToObj(frame -> new Timing(frame * FLAC_FRAME, FLAC_FRAME))
                            .toList())
                .toList());
  }

  @Test
  @DisplayName(
      "Should place a copied variable block size FLAC rendition's frames at their headers' sample"
          + " numbers when the numbers leave a gap shorter than half a frame")
  void shouldPlaceVariableBlockSizeFlacFramesAtTheirHeadersNumbersWhenTheyLeaveAShortGap() {
    // The attempt starts at the copy's second frame, and 1,000 samples are missing after its third.
    var numbers = List.of(4_096L, 8_192L, 13_288L, 17_384L);
    var frames = numbers.stream().map(ProducerRenditionTest::variableFlacFrame).toList();
    var sourceTimes = Stream.concat(numbers.stream(), Stream.of(21_480L)).toList();
    var process =
        ScriptedProcess.builder()
            .output(outputOf(List.of(flacTrack()), copiedFragment(0, sourceTimes, frames)))
            .build();

    var producer = stereoProducer(process).copiedRenditionOrigin(STEREO, atFlacTick(0)).start();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(timingsOf(STEREO, 0))
        .as("the frame before the gap carries it in its written duration")
        .containsExactly(
            new Timing(4_096, 4_096),
            new Timing(8_192, 4_096 + 1_000),
            new Timing(13_288, 4_096),
            new Timing(17_384, 4_096));
  }

  @Test
  @DisplayName(
      "Should write each copied sample's sample count as its duration, the sample before a gap"
          + " inside a segment carrying the gap, and start the next segment at its own decode time"
          + " when a gap spans the segments' boundary")
  void shouldWriteEachCopiedSamplesCountAsItsDurationAndCarryAGapInsideASegment() {
    // AAC frames 10 to 12 are missing inside the first segment, and 47 and 48 at its end.
    var first =
        IntStream.concat(IntStream.range(0, 10), IntStream.range(13, AAC_FRAMES_PER_SEGMENT))
            .boxed()
            .toList();
    var second = IntStream.range(49, 2 * AAC_FRAMES_PER_SEGMENT).boxed().toList();
    var process =
        ScriptedProcess.builder()
            .output(
                stereoOutput(
                    aacFragment(0, first, second.getFirst()),
                    aacFragment(1, second, 2 * AAC_FRAMES_PER_SEGMENT)))
            .build();

    var producer = copiedStereoProducer(process).start();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(timingsOf(STEREO, 0))
        .isEqualTo(
            first.stream()
                .map(frame -> new Timing(frame * AAC_FRAME, (frame == 9 ? 4 : 1) * AAC_FRAME))
                .toList());
    assertThat(timingsOf(STEREO, 1))
        .isEqualTo(second.stream().map(frame -> new Timing(frame * AAC_FRAME, AAC_FRAME)).toList());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesThatLeaveTheirGrid")
  @DisplayName(
      "Should give each copied sample that two attempts both keep the same decode time, and keep"
          + " the same samples in both after an overlap, when the source leaves the copy's grid")
  void shouldGiveEachCopiedSampleThatTwoAttemptsKeepTheSameDecodeTimeWhenTheSourceLeavesTheGrid(
      Copy copy, Map<Integer, Long> decodeTimes) {
    assertThat(decodeTimesFrom(copy, 0))
        .as("an attempt from the first sample")
        .isEqualTo(decodeTimes);
    for (var start = 1; start < copy.frames().size(); start++) {
      var later = decodeTimesFrom(copy, start);
      var after = Math.max(start, copy.afterTheOverlap());

      assertThat(keptWhere(later, decodeTimes::containsKey))
          .as("the samples that attempts from sample 0 and from sample %d both keep", start)
          .isEqualTo(keptWhere(decodeTimes, later::containsKey));
      assertThat(keptWhere(later, sample -> sample >= after).keySet())
          .as("the samples that an attempt from sample %d keeps after the overlap", start)
          .isEqualTo(keptWhere(decodeTimes, sample -> sample >= after).keySet());
    }
  }

  static Stream<Arguments> copiesThatLeaveTheirGrid() {
    return Stream.of(
        Arguments.of(
            aacCopy("AAC with a gap", 0, 1_024, 3_372, 4_396, 5_420, 6_444),
            Map.of(0, 0L, 1, 1_024L, 2, 3_072L, 3, 4_096L, 4, 5_120L)),
        Arguments.of(
            aacCopy("AAC with an overlap", 0, 1_024, 2_048, 2_058, 3_082, 4_106, 5_130)
                .withAfterTheOverlap(4),
            Map.of(0, 0L, 1, 1_024L, 2, 2_048L, 4, 3_072L, 5, 4_096L)),
        Arguments.of(
            aacCopy("AAC with a gap of half a grid step", 0, 1_024, 2_560, 3_584, 4_608, 5_632),
            Map.of(0, 0L, 1, 1_024L, 2, 2_048L, 3, 3_072L, 4, 4_096L)),
        Arguments.of(
            aacCopy("AAC with an overlap of half a grid step", 0, 1_024, 1_536, 2_560, 3_584, 4_608)
                .withAfterTheOverlap(3),
            Map.of(0, 0L, 1, 1_024L, 3, 2_048L, 4, 3_072L)),
        Arguments.of(
            opusCopy("Opus with a gap of one grid step", 0, 960, 2_040, 3_000, 3_960, 4_920),
            Map.of(0, 0L, 1, 960L, 2, 2_040L, 3, 3_000L, 4, 3_960L)),
        Arguments.of(
            opusCopy("Opus with an overlap of one grid step", 0, 960, 1_800, 2_760, 3_720, 4_680)
                .withAfterTheOverlap(3),
            Map.of(0, 0L, 1, 960L, 3, 2_760L, 4, 3_720L)),
        Arguments.of(
            opusCopy("Opus with a gap of half a grid step", 0, 960, 1_980, 2_940, 3_900, 4_860),
            Map.of(0, 0L, 1, 960L, 2, 1_920L, 3, 2_880L, 4, 3_840L)),
        Arguments.of(
            opusCopy("Opus with an overlap of half a grid step", 0, 960, 1_860, 2_820, 3_780, 4_740)
                .withAfterTheOverlap(3),
            Map.of(0, 0L, 1, 960L, 3, 2_760L, 4, 3_720L)),
        Arguments.of(
            opusCopy("Opus with an overlap of two samples", 0, 864, 960, 1_920, 2_880, 3_840)
                .withAfterTheOverlap(3),
            Map.of(0, 0L, 2, 960L, 3, 1_920L, 4, 2_880L)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesWhoseFramesVaryInLength")
  @DisplayName(
      "Should anchor a copied Opus or E-AC-3 rendition on 120- or 256-sample points counted from its"
          + " first sample when an attempt starts after a shorter frame")
  void shouldAnchorACopyOnItsShortestFramesPointsWhenAnAttemptStartsAfterAShorterFrame(
      Copy copy, List<Long> decodeTimes) {
    for (var start = 0; start < copy.frames().size(); start++) {
      assertThat(decodeTimesFrom(copy, start))
          .as("an attempt from frame %d", start)
          .isEqualTo(
              IntStream.range(start, decodeTimes.size())
                  .boxed()
                  .collect(Collectors.toMap(Function.identity(), decodeTimes::get)));
    }
  }

  static Stream<Arguments> copiesWhoseFramesVaryInLength() {
    // Frames from 312 on, at times that a Matroska source rounds half a millisecond late.
    return Stream.of(
        Arguments.of(
            new Copy(
                "Opus frames of 960 samples and one of 480",
                opusTrack(),
                List.of(opusFrame(0, 960), opusFrame(1, 480), opusFrame(2, 960), opusFrame(3, 960)),
                List.of(336L, 1_296L, 1_776L, 2_736L, 3_696L),
                312,
                0),
            List.of(312L, 1_272L, 1_752L, 2_712L)),
        Arguments.of(
            new Copy(
                "E-AC-3 frames of 6 blocks and one of 3",
                eac3Track(),
                List.of(eac3Frame(0, 3), eac3Frame(1, 2), eac3Frame(2, 3), eac3Frame(3, 3)),
                List.of(336L, 1_872L, 2_640L, 4_176L, 5_712L),
                312,
                0),
            List.of(312L, 1_848L, 2_616L, 4_152L)));
  }

  @Test
  @DisplayName(
      "Should place a fixed-block FLAC copy's shorter last block where the attempt from the copy's"
          + " start places it when a replacement attempt starts on that block")
  void
      shouldPlaceAFixedBlockFlacCopysShorterLastBlockAsTheFirstAttemptWhenAReplacementStartsOnIt() {
    // 1,000 samples follow ten blocks of 4,608, at the times a Matroska source rounds to 1 ms.
    var lastBlock =
        copiedFragment(
            1,
            List.of(roundedFlacTime(10), 47_099L),
            List.of(HexFormat.of().parseHex("FFF870180A03E742")));
    var firstSink = new RecordingSegmentSink();
    var first =
        stereoProducer(
                ScriptedProcess.builder()
                    .output(outputOf(List.of(flacTrack()), flacFragment(0), lastBlock))
                    .build())
            .copiedRenditionOrigin(STEREO, atFlacTick(0))
            .sink(firstSink)
            .start();
    var replacement =
        stereoProducer(
                ScriptedProcess.builder().output(outputOf(List.of(flacTrack()), lastBlock)).build())
            .copiedRenditionOrigin(STEREO, atFlacTick(0))
            .startSequenceNumber(1)
            .start();

    assertThat(first.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(replacement.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(roundedFlacTime(10)).as("the last block's source time").isNotEqualTo(46_080);
    assertThat(timingsOf(STEREO, 1)).containsExactly(new Timing(10 * FLAC_FRAME, 1_000));
    assertThat(sink.contentOf("stereo/segment1.m4s"))
        .isEqualTo(firstSink.contentOf("stereo/segment1.m4s"));
  }

  @Test
  @DisplayName(
      "Should fail the attempt as an output mismatch and deliver nothing when a copied rendition's"
          + " codec is none whose samples the producer counts")
  void shouldFailAsAnOutputMismatchAndDeliverNothingWhenACopiedRenditionsCodecIsUncounted() {
    var pcm =
        Track.audio().trackId(STEREO_TRACK).sampleEntry(IsoBoxes.box("ipcm", new byte[28])).build();
    var process =
        ScriptedProcess.builder()
            .output(outputOf(List.of(pcm), fragmentOf(keyframeAt(0), roundedAacTraf(2, 0, 0))))
            .build();

    var producer = copiedStereoProducer(process).start();

    assertThat(failureOf(producer).reason()).isEqualTo(ProducerFailure.OUTPUT_MISMATCH);
    assertThat(sink.startedNames()).isEmpty();
  }

  private static Failed failureOf(Producer producer) {
    return assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .asInstanceOf(InstanceOfAssertFactories.type(Failed.class))
        .actual();
  }

  // The rendition job of the recorded output, with its three renditions in the output's order.
  private Producer.ProducerBuilder renditionProducer(ScriptedProcess process) {
    return producerLaunching(process).renditionLabels(LABELS);
  }

  // A producer of this process's output in 1 s segments, which copies the recorded libx264 video.
  private Producer.ProducerBuilder producerLaunching(ScriptedProcess process) {
    return Producer.builder()
        .launcher(new ScriptedProcessLauncher(_ -> process))
        .pipeline(new FfmpegPipeline.SingleProcess(List.of("ffmpeg")))
        .jobAttemptId(JOB_ATTEMPT_ID)
        .intervals(SegmentIntervals.onPlainGrid(1))
        .startSequenceNumber(0)
        .gracePeriod(Duration.ofSeconds(5))
        .stallTimeout(Duration.ofMinutes(1))
        .encodedFrameRate(Optional.<OutputFrameRate>empty())
        .videoDecision(VideoDecisionFixtures.copyOf("avc1.64000A"))
        .paddedAudioEnd(Optional.empty())
        .memoryBudget(SegmentMemoryBudget.forSlots(1))
        .pauses(new ProducerPauses())
        .sink(sink)
        .clock(MonotonicClock.system());
  }

  // The recorded rendition output's initialization segment and three seconds of its fragments.
  private static byte[] renditionOutput() {
    var seconds = IntStream.range(0, SECONDS).mapToObj(ProducerRenditionTest::secondOf);
    return concat(
        Stream.concat(Stream.of(bytesOfInitializationSegment(RENDITION_OUTPUT)), seconds)
            .toArray(byte[][]::new));
  }

  // What FFmpeg writes for the video alone over the same three seconds.
  private static byte[] videoAloneOutput() {
    var seconds = IntStream.range(0, SECONDS).mapToObj(second -> fragmentOf(videoTraf(second)));
    return concat(
        Stream.concat(Stream.of(bytesOfInitializationSegment(VIDEO_ALONE)), seconds)
            .toArray(byte[][]::new));
  }

  // One second of the rendition output: a keyframe of one second, and two half-second samples of
  // each rendition's audio. The recording's trex boxes declare no defaults, so each traf does.
  private static byte[] secondOf(int second) {
    var trafs =
        Stream.concat(
            Stream.of(videoTraf(second)),
            IntStream.range(0, RENDITIONS.size())
                .mapToObj(
                    index -> audioTraf(index + 2, second, RENDITIONS.get(index).timescale())));
    return fragmentOf(trafs.toArray(TrackFragment[]::new));
  }

  private static TrackFragment videoTraf(int second) {
    return TrackFragment.builder()
        .trackId(1)
        .baseMediaDecodeTime(second * VIDEO_TIMESCALE)
        .firstSampleFlags(SYNC_SAMPLE_FLAGS)
        .sampleDurations(List.of((int) VIDEO_TIMESCALE))
        .build();
  }

  private static TrackFragment audioTraf(int trackId, int second, int timescale) {
    return soundTraf(trackId, timescale, HalfSeconds.ofSecond(second));
  }

  // A sound track's samples of half a second each, from the first of these half seconds on.
  private static TrackFragment soundTraf(int trackId, int timescale, HalfSeconds halves) {
    return TrackFragment.builder()
        .trackId(trackId)
        .defaultSampleFlags(SYNC_SAMPLE_FLAGS)
        .baseMediaDecodeTime((long) halves.first() * timescale / 2)
        .sampleDurations(Collections.nCopies(halves.count(), timescale / 2))
        .build();
  }

  // The recorded output's video keyframe of this second, then each rendition's samples of these
  // half seconds.
  private static byte[] keyframeWithRenditions(int second, HalfSeconds halves) {
    var renditions = Stream.of(renditionTrafs(halves));
    return fragmentOf(
        Stream.concat(Stream.of(videoTraf(second)), renditions).toArray(TrackFragment[]::new));
  }

  private static TrackFragment[] renditionTrafs(HalfSeconds halves) {
    return RENDITIONS.stream()
        .map(rendition -> soundTraf(rendition.trackId(), rendition.timescale(), halves))
        .toArray(TrackFragment[]::new);
  }

  // The rendition's sample starts in each of the later segments, at each half second's start.
  private static List<List<Long>> halfSecondStartsOfTheLaterSegments(Rendition rendition) {
    var halfSecond = rendition.timescale() / 2L;
    return LATER_SEGMENTS.stream()
        .map(number -> List.of(2 * number * halfSecond, (2 * number + 1) * halfSecond))
        .toList();
  }

  private List<List<Mp4Samples.Sample>> samplesOfTheLaterSegments(Rendition rendition) {
    return LATER_SEGMENTS.stream()
        .map(number -> deliveredSamplesOf(rendition.label(), number))
        .toList();
  }

  private List<List<Long>> sampleStartsOfTheLaterSegments(Rendition rendition) {
    return LATER_SEGMENTS.stream()
        .map(number -> presentationTimesOf(rendition.label(), number))
        .toList();
  }

  // A one-rendition job's output: the 24 kHz video of IsoBoxes and a 48 kHz sound track.
  private static byte[] stereoOutput(byte[]... fragments) {
    var initialization =
        concat(ftyp(), moov(Track.video().build(), Track.audio().trackId(STEREO_TRACK).build()));
    return concat(
        Stream.concat(Stream.of(initialization), Stream.of(fragments)).toArray(byte[][]::new));
  }

  private Producer.ProducerBuilder stereoProducer(ScriptedProcess process) {
    return producerLaunching(process).renditionLabel(STEREO);
  }

  private static TrackFragment stereoTraf(HalfSeconds halves) {
    return soundTraf(STEREO_TRACK, SOUND_TIMESCALE, halves);
  }

  private static TrackFragment keyframeAt(int second) {
    return keyframe(second * (long) STEREO_VIDEO_TIMESCALE, STEREO_VIDEO_TIMESCALE);
  }

  // A video keyframe in the 24 kHz timescale of a one-rendition job's output.
  private static TrackFragment keyframe(long decodeTime, int duration) {
    return IsoBoxes.videoTraf()
        .baseMediaDecodeTime(decodeTime)
        .firstSampleFlags(SYNC_SAMPLE_FLAGS)
        .sampleDurations(List.of(duration))
        .build();
  }

  // The rendition's media segment, read with the rendition's own initialization segment.
  private Movie renditionSegment(String label, int number) {
    return Mp4Samples.read(
        concat(
            sink.contentOf(label + "/init.mp4"),
            sink.contentOf(label + "/segment" + number + ".m4s")));
  }

  private List<Long> presentationTimesOf(String label, int number) {
    return deliveredSamplesOf(label, number).stream()
        .map(Mp4Samples.Sample::presentationTime)
        .toList();
  }

  private List<Mp4Samples.Sample> deliveredSamplesOf(String label, int number) {
    var segment = renditionSegment(label, number);
    return segment.samplesOf(segment.audioTrack());
  }

  private List<String> renditionPaths(String label) {
    return sink.acceptedPaths().stream().filter(path -> path.startsWith(label + "/")).toList();
  }

  // The source's samples of the rendition's track that start in segment number's interval, as the
  // rendition's own track 1.
  private static List<Mp4Samples.Sample> sourceSamplesOf(
      Movie source, Rendition rendition, int number) {
    var start = (long) number * rendition.timescale();
    var end = start + rendition.timescale();
    return source.samplesOf(source.tracks().get((long) rendition.trackId())).stream()
        .filter(sample -> sample.presentationTime() >= start && sample.presentationTime() < end)
        .map(
            sample ->
                Mp4Samples.Sample.builder()
                    .trackId(1)
                    .decodeTime(sample.decodeTime())
                    .presentationTime(sample.presentationTime())
                    .duration(sample.duration())
                    .size(sample.size())
                    .flags(sample.flags())
                    .data(sample.data())
                    .build())
        .toList();
  }

  // The first bytes of a fragment, which the output ends inside of.
  private static byte[] truncated(byte[] fragment) {
    return Arrays.copyOf(fragment, 12);
  }

  // A moof of these trafs and an mdat that holds their samples, track by track, each byte its own
  // position in the mdat, so that no two adjacent samples hold the same bytes.
  private static byte[] fragmentOf(TrackFragment... trafs) {
    var sampleBytes = new byte[Stream.of(trafs).mapToInt(TrackFragment::sampleBytes).sum()];
    IntStream.range(0, sampleBytes.length).forEach(index -> sampleBytes[index] = (byte) index);
    return concat(moof(trafs), IsoBoxes.box("mdat", sampleBytes));
  }

  // An AV1 keyframe of one second at this time in the 24 kHz video timescale, whose temporal unit
  // repeats the av1C's sequence header.
  private static byte[] av1KeyframeFragment(long decodeTime) {
    var temporalUnit = HexFormat.of().parseHex(TEMPORAL_DELIMITER + av1SequenceHeader() + FRAME);
    var video =
        IsoBoxes.videoTraf()
            .baseMediaDecodeTime(decodeTime)
            .firstSampleFlags(SYNC_SAMPLE_FLAGS)
            .sampleDurations(List.of(24_000))
            .sampleSize(temporalUnit.length)
            .build();
    return concat(moof(video), IsoBoxes.box("mdat", temporalUnit));
  }

  private static byte[] av01Entry() {
    var av1C = IsoBoxes.box("av1C", HexFormat.of().parseHex(AV1C_FIELDS + av1SequenceHeader()));
    return IsoBoxes.box("av01", new byte[78], av1C);
  }

  private static String av1SequenceHeader() {
    return HexFormat.of().formatHex(SyntheticSequenceHeader.builder().build().obu());
  }

  private static VideoDecision av1Encode() {
    return VideoDecisionFixtures.encodeBuilder()
        .codecProfile(VideoCodecProfile.AV1_MAIN)
        .tier(Optional.of(VideoCodecTier.MAIN))
        .level(40)
        .codecString(AV1_CODEC_STRING)
        .build();
  }

  private static Track video(int trackId) {
    return Track.video().trackId(trackId).build();
  }

  private static Track sound(int trackId) {
    return Track.audio().trackId(trackId).build();
  }

  // The one-rendition job of stereoOutput, which copies the rendition from its first sample at 0.
  private Producer.ProducerBuilder copiedStereoProducer(ScriptedProcess process) {
    return stereoProducer(process).copiedRenditionOrigin(STEREO, atSoundTick(0));
  }

  // A one-rendition job's output from this second on: a keyframe each second, beside the copied
  // AAC frames whose grid times fall in that second.
  private static byte[] copiedStereoOutput(int firstSecond) {
    return stereoOutput(
        IntStream.range(firstSecond, SECONDS)
            .mapToObj(second -> fragmentOf(keyframeAt(second), roundedAacTraf(2, 0, second)))
            .toArray(byte[][]::new));
  }

  // The 24 kHz video of IsoBoxes, then these sound tracks.
  private static byte[] outputOf(List<Track> soundTracks, byte[]... fragments) {
    var tracks = Stream.concat(Stream.of(Track.video().build()), soundTracks.stream());
    var initialization = concat(ftyp(), moov(tracks.toArray(Track[]::new)));
    return concat(
        Stream.concat(Stream.of(initialization), Stream.of(fragments)).toArray(byte[][]::new));
  }

  // The AAC frames of a copy whose first frame starts at this tick, at the times a Matroska source
  // rounds to 1 ms, of the frames whose grid times fall in this second.
  private static TrackFragment roundedAacTraf(int trackId, long start, int second) {
    var timings = roundedAacTimings(start, second);
    return TrackFragment.builder()
        .trackId(trackId)
        .defaultSampleFlags(SYNC_SAMPLE_FLAGS)
        .baseMediaDecodeTime(timings.getFirst().presentationTime())
        .sampleDurations(timings.stream().map(timing -> (int) timing.duration()).toList())
        .build();
  }

  private static List<Timing> roundedAacTimings(long start, int second) {
    return LongStream.range(0, AAC_FRAMES_PER_SEGMENT)
        .map(index -> second * AAC_FRAMES_PER_SEGMENT + index)
        .mapToObj(
            frame ->
                new Timing(
                    roundedAacTime(start, frame),
                    roundedAacTime(start, frame + 1) - roundedAacTime(start, frame)))
        .toList();
  }

  private static long roundedAacTime(long start, long frame) {
    return Math.round((start + frame * AAC_FRAME) / 48.0) * 48;
  }

  private static List<List<Timing>> aacGridOfEachSegment(long start) {
    return IntStream.range(0, SECONDS).mapToObj(number -> aacGrid(start, number)).toList();
  }

  // The grid times and durations of a copy from this tick, of the frames in segment number.
  private static List<Timing> aacGrid(long start, int number) {
    return LongStream.range(0, AAC_FRAMES_PER_SEGMENT)
        .map(index -> number * AAC_FRAMES_PER_SEGMENT + index)
        .mapToObj(frame -> new Timing(start + frame * AAC_FRAME, AAC_FRAME))
        .toList();
  }

  // The second's keyframe and ten FLAC frames, each a frame header whose block size code gives
  // 4,608 samples, at the times a Matroska source rounds to 1 ms.
  private static byte[] flacFragment(int second) {
    var sourceTimes =
        LongStream.range(0, FLAC_FRAMES_PER_SEGMENT + 1L)
            .map(index -> second * FLAC_FRAMES_PER_SEGMENT + index)
            .map(ProducerRenditionTest::roundedFlacTime)
            .boxed()
            .toList();
    var header = HexFormat.of().parseHex(FLAC_FRAME_HEADER);
    return copiedFragment(
        second, sourceTimes, Collections.nCopies(FLAC_FRAMES_PER_SEGMENT, header));
  }

  // The second's keyframe and these copied frames of one size in the stereo track, each from its
  // source time to the next.
  private static byte[] copiedFragment(int second, List<Long> sourceTimes, List<byte[]> frames) {
    var flac =
        TrackFragment.builder()
            .trackId(STEREO_TRACK)
            .defaultSampleFlags(SYNC_SAMPLE_FLAGS)
            .baseMediaDecodeTime(sourceTimes.getFirst())
            .sampleDurations(
                IntStream.range(0, frames.size())
                    .mapToObj(index -> (int) (sourceTimes.get(index + 1) - sourceTimes.get(index)))
                    .toList())
            .sampleSize(frames.getFirst().length)
            .build();
    var mdat =
        concat(Stream.concat(Stream.of(new byte[1]), frames.stream()).toArray(byte[][]::new));
    return concat(moof(keyframeAt(second), flac), IsoBoxes.box("mdat", mdat));
  }

  // A 44.1 kHz FLAC track, whose dfLa's STREAMINFO declares its rate.
  private static Track flacTrack() {
    return Track.audio()
        .trackId(STEREO_TRACK)
        .timescale(FLAC_RATE)
        .sampleEntry(
            IsoBoxes.box(
                "fLaC",
                new byte[28],
                IsoBoxes.fullBox("dfLa", 0, HexFormat.of().parseHex(FLAC_STREAMINFO))))
        .build();
  }

  // A variable block size FLAC frame of 4,096 samples, whose header codes the number of its first
  // sample as UTF-8 codes a character.
  private static byte[] variableFlacFrame(long sampleNumber) {
    var number = String.valueOf(Character.toChars(Math.toIntExact(sampleNumber)));
    return concat(
        HexFormat.of().parseHex("FFF9C018"),
        number.getBytes(StandardCharsets.UTF_8),
        new byte[] {0x42});
  }

  // The decode time that an attempt from this frame of the copy on gives each frame it delivers in
  // its first segment, by the frame's index, which each frame's last byte holds.
  private Map<Integer, Long> decodeTimesFrom(Copy copy, int start) {
    var attemptSink = new RecordingSegmentSink();
    var process = ScriptedProcess.builder().output(copy.outputFrom(start)).build();

    var producer =
        stereoProducer(process)
            .copiedRenditionOrigin(STEREO, atSoundTick(copy.origin()))
            .sink(attemptSink)
            .start();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    var segment =
        Mp4Samples.read(
            concat(
                attemptSink.contentOf("stereo/init.mp4"),
                attemptSink.contentOf("stereo/segment0.m4s")));
    return segment.samplesOf(segment.audioTrack()).stream()
        .collect(
            Collectors.toMap(
                sample -> (int) sample.data().get(sample.data().limit() - 1),
                Mp4Samples.Sample::decodeTime));
  }

  // The second's keyframe and these AAC frames of the copy's grid at their own times, each lasting
  // until the next, the last until the frame given.
  private static byte[] aacFragment(int second, List<Integer> frames, int next) {
    var sourceTimes =
        Stream.concat(frames.stream(), Stream.of(next)).map(frame -> frame * AAC_FRAME).toList();
    return copiedFragment(
        second, sourceTimes, frames.stream().map(ProducerRenditionTest::aacFrame).toList());
  }

  // AAC frames of 1,024 samples at these source times, then the time after the last.
  private static Copy aacCopy(String description, long... sourceTimes) {
    var frames =
        IntStream.range(0, sourceTimes.length - 1).mapToObj(ProducerRenditionTest::aacFrame);
    return new Copy(
        description,
        Track.audio().trackId(STEREO_TRACK).build(),
        frames.toList(),
        boxed(sourceTimes),
        0,
        0);
  }

  // Opus frames of 960 samples at these source times, then the time after the last.
  private static Copy opusCopy(String description, long... sourceTimes) {
    var frames =
        IntStream.range(0, sourceTimes.length - 1).mapToObj(frame -> opusFrame(frame, 960));
    return new Copy(description, opusTrack(), frames.toList(), boxed(sourceTimes), 0, 0);
  }

  private static Map<Integer, Long> keptWhere(Map<Integer, Long> kept, Predicate<Integer> sample) {
    return kept.entrySet().stream()
        .filter(entry -> sample.test(entry.getKey()))
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  private static List<Long> boxed(long... values) {
    return LongStream.of(values).boxed().toList();
  }

  private static byte[] aacFrame(int index) {
    return new byte[] {0x21, (byte) index};
  }

  private static Track opusTrack() {
    return Track.audio()
        .trackId(STEREO_TRACK)
        .sampleEntry(IsoBoxes.box("Opus", new byte[28], IsoBoxes.box("dOps", new byte[11])))
        .build();
  }

  // An Opus packet of one CELT fullband frame of 480 or 960 samples, its TOC configuration 30 or
  // 31, then its index.
  private static byte[] opusFrame(int index, int samples) {
    return new byte[] {(byte) (samples == 480 ? 0xF0 : 0xF8), (byte) index};
  }

  private static Track eac3Track() {
    return Track.audio()
        .trackId(STEREO_TRACK)
        .sampleEntry(IsoBoxes.box("ec-3", new byte[28], IsoBoxes.box("dec3", new byte[5])))
        .build();
  }

  // A 64-byte 48 kHz E-AC-3 syncframe of independent substream 0, of numblkscod 2 (3 blocks) or 3
  // (6 blocks), whose last byte holds its index.
  private static byte[] eac3Frame(int index, int blocksCode) {
    var frame = new byte[64];
    System.arraycopy(
        new byte[] {0x0B, 0x77, 0x00, 0x1F, (byte) (blocksCode << 4 | 0x04), (byte) 0x80},
        0,
        frame,
        0,
        6);
    frame[63] = (byte) index;
    return frame;
  }

  private static MediaTime atFlacTick(long tick) {
    return new MediaTime(tick, new TimeBase(1, FLAC_RATE));
  }

  private static long roundedFlacTime(long frame) {
    return Math.round(Math.round(frame * FLAC_FRAME / 44.1) * 44.1);
  }

  private static MediaTime atSoundTick(long tick) {
    return new MediaTime(tick, new TimeBase(1, SOUND_TIMESCALE));
  }

  private List<List<Timing>> timingsOfEachSegment(String label) {
    return IntStream.range(0, SECONDS).mapToObj(number -> timingsOf(label, number)).toList();
  }

  private List<Timing> timingsOf(String label, int number) {
    return deliveredSamplesOf(label, number).stream()
        .map(sample -> new Timing(sample.presentationTime(), sample.duration()))
        .toList();
  }

  private record Timing(long presentationTime, long duration) {}

  /**
   * A copy in the stereo track whose first sample lies at origin: its frames, each frame's source
   * time and the time after the last, and the first frame after the source's overlap, if any.
   */
  @With
  record Copy(
      String description,
      Track track,
      List<byte[]> frames,
      List<Long> sourceTimes,
      long origin,
      int afterTheOverlap) {

    // The output of an attempt from this frame on, in its first second.
    byte[] outputFrom(int start) {
      return outputOf(
          List.of(track),
          copiedFragment(
              0,
              sourceTimes.subList(start, sourceTimes.size()),
              frames.subList(start, frames.size())));
    }

    @Override
    public String toString() {
      return description;
    }
  }

  private record Rendition(String label, int timescale, String alone) {

    // The rendition's sound track in the recorded output, after the video's track 1.
    int trackId() {
      return RENDITIONS.indexOf(this) + 2;
    }

    String pathOf(String name) {
      return label + "/" + name;
    }

    @Override
    public String toString() {
      return label;
    }
  }

  /** The video of an AV1 encode after its renditions' first two segments of audio. */
  record Av1Video(String description, List<byte[]> fragments) {

    @Override
    public String toString() {
      return description;
    }
  }

  /** Consecutive half seconds of a sound track's samples, from the first one's number on. */
  private record HalfSeconds(int first, int count) {

    static HalfSeconds ofSecond(int second) {
      return new HalfSeconds(2 * second, 2);
    }
  }

  /** The order in which the renditions' audio arrives beside the recorded output's video. */
  @Builder
  record Arrival(String description, List<byte[]> fragments) {

    byte[] output() {
      return concat(
          Stream.concat(
                  Stream.of(bytesOfInitializationSegment(RENDITION_OUTPUT)), fragments.stream())
              .toArray(byte[][]::new));
    }

    @Override
    public String toString() {
      return description;
    }
  }

  /**
   * An encoder whose first frame starts this many 48 kHz ticks before zero, and whose frames each
   * last this many.
   */
  record Priming(String encoder, int primingTicks, int frameTicks) {

    // The frames of the first second, from the one that starts before zero on.
    TrackFragment firstSecond() {
      return TrackFragment.builder()
          .trackId(STEREO_TRACK)
          .defaultSampleFlags(SYNC_SAMPLE_FLAGS)
          .decodeTimeVersion(1)
          .baseMediaDecodeTime((long) -primingTicks)
          .sampleDurations(Collections.nCopies(frames(), frameTicks))
          .build();
    }

    // Every frame's start but the first's, which lies before zero.
    List<Long> startsFromZero() {
      return LongStream.range(1, frames())
          .map(frame -> frame * frameTicks - primingTicks)
          .boxed()
          .toList();
    }

    private int frames() {
      return (SOUND_TIMESCALE + primingTicks) / frameTicks;
    }

    @Override
    public String toString() {
      return encoder + ", primed by " + primingTicks + " ticks";
    }
  }

  /** An output whose tracks do not match the job's three renditions. */
  @Builder
  record Layout(String description, List<Track> tracks) {

    byte[] output() {
      return concat(ftyp(), moov(tracks.toArray(Track[]::new)));
    }

    @Override
    public String toString() {
      return description;
    }
  }
}
