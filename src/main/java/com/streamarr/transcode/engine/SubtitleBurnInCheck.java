package com.streamarr.transcode.engine;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The worker's own test of burning in an image subtitle on one kind of picture: a square white
 * canvas drawn on a black 64x48 picture through the filters that a job's command draws a subtitle
 * with, and the first frame written as raw planar 4:2:0 video. FFmpeg passes when the canvas lies
 * fitted on the picture, at the white that a subtitle's white becomes in the picture's range, and
 * the picture beside it stays black. A fitted canvas keeps its shape: it takes the picture's height
 * and lies centred, 48 samples wide.
 *
 * @param tenBit whether the picture has 10 bits
 * @param hdrTransfer the transfer of a PQ or HLG picture; empty for a BT.709 picture
 */
record SubtitleBurnInCheck(boolean tenBit, Optional<HdrTransfer> hdrTransfer) {

  private static final int WIDTH = 64;
  private static final int HEIGHT = 48;
  private static final OutputFrameRate FRAME_RATE = new OutputFrameRate(24, 1);
  private static final String PICTURE =
      "color=black:size=" + WIDTH + "x" + HEIGHT + ":rate=" + FRAME_RATE.ffmpegArgument();
  // FFmpeg hands a filter graph an image subtitle as full-range RGB with an alpha channel, timed
  // in microseconds.
  private static final String CANVAS =
      "color=white:size=64x64:rate=" + FRAME_RATE.ffmpegArgument() + ",format=bgra,settb=AVTB";
  private static final String CHECKED = "[checked]";
  // The centre lies inside the fitted canvas. A column left of the fitted canvas lies inside a
  // stretched one.
  private static final int ROW = HEIGHT / 2;
  private static final int COLUMN_INSIDE_THE_CANVAS = WIDTH / 2;
  private static final int COLUMN_BESIDE_THE_CANVAS = 2;
  // Limited-range luma: 8-bit BT.709, 10-bit BT.709, and the HDR reference white of BT.2408, which
  // is 58 % of the PQ signal and 75 % of the HLG signal.
  private static final int BLACK_8_BIT = 16;
  private static final int WHITE_8_BIT = 235;
  private static final int BLACK_10_BIT = 64;
  private static final int WHITE_10_BIT = 940;
  private static final int PQ_REFERENCE_WHITE = 573;
  private static final int HLG_REFERENCE_WHITE = 721;
  // Rounding in the conversion moves a sample by a step or two; the next wrong value, a white at
  // the transfer's peak, lies more than 200 steps away.
  private static final int TOLERANCE_8_BIT = 2;
  private static final int TOLERANCE_10_BIT = 8;

  /** One test for each kind of picture that a job's command draws a subtitle on. */
  static List<SubtitleBurnInCheck> ofEveryPicture() {
    return List.of(
        new SubtitleBurnInCheck(false, Optional.empty()),
        new SubtitleBurnInCheck(true, Optional.empty()),
        new SubtitleBurnInCheck(true, Optional.of(HdrTransfer.PQ)),
        new SubtitleBurnInCheck(true, Optional.of(HdrTransfer.HLG)));
  }

  /** FFmpeg's arguments after its path. */
  List<String> arguments() {
    var overlay =
        SubtitleOverlay.builder()
            .subtitleInput("1:v")
            .frameRate(FRAME_RATE)
            .tenBit(tenBit)
            .hdrTransfer(hdrTransfer);
    var arguments =
        new ArrayList<>(List.of("-nostdin", "-v", "quiet", "-f", "lavfi", "-i", PICTURE));
    arguments.addAll(SubtitleOverlay.inputTiming());
    arguments.addAll(
        List.of(
            "-f",
            "lavfi",
            "-i",
            CANVAS,
            "-filter_complex",
            "[0:v]format=" + pictureFormat() + "," + overlay.build().filters() + CHECKED,
            "-map",
            CHECKED,
            "-frames:v",
            "1",
            "-f",
            "rawvideo",
            "pipe:1"));
    return List.copyOf(arguments);
  }

  /** Whether FFmpeg's output is one frame with the canvas fitted on it at the picture's white. */
  boolean passes(byte[] output) {
    if (output.length != WIDTH * HEIGHT * 3 / 2 * bytesPerSample()) {
      return false;
    }

    return isNear(lumaAt(output, COLUMN_INSIDE_THE_CANVAS), white())
        && isNear(lumaAt(output, COLUMN_BESIDE_THE_CANVAS), black());
  }

  private boolean isNear(int luma, int expected) {
    var tolerance = TOLERANCE_8_BIT;
    if (tenBit) {
      tolerance = TOLERANCE_10_BIT;
    }

    return Math.abs(luma - expected) <= tolerance;
  }

  // The luma plane comes first, row by row.
  private int lumaAt(byte[] frame, int column) {
    var sample = (ROW * WIDTH + column) * bytesPerSample();
    if (!tenBit) {
      return Byte.toUnsignedInt(frame[sample]);
    }

    return Short.toUnsignedInt(
        ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).getShort(sample));
  }

  private int white() {
    if (!tenBit) {
      return WHITE_8_BIT;
    }

    return hdrTransfer
        .map(
            transfer ->
                switch (transfer) {
                  case PQ -> PQ_REFERENCE_WHITE;
                  case HLG -> HLG_REFERENCE_WHITE;
                })
        .orElse(WHITE_10_BIT);
  }

  private int black() {
    if (!tenBit) {
      return BLACK_8_BIT;
    }

    return BLACK_10_BIT;
  }

  private int bytesPerSample() {
    if (!tenBit) {
      return 1;
    }

    return 2;
  }

  private String pictureFormat() {
    if (!tenBit) {
      return "yuv420p";
    }

    return "yuv420p10le";
  }
}
