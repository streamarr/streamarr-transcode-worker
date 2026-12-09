package com.streamarr.transcode.engine.subtitle;

import com.streamarr.transcode.engine.subtitle.SubtitleSource.SubtitleFile;
import java.nio.file.Path;
import java.util.List;
import lombok.NonNull;

/**
 * Each subtitle file track of a request, run after the media file's tracks: the file's probe, the
 * codec gate on its first subtitle stream, and its document (streamarr/streamarr-server#60).
 */
final class SubtitleFiles {

  private final FileProbe probe;
  private final TrackDocuments documents;

  SubtitleFiles(@NonNull FileProbe probe, @NonNull TrackDocuments documents) {
    this.probe = probe;
    this.documents = documents;
  }

  /** Settles each subtitle file track, in the request's order. */
  void run(@NonNull List<SubtitleTrackRequest> tracks, @NonNull TrackResults results)
      throws InterruptedException {
    for (var requestIndex = 0; requestIndex < tracks.size(); requestIndex++) {
      var track = tracks.get(requestIndex);
      if (!(track.source() instanceof SubtitleFile(var file))) {
        continue;
      }

      var result =
          file.isPresent()
              ? delivered(requestIndex, track, file.get())
              : new FailedSubtitleTrack(
                  SubtitleTrackFailureReason.SOURCE_UNAVAILABLE,
                  "the subtitle file did not resolve under the source root");
      results.settle(requestIndex, result);
    }
  }

  private SubtitleTrackResult delivered(int requestIndex, SubtitleTrackRequest track, Path file)
      throws InterruptedException {
    var decision =
        switch (probe.probe(file)) {
          case FileProbe.Streams(var streams, _) -> SubtitleGate.decideFile(streams);
          case FileProbe.Failure(var reason, var diagnostic) ->
              new SubtitleGate.Failed(reason, diagnostic);
        };
    return switch (decision) {
      case SubtitleGate.Passed(var streamIndex, var codec) ->
          documents.deliverFileTrack(new GatedTrack(requestIndex, streamIndex, track, codec), file);
      case SubtitleGate.Failed(var reason, var diagnostic) ->
          new FailedSubtitleTrack(reason, diagnostic);
    };
  }
}
