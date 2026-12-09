package com.streamarr.transcode.engine.subtitle;

import com.streamarr.transcode.engine.subtitle.ProbedStreams.ProbedStream;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import lombok.NonNull;

/** The media file's font attachments, each read once, in the order the probe lists them. */
final class FontReads {

  private static final String ATTACHMENT = "attachment";

  private final ExtractionProcesses processes;
  private final SubtitleCommands commands;
  private final FileProbe probe;

  FontReads(@NonNull ExtractionProcesses processes, @NonNull SubtitleCommands commands) {
    this.processes = processes;
    this.commands = commands;
    this.probe = new FileProbe(processes, commands);
  }

  /**
   * Each font that the listing of the media file's attachments names, as its dump comes to; when
   * the listing fails, each attachment among the media file's probed streams fails as unreadable.
   */
  List<SubtitleFont> read(
      @NonNull Path media,
      @NonNull List<ProbedStream> streams,
      @NonNull SubtitleExtractionLimits limits)
      throws InterruptedException {
    return switch (probe.attachments(media)) {
      case FileProbe.Streams(var attachments, _) -> readEach(media, attachments, limits);
      case FileProbe.Failure(_, var diagnostic) -> unreadable(streams, diagnostic);
    };
  }

  private List<SubtitleFont> readEach(
      Path media, List<ProbedStream> attachments, SubtitleExtractionLimits limits)
      throws InterruptedException {
    var fonts = new ArrayList<SubtitleFont>();
    for (var stream : attachments.stream().filter(FontReads::isFont).toList()) {
      fonts.add(read(media, stream, limits));
    }

    return List.copyOf(fonts);
  }

  // Without the listing, a font cannot be told from another attachment, so each attachment fails
  // as an unreadable font, and no track fails with it.
  private static List<SubtitleFont> unreadable(List<ProbedStream> streams, String diagnostic) {
    return streams.stream()
        .filter(FontReads::isAttachment)
        .map(
            stream ->
                SubtitleFont.builder()
                    .streamIndex(stream.index())
                    .fileName(Optional.empty())
                    .mediaType(Optional.empty())
                    .result(
                        new FailedSubtitleFont(SubtitleFontFailureReason.UNREADABLE, diagnostic))
                    .build())
        .toList();
  }

  private static boolean isAttachment(ProbedStream stream) {
    return stream.codecType().equals(ATTACHMENT);
  }

  // Only an attachment holds a font; another stream's tags never make it one.
  private static boolean isFont(ProbedStream stream) {
    return isAttachment(stream) && FontAttachments.isFont(stream.mediaType(), stream.fileName());
  }

  private SubtitleFont read(Path media, ProbedStream stream, SubtitleExtractionLimits limits)
      throws InterruptedException {
    var result = result(media, stream, limits);
    return SubtitleFont.builder()
        .streamIndex(stream.index())
        .fileName(FontAttachments.reported(stream.fileName(), limits.fontFileNameLengthLimit()))
        .mediaType(FontAttachments.reported(stream.mediaType(), limits.fontMediaTypeLengthLimit()))
        .result(result)
        .build();
  }

  private SubtitleFontResult result(
      Path media, ProbedStream stream, SubtitleExtractionLimits limits)
      throws InterruptedException {
    var lengthLimit = limits.fontLengthLimit();
    var tooLarge = tooLargeByReport(stream, lengthLimit);
    if (tooLarge.isPresent()) {
      return tooLarge.get();
    }

    return dumped(media, stream, lengthLimit);
  }

  // The attachment's own length states more than the limit, so reading it would write past the
  // limit; no process runs for this font.
  private static Optional<SubtitleFontResult> tooLargeByReport(
      ProbedStream stream, OptionalLong lengthLimit) {
    if (lengthLimit.isEmpty() || stream.extradataSize().isEmpty()) {
      return Optional.empty();
    }

    var reported = stream.extradataSize().getAsLong();
    if (reported <= lengthLimit.getAsLong()) {
      return Optional.empty();
    }

    return Optional.of(
        new FailedSubtitleFont(
            SubtitleFontFailureReason.TOO_LARGE,
            "the attachment holds "
                + reported
                + " bytes, over the limit of "
                + lengthLimit.getAsLong()));
  }

  private SubtitleFontResult dumped(Path media, ProbedStream stream, OptionalLong lengthLimit)
      throws InterruptedException {
    var limit = OutputLimit.forFont(lengthLimit);
    var dump =
        processes.run(
            ProcessRun.builder()
                .command(commands.fontDump(media, stream.index()))
                .input(ByteBuffer.allocate(0))
                .outputLimit(limit)
                .errorLines(_ -> {})
                .build());
    if (dump.outputExceeded()) {
      return new FailedSubtitleFont(
          SubtitleFontFailureReason.TOO_LARGE, "FFmpeg wrote more than " + limit + " bytes");
    }

    if (dump.exitCode() != 0) {
      return new FailedSubtitleFont(SubtitleFontFailureReason.UNREADABLE, dump.diagnostic());
    }

    var bytes = dump.outputBytes();
    if (bytes.length == 0) {
      return new FailedSubtitleFont(
          SubtitleFontFailureReason.UNREADABLE, "FFmpeg wrote no byte of the attachment");
    }

    return new ExtractedSubtitleFont(ByteBuffer.wrap(bytes));
  }
}
