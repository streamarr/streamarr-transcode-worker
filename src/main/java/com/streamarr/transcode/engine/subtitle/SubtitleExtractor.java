package com.streamarr.transcode.engine.subtitle;

import com.streamarr.transcode.engine.ProcessLauncher;
import java.nio.ByteBuffer;
import java.util.List;
import lombok.Builder;
import lombok.NonNull;

/**
 * Extracts the text subtitle tracks of a media file as WebVTT documents, each SubRip, ASS and SSA
 * track also as its original document (streamarr/streamarr-server#60). FFmpeg and ffprobe run at
 * the lowest scheduling priority, one process at a time.
 */
public final class SubtitleExtractor {

  // ffprobe's JSON takes about 100 bytes for each stream, so 1 MiB holds over 10,000 streams.
  private static final long PROBE_OUTPUT_LIMIT = 1024 * 1024;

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
    if (request.mediaFile().isEmpty()) {
      return everyTrackFailed(
          tracks,
          SubtitleTrackFailureReason.SOURCE_UNAVAILABLE,
          "the media file did not resolve under the source root");
    }

    var media = request.mediaFile().get();
    var processes = new ExtractionProcesses(launcher, request.attemptId());
    var probe =
        processes.run(
            ProcessRun.builder()
                .command(commands.probe(media))
                .input(ByteBuffer.allocate(0))
                .outputLimit(PROBE_OUTPUT_LIMIT)
                .errorLines(_ -> {})
                .build());
    if (probe.outputExceeded()) {
      return everyTrackFailed(
          tracks,
          SubtitleTrackFailureReason.EXTRACTION_FAILED,
          "ffprobe wrote more than " + PROBE_OUTPUT_LIMIT + " bytes");
    }

    if (probe.exitCode() != 0) {
      return everyTrackFailed(tracks, probe.mediaFailureReason(), probe.diagnostic());
    }

    var streams = ProbedStreams.read(probe.outputBytes());
    if (streams.isEmpty()) {
      return everyTrackFailed(
          tracks, SubtitleTrackFailureReason.EXTRACTION_FAILED, "ffprobe wrote no stream list");
    }

    var results = new TrackResults(tracks.size());
    var gated = SubtitleGate.gate(tracks, streams.get(), results);
    var carrier =
        new CarrierPasses(processes, commands, request.documentLengthLimit())
            .run(media, gated, results);
    if (carrier.isPresent()) {
      new TrackDocuments(processes, commands, request.documentLengthLimit())
          .deliverEach(carrier.get(), results);
    }

    return results.extraction();
  }

  private static SubtitleExtraction everyTrackFailed(
      List<SubtitleTrackRequest> tracks, SubtitleTrackFailureReason reason, String diagnostic) {
    return new SubtitleExtraction(
        tracks.stream()
            .<SubtitleTrackResult>map(
                track -> new FailedSubtitleTrack(track.trackNumber(), reason, diagnostic))
            .toList());
  }
}
