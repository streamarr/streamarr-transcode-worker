package com.streamarr.transcode.engine.fmp4;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception.Reason;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import lombok.With;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Copied Timeline Tests")
class CopiedTimelineTest {

  // FLAC frames of 4,608 samples in a 44.1 kHz track, whose Matroska source rounds each time to
  // 1 ms, so that the source's durations run from 4,586 to 4,631 ticks.
  private static final long FLAC_FRAME = 4_608;
  private static final double TICKS_PER_MILLISECOND = 44.1;

  @Test
  @DisplayName(
      "Should place each copied sample at the running sum of the rebuilt durations before it when"
          + " the source rounds its times to 1 ms")
  void shouldPlaceEachSampleAtTheRunningSumWhenTheSourceRoundsItsTimesToAMillisecond() {
    var timeline = CopiedTimeline.onGrid(0, FLAC_FRAME);

    var placements = LongStream.range(0, 8).mapToObj(k -> timeline.place(roundedFrame(k))).toList();

    assertThat(LongStream.range(0, 8).map(CopiedTimelineTest::sourceTimeOf).toArray())
        .as("the source's times are off the frames' own")
        .isNotEqualTo(LongStream.range(0, 8).map(k -> k * FLAC_FRAME).toArray());
    assertThat(placements)
        .containsExactlyElementsOf(
            LongStream.range(0, 8).mapToObj(k -> placed(k * FLAC_FRAME, FLAC_FRAME)).toList());
  }

  @ParameterizedTest(name = "{0} ticks off the grid")
  @CsvSource({"0, 10", "300, 10", "-300, 10", "511, 10", "-511, 10", "512, 10", "-512, 9"})
  @DisplayName(
      "Should start the running sum at the grid point nearest the first sample, the earlier one at"
          + " a tie, when a replacement attempt starts off the grid")
  void shouldStartAtTheNearestGridPointWhenAReplacementStartsOffTheGrid(long offset, long point) {
    // AAC frames of 1,024 samples, counted from a copy whose first sample lies at 100.
    var timeline = CopiedTimeline.onGrid(100, 1_024);

    var first = timeline.place(frame(100 + 10 * 1_024 + offset, 1_024));
    var second = timeline.place(frame(100 + 11 * 1_024 + offset, 1_024));

    assertThat(List.of(first, second))
        .containsExactly(
            placed(100 + point * 1_024, 1_024), placed(100 + (point + 1) * 1_024, 1_024));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "Opus in 120-sample steps, 120, 960, 2000, 2040",
    "E-AC-3 in 256-sample steps, 256, 1536, 2000, 2048",
  })
  @DisplayName("Should anchor on the codec's shortest frame when the codec's frames vary in length")
  void shouldAnchorOnTheShortestFrameWhenTheCodecsFramesVaryInLength(
      String codec, long step, long duration, long sourceTime, long anchor) {
    var timeline = CopiedTimeline.onGrid(0, step);

    var first = timeline.place(frame(sourceTime, duration));
    var second = timeline.place(frame(sourceTime + duration, step));

    assertThat(List.of(first, second))
        .containsExactly(placed(anchor, duration), placed(anchor + duration, step));
  }

  @Test
  @DisplayName(
      "Should keep a gap in a fixed-block copy, placing the frames after it alike in every attempt,"
          + " when the source's times jump more than half a frame")
  void shouldKeepAGapWhenTheSourcesTimesJumpMoreThanHalfAFrame() {
    // Two and a quarter frames are missing after frame 3.
    var sourceTimes =
        LongStream.concat(
                LongStream.range(0, 4).map(CopiedTimelineTest::sourceTimeOf),
                LongStream.range(6, 10).map(k -> sourceTimeOf(k) + FLAC_FRAME / 4))
            .boxed()
            .toList();
    var throughTheGap = CopiedTimeline.onGrid(0, FLAC_FRAME);
    var afterTheGap = CopiedTimeline.onGrid(0, FLAC_FRAME);

    var placedThrough =
        sourceTimes.stream().map(time -> throughTheGap.place(frame(time, FLAC_FRAME))).toList();
    var placedAfter =
        sourceTimes.subList(5, 8).stream()
            .map(time -> afterTheGap.place(frame(time, FLAC_FRAME)))
            .toList();

    assertThat(placedThrough.get(4))
        .as("the first frame after the gap restarts the sum on the grid")
        .isEqualTo(placed(6 * FLAC_FRAME, FLAC_FRAME));
    assertThat(placedThrough.subList(5, 8)).isEqualTo(placedAfter);
  }

  @Test
  @DisplayName(
      "Should keep the running sum when a copied sample's source time lies exactly half a grid step"
          + " after it")
  void shouldKeepTheRunningSumWhenASourceTimeLiesExactlyHalfAGridStepAfterIt() {
    var timeline = CopiedTimeline.onGrid(0, 1_024);

    var placements =
        List.of(
            timeline.place(frame(0, 1_024)),
            timeline.place(frame(1_024 + 512, 1_024)),
            timeline.place(frame(2_048 + 512, 1_024)));

    assertThat(placements)
        .containsExactly(placed(0, 1_024), placed(1_024, 1_024), placed(2_048, 1_024));
  }

  @Test
  @DisplayName(
      "Should drop a copied sample, placing the frames after it alike in every attempt, when its"
          + " source time lies more than half a frame before the running sum")
  void shouldDropASampleWhenItsSourceTimeLiesMoreThanHalfAFrameBeforeTheRunningSum() {
    // The source repeats most of frame 2 before frame 3.
    var sourceTimes = List.of(0L, 1_024L, 2_048L, 2_048L + 10, 3_072L + 10, 4_096L + 10);
    var throughTheOverlap = CopiedTimeline.onGrid(0, 1_024);
    var afterTheOverlap = CopiedTimeline.onGrid(0, 1_024);

    var placedThrough =
        sourceTimes.stream().map(time -> throughTheOverlap.place(frame(time, 1_024))).toList();
    var placedAfter =
        sourceTimes.subList(4, 6).stream()
            .map(time -> afterTheOverlap.place(frame(time, 1_024)))
            .toList();

    assertThat(placedThrough.get(3)).as("the overlapping sample").isEmpty();
    assertThat(placedThrough.subList(4, 6))
        .containsExactly(placed(3_072, 1_024), placed(4_096, 1_024))
        .isEqualTo(placedAfter);
  }

  @ParameterizedTest(name = "{0} ticks before the sum")
  @CsvSource({"511, true", "512, false"})
  @DisplayName(
      "Should drop a copied sample only when its source time lies half a grid step or more before"
          + " the running sum")
  void shouldDropASampleOnlyWhenItsSourceTimeLiesHalfAGridStepOrMoreBeforeTheRunningSum(
      long lag, boolean kept) {
    var timeline = CopiedTimeline.onGrid(0, 1_024);

    var placements =
        List.of(timeline.place(frame(0, 1_024)), timeline.place(frame(1_024 - lag, 1_024)));

    assertThat(placements)
        .containsExactly(
            placed(0, 1_024),
            kept ? placed(1_024, 1_024) : Optional.<CopiedTimeline.Placement>empty());
  }

  @ParameterizedTest(name = "{0} ticks after the sum")
  @CsvSource({"60, 960", "61, 1080"})
  @DisplayName(
      "Should restart the running sum at a later grid point only when a copied sample's source time"
          + " lies more than half a grid step after it, though the sample is longer than the step")
  void shouldRestartTheSumOnlyWhenASourceTimeLiesMoreThanHalfAGridStepAfterIt(
      long lead, long decodeTime) {
    // Opus frames of 960 samples on its 120-sample grid.
    var timeline = CopiedTimeline.onGrid(0, 120);

    var placements = List.of(timeline.place(frame(0, 960)), timeline.place(frame(960 + lead, 960)));

    assertThat(placements).containsExactly(placed(0, 960), placed(decodeTime, 960));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sourcesThatLeaveTheirGrid")
  @DisplayName(
      "Should give each copied sample that two attempts both keep the same decode time, and keep"
          + " the same samples in both after an overlap, when the source leaves its grid")
  void shouldGiveEachSampleThatTwoAttemptsKeepTheSameDecodeTimeWhenTheSourceLeavesItsGrid(
      Source source) {
    var throughout = source.placementsFrom(0);

    for (var start = 1; start < source.sourceTimes().size(); start++) {
      var later = source.placementsFrom(start);
      var after = Math.max(start, source.afterTheOverlap());

      assertThat(keptWhere(later, throughout::containsKey))
          .as("the samples that attempts from sample 0 and from sample %d both keep", start)
          .isEqualTo(keptWhere(throughout, later::containsKey));
      assertThat(keptWhere(later, sample -> sample >= after).keySet())
          .as("the samples that an attempt from sample %d keeps after the overlap", start)
          .isEqualTo(keptWhere(throughout, sample -> sample >= after).keySet());
    }
  }

  static Stream<Source> sourcesThatLeaveTheirGrid() {
    return Stream.of(
        Source.aac("AAC half a frame off its grid", 0, 1_536, 2_560, 3_584),
        Source.aac("AAC with a gap", 0, 1_024, 3_372, 4_396),
        Source.aac("AAC with an overlap", 0, 1_024, 1_034, 2_058, 3_082).withAfterTheOverlap(3),
        Source.opus("Opus with a one-step gap", 0, 1_080, 2_040),
        Source.opus("Opus with a half-step gap", 0, 1_020, 1_980),
        Source.opus("Opus with a half-step overlap", 0, 900, 1_860).withAfterTheOverlap(2),
        Source.opus("Opus with a one-step overlap", 0, 960, 1_800, 2_760).withAfterTheOverlap(3),
        Source.opus("Opus with an overlap of two samples", 0, 864, 960, 1_920, 2_880)
            .withAfterTheOverlap(3));
  }

  @Test
  @DisplayName(
      "Should place each frame of a variable-block FLAC copy at its header's sample number, gaps"
          + " included, when the copy's blocks vary in size")
  void shouldPlaceEachFrameAtItsHeadersSampleNumberWhenTheCopysBlocksVaryInSize() {
    var timeline = CopiedTimeline.byHeaderPositions(100);

    var placements =
        List.of(
            timeline.place(frame(100, 4_096).withHeaderPosition(OptionalLong.of(0))),
            timeline.place(frame(4_196, 1_152).withHeaderPosition(OptionalLong.of(4_096))),
            timeline.place(frame(90_000, 4_096).withHeaderPosition(OptionalLong.of(5_248))));

    assertThat(placements)
        .containsExactly(placed(100, 4_096), placed(4_196, 1_152), placed(5_348, 4_096));
  }

  @Test
  @DisplayName(
      "Should fail as malformed output when a variable-block FLAC frame's header gives no sample"
          + " number")
  void shouldFailAsMalformedOutputWhenAVariableBlockFrameGivesNoSampleNumber() {
    var timeline = CopiedTimeline.byHeaderPositions(0);

    assertThatThrownBy(() -> timeline.place(frame(0, 4_096)))
        .isInstanceOfSatisfying(
            FragmentedMp4Exception.class,
            exception -> assertThat(exception.getReason()).isEqualTo(Reason.MALFORMED_BOX));
  }

  private static <V> Map<Integer, V> keptWhere(Map<Integer, V> kept, Predicate<Integer> sample) {
    return kept.entrySet().stream()
        .filter(entry -> sample.test(entry.getKey()))
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  // Frame k's time in the 44.1 kHz track after the source rounded it to 1 ms.
  private static long sourceTimeOf(long k) {
    var milliseconds = Math.round(k * FLAC_FRAME / TICKS_PER_MILLISECOND);
    return Math.round(milliseconds * TICKS_PER_MILLISECOND);
  }

  private static CopiedFrame roundedFrame(long k) {
    return frame(sourceTimeOf(k), FLAC_FRAME);
  }

  private static CopiedFrame frame(long sourceTime, long duration) {
    return CopiedFrame.builder()
        .sourceTime(sourceTime)
        .duration(duration)
        .headerPosition(OptionalLong.empty())
        .build();
  }

  /**
   * A copy's frames of one duration on a grid of this step, at these source times, and the first
   * sample after the source's overlap, 0 when it has none.
   */
  @With
  record Source(
      String description, long step, long duration, List<Long> sourceTimes, int afterTheOverlap) {

    static Source aac(String description, long... sourceTimes) {
      return new Source(description, 1_024, 1_024, LongStream.of(sourceTimes).boxed().toList(), 0);
    }

    static Source opus(String description, long... sourceTimes) {
      return new Source(description, 120, 960, LongStream.of(sourceTimes).boxed().toList(), 0);
    }

    // What an attempt from this sample on places of each sample it keeps, by index.
    Map<Integer, CopiedTimeline.Placement> placementsFrom(int start) {
      var timeline = CopiedTimeline.onGrid(0, step);
      var placements = new TreeMap<Integer, CopiedTimeline.Placement>();
      for (var index = start; index < sourceTimes.size(); index++) {
        var sample = index;
        timeline
            .place(frame(sourceTimes.get(index), duration))
            .ifPresent(placement -> placements.put(sample, placement));
      }

      return placements;
    }

    @Override
    public String toString() {
      return description;
    }
  }

  private static Optional<CopiedTimeline.Placement> placed(long decodeTime, long duration) {
    return Optional.of(new CopiedTimeline.Placement(decodeTime, duration));
  }
}
