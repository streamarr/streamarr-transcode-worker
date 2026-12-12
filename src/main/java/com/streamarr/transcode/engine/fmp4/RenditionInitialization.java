package com.streamarr.transcode.engine.fmp4;

import java.time.Duration;
import java.util.function.Supplier;
import lombok.NonNull;

/**
 * A rendition's initialization segment, which the producer split from the output's. The reader
 * holds none of its bytes: the variant's initialization segment holds those that it read.
 */
record RenditionInitialization(int renditionStreamIndex, @NonNull InitializationSegment segment)
    implements ClosedSegment {

  @Override
  public long heldBytes() {
    return 0;
  }

  @Override
  public long additionalBytes() {
    return segment.bytes().length;
  }

  @Override
  public ProducedSegment write(Supplier<Duration> lap) {
    return ProducedSegment.ofRendition(renditionStreamIndex, segment);
  }
}
