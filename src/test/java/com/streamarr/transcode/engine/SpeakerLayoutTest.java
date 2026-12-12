package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

@Tag("UnitTest")
@DisplayName("Speaker Layout")
class SpeakerLayoutTest {

  @ParameterizedTest(name = "{0}")
  @CsvFileSource(resources = "/audio/ffmpeg-8.1-layouts.csv")
  @DisplayName("Should keep speaker order when the probe names a standard channel layout")
  void shouldKeepSpeakerOrderWhenTheProbeNamesAStandardChannelLayout(
      String layout, String decomposition) {
    assertThat(SpeakerLayout.parse(layout).orElseThrow().speakers())
        .extracting(Speaker::name)
        .containsExactly(decomposition.split("\\+"));
  }
}
