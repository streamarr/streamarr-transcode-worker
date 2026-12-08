package com.streamarr.transcode.engine.subtitle;

/** Where a track's cues come from. */
public sealed interface SubtitleSource {

  /** A stream of the attempt's media file, by its ffprobe index. */
  record MediaStream(int streamIndex) implements SubtitleSource {}
}
