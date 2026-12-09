package com.streamarr.transcode.engine.subtitle;

import java.nio.ByteBuffer;
import lombok.NonNull;

/**
 * A PGS track's SUP document as FFmpeg wrote it; it may hold no byte.
 *
 * @param supDocument the document's bytes; each call returns a read-only buffer of all of them
 */
public record ExtractedPgsTrack(@NonNull ByteBuffer supDocument) implements SubtitleTrackResult {

  public ExtractedPgsTrack {
    supDocument = readOnlyCopy(supDocument);
  }

  // Every call returns a new buffer, so one reader's get does not move the next reader's position.
  @Override
  public ByteBuffer supDocument() {
    return readOnlyCopy(supDocument);
  }

  private static ByteBuffer readOnlyCopy(ByteBuffer source) {
    var bytes = new byte[source.remaining()];
    source.duplicate().get(bytes);
    return ByteBuffer.wrap(bytes).asReadOnlyBuffer();
  }
}
