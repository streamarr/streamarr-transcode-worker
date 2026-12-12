package com.streamarr.transcode.engine.fmp4;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.VideoDecisionFixtures;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Initialization Segment Parameter Set Tests")
class InitializationSegmentParameterSetTest {

  // An hvcC's fields before its arrays: version 1, Main at level 3.0 and 4-byte NAL unit lengths.
  private static final String HVCC_FIELDS = "0101600000009000000000005AF000FCFDF8F800000F";
  // Complete arrays of VPS (32), SPS (33) and PPS (34): array_completeness 1 and the type.
  private static final int COMPLETE_VPS_ARRAY = 0xA0;
  private static final int COMPLETE_SPS_ARRAY = 0xA1;
  private static final int COMPLETE_PPS_ARRAY = 0xA2;
  private static final String VPS = "40010C01FFFF016000000300900000030000030078959809";
  private static final String SPS = "420101016000000300900000030000030078A00502016965";
  // The PPS that the record of a copy carried with the first byte of the next start code.
  private static final String PPS = "4401C073C189";
  private static final String HEVC_COPY_CODEC_STRING = "hvc1.1.6.L90.90";

  @Test
  @DisplayName(
      "Should hold each parameter set of the record without its trailing zero bytes when the record"
          + " that FFmpeg wrote ends them with zero bytes")
  void shouldHoldEachParameterSetWithoutItsTrailingZeroBytesWhenTheRecordEndsThemWithZeroBytes() {
    var written =
        hvc1Segment(
            array(COMPLETE_VPS_ARRAY, VPS + "00"),
            array(COMPLETE_SPS_ARRAY, SPS + "0000"),
            array(COMPLETE_PPS_ARRAY, PPS + "00"));

    var delivered =
        InitializationSegmentRewrite.rewrite(
            VideoDecisionFixtures.copyOf(HEVC_COPY_CODEC_STRING), written);

    assertThat(arraysOf(delivered))
        .containsExactly(
            array(COMPLETE_VPS_ARRAY, VPS),
            array(COMPLETE_SPS_ARRAY, SPS),
            array(COMPLETE_PPS_ARRAY, PPS));
  }

  @Test
  @DisplayName(
      "Should keep the record's parameter sets byte for byte when none ends with a zero byte")
  void shouldKeepTheRecordsParameterSetsByteForByteWhenNoneEndsWithAZeroByte() {
    // The VPS and SPS hold zero bytes inside them, which belong to the NAL units.
    var arrays =
        List.of(
            array(COMPLETE_VPS_ARRAY, VPS),
            array(COMPLETE_SPS_ARRAY, SPS),
            array(COMPLETE_PPS_ARRAY, PPS));

    var delivered =
        InitializationSegmentRewrite.rewrite(
            VideoDecisionFixtures.copyOf(HEVC_COPY_CODEC_STRING),
            hvc1Segment(arrays.toArray(String[]::new)));

    assertThat(arraysOf(delivered)).containsExactlyElementsOf(arrays);
  }

  // An array of one NAL unit, in hex: its first byte, a count of 1, the unit's length and the unit.
  private static String array(int header, String unit) {
    return "%02X0001%04X%s".formatted(header, unit.length() / 2, unit);
  }

  private static InitializationSegment hvc1Segment(String... arrays) {
    var hvcC =
        HexFormat.of()
            .parseHex(HVCC_FIELDS + "%02X".formatted(arrays.length) + String.join("", arrays));
    var sampleEntry = IsoBoxes.box("hvc1", new byte[78], IsoBoxes.box("hvcC", hvcC));
    return new InitializationSegment(
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.moov(
                IsoBoxes.Track.video().sampleEntry(sampleEntry).build(),
                IsoBoxes.Track.audio().build())));
  }

  // Each NAL unit of the delivered record, as an array of that one unit in the form that array()
  // writes.
  private static List<String> arraysOf(InitializationSegment segment) {
    var sampleEntry = CodecConfigurationReader.firstVideoSampleEntryOf(segment).orElseThrow();
    return CodecConfigurationReader.hevcRecordOf(sampleEntry).arrays().stream()
        .flatMap(
            array ->
                array.nalUnits().stream()
                    .map(
                        unit ->
                            array(array.header(), HexFormat.of().withUpperCase().formatHex(unit))))
        .toList();
  }
}
