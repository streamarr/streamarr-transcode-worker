package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Media Time Tests")
class MediaTimeTest {

  private static final TimeBase MPEG_TS = new TimeBase(1, 90_000);
  private static final TimeBase AVI = new TimeBase(1001, 24_000);
  private static final TimeBase SECONDS = new TimeBase(1, 1);

  @Test
  @DisplayName(
      "Should equal and hash alike another media time when both name the same instant in different"
          + " time bases")
  void shouldEqualAndHashAlikeAnotherMediaTimeWhenBothNameTheSameInstantInDifferentTimeBases() {
    // 340 ticks of 1001/24000 s are 14.1808333... s, exactly 1,276,275 MPEG-TS ticks.
    var avi = new MediaTime(340, AVI);
    var mpegTs = new MediaTime(1_276_275, MPEG_TS);

    assertThat(avi)
        .isEqualTo(mpegTs)
        .hasSameHashCodeAs(mpegTs)
        .isNotEqualTo(new MediaTime(1_276_276, MPEG_TS));
  }

  @Test
  @DisplayName("Should order media times by the instants they name when their time bases differ")
  void shouldOrderMediaTimesByTheInstantsTheyNameWhenTheirTimeBasesDiffer() {
    var start = new MediaTime(315_001, MPEG_TS);

    assertThat(start)
        .isGreaterThan(MediaTime.of(Duration.ofNanos(3_500_011_111L)))
        .isLessThan(MediaTime.of(Duration.ofNanos(3_500_011_112L)));
  }

  @Test
  @DisplayName("Should give the time in whole microseconds only when it falls on a microsecond")
  void shouldGiveTheTimeInWholeMicrosecondsOnlyWhenItFallsOnAMicrosecond() {
    assertThat(new MediaTime(315_000, MPEG_TS).wholeMicroseconds()).hasValue(3_500_000);
    assertThat(new MediaTime(315_001, MPEG_TS).wholeMicroseconds())
        .as("3,500,011.1 microseconds")
        .isEmpty();
  }

  @ParameterizedTest(name = "{0} ticks of 1/90000 s: floor {1}, ceiling {2} slots of 3 s")
  @CsvSource({
    "-270001, -2, -1",
    "-270000, -1, -1",
    "-1, -1, 0",
    "0, 0, 0",
    "269999, 0, 1",
    "270000, 1, 1"
  })
  @DisplayName(
      "Should round a time down and up to whole ticks of another time base when it lies on either"
          + " side of zero")
  void shouldRoundATimeDownAndUpToWholeTicksOfAnotherTimeBaseOnEitherSideOfZero(
      long ticks, long floor, long ceiling) {
    var time = new MediaTime(ticks, MPEG_TS);
    var slots = new TimeBase(3, 1);

    assertThat(time.floorIn(slots)).isEqualTo(floor);
    assertThat(time.ceilIn(slots)).isEqualTo(ceiling);
  }

  @ParameterizedTest(name = "{0} ticks of 1/90,000 s in 3 s slots")
  @CsvSource({
    "-135001, -1",
    "-135000, 0",
    "-134999, 0",
    "0, 0",
    "134999, 0",
    "135000, 1",
    "270000, 1",
    "404999, 1",
    "405000, 2"
  })
  @DisplayName(
      "Should round a time to the nearest whole tick of another time base, a half tick up, when it"
          + " lies on either side of zero")
  void shouldRoundATimeToTheNearestWholeTickOfAnotherTimeBaseOnEitherSideOfZero(
      long ticks, long nearest) {
    assertThat(new MediaTime(ticks, MPEG_TS).roundedIn(new TimeBase(3, 1))).isEqualTo(nearest);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("timesWhoseRoundingReachesTheEndsOfALong")
  @DisplayName(
      "Should round a time to the nearest whole tick of another time base, a half tick up, when the"
          + " result lies at either end of a signed 64-bit count")
  void shouldRoundATimeExactlyWhenTheResultLiesAtEitherEndOfASigned64BitCount(
      String time, MediaTime source, long nearest) {
    assertThat(source.roundedIn(SECONDS)).isEqualTo(nearest);
  }

  static Stream<Arguments> timesWhoseRoundingReachesTheEndsOfALong() {
    var halves = new TimeBase(1, 2);
    return Stream.of(
        Arguments.of(
            "the most half seconds, a tie",
            new MediaTime(Long.MAX_VALUE, halves),
            Long.MAX_VALUE / 2 + 1),
        Arguments.of(
            "the fewest half seconds", new MediaTime(Long.MIN_VALUE, halves), Long.MIN_VALUE / 2),
        Arguments.of(
            "one more than the fewest half seconds, a tie",
            new MediaTime(Long.MIN_VALUE + 1, halves),
            Long.MIN_VALUE / 2 + 1),
        Arguments.of("the most seconds", new MediaTime(Long.MAX_VALUE, SECONDS), Long.MAX_VALUE),
        Arguments.of("the fewest seconds", new MediaTime(Long.MIN_VALUE, SECONDS), Long.MIN_VALUE));
  }

  @ParameterizedTest(name = "{0} seconds")
  @ValueSource(longs = {Long.MAX_VALUE, Long.MIN_VALUE})
  @DisplayName(
      "Should fail with an arithmetic exception when a time rounded to whole ticks of another time"
          + " base does not fit a signed 64-bit count")
  void shouldFailWhenATimeRoundedToWholeTicksDoesNotFitASigned64BitCount(long seconds) {
    var time = new MediaTime(seconds, SECONDS);
    var halves = new TimeBase(1, 2);

    assertThatThrownBy(() -> time.roundedIn(halves)).isInstanceOf(ArithmeticException.class);
  }

  @Test
  @DisplayName("Should truncate a negative time toward zero when converting it to nanoseconds")
  void shouldTruncateANegativeTimeTowardZeroWhenConvertingItToNanoseconds() {
    assertThat(new MediaTime(-1, MPEG_TS).truncatedToNanoseconds())
        .isEqualTo(Duration.ofNanos(-11_111));
    assertThat(new MediaTime(1, MPEG_TS).truncatedToNanoseconds())
        .isEqualTo(Duration.ofNanos(11_111));
  }
}
