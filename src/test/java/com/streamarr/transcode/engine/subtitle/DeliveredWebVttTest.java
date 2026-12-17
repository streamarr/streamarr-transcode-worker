package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.join;
import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.utf8;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.Charset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// The inputs are WebVTT documents as FFmpeg's WebVTT muxer writes them. The rules come from the
// worker contract's SUBTITLE_DOCUMENT_FORMAT_WEBVTT and streamarr/streamarr-server#60: no & outside
// a character reference, no < outside a WebVTT tag (c, i, b, u, ruby, rt, v, lang or a timestamp),
// each line of a right-to-left track's cues in U+202B ... U+202C, and no X-TIMESTAMP-MAP.
@Tag("UnitTest")
@DisplayName("Delivered WebVTT Tests")
class DeliveredWebVttTest {

  @Test
  @DisplayName("Should escape an ampersand when it begins no character reference")
  void shouldEscapeAnAmpersandWhenItBeginsNoCharacterReference() {
    var delivered = delivered(oneCue("AT&T & friends"));

    assertThat(delivered.document()).isEqualTo(oneCue("AT&amp;T &amp; friends"));
  }

  @Test
  @DisplayName("Should keep each character reference when the cue text holds one")
  void shouldKeepEachCharacterReferenceWhenTheCueTextHoldsOne() {
    var text =
        "&amp; &AMP; &lt; &gt; &#38; &#x26; &#X26; &lrm; &nbsp; &eacute; &NotNestedLessLess;";

    var delivered = delivered(oneCue(text));

    assertThat(delivered.document()).isEqualTo(oneCue(text));
  }

  @Test
  @DisplayName("Should escape an ampersand when HTML names no character reference after it")
  void shouldEscapeAnAmpersandWhenHtmlNamesNoCharacterReferenceAfterIt() {
    var delivered = delivered(oneCue("AT&T; next &Amp; &bogus; &nbsp1;"));

    assertThat(delivered.document())
        .isEqualTo(oneCue("AT&amp;T; next &amp;Amp; &amp;bogus; &amp;nbsp1;"));
  }

  @Test
  @DisplayName("Should escape an ampersand when its reference is incomplete")
  void shouldEscapeAnAmpersandWhenItsReferenceIsIncomplete() {
    var delivered = delivered(oneCue("&amp &#38 &#x; & ; &;"));

    assertThat(delivered.document()).isEqualTo(oneCue("&amp;amp &amp;#38 &amp;#x; &amp; ; &amp;;"));
  }

  @Test
  @DisplayName("Should keep each WebVTT tag when the cue text holds one")
  void shouldKeepEachWebVttTagWhenTheCueTextHoldsOne() {
    var text =
        """
        <c.yellow.bg_blue>a</c> <i>b</i> <b>c</b> <u>d</u>
        <ruby>漢<rt>kan</rt></ruby> <v Bob>e</v> <v.loud Bob Smith>f</v>
        <lang en-US>g</lang> <00:00:01.500>h <01:02:03.456>i\
        """;

    var delivered = delivered(oneCue(text));

    assertThat(delivered.document()).isEqualTo(oneCue(text));
  }

  @Test
  @DisplayName("Should escape a less-than sign when it begins no WebVTT tag")
  void shouldEscapeALessThanSignWhenItBeginsNoWebVttTag() {
    var delivered =
        delivered(
            oneCue(
                """
                I <3 you
                <font color="red">red</font>
                <I>upper</I> <span>s</span>
                a < b < i> <
                <00:01.5>late\
                """));

    assertThat(delivered.document())
        .isEqualTo(
            oneCue(
                """
                I &lt;3 you
                &lt;font color="red">red&lt;/font>
                &lt;I>upper&lt;/I> &lt;span>s&lt;/span>
                a &lt; b &lt; i> &lt;
                &lt;00:01.5>late\
                """));
  }

  @Test
  @DisplayName(
      "Should escape a less-than sign when its timestamp holds more than 59 minutes or seconds")
  void shouldEscapeALessThanSignWhenItsTimestampHoldsMoreThan59MinutesOrSeconds() {
    var delivered =
        delivered(oneCue("<00:99.000>a <00:00:60.000>b <00:60:00.000>c <99:59:59.999>d"));

    assertThat(delivered.document())
        .isEqualTo(oneCue("&lt;00:99.000>a &lt;00:00:60.000>b &lt;00:60:00.000>c <99:59:59.999>d"));
  }

  @Test
  @DisplayName(
      "Should escape the greater-than sign of each timing arrow when the cue text holds one")
  void shouldEscapeTheGreaterThanSignOfEachTimingArrowWhenTheCueTextHoldsOne() {
    // A WebVTT parser reads a cue line holding --> as the next cue's timing line. A tag that would
    // end in --> is no tag, so its < is escaped too.
    var delivered =
        delivered(
            oneCue(
                """
                --> at the start
                A --> B
                a--->b
                <v Ann-->Hi</v> <c.x-->y</c>
                > quoted, a->b\
                """));

    assertThat(delivered.document())
        .isEqualTo(
            oneCue(
                """
                --&gt; at the start
                A --&gt; B
                a---&gt;b
                &lt;v Ann--&gt;Hi</v> &lt;c.x--&gt;y</c>
                > quoted, a->b\
                """));
  }

  @Test
  @DisplayName("Should escape an ampersand when a voice annotation holds it")
  void shouldEscapeAnAmpersandWhenAVoiceAnnotationHoldsIt() {
    var delivered = delivered(oneCue("<v Tom & Jerry>Hi</v>"));

    assertThat(delivered.document()).isEqualTo(oneCue("<v Tom &amp; Jerry>Hi</v>"));
  }

  @Test
  @DisplayName("Should escape a less-than sign when a voice annotation holds it")
  void shouldEscapeALessThanSignWhenAVoiceAnnotationHoldsIt() {
    // A WebVTT parser reads everything up to the tag's first > as the annotation, so the < inside
    // it begins no tag although "<i>" follows it.
    var delivered = delivered(oneCue("<v Ann <i>Hi</v>"));

    assertThat(delivered.document()).isEqualTo(oneCue("<v Ann &lt;i>Hi</v>"));
  }

  @Test
  @DisplayName("Should keep the cue identifier and settings when the cue text is escaped")
  void shouldKeepTheCueIdentifierAndSettingsWhenTheCueTextIsEscaped() {
    var delivered =
        delivered(
            """
            WEBVTT

            intro & <1>
            00:01.000 --> 00:02.000 line:10% align:start
            Hi & bye

            """);

    assertThat(delivered.document())
        .isEqualTo(
            """
            WEBVTT

            intro & <1>
            00:01.000 --> 00:02.000 line:10% align:start
            Hi &amp; bye
            """);
  }

  @Test
  @DisplayName(
      "Should wrap each cue line in a right-to-left embedding when the track runs right to left")
  void shouldWrapEachCueLineInARightToLeftEmbeddingWhenTheTrackRunsRightToLeft() {
    var delivered =
        DeliveredWebVtt.from(
            utf8(
                """
                WEBVTT

                greeting
                00:01.000 --> 00:02.000
                שלום
                مرحبا

                00:03.000 --> 00:04.000
                <i>עולם</i>
                """),
            true);

    assertThat(delivered.document())
        .isEqualTo(
            """
            WEBVTT

            greeting
            00:01.000 --> 00:02.000
            \u202Bשלום\u202C
            \u202Bمرحبا\u202C

            00:03.000 --> 00:04.000
            \u202B<i>עולם</i>\u202C
            """);
  }

  @Test
  @DisplayName("Should leave a cue out and count it when it ends no later than it starts")
  void shouldLeaveACueOutAndCountItWhenItEndsNoLaterThanItStarts() {
    // The one pass clamps a cue that ends before media time zero to zero length.
    var delivered =
        delivered(
            """
            WEBVTT

            00:00.000 --> 00:00.000
            before media time zero

            00:00.000 --> 00:00.500
            spans media time zero

            00:02.000 --> 00:01.000
            ends before it starts

            """);

    assertThat(delivered.document())
        .isEqualTo(
            """
            WEBVTT

            00:00.000 --> 00:00.500
            spans media time zero
            """);
    assertThat(delivered.cueCount()).isEqualTo(1);
    assertThat(delivered.zeroDurationCueCount()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should compare cue times by value when one of them runs past an hour")
  void shouldCompareCueTimesByValueWhenOneOfThemRunsPastAnHour() {
    var document =
        """
        WEBVTT

        59:59.000 --> 01:00:00.500
        across the hour

        01:30:00.000 --> 01:31:00.000
        past the hour
        """;

    var delivered = delivered(document);

    assertThat(delivered.document()).isEqualTo(document);
    assertThat(delivered.cueCount()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should keep a cue with a replacement character when its text is not UTF-8")
  void shouldKeepACueWithAReplacementCharacterWhenItsTextIsNotUtf8() {
    var delivered =
        DeliveredWebVtt.from(
            join(
                utf8("WEBVTT\n\n00:01.000 --> 00:02.000\n"),
                "Café".getBytes(Charset.forName("windows-1252")),
                utf8("\n\n00:03.000 --> 00:04.000\nkept\n\n")),
            false);

    assertThat(delivered.document())
        .isEqualTo(
            """
            WEBVTT

            00:01.000 --> 00:02.000
            Caf�

            00:03.000 --> 00:04.000
            kept
            """);
    assertThat(delivered.cueCount()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should write a bare header when the source header carries a timestamp map")
  void shouldWriteABareHeaderWhenTheSourceHeaderCarriesATimestampMap() {
    var delivered =
        delivered(
            """
            WEBVTT - Episode 1
            X-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000

            00:01.000 --> 00:02.000
            Hello
            """);

    assertThat(delivered.document()).isEqualTo(oneCue("Hello"));
  }

  @Test
  @DisplayName("Should leave a block out when it holds no cue timing")
  void shouldLeaveABlockOutWhenItHoldsNoCueTiming() {
    var delivered =
        delivered(
            """
            WEBVTT

            NOTE written by hand

            an identifier without a timing

            00:01.000 --> 00:02.000
            Hello
            """);

    assertThat(delivered.document()).isEqualTo(oneCue("Hello"));
    assertThat(delivered.cueCount()).isEqualTo(1);
    assertThat(delivered.unreadableCueCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should keep each region and style block unchanged when it comes before the first cue")
  void shouldKeepEachRegionAndStyleBlockUnchangedWhenItComesBeforeTheFirstCue() {
    // A WebVTT parser reads a region or style block only in the header, before the first cue.
    var delivered =
        delivered(
            """
            WEBVTT

            REGION
            id:bottom
            width:40%

            NOTE written by hand

            STYLE\t
            ::cue(v[voice="Tom & Jerry"]) { color: yellow }

            00:01.000 --> 00:02.000 region:bottom
            Hello
            """);

    assertThat(delivered.document())
        .isEqualTo(
            """
            WEBVTT

            REGION
            id:bottom
            width:40%

            STYLE\t
            ::cue(v[voice="Tom & Jerry"]) { color: yellow }

            00:01.000 --> 00:02.000 region:bottom
            Hello
            """);
    assertThat(delivered.cueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should keep the text after a blank line in its cue when the cue holds an empty line")
  void shouldKeepTheTextAfterABlankLineInItsCueWhenTheCueHoldsAnEmptyLine() {
    // FFmpeg 8.1.3 writes an empty line of cue text as a blank line, here converting the ASS
    // dialogues {\p1}{\p0}\NExit, Line one\N\NLine three and Last\N.
    var delivered =
        delivered(
            """
            WEBVTT

            00:01.000 --> 00:02.000

            Exit

            00:03.000 --> 00:04.000
            Line one

            Line three

            00:05.000 --> 00:06.000
            Last


            """);

    assertThat(delivered.document())
        .isEqualTo(
            """
            WEBVTT

            00:01.000 --> 00:02.000
            Exit

            00:03.000 --> 00:04.000
            Line one
            Line three

            00:05.000 --> 00:06.000
            Last
            """);
    assertThat(delivered.cueCount()).isEqualTo(3);
    assertThat(delivered.unreadableCueCount()).isZero();
  }

  @Test
  @DisplayName("Should keep a line with a timing arrow as cue text when it follows a blank line")
  void shouldKeepALineWithATimingArrowAsCueTextWhenItFollowsABlankLine() {
    // FFmpeg 8.1.3 converting the ASS dialogues Line one\N\NA --> B and Next.
    var delivered =
        delivered(
            """
            WEBVTT

            00:01.000 --> 00:02.000
            Line one

            A --> B

            00:03.000 --> 00:04.000
            Next
            """);

    assertThat(delivered.document())
        .isEqualTo(
            """
            WEBVTT

            00:01.000 --> 00:02.000
            Line one
            A --&gt; B

            00:03.000 --> 00:04.000
            Next
            """);
    assertThat(delivered.cueCount()).isEqualTo(2);
    assertThat(delivered.unreadableCueCount()).isZero();
  }

  @Test
  @DisplayName("Should leave the text after a blank line out with its cue when the cue is left out")
  void shouldLeaveTheTextAfterABlankLineOutWithItsCueWhenTheCueIsLeftOut() {
    var delivered =
        delivered(
            """
            WEBVTT

            00:00.000 --> 00:00.000

            before media time zero

            00:01.000 --> 00:02.000
            Hello
            """);

    assertThat(delivered.document()).isEqualTo(oneCue("Hello"));
    assertThat(delivered.cueCount()).isEqualTo(1);
    assertThat(delivered.zeroDurationCueCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should count a cue as unreadable when its timing line holds no WebVTT timestamps")
  void shouldCountACueAsUnreadableWhenItsTimingLineHoldsNoWebVttTimestamps() {
    // A source cue that the delivered document lacks is a lost line of the track.
    var delivered =
        delivered(
            """
            WEBVTT

            00:01 --> 00:02
            no milliseconds

            1:00:01.000 --> 1:00:02.000
            one digit of hours

            00:59.000 --> 00:60.000
            sixty seconds

            00:01:00.000 --> 00:60:00.000
            sixty minutes

            --> 00:02.000
            no start time

            00:01.000 --> 00:02.000
            Hello
            """);

    assertThat(delivered.document()).isEqualTo(oneCue("Hello"));
    assertThat(delivered.cueCount()).isEqualTo(1);
    assertThat(delivered.zeroDurationCueCount()).isZero();
    assertThat(delivered.unreadableCueCount()).isEqualTo(5);
  }

  @Test
  @DisplayName("Should write only the header when the track has no cues")
  void shouldWriteOnlyTheHeaderWhenTheTrackHasNoCues() {
    var delivered = delivered("WEBVTT\n\n");

    assertThat(delivered.document()).isEqualTo("WEBVTT\n");
    assertThat(delivered.cueCount()).isZero();
  }

  @Test
  @DisplayName("Should read each cue when its lines end in carriage returns")
  void shouldReadEachCueWhenItsLinesEndInCarriageReturns() {
    var delivered =
        delivered(
            """
            WEBVTT\r
            \r
            00:01.000 --> 00:02.000\r
            A & B\r
            \r
            00:03.000 --> 00:04.000\r
            C\r
            """);

    assertThat(delivered.document())
        .isEqualTo(
            """
            WEBVTT

            00:01.000 --> 00:02.000
            A &amp; B

            00:03.000 --> 00:04.000
            C
            """);
    assertThat(delivered.cueCount()).isEqualTo(2);
  }

  private static DeliveredWebVtt delivered(String webVtt) {
    return DeliveredWebVtt.from(utf8(webVtt), false);
  }

  private static String oneCue(String text) {
    return """
    WEBVTT

    00:01.000 --> 00:02.000
    %s
    """
        .formatted(text);
  }
}
