package com.streamarr.transcode.engine.subtitle;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * One subtitle extraction attempt: the tracks to extract from one media file
 * (streamarr/streamarr-server#60).
 *
 * @param mediaFile the media file, resolved under the source root; empty when it did not resolve
 * @param tracks the tracks, each named by its position in the list, counted from 0
 * @param limits the limits that the server stated when it accepted the worker session
 * @param extractsPgsTracks whether a PGS track of the media file is extracted as its SUP document
 */
@Builder
public record SubtitleExtractionRequest(
    @NonNull UUID attemptId,
    @NonNull Optional<Path> mediaFile,
    @NonNull List<SubtitleTrackRequest> tracks,
    @NonNull SubtitleExtractionLimits limits,
    boolean extractsPgsTracks) {

  public SubtitleExtractionRequest {
    tracks = List.copyOf(tracks);
  }
}
