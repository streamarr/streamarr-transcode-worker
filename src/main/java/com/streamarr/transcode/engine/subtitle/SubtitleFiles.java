package com.streamarr.transcode.engine.subtitle;

import com.streamarr.transcode.engine.subtitle.SubtitleSource.SubtitleFile;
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
      if (!(track.source() instanceof SubtitleFile subtitleFile)) {
        continue;
      }

      switch (decide(subtitleFile)) {
        case SubtitleGate.Passed(var streamIndex, var codec) ->
            deliver(new GatedTrack(requestIndex, streamIndex, track, codec), subtitleFile, results);
        case SubtitleGate.Failed(var reason, var diagnostic) ->
            results.settle(requestIndex, new FailedSubtitleTrack(reason, diagnostic));
      }
    }
  }

  private SubtitleGate.Decision decide(SubtitleFile subtitleFile) throws InterruptedException {
    var file = subtitleFile.file();
    if (file.isEmpty()) {
      return new SubtitleGate.Failed(
          SubtitleTrackFailureReason.SOURCE_UNAVAILABLE,
          "the subtitle file did not resolve under the source root");
    }

    return switch (probe.probe(file.get())) {
      case FileProbe.Streams(var streams, _) -> SubtitleGate.decideFile(streams);
      case FileProbe.Failure(var reason, var diagnostic) ->
          new SubtitleGate.Failed(reason, diagnostic);
    };
  }

  // The gate passes only a file that resolved and was probed.
  private void deliver(GatedTrack track, SubtitleFile subtitleFile, TrackResults results)
      throws InterruptedException {
    results.settle(track, documents.deliverFileTrack(track, subtitleFile.file().orElseThrow()));
  }
}
