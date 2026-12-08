package com.streamarr.transcode.engine.subtitle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.OptionalLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Pass Output Limit Tests")
class PassOutputLimitTest {

  @Test
  @DisplayName("Should allow twice the document length limit for each track when one is stated")
  void shouldAllowTwiceTheDocumentLengthLimitForEachTrackWhenOneIsStated() {
    assertThat(PassOutputLimit.forTracks(3, OptionalLong.of(1_000))).isEqualTo(6_000);
  }

  @Test
  @DisplayName("Should allow 512 MiB when the request states no document length limit")
  void shouldAllow512MibWhenTheRequestStatesNoDocumentLengthLimit() {
    assertThat(PassOutputLimit.forTracks(3, OptionalLong.empty())).isEqualTo(536_870_912L);
  }

  @Test
  @DisplayName("Should allow the exact product when it is the largest that fits in a long")
  void shouldAllowTheExactProductWhenItIsTheLargestThatFitsInALong() {
    assertThat(PassOutputLimit.forTracks(2, OptionalLong.of(Long.MAX_VALUE / 4)))
        .isEqualTo(Long.MAX_VALUE / 4 * 4);
  }

  @Test
  @DisplayName("Should allow the most a long holds when the product would overflow")
  void shouldAllowTheMostALongHoldsWhenTheProductWouldOverflow() {
    assertThat(PassOutputLimit.forTracks(2, OptionalLong.of(Long.MAX_VALUE / 4 + 1)))
        .isEqualTo(Long.MAX_VALUE);
  }

  @Test
  @DisplayName("Should refuse the document length limit when it is missing")
  void shouldRefuseTheDocumentLengthLimitWhenItIsMissing() {
    assertThatNullPointerException().isThrownBy(() -> PassOutputLimit.forTracks(1, null));
  }
}
