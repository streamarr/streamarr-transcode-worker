package com.streamarr.transcode.probe.container;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.probe.container.KeyframeIndex.TimeBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream Measurement Tests")
class StreamMeasurementTest {

  @Test
  @DisplayName("Should keep its interval counts when a caller changes an array it passed or read")
  void shouldKeepItsIntervalCountsWhenACallerChangesAnArrayItPassedOrRead() {
    var bytes = new int[] {60, 40};
    var packets = new int[] {6, 4};
    var measurement =
        StreamMeasurement.builder()
            .streamIndex(0)
            .timeBase(new TimeBase(1, 1_000))
            .intervalBytes(bytes)
            .intervalPacketCounts(packets)
            .build();

    bytes[0] = 0;
    packets[0] = 0;
    measurement.intervalBytes()[1] = 0;
    measurement.intervalPacketCounts()[1] = 0;

    assertThat(measurement.intervalBytes()).containsExactly(60, 40);
    assertThat(measurement.intervalPacketCounts()).containsExactly(6, 4);
  }
}
