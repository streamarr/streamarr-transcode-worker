package com.streamarr.transcode.engine;

import java.util.Optional;
import java.util.OptionalLong;

/**
 * An attempt starts the sum at the grid point nearest its first sample, and a source time more than
 * half a duration after the sum restarts it there, so every attempt keeps a source's gaps.
 */
final class GridTimeline implements CopiedTimeline {

  private final long origin;
  private final long step;
  private OptionalLong runningSum = OptionalLong.empty();

  GridTimeline(long origin, long step) {
    this.origin = origin;
    this.step = step;
  }

  @Override
  public Optional<Placement> place(CopiedFrame frame) {
    var start = startOf(frame);
    if (start.isEmpty()) {
      return Optional.empty();
    }

    runningSum = OptionalLong.of(start.getAsLong() + frame.duration());
    return Optional.of(new Placement(start.getAsLong(), frame.duration()));
  }

  private OptionalLong startOf(CopiedFrame frame) {
    if (runningSum.isEmpty()) {
      return OptionalLong.of(nearestGridPoint(frame.sourceTime()));
    }

    var sum = runningSum.getAsLong();
    var lead = frame.sourceTime() - sum;
    if (2 * lead > frame.duration()) {
      return OptionalLong.of(nearestGridPoint(frame.sourceTime()));
    }

    if (-2 * lead > frame.duration()) {
      return OptionalLong.empty();
    }

    return OptionalLong.of(sum);
  }

  private long nearestGridPoint(long time) {
    return origin + Math.floorDiv(time - origin + step / 2, step) * step;
  }
}
