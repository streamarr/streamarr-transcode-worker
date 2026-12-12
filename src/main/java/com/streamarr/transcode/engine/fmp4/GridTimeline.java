package com.streamarr.transcode.engine.fmp4;

import java.util.Optional;
import java.util.OptionalLong;

/**
 * Places each sample at its slot, the grid point nearest its source time and the earlier one at a
 * tie, and drops a sample whose slot lies before the running sum, so two attempts that both keep a
 * sample give it the same decode time.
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
    var slot = slotOf(frame.sourceTime());
    if (runningSum.isPresent() && slot < runningSum.getAsLong()) {
      return Optional.empty();
    }

    runningSum = OptionalLong.of(slot + frame.duration());
    return Optional.of(new Placement(slot, frame.duration()));
  }

  private long slotOf(long time) {
    return origin + Math.ceilDiv(2 * (time - origin) - step, 2 * step) * step;
  }
}
