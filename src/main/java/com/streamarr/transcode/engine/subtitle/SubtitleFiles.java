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

      if (file.isEmpty()) {
        results.settle(
            requestIndex,
            new FailedSubtitleTrack(
                SubtitleTrackFailureReason.SOURCE_UNAVAILABLE,
                "the subtitle file did not resolve under the source root"));
        continue;
      }

      switch (decide(file.get())) {
        case SubtitleGate.Passed(var streamIndex, var codec) ->
            deliver(new GatedTrack(requestIndex, streamIndex, track, codec), file.get(), results);
        case SubtitleGate.Failed(var reason, var diagnostic) ->
            results.settle(requestIndex, new FailedSubtitleTrack(reason, diagnostic));
      }
    }
  }

  private SubtitleGate.Decision decide(Path file) throws InterruptedException {
    return switch (probe.probe(file)) {
      case FileProbe.Streams(var streams, _) -> SubtitleGate.decideFile(streams);
      case FileProbe.Failure(var reason, var diagnostic) ->
          new SubtitleGate.Failed(reason, diagnostic);
    };
  }

  private void deliver(GatedTrack track, Path file, TrackResults results)
      throws InterruptedException {
    results.settle(track, documents.deliverFileTrack(track, file));
  }
}
