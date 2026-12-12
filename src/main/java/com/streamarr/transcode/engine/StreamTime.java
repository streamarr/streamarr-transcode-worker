package com.streamarr.transcode.engine;

/**
 * A time in media time, in ticks of a source stream's time base, whose ticks each last {@code
 * timeBaseNumerator / timeBaseDenominator} seconds.
 */
public record StreamTime(long ticks, long timeBaseNumerator, long timeBaseDenominator) {

  /**
   * @throws IllegalArgumentException when a part of the time base is not positive
   */
  public StreamTime {
    new TimeBase(timeBaseNumerator, timeBaseDenominator);
  }

  public MediaTime mediaTime() {
    return new MediaTime(ticks, new TimeBase(timeBaseNumerator, timeBaseDenominator));
  }
}
