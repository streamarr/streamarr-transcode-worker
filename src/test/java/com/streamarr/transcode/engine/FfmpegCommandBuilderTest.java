package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.transcode.engine.VideoDynamicRange.CompatibleBase;
import com.streamarr.transcode.engine.VideoDynamicRange.DolbyVisionRpuPlacement;
import com.streamarr.transcode.engine.VideoDynamicRange.Presence;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("FFmpeg Command Builder Tests")
class FfmpegCommandBuilderTest {

  private static final AudioDecision NO_AUDIO =
      AudioDecision.builder().mode(AudioMode.NONE).codec(null).channels(0).bitrate(0L).build();
  // The stereo input FFmpeg's AAC encoder takes, to which a padded encode converts before apad.
  private static final String AAC_STEREO_INPUT =
      "aformat=sample_fmts=fltp:sample_rates=96000|88200|64000|48000|44100|32000|24000|22050"
          + "|16000|12000|11025|8000|7350:channel_layouts=stereo,";
  private static final String BT709_LIMITED_SCALE_OPTIONS =
      ":out_color_matrix=bt709:out_range=tv:out_primaries=bt709:out_transfer=bt709";
  // The request's output frame rate, on whose grid every encode places its pictures.
  private static final String FRAME_GRID = ",fps=24000/1001:eof_action=pass";

  private final FfmpegCommandBuilder builder =
      new FfmpegCommandBuilder("ffmpeg", Duration.ofSeconds(1));

  private List<String> command(TranscodeRequest request, String videoEncoder) {
    return singleCommandOf(builder.buildPipeline(job(request, videoEncoder)));
  }

  private static List<String> singleCommandOf(FfmpegPipeline pipeline) {
    return assertThat(pipeline)
        .asInstanceOf(InstanceOfAssertFactories.type(FfmpegPipeline.SingleProcess.class))
        .actual()
        .command();
  }

  private static TranscodeJob job(TranscodeRequest request, String videoEncoder) {
    return TranscodeJob.builder().request(request).videoEncoder(videoEncoder).build();
  }

  private static TranscodeRequest.TranscodeRequestBuilder request(TranscodeMode mode) {
    return request(decision(mode).build());
  }

  private static TranscodeRequest.TranscodeRequestBuilder request(TranscodeDecision decision) {
    return TranscodeRequest.builder()
        .sessionId(UUID.randomUUID())
        .sourcePath(Path.of("/media/movie.mkv"))
        .targetSegmentDuration(6)
        .outputFrameRate(Optional.of(new OutputFrameRate(24_000, 1001)))
        .mediaSegmentCount(11)
        .transcodeDecision(decision)
        .encoderPreset(EncoderPreset.FASTER)
        .width(1920)
        .height(1080)
        .bitrate(5_000_000L);
  }

  private static TranscodeDecision.TranscodeDecisionBuilder decision(TranscodeMode mode) {
    return TranscodeDecision.builder()
        .transcodeMode(mode)
        .videoCodecFamily("h264")
        .videoDecision(VideoDecisionFixtures.forMode(mode))
        .audioDecision(audio(mode).build())
        .subtitleDecision(SubtitleDecisions.EXCLUDED);
  }

  private static AudioDecision.AudioDecisionBuilder audio(TranscodeMode mode) {
    return switch (mode) {
      case REMUX, VIDEO_TRANSCODE -> copiedAudioBuilder("aac");
      case AUDIO_TRANSCODE, FULL_TRANSCODE ->
          AudioDecision.builder()
              .mode(AudioMode.TRANSCODE)
              .codec("aac")
              .channels(2)
              .bitrate(128_000L);
    };
  }

  private static AudioDecision copiedAudio(String codec) {
    return copiedAudioBuilder(codec).build();
  }

  private static AudioDecision.AudioDecisionBuilder copiedAudioBuilder(String codec) {
    return AudioDecision.builder().mode(AudioMode.COPY).codec(codec).channels(2).bitrate(0L);
  }

  // FFmpeg applies the last -b:a it reads, so a command must carry exactly one.
  private static String audioBitrate(List<String> cmd) {
    assertThat(cmd).as("the command's -b:a options").containsOnlyOnce("-b:a");
    return cmd.get(cmd.indexOf("-b:a") + 1);
  }

  @Test
  @DisplayName("Should use copy codecs when mode is remux")
  void shouldUseCopyCodecsWhenModeIsRemux() {
    var cmd = command(request(TranscodeMode.REMUX).build(), "copy");

    assertThat(cmd)
        .isNotEmpty()
        .containsSubsequence("-c:v", "copy")
        .containsSubsequence("-c:a", "copy")
        .doesNotContain("-vf")
        .doesNotContain("-b:v", "-maxrate", "-bufsize");
  }

  @ParameterizedTest(name = "{0} is {1}")
  @MethodSource("presetNames")
  @DisplayName("Should pass the preset name when the encoder is libx264")
  void shouldPassPresetNameWhenEncoderIsLibx264(EncoderPreset preset, String presetName) {
    var request = request(TranscodeMode.FULL_TRANSCODE).encoderPreset(preset).build();

    var cmd = command(request, "libx264");

    assertThat(cmd)
        .containsSequence("-c:v", "libx264", "-preset", presetName)
        .containsOnlyOnce("-preset");
  }

  @ParameterizedTest(name = "{0} is {1}")
  @MethodSource("presetNames")
  @DisplayName("Should pass the preset name when the encoder is libx265")
  void shouldPassPresetNameWhenEncoderIsLibx265(EncoderPreset preset, String presetName) {
    var request = request(TranscodeMode.FULL_TRANSCODE).encoderPreset(preset).build();

    var cmd = command(request, "libx265");

    assertThat(cmd)
        .containsSequence("-c:v", "libx265", "-preset", presetName)
        .containsOnlyOnce("-preset");
  }

  @ParameterizedTest(name = "{0} is preset {1}")
  @CsvSource({
    "VERYSLOW, 5",
    "SLOWER, 6",
    "SLOW, 7",
    "MEDIUM, 8",
    "FAST, 9",
    "FASTER, 10",
    "VERYFAST, 11",
    "SUPERFAST, 12"
  })
  @DisplayName("Should pass the scale number when the encoder is libsvtav1")
  void shouldPassScaleNumberWhenEncoderIsLibsvtav1(EncoderPreset preset, String svtAv1Preset) {
    var request = request(TranscodeMode.FULL_TRANSCODE).encoderPreset(preset).build();

    var cmd = command(request, "libsvtav1");

    assertThat(cmd)
        .containsSequence("-c:v", "libsvtav1", "-preset", svtAv1Preset)
        .containsOnlyOnce("-preset");
  }

  // Automatic's `faster` is p4, NVENC's own default; p1 is left out (ADR 0044's NVENC rows).
  @ParameterizedTest(name = "{1} at {0} is {2}")
  @CsvSource({
    "VERYSLOW, h264_nvenc, p7",
    "SLOWER, h264_nvenc, p7",
    "SLOW, h264_nvenc, p7",
    "MEDIUM, h264_nvenc, p6",
    "FAST, h264_nvenc, p5",
    "FASTER, h264_nvenc, p4",
    "VERYFAST, h264_nvenc, p3",
    "SUPERFAST, h264_nvenc, p2",
    "VERYSLOW, hevc_nvenc, p7",
    "SLOWER, hevc_nvenc, p7",
    "SLOW, hevc_nvenc, p7",
    "MEDIUM, hevc_nvenc, p6",
    "FAST, hevc_nvenc, p5",
    "FASTER, hevc_nvenc, p4",
    "VERYFAST, hevc_nvenc, p3",
    "SUPERFAST, hevc_nvenc, p2"
  })
  @DisplayName(
      "Should pass the scale's NVENC preset when the encoder is a keyframe-verified NVENC encoder")
  void shouldPassTheScalesNvencPresetWhenTheEncoderIsAKeyframeVerifiedNvencEncoder(
      EncoderPreset preset, String encoder, String nvencPreset) {
    var request = request(TranscodeMode.FULL_TRANSCODE).encoderPreset(preset).build();

    var cmd = command(request, encoder);

    assertThat(cmd)
        .containsSequence("-c:v", encoder, "-preset", nvencPreset)
        .containsOnlyOnce("-preset");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "av1_nvenc",
        "h264_qsv",
        "hevc_qsv",
        "av1_qsv",
        "h264_amf",
        "hevc_amf",
        "av1_amf",
        "h264_rkmpp",
        "hevc_rkmpp",
        "h264_videotoolbox",
        "hevc_videotoolbox",
        "h264_vaapi"
      })
  @DisplayName("Should pass no preset when the hardware encoder has no column in the preset scale")
  void shouldPassNoPresetWhenTheHardwareEncoderHasNoColumnInThePresetScale(String hardwareEncoder) {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), hardwareEncoder);

    assertThat(cmd).contains(hardwareEncoder).doesNotContain("-preset");
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"REMUX", "AUDIO_TRANSCODE"})
  @DisplayName("Should pass no preset when the job copies the video")
  void shouldPassNoPresetWhenJobCopiesTheVideo(TranscodeMode mode) {
    var cmd = command(request(mode).build(), "copy");

    assertThat(cmd).containsSequence("-c:v", "copy").doesNotContain("-preset");
  }

  // libx264 and libx265 take the scale's own names.
  static Stream<Arguments> presetNames() {
    return Stream.of(
        Arguments.of(EncoderPreset.SUPERFAST, "superfast"),
        Arguments.of(EncoderPreset.VERYFAST, "veryfast"),
        Arguments.of(EncoderPreset.FASTER, "faster"),
        Arguments.of(EncoderPreset.FAST, "fast"),
        Arguments.of(EncoderPreset.MEDIUM, "medium"),
        Arguments.of(EncoderPreset.SLOW, "slow"),
        Arguments.of(EncoderPreset.SLOWER, "slower"),
        Arguments.of(EncoderPreset.VERYSLOW, "veryslow"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("fullTranscodeExpectedFlags")
  @DisplayName("Should include expected flags when mode is full transcode")
  void shouldIncludeExpectedFlagsWhenModeIsFullTranscode(String scenario, String... expectedFlags) {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), "libx264");

    assertThat(cmd).contains(expectedFlags);
  }

  static Stream<Arguments> fullTranscodeExpectedFlags() {
    return Stream.of(
        Arguments.of(
            "scale filter",
            new String[] {
              "-vf", "scale=-2:1080" + BT709_LIMITED_SCALE_OPTIONS + ",format=yuv420p" + FRAME_GRID
            }),
        Arguments.of("forced IDR", new String[] {"-forced-idr", "1"}),
        Arguments.of("audio downmix to stereo", new String[] {"-ac", "2"}));
  }

  @Test
  @DisplayName("Should include bitrate control when mode is full transcode")
  void shouldIncludeBitrateControlWhenModeIsFullTranscode() {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), "libx264");

    assertThat(cmd)
        .contains("-b:v", "5000000")
        .contains("-maxrate", "5000000")
        .contains("-bufsize", "10000000");
  }

  @Test
  @DisplayName("Should use variant dimensions when variant differs from source")
  void shouldUseVariantDimensionsWhenVariantDiffersFromSource() {
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .width(1280)
                .height(720)
                .bitrate(3_000_000L)
                .build(),
            "libx264");

    assertThat(cmd)
        .contains(
            "-vf", "scale=-2:720" + BT709_LIMITED_SCALE_OPTIONS + ",format=yuv420p" + FRAME_GRID)
        .contains("-b:v", "3000000")
        .contains("-bufsize", "6000000");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "libx264",
        "libx265",
        "libsvtav1",
        "h264_nvenc",
        "hevc_nvenc",
        "av1_nvenc",
        "h264_amf",
        "hevc_amf",
        "av1_amf",
        "h264_rkmpp",
        "hevc_rkmpp",
        "unlisted_encoder"
      })
  @DisplayName(
      "Should end the video filter chain in 8-bit yuv420p when any encoder other than QSV or VAAPI"
          + " runs")
  void shouldEndTheVideoFilterChainInEightBitYuv420pWhenAnyEncoderOtherThanQsvOrVaapiRuns(
      String encoder) {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).height(720).build(), encoder);

    assertThat(videoFilter(cmd))
        .isEqualTo("scale=-2:720" + BT709_LIMITED_SCALE_OPTIONS + ",format=yuv420p" + FRAME_GRID);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {"h264_qsv", "hevc_qsv", "av1_qsv", "h264_vaapi", "hevc_vaapi", "av1_vaapi"})
  @DisplayName("Should end the video filter chain in nv12 when a QSV or VAAPI encoder runs")
  void shouldEndTheVideoFilterChainInNv12WhenAQsvOrVaapiEncoderRuns(String encoder) {
    var cmd = command(request(TranscodeMode.VIDEO_TRANSCODE).height(720).build(), encoder);

    assertThat(videoFilter(cmd))
        .isEqualTo("scale=-2:720" + BT709_LIMITED_SCALE_OPTIONS + ",format=nv12" + FRAME_GRID);
  }

  @ParameterizedTest(name = "{0}/{1} fps, {2}")
  @CsvSource({
    "24, 1, FULL_TRANSCODE",
    "24000, 1001, VIDEO_TRANSCODE",
    "30000, 1001, FULL_TRANSCODE",
    "60, 1, VIDEO_TRANSCODE"
  })
  @DisplayName(
      "Should place the pictures on the output frame rate's grid by their presentation times and"
          + " keep the last one when an attempt encodes video")
  void shouldPlaceThePicturesOnTheOutputFrameRatesGridWhenAnAttemptEncodesVideo(
      long numerator, long denominator, TranscodeMode mode) {
    var cmd =
        command(
            request(mode)
                .outputFrameRate(Optional.of(new OutputFrameRate(numerator, denominator)))
                .build(),
            "libx264");

    assertThat(videoFilter(cmd))
        .endsWith(",format=yuv420p,fps=" + numerator + "/" + denominator + ":eof_action=pass");
  }

  @ParameterizedTest(name = "{0} to {1}, {2}")
  @MethodSource("toneMappedConversions")
  @DisplayName(
      "Should tone map to BT.709 limited planar video when an HDR source requests SDR output")
  void shouldToneMapToBt709LimitedPlanarVideoWhenAnHdrSourceRequestsSdrOutput(
      CompatibleBase source, CompatibleBase output, String encoder) {
    var encode =
        softwareEncode(encoder)
            .sourceDynamicRange(dynamicRange(source))
            .outputDynamicRange(dynamicRange(output));

    var cmd = command(request(encoding(encode)).height(720).build(), encoder);

    assertThat(videoFilter(cmd))
        .isEqualTo(
            "scale=-2:720,tonemapx=tonemap=mobius:peak=100:desat=0:t=bt709:m=bt709:p=bt709:r=tv:"
                + "format=yuv420p,sidedata=mode=delete:type=AMBIENT_VIEWING_ENVIRONMENT"
                + FRAME_GRID);
  }

  private static Stream<Arguments> toneMappedConversions() {
    return Stream.of(CompatibleBase.PQ, CompatibleBase.HLG)
        .flatMap(source -> softwareEncodersFor(source, CompatibleBase.SDR));
  }

  // The scale filter refuses a frame whose matrix swscale cannot read, such as the IPT-C2 matrix
  // that a profile 5 stream can name. Such a picture shows correctly only through its RPU (ADR
  // 0013), whatever matrix the stream names, so every frame reaches the scale filter naming none.
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"libx264", "libx265", "libsvtav1"})
  @DisplayName(
      "Should describe each frame as naming no matrix before scaling and tone mapping when a source"
          + " without a compatible base requests SDR output")
  void
      shouldDescribeEachFrameAsNamingNoMatrixBeforeScalingAndToneMappingWhenASourceWithoutACompatibleBaseRequestsSdrOutput(
          String encoder) {
    var encode =
        softwareEncode(encoder)
            .sourceDynamicRange(dynamicRange(CompatibleBase.NONE))
            .outputDynamicRange(dynamicRange(CompatibleBase.SDR));

    var cmd = command(request(encoding(encode)).height(720).build(), encoder);

    assertThat(videoFilter(cmd))
        .isEqualTo("setparams=colorspace=unknown,scale=-2:720," + TONE_MAPPED_TO_SDR + FRAME_GRID);
  }

  @Test
  @DisplayName(
      "Should tone map into planar 10-bit video when an HDR source requests 10-bit SDR output")
  void shouldToneMapIntoPlanar10BitVideoWhenAnHdrSourceRequests10BitSdrOutput() {
    var encode =
        hevcEncode()
            .codecProfile(VideoCodecProfile.HEVC_MAIN_10)
            .codecString("hvc1.2.4.L123.90")
            .outputPictureFormat(new PictureFormat(10, ChromaSubsampling.CHROMA_420))
            .sourceDynamicRange(dynamicRange(CompatibleBase.PQ))
            .outputDynamicRange(dynamicRange(CompatibleBase.SDR));

    var cmd = command(request(encoding(encode)).height(720).build(), "libx265");

    assertThat(videoFilter(cmd))
        .isEqualTo(
            "scale=-2:720,tonemapx=tonemap=mobius:peak=100:desat=0:t=bt709:m=bt709:p=bt709:r=tv:"
                + "format=yuv420p10le,sidedata=mode=delete:type=AMBIENT_VIEWING_ENVIRONMENT"
                + FRAME_GRID);
  }

  @ParameterizedTest(name = "{0} to {1}, {2}")
  @MethodSource("conversionsWithoutToneMapping")
  @DisplayName("Should omit tone mapping when the source needs none")
  void shouldOmitToneMappingWhenTheSourceNeedsNone(
      CompatibleBase source, CompatibleBase output, String encoder) {
    var encode =
        softwareEncode(encoder)
            .sourceDynamicRange(dynamicRange(source))
            .outputDynamicRange(dynamicRange(output));

    var cmd = command(request(encoding(encode)).height(720).build(), encoder);

    assertThat(videoFilter(cmd))
        .isEqualTo("scale=-2:720" + BT709_LIMITED_SCALE_OPTIONS + ",format=yuv420p" + FRAME_GRID);
  }

  private static Stream<Arguments> conversionsWithoutToneMapping() {
    return Stream.of(CompatibleBase.SDR, CompatibleBase.UNSPECIFIED)
        .flatMap(source -> softwareEncodersFor(source, CompatibleBase.SDR));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"h264_nvenc", "hevc_nvenc"})
  @DisplayName(
      "Should decode and scale an SDR source on the CPU into 8-bit 4:2:0 frames when an NVENC"
          + " encoder encodes")
  void shouldDecodeAndScaleAnSdrSourceOnTheCpuInto8Bit420FramesWhenAnNvencEncoderEncodes(
      String encoder) {
    var encode =
        nvencEncode(encoder)
            .sourceDynamicRange(dynamicRange(CompatibleBase.SDR))
            .outputDynamicRange(dynamicRange(CompatibleBase.SDR));

    var cmd = command(request(encoding(encode)).height(720).build(), encoder);

    assertThat(cmd).isNotEmpty().noneMatch(FfmpegCommandBuilderTest::movesFramesToTheGpu);
    assertThat(videoFilter(cmd))
        .isEqualTo("scale=-2:720" + BT709_LIMITED_SCALE_OPTIONS + ",format=yuv420p" + FRAME_GRID);
  }

  @ParameterizedTest(name = "{1} from {0}")
  @MethodSource("nvencToneMappedConversions")
  @DisplayName(
      "Should decode, scale and tone map an HDR source on the CPU into 8-bit 4:2:0 SDR frames when"
          + " an NVENC encoder encodes")
  void shouldDecodeScaleAndToneMapAnHdrSourceOnTheCpuInto8Bit420SdrFramesWhenAnNvencEncoderEncodes(
      CompatibleBase source, String encoder) {
    var encode =
        nvencEncode(encoder)
            .sourceDynamicRange(dynamicRange(source))
            .outputDynamicRange(dynamicRange(CompatibleBase.SDR));

    var cmd = command(request(encoding(encode)).height(720).build(), encoder);

    assertThat(cmd).isNotEmpty().noneMatch(FfmpegCommandBuilderTest::movesFramesToTheGpu);
    assertThat(videoFilter(cmd))
        .isEqualTo(
            "scale=-2:720,tonemapx=tonemap=mobius:peak=100:desat=0:t=bt709:m=bt709:p=bt709:r=tv:"
                + "format=yuv420p,sidedata=mode=delete:type=AMBIENT_VIEWING_ENVIRONMENT"
                + FRAME_GRID);
  }

  private static Stream<Arguments> nvencToneMappedConversions() {
    return Stream.of(CompatibleBase.PQ, CompatibleBase.HLG)
        .flatMap(
            source ->
                Stream.of("h264_nvenc", "hevc_nvenc")
                    .map(encoder -> Arguments.of(source, encoder)));
  }

  private static VideoDecision.Encode.EncodeBuilder nvencEncode(String encoder) {
    return switch (encoder) {
      case "h264_nvenc" -> VideoDecisionFixtures.encodeBuilder();
      case "hevc_nvenc" -> hevcEncode();
      default -> throw new AssertionError("No NVENC encode for " + encoder);
    };
  }

  // A GPU decode, a GPU device for filters, or a filter that uploads frames or runs on CUDA.
  private static boolean movesFramesToTheGpu(String argument) {
    return argument.startsWith("-hwaccel")
        || argument.equals("-init_hw_device")
        || argument.equals("-filter_hw_device")
        || argument.contains("hwupload")
        || argument.contains("cuda");
  }

  private static Stream<Arguments> softwareEncodersFor(
      CompatibleBase source, CompatibleBase output) {
    return Stream.of("libx264", "libx265", "libsvtav1")
        .map(encoder -> Arguments.of(source, output, encoder));
  }

  private static VideoDynamicRange dynamicRange(CompatibleBase compatibleBase) {
    return new VideoDynamicRange(
        compatibleBase,
        VideoDynamicRange.Presence.ABSENT,
        new VideoDynamicRange.DolbyVision.Absent());
  }

  private static VideoDecision.Encode.EncodeBuilder softwareEncode(String encoder) {
    return switch (encoder) {
      case "libx264" -> VideoDecisionFixtures.encodeBuilder();
      case "libx265" -> hevcEncode();
      case "libsvtav1" ->
          VideoDecisionFixtures.encodeBuilder()
              .codecProfile(VideoCodecProfile.AV1_MAIN)
              .tier(Optional.of(VideoCodecTier.MAIN))
              .level(41)
              .codecString("av01.0.09M.08");
      default -> throw new AssertionError("No software encode for " + encoder);
    };
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"REMUX", "AUDIO_TRANSCODE"})
  @DisplayName("Should leave the copied video without a pixel format when video is copied")
  void shouldLeaveTheCopiedVideoWithoutAPixelFormatWhenVideoIsCopied(TranscodeMode mode) {
    var cmd = command(request(mode).build(), "copy");

    assertThat(cmd)
        .containsSequence("-c:v", "copy")
        .doesNotContain("-vf", "-pix_fmt")
        .noneMatch(
            argument ->
                argument.contains("format=")
                    || argument.contains("tonemap")
                    || argument.contains("sidedata"));
  }

  @Test
  @DisplayName("Should force the High profile and the level when libx264 encodes")
  void shouldForceTheHighProfileAndTheLevelWhenLibx264Encodes() {
    var encode = VideoDecisionFixtures.encodeBuilder().level(42).codecString("avc1.64002A");

    var cmd = command(request(encoding(encode)).build(), "libx264");

    assertThat(cmd).containsSequence("-profile:v", "high", "-level:v", "42");
  }

  @ParameterizedTest(name = "{0} tier")
  @CsvSource({
    "MAIN, no-scenecut=1:no-open-gop=1:level-idc=41:high-tier=0",
    "HIGH, no-scenecut=1:no-open-gop=1:level-idc=41:high-tier=1"
  })
  @DisplayName("Should force the Main profile, the level and the tier when libx265 encodes")
  void shouldForceTheMainProfileTheLevelAndTheTierWhenLibx265Encodes(
      VideoCodecTier tier, String parameters) {
    var encode = hevcEncode().tier(Optional.of(tier));

    var cmd = command(request(encoding(encode)).build(), "libx265");

    assertThat(cmd)
        .containsSequence("-profile:v", "main")
        .containsSequence("-x265-params", parameters);
  }

  @Test
  @DisplayName("Should pass every libx265 parameter in one -x265-params value when libx265 encodes")
  void shouldPassEveryLibx265ParameterInOneX265ParamsValueWhenLibx265Encodes() {
    var encode = hevcEncode().tier(Optional.of(VideoCodecTier.MAIN));

    var cmd = command(request(encoding(encode)).build(), "libx265");

    assertThat(cmd).containsOnlyOnce("-x265-params");
    assertThat(cmd.get(cmd.indexOf("-x265-params") + 1).split(":"))
        .contains("no-scenecut=1", "no-open-gop=1", "level-idc=41", "high-tier=0");
  }

  @Test
  @DisplayName("Should force only the level when libx265 encodes without a tier")
  void shouldForceOnlyTheLevelWhenLibx265EncodesWithoutATier() {
    var cmd = command(request(encoding(hevcEncode())).build(), "libx265");

    assertThat(cmd).containsSequence("-x265-params", "no-scenecut=1:no-open-gop=1:level-idc=41");
  }

  @Test
  @DisplayName("Should force the level when libsvtav1 encodes")
  void shouldForceTheLevelWhenLibsvtav1Encodes() {
    var encode =
        VideoDecision.Encode.builder()
            .sourceCodecFamily(Optional.empty())
            .sourceDynamicRange(VideoDynamicRange.unspecified())
            .outputDynamicRange(VideoDynamicRange.sdr())
            .codecProfile(VideoCodecProfile.AV1_MAIN)
            .tier(Optional.of(VideoCodecTier.MAIN))
            .level(41)
            .codecString("av01.0.09M.08");

    var cmd = command(request(encoding(encode)).build(), "libsvtav1");

    assertThat(cmd).containsSequence("-level:v", "41").doesNotContain("-profile:v");
  }

  @ParameterizedTest(name = "level {0}")
  @CsvSource({"10, 1.0", "31, 3.1", "40, 4.0", "52, 5.2"})
  @DisplayName("Should force the High profile and the level by name when h264_nvenc encodes")
  void shouldForceTheHighProfileAndTheLevelByNameWhenH264NvencEncodes(int level, String name) {
    var encode = VideoDecisionFixtures.encodeBuilder().level(level);

    var cmd = command(request(encoding(encode)).build(), "h264_nvenc");

    assertThat(cmd)
        .containsSequence("-c:v", "h264_nvenc")
        .containsSequence("-profile:v", "high", "-level:v", name)
        .doesNotContain("-tier:v", "-x265-params");
  }

  @ParameterizedTest(name = "{0} tier")
  @CsvSource({"MAIN, main", "HIGH, high"})
  @DisplayName("Should force the Main profile, the level and the tier when hevc_nvenc encodes")
  void shouldForceTheMainProfileTheLevelAndTheTierWhenHevcNvencEncodes(
      VideoCodecTier tier, String tierName) {
    var encode = hevcEncode().tier(Optional.of(tier));

    var cmd = command(request(encoding(encode)).build(), "hevc_nvenc");

    assertThat(cmd)
        .containsSequence("-c:v", "hevc_nvenc")
        .containsSequence("-profile:v", "main", "-level:v", "4.1", "-tier:v", tierName)
        .doesNotContain("-x265-params");
  }

  @Test
  @DisplayName("Should force no tier when hevc_nvenc encodes without one")
  void shouldForceNoTierWhenHevcNvencEncodesWithoutOne() {
    var cmd = command(request(encoding(hevcEncode())).build(), "hevc_nvenc");

    assertThat(cmd)
        .containsSequence("-profile:v", "main", "-level:v", "4.1")
        .doesNotContain("-tier:v");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"h264_nvenc", "hevc_nvenc"})
  @DisplayName(
      "Should pass three B-frames and a 20-frame lookahead when an H.264 or HEVC NVENC encoder"
          + " encodes")
  void shouldPassThreeBFramesAndA20FrameLookaheadWhenAnH264OrHevcNvencEncoderEncodes(
      String encoder) {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), encoder);

    assertThat(cmd).containsSequence("-bf", "3", "-rc-lookahead", "20");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"libx264", "libx265", "libsvtav1", "av1_nvenc", "hevc_qsv"})
  @DisplayName("Should leave B-frames and lookahead to the encoder when the encoder is not NVENC")
  void shouldLeaveBFramesAndLookaheadToTheEncoderWhenTheEncoderIsNotNvenc(String encoder) {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), encoder);

    assertThat(cmd).isNotEmpty().doesNotContain("-bf", "-rc-lookahead");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"av1_nvenc", "h264_videotoolbox", "h264_qsv", "h264_vaapi"})
  @DisplayName(
      "Should leave the codec profile and level to the encoder when a hardware encoder the worker"
          + " cannot force runs")
  void shouldLeaveTheCodecProfileAndLevelToTheEncoderWhenAHardwareEncoderTheWorkerCannotForceRuns(
      String encoder) {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), encoder);

    assertThat(cmd)
        .containsSequence("-c:v", encoder)
        .doesNotContain("-profile:v", "-level:v", "-tier:v", "-x265-params");
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"REMUX", "AUDIO_TRANSCODE"})
  @DisplayName("Should force no codec profile or level when video is copied")
  void shouldForceNoCodecProfileOrLevelWhenVideoIsCopied(TranscodeMode mode) {
    var cmd = command(request(mode).build(), "copy");

    assertThat(cmd)
        .containsSequence("-c:v", "copy")
        .doesNotContain("-profile:v", "-level:v", "-x265-params");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"libx264", "libx265", "libsvtav1"})
  @DisplayName(
      "Should force no codec profile or level when an encoding request's video decision is a"
          + " stream copy")
  void shouldForceNoCodecProfileOrLevelWhenAnEncodingRequestsVideoDecisionIsAStreamCopy(
      String encoder) {
    var copy = VideoDecisionFixtures.copyOf("avc1.64000A");
    var request =
        request(decision(TranscodeMode.FULL_TRANSCODE).videoDecision(copy).build()).build();

    var cmd = command(request, encoder);

    assertThat(cmd)
        .containsSequence("-c:v", encoder)
        .doesNotContain("-profile:v", "-level:v")
        .noneMatch(argument -> argument.contains("level-idc") || argument.contains("high-tier"));
  }

  @ParameterizedTest(name = "{0} forces: {1}")
  @CsvSource({
    "libx264, true",
    "libx265, true",
    "libsvtav1, true",
    "h264_nvenc, true",
    "hevc_nvenc, true",
    "av1_nvenc, false",
    "hevc_qsv, false",
    "av1_vaapi, false",
    "h264_videotoolbox, false"
  })
  @DisplayName(
      "Should force the job's codec profile and level only on the software encoders and the H.264"
          + " and HEVC NVENC encoders")
  void
      shouldForceTheJobsCodecProfileAndLevelOnlyOnTheSoftwareEncodersAndTheH264AndHevcNvencEncoders(
          String encoder, boolean forces) {
    assertThat(FfmpegCommandBuilder.forcesCodecProfile(encoder)).isEqualTo(forces);
  }

  private static TranscodeDecision encoding(VideoDecision.Encode.EncodeBuilder encode) {
    return decision(TranscodeMode.FULL_TRANSCODE).videoDecision(encode.build()).build();
  }

  private static VideoDecision.Encode.EncodeBuilder hevcEncode() {
    return VideoDecision.Encode.builder()
        .sourceCodecFamily(Optional.empty())
        .sourceDynamicRange(VideoDynamicRange.unspecified())
        .outputDynamicRange(VideoDynamicRange.sdr())
        .codecProfile(VideoCodecProfile.HEVC_MAIN)
        .tier(Optional.empty())
        .level(41)
        .codecString("hvc1.1.6.L123.90");
  }

  private static String videoFilter(List<String> cmd) {
    assertThat(cmd).as("the command's -vf options").containsOnlyOnce("-vf");
    return cmd.get(cmd.indexOf("-vf") + 1);
  }

  // A held encode that encodes its audio filters the source's video from its first input, and the
  // audio from its second in a filter graph of its own whose output the video's graph takes in.
  private static final Pattern HELD_AUDIO_CHANNELS =
      Pattern.compile(",aformat=[^,\\[]+\\[filtered_held_audio]$");
  // The sample rates FFmpeg's AAC encoder lists.
  private static final String AAC_SAMPLE_RATES =
      "96000|88200|64000|48000|44100|32000|24000|22050|16000|12000|11025|8000|7350";
  private static final String HELD_VIDEO_GRAPH_OUTPUTS =
      "[held_video];[filtered_held_audio]anull[held_audio]";

  private static String heldVideoFilter(List<String> cmd) {
    var video = heldVideoGraph(cmd);
    assertThat(video)
        .as("the held video's input and outputs")
        .startsWith("[0:0]")
        .endsWith(HELD_VIDEO_GRAPH_OUTPUTS);
    return video.substring("[0:0]".length(), video.length() - HELD_VIDEO_GRAPH_OUTPUTS.length());
  }

  // The audio's filters, without the format that keeps the output's channels across the graphs.
  private static String heldAudioFilter(List<String> cmd) {
    var audio = heldAudioGraph(cmd);
    assertThat(audio)
        .as("the held audio's input, channels and output")
        .startsWith("[1:a:0]")
        .containsPattern(HELD_AUDIO_CHANNELS);
    return audio.substring("[1:a:0]".length()).replaceFirst(HELD_AUDIO_CHANNELS.pattern(), "");
  }

  private static String heldAudioGraph(List<String> cmd) {
    return heldFilterGraphs(cmd).getFirst();
  }

  private static String heldVideoGraph(List<String> cmd) {
    return heldFilterGraphs(cmd).getLast();
  }

  private static List<String> heldFilterGraphs(List<String> cmd) {
    assertThat(cmd).as("the held encode's filter options").doesNotContain("-vf", "-af");
    var graphs =
        IntStream.range(0, cmd.size() - 1)
            .filter(index -> cmd.get(index).equals("-filter_complex"))
            .mapToObj(index -> cmd.get(index + 1))
            .toList();
    assertThat(graphs).as("the held encode's filter graphs").hasSize(2);
    return graphs;
  }

  @Test
  @DisplayName("Should not include scale or bitrate when mode is audio transcode")
  void shouldNotIncludeScaleOrBitrateWhenModeIsAudioTranscode() {
    var cmd = command(request(TranscodeMode.AUDIO_TRANSCODE).build(), "copy");

    assertThat(cmd).isNotEmpty().doesNotContain("-vf", "-b:v", "-maxrate", "-bufsize");
  }

  @Test
  @DisplayName("Should use copy video and AAC audio when mode is audio transcode")
  void shouldUseCopyVideoAndAacAudioWhenModeIsAudioTranscode() {
    var cmd = command(request(TranscodeMode.AUDIO_TRANSCODE).build(), "copy");

    assertThat(cmd).containsSubsequence("-c:v", "copy").containsSubsequence("-c:a", "aac");
    assertThat(audioBitrate(cmd)).isEqualTo("128k");
  }

  @Test
  @DisplayName("Should encode H264 video and AAC audio when full transcode targets H264")
  void shouldEncodeH264VideoAndAacAudioWhenFullTranscodeTargetsH264() {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), "libx264");

    assertThat(cmd).containsSubsequence("-c:v", "libx264").containsSubsequence("-c:a", "aac");
    assertThat(audioBitrate(cmd)).isEqualTo("128k");
  }

  @Test
  @DisplayName("Should encode AV1 video when full transcode targets AV1")
  void shouldEncodeAv1VideoWhenFullTranscodeTargetsAv1() {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), "libsvtav1");

    assertThat(cmd).containsSequence("-c:v", "libsvtav1");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copiedSampleEntries")
  @DisplayName(
      "Should run the codec family's Annex B filter and write its playable sample entry when the job"
          + " does not say that the copy keeps every packet's bytes")
  void
      shouldRunTheCodecFamilysAnnexBFilterAndWriteItsPlayableSampleEntryWhenTheJobDoesNotSayThatTheCopyKeepsEveryPacketsBytes(
          CopiedSampleEntry copied) {
    var request =
        request(
                decision(copied.mode())
                    .videoDecision(VideoDecisionFixtures.copyOf(copied.codecString()))
                    .build())
            .build();

    var cmd = command(request, "copy");

    assertThat(cmd)
        .containsSequence(
            "-c:v", "copy", "-bsf:v", copied.annexBFilter(), "-tag:v", copied.playableSampleEntry())
        .containsOnlyOnce("-bsf:v", "-tag:v");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copiedSampleEntries")
  @DisplayName(
      "Should copy the samples without the Annex B filter when the job says that the copy keeps"
          + " every packet's bytes")
  void shouldCopyTheSamplesWithoutTheAnnexBFilterWhenTheJobSaysThatTheCopyKeepsEveryPacketsBytes(
      CopiedSampleEntry copied) {
    var request =
        request(
                decision(copied.mode())
                    .videoDecision(
                        VideoDecisionFixtures.copyKeepingPacketBytesOf(copied.codecString()))
                    .build())
            .build();

    var cmd = command(request, "copy");

    assertThat(cmd)
        .containsSequence(
            "-c:v", "copy", "-tag:v", copied.playableSampleEntry(), "-strict", "unofficial")
        .doesNotContain("-bsf:v");
  }

  static Stream<CopiedSampleEntry> copiedSampleEntries() {
    return Stream.of(
        hevcSource("hvc1").mode(TranscodeMode.REMUX).build(),
        hevcSource("hev1").mode(TranscodeMode.REMUX).build(),
        hevcSource("dvh1").mode(TranscodeMode.AUDIO_TRANSCODE).build(),
        hevcSource("dvhe").mode(TranscodeMode.REMUX).build(),
        h264Source("avc1").mode(TranscodeMode.AUDIO_TRANSCODE).build(),
        h264Source("avc3").mode(TranscodeMode.REMUX).build(),
        h264Source("dva1").mode(TranscodeMode.REMUX).build(),
        h264Source("dvav").mode(TranscodeMode.AUDIO_TRANSCODE).build());
  }

  private static CopiedSampleEntry.CopiedSampleEntryBuilder hevcSource(String sampleEntry) {
    return CopiedSampleEntry.builder()
        .sourceSampleEntry(sampleEntry)
        .annexBFilter("hevc_mp4toannexb")
        .playableSampleEntry("hvc1");
  }

  private static CopiedSampleEntry.CopiedSampleEntryBuilder h264Source(String sampleEntry) {
    return CopiedSampleEntry.builder()
        .sourceSampleEntry(sampleEntry)
        .annexBFilter("h264_mp4toannexb")
        .playableSampleEntry("avc1");
  }

  // A copy of a source whose sample entry is sourceSampleEntry, the Annex B filter of its codec
  // family and the playable sample entry that the copy writes.
  @Builder
  private record CopiedSampleEntry(
      String sourceSampleEntry,
      TranscodeMode mode,
      String annexBFilter,
      String playableSampleEntry) {

    private String codecString() {
      return sourceSampleEntry + ".64001F";
    }

    @Override
    public String toString() {
      return sourceSampleEntry + " source, " + mode;
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesOfNeitherH264NorHevc")
  @DisplayName(
      "Should leave the sample entry to FFmpeg when the copied video is neither H.264 nor HEVC")
  void shouldLeaveTheSampleEntryToFfmpegWhenTheCopiedVideoIsNeitherH264NorHevc(
      VideoDecision.Copy copy) {
    var request = request(decision(TranscodeMode.REMUX).videoDecision(copy).build()).build();

    assertThat(command(request, "copy")).doesNotContain("-tag:v", "-bsf:v");
  }

  static Stream<VideoDecision.Copy> copiesOfNeitherH264NorHevc() {
    return Stream.of(
        VideoDecisionFixtures.copyOf("av01.0.08M.08"),
        VideoDecisionFixtures.copyOf("vp09.00.40.08"),
        VideoDecisionFixtures.copyOf("mp4v.20.9"),
        VideoDecisionFixtures.copyKeepingPacketBytesOf("av01.0.08M.08"));
  }

  @Test
  @DisplayName(
      "Should leave the sample entry to FFmpeg when a copying request's video decision is an"
          + " encode")
  void shouldLeaveTheSampleEntryToFfmpegWhenACopyingRequestsVideoDecisionIsAnEncode() {
    var request =
        request(decision(TranscodeMode.REMUX).videoDecision(hevcEncode().build()).build()).build();

    assertThat(command(request, "copy"))
        .containsSequence("-c:v", "copy", "-strict", "unofficial")
        .doesNotContain("-tag:v", "-bsf:v");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"hvc1.2.4.L63.90", "avc1.64001F", "av01.0.08M.08"})
  @DisplayName(
      "Should let the mp4 muxer keep the Dolby Vision configuration record when the video is"
          + " copied")
  void shouldLetTheMp4MuxerKeepTheDolbyVisionConfigurationRecordWhenTheVideoIsCopied(
      String codecString) {
    var request =
        request(
                decision(TranscodeMode.AUDIO_TRANSCODE)
                    .videoDecision(VideoDecisionFixtures.copyOf(codecString))
                    .build())
            .build();

    assertThat(command(request, "copy")).containsSequence("-strict", "unofficial");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"hvc1.2.4.L63.90", "av01.0.08M.08"})
  @DisplayName(
      "Should keep the mp4 muxer from writing a Dolby Vision configuration record when the copy"
          + " strips Dolby Vision")
  void shouldKeepTheMp4MuxerFromWritingADolbyVisionRecordWhenTheCopyStripsDolbyVision(
      String codecString) {
    var copy =
        VideoDecisionFixtures.copyBuilder()
            .codecString(codecString)
            .bitstreamRewrites(Set.of(BitstreamRewrite.STRIP_DOLBY_VISION))
            .build();
    var request =
        request(decision(TranscodeMode.AUDIO_TRANSCODE).videoDecision(copy).build()).build();

    assertThat(command(request, "copy")).isNotEmpty().doesNotContain("-strict", "unofficial");
  }

  @Test
  @DisplayName(
      "Should let the mp4 muxer keep the Dolby Vision configuration record when the copy strips"
          + " only HDR10+")
  void shouldLetTheMp4MuxerKeepTheDolbyVisionRecordWhenTheCopyStripsOnlyHdr10Plus() {
    var copy =
        VideoDecisionFixtures.copyBuilder()
            .codecString("hvc1.2.4.L63.90")
            .bitstreamRewrites(Set.of(BitstreamRewrite.STRIP_HDR10_PLUS))
            .build();
    var request =
        request(decision(TranscodeMode.AUDIO_TRANSCODE).videoDecision(copy).build()).build();

    assertThat(command(request, "copy")).containsSequence("-strict", "unofficial");
  }

  @ParameterizedTest(name = "{0} writes {1}")
  @CsvSource({
    "libx265, hvc1",
    "hevc_nvenc, hvc1",
    "hevc_qsv, hvc1",
    "hevc_videotoolbox, hvc1",
    "libx264, avc1",
    "h264_vaapi, avc1",
    "h264_videotoolbox, avc1"
  })
  @DisplayName("Should write the codec family's playable sample entry when an encoder runs")
  void shouldWriteTheCodecFamilysPlayableSampleEntryWhenAnEncoderRuns(
      String encoder, String sampleEntry) {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), encoder);

    assertThat(cmd)
        .containsSequence("-c:v", encoder)
        .containsSequence("-tag:v", sampleEntry)
        .containsOnlyOnce("-tag:v")
        .doesNotContain("-bsf:v");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"libsvtav1", "av1_nvenc", "av1_vaapi"})
  @DisplayName("Should leave the sample entry to FFmpeg when an AV1 encoder runs")
  void shouldLeaveTheSampleEntryToFfmpegWhenAnAv1EncoderRuns(String encoder) {
    var cmd = command(request(TranscodeMode.VIDEO_TRANSCODE).build(), encoder);

    assertThat(cmd).isNotEmpty().doesNotContain("-tag:v", "-bsf:v");
  }

  // The mp4 muxer writes a TrueHD track only at experimental compliance. -f_strict sets the muxer's
  // compliance alone, where -strict would also reach the encoders.
  @ParameterizedTest(name = "{0} with {1}")
  @CsvSource({"REMUX, copy", "VIDEO_TRANSCODE, libx264"})
  @DisplayName(
      "Should set the muxer alone to experimental compliance when the job copies a TrueHD track"
          + " into the variant's segments")
  void shouldSetTheMuxerAloneToExperimentalComplianceWhenTheJobCopiesATrueHdTrackIntoTheVariant(
      TranscodeMode mode, String videoEncoder) {
    var request = request(decision(mode).audioDecision(copiedAudio("truehd")).build()).build();

    assertThat(command(request, videoEncoder))
        .containsSequence("-f_strict", "experimental")
        .containsOnlyOnce("-f_strict")
        .doesNotContain("-strict");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"aac", "ac3", "eac3", "dts", "flac", "alac", "opus"})
  @DisplayName(
      "Should write at unofficial compliance and leave the muxer's own compliance unset when the"
          + " job copies a track of a codec other than TrueHD")
  void shouldWriteAtUnofficialComplianceWhenTheJobCopiesATrackOfACodecOtherThanTrueHd(
      String codec) {
    var request =
        request(decision(TranscodeMode.REMUX).audioDecision(copiedAudio(codec)).build()).build();

    assertThat(command(request, "copy"))
        .containsSequence("-strict", "unofficial")
        .containsOnlyOnce("-strict")
        .doesNotContain("-f_strict");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"libx264", "libx265", "libsvtav1", "hevc_nvenc"})
  @DisplayName("Should keep FFmpeg's strict compliance when an encoder runs")
  void shouldKeepFfmpegsStrictComplianceWhenAnEncoderRuns(String encoder) {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), encoder);

    assertThat(cmd).isNotEmpty().doesNotContain("-strict", "unofficial");
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"VIDEO_TRANSCODE", "FULL_TRANSCODE"})
  @DisplayName("Should encode at the probed frame rate when video is transcoded")
  void shouldEncodeAtTheProbedFrameRateWhenVideoIsTranscoded(TranscodeMode mode) {
    var cmd =
        command(
            request(mode).outputFrameRate(Optional.of(new OutputFrameRate(24_000, 1001))).build(),
            "libx264");

    assertThat(cmd)
        .containsSequence("-r:v:0", "24000/1001")
        .noneMatch(argument -> argument.startsWith("-fps_mode"));
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"REMUX", "AUDIO_TRANSCODE"})
  @DisplayName("Should keep the source frame timing when video is copied")
  void shouldKeepTheSourceFrameTimingWhenVideoIsCopied(TranscodeMode mode) {
    var cmd = command(request(mode).build(), "copy");

    assertThat(cmd)
        .doesNotContain("-r:v:0")
        .noneMatch(argument -> argument.startsWith("-fps_mode"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("everyEncoder")
  @DisplayName(
      "Should force an IDR keyframe at every advertised segment boundary when any encoder runs")
  void shouldForceAnIdrKeyframeAtEveryAdvertisedSegmentBoundaryWhenAnyEncoderRuns(String encoder) {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).mediaSegmentCount(4).build(), encoder);

    assertThat(cmd)
        .containsSequence("-forced-idr", "1")
        .containsSequence("-force_key_frames:0", "0,6,12,18")
        .noneMatch(argument -> argument.startsWith("expr:"));
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"VIDEO_TRANSCODE", "FULL_TRANSCODE"})
  @DisplayName(
      "Should force keyframes from the attempt's first segment to the last advertised one when a"
          + " replacement attempt starts mid-stream")
  void
      shouldForceKeyframesFromTheAttemptsFirstSegmentToTheLastAdvertisedOneWhenAReplacementAttemptStartsMidStream(
          TranscodeMode mode) {
    var cmd =
        command(
            request(mode)
                .targetSegmentDuration(4)
                .startSequenceNumber(5)
                .mediaSegmentCount(9)
                .build(),
            "libx264");

    assertThat(cmd).containsSequence("-force_key_frames:0", "20,24,28,32");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("everyEncoder")
  @DisplayName(
      "Should force a keyframe only at each listed segment start when the job carries a segment"
          + " list")
  void shouldForceAKeyframeOnlyAtEachListedSegmentStartWhenTheJobCarriesASegmentList(
      String encoder) {
    var cmd = command(mergedSegmentRequest().build(), encoder);

    assertThat(cmd).containsSequence("-force_key_frames:0", "0,9,18,30");
  }

  @Test
  @DisplayName(
      "Should force keyframes from the attempt's first listed segment when a replacement attempt"
          + " starts at a merged segment")
  void
      shouldForceKeyframesFromTheAttemptsFirstListedSegmentWhenAReplacementStartsAtAMergedSegment() {
    var cmd = command(mergedSegmentRequest().startSequenceNumber(2).build(), "libx264");

    assertThat(cmd).containsSequence("-force_key_frames:0", "18,30");
  }

  // A keyframe at 26 s lies more than a slot and a second before segment 3's start at slot 10, so
  // the audio encoder's input starts the whole frames that fit in one slot before that start.
  @Test
  @DisplayName(
      "Should trim at its first listed segment's start and reach one slot back for its audio when"
          + " an encoded replacement attempt starts at a merged segment")
  void
      shouldTrimAtItsFirstListedSegmentsStartAndReachOneSlotBackWhenAnEncodedReplacementStartsAtAMergedSegment() {
    var cmd =
        command(
            mergedSegmentRequest()
                .startSequenceNumber(3)
                .seekPosition(Optional.of(Duration.ofSeconds(26)))
                .build(),
            "libx264");

    assertThat(cmd)
        .as("segment 3 starts at slot 10, 30 s")
        .containsSequence("-ss", "26", "-noaccurate_seek", "-i")
        .containsSequence("-af", aacStereoFromTheFirstSegment("30", "3"));
    assertThat(videoFilter(cmd)).endsWith(FRAME_GRID + ",trim=start_pts=720");
  }

  // Keyframes 10 s apart on 3 s slots: the segments start at 0 s, 9 s, 18 s and 30 s.
  private static TranscodeRequest.TranscodeRequestBuilder mergedSegmentRequest() {
    return request(TranscodeMode.FULL_TRANSCODE)
        .targetSegmentDuration(3)
        .mediaSegmentCount(4)
        .exactSegmentStarts(Optional.of(new ExactSegmentStarts(List.of(0L, 9L, 18L, 30L), 1, 1)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("everyEncoder")
  @DisplayName(
      "Should force the first output frame at or after each exact start, in the microseconds that"
          + " select it, when the job carries exact segment starts")
  void shouldForceTheFirstOutputFrameAtOrAfterEachExactStartWhenTheJobCarriesExactStarts(
      String encoder) {
    var cmd = command(exactStartRequest().build(), encoder);

    // 6.666... s holds no frame at 24000/1001 fps; the next frame, 160, is at 6.6733333... s.
    assertThat(cmd).containsSequence("-force_key_frames:0", "0,3.54,6.673333,10");
  }

  @Test
  @DisplayName(
      "Should force the output frame on an exact start when that frame's time is not a whole"
          + " number of microseconds")
  void shouldForceTheOutputFrameOnAnExactStartWhenItsTimeIsNotAWholeNumberOfMicroseconds() {
    // Frame 100 at 30000/1001 fps is 3.3366666... s, exactly the MPEG-TS tick 300,300; listing
    // 3.336667 s, the start rounded up, would force frame 101.
    var request =
        exactStartRequest()
            .outputFrameRate(Optional.of(new OutputFrameRate(30_000, 1001)))
            .mediaSegmentCount(2)
            .exactSegmentStarts(
                Optional.of(new ExactSegmentStarts(List.of(0L, 300_300L), 1, 90_000)));

    var cmd = command(request.build(), "libx264");

    assertThat(cmd).containsSequence("-force_key_frames:0", "0,3.336666");
  }

  @Test
  @DisplayName(
      "Should force keyframes from the first output frame at or after its first segment's exact"
          + " start when an encoded replacement attempt starts there")
  void shouldForceKeyframesFromItsFirstSegmentsExactStartWhenAnEncodedReplacementStartsThere() {
    var cmd =
        command(
            exactStartRequest()
                .startSequenceNumber(2)
                .seekPosition(Optional.of(Duration.ofMillis(3_540)))
                .build(),
            "libx264");

    assertThat(cmd)
        .as("segment 2 starts at 6.666... s")
        .containsSubsequence("-ss", "3.54", "-i")
        .containsSequence("-force_key_frames:0", "6.673333,10");
  }

  @Test
  @DisplayName(
      "Should seek a stream copy to its first segment's exact start when it carries no keyframe"
          + " position")
  void shouldSeekAStreamCopyToItsFirstSegmentsExactStartWhenItCarriesNoKeyframePosition() {
    var cmd =
        command(
            exactStartRequest()
                .transcodeDecision(decision(TranscodeMode.REMUX).build())
                .startSequenceNumber(1)
                .build(),
            "libx264");

    assertThat(cmd).containsSubsequence("-ss", "3.54", "-i");
  }

  @Test
  @DisplayName(
      "Should round the GOP down to whole frames in the shortest exact interval when the list ends"
          + " before the last exact start")
  void shouldRoundTheGopDownToWholeFramesInTheShortestExactIntervalWhenTheListEndsBeforeTheLast() {
    var cmd = command(longExactStartRequest().build(), "libx264");

    assertThat(forcedKeyframeTimes(cmd)).hasSizeLessThan(131_072).doesNotEndWith(",67390.698");
    // 48 frames at 24000/1001 fps last 2.002 s, the shortest interval, past the list's end.
    assertThat(cmd).containsSequence("-g:v:0", "48");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"h264_vaapi", "h264_videotoolbox"})
  @DisplayName(
      "Should round the GOP down to whole frames in the shortest exact interval when the encoder is"
          + " not verified")
  void shouldRoundTheGopDownToWholeFramesInTheShortestExactIntervalWhenTheEncoderIsNotVerified(
      String encoder) {
    var request =
        exactStartRequest()
            .mediaSegmentCount(3)
            .exactSegmentStarts(
                Optional.of(new ExactSegmentStarts(List.of(0L, 303_300L, 483_480L), 1, 90_000)));

    var cmd = command(request.build(), encoder);

    assertThat(cmd).containsSequence("-g:v:0", "48");
  }

  // 20,000 exact starts 3.37 s apart, whose list passes the longest argument, with one interval of
  // 2.002 s near the end.
  private static TranscodeRequest.TranscodeRequestBuilder longExactStartRequest() {
    var ticks = new ArrayList<Long>();
    for (var segment = 0L; segment < 20_000; segment++) {
      ticks.add(segment * 303_300);
    }

    ticks.set(19_999, ticks.get(19_998) + 180_180);
    return exactStartRequest()
        .mediaSegmentCount(ticks.size())
        .exactSegmentStarts(Optional.of(new ExactSegmentStarts(ticks, 1, 90_000)));
  }

  // Source keyframes at 3.54 s, 6.666... s and 10 s in an MPEG-TS source's 1/90000 time base.
  private static TranscodeRequest.TranscodeRequestBuilder exactStartRequest() {
    return request(TranscodeMode.FULL_TRANSCODE)
        .targetSegmentDuration(3)
        .mediaSegmentCount(4)
        .exactSegmentStarts(
            Optional.of(
                new ExactSegmentStarts(List.of(0L, 318_600L, 600_000L, 900_000L), 1, 90_000)));
  }

  @Test
  @DisplayName("Should keep every boundary when the list fills the longest argument Linux accepts")
  void shouldKeepEveryBoundaryWhenTheListFillsTheLongestArgumentLinuxAccepts() {
    // 14,997 five-digit and 5,870 six-digit times with their commas: 131,071 bytes, which with the
    // terminating NUL is Linux's limit on one argument, 32 pages of 4 KiB.
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .startSequenceNumber(1670)
                .mediaSegmentCount(22_537)
                .build(),
            "libx264");

    assertThat(forcedKeyframeTimes(cmd))
        .hasSize(131_071)
        .startsWith("10020,10026,")
        .endsWith(",135210,135216");
  }

  @ParameterizedTest(name = "{0} advertised segments")
  @ValueSource(ints = {22_538, Integer.MAX_VALUE})
  @DisplayName(
      "Should end the list at the last boundary that fits when the next would pass the argument"
          + " limit")
  void shouldEndTheListAtTheLastBoundaryThatFitsWhenTheNextWouldPassTheArgumentLimit(
      int mediaSegmentCount) {
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .startSequenceNumber(1670)
                .mediaSegmentCount(mediaSegmentCount)
                .build(),
            "libx264");

    assertThat(forcedKeyframeTimes(cmd)).hasSize(131_071).endsWith(",135210,135216");
  }

  @Test
  @DisplayName(
      "Should end the list short of the limit when the next boundary would make the argument one"
          + " byte too long")
  void shouldEndTheListShortOfTheLimitWhenTheNextBoundaryWouldMakeTheArgumentOneByteTooLong() {
    // From segment 2 the list reaches 131,065 bytes at 128214 s; the next time, ",128220", would
    // make it 131,072 bytes, which with its NUL no longer fits in 32 pages of 4 KiB.
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .startSequenceNumber(2)
                .mediaSegmentCount(Integer.MAX_VALUE)
                .build(),
            "libx264");

    assertThat(forcedKeyframeTimes(cmd))
        .hasSize(131_065)
        .startsWith("12,18,")
        .endsWith(",128208,128214");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"libx264", "libsvtav1", "libx265"})
  @DisplayName(
      "Should round the GOP down to whole frames in a segment period when the list ends before the"
          + " last advertised boundary")
  void shouldRoundTheGopDownToWholeFramesInASegmentPeriodWhenTheListEndsBeforeTheLastBoundary(
      String encoder) {
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .startSequenceNumber(1670)
                .mediaSegmentCount(22_538)
                .build(),
            encoder);

    assertThat(cmd).containsSequence("-g:v:0", "143");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"libx264", "libsvtav1", "libx265"})
  @DisplayName(
      "Should lengthen the GOP one frame past the rounded-up period when the list from the first"
          + " segment fills the longest argument and reaches the last advertised boundary")
  void shouldLengthenTheGopWhenTheListFromTheFirstSegmentReachesTheLastBoundary(String encoder) {
    // 21,370 boundaries from zero at a 6 s period make a list of 131,069 bytes.
    var cmd =
        command(request(TranscodeMode.FULL_TRANSCODE).mediaSegmentCount(21_370).build(), encoder);

    assertThat(cmd).containsSequence("-g:v:0", "145");
  }

  @ParameterizedTest(name = "{0}, {1} advertised segments")
  @CsvSource({
    "libx264, 21370",
    "libx264, 21371",
    "libsvtav1, 21370",
    "libsvtav1, 21371",
    "libx265, 21370",
    "libx265, 21371"
  })
  @DisplayName(
      "Should give a replacement attempt the start attempt's encoder arguments apart from its seek,"
          + " its start trims and its forced keyframes when the list from the first segment does or"
          + " does not fit")
  void shouldGiveAReplacementAttemptTheStartAttemptsEncoderArgumentsWhetherOrNotTheListFits(
      String encoder, int mediaSegmentCount) {
    // libx265 writes its settings, the GOP among them, into the initialization segment.
    var startAttempt =
        command(
            request(TranscodeMode.FULL_TRANSCODE).mediaSegmentCount(mediaSegmentCount).build(),
            encoder);
    var replacementAttempt =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .startSequenceNumber(21_000)
                .mediaSegmentCount(mediaSegmentCount)
                .build(),
            encoder);

    assertThat(withoutTheStartsSeekTrimsAndForcedKeyframes(replacementAttempt))
        .containsExactlyElementsOf(withoutTheStartsSeekTrimsAndForcedKeyframes(startAttempt));
  }

  private static List<String> withoutTheStartsSeekTrimsAndForcedKeyframes(List<String> cmd) {
    var remaining = new ArrayList<>(cmd);
    remaining.remove("-noaccurate_seek");
    for (var option : List.of("-ss", "-af", "-force_key_frames:0")) {
      var index = remaining.indexOf(option);
      if (index >= 0) {
        remaining.subList(index, index + 2).clear();
      }
    }

    var videoFilter = remaining.indexOf("-vf") + 1;
    remaining.set(
        videoFilter, remaining.get(videoFilter).replaceFirst(",trim=start_pts=\\d+$", ""));
    return remaining;
  }

  private static String forcedKeyframeTimes(List<String> cmd) {
    return cmd.get(cmd.indexOf("-force_key_frames:0") + 1);
  }

  @Test
  @DisplayName("Should disable scene-cut keyframes when encoder is libx264")
  void shouldDisableSceneCutKeyframesWhenEncoderIsLibx264() {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), "libx264");

    assertThat(cmd).containsSequence("-sc_threshold:v:0", "0");
  }

  static Stream<String> everyEncoder() {
    return Stream.of(
        "libx264",
        "libx265",
        "libsvtav1",
        "h264_nvenc",
        "hevc_qsv",
        "av1_amf",
        "h264_vaapi",
        "hevc_rkmpp",
        "h264_videotoolbox");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"libx264", "libsvtav1", "libx265", "h264_nvenc", "hevc_nvenc"})
  @DisplayName(
      "Should lengthen the GOP one frame past the rounded-up period when the encoder is verified")
  void shouldLengthenTheGopOneFramePastTheRoundedUpPeriodWhenTheEncoderIsVerified(String encoder) {
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .outputFrameRate(Optional.of(new OutputFrameRate(24_000, 1001)))
                .build(),
            encoder);

    assertThat(cmd).containsSequence("-g:v:0", "145");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "av1_nvenc",
        "hevc_qsv",
        "av1_amf",
        "h264_vaapi",
        "hevc_rkmpp",
        "h264_videotoolbox"
      })
  @DisplayName(
      "Should round the GOP down to whole frames in a segment period when the encoder is not"
          + " verified")
  void shouldRoundTheGopDownToWholeFramesInASegmentPeriodWhenTheEncoderIsNotVerified(
      String encoder) {
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .outputFrameRate(Optional.of(new OutputFrameRate(24_000, 1001)))
                .build(),
            encoder);

    assertThat(cmd).containsSequence("-g:v:0", "143");
  }

  @Test
  @DisplayName(
      "Should lengthen the GOP one frame past the period when the period spans whole frames and the"
          + " encoder is verified")
  void
      shouldLengthenTheGopOneFramePastThePeriodWhenThePeriodSpansWholeFramesAndTheEncoderIsVerified() {
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .outputFrameRate(Optional.of(new OutputFrameRate(25, 1)))
                .build(),
            "libx264");

    assertThat(cmd).containsSequence("-g:v:0", "151");
  }

  @Test
  @DisplayName(
      "Should keep every frame of the period in the GOP when the period spans whole frames and the"
          + " encoder is not verified")
  void
      shouldKeepEveryFrameOfThePeriodInTheGopWhenThePeriodSpansWholeFramesAndTheEncoderIsNotVerified() {
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .outputFrameRate(Optional.of(new OutputFrameRate(25, 1)))
                .build(),
            "h264_vaapi");

    assertThat(cmd).containsSequence("-g:v:0", "150");
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "libsvtav1, 145",
    "h264_nvenc, 145",
    "hevc_qsv, 143",
    "av1_amf, 143",
    "hevc_rkmpp, 143"
  })
  @DisplayName(
      "Should fix the minimum keyframe interval to the GOP when the encoder has a fixed GOP")
  void shouldFixTheMinimumKeyframeIntervalToTheGopWhenTheEncoderHasAFixedGop(
      String encoder, String gopFrames) {
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .outputFrameRate(Optional.of(new OutputFrameRate(24_000, 1001)))
                .build(),
            encoder);

    assertThat(cmd)
        .containsSequence("-g:v:0", gopFrames)
        .containsSequence("-keyint_min:v:0", gopFrames);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"libx264", "libx265", "h264_vaapi", "h264_videotoolbox"})
  @DisplayName(
      "Should leave the minimum keyframe interval to the encoder when the encoder has no fixed GOP")
  void shouldLeaveTheMinimumKeyframeIntervalToTheEncoderWhenTheEncoderHasNoFixedGop(
      String encoder) {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), encoder);

    assertThat(cmd).isNotEmpty().doesNotContain("-keyint_min:v:0");
  }

  @Test
  @DisplayName(
      "Should refuse to build the command when the job still carries a keyframe search time instead"
          + " of the seek position that the search finds")
  void shouldRefuseToBuildTheCommandWhenTheJobStillCarriesAKeyframeSearchTime() {
    var request =
        request(TranscodeMode.FULL_TRANSCODE)
            .startSequenceNumber(5)
            .readFromLastKeyframePresentingAtOrBefore(Optional.of(Duration.ofMillis(29_500)))
            .build();

    var job = job(request, "libx264");

    assertThatThrownBy(() -> builder.buildPipeline(job)).isInstanceOf(IllegalStateException.class);
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"VIDEO_TRANSCODE", "FULL_TRANSCODE"})
  @DisplayName(
      "Should read from the server's keyframe position without FFmpeg's exact seek when an encoded"
          + " replacement attempt carries one")
  void shouldReadFromTheServersKeyframePositionWhenAnEncodedReplacementAttemptCarriesOne(
      TranscodeMode mode) {
    var request =
        request(mode)
            .startSequenceNumber(5)
            .seekPosition(Optional.of(Duration.ofNanos(19_916_666_667L)))
            .build();

    var cmd = command(request, "libx264");

    assertThat(cmd).containsSequence("-ss", "19.916667", "-noaccurate_seek", "-i");
  }

  @Test
  @DisplayName(
      "Should trim the converted pictures at the first segment's start, not at the keyframe, when an"
          + " encoded replacement attempt carries the server's keyframe position")
  void
      shouldTrimTheConvertedPicturesAtTheFirstSegmentsStartWhenAnAttemptCarriesAKeyframePosition() {
    var request =
        request(TranscodeMode.FULL_TRANSCODE)
            .startSequenceNumber(5)
            .seekPosition(Optional.of(Duration.ofNanos(19_916_666_667L)))
            .build();

    var cmd = command(request, "libx264");

    assertThat(videoFilter(cmd))
        .as("frame 720, the first at or after segment 5's start of 30 s at 23.976 fps")
        .endsWith(FRAME_GRID + ",trim=start_pts=720");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("firstFramesOnOrAfterTheFirstSegmentsStart")
  @DisplayName(
      "Should trim the converted pictures at the first frame on or after the first segment's start"
          + " when an encoded replacement attempt decodes from an earlier keyframe")
  void
      shouldTrimTheConvertedPicturesAtTheFirstFrameOnOrAfterTheFirstSegmentsStartWhenAnEncodedReplacementDecodesFromAnEarlierKeyframe(
          FirstFrameCase firstFrameCase) {
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .outputFrameRate(Optional.of(firstFrameCase.frameRate()))
                .startSequenceNumber(firstFrameCase.startSequenceNumber())
                .build(),
            "libx264");

    assertThat(videoFilter(cmd))
        .endsWith(
            ",format=yuv420p,fps="
                + firstFrameCase.frameRate().ffmpegArgument()
                + ":eof_action=pass,trim=start_pts="
                + firstFrameCase.firstFrame());
  }

  // Each first segment starts at a whole second, 6 s apart: 30 s for segment 5, 6 s for segment 1.
  // At a fractional rate the first frame at or after it is the frame count rounded up.
  static Stream<FirstFrameCase> firstFramesOnOrAfterTheFirstSegmentsStart() {
    return Stream.of(
        FirstFrameCase.builder()
            .frameRate(new OutputFrameRate(24, 1))
            .startSequenceNumber(5)
            .firstFrame(720)
            .build(),
        FirstFrameCase.builder()
            .frameRate(new OutputFrameRate(24_000, 1001))
            .startSequenceNumber(5)
            .firstFrame(720)
            .build(),
        FirstFrameCase.builder()
            .frameRate(new OutputFrameRate(30_000, 1001))
            .startSequenceNumber(5)
            .firstFrame(900)
            .build(),
        FirstFrameCase.builder()
            .frameRate(new OutputFrameRate(25, 1))
            .startSequenceNumber(1)
            .firstFrame(150)
            .build(),
        FirstFrameCase.builder()
            .frameRate(new OutputFrameRate(24_000, 1001))
            .startSequenceNumber(1)
            .firstFrame(144)
            .build());
  }

  @Builder
  private record FirstFrameCase(
      OutputFrameRate frameRate, int startSequenceNumber, long firstFrame) {
    @Override
    public String toString() {
      return frameRate.ffmpegArgument() + " fps from segment " + startSequenceNumber;
    }
  }

  // The keyframe at 23 s lies a period and a second before the first segment's start, so the
  // encoder's lead and its whole frames fit together in the 6 s before that start, and an exact
  // seek that discards the audio before its target still leaves the encoder its lead.
  @ParameterizedTest(name = "{0}")
  @MethodSource("audioEncoders")
  @DisplayName(
      "Should start the encoder's input its lead plus the whole frames that fit with it in one"
          + " period before the first segment's start when an encoded replacement attempt that"
          + " reads from a keyframe that far back encodes its audio")
  void shouldStartAnEncodedAudioFrameOnTheFirstSegmentsStartWhenAnEncodedReplacementAttemptSeeks(
      AudioEncoderCase encoder) {
    var cmd = command(encodedAudioFromSegment5(encoder.codec()), "libx264");

    var wholeFrames = "floor(6*SR/(" + encoder.samplesPerFrame() + "))";
    if (!encoder.lead().equals("0")) {
      wholeFrames =
          "max(0,floor((6*SR-(" + encoder.lead() + "))/(" + encoder.samplesPerFrame() + ")))";
    }

    var shift =
        "round(("
            + encoder.lead()
            + "+"
            + wholeFrames
            + "*("
            + encoder.samplesPerFrame()
            + "))/SR/TB)";
    assertThat(cmd)
        .containsSequence(
            "-af",
            encoder.input()
                + "asetpts='PTS+"
                + shift
                + "',atrim=start=30,asetpts='PTS-"
                + shift
                + "'",
            "-c:a",
            encoder.codec());
  }

  // Segment 2 starts at 852,852/90,000 s, 9.4761333... s, between two samples at any common rate.
  // A trim at that time in seconds rounds to the nearest sample, which can fall before the start,
  // so the encoder's first frame would join segment 1. The trim cuts at the next whole second,
  // 10 s, and the shift moves by the samples from the start's first sample, ceil(42,852 × SR /
  // 90,000) past 9 s, up to 10 s, so that the first frame starts on the start's first sample. The
  // attempt reads from the source's start, so its audio reaches back a whole period.
  @Test
  @DisplayName(
      "Should start the encoder's first frame on the first sample at or after the first segment's"
          + " exact start when an encoded attempt from a later segment encodes its audio")
  void shouldStartTheEncodersFirstFrameOnTheFirstSampleAtOrAfterTheFirstSegmentsExactStart() {
    var request =
        request(
                decision(TranscodeMode.FULL_TRANSCODE)
                    .audioDecision(
                        AudioDecision.builder()
                            .mode(AudioMode.TRANSCODE)
                            .codec("aac")
                            .channels(2)
                            .bitrate(128_000L)
                            .build())
                    .build())
            .exactSegmentStarts(
                Optional.of(new ExactSegmentStarts(List.of(0L, 312_312L, 852_852L), 1, 90_000)))
            .mediaSegmentCount(3)
            .startSequenceNumber(2)
            .seekPosition(Optional.of(Duration.ZERO))
            .build();

    var cmd = command(request, "libx264");

    var shift = "round((0+floor(6*SR/(1024))*(1024)+SR-ceil(42852*SR/90000))/SR/TB)";
    assertThat(cmd)
        .containsSequence(
            "-af",
            AAC_STEREO_INPUT
                + "asetpts='PTS+"
                + shift
                + "',atrim=start=10,asetpts='PTS-"
                + shift
                + "'");
  }

  // Each encoder's frame and the lead of its first input sample over its first frame without
  // priming, in samples at its sample rate SR, as the pinned FFmpeg writes them. The input is the
  // stereo conversion each encoder takes; FFmpeg chooses ALAC's. A FLAC frame is the longest FLAC
  // block size that lasts at most 105 ms, as FFmpeg's FLAC encoder chooses it.
  static Stream<AudioEncoderCase> audioEncoders() {
    return Stream.of(
        AudioEncoderCase.builder()
            .codec("aac")
            .input(AAC_STEREO_INPUT)
            .samplesPerFrame("1024")
            .lead("0")
            .build(),
        AudioEncoderCase.builder()
            .codec("ac3")
            .input(
                "aformat=sample_fmts=fltp:sample_rates=48000|44100|32000:channel_layouts=stereo,")
            .samplesPerFrame("1536")
            .lead("1280")
            .build(),
        AudioEncoderCase.builder()
            .codec("eac3")
            .input(
                "aformat=sample_fmts=fltp:sample_rates=48000|44100|32000:channel_layouts=stereo,")
            .samplesPerFrame("1536")
            .lead("1280")
            .build(),
        AudioEncoderCase.builder()
            .codec("opus")
            .input("aformat=sample_fmts=fltp:sample_rates=48000:channel_layouts=stereo,")
            .samplesPerFrame("960")
            .lead("840")
            .build(),
        AudioEncoderCase.builder()
            .codec("libopus")
            .input(
                "aformat=sample_fmts=s16|flt:sample_rates=48000|24000|16000|12000|8000"
                    + ":channel_layouts=stereo,")
            .samplesPerFrame("SR/50")
            .lead("SR*27/2000")
            .build(),
        AudioEncoderCase.builder()
            .codec("alac")
            .input("aformat=sample_fmts=s32p|s16p:channel_layouts=stereo,")
            .samplesPerFrame("4096")
            .lead("0")
            .build(),
        AudioEncoderCase.builder()
            .codec("flac")
            .input("aformat=sample_fmts=s16|s32:channel_layouts=stereo,")
            .samplesPerFrame(
                "if(gte(trunc(SR*105/1000),32768),32768,if(gte(trunc(SR*105/1000),16384),16384,"
                    + "if(gte(trunc(SR*105/1000),8192),8192,if(gte(trunc(SR*105/1000),4608),4608,"
                    + "if(gte(trunc(SR*105/1000),4096),4096,if(gte(trunc(SR*105/1000),2304),2304,"
                    + "if(gte(trunc(SR*105/1000),2048),2048,if(gte(trunc(SR*105/1000),1152),1152,"
                    + "if(gte(trunc(SR*105/1000),1024),1024,if(gte(trunc(SR*105/1000),576),576,"
                    + "if(gte(trunc(SR*105/1000),512),512,if(gte(trunc(SR*105/1000),256),256,"
                    + "192))))))))))))")
            .lead("0")
            .build());
  }

  @Builder
  private record AudioEncoderCase(String codec, String input, String samplesPerFrame, String lead) {
    @Override
    public String toString() {
      return codec;
    }
  }

  @Test
  @DisplayName(
      "Should trim the encoded audio where its reach back from the first segment's start ends when"
          + " an encoded replacement attempt encodes its audio with an encoder whose frames the"
          + " worker does not know")
  void shouldTrimTheEncodedAudioWhereItsReachEndsWhenTheWorkerDoesNotKnowTheAudioEncodersFrames() {
    var cmd = command(encodedAudioFromSegment5("libmp3lame"), "libx264");

    assertThat(cmd).containsSequence("-af", "atrim=start=24", "-c:a", "libmp3lame");
  }

  @Test
  @DisplayName(
      "Should start the encoder's input on the first segment's start less its priming when the"
          + " server's keyframe lies less than a second before that start")
  void shouldStartTheEncodersInputOnTheFirstSegmentsStartWhenTheKeyframeLiesWithinASecond() {
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .startSequenceNumber(5)
                .seekPosition(Optional.of(Duration.ofMillis(29_500)))
                .build(),
            "libx264");

    assertThat(cmd).containsSequence("-af", aacStereoFromTheFirstSegment("30", "0"));
  }

  @Test
  @DisplayName(
      "Should start the encoder's input a second after the server's keyframe position, in whole"
          + " frames before the first segment's start, when an encoded replacement attempt carries"
          + " a position less than a segment period and a second before that start")
  void shouldStartTheEncodersInputASecondAfterTheServersKeyframePositionWhenAnAttemptCarriesIt() {
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .startSequenceNumber(5)
                .seekPosition(Optional.of(Duration.ofSeconds(26)))
                .build(),
            "libx264");

    assertThat(cmd).containsSequence("-af", aacStereoFromTheFirstSegment("30", "3"));
  }

  // ADR 0043 decodes each encoded track from one segment period before the attempt's first
  // segment, so that the audio the attempt discards stays within a period however far back the
  // keyframe lies.
  @Test
  @DisplayName(
      "Should start the encoder's input whole frames within one segment period before the first"
          + " segment's start when the server's keyframe position lies further back")
  void shouldStartTheEncodersInputWithinOneSegmentPeriodWhenTheServersKeyframeLiesFurtherBack() {
    var cmd =
        command(
            request(TranscodeMode.FULL_TRANSCODE)
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ZERO))
                .build(),
            "libx264");

    assertThat(cmd).containsSequence("-af", aacStereoFromTheFirstSegment("60", "6"));
  }

  private static TranscodeRequest encodedAudioFromSegment5(String codec) {
    return request(
            decision(TranscodeMode.FULL_TRANSCODE)
                .audioDecision(
                    AudioDecision.builder()
                        .mode(AudioMode.TRANSCODE)
                        .codec(codec)
                        .channels(2)
                        .bitrate(128_000L)
                        .build())
                .build())
        .startSequenceNumber(5)
        .seekPosition(Optional.of(Duration.ofSeconds(23)))
        .build();
  }

  // The AAC stereo audio of an encoded replacement attempt whose first segment starts at start:
  // the encoder's input starts the whole frames that fit in framesAhead seconds before that start.
  private static String aacStereoFromTheFirstSegment(String start, String framesAhead) {
    var shift = aacShift(framesAhead);
    return AAC_STEREO_INPUT
        + "asetpts='PTS+"
        + shift
        + "',atrim=start="
        + start
        + ",asetpts='PTS-"
        + shift
        + "'";
  }

  // The whole 1,024-sample frames of FFmpeg's AAC encoder that fit in framesAhead seconds, whose
  // first frame is all priming.
  private static String aacShift(String framesAhead) {
    return "round((0+floor(" + framesAhead + "*SR/(1024))*(1024))/SR/TB)";
  }

  @Test
  @DisplayName(
      "Should copy the audio without an audio filter when an encoded replacement attempt copies the"
          + " source's audio")
  void
      shouldCopyTheAudioWithoutAnAudioFilterWhenAnEncodedReplacementAttemptCopiesTheSourcesAudio() {
    var cmd =
        command(request(TranscodeMode.VIDEO_TRANSCODE).startSequenceNumber(5).build(), "libx264");

    assertThat(cmd).doesNotContain("-af").containsSequence("-c:a", "copy");
  }

  // The bitstream filters of an AAC copy that starts at 54 s: the noise filter drops each packet
  // until the first keyframe packet that starts at or after 54 s, and keeps every later packet.
  private static final String AAC_COPY_FROM_54_SECONDS =
      "noise=drop='eq(st(0,ld(0)+gte(pts*tb,54)*key),0)',aac_adtstoasc";

  // ADR 0043 reads each track of an encoded replacement attempt from at most one segment period
  // before its first segment. A filter cannot trim copied packets, so the copy drops the packets
  // before that point, however far back the keyframe that the seek reads lies.
  @ParameterizedTest(name = "keyframe position {0}")
  @MethodSource("keyframePositionsBeforeSegment10")
  @DisplayName(
      "Should copy the audio from the source's only input and drop its packets before one segment"
          + " period before the first segment's start whatever the keyframe position")
  void shouldCopyTheAudioFromTheSourcesOnlyInputAndDropItsPacketsBeforeOnePeriodBack(
      Optional<Duration> keyframePosition) {
    var cmd =
        command(
            request(TranscodeMode.VIDEO_TRANSCODE)
                .startSequenceNumber(10)
                .seekPosition(keyframePosition)
                .build(),
            "libx264");

    assertThat(cmd.stream().filter("-i"::equals)).hasSize(1);
    assertThat(cmd)
        .containsSequence("-map", "0:0", "-map", "0:a:0")
        .containsSequence("-c:a", "copy", "-bsf:a", AAC_COPY_FROM_54_SECONDS, "-b:a", "0")
        .doesNotContain("-isync");
  }

  static Stream<Optional<Duration>> keyframePositionsBeforeSegment10() {
    return Stream.of(
        Optional.empty(),
        Optional.of(Duration.ZERO),
        Optional.of(Duration.ofSeconds(54)),
        Optional.of(Duration.ofSeconds(57)));
  }

  // An attempt that holds the last frame encodes its video from its seek, and the mp4 muxer holds
  // every picture until the audio has a packet, so its audio starts at that seek too. The seek can
  // land on an earlier keyframe, so the copy drops the audio before it.
  @Test
  @DisplayName(
      "Should copy the audio from the source's only input from its seek when an encode that holds"
          + " the last frame seeks after the source's start")
  void shouldCopyTheAudioFromTheSourcesOnlyInputFromItsSeekWhenAHoldingEncodeSeeksAfterTheStart() {
    var decision =
        decision(TranscodeMode.VIDEO_TRANSCODE)
            .videoDecision(
                VideoDecisionFixtures.encodeBuilder().holdsLastFrameToAdvertisedEnd(true).build())
            .build();
    var cmd =
        command(
            request(decision)
                .advertisedEnd(Optional.of(Duration.ofSeconds(66)))
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ofSeconds(54)))
                .build(),
            "libx264");

    assertThat(cmd.stream().filter("-i"::equals)).hasSize(1);
    assertThat(cmd)
        .containsSequence("-map", "0:a:0")
        .containsSequence("-c:a", "copy", "-bsf:a", AAC_COPY_FROM_54_SECONDS, "-b:a", "0")
        .doesNotContain("-isync");
  }

  // An attempt that holds the last frame encodes its video from its seek, and the mp4 muxer holds
  // every picture until the audio has a packet, so its audio starts at that seek too.
  @Test
  @DisplayName(
      "Should copy the audio from the source's only input from the keyframe its seek reads when an"
          + " encode that holds the last frame carries a keyframe position far before its first"
          + " segment")
  void shouldCopyTheAudioFromTheKeyframeItsSeekReadsWhenAHoldingEncodesKeyframeLiesFarBack() {
    var decision =
        decision(TranscodeMode.VIDEO_TRANSCODE)
            .videoDecision(
                VideoDecisionFixtures.encodeBuilder().holdsLastFrameToAdvertisedEnd(true).build())
            .build();
    var cmd =
        command(
            request(decision)
                .advertisedEnd(Optional.of(Duration.ofSeconds(66)))
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ZERO))
                .build(),
            "libx264");

    assertThat(cmd.stream().filter("-i"::equals)).hasSize(1);
    assertThat(cmd)
        .containsSequence("-map", "0:a:0")
        .containsSequence("-c:a", "copy", "-bsf:a", "aac_adtstoasc", "-b:a", "0")
        .doesNotContain("-isync");
  }

  @Test
  @DisplayName(
      "Should start the encoder's input a second after the server's keyframe position when an"
          + " encode that holds the last frame carries a position far before its first segment")
  void shouldStartTheEncodersInputASecondAfterTheKeyframeWhenAHoldingEncodesKeyframeLiesFarBack() {
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .videoDecision(
                VideoDecisionFixtures.encodeBuilder().holdsLastFrameToAdvertisedEnd(true).build())
            .build();
    var cmd =
        command(
            request(decision)
                .advertisedEnd(Optional.of(Duration.ofSeconds(66)))
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ZERO))
                .build(),
            "libx264");

    assertThat(heldAudioFilter(cmd)).isEqualTo(aacStereoFromTheFirstSegment("60", "59"));
  }

  // The encode of a profile 5 copy reads the source's audio from its second input, seeked to the
  // server's keyframe position as the copy is, and drops the packets before one segment period
  // before the first segment.
  @Test
  @DisplayName(
      "Should copy the audio from the source input of the encode and drop its packets before one"
          + " segment period before the first segment's start when a profile 5 replacement's"
          + " keyframe position lies further back")
  void
      shouldCopyTheAudioFromTheSourceInputOfTheEncodeWhenAProfile5ReplacementsKeyframeLiesFarBack() {
    var request =
        request(
                decision(TranscodeMode.VIDEO_TRANSCODE)
                    .videoDecision(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE).build())
                    .build())
            .startSequenceNumber(10)
            .seekPosition(Optional.of(Duration.ofSeconds(30)))
            .build();

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request, "libx264")));

    var encode = pipe.encodeCommand();
    assertThat(encode.stream().filter("-i"::equals)).hasSize(2);
    assertThat(encode)
        .containsSequence(
            "-ss",
            "30",
            "-noaccurate_seek",
            "-i",
            "/media/movie.mkv",
            "-map",
            "0:v:0",
            "-map",
            "1:a:0")
        .containsSequence("-c:a", "copy", "-bsf:a", AAC_COPY_FROM_54_SECONDS, "-b:a", "0")
        .doesNotContain("2:a:0");
  }

  @Test
  @DisplayName(
      "Should seek to its first segment when a stream-copy replacement attempt starts mid-stream")
  void shouldSeekToItsFirstSegmentWhenAStreamCopyReplacementAttemptStartsMidStream() {
    var cmd = command(request(TranscodeMode.REMUX).startSequenceNumber(5).build(), "copy");

    assertThat(cmd).containsSubsequence("-ss", "30", "-i");
  }

  @Test
  @DisplayName(
      "Should seek a stream copy to the server's keyframe position when the job carries one")
  void shouldSeekAStreamCopyToTheServersKeyframePositionWhenTheJobCarriesOne() {
    var request =
        request(TranscodeMode.REMUX)
            .startSequenceNumber(5)
            .seekPosition(Optional.of(Duration.ofSeconds(29, 196_000_000)))
            .build();

    var cmd = command(request, "copy");

    assertThat(cmd).containsSubsequence("-ss", "29.196", "-i");
  }

  // The audio encoder's lead needs samples before the first segment's start, and a copy's own seek
  // reaches no further back than the segment's keyframe. Segment 5 starts at 30 s of 6 s slots.
  @ParameterizedTest(name = "server position {0} ms")
  @CsvSource({", 24", "29196, 23.196"})
  @DisplayName(
      "Should seek one period before the copy's own seek when a stream copy replacement attempt"
          + " encodes its audio")
  void shouldSeekOnePeriodBeforeTheCopysOwnSeekWhenAStreamCopyReplacementEncodesItsAudio(
      Long serverPositionMillis, String expectedSeek) {
    var request =
        request(TranscodeMode.AUDIO_TRANSCODE)
            .startSequenceNumber(5)
            .seekPosition(Optional.ofNullable(serverPositionMillis).map(Duration::ofMillis))
            .build();

    var cmd = command(request, "copy");

    assertThat(cmd).containsSubsequence("-ss", expectedSeek, "-i");
  }

  @Test
  @DisplayName(
      "Should read from the source's start when a stream copy replacement attempt that encodes its"
          + " audio starts less than a period in")
  void shouldReadFromTheSourcesStartWhenACopyReplacementEncodingItsAudioStartsLessThanAPeriodIn() {
    var request =
        request(TranscodeMode.AUDIO_TRANSCODE)
            .startSequenceNumber(1)
            .seekPosition(Optional.of(Duration.ofMillis(5_500)))
            .build();

    var cmd = command(request, "copy");

    assertThat(cmd).isNotEmpty().doesNotContain("-ss");
  }

  @Test
  @DisplayName(
      "Should round a keyframe position up to the next microsecond when the position has a finer"
          + " precision")
  void shouldRoundAKeyframePositionUpToTheNextMicrosecondWhenThePositionHasAFinerPrecision() {
    // 1001/24000 s, the decode time of a 23.976 fps source's second frame, is 41,708.333... µs.
    var request =
        request(TranscodeMode.REMUX)
            .startSequenceNumber(1)
            .seekPosition(Optional.of(Duration.ofNanos(41_708_333)))
            .build();

    var cmd = command(request, "copy");

    assertThat(cmd).containsSubsequence("-ss", "0.041709", "-i");
  }

  @Test
  @DisplayName(
      "Should read from the start when a stream copy's keyframe position is not after the start")
  void shouldReadFromTheStartWhenAStreamCopysKeyframePositionIsNotAfterTheStart() {
    var request =
        request(TranscodeMode.REMUX)
            .startSequenceNumber(0)
            .seekPosition(Optional.of(Duration.ofMillis(-83)))
            .build();

    var cmd = command(request, "copy");

    assertThat(cmd).isNotEmpty().doesNotContain("-ss");
  }

  @Test
  @DisplayName("Should place seek before input when the attempt starts after segment zero")
  void shouldPlaceSeekBeforeInputWhenTheAttemptStartsAfterSegmentZero() {
    var cmd = command(request(TranscodeMode.REMUX).startSequenceNumber(50).build(), "copy");

    int ssIndex = cmd.indexOf("-ss");
    int iIndex = cmd.indexOf("-i");
    assertThat(ssIndex).isGreaterThan(-1);
    assertThat(iIndex).isGreaterThan(ssIndex);
    assertThat(cmd.get(ssIndex + 1)).isEqualTo("300");
  }

  @Test
  @DisplayName("Should not include seek when the attempt starts at segment zero")
  void shouldNotIncludeSeekWhenTheAttemptStartsAtSegmentZero() {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), "libx264");

    assertThat(cmd).isNotEmpty().doesNotContain("-ss");
  }

  @Test
  @DisplayName("Should include common flags when mode is full transcode")
  void shouldIncludeCommonFlagsWhenModeIsFullTranscode() {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), "libx264");

    assertThat(cmd)
        .contains("-map_metadata", "-1")
        .contains("-map_chapters", "-1")
        .contains("-copyts")
        .contains("-avoid_negative_ts", "disabled")
        .contains("-max_muxing_queue_size", "128");
  }

  @ParameterizedTest
  @EnumSource(TranscodeMode.class)
  @DisplayName(
      "Should bound how far the muxer lets one stream run ahead of another at FFmpeg's default when"
          + " building any mode")
  void shouldBoundHowFarTheMuxerLetsOneStreamRunAheadAtFfmpegsDefaultWhenBuildingAnyMode(
      TranscodeMode mode) {
    var cmd = command(request(mode).build(), mode.encodesVideo() ? "libx264" : "copy");

    assertThat(cmd).containsSequence("-max_interleave_delta", "10000000");
  }

  @Test
  @DisplayName("Should start with FFmpeg binary when building command")
  void shouldStartWithFfmpegBinaryWhenBuildingCommand() {
    var cmd = command(request(TranscodeMode.REMUX).build(), "copy");

    assertThat(cmd.getFirst()).isEqualTo("ffmpeg");
  }

  @Test
  @DisplayName("Should not include keyframe args when mode is remux")
  void shouldNotIncludeKeyframeArgsWhenModeIsRemux() {
    var cmd = command(request(TranscodeMode.REMUX).build(), "copy");

    assertThat(cmd)
        .isNotEmpty()
        .noneMatch(s -> s.contains("force_key_frames"))
        .doesNotContain("-g:v:0")
        .doesNotContain("-forced-idr");
  }

  @Test
  @DisplayName("Should write fragmented MP4 to standard output when building command")
  void shouldWriteFragmentedMp4ToStandardOutputWhenBuildingCommand() {
    var cmd = command(request(TranscodeMode.REMUX).build(), "copy");

    assertThat(cmd.subList(0, cmd.indexOf("pipe:1") + 1))
        .containsSequence("-f", "mp4")
        .containsSequence("-movflags", "cmaf+delay_moov+skip_trailer+frag_keyframe+frag_discont")
        .doesNotContain("-min_frag_duration", "-max_delay");
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({"REMUX, copy", "VIDEO_TRANSCODE, libx264"})
  @DisplayName(
      "Should copy the chosen streams' packets, from the keyframe the seek reads, to a framecrc on"
          + " standard error as the second output when building a command that copies the audio")
  void shouldCopyTheChosenStreamsPacketsToAFramecrcOnStandardErrorAsTheSecondOutput(
      TranscodeMode mode, String videoEncoder) {
    var cmd = command(request(mode).startSequenceNumber(5).build(), videoEncoder);

    assertThat(cmd.subList(cmd.indexOf("pipe:1") + 1, cmd.size()))
        .containsExactly(
            "-map",
            "0:0",
            "-map",
            "0:a:0",
            "-c",
            "copy",
            "-copypriorss",
            "1",
            "-map_metadata",
            "-1",
            "-map_chapters",
            "-1",
            "-f",
            "framecrc",
            "-flush_packets",
            "1",
            "pipe:2");
  }

  // The decoder applies trailing padding that only side data records, as Matroska's DiscardPadding,
  // so the worker reads where the decoded audio ends as well as where its packets end. The decoded
  // stream trails as the encoded audio does, so a copy reads it from the audio's own input.
  @ParameterizedTest(name = "{0} from input {2}")
  @CsvSource({"AUDIO_TRANSCODE, copy, 1", "FULL_TRANSCODE, libx264, 0"})
  @DisplayName(
      "Should also decode the chosen audio stream to PCM as the framecrc's third stream when"
          + " building a command that encodes the audio")
  void shouldAlsoDecodeTheChosenAudioStreamToPcmAsTheFramecrcsThirdStreamWhenItEncodesTheAudio(
      TranscodeMode mode, String videoEncoder, int audioInput) {
    var cmd = command(request(mode).startSequenceNumber(5).build(), videoEncoder);

    assertThat(cmd.subList(cmd.indexOf("pipe:1") + 1, cmd.indexOf("pipe:2") + 1))
        .containsExactly(
            "-map",
            "0:0",
            "-map",
            audioInput + ":a:0",
            "-map",
            audioInput + ":a:0",
            "-c",
            "copy",
            "-copypriorss",
            "1",
            "-c:a:1",
            "pcm_f32le",
            "-map_metadata",
            "-1",
            "-map_chapters",
            "-1",
            "-f",
            "framecrc",
            "-flush_packets",
            "1",
            "pipe:2");
  }

  // A named stream that is no audio stream must still reach the producer's check for a sound
  // track: the exclusions undo the decoded map of a subtitle, data, attachment or cover art stream,
  // and the PCM encoder applies only to an audio stream, so a named video stream stays a copy.
  @Test
  @DisplayName(
      "Should decode the audio stream that the job names only as the framecrc's second audio"
          + " stream, inside the same exclusions, when the job names the audio stream it encodes")
  void shouldDecodeTheNamedAudioStreamOnlyAsTheSecondAudioStreamInsideTheSameExclusions() {
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .audioDecision(
                audio(TranscodeMode.FULL_TRANSCODE).streamIndex(OptionalInt.of(2)).build())
            .build();

    var cmd = command(request(decision).build(), "libx264");

    assertThat(cmd.subList(cmd.indexOf("pipe:1") + 1, cmd.size()))
        .startsWith(
            "-map",
            "0:0",
            "-map",
            "0:2?",
            "-map",
            "0:2?",
            "-map",
            "-0:s",
            "-map",
            "-0:d",
            "-map",
            "-0:t",
            "-map",
            "-0:disp:attached_pic",
            "-c",
            "copy",
            "-copypriorss",
            "1",
            "-c:a:1",
            "pcm_f32le");
  }

  @Test
  @DisplayName(
      "Should copy the chosen video and audio streams' packets, from where a seek to the position"
          + " lands for the length and on the attempt's timeline, to a framecrc on standard output"
          + " when building a keyframe scan")
  void shouldCopyTheChosenStreamsPacketsFromThePositionForTheLengthWhenBuildingAKeyframeScan() {
    var cmd =
        builder.buildKeyframeScanCommand(
            Path.of("/media/source.ts"),
            chosenStreams(),
            Duration.ofMillis(4_500),
            Duration.ofSeconds(10));

    assertThat(cmd)
        .containsExactly(
            "ffmpeg",
            "-nostdin",
            "-v",
            "quiet",
            "-copyts",
            "-start_at_zero",
            "-ss",
            "4.5",
            "-t",
            "10",
            "-i",
            "/media/source.ts",
            "-map",
            "0:2",
            "-map",
            "0:1?",
            "-map",
            "-0:s",
            "-map",
            "-0:d",
            "-map",
            "-0:t",
            "-map",
            "-0:disp:attached_pic",
            "-c",
            "copy",
            "-copyinkf",
            "-copypriorss",
            "1",
            "-map_metadata",
            "-1",
            "-map_chapters",
            "-1",
            "-f",
            "framecrc",
            "pipe:1");
  }

  @Test
  @DisplayName("Should seek nowhere when building a keyframe scan from the start of the timeline")
  void shouldSeekNowhereWhenBuildingAKeyframeScanFromTheStartOfTheTimeline() {
    var cmd =
        builder.buildKeyframeScanCommand(
            Path.of("/media/source.ts"), chosenStreams(), Duration.ZERO, Duration.ofSeconds(4));

    assertThat(cmd).doesNotContain("-ss").containsSequence("-t", "4", "-i", "/media/source.ts");
  }

  @Test
  @DisplayName(
      "Should copy the chosen video stream's first packet, beside the chosen audio's, from where a"
          + " seek to the position lands and on the attempt's timeline, to a framecrc on standard"
          + " output when building a seek landing check")
  void shouldCopyTheVideosFirstPacketFromWhereASeekLandsWhenBuildingASeekLandingCheck() {
    var cmd =
        builder.buildSeekLandingCommand(
            Path.of("/media/source.mp4"), chosenStreams(), Duration.ofMillis(8_000));

    assertThat(cmd)
        .containsExactly(
            "ffmpeg",
            "-nostdin",
            "-v",
            "quiet",
            "-copyts",
            "-start_at_zero",
            "-ss",
            "8",
            "-i",
            "/media/source.mp4",
            "-map",
            "0:2",
            "-map",
            "0:1?",
            "-map",
            "-0:s",
            "-map",
            "-0:d",
            "-map",
            "-0:t",
            "-map",
            "-0:disp:attached_pic",
            "-c",
            "copy",
            "-copyinkf",
            "-copypriorss",
            "1",
            "-frames:v",
            "1",
            "-map_metadata",
            "-1",
            "-map_chapters",
            "-1",
            "-f",
            "framecrc",
            "pipe:1");
  }

  // FFmpeg acts on the worker's q at its next progress report, which comes every 10 ms.
  @Test
  @DisplayName(
      "Should decode the chosen video stream's first picture with one thread to a framecrc on"
          + " standard output, and copy the chosen video and audio streams' packets to a framecrc on"
          + " standard error, from where the attempt's seek lands, when building a first picture"
          + " check")
  void shouldDecodeTheFirstPictureAndCopyThePacketsToStandardErrorForAFirstPictureCheck() {
    var cmd =
        builder.buildFirstPictureCommand(
            Path.of("/media/source.ts"), chosenStreams(), Duration.ofMillis(8_000));

    assertThat(cmd)
        .containsExactly(
            "ffmpeg",
            "-stats_period",
            "0.01",
            "-v",
            "quiet",
            "-copyts",
            "-start_at_zero",
            "-threads",
            "1",
            "-ss",
            "8",
            "-noaccurate_seek",
            "-i",
            "/media/source.ts",
            "-map",
            "0:2",
            "-c:v:0",
            "wrapped_avframe",
            "-fps_mode:v:0",
            "passthrough",
            "-enc_time_base:v:0",
            "demux",
            "-frames:v:0",
            "1",
            "-flush_packets",
            "1",
            "-map_metadata",
            "-1",
            "-map_chapters",
            "-1",
            "-f",
            "framecrc",
            "pipe:1",
            "-map",
            "0:2",
            "-map",
            "0:1?",
            "-map",
            "-0:s",
            "-map",
            "-0:d",
            "-map",
            "-0:t",
            "-map",
            "-0:disp:attached_pic",
            "-c",
            "copy",
            "-copyinkf",
            "-copypriorss",
            "1",
            "-flush_packets",
            "1",
            "-map_metadata",
            "-1",
            "-map_chapters",
            "-1",
            "-f",
            "framecrc",
            "pipe:2");
  }

  @Test
  @DisplayName(
      "Should seek nowhere when building a first picture check from the start of the timeline")
  void shouldSeekNowhereWhenBuildingAFirstPictureCheckFromTheStartOfTheTimeline() {
    var cmd =
        builder.buildFirstPictureCommand(
            Path.of("/media/source.ts"), chosenStreams(), Duration.ZERO);

    assertThat(cmd)
        .doesNotContain("-ss", "-noaccurate_seek")
        .containsSequence("-threads", "1", "-i", "/media/source.ts");
  }

  // A held encode of the video at index 2 and the audio at index 1. The timeline's zero is the
  // earliest start of the streams that a command reads, so a scan reads the attempt's own streams.
  private static TranscodeDecision chosenStreams() {
    return decision(TranscodeMode.FULL_TRANSCODE)
        .videoDecision(
            VideoDecisionFixtures.encodeBuilder()
                .streamIndex(2)
                .holdsLastFrameToAdvertisedEnd(true)
                .build())
        .audioDecision(audio(TranscodeMode.FULL_TRANSCODE).streamIndex(OptionalInt.of(1)).build())
        .build();
  }

  // FFmpeg writes each output's metadata to its error output, where the worker reads the framecrc.
  @ParameterizedTest(name = "{0}")
  @CsvSource({"REMUX, copy", "FULL_TRANSCODE, libx264"})
  @DisplayName(
      "Should copy no metadata or chapters of the source into the framecrc of the chosen streams"
          + " when building a command")
  void shouldCopyNoMetadataOrChaptersIntoTheFramecrcOfTheChosenStreamsWhenBuildingACommand(
      TranscodeMode mode, String videoEncoder) {
    var cmd = command(request(mode).build(), videoEncoder);

    assertThat(cmd.subList(cmd.indexOf("pipe:1") + 1, cmd.size()))
        .containsSequence("-map_metadata", "-1", "-map_chapters", "-1");
  }

  @Test
  @DisplayName(
      "Should copy no metadata or chapters of the source into the framecrc of the copy's video"
          + " when a Dolby Vision profile 5 source's RPUs may start samples")
  void shouldCopyNoMetadataOrChaptersIntoTheFramecrcOfTheCopysVideoWhenAProfile5RpuStartsSamples() {
    var pipe =
        rpuMovingPipe(
            builder.buildPipeline(
                job(
                    request(encoding(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE)))
                        .build(),
                    "libx264")));

    var copy = pipe.copyCommandWritingVideoTimingTo("unix:/tmp/sts1/v");
    assertThat(copy.subList(copy.indexOf("pipe:1") + 1, copy.size()))
        .containsSequence("-map_metadata", "-1", "-map_chapters", "-1");
  }

  @Test
  @DisplayName(
      "Should copy only the chosen video stream's packets to the framecrc when the job carries no"
          + " audio")
  void shouldCopyOnlyTheChosenVideoStreamsPacketsToTheFramecrcWhenTheJobCarriesNoAudio() {
    var cmd =
        command(
            request(decision(TranscodeMode.REMUX).audioDecision(NO_AUDIO).build()).build(), "copy");

    assertThat(cmd.subList(cmd.indexOf("pipe:1") + 1, cmd.size()))
        .startsWith("-map", "0:0", "-c", "copy");
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({"REMUX, copy", "VIDEO_TRANSCODE, libx264"})
  @DisplayName(
      "Should copy the audio stream that the job names to the framecrc, and no other kind of"
          + " stream, when the job names the audio stream it copies")
  void shouldCopyTheAudioStreamThatTheJobNamesToTheFramecrcWhenTheJobNamesItsAudioStream(
      TranscodeMode mode, String videoEncoder) {
    var decision =
        decision(mode).audioDecision(audio(mode).streamIndex(OptionalInt.of(2)).build()).build();

    var cmd = command(request(decision).build(), videoEncoder);

    assertThat(cmd.subList(cmd.indexOf("pipe:1") + 1, cmd.size()))
        .startsWith(
            "-map",
            "0:0",
            "-map",
            "0:2?",
            "-map",
            "-0:s",
            "-map",
            "-0:d",
            "-map",
            "-0:t",
            "-map",
            "-0:disp:attached_pic",
            "-c",
            "copy");
  }

  @Test
  @DisplayName("Should cut fragments at the fragmentation target when building command")
  void shouldCutFragmentsAtTheFragmentationTargetWhenBuildingCommand() {
    var targetedBuilder = new FfmpegCommandBuilder("ffmpeg", Duration.ofMillis(1500));

    var cmd =
        singleCommandOf(
            targetedBuilder.buildPipeline(job(request(TranscodeMode.REMUX).build(), "copy")));

    assertThat(cmd).containsSequence("-frag_duration", "1500000", "pipe:1");
  }

  @Test
  @DisplayName("Should leave out the HLS muxer when a replacement attempt starts mid-stream")
  void shouldLeaveOutTheHlsMuxerWhenAReplacementAttemptStartsMidStream() {
    var cmd = command(request(TranscodeMode.REMUX).startSequenceNumber(5).build(), "copy");

    assertThat(cmd)
        .doesNotContain("-start_number")
        .noneMatch(argument -> argument.startsWith("-hls_"))
        .contains("pipe:1");
  }

  @Test
  @DisplayName("Should measure media time from the source start when an attempt seeks")
  void shouldMeasureMediaTimeFromTheSourceStartWhenAnAttemptSeeks() {
    var cmd =
        command(request(TranscodeMode.FULL_TRANSCODE).startSequenceNumber(50).build(), "libx264");

    assertThat(cmd)
        .contains("-copyts", "-start_at_zero")
        .containsSequence("-avoid_negative_ts", "disabled");
  }

  @Test
  @DisplayName("Should close GOPs when encoder is libx265")
  void shouldCloseGopsWhenEncoderIsLibx265() {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), "libx265");

    assertThat(cmd).containsOnlyOnce("-x265-params").doesNotContain("-sc_threshold:v:0");
    assertThat(cmd.get(cmd.indexOf("-x265-params") + 1)).startsWith("no-scenecut=1:no-open-gop=1:");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"libx264", "libsvtav1", "hevc_nvenc", "hevc_videotoolbox"})
  @DisplayName("Should pass no x265 parameters when encoder is not libx265")
  void shouldPassNoX265ParametersWhenEncoderIsNotLibx265(String encoder) {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), encoder);

    assertThat(cmd).isNotEmpty().doesNotContain("-x265-params");
  }

  @Test
  @DisplayName("Should include overwrite flag but not nostdin when building command")
  void shouldIncludeOverwriteFlagButNotNostdinWhenBuildingCommand() {
    var cmd = command(request(TranscodeMode.REMUX).build(), "copy");

    assertThat(cmd).isNotEmpty().contains("-y").doesNotContain("-nostdin");
  }

  @Test
  @DisplayName("Should map first video and audio streams when building command")
  void shouldMapFirstVideoAndAudioStreamsWhenBuildingCommand() {
    var cmd = command(request(TranscodeMode.REMUX).build(), "copy");

    assertThat(cmd).containsSequence("-map", "0:0", "-map", "0:a:0");
  }

  @Test
  @DisplayName("Should exclude subtitle streams when building command")
  void shouldExcludeSubtitleStreamsWhenBuildingCommand() {
    var cmd = command(request(TranscodeMode.REMUX).build(), "copy");

    assertThat(cmd).containsSequence("-map", "-0:s");
  }

  @Test
  @DisplayName("Should downmix audio to stereo when mode is audio transcode")
  void shouldDownmixAudioToStereoWhenModeIsAudioTranscode() {
    var cmd = command(request(TranscodeMode.AUDIO_TRANSCODE).build(), "copy");

    assertThat(cmd).contains("-ac", "2");
  }

  @Test
  @DisplayName("Should not downmix audio when mode is remux")
  void shouldNotDownmixAudioWhenModeIsRemux() {
    var cmd = command(request(TranscodeMode.REMUX).build(), "copy");

    assertThat(cmd).isNotEmpty().doesNotContain("-ac");
  }

  @Test
  @DisplayName("Should use video encoder with audio copy when mode is video transcode")
  void shouldUseVideoEncoderWithAudioCopyWhenModeIsVideoTranscode() {
    var cmd =
        command(
            request(
                    decision(TranscodeMode.VIDEO_TRANSCODE)
                        .audioDecision(copiedAudio("ac3"))
                        .build())
                .build(),
            "libx264");

    assertThat(cmd)
        .isNotEmpty()
        .contains("-c:v", "libx264")
        .contains("-c:a", "copy")
        .contains(
            "-vf", "scale=-2:1080" + BT709_LIMITED_SCALE_OPTIONS + ",format=yuv420p" + FRAME_GRID)
        .doesNotContain("-ac");
    assertThat(audioBitrate(cmd)).isEqualTo("0");
  }

  @Test
  @DisplayName("Should include keyframe args when mode is video transcode")
  void shouldIncludeKeyframeArgsWhenModeIsVideoTranscode() {
    var cmd =
        command(
            request(
                    decision(TranscodeMode.VIDEO_TRANSCODE)
                        .audioDecision(copiedAudio("ac3"))
                        .build())
                .build(),
            "libx264");

    assertThat(cmd).contains("-forced-idr", "1");
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"REMUX", "VIDEO_TRANSCODE"})
  @DisplayName("Should convert ADTS framing when AAC audio is copied")
  void shouldConvertAdtsFramingWhenAacAudioIsCopied(TranscodeMode mode) {
    var cmd = command(request(mode).build(), "libx264");

    assertThat(cmd).containsSequence("-c:a", "copy", "-bsf:a", "aac_adtstoasc");
  }

  @Test
  @DisplayName("Should leave copied audio unfiltered when it is not AAC")
  void shouldLeaveCopiedAudioUnfilteredWhenItIsNotAac() {
    var cmd =
        command(
            request(decision(TranscodeMode.REMUX).audioDecision(copiedAudio("ac3")).build())
                .build(),
            "copy");

    assertThat(cmd).contains("-c:a", "copy").doesNotContain("-bsf:a");
  }

  @ParameterizedTest
  @ValueSource(strings = {"aac", "ac3", "eac3", "flac", "opus", "alac"})
  @DisplayName("Should declare the bitrate unknown when audio is copied")
  void shouldDeclareTheBitrateUnknownWhenAudioIsCopied(String codec) {
    var cmd =
        command(
            request(decision(TranscodeMode.REMUX).audioDecision(copiedAudio(codec)).build())
                .build(),
            "copy");

    assertThat(cmd).containsSubsequence("-c:a", "copy", "-b:a", "pipe:1");
    assertThat(audioBitrate(cmd)).isEqualTo("0");
  }

  @Test
  @DisplayName("Should leave encoded AAC audio unfiltered when audio is transcoded")
  void shouldLeaveEncodedAacAudioUnfilteredWhenAudioIsTranscoded() {
    var cmd = command(request(TranscodeMode.AUDIO_TRANSCODE).build(), "copy");

    assertThat(cmd).containsSequence("-c:a", "aac").doesNotContain("-bsf:a");
  }

  // --- Video-only (no audio) ---

  @Test
  @DisplayName("Should omit audio map and codec args when audio mode is none")
  void shouldOmitAudioMapAndCodecArgsWhenAudioModeIsNone() {
    var cmd =
        command(
            request(decision(TranscodeMode.FULL_TRANSCODE).audioDecision(NO_AUDIO).build()).build(),
            "libx264");

    assertThat(cmd)
        .isNotEmpty()
        .doesNotContain("0:a:0")
        .doesNotContain("-c:a")
        .doesNotContain("-ac")
        .doesNotContain("-b:a");
  }

  // --- Surround sound audio args ---

  @Test
  @DisplayName("Should transcode to AC-3 5.1 when audio decision is AC-3 transcode")
  void shouldTranscodeToAc3SurroundWhenAudioDecisionIsAc3Transcode() {
    var audio =
        AudioDecision.builder()
            .mode(AudioMode.TRANSCODE)
            .codec("ac3")
            .channels(6)
            .bitrate(384_000L)
            .build();
    var cmd =
        command(
            request(decision(TranscodeMode.AUDIO_TRANSCODE).audioDecision(audio).build()).build(),
            "copy");

    assertThat(cmd).containsSubsequence("-c:a", "ac3").containsSubsequence("-ac", "6");
    assertThat(audioBitrate(cmd)).isEqualTo("384k");
  }

  @Test
  @DisplayName("Should transcode to E-AC-3 7.1 when audio decision is E-AC-3 transcode")
  void shouldTranscodeToEac3SurroundWhenAudioDecisionIsEac3Transcode() {
    var audio =
        AudioDecision.builder()
            .mode(AudioMode.TRANSCODE)
            .codec("eac3")
            .channels(8)
            .bitrate(512_000L)
            .build();
    var cmd =
        command(
            request(decision(TranscodeMode.AUDIO_TRANSCODE).audioDecision(audio).build()).build(),
            "copy");

    assertThat(cmd).containsSubsequence("-c:a", "eac3").containsSubsequence("-ac", "8");
    assertThat(audioBitrate(cmd)).isEqualTo("512k");
  }

  @Test
  @DisplayName("Should copy surround audio when audio decision is copy with 5.1 channels")
  void shouldCopySurroundAudioWhenAudioDecisionIsCopyWith51Channels() {
    var audio =
        AudioDecision.builder()
            .mode(AudioMode.COPY)
            .codec("ac3")
            .channels(6)
            .bitrate(384_000L)
            .build();
    var cmd =
        command(
            request(decision(TranscodeMode.REMUX).audioDecision(audio).build()).build(), "copy");

    assertThat(cmd).isNotEmpty().contains("-c:a", "copy").doesNotContain("-ac");
    assertThat(audioBitrate(cmd)).isEqualTo("0");
  }

  // --- Map ordering ---

  @Test
  @DisplayName("Should map video, audio, and exclude subtitles in correct order")
  void shouldMapVideoAudioAndExcludeSubtitlesInCorrectOrder() {
    var cmd = command(request(TranscodeMode.REMUX).build(), "copy");

    assertThat(cmd).containsSequence("-map", "0:0", "-map", "0:a:0", "-map", "-0:s");
  }

  // A copy that encodes its audio reads it from the second input.
  @ParameterizedTest(name = "{0} from input {1}")
  @CsvSource({"REMUX, 0", "VIDEO_TRANSCODE, 0", "AUDIO_TRANSCODE, 1", "FULL_TRANSCODE, 0"})
  @DisplayName(
      "Should map the audio stream that the job names in place of the first when a replacement"
          + " attempt seeks")
  void shouldMapTheAudioStreamThatTheJobNamesInPlaceOfTheFirstWhenAReplacementAttemptSeeks(
      TranscodeMode mode, int audioInput) {
    var decision =
        decision(mode).audioDecision(audio(mode).streamIndex(OptionalInt.of(2)).build()).build();
    var request =
        request(decision)
            .startSequenceNumber(3)
            .seekPosition(Optional.of(Duration.ofMillis(17_500)))
            .build();

    var cmd = command(request, mode.encodesVideo() ? "libx264" : "copy");

    assertThat(cmd)
        .containsSequence(
            "-map", "0:0", "-map", audioInput + ":2?", "-map", "-" + audioInput + ":s")
        .doesNotContain("0:a:0", "1:a:0");
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(SubtitleMode.class)
  @DisplayName(
      "Should drop a subtitle, data, attachment or attached picture stream that the job names as its"
          + " audio when the job names its audio stream")
  void
      shouldDropASubtitleDataAttachmentOrAttachedPictureStreamThatTheJobNamesAsItsAudioWhenTheJobNamesItsAudioStream(
          SubtitleMode subtitleMode) {
    var decision =
        decision(TranscodeMode.REMUX)
            .audioDecision(copiedAudioBuilder("aac").streamIndex(OptionalInt.of(4)).build())
            .subtitleDecision(
                new SubtitleDecision(
                    subtitleMode, Optional.empty(), OptionalInt.empty(), Optional.empty()))
            .build();

    var cmd = command(request(decision).build(), "copy");

    assertThat(cmd)
        .containsSequence(
            "-map",
            "0:0",
            "-map",
            "0:4?",
            "-map",
            "-0:s",
            "-map",
            "-0:d",
            "-map",
            "-0:t",
            "-map",
            "-0:disp:attached_pic");
  }

  @Test
  @DisplayName("Should map the first audio stream and require it when the job names none")
  void shouldMapTheFirstAudioStreamAndRequireItWhenTheJobNamesNone() {
    var cmd = command(request(TranscodeMode.FULL_TRANSCODE).build(), "libx264");

    assertThat(cmd)
        .containsSequence("-map", "0:0", "-map", "0:a:0", "-map", "-0:s", "-map_metadata")
        .doesNotContain("-0:d", "-0:t", "-0:disp:attached_pic");
  }

  @Test
  @DisplayName("Should map video and exclude subtitles without audio when audio mode is none")
  void shouldMapVideoAndExcludeSubtitlesWithoutAudioWhenAudioModeIsNone() {
    var cmd =
        command(
            request(decision(TranscodeMode.FULL_TRANSCODE).audioDecision(NO_AUDIO).build()).build(),
            "libx264");

    assertThat(cmd).containsSequence("-map", "0:0", "-map", "-0:s").doesNotContain("0:a:0");
  }

  // --- Dolby Vision profile 5 whose RPU starts its sample ---

  private static final String TONE_MAPPED_TO_SDR =
      "tonemapx=tonemap=mobius:peak=100:desat=0:t=bt709:m=bt709:p=bt709:r=tv:format=yuv420p,"
          + "sidedata=mode=delete:type=AMBIENT_VIEWING_ENVIRONMENT";

  @Test
  @DisplayName(
      "Should copy only the source's video, with the timestamps its demuxer reads, into fragmented"
          + " MP4 on the copy's standard output and its video timing as framecrc when a Dolby Vision"
          + " profile 5 sample starts with the RPU of the picture before")
  void
      shouldCopyOnlyTheSourcesVideoWithTheTimestampsItsDemuxerReadsIntoFragmentedMp4AndItsVideoTimingAsFramecrcWhenADolbyVisionProfile5SampleStartsWithTheRpuOfThePictureBefore() {
    var request =
        request(encoding(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE)))
            .height(720)
            .build();

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request, "libx264")));

    assertThat(pipe.copyCommand())
        .isEqualTo(
            List.of(
                "ffmpeg",
                "-y",
                "-i",
                "/media/movie.mkv",
                "-map",
                "0:0",
                "-map_metadata",
                "-1",
                "-map_chapters",
                "-1",
                "-copyts",
                "-avoid_negative_ts",
                "disabled",
                "-max_muxing_queue_size",
                "128",
                "-max_interleave_delta",
                "10000000",
                "-c:v",
                "copy",
                "-strict",
                "unofficial",
                "-f",
                "mp4",
                "-movflags",
                "delay_moov+default_base_moof+frag_keyframe+skip_trailer",
                "-frag_duration",
                "1",
                "-movie_timescale",
                "1000000",
                "-flush_packets",
                "1",
                "pipe:1",
                "-map",
                "0:0",
                "-c:v",
                "copy",
                "-map_metadata",
                "-1",
                "-map_chapters",
                "-1",
                "-f",
                "framecrc",
                "-flush_packets",
                "1"));
  }

  @Test
  @DisplayName(
      "Should encode the copy's video read from standard input and the source's audio as one FFmpeg"
          + " encodes the source, trimmed at the start, when a Dolby Vision profile 5 sample starts"
          + " with the RPU of the picture before")
  void
      shouldEncodeTheCopysVideoReadFromStandardInputAndTheSourcesAudioAsOneFfmpegEncodesTheSourceTrimmedAtTheStartWhenADolbyVisionProfile5SampleStartsWithTheRpuOfThePictureBefore() {
    var request =
        request(encoding(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE)))
            .height(720)
            .build();
    var oneFfmpeg =
        command(
            request(
                    encoding(
                        profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE)
                            .sourcePacketsCarryPresentationTimes(false)))
                .height(720)
                .build(),
            "libx264");

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request, "libx264")));

    assertThat(pipe.encodeCommand()).isEqualTo(asTheEncodeOfTheCopy(oneFfmpeg));
  }

  // One FFmpeg's command, changed only where the encode of the copy differs: it reads the copy's
  // fragmented MP4 on its standard input at once as input 0, and shifts that input's timestamps by
  // the source's start, as -start_at_zero shifts the source's; it reads the source's audio from the
  // source as input 1, seeked as one FFmpeg seeks it; it trims its video at the attempt's start;
  // and its framecrc of the source's streams copies them from input 1.
  private static List<String> asTheEncodeOfTheCopy(List<String> oneFfmpeg) {
    var expected =
        new ArrayList<>(
            List.of(
                "ffmpeg",
                "-y",
                "-analyzeduration",
                "1",
                "-fpsprobesize",
                "0",
                "-isync",
                "1",
                "-f",
                "mp4",
                "-i",
                "pipe:0"));
    expected.addAll(oneFfmpeg.subList(oneFfmpeg.indexOf("-y") + 1, oneFfmpeg.indexOf("-i") + 2));
    expected.addAll(List.of("-map", "0:v:0", "-map", "1:a:0"));
    expected.addAll(oneFfmpeg.subList(oneFfmpeg.indexOf("-map_metadata"), oneFfmpeg.size()));
    expected.set(expected.indexOf("-vf") + 1, "trim=start=0," + videoFilter(oneFfmpeg));
    var sourceStreams = expected.subList(expected.indexOf("pipe:1") + 1, expected.size());
    sourceStreams.replaceAll(argument -> argument.replaceFirst("^0:", "1:"));
    return expected;
  }

  @Test
  @DisplayName(
      "Should write the framecrc of the chosen video stream's packets to the given URL as the copy's"
          + " last output when a Dolby Vision profile 5 source's RPUs may start samples")
  void
      shouldWriteTheFramecrcOfTheChosenVideoStreamsPacketsToTheGivenUrlAsTheCopysLastOutputWhenADolbyVisionProfile5SourcesRpusMayStartSamples() {
    var request =
        request(encoding(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE).streamIndex(2)))
            .build();

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request, "libx264")));

    assertThat(pipe.copyCommandWritingVideoTimingTo("unix:/tmp/sts1/v"))
        .endsWith(
            "pipe:1",
            "-map",
            "0:2",
            "-c:v",
            "copy",
            "-map_metadata",
            "-1",
            "-map_chapters",
            "-1",
            "-f",
            "framecrc",
            "-flush_packets",
            "1",
            "unix:/tmp/sts1/v");
  }

  @ParameterizedTest(name = "observed RPU {0}")
  @EnumSource(Presence.class)
  @DisplayName(
      "Should move each RPU that starts a sample behind the previous picture when the probe did not"
          + " observe where a Dolby Vision profile 5 source places its RPUs")
  void
      shouldMoveEachRpuThatStartsASampleBehindThePreviousPictureWhenTheProbeDidNotObserveWhereADolbyVisionProfile5SourcePlacesItsRpus(
          Presence observedRpu) {
    var source =
        new VideoDynamicRange(
            CompatibleBase.NONE,
            Presence.ABSENT,
            new VideoDynamicRange.DolbyVision.Present(
                Optional.empty(), observedRpu, DolbyVisionRpuPlacement.UNSPECIFIED));
    var request =
        request(
                encoding(
                    profile5Encode(DolbyVisionRpuPlacement.UNSPECIFIED).sourceDynamicRange(source)))
            .build();

    assertThat(builder.buildPipeline(job(request, "libx264")))
        .isInstanceOf(FfmpegPipeline.RpuMovingPipe.class);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = DolbyVisionRpuPlacement.class,
      names = {"STARTS_SAMPLE", "UNSPECIFIED"})
  @DisplayName(
      "Should encode the source's samples unchanged in one FFmpeg when the packets of a Dolby Vision"
          + " profile 5 source whose RPUs may start samples carry no presentation times")
  void
      shouldEncodeTheSourcesSamplesUnchangedInOneFfmpegWhenThePacketsOfADolbyVisionProfile5SourceWhoseRpusMayStartSamplesCarryNoPresentationTimes(
          DolbyVisionRpuPlacement placement) {
    var request =
        request(encoding(profile5Encode(placement).sourcePacketsCarryPresentationTimes(false)))
            .build();
    var requestWithoutDolbyVision =
        request(
                encoding(
                    profile5Encode(placement)
                        .sourcePacketsCarryPresentationTimes(false)
                        .sourceDynamicRange(withoutDolbyVision(profile5(placement)))))
            .build();

    var pipeline = builder.buildPipeline(job(request, "libx264"));

    assertThat(pipeline)
        .isEqualTo(new FfmpegPipeline.SingleProcess(command(requestWithoutDolbyVision, "libx264")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("profile5EncodesWithOneFactChanged")
  @DisplayName(
      "Should build the command of the source without Dolby Vision, whether or not its packets carry"
          + " presentation times, when one fact of the profile 5 source that the encode needs keeps"
          + " every RPU where it is")
  void
      shouldBuildTheCommandOfTheSourceWithoutDolbyVisionWhetherOrNotItsPacketsCarryPresentationTimesWhenOneFactOfTheProfile5SourceThatTheEncodeNeedsKeepsEveryRpuWhereItIs(
          UnaryOperator<VideoDecision.Encode.EncodeBuilder> changeOneFact) {
    var source = changeOneFact.apply(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE));
    var withoutDolbyVision =
        command(
            request(
                    encoding(
                        changeOneFact
                            .apply(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE))
                            .sourceDynamicRange(
                                withoutDolbyVision(source.build().sourceDynamicRange()))))
                .build(),
            "libx264");

    for (var presentationTimes : List.of(true, false)) {
      var request =
          request(
                  encoding(
                      changeOneFact
                          .apply(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE))
                          .sourcePacketsCarryPresentationTimes(presentationTimes)))
              .build();

      assertThat(builder.buildPipeline(job(request, "libx264")))
          .as("packets carry presentation times: %s", presentationTimes)
          .isEqualTo(new FfmpegPipeline.SingleProcess(withoutDolbyVision));
    }
  }

  // Each case changes exactly one of the facts that make a source need moved RPUs.
  private static Stream<Named<UnaryOperator<VideoDecision.Encode.EncodeBuilder>>>
      profile5EncodesWithOneFactChanged() {
    return Stream.of(
        oneFactChanged(
            "every RPU after its picture",
            encode ->
                encode.sourceDynamicRange(profile5(DolbyVisionRpuPlacement.AFTER_OWN_PICTURE))),
        oneFactChanged(
            "PQ compatible base, as profile 8.1",
            encode -> encode.sourceDynamicRange(rpusStartingSamplesOver(CompatibleBase.PQ))),
        oneFactChanged(
            "HLG compatible base, as profile 8.4",
            encode -> encode.sourceDynamicRange(rpusStartingSamplesOver(CompatibleBase.HLG))),
        oneFactChanged(
            "SDR compatible base, as profile 9",
            encode -> encode.sourceDynamicRange(rpusStartingSamplesOver(CompatibleBase.SDR))),
        oneFactChanged(
            "Dolby Vision absent",
            encode ->
                encode.sourceDynamicRange(
                    new VideoDynamicRange(
                        CompatibleBase.NONE,
                        Presence.ABSENT,
                        new VideoDynamicRange.DolbyVision.Absent()))),
        oneFactChanged(
            "Dolby Vision unspecified",
            encode ->
                encode.sourceDynamicRange(
                    new VideoDynamicRange(
                        CompatibleBase.NONE,
                        Presence.ABSENT,
                        new VideoDynamicRange.DolbyVision.Unspecified()))),
        oneFactChanged(
            "source codec family unspecified",
            encode -> encode.sourceCodecFamily(Optional.empty())),
        oneFactChanged(
            "H.264 source", encode -> encode.sourceCodecFamily(Optional.of(CodecFamily.H264))),
        oneFactChanged(
            "AV1 source", encode -> encode.sourceCodecFamily(Optional.of(CodecFamily.AV1))));
  }

  private static Named<UnaryOperator<VideoDecision.Encode.EncodeBuilder>> oneFactChanged(
      String fact, UnaryOperator<VideoDecision.Encode.EncodeBuilder> change) {
    return Named.of(fact, change);
  }

  private static VideoDynamicRange rpusStartingSamplesOver(CompatibleBase compatibleBase) {
    return new VideoDynamicRange(
        compatibleBase, Presence.ABSENT, dolbyVisionPresent(DolbyVisionRpuPlacement.STARTS_SAMPLE));
  }

  private static VideoDynamicRange withoutDolbyVision(VideoDynamicRange source) {
    return new VideoDynamicRange(
        source.compatibleBase(), source.hdr10Plus(), new VideoDynamicRange.DolbyVision.Absent());
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"REMUX", "AUDIO_TRANSCODE"})
  @DisplayName(
      "Should copy the video in one FFmpeg when a job that copies video carries the encode decision"
          + " of a Dolby Vision profile 5 source whose RPUs start their samples")
  void
      shouldCopyTheVideoInOneFfmpegWhenAJobThatCopiesVideoCarriesTheEncodeDecisionOfADolbyVisionProfile5SourceWhoseRpusStartTheirSamples(
          TranscodeMode mode) {
    var request =
        request(
                decision(mode)
                    .videoDecision(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE).build())
                    .build())
            .build();

    assertThat(command(request, "copy")).containsSequence("-c:v", "copy");
  }

  @Test
  @DisplayName(
      "Should seek the copy and the encode's source input alike, and encode the source's audio in"
          + " the encode, when a replacement attempt encodes a profile 5 source whose RPU starts its"
          + " sample")
  void
      shouldSeekTheCopyAndTheEncodesSourceInputAlikeAndEncodeTheSourcesAudioInTheEncodeWhenAReplacementAttemptEncodesAProfile5SourceWhoseRpuStartsItsSample() {
    var request =
        request(encoding(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE)))
            .startSequenceNumber(3)
            .seekPosition(Optional.of(Duration.ofSeconds(12)))
            .build();

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request, "libx264")));

    assertThat(pipe.copyCommand())
        .containsSequence(
            "ffmpeg",
            "-y",
            "-ss",
            "12",
            "-noaccurate_seek",
            "-i",
            "/media/movie.mkv",
            "-map",
            "0:0",
            "-map_metadata")
        .doesNotContain("-c:a", "0:a:0");
    assertThat(pipe.encodeCommand())
        .containsSequence(
            "-i",
            "pipe:0",
            "-ss",
            "12",
            "-noaccurate_seek",
            "-i",
            "/media/movie.mkv",
            "-map",
            "0:v:0",
            "-map",
            "1:a:0")
        .containsSequence(
            "-af",
            aacStereoFromTheFirstSegment("18", "5"),
            "-c:a",
            "aac",
            "-ac",
            "2",
            "-b:a",
            "128k");
  }

  // The keyframe at 15.5 s lies 2.5 s before the first segment's start at 18 s, so the audio
  // encoder's input starts the whole frames that fit in the 1.5 s from a second after it.
  @Test
  @DisplayName(
      "Should read the copy and the encode's source input from the server's keyframe position when"
          + " a replacement attempt that encodes a profile 5 source whose RPU starts its sample"
          + " carries it")
  void
      shouldReadTheCopyAndTheEncodesSourceInputFromTheServersKeyframePositionWhenAProfile5ReplacementAttemptCarriesIt() {
    var request =
        request(encoding(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE)))
            .startSequenceNumber(3)
            .seekPosition(Optional.of(Duration.ofMillis(15_500)))
            .build();

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request, "libx264")));

    assertThat(pipe.copyCommand()).containsSequence("-ss", "15.5", "-noaccurate_seek", "-i");
    assertThat(pipe.encodeCommand())
        .containsSequence("pipe:0", "-ss", "15.5", "-noaccurate_seek", "-i")
        .containsSequence("-af", aacStereoFromTheFirstSegment("18", "1.5"));
  }

  @Test
  @DisplayName(
      "Should trim the encode's converted pictures at the first segment's start without seeking the"
          + " copy again when a replacement attempt encodes a profile 5 source whose RPU starts its"
          + " sample")
  void
      shouldTrimTheEncodesConvertedPicturesAtTheFirstSegmentsStartWhenAReplacementAttemptEncodesAProfile5SourceWhoseRpuStartsItsSample() {
    var request =
        request(encoding(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE)))
            .height(720)
            .startSequenceNumber(3)
            .build();

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request, "libx264")));

    var encode = pipe.encodeCommand();
    assertThat(encode.subList(0, encode.indexOf("pipe:0"))).doesNotContain("-ss");
    assertThat(videoFilter(encode))
        .isEqualTo(
            "setparams=colorspace=unknown,scale=-2:720,"
                + TONE_MAPPED_TO_SDR
                + FRAME_GRID
                + ",trim=start_pts=432");
  }

  @Test
  @DisplayName(
      "Should copy the source's audio in the encode, from the encode's source input, when the"
          + " encode of a profile 5 source whose RPU starts its sample seeks and copies audio")
  void
      shouldCopyTheSourcesAudioInTheEncodeFromTheEncodesSourceInputWhenTheEncodeOfAProfile5SourceWhoseRpuStartsItsSampleSeeksAndCopiesAudio() {
    var decision =
        decision(TranscodeMode.VIDEO_TRANSCODE)
            .videoDecision(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE).build())
            .build();
    var request =
        request(decision)
            .startSequenceNumber(3)
            .seekPosition(Optional.of(Duration.ofSeconds(12)))
            .build();

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request, "libx264")));

    assertThat(pipe.copyCommand()).doesNotContain("-c:a", "0:a:0");
    assertThat(pipe.encodeCommand())
        .containsSequence("pipe:0", "-ss", "12", "-noaccurate_seek", "-i", "/media/movie.mkv")
        .containsSequence("-map", "0:v:0", "-map", "1:a:0")
        .containsSequence(
            "-c:a",
            "copy",
            "-bsf:a",
            "noise=drop='eq(st(0,ld(0)+gte(pts*tb,12)*key),0)',aac_adtstoasc",
            "-b:a",
            "0",
            "-r:v:0");
  }

  @Test
  @DisplayName(
      "Should map the audio stream that the job names from the source input of the encode, and no"
          + " audio into the copy, when the encode of a profile 5 source whose RPU starts its sample"
          + " names one")
  void
      shouldMapTheAudioStreamThatTheJobNamesFromTheSourceInputOfTheEncodeWhenTheEncodeOfAProfile5SourceWhoseRpuStartsItsSampleNamesOne() {
    var decision =
        decision(TranscodeMode.VIDEO_TRANSCODE)
            .videoDecision(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE).build())
            .audioDecision(copiedAudioBuilder("ac3").streamIndex(OptionalInt.of(3)).build())
            .build();

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request(decision).build(), "libx264")));

    assertThat(pipe.copyCommand()).doesNotContain("0:3?", "0:a:0", "-c:a");
    var encode = pipe.encodeCommand();
    assertThat(encode.subList(0, encode.indexOf("pipe:1")))
        .containsSequence(
            "-map",
            "0:v:0",
            "-map",
            "1:3?",
            "-map",
            "-1:s",
            "-map",
            "-1:d",
            "-map",
            "-1:t",
            "-map",
            "-1:disp:attached_pic")
        .doesNotContain("1:a:0");
  }

  @Test
  @DisplayName(
      "Should map each rendition's stream from the source input of the encode, which waits for"
          + " that input's audio, and encode a rendition's Opus with libopus, when the encode of a"
          + " profile 5 source whose RPU starts its sample names renditions")
  void
      shouldMapEachRenditionsStreamFromTheSourceInputOfTheEncodeWhenTheEncodeOfAProfile5SourceNamesRenditions() {
    var opus =
        AudioDecision.builder().mode(AudioMode.TRANSCODE).codec("opus").channels(2).bitrate(96_000);
    var renditions =
        AudioRenditions.builder()
            .rendition(AudioRendition.builder().streamIndex(3).decision(copiedAudio("ac3")).build())
            .rendition(AudioRendition.builder().streamIndex(4).decision(opus.build()).build())
            .defaultTrackStreamIndex(3)
            .build();
    var decision =
        TranscodeDecision.builder()
            .transcodeMode(TranscodeMode.FULL_TRANSCODE)
            .videoCodecFamily("h264")
            .videoDecision(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE).build())
            .audioRenditions(Optional.of(renditions))
            .subtitleDecision(SubtitleDecisions.EXCLUDED)
            .build();

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request(decision).build(), "libx264")));

    assertThat(pipe.copyCommand()).doesNotContain("0:3?", "0:4?", "-c:a:0");
    assertThat(pipe.audioInputReadsAhead()).isTrue();
    var encode = pipe.encodeCommand();
    assertThat(encode.subList(0, encode.indexOf("pipe:1")))
        .containsSequence("-map", "0:v:0", "-map", "1:3?", "-map", "1:4?", "-map", "-1:s")
        .containsSequence("-c:a:0", "copy", "-b:a:0", "0")
        .containsSequence("-c:a:1", "libopus", "-ac:a:1", "2", "-b:a:1", "96k");
  }

  @Test
  @DisplayName(
      "Should map no audio in either FFmpeg when the encode of a profile 5 source whose RPU starts"
          + " its sample has none")
  void
      shouldMapNoAudioInEitherFfmpegWhenTheEncodeOfAProfile5SourceWhoseRpuStartsItsSampleHasNone() {
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .videoDecision(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE).build())
            .audioDecision(NO_AUDIO)
            .build();

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request(decision).build(), "libx264")));

    assertThat(pipe.copyCommand()).doesNotContain("0:a:0");
    assertThat(pipe.encodeCommand()).doesNotContain("0:a:0", "1:a:0", "-c:a");
  }

  @ParameterizedTest(name = "{0}")
  @NullSource
  @ValueSource(strings = {"aac", "ac3", "eac3", "flac", "alac", "opus"})
  @DisplayName(
      "Should copy the source's audio in the encode, and none into the copy, whatever the codec,"
          + " when the encode of a profile 5 source whose RPU starts its sample copies audio")
  void
      shouldCopyTheSourcesAudioInTheEncodeAndNoneIntoTheCopyWhateverTheCodecWhenTheEncodeOfAProfile5SourceWhoseRpuStartsItsSampleCopiesAudio(
          String audioCodec) {
    var decision =
        decision(TranscodeMode.VIDEO_TRANSCODE)
            .videoDecision(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE).build())
            .audioDecision(copiedAudio(audioCodec))
            .build();

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request(decision).build(), "libx264")));

    assertThat(pipe.copyCommand()).doesNotContain("-c:a", "0:a:0");
    assertThat(pipe.encodeCommand())
        .containsSequence("-map", "1:a:0")
        .containsSequence("-c:a", "copy");
    assertThat(pipe.encodeCommand().contains("aac_adtstoasc"))
        .as("only a copy of AAC passes through aac_adtstoasc")
        .isEqualTo("aac".equals(audioCodec));
  }

  @ParameterizedTest(name = "{0} as {1}")
  @CsvSource({"aac, aac", "ac3, ac3", "eac3, eac3", "flac, flac", "alac, alac", "opus, libopus"})
  @DisplayName(
      "Should encode the source's audio in the encode of the copy, with libopus for Opus, when the"
          + " encode of a profile 5 source whose RPU starts its sample encodes audio")
  void
      shouldEncodeTheSourcesAudioInTheEncodeOfTheCopyWithLibopusForOpusWhenTheEncodeOfAProfile5SourceWhoseRpuStartsItsSampleEncodesAudio(
          String audioCodec, String encoder) {
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .videoDecision(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE).build())
            .audioDecision(
                AudioDecision.builder()
                    .mode(AudioMode.TRANSCODE)
                    .codec(audioCodec)
                    .channels(2)
                    .bitrate(128_000)
                    .build())
            .build();

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request(decision).build(), "libx264")));

    assertThat(pipe.copyCommand()).doesNotContain("-c:a");
    assertThat(pipe.encodeCommand())
        .containsSequence("-map", "1:a:0")
        .containsSequence("-c:a", encoder, "-ac", "2", "-b:a", "128k");
  }

  // --- Held last frame and silence padding up to the advertised end ---

  @Test
  @DisplayName(
      "Should repeat the last picture the filters produce and end it at the advertised end when an"
          + " encode from the start holds the last frame")
  void shouldRepeatTheLastFilteredPictureUpToTheAdvertisedEndWhenAnEncodeFromTheStartHoldsIt() {
    var cmd = command(heldAndPadded(TranscodeMode.FULL_TRANSCODE).build(), "libx264");

    assertThat(cmd).doesNotContain("-ss", "-noaccurate_seek");
    assertThat(heldVideoFilter(cmd))
        .isEqualTo(
            "scale=-2:1080"
                + BT709_LIMITED_SCALE_OPTIONS
                + ",format=yuv420p,fps=24000/1001:eof_action=pass,tpad=stop=-1:stop_mode=clone,trim=end_pts=1583");
  }

  @Test
  @DisplayName(
      "Should decode from the keyframe its seek reads and trim at that seek after the hold when an"
          + " encode that holds the last frame seeks")
  void shouldTrimTheStartAfterTheHoldWhenAnEncodeThatHoldsTheLastFrameSeeks() {
    var cmd =
        command(
            heldAndPadded(TranscodeMode.FULL_TRANSCODE)
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ofSeconds(54)))
                .build(),
            "libx264");

    assertThat(cmd).containsSequence("-ss", "54", "-noaccurate_seek", "-i");
    assertThat(heldVideoFilter(cmd))
        .isEqualTo(
            "scale=-2:1080"
                + BT709_LIMITED_SCALE_OPTIONS
                + ",format=yuv420p,fps=24000/1001:eof_action=pass,tpad=stop=-1:stop_mode=clone,trim=start_pts=1295:end_pts=1583");
  }

  @Test
  @DisplayName(
      "Should deinterlace before the scale and hold the deinterlaced picture when an encode of an"
          + " interlaced source holds the last frame")
  void shouldHoldTheDeinterlacedPictureWhenAnEncodeOfAnInterlacedSourceHoldsTheLastFrame() {
    var encode =
        VideoDecisionFixtures.encodeBuilder()
            .deinterlace(
                Optional.of(
                    new Deinterlace(
                        Deinterlace.FirstField.TOP, Deinterlace.Output.ONE_FRAME_PER_FIELD)))
            .holdsLastFrameToAdvertisedEnd(true);
    var cmd =
        command(
            request(encoding(encode))
                .advertisedEnd(Optional.of(Duration.ofSeconds(66)))
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ofSeconds(54)))
                .build(),
            "libx264");

    assertThat(heldVideoFilter(cmd))
        .startsWith(
            new Deinterlace(Deinterlace.FirstField.TOP, Deinterlace.Output.ONE_FRAME_PER_FIELD)
                    .filter()
                + ",scale=")
        .endsWith(
            ",format=yuv420p,fps=24000/1001:eof_action=pass,tpad=stop=-1:stop_mode=clone,trim=start_pts=1295:end_pts=1583");
  }

  @Test
  @DisplayName(
      "Should append digital silence that starts where the attempt starts and runs past the"
          + " advertised end when an encode pads its audio")
  void shouldAppendSilenceFromTheAttemptsStartPastTheAdvertisedEndWhenAnEncodePadsItsAudio() {
    var cmd = command(heldAndPadded(TranscodeMode.FULL_TRANSCODE).build(), "libx264");

    assertThat(heldAudioFilter(cmd))
        .isEqualTo(
            AAC_STEREO_INPUT
                + "apad,asetpts='if(isnan(PTS),0/TB+N/SR/TB,PTS)',atrim=start=0:end=67");
    assertThat(cmd).containsSequence("-c:a", "aac");
  }

  @Test
  @DisplayName(
      "Should append digital silence from the first segment's start within the shifted audio when"
          + " an encoded replacement attempt pads its audio")
  void shouldAppendSilenceFromTheFirstSegmentsStartWhenAnEncodedReplacementAttemptPadsItsAudio() {
    var cmd =
        command(
            heldAndPadded(TranscodeMode.FULL_TRANSCODE)
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ofSeconds(54)))
                .build(),
            "libx264");

    assertThat(heldAudioFilter(cmd))
        .isEqualTo(
            AAC_STEREO_INPUT
                + "asetpts='PTS+"
                + aacShift("5")
                + "',apad,asetpts='if(isnan(PTS),60/TB+N/SR/TB,PTS)',atrim=start=60"
                + ",asetpts='PTS-"
                + aacShift("5")
                + "',atrim=end=67");
    assertThat(cmd).containsSequence("-c:a", "aac");
  }

  @ParameterizedTest(name = "{0}/{1} fps, {2} ms")
  @CsvSource({
    "24, 1, 15010, 361",
    "24, 1, 84000, 2016",
    "24000, 1001, 66000, 1583",
    "30000, 1001, 6000, 180"
  })
  @DisplayName(
      "Should end the held picture at the first frame of the output's grid at or after the"
          + " advertised end when an encode holds the last frame")
  void shouldEndTheHeldPictureAtTheFirstOutputFrameAtOrAfterTheAdvertisedEnd(
      long numerator, long denominator, long advertisedEndMillis, long endFrame) {
    var cmd =
        command(
            heldAndPadded(TranscodeMode.FULL_TRANSCODE)
                .outputFrameRate(Optional.of(new OutputFrameRate(numerator, denominator)))
                .advertisedEnd(Optional.of(Duration.ofMillis(advertisedEndMillis)))
                .build(),
            "libx264");

    assertThat(heldVideoFilter(cmd))
        .endsWith(
            ",fps="
                + numerator
                + "/"
                + denominator
                + ":eof_action=pass,tpad=stop=-1:stop_mode=clone,trim=end_pts="
                + endFrame);
  }

  @ParameterizedTest(name = "{0}, {1} channels")
  @CsvSource(
      delimiter = ';',
      value = {
        "aac; 1; fltp; :sample_rates=96000|88200|64000|48000|44100|32000|24000|22050|16000|12000"
            + "|11025|8000|7350; :channel_layouts=mono",
        "aac; 6; fltp; :sample_rates=96000|88200|64000|48000|44100|32000|24000|22050|16000|12000"
            + "|11025|8000|7350; :channel_layouts=5.1",
        "aac; 3; fltp; :sample_rates=96000|88200|64000|48000|44100|32000|24000|22050|16000|12000"
            + "|11025|8000|7350; ''",
        "ac3; 2; fltp; :sample_rates=48000|44100|32000; :channel_layouts=stereo",
        "ac3; 6; fltp; :sample_rates=48000|44100|32000; :channel_layouts=5.1(side)",
        "eac3; 6; fltp; :sample_rates=48000|44100|32000; :channel_layouts=5.1(side)",
        "opus; 2; fltp; :sample_rates=48000; :channel_layouts=stereo",
        "flac; 2; s16|s32; ''; :channel_layouts=stereo",
        "flac; 6; s16|s32; ''; :channel_layouts=5.1",
        "flac; 8; s16|s32; ''; :channel_layouts=7.1",
        "alac; 2; s32p|s16p; ''; :channel_layouts=stereo",
        "alac; 8; s32p|s16p; ''; :channel_layouts=7.1(wide)"
      })
  @DisplayName(
      "Should convert to the sample format, rate and channel layout that the encoder takes before"
          + " the silence when an encode pads its audio")
  void shouldConvertToTheEncodersInputBeforeTheSilenceWhenAnEncodePadsItsAudio(
      String codec, int channels, String sampleFormats, String sampleRates, String layout) {
    var cmd = command(paddedAudio(codec, channels), "copy");

    assertThat(cmd.get(cmd.indexOf("-af") + 1))
        .startsWith("aformat=sample_fmts=" + sampleFormats + sampleRates + layout + ",apad,");
  }

  @Test
  @DisplayName(
      "Should append the silence to the decoded samples unconverted when an encode pads audio for"
          + " an encoder whose input FFmpeg chooses")
  void shouldAppendTheSilenceToTheDecodedSamplesUnconvertedWhenFfmpegChoosesTheEncodersInput() {
    var cmd = command(paddedAudio("libmp3lame", 2), "copy");

    assertThat(cmd.get(cmd.indexOf("-af") + 1)).startsWith("apad,");
  }

  @Test
  @DisplayName(
      "Should trim and pad the encoded audio from the first segment's start when a stream copy"
          + " session pads its encoded audio")
  void shouldTrimAndPadTheEncodedAudioFromTheFirstSegmentsStartWhenAStreamCopySessionPadsIt() {
    var cmd =
        command(
            heldAndPadded(TranscodeMode.AUDIO_TRANSCODE)
                .startSequenceNumber(5)
                .seekPosition(Optional.of(Duration.ofMillis(29_500)))
                .build(),
            "copy");

    assertThat(cmd)
        .containsSequence("-ss", "23.5", "-i")
        .containsSequence(
            "-af",
            AAC_STEREO_INPUT
                + "asetpts='PTS+round((0+floor(5.5*SR/(1024))*(1024))/SR/TB)',apad,"
                + "asetpts='if(isnan(PTS),30/TB+N/SR/TB,PTS)',atrim=start=30,"
                + "asetpts='PTS-round((0+floor(5.5*SR/(1024))*(1024))/SR/TB)',atrim=end=67")
        .doesNotContain("-noaccurate_seek", "-vf");
  }

  @Test
  @DisplayName(
      "Should trim the encoded audio at the attempt's start when an encode that holds the last"
          + " frame seeks without padding its audio")
  void shouldTrimTheEncodedAudioAtTheStartWhenAHoldingEncodeSeeksWithoutPaddingItsAudio() {
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .videoDecision(
                VideoDecisionFixtures.encodeBuilder().holdsLastFrameToAdvertisedEnd(true).build())
            .build();
    var cmd =
        command(
            request(decision)
                .advertisedEnd(Optional.of(Duration.ofSeconds(66)))
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ofSeconds(54)))
                .build(),
            "libx264");

    assertThat(heldAudioFilter(cmd)).isEqualTo(aacStereoFromTheFirstSegment("60", "5"));
    assertThat(cmd).containsSequence("-c:a", "aac");
  }

  // FFmpeg holds an input back only while every output stream that it feeds runs ahead of the one
  // that trails, and a stream of encoded or decoded audio trails once the audio's packets stop:
  // FFmpeg keeps its end back until the input ends. Each output of a copy therefore takes its
  // audio from the second input, so that the first feeds only video.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesThatEncodeTheirAudio")
  @DisplayName(
      "Should map only the video from the first input, in every output, when a copy encodes its"
          + " audio")
  void shouldMapOnlyTheVideoFromTheFirstInputInEveryOutputWhenACopyEncodesItsAudio(
      EncodedAudioCopy copy) {
    var cmd = command(copy.request(), "copy");

    var audio = copy.audioMap();
    assertThat(streamMaps(cmd))
        .as("the maps of the fragmented MP4, of the framecrc and of the null muxer")
        .containsExactly("0:0", audio, "0:0", audio, audio, "1:0");
  }

  static Stream<EncodedAudioCopy> copiesThatEncodeTheirAudio() {
    var namedStream = audio(TranscodeMode.AUDIO_TRANSCODE).streamIndex(OptionalInt.of(2)).build();
    return Stream.of(
        new EncodedAudioCopy(
            "from segment 0", request(TranscodeMode.AUDIO_TRANSCODE).build(), "1:a:0"),
        new EncodedAudioCopy(
            "from segment 5",
            request(TranscodeMode.AUDIO_TRANSCODE).startSequenceNumber(5).build(),
            "1:a:0"),
        new EncodedAudioCopy("padding its audio", paddedAudio("aac", 2), "1:a:0"),
        new EncodedAudioCopy(
            "naming its audio stream",
            request(decision(TranscodeMode.AUDIO_TRANSCODE).audioDecision(namedStream).build())
                .build(),
            "1:2?"));
  }

  private record EncodedAudioCopy(String name, TranscodeRequest request, String audioMap) {

    @Override
    public String toString() {
      return name;
    }
  }

  // Every stream that an output maps, in the command's order, without the maps that exclude.
  private static List<String> streamMaps(List<String> cmd) {
    return IntStream.range(1, cmd.size())
        .filter(index -> cmd.get(index - 1).equals("-map"))
        .mapToObj(cmd::get)
        .filter(map -> !map.startsWith("-"))
        .toList();
  }

  // A copied audio stream never trails, and an encode that holds no frame keeps the one input.
  @ParameterizedTest(name = "{0}")
  @CsvSource({"REMUX, copy", "VIDEO_TRANSCODE, libx264", "FULL_TRANSCODE, libx264"})
  @DisplayName(
      "Should read the source once when a job copies its audio or encodes its video without"
          + " holding the last frame")
  void shouldReadTheSourceOnceWhenAJobCopiesItsAudioOrEncodesItsVideoWithoutHoldingAFrame(
      TranscodeMode mode, String videoEncoder) {
    var cmd = command(request(mode).build(), videoEncoder);

    assertThat(cmd.stream().filter("-i"::equals)).hasSize(1);
    assertThat(streamMaps(cmd)).isNotEmpty().allMatch(map -> map.startsWith("0:"));
  }

  // A copy from a later segment that encodes its audio seeks one segment period before its first
  // segment's start. FFmpeg starts an input's timeline at the earliest start among the streams
  // that the input's outputs use: the audio's input uses the video and the audio, as the one input
  // did, and -isync places the video's input, which uses the video alone, on that timeline.
  @Test
  @DisplayName(
      "Should read the encoded audio from a second input of the source, seeked as the first, and"
          + " place the first input on the second's timeline when a copy encodes its audio")
  void shouldReadTheEncodedAudioFromASecondInputAndPlaceTheFirstOnItsTimelineWhenACopyEncodesIt() {
    var cmd =
        command(request(TranscodeMode.AUDIO_TRANSCODE).startSequenceNumber(5).build(), "copy");

    assertThat(cmd)
        .startsWith(
            "ffmpeg",
            "-y",
            "-isync",
            "1",
            "-ss",
            "24",
            "-i",
            "/media/movie.mkv",
            "-ss",
            "24",
            "-i",
            "/media/movie.mkv",
            "-map",
            "0:0",
            "-map",
            "1:a:0");
  }

  // FFmpeg holds the first input back while the audio trails, and writes nothing while the audio's
  // input reads from the audio stream's last packet to its next one or to the source's end.
  @Test
  @DisplayName(
      "Should say that the audio's input reads ahead when a copy encodes its audio, from the start"
          + " and from a later segment")
  void shouldSayThatTheAudiosInputReadsAheadWhenACopyEncodesItsAudio() {
    var fromTheStart = request(TranscodeMode.AUDIO_TRANSCODE).build();
    var fromALaterSegment = request(TranscodeMode.AUDIO_TRANSCODE).startSequenceNumber(5).build();

    assertThat(builder.buildPipeline(job(fromTheStart, "copy")).audioInputReadsAhead()).isTrue();
    assertThat(builder.buildPipeline(job(fromALaterSegment, "copy")).audioInputReadsAhead())
        .isTrue();
  }

  // Copied audio never trails, and an encode that holds no frame keeps the one input.
  @ParameterizedTest(name = "{0}")
  @CsvSource({"REMUX, copy", "VIDEO_TRANSCODE, libx264", "FULL_TRANSCODE, libx264"})
  @DisplayName(
      "Should say that no input reads ahead when a job copies its audio or encodes its video"
          + " without holding the last frame")
  void shouldSayThatNoInputReadsAheadWhenAJobCopiesItsAudioOrEncodesItsVideoWithoutHoldingAFrame(
      TranscodeMode mode, String videoEncoder) {
    var pipeline = builder.buildPipeline(job(request(mode).build(), videoEncoder));

    assertThat(pipeline.audioInputReadsAhead()).isFalse();
  }

  // The held encode reads its audio from a second input too. FFmpeg holds the first input back
  // while the audio trails there as well, and writes nothing while the audio's input reads on.
  @Test
  @DisplayName(
      "Should say that the audio's input reads ahead when an encode holds the last frame and reads"
          + " its audio from an input of its own")
  void shouldSayThatTheAudiosInputReadsAheadWhenAnEncodeHoldsTheLastFrame() {
    var held = heldAndPadded(TranscodeMode.FULL_TRANSCODE).build();

    var pipeline = builder.buildPipeline(job(held, "libx264"));

    assertThat(pipeline.audioInputReadsAhead()).isTrue();
  }

  // A held encode that names a stream which the worker did not read as audio keeps the one input.
  @Test
  @DisplayName(
      "Should say that no input reads ahead when an encode holds the last frame and names an audio"
          + " stream that the worker did not read")
  void shouldSayThatNoInputReadsAheadWhenAHeldEncodeNamesAnAudioStreamThatTheWorkerDidNotRead() {
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .videoDecision(
                VideoDecisionFixtures.encodeBuilder().holdsLastFrameToAdvertisedEnd(true).build())
            .audioDecision(namedPaddedAac())
            .build();
    var held = request(decision).advertisedEnd(Optional.of(Duration.ofSeconds(66))).build();

    var pipeline = builder.buildPipeline(job(held, "libx264"));

    assertThat(pipeline.commandLine()).doesNotContain("-isync");
    assertThat(pipeline.audioInputReadsAhead()).isFalse();
  }

  // The encode of the copy reads the copy on its standard input, and the source's audio, copied or
  // encoded, from the source. FFmpeg holds the copy back while that audio trails, and writes
  // nothing while the audio's input reads on.
  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"VIDEO_TRANSCODE", "FULL_TRANSCODE"})
  @DisplayName(
      "Should say that the audio's input reads ahead when two FFmpegs move a Dolby Vision profile"
          + " 5 source's RPUs for an encode with audio")
  void shouldSayThatTheAudiosInputReadsAheadWhenTwoFfmpegsMoveAProfile5SourcesRpus(
      TranscodeMode mode) {
    var request =
        request(
                decision(mode)
                    .videoDecision(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE).build())
                    .build())
            .build();

    var pipeline = builder.buildPipeline(job(request, "libx264"));

    assertThat(pipeline).isInstanceOf(FfmpegPipeline.RpuMovingPipe.class);
    assertThat(pipeline.audioInputReadsAhead()).isTrue();
  }

  @Test
  @DisplayName(
      "Should say that no input reads ahead when two FFmpegs move a Dolby Vision profile 5"
          + " source's RPUs for an encode without audio")
  void shouldSayThatNoInputReadsAheadWhenTwoFfmpegsMoveAProfile5SourcesRpusWithoutAudio() {
    var request =
        request(
                decision(TranscodeMode.VIDEO_TRANSCODE)
                    .videoDecision(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE).build())
                    .audioDecision(NO_AUDIO)
                    .build())
            .build();

    var pipeline = builder.buildPipeline(job(request, "libx264"));

    assertThat(pipeline).isInstanceOf(FfmpegPipeline.RpuMovingPipe.class);
    assertThat(pipeline.audioInputReadsAhead()).isFalse();
  }

  // A named stream that is no audio stream maps nothing, so that the producer refuses the output
  // without a sound track.
  @Test
  @DisplayName(
      "Should exclude a subtitle, data, attachment or attached picture stream of the audio's input"
          + " when a copy names the audio stream that it encodes")
  void shouldExcludeAStreamThatIsNoAudioStreamOfTheAudiosInputWhenACopyNamesItsEncodedAudio() {
    var decision =
        decision(TranscodeMode.AUDIO_TRANSCODE)
            .audioDecision(
                audio(TranscodeMode.AUDIO_TRANSCODE).streamIndex(OptionalInt.of(2)).build())
            .build();

    var cmd = command(request(decision).build(), "copy");

    assertThat(cmd)
        .containsSequence(
            "-map",
            "0:0",
            "-map",
            "1:2?",
            "-map",
            "-1:s",
            "-map",
            "-1:d",
            "-map",
            "-1:t",
            "-map",
            "-1:disp:attached_pic",
            "-map_metadata");
  }

  // A Matroska demuxer that discards the video seeks by the audio and drops audio blocks after a
  // seek, and an MPEG-TS input that uses the audio alone starts its timeline at the audio's start,
  // so the audio's input keeps its video in use, as the one input did.
  @Test
  @DisplayName(
      "Should keep the audio input's video in use through a copy to FFmpeg's null muxer when a"
          + " copy encodes its audio")
  void shouldKeepTheAudioInputsVideoInUseThroughANullCopyWhenACopyEncodesItsAudio() {
    var cmd =
        command(request(TranscodeMode.AUDIO_TRANSCODE).startSequenceNumber(5).build(), "copy");

    assertThat(cmd.subList(cmd.indexOf("pipe:2") + 1, cmd.size()))
        .containsExactly(
            "-map",
            "1:0",
            "-c",
            "copy",
            "-map_metadata",
            "-1",
            "-map_chapters",
            "-1",
            "-f",
            "null",
            "-");
  }

  // tpad repeats the last picture once its input ends, and a demuxer ends every stream of its
  // input at the end of the whole file, so the video reads from an input that no audio encode
  // holds back.
  @Test
  @DisplayName(
      "Should read the encoded audio from a second input of the source, seeked as the first and"
          + " placed on its timeline, when an encode holds the last frame")
  void shouldReadTheEncodedAudioFromASecondInputSeekedAsTheFirstWhenAnEncodeHoldsTheLastFrame() {
    var cmd =
        command(
            heldAndPadded(TranscodeMode.FULL_TRANSCODE)
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ofSeconds(54)))
                .build(),
            "libx264");

    assertThat(cmd.stream().filter("-i"::equals)).hasSize(2);
    assertThat(cmd)
        .containsSequence(
            "-ss",
            "54",
            "-noaccurate_seek",
            "-i",
            "/media/movie.mkv",
            "-isync",
            "0",
            "-ss",
            "54",
            "-noaccurate_seek",
            "-i",
            "/media/movie.mkv");
  }

  @Test
  @DisplayName(
      "Should map the video and the audio from one filter graph of both inputs, which takes the"
          + " audio from a graph of the audio's filters, and copy the first input's streams to the"
          + " framecrc when an encode holds the last frame")
  void
      shouldMapBothOutputsOfOneFilterGraphFedByAGraphOfTheAudiosFiltersAndCopyTheFirstInputsStreamsWhenAnEncodeHoldsIt() {
    var cmd = command(heldAndPadded(TranscodeMode.FULL_TRANSCODE).build(), "libx264");

    assertThat(heldAudioGraph(cmd)).startsWith("[1:a:0]").endsWith("[filtered_held_audio]");
    assertThat(heldVideoGraph(cmd)).startsWith("[0:0]").endsWith(HELD_VIDEO_GRAPH_OUTPUTS);
    assertThat(cmd)
        .containsSequence("-map", "[held_video]", "-map", "[held_audio]")
        .containsSequence("-map", "0:0", "-map", "0:a:0", "-map", "0:a:0", "-c", "copy")
        .doesNotContain("1:a:0", "-0:s");
  }

  @Test
  @DisplayName(
      "Should read the named audio stream from the second input when an encode holds the last"
          + " frame and the worker has read that stream's audio")
  void shouldReadTheNamedAudioStreamFromTheSecondInputWhenTheWorkerHasReadItsAudio() {
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .videoDecision(
                VideoDecisionFixtures.encodeBuilder().holdsLastFrameToAdvertisedEnd(true).build())
            .audioDecision(namedPaddedAac())
            .build();
    var cmd =
        command(
            request(decision)
                .advertisedEnd(Optional.of(Duration.ofSeconds(66)))
                .sourceAudio(Optional.of(SourceAudio.builder().codec("aac").channels(2).build()))
                .build(),
            "libx264");

    assertThat(heldAudioGraph(cmd)).startsWith("[1:2]");
  }

  // An attempt from the start that neither pads nor names its layout filters no audio; the graphs
  // still carry it, so that the audio paces the held pictures. The first graph's output keeps the
  // format of its first frames, so it takes the encoder's input: a source that turns from mono to
  // stereo must not stay mono.
  @Test
  @DisplayName(
      "Should keep the output's channel count as the audio enters the held video's graph when an"
          + " encode from the start holds the last frame and neither pads nor names the audio's"
          + " layout")
  void shouldKeepTheOutputsChannelCountAsTheAudioEntersTheHeldVideosGraphWhenItFiltersNoAudio() {
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .videoDecision(
                VideoDecisionFixtures.encodeBuilder().holdsLastFrameToAdvertisedEnd(true).build())
            .build();
    var cmd =
        command(
            request(decision).advertisedEnd(Optional.of(Duration.ofSeconds(66))).build(),
            "libx264");

    assertThat(heldAudioGraph(cmd))
        .isEqualTo(
            "[1:a:0]anull,aformat=sample_fmts=fltp:sample_rates="
                + AAC_SAMPLE_RATES
                + ":channel_layouts=stereo[filtered_held_audio]");
  }

  // The audio's graph ends in the encoder's input as FFmpeg negotiates it: the sample formats and
  // rates the encoder lists, and the layout FFmpeg gives -ac's count, the encoder's first listed
  // layout of that count: quad(side) for AC-3, 7.1(wide) for ALAC. An encoder outside the table
  // keeps FFmpeg's choice of its input and takes the count's default layout.
  @ParameterizedTest(name = "{1} channels of {0}")
  @CsvSource(
      delimiter = ';',
      value = {
        "aac; 6; [1:a:0]anull,aformat=sample_fmts=fltp:sample_rates=AAC_RATES:channel_layouts=5.1"
            + "[filtered_held_audio]",
        "ac3; 4; [1:a:0]anull,aformat=sample_fmts=fltp:sample_rates=48000|44100|32000"
            + ":channel_layouts=quad(side)[filtered_held_audio]",
        "eac3; 6; [1:a:0]anull,aformat=sample_fmts=fltp:sample_rates=48000|44100|32000"
            + ":channel_layouts=5.1(side)[filtered_held_audio]",
        "alac; 8; [1:a:0]anull,aformat=sample_fmts=s32p|s16p:channel_layouts=7.1(wide)"
            + "[filtered_held_audio]",
        "libmp3lame; 2; [1:a:0]anull,aformat=channel_layouts=2c[filtered_held_audio]"
      })
  @DisplayName(
      "Should end the audio's graph in the encoder's input when an encode holds the last frame and"
          + " names no layout")
  void shouldEndTheAudiosGraphInTheEncodersInputWhenAnEncodeHoldsAndNamesNoLayout(
      String codec, int channels, String graph) {
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .videoDecision(
                VideoDecisionFixtures.encodeBuilder().holdsLastFrameToAdvertisedEnd(true).build())
            .audioDecision(
                audio(TranscodeMode.FULL_TRANSCODE).codec(codec).channels(channels).build())
            .build();
    var cmd =
        command(
            request(decision).advertisedEnd(Optional.of(Duration.ofSeconds(66))).build(),
            "libx264");

    assertThat(heldAudioGraph(cmd)).isEqualTo(graph.replace("AAC_RATES", AAC_SAMPLE_RATES));
  }

  // A Matroska demuxer that discards the video after a seek drops every audio block until one
  // passes the seek's cue, laced frames that reach past the first segment's start among them, so
  // the audio's input keeps its video in use, as the one input did.
  @Test
  @DisplayName(
      "Should keep the audio input's video in use through a copy to FFmpeg's null muxer when an"
          + " encode holds the last frame and encodes its audio")
  void shouldKeepTheAudioInputsVideoInUseThroughANullCopyWhenAnEncodeHoldsTheLastFrame() {
    var cmd =
        command(
            heldAndPadded(TranscodeMode.FULL_TRANSCODE)
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ofSeconds(54)))
                .build(),
            "libx264");

    assertThat(cmd.subList(cmd.indexOf("pipe:2") + 1, cmd.size()))
        .containsExactly(
            "-map",
            "1:0",
            "-c",
            "copy",
            "-map_metadata",
            "-1",
            "-map_chapters",
            "-1",
            "-f",
            "null",
            "-");
  }

  // The worker reads a named stream's facts only for a job that names its output layout. Without
  // them, the stream may not be audio, so the optional map lets the producer refuse the output.
  @Test
  @DisplayName(
      "Should keep one input and the optional map of the named audio stream when an encode holds"
          + " the last frame and the worker has not read that stream")
  void shouldKeepOneInputAndTheOptionalMapWhenTheWorkerHasNotReadTheNamedStream() {
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .videoDecision(
                VideoDecisionFixtures.encodeBuilder().holdsLastFrameToAdvertisedEnd(true).build())
            .audioDecision(namedPaddedAac())
            .build();
    var cmd =
        command(
            request(decision).advertisedEnd(Optional.of(Duration.ofSeconds(66))).build(),
            "libx264");

    assertThat(cmd.stream().filter("-i"::equals)).hasSize(1);
    assertThat(cmd).containsSequence("-map", "0:2?").doesNotContain("-filter_complex", "-isync");
  }

  @Test
  @DisplayName(
      "Should hold no frame and pad no audio when an encode carries no early-end instruction")
  void shouldHoldNoFrameAndPadNoAudioWhenAnEncodeCarriesNoEarlyEndInstruction() {
    var cmd =
        command(request(TranscodeMode.FULL_TRANSCODE).startSequenceNumber(10).build(), "libx264");

    assertThat(cmd).isNotEmpty().noneMatch(argument -> argument.contains("apad"));
    assertThat(videoFilter(cmd)).doesNotContain("tpad", "end_pts");
  }

  @Test
  @DisplayName(
      "Should pad the source's audio in the encode and hold the frame after the encode's start trim"
          + " when a profile 5 encode holds and pads")
  void
      shouldPadTheSourcesAudioInTheEncodeAndHoldAfterTheStartTrimWhenAProfile5EncodeHoldsAndPads() {
    var pipe =
        rpuMovingPipe(
            builder.buildPipeline(
                job(
                    heldAndPaddedProfile5()
                        .startSequenceNumber(10)
                        .seekPosition(Optional.of(Duration.ofSeconds(54)))
                        .build(),
                    "libx264")));

    assertThat(pipe.copyCommand())
        .containsSequence("-ss", "54", "-noaccurate_seek", "-i")
        .doesNotContain("-af");
    assertThat(pipe.encodeCommand())
        .containsSequence("pipe:0", "-ss", "54", "-noaccurate_seek", "-i")
        .containsSequence(
            "-af",
            AAC_STEREO_INPUT
                + "asetpts='PTS+"
                + aacShift("5")
                + "',apad,asetpts='if(isnan(PTS),60/TB+N/SR/TB,PTS)',atrim=start=60"
                + ",asetpts='PTS-"
                + aacShift("5")
                + "',atrim=end=67");
    assertThat(videoFilter(pipe.encodeCommand()))
        .startsWith("setparams=colorspace=unknown,scale=")
        .endsWith(
            ",fps=24000/1001:eof_action=pass,tpad=stop=-1:stop_mode=clone,trim=start_pts=1295:end_pts=1583");
  }

  // The copy keeps the pictures that the source's own markings, such as an MP4 edit list, place
  // before zero, which the FFmpeg that decodes the source would discard.
  @Test
  @DisplayName(
      "Should trim the encode of the copy at zero after the hold when a profile 5 encode that holds"
          + " the last frame starts at zero")
  void shouldTrimTheEncodeOfTheCopyAtZeroAfterTheHoldWhenAProfile5EncodeThatHoldsStartsAtZero() {
    var pipe =
        rpuMovingPipe(builder.buildPipeline(job(heldAndPaddedProfile5().build(), "libx264")));

    assertThat(videoFilter(pipe.encodeCommand()))
        .startsWith("setparams=colorspace=unknown,scale=")
        .endsWith(
            ",fps=24000/1001:eof_action=pass,tpad=stop=-1:stop_mode=clone,trim=start=0:end_pts=1583");
  }

  // The encode of a profile 5 source's copy reads the copy's video on its standard input and the
  // renditions from the source, an input of its own, so each encoded rendition keeps its filters
  // on its own stream of the output.
  @Test
  @DisplayName(
      "Should filter an encoded rendition on its own stream of the output when a profile 5 encode"
          + " that holds its last frame encodes it beside a copied one")
  void shouldFilterAnEncodedRenditionOnItsOwnStreamWhenAProfile5EncodeThatHoldsEncodesOne() {
    var renditions =
        AudioRenditions.builder()
            .renditions(
                List.of(
                    AudioRendition.builder()
                        .streamIndex(1)
                        .decision(copiedAudioBuilder("aac").build())
                        .build(),
                    AudioRendition.builder().streamIndex(2).decision(paddedAac()).build()))
            .defaultTrackStreamIndex(1)
            .build();
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .videoDecision(
                profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE)
                    .holdsLastFrameToAdvertisedEnd(true)
                    .build())
            .audioDecision(NO_AUDIO)
            .audioRenditions(Optional.of(renditions))
            .build();
    var request = request(decision).advertisedEnd(Optional.of(Duration.ofSeconds(66))).build();

    var pipe = rpuMovingPipe(builder.buildPipeline(job(request, "libx264")));

    assertThat(pipe.encodeCommand())
        .containsSequence("-map", "0:v:0", "-map", "1:1?", "-map", "1:2?")
        .containsSequence("-c:a:0", "copy")
        .contains("-filter:a:1")
        .doesNotContain("-filter_complex", "-af", "-filter:a:0");
    assertThat(videoFilter(pipe.encodeCommand())).contains("tpad=stop=-1:stop_mode=clone");
  }

  @Test
  @DisplayName(
      "Should pad the libopus audio of the encoding FFmpeg when a profile 5 encode pads Opus audio")
  void shouldPadTheLibopusAudioOfTheEncodingFfmpegWhenAProfile5EncodePadsOpusAudio() {
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .videoDecision(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE).build())
            .audioDecision(
                AudioDecision.builder()
                    .mode(AudioMode.TRANSCODE)
                    .codec("opus")
                    .channels(2)
                    .bitrate(128_000L)
                    .padsWithSilenceToAdvertisedEnd(true)
                    .build())
            .build();
    var pipe =
        rpuMovingPipe(
            builder.buildPipeline(
                job(
                    request(decision).advertisedEnd(Optional.of(Duration.ofSeconds(66))).build(),
                    "libx264")));

    assertThat(pipe.copyCommand()).doesNotContain("-af");
    assertThat(pipe.encodeCommand())
        .containsSequence(
            "-af",
            "aformat=sample_fmts=s16|flt:sample_rates=48000|24000|16000|12000|8000"
                + ":channel_layouts=stereo,apad,asetpts='if(isnan(PTS),0/TB+N/SR/TB,PTS)',atrim=start=0:end=67",
            "-c:a",
            "libopus");
  }

  // A profile 5 encode whose RPU starts its sample, which holds the last frame and pads its AAC
  // audio up to an advertised end of 66 s.
  private static TranscodeRequest.TranscodeRequestBuilder heldAndPaddedProfile5() {
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .videoDecision(
                profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE)
                    .holdsLastFrameToAdvertisedEnd(true)
                    .build())
            .audioDecision(paddedAac())
            .build();
    return request(decision).advertisedEnd(Optional.of(Duration.ofSeconds(66)));
  }

  // An encode that holds the last frame and pads its audio up to an advertised end of 66 s, the
  // end of the request's 11 segments of 6 s.
  private static TranscodeRequest.TranscodeRequestBuilder heldAndPadded(TranscodeMode mode) {
    var decision = decision(mode).audioDecision(paddedAac());
    if (mode.encodesVideo()) {
      decision.videoDecision(
          VideoDecisionFixtures.encodeBuilder().holdsLastFrameToAdvertisedEnd(true).build());
    }

    return request(decision.build()).advertisedEnd(Optional.of(Duration.ofSeconds(66)));
  }

  private static TranscodeRequest paddedAudio(String codec, int channels) {
    var audio =
        AudioDecision.builder()
            .mode(AudioMode.TRANSCODE)
            .codec(codec)
            .channels(channels)
            .bitrate(192_000L)
            .padsWithSilenceToAdvertisedEnd(true)
            .build();
    return request(decision(TranscodeMode.AUDIO_TRANSCODE).audioDecision(audio).build())
        .advertisedEnd(Optional.of(Duration.ofSeconds(66)))
        .build();
  }

  private static AudioDecision namedPaddedAac() {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .streamIndex(OptionalInt.of(2))
        .codec("aac")
        .channels(2)
        .bitrate(128_000L)
        .padsWithSilenceToAdvertisedEnd(true)
        .build();
  }

  private static AudioDecision paddedAac() {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec("aac")
        .channels(2)
        .bitrate(128_000L)
        .padsWithSilenceToAdvertisedEnd(true)
        .build();
  }

  private static VideoDecision.Encode.EncodeBuilder profile5Encode(
      DolbyVisionRpuPlacement rpuPlacement) {
    return VideoDecisionFixtures.encodeBuilder()
        .sourceCodecFamily(Optional.of(CodecFamily.HEVC))
        .sourceDynamicRange(profile5(rpuPlacement))
        .sourcePacketsCarryPresentationTimes(true);
  }

  private static VideoDynamicRange profile5(DolbyVisionRpuPlacement rpuPlacement) {
    return new VideoDynamicRange(
        CompatibleBase.NONE, Presence.ABSENT, dolbyVisionPresent(rpuPlacement));
  }

  private static VideoDynamicRange.DolbyVision.Present dolbyVisionPresent(
      DolbyVisionRpuPlacement rpuPlacement) {
    return new VideoDynamicRange.DolbyVision.Present(
        Optional.empty(), Presence.PRESENT, rpuPlacement);
  }

  private static FfmpegPipeline.RpuMovingPipe rpuMovingPipe(FfmpegPipeline pipeline) {
    return assertThat(pipeline)
        .asInstanceOf(InstanceOfAssertFactories.type(FfmpegPipeline.RpuMovingPipe.class))
        .actual();
  }
}
