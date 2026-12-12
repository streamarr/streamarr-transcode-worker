package com.streamarr.transcode.probe.container;

import java.util.Arrays;
import java.util.Optional;

/** The longest picture interval in the fastest sustained run of a video track. */
public record SustainedFrameInterval(long ticks, long timescale) {

  /** The number of consecutive picture intervals that must each support a measured rate. */
  private static final int WINDOW_INTERVALS = 24;

  /**
   * The shortest maximum interval over runs of 24 consecutive picture intervals. Fewer than 25
   * pictures or a run with only simultaneous pictures cannot establish a rate.
   */
  public static Optional<SustainedFrameInterval> fastest(long[] presentationTimes, long timescale) {
    var sorted = presentationTimes.clone();
    Arrays.sort(sorted);
    var shortestMaximum = Long.MAX_VALUE;
    for (var first = 0; first + WINDOW_INTERVALS < sorted.length; first++) {
      var longest = longestInterval(sorted, first);
      if (longest > 0) {
        shortestMaximum = Math.min(shortestMaximum, longest);
      }
    }

    if (shortestMaximum == Long.MAX_VALUE) {
      return Optional.empty();
    }

    return Optional.of(new SustainedFrameInterval(shortestMaximum, timescale));
  }

  private static long longestInterval(long[] sorted, int first) {
    var longest = 0L;
    for (var index = first; index < first + WINDOW_INTERVALS; index++) {
      longest = Math.max(longest, sorted[index + 1] - sorted[index]);
    }

    return longest;
  }
}
