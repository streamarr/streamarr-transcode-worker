package com.streamarr.transcode.engine.command;

import com.streamarr.transcode.engine.ChromaSubsampling;
import com.streamarr.transcode.engine.CodecFamily;
import com.streamarr.transcode.engine.EncodeFeature;
import com.streamarr.transcode.engine.PictureFormat;
import com.streamarr.transcode.engine.PlannedCopyOutput;
import com.streamarr.transcode.engine.StaticHdrMetadata;
import com.streamarr.transcode.engine.VideoCodecProfile;
import com.streamarr.transcode.engine.VideoCodecTier;
import com.streamarr.transcode.engine.VideoDecision;
import com.streamarr.transcode.engine.VideoDynamicRange;
import com.streamarr.transcode.engine.fmp4.EncodeOutputCheck;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The worker's own test encode of one encode feature with one encoder: one frame scaled to a height
 * of 240 through the filters and encoder arguments that a job's command uses, written as fragmented
 * MP4. NVENC refuses a frame smaller than 144x144, and its default bitrate needs HEVC level 3. The
 * encoder passes when its initialization segment declares 10-bit 4:2:0 and, for an HDR feature, the
 * BT.2020 colour description of its transfer.
 */
public final class EncodeFeatureCheck {

  private static final String LAVFI_SOURCE = "color=size=320x240:rate=24";
  // The scale that a job's command runs before its format filters.
  private static final int HEIGHT = 240;
  private static final String SCALE = "scale=-2:" + HEIGHT + ",";
  private static final int TEST_HEVC_LEVEL = 30;
  private static final int TEST_AV1_LEVEL = 20;
  private static final PictureFormat TEN_BIT_420 =
      new PictureFormat(10, ChromaSubsampling.CHROMA_420);
  // Decision 173's fallback, which a job without the source's own values carries.
  private static final StaticHdrMetadata FALLBACK_METADATA =
      new StaticHdrMetadata(
          PlannedCopyOutput.MasteringDisplay.builder()
              .red(new PlannedCopyOutput.Chromaticity(34000, 16000))
              .green(new PlannedCopyOutput.Chromaticity(13250, 34500))
              .blue(new PlannedCopyOutput.Chromaticity(7500, 3000))
              .whitePoint(new PlannedCopyOutput.Chromaticity(15635, 16450))
              .maxLuminance(10_000_000)
              .minLuminance(1)
              .build(),
          new PlannedCopyOutput.ContentLightLevel(0, 0));

  private final EncodeFeature feature;
  private final VideoDecision.Encode encode;
  private final boolean onTheGpu;

  private EncodeFeatureCheck(EncodeFeature feature, CodecFamily family, boolean onTheGpu) {
    this.feature = feature;
    this.onTheGpu = onTheGpu;
    var output = outputOf(feature);
    this.encode =
        VideoDecision.Encode.builder()
            .sourceCodecFamily(Optional.empty())
            .sourceDynamicRange(sourceOf(feature, output))
            .outputDynamicRange(output)
            .codecProfile(
                family == CodecFamily.HEVC
                    ? VideoCodecProfile.HEVC_MAIN_10
                    : VideoCodecProfile.AV1_MAIN)
            .tier(Optional.of(VideoCodecTier.MAIN))
            .level(family == CodecFamily.HEVC ? TEST_HEVC_LEVEL : TEST_AV1_LEVEL)
            .codecString("")
            .outputPictureFormat(TEN_BIT_420)
            .staticHdrMetadata(
                output.compatibleBase() == VideoDynamicRange.CompatibleBase.PQ
                    ? Optional.of(FALLBACK_METADATA)
                    : Optional.empty())
            .build();
  }

  /** The test encode of the feature with an encoder of the codec family, HEVC or AV1. */
  public static EncodeFeatureCheck of(EncodeFeature feature, CodecFamily family) {
    if (family == CodecFamily.H264) {
      throw new IllegalArgumentException("H.264 encodes only 8-bit SDR");
    }

    return new EncodeFeatureCheck(feature, family, false);
  }

  /**
   * The test encode of the Dolby Vision reshape whose decode, scale and reshape run on the GPU: the
   * hardware decoder reads the test frame, and the GPU filters of a job's command hand the encoder
   * its frames.
   */
  public static EncodeFeatureCheck ofGpuDolbyVisionReshape(CodecFamily family) {
    return new EncodeFeatureCheck(EncodeFeature.DOLBY_VISION_TO_PQ, family, true);
  }

  /**
   * FFmpeg's arguments after its path.
   *
   * @param dolbyVisionFrame the one-frame Dolby Vision profile 5 input of the reshape's test
   */
  public List<String> arguments(String encoder, Path dolbyVisionFrame) {
    var arguments = new ArrayList<>(List.of("-nostdin", "-v", "quiet"));
    if (onTheGpu) {
      arguments.addAll(FfmpegCommandBuilder.GPU_DECODE_OPTIONS);
    }

    if (feature == EncodeFeature.DOLBY_VISION_TO_PQ) {
      arguments.addAll(List.of("-i", dolbyVisionFrame.toString()));
    } else {
      arguments.addAll(List.of("-f", "lavfi", "-i", LAVFI_SOURCE));
    }

    arguments.addAll(List.of("-frames:v", "1", "-an", "-vf", filters(encoder)));
    arguments.addAll(FfmpegCommandBuilder.encoderArguments(encoder, encode));
    arguments.addAll(FfmpegCommandBuilder.frameTypeOptions(encoder));
    arguments.addAll(
        List.of(
            "-f",
            "mp4",
            "-movflags",
            String.join("+", FfmpegCommandBuilder.MP4_MOVFLAGS),
            "pipe:1"));
    return List.copyOf(arguments);
  }

  private String filters(String encoder) {
    if (onTheGpu) {
      return FfmpegCommandBuilder.gpuDolbyVisionReshapeFilters(encoder, encode, HEIGHT);
    }

    return SCALE + FfmpegCommandBuilder.videoFormat(encoder, encode);
  }

  /** Whether FFmpeg's output declares the feature's picture format and colour description. */
  public boolean passes(byte[] output) {
    return EncodeOutputCheck.passes(output, TEN_BIT_420, encode.outputDynamicRange());
  }

  // The reshape's source is Dolby Vision without a compatible base; every other test encodes a
  // source of its output's range.
  private static VideoDynamicRange sourceOf(EncodeFeature feature, VideoDynamicRange output) {
    if (feature != EncodeFeature.DOLBY_VISION_TO_PQ) {
      return output;
    }

    return new VideoDynamicRange(
        VideoDynamicRange.CompatibleBase.NONE,
        VideoDynamicRange.Presence.ABSENT,
        new VideoDynamicRange.DolbyVision.Present(
            Optional.empty(),
            VideoDynamicRange.Presence.PRESENT,
            VideoDynamicRange.DolbyVisionRpuPlacement.AFTER_OWN_PICTURE));
  }

  private static VideoDynamicRange outputOf(EncodeFeature feature) {
    var base =
        switch (feature) {
          case TEN_BIT -> VideoDynamicRange.CompatibleBase.SDR;
          case PQ, DOLBY_VISION_TO_PQ -> VideoDynamicRange.CompatibleBase.PQ;
          case HLG -> VideoDynamicRange.CompatibleBase.HLG;
        };
    return new VideoDynamicRange(
        base, VideoDynamicRange.Presence.ABSENT, new VideoDynamicRange.DolbyVision.Absent());
  }
}
