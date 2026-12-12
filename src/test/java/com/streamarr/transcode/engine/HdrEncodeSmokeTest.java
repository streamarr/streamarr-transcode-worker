package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.streamarr.transcode.engine.AttemptOutcome.Completed;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import com.streamarr.transcode.engine.fmp4.SampleEntryBoxes;
import com.streamarr.transcode.fixtures.DetectedCapabilities;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs 10-bit and HDR encodes (streamarr/streamarr-transcode-worker#27) through the producer over
 * the FFmpeg and ffprobe on {@code PATH}, the locked build in CI, and reads the delivered stream
 * back with ffprobe: the profile, bit depth, colour description and HDR10 static metadata. The
 * HDR10, HLG and 10-bit SDR sources are synthetic libx265 streams at 64x36 and 24 fps with a
 * keyframe every second. The profile 5 source is the synthetic {@code dolby-vision-5-dvh1.mp4}
 * sample-entry fixture, whose RPUs come from dovi_tool's generator: these tests check the reshape's
 * plumbing, not its colours. Each job asks for the software encoder, which carries the encode
 * features also on a host whose codec family resolves to a hardware encoder. The SDR encodes that
 * assume a source matrix (ADR 0013) run here too, on a source that names none, and so do the
 * encodes of a profile 5 source that names the IPT-C2 matrix. The hevc_nvenc tests run only on a
 * host whose HEVC encoder is hevc_nvenc with the encode feature they need, at a height of 240,
 * because NVENC refuses a frame smaller than 144x144. NVDEC refuses such a picture too, so the
 * hevc_nvenc tests of the reshape read a 256x144 profile 5 source, which libx265 encodes from the
 * fixture's pictures with their RPUs. The seek test reads an open-GOP source of testsrc2 pictures
 * with those RPUs; its software chain runs on every host. The tests of pictures without an RPU read
 * the same testsrc2 pictures as a closed GOP.
 */
@Tag("SmokeTest")
@DisplayName("HDR Encode Smoke Tests")
class HdrEncodeSmokeTest {

  private static final int SOURCE_SECONDS = 4;
  private static final int PERIOD_SECONDS = 1;
  private static final int PROFILE_5_SOURCE_SECONDS = 6;
  private static final int PROFILE_5_PERIOD_SECONDS = 2;
  private static final Duration OUTCOME_LIMIT = Duration.ofSeconds(120);
  private static final Duration FRAGMENTATION_TARGET = Duration.ofMillis(250);
  // libx265 at 64x36 or 64x64 in Main 10 at level 1.0 in the Main tier, which the job forces as 10.
  private static final String HEVC_MAIN_10_CODEC_STRING = "hvc1.2.4.L30.90";
  private static final int HEVC_LEVEL = 10;
  // SVT-AV1 at 64x36 in the Main profile, 10-bit, at level 2.0 in the Main tier.
  private static final String AV1_TEN_BIT_CODEC_STRING = "av01.0.00M.10";
  private static final int AV1_LEVEL = 20;
  // hevc_nvenc at a height of 240 in Main 10 at level 3.0 in the Main tier.
  private static final String NVENC_MAIN_10_CODEC_STRING = "hvc1.2.4.L90.90";
  private static final int NVENC_HEVC_LEVEL = 30;
  private static final int NVENC_HEIGHT = 240;
  // The open-GOP profile 5 source keys every 50 pictures, off the 2 s segment grid. An encode from
  // segment 2 at 4 s reads from the keyframe that the server sends, the last one at or before
  // 3.5 s: the CRA picture at 50/24 s.
  private static final Duration SECOND_OPEN_GOP_KEYFRAME = Duration.ofNanos(2_083_333_333);
  // H.265 Table 7-1: RASL_N, RASL_R, CRA_NUT, and the first type that is not a slice segment.
  private static final int RASL_N = 8;
  private static final int RASL_R = 9;
  private static final int CRA_NUT = 21;
  private static final int FIRST_NON_SLICE_NUT = 32;
  // The NAL unit type that carries a Dolby Vision RPU.
  private static final int UNSPEC62 = 62;
  // H.265 Table E.5: an unspecified matrix, and the IPT-C2 matrix of a profile 5 base layer, which
  // FFmpeg's libx265 declares for Dolby Vision.
  private static final int UNSPECIFIED_MATRIX = 2;
  private static final int IPT_C2_MATRIX = 15;
  // A picture without its RPU that tonemap_cuda's RGB round trip alone changes stays at about 28.5
  // dB of luma PSNR against its base layer; its tone curve darkens the picture to about 11 dB.
  private static final double MINIMUM_BASE_LAYER_LUMA_PSNR = 25;

  /** A P3 D65 display of 1000 cd/m² and 0.005 cd/m², with MaxCLL 1000 and MaxFALL 400. */
  private static final StaticHdrMetadata SOURCE_METADATA =
      new StaticHdrMetadata(
          display(10_000_000, 50), new PlannedCopyOutput.ContentLightLevel(1000, 400));

  /**
   * Decision 173's fallback for a source without static HDR metadata: a P3 D65 display of 1000
   * cd/m² and 0.0001 cd/m², and a content light level of 0, which means unknown.
   */
  private static final StaticHdrMetadata FALLBACK_METADATA =
      new StaticHdrMetadata(display(10_000_000, 1), new PlannedCopyOutput.ContentLightLevel(0, 0));

  // The P3 D65 display and its white point as an mdcv box holds them (ISO/IEC 14496-12 12.1.6), and
  // each metadata's luminances and clli box (12.1.5).
  private static final String P3_D65_PRIMARIES = "33C286C41D4C0BB884D03E803D134042";
  private static final String SOURCE_MDCV = P3_D65_PRIMARIES + "0098968000000032";
  private static final String SOURCE_CLLI = "03E80190";
  private static final String FALLBACK_MDCV = P3_D65_PRIMARIES + "0098968000000001";
  private static final String FALLBACK_CLLI = "00000000";

  @TempDir static Path root;
  private static Path hdr10;
  private static Path hlg;
  private static Path sdr10;
  private static Path fullRangeHdr10;
  private static Path bt709MatrixHdr10;
  private static Path sdr10WithoutMatrix;
  private static Path profile5NamingTheIptC2Matrix;

  @BeforeAll
  static void writeTheSources() throws Exception {
    hdr10 =
        encoded(
            "hdr10",
            "colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc"
                + ":master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)"
                + "L(10000000,50):max-cll=1000,400");
    hlg = encoded("hlg", "colorprim=bt2020:transfer=arib-std-b67:colormatrix=bt2020nc");
    sdr10 = encoded("sdr10", "colorprim=bt709:transfer=bt709:colormatrix=bt709");
    fullRangeHdr10 =
        encoded(
            "full-range-hdr10",
            List.of("-vf", "lutyuv=y=maxval,format=yuv420p10le", "-color_range", "pc"),
            "colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:range=full");
    bt709MatrixHdr10 =
        encoded(
            "bt709-matrix-hdr10",
            List.of("-vf", "drawbox=c=0xC02060:t=fill,format=yuv420p10le"),
            "colorprim=bt2020:transfer=smpte2084:colormatrix=bt709");
    sdr10WithoutMatrix =
        encoded(
            "sdr10-without-matrix",
            List.of("-vf", "drawbox=c=0xC02060:t=fill,format=yuv420p10le"),
            "range=limited");
    profile5NamingTheIptC2Matrix = profile5SourceNamingTheIptC2Matrix();
  }

  @Test
  @DisplayName(
      "Should deliver HEVC Main 10 with the BT.2020 PQ colour description and the job's static HDR"
          + " metadata when an HDR10 source encodes to HDR10")
  void shouldDeliverHevcMain10WithThePqColourDescriptionAndTheJobsMetadataWhenEncodingHdr10()
      throws Exception {
    var delivered =
        encoded(hdr10, hevcEncode(range(VideoDynamicRange.CompatibleBase.PQ)).build(), 0);

    var probed = probed(delivered.acceptedBytes());

    assertStaticHdrMetadataBoxes(delivered, List.of(SOURCE_MDCV), List.of(SOURCE_CLLI));

    assertThat(probed)
        .contains(
            "profile=Main 10",
            "pix_fmt=yuv420p10le",
            "color_range=tv",
            "color_space=bt2020nc",
            "color_transfer=smpte2084",
            "color_primaries=bt2020",
            "side_data_type=Mastering display metadata",
            "red_x=34000/50000",
            "green_y=34500/50000",
            "white_point_x=15635/50000",
            "max_luminance=10000000/10000",
            "min_luminance=50/10000",
            "side_data_type=Content light level metadata",
            "max_content=1000",
            "max_average=400");
  }

  @Test
  @DisplayName(
      "Should deliver 10-bit AV1 with the BT.2020 PQ colour description and the job's static HDR"
          + " metadata when an HDR10 source encodes to AV1 HDR10")
  void shouldDeliverTenBitAv1WithThePqColourDescriptionAndTheJobsMetadataWhenEncodingAv1Hdr10()
      throws Exception {
    var encode = av1Encode(range(VideoDynamicRange.CompatibleBase.PQ)).build();

    var delivered = encoded(hdr10, encode, 0);
    var probed = probed(delivered.acceptedBytes());

    assertStaticHdrMetadataBoxes(delivered, List.of(SOURCE_MDCV), List.of(SOURCE_CLLI));
    // AV1 stores the chromaticities in units of 1/65536 and the peak in units of 1/256 cd/m².
    assertThat(probed)
        .contains(
            "pix_fmt=yuv420p10le",
            "color_space=bt2020nc",
            "color_transfer=smpte2084",
            "color_primaries=bt2020",
            "side_data_type=Mastering display metadata",
            "red_x=44564/65536",
            "max_luminance=256000/256",
            "side_data_type=Content light level metadata",
            "max_content=1000",
            "max_average=400");
  }

  @Test
  @DisplayName("Should encode AV1 HDR10 when FFmpeg fails on a parameter that SVT-AV1 rejects")
  void shouldEncodeAv1Hdr10WhenFfmpegFailsOnAParameterThatSvtAv1Rejects() throws Exception {
    var encode = av1Encode(range(VideoDynamicRange.CompatibleBase.PQ)).build();

    var delivered = deliveredWhenFfmpegFailsOnARejectedSvtAv1Parameter(hdr10, encode);

    assertThat(probed(delivered)).contains("color_transfer=smpte2084");
  }

  @Test
  @DisplayName("Should encode AV1 HLG when FFmpeg fails on a parameter that SVT-AV1 rejects")
  void shouldEncodeAv1HlgWhenFfmpegFailsOnAParameterThatSvtAv1Rejects() throws Exception {
    var encode =
        av1Encode(range(VideoDynamicRange.CompatibleBase.HLG))
            .staticHdrMetadata(Optional.empty())
            .build();

    var delivered = deliveredWhenFfmpegFailsOnARejectedSvtAv1Parameter(hlg, encode);

    assertThat(probed(delivered)).contains("color_transfer=arib-std-b67");
  }

  @Test
  @DisplayName(
      "Should deliver HEVC Main 10 with the BT.2020 HLG colour description and no static HDR"
          + " metadata when an HLG source encodes to HLG")
  void shouldDeliverHevcMain10WithTheHlgColourDescriptionWhenAnHlgSourceEncodesToHlg()
      throws Exception {
    var hlgRange = range(VideoDynamicRange.CompatibleBase.HLG);
    var encode = hevcEncode(hlgRange).staticHdrMetadata(Optional.empty()).build();

    var probed = probed(encoded(hlg, encode, 0).acceptedBytes());

    assertThat(probed)
        .contains(
            "profile=Main 10",
            "pix_fmt=yuv420p10le",
            "color_space=bt2020nc",
            "color_transfer=arib-std-b67",
            "color_primaries=bt2020")
        .doesNotContain("Mastering display metadata", "Content light level metadata");
  }

  @Test
  @DisplayName(
      "Should deliver 10-bit BT.709 video without HDR metadata when a 10-bit SDR source encodes to"
          + " 10-bit SDR")
  void shouldDeliverTenBitBt709VideoWithoutHdrMetadataWhenATenBitSdrSourceEncodesToTenBitSdr()
      throws Exception {
    var sdr = VideoDynamicRange.sdr();
    var encode = hevcEncode(sdr).staticHdrMetadata(Optional.empty()).build();

    var probed = probed(encoded(sdr10, encode, 0).acceptedBytes());

    assertThat(probed)
        .contains("profile=Main 10", "pix_fmt=yuv420p10le", "color_transfer=bt709")
        .doesNotContain("Mastering display metadata", "smpte2084");
  }

  @Test
  @DisplayName(
      "Should deliver HDR10 with the fallback static HDR metadata and without Dolby Vision when a"
          + " profile 5 source reshapes into PQ")
  void shouldDeliverHdr10WithTheFallbackMetadataWithoutDolbyVisionWhenAProfile5SourceReshapes()
      throws Exception {
    var probed = probed(encoded(profile5Source(), profile5Encode(), 0).acceptedBytes());

    assertThat(probed)
        .contains(
            "profile=Main 10",
            "pix_fmt=yuv420p10le",
            "color_range=tv",
            "color_space=bt2020nc",
            "color_transfer=smpte2084",
            "color_primaries=bt2020",
            "side_data_type=Mastering display metadata",
            "green_x=13250/50000",
            "max_luminance=10000000/10000",
            "min_luminance=1/10000",
            "side_data_type=Content light level metadata",
            "max_content=0",
            "max_average=0")
        .doesNotContain("Dolby Vision", "DOVI");
  }

  // The source's luma is all white: 1023 in full range and 940 in limited range at 10 bits (ITU-R
  // BT.2100).
  @Test
  @DisplayName("Should deliver limited-range samples when a full-range PQ source encodes to PQ")
  void shouldDeliverLimitedRangeSamplesWhenAFullRangePqSourceEncodesToPq() throws Exception {
    assertThat(peakLuma(Files.readAllBytes(fullRangeHdr10)))
        .as("the full-range source's white")
        .isGreaterThan(1000);

    var delivered =
        encoded(fullRangeHdr10, hevcEncode(range(VideoDynamicRange.CompatibleBase.PQ)).build(), 0);

    assertThat(peakLuma(delivered.acceptedBytes())).isBetween(900, 950);
  }

  // The source's samples follow the BT.709 matrix. Labelled BT.2020 without a conversion, its
  // magenta decodes with a green component about 30 code values lower (out of 1023).
  @Test
  @DisplayName(
      "Should deliver the source's colours when a PQ source with a BT.709 matrix encodes to PQ")
  void shouldDeliverTheSourcesColoursWhenAPqSourceWithABt709MatrixEncodesToPq() throws Exception {
    var source = centreRgb(Files.readAllBytes(bt709MatrixHdr10));

    var delivered =
        centreRgb(
            encoded(
                    bt709MatrixHdr10,
                    hevcEncode(range(VideoDynamicRange.CompatibleBase.PQ)).build(),
                    0)
                .acceptedBytes());

    assertCloseSamples(delivered, source);
  }

  // swscale reads a frame that names no matrix as BT.601. Converted from BT.601 to BT.709, this
  // magenta's luma falls by about 57 code values (out of 1023).
  @Test
  @DisplayName(
      "Should deliver the source's samples as BT.709 when an SDR source that names no matrix"
          + " encodes with BT.709 assumed")
  void
      shouldDeliverTheSourcesSamplesAsBt709WhenAnSdrSourceThatNamesNoMatrixEncodesWithBt709Assumed()
          throws Exception {
    var source = Files.readAllBytes(sdr10WithoutMatrix);
    assertThat(probed(source)).contains("color_space=unknown");

    var delivered =
        encoded(sdr10WithoutMatrix, sdrEncodeAssuming(AssumedSourceMatrix.BT709), 0)
            .acceptedBytes();

    assertThat(probed(delivered)).contains("color_space=bt709");
    assertCloseSamples(
        centreSamples(delivered, "yuv444p10le"), centreSamples(source, "yuv444p10le"));
  }

  // FFmpeg decodes a stream that names no matrix as BT.601, so centreRgb reads the source's
  // colours as the job assumes them.
  @Test
  @DisplayName(
      "Should deliver the source's BT.601 colours as BT.709 when an SDR source that names no matrix"
          + " encodes with BT.601 assumed")
  void
      shouldDeliverTheSourcesBt601ColoursAsBt709WhenAnSdrSourceThatNamesNoMatrixEncodesWithBt601Assumed()
          throws Exception {
    var source = Files.readAllBytes(sdr10WithoutMatrix);
    assertThat(probed(source)).contains("color_space=unknown");

    var delivered =
        encoded(sdr10WithoutMatrix, sdrEncodeAssuming(AssumedSourceMatrix.BT601), 0)
            .acceptedBytes();

    assertThat(probed(delivered)).contains("color_space=bt709");
    assertCloseSamples(centreRgb(delivered), centreRgb(source));
  }

  @Test
  @DisplayName(
      "Should list every encode feature of the software HEVC and AV1 encoders when the worker"
          + " detects its capabilities with the locked FFmpeg")
  void shouldListEveryEncodeFeatureOfTheSoftwareHevcAndAv1EncodersWithTheLockedFfmpeg() {
    var service = new TranscodeCapabilityService("ffmpeg", ProcessBuilder::start);

    service.detectCapabilities();

    assertThat(service.softwareEncoders())
        .extracting(encoder -> encoder.backend().encoder(), WorkerVerifiedEncoder::encodeFeatures)
        .containsExactlyInAnyOrder(
            tuple("libx264", Set.of()),
            tuple("libx265", Set.of(EncodeFeature.values())),
            tuple("libsvtav1", Set.of(EncodeFeature.values())));
  }

  @Test
  @DisplayName(
      "Should deliver the same initialization segment and static HDR metadata from attempts that"
          + " start at different keyframes when a profile 5 source reshapes into PQ")
  void shouldDeliverTheSameInitializationAndMetadataFromAttemptsAtDifferentKeyframes()
      throws Exception {
    var fromStart = encoded(profile5Source(), profile5Encode(), 0);
    var fromSegment2 = encoded(profile5Source(), profile5Encode(), 2);

    assertThat(fromSegment2.acceptedNames()).first().isEqualTo("init.mp4");
    assertThat(fromSegment2.acceptedNames()).doesNotContain("segment0.m4s", "segment1.m4s");
    assertThat(fromSegment2.contentOf("init.mp4")).isEqualTo(fromStart.contentOf("init.mp4"));
    assertThat(staticMetadataLines(probed(fromSegment2.acceptedBytes())))
        .isNotEmpty()
        .isEqualTo(staticMetadataLines(probed(fromStart.acceptedBytes())));
  }

  // x265 4.3 describes a profile 5 stream as BT.2020 PQ with the IPT-C2 matrix, which swscale
  // cannot read. A profile 5 picture shows correctly only through its RPU (ADR 0013), whatever
  // matrix the stream names, so the encode delivers the pictures and the colour description that
  // it delivers from the same stream without a colour description.
  @ParameterizedTest(name = "{0}, from segment {1}")
  @MethodSource("profile5EncodesAndFirstSegments")
  @DisplayName(
      "Should deliver the same pictures and colour description as from the same stream naming no"
          + " matrix when a profile 5 source names the IPT-C2 matrix")
  void
      shouldDeliverTheSamePicturesAndColourDescriptionAsFromTheSameStreamNamingNoMatrixWhenAProfile5SourceNamesTheIptC2Matrix(
          VideoDecision.Encode encode, int firstSegment) throws Exception {
    assertThat(probed(Files.readAllBytes(profile5NamingTheIptC2Matrix)))
        .contains("color_space=ipt-c2");
    assertThat(probed(Files.readAllBytes(profile5Source()))).contains("color_space=unknown");
    var engine = engine(withOneEncoderThread(new ProcessBuilderLauncher()));

    var delivered =
        deliveriesOf(engine, request(profile5NamingTheIptC2Matrix, encode, firstSegment));

    var fromTheStreamWithoutAMatrix =
        deliveriesOf(engine, request(profile5Source(), encode, firstSegment));
    assertThat(decodedPictures(delivered.acceptedBytes()))
        .hasSize((PROFILE_5_SOURCE_SECONDS - firstSegment * PROFILE_5_PERIOD_SECONDS) * 24)
        .isEqualTo(decodedPictures(fromTheStreamWithoutAMatrix.acceptedBytes()));
    assertThat(probed(delivered.acceptedBytes()))
        .isEqualTo(probed(fromTheStreamWithoutAMatrix.acceptedBytes()));
  }

  static Stream<Arguments> profile5EncodesAndFirstSegments() {
    return Stream.of(
            Named.of("tone-mapped to SDR", profile5SdrEncode()),
            Named.of("reshaped into PQ", profile5Encode()))
        .flatMap(encode -> Stream.of(0, 2).map(firstSegment -> Arguments.of(encode, firstSegment)));
  }

  // Every delivered sample within 4 code values (out of 1023) of the source's.
  private static void assertCloseSamples(int[] delivered, int[] source) {
    assertThat(delivered).hasSameSizeAs(source);
    for (var sample = 0; sample < source.length; sample++) {
      assertThat(delivered[sample]).as("sample %d", sample).isCloseTo(source[sample], within(4));
    }
  }

  private static VideoDecision.Encode sdrEncodeAssuming(AssumedSourceMatrix matrix) {
    return hevcEncode(VideoDynamicRange.sdr())
        .staticHdrMetadata(Optional.empty())
        .assumedSourceMatrix(Optional.of(matrix))
        .build();
  }

  @Test
  @DisplayName(
      "Should deliver HEVC Main 10 with the BT.2020 PQ colour description and only the job's"
          + " static HDR metadata when hevc_nvenc encodes an HDR10 source whose own metadata"
          + " differs")
  void shouldDeliverMain10WithThePqColourAndOnlyTheJobsMetadataWhenHevcNvencEncodesHdr10()
      throws Exception {
    assumeHevcNvencLists(EncodeFeature.PQ);
    var encode =
        onHevcNvenc(hevcEncode(range(VideoDynamicRange.CompatibleBase.PQ)))
            .staticHdrMetadata(Optional.of(FALLBACK_METADATA))
            .build();

    var delivered = encoded(hdr10, encode, 0);
    var probed = probed(delivered.acceptedBytes());

    assertStaticHdrMetadataBoxes(delivered, List.of(FALLBACK_MDCV), List.of(FALLBACK_CLLI));

    assertThat(probed)
        .contains(
            "profile=Main 10",
            "pix_fmt=yuv420p10le",
            "color_range=tv",
            "color_space=bt2020nc",
            "color_transfer=smpte2084",
            "color_primaries=bt2020",
            "white_point_x=15635/50000",
            "min_luminance=1/10000",
            "max_content=0",
            "max_average=0")
        .doesNotContain("min_luminance=50/10000", "max_content=1000", "max_average=400");
  }

  @Test
  @DisplayName(
      "Should deliver HEVC Main 10 with the BT.2020 HLG colour description when hevc_nvenc encodes"
          + " an HLG source")
  void shouldDeliverMain10WithTheHlgColourDescriptionWhenHevcNvencEncodesAnHlgSource()
      throws Exception {
    assumeHevcNvencLists(EncodeFeature.HLG);
    var encode =
        onHevcNvenc(hevcEncode(range(VideoDynamicRange.CompatibleBase.HLG)))
            .staticHdrMetadata(Optional.empty())
            .build();

    var delivered = encoded(hlg, encode, 0);
    var probed = probed(delivered.acceptedBytes());

    assertStaticHdrMetadataBoxes(delivered, List.of(), List.of());

    assertThat(probed)
        .contains(
            "profile=Main 10",
            "pix_fmt=yuv420p10le",
            "color_range=tv",
            "color_space=bt2020nc",
            "color_transfer=arib-std-b67",
            "color_primaries=bt2020")
        .doesNotContain("Mastering display metadata", "Content light level metadata");
  }

  @Test
  @DisplayName(
      "Should deliver the same initialization segment and the fallback static HDR metadata from"
          + " attempts that start at different keyframes when hevc_nvenc encodes a profile 5"
          + " source reshaped into PQ")
  void shouldDeliverTheSameInitializationFromAttemptsAtDifferentKeyframesWhenHevcNvencReshapes()
      throws Exception {
    assumeHevcNvencLists(EncodeFeature.DOLBY_VISION_TO_PQ);
    var encode = onHevcNvenc(profile5EncodeBuilder()).build();
    var source = profile5SourceThatNvdecDecodes();

    var fromStart = encoded(source, encode, 0);
    var fromSegment2 = encoded(source, encode, 2);

    assertThat(fromSegment2.contentOf("init.mp4")).isEqualTo(fromStart.contentOf("init.mp4"));
    assertStaticHdrMetadataBoxes(fromSegment2, List.of(FALLBACK_MDCV), List.of(FALLBACK_CLLI));
    assertThat(probed(fromSegment2.acceptedBytes()))
        .contains(
            "profile=Main 10", "color_transfer=smpte2084", "min_luminance=1/10000", "max_content=0")
        .doesNotContain("Dolby Vision", "DOVI");
  }

  @Test
  @DisplayName(
      "Should deliver HDR10 without Dolby Vision when hevc_nvenc encodes a profile 5 source that"
          + " the CPU filters deinterlace and reshape")
  void shouldDeliverHdr10WhenHevcNvencEncodesAProfile5SourceThatTheCpuFiltersReshape()
      throws Exception {
    assumeHevcNvencLists(EncodeFeature.DOLBY_VISION_TO_PQ);
    var encode =
        onHevcNvenc(profile5EncodeBuilder())
            .deinterlace(
                Optional.of(
                    new Deinterlace(
                        Deinterlace.FirstField.TOP, Deinterlace.Output.ONE_FRAME_PER_FRAME)))
            .build();

    var delivered = encoded(profile5SourceThatNvdecDecodes(), encode, 0);

    assertStaticHdrMetadataBoxes(delivered, List.of(FALLBACK_MDCV), List.of(FALLBACK_CLLI));
    assertThat(probed(delivered.acceptedBytes()))
        .contains("profile=Main 10", "pix_fmt=yuv420p10le", "color_transfer=smpte2084")
        .doesNotContain("Dolby Vision", "DOVI");
  }

  // ADR 0013 plans each variant's size after the source's rotation. FFmpeg turns a picture by its
  // display matrix only in system memory, so on a host where hevc_nvenc reshapes on the GPU the
  // rotated source must keep the CPU filters.
  @Test
  @DisplayName(
      "Should deliver the turned picture at the variant's height when hevc_nvenc encodes a profile"
          + " 5 source whose display matrix turns the picture on a host that reshapes on the GPU")
  void shouldDeliverTheTurnedPictureWhenHevcNvencEncodesAProfile5SourceWhoseDisplayMatrixTurnsIt()
      throws Exception {
    assumeHevcNvencReshapesOnTheGpu();
    var encode = onHevcNvenc(profile5EncodeBuilder()).sourceRotationDegrees(90).build();

    var delivered = encoded(profile5SourceTurnedAQuarterTurn(), encode, 0);

    assertThat(pictureSize(delivered.acceptedBytes()))
        .as("the 256x144 source turned to 144x256, at the variant's height of 240")
        .isEqualTo("136x240");
  }

  @Test
  @DisplayName(
      "Should deliver HDR10 without Dolby Vision when hevc_nvenc reshapes on the GPU a profile 5"
          + " source whose RPUs the worker moves first")
  void shouldDeliverHdr10WhenHevcNvencReshapesOnTheGpuASourceWhoseRpusTheWorkerMoves()
      throws Exception {
    assumeHevcNvencReshapesOnTheGpu();
    var encode =
        onHevcNvenc(profile5EncodeBuilder())
            .sourceDynamicRange(profile5(VideoDynamicRange.DolbyVisionRpuPlacement.UNSPECIFIED))
            .build();

    var delivered = encoded(profile5SourceThatNvdecDecodes(), encode, 0);

    assertThat(probed(delivered.acceptedBytes()))
        .contains("profile=Main 10", "pix_fmt=yuv420p10le", "color_transfer=smpte2084")
        .doesNotContain("Dolby Vision", "DOVI");
  }

  @Test
  @DisplayName(
      "Should fail the attempt as a decoder refusal when hevc_nvenc reshapes on the GPU and NVDEC"
          + " refuses the 64x64 picture of the source")
  void shouldFailTheAttemptAsADecoderRefusalWhenNvdecRefusesThePictureOfTheSource()
      throws Exception {
    assumeHevcNvencReshapesOnTheGpu();
    var engine = engine(new ProcessBuilderLauncher());
    var request = request(profile5Source(), onHevcNvenc(profile5EncodeBuilder()).build(), 0);
    var backend = engine.encoderBackendOf(request).orElseThrow();

    var producer =
        engine.startProducer(request, new RecordingSegmentSink(), SegmentMemoryBudget.forSlots(1));

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .satisfies(
            outcome ->
                assertThat(HardwareEncoderFault.of(backend, outcome))
                    .contains(HardwareEncoderFault.DECODER_REFUSED));
  }

  // ADR 0013: the encode keeps every picture, also a picture that reaches the reshape without its
  // RPU, so the attempt completes through hevc_nvenc.
  @ParameterizedTest(name = "{0}")
  @EnumSource(SourceWithoutAnRpu.class)
  @DisplayName(
      "Should complete the attempt with as many pictures as the source when hevc_nvenc reshapes on"
          + " the GPU a profile 5 source that declares no transfer and whose decoder hands the"
          + " reshape pictures without an RPU")
  void shouldCompleteTheAttemptWithAsManyPicturesAsTheSourceWhenTheGpuReshapesPicturesWithoutAnRpu(
      SourceWithoutAnRpu withoutAnRpu) throws Exception {
    assumeHevcNvencReshapesOnTheGpu();
    var source = profile5SourceWith(withoutAnRpu.missing, withoutAnRpu.matrixCoefficients);

    var delivered = encoded(source, onHevcNvenc(profile5EncodeBuilder()).build(), 0);

    assertThat(pictureCount(delivered.acceptedBytes())).isEqualTo(pictureCount(source));
  }

  // ADR 0013: the reshape applies each picture's own RPU, and the encode keeps every picture. A
  // picture without its RPU comes out unreshaped: the same as that picture of a source without
  // RPUs. The fps filter of the chain fills a lost picture's time with a copy of its neighbour, so
  // only each picture's MD5 shows a loss.
  @ParameterizedTest(name = "{0}")
  @EnumSource(SourceWithoutAnRpu.class)
  @DisplayName(
      "Should hand hevc_nvenc every picture, reshaped with its own RPU or unreshaped without one,"
          + " when the GPU reshapes a profile 5 source whose decoder hands the reshape pictures"
          + " without an RPU")
  void shouldHandHevcNvencEveryPictureReshapedWithItsOwnRpuWhenTheGpuReshapesPicturesWithoutAnRpu(
      SourceWithoutAnRpu withoutAnRpu) throws Exception {
    assumeHevcNvencReshapesOnTheGpu();
    var matrix = withoutAnRpu.matrixCoefficients;
    var reshaped = picturesFromTheGpuReshape(MissingRpus.NONE, matrix);
    var unreshaped = picturesFromTheGpuReshape(MissingRpus.EVERY, matrix);
    var stripped =
        IntStream.range(0, reshaped.size()).filter(withoutAnRpu.missing::strips).boxed().toList();
    var expected = new ArrayList<>(reshaped);
    stripped.forEach(picture -> expected.set(picture, unreshaped.get(picture)));

    var handed = picturesFromTheGpuReshape(withoutAnRpu.missing, matrix);

    assertThat(reshaped)
        .as("the source's pictures, reshaped with their RPUs")
        .hasSize(Math.toIntExact(pictureCount(testPatternProfile5Source())))
        .extracting(Picture::md5)
        .doesNotHaveDuplicates();
    assertThat(stripped)
        .as("the pictures without an RPU, which their RPUs change")
        .isNotEmpty()
        .allSatisfy(
            picture ->
                assertThat(reshaped.get(picture).md5())
                    .isNotEqualTo(unreshaped.get(picture).md5()));
    assertThat(handed)
        .as("the pictures handed to hevc_nvenc, none of them lost")
        .extracting(Picture::md5)
        .doesNotHaveDuplicates();
    assertThat(handed).as("the pictures handed to hevc_nvenc").isEqualTo(expected);
  }

  // ADR 0013: a picture without its RPU comes out unreshaped, as the base layer that NVDEC decodes.
  // The chain without tonemap_cuda hands hevc_nvenc that base layer. tonemap_cuda converts each
  // picture to RGB and back, so its luma stays near the base layer's instead of equal to it.
  @Test
  @DisplayName(
      "Should hand hevc_nvenc each picture with the luma of the base layer when the GPU reshapes a"
          + " profile 5 source whose decoder hands the reshape no RPU")
  void shouldHandHevcNvencEachPictureWithTheBaseLayersLumaWhenTheGpuReshapesASourceWithoutRpus()
      throws Exception {
    assumeHevcNvencReshapesOnTheGpu();
    var source = profile5SourceWith(MissingRpus.EVERY, UNSPECIFIED_MATRIX);
    var command =
        workerCommand(
            ReshapeChain.NVDEC_AND_CUDA_FILTERS,
            request(source, onHevcNvenc(profile5EncodeBuilder()).build(), 0));
    var filters = command.get(command.indexOf("-vf") + 1);
    var withoutTheReshape =
        Arrays.stream(filters.split(","))
            .filter(filter -> !filter.startsWith("tonemap_cuda="))
            .collect(Collectors.joining(","));

    var lumaPsnr = lumaPsnrOfEachPicture(command, filters, withoutTheReshape);

    assertThat(lumaPsnr)
        .as("the luma PSNR in dB of each picture handed to hevc_nvenc against the base layer")
        .hasSize(Math.toIntExact(pictureCount(source)))
        .allSatisfy(psnr -> assertThat(psnr).isGreaterThanOrEqualTo(MINIMUM_BASE_LAYER_LUMA_PSNR));
  }

  static Stream<Arguments> openGopSeeks() {
    return Arrays.stream(ReshapeChain.values())
        .flatMap(
            chain ->
                Arrays.stream(OpenGopContainer.values())
                    .map(container -> Arguments.of(chain, container)));
  }

  // ADR 0037 drops the leading pictures of a hardware decode's first keyframe with a bitstream
  // filter. The worker's NVDEC decode of an HEVC source runs without it: FFmpeg's HEVC decoder
  // withholds from NVDEC the RASL pictures of the CRA picture it starts at. The software chain
  // needs no GPU, so CI also runs this test's commands and comparison.
  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("openGopSeeks")
  @DisplayName(
      "Should hand hevc_nvenc the start attempt's pictures at the same times when a seek attempt"
          + " starts at an open-GOP keyframe of a profile 5 source whose leading pictures it"
          + " cannot decode")
  void shouldHandHevcNvencTheStartAttemptsPicturesWhenASeekStartsAtAnOpenGopKeyframe(
      ReshapeChain chain, OpenGopContainer container) throws Exception {
    assumeTheHostRuns(chain);
    var encode = onHevcNvenc(profile5EncodeBuilder()).build();
    var source = openGopProfile5Source(container);
    var fromSegment2 = attemptFromSegment2(container, source, encode);
    var segment2Start = Duration.ofSeconds(2L * PROFILE_5_PERIOD_SECONDS);

    var fromStart = picturesHandedToTheEncoder(chain, request(source, encode, 0));
    var fromTheKeyframe = picturesHandedToTheEncoder(chain, fromSegment2);

    assertThat(fromStart).extracting(Picture::md5).doesNotHaveDuplicates();
    assertThat(fromTheKeyframe)
        .isNotEmpty()
        .isEqualTo(
            fromStart.stream()
                .filter(picture -> picture.time().compareTo(segment2Start) >= 0)
                .toList());
  }

  // ADR 0037: the worker's filters drop each picture that presents before the first segment, so a
  // wrong picture there shows only in what the decoder outputs. Software decoding writes no CUDA
  // frame, and the NVDEC case copies CUDA frames to system memory, so that case fails when NVDEC
  // does not start and FFmpeg decodes in software instead.
  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("openGopSeeks")
  @DisplayName(
      "Should decode the start attempt's picture at each time from an open-GOP keyframe on, and no"
          + " picture before it, when a seek attempt starts at that keyframe of a profile 5 source")
  void shouldDecodeTheStartAttemptsPicturesFromTheKeyframeOnWhenASeekStartsAtAnOpenGopKeyframe(
      ReshapeChain chain, OpenGopContainer container) throws Exception {
    assumeTheHostRuns(chain);
    var encode = onHevcNvenc(profile5EncodeBuilder()).build();
    var source = openGopProfile5Source(container);

    var fromStart = picturesThatTheDecoderOutputs(chain, request(source, encode, 0));
    var fromTheKeyframe =
        picturesThatTheDecoderOutputs(chain, attemptFromSegment2(container, source, encode));

    assertThat(fromStart).extracting(Picture::md5).doesNotHaveDuplicates();
    assertThat(fromTheKeyframe)
        .as("the seek attempt's decoded pictures, from the CRA picture at 50/24 s on")
        .containsExactlyElementsOf(
            fromStart.stream()
                .filter(picture -> picture.time().compareTo(SECOND_OPEN_GOP_KEYFRAME) >= 0)
                .toList());
  }

  // ADR 0037: the decoder option showall makes the HEVC decoder output the pictures whose
  // reference pictures it lacks. The worker never passes that option. A wrong picture with it
  // shows that the MPEG-TS seek still reaches the refusal, so the comparison above can catch a
  // decoder that stops refusing.
  @ParameterizedTest(name = "{0}")
  @EnumSource(ReshapeChain.class)
  @DisplayName(
      "Should decode a picture unlike the start attempt's at the same time when the decoder"
          + " outputs the pictures that it refuses after a seek attempt reads an MPEG-TS source"
          + " from an open-GOP keyframe")
  void shouldDecodeAPictureUnlikeTheStartAttemptsWhenTheDecoderOutputsItsRefusedPictures(
      ReshapeChain chain) throws Exception {
    assumeTheHostRuns(chain);
    var encode = onHevcNvenc(profile5EncodeBuilder()).build();
    var source = openGopProfile5Source(OpenGopContainer.MPEG_TS);
    var fromStart =
        picturesThatTheDecoderOutputs(chain, request(source, encode, 0)).stream()
            .collect(Collectors.toMap(Picture::time, Picture::md5));
    var command =
        new ArrayList<>(
            workerCommand(chain, attemptFromSegment2(OpenGopContainer.MPEG_TS, source, encode)));
    command.addAll(command.indexOf("-i"), List.of("-flags2", "+showall"));

    var showingAll = picturesThatTheDecoderOutputs(chain, command);

    assertThat(showingAll)
        .as("the decoded pictures unlike the start attempt's picture at the same time")
        .filteredOn(picture -> !picture.md5().equals(fromStart.get(picture.time())))
        .isNotEmpty();
  }

  /**
   * A profile 5 source that declares no transfer, the pictures of it that reach the reshape without
   * an RPU, and the matrix that its stream declares.
   */
  enum SourceWithoutAnRpu {
    // The RPU of the 11th picture, which FFmpeg's RPU parser rejects.
    ONE_UNREADABLE_RPU(MissingRpus.THE_ELEVENTH, UNSPECIFIED_MATRIX),
    // The same picture, in a stream that declares the matrix of the base layer, which tonemap_cuda
    // reads only with an RPU.
    ONE_UNREADABLE_RPU_UNDER_THE_IPT_C2_MATRIX(MissingRpus.THE_ELEVENTH, IPT_C2_MATRIX),
    // Every RPU, as for a raw HEVC stream whose RPUs come ahead of the slices: FFmpeg's decoder
    // ignores each RPU of such a stream (ADR 0013).
    NO_RPU(MissingRpus.EVERY, UNSPECIFIED_MATRIX);

    private final MissingRpus missing;
    private final int matrixCoefficients;

    SourceWithoutAnRpu(MissingRpus missing, int matrixCoefficients) {
      this.missing = missing;
      this.matrixCoefficients = matrixCoefficients;
    }
  }

  private enum MissingRpus {
    NONE,
    THE_ELEVENTH,
    EVERY;

    // Whether the picture at the index in presentation order reaches the reshape without its RPU.
    boolean strips(int picture) {
      return switch (this) {
        case NONE -> false;
        case THE_ELEVENTH -> picture == 10;
        case EVERY -> true;
      };
    }
  }

  /** How the worker decodes and reshapes a profile 5 source for hevc_nvenc. */
  enum ReshapeChain {
    NVDEC_AND_CUDA_FILTERS,
    SOFTWARE_DECODE_AND_CPU_FILTERS
  }

  /** The container of the open-GOP source that a seek attempt reads. */
  enum OpenGopContainer {
    // The MP4 demuxer hands the HEVC decoder the CRA picture first, so the decoder skips the CRA
    // picture's RASL pictures.
    MP4,
    // The MPEG-TS demuxer hands the HEVC decoder pictures from before the CRA picture first, so the
    // decoder refuses the CRA picture's RASL pictures, whose reference pictures it lacks.
    MPEG_TS
  }

  private static void assumeTheHostRuns(ReshapeChain chain) {
    if (chain == ReshapeChain.NVDEC_AND_CUDA_FILTERS) {
      assumeHevcNvencReshapesOnTheGpu();
    }
  }

  private static void assumeHevcNvencReshapesOnTheGpu() {
    var capabilities = DetectedCapabilities.realCapabilities();
    assumeTrue(
        capabilities
            .resolveEncoder("hevc")
            .filter(backend -> capabilities.reshapesDolbyVisionOnTheGpu(backend.encoder()))
            .isPresent(),
        "this host's HEVC encoder does not reshape Dolby Vision on the GPU");
  }

  // The tests of a hardware encoder need the host's GPU, so they run only where the worker would
  // send the job to hevc_nvenc.
  private static void assumeHevcNvencLists(EncodeFeature feature) {
    var capabilities = DetectedCapabilities.realCapabilities();
    assumeTrue(
        capabilities.workerVerifiedEncoders().stream()
            .anyMatch(
                encoder ->
                    encoder.backend().encoder().equals("hevc_nvenc")
                        && encoder.encodeFeatures().contains(feature)),
        "this host's HEVC encoder is not hevc_nvenc with " + feature);
  }

  private static VideoDecision.Encode.EncodeBuilder onHevcNvenc(
      VideoDecision.Encode.EncodeBuilder encode) {
    return encode
        .softwareEncoder(false)
        .level(NVENC_HEVC_LEVEL)
        .codecString(NVENC_MAIN_10_CODEC_STRING);
  }

  private static VideoDecision.Encode profile5Encode() {
    return profile5EncodeBuilder().build();
  }

  private static VideoDecision.Encode.EncodeBuilder profile5EncodeBuilder() {
    return hevcEncode(range(VideoDynamicRange.CompatibleBase.PQ))
        .sourceDynamicRange(profile5(VideoDynamicRange.DolbyVisionRpuPlacement.AFTER_OWN_PICTURE))
        .staticHdrMetadata(Optional.of(FALLBACK_METADATA));
  }

  private static VideoDecision.Encode profile5SdrEncode() {
    return VideoDecisionFixtures.encodeBuilder()
        .sourceCodecFamily(Optional.of(CodecFamily.HEVC))
        .sourcePacketsCarryPresentationTimes(true)
        .sourceDynamicRange(profile5(VideoDynamicRange.DolbyVisionRpuPlacement.AFTER_OWN_PICTURE))
        .softwareEncoder(true)
        .build();
  }

  private static VideoDynamicRange profile5(VideoDynamicRange.DolbyVisionRpuPlacement placement) {
    return new VideoDynamicRange(
        VideoDynamicRange.CompatibleBase.NONE,
        VideoDynamicRange.Presence.ABSENT,
        new VideoDynamicRange.DolbyVision.Present(
            Optional.empty(), VideoDynamicRange.Presence.PRESENT, placement));
  }

  private static VideoDecision.Encode.EncodeBuilder hevcEncode(VideoDynamicRange output) {
    return VideoDecision.Encode.builder()
        .sourceCodecFamily(Optional.of(CodecFamily.HEVC))
        .sourcePacketsCarryPresentationTimes(true)
        .sourceDynamicRange(output)
        .outputDynamicRange(output)
        .codecProfile(VideoCodecProfile.HEVC_MAIN_10)
        .tier(Optional.of(VideoCodecTier.MAIN))
        .level(HEVC_LEVEL)
        .codecString(HEVC_MAIN_10_CODEC_STRING)
        .softwareEncoder(true)
        .outputPictureFormat(tenBit())
        .staticHdrMetadata(Optional.of(SOURCE_METADATA));
  }

  private static VideoDecision.Encode.EncodeBuilder av1Encode(VideoDynamicRange output) {
    return VideoDecision.Encode.builder()
        .sourceCodecFamily(Optional.of(CodecFamily.HEVC))
        .sourceDynamicRange(output)
        .outputDynamicRange(output)
        .codecProfile(VideoCodecProfile.AV1_MAIN)
        .tier(Optional.of(VideoCodecTier.MAIN))
        .level(AV1_LEVEL)
        .codecString(AV1_TEN_BIT_CODEC_STRING)
        .softwareEncoder(true)
        .outputPictureFormat(tenBit())
        .staticHdrMetadata(Optional.of(SOURCE_METADATA));
  }

  private static PictureFormat tenBit() {
    return new PictureFormat(10, ChromaSubsampling.CHROMA_420);
  }

  private static VideoDynamicRange range(VideoDynamicRange.CompatibleBase base) {
    return new VideoDynamicRange(
        base, VideoDynamicRange.Presence.ABSENT, new VideoDynamicRange.DolbyVision.Absent());
  }

  private static PlannedCopyOutput.MasteringDisplay display(long maxLuminance, long minLuminance) {
    return PlannedCopyOutput.MasteringDisplay.builder()
        .red(new PlannedCopyOutput.Chromaticity(34000, 16000))
        .green(new PlannedCopyOutput.Chromaticity(13250, 34500))
        .blue(new PlannedCopyOutput.Chromaticity(7500, 3000))
        .whitePoint(new PlannedCopyOutput.Chromaticity(15635, 16450))
        .maxLuminance(maxLuminance)
        .minLuminance(minLuminance)
        .build();
  }

  private static void assertStaticHdrMetadataBoxes(
      RecordingSegmentSink delivered, List<String> masteringDisplay, List<String> lightLevel) {
    var initialization = delivered.contentOf("init.mp4");

    assertThat(SampleEntryBoxes.bodiesOf(initialization, "mdcv")).isEqualTo(masteringDisplay);
    assertThat(SampleEntryBoxes.bodiesOf(initialization, "clli")).isEqualTo(lightLevel);
  }

  private static List<String> staticMetadataLines(String probed) {
    return probed
        .lines()
        .filter(
            line ->
                line.matches(
                    "(red|green|blue|white_point)_[xy]=.*|(max|min)_luminance=.*"
                        + "|max_(content|average)=.*"))
        .toList();
  }

  private static Path profile5Source() throws URISyntaxException {
    return Path.of(
        Objects.requireNonNull(
                HdrEncodeSmokeTest.class.getResource("/sample-entries/dolby-vision-5-dvh1.mp4"))
            .toURI());
  }

  // The profile 5 fixture with the colour description that x265 4.3 writes for profile 5: BT.2020
  // primaries, the PQ transfer and the IPT-C2 matrix, the code points 9, 16 and 15 of ITU-T H.273.
  // The copy keeps every picture and every RPU.
  private static Path profile5SourceNamingTheIptC2Matrix() throws Exception {
    var source = root.resolve("profile-5-ipt-c2.mp4");
    runToCompletion(
        List.of(
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-i",
            profile5Source().toString(),
            "-c",
            "copy",
            "-bsf:v",
            "hevc_metadata=colour_primaries=9:transfer_characteristics=16:matrix_coefficients=15",
            "-strict",
            "unofficial",
            "-tag:v",
            "dvh1",
            source.toString()));
    return source;
  }

  // The fixture's pictures at 256x144 with their RPUs, which libx265 writes after each picture's
  // slices. FFmpeg's libx265 declares the IPT-C2 matrix for Dolby Vision, which a profile 5 stream
  // usually leaves unspecified and the scale filter refuses, so the stream declares none.
  private static Path profile5SourceThatNvdecDecodes() throws Exception {
    var source = root.resolve("dolby-vision-5-256x144.mp4");
    if (Files.exists(source)) {
      return source;
    }

    runToCompletion(
        List.of(
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-i",
            profile5Source().toString(),
            "-vf",
            "scale=256:144",
            "-c:v",
            "libx265",
            "-preset",
            "ultrafast",
            "-dolbyvision",
            "1",
            "-strict",
            "unofficial",
            "-x265-params",
            "keyint=24:min-keyint=24:scenecut=0:bframes=0:log-level=error"
                + ":vbv-maxrate=1000:vbv-bufsize=1000",
            "-bsf:v",
            "hevc_metadata=matrix_coefficients=2",
            "-tag:v",
            "dvh1",
            source.toString()));
    return source;
  }

  // The same stream, whose display matrix turns the picture a quarter turn counterclockwise.
  private static Path profile5SourceTurnedAQuarterTurn() throws Exception {
    var source = root.resolve("dolby-vision-5-256x144-turned.mp4");
    if (Files.exists(source)) {
      return source;
    }

    runToCompletion(
        List.of(
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-display_rotation:v:0",
            "90",
            "-i",
            profile5SourceThatNvdecDecodes().toString(),
            "-c",
            "copy",
            "-strict",
            "unofficial",
            "-tag:v",
            "dvh1",
            source.toString()));
    return source;
  }

  // The frame threads of libx264 and libx265 can let rate control depend on when each frame
  // arrives. With one thread, the same frames encode to the same packets, which a comparison of
  // two encodes needs.
  private static ProcessLauncher withOneEncoderThread(ProcessLauncher launcher) {
    return (command, jobAttemptId) -> {
      var adjusted = new ArrayList<>(command);
      adjusted.addAll(adjusted.indexOf("-c:v") + 2, List.of("-threads:v", "1"));
      var x265Parameters = adjusted.indexOf("-x265-params") + 1;
      if (x265Parameters > 0) {
        adjusted.set(x265Parameters, adjusted.get(x265Parameters) + ":pools=none:frame-threads=1");
      }

      return launcher.launch(adjusted, jobAttemptId);
    };
  }

  // testsrc2 pictures, each one different, with the fixture's RPUs, as an open GOP: a CRA picture
  // every 50 pictures, each followed in decode order by RASL pictures that reference pictures
  // before it. The source takes its name only once it has that shape, so a failed write is not
  // read by the next case.
  private static Path openGopProfile5Source() throws Exception {
    var source = root.resolve("dolby-vision-5-open-gop.mp4");
    if (Files.exists(source)) {
      return source;
    }

    var written = root.resolve("dolby-vision-5-open-gop-written.mp4");
    writeTestPatternProfile5Source(
        written,
        "keyint=50:min-keyint=50:scenecut=0:open-gop=1:bframes=8:b-pyramid=1:rc-lookahead=10");
    assertThat(raslPicturesAfterEachCraPicture(written))
        .as("the RASL pictures that follow each CRA picture in decode order")
        .isNotEmpty()
        .allSatisfy(count -> assertThat(count).isPositive());
    return Files.move(written, source);
  }

  // The open-GOP source in the container. The MPEG-TS source holds the MP4 source's video stream,
  // packet for packet.
  private static Path openGopProfile5Source(OpenGopContainer container) throws Exception {
    var mp4 = openGopProfile5Source();
    if (container == OpenGopContainer.MP4) {
      return mp4;
    }

    var source = root.resolve("dolby-vision-5-open-gop.ts");
    if (Files.exists(source)) {
      return source;
    }

    var written = root.resolve("dolby-vision-5-open-gop-written.ts");
    runToCompletion(
        List.of(
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-i",
            mp4.toString(),
            "-map",
            "0:v:0",
            "-c",
            "copy",
            "-f",
            "mpegts",
            written.toString()));
    return Files.move(written, source);
  }

  // An attempt from segment 2 at 4 s, with the position that the server sends for the CRA picture
  // at 50/24 s: its presentation time from an MP4 source, and its decode time from an MPEG-TS
  // source (ADR 0037).
  private static TranscodeRequest attemptFromSegment2(
      OpenGopContainer container, Path source, VideoDecision.Encode encode) throws Exception {
    var position =
        switch (container) {
          case MP4 -> SECOND_OPEN_GOP_KEYFRAME;
          case MPEG_TS -> decodeTimeOfTheKeyframeAt(source, SECOND_OPEN_GOP_KEYFRAME);
        };
    return request(source, encode, 2).toBuilder().seekPosition(Optional.of(position)).build();
  }

  // The decode time of the keyframe that presents at the time. Both times count from the
  // container's start time, as the times that the server stores for each keyframe do.
  private static Duration decodeTimeOfTheKeyframeAt(Path source, Duration presentationTime)
      throws Exception {
    var probed =
        JsonMapper.builder()
            .build()
            .readTree(
                runToCompletion(
                    List.of(
                        "ffprobe",
                        "-v",
                        "error",
                        "-select_streams",
                        "v:0",
                        "-show_entries",
                        "format=start_time:stream=time_base:packet=pts,dts,flags",
                        "-of",
                        "json",
                        source.toString())));
    var timeBase = probed.path("streams").path(0).path("time_base").asString().split("/");
    var startTicks =
        new BigDecimal(probed.path("format").path("start_time").asString())
            .multiply(new BigDecimal(timeBase[1]))
            .divide(new BigDecimal(timeBase[0]), 0, RoundingMode.HALF_UP)
            .longValueExact();
    return probed
        .path("packets")
        .valueStream()
        .filter(packet -> packet.path("flags").asString().startsWith("K"))
        .filter(
            packet ->
                timeOf(packet.path("pts").asLong() - startTicks, timeBase).equals(presentationTime))
        .map(packet -> timeOf(packet.path("dts").asLong() - startTicks, timeBase))
        .findFirst()
        .orElseThrow();
  }

  private static Duration timeOf(long ticks, String[] timeBase) {
    return Duration.ofNanos(
        BigDecimal.valueOf(ticks)
            .multiply(new BigDecimal(timeBase[0]))
            .movePointRight(9)
            .divide(new BigDecimal(timeBase[1]), 0, RoundingMode.HALF_EVEN)
            .longValueExact());
  }

  // 256x144 testsrc2 pictures, each one different, with the fixture's RPUs, which libx265 encodes
  // under the GOP parameters and writes after each picture's slices.
  private static void writeTestPatternProfile5Source(Path written, String gopParameters)
      throws Exception {
    runToCompletion(
        List.of(
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-i",
            profile5Source().toString(),
            "-f",
            "lavfi",
            "-i",
            "testsrc2=size=256x144:rate=24",
            "-filter_complex",
            "[0:v]scale=256:144,format=yuv420p10le[rpus];[1:v]format=yuv420p10le[picture];"
                + "[rpus][picture]overlay=format=yuv420p10:shortest=1",
            "-c:v",
            "libx265",
            "-preset",
            "ultrafast",
            "-dolbyvision",
            "1",
            "-strict",
            "unofficial",
            "-x265-params",
            gopParameters + ":log-level=error:vbv-maxrate=1000:vbv-bufsize=1000",
            "-bsf:v",
            "hevc_metadata=matrix_coefficients=2",
            "-tag:v",
            "dvh1",
            written.toString()));
  }

  // testsrc2 pictures, each one different, with the fixture's RPUs, as a closed GOP without
  // B-pictures: the nth RPU in decode order belongs to the nth picture in presentation order.
  private static Path testPatternProfile5Source() throws Exception {
    var source = root.resolve("dolby-vision-5-test-pattern.mp4");
    if (Files.exists(source)) {
      return source;
    }

    var written = root.resolve("dolby-vision-5-test-pattern-written.mp4");
    writeTestPatternProfile5Source(written, "keyint=24:min-keyint=24:scenecut=0:bframes=0");
    return Files.move(written, source);
  }

  // The test-pattern source with the pictures that reach the reshape without an RPU, under the
  // matrix. The stream declares no colour primaries or transfer, as a profile 5 stream usually
  // does.
  private static Path profile5SourceWith(MissingRpus missing, int matrixCoefficients)
      throws Exception {
    var name = "dolby-vision-5-without-" + missing + "-under-matrix-" + matrixCoefficients;
    var elementary = root.resolve(name + ".hevc");
    runToCompletion(
        List.of(
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-i",
            testPatternProfile5Source().toString(),
            "-map",
            "0:v:0",
            "-c",
            "copy",
            "-bsf:v",
            "hevc_mp4toannexb",
            "-f",
            "hevc",
            elementary.toString()));
    var nalUnits = nalUnitsOf(Files.readAllBytes(elementary));
    Files.write(
        elementary,
        concatenated(
            switch (missing) {
              case NONE -> nalUnits;
              case THE_ELEVENTH -> withTheEleventhRpuUnreadable(nalUnits);
              case EVERY ->
                  nalUnits.stream().filter(unit -> nalUnitType(unit) != UNSPEC62).toList();
            }));
    var written = root.resolve(name + ".mp4");
    runToCompletion(
        List.of(
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-r",
            "24",
            "-i",
            elementary.toString(),
            "-c",
            "copy",
            "-bsf:v",
            "hevc_metadata=colour_primaries=2:transfer_characteristics=2:matrix_coefficients="
                + matrixCoefficients,
            "-tag:v",
            "dvh1",
            "-strict",
            "unofficial",
            written.toString()));
    return written;
  }

  // FFmpeg's RPU parser requires the last byte of an RPU to be 0x80.
  private static List<byte[]> withTheEleventhRpuUnreadable(List<byte[]> nalUnits) {
    var rpu =
        nalUnits.stream()
            .filter(unit -> nalUnitType(unit) == UNSPEC62)
            .skip(10)
            .findFirst()
            .orElseThrow(() -> new AssertionError("the source has no 11th RPU"));
    var last = rpu.length - 1;
    while (rpu[last] == 0) {
      last--;
    }

    assertThat(rpu[last]).isEqualTo((byte) 0x80);
    rpu[last] = (byte) 0x81;
    return nalUnits;
  }

  // Each NAL unit of an Annex B stream, from its start code to the next one.
  private static List<byte[]> nalUnitsOf(byte[] annexB) {
    var starts = new ArrayList<Integer>();
    for (var index = 0; index + 3 <= annexB.length; index++) {
      if (annexB[index] == 0 && annexB[index + 1] == 0 && annexB[index + 2] == 1) {
        starts.add(index);
      }
    }

    starts.add(annexB.length);
    return IntStream.range(0, starts.size() - 1)
        .mapToObj(unit -> Arrays.copyOfRange(annexB, starts.get(unit), starts.get(unit + 1)))
        .toList();
  }

  // H.265 7.3.1.2: the type follows the 3-byte start code.
  private static int nalUnitType(byte[] nalUnit) {
    return (nalUnit[3] >> 1) & 0x3F;
  }

  private static byte[] concatenated(List<byte[]> nalUnits) {
    var stream = new ByteArrayOutputStream();
    nalUnits.forEach(stream::writeBytes);
    return stream.toByteArray();
  }

  private static long pictureCount(byte[] media) throws Exception {
    var file = Files.createTempFile(root, "counted", ".mp4");
    Files.write(file, media);
    return pictureCount(file);
  }

  private static long pictureCount(Path media) throws Exception {
    return Long.parseLong(
        runToCompletion(
                List.of(
                    "ffprobe",
                    "-v",
                    "error",
                    "-count_frames",
                    "-select_streams",
                    "v:0",
                    "-show_entries",
                    "stream=nb_read_frames",
                    "-of",
                    "default=nw=1:nk=1",
                    media.toString()))
            .strip());
  }

  private static List<Long> raslPicturesAfterEachCraPicture(Path source) throws Exception {
    var elementary = root.resolve(source.getFileName() + ".hevc");
    runToCompletion(
        List.of(
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-i",
            source.toString(),
            "-map",
            "0:v:0",
            "-c",
            "copy",
            "-bsf:v",
            "hevc_mp4toannexb",
            "-f",
            "hevc",
            elementary.toString()));
    var types = pictureTypesInDecodeOrder(Files.readAllBytes(elementary));
    return IntStream.range(0, types.size())
        .filter(index -> types.get(index) == CRA_NUT)
        .mapToObj(
            index ->
                types.subList(index + 1, types.size()).stream()
                    .takeWhile(type -> type == RASL_N || type == RASL_R)
                    .count())
        .toList();
  }

  // The nal_unit_type of each picture's first slice segment (H.265 7.3.1.2 and 7.3.6.1).
  private static List<Integer> pictureTypesInDecodeOrder(byte[] annexB) {
    var types = new ArrayList<Integer>();
    for (var index = 0; index + 5 < annexB.length; index++) {
      var type = (annexB[index + 3] >> 1) & 0x3F;
      var startCode = annexB[index] == 0 && annexB[index + 1] == 0 && annexB[index + 2] == 1;
      if (startCode && type < FIRST_NON_SLICE_NUT && (annexB[index + 5] & 0x80) != 0) {
        types.add(type);
      }
    }

    return types;
  }

  // The worker's own command for the attempt, which the engine runs once the job resolved to
  // hevc_nvenc and, for the GPU chain, hevc_nvenc passed its test of the GPU reshape.
  private static List<String> workerCommand(ReshapeChain chain, TranscodeRequest request) {
    var job =
        TranscodeJob.builder()
            .request(request)
            .videoEncoder("hevc_nvenc")
            .gpuDolbyVisionReshapeVerified(chain == ReshapeChain.NVDEC_AND_CUDA_FILTERS)
            .build();
    var command =
        switch (new FfmpegCommandBuilder("ffmpeg", FRAGMENTATION_TARGET).buildPipeline(job)) {
          case FfmpegPipeline.SingleProcess(var single, _) -> single;
          case FfmpegPipeline.RpuMovingPipe pipe ->
              throw new AssertionError("RPUs after their own picture need one FFmpeg: " + pipe);
        };
    assertThat(command.contains("-hwaccel"))
        .as("the attempt decodes on the GPU")
        .isEqualTo(chain == ReshapeChain.NVDEC_AND_CUDA_FILTERS);
    return command;
  }

  // The worker's command with its filters into framemd5 in place of the encoder. A CUDA frame is
  // copied to system memory first.
  private static List<Picture> picturesHandedToTheEncoder(
      ReshapeChain chain, TranscodeRequest request) throws Exception {
    var command = workerCommand(chain, request);
    return pictures(command, command.get(command.indexOf("-vf") + 1) + downloadOf(chain));
  }

  // The pictures that the GPU chain of an attempt from the start hands hevc_nvenc from the
  // test-pattern source without the RPUs, under the matrix.
  private static List<Picture> picturesFromTheGpuReshape(
      MissingRpus missing, int matrixCoefficients) throws Exception {
    var source = profile5SourceWith(missing, matrixCoefficients);
    return picturesHandedToTheEncoder(
        ReshapeChain.NVDEC_AND_CUDA_FILTERS,
        request(source, onHevcNvenc(profile5EncodeBuilder()).build(), 0));
  }

  // The pictures that the decoder of the worker's command outputs, ahead of the worker's filters.
  private static List<Picture> picturesThatTheDecoderOutputs(
      ReshapeChain chain, TranscodeRequest request) throws Exception {
    return picturesThatTheDecoderOutputs(chain, workerCommand(chain, request));
  }

  private static List<Picture> picturesThatTheDecoderOutputs(
      ReshapeChain chain, List<String> workerCommand) throws Exception {
    return pictures(workerCommand, "null" + downloadOf(chain));
  }

  private static String downloadOf(ReshapeChain chain) {
    return chain == ReshapeChain.NVDEC_AND_CUDA_FILTERS ? ",hwdownload,format=p010le" : "";
  }

  // The worker's command up to its encoder's options, then the filters into framemd5: each
  // picture's presentation time and MD5, in presentation order.
  private static List<Picture> pictures(List<String> workerCommand, String filters)
      throws Exception {
    var hashes = Files.createTempFile(root, "pictures", ".framemd5");
    var command = new ArrayList<>(workerCommand.subList(0, workerCommand.indexOf("-c:v")));
    command.addAll(
        List.of("-vf", filters, "-fps_mode", "passthrough", "-f", "framemd5", hashes.toString()));
    runToCompletion(command);
    var lines = Files.readAllLines(hashes);
    var timeBase =
        lines.stream()
            .filter(line -> line.startsWith("#tb 0: "))
            .map(line -> line.substring("#tb 0: ".length()).split("/"))
            .findFirst()
            .orElseThrow();
    return lines.stream()
        .filter(line -> !line.startsWith("#") && !line.isBlank())
        .map(line -> line.split(",\\s*"))
        .map(fields -> new Picture(timeOf(Long.parseLong(fields[2]), timeBase), fields[5]))
        .toList();
  }

  private record Picture(Duration time, String md5) {}

  // The luma PSNR of each picture that the worker's input hands the filters against the same
  // picture through the reference filters, in presentation order. An equal picture reads infinity.
  private static List<Double> lumaPsnrOfEachPicture(
      List<String> workerCommand, String filters, String referenceFilters) throws Exception {
    var stats = Files.createTempFile(root, "psnr", ".log");
    var command = new ArrayList<>(workerCommand.subList(0, workerCommand.indexOf("-map")));
    command.addAll(
        List.of(
            "-filter_complex",
            "[0:v:0]split[tested][reference];[tested]"
                + filters
                + ",hwdownload,format=p010le[a];[reference]"
                + referenceFilters
                + ",hwdownload,format=p010le[b];[a][b]psnr=stats_file="
                + stats,
            "-f",
            "null",
            "-"));
    runToCompletion(command);
    return Files.readAllLines(stats).stream()
        .filter(line -> !line.isBlank())
        .map(line -> line.replaceFirst(".*\\bpsnr_y:(\\S+).*", "$1"))
        .map(psnr -> psnr.equals("inf") ? Double.POSITIVE_INFINITY : Double.parseDouble(psnr))
        .toList();
  }

  // The attempt's deliveries, after the producer accepted its output against the job.
  private static RecordingSegmentSink encoded(
      Path source, VideoDecision.Encode encode, int firstSegment) {
    return deliveriesOf(
        engine(new ProcessBuilderLauncher()), request(source, encode, firstSegment));
  }

  // FFmpeg's libsvtav1 wrapper logs a parameter that SVT-AV1 rejects and encodes without it. With
  // err_detect explode on the video encoder, the wrapper fails instead, so the attempt completes
  // only when SVT-AV1 takes every parameter that the job gives it.
  private static byte[] deliveredWhenFfmpegFailsOnARejectedSvtAv1Parameter(
      Path source, VideoDecision.Encode encode) {
    var launcher = new ProcessBuilderLauncher();
    var encodes = new AtomicInteger();
    ProcessLauncher failingOnARejectedParameter =
        (command, jobAttemptId) -> {
          var parameters = command.indexOf("-svtav1-params");
          if (parameters < 0) {
            return launcher.launch(command, jobAttemptId);
          }

          encodes.incrementAndGet();
          var failing = new ArrayList<>(command);
          failing.addAll(parameters + 2, List.of("-err_detect:v", "explode"));
          return launcher.launch(failing, jobAttemptId);
        };

    var delivered =
        deliveriesOf(engine(failingOnARejectedParameter), request(source, encode, 0))
            .acceptedBytes();

    assertThat(encodes).as("the FFmpeg processes that SVT-AV1 encoded in").hasValue(1);
    return delivered;
  }

  // The attempt's deliveries, after the producer accepted its output against the job.
  private static RecordingSegmentSink deliveriesOf(
      FfmpegTranscodeEngine engine, TranscodeRequest request) {
    var sink = new RecordingSegmentSink();

    var producer = engine.startProducer(request, sink, SegmentMemoryBudget.forSlots(1));

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    return sink;
  }

  private static TranscodeRequest request(
      Path source, VideoDecision.Encode encode, int firstSegment) {
    var profile5 =
        encode.sourceDynamicRange().compatibleBase() == VideoDynamicRange.CompatibleBase.NONE;
    var period = profile5 ? PROFILE_5_PERIOD_SECONDS : PERIOD_SECONDS;
    var seconds = profile5 ? PROFILE_5_SOURCE_SECONDS : SOURCE_SECONDS;
    var softwareHeight = profile5 ? 64 : 36;
    var height = encode.softwareEncoder() ? softwareHeight : NVENC_HEIGHT;
    var codecFamily =
        switch (encode.codecProfile()) {
          case H264_HIGH -> "h264";
          case HEVC_MAIN, HEVC_MAIN_10 -> "hevc";
          case AV1_MAIN -> "av1";
        };
    return TranscodeRequest.builder()
        .sessionId(UUID.randomUUID())
        .sourcePath(source)
        .targetSegmentDuration(period)
        .outputFrameRate(Optional.of(new OutputFrameRate(24, 1)))
        .transcodeDecision(
            TranscodeDecision.builder()
                .transcodeMode(TranscodeMode.VIDEO_TRANSCODE)
                .videoCodecFamily(codecFamily)
                .videoDecision(encode)
                .audioDecision(AudioDecision.builder().mode(AudioMode.NONE).build())
                .subtitleDecision(SubtitleDecisions.EXCLUDED)
                .build())
        .encoderPreset(EncoderPreset.SUPERFAST)
        .width(64)
        .height(height)
        .bitrate(200_000L)
        .startSequenceNumber(firstSegment)
        .mediaSegmentCount(seconds / period)
        .build();
  }

  private static FfmpegTranscodeEngine engine(ProcessLauncher launcher) {
    return FfmpegTranscodeEngine.builder()
        .commandBuilder(new FfmpegCommandBuilder("ffmpeg", FRAGMENTATION_TARGET))
        .capabilityService(DetectedCapabilities.realCapabilities())
        .launcher(launcher)
        .encoderStallTimeout(FfmpegTranscodeEngine.DEFAULT_ENCODER_STALL_TIMEOUT)
        .build();
  }

  private static Path encoded(String name, String colourParameters) throws Exception {
    return encoded(name, List.of(), colourParameters);
  }

  // A synthetic HEVC source of testsrc2, with the picture arguments and the colour parameters.
  private static Path encoded(String name, List<String> pictureArguments, String colourParameters)
      throws Exception {
    var elementary = root.resolve(name + ".hevc");
    var command =
        new ArrayList<>(
            List.of(
                "ffmpeg",
                "-hide_banner",
                "-loglevel",
                "error",
                "-y",
                "-f",
                "lavfi",
                "-i",
                "testsrc2=size=64x36:rate=24:duration=" + SOURCE_SECONDS));
    command.addAll(pictureArguments);
    command.addAll(
        List.of(
            "-c:v",
            "libx265",
            "-preset",
            "ultrafast",
            "-pix_fmt",
            "yuv420p10le",
            "-x265-params",
            "keyint=24:min-keyint=24:scenecut=0:bframes=0:log-level=error:" + colourParameters,
            "-f",
            "hevc",
            elementary.toString()));
    runToCompletion(command);
    var muxed = root.resolve(name + ".mp4");
    runToCompletion(
        List.of(
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-f",
            "hevc",
            "-framerate",
            "24",
            "-i",
            elementary.toString(),
            "-c",
            "copy",
            "-tag:v",
            "hvc1",
            muxed.toString()));
    return muxed;
  }

  // The delivered stream's coded picture size, as WIDTHxHEIGHT.
  private static String pictureSize(byte[] delivered) throws Exception {
    var media = Files.createTempFile(root, "delivered", ".mp4");
    Files.write(media, delivered);
    var probed =
        runToCompletion(
            List.of(
                "ffprobe",
                "-v",
                "error",
                "-select_streams",
                "v:0",
                "-show_entries",
                "stream=width,height",
                "-of",
                "default=nw=1",
                media.toString()));
    return valueOf(probed, "width=") + "x" + valueOf(probed, "height=");
  }

  private static String valueOf(String probed, String key) {
    return probed
        .lines()
        .filter(line -> line.startsWith(key))
        .map(line -> line.substring(key.length()))
        .findFirst()
        .orElseThrow();
  }

  // ffprobe's reading of the delivered stream and of the side data of its first frame.
  private static String probed(byte[] delivered) throws Exception {
    var media = Files.createTempFile(root, "delivered", ".mp4");
    Files.write(media, delivered);
    return runToCompletion(
        List.of(
            "ffprobe",
            "-v",
            "error",
            "-select_streams",
            "v:0",
            "-show_frames",
            "-read_intervals",
            "%+#1",
            "-show_entries",
            "stream=profile,pix_fmt,color_range,color_space,color_transfer,color_primaries"
                + ":stream_side_data:frame=side_data_list",
            "-of",
            "default=nw=1",
            media.toString()));
  }

  // The G, B and R planes of the first frame's centre 2x2 pixels, decoded to 10-bit RGB from the
  // colour description that the stream declares.
  private static int[] centreRgb(byte[] media) throws Exception {
    return centreSamples(media, "gbrp10le");
  }

  // The planes of the first frame's centre 2x2 pixels in the 10-bit pixel format.
  private static int[] centreSamples(byte[] media, String pixelFormat) throws Exception {
    var file = Files.createTempFile(root, "colour", ".mp4");
    Files.write(file, media);
    var process =
        new ProcessBuilder(
                "ffmpeg",
                "-hide_banner",
                "-v",
                "error",
                "-i",
                file.toString(),
                "-frames:v",
                "1",
                "-vf",
                "crop=2:2:32:18,format=" + pixelFormat,
                "-f",
                "rawvideo",
                "-")
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    var bytes = process.getInputStream().readAllBytes();
    assertThat(process.waitFor(OUTCOME_LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertThat(process.exitValue()).isZero();
    var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    var samples = new int[bytes.length / 2];
    for (var index = 0; index < samples.length; index++) {
      samples[index] = Short.toUnsignedInt(buffer.getShort());
    }

    return samples;
  }

  // The time and the MD5 of each decoded picture of the delivered stream.
  private static List<String> decodedPictures(byte[] delivered) throws Exception {
    var media = Files.createTempFile(root, "pictures", ".mp4");
    Files.write(media, delivered);
    return runToCompletion(
            List.of(
                "ffmpeg",
                "-hide_banner",
                "-v",
                "error",
                "-i",
                media.toString(),
                "-f",
                "framemd5",
                "-"))
        .lines()
        .filter(line -> !line.startsWith("#"))
        .toList();
  }

  // The largest luma sample of any decoded frame, in the stream's bit depth. The metadata key is
  // FFmpeg's literal signalstats key.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static int peakLuma(byte[] media) throws Exception {
    var file = Files.createTempFile(root, "peak", ".mp4");
    Files.write(file, media);
    return runToCompletion(
            List.of(
                "ffmpeg",
                "-hide_banner",
                "-v",
                "error",
                "-i",
                file.toString(),
                "-vf",
                "signalstats,metadata=mode=print:key=lavfi.signalstats.YMAX:file=-",
                "-f",
                "null",
                "-"))
        .lines()
        .filter(line -> line.startsWith("lavfi.signalstats.YMAX="))
        .mapToInt(line -> Integer.parseInt(line.substring(line.indexOf('=') + 1)))
        .max()
        .orElseThrow();
  }

  private static String runToCompletion(List<String> command)
      throws IOException, InterruptedException {
    var process = new ProcessBuilder(new ArrayList<>(command)).redirectErrorStream(true).start();
    var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(process.waitFor(OUTCOME_LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertThat(process.exitValue()).as("%s: %s", command, output).isZero();
    return output;
  }
}
