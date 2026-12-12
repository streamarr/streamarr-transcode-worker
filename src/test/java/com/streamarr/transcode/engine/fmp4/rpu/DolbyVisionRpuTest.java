package com.streamarr.transcode.engine.fmp4.rpu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.transcode.engine.fmp4.SyntheticRpus;
import com.streamarr.transcode.engine.fmp4.SyntheticRpus.Nlq;
import com.streamarr.transcode.engine.fmp4.rpu.DolbyVisionRpu.EnhancementLayer;
import com.streamarr.transcode.engine.fmp4.rpu.RpuReshapingCurve.Polynomial;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The RPU parser and writer port the subset of the Dolby Vision RPU syntax that converting a
 * profile 7 RPU to profile 8.1 needs. The synthetic RPUs follow the field layout that libdovi
 * reads. The profile 8.1 coefficients and mapping rules follow libdovi mode 2.
 */
@Tag("UnitTest")
@DisplayName("Dolby Vision RPU Tests")
class DolbyVisionRpuTest {

  private static final HexFormat HEX = HexFormat.of().withUpperCase();
  // The DM colour coefficients that every profile 8.1 RPU carries, as libdovi writes them.
  private static final List<Integer> PROFILE_81_YCC_TO_RGB =
      List.of(9574, 0, 13802, 9574, -1540, -5348, 9574, 17610, 0);
  private static final List<Long> PROFILE_81_YCC_TO_RGB_OFFSETS =
      List.of(16_777_216L, 134_217_728L, 134_217_728L);
  private static final List<Integer> PROFILE_81_RGB_TO_LMS =
      List.of(7222, 8771, 390, 2654, 12430, 1300, 0, 422, 15962);

  @ParameterizedTest(name = "{0}")
  @MethodSource("enhancementLayers")
  @DisplayName(
      "Should classify the enhancement layer as minimal only when every component's NLQ is the"
          + " identity")
  void shouldClassifyTheEnhancementLayerAsMinimalOnlyWhenEveryComponentsNlqIsTheIdentity(
      String name, SyntheticRpus.Builder source, Optional<EnhancementLayer> expected) {
    var rpu = DolbyVisionRpu.parse(source.payload());

    assertThat(rpu.enhancementLayer()).isEqualTo(expected);
  }

  static Stream<Arguments> enhancementLayers() {
    var minimal = Nlq.minimal();
    var offset = minimal.toBuilder().offset(1).build();
    return Stream.of(
        Arguments.of(
            "identity NLQ on every component",
            SyntheticRpus.profile7().nlq(minimal),
            Optional.of(EnhancementLayer.MEL)),
        Arguments.of(
            "the public FEL sample's NLQ",
            SyntheticRpus.profile7(),
            Optional.of(EnhancementLayer.FEL)),
        Arguments.of(
            "an offset only on luma",
            SyntheticRpus.profile7().nlq(minimal).lumaNlq(offset),
            Optional.of(EnhancementLayer.FEL)),
        Arguments.of(
            "an offset only on Cb",
            SyntheticRpus.profile7().nlq(minimal).cbNlq(offset),
            Optional.of(EnhancementLayer.FEL)),
        Arguments.of(
            "an offset only on Cr",
            SyntheticRpus.profile7().nlq(minimal).crNlq(offset),
            Optional.of(EnhancementLayer.FEL)),
        Arguments.of(
            "a clamp of 2.0",
            SyntheticRpus.profile7().nlq(minimal.toBuilder().vdrInMaxInteger(2).build()),
            Optional.of(EnhancementLayer.FEL)),
        Arguments.of(
            "a clamp one fractional step above 1.0",
            SyntheticRpus.profile7().nlq(minimal.toBuilder().vdrInMax(1).build()),
            Optional.of(EnhancementLayer.FEL)),
        Arguments.of(
            "a clamp below 1.0",
            SyntheticRpus.profile7()
                .nlq(minimal.toBuilder().vdrInMaxInteger(0).vdrInMax(1).build()),
            Optional.of(EnhancementLayer.FEL)),
        Arguments.of(
            "an integer dead zone slope",
            SyntheticRpus.profile7().nlq(minimal.toBuilder().slopeInteger(1).build()),
            Optional.of(EnhancementLayer.FEL)),
        Arguments.of(
            "a fractional dead zone slope",
            SyntheticRpus.profile7().nlq(minimal.toBuilder().slope(1).build()),
            Optional.of(EnhancementLayer.FEL)),
        Arguments.of(
            "a fractional dead zone threshold",
            SyntheticRpus.profile7().nlq(minimal.toBuilder().threshold(1).build()),
            Optional.of(EnhancementLayer.FEL)),
        Arguments.of(
            "an integer dead zone threshold",
            SyntheticRpus.profile7().nlq(minimal.toBuilder().thresholdInteger(1).build()),
            Optional.of(EnhancementLayer.FEL)),
        Arguments.of(
            "no residual, as profile 8 carries none",
            SyntheticRpus.profile7().withoutResidual(),
            Optional.empty()),
        Arguments.of(
            "no mapping of its own", SyntheticRpus.profile7().previousRpu(3), Optional.empty()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("roundTrips")
  @DisplayName("Should write the bytes it parsed when nothing changes")
  void shouldWriteTheBytesItParsedWhenNothingChanges(String name, SyntheticRpus.Builder source) {
    var payload = source.payload();

    var rpu = DolbyVisionRpu.parse(payload);

    assertThat(HEX.formatHex(rpu.write())).isEqualTo(HEX.formatHex(payload));
  }

  static Stream<Arguments> roundTrips() {
    return Stream.of(
        Arguments.of("a FEL RPU with MMR chroma curves", SyntheticRpus.profile7()),
        Arguments.of(
            "a MEL RPU with eight luma pieces and CM v4.0 blocks",
            SyntheticRpus.profile7().nlq(Nlq.minimal()).lumaPieces(8).cmv40()),
        Arguments.of("polynomial chroma curves", SyntheticRpus.profile7().polynomialChroma()),
        Arguments.of("a second-order luma polynomial", SyntheticRpus.profile7().polynomialOrder(2)),
        Arguments.of("first-order MMR chroma curves", SyntheticRpus.profile7().mmrOrder(1)),
        Arguments.of("second-order MMR chroma curves", SyntheticRpus.profile7().mmrOrder(2)),
        Arguments.of("compressed DM metadata", SyntheticRpus.profile7().compressedDm()),
        Arguments.of("no DM metadata", SyntheticRpus.profile7().withoutDmMetadata()),
        Arguments.of("the previous RPU's mapping", SyntheticRpus.profile7().previousRpu(0)),
        Arguments.of(
            "a previous RPU id of 15, the largest the decoder reads",
            SyntheticRpus.profile7().previousRpu(15)),
        Arguments.of(
            "every id, partition count and bit depth at the largest value the decoder reads",
            SyntheticRpus.profile7()
                .vdrRpuId(15)
                .partitionsMinus1(65_534, 65_534)
                .enhancementLayerBitDepthField(0xFF02)
                .vdrBitDepthMinus8(8)
                .affectedDmMetadataId(15)
                .currentDmMetadataId(15)
                .signalBitDepth(16)),
        Arguments.of(
            "a block list of 31 extension blocks, as many as the decoder reads, six static and 25"
                + " dynamic",
            SyntheticRpus.profile7().emptyBlocks(6, 25)),
        Arguments.of(
            "seven static and 25 dynamic extension blocks across both lists, as many as the decoder"
                + " keeps",
            SyntheticRpus.profile7().emptyBlocks(7, 24).emptyCmv40Blocks(0, 1)),
        Arguments.of(
            "eight static extension blocks under compressed DM metadata, which the decoder parses"
                + " without keeping",
            SyntheticRpus.profile7().compressedDm().emptyBlocks(8, 0)),
        Arguments.of(
            "a scene_refresh_flag, mapping_color_space and mapping_chroma_format_idc of 30 and an"
                + " extension block of 30 bytes, the largest Exp-Golomb values the decoder reads",
            SyntheticRpus.profile7()
                .sceneRefreshFlag(30)
                .mappingColorSpace(30)
                .mappingChromaFormatIdc(30)
                .singleBlockOf(30)),
        Arguments.of("a profile 8 RPU", SyntheticRpus.profile7().withoutResidual()));
  }

  @Test
  @DisplayName("Should reject the previous RPU ID when it exceeds the decoder limit of 15")
  void shouldRejectThePreviousRpuIdWhenItExceedsTheDecoderLimitOf15() {
    var payload = SyntheticRpus.profile7().previousRpu(16).payload();

    assertThatThrownBy(() -> DolbyVisionRpu.parse(payload))
        .isInstanceOf(DolbyVisionRpuException.class)
        .hasMessageContaining("prev_vdr_rpu_id");
  }

  @Test
  @DisplayName("Should reject the previous RPU ID when its Exp-Golomb code needs 32 leading zeros")
  void shouldRejectThePreviousRpuIdWhenItsExpGolombCodeNeeds32LeadingZeros() {
    var payload = SyntheticRpus.profile7().previousRpu(4_294_967_295L).payload();

    assertThatThrownBy(() -> DolbyVisionRpu.parse(payload))
        .isInstanceOf(DolbyVisionRpuException.class)
        .hasMessageContaining("leading zeros");
  }

  @Test
  @DisplayName("Should drop trailing zero bytes when it writes an RPU that carried them")
  void shouldDropTrailingZeroBytesWhenItWritesAnRpuThatCarriedThem() {
    var padded = SyntheticRpus.profile7().trailingZeroBytes(3).payload();

    var rpu = DolbyVisionRpu.parse(padded);

    assertThat(rpu.write()).isEqualTo(SyntheticRpus.profile7().payload());
  }

  // dovi_tool's mode 2: no residual, no enhancement-layer filter, no NLQ, one partition, identity
  // curves in place of a FEL's mapping, the profile 8.1 colour coefficients, and the extension
  // blocks as they were.
  @Test
  @DisplayName(
      "Should remove the mapping and the residual when it converts a FEL RPU to profile 8.1")
  void shouldRemoveTheMappingAndTheResidualWhenItConvertsAFelRpuToProfile81() {
    var source = DolbyVisionRpu.parse(SyntheticRpus.profile7().cmv40().payload());

    var converted = DolbyVisionRpu.parse(source.convertedToProfile81().write());

    assertThat(converted.profile()).isEqualTo(8);
    assertThat(converted.enhancementLayer()).isEmpty();
    assertThat(converted.header().enhancementLayerSpatialResamplingFilter()).isFalse();
    assertThat(converted.header().disableResidual()).isTrue();
    var mapping = converted.mapping().orElseThrow();
    assertThat(mapping.nlq()).isEmpty();
    assertThat(mapping.xPartitionsMinus1()).isZero();
    assertThat(mapping.yPartitionsMinus1()).isZero();
    assertThat(mapping.curves())
        .allSatisfy(
            curve -> {
              assertThat(curve.pivots()).containsExactly(0, 1023);
              assertThat(curve.pieces())
                  .containsExactly(new Polynomial(0, List.of(0L, 1L), List.of(0L, 0L)));
            });
    var signal = converted.dmData().orElseThrow().signal().orElseThrow();
    assertThat(signal.yccToRgbCoefficients()).isEqualTo(PROFILE_81_YCC_TO_RGB);
    assertThat(signal.yccToRgbOffsets()).isEqualTo(PROFILE_81_YCC_TO_RGB_OFFSETS);
    assertThat(signal.rgbToLmsCoefficients()).isEqualTo(PROFILE_81_RGB_TO_LMS);
    assertThat(signal.colorSpace()).isZero();
    assertThat(converted.dmData().orElseThrow().cmv29Blocks())
        .isEqualTo(source.dmData().orElseThrow().cmv29Blocks());
    assertThat(converted.dmData().orElseThrow().cmv40Blocks())
        .isEqualTo(source.dmData().orElseThrow().cmv40Blocks());
  }

  @Test
  @DisplayName("Should keep the mapping when it converts a MEL RPU to profile 8.1")
  void shouldKeepTheMappingWhenItConvertsAMelRpuToProfile81() {
    var source =
        DolbyVisionRpu.parse(SyntheticRpus.profile7().nlq(Nlq.minimal()).lumaPieces(4).payload());

    var converted = DolbyVisionRpu.parse(source.convertedToProfile81().write());

    assertThat(converted.profile()).isEqualTo(8);
    assertThat(converted.mapping().orElseThrow().nlq()).isEmpty();
    assertThat(converted.mapping().orElseThrow().curves())
        .isEqualTo(source.mapping().orElseThrow().curves());
  }
}
