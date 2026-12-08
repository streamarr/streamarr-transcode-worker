package com.streamarr.transcode.engine;

import static com.streamarr.transcode.engine.InitializationSegmentFixtures.bytesOfInitializationSegment;
import static com.streamarr.transcode.engine.IsoBoxes.SYNC_SAMPLE_FLAGS;
import static com.streamarr.transcode.engine.IsoBoxes.concat;
import static com.streamarr.transcode.engine.IsoBoxes.ftyp;
import static com.streamarr.transcode.engine.IsoBoxes.mdat;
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
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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
      "Should deliver every rendition's initialization segment right after the variant's when an"
          + " AV1 encode holds the variant's until its first video sample")
  void shouldDeliverEveryRenditionsInitializationSegmentAfterTheVariantsWhenAnAv1EncodeHoldsIt() {
    var output =
        concat(
            ftyp(),
            moov(
                Track.video().sampleEntry(av01Entry()).build(),
                Track.audio().build(),
                Track.audio().trackId(3).timescale(44_100).build()),
            fragmentOf(audioTraf(2, 0, 48_000), audioTraf(3, 0, 44_100)),
            av1KeyframeFragment(0),
            av1KeyframeFragment(24_000));
    var process = ScriptedProcess.builder().output(output).build();

    var producer =
        producerLaunching(process)
            .videoDecision(av1Encode())
            .renditionLabel("opus-stereo")
            .renditionLabel("alac-lossless")
            .start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedPaths())
        .startsWith("init.mp4", "opus-stereo/init.mp4", "alac-lossless/init.mp4")
        .contains("segment0.m4s");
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
    await()
        .atMost(OUTCOME_LIMIT)
        .pollInterval(POLL_INTERVAL)
        .until(() -> workerBudget.tryReserveAtOnce(ONE_SLOT_CAPACITY));
    assertThat(workerBudget.tryReserveAtOnce(1)).as("a byte beyond the capacity").isFalse();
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
    return TrackFragment.builder()
        .trackId(trackId)
        .defaultSampleFlags(SYNC_SAMPLE_FLAGS)
        .baseMediaDecodeTime((long) second * timescale)
        .sampleDurations(List.of(timescale / 2, timescale / 2))
        .build();
  }

  // A moof of these trafs and an mdat that holds their one-byte samples, track by track.
  private static byte[] fragmentOf(TrackFragment... trafs) {
    var sampleBytes = Stream.of(trafs).mapToInt(TrackFragment::sampleBytes).sum();
    return concat(moof(trafs), mdat(sampleBytes));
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

  private record Rendition(String label, int timescale, String alone) {

    @Override
    public String toString() {
      return label;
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
