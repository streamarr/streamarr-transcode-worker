package com.streamarr.transcode.engine.subtitle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.OptionalLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Output Limit Tests")
class OutputLimitTest {

  @Test
  @DisplayName("Should allow twice the document length limit for each document when one is stated")
  void shouldAllowTwiceTheDocumentLengthLimitForEachDocumentWhenOneIsStated() {
    assertThat(OutputLimit.forDocuments(3, OptionalLong.of(1_000))).isEqualTo(6_000);
  }

  @Test
  @DisplayName("Should allow 512 MiB when the request states no document length limit")
  void shouldAllow512MibWhenTheRequestStatesNoDocumentLengthLimit() {
    assertThat(OutputLimit.forDocuments(3, OptionalLong.empty())).isEqualTo(536_870_912L);
  }

  @Test
  @DisplayName("Should allow the exact product when it is the largest that fits in a long")
  void shouldAllowTheExactProductWhenItIsTheLargestThatFitsInALong() {
    assertThat(OutputLimit.forDocuments(2, OptionalLong.of(Long.MAX_VALUE / 4)))
        .isEqualTo(Long.MAX_VALUE / 4 * 4);
  }

  @Test
  @DisplayName("Should allow the most a long holds when the product would overflow")
  void shouldAllowTheMostALongHoldsWhenTheProductWouldOverflow() {
    assertThat(OutputLimit.forDocuments(2, OptionalLong.of(Long.MAX_VALUE / 4 + 1)))
        .isEqualTo(Long.MAX_VALUE);
  }

  @Test
  @DisplayName("Should allow a font its length limit when one is stated")
  void shouldAllowAFontItsLengthLimitWhenOneIsStated() {
    assertThat(OutputLimit.forFont(OptionalLong.of(1_000))).isEqualTo(1_000);
  }

  @Test
  @DisplayName("Should allow a font 512 MiB when the request states no font length limit")
  void shouldAllowAFont512MibWhenTheRequestStatesNoFontLengthLimit() {
    assertThat(OutputLimit.forFont(OptionalLong.empty())).isEqualTo(536_870_912L);
  }

  @Test
  @DisplayName("Should refuse the font length limit when it is missing")
  void shouldRefuseTheFontLengthLimitWhenItIsMissing() {
    assertThatNullPointerException().isThrownBy(() -> OutputLimit.forFont(null));
  }

  @Test
  @DisplayName("Should refuse the document length limit when it is missing")
  void shouldRefuseTheDocumentLengthLimitWhenItIsMissing() {
    assertThatNullPointerException().isThrownBy(() -> OutputLimit.forDocuments(1, null));
  }
}
