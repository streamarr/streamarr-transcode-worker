package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.FFMPEG;
import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.FFPROBE;
import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.carrier;
import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.readingInput;
import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.join;
import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.utf8;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.limits;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.lostLines;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.engine.subtitle.OriginalSubtitleDocument.OriginalSubtitleFormat;
import com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.Run;
import com.streamarr.transcode.engine.subtitle.SubtitleSource.MediaStream;
import com.streamarr.transcode.fakes.EndlessOutputProcess;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Subtitle Extractor Tests")
@Timeout(value = 10, unit = TimeUnit.SECONDS)
class SubtitleExtractorTest {

  private static final UUID ATTEMPT_ID = UUID.fromString("00000000-0000-0000-0000-000000000060");
  private static final Path MEDIA = Path.of("/media/movies/Synthetic (2026)/Synthetic (2026).mkv");
  private static final Charset WINDOWS_1251 = Charset.forName("windows-1251");
  private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");

  private static final int AUDIO = 1;
  private static final int SUBRIP = 2;
  private static final int ASS = 3;
  private static final int WEBVTT = 4;
  private static final int MOV_TEXT = 5;
  private static final int SSA = 6;
  private static final int TELETEXT = 11;
  private static final int MISSING = 42;

  // A scripted probe, so one media file can hold every codec the gate tells apart.
  private static final String STREAMS =
      """
      {"streams": [
        {"index": 0, "codec_name": "h264", "codec_type": "video"},
        {"index": 1, "codec_name": "aac", "codec_type": "audio"},
        {"index": 2, "codec_name": "subrip", "codec_type": "subtitle"},
        {"index": 3, "codec_name": "ass", "codec_type": "subtitle"},
        {"index": 4, "codec_name": "webvtt", "codec_type": "subtitle"},
        {"index": 5, "codec_name": "mov_text", "codec_type": "subtitle"},
        {"index": 6, "codec_name": "ssa", "codec_type": "subtitle"},
        {"index": 7, "codec_name": "hdmv_pgs_subtitle", "codec_type": "subtitle"},
        {"index": 8, "codec_name": "dvd_subtitle", "codec_type": "subtitle"},
        {"index": 9, "codec_name": "dvb_subtitle", "codec_type": "subtitle"},
        {"index": 10, "codec_name": "xsub", "codec_type": "subtitle"},
        {"index": 11, "codec_name": "dvb_teletext", "codec_type": "subtitle"},
        {"index": 12, "codec_type": "attachment"}
      ]}
      """;

  private static final String DROP_BEFORE_ZERO_THEN_CLAMP =
      "noise=drop=lte(pts+duration\\,0)"
          + ",setts=duration=if(lt(PTS\\,0)\\,PTS+DURATION\\,DURATION)"
          + ":pts=max(PTS\\,0):dts=max(DTS\\,0)";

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

  private static final String ASS_HEADER =
      """
      [Script Info]
      ScriptType: v4.00+

      [Events]
      Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
      """;

  private static final String ONE_CUE = "WEBVTT\n\n00:01.000 --> 00:02.000\nHello\n\n";

  // ffprobe's JSON takes about 100 bytes for each stream, so 1 MiB holds over 10,000 streams.
  private static final int PROBE_OUTPUT_LIMIT = 1024 * 1024;

  @Test
  @DisplayName("Should run each process at the lowest priority when the extraction converts tracks")
  void shouldRunEachProcessAtTheLowestPriorityWhenTheExtractionConvertsTracks()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SUBRIP, utf8(SUBRIP_DOCUMENT))
            .conversion(SUBRIP, CONVERTED_SUBRIP)
            .document(MOV_TEXT, utf8(ONE_CUE));
    var launcher = tools.launcher();

    extractor(launcher).extract(request(track(SUBRIP), track(MOV_TEXT)).build());

    assertThat(launcher.commands(ATTEMPT_ID))
        .containsExactly(
            List.of(
                "nice",
                "-n",
                "19",
                FFPROBE,
                "-v",
                "error",
                "-show_entries",
                "stream=index,codec_type,codec_name",
                "-of",
                "json",
                MEDIA.toString()),
            List.of(
                "nice",
                "-n",
                "19",
                FFMPEG,
                "-nostdin",
                "-v",
                "error",
                "-copyts",
                "-start_at_zero",
                "-i",
                MEDIA.toString(),
                "-f",
                "lavfi",
                "-t",
                "0.001",
                "-i",
                "anullsrc=r=8000:cl=mono",
                "-map",
                "0:2",
                "-map",
                "0:5",
                "-map",
                "1:a",
                "-c",
                "copy",
                "-c:s:1",
                "webvtt",
                "-bsf:s",
                DROP_BEFORE_ZERO_THEN_CLAMP,
                "-map_metadata",
                "-1",
                "-map_chapters",
                "-1",
                "-avoid_negative_ts",
                "disabled",
                "-max_error_rate",
                "1",
                "-f",
                "matroska",
                "pipe:1"),
            List.of(
                "nice",
                "-n",
                "19",
                FFMPEG,
                "-nostdin",
                "-v",
                "error",
                "-copyts",
                "-f",
                "matroska",
                "-i",
                "pipe:0",
                "-map",
                "0:0",
                "-c",
                "copy",
                "-f",
                "srt",
                "pipe:1"),
            List.of(
                "nice",
                "-n",
                "19",
                FFMPEG,
                "-nostdin",
                "-v",
                "error",
                "-copyts",
                "-f",
                "srt",
                "-i",
                "pipe:0",
                "-c:s",
                "webvtt",
                "-f",
                "webvtt",
                "pipe:1"),
            List.of(
                "nice",
                "-n",
                "19",
                FFMPEG,
                "-nostdin",
                "-v",
                "error",
                "-copyts",
                "-f",
                "matroska",
                "-i",
                "pipe:0",
                "-map",
                "0:1",
                "-c",
                "copy",
                "-f",
                "webvtt",
                "pipe:1"));
  }

  @Test
  @DisplayName("Should read each track's document from the carrier when the pass writes one")
  void shouldReadEachTracksDocumentFromTheCarrierWhenThePassWritesOne()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SUBRIP, utf8(SUBRIP_DOCUMENT))
            .conversion(SUBRIP, CONVERTED_SUBRIP)
            .document(WEBVTT, utf8(ONE_CUE));

    extractor(tools.launcher()).extract(request(track(SUBRIP), track(WEBVTT)).build());

    assertThat(tools.passProcesses()).hasSize(1);
    assertThat(tools.documentProcess(SUBRIP).stdinText()).isEqualTo(carrier(1));
    assertThat(tools.documentProcess(WEBVTT).stdinText()).isEqualTo(carrier(1));
    assertThat(tools.documentProcess(WEBVTT).hasInputEnded()).isTrue();
  }

  @Test
  @DisplayName("Should deliver a SubRip track with its original document when FFmpeg converts it")
  void shouldDeliverASubRipTrackWithItsOriginalDocumentWhenFfmpegConvertsIt()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SUBRIP, utf8(SUBRIP_DOCUMENT))
            .conversion(SUBRIP, CONVERTED_SUBRIP);

    var extraction = extractor(tools.launcher()).extract(request(track(SUBRIP)).build());

    assertThat(extraction.tracks())
        .containsExactly(
            ExtractedSubtitleTrack.builder()
                .webVttDocument(DELIVERED_SUBRIP)
                .originalDocument(
                    Optional.of(
                        new OriginalSubtitleDocument(
                            OriginalSubtitleFormat.SUBRIP, SUBRIP_DOCUMENT)))
                .cueCount(2)
                .lostNotUtf8LineCount(0)
                .lostAssDrawingLineCount(0)
                .lostOtherLineCount(0)
                .build());
    assertThat(tools.conversionProcess(SUBRIP).stdinText()).isEqualTo(SUBRIP_DOCUMENT);
  }

  @Test
  @DisplayName("Should repair a SubRip cue from the language's code page when it is not UTF-8")
  void shouldRepairASubRipCueFromTheLanguagesCodePageWhenItIsNotUtf8() throws InterruptedException {
    var source =
        join(
            utf8("1\n00:00:01,000 --> 00:00:02,000\n"),
            "Привет".getBytes(WINDOWS_1251),
            utf8("\n\n"));
    var repaired = "1\n00:00:01,000 --> 00:00:02,000\nПривет\n\n";
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SUBRIP, source)
            .conversion(SUBRIP, "WEBVTT\n\n00:01.000 --> 00:02.000\nПривет\n\n");
    var request = request(track(SUBRIP).language(Optional.of("ru"))).build();

    var extraction = extractor(tools.launcher()).extract(request);

    assertThat(extracted(extraction, 0).originalDocument())
        .contains(new OriginalSubtitleDocument(OriginalSubtitleFormat.SUBRIP, repaired));
    assertThat(tools.conversionProcess(SUBRIP).stdinText()).isEqualTo(repaired);
  }

  @Test
  @DisplayName("Should convert an ASS track without its drawings when a dialogue only draws")
  void shouldConvertAnAssTrackWithoutItsDrawingsWhenADialogueOnlyDraws()
      throws InterruptedException {
    var source =
        ASS_HEADER
            + "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hard\\hspace\n"
            + "Dialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,{\\p1}m 0 0 l 10 0 10 10{\\p0}\n";
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(ASS, utf8(source))
            .conversion(ASS, "WEBVTT\n\n00:01.000 --> 00:02.000\nHard\u00a0space\n\n");

    var extraction = extractor(tools.launcher()).extract(request(track(ASS)).build());

    assertThat(extraction.tracks())
        .containsExactly(
            ExtractedSubtitleTrack.builder()
                .webVttDocument("WEBVTT\n\n00:01.000 --> 00:02.000\nHard\u00a0space\n")
                .originalDocument(
                    Optional.of(new OriginalSubtitleDocument(OriginalSubtitleFormat.ASS, source)))
                .cueCount(1)
                .lostNotUtf8LineCount(0)
                .lostAssDrawingLineCount(1)
                .lostOtherLineCount(0)
                .build());
    assertThat(tools.conversionProcess(ASS).stdinText())
        .isEqualTo(
            ASS_HEADER + "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hard\u00a0space\n");
  }

  @Test
  @DisplayName("Should repair an ASS line from the language's code page when it is not UTF-8")
  void shouldRepairAnAssLineFromTheLanguagesCodePageWhenItIsNotUtf8() throws InterruptedException {
    var source =
        join(
            utf8(ASS_HEADER + "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,"),
            "Café".getBytes(WINDOWS_1252),
            utf8("\n"));
    var repaired = ASS_HEADER + "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Café\n";
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(ASS, source)
            .conversion(ASS, "WEBVTT\n\n00:01.000 --> 00:02.000\nCafé\n\n");
    var request = request(track(ASS).language(Optional.of("fr"))).build();

    var extraction = extractor(tools.launcher()).extract(request);

    assertThat(extracted(extraction, 0).originalDocument())
        .contains(new OriginalSubtitleDocument(OriginalSubtitleFormat.ASS, repaired));
    assertThat(tools.conversionProcess(ASS).stdinText()).isEqualTo(repaired);
  }

  @Test
  @DisplayName("Should read an SSA track as ASS when its codec is ssa")
  void shouldReadAnSsaTrackAsAssWhenItsCodecIsSsa() throws InterruptedException {
    var source = ASS_HEADER + "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hello\n";
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SSA, utf8(source))
            .conversion(SSA, ONE_CUE);
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(request(track(SSA)).build());

    assertThat(extracted(extraction, 0).originalDocument())
        .contains(new OriginalSubtitleDocument(OriginalSubtitleFormat.ASS, source));
    assertThat(launcher.commands(ATTEMPT_ID))
        .anySatisfy(command -> assertThat(command).containsSubsequence("-f", "ass", "pipe:1"))
        .anySatisfy(command -> assertThat(command).containsSubsequence("-f", "ass", "-i"));
  }

  @Test
  @DisplayName("Should deliver a WebVTT track without an original document when it is copied")
  void shouldDeliverAWebVttTrackWithoutAnOriginalDocumentWhenItIsCopied()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(WEBVTT, utf8("WEBVTT\n\n00:01.000 --> 00:02.000\nA <b>bold</b> & C\n\n"));

    var extraction = extractor(tools.launcher()).extract(request(track(WEBVTT)).build());

    assertThat(extraction.tracks())
        .containsExactly(
            ExtractedSubtitleTrack.builder()
                .webVttDocument("WEBVTT\n\n00:01.000 --> 00:02.000\nA <b>bold</b> &amp; C\n")
                .originalDocument(Optional.empty())
                .cueCount(1)
                .lostNotUtf8LineCount(0)
                .lostAssDrawingLineCount(0)
                .lostOtherLineCount(0)
                .build());
  }

  @Test
  @DisplayName(
      "Should wrap each cue line in a right-to-left embedding when the track is right to left")
  void shouldWrapEachCueLineInARightToLeftEmbeddingWhenTheTrackIsRightToLeft()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(WEBVTT, utf8("WEBVTT\n\n00:01.000 --> 00:02.000\nשלום\n\n"));
    var request = request(track(WEBVTT).rightToLeft(true)).build();

    var extraction = extractor(tools.launcher()).extract(request);

    assertThat(extracted(extraction, 0).webVttDocument())
        .isEqualTo("WEBVTT\n\n00:01.000 --> 00:02.000\n\u202bשלום\u202c\n");
  }

  @Test
  @DisplayName(
      "Should count each cue the decoder rejected as not UTF-8 when a mov_text track has some")
  void shouldCountEachCueTheDecoderRejectedAsNotUtf8WhenAMovTextTrackHasSome()
      throws InterruptedException {
    // The pass maps the mov_text track second, so FFmpeg names it as input stream 5.
    var decodingError =
        "[sist#0:5/mov_text @ 0xaaaab48e0a10] [dec:mov_text @ 0xaaaab48e0f20] Error decoding"
            + " subtitles: Invalid data found when processing input\n";
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .passWritingErrors(decodingError + decodingError)
            .document(SUBRIP, utf8(SUBRIP_DOCUMENT))
            .conversion(SUBRIP, CONVERTED_SUBRIP)
            .document(MOV_TEXT, utf8(ONE_CUE));

    var extraction =
        extractor(tools.launcher()).extract(request(track(SUBRIP), track(MOV_TEXT)).build());

    assertThat(lostLines(extracted(extraction, 0))).containsExactly(0, 0, 0);
    assertThat(lostLines(extracted(extraction, 1))).containsExactly(2, 0, 0);
  }

  @Test
  @DisplayName("Should count the cues FFmpeg's conversion lost when a SubRip track loses some")
  void shouldCountTheCuesFfmpegsConversionLostWhenASubRipTrackLosesSome()
      throws InterruptedException {
    var source = SUBRIP_DOCUMENT + "3\n00:00:05,000 --> 00:00:05,000\nNo time\n\n";
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SUBRIP, utf8(source))
            .conversion(SUBRIP, ONE_CUE + "00:05.000 --> 00:05.000\nNo time\n\n");

    var extraction = extractor(tools.launcher()).extract(request(track(SUBRIP)).build());

    // Of three source cues, one is delivered and one has no duration, which loses no line.
    assertThat(extracted(extraction, 0).cueCount()).isEqualTo(1);
    assertThat(lostLines(extracted(extraction, 0))).containsExactly(0, 0, 1);
  }

  @Test
  @DisplayName(
      "Should convert a SubRip cue as one cue when its text holds an empty line and a timing line")
  void shouldConvertASubRipCueAsOneCueWhenItsTextHoldsAnEmptyLineAndATimingLine()
      throws InterruptedException {
    var source =
        "1\n00:00:01,000 --> 00:00:02,000\nFirst\n\n00:00:05,000 --> 00:00:06,000\nSecond\n\n";
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SUBRIP, utf8(source))
            .conversion(
                SUBRIP,
                "WEBVTT\n\n00:01.000 --> 00:02.000\nFirst\n00:00:05,000 --&gt; 00:00:06,000\nSecond\n\n");

    var extraction = extractor(tools.launcher()).extract(request(track(SUBRIP)).build());

    assertThat(tools.conversionProcess(SUBRIP).stdinText())
        .isEqualTo(
            "1\n00:00:01,000 --> 00:00:02,000\nFirst\n00:00:05,000 --&gt; 00:00:06,000\nSecond\n\n");
    assertThat(extracted(extraction, 0).originalDocument().orElseThrow().text()).isEqualTo(source);
    assertThat(extracted(extraction, 0).cueCount()).isEqualTo(1);
    assertThat(lostLines(extracted(extraction, 0))).containsExactly(0, 0, 0);
  }

  @Test
  @DisplayName("Should count the dialogues FFmpeg's conversion lost when an ASS track loses some")
  void shouldCountTheDialoguesFfmpegsConversionLostWhenAnAssTrackLosesSome()
      throws InterruptedException {
    var source =
        ASS_HEADER
            + "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hello\n"
            + "Dialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,Lost\n"
            + "Dialogue: 0,0:00:05.00,0:00:06.00,Default,,0,0,0,,{\\p1}m 0 0 l 1 1{\\p0}\n";
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(ASS, utf8(source))
            .conversion(ASS, ONE_CUE);

    var extraction = extractor(tools.launcher()).extract(request(track(ASS)).build());

    assertThat(lostLines(extracted(extraction, 0))).containsExactly(0, 1, 1);
  }

  @Test
  @DisplayName("Should count each unreadable cue as lost when a WebVTT track holds some")
  void shouldCountEachUnreadableCueAsLostWhenAWebVttTrackHoldsSome() throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(
                WEBVTT,
                utf8("WEBVTT\n\n00:03 --> 00:04\nno milliseconds\n\n" + ONE_CUE.substring(8)));

    var extraction = extractor(tools.launcher()).extract(request(track(WEBVTT)).build());

    assertThat(lostLines(extracted(extraction, 0))).containsExactly(0, 0, 1);
  }

  @Test
  @DisplayName("Should fail each image subtitle track by its codec when the request holds some")
  void shouldFailEachImageSubtitleTrackByItsCodecWhenTheRequestHoldsSome()
      throws InterruptedException {
    var tools = new ScriptedSubtitleTools().probing(STREAMS);
    var launcher = tools.launcher();
    var request = request(track(7), track(8), track(9), track(10)).build();

    var extraction = extractor(launcher).extract(request);

    assertThat(outcomes(extraction))
        .containsExactly(
            "IMAGE_SUBTITLE_CODEC",
            "IMAGE_SUBTITLE_CODEC",
            "IMAGE_SUBTITLE_CODEC",
            "IMAGE_SUBTITLE_CODEC");
    assertThat(diagnostics(extraction))
        .containsExactly("hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "xsub");
    assertThat(launcher.commands(ATTEMPT_ID)).hasSize(1);
  }

  @Test
  @DisplayName("Should fail a teletext track as unsupported when the request holds one")
  void shouldFailATeletextTrackAsUnsupportedWhenTheRequestHoldsOne() throws InterruptedException {
    var tools = new ScriptedSubtitleTools().probing(STREAMS);

    var extraction = extractor(tools.launcher()).extract(request(track(TELETEXT)).build());

    assertThat(outcomes(extraction)).containsExactly("UNSUPPORTED_CODEC");
    assertThat(diagnostics(extraction)).containsExactly("dvb_teletext");
  }

  @Test
  @DisplayName(
      "Should fail a track as no subtitle stream when its stream is missing or not a subtitle")
  void shouldFailATrackAsNoSubtitleStreamWhenItsStreamIsMissingOrNotASubtitle()
      throws InterruptedException {
    var tools = new ScriptedSubtitleTools().probing(STREAMS);

    var extraction =
        extractor(tools.launcher()).extract(request(track(AUDIO), track(MISSING)).build());

    assertThat(outcomes(extraction))
        .containsExactly("NOT_A_SUBTITLE_STREAM", "NOT_A_SUBTITLE_STREAM");
    assertThat(diagnostics(extraction))
        .containsExactly("stream 1 has the codec type 'audio'", "the media file has no stream 42");
  }

  @Test
  @DisplayName(
      "Should return each track's result in request order when only some tracks pass the gate")
  void shouldReturnEachTracksResultInRequestOrderWhenOnlySomeTracksPassTheGate()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(WEBVTT, utf8(ONE_CUE))
            .document(SUBRIP, utf8(SUBRIP_DOCUMENT))
            .conversion(SUBRIP, CONVERTED_SUBRIP);
    var launcher = tools.launcher();
    var request = request(track(TELETEXT), track(WEBVTT), track(7), track(SUBRIP)).build();

    var extraction = extractor(launcher).extract(request);

    assertThat(outcomes(extraction))
        .containsExactly("UNSUPPORTED_CODEC", "extracted", "IMAGE_SUBTITLE_CODEC", "extracted");
    assertThat(passCommands(launcher))
        .singleElement()
        .satisfies(pass -> assertThat(pass).containsSubsequence("-map", "0:4", "-map", "0:2"));
  }

  @Test
  @DisplayName(
      "Should fail every track as unavailable without a launch when the media file is absent")
  void shouldFailEveryTrackAsUnavailableWithoutALaunchWhenTheMediaFileIsAbsent()
      throws InterruptedException {
    var launcher = new ScriptedSubtitleTools().probing(STREAMS).launcher();
    var request = request(track(SUBRIP), track(WEBVTT)).mediaFile(Optional.empty()).build();

    var extraction = extractor(launcher).extract(request);

    assertThat(outcomes(extraction)).containsExactly("SOURCE_UNAVAILABLE", "SOURCE_UNAVAILABLE");
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"No such file or directory", "Permission denied"})
  @DisplayName("Should fail every track as unavailable when ffprobe cannot read the media file")
  void shouldFailEveryTrackAsUnavailableWhenFfprobeCannotReadTheMediaFile(String error)
      throws InterruptedException {
    var tools = new ScriptedSubtitleTools().probeFailing(MEDIA + ": " + error + "\n");
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(request(track(SUBRIP), track(WEBVTT)).build());

    assertThat(outcomes(extraction)).containsExactly("SOURCE_UNAVAILABLE", "SOURCE_UNAVAILABLE");
    assertThat(launcher.commands(ATTEMPT_ID)).hasSize(1);
  }

  @Test
  @DisplayName("Should fail every track with ffprobe's error when ffprobe cannot read the streams")
  void shouldFailEveryTrackWithFfprobesErrorWhenFfprobeCannotReadTheStreams()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probeFailing(MEDIA + ": Invalid data found when processing input\n");

    var extraction = extractor(tools.launcher()).extract(request(track(SUBRIP)).build());

    assertThat(outcomes(extraction)).containsExactly("EXTRACTION_FAILED");
    assertThat(diagnostics(extraction).getFirst())
        .contains("Invalid data found when processing input");
  }

  @Test
  @DisplayName("Should fail every track when ffprobe writes no stream list")
  void shouldFailEveryTrackWhenFfprobeWritesNoStreamList() throws InterruptedException {
    var tools = new ScriptedSubtitleTools().probing("{\n\n}\n");

    var extraction = extractor(tools.launcher()).extract(request(track(SUBRIP)).build());

    assertThat(outcomes(extraction)).containsExactly("EXTRACTION_FAILED");
  }

  @Test
  @DisplayName(
      "Should extract the other tracks in a further pass when a failed pass names a track's stream")
  void shouldExtractTheOtherTracksInAFurtherPassWhenAFailedPassNamesATracksStream()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .passFailing(
                "[sist#0:4/webvtt @ 0xaaaab48e0a10] Invalid data found when processing input\n")
            .document(SUBRIP, utf8(SUBRIP_DOCUMENT))
            .conversion(SUBRIP, CONVERTED_SUBRIP)
            .document(ASS, utf8(ASS_HEADER))
            .conversion(ASS, "WEBVTT\n\n");
    var launcher = tools.launcher();
    var request = request(track(SUBRIP), track(WEBVTT), track(ASS)).build();

    var extraction = extractor(launcher).extract(request);

    assertThat(outcomes(extraction)).containsExactly("extracted", "EXTRACTION_FAILED", "extracted");
    assertThat(diagnostics(extraction)).containsExactly("Invalid data found when processing input");
    assertThat(passCommands(launcher)).hasSize(2);
    assertThat(passCommands(launcher).getLast())
        .containsSubsequence("-map", "0:2", "-map", "0:3", "-map", "1:a")
        .doesNotContain("0:4");
    assertThat(tools.documentProcess(SUBRIP).stdinText()).isEqualTo(carrier(2));
  }

  @Test
  @DisplayName("Should fail every track of the pass when a failed pass names no track's stream")
  void shouldFailEveryTrackOfThePassWhenAFailedPassNamesNoTracksStream()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .passFailing("[out#0/matroska @ 0xaaab1cd106a0] Could not write header\n");
    var launcher = tools.launcher();
    var request = request(track(SUBRIP), track(TELETEXT), track(WEBVTT)).build();

    var extraction = extractor(launcher).extract(request);

    assertThat(outcomes(extraction))
        .containsExactly("EXTRACTION_FAILED", "UNSUPPORTED_CODEC", "EXTRACTION_FAILED");
    assertThat(diagnostics(extraction).getFirst()).contains("Could not write header");
    assertThat(passCommands(launcher)).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should fail every track of the pass as unavailable when the pass cannot open the media file")
  void shouldFailEveryTrackOfThePassAsUnavailableWhenThePassCannotOpenTheMediaFile()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .passFailing(
                "[in#0 @ 0xaaaaf4208a10] Error opening input: No such file or directory\n");

    var extraction = extractor(tools.launcher()).extract(request(track(SUBRIP)).build());

    assertThat(outcomes(extraction)).containsExactly("SOURCE_UNAVAILABLE");
  }

  @Test
  @DisplayName("Should fail only that track when FFmpeg cannot write a track's document")
  void shouldFailOnlyThatTrackWhenFfmpegCannotWriteATracksDocument() throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(
                SUBRIP,
                readingInput().exitCode(1).stderr("[out#0/srt @ 0x1] Error muxing a packet\n"))
            .document(WEBVTT, utf8(ONE_CUE));

    var extraction =
        extractor(tools.launcher()).extract(request(track(SUBRIP), track(WEBVTT)).build());

    assertThat(outcomes(extraction)).containsExactly("EXTRACTION_FAILED", "extracted");
    assertThat(diagnostics(extraction)).containsExactly("Error muxing a packet");
  }

  @Test
  @DisplayName("Should fail the track when FFmpeg cannot convert its document to WebVTT")
  void shouldFailTheTrackWhenFfmpegCannotConvertItsDocumentToWebVtt() throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SUBRIP, utf8(SUBRIP_DOCUMENT))
            .conversion(
                SUBRIP, readingInput().exitCode(1).stderr("[in#0 @ 0x1] Error opening input\n"));

    var extraction = extractor(tools.launcher()).extract(request(track(SUBRIP)).build());

    assertThat(outcomes(extraction)).containsExactly("EXTRACTION_FAILED");
    assertThat(diagnostics(extraction)).containsExactly("Error opening input");
  }

  @Test
  @DisplayName("Should deliver the WebVTT document when it holds exactly the document length limit")
  void shouldDeliverTheWebVttDocumentWhenItHoldsExactlyTheDocumentLengthLimit()
      throws InterruptedException {
    var delivered = "WEBVTT\n\n00:01.000 --> 00:02.000\nHello\n";
    var tools = new ScriptedSubtitleTools().probing(STREAMS).document(WEBVTT, utf8(ONE_CUE));
    var request =
        request(track(WEBVTT)).limits(documentLengthLimit(utf8(delivered).length)).build();

    var extraction = extractor(tools.launcher()).extract(request);

    assertThat(outcomes(extraction)).containsExactly("extracted");
  }

  @Test
  @DisplayName("Should fail the track as too large when its WebVTT document passes the limit")
  void shouldFailTheTrackAsTooLargeWhenItsWebVttDocumentPassesTheLimit()
      throws InterruptedException {
    var delivered = "WEBVTT\n\n00:01.000 --> 00:02.000\nHello\n";
    var tools = new ScriptedSubtitleTools().probing(STREAMS).document(WEBVTT, utf8(ONE_CUE));
    var request =
        request(track(WEBVTT)).limits(documentLengthLimit(utf8(delivered).length - 1L)).build();

    var extraction = extractor(tools.launcher()).extract(request);

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE");
  }

  @Test
  @DisplayName("Should fail the track as too large when its original document passes the limit")
  void shouldFailTheTrackAsTooLargeWhenItsOriginalDocumentPassesTheLimit()
      throws InterruptedException {
    var source = "1\n00:00:01,000 --> 00:00:02,000\nHello\n\n";
    var delivered = "WEBVTT\n\n00:01.000 --> 00:02.000\nHello\n";
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SUBRIP, utf8(source))
            .conversion(SUBRIP, ONE_CUE);
    var request =
        request(track(SUBRIP)).limits(documentLengthLimit(utf8(delivered).length)).build();

    var extraction = extractor(tools.launcher()).extract(request);

    assertThat(utf8(source)).hasSizeGreaterThan(utf8(delivered).length);
    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE");
  }

  @Test
  @DisplayName(
      "Should stop FFmpeg and fail the track as too large when its output passes twice the limit")
  void shouldStopFfmpegAndFailTheTrackAsTooLargeWhenItsOutputPassesTwiceTheLimit()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(
                WEBVTT,
                readingInput().output(utf8("x".repeat(41))).exitTiming(ExitTiming.WHEN_TEST_EXITS));
    var request = request(track(WEBVTT)).limits(documentLengthLimit(20)).build();

    var extraction = extractor(tools.launcher()).extract(request);

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE");
    assertThat(tools.documentProcess(WEBVTT).wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName("Should stop ffprobe and fail every track when its output passes the probe's limit")
  void shouldStopFfprobeAndFailEveryTrackWhenItsOutputPassesTheProbesLimit()
      throws InterruptedException {
    var probe =
        ScriptedProcess.builder()
            .output(new byte[PROBE_OUTPUT_LIMIT + 1])
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var launcher = new ScriptedSubtitleTools().probe(probe).launcher();

    var extraction = extractor(launcher).extract(request(track(SUBRIP), track(WEBVTT)).build());

    assertThat(outcomes(extraction)).containsExactly("EXTRACTION_FAILED", "EXTRACTION_FAILED");
    assertThat(diagnostics(extraction)).allMatch(diagnostic -> diagnostic.contains("1048576"));
    assertThat(probe.wasDestroyedForcibly()).isTrue();
    assertThat(launcher.commands(ATTEMPT_ID)).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should stop the pass and fail its tracks as too large when it writes past twice their limits")
  void shouldStopThePassAndFailItsTracksAsTooLargeWhenItWritesPastTwiceTheirLimits()
      throws InterruptedException {
    // The pass maps two tracks, so a limit of 8 bytes stops it after 2 x 8 x 2 = 32 bytes.
    var pass =
        ScriptedProcess.builder()
            .output(new byte[33])
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var launcher = new ScriptedSubtitleTools().probing(STREAMS).pass(pass).launcher();
    var request =
        request(track(SUBRIP), track(TELETEXT), track(WEBVTT))
            .limits(documentLengthLimit(8))
            .build();

    var extraction = extractor(launcher).extract(request);

    assertThat(outcomes(extraction))
        .containsExactly("DOCUMENT_TOO_LARGE", "UNSUPPORTED_CODEC", "DOCUMENT_TOO_LARGE");
    assertThat(pass.wasDestroyedForcibly()).isTrue();
    assertThat(launcher.commands(ATTEMPT_ID)).hasSize(2);
  }

  @Test
  @DisplayName(
      "Should stop FFmpeg and fail the track as too large when its conversion passes twice the limit")
  void shouldStopFfmpegAndFailTheTrackAsTooLargeWhenItsConversionPassesTwiceTheLimit()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(SUBRIP, utf8(SUBRIP_DOCUMENT))
            .conversion(
                SUBRIP,
                readingInput()
                    .output(utf8("x".repeat(201)))
                    .exitTiming(ExitTiming.WHEN_TEST_EXITS));
    var request = request(track(SUBRIP)).limits(documentLengthLimit(100)).build();

    var extraction = extractor(tools.launcher()).extract(request);

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE");
    assertThat(tools.conversionProcess(SUBRIP).wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName(
      "Should bound a further pass by the tracks it still maps when an earlier pass names a stream")
  void shouldBoundAFurtherPassByTheTracksItStillMapsWhenAnEarlierPassNamesAStream()
      throws InterruptedException {
    // The further pass maps one track, so a limit of 8 bytes stops it after 1 x 8 x 2 = 16 bytes.
    var further =
        ScriptedProcess.builder()
            .output(new byte[17])
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var launcher =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .passFailing(
                "[sist#0:4/webvtt @ 0xaaaab48e0a10] Invalid data found when processing input\n")
            .pass(further)
            .launcher();
    var request = request(track(SUBRIP), track(WEBVTT)).limits(documentLengthLimit(8)).build();

    var extraction = extractor(launcher).extract(request);

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE", "EXTRACTION_FAILED");
    assertThat(further.wasDestroyedForcibly()).isTrue();
    assertThat(passCommands(launcher)).hasSize(2);
  }

  @Test
  @DisplayName(
      "Should stop the pass and fail its tracks as too large after 512 MiB when no limit is stated")
  void shouldStopThePassAndFailItsTracksAsTooLargeAfter512MibWhenNoLimitIsStated()
      throws InterruptedException {
    var pass = writingWithoutEnd();
    var launcher =
        new ScriptedSubtitleTools().probing(STREAMS).launcherWritingWithoutEnd(Run.PASS, pass);

    var extraction = extractor(launcher).extract(request(track(SUBRIP), track(WEBVTT)).build());

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE", "DOCUMENT_TOO_LARGE");
    assertThat(diagnostics(extraction)).allMatch(diagnostic -> diagnostic.contains("536870912"));
    assertThat(pass.isAlive()).isFalse();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("documentRunsWithoutEnd")
  @DisplayName(
      "Should stop FFmpeg and fail the track as too large after 512 MiB when no limit is stated")
  void shouldStopFfmpegAndFailTheTrackAsTooLargeAfter512MibWhenNoLimitIsStated(
      Run kind, ScriptedSubtitleTools tools) throws InterruptedException {
    var process = writingWithoutEnd();
    var launcher = tools.probing(STREAMS).launcherWritingWithoutEnd(kind, process);

    var extraction = extractor(launcher).extract(request(track(SUBRIP)).build());

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE");
    assertThat(diagnostics(extraction)).allMatch(diagnostic -> diagnostic.contains("536870912"));
    assertThat(process.isAlive()).isFalse();
  }

  static Stream<Arguments> documentRunsWithoutEnd() {
    return Stream.of(
        Arguments.of(Run.DOCUMENT, new ScriptedSubtitleTools()),
        Arguments.of(
            Run.CONVERSION, new ScriptedSubtitleTools().document(SUBRIP, utf8(SUBRIP_DOCUMENT))));
  }

  @Test
  @DisplayName("Should throw when FFmpeg or ffprobe cannot start")
  void shouldThrowWhenFfmpegOrFfprobeCannotStart() {
    var launcher =
        ScriptedProcessLauncher.forCommands(
            (_, _) -> {
              throw new IOException("Cannot run program \"nice\"");
            });
    var extractor = extractor(launcher);
    var request = request(track(SUBRIP)).build();

    assertThatThrownBy(() -> extractor.extract(request))
        .isInstanceOf(SubtitleExtractionException.class)
        .hasCauseInstanceOf(IOException.class);
  }

  // An interrupt is how a cancel or a shutdown reaches the extraction.
  @ParameterizedTest
  @EnumSource(Run.class)
  @DisplayName(
      "Should destroy a silent process that never exits and throw when the extraction is"
          + " interrupted")
  void shouldDestroyASilentProcessThatNeverExitsAndThrowWhenTheExtractionIsInterrupted(Run kind)
      throws InterruptedException, ExecutionException {
    var stalled =
        ScriptedProcess.builder()
            .output(new byte[0])
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var tools =
        new ScriptedSubtitleTools().probing(STREAMS).document(SUBRIP, utf8(SUBRIP_DOCUMENT));
    var extractor = extractor(tools.launcherStarting(kind, stalled));
    var request = request(track(SUBRIP)).build();
    var thrown = new CompletableFuture<Throwable>();
    var extracting =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    extractor.extract(request);
                    thrown.complete(null);
                  } catch (Throwable failure) {
                    thrown.complete(failure);
                  }
                });

    CompletableFuture.anyOf(stalled.exitAwaited(), thrown).get();
    extracting.interrupt();

    assertThat(thrown.get()).isInstanceOf(InterruptedException.class);
    assertThat(stalled.wasDestroyedForcibly()).isTrue();
    assertThat(stalled.isAlive()).isFalse();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("extractionValuesLackingARequiredComponent")
  @DisplayName("Should refuse an extraction value when it lacks a required component")
  void shouldRefuseAnExtractionValueWhenItLacksARequiredComponent(
      String component, ThrowingCallable building) {
    assertThatNullPointerException().isThrownBy(building).withMessageContaining(component);
  }

  // Lombok's builders refuse null themselves, so these values are built without the component.
  static Stream<Arguments> extractionValuesLackingARequiredComponent() {
    var launcher = new ScriptedSubtitleTools().launcher();
    var media = Optional.of(MEDIA);
    var limits = limits().build();
    var noOriginal = Optional.<OriginalSubtitleDocument>empty();
    return Stream.of(
        lacking(
            "launcher",
            () -> SubtitleExtractor.builder().ffmpegPath(FFMPEG).ffprobePath(FFPROBE).build()),
        lacking(
            "ffmpegPath",
            () -> SubtitleExtractor.builder().launcher(launcher).ffprobePath(FFPROBE).build()),
        lacking(
            "ffprobePath",
            () -> SubtitleExtractor.builder().launcher(launcher).ffmpegPath(FFMPEG).build()),
        lacking("request", () -> extractor(launcher).extract(null)),
        lacking("attemptId", () -> new SubtitleExtractionRequest(null, media, List.of(), limits)),
        lacking(
            "mediaFile", () -> new SubtitleExtractionRequest(ATTEMPT_ID, null, List.of(), limits)),
        lacking("tracks", () -> new SubtitleExtractionRequest(ATTEMPT_ID, media, null, limits)),
        lacking("limits", () -> new SubtitleExtractionRequest(ATTEMPT_ID, media, List.of(), null)),
        lacking("documentLengthLimit", () -> limits().documentLengthLimit(null).build()),
        lacking("fontLengthLimit", () -> limits().fontLengthLimit(null).build()),
        lacking("webVttDocument", () -> new ExtractedSubtitleTrack(null, noOriginal, 0, 0, 0, 0)),
        lacking("originalDocument", () -> new ExtractedSubtitleTrack("WEBVTT\n", null, 0, 0, 0, 0)),
        lacking("tracks", () -> new SubtitleExtraction(null)));
  }

  private static EndlessOutputProcess writingWithoutEnd() {
    return new EndlessOutputProcess(_ -> "x".repeat(1023));
  }

  private static SubtitleExtractor extractor(ProcessLauncher launcher) {
    return SubtitleExtractor.builder()
        .launcher(launcher)
        .ffmpegPath(FFMPEG)
        .ffprobePath(FFPROBE)
        .build();
  }

  private static SubtitleExtractionRequest.SubtitleExtractionRequestBuilder request(
      SubtitleTrackRequest.SubtitleTrackRequestBuilder... tracks) {
    return SubtitleExtractionRequest.builder()
        .attemptId(ATTEMPT_ID)
        .mediaFile(Optional.of(MEDIA))
        .tracks(
            List.of(tracks).stream()
                .map(SubtitleTrackRequest.SubtitleTrackRequestBuilder::build)
                .toList())
        .limits(limits().build());
  }

  private static SubtitleExtractionLimits documentLengthLimit(long limit) {
    return limits().documentLengthLimit(OptionalLong.of(limit)).build();
  }

  private static Arguments lacking(String component, ThrowingCallable building) {
    return Arguments.of(component, building);
  }

  private static SubtitleTrackRequest.SubtitleTrackRequestBuilder track(int streamIndex) {
    return SubtitleTrackRequest.builder()
        .source(new MediaStream(streamIndex))
        .language(Optional.empty())
        .rightToLeft(false);
  }

  private static ExtractedSubtitleTrack extracted(SubtitleExtraction extraction, int position) {
    assertThat(extraction.tracks().get(position)).isInstanceOf(ExtractedSubtitleTrack.class);
    return (ExtractedSubtitleTrack) extraction.tracks().get(position);
  }

  private static List<String> outcomes(SubtitleExtraction extraction) {
    return extraction.tracks().stream()
        .map(
            result ->
                switch (result) {
                  case ExtractedSubtitleTrack _ -> "extracted";
                  case FailedSubtitleTrack(var reason, _) -> reason.name();
                })
        .toList();
  }

  // The diagnostic of each failed track holds the cause: the codec, or FFmpeg's or ffprobe's error.
  private static List<String> diagnostics(SubtitleExtraction extraction) {
    return extraction.tracks().stream()
        .filter(FailedSubtitleTrack.class::isInstance)
        .map(FailedSubtitleTrack.class::cast)
        .map(FailedSubtitleTrack::diagnostic)
        .map(SubtitleExtractorTest::cause)
        .toList();
  }

  private static String cause(String diagnostic) {
    for (var cause :
        List.of(
            "hdmv_pgs_subtitle",
            "dvd_subtitle",
            "dvb_subtitle",
            "xsub",
            "dvb_teletext",
            "Invalid data found when processing input",
            "Could not write header",
            "Error muxing a packet",
            "Error opening input")) {
      if (diagnostic.contains(cause)) {
        return cause;
      }
    }

    return diagnostic;
  }

  private static List<List<String>> passCommands(ScriptedProcessLauncher launcher) {
    return launcher.commands(ATTEMPT_ID).stream()
        .filter(command -> command.contains("-start_at_zero"))
        .toList();
  }
}
