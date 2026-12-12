package com.streamarr.transcode.engine.fmp4;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.transcode.engine.fmp4.SyntheticRpus.Nlq;
import com.streamarr.transcode.engine.fmp4.rpu.DolbyVisionRpuException;
import com.streamarr.transcode.engine.fmp4.rpu.Profile81Converter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Dolby Vision RPU Conversion Tests")
class RpuConversionTest {

  private static final HexFormat HEX = HexFormat.of().withUpperCase();

  @Test
  @DisplayName("Should write the bytes that dovi_tool's mode 2 writes when it converts a FEL RPU")
  void shouldWriteTheBytesThatDoviToolsMode2WritesWhenItConvertsAFelRpu() {
    var converted = convertedPayload(SyntheticRpus.profile7());

    assertThat(HEX.formatHex(converted))
        .isEqualTo(HEX.formatHex(SyntheticRpus.convertedProfile7()));
  }

  // dovi_tool replaces the four luma pieces with one identity piece, as it replaces the chroma
  // curves, so the conversion writes the same bytes as of the FEL RPU with one luma piece.
  @Test
  @DisplayName(
      "Should write the bytes that dovi_tool's mode 2 writes when it converts a FEL RPU with four"
          + " luma pieces")
  void shouldWriteTheBytesThatDoviToolsMode2WritesWhenItConvertsAFelRpuWithFourLumaPieces() {
    var converted = convertedPayload(SyntheticRpus.profile7().lumaPieces(4));

    assertThat(HEX.formatHex(converted))
        .isEqualTo(HEX.formatHex(SyntheticRpus.convertedProfile7()));
  }

  @Test
  @DisplayName("Should write the bytes that dovi_tool's mode 2 writes when it converts a MEL RPU")
  void shouldWriteTheBytesThatDoviToolsMode2WritesWhenItConvertsAMelRpu() {
    var converted = convertedPayload(SyntheticRpus.profile7().nlq(Nlq.minimal()));

    assertThat(HEX.formatHex(converted)).isEqualTo(HEX.formatHex(SyntheticRpus.convertedMel()));
  }

  @Test
  @DisplayName(
      "Should write a longer RPU than the source when the profile 8.1 coefficients need emulation"
          + " prevention")
  void shouldWriteALongerRpuThanTheSourceWhenTheProfile81CoefficientsNeedEmulationPrevention() {
    var converter = new Profile81Converter();
    converter.convert(SyntheticRpus.profile7().payload(), true);
    var reuse = SyntheticRpus.profile7().previousRpu(0);

    var converted = HevcEmulationPrevention.escaped(converter.convert(reuse.payload(), false));

    assertThat(converted).hasSizeGreaterThan(reuse.escaped().length);
    assertThat(HEX.formatHex(converted))
        .isEqualTo(HEX.formatHex(SyntheticRpus.convertedPreviousRpu()));
  }

  @Test
  @DisplayName("Should reject a reused mapping when only another stream defined it")
  void shouldRejectAReusedMappingWhenOnlyAnotherStreamDefinedIt() {
    var first = new Profile81Converter();
    var second = new Profile81Converter();
    first.convert(SyntheticRpus.profile7().vdrRpuId(5).payload(), true);
    var reuse = SyntheticRpus.profile7().previousRpu(5).payload();

    assertThatThrownBy(() -> second.convert(reuse, false))
        .isInstanceOf(DolbyVisionRpuException.class)
        .hasMessageContaining("previous RPU 5");
  }

  private static byte[] convertedPayload(SyntheticRpus.Builder source) {
    return HevcEmulationPrevention.escaped(
        new Profile81Converter().convert(source.payload(), true));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unconvertibleRpus")
  @DisplayName("Should reject conversion when the RPU is malformed or unsupported")
  void shouldRejectConversionWhenTheRpuIsMalformedOrUnsupported(String name, byte[] payload) {
    var converter = new Profile81Converter();

    assertThatThrownBy(() -> converter.convert(payload, true))
        .isInstanceOf(DolbyVisionRpuException.class);
  }

  static Stream<Arguments> unconvertibleRpus() {
    var fel = SyntheticRpus.profile7().payload();
    var wrongCrc = fel.clone();
    wrongCrc[wrongCrc.length - 3] ^= 0x01;
    var wrongPrefix = fel.clone();
    wrongPrefix[0] = 0x18;
    var noFinalByte = fel.clone();
    noFinalByte[noFinalByte.length - 1] = 0x7F;
    return Stream.of(
        Arguments.of("an RPU cut in half", Arrays.copyOf(fel, fel.length / 2)),
        Arguments.of("an RPU of five bytes", Arrays.copyOf(fel, 5)),
        Arguments.of("a CRC32 that does not match", wrongCrc),
        Arguments.of("a NAL prefix other than 25", wrongPrefix),
        Arguments.of("a last byte other than 0x80", noFinalByte),
        Arguments.of(
            "an extension block that claims more bytes than the RPU holds",
            SyntheticRpus.profile7().firstBlockClaiming(1_000).payload()),
        Arguments.of(
            "an extension block that claims 2147483648 bytes",
            SyntheticRpus.profile7().firstBlockClaiming(2_147_483_648L).payload()),
        Arguments.of(
            "a coefficient denominator of 24, above the 23 that the syntax allows",
            SyntheticRpus.profile7().coefficientLog2Denom(24).fractionBits(24).payload()),
        Arguments.of(
            "a coefficient denominator of 2147483648 beside fraction fields of no bits",
            SyntheticRpus.profile7()
                .coefficientLog2Denom(2_147_483_648L)
                .fractionBits(0)
                .payload()),
        Arguments.of(
            "a block list of 32 extension blocks, above the 31 that the decoder reads",
            SyntheticRpus.profile7().emptyBlocks(32).payload()),
        Arguments.of(
            "a coefficient denominator of 12, below the 13 that the decoder reads",
            SyntheticRpus.profile7().coefficientLog2Denom(12).fractionBits(12).payload()),
        Arguments.of(
            "a vdr_rpu_id of 16, above the 15 that the decoder reads",
            SyntheticRpus.profile7().vdrRpuId(16).payload()),
        Arguments.of(
            "num_x_partitions_minus1 of 65535, above the 65534 that the decoder reads",
            SyntheticRpus.profile7().partitionsMinus1(65_535, 1).payload()),
        Arguments.of(
            "num_y_partitions_minus1 of 65535, above the 65534 that the decoder reads",
            SyntheticRpus.profile7().partitionsMinus1(2, 65_535).payload()),
        Arguments.of(
            "a base layer of 17 bits, above the 16 that the decoder reads",
            SyntheticRpus.profile7().baseLayerBitDepthMinus8(9).payload()),
        Arguments.of(
            "an enhancement layer of 17 bits, above the 16 that the decoder reads",
            SyntheticRpus.profile7().enhancementLayerBitDepthField(9).payload()),
        Arguments.of(
            "an ext_mapping_idc of 256 above the enhancement layer's bit depth, past the 255 that"
                + " the decoder reads",
            SyntheticRpus.profile7().enhancementLayerBitDepthField(0x10002).payload()),
        Arguments.of(
            "a VDR bit depth of 17 bits, above the 16 that the decoder reads",
            SyntheticRpus.profile7().vdrBitDepthMinus8(9).payload()),
        Arguments.of(
            "an affected DM metadata id of 16, above the 15 that the decoder reads",
            SyntheticRpus.profile7().affectedDmMetadataId(16).payload()),
        Arguments.of(
            "a current DM metadata id of 16, above the 15 that the decoder reads",
            SyntheticRpus.profile7().currentDmMetadataId(16).payload()),
        Arguments.of(
            "a signal bit depth of 7, below the 8 that the decoder reads",
            SyntheticRpus.profile7().signalBitDepth(7).payload()),
        Arguments.of(
            "a signal bit depth of 17, above the 16 that the decoder reads",
            SyntheticRpus.profile7().signalBitDepth(17).payload()),
        Arguments.of(
            "floating-point coefficients, whose identity curve the conversion does not write",
            SyntheticRpus.profile7().floatingPointCoefficients().payload()),
        Arguments.of(
            "an affected DM metadata id of 1 beside a current id of 0, which the decoder rejects",
            SyntheticRpus.profile7().affectedDmMetadataId(1).payload()),
        Arguments.of(
            "a metadata compression of 2, which the decoder does not implement",
            SyntheticRpus.profile7().dmMetadataCompression(2).payload()),
        Arguments.of(
            "a metadata compression of 7, which the decoder does not implement",
            SyntheticRpus.profile7().dmMetadataCompression(7).payload()),
        Arguments.of(
            "compressed DM metadata that the RPU does not carry, which the decoder rejects",
            SyntheticRpus.profile7().compressedDm().withoutDmMetadata().payload()),
        Arguments.of(
            "compressed DM metadata, which the converted copy's record declares uncompressed",
            SyntheticRpus.profile7().compressedDm().payload()),
        Arguments.of(
            "two bytes between the metadata and the CRC32, where the decoder reads the CRC32",
            SyntheticRpus.profile7().withoutDmMetadata().bytesBeforeCrc32(0xFF, 0x01).payload()),
        Arguments.of(
            "eight static extension blocks, above the seven that the decoder keeps",
            SyntheticRpus.profile7().emptyBlocks(8, 0).payload()),
        Arguments.of(
            "26 dynamic extension blocks across both lists, above the 25 that the decoder keeps",
            SyntheticRpus.profile7().emptyBlocks(0, 25).emptyCmv40Blocks(0, 1).payload()),
        Arguments.of(
            "an eighth static extension block in the CM v4.0 list after seven in the CM v2.9 list",
            SyntheticRpus.profile7().emptyBlocks(7, 0).emptyCmv40Blocks(1, 0).payload()),
        Arguments.of(
            "a scene_refresh_flag of 31, above the 30 that the decoder's Exp-Golomb read decodes",
            SyntheticRpus.profile7().sceneRefreshFlag(31).payload()),
        Arguments.of(
            "a mapping_color_space of 31, above the 30 that the decoder's Exp-Golomb read decodes",
            SyntheticRpus.profile7().mappingColorSpace(31).payload()),
        Arguments.of(
            "a mapping_chroma_format_idc of 31, above the 30 that the decoder's Exp-Golomb read"
                + " decodes",
            SyntheticRpus.profile7().mappingChromaFormatIdc(31).payload()),
        Arguments.of(
            "an extension block of 31 bytes, above the 30 that the decoder's Exp-Golomb read decodes",
            SyntheticRpus.profile7().singleBlockOf(31).payload()),
        Arguments.of(
            "a previous RPU id of 4294967295, above the largest value a ue(v) codes",
            SyntheticRpus.profile7().previousRpu(4_294_967_295L).payload()),
        Arguments.of(
            "a piece of mapping_idc 2", SyntheticRpus.profile7().lumaMappingIdc(2).payload()),
        Arguments.of(
            "a piece of mapping_idc 4294967296, which is 0 in 32 bits",
            SyntheticRpus.profile7().lumaMappingIdc(4_294_967_296L).payload()),
        Arguments.of(
            "a piece of mapping_idc 4294967297, which is 1 in 32 bits",
            SyntheticRpus.profile7().lumaMappingIdc(4_294_967_297L).payload()),
        Arguments.of("a profile 5 RPU", SyntheticRpus.profile7().profile5().payload()));
  }
}
