package com.streamarr.transcode.worker;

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
}
