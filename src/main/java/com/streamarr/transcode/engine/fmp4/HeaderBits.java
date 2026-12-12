package com.streamarr.transcode.engine.fmp4;

import java.nio.ByteBuffer;

/** Reads a codec header's fields, most significant bit first, from the bytes that hold it. */
final class HeaderBits {

  private final String header;
  private final ByteBuffer bytes;
  private long position;

  /**
   * @param header names the header in the failure when its bytes end before its fields do
   */
  HeaderBits(String header, ByteBuffer bytes) {
    this.header = header;
    this.bytes = bytes.slice();
  }

  /**
   * The next field, of up to 32 bits, as an unsigned value.
   *
   * @throws FragmentedMp4Exception when the bytes end before the field does
   */
  long read(int count) {
    skip(count);
    var value = 0L;
    for (var bit = position - count; bit < position; bit++) {
      var octet = bytes.get((int) (bit >>> 3));
      value = (value << 1) | ((octet >> (7 - (int) (bit & 7))) & 1);
    }

    return value;
  }

  /**
   * @throws FragmentedMp4Exception when the bytes end before the skipped fields do
   */
  void skip(int count) {
    if (position + count > 8L * bytes.remaining()) {
      throw FragmentedMp4Exception.malformed(header + " ends before its fields do");
    }

    position += count;
  }
}
