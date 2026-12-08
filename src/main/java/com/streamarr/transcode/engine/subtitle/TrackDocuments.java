package com.streamarr.transcode.engine.subtitle;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.streamarr.transcode.engine.subtitle.OriginalSubtitleDocument.OriginalSubtitleFormat;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.Collectors;
import lombok.NonNull;

/**
 * Delivers each track of a carrier as a WebVTT document, with its original document and the source
 * lines that the WebVTT document lacks (streamarr/streamarr-server#60).
 */
final class TrackDocuments {

  private final ExtractionProcesses processes;
  private final SubtitleCommands commands;
  private final long documentLengthLimit;

  TrackDocuments(
      @NonNull ExtractionProcesses processes,
      @NonNull SubtitleCommands commands,
      @NonNull OptionalLong documentLengthLimit) {
    this.processes = processes;
    this.commands = commands;
    this.documentLengthLimit = documentLengthLimit.orElse(Long.MAX_VALUE);
  }

  void deliverEach(@NonNull PassCarrier carrier, @NonNull TrackResults results)
      throws InterruptedException {
    for (var carrierStream = 0; carrierStream < carrier.tracks().size(); carrierStream++) {
      var track = carrier.tracks().get(carrierStream);
      results.settle(track, delivered(carrier, carrierStream));
    }
  }

  private SubtitleTrackResult delivered(PassCarrier carrier, int carrierStream)
      throws InterruptedException {
    var track = carrier.tracks().get(carrierStream);
    var run = run(commands.document(carrierStream, track.codec()), carrier.carrier());
    var failure = failure(track, run);
    if (failure.isPresent()) {
      return failure.get();
    }

    var document = run.outputBytes();
    var codePage = CodePages.forLanguage(track.request().language());
    return switch (track.codec()) {
      case SUBRIP -> converted(track, ConvertibleDocument.subRip(document, codePage));
      case ASS -> converted(track, ConvertibleDocument.ass(document, codePage));
      case WEBVTT -> copied(track, document, 0);
      case MOV_TEXT -> copied(track, document, carrier.errors().decodeErrors(track.streamIndex()));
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
    var lostCues = source.cueCount() - webVtt.cueCount() - webVtt.zeroDurationCueCount();
    var lostLines =
        lostLines(
            Map.of(
                SubtitleLineLoss.ASS_DRAWING,
                source.drawingCount(),
                SubtitleLineLoss.OTHER,
                lostCues));
    return withinLimit(
        track,
        extracted(track, webVtt)
            .originalDocument(Optional.of(source.original()))
            .lostLines(lostLines)
            .build());
  }

  private SubtitleTrackResult copied(GatedTrack track, byte[] document, int rejectedCues) {
    var webVtt = DeliveredWebVtt.from(document, track.request().rightToLeft());
    var lostLines =
        lostLines(
            Map.of(
                SubtitleLineLoss.NOT_UTF8,
                rejectedCues,
                SubtitleLineLoss.OTHER,
                webVtt.unreadableCueCount()));
    return withinLimit(track, extracted(track, webVtt).lostLines(lostLines).build());
  }

  private ProcessOutcome run(List<String> command, ByteBuffer input) throws InterruptedException {
    return processes.run(
        ProcessRun.builder()
            .command(command)
            .input(input)
            .outputLimit(saturatingDouble(documentLengthLimit))
            .errorLines(_ -> {})
            .build());
  }

  private Optional<FailedSubtitleTrack> failure(GatedTrack track, ProcessOutcome run) {
    if (run.outputExceeded()) {
      return Optional.of(
          track.failed(
              SubtitleTrackFailureReason.DOCUMENT_TOO_LARGE,
              "FFmpeg wrote more than twice the limit of " + documentLengthLimit + " bytes"));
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
      GatedTrack track, DeliveredWebVtt webVtt) {
    return ExtractedSubtitleTrack.builder()
        .trackNumber(track.request().trackNumber())
        .webVttDocument(webVtt.document())
        .originalDocument(Optional.empty())
        .cueCount(webVtt.cueCount());
  }

  private static Map<SubtitleLineLoss, Integer> lostLines(Map<SubtitleLineLoss, Integer> counts) {
    return counts.entrySet().stream()
        .filter(count -> count.getValue() > 0)
        .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  private static long saturatingDouble(long limit) {
    return limit > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : limit * 2;
  }

  /**
   * A SubRip or ASS document prepared for FFmpeg's conversion to WebVTT.
   *
   * @param cueCount the cues that the conversion should deliver
   * @param drawingCount the ASS dialogues removed because a drawing was all they showed
   */
  private record ConvertibleDocument(
      OriginalSubtitleDocument original, String conversionInput, int cueCount, int drawingCount) {

    static ConvertibleDocument subRip(byte[] document, Charset codePage) {
      var repaired = CharacterSetRepair.subRip(document, codePage);
      var original =
          new OriginalSubtitleDocument(OriginalSubtitleFormat.SUBRIP, repaired.document());
      return new ConvertibleDocument(original, repaired.document(), repaired.cueCount(), 0);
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
