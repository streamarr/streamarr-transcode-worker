package com.streamarr.transcode.engine.fmp4;

import java.time.Duration;
import java.util.function.Supplier;
import lombok.NonNull;

/**
 * The initialization segment as the assembler rewrote it.
 *
 * @param readBytes the length of the segment that the reader read and holds; the rewrite can make
 *     the delivered segment shorter or longer
 */
record ClosedInitialization(@NonNull InitializationSegment segment, long readBytes)
    implements ClosedSegment {

  @Override
  public long heldBytes() {
    return readBytes;
  }

  @Override
  public long additionalBytes() {
    return Math.max(0, segment.bytes().length - readBytes);
  }

  @Override
  public ProducedSegment write(Supplier<Duration> lap) {
    return ProducedSegment.of(segment);
  }
}
