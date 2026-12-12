package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Required Component Tests")
class RequiredComponentTest {

  @ParameterizedTest(name = "{0}")
  @MethodSource("valuesLackingARequiredComponent")
  @DisplayName("Should refuse to build a segment value when it lacks a required component")
  void shouldRefuseToBuildASegmentValueWhenItLacksARequiredComponent(
      String component, ThrowingCallable building) {
    assertThatNullPointerException().isThrownBy(building).withMessageContaining(component);
  }

  static Stream<Arguments> valuesLackingARequiredComponent() {
    return Stream.of(
        Arguments.of(
            "mediaDuration", (ThrowingCallable) () -> new ProductionTiming(null, Duration.ZERO)),
        Arguments.of(
            "productionTime", (ThrowingCallable) () -> new ProductionTiming(Duration.ZERO, null)),
        Arguments.of("clock", (ThrowingCallable) () -> new ProductionTimer(null)),
        Arguments.of(
            "copyCommand",
            (ThrowingCallable) () -> new FfmpegPipeline.RpuMovingPipe(null, List.of(), true)),
        Arguments.of(
            "encodeCommand",
            (ThrowingCallable) () -> new FfmpegPipeline.RpuMovingPipe(List.of(), null, true)));
  }
}
