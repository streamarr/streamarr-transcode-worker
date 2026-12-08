package com.streamarr.transcode.engine.subtitle;

/** What a track of an extraction attempt came to, judged on the track's own output. */
public sealed interface SubtitleTrackResult permits ExtractedSubtitleTrack, FailedSubtitleTrack {

  int trackNumber();
}
