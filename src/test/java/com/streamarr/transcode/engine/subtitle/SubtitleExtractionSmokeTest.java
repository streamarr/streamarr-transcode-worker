package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.join;
import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.utf8;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.fileTrack;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.limits;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.lostLines;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.track;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.ProcessBuilderLauncher;
import com.streamarr.transcode.engine.subtitle.OriginalSubtitleDocument.OriginalSubtitleFormat;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

// Every media file is synthesized here with the FFmpeg and ffprobe on PATH.
@Tag("SmokeTest")
@DisplayName("Subtitle Extraction Smoke Tests")
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class SubtitleExtractionSmokeTest {

  private static final Charset WINDOWS_1251 = Charset.forName("windows-1251");
  private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");
  private static final List<String> VIDEO =
      List.of("-f", "lavfi", "-i", "testsrc=size=64x36:rate=12:duration=8");
  private static final List<String> H264 = List.of("-c:v", "libx264", "-preset", "ultrafast");

  private static final int WINDOWS_1252_SUBRIP = 1;
  private static final int WINDOWS_1251_SUBRIP = 2;
  private static final int ASS = 3;
  private static final int WEBVTT = 4;
  private static final int CUELESS_SUBRIP = 5;
  private static final int BLANK_LINE_ASS = 6;
  private static final int BLANK_LINE_SUBRIP = 7;
  private static final int SUBTITLE_AHEAD_OF_VIDEO = 1;
  private static final int MOV_TEXT = 1;

  private static final String ASS_DOCUMENT =
      """
      [Script Info]
      ScriptType: v4.00+

      [V4+ Styles]
      Format: Name, Fontname, Fontsize, PrimaryColour, Bold, Alignment, MarginL, MarginR, MarginV
      Style: Default,Arial,20,&H00FFFFFF,0,2,10,10,10

      [Events]
      Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
      Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hard\\hspace
      Dialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,{\\p1}m 0 0 l 10 0 10 10{\\p0}
      Dialogue: 0,0:00:05.00,0:00:06.00,Default,,0,0,0,,{\\p1}m 0 0 l 10 0 10 10{\\p0}Sign
      """;

  // Each dialogue breaks a line twice, and the first breaks before a line shaped like a timing
  // line.
  private static final String BLANK_LINE_ASS_DOCUMENT =
      """
      [Script Info]
      ScriptType: v4.00+

      [V4+ Styles]
      Format: Name, Fontname, Fontsize, PrimaryColour, Bold, Alignment, MarginL, MarginR, MarginV
      Style: Default,Arial,20,&H00FFFFFF,0,2,10,10,10

      [Events]
      Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
      Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,First\\N\\N00:05.000 --> 00:06.000\\NSecond
      Dialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,Line one\\N\\NLine two
      """;

  private static final String BLANK_LINE_SUBRIP_DOCUMENT =
      """
      1
      00:00:01,000 --> 00:00:02,000
      First<br><br>00:05.000 --> 00:06.000<br>Second

      2
      00:00:03,000 --> 00:00:04,000
      Line one\\N\\N00:07.000 --> 00:08.000

      """;

  private static final String WEBVTT_DOCUMENT =
      """
      WEBVTT

      intro
      00:00:01.000 --> 00:00:02.000 line:10% align:start
      <v Bob>Hi &amp; <i>you</i> & me <3</v>

      00:00:03.000 --> 00:00:04.000
      <ruby>漢<rt>kan</rt></ruby> &lrm;x
      """;

  // Synthetic bytes stand in for fonts: the font rule reads only the media type and file name.
  private static final byte[] TRUETYPE = utf8("synthetic TrueType ".repeat(150));
  private static final byte[] OPENTYPE = utf8("synthetic OpenType ".repeat(54));
  private static final int FONTS_SUBRIP = 1;
  private static final int TRUETYPE_ATTACHMENT = 2;
  private static final int OPENTYPE_ATTACHMENT = 3;

  @TempDir static Path root;
  private static Path library;
  private static Path subtitleAheadOfVideo;
  private static Path movText;
  private static Path mediaWithFonts;

  @BeforeAll
  static void synthesizeMedia() throws Exception {
    library = synthesizeLibrary();
    subtitleAheadOfVideo = synthesizeSubtitleAheadOfVideo();
    movText = synthesizeMovTextWithACueThatIsNotUtf8();
    mediaWithFonts = synthesizeMediaWithFonts();
  }

  @Test
  @DisplayName(
      "Should keep a subtitle file's cue times when the media file starts at 601.4 seconds")
  void shouldKeepASubtitleFilesCueTimesWhenTheMediaFileStartsAt6014Seconds() throws Exception {
    var subtitleFile =
        write(
            "beside.ru.srt",
            join(
                utf8("1\n00:00:05,000 --> 00:00:06,000\n"),
                "Привет, мир".getBytes(WINDOWS_1251),
                utf8("\n\n")));

    var track = extractedTrack(library, fileTrack(subtitleFile).language(Optional.of("ru")));

    assertThat(track.webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            00:05.000 --> 00:06.000
            Привет, мир
            """);
    assertThat(track.originalDocument().orElseThrow().text()).contains("Привет, мир");
  }

  @Test
  @DisplayName("Should read a UTF-16 subtitle file when it starts with a byte order mark")
  void shouldReadAUtf16SubtitleFileWhenItStartsWithAByteOrderMark() throws Exception {
    var text = "Über 日本";
    var cue =
        """
        1
        00:00:01,000 --> 00:00:02,000
        %s

        """
            .formatted(text);
    var littleEndian =
        write(
            "utf-16le.srt",
            join(new byte[] {(byte) 0xFF, (byte) 0xFE}, cue.getBytes(StandardCharsets.UTF_16LE)));
    var bigEndian =
        write(
            "utf-16be.srt",
            join(new byte[] {(byte) 0xFE, (byte) 0xFF}, cue.getBytes(StandardCharsets.UTF_16BE)));

    var extraction = extract(library, fileTrack(littleEndian), fileTrack(bigEndian));

    assertThat(extraction.tracks())
        .allSatisfy(
            result ->
                assertThat(result)
                    .isInstanceOfSatisfying(
                        ExtractedSubtitleTrack.class,
                        extracted ->
                            assertThat(extracted.webVttDocument()).isEqualTo(oneCue(text))))
        .hasSize(2);
  }

  @Test
  @DisplayName(
      "Should deliver the media file's fonts when a subtitle file delivers an ASS document")
  void shouldDeliverTheMediaFilesFontsWhenASubtitleFileDeliversAnAssDocument() throws Exception {
    var subtitleFile = write("beside.ja.ass", utf8(ASS_DOCUMENT));

    var extraction = extract(mediaWithFonts, fileTrack(subtitleFile));

    assertThat(extraction.tracks().getFirst()).isInstanceOf(ExtractedSubtitleTrack.class);
    assertThat(extraction.fonts())
        .containsExactly(
            SubtitleFont.builder()
                .streamIndex(TRUETYPE_ATTACHMENT)
                .fileName(Optional.of("Synthetic.ttf"))
                .mediaType(Optional.of("font/ttf"))
                .result(new ExtractedSubtitleFont(ByteBuffer.wrap(TRUETYPE)))
                .build(),
            SubtitleFont.builder()
                .streamIndex(OPENTYPE_ATTACHMENT)
                .fileName(Optional.of("Fallback.OTF"))
                .mediaType(Optional.of("application/octet-stream"))
                .result(new ExtractedSubtitleFont(ByteBuffer.wrap(OPENTYPE)))
                .build());
  }

  @Test
  @DisplayName("Should read no font when the report holds no ASS document")
  void shouldReadNoFontWhenTheReportHoldsNoAssDocument() throws Exception {
    var extraction = extract(mediaWithFonts, track(FONTS_SUBRIP));

    assertThat(extraction.tracks().getFirst()).isInstanceOf(ExtractedSubtitleTrack.class);
    assertThat(extraction.fonts()).isEmpty();
  }

  @Test
  @DisplayName("Should count a mov_text file's cue as not UTF-8 when FFmpeg's decoder rejects it")
  void shouldCountAMovTextFilesCueAsNotUtf8WhenFfmpegsDecoderRejectsIt() throws Exception {
    var track = extractedTrack(library, fileTrack(movText));

    assertThat(track.webVttDocument()).isEqualTo(oneCue("Hello"));
    assertThat(lostLines(track)).containsExactly(1, 0, 0);
  }

  @Test
  @DisplayName("Should fail a subtitle file's track by its file when the file holds no subtitle")
  void shouldFailASubtitleFilesTrackByItsFileWhenTheFileHoldsNoSubtitle() throws Exception {
    var audio = root.resolve("commentary.mka");
    ffmpeg(List.of("-f", "lavfi", "-i", "anullsrc=r=8000:cl=mono", "-t", "1", audio.toString()));

    var extraction = extract(library, fileTrack(audio), fileTrack(root.resolve("missing.srt")));

    assertThat(extraction.tracks())
        .extracting(result -> ((FailedSubtitleTrack) result).reason())
        .containsExactly(
            SubtitleTrackFailureReason.NOT_A_SUBTITLE_STREAM,
            SubtitleTrackFailureReason.SOURCE_UNAVAILABLE);
  }

  @Test
  @DisplayName("Should place each cue on media time when the media file starts at 601.4 seconds")
  void shouldPlaceEachCueOnMediaTimeWhenTheMediaFileStartsAt6014Seconds() throws Exception {
    var track = extractedTrack(library, track(WINDOWS_1252_SUBRIP));

    assertThat(track.webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            00:01.000 --> 00:02.000
            Café crème

            00:03.000 --> 00:04.000
            Tom &amp; Jerry
            """);
    assertThat(track.originalDocument())
        .contains(
            new OriginalSubtitleDocument(
                OriginalSubtitleFormat.SUBRIP,
                """
                1
                00:00:01,000 --> 00:00:02,000
                Café crème

                2
                00:00:03,000 --> 00:00:04,000
                Tom & Jerry

                """));
    assertThat(lostLines(track)).containsExactly(0, 0, 0);
  }

  @Test
  @DisplayName("Should repair a SubRip track from its language's code page when it is not UTF-8")
  void shouldRepairASubRipTrackFromItsLanguagesCodePageWhenItIsNotUtf8() throws Exception {
    var track = extractedTrack(library, track(WINDOWS_1251_SUBRIP).language(Optional.of("ru")));

    assertThat(track.webVttDocument()).isEqualTo(oneCue("Привет, мир"));
    assertThat(track.originalDocument().orElseThrow().text()).contains("Привет, мир");
  }

  @Test
  @DisplayName("Should deliver an ASS track without its drawings when a dialogue only draws")
  void shouldDeliverAnAssTrackWithoutItsDrawingsWhenADialogueOnlyDraws() throws Exception {
    var track = extractedTrack(library, track(ASS));

    assertThat(track.webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            00:01.000 --> 00:02.000
            Hard\u00A0space

            00:05.000 --> 00:06.000
            Sign
            """);
    assertThat(track.cueCount()).isEqualTo(2);
    assertThat(lostLines(track)).containsExactly(0, 1, 0);
    assertThat(track.originalDocument().orElseThrow().format())
        .isEqualTo(OriginalSubtitleFormat.ASS);
    assertThat(track.originalDocument().orElseThrow().text().lines())
        .anyMatch(line -> line.endsWith(",,Hard\\hspace"))
        .anyMatch(line -> line.endsWith(",,{\\p1}m 0 0 l 10 0 10 10{\\p0}"));
  }

  @Test
  @DisplayName(
      "Should deliver each ASS dialogue as one cue when it breaks a line twice before a timing line")
  void shouldDeliverEachAssDialogueAsOneCueWhenItBreaksALineTwiceBeforeATimingLine()
      throws Exception {
    var track = extractedTrack(library, track(BLANK_LINE_ASS));

    assertThat(track.webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            00:01.000 --> 00:02.000
            First
            00:05.000 --&gt; 00:06.000
            Second

            00:03.000 --> 00:04.000
            Line one
            Line two
            """);
    assertThat(track.cueCount()).isEqualTo(2);
    assertThat(lostLines(track)).containsExactly(0, 0, 0);
    assertThat(track.originalDocument().orElseThrow().text().lines())
        .anyMatch(line -> line.endsWith(",,First\\N\\N00:05.000 --> 00:06.000\\NSecond"));
  }

  @Test
  @DisplayName(
      "Should deliver each SubRip cue as one cue when it breaks a line twice before a timing line")
  void shouldDeliverEachSubRipCueAsOneCueWhenItBreaksALineTwiceBeforeATimingLine()
      throws Exception {
    var track = extractedTrack(library, track(BLANK_LINE_SUBRIP));

    assertThat(track.webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            00:01.000 --> 00:02.000
            First
            00:05.000 --&gt; 00:06.000
            Second

            00:03.000 --> 00:04.000
            Line one
            00:07.000 --&gt; 00:08.000
            """);
    assertThat(track.cueCount()).isEqualTo(2);
    assertThat(lostLines(track)).containsExactly(0, 0, 0);
    assertThat(track.originalDocument())
        .contains(
            new OriginalSubtitleDocument(
                OriginalSubtitleFormat.SUBRIP, BLANK_LINE_SUBRIP_DOCUMENT));
  }

  @Test
  @DisplayName("Should keep each cue's settings, spans and references when the track is WebVTT")
  void shouldKeepEachCuesSettingsSpansAndReferencesWhenTheTrackIsWebVtt() throws Exception {
    var track = extractedTrack(library, track(WEBVTT));

    assertThat(track.webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            intro
            00:01.000 --> 00:02.000 line:10% align:start
            <v Bob>Hi &amp; <i>you</i> &amp; me &lt;3</v>

            00:03.000 --> 00:04.000
            <ruby>漢<rt>kan</rt></ruby> &lrm;x
            """);
    assertThat(track.originalDocument()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should deliver an empty document and an empty original when a SubRip track has no cue")
  void shouldDeliverAnEmptyDocumentAndAnEmptyOriginalWhenASubRipTrackHasNoCue() throws Exception {
    var track = extractedTrack(library, track(CUELESS_SUBRIP));

    assertThat(track.webVttDocument()).isEqualTo("WEBVTT\n");
    assertThat(track.cueCount()).isZero();
    assertThat(track.originalDocument())
        .contains(new OriginalSubtitleDocument(OriginalSubtitleFormat.SUBRIP, ""));
  }

  @Test
  @DisplayName("Should clamp the cues to media time zero when a subtitle starts ahead of the video")
  void shouldClampTheCuesToMediaTimeZeroWhenASubtitleStartsAheadOfTheVideo() throws Exception {
    var track = extractedTrack(subtitleAheadOfVideo, track(SUBTITLE_AHEAD_OF_VIDEO));

    assertThat(track.webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            00:00.000 --> 00:00.500
            spans zero

            00:02.000 --> 00:03.000
            after zero
            """);
    assertThat(lostLines(track)).containsExactly(0, 0, 0);
  }

  @Test
  @DisplayName("Should count a mov_text cue as not UTF-8 when FFmpeg's decoder rejects it")
  void shouldCountAMovTextCueAsNotUtf8WhenFfmpegsDecoderRejectsIt() throws Exception {
    var track = extractedTrack(movText, track(MOV_TEXT));

    assertThat(track.webVttDocument()).isEqualTo(oneCue("Hello"));
    assertThat(lostLines(track)).containsExactly(1, 0, 0);
  }

  @Test
  @DisplayName("Should fail every track as unavailable when the media file does not exist")
  void shouldFailEveryTrackAsUnavailableWhenTheMediaFileDoesNotExist() throws Exception {
    var extraction =
        extract(root.resolve("missing.mkv"), track(WINDOWS_1252_SUBRIP), track(WEBVTT));

    assertThat(extraction.tracks())
        .allSatisfy(
            result ->
                assertThat(result)
                    .isInstanceOfSatisfying(
                        FailedSubtitleTrack.class,
                        failed ->
                            assertThat(failed.reason())
                                .isEqualTo(SubtitleTrackFailureReason.SOURCE_UNAVAILABLE)))
        .hasSize(2);
  }

  // Every track's cues start 601.4 s into the file, where the video starts.
  private static Path synthesizeLibrary() throws Exception {
    var windows1252 =
        write(
            "windows-1252.srt",
            join(
                utf8("1\n00:00:01,000 --> 00:00:02,000\n"),
                "Café crème".getBytes(WINDOWS_1252),
                utf8("\n\n2\n00:00:03,000 --> 00:00:04,000\nTom & Jerry\n\n")));
    var windows1251 =
        write(
            "windows-1251.srt",
            join(
                utf8("1\n00:00:01,000 --> 00:00:02,000\n"),
                "Привет, мир".getBytes(WINDOWS_1251),
                utf8("\n\n")));
    var ass = write("styled.ass", utf8(ASS_DOCUMENT));
    var webVtt = write("cues.vtt", utf8(WEBVTT_DOCUMENT));
    var cueless = write("cueless.srt", new byte[0]);
    var blankLineAss = write("blank-line.ass", utf8(BLANK_LINE_ASS_DOCUMENT));
    var blankLineSubRip = write("blank-line.srt", utf8(BLANK_LINE_SUBRIP_DOCUMENT));
    var media = root.resolve("library.mkv");
    var arguments = new ArrayList<>(VIDEO);
    arguments.addAll(List.of("-i", windows1252.toString(), "-i", windows1251.toString()));
    arguments.addAll(List.of("-i", ass.toString(), "-i", webVtt.toString()));
    arguments.addAll(List.of("-f", "srt", "-i", cueless.toString()));
    arguments.addAll(List.of("-i", blankLineAss.toString(), "-i", blankLineSubRip.toString()));
    arguments.addAll(List.of("-map", "0:v", "-map", "1", "-map", "2", "-map", "3", "-map", "4"));
    arguments.addAll(List.of("-map", "5", "-map", "6", "-map", "7", "-c:s", "copy"));
    arguments.addAll(H264);
    arguments.addAll(List.of("-output_ts_offset", "601.4", media.toString()));
    ffmpeg(arguments);
    return media;
  }

  // The video starts 5 s into the file, so media time zero is there: the first cue ends before it
  // and the second spans it.
  private static Path synthesizeSubtitleAheadOfVideo() throws Exception {
    var webVtt =
        write(
            "ahead.vtt",
            utf8(
                """
                WEBVTT

                00:00:01.000 --> 00:00:02.000
                before zero

                00:00:04.500 --> 00:00:05.500
                spans zero

                00:00:07.000 --> 00:00:08.000
                after zero
                """));
    var media = root.resolve("ahead.mkv");
    var arguments = new ArrayList<>(List.of("-itsoffset", "5"));
    arguments.addAll(VIDEO);
    arguments.addAll(List.of("-i", webVtt.toString(), "-map", "0:v", "-map", "1", "-c:s", "copy"));
    arguments.addAll(H264);
    arguments.add(media.toString());
    ffmpeg(arguments);
    return media;
  }

  // FFmpeg's mov_text encoder writes only UTF-8, so the second cue's last byte is replaced after.
  private static Path synthesizeMovTextWithACueThatIsNotUtf8() throws Exception {
    var subRip =
        write(
            "mov_text.srt",
            utf8(
                "1\n00:00:01,000 --> 00:00:02,000\nHello\n\n2\n00:00:03,000 --> 00:00:04,000\nMARK\n\n"));
    var media = root.resolve("mov_text.mp4");
    var arguments = new ArrayList<>(VIDEO);
    arguments.addAll(List.of("-i", subRip.toString(), "-map", "0:v", "-map", "1"));
    arguments.addAll(List.of("-c:s", "mov_text"));
    arguments.addAll(H264);
    arguments.add(media.toString());
    ffmpeg(arguments);
    var bytes = Files.readAllBytes(media);
    var mark = Collections.indexOfSubList(boxed(bytes), boxed(utf8("MARK")));
    assertThat(mark).as("the cue text in the MP4 file").isNotNegative();
    bytes[mark + 3] = (byte) 0xE9;
    Files.write(media, bytes);
    return media;
  }

  // A SubRip track and three attachments, two of them fonts; the video starts 601.4 s in.
  private static Path synthesizeMediaWithFonts() throws Exception {
    var subRip = write("hello.srt", utf8("1\n00:00:01,000 --> 00:00:02,000\nHello\n\n"));
    var trueType = write("Synthetic.ttf", TRUETYPE);
    var openType = write("Fallback.OTF", OPENTYPE);
    var notes = write("notes.txt", utf8("plain notes"));
    var media = root.resolve("fonts.mkv");
    var arguments = new ArrayList<>(VIDEO);
    arguments.addAll(List.of("-i", subRip.toString(), "-map", "0:v", "-map", "1", "-c:s", "copy"));
    arguments.addAll(H264);
    arguments.addAll(List.of("-attach", trueType.toString(), "-attach", openType.toString()));
    arguments.addAll(List.of("-attach", notes.toString(), "-metadata:s:t:0", "mimetype=font/ttf"));
    arguments.addAll(List.of("-metadata:s:t:1", "mimetype=application/octet-stream"));
    arguments.addAll(List.of("-metadata:s:t:2", "mimetype=text/plain"));
    arguments.addAll(List.of("-output_ts_offset", "601.4", media.toString()));
    ffmpeg(arguments);
    return media;
  }

  private static ExtractedSubtitleTrack extractedTrack(
      Path media, SubtitleTrackRequest.SubtitleTrackRequestBuilder track) throws Exception {
    var result = extract(media, track).tracks().getFirst();
    assertThat(result).isInstanceOf(ExtractedSubtitleTrack.class);
    return (ExtractedSubtitleTrack) result;
  }

  private static SubtitleExtraction extract(
      Path media, SubtitleTrackRequest.SubtitleTrackRequestBuilder... tracks) throws Exception {
    var request =
        SubtitleExtractionRequest.builder()
            .attemptId(UUID.randomUUID())
            .mediaFile(Optional.of(media))
            .tracks(
                List.of(tracks).stream()
                    .map(SubtitleTrackRequest.SubtitleTrackRequestBuilder::build)
                    .toList())
            .limits(limits().build())
            .build();
    return SubtitleExtractor.builder()
        .launcher(new ProcessBuilderLauncher())
        .ffmpegPath("ffmpeg")
        .ffprobePath("ffprobe")
        .build()
        .extract(request);
  }

  private static String oneCue(String text) {
    return """
        WEBVTT

        00:01.000 --> 00:02.000
        %s
        """
        .formatted(text);
  }

  private static Path write(String name, byte[] bytes) throws Exception {
    return Files.write(root.resolve(name), bytes);
  }

  private static List<Byte> boxed(byte[] bytes) {
    var boxed = new ArrayList<Byte>(bytes.length);
    for (var value : bytes) {
      boxed.add(value);
    }

    return boxed;
  }

  private static void ffmpeg(List<String> arguments) throws Exception {
    var command = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-y", "-v", "error"));
    command.addAll(arguments);
    var errors = root.resolve("ffmpeg-" + System.nanoTime() + ".log");
    var process =
        new ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(errors.toFile())
            .start();
    assertThat(process.waitFor(1, TimeUnit.MINUTES)).as("FFmpeg exits").isTrue();
    assertThat(process.exitValue()).as(Files.readString(errors)).isZero();
  }
}
