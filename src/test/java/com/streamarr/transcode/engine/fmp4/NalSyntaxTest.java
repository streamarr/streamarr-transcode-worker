package com.streamarr.transcode.engine.fmp4;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("NAL Syntax Tests")
class NalSyntaxTest {

  // However many of its bytes are zero, a unit keeps its header, so that it still names its type.
  @ParameterizedTest(name = "{0}")
  @EnumSource(NalSyntax.class)
  @DisplayName(
      "Should keep the NAL unit header when every byte of the unit, the header too, is zero")
  void shouldKeepTheNalUnitHeaderWhenEveryByteOfTheUnitIsZero(NalSyntax syntax) {
    var unit = new byte[syntax.headerBytes() + 3];

    assertThat(syntax.withoutTrailingZeroBytes(unit)).isEqualTo(new byte[syntax.headerBytes()]);
  }
}
