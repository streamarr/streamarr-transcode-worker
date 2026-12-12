package com.streamarr.transcode.engine;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * A segment the assembler closed. The producer reserves the memory that writing and delivering it
 * holds beyond what the reader already holds for it, then writes it and hands it to the sink.
 */
sealed interface ClosedSegment
    permits ClosedInitialization,
        RenditionInitialization,
        RebuiltSegment,
        RenditionSegment {

  /** The bytes the reader holds for the segment, which its delivery takes over. */
  long heldBytes();

  /** The bytes that writing and delivering the segment holds besides those. */
  long additionalBytes();

  /** Writes the segment; the variant's media segment's production time ends the timer's lap. */
  ProducedSegment write(Supplier<Duration> lap);
}
