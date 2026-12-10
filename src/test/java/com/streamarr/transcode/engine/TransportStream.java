package com.streamarr.transcode.engine;

import java.io.ByteArrayOutputStream;
import java.util.Comparator;
import java.util.function.ToDoubleFunction;
import java.util.stream.IntStream;

/** Rearranges the packets of an MPEG transport stream that a test generated (ADR 0029). */
final class TransportStream {

  private static final int PACKET_BYTES = 188;

  private TransportStream() {}

  static int packetCountOf(byte[] stream) {
    return stream.length / PACKET_BYTES;
  }

  /**
   * The stream with each packet of one elementary stream written the count of places earlier, never
   * before that stream's first packet, and every packet's bytes unchanged: what a multiplexer
   * writes that sends one stream's data ahead of the others'. Each stream's own packets keep their
   * order, and no timestamp changes.
   */
  static byte[] withStreamWrittenEarlier(byte[] stream, int packetIdentifier, int places) {
    var first =
        IntStream.range(0, packetCountOf(stream))
            .filter(packet -> identifierOf(stream, packet) == packetIdentifier)
            .findFirst()
            .orElseThrow();
    ToDoubleFunction<Integer> place =
        packet -> {
          if (identifierOf(stream, packet) != packetIdentifier) {
            return packet;
          }

          return Math.max(first, packet - places) - 0.5;
        };
    var rearranged = new ByteArrayOutputStream(stream.length);
    IntStream.range(0, packetCountOf(stream))
        .boxed()
        .sorted(Comparator.comparingDouble(place))
        .forEach(packet -> rearranged.write(stream, packet * PACKET_BYTES, PACKET_BYTES));
    return rearranged.toByteArray();
  }

  private static int identifierOf(byte[] stream, int packet) {
    var header = packet * PACKET_BYTES;
    return (stream[header + 1] & 0x1F) << 8 | stream[header + 2] & 0xFF;
  }
}
