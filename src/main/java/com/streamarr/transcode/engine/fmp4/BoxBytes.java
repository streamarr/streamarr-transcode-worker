package com.streamarr.transcode.engine.fmp4;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Writes the bytes of boxes that the engine builds or rebuilds. */
final class BoxBytes {

  private BoxBytes() {}

  /** A box of the type around the body, under a compact header. */
  static byte[] box(String type, byte[] body) {
    return ByteBuffer.allocate(BoxHeader.COMPACT_LENGTH + body.length)
        .putInt(BoxHeader.COMPACT_LENGTH + body.length)
        .put(type.getBytes(StandardCharsets.US_ASCII))
        .put(body)
        .array();
  }

  /** A copy of the buffer's remaining bytes; the buffer's position does not move. */
  static byte[] bytesOf(ByteBuffer buffer) {
    var bytes = new byte[buffer.remaining()];
    buffer.duplicate().get(bytes);
    return bytes;
  }

  static byte[] concat(byte[]... parts) {
    var joined = new ByteArrayOutputStream();
    for (var part : parts) {
      joined.writeBytes(part);
    }

    return joined.toByteArray();
  }
}
