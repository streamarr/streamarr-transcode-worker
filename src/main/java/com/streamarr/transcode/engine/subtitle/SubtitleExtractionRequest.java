package com.streamarr.transcode.engine.subtitle;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * One subtitle extraction attempt: the tracks to extract from one media file
 * (streamarr/streamarr-server#60).
 *
 * @param mediaFile the media file, resolved under the source root; empty when it did not resolve
 * @param tracks the tracks, each with its own track number and source
 * @param documentLengthLimit the most bytes a document of a track may hold; empty for no limit
 */
@Builder
public record SubtitleExtractionRequest(
    @NonNull UUID attemptId,
    @NonNull Optional<Path> mediaFile,
    @NonNull List<SubtitleTrackRequest> tracks,
    @NonNull OptionalLong documentLengthLimit) {

  public SubtitleExtractionRequest {
    tracks = List.copyOf(tracks);
  }
}
