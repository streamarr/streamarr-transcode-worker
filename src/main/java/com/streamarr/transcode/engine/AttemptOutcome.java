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

  /**
   * The attempt failed for the named reason; the detail describes it for the operator.
   *
   * @param errorOutput every line of error output that the worker kept from the process that exited
   *     with an error, at most the last 200; empty when no process exited with an error. The worker
   *     reads the attempt's hardware fault from these lines.
   */
  record Failed(
      @NonNull ProducerFailure reason, @NonNull String detail, @NonNull String errorOutput)
      implements AttemptOutcome {

    /** A failure that no process's error output explains. */
    public Failed(@NonNull ProducerFailure reason, @NonNull String detail) {
      this(reason, detail, "");
    }
  }

  /** The worker stopped the attempt, and FFmpeg has exited. */
  record Stopped() implements AttemptOutcome {}
}
