package com.streamarr.transcode.engine.subtitle;

import java.util.OptionalLong;
import lombok.Builder;
import lombok.NonNull;

/**
 * The subtitle extraction limits that the server states when it accepts a worker session. Each
 * stated count is a limit, so 0 allows none.
 *
 * @param trackLimit the most tracks a request may name
 * @param dataLengthLimit the most bytes of one chunk of a report
 * @param fontFileNameLengthLimit the most bytes of UTF-8 in a reported font file name
 * @param fontMediaTypeLengthLimit the most bytes of UTF-8 in a reported font media type
 * @param documentLengthLimit the most bytes a document of a text track may hold; empty for no limit
 * @param pgsDocumentLengthLimit the most bytes a PGS track's SUP document may hold; empty for no
 *     limit
 * @param fontLengthLimit the most bytes a reported font may hold; empty for no limit
 */
@Builder
public record SubtitleExtractionLimits(
    long trackLimit,
    long dataLengthLimit,
    long fontFileNameLengthLimit,
    long fontMediaTypeLengthLimit,
    @NonNull OptionalLong documentLengthLimit,
    @NonNull OptionalLong pgsDocumentLengthLimit,
    @NonNull OptionalLong fontLengthLimit) {

  OptionalLong documentLengthLimitOf(SubtitleCodec codec) {
    return codec == SubtitleCodec.PGS ? pgsDocumentLengthLimit : documentLengthLimit;
  }
}
