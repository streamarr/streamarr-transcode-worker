package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.carrier;
import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.readingInput;
import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.utf8;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.ATTEMPT_ID;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.MEDIA;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.extractor;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.fileTrack;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.limits;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.outcomes;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.request;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.track;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.Run;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("UnitTest")
@DisplayName("PGS Subtitle Extraction Tests")
@Timeout(value = 10, unit = TimeUnit.SECONDS)
class SubtitleExtractorPgsTest {

  private static final int WEBVTT = 2;
  private static final int PGS = 3;
  private static final int VOBSUB = 4;
  private static final int DVB = 5;
  private static final int XSUB = 6;
  private static final int SECOND_PGS = 7;

  private static final String STREAMS =
      """
      {"streams": [
        {"index": 0, "codec_name": "h264", "codec_type": "video"},
        {"index": 1, "codec_name": "aac", "codec_type": "audio"},
        {"index": 2, "codec_name": "webvtt", "codec_type": "subtitle"},
        {"index": 3, "codec_name": "hdmv_pgs_subtitle", "codec_type": "subtitle"},
        {"index": 4, "codec_name": "dvd_subtitle", "codec_type": "subtitle"},
        {"index": 5, "codec_name": "dvb_subtitle", "codec_type": "subtitle"},
        {"index": 6, "codec_name": "xsub", "codec_type": "subtitle"},
        {"index": 7, "codec_name": "hdmv_pgs_subtitle", "codec_type": "subtitle"}
      ]}
      """;

  private static final String DROP_BEFORE_ZERO_THEN_CLAMP =
      "noise=drop=lte(pts+duration\\,0)"
          + ",setts=duration=if(lt(PTS\\,0)\\,PTS+DURATION\\,DURATION)"
          + ":pts=max(PTS\\,0):dts=max(DTS\\,0)";
  private static final String CLAMP_AT_ZERO = "setts=pts=max(PTS\\,0):dts=max(DTS\\,0)";

  // A SUP document is copied as FFmpeg writes it, never read as text, so its bytes are not UTF-8.
  private static final byte[] SUP = {
    'P', 'G', 0, 0, 0, 0, 0, 0, 0, 0, 0x16, 0, 3, (byte) 0xFF, (byte) 0xFE, 0
  };

  private static final String ONE_CUE = "WEBVTT\n\n00:01.000 --> 00:02.000\nHello\n\n";
  private static final int DELIVERED_ONE_CUE_LENGTH =
      utf8("WEBVTT\n\n00:01.000 --> 00:02.000\nHello\n").length;

  @Test
  @DisplayName(
      "Should deliver a PGS track's SUP document as FFmpeg writes it when the request extracts PGS"
          + " tracks")
  void shouldDeliverAPgsTracksSupDocumentAsFfmpegWritesItWhenTheRequestExtractsPgsTracks()
      throws InterruptedException {
    var tools = new ScriptedSubtitleTools().probing(STREAMS).document(PGS, SUP);
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(pgsRequest(track(PGS)).build());

    assertThat(extraction.tracks()).containsExactly(new ExtractedPgsTrack(ByteBuffer.wrap(SUP)));
    assertThat(extraction.fonts()).isEmpty();
    assertThat(tools.documentProcess(PGS).stdinText()).isEqualTo(carrier(1));
    assertThat(launcher.commands(ATTEMPT_ID)).hasSize(3);
    assertThat(launcher.commands(ATTEMPT_ID).getLast())
        .endsWith("-map", "0:0", "-c", "copy", "-f", "sup", "pipe:1");
  }

  @Test
  @DisplayName(
      "Should fail each VobSub, DVB and XSUB track by its codec when the request extracts PGS"
          + " tracks")
  void shouldFailEachVobSubDvbAndXsubTrackByItsCodecWhenTheRequestExtractsPgsTracks()
      throws InterruptedException {
    var launcher = new ScriptedSubtitleTools().probing(STREAMS).launcher();

    var extraction =
        extractor(launcher).extract(pgsRequest(track(VOBSUB), track(DVB), track(XSUB)).build());

    assertThat(outcomes(extraction))
        .containsExactly("IMAGE_SUBTITLE_CODEC", "IMAGE_SUBTITLE_CODEC", "IMAGE_SUBTITLE_CODEC");
    assertThat(launcher.commands(ATTEMPT_ID)).hasSize(1);
  }

  // ADR 0112 leaves PGS files beside the media file for later.
  @Test
  @DisplayName(
      "Should fail a PGS subtitle file's track by its codec when the request extracts PGS tracks")
  void shouldFailAPgsSubtitleFilesTrackByItsCodecWhenTheRequestExtractsPgsTracks()
      throws InterruptedException {
    var supFile = MEDIA.resolveSibling("Synthetic (2026).en.sup");
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .probing(
                supFile,
                """
                {"streams": [
                  {"index": 0, "codec_name": "hdmv_pgs_subtitle", "codec_type": "subtitle"}
                ]}
                """);

    var extraction = extractor(tools.launcher()).extract(pgsRequest(fileTrack(supFile)).build());

    assertThat(outcomes(extraction)).containsExactly("IMAGE_SUBTITLE_CODEC");
  }

  // A display set has no duration, so the text tracks' filter would drop one at media time zero.
  @Test
  @DisplayName(
      "Should clamp each PGS track's display sets to media time zero, dropping none, when the pass"
          + " also maps a text track")
  void shouldClampEachPgsTracksDisplaySetsToMediaTimeZeroDroppingNoneWhenThePassMapsATextTrack()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(WEBVTT, utf8(ONE_CUE))
            .document(PGS, SUP)
            .document(SECOND_PGS, SUP);
    var launcher = tools.launcher();
    var request = pgsRequest(track(WEBVTT), track(PGS), track(SECOND_PGS)).build();

    var extraction = extractor(launcher).extract(request);

    assertThat(outcomes(extraction)).containsExactly("extracted", "extracted", "extracted");
    assertThat(passCommands(launcher))
        .singleElement()
        .satisfies(
            pass ->
                assertThat(pass)
                    .containsSequence(
                        "-bsf:s",
                        DROP_BEFORE_ZERO_THEN_CLAMP,
                        "-bsf:s:1",
                        CLAMP_AT_ZERO,
                        "-bsf:s:2",
                        CLAMP_AT_ZERO,
                        "-map_metadata"));
  }

  @ParameterizedTest(name = "a PGS limit {0} bytes from the SUP document's length")
  @CsvSource({"0, extracted", "-1, DOCUMENT_TOO_LARGE"})
  @DisplayName(
      "Should hold a PGS track to the PGS document length limit and a text track to the text one")
  void shouldHoldAPgsTrackToThePgsDocumentLengthLimitAndATextTrackToTheTextOne(
      int limitBeyondLength, String pgsOutcome) throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(WEBVTT, utf8(ONE_CUE))
            .document(PGS, SUP);
    var limits =
        limits()
            .documentLengthLimit(OptionalLong.of(DELIVERED_ONE_CUE_LENGTH))
            .pgsDocumentLengthLimit(OptionalLong.of((long) SUP.length + limitBeyondLength))
            .build();

    var extraction =
        extractor(tools.launcher())
            .extract(pgsRequest(track(WEBVTT), track(PGS)).limits(limits).build());

    assertThat(DELIVERED_ONE_CUE_LENGTH).isGreaterThan(SUP.length);
    assertThat(outcomes(extraction)).containsExactly("extracted", pgsOutcome);
  }

  @Test
  @DisplayName(
      "Should extract a PGS track longer than the text document limit when the server states no"
          + " PGS document limit")
  void shouldExtractAPgsTrackLongerThanTheTextDocumentLimitWhenTheServerStatesNoPgsLimit()
      throws InterruptedException {
    var tools = new ScriptedSubtitleTools().probing(STREAMS).document(PGS, SUP);
    var limits = limits().documentLengthLimit(OptionalLong.of(SUP.length - 1L)).build();

    var extraction =
        extractor(tools.launcher()).extract(pgsRequest(track(PGS)).limits(limits).build());

    assertThat(outcomes(extraction)).containsExactly("extracted");
  }

  @Test
  @DisplayName(
      "Should stop the pass and fail its tracks as too large when it writes past twice the sum of"
          + " each track's own limit")
  void shouldStopThePassAndFailItsTracksAsTooLargeWhenItWritesPastTwiceTheSumOfTheirOwnLimits()
      throws InterruptedException {
    // The pass maps a text track limited to 8 bytes and a PGS track limited to 100 bytes, so it
    // stops after 2 x 8 + 2 x 100 = 216 bytes.
    var pass =
        ScriptedProcess.builder()
            .output(new byte[217])
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var launcher = new ScriptedSubtitleTools().probing(STREAMS).pass(pass).launcher();
    var limits =
        limits()
            .documentLengthLimit(OptionalLong.of(8))
            .pgsDocumentLengthLimit(OptionalLong.of(100))
            .build();

    var extraction =
        extractor(launcher).extract(pgsRequest(track(WEBVTT), track(PGS)).limits(limits).build());

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE", "DOCUMENT_TOO_LARGE");
    assertThat(diagnostics(extraction)).allMatch(diagnostic -> diagnostic.contains(" 216 bytes"));
    assertThat(pass.wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName(
      "Should let the pass write 512 MiB more than twice the stated limits when a track's limit is"
          + " unstated")
  void shouldLetThePassWrite512MibMoreThanTwiceTheStatedLimitsWhenATracksLimitIsUnstated()
      throws InterruptedException {
    var tools = new ScriptedSubtitleTools().probing(STREAMS);
    var launcher = tools.launcherWritingWithoutEnd(Run.PASS);
    var limits = limits().documentLengthLimit(OptionalLong.of(8)).build();

    var extraction =
        extractor(launcher).extract(pgsRequest(track(WEBVTT), track(PGS)).limits(limits).build());

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE", "DOCUMENT_TOO_LARGE");
    assertThat(diagnostics(extraction))
        .allMatch(diagnostic -> diagnostic.contains(String.valueOf(2 * 8 + 512L * 1024 * 1024)));
    assertThat(tools.endlessProcesses()).singleElement().matches(process -> !process.isAlive());
  }

  @Test
  @DisplayName(
      "Should stop FFmpeg and fail a PGS track as too large when its document run passes twice the"
          + " PGS limit")
  void shouldStopFfmpegAndFailAPgsTrackAsTooLargeWhenItsDocumentRunPassesTwiceThePgsLimit()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(
                PGS, readingInput().output(new byte[41]).exitTiming(ExitTiming.WHEN_TEST_EXITS));
    var limits =
        limits()
            .documentLengthLimit(OptionalLong.of(100))
            .pgsDocumentLengthLimit(OptionalLong.of(20))
            .build();

    var extraction =
        extractor(tools.launcher()).extract(pgsRequest(track(PGS)).limits(limits).build());

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE");
    assertThat(tools.documentProcess(PGS).wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName(
      "Should give every reader the whole SUP document, read-only, when another reader has read it")
  void shouldGiveEveryReaderTheWholeSupDocumentReadOnlyWhenAnotherReaderHasReadIt() {
    var source = SUP.clone();
    var track = new ExtractedPgsTrack(ByteBuffer.wrap(source));
    source[0] = 0;

    track.supDocument().get(new byte[SUP.length]);

    assertThat(track.supDocument()).isEqualTo(ByteBuffer.wrap(SUP));
    assertThat(track.supDocument().isReadOnly()).isTrue();
  }

  private static SubtitleExtractionRequest.SubtitleExtractionRequestBuilder pgsRequest(
      SubtitleTrackRequest.SubtitleTrackRequestBuilder... tracks) {
    return request(tracks).extractsPgsTracks(true);
  }

  private static List<String> diagnostics(SubtitleExtraction extraction) {
    return extraction.tracks().stream()
        .filter(FailedSubtitleTrack.class::isInstance)
        .map(FailedSubtitleTrack.class::cast)
        .map(FailedSubtitleTrack::diagnostic)
        .toList();
  }

  private static List<List<String>> passCommands(ScriptedProcessLauncher launcher) {
    return launcher.commands(ATTEMPT_ID).stream()
        .filter(command -> command.contains("-start_at_zero"))
        .toList();
  }
}
