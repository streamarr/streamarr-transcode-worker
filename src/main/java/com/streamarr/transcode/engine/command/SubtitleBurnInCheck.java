package com.streamarr.transcode.engine.command;

import com.streamarr.transcode.engine.HdrTransfer;
import com.streamarr.transcode.engine.OutputFrameRate;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The worker's own test of burning in an image subtitle on one kind of picture: a square white
 * canvas, transparent in its upper half, drawn on a black 64x48 picture through the filters that a
 * job's command draws a subtitle with, and the first frame written as raw planar 4:2:0 video.
 * FFmpeg passes when the samples that the test reads show the canvas fitted on the picture: its
 * opaque half at the white that a subtitle's white becomes in the picture's range, the picture
 * untouched under its transparent half and beside it, and no colour. A fitted canvas keeps its
 * shape: it takes the picture's height and lies centred, 48 samples wide. The test decodes no
 * subtitle.
 */
public final class SubtitleBurnInCheck {

  private static final int WIDTH = 64;
  private static final int HEIGHT = 48;
  private static final int LUMA_SAMPLES = WIDTH * HEIGHT;
  private static final int CHROMA_SAMPLES = LUMA_SAMPLES / 4;
  private static final OutputFrameRate FRAME_RATE = new OutputFrameRate(24, 1);
  private static final String PICTURE =
      "color=black:size=" + WIDTH + "x" + HEIGHT + ":rate=" + FRAME_RATE.ffmpegArgument();
  // FFmpeg hands a filter graph an image subtitle as full-range RGB with an alpha channel, timed
  // in microseconds. The padding above the opaque half is white too, so that only its alpha keeps
  // it off the picture.
  private static final String CANVAS =
      "color=white:size=64x32:rate="
          + FRAME_RATE.ffmpegArgument()
          + ",format=bgra,pad=64:64:0:32:color=white@0,settb=AVTB";
  private static final String CHECKED = "[checked]";
  // The fitted canvas covers columns 8 to 55, and its opaque half the rows from 24 down. The
  // scaler blends the rows where the halves meet, so the sampled rows lie away from them.
  private static final List<Integer> ROWS_OF_THE_TRANSPARENT_HALF = List.of(2, 20);
  private static final List<Integer> ROWS_OF_THE_OPAQUE_HALF = List.of(27, 45);
  private static final List<Integer> ROWS_OF_BOTH_HALVES = List.of(2, 20, 27, 45);
  private static final List<Integer> COLUMNS_OF_THE_CANVAS = List.of(8, 32, 55);
  private static final List<Integer> COLUMNS_BESIDE_THE_CANVAS = List.of(7, 56);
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

  private final boolean tenBit;
  private final Optional<HdrTransfer> hdrTransfer;

  /**
   * @param tenBit whether the picture has 10 bits
   * @param hdrTransfer the transfer of a PQ or HLG picture; empty for a BT.709 picture
   */
  private SubtitleBurnInCheck(boolean tenBit, Optional<HdrTransfer> hdrTransfer) {
    this.tenBit = tenBit;
    this.hdrTransfer = hdrTransfer;
  }

  private record Sample(int row, int column) {}

  /** One test for each kind of picture that a job's command draws a subtitle on. */
  public static List<SubtitleBurnInCheck> ofEveryPicture() {
    return List.of(
        new SubtitleBurnInCheck(false, Optional.empty()),
        new SubtitleBurnInCheck(true, Optional.empty()),
        new SubtitleBurnInCheck(true, Optional.of(HdrTransfer.PQ)),
        new SubtitleBurnInCheck(true, Optional.of(HdrTransfer.HLG)));
  }

  /** FFmpeg's arguments after its path. */
  public List<String> arguments() {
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

  /** Whether FFmpeg's output is one frame whose samples show the canvas fitted as a subtitle. */
  public boolean passes(byte[] output) {
    if (output.length != (LUMA_SAMPLES + 2 * CHROMA_SAMPLES) * bytesPerSample()) {
      return false;
    }

    return samples(ROWS_OF_THE_OPAQUE_HALF, COLUMNS_OF_THE_CANVAS)
            .allMatch(sample -> shows(output, sample, white()))
        && samples(ROWS_OF_THE_TRANSPARENT_HALF, COLUMNS_OF_THE_CANVAS)
            .allMatch(sample -> shows(output, sample, black()))
        && samples(ROWS_OF_BOTH_HALVES, COLUMNS_BESIDE_THE_CANVAS)
            .allMatch(sample -> shows(output, sample, black()));
  }

  private static Stream<Sample> samples(List<Integer> rows, List<Integer> columns) {
    return rows.stream().flatMap(row -> columns.stream().map(column -> new Sample(row, column)));
  }

  // The luma plane comes first, row by row, then the two colour difference planes at half the
  // width and half the height. A sample without colour has both colour differences at mid-range.
  private boolean shows(byte[] frame, Sample sample, int luma) {
    var colourDifference = LUMA_SAMPLES + sample.row() / 2 * (WIDTH / 2) + sample.column() / 2;
    return isNear(valueAt(frame, sample.row() * WIDTH + sample.column()), luma)
        && isNear(valueAt(frame, colourDifference), midRange())
        && isNear(valueAt(frame, colourDifference + CHROMA_SAMPLES), midRange());
  }

  private boolean isNear(int value, int expected) {
    var tolerance = TOLERANCE_8_BIT;
    if (tenBit) {
      tolerance = TOLERANCE_10_BIT;
    }

    return Math.abs(value - expected) <= tolerance;
  }

  private int valueAt(byte[] frame, int sample) {
    if (!tenBit) {
      return Byte.toUnsignedInt(frame[sample]);
    }

    return Short.toUnsignedInt(
        ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).getShort(sample * 2));
  }

  private int midRange() {
    if (!tenBit) {
      return 128;
    }

    return 512;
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
