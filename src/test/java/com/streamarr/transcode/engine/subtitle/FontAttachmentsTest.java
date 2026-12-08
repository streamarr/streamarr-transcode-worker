package com.streamarr.transcode.engine.subtitle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

// The font rule and the stated length of a name are the worker contract's SubtitleFont rules.
@Tag("UnitTest")
@DisplayName("Font Attachment Tests")
class FontAttachmentsTest {

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "font/ttf",
        "font/otf",
        "font/woff2",
        "FONT/TTF",
        "application/x-font-ttf",
        "application/x-font-opentype",
        "Application/X-Font",
        "application/x-truetype-font",
        "APPLICATION/VND.MS-OPENTYPE",
        "application/font-sfnt"
      })
  @DisplayName("Should read an attachment as a font when its media type names a font")
  void shouldReadAnAttachmentAsAFontWhenItsMediaTypeNamesAFont(String mediaType) {
    assertThat(FontAttachments.isFont(Optional.of(mediaType), Optional.empty())).isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"Synthetic.ttf", "SYNTHETIC.OTF", "collection.Ttc", "collection.otc"})
  @DisplayName("Should read an attachment as a font when its file name ends in a font extension")
  void shouldReadAnAttachmentAsAFontWhenItsFileNameEndsInAFontExtension(String fileName) {
    assertThat(
            FontAttachments.isFont(Optional.of("application/octet-stream"), Optional.of(fileName)))
        .isTrue();
  }

  static Stream<Arguments> attachmentsThatAreNoFonts() {
    return Stream.of(
        Arguments.of(Optional.of("image/jpeg"), Optional.of("cover.jpg")),
        Arguments.of(Optional.of("text/plain"), Optional.of("notes.txt")),
        Arguments.of(Optional.of("application/font-woff"), Optional.of("legacy.woff")),
        Arguments.of(Optional.of("application/octet-stream"), Optional.of("Synthetic.ttf.bak")),
        Arguments.of(Optional.of("fonts/ttf"), Optional.empty()),
        Arguments.of(Optional.of("font"), Optional.of("ttf")),
        Arguments.of(Optional.empty(), Optional.empty()));
  }

  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("attachmentsThatAreNoFonts")
  @DisplayName(
      "Should read an attachment as no font when neither its media type nor its name names one")
  void shouldReadAnAttachmentAsNoFontWhenNeitherItsMediaTypeNorItsNameNamesOne(
      Optional<String> mediaType, Optional<String> fileName) {
    assertThat(FontAttachments.isFont(mediaType, fileName)).isFalse();
  }

  @Test
  @DisplayName("Should report a name when it holds at most the stated bytes of UTF-8")
  void shouldReportANameWhenItHoldsAtMostTheStatedBytesOfUtf8() {
    var ascii = "a".repeat(512);
    var twoByteCharacters = "é".repeat(256);

    assertThat(FontAttachments.reported(Optional.of(ascii), 512)).contains(ascii);
    assertThat(FontAttachments.reported(Optional.of(twoByteCharacters), 512))
        .contains(twoByteCharacters);
  }

  @Test
  @DisplayName("Should leave a name out when it holds more than the stated bytes of UTF-8")
  void shouldLeaveANameOutWhenItHoldsMoreThanTheStatedBytesOfUtf8() {
    // 257 characters of two bytes each: 514 bytes, though only 257 characters.
    assertThat(FontAttachments.reported(Optional.of("a".repeat(513)), 512)).isEmpty();
    assertThat(FontAttachments.reported(Optional.of("é".repeat(257)), 512)).isEmpty();
  }

  @Test
  @DisplayName("Should leave every name out when the stated length is 0")
  void shouldLeaveEveryNameOutWhenTheStatedLengthIs0() {
    assertThat(FontAttachments.reported(Optional.of("a"), 0)).isEmpty();
  }

  @Test
  @DisplayName("Should refuse a name or type when it is missing")
  void shouldRefuseANameOrTypeWhenItIsMissing() {
    assertThatNullPointerException().isThrownBy(() -> FontAttachments.reported(null, 512));
  }

  @Test
  @DisplayName("Should leave a name out when it is missing")
  void shouldLeaveANameOutWhenItIsMissing() {
    assertThat(FontAttachments.reported(Optional.empty(), 512)).isEmpty();
    assertThat(FontAttachments.reported(Optional.of(""), 512)).isEmpty();
  }
}
