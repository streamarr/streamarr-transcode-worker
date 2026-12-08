package com.streamarr.transcode.engine.subtitle;

import com.streamarr.transcode.engine.subtitle.SubtitleSource.MediaStream;
import lombok.NonNull;

/**
 * A track that passed the codec gate.
 *
 * @param requestIndex the track's position in the request, which its result keeps
 */
record GatedTrack(
    int requestIndex, @NonNull SubtitleTrackRequest request, @NonNull TextSubtitleCodec codec) {

  int streamIndex() {
    return switch (request.source()) {
      case MediaStream(var streamIndex) -> streamIndex;
    };
  }

  FailedSubtitleTrack failed(
      @NonNull SubtitleTrackFailureReason reason, @NonNull String diagnostic) {
    return new FailedSubtitleTrack(request.trackNumber(), reason, diagnostic);
  }
}
