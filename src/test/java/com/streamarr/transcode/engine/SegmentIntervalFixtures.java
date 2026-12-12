package com.streamarr.transcode.engine;

import java.time.Duration;

/** Segment grids for testing assembled output against the engine's timing decisions. */
public final class SegmentIntervalFixtures {

  private SegmentIntervalFixtures() {}

  public static SegmentIntervals onPlainGrid(int periodSeconds) {
    return SegmentIntervals.onPlainGrid(periodSeconds);
  }

  public static SegmentIntervals onExactStarts(int periodSeconds, ExactSegmentStarts starts) {
    return SegmentIntervals.onExactStarts(periodSeconds, starts);
  }

  public static SegmentIntervals endingAt(SegmentIntervals intervals, Duration end) {
    return intervals.withAdvertisedEnd(end);
  }
}
