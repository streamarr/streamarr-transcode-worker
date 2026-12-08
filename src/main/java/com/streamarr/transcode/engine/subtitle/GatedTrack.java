package com.streamarr.transcode.engine.subtitle;

import lombok.NonNull;

/**
 * A track that passed the codec gate.
 *
 * @param requestIndex the track's position in the request, which its result keeps
 * @param streamIndex the index of the stream the track reads, in the probe that found it
 */
record GatedTrack(
    int requestIndex,
    int streamIndex,
    @NonNull SubtitleTrackRequest request,
    @NonNull TextSubtitleCodec codec) {

  FailedSubtitleTrack failed(
      @NonNull SubtitleTrackFailureReason reason, @NonNull String diagnostic) {
    return new FailedSubtitleTrack(reason, diagnostic);
  }
}
