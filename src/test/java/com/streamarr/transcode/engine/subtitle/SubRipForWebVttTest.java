package com.streamarr.transcode.engine.subtitle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// The documents are what FFmpeg's SubRip muxer writes when it copies a track: a cue number, the
// timing line and the cue's text as its packet holds it, then a blank line. FFmpeg 8.1.3's SubRip
// decoder breaks a line at each line end and <br>, and its WebVTT encoder at each \N and \n.
@Tag("UnitTest")
@DisplayName("SubRip For WebVTT Tests")
class SubRipForWebVttTest {

  @Test
  @DisplayName("Should keep each cue unchanged when its lines all show text")
  void shouldKeepEachCueUnchangedWhenItsLinesAllShowText() {
    var document =
        """
        1
        00:00:01,000 --> 00:00:02,000
        <i>Line one</i>
        Line two<br>Line three\\NLine four

        2
        00:00:03,000 --> 00:00:04,000
        Tom & Jerry

        """;

    var prepared = SubRipForWebVtt.from(document);

    assertThat(prepared.document()).isEqualTo(document);
    assertThat(prepared.cueCount()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should keep one line break when a cue's breaks leave an empty line between them")
  void shouldKeepOneLineBreakWhenACuesBreaksLeaveAnEmptyLineBetweenThem() {
    // Two breaks would end the WebVTT cue at the empty line, and the line after it would start a
    // cue of its own when it is shaped like a timing line.
    var prepared =
        SubRipForWebVtt.from(
            cue("First<br><br>00:05.000 --> 00:06.000<br>Second")
                + cue("Line one\\N\\N00:07.000 --> 00:08.000")
                + cue("Upper<BR /></br>lower\\n\\nend"));

    assertThat(prepared.document())
        .isEqualTo(
            cue("First<br>00:05.000 --&gt; 00:06.000<br>Second")
                + cue("Line one\\N00:07.000 --&gt; 00:08.000")
                + cue("Upper</br>lower\\nend"));
    assertThat(prepared.cueCount()).isEqualTo(3);
  }

  @Test
  @DisplayName("Should escape a cue's timing arrow when a line of its text holds one")
  void shouldEscapeACuesTimingArrowWhenALineOfItsTextHoldsOne() {
    // FFmpeg's SubRip demuxer starts a cue at any line that it reads as a timing line.
    var prepared = SubRipForWebVtt.from(cue("First\n00:00:05,000 --> 00:00:06,000\nSecond"));

    assertThat(prepared.document())
        .isEqualTo(cue("First\n00:00:05,000 --&gt; 00:00:06,000\nSecond"));
    assertThat(prepared.cueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should keep a number line in a cue's text when no timing line follows it")
  void shouldKeepANumberLineInACuesTextWhenNoTimingLineFollowsIt() {
    var prepared = SubRipForWebVtt.from(cue("First\n\n42\nSecond"));

    assertThat(prepared.document()).isEqualTo(cue("First\n42\nSecond"));
    assertThat(prepared.cueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should join a line to the line before it when the line shows no text")
  void shouldJoinALineToTheLineBeforeItWhenTheLineShowsNoText() {
    var prepared =
        SubRipForWebVtt.from(
            cue("Line one\n   \nLine two") + cue("<br>{\\an8}\n<i>\nLine\n\nafter\n<br>"));

    assertThat(prepared.document())
        .isEqualTo(cue("Line one   \nLine two") + cue("{\\an8}<i>Line\nafter"));
    assertThat(prepared.cueCount()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should read a brace and a bracket as text when nothing closes them")
  void shouldReadABraceAndABracketAsTextWhenNothingClosesThem() {
    var prepared = SubRipForWebVtt.from(cue("Line one\n{\nLine two\n<3"));

    assertThat(prepared.document()).isEqualTo(cue("Line one\n{\nLine two\n<3"));
  }

  @Test
  @DisplayName("Should keep a brace block's line when the block is no override or MicroDVD style")
  void shouldKeepABraceBlocksLineWhenTheBlockIsNoOverrideOrMicroDvdStyle() {
    // FFmpeg 8.1.3's SubRip decoder hides only {\...} and {X:...} with X one of CcFfoPSsYy.
    var prepared =
        SubRipForWebVtt.from(cue("A\n{applause}\nB") + cue("A\n{x:y}\nB") + cue("A\n{Y:i}\nB"));

    assertThat(prepared.document())
        .isEqualTo(cue("A\n{applause}\nB") + cue("A\n{x:y}\nB") + cue("A{Y:i}\nB"));
    assertThat(prepared.cueCount()).isEqualTo(3);
  }

  @Test
  @DisplayName("Should end each line with a line feed when the document ends lines otherwise")
  void shouldEndEachLineWithALineFeedWhenTheDocumentEndsLinesOtherwise() {
    var prepared =
        SubRipForWebVtt.from(
            """
            1\r
            00:00:01,000 --> 00:00:02,000\r
            Line one\rLine two\r
            \r
            2\r
            00:00:03,000 --> 00:00:04,000\r
            Third\r
            \r
            """);

    assertThat(prepared.document())
        .isEqualTo(cue("Line one\nLine two") + "2\n00:00:03,000 --> 00:00:04,000\nThird\n\n");
    assertThat(prepared.cueCount()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should leave out the lines before the first cue when the document starts with text")
  void shouldLeaveOutTheLinesBeforeTheFirstCueWhenTheDocumentStartsWithText() {
    // FFmpeg's SubRip demuxer reads no line before its first timing line as text.
    var prepared =
        SubRipForWebVtt.from("Credits\n00:00:00,500 --> 00:00:01,000\n\n" + cue("Hello"));

    assertThat(prepared.document()).isEqualTo(cue("Hello"));
    assertThat(prepared.cueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should count no cue when the document holds none")
  void shouldCountNoCueWhenTheDocumentHoldsNone() {
    var prepared = SubRipForWebVtt.from("");

    assertThat(prepared.document()).isEmpty();
    assertThat(prepared.cueCount()).isZero();
  }

  @Test
  @DisplayName("Should refuse the document when it is missing")
  void shouldRefuseTheDocumentWhenItIsMissing() {
    assertThatNullPointerException().isThrownBy(() -> SubRipForWebVtt.from(null));
  }

  private static String cue(String text) {
    return "1\n00:00:01,000 --> 00:00:02,000\n" + text + "\n\n";
  }
}
