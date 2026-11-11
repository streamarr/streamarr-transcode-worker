package com.streamarr.transcode.engine;

import lombok.NonNull;

/** How a job attempt ended; the producer settles exactly one, after FFmpeg has exited. */
public sealed interface AttemptOutcome {

  /**
   * The sink accepted every delivered segment and FFmpeg exited, either cleanly at the end of its
   * output or after the producer stopped it at the advertised end.
   *
   * @param sourceEnd where the chosen source streams ended, as FFmpeg read them; empty after a stop
   *     at the advertised end, which does not establish where the source ends
   */
  record Completed(@NonNull SourceEnd sourceEnd) implements AttemptOutcome {}

  /** The attempt failed for the named reason; the detail describes it for the operator. */
  record Failed(@NonNull ProducerFailure reason, @NonNull String detail)
      implements AttemptOutcome {}

  /** The worker stopped the attempt, and FFmpeg has exited. */
  record Stopped() implements AttemptOutcome {}
}
