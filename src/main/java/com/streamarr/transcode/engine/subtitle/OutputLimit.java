package com.streamarr.transcode.engine.subtitle;

import java.util.OptionalLong;
import lombok.NonNull;

/** How many bytes a process of the extraction may write, held in memory, before it is stopped. */
final class OutputLimit {

  private static final long UNSTATED_LIMIT = 512L * 1024 * 1024;

  private OutputLimit() {}

  /**
   * Twice the document length limit for each document that the process writes, at most {@link
   * Long#MAX_VALUE}; 512 MiB when the request states no document length limit.
   */
  static long forDocuments(int documentCount, @NonNull OptionalLong documentLengthLimit) {
    if (documentLengthLimit.isEmpty()) {
      return UNSTATED_LIMIT;
    }

    var perDocument = 2L * documentCount;
    var limit = documentLengthLimit.getAsLong();
    return limit > Long.MAX_VALUE / perDocument ? Long.MAX_VALUE : limit * perDocument;
  }

  /** The font length limit; 512 MiB when the request states no font length limit. */
  static long forFont(@NonNull OptionalLong fontLengthLimit) {
    return fontLengthLimit.orElse(UNSTATED_LIMIT);
  }
}
