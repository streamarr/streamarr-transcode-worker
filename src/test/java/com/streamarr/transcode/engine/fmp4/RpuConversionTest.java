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

  @Test
  @DisplayName("Should reject a non-ten-bit base layer when a picture reuses a valid mapping")
  void shouldRejectANonTenBitBaseLayerWhenAPictureReusesAValidMapping() {
    var converter = new Profile81Converter();
    converter.convert(SyntheticRpus.profile7().payload(), true);
    var payload = SyntheticRpus.profile7().previousRpu(0).baseLayerBitDepthMinus8(4).payload();

    assertThatThrownBy(() -> converter.convert(payload, false))
        .isInstanceOf(DolbyVisionRpuException.class)
        .hasMessageContaining("12-bit base layer");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unconvertibleRpus")
  @DisplayName("Should reject conversion when the RPU is malformed or unsupported")
  void shouldRejectConversionWhenTheRpuIsMalformedOrUnsupported(
      String name, byte[] payload, String reason) {
    var converter = new Profile81Converter();

    assertThatThrownBy(() -> converter.convert(payload, true))
        .isInstanceOf(DolbyVisionRpuException.class)
        .hasMessageContaining(reason);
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
        Arguments.of("an RPU cut in half", Arrays.copyOf(fel, fel.length / 2), "last byte"),
        Arguments.of("an RPU of five bytes", Arrays.copyOf(fel, 5), "5 bytes"),
        Arguments.of("a CRC32 that does not match", wrongCrc, "CRC32"),
        Arguments.of("a NAL prefix other than 25", wrongPrefix, "NAL prefix"),
        Arguments.of("a last byte other than 0x80", noFinalByte, "last byte"),
        Arguments.of(
            "RPU type 3 instead of 2", SyntheticRpus.profile7().rpuType(3).payload(), "type 2"),
        Arguments.of(
            "a ninth piece on the luma curve",
            SyntheticRpus.profile7().lumaPieces(9).payload(),
            "9 pieces"),
        Arguments.of(
            "a polynomial above second order",
            SyntheticRpus.profile7().polynomialOrder(3).payload(),
            "polynomial piece of order 3"),
        Arguments.of(
            "linear interpolation on a first-order polynomial",
            SyntheticRpus.profile7().withLinearInterpolation().payload(),
            "linear interpolation"),
        Arguments.of(
            "a fourth-order MMR piece",
            SyntheticRpus.profile7().mmrOrder(4).payload(),
            "MMR piece of order 4"),
        Arguments.of(
            "an NLQ method other than the linear dead zone",
            SyntheticRpus.profile7().nlqMethodIdc(1).payload(),
            "nlq_method_idc"),
        Arguments.of(
            "a nonzero alignment bit before the CRC32",
            SyntheticRpus.profile7().withSetAlignmentBit().payload(),
            "alignment bit"),
        // Eight empty blocks take 8 × 9 bits. The last level consumes a full byte of the CRC32
        // without leaving alignment bits that could reject the payload first.
        Arguments.of(
            "a final extension block that overlaps the CRC32",
            SyntheticRpus.profile7().emptyBlocks(8).withoutLastSyntaxByte().payload(),
            "syntax runs into its CRC32"),
        // A 24-byte claim consumes later blocks, leaving too few bits for a subsequent field.
        Arguments.of(
            "an extension block that leaves the RPU short of bits",
            SyntheticRpus.profile7().firstBlockClaiming(24).payload(),
            "ends before its syntax"),
        Arguments.of(
            "an extension block that claims more bytes than the RPU holds",
            SyntheticRpus.profile7().firstBlockClaiming(1_000).payload(),
            "ext_block_length"),
        Arguments.of(
            "an extension block that claims 2147483648 bytes",
            SyntheticRpus.profile7().firstBlockClaiming(2_147_483_648L).payload(),
            "ext_block_length"),
        Arguments.of(
            "a coefficient denominator of 24, above the 23 that the syntax allows",
            SyntheticRpus.profile7().coefficientLog2Denom(24).fractionBits(24).payload(),
            "coefficient_log2_denom"),
        Arguments.of(
            "a coefficient denominator of 2147483648 beside fraction fields of no bits",
            SyntheticRpus.profile7().coefficientLog2Denom(2_147_483_648L).fractionBits(0).payload(),
            "coefficient_log2_denom"),
        Arguments.of(
            "a block list of 32 extension blocks, above the 31 that the decoder reads",
            SyntheticRpus.profile7().emptyBlocks(32).payload(),
            "block list of 32"),
        Arguments.of(
            "a coefficient denominator of 12, below the 13 that the decoder reads",
            SyntheticRpus.profile7().coefficientLog2Denom(12).fractionBits(12).payload(),
            "coefficient_log2_denom"),
        Arguments.of(
            "a vdr_rpu_id of 16, above the 15 that the decoder reads",
            SyntheticRpus.profile7().vdrRpuId(16).payload(),
            "vdr_rpu_id"),
        Arguments.of(
            "num_x_partitions_minus1 of 65535, above the 65534 that the decoder reads",
            SyntheticRpus.profile7().partitionsMinus1(65_535, 1).payload(),
            "num_x_partitions_minus1"),
        Arguments.of(
            "num_y_partitions_minus1 of 65535, above the 65534 that the decoder reads",
            SyntheticRpus.profile7().partitionsMinus1(2, 65_535).payload(),
            "num_y_partitions_minus1"),
        Arguments.of(
            "a base layer of 17 bits, above the 16 that the decoder reads",
            SyntheticRpus.profile7().baseLayerBitDepthMinus8(9).payload(),
            "bl_bit_depth_minus8"),
        Arguments.of(
            "an enhancement layer of 17 bits, above the 16 that the decoder reads",
            SyntheticRpus.profile7().enhancementLayerBitDepthField(9).payload(),
            "el_bit_depth_minus8"),
        Arguments.of(
            "an ext_mapping_idc of 256 above the enhancement layer's bit depth, past the 255 that"
                + " the decoder reads",
            SyntheticRpus.profile7().enhancementLayerBitDepthField(0x10002).payload(),
            "ext_mapping_idc"),
        Arguments.of(
            "a VDR bit depth of 17 bits, above the 16 that the decoder reads",
            SyntheticRpus.profile7().vdrBitDepthMinus8(9).payload(),
            "vdr_bit_depth_minus8"),
        Arguments.of(
            "an affected DM metadata id of 16, above the 15 that the decoder reads",
            SyntheticRpus.profile7().affectedDmMetadataId(16).payload(),
            "affected_dm_metadata_id of 16 outside"),
        Arguments.of(
            "a current DM metadata id of 16, above the 15 that the decoder reads",
            SyntheticRpus.profile7().currentDmMetadataId(16).payload(),
            "current_dm_metadata_id of 16 outside"),
        Arguments.of(
            "a signal bit depth of 7, below the 8 that the decoder reads",
            SyntheticRpus.profile7().signalBitDepth(7).payload(),
            "signal_bit_depth"),
        Arguments.of(
            "a signal bit depth of 17, above the 16 that the decoder reads",
            SyntheticRpus.profile7().signalBitDepth(17).payload(),
            "signal_bit_depth"),
        Arguments.of(
            "floating-point coefficients, whose identity curve the conversion does not write",
            SyntheticRpus.profile7().floatingPointCoefficients().payload(),
            "coefficient_data_type"),
        Arguments.of(
            "an affected DM metadata id of 1 beside a current id of 0, which the decoder rejects",
            SyntheticRpus.profile7().affectedDmMetadataId(1).payload(),
            "beside a current_dm_metadata_id"),
        Arguments.of(
            "a metadata compression of 2, which the decoder does not implement",
            SyntheticRpus.profile7().dmMetadataCompression(2).payload(),
            "reserved_zero_3bits"),
        Arguments.of(
            "a metadata compression of 7, which the decoder does not implement",
            SyntheticRpus.profile7().dmMetadataCompression(7).payload(),
            "reserved_zero_3bits"),
        Arguments.of(
            "compressed DM metadata that the RPU does not carry, which the decoder rejects",
            SyntheticRpus.profile7().compressedDm().withoutDmMetadata().payload(),
            "does not carry"),
        Arguments.of(
            "compressed DM metadata, which the converted copy's record declares uncompressed",
            SyntheticRpus.profile7().compressedDm().payload(),
            "declares uncompressed"),
        Arguments.of(
            "two bytes between the metadata and the CRC32, where the decoder reads the CRC32",
            SyntheticRpus.profile7().withoutDmMetadata().bytesBeforeCrc32(0xFF, 0x01).payload(),
            "bytes between the RPU's syntax"),
        Arguments.of(
            "eight static extension blocks, above the seven that the decoder keeps",
            SyntheticRpus.profile7().emptyBlocks(8, 0).payload(),
            "static extension blocks"),
        Arguments.of(
            "26 dynamic extension blocks across both lists, above the 25 that the decoder keeps",
            SyntheticRpus.profile7().emptyBlocks(0, 25).emptyCmv40Blocks(0, 1).payload(),
            "dynamic extension blocks"),
        Arguments.of(
            "an eighth static extension block in the CM v4.0 list after seven in the CM v2.9 list",
            SyntheticRpus.profile7().emptyBlocks(7, 0).emptyCmv40Blocks(1, 0).payload(),
            "static extension blocks"),
        Arguments.of(
            "a scene_refresh_flag of 31, above the 30 that the decoder's Exp-Golomb read decodes",
            SyntheticRpus.profile7().sceneRefreshFlag(31).payload(),
            "scene_refresh_flag"),
        Arguments.of(
            "a mapping_color_space of 31, above the 30 that the decoder's Exp-Golomb read decodes",
            SyntheticRpus.profile7().mappingColorSpace(31).payload(),
            "mapping_color_space"),
        Arguments.of(
            "a mapping_chroma_format_idc of 31, above the 30 that the decoder's Exp-Golomb read"
                + " decodes",
            SyntheticRpus.profile7().mappingChromaFormatIdc(31).payload(),
            "mapping_chroma_format_idc"),
        Arguments.of(
            "an extension block of 31 bytes, above the 30 that the decoder's Exp-Golomb read decodes",
            SyntheticRpus.profile7().singleBlockOf(31).payload(),
            "ext_block_length"),
        Arguments.of(
            "a piece of mapping_idc 2",
            SyntheticRpus.profile7().lumaMappingIdc(2).payload(),
            "mapping_idc 2"),
        Arguments.of(
            "a mapping_idc of 4294967296 whose code needs 32 leading zeros",
            SyntheticRpus.profile7().lumaMappingIdc(4_294_967_296L).payload(),
            "leading zeros"),
        Arguments.of(
            "a mapping_idc of 4294967297 whose code needs 32 leading zeros",
            SyntheticRpus.profile7().lumaMappingIdc(4_294_967_297L).payload(),
            "leading zeros"),
        Arguments.of(
            "a profile 5 RPU", SyntheticRpus.profile7().profile5().payload(), "profile 5"));
  }
}
