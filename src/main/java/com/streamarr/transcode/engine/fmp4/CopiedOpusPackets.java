package com.streamarr.transcode.engine.fmp4;

import com.streamarr.transcode.engine.StreamTime;
import com.streamarr.transcode.engine.TimeBase;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;

/**
 * Counts the samples of the packets that every attempt drops from a copied Opus track: the packets
 * that start before media time zero (streamarr/streamarr-server#503). The producer reads each
 * packet's length from the packet's TOC byte (RFC 6716, 3.1), and so does the count.
 */
public final class CopiedOpusPackets {

  // An Opus packet's samples count at 48 kHz, whatever rate the source's audio had.
  private static final long RATE = 48_000;
  private static final CopiedCodec READER = new CopiedCodec.OpusPackets(RATE);

  private CopiedOpusPackets() {}

  /**
   * Returns the samples of the packets that start before zero, when the first packet starts at the
   * given time and each packet starts where the one before it ends. The result is empty when the
   * packets end before zero, or when the producer's reader refuses a packet's TOC.
   */
  public static Optional<Integer> samplesBeforeZero(
      StreamTime firstPacket, List<ByteBuffer> packets) {
    var start = startOf(firstPacket);
    var next = start;
    var unread = packets.iterator();
    try {
      while (next < 0 && unread.hasNext()) {
        next += READER.lengthOf(unread.next().duplicate()).duration();
      }
    } catch (FragmentedMp4Exception _) {
      return Optional.empty();
    }

    if (next < 0) {
      return Optional.empty();
    }

    return Optional.of(Math.toIntExact(next - start));
  }

  /**
   * Returns the start of the first packet at or after zero, at 48 kHz, when the first packet starts
   * at the given time and each packet starts where the one before it ends. The result is empty when
   * the packets end before zero, or when the producer's reader refuses a packet's TOC.
   */
  public static Optional<StreamTime> firstAtOrAfterZero(
      StreamTime firstPacket, List<ByteBuffer> packets) {
    return samplesBeforeZero(firstPacket, packets)
        .map(samples -> new StreamTime(startOf(firstPacket) + samples, 1, RATE));
  }

  // The producer counts a copy's packets from the copy's first packet at 48 kHz.
  private static long startOf(StreamTime firstPacket) {
    return firstPacket.mediaTime().roundedIn(new TimeBase(1, RATE));
  }
}
