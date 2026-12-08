package com.streamarr.transcode.engine.subtitle;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;

/** Builds the bytes of a subtitle document whose parts use different character sets. */
final class SubtitleBytes {

  private SubtitleBytes() {}

  static byte[] utf8(String text) {
    return text.getBytes(UTF_8);
  }

  static byte[] join(byte[]... parts) {
    var joined = new ByteArrayOutputStream();
    for (var part : parts) {
      joined.writeBytes(part);
    }

    return joined.toByteArray();
  }
}
