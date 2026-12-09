package com.streamarr.transcode.engine.subtitle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Output Limit Tests")
class OutputLimitTest {

  private static final long UNSTATED = 536_870_912L;

  @Test
  @DisplayName("Should allow twice each document's length limit when every limit is stated")
  void shouldAllowTwiceEachDocumentsLengthLimitWhenEveryLimitIsStated() {
    assertThat(OutputLimit.forDocuments(List.of(OptionalLong.of(1_000), OptionalLong.of(250))))
        .isEqualTo(2_500);
  }

  @Test
  @DisplayName("Should allow 512 MiB when the request states no document length limit")
  void shouldAllow512MibWhenTheRequestStatesNoDocumentLengthLimit() {
    var unstated = OptionalLong.empty();

    assertThat(OutputLimit.forDocuments(List.of(unstated, unstated, unstated))).isEqualTo(UNSTATED);
  }

  @Test
  @DisplayName(
      "Should allow twice the stated limits and 512 MiB more when another document's limit is"
          + " unstated")
  void shouldAllowTwiceTheStatedLimitsAnd512MibMoreWhenAnotherDocumentsLimitIsUnstated() {
    assertThat(OutputLimit.forDocuments(List.of(OptionalLong.of(8), OptionalLong.empty())))
        .isEqualTo(16 + UNSTATED);
  }

  @Test
  @DisplayName("Should allow the exact sum when it is the largest that fits in a long")
  void shouldAllowTheExactSumWhenItIsTheLargestThatFitsInALong() {
    var limit = OptionalLong.of(Long.MAX_VALUE / 4);

    assertThat(OutputLimit.forDocuments(List.of(limit, limit))).isEqualTo(Long.MAX_VALUE / 4 * 4);
  }

  @Test
  @DisplayName("Should allow the most a long holds when the stated limits' sum would overflow")
  void shouldAllowTheMostALongHoldsWhenTheStatedLimitsSumWouldOverflow() {
    var limit = OptionalLong.of(Long.MAX_VALUE / 4 + 1);

    assertThat(OutputLimit.forDocuments(List.of(limit, limit))).isEqualTo(Long.MAX_VALUE);
  }

  @Test
  @DisplayName("Should allow the most a long holds when 512 MiB more would overflow")
  void shouldAllowTheMostALongHoldsWhen512MibMoreWouldOverflow() {
    var limits = List.of(OptionalLong.of(Long.MAX_VALUE / 2), OptionalLong.empty());

    assertThat(OutputLimit.forDocuments(limits)).isEqualTo(Long.MAX_VALUE);
  }

  @Test
  @DisplayName("Should allow a font its length limit when one is stated")
  void shouldAllowAFontItsLengthLimitWhenOneIsStated() {
    assertThat(OutputLimit.forFont(OptionalLong.of(1_000))).isEqualTo(1_000);
  }

  @Test
  @DisplayName("Should allow a font 512 MiB when the request states no font length limit")
  void shouldAllowAFont512MibWhenTheRequestStatesNoFontLengthLimit() {
    assertThat(OutputLimit.forFont(OptionalLong.empty())).isEqualTo(UNSTATED);
  }

  @Test
  @DisplayName("Should refuse the font length limit when it is missing")
  void shouldRefuseTheFontLengthLimitWhenItIsMissing() {
    assertThatNullPointerException().isThrownBy(() -> OutputLimit.forFont(null));
  }

  @Test
  @DisplayName("Should refuse the document length limits when they are missing")
  void shouldRefuseTheDocumentLengthLimitsWhenTheyAreMissing() {
    assertThatNullPointerException().isThrownBy(() -> OutputLimit.forDocuments(null));
  }
}
