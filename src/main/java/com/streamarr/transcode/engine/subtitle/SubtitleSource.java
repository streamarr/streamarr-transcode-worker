package com.streamarr.transcode.engine.subtitle;

import java.nio.file.Path;
import java.util.Optional;
import lombok.NonNull;

/** Where a track's cues come from. */
public sealed interface SubtitleSource {

  /** A stream of the attempt's media file, by its ffprobe index. */
  record MediaStream(int streamIndex) implements SubtitleSource {}

  /**
   * The first subtitle stream of a subtitle file beside the media file, whose cue times already are
   * media time.
   *
   * @param file the subtitle file, resolved under the source root; empty when it did not resolve
   */
  record SubtitleFile(@NonNull Optional<Path> file) implements SubtitleSource {}

  /**
   * The CEA-608 captions that a video stream of the attempt's media file carries in its frames
   * (streamarr/streamarr-server#505), by the video stream's ffprobe index.
   */
  record VideoStreamCaptions(int videoStreamIndex) implements SubtitleSource {}
}
