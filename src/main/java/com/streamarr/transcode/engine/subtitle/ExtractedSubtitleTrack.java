package com.streamarr.transcode.engine.subtitle;

import java.util.Map;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * A track whose documents the extraction produced.
 *
 * @param webVttDocument the delivered WebVTT document, UTF-8 text
 * @param originalDocument the original document of a SubRip, ASS or SSA track; empty for WebVTT and
 *     mov_text
 * @param cueCount the cues of the WebVTT document
 * @param lostLines the source lines that the WebVTT document lacks, by reason; a reason without a
 *     lost line is absent
 */
@Builder
public record ExtractedSubtitleTrack(
    int trackNumber,
    @NonNull String webVttDocument,
    @NonNull Optional<OriginalSubtitleDocument> originalDocument,
    int cueCount,
    @NonNull Map<SubtitleLineLoss, Integer> lostLines)
    implements SubtitleTrackResult {

  public ExtractedSubtitleTrack {
    lostLines = Map.copyOf(lostLines);
  }
}
