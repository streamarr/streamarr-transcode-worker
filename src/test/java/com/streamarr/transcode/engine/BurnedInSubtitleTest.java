package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Burned-In Subtitle Tests")
class BurnedInSubtitleTest {

  @ParameterizedTest(name = "stream {0}")
  @ValueSource(ints = {-1, Integer.MIN_VALUE})
  @DisplayName("Should reject the subtitle when its stream index is negative")
  void shouldRejectTheSubtitleWhenItsStreamIndexIsNegative(int streamIndex) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new BurnedInSubtitle(streamIndex))
        .withMessageContaining("stream of the source");
  }

  @Test
  @DisplayName("Should reject the encode when it burns in the stream that it encodes")
  void shouldRejectTheEncodeWhenItBurnsInTheStreamThatItEncodes() {
    var encode =
        VideoDecisionFixtures.encodeBuilder()
            .streamIndex(2)
            .burnedInSubtitle(Optional.of(new BurnedInSubtitle(2)));

    assertThatIllegalArgumentException()
        .isThrownBy(encode::build)
        .withMessageContaining("its own video stream");
  }

  @Test
  @DisplayName("Should keep the subtitle when an encode burns in another stream than its video")
  void shouldKeepTheSubtitleWhenAnEncodeBurnsInAnotherStreamThanItsVideo() {
    var encode =
        VideoDecisionFixtures.encodeBuilder()
            .streamIndex(2)
            .burnedInSubtitle(Optional.of(new BurnedInSubtitle(0)))
            .build();

    assertThat(encode.burnedInSubtitle()).contains(new BurnedInSubtitle(0));
  }
}
