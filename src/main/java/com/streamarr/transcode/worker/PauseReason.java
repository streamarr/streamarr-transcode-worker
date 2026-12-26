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
  },

  /**
   * The job attempt runs far ahead of its viewer. Its time limit is the time at which the viewer
   * needs it again, and a list can arrive late, so a later list never moves that time back.
   */
  FAR_AHEAD {
    @Override
    boolean tryBegin(Producer producer) {
      return producer.holdBackFfmpeg();
    }

    @Override
    void end(Producer producer) {
      producer.releaseHeldFfmpeg();
    }

    @Override
    boolean canALaterListEndItEarlier() {
      return true;
    }

    @Override
    boolean staysRunningWhileListed() {
      return true;
    }
  };

  /** Pauses the producer's FFmpeg for this reason, and answers whether the pause began. */
  abstract boolean tryBegin(Producer producer);

  /** Ends this reason's pause of the producer. */
  abstract void end(Producer producer);

  /** Whether a later list that names a paused job attempt can move its time limit earlier. */
  boolean canALaterListEndItEarlier() {
    return false;
  }

  /**
   * Whether a job attempt whose pause ended at its time limit keeps running until a list leaves it
   * out.
   */
  boolean staysRunningWhileListed() {
    return false;
  }
}
