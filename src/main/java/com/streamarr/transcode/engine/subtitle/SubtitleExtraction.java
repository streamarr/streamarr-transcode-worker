package com.streamarr.transcode.engine.subtitle;

import java.util.List;
import lombok.NonNull;

/**
 * The result of each track of a subtitle extraction attempt, in the request's track order, and the
 * media file's fonts.
 *
 * @param fonts each font attachment of the media file, in stream order; empty unless a track
 *     delivered an ASS or SSA document
 */
public record SubtitleExtraction(
    @NonNull List<SubtitleTrackResult> tracks, @NonNull List<SubtitleFont> fonts) {

  public SubtitleExtraction {
    tracks = List.copyOf(tracks);
    fonts = List.copyOf(fonts);
  }
}
