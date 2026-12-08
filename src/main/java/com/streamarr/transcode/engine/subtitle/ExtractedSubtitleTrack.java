package com.streamarr.transcode.engine.subtitle;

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
 * @param lostNotUtf8LineCount the source lines that FFmpeg's decoder rejected and no character set
 *     repair covers
 * @param lostAssDrawingLineCount the source lines that showed only an ASS drawing, which WebVTT
 *     cannot hold
 * @param lostOtherLineCount the source lines that the WebVTT document lacks for a reason the worker
 *     cannot tell
 */
@Builder
public record ExtractedSubtitleTrack(
    @NonNull String webVttDocument,
    @NonNull Optional<OriginalSubtitleDocument> originalDocument,
    int cueCount,
    int lostNotUtf8LineCount,
    int lostAssDrawingLineCount,
    int lostOtherLineCount)
    implements SubtitleTrackResult {}
