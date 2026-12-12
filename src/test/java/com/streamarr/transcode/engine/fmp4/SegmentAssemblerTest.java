package com.streamarr.transcode.engine.fmp4;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.transcode.engine.ExactSegmentStarts;
import com.streamarr.transcode.engine.OutputFrameRate;
import com.streamarr.transcode.engine.SegmentIntervalFixtures;
import com.streamarr.transcode.engine.VideoDecisionFixtures;
import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception.Reason;
import com.streamarr.transcode.fixtures.Mp4Samples;
import com.streamarr.transcode.fixtures.Mp4Samples.Sample;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Segment Assembler Tests")
class SegmentAssemblerTest {

  private static final long AUDIO_TICKS_PER_SECOND = 48_000;
  private static final long VIDEO_TICKS_PER_SECOND = 24_000;
  private static final int FIVE_POINT_NINE_SECONDS_OF_AUDIO = 283_200;
  private static final int A_TENTH_OF_A_SECOND_OF_AUDIO = 4_800;
  private static final int LATE_AUDIO_SAMPLE_BYTES = 1024 * 1024;

  // The reader admitted the initialization segment within the cap before the rewrite added the
  // planned static HDR metadata to its record.
  @Test
  @DisplayName(
      "Should refuse the initialization segment as exceeding the segment cap when the rewrite makes"
          + " it longer than the cap")
  void shouldRefuseTheInitializationSegmentWhenTheRewriteMakesItLongerThanTheCap() {
    var sampleEntry =
        IsoBoxes.box(
            "hvc1",
            new byte[78],
            IsoBoxes.box(
                "hvcC",
                HexFormat.of()
                    .parseHex(
                        "0101600000009000000000005AF000FCFDF8F800000F03"
                            + "A0000100024001A1000100024201A2000100024401")));
    var written = HevcCopies.initializationSegment(sampleEntry);
    var copy =
        VideoDecisionFixtures.copyBuilder()
            .codecString("hvc1.1.6.L90.90")
            .plannedOutput(
                Optional.of(
                    PlannedCopyOutputs.pqOutputBuilder()
                        .contentLightLevel(Optional.of(PlannedCopyOutputs.CONTENT_LIGHT_LEVEL))
                        .build()))
            .build();
    var assembler =
        SegmentAssembler.builder()
            .intervals(SegmentIntervalFixtures.onPlainGrid(1))
            .startSequenceNumber(0)
            .maximumSegmentBytes(written.length)
            .encodedFrameRate(Optional.empty())
            .videoDecision(copy)
            .paddedAudioEnd(Optional.empty())
            .build();

    assertThatThrownBy(() -> assembler.accept(new InitializationSegment(written)))
        .isInstanceOfSatisfying(
            FragmentedMp4Exception.class,
            exception -> assertThat(exception.getReason()).isEqualTo(Reason.EXCEEDS_SEGMENT_CAP));
  }

  @Test
  @DisplayName(
      "Should close the last media segment with only its interval's audio when audio past that"
          + " interval arrives before the output ends")
  void shouldCloseTheLastMediaSegmentWithOnlyItsIntervalsAudioWhenAudioPastThatIntervalArrives()
      throws IOException {
    var output =
        Mp4Stream.read(
            Mp4Stream.readerOf(
                IsoBoxes.concat(
                    IsoBoxes.ftyp(),
                    IsoBoxes.videoAndAudioMoov(),
                    KeyframeWithAudio.builder()
                        .videoTime(0)
                        .audioTime(0)
                        .audioDurations(List.of(24_000, 24_000))
                        .build()
                        .bytes(),
                    KeyframeWithAudio.builder()
                        .videoTime(24_000)
                        .audioTime(48_000)
                        .audioDurations(List.of(24_000, 24_000))
                        .build()
                        .bytes(),
                    audioOnly(96_000, 24_000, 24_000),
                    audioOnly(144_000, 24_000, 24_000))));
    var assembler = assemblerOfOneSecondSegments().build();

    var closed = assembleEvery(assembler, output);
    var last = closed.getLast();

    assertThat(audioStartsOf(output, last))
        .as("segment 1 holds 1 s to 2 s")
        .containsExactly(48_000L, 72_000L);
  }

  // Segment 1 starts at 1 s, where the encode's first frame at 24 fps presents; its keyframe
  // presents at 1.5 s.
  @Test
  @DisplayName(
      "Should fail with a first segment that opened late when an encode from a keyframe seek opens"
          + " its first segment after the first frame at or after its start")
  void shouldFailWithAFirstSegmentThatOpenedLateWhenAnEncodeFromASeekOpensItLate()
      throws IOException {
    var output = lateFirstSegment();
    var assembler = encodeFromSegment1().readsFromAKeyframeSeek(true).build();

    assertThatThrownBy(() -> assembleEveryFragment(assembler, output))
        .isInstanceOfSatisfying(
            FragmentedMp4Exception.class,
            exception ->
                assertThat(exception.getReason()).isEqualTo(Reason.FIRST_SEGMENT_OPENED_LATE));
  }

  // An attempt that reads from the source's start decodes every picture, so a first segment that
  // opens late holds no picture less than an attempt from segment 0.
  @Test
  @DisplayName(
      "Should deliver a first segment that opens after its start when the encode reads from the"
          + " source's start")
  void shouldDeliverAFirstSegmentThatOpensAfterItsStartWhenTheEncodeReadsFromTheSourcesStart()
      throws IOException {
    var output = lateFirstSegment();
    var assembler = encodeFromSegment1().build();

    var closed = assembleEvery(assembler, output);

    var movie =
        Mp4Samples.read(
            IsoBoxes.concat(output.initializationSegment().bytes(), bytesOf(closed.getLast())));
    assertThat(movie.samplesOf(movie.videoTrack()).getFirst().presentationTime())
        .as("segment 1 opens at 1.5 s")
        .isEqualTo(VIDEO_TICKS_PER_SECOND * 3 / 2);
  }

  // The order libx264 wrote at 1 fps in an encode from segment 4 of a 6 s grid. Its lookahead held
  // the video back, so the audio up to 29.9 s ran ahead of it, and no audio sample arrived behind
  // the video before segment 4's end. The mp4 muxer shifts the video's decode times by the two
  // frames that B-frames reorder, and the video's decode end runs up to a frame further past the
  // audio beside it, so segment 4's last audio sample arrives once the video's decode end is at
  // 33 s: the margin and two frames past the segment's end.
  @Test
  @DisplayName(
      "Should close a media segment with all of its audio when its last audio sample arrives behind"
          + " an encode that reorders its frames at one frame per second")
  void
      shouldCloseAMediaSegmentWithAllOfItsAudioWhenItsLastAudioSampleArrivesBehindAReorderingEncode()
          throws IOException {
    var segmentFive = reorderedFrames(videoTicksAt(30_000), VIDEO_TICKS_PER_SECOND, 4);
    var output =
        outputOf(
            audioOnly(audioTicksAt(24_000), FIVE_POINT_NINE_SECONDS_OF_AUDIO),
            framesOf(reorderedFrames(videoTicksAt(24_000), VIDEO_TICKS_PER_SECOND, 6)),
            framesOf(segmentFive.subList(0, 3)),
            audioOnly(audioTicksAt(29_900), A_TENTH_OF_A_SECOND_OF_AUDIO),
            framesOf(segmentFive.subList(3, 4)),
            audioOnly(audioTicksAt(30_000), A_TENTH_OF_A_SECOND_OF_AUDIO));

    var closed = assembleEvery(encodeFromSegment4(new OutputFrameRate(1, 1)), output);

    assertThat(audioStartsOf(output, closed.get(1)))
        .as("segment 4 holds 24 s to 30 s")
        .containsExactly(audioTicksAt(24_000), audioTicksAt(29_900));
  }

  // With no audio sample behind the video, only the video closes segment 4, once its decode end
  // has run the 1 s margin and three frames at the encode's rate past the segment's end at 30 s.
  // libx264 delays the decode times by its two B-frames even where forced keyframes leave it no
  // frame to reorder, so the floor holds for an encode whose frames present in decode order too.
  @ParameterizedTest(name = "{0}")
  @MethodSource("encodesAtOneAndTwoFramesPerSecond")
  @DisplayName(
      "Should close a media segment once the video runs the margin and three frames at the encode's"
          + " rate past the segment's end when the audio ended ahead of an encode")
  void shouldCloseAMediaSegmentOnceTheVideoRunsTheMarginAndThreeFramesPastItsEndWhenAudioEnded(
      String description, long framesPerSecond, FrameOrder order) throws IOException {
    var frameTicks = VIDEO_TICKS_PER_SECOND / framesPerSecond;
    var framesPerSegment = Math.toIntExact(6 * framesPerSecond);
    var output =
        outputOf(
            audioOnly(audioTicksAt(24_000), FIVE_POINT_NINE_SECONDS_OF_AUDIO),
            framesOf(order.frames(videoTicksAt(24_000), frameTicks, framesPerSegment)),
            framesOf(order.frames(videoTicksAt(30_000), frameTicks, framesPerSegment)));

    var assembler = encodeFromSegment4(new OutputFrameRate(framesPerSecond, 1));

    assertThat(videoEndWhenTheFirstMediaSegmentCloses(assembler, output))
        .isEqualTo(videoTicksAt(31_000) + 3 * frameTicks);
  }

  static Stream<Arguments> encodesAtOneAndTwoFramesPerSecond() {
    FrameOrder reordered = SegmentAssemblerTest::reorderedFrames;
    FrameOrder inDecodeOrder = SegmentAssemblerTest::framesInDecodeOrder;
    return Stream.of(
        Arguments.of("1 fps, reordered", 1L, reordered),
        Arguments.of("2 fps, reordered", 2L, reordered),
        Arguments.of("1 fps, in decode order", 1L, inDecodeOrder));
  }

  // A copy's sample durations do not show how far its source's encoder shifted its decode times,
  // so a copy closes segment 4 once the video's decode end has run the margin alone past its end.
  @Test
  @DisplayName(
      "Should close a media segment once the video runs the margin past the segment's end when the"
          + " audio ended ahead of a copy")
  void shouldCloseAMediaSegmentOnceTheVideoRunsTheMarginPastItsEndWhenAudioEndedAheadOfACopy()
      throws IOException {
    var output =
        outputOf(
            audioOnly(audioTicksAt(24_000), FIVE_POINT_NINE_SECONDS_OF_AUDIO),
            framesOf(reorderedFrames(videoTicksAt(24_000), VIDEO_TICKS_PER_SECOND, 6)),
            framesOf(reorderedFrames(videoTicksAt(30_000), VIDEO_TICKS_PER_SECOND, 6)));

    assertThat(videoEndWhenTheFirstMediaSegmentCloses(copyFromSegment4(), output))
        .isEqualTo(videoTicksAt(31_000));
  }

  @FunctionalInterface
  private interface FrameOrder {
    List<VideoFrame> frames(long from, long frameTicks, int count);
  }

  private static List<VideoFrame> framesInDecodeOrder(long from, long frameTicks, int count) {
    return LongStream.range(0, count)
        .mapToObj(
            frame ->
                new VideoFrame(from + frame * frameTicks, from + frame * frameTicks, frameTicks))
        .toList();
  }

  private static SegmentAssembler encodeFromSegment4(OutputFrameRate frameRate) {
    return fromSegment4()
        .encodedFrameRate(Optional.of(frameRate))
        .videoDecision(VideoDecisionFixtures.encodeBuilder().build())
        .build();
  }

  private static SegmentAssembler copyFromSegment4() {
    return fromSegment4()
        .encodedFrameRate(Optional.empty())
        .videoDecision(VideoDecisionFixtures.copyOf("avc1.64000A"))
        .build();
  }

  private static SegmentAssembler.SegmentAssemblerBuilder fromSegment4() {
    return SegmentAssembler.builder()
        .intervals(SegmentIntervalFixtures.onPlainGrid(6))
        .startSequenceNumber(4)
        .maximumSegmentBytes(Mp4Stream.SEGMENT_CAP)
        .paddedAudioEnd(Optional.empty());
  }

  private static Mp4Stream outputOf(byte[]... fragments) throws IOException {
    return Mp4Stream.read(
        Mp4Stream.readerOf(
            IsoBoxes.concat(
                IsoBoxes.ftyp(), IsoBoxes.videoAndAudioMoov(), IsoBoxes.concat(fragments))));
  }

  // The decode end of the last video sample that the assembler had taken when the first media
  // segment after the initialization segment closed.
  private static long videoEndWhenTheFirstMediaSegmentCloses(
      SegmentAssembler assembler, Mp4Stream output) {
    assembler.accept(output.initializationSegment());
    var videoEnd = Long.MIN_VALUE;
    for (var fragment : output.fragments()) {
      if (!fragment.videoSamples().isEmpty()) {
        var last = fragment.videoSamples().getLast();
        videoEnd = last.decodeTime() + last.duration();
      }

      if (!assembler.accept(fragment).closedSegments().isEmpty()) {
        return videoEnd;
      }
    }

    throw new AssertionError("no media segment closed before the output ended");
  }

  // Frames of this duration from this decode time, in libx264's order under the worker's B-pyramid:
  // after the first frame, a P-frame two ahead of the two B-frames that present before it, and an
  // ending pair or single frame in order. The frames present at the times they decode at,
  // rearranged.
  private static List<VideoFrame> reorderedFrames(long from, long frameTicks, int count) {
    var frames = new ArrayList<VideoFrame>();
    for (var position = 0; position < count; position++) {
      var shift = framesOfReordering(position, count);
      frames.add(
          new VideoFrame(
              from + position * frameTicks, from + (position + shift) * frameTicks, frameTicks));
    }

    return frames;
  }

  // How many frames after its decode position a frame presents.
  private static int framesOfReordering(int position, int count) {
    if (position == 0) {
      return 0;
    }

    var groupStart = position - (position - 1) % 3;
    var framesLeft = count - groupStart;
    if (framesLeft >= 3) {
      return new int[] {2, -1, -1}[position - groupStart];
    }

    if (framesLeft == 2) {
      return new int[] {1, -1}[position - groupStart];
    }

    return 0;
  }

  private static byte[] framesOf(List<VideoFrame> frames) {
    return IsoBoxes.concat(frames.stream().map(VideoFrame::bytes).toArray(byte[][]::new));
  }

  private static long videoTicksAt(long milliseconds) {
    return milliseconds * VIDEO_TICKS_PER_SECOND / 1000;
  }

  private static long audioTicksAt(long milliseconds) {
    return milliseconds * AUDIO_TICKS_PER_SECOND / 1000;
  }

  /**
   * One video sample in a fragment of its own, at these times in the 24 kHz video timescale, a
   * keyframe when it presents on a 6 s segment start.
   */
  private record VideoFrame(long decodeTime, long presentationTime, long duration) {

    byte[] bytes() {
      var video =
          IsoBoxes.videoTraf()
              .baseMediaDecodeTime(decodeTime)
              .sampleDurations(List.of(Math.toIntExact(duration)))
              .runVersion(1)
              .compositionOffset(Math.toIntExact(presentationTime - decodeTime));
      if (presentationTime % (6 * VIDEO_TICKS_PER_SECOND) == 0) {
        video.firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS);
      }

      return IsoBoxes.concat(IsoBoxes.moof(video.build()), IsoBoxes.mdat(1));
    }
  }

  private static Mp4Stream lateFirstSegment() throws IOException {
    return Mp4Stream.read(
        Mp4Stream.readerOf(
            IsoBoxes.concat(
                IsoBoxes.ftyp(),
                IsoBoxes.videoAndAudioMoov(),
                KeyframeWithAudio.builder()
                    .videoTime(0)
                    .audioTime(0)
                    .audioDurations(List.of(24_000))
                    .build()
                    .bytes(),
                KeyframeWithAudio.builder()
                    .videoTime(VIDEO_TICKS_PER_SECOND * 3 / 2)
                    .audioTime(24_000)
                    .audioDurations(List.of(24_000))
                    .build()
                    .bytes())));
  }

  private static SegmentAssembler.SegmentAssemblerBuilder encodeFromSegment1() {
    return assemblerOfOneSecondSegments()
        .startSequenceNumber(1)
        .encodedFrameRate(Optional.of(new OutputFrameRate(24, 1)));
  }

  @Test
  @DisplayName(
      "Should give a merged segment the audio of every slot it spans when the segment list merges"
          + " a slot without a keyframe")
  void shouldGiveAMergedSegmentTheAudioOfEverySlotItSpansWhenTheSegmentListMergesASlot()
      throws IOException {
    var output =
        Mp4Stream.read(
            Mp4Stream.readerOf(
                IsoBoxes.concat(
                    IsoBoxes.ftyp(),
                    IsoBoxes.videoAndAudioMoov(),
                    KeyframeWithAudio.builder()
                        .videoTime(0)
                        .audioTime(0)
                        .audioDurations(List.of(24_000, 24_000))
                        .build()
                        .bytes(),
                    IsoBoxes.concat(
                        IsoBoxes.moof(
                            IsoBoxes.videoTraf()
                                .baseMediaDecodeTime(24_000L)
                                .sampleDurations(List.of(Math.toIntExact(VIDEO_TICKS_PER_SECOND)))
                                .firstSampleFlags(IsoBoxes.NON_SYNC_SAMPLE_FLAGS)
                                .build(),
                            IsoBoxes.audioTraf()
                                .baseMediaDecodeTime(48_000L)
                                .sampleDurations(List.of(24_000, 24_000))
                                .build()),
                        IsoBoxes.mdat(3)),
                    KeyframeWithAudio.builder()
                        .videoTime(48_000)
                        .audioTime(96_000)
                        .audioDurations(List.of(24_000, 24_000))
                        .build()
                        .bytes())));
    // 1 s slots: slot 1 holds no keyframe, so segment 0 runs from 0 s to 2 s.
    var assembler =
        assemblerOfOneSecondSegments()
            .intervals(
                SegmentIntervalFixtures.onExactStarts(
                    1, new ExactSegmentStarts(List.of(0L, 2L), 1, 1)))
            .build();

    var closed = assembleEvery(assembler, output);

    assertThat(closed).as("the initialization segment and segments 0 and 1").hasSize(3);
    assertThat(audioStartsOf(output, closed.get(1)))
        .as("segment 0 holds 0 s to 2 s")
        .containsExactly(0L, 24_000L, 48_000L, 72_000L);
    assertThat(audioStartsOf(output, closed.get(2)))
        .as("segment 1 holds 2 s onwards")
        .containsExactly(96_000L, 120_000L);
  }

  @Test
  @DisplayName(
      "Should close the last listed segment with only the audio up to the advertised end, after"
          + " the held picture opens the listed segments past the video's end, when audio outlasts"
          + " the video and that end")
  void shouldCloseTheLastListedSegmentWithOnlyTheAudioUpToTheAdvertisedEndWhenAudioOutlastsIt()
      throws IOException {
    // The source's video ends at 2 s; the held picture's keyframes open segments 1 and 2 at 2 s
    // and 3 s, and the copied audio runs on to 5 s.
    var output =
        Mp4Stream.read(
            Mp4Stream.readerOf(
                IsoBoxes.concat(
                    IsoBoxes.ftyp(),
                    IsoBoxes.videoAndAudioMoov(),
                    KeyframeWithAudio.builder()
                        .videoTime(0)
                        .audioTime(0)
                        .audioDurations(List.of(24_000, 24_000))
                        .build()
                        .bytes(),
                    IsoBoxes.concat(
                        IsoBoxes.moof(
                            IsoBoxes.videoTraf()
                                .baseMediaDecodeTime(24_000L)
                                .sampleDurations(List.of(Math.toIntExact(VIDEO_TICKS_PER_SECOND)))
                                .firstSampleFlags(IsoBoxes.NON_SYNC_SAMPLE_FLAGS)
                                .build(),
                            IsoBoxes.audioTraf()
                                .baseMediaDecodeTime(48_000L)
                                .sampleDurations(List.of(24_000, 24_000))
                                .build()),
                        IsoBoxes.mdat(3)),
                    KeyframeWithAudio.builder()
                        .videoTime(48_000)
                        .audioTime(96_000)
                        .audioDurations(List.of(24_000, 24_000))
                        .build()
                        .bytes(),
                    KeyframeWithAudio.builder()
                        .videoTime(72_000)
                        .audioTime(144_000)
                        .audioDurations(List.of(24_000, 24_000))
                        .build()
                        .bytes(),
                    audioOnly(192_000, 24_000, 24_000))));
    // 1 s slots: slot 1 holds no keyframe, so segment 0 runs from 0 s to 2 s, and the last listed
    // segment, 2, runs from 3 s to the advertised end at 4 s.
    var assembler =
        assemblerOfOneSecondSegments()
            .intervals(
                SegmentIntervalFixtures.endingAt(
                    SegmentIntervalFixtures.onExactStarts(
                        1, new ExactSegmentStarts(List.of(0L, 2L, 3L), 1, 1)),
                    Duration.ofSeconds(4)))
            .build();

    var closed = assembleEvery(assembler, output);

    assertThat(closed).as("the initialization segment and segments 0, 1 and 2").hasSize(4);
    assertThat(audioStartsOf(output, closed.get(2)))
        .as("segment 1 holds 2 s to 3 s")
        .containsExactly(96_000L, 120_000L);
    assertThat(audioStartsOf(output, closed.get(3)))
        .as("segment 2 holds 3 s up to the advertised end")
        .containsExactly(144_000L, 168_000L);
  }

  @Test
  @DisplayName(
      "Should end the video at the advertised end in the last listed segment when a copied"
          + " video runs past that end")
  void shouldEndTheVideoAtTheAdvertisedEndInTheLastListedSegmentWhenACopiedVideoRunsPastIt()
      throws IOException {
    var output =
        Mp4Stream.read(
            Mp4Stream.readerOf(
                IsoBoxes.concat(
                    IsoBoxes.ftyp(),
                    IsoBoxes.videoAndAudioMoov(),
                    KeyframeWithAudio.builder()
                        .videoTime(0)
                        .audioTime(0)
                        .audioDurations(List.of(24_000, 24_000))
                        .build()
                        .bytes(),
                    KeyframeWithAudio.builder()
                        .videoTime(24_000)
                        .audioTime(48_000)
                        .audioDurations(List.of(24_000, 24_000))
                        .build()
                        .bytes(),
                    KeyframeWithAudio.builder()
                        .videoTime(48_000)
                        .audioTime(96_000)
                        .audioDurations(List.of(24_000, 24_000))
                        .build()
                        .bytes())));
    // 1 s slots, one listed segment that ends at the advertised end at 2 s; the source's keyframe
    // at 2 s starts no segment that the playlist advertises.
    var assembler =
        assemblerOfOneSecondSegments()
            .intervals(
                SegmentIntervalFixtures.endingAt(
                    SegmentIntervalFixtures.onExactStarts(
                        1, new ExactSegmentStarts(List.of(0L), 1, 1)),
                    Duration.ofSeconds(2)))
            .build();

    var closed = assembleEvery(assembler, output);

    assertThat(closed).as("the initialization segment and segment 0").hasSize(2);
    var segment =
        Mp4Samples.read(
            IsoBoxes.concat(output.initializationSegment().bytes(), bytesOf(closed.getLast())));
    assertThat(segment.samplesOf(segment.videoTrack()))
        .extracting(Sample::presentationTime)
        .as("segment 0 holds only the video before the advertised end")
        .containsExactly(0L, 24_000L);
    assertThat(audioStartsOf(output, closed.getLast()))
        .as("segment 0's audio stops at the advertised end")
        .containsExactly(0L, 24_000L, 48_000L, 72_000L);
  }

  @Test
  @DisplayName(
      "Should drop the padded audio that starts at or after the advertised end, without refusing"
          + " it as late, when an attempt pads its audio with silence")
  void shouldDropThePaddedAudioThatStartsAtOrAfterTheAdvertisedEndWhenAnAttemptPadsItsAudio()
      throws IOException {
    var output =
        Mp4Stream.read(
            Mp4Stream.readerOf(
                IsoBoxes.concat(
                    IsoBoxes.ftyp(),
                    IsoBoxes.videoAndAudioMoov(),
                    KeyframeWithAudio.builder()
                        .videoTime(0)
                        .audioTime(0)
                        .audioDurations(List.of(24_000, 24_000))
                        .build()
                        .bytes(),
                    KeyframeWithAudio.builder()
                        .videoTime(24_000)
                        .audioTime(48_000)
                        .audioDurations(List.of(12_000, 12_000, 12_000, 12_000))
                        .build()
                        .bytes())));
    var assembler =
        assemblerOfOneSecondSegments()
            .paddedAudioEnd(Optional.of(Duration.ofMillis(1_500)))
            .build();

    var closed = assembleEvery(assembler, output);

    assertThat(audioStartsOf(output, closed.getLast()))
        .as("segment 1 up to the advertised end at 1.5 s; the last sample keeps its full length")
        .containsExactly(48_000L, 60_000L);
  }

  @Test
  @DisplayName(
      "Should close the last media segment within the segment cap when audio past its interval"
          + " outgrows the cap")
  void shouldCloseTheLastMediaSegmentWithinTheSegmentCapWhenAudioPastItsIntervalOutgrowsTheCap()
      throws IOException {
    var segmentCap = 4096;
    var tail = new ArrayList<byte[]>();
    for (var second = 1; second <= 8; second++) {
      tail.add(audioOnlyOfSampleSize(second * AUDIO_TICKS_PER_SECOND, segmentCap / 4));
    }

    var output =
        Mp4Stream.read(
            Mp4Stream.readerOf(
                IsoBoxes.concat(
                    IsoBoxes.ftyp(),
                    IsoBoxes.videoAndAudioMoov(),
                    KeyframeWithAudio.builder()
                        .videoTime(0)
                        .audioTime(0)
                        .audioDurations(List.of(24_000, 24_000))
                        .build()
                        .bytes(),
                    IsoBoxes.concat(tail.toArray(byte[][]::new)))));
    var assembler = assemblerOfOneSecondSegments().maximumSegmentBytes(segmentCap).build();

    var closed = assembleEvery(assembler, output);

    assertThat(closed).hasSize(2);
    assertThat(audioStartsOf(output, closed.getLast())).containsExactly(0L, 24_000L);
  }

  @Test
  @DisplayName(
      "Should neither charge nor keep a delivered segment's audio fragment when a later segment"
          + " awaiting its audio grouped that fragment")
  void
      shouldNeitherChargeNorKeepADeliveredSegmentsAudioFragmentWhenALaterSegmentAwaitingItsAudioGroupedThatFragment()
          throws IOException {
    var assembler = assemblerOfOneSecondSegments().build();

    var lateAudio = new WeakReference<>(deliverSegmentZeroWhileSegmentOneAwaitsAudio(assembler));

    assertThat(assembler.heldBytes())
        .as("what the assembler charges, without the delivered audio")
        .isLessThan(LATE_AUDIO_SAMPLE_BYTES);
    await()
        .alias("the assembler no longer references the delivered audio's fragment")
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(50))
        .until(
            () -> {
              System.gc();
              return lateAudio.refersTo(null);
            });
    // A collected assembler would free the fragment too.
    Reference.reachabilityFence(assembler);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("assemblersLackingARequiredArgument")
  @DisplayName("Should refuse to build an assembler when it lacks a required argument")
  void shouldRefuseToBuildAnAssemblerWhenItLacksARequiredArgument(
      String argument, SegmentAssembler.SegmentAssemblerBuilder builder) {
    assertThatNullPointerException().isThrownBy(builder::build).withMessageContaining(argument);
  }

  // The builder's setters refuse null themselves, so each assembler leaves its argument unset.
  static Stream<Arguments> assemblersLackingARequiredArgument() {
    return Stream.of(
        Arguments.of(
            "encodedFrameRate",
            assembler().videoDecision(VideoDecisionFixtures.encodeBuilder().build())),
        Arguments.of(
            "videoDecision", assembler().encodedFrameRate(Optional.<OutputFrameRate>empty())),
        Arguments.of(
            "paddedAudioEnd",
            assembler()
                .encodedFrameRate(Optional.<OutputFrameRate>empty())
                .videoDecision(VideoDecisionFixtures.encodeBuilder().build())));
  }

  private static SegmentAssembler.SegmentAssemblerBuilder assemblerOfOneSecondSegments() {
    return SegmentAssembler.builder()
        .intervals(SegmentIntervalFixtures.onPlainGrid(1))
        .startSequenceNumber(0)
        .maximumSegmentBytes(Mp4Stream.SEGMENT_CAP)
        .encodedFrameRate(Optional.empty())
        .videoDecision(VideoDecisionFixtures.copyOf("avc1.64000A"))
        .paddedAudioEnd(Optional.empty());
  }

  // Every segment the units close, the initialization segment first, then those the end closes.
  private static List<ClosedSegment> assembleEvery(SegmentAssembler assembler, Mp4Stream output) {
    var closed = assembleEveryFragment(assembler, output);
    closed.addAll(assembler.finish());
    return closed;
  }

  // Segment 0's second audio sample arrives in an audio-only fragment after segment 1's keyframe,
  // so that segment 1 holds that fragment but takes nothing from it. Segment 1's first audio
  // sample then closes segment 0 while segment 1 awaits its audio. Returns that fragment, which
  // nothing outside the assembler references once this returns.
  private static Fragment deliverSegmentZeroWhileSegmentOneAwaitsAudio(SegmentAssembler assembler)
      throws IOException {
    var output =
        Mp4Stream.read(
            Mp4Stream.readerOf(
                IsoBoxes.concat(
                    IsoBoxes.ftyp(),
                    IsoBoxes.videoAndAudioMoov(),
                    KeyframeWithAudio.builder()
                        .videoTime(0)
                        .audioTime(0)
                        .audioDurations(List.of(24_000))
                        .build()
                        .bytes(),
                    halfSecondKeyframe(24_000),
                    audioOnlyOfSampleSize(24_000, LATE_AUDIO_SAMPLE_BYTES),
                    halfSecondKeyframe(48_000),
                    audioOnly(48_000, 24_000))));

    var closed = assembleEveryFragment(assembler, output);

    assertThat(closed).as("the initialization segment and segment 0").hasSize(2);
    return output.fragments().get(2);
  }

  private static List<ClosedSegment> assembleEveryFragment(
      SegmentAssembler assembler, Mp4Stream output) {
    var closed = new ArrayList<>(assembler.accept(output.initializationSegment()).closedSegments());
    output
        .fragments()
        .forEach(fragment -> closed.addAll(assembler.accept(fragment).closedSegments()));
    return closed;
  }

  private static List<Long> audioStartsOf(Mp4Stream output, ClosedSegment segment) {
    var movie =
        Mp4Samples.read(IsoBoxes.concat(output.initializationSegment().bytes(), bytesOf(segment)));
    return movie.samplesOf(movie.audioTrack()).stream().map(Sample::presentationTime).toList();
  }

  private static byte[] bytesOf(ClosedSegment segment) {
    var bytes = new ByteArrayOutputStream();
    for (ByteBuffer part : segment.write(() -> Duration.ZERO).content()) {
      var copy = new byte[part.remaining()];
      part.get(copy);
      bytes.writeBytes(copy);
    }

    return bytes.toByteArray();
  }

  /** A fragment of one second of video from a keyframe and the audio samples it carries. */
  @Builder
  private record KeyframeWithAudio(long videoTime, long audioTime, List<Integer> audioDurations) {

    byte[] bytes() {
      return IsoBoxes.concat(
          IsoBoxes.moof(
              IsoBoxes.videoTraf()
                  .baseMediaDecodeTime(videoTime)
                  .sampleDurations(List.of(Math.toIntExact(VIDEO_TICKS_PER_SECOND)))
                  .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
                  .build(),
              IsoBoxes.audioTraf()
                  .baseMediaDecodeTime(audioTime)
                  .sampleDurations(audioDurations)
                  .build()),
          IsoBoxes.mdat(1 + audioDurations.size()));
    }
  }

  private static byte[] halfSecondKeyframe(long videoTime) {
    return IsoBoxes.concat(
        IsoBoxes.moof(
            IsoBoxes.videoTraf()
                .baseMediaDecodeTime(videoTime)
                .sampleDurations(List.of(Math.toIntExact(VIDEO_TICKS_PER_SECOND / 2)))
                .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
                .build()),
        IsoBoxes.mdat(1));
  }

  private static byte[] audioOnly(long audioTime, Integer... audioDurations) {
    return IsoBoxes.concat(
        IsoBoxes.moof(
            IsoBoxes.audioTraf()
                .baseMediaDecodeTime(audioTime)
                .sampleDurations(List.of(audioDurations))
                .build()),
        IsoBoxes.mdat(audioDurations.length));
  }

  // A fragment of one second-long audio sample of this many bytes.
  private static byte[] audioOnlyOfSampleSize(long audioTime, int sampleSize) {
    return IsoBoxes.concat(
        IsoBoxes.moof(
            IsoBoxes.audioTraf()
                .baseMediaDecodeTime(audioTime)
                .sampleDurations(List.of(Math.toIntExact(AUDIO_TICKS_PER_SECOND)))
                .sampleSize(sampleSize)
                .build()),
        IsoBoxes.mdat(sampleSize));
  }

  private static SegmentAssembler.SegmentAssemblerBuilder assembler() {
    return SegmentAssembler.builder()
        .intervals(SegmentIntervalFixtures.onPlainGrid(6))
        .startSequenceNumber(0)
        .maximumSegmentBytes(1024);
  }
}
