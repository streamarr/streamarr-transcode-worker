package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.join;
import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.utf8;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.Charset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// The documents are what FFmpeg's SubRip and ASS muxers write when they copy a track. A SubRip cue
// is a cue number, the timing line and the cue's bytes as the source holds them, then a blank line.
@Tag("UnitTest")
@DisplayName("Character Set Repair Tests")
class CharacterSetRepairTest {

  private static final Charset WINDOWS_1251 = Charset.forName("windows-1251");
  private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");
  private static final Charset WINDOWS_31J = Charset.forName("windows-31j");
  private static final byte[] UTF_8_BYTE_ORDER_MARK = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

  @Test
  @DisplayName("Should keep every cue unchanged when every cue is UTF-8")
  void shouldKeepEveryCueUnchangedWhenEveryCueIsUtf8() {
    var document =
        """
        1
        00:00:01,000 --> 00:00:02,000
        Hello

        2
        00:00:03,000 --> 00:00:04,000
        über

        """;

    var repaired = CharacterSetRepair.subRip(utf8(document), WINDOWS_1252);

    assertThat(repaired.document()).isEqualTo(document);
    assertThat(repaired.cueCount()).isEqualTo(2);
    assertThat(repaired.convertedCueCount()).isZero();
  }

  @Test
  @DisplayName("Should convert only the cue that is not UTF-8 when the other cues are UTF-8")
  void shouldConvertOnlyTheCueThatIsNotUtf8WhenTheOtherCuesAreUtf8() {
    // Converting the whole track would turn the UTF-8 cues' "über" and "À" into mojibake.
    var document =
        join(
            utf8("1\n00:00:01,000 --> 00:00:02,000\nüber\n\n2\n00:00:03,000 --> 00:00:04,000\n"),
            "Café “quoted”".getBytes(WINDOWS_1252),
            utf8("\n\n3\n00:00:05,000 --> 00:00:06,000\nÀ bientôt\n\n"));

    var repaired = CharacterSetRepair.subRip(document, WINDOWS_1252);

    assertThat(repaired.document())
        .isEqualTo(
            """
            1
            00:00:01,000 --> 00:00:02,000
            über

            2
            00:00:03,000 --> 00:00:04,000
            Café “quoted”

            3
            00:00:05,000 --> 00:00:06,000
            À bientôt

            """);
    assertThat(repaired.cueCount()).isEqualTo(3);
    assertThat(repaired.convertedCueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should convert the whole cue when one of its lines is not UTF-8")
  void shouldConvertTheWholeCueWhenOneOfItsLinesIsNotUtf8() {
    // The cue is the unit: its UTF-8 line is read from the code page together with the other.
    var document =
        join(
            utf8("1\n00:00:01,000 --> 00:00:02,000\nüber\n"),
            "Café".getBytes(WINDOWS_1252),
            utf8("\n\n"));

    var repaired = CharacterSetRepair.subRip(document, WINDOWS_1252);

    assertThat(repaired.document())
        .isEqualTo(
            """
            1
            00:00:01,000 --> 00:00:02,000
            Ã¼ber
            Café

            """);
    assertThat(repaired.convertedCueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should keep the cue with a replacement character when the code page leaves a byte undefined")
  void shouldKeepTheCueWithAReplacementCharacterWhenTheCodePageLeavesAByteUndefined() {
    // windows-1252 defines no character at 0x81.
    var document =
        join(utf8("1\n00:00:01,000 --> 00:00:02,000\nA"), new byte[] {(byte) 0x81}, utf8("B\n\n"));

    var repaired = CharacterSetRepair.subRip(document, WINDOWS_1252);

    assertThat(repaired.document())
        .isEqualTo(
            """
            1
            00:00:01,000 --> 00:00:02,000
            A\uFFFDB

            """);
    assertThat(repaired.cueCount()).isEqualTo(1);
    assertThat(repaired.convertedCueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should read the cue from the given code page when the track's language has one")
  void shouldReadTheCueFromTheGivenCodePageWhenTheTracksLanguageHasOne() {
    var document =
        join(
            utf8("1\n00:00:01,000 --> 00:00:02,000\n"),
            "Привет, мир".getBytes(WINDOWS_1251),
            utf8("\n\n"));

    var repaired = CharacterSetRepair.subRip(document, WINDOWS_1251);

    assertThat(repaired.document())
        .isEqualTo(
            """
            1
            00:00:01,000 --> 00:00:02,000
            Привет, мир

            """);
    assertThat(repaired.convertedCueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should read a multibyte cue whole when the code page is a double-byte one")
  void shouldReadAMultibyteCueWholeWhenTheCodePageIsADoubleByteOne() {
    var document =
        join(
            utf8("1\n00:00:01,000 --> 00:00:02,000\n"),
            "こんにちは、世界".getBytes(WINDOWS_31J),
            utf8("\n\n"));

    var repaired = CharacterSetRepair.subRip(document, WINDOWS_31J);

    assertThat(repaired.document())
        .isEqualTo(
            """
            1
            00:00:01,000 --> 00:00:02,000
            こんにちは、世界

            """);
  }

  @Test
  @DisplayName("Should convert a cue when its bytes only resemble UTF-8")
  void shouldConvertACueWhenItsBytesOnlyResembleUtf8() {
    // 0xC0 0xAF is an overlong form of '/', which strict UTF-8 forbids.
    var document =
        join(
            utf8("1\n00:00:01,000 --> 00:00:02,000\nx"),
            new byte[] {(byte) 0xC0, (byte) 0xAF},
            utf8("\n\n"));

    var repaired = CharacterSetRepair.subRip(document, WINDOWS_1252);

    assertThat(repaired.document())
        .isEqualTo(
            """
            1
            00:00:01,000 --> 00:00:02,000
            xÀ¯

            """);
    assertThat(repaired.convertedCueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should keep a line of digits in its cue when no timing line follows it")
  void shouldKeepALineOfDigitsInItsCueWhenNoTimingLineFollowsIt() {
    var document =
        join(
            utf8("9\n00:00:01,000 --> 00:00:02,000\nThe year\n1984\n"),
            "was café".getBytes(WINDOWS_1252),
            utf8("\n\n10\n00:00:03,000 --> 00:00:04,000\nNext\n\n"));

    var repaired = CharacterSetRepair.subRip(document, WINDOWS_1252);

    assertThat(repaired.document())
        .isEqualTo(
            """
            9
            00:00:01,000 --> 00:00:02,000
            The year
            1984
            was café

            10
            00:00:03,000 --> 00:00:04,000
            Next

            """);
    assertThat(repaired.cueCount()).isEqualTo(2);
    assertThat(repaired.convertedCueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should find each cue when its lines end in carriage returns")
  void shouldFindEachCueWhenItsLinesEndInCarriageReturns() {
    var document =
        join(
            utf8("1\r\n00:00:01,000 --> 00:00:02,000\r\nHello\r\n\r\n2\r\n"),
            utf8("00:00:03,000 --> 00:00:04,000\r\n"),
            "Café".getBytes(WINDOWS_1252),
            utf8("\r\n\r\n"));

    var repaired = CharacterSetRepair.subRip(document, WINDOWS_1252);

    assertThat(repaired.document())
        .isEqualTo(
            """
            1\r
            00:00:01,000 --> 00:00:02,000\r
            Hello\r
            \r
            2\r
            00:00:03,000 --> 00:00:04,000\r
            Café\r
            \r
            """);
    assertThat(repaired.cueCount()).isEqualTo(2);
    assertThat(repaired.convertedCueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should drop the byte order mark and judge each cue alone when one starts the document")
  void shouldDropTheByteOrderMarkAndJudgeEachCueAloneWhenOneStartsTheDocument() {
    var document =
        join(
            UTF_8_BYTE_ORDER_MARK,
            utf8("1\n00:00:01,000 --> 00:00:02,000\nüber\n\n2\n00:00:03,000 --> 00:00:04,000\n"),
            "Café".getBytes(WINDOWS_1252),
            utf8("\n\n"));

    var repaired = CharacterSetRepair.subRip(document, WINDOWS_1252);

    assertThat(repaired.document())
        .isEqualTo(
            """
            1
            00:00:01,000 --> 00:00:02,000
            über

            2
            00:00:03,000 --> 00:00:04,000
            Café

            """);
    assertThat(repaired.cueCount()).isEqualTo(2);
    assertThat(repaired.convertedCueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should drop the byte order mark when it starts a document without cues")
  void shouldDropTheByteOrderMarkWhenItStartsADocumentWithoutCues() {
    var repaired =
        CharacterSetRepair.subRip(join(UTF_8_BYTE_ORDER_MARK, utf8("no cue\n")), WINDOWS_1252);

    assertThat(repaired.document()).isEqualTo("no cue\n");
    assertThat(repaired.cueCount()).isZero();
  }

  @Test
  @DisplayName("Should return an empty document when the document is only a byte order mark")
  void shouldReturnAnEmptyDocumentWhenTheDocumentIsOnlyAByteOrderMark() {
    var repaired = CharacterSetRepair.subRip(UTF_8_BYTE_ORDER_MARK, WINDOWS_1252);

    assertThat(repaired.document()).isEmpty();
    assertThat(repaired.cueCount()).isZero();
  }

  @Test
  @DisplayName("Should return an empty document when the track has no cues")
  void shouldReturnAnEmptyDocumentWhenTheTrackHasNoCues() {
    var repaired = CharacterSetRepair.subRip(new byte[0], WINDOWS_1252);

    assertThat(repaired.document()).isEmpty();
    assertThat(repaired.cueCount()).isZero();
    assertThat(repaired.convertedCueCount()).isZero();
  }

  @Test
  @DisplayName("Should keep a line of text in its cue when a timing arrow follows it")
  void shouldKeepALineOfTextInItsCueWhenATimingArrowFollowsIt() {
    // Only a line of digits starts a cue, so the arrow in this cue's text starts none.
    var document =
        join(
            utf8("1\n00:00:01,000 --> 00:00:02,000\nFirst\n\nSay it:\nA --> B, "),
            "café".getBytes(WINDOWS_1252),
            utf8("\n\n2\n00:00:03,000 --> 00:00:04,000\nNext\n\n"));

    var repaired = CharacterSetRepair.subRip(document, WINDOWS_1252);

    assertThat(repaired.document())
        .isEqualTo(
            """
            1
            00:00:01,000 --> 00:00:02,000
            First

            Say it:
            A --> B, café

            2
            00:00:03,000 --> 00:00:04,000
            Next

            """);
    assertThat(repaired.cueCount()).isEqualTo(2);
    assertThat(repaired.convertedCueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should repair the bytes before the first cue with that cue when the cue is late")
  void shouldRepairTheBytesBeforeTheFirstCueWithThatCueWhenTheCueIsLate() {
    var document =
        join(
            "Café".getBytes(WINDOWS_1252), utf8("\n\n1\n00:00:01,000 --> 00:00:02,000\nHello\n\n"));

    var repaired = CharacterSetRepair.subRip(document, WINDOWS_1252);

    assertThat(repaired.document())
        .isEqualTo(
            """
            Café

            1
            00:00:01,000 --> 00:00:02,000
            Hello

            """);
    assertThat(repaired.cueCount()).isEqualTo(1);
    assertThat(repaired.convertedCueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should keep the text and count no cue when no line starts a cue")
  void shouldKeepTheTextAndCountNoCueWhenNoLineStartsACue() {
    var document = join(utf8("1\nno timing line, "), "café".getBytes(WINDOWS_1252), utf8("\n"));

    var repaired = CharacterSetRepair.subRip(document, WINDOWS_1252);

    assertThat(repaired.document())
        .isEqualTo(
            """
            1
            no timing line, café
            """);
    assertThat(repaired.cueCount()).isZero();
    assertThat(repaired.convertedCueCount()).isZero();
  }

  @Test
  @DisplayName("Should keep an ASS document unchanged when it is UTF-8")
  void shouldKeepAnAssDocumentUnchangedWhenItIsUtf8() {
    var document =
        """
        [Script Info]
        Title: Über

        [Events]
        Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,こんにちは
        """;

    assertThat(CharacterSetRepair.ass(utf8(document), WINDOWS_1252)).isEqualTo(document);
  }

  @Test
  @DisplayName("Should convert each ASS line that is not UTF-8 when the lines mix character sets")
  void shouldConvertEachAssLineThatIsNotUtf8WhenTheLinesMixCharacterSets() {
    var document =
        join(
            utf8("[Script Info]\nTitle: "),
            "Señor".getBytes(WINDOWS_1252),
            utf8("\n\n[V4+ Styles]\nStyle: Default,"),
            "Café Sans".getBytes(WINDOWS_1252),
            utf8(",20\n\n[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,über\n"),
            utf8("Dialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,"),
            "À bientôt".getBytes(WINDOWS_1252),
            utf8("\n"));

    assertThat(CharacterSetRepair.ass(document, WINDOWS_1252))
        .isEqualTo(
            """
            [Script Info]
            Title: Señor

            [V4+ Styles]
            Style: Default,Café Sans,20

            [Events]
            Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,über
            Dialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,À bientôt
            """);
  }

  @Test
  @DisplayName("Should read an ASS line from the given code page when the track's language has one")
  void shouldReadAnAssLineFromTheGivenCodePageWhenTheTracksLanguageHasOne() {
    var document =
        join(
            utf8("Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,"),
            "Привет, мир".getBytes(WINDOWS_1251),
            utf8("\n"));

    assertThat(CharacterSetRepair.ass(document, WINDOWS_1251))
        .isEqualTo(
            """
            Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Привет, мир
            """);
  }

  @Test
  @DisplayName(
      "Should keep the ASS line with a replacement character when the code page leaves a byte"
          + " undefined")
  void shouldKeepTheAssLineWithAReplacementCharacterWhenTheCodePageLeavesAByteUndefined() {
    // windows-1252 defines no character at 0x81.
    var document =
        join(
            utf8("Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,A"),
            new byte[] {(byte) 0x81},
            utf8("B\n"));

    assertThat(CharacterSetRepair.ass(document, WINDOWS_1252))
        .isEqualTo(
            """
            Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,A\uFFFDB
            """);
  }

  @Test
  @DisplayName("Should keep each carriage return when the ASS lines end in carriage returns")
  void shouldKeepEachCarriageReturnWhenTheAssLinesEndInCarriageReturns() {
    var document =
        join(
            utf8("[Events]\r\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,"),
            "Café".getBytes(WINDOWS_1252),
            utf8("\r\nDialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,über\r\n"));

    assertThat(CharacterSetRepair.ass(document, WINDOWS_1252))
        .isEqualTo(
            """
            [Events]\r
            Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Café\r
            Dialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,über\r
            """);
  }
}
