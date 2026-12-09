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
 * subtitle file's track from its file's own document run. A PGS track's SUP document is delivered
 * as FFmpeg writes it, never read as text.
 */
final class TrackDocuments {

  private final ExtractionProcesses processes;
  private final SubtitleCommands commands;
  private final FileProbe probe;
  private final SubtitleExtractionLimits limits;
  private final long documentLengthLimit;
  private final long textOutputLimit;

  TrackDocuments(
      @NonNull ExtractionProcesses processes,
      @NonNull SubtitleCommands commands,
      @NonNull SubtitleExtractionLimits limits) {
    this.processes = processes;
    this.commands = commands;
    this.probe = new FileProbe(processes, commands);
    this.limits = limits;
    this.documentLengthLimit = limits.documentLengthLimit().orElse(Long.MAX_VALUE);
    this.textOutputLimit = OutputLimit.forDocuments(List.of(limits.documentLengthLimit()));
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
    var outputLimit = outputLimitOf(track.codec());
    var errors = new PassErrors(List.of(track.streamIndex()));
    var run =
        processes.run(
            ProcessRun.builder()
                .command(commands.subtitleFileDocument(file, track.streamIndex(), track.codec()))
                .input(ByteBuffer.allocate(0))
                .outputLimit(outputLimit)
                .errorLines(errors::read)
                .build());
    var failure = failure(run, outputLimit);
    if (failure.isPresent()) {
      return failure.get();
    }

    return deliveredFrom(track, run.outputBytes(), errors.decodeErrors(track.streamIndex()));
  }

  /**
   * Delivers the captions that a video stream carries, on media time; captions without a cue are
   * delivered as FFmpeg writes them, with no read of their first frame.
   */
  SubtitleTrackResult deliverCaptions(@NonNull CaptionRead read, boolean rightToLeft)
      throws InterruptedException {
    var run = run(commands.captions(read.media(), read.videoStreamIndex()), ByteBuffer.allocate(0));
    var failure = failure(run, run.mediaFailureReason(), textOutputLimit);
    if (failure.isPresent()) {
      return failure.get();
    }

    var document = run.outputBytes();
    if (DeliveredWebVtt.from(document, rightToLeft).cueCount() == 0) {
      return copied(document, rightToLeft, 0);
    }

    return switch (probe.firstCaptionFrame(read.media(), read.videoStreamIndex())) {
      case FileProbe.Frame(var firstFrameMicros) ->
          copied(
              CaptionCues.retimed(document, firstFrameMicros, read.mediaStartMicros()),
              rightToLeft,
              0);
      case FileProbe.Failure(var reason, var diagnostic) ->
          new FailedSubtitleTrack(reason, diagnostic);
    };
  }

  private SubtitleTrackResult delivered(PassCarrier carrier, int carrierStream)
      throws InterruptedException {
    var track = carrier.tracks().get(carrierStream);
    var outputLimit = outputLimitOf(track.codec());
    var run = run(commands.document(carrierStream, track.codec()), carrier.carrier(), outputLimit);
    var failure = failure(run, outputLimit);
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
      case WEBVTT -> copied(document, track.request().rightToLeft(), 0);
      case MOV_TEXT -> copied(document, track.request().rightToLeft(), decodeErrors);
      case PGS -> pgsTrack(document, limits.documentLengthLimitOf(track.codec()));
    };
  }

  private SubtitleTrackResult pgsTrack(byte[] document, OptionalLong limit) {
    if (limit.isPresent() && document.length > limit.getAsLong()) {
      return new FailedSubtitleTrack(
          SubtitleTrackFailureReason.DOCUMENT_TOO_LARGE,
          "a document holds " + document.length + " bytes, over the limit of " + limit.getAsLong());
    }

    return new ExtractedPgsTrack(ByteBuffer.wrap(document));
  }

  private SubtitleTrackResult converted(GatedTrack track, ConvertibleDocument source)
      throws InterruptedException {
    var tooLarge = tooLarge(source.original().text());
    if (tooLarge.isPresent()) {
      return tooLarge.get();
    }

    var input = ByteBuffer.wrap(source.conversionInput().getBytes(UTF_8));
    var conversion = run(commands.conversion(track.codec()), input);
    var failure = failure(conversion, textOutputLimit);
    if (failure.isPresent()) {
      return failure.get();
    }

    var webVtt = DeliveredWebVtt.from(conversion.outputBytes(), track.request().rightToLeft());
    return withinLimit(
        extracted(webVtt)
            .originalDocument(Optional.of(source.original()))
            .lostNotUtf8LineCount(0)
            .lostAssDrawingLineCount(source.drawingCount())
            .lostOtherLineCount(
                source.cueCount() - webVtt.cueCount() - webVtt.zeroDurationCueCount())
            .build());
  }

  private SubtitleTrackResult copied(byte[] document, boolean rightToLeft, int rejectedCues) {
    var webVtt = DeliveredWebVtt.from(document, rightToLeft);
    return withinLimit(
        extracted(webVtt)
            .lostNotUtf8LineCount(rejectedCues)
            .lostAssDrawingLineCount(0)
            .lostOtherLineCount(webVtt.unreadableCueCount())
            .build());
  }

  private ProcessOutcome run(List<String> command, ByteBuffer input) throws InterruptedException {
    return run(command, input, textOutputLimit);
  }

  private ProcessOutcome run(List<String> command, ByteBuffer input, long outputLimit)
      throws InterruptedException {
    return processes.run(
        ProcessRun.builder()
            .command(command)
            .input(input)
            .outputLimit(outputLimit)
            .errorLines(_ -> {})
            .build());
  }

  private long outputLimitOf(SubtitleCodec codec) {
    return OutputLimit.forDocuments(List.of(limits.documentLengthLimitOf(codec)));
  }

  private Optional<FailedSubtitleTrack> failure(ProcessOutcome run, long outputLimit) {
    return failure(run, SubtitleTrackFailureReason.EXTRACTION_FAILED, outputLimit);
  }

  private Optional<FailedSubtitleTrack> failure(
      ProcessOutcome run, SubtitleTrackFailureReason exitReason, long outputLimit) {
    if (run.outputExceeded()) {
      return Optional.of(
          new FailedSubtitleTrack(
              SubtitleTrackFailureReason.DOCUMENT_TOO_LARGE,
              "FFmpeg wrote more than " + outputLimit + " bytes"));
    }

    if (run.exitCode() != 0) {
      return Optional.of(new FailedSubtitleTrack(exitReason, run.diagnostic()));
    }

    return Optional.empty();
  }

  private SubtitleTrackResult withinLimit(ExtractedSubtitleTrack extracted) {
    var tooLarge = tooLarge(extracted.webVttDocument());
    return tooLarge.isPresent() ? tooLarge.get() : extracted;
  }

  private Optional<FailedSubtitleTrack> tooLarge(String document) {
    var length = document.getBytes(UTF_8).length;
    if (length <= documentLengthLimit) {
      return Optional.empty();
    }

    return Optional.of(
        new FailedSubtitleTrack(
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
