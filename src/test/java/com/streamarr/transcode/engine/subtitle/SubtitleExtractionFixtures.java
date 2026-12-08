package com.streamarr.transcode.engine.subtitle;

import java.util.List;
import java.util.OptionalLong;

/** The session limits and the lost lines that the subtitle extraction tests share. */
final class SubtitleExtractionFixtures {

  private SubtitleExtractionFixtures() {}

  /**
   * The limits that the server states when it accepts a session, with no document or font length
   * limit.
   */
  static SubtitleExtractionLimits.SubtitleExtractionLimitsBuilder limits() {
    return SubtitleExtractionLimits.builder()
        .trackLimit(256)
        .dataLengthLimit(65_536)
        .fontFileNameLengthLimit(512)
        .fontMediaTypeLengthLimit(512)
        .documentLengthLimit(OptionalLong.empty())
        .fontLengthLimit(OptionalLong.empty());
  }

  /** A track's lost lines in the contract's order: not UTF-8, ASS drawings, then other. */
  static List<Integer> lostLines(ExtractedSubtitleTrack track) {
    return List.of(
        track.lostNotUtf8LineCount(), track.lostAssDrawingLineCount(), track.lostOtherLineCount());
  }
}
