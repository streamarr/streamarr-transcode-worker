package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.fmp4.ProducedSegment;

/**
 * Receives one job attempt's segments in delivery order: the initialization segment, then each
 * media segment.
 */
@FunctionalInterface
public interface SegmentSink {

  /**
   * Returns once the server has accepted the segment, and throws when it has not. The producer
   * reads no further output meanwhile, so a slow sink holds FFmpeg back through the pipe. When the
   * attempt stops, the producer cancels the delivery; the sink then abandons it promptly, sends
   * nothing further for it, and throws.
   */
  void deliver(ProducedSegment segment, DeliveryCancellation cancellation);

  /**
   * Hears that the producer counted the segment as delivered, before its next delivery starts and
   * before the attempt has an outcome. An implementation returns promptly and throws nothing.
   */
  default void delivered(ProducedSegment segment) {}
}
