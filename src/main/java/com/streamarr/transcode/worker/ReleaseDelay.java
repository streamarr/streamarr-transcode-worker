package com.streamarr.transcode.worker;

import java.time.Duration;

/**
 * How long a pause or hold lasts before its release, in the nanoseconds that the worker schedules
 * releases in: positive, and at most {@link Long#MAX_VALUE}, about 292 years.
 */
record ReleaseDelay(long nanos) {

  ReleaseDelay {
    if (nanos <= 0) {
      throw new IllegalArgumentException("A release delay is positive, not " + nanos + " ns");
    }
  }

  Duration duration() {
    return Duration.ofNanos(nanos);
  }
}
