package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("UnitTest")
@DisplayName("Track Frames Tests")
class TrackFramesTest {

  private static final StreamTime AT_HALF_A_SECOND = new StreamTime(500, 1, 1000);

  @ParameterizedTest(name = "a first frame of {0} and later frames of {1} samples")
  @CsvSource({"0, 1024", "-1, 1024", "1024, 0", "1024, -1"})
  @DisplayName("Should refuse the frames when the first frame or a later frame holds no samples")
  void shouldRefuseTheFramesWhenTheFirstFrameOrALaterFrameHoldsNoSamples(
      int firstFrameSamples, int frameSamples) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new TrackFrames(AT_HALF_A_SECOND, firstFrameSamples, frameSamples))
        .withMessageContaining("A frame holds samples");
  }

  @Test
  @DisplayName("Should refuse the frames when they lack the first frame's start")
  void shouldRefuseTheFramesWhenTheyLackTheFirstFramesStart() {
    assertThatNullPointerException()
        .isThrownBy(() -> new TrackFrames(null, 1024, 1024))
        .withMessageContaining("firstFrameStart");
  }
}
