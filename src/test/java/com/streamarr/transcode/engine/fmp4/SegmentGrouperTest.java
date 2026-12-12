package com.streamarr.transcode.engine.fmp4;

import static com.streamarr.transcode.engine.fmp4.Fragments.fragmentBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.streamarr.transcode.engine.ExactSegmentStarts;
import com.streamarr.transcode.engine.MediaTime;
import com.streamarr.transcode.engine.SegmentIntervalFixtures;
import com.streamarr.transcode.engine.SegmentIntervals;
import com.streamarr.transcode.engine.TimeBase;
import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception.Reason;
import com.streamarr.transcode.engine.fmp4.GroupingOutcome.NothingClosed;
import com.streamarr.transcode.engine.fmp4.GroupingOutcome.SegmentNumberSkipped;
import com.streamarr.transcode.engine.fmp4.GroupingOutcome.SegmentsClosed;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Segment Grouper Tests")
class SegmentGrouperTest {

  private static final SegmentIntervals SIX_SECOND_INTERVALS =
      SegmentIntervalFixtures.onPlainGrid(6);
  // Keyframes 10 s apart on 3 s slots: segments start at 0 s, 9 s, 18 s and 30 s.
  private static final SegmentIntervals MERGED_THREE_SECOND_SLOTS =
      SegmentIntervalFixtures.onExactStarts(
          3, new ExactSegmentStarts(List.of(0L, 9L, 18L, 30L), 1, 1));
  private static final long MILLISECONDS = 1000;
  private static final long SEGMENT_CAP = Mp4Stream.SEGMENT_CAP;
  private static final long FRAGMENT_BYTES = 2;
  private static final GroupingOutcome NOTHING_CLOSED = new NothingClosed();
  private static final long VIDEO_TRACK_ID = 1;

  @Test
  @DisplayName("Should deliver nothing when the first keyframe opens a segment")
  void shouldDeliverNothingWhenTheFirstKeyframeOpensASegment() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);

    assertThat(grouper.accept(keyframeAt(0))).isEqualTo(NOTHING_CLOSED);
  }

  @ParameterizedTest
  @CsvSource({"true, true", "true, false", "false, true", "false, false"})
  @DisplayName("Should discard dependent pictures when their reference is at the advertised end")
  void shouldDiscardDependentPicturesWhenTheirReferenceIsAtTheAdvertisedEnd(
      boolean keyframe, boolean sameFragment) {
    var grouper =
        new SegmentGrouper(
            SegmentIntervalFixtures.endingAt(SIX_SECOND_INTERVALS, Duration.ofSeconds(4)),
            0,
            SEGMENT_CAP);
    var first = keyframeAt(0);
    var reference =
        Sample.builder()
            .decodeTime(4_000)
            .duration(100)
            .flags(keyframe ? IsoBoxes.SYNC_SAMPLE_FLAGS : IsoBoxes.NON_SYNC_SAMPLE_FLAGS)
            .build();
    var leading =
        Sample.builder()
            .decodeTime(4_100)
            .compositionOffset(-200)
            .duration(100)
            .flags(IsoBoxes.NON_SYNC_SAMPLE_FLAGS)
            .build();
    var groups =
        sameFragment
            ? List.of(List.of(reference, leading))
            : List.of(List.of(reference), List.of(leading));

    grouper.accept(first);
    groups.forEach(
        samples ->
            grouper.accept(fragmentBuilder().tracks(first.tracks()).videoSamples(samples).build()));

    assertThat(grouper.finish()).contains(segment(0, first));
  }

  @Test
  @DisplayName("Should close the open segment when a keyframe starts inside the next interval")
  void shouldCloseTheOpenSegmentWhenAKeyframeStartsInsideTheNextInterval() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);
    var first = keyframeAt(0);
    var second = nonSyncAt(1_001);

    grouper.accept(first);
    grouper.accept(second);

    assertThat(grouper.accept(keyframeAt(6_006))).isEqualTo(closed(segment(0, first, second)));
  }

  @Test
  @DisplayName(
      "Should keep a second keyframe in the open segment when it starts in the same interval")
  void shouldKeepASecondKeyframeInTheOpenSegmentWhenItStartsInTheSameInterval() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);
    var timescale = 24_000L;
    var first = keyframeAt(0, timescale);
    var gopKeyframe = keyframeAt(143_143, timescale);

    grouper.accept(first);

    assertThat(grouper.accept(gopKeyframe)).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(keyframeAt(144_144, timescale)))
        .isEqualTo(closed(segment(0, first, gopKeyframe)));
  }

  @Test
  @DisplayName(
      "Should keep a non-sync fragment in the open segment when it starts past the interval")
  void shouldKeepANonSyncFragmentInTheOpenSegmentWhenItStartsPastTheInterval() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);
    var keyframe = keyframeAt(0);
    var lateNonSync = nonSyncAt(7_000);

    grouper.accept(keyframe);

    assertThat(grouper.accept(lateNonSync)).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(keyframeAt(7_500)))
        .isEqualTo(closed(segment(0, keyframe, lateNonSync)));
  }

  @Test
  @DisplayName("Should keep video-less fragments in the open segment when they follow the video")
  void shouldKeepVideoLessFragmentsInTheOpenSegmentWhenTheyFollowTheVideo() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);
    var keyframe = keyframeAt(0);
    var firstAudio = audioOnly();
    var secondAudio = audioOnly();

    grouper.accept(keyframe);
    grouper.accept(firstAudio);
    grouper.accept(secondAudio);

    assertThat(grouper.finish()).contains(segment(0, keyframe, firstAudio, secondAudio));
  }

  @Test
  @DisplayName("Should close the open segment when the stream ends")
  void shouldCloseTheOpenSegmentWhenTheStreamEnds() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);
    var first = keyframeAt(0);
    var second = keyframeAt(6_000);
    var third = nonSyncAt(7_000);

    grouper.accept(first);
    var closedByKeyframe = grouper.accept(second);
    grouper.accept(third);

    assertThat(closedByKeyframe).isEqualTo(closed(segment(0, first)));
    assertThat(grouper.finish()).contains(segment(1, second, third));
  }

  @Test
  @DisplayName("Should deliver nothing when the stream ends before any segment opens")
  void shouldDeliverNothingWhenTheStreamEndsBeforeAnySegmentOpens() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);

    grouper.accept(audioOnly());

    assertThat(grouper.finish()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should add waiting fragments to the first segment when they arrive before any segment opens")
  void shouldAddWaitingFragmentsToTheFirstSegmentWhenTheyArriveBeforeAnySegmentOpens() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);
    var audio = audioOnly();
    var nonSync = nonSyncAt(0);
    var keyframe = keyframeAt(40);

    grouper.accept(audio);
    grouper.accept(nonSync);
    grouper.accept(keyframe);

    assertThat(grouper.finish()).contains(segment(0, audio, nonSync, keyframe));
  }

  @Test
  @DisplayName("Should open the start sequence number when the first keyframe lies in its interval")
  void shouldOpenTheStartSequenceNumberWhenTheFirstKeyframeLiesInItsInterval() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 5, SEGMENT_CAP);
    var keyframe = keyframeAt(30_000);

    grouper.accept(keyframe);

    assertThat(grouper.accept(keyframeAt(36_000))).isEqualTo(closed(segment(5, keyframe)));
  }

  @Test
  @DisplayName("Should discard preroll and its following fragments when a later keyframe opens")
  void shouldDiscardPrerollAndItsFollowingFragmentsWhenALaterKeyframeOpens() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 5, SEGMENT_CAP);
    var startKeyframe = keyframeAt(30_030);

    assertThat(grouper.accept(keyframeAt(27_000))).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(nonSyncAt(28_000))).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(audioOnly())).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(startKeyframe)).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(keyframeAt(36_000))).isEqualTo(closed(segment(5, startKeyframe)));
  }

  @Test
  @DisplayName("Should discard every preroll segment when the preroll spans several intervals")
  void shouldDiscardEveryPrerollSegmentWhenThePrerollSpansSeveralIntervals() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 5, SEGMENT_CAP);
    var startKeyframe = keyframeAt(30_000);

    assertThat(grouper.accept(keyframeAt(9_000))).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(keyframeAt(21_000))).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(keyframeAt(27_000))).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(startKeyframe)).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.finish()).contains(segment(5, startKeyframe));
  }

  @Test
  @DisplayName("Should discard fragments waiting for a segment when the first segment is preroll")
  void shouldDiscardFragmentsWaitingForASegmentWhenTheFirstSegmentIsPreroll() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 5, SEGMENT_CAP);
    var startKeyframe = keyframeAt(30_000);

    grouper.accept(audioOnly());
    grouper.accept(keyframeAt(27_000));
    grouper.accept(startKeyframe);

    assertThat(grouper.finish()).contains(segment(5, startKeyframe));
  }

  @Test
  @DisplayName("Should discard the preroll when the stream ends before the start sequence number")
  void shouldDiscardThePrerollWhenTheStreamEndsBeforeTheStartSequenceNumber() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 5, SEGMENT_CAP);

    grouper.accept(keyframeAt(27_000));
    grouper.accept(nonSyncAt(28_000));

    assertThat(grouper.finish()).isEmpty();
  }

  @Test
  @DisplayName("Should place a keyframe below segment zero when its presentation time is negative")
  void shouldPlaceAKeyframeBelowSegmentZeroWhenItsPresentationTimeIsNegative() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);
    var zero = keyframeAt(0);

    assertThat(grouper.accept(keyframeAt(-6_001))).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(keyframeAt(-1))).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(zero)).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.finish()).contains(segment(0, zero));
  }

  @Test
  @DisplayName(
      "Should report the open segment with the skip when a keyframe skips a segment number")
  void shouldReportTheOpenSegmentWithTheSkipWhenAKeyframeSkipsASegmentNumber() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);
    var first = keyframeAt(0);
    var second = keyframeAt(6_000);
    var secondNonSync = nonSyncAt(7_000);

    grouper.accept(first);
    grouper.accept(nonSyncAt(1_000));
    grouper.accept(second);
    grouper.accept(secondNonSync);

    assertThat(grouper.accept(keyframeAt(18_000)))
        .isEqualTo(new SegmentNumberSkipped(List.of(segment(1, second, secondNonSync)), 2, 3));
  }

  @Test
  @DisplayName("Should fail with a skipped segment number when a producer reads the skip")
  void shouldFailWithASkippedSegmentNumberWhenAProducerReadsTheSkip() {
    var skipped = new SegmentNumberSkipped(List.of(), 2, 3);

    assertThat(skipped.failure())
        .extracting(FragmentedMp4Exception::getReason)
        .isEqualTo(Reason.SKIPPED_SEGMENT_NUMBER);
    assertThat(skipped.failure())
        .hasMessageContaining("segment 3")
        .hasMessageContaining("segment 2");
  }

  // Segment 3 starts at 18 s; its first frame at 24 fps presents there too. The keyframe at 20 s is
  // the first that the attempt decoded after a seek that landed past the one that fills 18 s.
  @ParameterizedTest
  @ValueSource(longs = {20_000, 24_000, 30_000})
  @DisplayName(
      "Should fail with a first segment that opened late when the keyframe that opens the first"
          + " segment presents after the latest opening")
  void shouldFailWithAFirstSegmentThatOpenedLateWhenItsKeyframePresentsAfterTheLatestOpening(
      long openingTime) {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 3, SEGMENT_CAP);
    grouper.refuseAFirstSegmentOpenedAfter(new MediaTime(18, new TimeBase(1, 1)));
    var late = keyframeAt(openingTime);

    assertFailure(() -> grouper.accept(late), Reason.FIRST_SEGMENT_OPENED_LATE);
  }

  @Test
  @DisplayName("Should report a skipped segment when the first segment opened on time")
  void shouldReportASkippedSegmentWhenTheFirstSegmentOpenedOnTime() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 3, SEGMENT_CAP);
    grouper.refuseAFirstSegmentOpenedAfter(new MediaTime(18, new TimeBase(1, 1)));
    var opening = keyframeAt(18_000);
    grouper.accept(opening);

    var result = grouper.accept(keyframeAt(30_000));

    assertThat(result).isEqualTo(new SegmentNumberSkipped(List.of(segment(3, opening)), 4, 5));
  }

  @Test
  @DisplayName(
      "Should name the segment, its opening and its first frame in seconds when the first segment"
          + " opened late")
  void shouldNameTheSegmentItsOpeningAndItsFirstFrameInSecondsWhenTheFirstSegmentOpenedLate() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 3, SEGMENT_CAP);
    grouper.refuseAFirstSegmentOpenedAfter(new MediaTime(18, new TimeBase(1, 1)));
    var late = keyframeAt(20_500);

    assertThatExceptionOfType(FragmentedMp4Exception.class)
        .isThrownBy(() -> grouper.accept(late))
        .withMessageEndingWith("segment 3 opens at 20.5 s, after its first frame at 18 s");
  }

  @Test
  @DisplayName(
      "Should open the first segment and a later segment that opens late when the first segment's"
          + " keyframe presents on the latest opening")
  void shouldOpenTheFirstSegmentWhenItsKeyframePresentsOnTheLatestOpening() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 3, SEGMENT_CAP);
    grouper.refuseAFirstSegmentOpenedAfter(new MediaTime(18, new TimeBase(1, 1)));
    var preroll = keyframeAt(12_000);
    var opening = keyframeAt(18_000);
    var lateNext = keyframeAt(25_000);

    assertThat(grouper.accept(preroll)).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(opening)).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(lateNext)).isEqualTo(closed(segment(3, opening)));
  }

  @Test
  @DisplayName(
      "Should open the first segment wherever its keyframe presents when the attempt refuses no late"
          + " opening")
  void shouldOpenTheFirstSegmentWhereverItsKeyframePresentsWhenTheAttemptRefusesNoLateOpening() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 3, SEGMENT_CAP);
    var late = keyframeAt(20_000);

    assertThat(grouper.accept(late)).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.finish()).contains(segment(3, late));
  }

  @Test
  @DisplayName("Should take no further fragment when a keyframe skipped a segment number")
  void shouldTakeNoFurtherFragmentWhenAKeyframeSkippedASegmentNumber() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);
    grouper.accept(keyframeAt(0));
    grouper.accept(keyframeAt(12_000));
    var later = audioOnly();

    assertThatIllegalStateException().isThrownBy(() -> grouper.accept(later));
    assertThatIllegalStateException().isThrownBy(grouper::finish);
  }

  @Test
  @DisplayName(
      "Should report the skip with no segment when the first keyframe lies past the start"
          + " sequence number")
  void shouldReportTheSkipWithNoSegmentWhenTheFirstKeyframeLiesPastTheStartSequenceNumber() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 5, SEGMENT_CAP);
    grouper.accept(audioOnly());

    assertThat(grouper.accept(keyframeAt(36_000)))
        .isEqualTo(new SegmentNumberSkipped(List.of(), 5, 6));
  }

  @Test
  @DisplayName(
      "Should discard the preroll with the skip when the preroll's next keyframe lies past the start"
          + " sequence number")
  void
      shouldDiscardThePrerollWithTheSkipWhenThePrerollsNextKeyframeLiesPastTheStartSequenceNumber() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 5, SEGMENT_CAP);
    grouper.accept(keyframeAt(27_000));
    grouper.accept(nonSyncAt(28_000));

    assertThat(grouper.accept(keyframeAt(36_000)))
        .isEqualTo(new SegmentNumberSkipped(List.of(), 5, 6));
  }

  @ParameterizedTest
  @CsvSource({"6000, 5999", "3000, 2000"})
  @DisplayName("Should fail when a keyframe starts before the previous keyframe")
  void shouldFailWhenAKeyframeStartsBeforeThePreviousKeyframe(long previous, long next) {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);
    grouper.accept(keyframeAt(0));
    grouper.accept(keyframeAt(previous));
    var earlier = keyframeAt(next);

    assertFailure(() -> grouper.accept(earlier), Reason.PRESENTATION_TIME_REGRESSED);
  }

  @Test
  @DisplayName("Should fail when a fragment would make the open segment exceed the segment cap")
  void shouldFailWhenAFragmentWouldMakeTheOpenSegmentExceedTheSegmentCap() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, 3 * FRAGMENT_BYTES - 1);
    grouper.accept(keyframeAt(0));
    grouper.accept(nonSyncAt(1_001));
    var overflowing = keyframeAt(2_002);

    assertFailure(() -> grouper.accept(overflowing), Reason.EXCEEDS_SEGMENT_CAP);
  }

  @Test
  @DisplayName("Should deliver a segment when its bytes equal the segment cap")
  void shouldDeliverASegmentWhenItsBytesEqualTheSegmentCap() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, 2 * FRAGMENT_BYTES);
    var keyframe = keyframeAt(0);
    var nonSync = nonSyncAt(1_001);

    grouper.accept(keyframe);
    grouper.accept(nonSync);

    assertThat(grouper.finish()).contains(segment(0, keyframe, nonSync));
  }

  @Test
  @DisplayName(
      "Should keep audio-only fragments beyond the segment cap in the open segment when the audio"
          + " outlasts the video")
  void shouldKeepAudioOnlyFragmentsBeyondTheSegmentCapWhenTheAudioOutlastsTheVideo() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, FRAGMENT_BYTES);
    var keyframe = keyframeAt(0);
    var firstAudio = audioOnly();
    var secondAudio = audioOnly();

    grouper.accept(keyframe);
    grouper.accept(firstAudio);
    grouper.accept(secondAudio);

    assertThat(grouper.finish()).contains(segment(0, keyframe, firstAudio, secondAudio));
  }

  @Test
  @DisplayName(
      "Should fail when video fragments waiting for the first segment exceed the segment cap")
  void shouldFailWhenVideoFragmentsWaitingForTheFirstSegmentExceedTheSegmentCap() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, FRAGMENT_BYTES);
    grouper.accept(audioOnly());
    grouper.accept(nonSyncAt(0));
    var overflowing = nonSyncAt(1_001);

    assertFailure(() -> grouper.accept(overflowing), Reason.EXCEEDS_SEGMENT_CAP);
  }

  @Test
  @DisplayName("Should count only the new segment's fragments when a keyframe closes the open one")
  void shouldCountOnlyTheNewSegmentsFragmentsWhenAKeyframeClosesTheOpenOne() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, 2 * FRAGMENT_BYTES);
    grouper.accept(keyframeAt(0));
    grouper.accept(nonSyncAt(1_001));
    var next = keyframeAt(6_006);
    var nextNonSync = nonSyncAt(7_007);

    grouper.accept(next);
    grouper.accept(nextNonSync);

    assertThat(grouper.finish()).contains(segment(1, next, nextNonSync));
  }

  @Test
  @DisplayName("Should discard the preroll without failing when the preroll exceeds the cap")
  void shouldDiscardThePrerollWithoutFailingWhenThePrerollExceedsTheCap() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 5, FRAGMENT_BYTES);
    var startKeyframe = keyframeAt(30_000);

    grouper.accept(audioOnly());
    grouper.accept(keyframeAt(27_000));
    grouper.accept(nonSyncAt(28_000));
    grouper.accept(audioOnly());
    grouper.accept(startKeyframe);

    assertThat(grouper.finish()).contains(segment(5, startKeyframe));
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -1})
  @DisplayName("Should reject a grouping when its segment cap admits no bytes")
  void shouldRejectAGroupingWhenItsSegmentCapAdmitsNoBytes(long maximumSegmentBytes) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new SegmentGrouper(SIX_SECOND_INTERVALS, 0, maximumSegmentBytes));
  }

  @Test
  @DisplayName(
      "Should close the open segment with the video samples before a keyframe inside a fragment"
          + " when that keyframe opens the next segment")
  void shouldCloseTheOpenSegmentWithTheVideoSamplesBeforeAKeyframeInsideAFragment() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);
    var first = keyframeAt(0);
    var spanning =
        videoFragment(nonSyncSampleAt(5_000), nonSyncSampleAt(5_500), syncSampleAt(6_006));
    var samples = CarriedSample.videoOf(spanning).toList();

    grouper.accept(first);

    assertThat(grouper.accept(spanning))
        .isEqualTo(
            closed(
                new MediaSegment(
                    0,
                    List.of(first, spanning),
                    List.of(
                        CarriedSample.videoOf(first).findFirst().orElseThrow(),
                        samples.get(0),
                        samples.get(1)))));
    assertThat(grouper.finish())
        .contains(new MediaSegment(1, List.of(spanning), List.of(samples.get(2))));
  }

  @Test
  @DisplayName(
      "Should close the open segment with the video samples before a keyframe inside a fragment"
          + " when that keyframe skips a segment number")
  void shouldCloseTheOpenSegmentWithTheVideoSamplesBeforeAKeyframeInsideAFragmentThatSkips() {
    var grouper = new SegmentGrouper(SIX_SECOND_INTERVALS, 0, SEGMENT_CAP);
    var first = keyframeAt(0);
    var skipping = videoFragment(nonSyncSampleAt(5_000), syncSampleAt(12_012));

    grouper.accept(first);

    assertThat(grouper.accept(skipping))
        .isEqualTo(
            new SegmentNumberSkipped(
                List.of(
                    new MediaSegment(
                        0,
                        List.of(first, skipping),
                        Stream.concat(
                                CarriedSample.videoOf(first),
                                CarriedSample.videoOf(skipping).limit(1))
                            .toList())),
                1,
                2));
  }

  @Test
  @DisplayName(
      "Should merge the slots without a keyframe into the segment before them when keyframes lie"
          + " 10 s apart on 3 s slots")
  void
      shouldMergeTheSlotsWithoutAKeyframeIntoTheSegmentBeforeThemWhenKeyframesLieTenSecondsApart() {
    var grouper = new SegmentGrouper(MERGED_THREE_SECOND_SLOTS, 0, SEGMENT_CAP);
    var first = keyframeAt(0);
    var firstNonSync = nonSyncAt(5_000);
    var second = keyframeAt(10_000);
    var third = keyframeAt(20_000);
    var fourth = keyframeAt(30_000);

    grouper.accept(first);
    grouper.accept(firstNonSync);

    assertThat(grouper.accept(second)).isEqualTo(closed(segment(0, first, firstNonSync)));
    assertThat(grouper.accept(third)).isEqualTo(closed(segment(1, second)));
    assertThat(grouper.accept(fourth)).isEqualTo(closed(segment(2, third)));
    assertThat(grouper.finish()).contains(segment(3, fourth));
  }

  @Test
  @DisplayName(
      "Should number the segments from the attempt's first merged segment when a replacement"
          + " attempt starts there")
  void
      shouldNumberTheSegmentsFromTheAttemptsFirstMergedSegmentWhenAReplacementAttemptStartsThere() {
    var grouper = new SegmentGrouper(MERGED_THREE_SECOND_SLOTS, 2, SEGMENT_CAP);
    var third = keyframeAt(20_000);
    var thirdNonSync = nonSyncAt(25_000);
    var fourth = keyframeAt(30_000);

    assertThat(grouper.accept(keyframeAt(10_000))).as("preroll").isEqualTo(NOTHING_CLOSED);
    grouper.accept(third);
    grouper.accept(thirdNonSync);

    assertThat(grouper.accept(fourth)).isEqualTo(closed(segment(2, third, thirdNonSync)));
    assertThat(grouper.finish()).contains(segment(3, fourth));
  }

  @Test
  @DisplayName(
      "Should keep an encoder's keyframes inside a merged segment when they start in its later"
          + " slots")
  void shouldKeepAnEncodersKeyframesInsideAMergedSegmentWhenTheyStartInItsLaterSlots() {
    var grouper = new SegmentGrouper(MERGED_THREE_SECOND_SLOTS, 0, SEGMENT_CAP);
    var first = keyframeAt(0);
    var inSecondSlot = keyframeAt(3_000);
    var inThirdSlot = keyframeAt(6_000);

    grouper.accept(first);

    assertThat(grouper.accept(inSecondSlot)).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(inThirdSlot)).isEqualTo(NOTHING_CLOSED);
    assertThat(grouper.accept(keyframeAt(9_000)))
        .isEqualTo(closed(segment(0, first, inSecondSlot, inThirdSlot)));
  }

  @Test
  @DisplayName(
      "Should report a skipped segment number when no keyframe starts a listed segment's interval")
  void shouldReportASkippedSegmentNumberWhenNoKeyframeStartsAListedSegmentsInterval() {
    var grouper = new SegmentGrouper(MERGED_THREE_SECOND_SLOTS, 0, SEGMENT_CAP);
    var second = keyframeAt(10_000);

    grouper.accept(keyframeAt(0));
    grouper.accept(second);

    assertThat(grouper.accept(keyframeAt(30_000)))
        .isEqualTo(new SegmentNumberSkipped(List.of(segment(1, second)), 2, 3));
  }

  @Test
  @DisplayName("Should reject a grouping when its start sequence number cannot exist")
  void shouldRejectAGroupingWhenItsStartSequenceNumberCannotExist() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new SegmentGrouper(SIX_SECOND_INTERVALS, -1, SEGMENT_CAP));
  }

  private static void assertFailure(Runnable accept, Reason reason) {
    assertThatExceptionOfType(FragmentedMp4Exception.class)
        .isThrownBy(accept::run)
        .extracting(FragmentedMp4Exception::getReason)
        .isEqualTo(reason);
  }

  private static GroupingOutcome closed(MediaSegment segment) {
    return new SegmentsClosed(List.of(segment));
  }

  private static MediaSegment segment(int sequenceNumber, Fragment... fragments) {
    return new MediaSegment(
        sequenceNumber,
        List.of(fragments),
        Arrays.stream(fragments).flatMap(CarriedSample::videoOf).toList());
  }

  private static Fragment keyframeAt(long milliseconds) {
    return keyframeAt(milliseconds, MILLISECONDS);
  }

  private static Fragment keyframeAt(long presentationTime, long timescale) {
    return videoFragment(new VideoStart(presentationTime, timescale, true));
  }

  private static Fragment nonSyncAt(long milliseconds) {
    return videoFragment(new VideoStart(milliseconds, MILLISECONDS, false));
  }

  private static Fragment audioOnly() {
    return fragmentBuilder().build();
  }

  // A fragment of one video sample that starts as given.
  private static Fragment videoFragment(VideoStart start) {
    return videoFragment(List.of(start));
  }

  private static VideoStart nonSyncSampleAt(long milliseconds) {
    return new VideoStart(milliseconds, MILLISECONDS, false);
  }

  private static VideoStart syncSampleAt(long milliseconds) {
    return new VideoStart(milliseconds, MILLISECONDS, true);
  }

  private static Fragment videoFragment(VideoStart... starts) {
    return videoFragment(List.of(starts));
  }

  // A fragment of one-tick video samples that start as given, in one timescale.
  private static Fragment videoFragment(List<VideoStart> starts) {
    var samples =
        starts.stream()
            .map(
                start ->
                    Sample.builder()
                        .decodeTime(start.presentationTime())
                        .duration(1)
                        .flags(flagsOf(start))
                        .build())
            .toList();
    return fragmentBuilder()
        .tracks(
            new MovieTracks(
                Optional.of(new VideoTrack(VIDEO_TRACK_ID, starts.getFirst().timescale())),
                List.of()))
        .videoSamples(samples)
        .build();
  }

  private static int flagsOf(VideoStart start) {
    if (start.syncSample()) {
      return IsoBoxes.SYNC_SAMPLE_FLAGS;
    }

    return IsoBoxes.NON_SYNC_SAMPLE_FLAGS;
  }
}
