package com.streamarr.transcode.engine.subtitle;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/** Runs passes over the media file until one writes the carrier of the tracks it still maps. */
@RequiredArgsConstructor
final class CarrierPasses {

  @NonNull private final ExtractionProcesses processes;
  @NonNull private final SubtitleCommands commands;

  /**
   * After a failed pass, the tracks whose streams its error output names fail, and a further pass
   * maps the rest; when it names none, every track of the pass fails. Empty when no pass succeeds.
   */
  Optional<PassCarrier> run(
      @NonNull Path media, @NonNull List<GatedTrack> tracks, @NonNull TrackResults results)
      throws InterruptedException {
    var remaining = tracks;
    while (!remaining.isEmpty()) {
      var errors = new PassErrors(remaining.stream().map(GatedTrack::streamIndex).toList());
      var pass =
          processes.run(
              ProcessRun.builder()
                  .command(commands.pass(media, remaining))
                  .input(ByteBuffer.allocate(0))
                  .outputLimit(Long.MAX_VALUE)
                  .errorLines(errors::read)
                  .build());
      if (pass.exitCode() == 0) {
        return Optional.of(new PassCarrier(pass.output(), errors, remaining));
      }

      var named = errors.namedStreams();
      var reason =
          named.isEmpty()
              ? pass.mediaFailureReason()
              : SubtitleTrackFailureReason.EXTRACTION_FAILED;
      var failed =
          remaining.stream()
              .filter(track -> named.isEmpty() || named.contains(track.streamIndex()))
              .toList();
      failed.forEach(track -> results.settle(track, track.failed(reason, pass.diagnostic())));
      remaining = remaining.stream().filter(track -> !failed.contains(track)).toList();
    }

    return Optional.empty();
  }
}
