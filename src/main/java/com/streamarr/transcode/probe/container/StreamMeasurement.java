package com.streamarr.transcode.probe.container;

import com.streamarr.transcode.probe.container.KeyframeIndex.TimeBase;
import java.util.Optional;
import lombok.Builder;

/**
 * One stream's measurement (ADR 0054). {@code measuredDuration} counts ticks of {@code timeBase}.
 * {@code intervalBytes} and {@code intervalPacketCounts} each hold one unsigned 32-bit count for
 * each keyframe interval: the stream's bytes and its packets in that interval.
 */
public final class StreamMeasurement {
  private final int streamIndex;
  private final long measuredBytes;
  private final long packetCount;
  private final TimeBase timeBase;
  private final long measuredDuration;
  private final int[] intervalBytes;
  private final int[] intervalPacketCounts;
  private final SustainedFrameInterval fastestInterval;

  @Builder
  private StreamMeasurement(
      int streamIndex,
      long measuredBytes,
      long packetCount,
      TimeBase timeBase,
      long measuredDuration,
      int[] intervalBytes,
      int[] intervalPacketCounts,
      SustainedFrameInterval fastestInterval) {
    this.streamIndex = streamIndex;
    this.measuredBytes = measuredBytes;
    this.packetCount = packetCount;
    this.timeBase = timeBase;
    this.measuredDuration = measuredDuration;
    this.intervalBytes = intervalBytes.clone();
    this.intervalPacketCounts = intervalPacketCounts.clone();
    this.fastestInterval = fastestInterval;
  }

  public int streamIndex() {
    return streamIndex;
  }

  public long measuredBytes() {
    return measuredBytes;
  }

  public long packetCount() {
    return packetCount;
  }

  public TimeBase timeBase() {
    return timeBase;
  }

  public long measuredDuration() {
    return measuredDuration;
  }

  /** The unsigned 32-bit byte counts, in interval order. The array is a copy. */
  public int[] intervalBytes() {
    return intervalBytes.clone();
  }

  /**
   * The chosen video track's fastest sustained interval over the samples that a stream copy keeps;
   * empty for every other stream and when the times give none.
   */
  public Optional<SustainedFrameInterval> fastestInterval() {
    return Optional.ofNullable(fastestInterval);
  }

  /** The unsigned 32-bit packet counts, in interval order. The array is a copy. */
  public int[] intervalPacketCounts() {
    return intervalPacketCounts.clone();
  }

  @Override
  public String toString() {
    return "StreamMeasurement[streamIndex=%d, measuredBytes=%d, intervals=%d]"
        .formatted(streamIndex, measuredBytes, intervalBytes.length);
  }
}
