package com.streamarr.transcode.engine;

import java.math.BigInteger;
import java.time.Duration;

/** The exact fraction an encode forces on its output and uses to count its GOP. */
public record OutputFrameRate(long numerator, long denominator) {

  public String ffmpegArgument() {
    return numerator + "/" + denominator;
  }

  /**
   * The number of frames on this rate's grid from zero whose start lies before the time, which is
   * also the presentation time, in frames, of the first frame at or after it.
   */
  public long framesStartingBefore(Duration time) {
    var numerator =
        BigInteger.valueOf(time.getSeconds())
            .multiply(BigInteger.valueOf(1_000_000_000L))
            .add(BigInteger.valueOf(time.getNano()))
            .multiply(BigInteger.valueOf(this.numerator));
    var denominator =
        BigInteger.valueOf(this.denominator).multiply(BigInteger.valueOf(1_000_000_000L));
    var quotient = numerator.divideAndRemainder(denominator);
    var frames = quotient[0];
    if (quotient[1].signum() > 0) {
      frames = frames.add(BigInteger.ONE);
    }

    return frames.longValueExact();
  }

  /**
   * The presentation time, rounded down to whole microseconds, of the first frame on this rate's
   * grid from zero that presents at or after the start.
   */
  public long firstFrameAtOrAfterInMicroseconds(MediaTime start) {
    var startNumerator =
        BigInteger.valueOf(start.ticks())
            .multiply(BigInteger.valueOf(start.timeBase().numerator()))
            .multiply(BigInteger.valueOf(numerator));
    var startDenominator =
        BigInteger.valueOf(start.timeBase().denominator())
            .multiply(BigInteger.valueOf(denominator));
    var frame = ceilDivide(startNumerator, startDenominator);
    return frame
        .multiply(BigInteger.valueOf(denominator))
        .multiply(BigInteger.valueOf(1_000_000L))
        .divide(BigInteger.valueOf(numerator))
        .longValueExact();
  }

  /** The first frame on this rate's grid from zero that presents at or after the start. */
  public MediaTime firstFrameAtOrAfter(MediaTime start) {
    var frame = new TimeBase(denominator, numerator);
    return new MediaTime(start.ceilIn(frame), frame);
  }

  private static BigInteger ceilDivide(BigInteger dividend, BigInteger divisor) {
    var quotient = dividend.divideAndRemainder(divisor);
    if (quotient[1].signum() > 0) {
      return quotient[0].add(BigInteger.ONE);
    }

    return quotient[0];
  }

  public int wholeFramesIn(MediaTime duration) {
    return Math.toIntExact(duration.floorIn(new TimeBase(denominator, numerator)));
  }

  int wholeFramesIn(int seconds) {
    return frameNumerator(seconds).divide(BigInteger.valueOf(denominator)).intValueExact();
  }

  public int framesCovering(int seconds) {
    return frameNumerator(seconds)
        .add(BigInteger.valueOf(denominator - 1))
        .divide(BigInteger.valueOf(denominator))
        .intValueExact();
  }

  private BigInteger frameNumerator(int seconds) {
    return BigInteger.valueOf(numerator).multiply(BigInteger.valueOf(seconds));
  }
}
