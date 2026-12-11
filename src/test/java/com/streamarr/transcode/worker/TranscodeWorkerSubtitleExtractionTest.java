package com.streamarr.transcode.worker;

import static build.buf.gen.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_ASS;
import static build.buf.gen.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_PGS;
import static build.buf.gen.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_SUBRIP;
import static build.buf.gen.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_WEBVTT;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.sourceBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.captionTrack;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.extractionRequestBuilder;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.fileTrack;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.startExtraction;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.streamTrack;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.subtitleExtractor;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.subtitleLimits;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import build.buf.gen.streamarr.transcode.v1.ExtractedSubtitleTrack;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionAttemptReportMetadata;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionAttemptResult;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionFailure;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionRequest;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionTrack;
import build.buf.gen.streamarr.transcode.v1.SubtitleFont;
import build.buf.gen.streamarr.transcode.v1.SubtitleFontFailure;
import build.buf.gen.streamarr.transcode.v1.SubtitleTrackFailure;
import build.buf.gen.streamarr.transcode.v1.SubtitleTrackResult;
import build.buf.gen.streamarr.transcode.v1.SubtitleTrackResults;
import build.buf.gen.streamarr.transcode.v1.VideoStreamCaptions;
import build.buf.gen.streamarr.transcode.v1.WorkerIdentity;
import build.buf.gen.streamarr.transcode.v1.WorkerSessionAccepted;
import com.google.protobuf.ByteString;
import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools;
import com.streamarr.transcode.worker.support.ReceivedSubtitleReport;
import com.streamarr.transcode.worker.support.ReceivedSubtitleReport.Document;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Transcode Worker Subtitle Extraction Tests")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class TranscodeWorkerSubtitleExtractionTest {

  private static final Charset WINDOWS_1251 = Charset.forName("windows-1251");

  private static final int ASS = 1;
  private static final int SUBRIP = 2;
  private static final int WEBVTT = 3;
  private static final int MOV_TEXT = 4;
  private static final int PGS = 5;
  private static final int MICRODVD = 6;
  private static final int MISSING = 42;
  private static final int TRUETYPE = 2;
  private static final int OPENTYPE = 3;

  // A scripted probe, so one media file holds a stream of each codec that the tests tell apart.
  private static final String STREAMS =
      """
      {"streams": [
        {"index": 0, "codec_name": "h264", "codec_type": "video"},
        {"index": 1, "codec_name": "ass", "codec_type": "subtitle"},
        {"index": 2, "codec_name": "subrip", "codec_type": "subtitle"},
        {"index": 3, "codec_name": "webvtt", "codec_type": "subtitle"},
        {"index": 4, "codec_name": "mov_text", "codec_type": "subtitle"},
        {"index": 5, "codec_name": "hdmv_pgs_subtitle", "codec_type": "subtitle"},
        {"index": 6, "codec_name": "microdvd", "codec_type": "subtitle"}
      ]}
      """;

  // The fonts' lengths are the attachments' own; their bytes need not be a font.
  private static final String FONT_STREAMS =
      """
      {"streams": [
        {"index": 0, "codec_name": "h264", "codec_type": "video"},
        {"index": 1, "codec_name": "ass", "codec_type": "subtitle"},
        {"index": 2, "codec_type": "attachment", "extradata_size": 3000,
         "tags": {"filename": "Synthetic.ttf", "mimetype": "font/ttf"}},
        {"index": 3, "codec_type": "attachment", "extradata_size": 1028,
         "tags": {"filename": "Fallback.otf", "mimetype": "application/vnd.ms-opentype"}}
      ]}
      """;

  private static final String CAPTIONED_STREAMS =
      """
      {"streams": [{"index": 0, "codec_name": "mpeg2video", "codec_type": "video"}],
       "format": {"start_time": "0.000000"}}
      """;

  private static final String SUBTITLE_FILE_STREAMS =
      """
      {"streams": [{"index": 0, "codec_name": "subrip", "codec_type": "subtitle"}]}
      """;

  private static final String SUBRIP_DOCUMENT =
      """
      1
      00:00:01,000 --> 00:00:02,000
      Tom & Jerry

      2
      00:00:03,000 --> 00:00:04,000
      Bye

      """;

  private static final String CONVERTED_SUBRIP =
      """
      WEBVTT

      00:01.000 --> 00:02.000
      Tom & Jerry

      00:03.000 --> 00:04.000
      Bye

      """;

  private static final String DELIVERED_SUBRIP =
      """
      WEBVTT

      00:01.000 --> 00:02.000
      Tom &amp; Jerry

      00:03.000 --> 00:04.000
      Bye
      """;

  private static final String WEBVTT_DOCUMENT =
      "WEBVTT\n\n00:01.000 --> 00:02.000\nA <b>bold</b> & C\n\n";
  private static final String DELIVERED_WEBVTT =
      "WEBVTT\n\n00:01.000 --> 00:02.000\nA <b>bold</b> &amp; C\n";

  private static final String ASS_DOCUMENT =
      """
      [Script Info]
      ScriptType: v4.00+

      [Events]
      Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
      Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hello
      """;
  private static final String ONE_CUE = "WEBVTT\n\n00:01.000 --> 00:02.000\nHello\n\n";

  private static final byte[] OPENTYPE_BYTES = bytes(1028, 0x4F);
  private static final byte[] SUP_DOCUMENT = bytes(2500, 0xB7);

  @TempDir Path root;

  private final ScriptedWorkerRuntime runtime = ScriptedWorkerRuntime.accepting(subtitleLimits());
  private final SubtitleLostLines lostLines = new SubtitleLostLines();
  private final MeterRegistry meters = new SimpleMeterRegistry();

  @BeforeEach
  void setUp() throws IOException {
    Files.createFile(root.resolve("movie.mkv"));
    lostLines.bindTo(meters);
  }

  @Test
  @DisplayName(
      "Should report each track's WebVTT document, its original document and its result in one"
          + " report call when the extraction succeeds")
  void shouldReportEachTracksDocumentsAndItsResultInOneReportCallWhenTheExtractionSucceeds()
      throws Exception {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SUBRIP, utf8(SUBRIP_DOCUMENT))
            .conversion(SUBRIP, CONVERTED_SUBRIP)
            .document(WEBVTT, utf8(WEBVTT_DOCUMENT));
    var request =
        extractionRequestBuilder().addTracks(streamTrack(SUBRIP)).addTracks(streamTrack(WEBVTT));

    var report = extract(tools.launcher(), request);

    assertThat(report.documents())
        .extracting(
            document -> document.header().getTrackIndex(),
            document -> document.header().getFormat(),
            Document::text)
        .containsExactly(
            tuple(0, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, DELIVERED_SUBRIP),
            tuple(0, SUBTITLE_DOCUMENT_FORMAT_SUBRIP, SUBRIP_DOCUMENT),
            tuple(1, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, DELIVERED_WEBVTT));
    assertThat(report.fonts()).isEmpty();
    assertThat(report.result()).isEqualTo(tracks(extracted(2), extracted(1)));
  }

  @Test
  @DisplayName(
      "Should name the worker session, the worker and the attempt in the report call's metadata"
          + " when the extraction ends")
  void shouldNameTheSessionTheWorkerAndTheAttemptInTheReportCallsMetadataWhenTheExtractionEnds()
      throws Exception {
    var tools = new ScriptedSubtitleTools().probing(STREAMS).document(WEBVTT, utf8(ONE_CUE));
    var request = extractionRequestBuilder().addTracks(streamTrack(WEBVTT));

    try (var worker = worker(tools.launcher(), runtime)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.deliver(startExtraction(connection.registration().getWorker(), request));

      var report = connection.awaitSubtitleReport();

      assertThat(report.metadata())
          .isEqualTo(
              SubtitleExtractionAttemptReportMetadata.newBuilder()
                  .setWorkerSessionId(connection.workerSessionId())
                  .setWorker(connection.registration().getWorker())
                  .setSubtitleExtractionAttemptId(request.getSubtitleExtractionAttemptId())
                  .build());
      assertThat(connection.subtitleReportCalls()).hasSize(1);
    }
  }

  @Test
  @DisplayName("Should open the report call with the upload deadline when the extraction ends")
  void shouldOpenTheReportCallWithTheUploadDeadlineWhenTheExtractionEnds() throws Exception {
    var tools = new ScriptedSubtitleTools().probing(STREAMS).document(WEBVTT, utf8(ONE_CUE));
    var configuration =
        workerConfigurationBuilder()
            .availableSlots(2)
            .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, root))
            .uploadDeadline(Duration.ofMinutes(5))
            .build();

    try (var worker =
        workerBuilder(root)
            .configuration(configuration)
            .subtitleExtractor(subtitleExtractor(tools.launcher()))
            .runtime(runtime)
            .build()) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.deliver(
          startExtraction(
              connection.registration().getWorker(),
              extractionRequestBuilder().addTracks(streamTrack(WEBVTT))));

      var call = connection.awaitSubtitleReportCalls(1).getFirst();

      assertThat(call.deadline())
          .hasValueSatisfying(
              deadline ->
                  assertThat(deadline.timeRemaining(TimeUnit.SECONDS)).isBetween(4 * 60L, 5 * 60L));
    }
  }

  @Test
  @DisplayName(
      "Should report and count each track's lost lines under their reason when the extraction loses"
          + " lines")
  void shouldReportAndCountEachTracksLostLinesUnderTheirReasonWhenTheExtractionLosesLines()
      throws Exception {
    // FFmpeg names the mov_text stream by its index in the media file.
    var decodingError =
        "[sist#0:4/mov_text @ 0xaaaab48e0a10] [dec:mov_text @ 0xaaaab48e0f20] Error decoding"
            + " subtitles: Invalid data found when processing input\n";
    var drawing =
        ASS_DOCUMENT
            + "Dialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,{\\p1}m 0 0 l 10 0 10 10{\\p0}\n";
    var threeCues = SUBRIP_DOCUMENT + "3\n00:00:05,000 --> 00:00:06,000\nLost\n\n";
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .passWritingErrors(decodingError.repeat(3))
            .document(MOV_TEXT, utf8(ONE_CUE))
            .document(ASS, utf8(drawing))
            .conversion(ASS, ONE_CUE)
            .document(SUBRIP, utf8(threeCues))
            .conversion(SUBRIP, ONE_CUE);
    var request =
        extractionRequestBuilder()
            .addTracks(streamTrack(MOV_TEXT))
            .addTracks(streamTrack(ASS))
            .addTracks(streamTrack(SUBRIP));

    var report = extract(tools.launcher(), request);

    assertThat(report.result())
        .isEqualTo(
            tracks(
                lost(lines -> lines.setCueCount(1).setLostNotUtf8LineCount(3)),
                lost(lines -> lines.setCueCount(1).setLostAssDrawingLineCount(1)),
                lost(lines -> lines.setCueCount(1).setLostOtherLineCount(2))));
    assertThat(meters.get("streamarr.worker.subtitle_lost_lines").functionCounters())
        .extracting(counter -> counter.getId().getTag("reason"), FunctionCounter::count)
        .containsExactlyInAnyOrder(
            tuple("not_utf8", 3.0), tuple("ass_drawing", 1.0), tuple("other", 2.0));
  }

  @Test
  @DisplayName("Should send no header for a track's original document when that document is empty")
  void shouldSendNoHeaderForATracksOriginalDocumentWhenThatDocumentIsEmpty() throws Exception {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SUBRIP, new byte[0])
            .conversion(SUBRIP, "WEBVTT\n\n");

    var report =
        extract(tools.launcher(), extractionRequestBuilder().addTracks(streamTrack(SUBRIP)));

    assertThat(report.documents())
        .extracting(document -> document.header().getFormat())
        .containsExactly(SUBTITLE_DOCUMENT_FORMAT_WEBVTT);
    assertThat(report.result()).isEqualTo(tracks(extracted(0)));
  }

  @Test
  @DisplayName(
      "Should report each failed track without a document, by its position, when some tracks"
          + " cannot be extracted")
  void shouldReportEachFailedTrackWithoutADocumentByItsPositionWhenSomeTracksCannotBeExtracted()
      throws Exception {
    var subtitleFile = Files.createFile(root.resolve("movie.en.srt")).toRealPath();
    // ffprobe writes no stream list for the subtitle file.
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .probing(subtitleFile, "{}")
            .document(WEBVTT, utf8(ONE_CUE));
    var request =
        extractionRequestBuilder()
            .addTracks(streamTrack(PGS))
            .addTracks(streamTrack(MISSING))
            .addTracks(streamTrack(MICRODVD))
            .addTracks(fileTrack("movie.en.srt"))
            .addTracks(streamTrack(WEBVTT));

    var report = extract(tools.launcher(), request);

    assertThat(report.documents())
        .extracting(document -> document.header().getTrackIndex())
        .containsExactly(4);
    assertThat(report.result())
        .isEqualTo(
            tracks(
                failed(SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC),
                failed(SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_NOT_A_SUBTITLE_STREAM),
                failed(SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_UNSUPPORTED_CODEC),
                failed(SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_EXTRACTION_FAILED),
                extracted(1)));
  }

  @ParameterizedTest(name = "a limit {0} bytes from the document's length")
  @CsvSource({"0, true", "-1, false"})
  @DisplayName(
      "Should fail a track as too large when its document is longer than the document length"
          + " limit that the server stated")
  void shouldFailATrackAsTooLargeWhenItsDocumentIsLongerThanTheStatedDocumentLengthLimit(
      int limitBeyondLength, boolean extracts) throws Exception {
    var limit = utf8(DELIVERED_WEBVTT).length + limitBeyondLength;
    var limited =
        ScriptedWorkerRuntime.accepting(
            subtitleLimits().setSubtitleDocumentLengthLimitBytes(limit));
    var tools =
        new ScriptedSubtitleTools().probing(STREAMS).document(WEBVTT, utf8(WEBVTT_DOCUMENT));

    var report =
        extract(
            limited, tools.launcher(), extractionRequestBuilder().addTracks(streamTrack(WEBVTT)));

    assertThat(report.documents()).hasSize(extracts ? 1 : 0);
    assertThat(report.result())
        .isEqualTo(
            tracks(
                extracts
                    ? extracted(1)
                    : failed(SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_DOCUMENT_TOO_LARGE)));
  }

  @Test
  @DisplayName(
      "Should fail each track as too large when the server states a data length limit of 0")
  void shouldFailEachTrackAsTooLargeWhenTheServerStatesADataLengthLimitOf0() throws Exception {
    var limited =
        ScriptedWorkerRuntime.accepting(subtitleLimits().setSubtitleReportDataLengthLimitBytes(0));
    var tools = new ScriptedSubtitleTools().probing(STREAMS).document(WEBVTT, utf8(ONE_CUE));

    var report =
        extract(
            limited, tools.launcher(), extractionRequestBuilder().addTracks(streamTrack(WEBVTT)));

    assertThat(report.documents()).isEmpty();
    assertThat(report.result())
        .isEqualTo(tracks(failed(SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_DOCUMENT_TOO_LARGE)));
  }

  // A message over 131,072 encoded bytes ends the call, so no chunk exceeds 64 KiB.
  @ParameterizedTest(name = "a stated limit of {0} bytes")
  @CsvSource({"1000, 1000", "200000, 65536"})
  @DisplayName(
      "Should send a document in chunks of the data length limit that the server stated, and of"
          + " at most 64 KiB, when the document is longer than one chunk")
  void shouldSendADocumentInChunksOfTheStatedDataLengthLimitWhenItIsLongerThanOneChunk(
      int dataLengthLimit, int largestChunk) throws Exception {
    var limited =
        ScriptedWorkerRuntime.accepting(
            subtitleLimits().setSubtitleReportDataLengthLimitBytes(dataLengthLimit));
    var cueCount = 4000;
    var tools =
        new ScriptedSubtitleTools().probing(STREAMS).document(WEBVTT, utf8(webVttOf(cueCount)));

    var call =
        reportCallOf(
            limited, tools.launcher(), extractionRequestBuilder().addTracks(streamTrack(WEBVTT)));

    var document = call.report().documents().getFirst();
    assertThat(document.content().size()).isGreaterThan(2 * 65_536);
    assertThat(cueTextsOf(document.text()))
        .containsExactlyElementsOf(
            IntStream.range(0, cueCount).mapToObj(cue -> "Line " + cue).toList());
    assertThat(call.dataMessageLengths())
        .allSatisfy(length -> assertThat(length).isBetween(1, largestChunk))
        .contains(largestChunk);
  }

  @Test
  @DisplayName(
      "Should report each font attachment within the font limits that the server stated when an"
          + " ASS track is extracted")
  void shouldReportEachFontAttachmentWithinTheStatedFontLimitsWhenAnAssTrackIsExtracted()
      throws Exception {
    // The TrueType font is longer than the length limit, its name than the name limit, and the
    // OpenType font's media type than the media type limit.
    var limited =
        ScriptedWorkerRuntime.accepting(
            subtitleLimits()
                .setSubtitleFontLengthLimitBytes(2000)
                .setSubtitleFontFileNameLengthLimitBytes(12)
                .setSubtitleFontMediaTypeLengthLimitBytes(8));
    var tools =
        new ScriptedSubtitleTools()
            .probing(FONT_STREAMS)
            .document(ASS, utf8(ASS_DOCUMENT))
            .conversion(ASS, ONE_CUE)
            .font(OPENTYPE, OPENTYPE_BYTES);

    var report =
        extract(limited, tools.launcher(), extractionRequestBuilder().addTracks(streamTrack(ASS)));

    assertThat(report.documents())
        .extracting(document -> document.header().getFormat())
        .containsExactly(SUBTITLE_DOCUMENT_FORMAT_WEBVTT, SUBTITLE_DOCUMENT_FORMAT_ASS);
    assertThat(report.fonts())
        .containsExactly(
            new ReceivedSubtitleReport.Font(
                SubtitleFont.newBuilder()
                    .setStreamIndex(TRUETYPE)
                    .setMediaType("font/ttf")
                    .setFailure(SubtitleFontFailure.SUBTITLE_FONT_FAILURE_TOO_LARGE)
                    .build(),
                ByteString.EMPTY),
            new ReceivedSubtitleReport.Font(
                SubtitleFont.newBuilder()
                    .setStreamIndex(OPENTYPE)
                    .setFileName("Fallback.otf")
                    .setContentLengthBytes(OPENTYPE_BYTES.length)
                    .build(),
                ByteString.copyFrom(OPENTYPE_BYTES)));
  }

  @Test
  @DisplayName("Should fail a font as unreadable when FFmpeg writes no byte of its attachment")
  void shouldFailAFontAsUnreadableWhenFfmpegWritesNoByteOfItsAttachment() throws Exception {
    var tools =
        new ScriptedSubtitleTools()
            .probing(FONT_STREAMS)
            .document(ASS, utf8(ASS_DOCUMENT))
            .conversion(ASS, ONE_CUE)
            .font(TRUETYPE, new byte[0])
            .font(OPENTYPE, OPENTYPE_BYTES);

    var report = extract(tools.launcher(), extractionRequestBuilder().addTracks(streamTrack(ASS)));

    assertThat(report.fonts())
        .first()
        .isEqualTo(
            new ReceivedSubtitleReport.Font(
                SubtitleFont.newBuilder()
                    .setStreamIndex(TRUETYPE)
                    .setFileName("Synthetic.ttf")
                    .setMediaType("font/ttf")
                    .setFailure(SubtitleFontFailure.SUBTITLE_FONT_FAILURE_UNREADABLE)
                    .build(),
                ByteString.EMPTY));
  }

  @Test
  @DisplayName(
      "Should report each font attachment beside the ASS track's failure when its document is"
          + " longer than the document length limit that the server stated")
  void shouldReportEachFontBesideTheAssTracksFailureWhenItsDocumentIsLongerThanTheStatedLimit()
      throws Exception {
    var limited =
        ScriptedWorkerRuntime.accepting(
            subtitleLimits().setSubtitleDocumentLengthLimitBytes(utf8(ASS_DOCUMENT).length - 1L));
    var tools =
        new ScriptedSubtitleTools()
            .probing(FONT_STREAMS)
            .document(ASS, utf8(ASS_DOCUMENT))
            .font(TRUETYPE, bytes(3000, 0x54))
            .font(OPENTYPE, OPENTYPE_BYTES);

    var report =
        extract(limited, tools.launcher(), extractionRequestBuilder().addTracks(streamTrack(ASS)));

    assertThat(report.result())
        .isEqualTo(tracks(failed(SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_DOCUMENT_TOO_LARGE)));
    assertThat(report.documents()).isEmpty();
    assertThat(report.fonts())
        .extracting(font -> font.header().getStreamIndex(), font -> font.content().size())
        .containsExactly(tuple(TRUETYPE, 3000), tuple(OPENTYPE, OPENTYPE_BYTES.length));
  }

  // The contract states both limits as unsigned 64-bit counts.
  @ParameterizedTest(name = "a stated limit of {0}")
  @MethodSource("limitsAboveTheLargestSignedLength")
  @DisplayName(
      "Should deliver each document and font when the server states length limits above the"
          + " largest signed length")
  void shouldDeliverEachDocumentAndFontWhenTheServerStatesLengthLimitsAboveTheLargestSignedLength(
      long unsignedLimit) throws Exception {
    var unbounded =
        ScriptedWorkerRuntime.accepting(
            subtitleLimits()
                .setSubtitleDocumentLengthLimitBytes(unsignedLimit)
                .setSubtitleFontLengthLimitBytes(unsignedLimit));
    var tools =
        new ScriptedSubtitleTools()
            .probing(FONT_STREAMS)
            .document(ASS, utf8(ASS_DOCUMENT))
            .conversion(ASS, ONE_CUE)
            .font(TRUETYPE, bytes(3000, 0x54))
            .font(OPENTYPE, OPENTYPE_BYTES);

    var report =
        extract(
            unbounded, tools.launcher(), extractionRequestBuilder().addTracks(streamTrack(ASS)));

    assertThat(report.result()).isEqualTo(tracks(extracted(1)));
    assertThat(report.documents())
        .extracting(document -> document.header().getFormat())
        .containsExactly(SUBTITLE_DOCUMENT_FORMAT_WEBVTT, SUBTITLE_DOCUMENT_FORMAT_ASS);
    assertThat(report.fonts())
        .extracting(font -> font.header().getStreamIndex(), font -> font.content().size())
        .containsExactly(tuple(TRUETYPE, 3000), tuple(OPENTYPE, OPENTYPE_BYTES.length));
  }

  static Stream<Named<Long>> limitsAboveTheLargestSignedLength() {
    return Stream.of(Named.of("2^63 bytes", Long.MIN_VALUE), Named.of("2^64 - 1 bytes", -1L));
  }

  @Test
  @DisplayName(
      "Should extract a subtitle file under the source root when a track names one beside the"
          + " media file")
  void shouldExtractASubtitleFileUnderTheSourceRootWhenATrackNamesOneBesideTheMediaFile()
      throws Exception {
    var subtitleFile = Files.createFile(root.resolve("movie.en.srt")).toRealPath();
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .probing(subtitleFile, SUBTITLE_FILE_STREAMS)
            .fileDocument(subtitleFile, utf8(SUBRIP_DOCUMENT))
            .fileConversion(subtitleFile, CONVERTED_SUBRIP);

    var report =
        extract(tools.launcher(), extractionRequestBuilder().addTracks(fileTrack("movie.en.srt")));

    assertThat(report.documents())
        .extracting(document -> document.header().getFormat(), Document::text)
        .containsExactly(
            tuple(SUBTITLE_DOCUMENT_FORMAT_WEBVTT, DELIVERED_SUBRIP),
            tuple(SUBTITLE_DOCUMENT_FORMAT_SUBRIP, SUBRIP_DOCUMENT));
    assertThat(report.result()).isEqualTo(tracks(extracted(2)));
  }

  @Test
  @DisplayName(
      "Should extract the captions that a video stream carries when a version 2 request names them")
  void shouldExtractTheCaptionsThatAVideoStreamCarriesWhenAVersion2RequestNamesThem()
      throws Exception {
    var tools = new ScriptedSubtitleTools().probing(CAPTIONED_STREAMS).captions(0, ONE_CUE);

    var report =
        extract(
            tools.launcher(),
            extractionRequestBuilder().setSubtitleExtractionVersion(2).addTracks(captionTrack(0)));

    assertThat(report.documents())
        .extracting(document -> document.header().getFormat(), Document::text)
        .containsExactly(
            tuple(SUBTITLE_DOCUMENT_FORMAT_WEBVTT, "WEBVTT\n\n00:01.000 --> 00:02.000\nHello\n"));
    assertThat(report.result()).isEqualTo(tracks(extracted(1)));
  }

  @Test
  @DisplayName(
      "Should extract text tracks by version 1's rules when a version 2 request names no captions")
  void shouldExtractTextTracksByVersion1sRulesWhenAVersion2RequestNamesNoCaptions()
      throws Exception {
    var tools =
        new ScriptedSubtitleTools().probing(STREAMS).document(WEBVTT, utf8(WEBVTT_DOCUMENT));

    var report =
        extract(
            tools.launcher(),
            extractionRequestBuilder()
                .setSubtitleExtractionVersion(2)
                .addTracks(streamTrack(WEBVTT)));

    assertThat(report.documents()).extracting(Document::text).containsExactly(DELIVERED_WEBVTT);
    assertThat(report.result()).isEqualTo(tracks(extracted(1)));
  }

  @Test
  @DisplayName(
      "Should report a PGS track's SUP document and its result without cues when a version 3"
          + " request names it")
  void shouldReportAPgsTracksSupDocumentAndItsResultWithoutCuesWhenAVersion3RequestNamesIt()
      throws Exception {
    var limited =
        ScriptedWorkerRuntime.accepting(
            subtitleLimits().setSubtitleReportDataLengthLimitBytes(1000));
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(PGS, SUP_DOCUMENT)
            .document(WEBVTT, utf8(WEBVTT_DOCUMENT));
    var request = version3PgsRequest().addTracks(streamTrack(WEBVTT));

    var report = extract(limited, tools.launcher(), request);

    assertThat(report.documents())
        .extracting(
            document -> document.header().getTrackIndex(),
            document -> document.header().getFormat(),
            Document::content)
        .containsExactly(
            tuple(0, SUBTITLE_DOCUMENT_FORMAT_PGS, ByteString.copyFrom(SUP_DOCUMENT)),
            tuple(1, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, ByteString.copyFromUtf8(DELIVERED_WEBVTT)));
    assertThat(report.result()).isEqualTo(tracks(extracted(0), extracted(1)));
  }

  @ParameterizedTest(name = "version {0}")
  @ValueSource(ints = {1, 2})
  @DisplayName("Should fail a PGS track by its codec when a version 1 or 2 request names it")
  void shouldFailAPgsTrackByItsCodecWhenAVersion1Or2RequestNamesIt(int version) throws Exception {
    var tools = new ScriptedSubtitleTools().probing(STREAMS);
    var request =
        extractionRequestBuilder()
            .setSubtitleExtractionVersion(version)
            .addTracks(streamTrack(PGS));

    var report = extract(tools.launcher(), request);

    assertThat(report.documents()).isEmpty();
    assertThat(report.result())
        .isEqualTo(
            tracks(failed(SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC)));
  }

  // The server states a text document limit of 1 byte throughout, which no SUP document fits.
  @ParameterizedTest(name = "{0}")
  @MethodSource("pgsDocumentLimits")
  @DisplayName(
      "Should hold a PGS track to the PGS document length limit that the server stated when a"
          + " version 3 request names it")
  void shouldHoldAPgsTrackToThePgsDocumentLengthLimitThatTheServerStated(
      Consumer<WorkerSessionAccepted.Builder> pgsLimit, SubtitleTrackResult result)
      throws Exception {
    var accepted = subtitleLimits().setSubtitleDocumentLengthLimitBytes(1);
    pgsLimit.accept(accepted);
    var tools = new ScriptedSubtitleTools().probing(STREAMS).document(PGS, SUP_DOCUMENT);

    var report =
        extract(ScriptedWorkerRuntime.accepting(accepted), tools.launcher(), version3PgsRequest());

    assertThat(report.result()).isEqualTo(tracks(result));
  }

  static Stream<Arguments> pgsDocumentLimits() {
    var tooLarge = failed(SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_DOCUMENT_TOO_LARGE);
    return Stream.of(
        pgsDocumentLimit("no PGS limit", _ -> {}, extracted(0)),
        pgsDocumentLimit(
            "a PGS limit of the document's length",
            limits -> limits.setSubtitlePgsDocumentLengthLimitBytes(SUP_DOCUMENT.length),
            extracted(0)),
        pgsDocumentLimit(
            "a PGS limit a byte short of the document's length",
            limits -> limits.setSubtitlePgsDocumentLengthLimitBytes(SUP_DOCUMENT.length - 1L),
            tooLarge),
        pgsDocumentLimit(
            "a PGS limit of 2^64 - 1 bytes",
            limits -> limits.setSubtitlePgsDocumentLengthLimitBytes(-1L),
            extracted(0)),
        pgsDocumentLimit(
            "a data length limit of 0",
            limits -> limits.setSubtitleReportDataLengthLimitBytes(0),
            tooLarge));
  }

  private static Arguments pgsDocumentLimit(
      String name, Consumer<WorkerSessionAccepted.Builder> limit, SubtitleTrackResult result) {
    return Arguments.of(Named.of(name, limit), result);
  }

  @Test
  @DisplayName("Should send no document header for a PGS track when its SUP document is empty")
  void shouldSendNoDocumentHeaderForAPgsTrackWhenItsSupDocumentIsEmpty() throws Exception {
    var tools = new ScriptedSubtitleTools().probing(STREAMS).document(PGS, new byte[0]);

    var report = extract(tools.launcher(), version3PgsRequest());

    assertThat(report.documents()).isEmpty();
    assertThat(report.result()).isEqualTo(tracks(extracted(0)));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"missing.srt", "../movie.en.srt", "subtitles"})
  @DisplayName(
      "Should fail a subtitle file's track as unavailable when its key names no readable file under"
          + " the source root")
  void shouldFailASubtitleFilesTrackAsUnavailableWhenItsKeyNamesNoReadableFileUnderTheRoot(
      String relativeKey) throws Exception {
    Files.createDirectory(root.resolve("subtitles"));
    var tools = new ScriptedSubtitleTools().probing(STREAMS).document(WEBVTT, utf8(ONE_CUE));
    var request =
        extractionRequestBuilder().addTracks(fileTrack(relativeKey)).addTracks(streamTrack(WEBVTT));

    var report = extract(tools.launcher(), request);

    assertThat(report.result())
        .isEqualTo(
            tracks(
                failed(SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_SOURCE_UNAVAILABLE),
                extracted(1)));
  }

  @Test
  @DisplayName(
      "Should fail each media stream's track as unavailable, without running FFmpeg, when the media"
          + " file does not resolve")
  void shouldFailEachMediaStreamsTrackAsUnavailableWithoutRunningFfmpegWhenTheMediaFileIsMissing()
      throws Exception {
    var launcher = new ScriptedSubtitleTools().probing(STREAMS).launcher();
    var request =
        extractionRequestBuilder()
            .setSource(sourceBuilder().setRelativeKey("missing.mkv"))
            .addTracks(streamTrack(SUBRIP));

    var report = extract(launcher, request);

    assertThat(report.result())
        .isEqualTo(tracks(failed(SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_SOURCE_UNAVAILABLE)));
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName(
      "Should wrap each cue line in a right-to-left embedding when the request names the track"
          + " right to left")
  void shouldWrapEachCueLineInARightToLeftEmbeddingWhenTheRequestNamesTheTrackRightToLeft()
      throws Exception {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(WEBVTT, utf8("WEBVTT\n\n00:01.000 --> 00:02.000\nשלום\n\n"));

    var report =
        extract(
            tools.launcher(),
            extractionRequestBuilder().addTracks(streamTrack(WEBVTT).setRightToLeft(true)));

    assertThat(report.documents().getFirst().text())
        .isEqualTo("WEBVTT\n\n00:01.000 --> 00:02.000\n\u202bשלום\u202c\n");
  }

  @Test
  @DisplayName(
      "Should repair a cue from the code page of the track's language when the cue is not UTF-8")
  void shouldRepairACueFromTheCodePageOfTheTracksLanguageWhenTheCueIsNotUtf8() throws Exception {
    var source = "1\n00:00:01,000 --> 00:00:02,000\nПривет\n\n";
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SUBRIP, source.getBytes(WINDOWS_1251))
            .conversion(SUBRIP, "WEBVTT\n\n00:01.000 --> 00:02.000\nПривет\n\n");

    var report =
        extract(
            tools.launcher(),
            extractionRequestBuilder().addTracks(streamTrack(SUBRIP).setLanguage("ru")));

    assertThat(report.documents())
        .filteredOn(document -> document.header().getFormat() == SUBTITLE_DOCUMENT_FORMAT_SUBRIP)
        .extracting(Document::text)
        .containsExactly(source);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidRequests")
  @DisplayName(
      "Should refuse the attempt as an invalid request, without running FFmpeg, when the request"
          + " breaks a rule of the contract")
  void shouldRefuseTheAttemptAsAnInvalidRequestWithoutRunningFfmpegWhenTheRequestBreaksARule(
      Consumer<SubtitleExtractionRequest.Builder> breakRule) throws Exception {
    var launcher = new ScriptedSubtitleTools().launcher();
    var request = twoTrackRequest();
    breakRule.accept(request);

    var report = extract(launcher, request);

    assertRefused(report, SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_INVALID_REQUEST);
    assertThat(report.metadata().getSubtitleExtractionAttemptId())
        .isEqualTo(request.getSubtitleExtractionAttemptId());
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  static Stream<Named<Consumer<SubtitleExtractionRequest.Builder>>> invalidRequests() {
    return Stream.of(
        Named.of("version 0", request -> request.setSubtitleExtractionVersion(0)),
        Named.of(
            "no attempt id", SubtitleExtractionRequest.Builder::clearSubtitleExtractionAttemptId),
        Named.of(
            "a nil attempt id",
            request -> request.setSubtitleExtractionAttemptId(toProto(new UUID(0, 0)))),
        Named.of("no media file", SubtitleExtractionRequest.Builder::clearSource),
        Named.of("no track", SubtitleExtractionRequest.Builder::clearTracks),
        Named.of(
            "a track without a source",
            request -> request.addTracks(SubtitleExtractionTrack.newBuilder().setLanguage("en"))),
        Named.of(
            "two tracks of one stream",
            request -> request.addTracks(streamTrack(SUBRIP).setLanguage("en"))),
        Named.of(
            "two tracks of one subtitle file",
            request ->
                request
                    .addTracks(fileTrack("movie.en.srt"))
                    .addTracks(fileTrack("movie.en.srt").setRightToLeft(true))),
        Named.of(
            "a version 1 track of a video stream's captions",
            request -> request.addTracks(captionTrack(0))),
        Named.of(
            "a caption track that names no video stream",
            request ->
                request
                    .setSubtitleExtractionVersion(2)
                    .addTracks(
                        SubtitleExtractionTrack.newBuilder()
                            .setVideoStreamCaptions(VideoStreamCaptions.getDefaultInstance()))),
        Named.of(
            "two tracks of one video stream's captions",
            request ->
                request
                    .setSubtitleExtractionVersion(2)
                    .addTracks(captionTrack(0))
                    .addTracks(captionTrack(0).setLanguage("en"))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("requestsOfAnUnknownVersion")
  @DisplayName(
      "Should refuse the attempt as an unsupported version, without running FFmpeg, when the"
          + " request's version is unknown")
  void shouldRefuseTheAttemptAsAnUnsupportedVersionWithoutRunningFfmpegWhenTheVersionIsUnknown(
      Consumer<SubtitleExtractionRequest.Builder> unknownVersion) throws Exception {
    var launcher = new ScriptedSubtitleTools().launcher();
    var request = twoTrackRequest();
    unknownVersion.accept(request);

    var report = extract(launcher, request);

    assertRefused(
        report, SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_UNSUPPORTED_VERSION);
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  // A later version may change the rules of the request, so the version decides first.
  static Stream<Named<Consumer<SubtitleExtractionRequest.Builder>>> requestsOfAnUnknownVersion() {
    return Stream.of(
        Named.of("version 4", request -> request.setSubtitleExtractionVersion(4)),
        Named.of(
            "version 4 with no track",
            request -> request.setSubtitleExtractionVersion(4).clearTracks()));
  }

  @ParameterizedTest(name = "a limit of {0} and {1} track(s)")
  @MethodSource("trackCounts")
  @DisplayName(
      "Should hold the track limit that the server stated when a request lists several tracks")
  void shouldHoldTheTrackLimitThatTheServerStatedWhenARequestListsSeveralTracks(
      int trackLimit, int trackCount, SubtitleExtractionAttemptResult result) throws Exception {
    var limited =
        ScriptedWorkerRuntime.accepting(
            subtitleLimits().setSubtitleExtractionTrackLimit(trackLimit));
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SUBRIP, utf8(SUBRIP_DOCUMENT))
            .conversion(SUBRIP, CONVERTED_SUBRIP)
            .document(WEBVTT, utf8(WEBVTT_DOCUMENT));
    var request = extractionRequestBuilder();
    Stream.of(SUBRIP, WEBVTT, PGS)
        .limit(trackCount)
        .forEach(streamIndex -> request.addTracks(streamTrack(streamIndex)));

    var report = extract(limited, tools.launcher(), request);

    assertThat(report.result()).isEqualTo(result);
  }

  static Stream<Arguments> trackCounts() {
    var invalid =
        SubtitleExtractionAttemptResult.newBuilder()
            .setFailure(SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_INVALID_REQUEST)
            .build();
    return Stream.of(
        Arguments.of(2, 2, tracks(extracted(2), extracted(1))),
        Arguments.of(2, 3, invalid),
        Arguments.of(0, 1, invalid));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("launchFailures")
  @DisplayName(
      "Should report an execution failure for the whole attempt when the extraction cannot run")
  void shouldReportAnExecutionFailureForTheWholeAttemptWhenTheExtractionCannotRun(Exception failure)
      throws Exception {
    ProcessLauncher failing =
        (_, _) -> {
          if (failure instanceof IOException ioFailure) {
            throw ioFailure;
          }

          throw (RuntimeException) failure;
        };

    var report = extract(failing, extractionRequestBuilder().addTracks(streamTrack(WEBVTT)));

    assertRefused(report, SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_EXECUTION_FAILED);
  }

  static Stream<Named<Exception>> launchFailures() {
    return Stream.of(
        Named.of("ffprobe cannot start", new IOException("ffprobe cannot start")),
        Named.of("the launcher fails", new IllegalStateException("the launcher fails")));
  }

  // Were the start for another worker run, its attempt would hold the id when the start for this
  // worker arrives, and that start would be ignored as the attempt's second.
  @ParameterizedTest(name = "{0}")
  @MethodSource("otherTargets")
  @DisplayName(
      "Should ignore a start command when it targets another worker or another boot of this"
          + " worker")
  void shouldIgnoreAStartCommandWhenItTargetsAnotherWorkerOrAnotherBootOfThisWorker(
      Consumer<WorkerIdentity.Builder> retarget) throws Exception {
    var tools = new ScriptedSubtitleTools().probing(STREAMS).document(WEBVTT, utf8(ONE_CUE));
    var request = extractionRequestBuilder().addTracks(streamTrack(WEBVTT));

    try (var worker = worker(tools.launcher(), runtime)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      var target = connection.registration().getWorker().toBuilder();
      retarget.accept(target);
      connection.deliver(
          startExtraction(target.build(), request.clone().setSubtitleExtractionVersion(0)));
      connection.deliver(startExtraction(connection.registration().getWorker(), request));

      var report = connection.awaitSubtitleReport();

      assertThat(report.result()).isEqualTo(tracks(extracted(1)));
    }
  }

  static Stream<Named<Consumer<WorkerIdentity.Builder>>> otherTargets() {
    return Stream.of(
        Named.of("another worker", target -> target.setWorkerId(toProto(UUID.randomUUID()))),
        Named.of("another boot", target -> target.setBootId(toProto(UUID.randomUUID()))));
  }

  private TranscodeWorker worker(ProcessLauncher launcher, ScriptedWorkerRuntime sessionRuntime) {
    return workerBuilder(root)
        .subtitleExtractor(subtitleExtractor(launcher))
        .subtitleLostLines(lostLines)
        .runtime(sessionRuntime)
        .build();
  }

  private ReceivedSubtitleReport extract(
      ProcessLauncher launcher, SubtitleExtractionRequest.Builder request) throws Exception {
    return extract(runtime, launcher, request);
  }

  private ReceivedSubtitleReport extract(
      ScriptedWorkerRuntime sessionRuntime,
      ProcessLauncher launcher,
      SubtitleExtractionRequest.Builder request)
      throws Exception {
    return reportCallOf(sessionRuntime, launcher, request).report();
  }

  // Starts the extraction on a session of its own and returns its report call once sent whole.
  private ScriptedWorkerRuntime.SubtitleReportCall reportCallOf(
      ScriptedWorkerRuntime sessionRuntime,
      ProcessLauncher launcher,
      SubtitleExtractionRequest.Builder request)
      throws Exception {
    try (var worker = worker(launcher, sessionRuntime)) {
      worker.start("localhost", 1);
      var connection = sessionRuntime.connection();
      connection.deliver(startExtraction(connection.registration().getWorker(), request));
      return connection.awaitAnsweredSubtitleReportCall();
    }
  }

  private static void assertRefused(
      ReceivedSubtitleReport report, SubtitleExtractionFailure failure) {
    assertThat(report.documents()).isEmpty();
    assertThat(report.fonts()).isEmpty();
    assertThat(report.result())
        .isEqualTo(SubtitleExtractionAttemptResult.newBuilder().setFailure(failure).build());
  }

  private static SubtitleExtractionRequest.Builder version3PgsRequest() {
    return extractionRequestBuilder().setSubtitleExtractionVersion(3).addTracks(streamTrack(PGS));
  }

  private static SubtitleExtractionRequest.Builder twoTrackRequest() {
    return extractionRequestBuilder().addTracks(streamTrack(SUBRIP)).addTracks(streamTrack(WEBVTT));
  }

  private static SubtitleExtractionAttemptResult tracks(SubtitleTrackResult... results) {
    return SubtitleExtractionAttemptResult.newBuilder()
        .setTracks(SubtitleTrackResults.newBuilder().addAllTracks(Arrays.asList(results)))
        .build();
  }

  private static SubtitleTrackResult extracted(int cueCount) {
    return lost(lines -> lines.setCueCount(cueCount));
  }

  private static SubtitleTrackResult lost(Consumer<ExtractedSubtitleTrack.Builder> counts) {
    var extracted = ExtractedSubtitleTrack.newBuilder();
    counts.accept(extracted);
    return SubtitleTrackResult.newBuilder().setExtracted(extracted).build();
  }

  private static SubtitleTrackResult failed(SubtitleTrackFailure failure) {
    return SubtitleTrackResult.newBuilder().setFailure(failure).build();
  }

  // One cue a second, each holding its own numbered line.
  private static String webVttOf(int cueCount) {
    var document = new StringBuilder("WEBVTT\n");
    for (var cue = 0; cue < cueCount; cue++) {
      var start = "%02d:%02d:%02d".formatted(cue / 3600, cue / 60 % 60, cue % 60);
      document
          .append('\n')
          .append(start)
          .append(".000 --> ")
          .append(start)
          .append(".500\nLine ")
          .append(cue)
          .append('\n');
    }

    return document.toString();
  }

  private static List<String> cueTextsOf(String document) {
    return Pattern.compile("Line \\d+")
        .matcher(document)
        .results()
        .map(MatchResult::group)
        .toList();
  }

  private static byte[] utf8(String text) {
    return text.getBytes(UTF_8);
  }

  private static byte[] bytes(int length, int value) {
    var bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
