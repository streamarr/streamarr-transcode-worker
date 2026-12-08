package com.streamarr.transcode.engine.subtitle;

import com.streamarr.transcode.engine.subtitle.OriginalSubtitleDocument.OriginalSubtitleFormat;
import java.util.List;
import java.util.stream.Stream;
import lombok.NonNull;

/** Each track's result, kept at the track's position in the request. */
final class TrackResults {

  private final SubtitleTrackResult[] results;

  TrackResults(int trackCount) {
    results = new SubtitleTrackResult[trackCount];
  }

  void settle(int requestIndex, @NonNull SubtitleTrackResult result) {
    results[requestIndex] = result;
  }

  void settle(@NonNull GatedTrack track, @NonNull SubtitleTrackResult result) {
    settle(track.requestIndex(), result);
  }

  /** Whether any track delivered an ASS original document, which the media file's fonts need. */
  boolean deliversAnAssDocument() {
    return Stream.of(results).anyMatch(TrackResults::deliversAnAssOriginal);
  }

  private static boolean deliversAnAssOriginal(SubtitleTrackResult result) {
    return result instanceof ExtractedSubtitleTrack extracted
        && extracted
            .originalDocument()
            .filter(original -> original.format() == OriginalSubtitleFormat.ASS)
            .isPresent();
  }

  /**
   * @throws NullPointerException when a track has not settled
   */
  SubtitleExtraction extraction(@NonNull List<SubtitleFont> fonts) {
    return new SubtitleExtraction(List.of(results), fonts);
  }
}
