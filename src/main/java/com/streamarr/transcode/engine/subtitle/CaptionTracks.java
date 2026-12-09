package com.streamarr.transcode.engine.subtitle;

import com.streamarr.transcode.engine.subtitle.SubtitleSource.VideoStreamCaptions;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * Each caption track of a request, read from a video stream of the media file after the carrier's
 * tracks (streamarr/streamarr-server#505).
 */
@RequiredArgsConstructor
final class CaptionTracks {

  private static final String VIDEO = "video";

  @NonNull private final TrackDocuments documents;
  @NonNull private final Path media;
  @NonNull private final FileProbe.Streams probed;

  /** Settles each caption track, in the request's order. */
  void run(@NonNull List<SubtitleTrackRequest> tracks, @NonNull TrackResults results)
      throws InterruptedException {
    for (var requestIndex = 0; requestIndex < tracks.size(); requestIndex++) {
      var track = tracks.get(requestIndex);
      if (track.source() instanceof VideoStreamCaptions(var videoStreamIndex)) {
        results.settle(requestIndex, delivered(videoStreamIndex, track));
      }
    }
  }

  private SubtitleTrackResult delivered(int streamIndex, SubtitleTrackRequest track)
      throws InterruptedException {
    var unavailable = unavailable(streamIndex);
    if (unavailable.isPresent()) {
      return unavailable.get();
    }

    var read = new CaptionRead(media, streamIndex, probed.startMicros());
    return documents.deliverCaptions(read, track.rightToLeft());
  }

  // Only a video stream's frames carry captions.
  private Optional<FailedSubtitleTrack> unavailable(int streamIndex) {
    var stream =
        probed.streams().stream().filter(probe -> probe.index() == streamIndex).findFirst();
    if (stream.isEmpty()) {
      return Optional.of(
          new FailedSubtitleTrack(
              SubtitleTrackFailureReason.SOURCE_UNAVAILABLE,
              "the media file has no stream " + streamIndex));
    }

    var codecType = stream.get().codecType();
    if (codecType.equals(VIDEO)) {
      return Optional.empty();
    }

    return Optional.of(
        new FailedSubtitleTrack(
            SubtitleTrackFailureReason.SOURCE_UNAVAILABLE,
            "stream " + streamIndex + " has the codec type '" + codecType + "'"));
  }
}
