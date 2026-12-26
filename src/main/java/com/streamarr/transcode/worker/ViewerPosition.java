package com.streamarr.transcode.worker;

import java.time.Duration;
import lombok.NonNull;

/**
 * Where a job attempt's viewer was in the media when the worker received the position, and whether
 * the viewer has played on since.
 */
record ViewerPosition(
    @NonNull Duration mediaTime, @NonNull Movement movement, long receivedAtNanos) {

  enum Movement {
    ADVANCES,
    STANDS_STILL
  }

  /** Where the viewer is at this reading of the clock that timed the receipt. */
  Duration at(long nowNanos) {
    return switch (movement) {
      case ADVANCES -> mediaTime.plusNanos(nowNanos - receivedAtNanos);
      case STANDS_STILL -> mediaTime;
    };
  }
}
