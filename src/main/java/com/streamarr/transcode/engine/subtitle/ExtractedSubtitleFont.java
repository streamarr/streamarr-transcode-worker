package com.streamarr.transcode.engine.subtitle;

import java.nio.ByteBuffer;
import lombok.NonNull;

/**
 * A font attachment that FFmpeg wrote out, at least 1 byte.
 *
 * @param content the font's bytes; each call returns a read-only buffer of all of them
 */
public record ExtractedSubtitleFont(@NonNull ByteBuffer content) implements SubtitleFontResult {

  public ExtractedSubtitleFont {
    if (!content.hasRemaining()) {
      throw new IllegalArgumentException("A delivered font holds at least 1 byte");
    }

    content = readOnlyCopy(content);
  }

  // Every call returns a new buffer, so one reader's get does not move the next reader's position.
  @Override
  public ByteBuffer content() {
    return readOnlyCopy(content);
  }

  private static ByteBuffer readOnlyCopy(ByteBuffer source) {
    var bytes = new byte[source.remaining()];
    source.duplicate().get(bytes);
    return ByteBuffer.wrap(bytes).asReadOnlyBuffer();
  }
}
