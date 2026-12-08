package com.streamarr.transcode.engine.subtitle;

import java.util.List;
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

  /**
   * @throws NullPointerException when a track has not settled
   */
  SubtitleExtraction extraction() {
    return new SubtitleExtraction(List.of(results));
  }
}
