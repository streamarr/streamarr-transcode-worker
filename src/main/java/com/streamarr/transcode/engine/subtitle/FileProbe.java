package com.streamarr.transcode.engine.subtitle;

import com.streamarr.transcode.engine.subtitle.ProbedStreams.ProbedStream;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import lombok.NonNull;

/** The ffprobe of one file of an extraction, be it the media file or a subtitle file. */
final class FileProbe {

  // ffprobe's JSON takes about 100 bytes for each stream, so 1 MiB holds over 10,000 streams.
  private static final long PROBE_OUTPUT_LIMIT = 1024L * 1024;

  private final ExtractionProcesses processes;
  private final SubtitleCommands commands;

  FileProbe(@NonNull ExtractionProcesses processes, @NonNull SubtitleCommands commands) {
    this.processes = processes;
    this.commands = commands;
  }

  /** The file's streams, or the reason the probe failed; each caller settles its own tracks. */
  ProbeOutcome probe(@NonNull Path file) throws InterruptedException {
    return run(commands.probe(file));
  }

  /** The media file's attachments, or the reason their listing failed. */
  ProbeOutcome attachments(@NonNull Path file) throws InterruptedException {
    return run(commands.attachmentProbe(file));
  }

  private ProbeOutcome run(List<String> command) throws InterruptedException {
    var run = launch(command);
    var failure = failure(run);
    if (failure.isPresent()) {
      return failure.get();
    }

    var output = run.outputBytes();
    var streams = ProbedStreams.read(output);
    if (streams.isEmpty()) {
      return new Failure(
          SubtitleTrackFailureReason.EXTRACTION_FAILED, "ffprobe wrote no stream list");
    }

    return new Streams(streams.get(), ProbedStreams.startMicros(output));
  }

  private ProcessOutcome launch(List<String> command) throws InterruptedException {
    return processes.run(
        ProcessRun.builder()
            .command(command)
            .input(ByteBuffer.allocate(0))
            .outputLimit(PROBE_OUTPUT_LIMIT)
            .errorLines(_ -> {})
            .build());
  }

  private static Optional<Failure> failure(ProcessOutcome run) {
    if (run.outputExceeded()) {
      return Optional.of(
          new Failure(
              SubtitleTrackFailureReason.EXTRACTION_FAILED,
              "ffprobe wrote more than " + PROBE_OUTPUT_LIMIT + " bytes"));
    }

    if (run.exitCode() != 0) {
      return Optional.of(new Failure(run.mediaFailureReason(), run.diagnostic()));
    }

    return Optional.empty();
  }

  sealed interface ProbeOutcome {}

  /**
   * @param startMicros where the file's media time starts on its streams' clock; empty when the
   *     probe states no start time
   */
  record Streams(List<ProbedStream> streams, OptionalLong startMicros) implements ProbeOutcome {}

  record Failure(SubtitleTrackFailureReason reason, String diagnostic) implements ProbeOutcome {}
}
