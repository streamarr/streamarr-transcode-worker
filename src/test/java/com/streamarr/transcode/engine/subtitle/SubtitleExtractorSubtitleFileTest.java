package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.FFMPEG;
import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.FFPROBE;
import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.join;
import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.utf8;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.ATTEMPT_ID;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.MEDIA;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.extracted;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.extractor;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.fileTrack;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.interruptedWhileAwaiting;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.limits;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.lostLines;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.outcomes;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.request;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.stalled;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.track;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.subtitle.OriginalSubtitleDocument.OriginalSubtitleFormat;
import com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.Run;
import com.streamarr.transcode.engine.subtitle.SubtitleSource.SubtitleFile;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Subtitle File Extraction Tests")
@Timeout(value = 10, unit = TimeUnit.SECONDS)
class SubtitleExtractorSubtitleFileTest {

  private static final Path SUBRIP_FILE = MEDIA.resolveSibling("Synthetic (2026).fr.srt");
  private static final Path ASS_FILE = MEDIA.resolveSibling("Synthetic (2026).ja.ass");
  private static final Path MOV_TEXT_FILE = MEDIA.resolveSibling("Synthetic (2026).en.mp4");
  private static final Path VOBSUB_FILE = MEDIA.resolveSibling("Synthetic (2026).en.idx");
  private static final Path AUDIO_FILE = MEDIA.resolveSibling("Synthetic (2026).commentary.mka");
  private static final Charset WINDOWS_1251 = Charset.forName("windows-1251");
  private static final int SUBRIP_STREAM = 1;

  private static final String MEDIA_STREAMS =
      """
      {"streams": [
        {"index": 0, "codec_name": "h264", "codec_type": "video"},
        {"index": 1, "codec_name": "subrip", "codec_type": "subtitle"}
      ]}
      """;

  private static final String SUBRIP_FILE_STREAMS =
      """
      {"streams": [{"index": 0, "codec_name": "subrip", "codec_type": "subtitle"}]}
      """;

  private static final String SUBRIP = "1\n00:00:05,000 --> 00:00:06,000\nBonjour\n\n";
  private static final String CONVERTED = "WEBVTT\n\n00:05.000 --> 00:06.000\nBonjour\n\n";
  private static final String DELIVERED = "WEBVTT\n\n00:05.000 --> 00:06.000\nBonjour\n";

  @Test
  @DisplayName("Should extract a SubRip file's stream without moving its cues when it is beside")
  void shouldExtractASubRipFilesStreamWithoutMovingItsCuesWhenItIsBeside()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .probing(SUBRIP_FILE, SUBRIP_FILE_STREAMS)
            .fileDocument(SUBRIP_FILE, utf8(SUBRIP))
            .fileConversion(SUBRIP_FILE, CONVERTED);
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(request(fileTrack(SUBRIP_FILE)).build());

    assertThat(launcher.commands(ATTEMPT_ID))
        .containsExactly(
            ffprobe(MEDIA),
            ffprobe(SUBRIP_FILE),
            ffmpeg(
                "-i", SUBRIP_FILE.toString(), "-map", "0:0", "-c", "copy", "-f", "srt", "pipe:1"),
            ffmpeg("-f", "srt", "-i", "pipe:0", "-c:s", "webvtt", "-f", "webvtt", "pipe:1"));
    assertThat(extraction.tracks())
        .containsExactly(
            ExtractedSubtitleTrack.builder()
                .webVttDocument(DELIVERED)
                .originalDocument(
                    Optional.of(
                        new OriginalSubtitleDocument(OriginalSubtitleFormat.SUBRIP, SUBRIP)))
                .cueCount(1)
                .lostNotUtf8LineCount(0)
                .lostAssDrawingLineCount(0)
                .lostOtherLineCount(0)
                .build());
    assertThat(extraction.fonts()).isEmpty();
  }

  @Test
  @DisplayName("Should read a subtitle file's first subtitle stream when other streams come first")
  void shouldReadASubtitleFilesFirstSubtitleStreamWhenOtherStreamsComeFirst()
      throws InterruptedException {
    var assDocument =
        """
        [Script Info]
        ScriptType: v4.00+

        [Events]
        Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
        Dialogue: 0,0:00:05.00,0:00:06.00,Default,,0,0,0,,Konnichiwa
        """;
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .probing(
                ASS_FILE,
                """
                {"streams": [
                  {"index": 0, "codec_name": "bin_data", "codec_type": "data"},
                  {"index": 1, "codec_name": "ass", "codec_type": "subtitle"},
                  {"index": 2, "codec_name": "subrip", "codec_type": "subtitle"}
                ]}
                """)
            .fileDocument(ASS_FILE, utf8(assDocument))
            .fileConversion(ASS_FILE, "WEBVTT\n\n00:05.000 --> 00:06.000\nKonnichiwa\n\n");
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(request(fileTrack(ASS_FILE)).build());

    assertThat(launcher.commands(ATTEMPT_ID))
        .contains(
            ffmpeg("-i", ASS_FILE.toString(), "-map", "0:1", "-c", "copy", "-f", "ass", "pipe:1"));
    assertThat(extracted(extraction, 0).originalDocument().orElseThrow().format())
        .isEqualTo(OriginalSubtitleFormat.ASS);
  }

  @Test
  @DisplayName("Should repair a subtitle file from its language's code page when it is not UTF-8")
  void shouldRepairASubtitleFileFromItsLanguagesCodePageWhenItIsNotUtf8()
      throws InterruptedException {
    var source =
        join(
            utf8("1\n00:00:05,000 --> 00:00:06,000\n"),
            "Привет".getBytes(WINDOWS_1251),
            utf8("\n\n"));
    var repaired = "1\n00:00:05,000 --> 00:00:06,000\nПривет\n\n";
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .probing(SUBRIP_FILE, SUBRIP_FILE_STREAMS)
            .fileDocument(SUBRIP_FILE, source)
            .fileConversion(SUBRIP_FILE, "WEBVTT\n\n00:05.000 --> 00:06.000\nПривет\n\n");

    var extraction =
        extractor(tools.launcher())
            .extract(request(fileTrack(SUBRIP_FILE).language(Optional.of("ru"))).build());

    assertThat(extracted(extraction, 0).originalDocument().orElseThrow().text())
        .isEqualTo(repaired);
  }

  @Test
  @DisplayName("Should encode a mov_text file to WebVTT and count each cue its decoder rejects")
  void shouldEncodeAMovTextFileToWebVttAndCountEachCueItsDecoderRejects()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .probing(
                MOV_TEXT_FILE,
                """
                {"streams": [
                  {"index": 0, "codec_name": "h264", "codec_type": "video"},
                  {"index": 1, "codec_name": "mov_text", "codec_type": "subtitle"}
                ]}
                """)
            .fileDocument(
                MOV_TEXT_FILE,
                ScriptedProcess.builder()
                    .output(utf8("WEBVTT\n\n00:05.000 --> 00:06.000\nHello\n\n"))
                    .stderr(
                        "[sist#0:1/mov_text @ 0xaaaab48e0a10] [dec:mov_text @ 0xaaaab48e0f20]"
                            + " Error decoding subtitles: Invalid data found when processing"
                            + " input\n"));
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(request(fileTrack(MOV_TEXT_FILE)).build());

    assertThat(launcher.commands(ATTEMPT_ID))
        .containsExactly(
            ffprobe(MEDIA),
            ffprobe(MOV_TEXT_FILE),
            ffmpeg(
                "-i",
                MOV_TEXT_FILE.toString(),
                "-map",
                "0:1",
                "-c:s",
                "webvtt",
                "-max_error_rate",
                "1",
                "-f",
                "webvtt",
                "pipe:1"));
    assertThat(extracted(extraction, 0).webVttDocument())
        .isEqualTo("WEBVTT\n\n00:05.000 --> 00:06.000\nHello\n");
    assertThat(lostLines(extracted(extraction, 0))).containsExactly(1, 0, 0);
  }

  @Test
  @DisplayName(
      "Should fail the track as unavailable without a process when its file did not resolve")
  void shouldFailTheTrackAsUnavailableWithoutAProcessWhenItsFileDidNotResolve()
      throws InterruptedException {
    var tools = new ScriptedSubtitleTools().probing(MEDIA_STREAMS);
    var launcher = tools.launcher();
    var unresolved =
        SubtitleTrackRequest.builder()
            .source(new SubtitleFile(Optional.empty()))
            .language(Optional.empty())
            .rightToLeft(false);

    var extraction = extractor(launcher).extract(request(unresolved).build());

    assertThat(outcomes(extraction)).containsExactly("SOURCE_UNAVAILABLE");
    assertThat(diagnostics(extraction))
        .containsExactly("the subtitle file did not resolve under the source root");
    assertThat(launcher.commands(ATTEMPT_ID)).containsExactly(ffprobe(MEDIA));
  }

  @Test
  @DisplayName("Should fail the track as unavailable when ffprobe cannot find the subtitle file")
  void shouldFailTheTrackAsUnavailableWhenFfprobeCannotFindTheSubtitleFile()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .probeFailing(SUBRIP_FILE, SUBRIP_FILE + ": No such file or directory\n");

    var extraction = extractor(tools.launcher()).extract(request(fileTrack(SUBRIP_FILE)).build());

    assertThat(outcomes(extraction)).containsExactly("SOURCE_UNAVAILABLE");
    assertThat(diagnostics(extraction).getFirst()).contains("No such file or directory");
  }

  @Test
  @DisplayName("Should fail the track when ffprobe cannot read the subtitle file")
  void shouldFailTheTrackWhenFfprobeCannotReadTheSubtitleFile() throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .probeFailing(
                SUBRIP_FILE, SUBRIP_FILE + ": Invalid data found when processing input\n");

    var extraction = extractor(tools.launcher()).extract(request(fileTrack(SUBRIP_FILE)).build());

    assertThat(outcomes(extraction)).containsExactly("EXTRACTION_FAILED");
    assertThat(diagnostics(extraction).getFirst())
        .contains("Invalid data found when processing input");
  }

  @Test
  @DisplayName("Should fail the track when ffprobe writes no stream list for the subtitle file")
  void shouldFailTheTrackWhenFfprobeWritesNoStreamListForTheSubtitleFile()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .probing(SUBRIP_FILE, "{\"streams\": {\"index\": 0}}");

    var extraction = extractor(tools.launcher()).extract(request(fileTrack(SUBRIP_FILE)).build());

    assertThat(outcomes(extraction)).containsExactly("EXTRACTION_FAILED");
    assertThat(diagnostics(extraction)).containsExactly("ffprobe wrote no stream list");
  }

  @Test
  @DisplayName(
      "Should stop ffprobe and fail the track when its output for the file passes the limit")
  void shouldStopFfprobeAndFailTheTrackWhenItsOutputForTheFilePassesTheLimit()
      throws InterruptedException {
    var probe =
        ScriptedProcess.builder()
            .output(new byte[1024 * 1024 + 1])
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var tools = new ScriptedSubtitleTools().probing(MEDIA_STREAMS).probe(SUBRIP_FILE, probe);

    var extraction = extractor(tools.launcher()).extract(request(fileTrack(SUBRIP_FILE)).build());

    assertThat(outcomes(extraction)).containsExactly("EXTRACTION_FAILED");
    assertThat(diagnostics(extraction).getFirst()).contains("1048576");
    assertThat(probe.wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName("Should fail the track as not a subtitle stream when the file holds no subtitle")
  void shouldFailTheTrackAsNotASubtitleStreamWhenTheFileHoldsNoSubtitle()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .probing(
                AUDIO_FILE,
                """
                {"streams": [{"index": 0, "codec_name": "aac", "codec_type": "audio"}]}
                """);
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(request(fileTrack(AUDIO_FILE)).build());

    assertThat(outcomes(extraction)).containsExactly("NOT_A_SUBTITLE_STREAM");
    assertThat(diagnostics(extraction)).containsExactly("the subtitle file has no subtitle stream");
    assertThat(launcher.commands(ATTEMPT_ID)).containsExactly(ffprobe(MEDIA), ffprobe(AUDIO_FILE));
  }

  @Test
  @DisplayName("Should fail the track by its codec when the file's subtitle is an image codec")
  void shouldFailTheTrackByItsCodecWhenTheFilesSubtitleIsAnImageCodec()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .probing(
                VOBSUB_FILE,
                """
                {"streams": [{"index": 0, "codec_name": "dvd_subtitle", "codec_type": "subtitle"}]}
                """);
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(request(fileTrack(VOBSUB_FILE)).build());

    assertThat(outcomes(extraction)).containsExactly("IMAGE_SUBTITLE_CODEC");
    assertThat(diagnostics(extraction).getFirst()).contains("dvd_subtitle");
    assertThat(launcher.commands(ATTEMPT_ID)).containsExactly(ffprobe(MEDIA), ffprobe(VOBSUB_FILE));
  }

  @Test
  @DisplayName("Should fail only the file's track when FFmpeg cannot write the file's document")
  void shouldFailOnlyTheFilesTrackWhenFfmpegCannotWriteTheFilesDocument()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .document(SUBRIP_STREAM, utf8(SUBRIP))
            .conversion(SUBRIP_STREAM, CONVERTED)
            .probing(SUBRIP_FILE, SUBRIP_FILE_STREAMS)
            .fileDocument(
                SUBRIP_FILE,
                ScriptedProcess.builder()
                    .output(new byte[0])
                    .exitCode(1)
                    .stderr("[in#0/srt @ 0xaaaab48e0a10] Error opening input files\n"));

    var extraction =
        extractor(tools.launcher())
            .extract(request(track(SUBRIP_STREAM), fileTrack(SUBRIP_FILE)).build());

    assertThat(outcomes(extraction)).containsExactly("extracted", "EXTRACTION_FAILED");
    assertThat(diagnostics(extraction).getFirst()).contains("Error opening input files");
  }

  @Test
  @DisplayName("Should stop FFmpeg and fail the file's track as too large past twice the limit")
  void shouldStopFfmpegAndFailTheFilesTrackAsTooLargePastTwiceTheLimit()
      throws InterruptedException {
    var document =
        ScriptedProcess.builder()
            .output(utf8("x".repeat(41)))
            .exitTiming(ExitTiming.WHEN_TEST_EXITS);
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .probing(SUBRIP_FILE, SUBRIP_FILE_STREAMS)
            .fileDocument(SUBRIP_FILE, document);
    var request =
        request(fileTrack(SUBRIP_FILE))
            .limits(limits().documentLengthLimit(OptionalLong.of(20)).build())
            .build();

    var extraction = extractor(tools.launcher()).extract(request);

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE");
    assertThat(tools.fileDocumentProcess(SUBRIP_FILE).wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName("Should fail the file's track as too large after 512 MiB when no limit is stated")
  void shouldFailTheFilesTrackAsTooLargeAfter512MibWhenNoLimitIsStated()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .probing(SUBRIP_FILE, SUBRIP_FILE_STREAMS);
    var launcher = tools.launcherWritingWithoutEnd(Run.FILE_DOCUMENT);

    var extraction = extractor(launcher).extract(request(fileTrack(SUBRIP_FILE)).build());

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE");
    assertThat(diagnostics(extraction).getFirst()).contains("536870912");
    assertThat(tools.endlessProcesses()).singleElement().matches(document -> !document.isAlive());
  }

  @Test
  @DisplayName("Should extract each subtitle file when ffprobe cannot read the media file")
  void shouldExtractEachSubtitleFileWhenFfprobeCannotReadTheMediaFile()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probeFailing(MEDIA + ": No such file or directory\n")
            .probing(SUBRIP_FILE, SUBRIP_FILE_STREAMS)
            .fileDocument(SUBRIP_FILE, utf8(SUBRIP))
            .fileConversion(SUBRIP_FILE, CONVERTED);

    var extraction =
        extractor(tools.launcher())
            .extract(request(track(SUBRIP_STREAM), fileTrack(SUBRIP_FILE)).build());

    assertThat(outcomes(extraction)).containsExactly("SOURCE_UNAVAILABLE", "extracted");
  }

  @Test
  @DisplayName("Should extract each subtitle file without a probe of the media file it lacks")
  void shouldExtractEachSubtitleFileWithoutAProbeOfTheMediaFileItLacks()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(SUBRIP_FILE, SUBRIP_FILE_STREAMS)
            .fileDocument(SUBRIP_FILE, utf8(SUBRIP))
            .fileConversion(SUBRIP_FILE, CONVERTED);
    var launcher = tools.launcher();

    var extraction =
        extractor(launcher)
            .extract(
                request(track(SUBRIP_STREAM), fileTrack(SUBRIP_FILE))
                    .mediaFile(Optional.empty())
                    .build());

    assertThat(outcomes(extraction)).containsExactly("SOURCE_UNAVAILABLE", "extracted");
    assertThat(diagnostics(extraction))
        .containsExactly("the media file did not resolve under the source root");
    assertThat(launcher.commands(ATTEMPT_ID)).doesNotContain(ffprobe(MEDIA));
  }

  @ParameterizedTest
  @EnumSource(
      value = Run.class,
      names = {"PROBE", "FILE_DOCUMENT"})
  @DisplayName(
      "Should destroy a subtitle file's silent process that never exits and throw when the"
          + " extraction is interrupted")
  void shouldDestroyASubtitleFilesSilentProcessThatNeverExitsAndThrowWhenTheExtractionIsInterrupted(
      Run kind) throws InterruptedException, ExecutionException {
    var stalled = stalled();
    var tools = new ScriptedSubtitleTools().probing(SUBRIP_FILE, SUBRIP_FILE_STREAMS);
    var extractor = extractor(tools.launcherStarting(kind, stalled));
    // Without a media file, the subtitle file's probe is the extraction's first ffprobe run.
    var request = request(fileTrack(SUBRIP_FILE)).mediaFile(Optional.empty()).build();

    var thrown = interruptedWhileAwaiting(extractor, request, stalled);

    assertThat(thrown).isInstanceOf(InterruptedException.class);
    assertThat(stalled.wasDestroyedForcibly()).isTrue();
    assertThat(stalled.isAlive()).isFalse();
  }

  @Test
  @DisplayName("Should keep the request's order when subtitle files and media streams mix")
  void shouldKeepTheRequestsOrderWhenSubtitleFilesAndMediaStreamsMix() throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .document(SUBRIP_STREAM, utf8(SUBRIP))
            .conversion(SUBRIP_STREAM, CONVERTED)
            .probing(SUBRIP_FILE, SUBRIP_FILE_STREAMS)
            .fileDocument(SUBRIP_FILE, utf8(SUBRIP))
            .fileConversion(SUBRIP_FILE, CONVERTED)
            .probing(
                AUDIO_FILE,
                """
                {"streams": [{"index": 0, "codec_name": "aac", "codec_type": "audio"}]}
                """);

    var extraction =
        extractor(tools.launcher())
            .extract(
                request(fileTrack(AUDIO_FILE), track(SUBRIP_STREAM), fileTrack(SUBRIP_FILE))
                    .build());

    assertThat(outcomes(extraction))
        .containsExactly("NOT_A_SUBTITLE_STREAM", "extracted", "extracted");
  }

  private static List<String> ffprobe(Path file) {
    return List.of(
        "nice",
        "-n",
        "19",
        FFPROBE,
        "-v",
        "error",
        "-show_entries",
        "stream=index,codec_type,codec_name,extradata_size:stream_tags=filename,mimetype",
        "-of",
        "json",
        file.toString());
  }

  private static List<String> ffmpeg(String... arguments) {
    var command =
        new ArrayList<>(List.of("nice", "-n", "19", FFMPEG, "-nostdin", "-v", "error", "-copyts"));
    command.addAll(List.of(arguments));
    return command;
  }

  private static List<String> diagnostics(SubtitleExtraction extraction) {
    return extraction.tracks().stream()
        .flatMap(
            result ->
                result instanceof FailedSubtitleTrack failed
                    ? Stream.of(failed.diagnostic())
                    : Stream.empty())
        .toList();
  }
}
