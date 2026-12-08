package com.streamarr.transcode.engine.subtitle;

import java.util.List;
import lombok.NonNull;

/** The result of each track of a subtitle extraction attempt, in the request's track order. */
public record SubtitleExtraction(@NonNull List<SubtitleTrackResult> tracks) {

  public SubtitleExtraction {
    tracks = List.copyOf(tracks);
  }
}
