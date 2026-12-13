package com.streamarr.transcode.engine.fmp4;

import com.streamarr.transcode.engine.ProductionTiming;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;

public final class ProducedSegmentFixtures {

  private ProducedSegmentFixtures() {}

  public static ProducedSegment.Media mediaSegment(int sequence, ByteBuffer... parts) {
    return ProducedSegment.Media.of(
        sequence,
        List.of(parts),
        new ProductionTiming(Duration.ofMillis(3125), Duration.ofMillis(625)));
  }
}
