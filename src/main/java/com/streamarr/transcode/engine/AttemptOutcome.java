package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.SourceEnd.StreamWithoutSamples;
import java.util.List;
import lombok.NonNull;

/** How a job attempt ended; the producer settles exactly one, after FFmpeg has exited. */
public sealed interface AttemptOutcome {

  /**
   * The sink accepted every delivered segment and FFmpeg exited, either cleanly at the end of its
   * output or after the producer stopped it at the advertised end.
   *
   * @param sourceEnd where the chosen source streams ended, as FFmpeg read them. A stop at the
   *     advertised end does not establish where the source ends, so the report then lists no stream
   *     end. The report lists nothing at all when the worker ended FFmpeg forcibly or did not read
   *     FFmpeg's error output to its end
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

  /**
   * FFmpeg exited cleanly, stopped at the advertised end or lacked an AC-3 or E-AC-3 packet for the
   * movie header. The attempt has no sample of a stream that it neither pads with silence nor holds
   * as its last frame. Every attempt that starts at the same segment reads the same samples.
   *
   * @param streams each such stream, in the order that FFmpeg maps the chosen streams
   */
  record StreamsWithoutSamples(@NonNull List<StreamWithoutSamples> streams)
      implements AttemptOutcome {

    public StreamsWithoutSamples {
      streams = List.copyOf(streams);
    }
  }

  /** The worker stopped the attempt, and FFmpeg has exited. */
  record Stopped() implements AttemptOutcome {}
}
