package com.streamarr.transcode.engine.subtitle;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.streamarr.transcode.engine.subtitle.OriginalSubtitleDocument.OriginalSubtitleFormat;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import lombok.NonNull;

/**
 * Delivers each track as a WebVTT document, with its original document and the source lines that
 * the WebVTT document lacks (streamarr/streamarr-server#60): a carrier's track from the carrier, a
 * subtitle file's track from its file's own document run.
 */
final class TrackDocuments {

  private final ExtractionProcesses processes;
  private final SubtitleCommands commands;
  private final long documentLengthLimit;
  private final long outputLimit;

  TrackDocuments(
      @NonNull ExtractionProcesses processes,
      @NonNull SubtitleCommands commands,
      @NonNull OptionalLong documentLengthLimit) {
    this.processes = processes;
    this.commands = commands;
    this.documentLengthLimit = documentLengthLimit.orElse(Long.MAX_VALUE);
    this.outputLimit = OutputLimit.forDocuments(1, documentLengthLimit);
  }

  void deliverEach(@NonNull PassCarrier carrier, @NonNull TrackResults results)
      throws InterruptedException {
    for (var carrierStream = 0; carrierStream < carrier.tracks().size(); carrierStream++) {
      var track = carrier.tracks().get(carrierStream);
      results.settle(track, delivered(carrier, carrierStream));
    }
  }

  /** Runs a subtitle file's document from the file itself and delivers its track from it. */
  SubtitleTrackResult deliverFileTrack(@NonNull GatedTrack track, @NonNull Path file)
      throws InterruptedException {
    var errors = new PassErrors(List.of(track.streamIndex()));
    var run =
        processes.run(
            ProcessRun.builder()
                .command(commands.subtitleFileDocument(file, track.streamIndex(), track.codec()))
                .input(ByteBuffer.allocate(0))
                .outputLimit(outputLimit)
                .errorLines(errors::read)
                .build());
    var failure = failure(track, run);
    if (failure.isPresent()) {
      return failure.get();
    }

    return deliveredFrom(track, run.outputBytes(), errors.decodeErrors(track.streamIndex()));
  }

  private SubtitleTrackResult delivered(PassCarrier carrier, int carrierStream)
      throws InterruptedException {
    var track = carrier.tracks().get(carrierStream);
    var run = run(commands.document(carrierStream, track.codec()), carrier.carrier());
    var failure = failure(track, run);
    if (failure.isPresent()) {
      return failure.get();
    }

    return deliveredFrom(
        track, run.outputBytes(), carrier.errors().decodeErrors(track.streamIndex()));
  }

  private SubtitleTrackResult deliveredFrom(GatedTrack track, byte[] document, int decodeErrors)
      throws InterruptedException {
    var codePage = CodePages.forLanguage(track.request().language());
    return switch (track.codec()) {
      case SUBRIP -> converted(track, ConvertibleDocument.subRip(document, codePage));
      case ASS -> converted(track, ConvertibleDocument.ass(document, codePage));
      case WEBVTT -> copied(track, document, 0);
      case MOV_TEXT -> copied(track, document, decodeErrors);
    };
  }

  private SubtitleTrackResult converted(GatedTrack track, ConvertibleDocument source)
      throws InterruptedException {
    var tooLarge = tooLarge(track, source.original().text());
    if (tooLarge.isPresent()) {
      return tooLarge.get();
    }

    var input = ByteBuffer.wrap(source.conversionInput().getBytes(UTF_8));
    var conversion = run(commands.conversion(track.codec()), input);
    var failure = failure(track, conversion);
    if (failure.isPresent()) {
      return failure.get();
    }

    var webVtt = DeliveredWebVtt.from(conversion.outputBytes(), track.request().rightToLeft());
    return withinLimit(
        track,
        extracted(webVtt)
            .originalDocument(Optional.of(source.original()))
            .lostNotUtf8LineCount(0)
            .lostAssDrawingLineCount(source.drawingCount())
            .lostOtherLineCount(
                source.cueCount() - webVtt.cueCount() - webVtt.zeroDurationCueCount())
            .build());
  }

  private SubtitleTrackResult copied(GatedTrack track, byte[] document, int rejectedCues) {
    var webVtt = DeliveredWebVtt.from(document, track.request().rightToLeft());
    return withinLimit(
        track,
        extracted(webVtt)
            .lostNotUtf8LineCount(rejectedCues)
            .lostAssDrawingLineCount(0)
            .lostOtherLineCount(webVtt.unreadableCueCount())
            .build());
  }

  private ProcessOutcome run(List<String> command, ByteBuffer input) throws InterruptedException {
    return processes.run(
        ProcessRun.builder()
            .command(command)
            .input(input)
            .outputLimit(outputLimit)
            .errorLines(_ -> {})
            .build());
  }

  private Optional<FailedSubtitleTrack> failure(GatedTrack track, ProcessOutcome run) {
    if (run.outputExceeded()) {
      return Optional.of(
          track.failed(
              SubtitleTrackFailureReason.DOCUMENT_TOO_LARGE,
              "FFmpeg wrote more than " + outputLimit + " bytes"));
    }

    if (run.exitCode() != 0) {
      return Optional.of(
          track.failed(SubtitleTrackFailureReason.EXTRACTION_FAILED, run.diagnostic()));
    }

    return Optional.empty();
  }

  private SubtitleTrackResult withinLimit(GatedTrack track, ExtractedSubtitleTrack extracted) {
    var tooLarge = tooLarge(track, extracted.webVttDocument());
    return tooLarge.isPresent() ? tooLarge.get() : extracted;
  }

  private Optional<FailedSubtitleTrack> tooLarge(GatedTrack track, String document) {
    var length = document.getBytes(UTF_8).length;
    if (length <= documentLengthLimit) {
      return Optional.empty();
    }

    return Optional.of(
        track.failed(
            SubtitleTrackFailureReason.DOCUMENT_TOO_LARGE,
            "a document holds " + length + " bytes, over the limit of " + documentLengthLimit));
  }

  private static ExtractedSubtitleTrack.ExtractedSubtitleTrackBuilder extracted(
      DeliveredWebVtt webVtt) {
    return ExtractedSubtitleTrack.builder()
        .webVttDocument(webVtt.document())
        .originalDocument(Optional.empty())
        .cueCount(webVtt.cueCount());
  }

  /**
   * A SubRip or ASS document prepared for FFmpeg's conversion to WebVTT.
   *
   * @param cueCount the cues of the prepared document, each of which the conversion delivers as one
   *     cue at most
   * @param drawingCount the ASS dialogues removed because a drawing was all they showed
   */
  private record ConvertibleDocument(
      OriginalSubtitleDocument original, String conversionInput, int cueCount, int drawingCount) {

    static ConvertibleDocument subRip(byte[] document, Charset codePage) {
      var repaired = CharacterSetRepair.subRip(document, codePage);
      var prepared = SubRipForWebVtt.from(repaired);
      return new ConvertibleDocument(
          new OriginalSubtitleDocument(OriginalSubtitleFormat.SUBRIP, repaired),
          prepared.document(),
          prepared.cueCount(),
          0);
    }

    static ConvertibleDocument ass(byte[] document, Charset codePage) {
      var repaired = CharacterSetRepair.ass(document, codePage);
      var prepared = AssForWebVtt.from(repaired);
      var drawings = prepared.drawingDialogueCount();
      return new ConvertibleDocument(
          new OriginalSubtitleDocument(OriginalSubtitleFormat.ASS, repaired),
          prepared.document(),
          prepared.dialogueCount() - drawings,
          drawings);
    }
  }
}
