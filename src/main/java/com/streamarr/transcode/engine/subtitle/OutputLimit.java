package com.streamarr.transcode.engine.subtitle;

import java.util.List;
import java.util.OptionalLong;
import lombok.NonNull;

/** How many bytes a process of the extraction may write, held in memory, before it is stopped. */
final class OutputLimit {

  private static final long UNSTATED_LIMIT = 512L * 1024 * 1024;

  private OutputLimit() {}

  /**
   * Twice each stated document length limit of the documents that the process writes, plus 512 MiB
   * when any is unstated, at most {@link Long#MAX_VALUE}.
   */
  static long forDocuments(@NonNull List<OptionalLong> documentLengthLimits) {
    var total = 0L;
    var unstated = false;
    for (var limit : documentLengthLimits) {
      if (limit.isEmpty()) {
        unstated = true;
        continue;
      }

      total = add(total, doubled(limit.getAsLong()));
    }

    return unstated ? add(total, UNSTATED_LIMIT) : total;
  }

  private static long doubled(long limit) {
    return limit > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : limit * 2;
  }

  private static long add(long left, long right) {
    return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
  }

  /** The font length limit; 512 MiB when the request states no font length limit. */
  static long forFont(@NonNull OptionalLong fontLengthLimit) {
    return fontLengthLimit.orElse(UNSTATED_LIMIT);
  }
}
