package com.streamarr.transcode.probe;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HexFormat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("UnitTest")
@DisplayName("Codec Strings Tests")
class CodecStringsTest {

  @Test
  @DisplayName("Should keep the constraint byte when an AVC profile sets constraint flags")
  void shouldKeepTheConstraintByteWhenAnAvcProfileSetsConstraintFlags() {
    // Constrained Baseline: profile_idc 66, constraint_set0 and constraint_set1, level 3.0.
    assertThat(CodecStrings.avc("avc1", bytes("42 c0 1e"))).isEqualTo("avc1.42C01E");
  }

  @ParameterizedTest(name = "{1}")
  @CsvFileSource(resources = "/codec/hevc.csv")
  @DisplayName("Should spell each HEVC field when the general profile declares it")
  void shouldSpellEachHevcFieldWhenTheGeneralProfileDeclaresIt(
      String generalProfile, String expected) {
    assertThat(CodecStrings.hevc("hvc1", HexFormat.of().parseHex(generalProfile)))
        .isEqualTo(expected);
  }

  @ParameterizedTest(name = "{2}")
  @CsvSource({
    "0x08, 0x00, av01.0.08M.08",
    "0x0d, 0xc0, av01.0.13H.10",
    "0x4d, 0x60, av01.2.13M.12",
    "0x2d, 0x60, av01.1.13M.10",
  })
  @DisplayName("Should state the bit depth that the AV1 profile allows when the record flags it")
  void shouldStateTheBitDepthThatTheAv1ProfileAllowsWhenTheRecordFlagsIt(
      String profileAndLevel, String flags, String expected) {
    assertThat(CodecStrings.av1(Integer.decode(profileAndLevel), Integer.decode(flags)))
        .isEqualTo(expected);
  }

  private static byte[] bytes(String hex) {
    return HexFormat.ofDelimiter(" ").parseHex(hex);
  }
}
