package com.streamarr.transcode.engine.subtitle;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// The documents are what FFmpeg's ASS muxer writes when it copies a track. In ASS, \h is a hard
// space and an override block's \p1 or higher starts a drawing that runs to \p0 or to the end of
// the dialogue; streamarr/streamarr-server#60 turns \h into a no-break space and drops drawings.
@Tag("UnitTest")
@DisplayName("ASS For WebVTT Tests")
class AssForWebVttTest {

  private static final String HEADER =
      """
      [Script Info]
      ScriptType: v4.00+
      PlayResX: 640
      PlayResY: 360

      [V4+ Styles]
      Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, \
      BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, \
      BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
      Style: Default,Synthetic Sans,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,\
      100,100,0,0,1,2,0,2,10,10,10,1

      [Events]
      Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
      """;

  @Test
  @DisplayName("Should turn a hard space into a no-break space when a dialogue holds one")
  void shouldTurnAHardSpaceIntoANoBreakSpaceWhenADialogueHoldsOne() {
    var prepared = prepared(document(dialogue("Hard\\hspace")));

    assertThat(prepared.document()).isEqualTo(document(dialogue("Hard\u00A0space")));
  }

  @Test
  @DisplayName("Should keep line breaks and override tags when a dialogue holds them")
  void shouldKeepLineBreaksAndOverrideTagsWhenADialogueHoldsThem() {
    var source = document(dialogue("{\\i1}italic{\\i0}\\NLine two\\nsoft break"));

    var prepared = prepared(source);

    assertThat(prepared.document()).isEqualTo(source);
  }

  @Test
  @DisplayName("Should keep one line break when a dialogue's lines hold an empty line between them")
  void shouldKeepOneLineBreakWhenADialoguesLinesHoldAnEmptyLineBetweenThem() {
    // FFmpeg 8.1.3 writes each break as a line, so two breaks would end the cue at the empty line
    // and the timing-shaped line would start a cue of its own.
    var prepared = prepared(document(dialogue("First\\N\\N00:05.000 --> 00:06.000\\NSecond")));

    assertThat(prepared.document())
        .isEqualTo(document(dialogue("First\\N00:05.000 --> 00:06.000\\NSecond")));
    assertThat(prepared.dialogueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should drop a line break when a dialogue's text starts or ends with it")
  void shouldDropALineBreakWhenADialoguesTextStartsOrEndsWithIt() {
    var prepared = prepared(document(dialogue("\\NLine\\n")));

    assertThat(prepared.document()).isEqualTo(document(dialogue("Line")));
  }

  @Test
  @DisplayName("Should join a line to the line before it when the line shows no text")
  void shouldJoinALineToTheLineBeforeItWhenTheLineShowsNoText() {
    var prepared =
        prepared(
            document(
                dialogue("Line one\\N{\\an8}\\NLine two"),
                dialogue("Line one\\N \\NLine two"),
                dialogue("\\N{\\i1}\\N\\nTail\\N")));

    assertThat(prepared.document())
        .isEqualTo(
            document(
                dialogue("Line one{\\an8}\\NLine two"),
                dialogue("Line one \\NLine two"),
                dialogue("{\\i1}Tail")));
  }

  @Test
  @DisplayName("Should read the whole text field when the text holds a comma")
  void shouldReadTheWholeTextFieldWhenTheTextHoldsAComma() {
    // Read from a later comma, the text would show only a space beside its drawing.
    var prepared = prepared(document(dialogue("Hi, {\\p1}m 0 0 l 1 1{\\p0}")));

    assertThat(prepared.document()).isEqualTo(document(dialogue("Hi, {\\p1}{\\p0}")));
    assertThat(prepared.drawingDialogueCount()).isZero();
  }

  @Test
  @DisplayName("Should read a carriage return as the line's end when the lines end in one")
  void shouldReadACarriageReturnAsTheLinesEndWhenTheLinesEndInOne() {
    // Read as text, the carriage return after the drawing would count as shown text.
    var source =
        document(
            dialogue("Hard\\hspace\r"), dialogue("{\\p1}m 0 0 l 1 1{\\p0}\r"), dialogue("Kept\r"));

    var prepared = prepared(source);

    assertThat(prepared.document())
        .isEqualTo(document(dialogue("Hard\u00A0space\r"), dialogue("Kept\r")));
    assertThat(prepared.drawingDialogueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should remove a dialogue and count it when a drawing is all it shows")
  void shouldRemoveADialogueAndCountItWhenADrawingIsAllItShows() {
    var prepared =
        prepared(
            document(
                dialogue("Before"),
                dialogue("{\\p1}m 0 0 l 100 0 100 100 0 100{\\p0}"),
                dialogue("After")));

    assertThat(prepared.document()).isEqualTo(document(dialogue("Before"), dialogue("After")));
    assertThat(prepared.dialogueCount()).isEqualTo(3);
    assertThat(prepared.drawingDialogueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should remove a dialogue when only line breaks and spaces remain beside its drawing")
  void shouldRemoveADialogueWhenOnlyLineBreaksAndSpacesRemainBesideItsDrawing() {
    var prepared = prepared(document(dialogue("{\\p1}m 0 0 l 1 1{\\p0}\\N \\h")));

    assertThat(prepared.document()).isEqualTo(document());
    assertThat(prepared.drawingDialogueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should keep a dialogue's text and drop its drawing when the dialogue holds both")
  void shouldKeepADialoguesTextAndDropItsDrawingWhenTheDialogueHoldsBoth() {
    var prepared = prepared(document(dialogue("Text {\\p1}m 0 0 l 10 0 10 10{\\p0}after")));

    assertThat(prepared.document()).isEqualTo(document(dialogue("Text {\\p1}{\\p0}after")));
    assertThat(prepared.drawingDialogueCount()).isZero();
  }

  @Test
  @DisplayName("Should keep a dialogue's text when its drawing follows a line of text")
  void shouldKeepADialoguesTextWhenItsDrawingFollowsALineOfText() {
    var prepared = prepared(document(dialogue("Sign\\N{\\p1}m 0 0 l 10 0 10 10{\\p0}")));

    assertThat(prepared.document()).isEqualTo(document(dialogue("Sign{\\p1}{\\p0}")));
    assertThat(prepared.drawingDialogueCount()).isZero();
  }

  @Test
  @DisplayName("Should end the drawing when its dialogue ends without closing it")
  void shouldEndTheDrawingWhenItsDialogueEndsWithoutClosingIt() {
    var prepared = prepared(document(dialogue("{\\p1}m 0 0 l 1 1"), dialogue("Plain text")));

    assertThat(prepared.document()).isEqualTo(document(dialogue("Plain text")));
    assertThat(prepared.drawingDialogueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should start a drawing when a scaled drawing tag follows other tags in its block")
  void shouldStartADrawingWhenAScaledDrawingTagFollowsOtherTagsInItsBlock() {
    var prepared =
        prepared(document(dialogue("{\\an7\\pos(10,10)\\p2}m 0 0 l 5 5{\\p0}"), dialogue("Kept")));

    assertThat(prepared.document()).isEqualTo(document(dialogue("Kept")));
    assertThat(prepared.drawingDialogueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should keep the text when its override block only positions it")
  void shouldKeepTheTextWhenItsOverrideBlockOnlyPositionsIt() {
    // \pos and \pbo start with \p but start no drawing.
    var source = document(dialogue("{\\pos(10,10)\\pbo5}Positioned"));

    var prepared = prepared(source);

    assertThat(prepared.document()).isEqualTo(source);
    assertThat(prepared.drawingDialogueCount()).isZero();
  }

  @Test
  @DisplayName("Should read a brace as text when no closing brace follows it")
  void shouldReadABraceAsTextWhenNoClosingBraceFollowsIt() {
    var source = document(dialogue("Price {\\p1 is high"));

    var prepared = prepared(source);

    assertThat(prepared.document()).isEqualTo(source);
    assertThat(prepared.drawingDialogueCount()).isZero();
  }

  @Test
  @DisplayName("Should keep a dialogue unchanged when it has too few fields to hold text")
  void shouldKeepADialogueUnchangedWhenItHasTooFewFieldsToHoldText() {
    var source = document("Dialogue: 0,0:00:01.00,0:00:02.00,{\\p1}m 0 0 l 1 1");

    var prepared = prepared(source);

    assertThat(prepared.document()).isEqualTo(source);
    assertThat(prepared.dialogueCount()).isEqualTo(1);
    assertThat(prepared.drawingDialogueCount()).isZero();
  }

  @Test
  @DisplayName("Should keep a comment line unchanged and uncounted when it holds a drawing")
  void shouldKeepACommentLineUnchangedAndUncountedWhenItHoldsADrawing() {
    var source =
        document(
            "Comment: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,{\\p1}m 0 0 l 1 1{\\p0}",
            dialogue("Shown"));

    var prepared = prepared(source);

    assertThat(prepared.document()).isEqualTo(source);
    assertThat(prepared.dialogueCount()).isEqualTo(1);
    assertThat(prepared.drawingDialogueCount()).isZero();
  }

  private static AssForWebVtt prepared(String assDocument) {
    return AssForWebVtt.from(assDocument);
  }

  private static String document(String... eventLines) {
    var document = new StringBuilder(HEADER);
    for (var line : eventLines) {
      document.append(line).append('\n');
    }

    return document.toString();
  }

  private static String dialogue(String text) {
    return "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,," + text;
  }
}
