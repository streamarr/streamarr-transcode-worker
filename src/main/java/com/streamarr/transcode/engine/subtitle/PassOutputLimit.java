package com.streamarr.transcode.engine.subtitle;

import java.util.OptionalLong;
import lombok.NonNull;

/** How many bytes a pass over the media file may write, held in memory, before it is stopped. */
final class PassOutputLimit {

  private static final long UNSTATED_DOCUMENT_LIMIT = 512L * 1024 * 1024;

  private PassOutputLimit() {}

  /**
   * Twice the document length limit for each track of the pass, at most {@link Long#MAX_VALUE}; 512
   * MiB when the request states no document length limit.
   */
  static long forTracks(int trackCount, @NonNull OptionalLong documentLengthLimit) {
    if (documentLengthLimit.isEmpty()) {
      return UNSTATED_DOCUMENT_LIMIT;
    }

    var perDocument = 2L * trackCount;
    var limit = documentLengthLimit.getAsLong();
    return limit > Long.MAX_VALUE / perDocument ? Long.MAX_VALUE : limit * perDocument;
  }
}
