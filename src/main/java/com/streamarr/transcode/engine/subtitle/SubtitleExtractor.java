package com.streamarr.transcode.engine.subtitle;

import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.engine.subtitle.SubtitleSource.SubtitleFile;
import java.util.List;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * Extracts the text subtitle tracks of a media file and of each subtitle file beside it as WebVTT
 * documents, each SubRip, ASS and SSA track also as its original document, and the media file's
 * font attachments (streamarr/streamarr-server#60), and the captions that a video stream carries
 * (streamarr/streamarr-server#505). FFmpeg and ffprobe run at the lowest scheduling priority, one
 * process at a time.
 */
public final class SubtitleExtractor {

  private final ProcessLauncher launcher;
  private final SubtitleCommands commands;

  @Builder
  private SubtitleExtractor(
      @NonNull ProcessLauncher launcher, @NonNull String ffmpegPath, @NonNull String ffprobePath) {
    this.launcher = launcher;
    this.commands = new SubtitleCommands(ffmpegPath, ffprobePath);
  }

  /**
   * Extracts every track of the request and returns their results in the request's order. Each
   * track succeeds or fails on its own output.
   *
   * @throws InterruptedException when the thread is interrupted; the running process is destroyed
   * @throws SubtitleExtractionException when FFmpeg or ffprobe cannot start
   */
  public SubtitleExtraction extract(@NonNull SubtitleExtractionRequest request)
      throws InterruptedException {
    var tracks = request.tracks();
    var results = new TrackResults(tracks.size());
    var processes = new ExtractionProcesses(launcher, request.attemptId());
    var limits = request.limits();
    var documents = new TrackDocuments(processes, commands, limits.documentLengthLimit());
    var probe = new FileProbe(processes, commands);
    var files = new SubtitleFiles(probe, documents);

    var probed = mediaStreams(request, probe, results);
    if (probed.isEmpty()) {
      files.run(tracks, results);
      return results.extraction(List.of());
    }

    var media = request.mediaFile().orElseThrow();
    var streams = probed.get().streams();
    var gated = SubtitleGate.gate(tracks, streams, results);
    var carrier =
        new CarrierPasses(processes, commands, limits.documentLengthLimit())
            .run(media, gated, results);
    if (carrier.isPresent()) {
      documents.deliverEach(carrier.get(), results);
    }

    new CaptionTracks(documents, media, probed.get()).run(tracks, results);
    files.run(tracks, results);

    var fonts =
        results.deliversAnAssDocument()
            ? new FontReads(processes, commands).read(media, streams, limits)
            : List.<SubtitleFont>of();
    return results.extraction(fonts);
  }

  /** The media file's probe, or empty when the file is absent or its probe failed. */
  private static Optional<FileProbe.Streams> mediaStreams(
      SubtitleExtractionRequest request, FileProbe probe, TrackResults results)
      throws InterruptedException {
    if (request.mediaFile().isEmpty()) {
      settleMediaTracks(
          request.tracks(),
          results,
          new FailedSubtitleTrack(
              SubtitleTrackFailureReason.SOURCE_UNAVAILABLE,
              "the media file did not resolve under the source root"));
      return Optional.empty();
    }

    return switch (probe.probe(request.mediaFile().get())) {
      case FileProbe.Streams streams -> Optional.of(streams);
      case FileProbe.Failure(var reason, var diagnostic) -> {
        settleMediaTracks(request.tracks(), results, new FailedSubtitleTrack(reason, diagnostic));
        yield Optional.empty();
      }
    };
  }

  private static boolean readsMediaFile(SubtitleSource source) {
    return !(source instanceof SubtitleFile);
  }

  // A media file that is absent or cannot be probed settles only the media file's tracks; each
  // subtitle file still runs on its own.
  private static void settleMediaTracks(
      List<SubtitleTrackRequest> tracks, TrackResults results, FailedSubtitleTrack failure) {
    for (var requestIndex = 0; requestIndex < tracks.size(); requestIndex++) {
      if (readsMediaFile(tracks.get(requestIndex).source())) {
        results.settle(requestIndex, failure);
      }
    }
  }
}
