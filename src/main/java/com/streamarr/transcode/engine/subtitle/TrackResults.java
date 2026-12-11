package com.streamarr.transcode.engine.subtitle;

import java.util.List;
import lombok.NonNull;

/** Each track's result, kept at the track's position in the request. */
final class TrackResults {

  private final SubtitleTrackResult[] results;
  private boolean settledAnAssTrack;

  TrackResults(int trackCount) {
    results = new SubtitleTrackResult[trackCount];
  }

  void settle(int requestIndex, @NonNull SubtitleTrackResult result) {
    results[requestIndex] = result;
  }

  void settle(@NonNull GatedTrack track, @NonNull SubtitleTrackResult result) {
    if (track.codec() == SubtitleCodec.ASS) {
      settledAnAssTrack = true;
    }

    settle(track.requestIndex(), result);
  }

  /**
   * Whether any track read an ASS stream, whose documents need the media file's fonts whatever the
   * track's result.
   */
  boolean settledAnAssTrack() {
    return settledAnAssTrack;
  }

  /**
   * @throws NullPointerException when a track has not settled
   */
  SubtitleExtraction extraction(@NonNull List<SubtitleFont> fonts) {
    return new SubtitleExtraction(List.of(results), fonts);
  }
}
