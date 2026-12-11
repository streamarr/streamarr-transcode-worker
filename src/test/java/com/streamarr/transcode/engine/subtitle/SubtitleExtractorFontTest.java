package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.FFMPEG;
import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.FFPROBE;
import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.utf8;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.ATTEMPT_ID;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.MEDIA;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.extractor;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.fileTrack;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.interruptedWhileAwaiting;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.limits;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.outcomes;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.request;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.stalled;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.track;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.Run;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Subtitle Font Tests")
@Timeout(value = 10, unit = TimeUnit.SECONDS)
class SubtitleExtractorFontTest {

  private static final Path ASS_FILE = MEDIA.resolveSibling("Synthetic (2026).ja.ass");
  private static final int ASS = 1;
  private static final int SUBRIP = 2;
  private static final int TRUETYPE = 3;
  private static final int OPENTYPE = 4;
  private static final int NOTES = 5;

  // The fonts' lengths are the attachments' own; their bytes need not be a font.
  private static final String MEDIA_STREAMS =
      """
      {"streams": [
        {"index": 0, "codec_name": "h264", "codec_type": "video", "extradata_size": 45},
        {"index": 1, "codec_name": "ass", "codec_type": "subtitle", "extradata_size": 486},
        {"index": 2, "codec_name": "subrip", "codec_type": "subtitle"},
        {"index": 3, "codec_type": "attachment", "extradata_size": 3000,
         "tags": {"filename": "Synthetic.ttf", "mimetype": "font/ttf"}},
        {"index": 4, "codec_type": "attachment", "extradata_size": 1028,
         "tags": {"filename": "Fallback.OTF", "mimetype": "application/octet-stream"}},
        {"index": 5, "codec_type": "attachment", "extradata_size": 11,
         "tags": {"filename": "notes.txt", "mimetype": "text/plain"}}
      ]}
      """;

  private static final String ASS_DOCUMENT =
      """
      [Script Info]
      ScriptType: v4.00+

      [Events]
      Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
      Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hello
      """;
  private static final String ONE_CUE = "WEBVTT\n\n00:01.000 --> 00:02.000\nHello\n\n";
  private static final String SUBRIP_DOCUMENT = "1\n00:00:01,000 --> 00:00:02,000\nHello\n\n";

  private static final byte[] TRUETYPE_BYTES = bytes(3000, 0x54);
  private static final byte[] OPENTYPE_BYTES = bytes(1028, 0x4F);

  @Test
  @DisplayName("Should deliver each font attachment when the report holds an ASS document")
  void shouldDeliverEachFontAttachmentWhenTheReportHoldsAnAssDocument()
      throws InterruptedException {
    var tools = assTrackWithFonts();
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(request(track(ASS)).build());

    assertThat(extraction.fonts())
        .containsExactly(
            SubtitleFont.builder()
                .streamIndex(TRUETYPE)
                .fileName(Optional.of("Synthetic.ttf"))
                .mediaType(Optional.of("font/ttf"))
                .result(new ExtractedSubtitleFont(ByteBuffer.wrap(TRUETYPE_BYTES)))
                .build(),
            SubtitleFont.builder()
                .streamIndex(OPENTYPE)
                .fileName(Optional.of("Fallback.OTF"))
                .mediaType(Optional.of("application/octet-stream"))
                .result(new ExtractedSubtitleFont(ByteBuffer.wrap(OPENTYPE_BYTES)))
                .build());
    assertThat(launcher.commands(ATTEMPT_ID)).endsWith(fontDump(TRUETYPE), fontDump(OPENTYPE));
  }

  @Test
  @DisplayName("Should list the media file's attachments in a probe of their own before its fonts")
  void shouldListTheMediaFilesAttachmentsInAProbeOfTheirOwnBeforeItsFonts()
      throws InterruptedException {
    var launcher = assTrackWithFonts().launcher();

    extractor(launcher).extract(request(track(ASS)).build());

    assertThat(launcher.commands(ATTEMPT_ID))
        .endsWith(attachmentProbe(), fontDump(TRUETYPE), fontDump(OPENTYPE));
  }

  @Test
  @DisplayName(
      "Should fail each attachment as an unreadable font and keep the track when its listing"
          + " passes the limit")
  void shouldFailEachAttachmentAsAnUnreadableFontAndKeepTheTrackWhenItsListingPassesTheLimit()
      throws InterruptedException {
    var tools = assTrackWithFonts();
    var launcher = tools.launcherWritingWithoutEnd(Run.ATTACHMENT_PROBE);

    var extraction = extractor(launcher).extract(request(track(ASS)).build());

    assertThat(outcomes(extraction)).containsExactly("extracted");
    assertThat(extraction.fonts())
        .containsExactly(
            unreadable(TRUETYPE, "ffprobe wrote more than 1048576 bytes"),
            unreadable(OPENTYPE, "ffprobe wrote more than 1048576 bytes"),
            unreadable(NOTES, "ffprobe wrote more than 1048576 bytes"));
    assertThat(tools.endlessProcesses()).singleElement().matches(process -> !process.isAlive());
  }

  @Test
  @DisplayName(
      "Should fail each attachment as an unreadable font and keep the track when its listing fails")
  void shouldFailEachAttachmentAsAnUnreadableFontAndKeepTheTrackWhenItsListingFails()
      throws InterruptedException {
    var tools =
        assTrackWithFonts()
            .attachmentProbe(
                ScriptedProcess.builder()
                    .output(utf8("{\n\n}\n"))
                    .exitCode(1)
                    .stderr("Synthetic (2026).mkv: Invalid data found when processing input\n")
                    .build());

    var extraction = extractor(tools.launcher()).extract(request(track(ASS)).build());

    assertThat(outcomes(extraction)).containsExactly("extracted");
    assertThat(extraction.fonts())
        .extracting(SubtitleFont::streamIndex, SubtitleFont::fileName, SubtitleFont::mediaType)
        .containsExactly(
            tuple(TRUETYPE, Optional.empty(), Optional.empty()),
            tuple(OPENTYPE, Optional.empty(), Optional.empty()),
            tuple(NOTES, Optional.empty(), Optional.empty()));
    assertThat(extraction.fonts())
        .extracting(SubtitleFont::result)
        .allSatisfy(
            result ->
                assertThat(result)
                    .isInstanceOfSatisfying(
                        FailedSubtitleFont.class,
                        failed -> {
                          assertThat(failed.reason())
                              .isEqualTo(SubtitleFontFailureReason.UNREADABLE);
                          assertThat(failed.diagnostic()).contains("Invalid data found");
                        }));
  }

  @Test
  @DisplayName("Should read no font when the request holds no ASS track")
  void shouldReadNoFontWhenTheRequestHoldsNoAssTrack() throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(MEDIA_STREAMS)
            .document(SUBRIP, utf8(SUBRIP_DOCUMENT))
            .conversion(SUBRIP, ONE_CUE);
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(request(track(SUBRIP)).build());

    assertThat(extraction.fonts()).isEmpty();
    assertThat(launcher.commands(ATTEMPT_ID)).noneMatch(SubtitleExtractorFontTest::isFontDump);
  }

  @Test
  @DisplayName("Should read no font from a stream that is not an attachment when its tag names one")
  void shouldReadNoFontFromAStreamThatIsNotAnAttachmentWhenItsTagNamesOne()
      throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probing(
                """
                {"streams": [
                  {"index": 0, "codec_name": "h264", "codec_type": "video",
                   "tags": {"filename": "Misleading.ttf"}},
                  {"index": 1, "codec_name": "ass", "codec_type": "subtitle"}
                ]}
                """)
            .document(ASS, utf8(ASS_DOCUMENT))
            .conversion(ASS, ONE_CUE);
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(request(track(ASS)).build());

    assertThat(extraction.fonts()).isEmpty();
    assertThat(launcher.commands(ATTEMPT_ID)).noneMatch(SubtitleExtractorFontTest::isFontDump);
  }

  @Test
  @DisplayName("Should deliver each font attachment when the ASS track fails")
  void shouldDeliverEachFontAttachmentWhenTheAssTrackFails() throws InterruptedException {
    var tools =
        assTrackWithFonts()
            .document(
                ASS,
                ScriptedSubtitleTools.readingInput()
                    .exitCode(1)
                    .stderr("[in#0/matroska @ 0xaaaab48e0a10] Error opening input files\n"));

    var extraction = extractor(tools.launcher()).extract(request(track(ASS)).build());

    assertThat(outcomes(extraction)).containsExactly("EXTRACTION_FAILED");
    assertThat(extraction.fonts()).extracting(SubtitleFont::streamIndex).containsExactly(3, 4);
  }

  @Test
  @DisplayName(
      "Should deliver each font attachment when the ASS track's document is longer than the"
          + " document length limit")
  void shouldDeliverEachFontAttachmentWhenTheAssTracksDocumentIsLongerThanTheDocumentLimit()
      throws InterruptedException {
    var limit = OptionalLong.of(utf8(ASS_DOCUMENT).length - 1L);
    var request = request(track(ASS)).limits(limits().documentLengthLimit(limit).build()).build();

    var extraction = extractor(assTrackWithFonts().launcher()).extract(request);

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE");
    assertThat(extraction.fonts()).extracting(SubtitleFont::streamIndex).containsExactly(3, 4);
  }

  @Test
  @DisplayName(
      "Should deliver each font attachment when the ASS track's pass writes past its output limit")
  void shouldDeliverEachFontAttachmentWhenTheAssTracksPassWritesPastItsOutputLimit()
      throws InterruptedException {
    var tools = assTrackWithFonts();
    var launcher = tools.launcherWritingWithoutEnd(Run.PASS);
    var request =
        request(track(ASS)).limits(limits().documentLengthLimit(OptionalLong.of(1)).build());

    var extraction = extractor(launcher).extract(request.build());

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE");
    assertThat(extraction.fonts()).extracting(SubtitleFont::streamIndex).containsExactly(3, 4);
  }

  @Test
  @DisplayName("Should deliver the media file's fonts when a subtitle file's ASS track fails")
  void shouldDeliverTheMediaFilesFontsWhenASubtitleFilesAssTrackFails()
      throws InterruptedException {
    var tools =
        assTrackWithFonts()
            .probing(
                ASS_FILE,
                """
                {"streams": [{"index": 0, "codec_name": "ass", "codec_type": "subtitle"}]}
                """)
            .fileDocument(
                ASS_FILE,
                ScriptedProcess.builder()
                    .output(new byte[0])
                    .exitCode(1)
                    .stderr(ASS_FILE + ": Invalid data found when processing input\n"));

    var extraction = extractor(tools.launcher()).extract(request(fileTrack(ASS_FILE)).build());

    assertThat(outcomes(extraction)).containsExactly("EXTRACTION_FAILED");
    assertThat(extraction.fonts()).extracting(SubtitleFont::streamIndex).containsExactly(3, 4);
  }

  @Test
  @DisplayName("Should read each font once when two ASS documents name the media file's fonts")
  void shouldReadEachFontOnceWhenTwoAssDocumentsNameTheMediaFilesFonts()
      throws InterruptedException {
    var tools =
        assTrackWithFonts()
            .probing(
                ASS_FILE,
                """
                {"streams": [{"index": 0, "codec_name": "ass", "codec_type": "subtitle"}]}
                """)
            .fileDocument(ASS_FILE, utf8(ASS_DOCUMENT))
            .fileConversion(ASS_FILE, ONE_CUE);
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(request(track(ASS), fileTrack(ASS_FILE)).build());

    assertThat(extraction.fonts()).extracting(SubtitleFont::streamIndex).containsExactly(3, 4);
    assertThat(launcher.commands(ATTEMPT_ID).stream().filter(SubtitleExtractorFontTest::isFontDump))
        .hasSize(2);
  }

  @Test
  @DisplayName(
      "Should deliver the media file's fonts when a subtitle file delivers an ASS document")
  void shouldDeliverTheMediaFilesFontsWhenASubtitleFileDeliversAnAssDocument()
      throws InterruptedException {
    var tools =
        assTrackWithFonts()
            .probing(
                ASS_FILE,
                """
                {"streams": [{"index": 0, "codec_name": "ass", "codec_type": "subtitle"}]}
                """)
            .fileDocument(ASS_FILE, utf8(ASS_DOCUMENT))
            .fileConversion(ASS_FILE, ONE_CUE);

    var extraction = extractor(tools.launcher()).extract(request(fileTrack(ASS_FILE)).build());

    assertThat(extraction.fonts()).extracting(SubtitleFont::streamIndex).containsExactly(3, 4);
  }

  @Test
  @DisplayName("Should read no font when ffprobe cannot read the media file")
  void shouldReadNoFontWhenFfprobeCannotReadTheMediaFile() throws InterruptedException {
    var tools =
        new ScriptedSubtitleTools()
            .probeFailing(MEDIA + ": Invalid data found when processing input\n")
            .probing(
                ASS_FILE,
                """
                {"streams": [{"index": 0, "codec_name": "ass", "codec_type": "subtitle"}]}
                """)
            .fileDocument(ASS_FILE, utf8(ASS_DOCUMENT))
            .fileConversion(ASS_FILE, ONE_CUE);
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(request(fileTrack(ASS_FILE)).build());

    assertThat(outcomes(extraction)).containsExactly("extracted");
    assertThat(extraction.fonts()).isEmpty();
    assertThat(launcher.commands(ATTEMPT_ID)).noneMatch(SubtitleExtractorFontTest::isFontDump);
  }

  @Test
  @DisplayName(
      "Should fail a font as too large without reading it when its length passes the limit")
  void shouldFailAFontAsTooLargeWithoutReadingItWhenItsLengthPassesTheLimit()
      throws InterruptedException {
    var tools = assTrackWithFonts();
    var launcher = tools.launcher();
    var request =
        request(track(ASS)).limits(limits().fontLengthLimit(OptionalLong.of(2000)).build());

    var extraction = extractor(launcher).extract(request.build());

    assertThat(fontOutcomes(extraction)).containsExactly("TOO_LARGE", "extracted");
    assertThat(launcher.commands(ATTEMPT_ID)).doesNotContain(fontDump(TRUETYPE));
  }

  @Test
  @DisplayName("Should read a font when a limit is stated and the probe states no length for it")
  void shouldReadAFontWhenALimitIsStatedAndTheProbeStatesNoLengthForIt()
      throws InterruptedException {
    var tools = assTrackWithOneFont(OptionalLong.empty()).font(OPENTYPE, OPENTYPE_BYTES);
    var launcher = tools.launcher();
    var request =
        request(track(ASS)).limits(limits().fontLengthLimit(OptionalLong.of(2000)).build());

    var extraction = extractor(launcher).extract(request.build());

    assertThat(extraction.fonts())
        .extracting(SubtitleFont::result)
        .containsExactly(new ExtractedSubtitleFont(ByteBuffer.wrap(OPENTYPE_BYTES)));
    assertThat(launcher.commands(ATTEMPT_ID)).endsWith(fontDump(OPENTYPE));
  }

  @ParameterizedTest(name = "{0} bytes stated")
  @CsvSource({"2000, extracted", "2001, TOO_LARGE"})
  @DisplayName("Should read a font whose stated length is the limit, and refuse one a byte longer")
  void shouldReadAFontWhoseStatedLengthIsTheLimitAndRefuseOneAByteLonger(
      int statedLength, String outcome) throws InterruptedException {
    var tools =
        assTrackWithOneFont(OptionalLong.of(statedLength))
            .font(OPENTYPE, bytes(statedLength, 0x4F));
    var request =
        request(track(ASS)).limits(limits().fontLengthLimit(OptionalLong.of(2000)).build());

    var extraction = extractor(tools.launcher()).extract(request.build());

    assertThat(fontOutcomes(extraction)).containsExactly(outcome);
  }

  @ParameterizedTest(name = "{0} bytes written")
  @CsvSource({"2000, extracted", "2001, TOO_LARGE"})
  @DisplayName("Should deliver a font whose dump writes the limit, and stop one a byte longer")
  void shouldDeliverAFontWhoseDumpWritesTheLimitAndStopOneAByteLonger(
      int writtenLength, String outcome) throws InterruptedException {
    var tools =
        assTrackWithOneFont(OptionalLong.empty()).font(OPENTYPE, bytes(writtenLength, 0x4F));
    var request =
        request(track(ASS)).limits(limits().fontLengthLimit(OptionalLong.of(2000)).build());

    var extraction = extractor(tools.launcher()).extract(request.build());

    assertThat(fontOutcomes(extraction)).containsExactly(outcome);
  }

  @Test
  @DisplayName("Should stop FFmpeg and fail a font as too large when it writes past the limit")
  void shouldStopFfmpegAndFailAFontAsTooLargeWhenItWritesPastTheLimit()
      throws InterruptedException {
    var tools =
        assTrackWithFonts()
            .font(
                OPENTYPE,
                ScriptedProcess.builder()
                    .output(bytes(2001, 0x4F))
                    .exitTiming(ExitTiming.WHEN_TEST_EXITS));
    var request =
        request(track(ASS)).limits(limits().fontLengthLimit(OptionalLong.of(2000)).build());

    var extraction = extractor(tools.launcher()).extract(request.build());

    assertThat(fontOutcomes(extraction)).containsExactly("TOO_LARGE", "TOO_LARGE");
    assertThat(tools.fontProcess(OPENTYPE).wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName(
      "Should stop FFmpeg and fail each font as too large after 512 MiB when no limit is stated")
  void shouldStopFfmpegAndFailEachFontAsTooLargeAfter512MibWhenNoLimitIsStated()
      throws InterruptedException {
    var tools = assTrackWithFonts();
    var launcher = tools.launcherWritingWithoutEnd(Run.FONT_DUMP);

    var extraction = extractor(launcher).extract(request(track(ASS)).build());

    assertThat(extraction.fonts())
        .extracting(SubtitleFont::result)
        .allSatisfy(
            result ->
                assertThat(result)
                    .isInstanceOfSatisfying(
                        FailedSubtitleFont.class,
                        failed -> {
                          assertThat(failed.reason())
                              .isEqualTo(SubtitleFontFailureReason.TOO_LARGE);
                          assertThat(failed.diagnostic()).contains("536870912");
                        }))
        .hasSize(2);
    assertThat(tools.endlessProcesses()).hasSize(2).noneMatch(Process::isAlive);
  }

  @ParameterizedTest
  @EnumSource(
      value = Run.class,
      names = {"ATTACHMENT_PROBE", "FONT_DUMP"})
  @DisplayName(
      "Should destroy a silent font run that never exits and throw when the extraction is"
          + " interrupted")
  void shouldDestroyASilentFontRunThatNeverExitsAndThrowWhenTheExtractionIsInterrupted(Run kind)
      throws InterruptedException, ExecutionException {
    var stalled = stalled();
    var extractor = extractor(assTrackWithFonts().launcherStarting(kind, stalled));

    var thrown = interruptedWhileAwaiting(extractor, request(track(ASS)).build(), stalled);

    assertThat(thrown).isInstanceOf(InterruptedException.class);
    assertThat(stalled.wasDestroyedForcibly()).isTrue();
    assertThat(stalled.isAlive()).isFalse();
  }

  @Test
  @DisplayName("Should fail a font as unreadable when FFmpeg writes no byte of it")
  void shouldFailAFontAsUnreadableWhenFfmpegWritesNoByteOfIt() throws InterruptedException {
    var tools = assTrackWithFonts().font(TRUETYPE, new byte[0]);

    var extraction = extractor(tools.launcher()).extract(request(track(ASS)).build());

    assertThat(fontOutcomes(extraction)).containsExactly("UNREADABLE", "extracted");
  }

  @Test
  @DisplayName("Should fail a font as unreadable with FFmpeg's error when FFmpeg fails")
  void shouldFailAFontAsUnreadableWithFfmpegsErrorWhenFfmpegFails() throws InterruptedException {
    var tools =
        assTrackWithFonts()
            .font(
                TRUETYPE,
                ScriptedProcess.builder()
                    .output(new byte[0])
                    .exitCode(1)
                    .stderr("[in#0/matroska @ 0xaaaab48e0a10] Error opening input files\n"));

    var extraction = extractor(tools.launcher()).extract(request(track(ASS)).build());

    assertThat(fontOutcomes(extraction)).containsExactly("UNREADABLE", "extracted");
    assertThat(extraction.fonts().getFirst().result())
        .isInstanceOfSatisfying(
            FailedSubtitleFont.class,
            failed -> assertThat(failed.diagnostic()).contains("Error opening input files"));
  }

  @Test
  @DisplayName("Should leave out a font's name or type when it holds more than its stated bytes")
  void shouldLeaveOutAFontsNameOrTypeWhenItHoldsMoreThanItsStatedBytes()
      throws InterruptedException {
    var tools = assTrackWithFonts();
    // "Fallback.OTF" holds 12 bytes and "Synthetic.ttf" 13; no media type fits in 0.
    var request =
        request(track(ASS))
            .limits(limits().fontFileNameLengthLimit(12).fontMediaTypeLengthLimit(0).build());

    var extraction = extractor(tools.launcher()).extract(request.build());

    assertThat(extraction.fonts())
        .extracting(SubtitleFont::fileName)
        .containsExactly(Optional.empty(), Optional.of("Fallback.OTF"));
    assertThat(extraction.fonts())
        .extracting(SubtitleFont::mediaType)
        .containsOnly(Optional.empty());
  }

  @Test
  @DisplayName("Should report a font's name as ffprobe writes it when its tag is not UTF-8")
  void shouldReportAFontsNameAsFfprobeWritesItWhenItsTagIsNotUtf8() throws InterruptedException {
    // ffprobe 8.1.3 writes each byte of a tag that is not UTF-8 as U+FFFD.
    var tools =
        new ScriptedSubtitleTools()
            .probing(
                """
                {"streams": [
                  {"index": 1, "codec_name": "ass", "codec_type": "subtitle"},
                  {"index": 4, "codec_type": "attachment", "tags": {"filename": "a\uFFFDb.ttf"}}
                ]}
                """)
            .document(ASS, utf8(ASS_DOCUMENT))
            .conversion(ASS, ONE_CUE)
            .font(OPENTYPE, OPENTYPE_BYTES);

    var extraction = extractor(tools.launcher()).extract(request(track(ASS)).build());

    assertThat(extraction.fonts())
        .extracting(SubtitleFont::fileName)
        .containsExactly(Optional.of("a\uFFFDb.ttf"));
  }

  @ParameterizedTest(name = "a limit of {0} bytes")
  @MethodSource("mediaTypesAtAndPastTheirLimit")
  @DisplayName(
      "Should report a font's media type when it holds the limit, and leave it out past it")
  void shouldReportAFontsMediaTypeWhenItHoldsTheLimitAndLeaveItOutPastIt(
      int limit, Optional<String> reported) throws InterruptedException {
    // "font/ttf" holds 8 bytes.
    var request = request(track(ASS)).limits(limits().fontMediaTypeLengthLimit(limit).build());

    var extraction = extractor(assTrackWithFonts().launcher()).extract(request.build());

    assertThat(extraction.fonts().getFirst().mediaType()).isEqualTo(reported);
  }

  static Stream<Arguments> mediaTypesAtAndPastTheirLimit() {
    return Stream.of(Arguments.of(8, Optional.of("font/ttf")), Arguments.of(7, Optional.empty()));
  }

  @Test
  @DisplayName("Should give each reader all of a font's bytes when a reader has read them")
  void shouldGiveEachReaderAllOfAFontsBytesWhenAReaderHasReadThem() throws InterruptedException {
    var extraction = extractor(assTrackWithFonts().launcher()).extract(request(track(ASS)).build());
    var font = (ExtractedSubtitleFont) extraction.fonts().getFirst().result();

    var firstReading = new byte[font.content().remaining()];
    font.content().get(firstReading);

    assertThat(firstReading).isEqualTo(TRUETYPE_BYTES);
    assertThat(font.content().remaining()).isEqualTo(TRUETYPE_BYTES.length);
    assertThat(font.content().isReadOnly()).isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("fontValuesLackingARequiredComponent")
  @DisplayName("Should refuse a font value when it lacks a required component")
  void shouldRefuseAFontValueWhenItLacksARequiredComponent(
      String component, ThrowingCallable building) {
    assertThatNullPointerException().isThrownBy(building).withMessageContaining(component);
  }

  @Test
  @DisplayName("Should refuse a delivered font when it holds no byte")
  void shouldRefuseADeliveredFontWhenItHoldsNoByte() {
    var empty = ByteBuffer.allocate(0);

    assertThatIllegalArgumentException().isThrownBy(() -> new ExtractedSubtitleFont(empty));
  }

  static Stream<Arguments> fontValuesLackingARequiredComponent() {
    var read = new ExtractedSubtitleFont(ByteBuffer.wrap(new byte[] {1}));
    var none = Optional.<String>empty();
    return Stream.of(
        lacking("fileName", () -> new SubtitleFont(TRUETYPE, null, none, read)),
        lacking("mediaType", () -> new SubtitleFont(TRUETYPE, none, null, read)),
        lacking("result", () -> new SubtitleFont(TRUETYPE, none, none, null)),
        lacking("content", () -> new ExtractedSubtitleFont(null)),
        lacking("reason", () -> new FailedSubtitleFont(null, "")),
        lacking(
            "diagnostic", () -> new FailedSubtitleFont(SubtitleFontFailureReason.UNREADABLE, null)),
        lacking("file", () -> new SubtitleSource.SubtitleFile(null)));
  }

  // An ASS track of the media file, whose two fonts FFmpeg writes out.
  private static ScriptedSubtitleTools assTrackWithFonts() {
    return new ScriptedSubtitleTools()
        .probing(MEDIA_STREAMS)
        .document(ASS, utf8(ASS_DOCUMENT))
        .conversion(ASS, ONE_CUE)
        .font(TRUETYPE, TRUETYPE_BYTES)
        .font(OPENTYPE, OPENTYPE_BYTES)
        .font(NOTES, utf8("plain notes"));
  }

  // An ASS track of the media file and its OpenType attachment alone, with the length that the
  // probe states for it, if any.
  private static ScriptedSubtitleTools assTrackWithOneFont(OptionalLong statedLength) {
    var length =
        statedLength.isPresent()
            ? "\"extradata_size\": %d,".formatted(statedLength.getAsLong())
            : "";
    return new ScriptedSubtitleTools()
        .probing(
            """
            {"streams": [
              {"index": 1, "codec_name": "ass", "codec_type": "subtitle"},
              {"index": 4, "codec_type": "attachment", %s
               "tags": {"filename": "Fallback.OTF", "mimetype": "font/otf"}}
            ]}
            """
                .formatted(length))
        .document(ASS, utf8(ASS_DOCUMENT))
        .conversion(ASS, ONE_CUE);
  }

  private static SubtitleFont unreadable(int attachmentIndex, String diagnostic) {
    return SubtitleFont.builder()
        .streamIndex(attachmentIndex)
        .fileName(Optional.empty())
        .mediaType(Optional.empty())
        .result(new FailedSubtitleFont(SubtitleFontFailureReason.UNREADABLE, diagnostic))
        .build();
  }

  private static List<String> attachmentProbe() {
    return List.of(
        "nice",
        "-n",
        "19",
        FFPROBE,
        "-v",
        "error",
        "-select_streams",
        "t",
        "-show_entries",
        "stream=index,codec_type,extradata_size:stream_tags=filename,mimetype",
        "-of",
        "json",
        MEDIA.toString());
  }

  private static List<String> fontDump(int attachmentIndex) {
    return List.of(
        "nice",
        "-n",
        "19",
        FFMPEG,
        "-nostdin",
        "-v",
        "error",
        "-copyts",
        "-dump_attachment:" + attachmentIndex,
        "pipe:1",
        "-i",
        MEDIA.toString(),
        "-t",
        "0",
        "-f",
        "null",
        "-");
  }

  private static boolean isFontDump(List<String> command) {
    return command.stream().anyMatch(argument -> argument.startsWith("-dump_attachment:"));
  }

  private static List<String> fontOutcomes(SubtitleExtraction extraction) {
    return extraction.fonts().stream()
        .map(
            font ->
                switch (font.result()) {
                  case ExtractedSubtitleFont _ -> "extracted";
                  case FailedSubtitleFont(var reason, _) -> reason.name();
                })
        .toList();
  }

  private static Arguments lacking(String component, ThrowingCallable building) {
    return Arguments.of(component, building);
  }

  private static byte[] bytes(int length, int value) {
    var bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
