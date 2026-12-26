package com.streamarr.transcode.worker;

import com.streamarr.transcode.engine.Producer;

/**
 * Why the worker pauses a job attempt (ADR 0137). A producer keeps each reason's pause apart, and
 * its FFmpeg runs once none is left.
 */
enum PauseReason {

  /**
   * A seek waits for its first media segment on the worker. The producer decides when it may pause
   * again after such a pause.
   */
  SEEK_WAITS {
    @Override
    boolean tryBegin(Producer producer) {
      return producer.pauseFfmpeg();
    }

    @Override
    void end(Producer producer) {
      producer.resumeFfmpeg();
    }
  };

  /** Pauses the producer's FFmpeg for this reason, and answers whether the pause began. */
  abstract boolean tryBegin(Producer producer);

  /** Ends this reason's pause of the producer. */
  abstract void end(Producer producer);
}
