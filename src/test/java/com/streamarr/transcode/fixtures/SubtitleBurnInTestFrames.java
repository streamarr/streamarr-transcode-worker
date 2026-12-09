package com.streamarr.transcode.fixtures;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Optional;

/**
 * The frames that FFmpeg writes for the worker's burn-in tests, for an FFmpeg that a test scripts.
 * A burn-in test draws a square white canvas on a black 64x48 picture as a job's command draws a
 * subtitle, and writes the first frame as raw planar 4:2:0 video. Fitted, the canvas keeps its
 * shape: it takes the picture's height and lies centred, 48 samples wide.
 */
public final class SubtitleBurnInTestFrames {

  private static final int WIDTH = 64;
  private static final int HEIGHT = 48;
  private static final int FITTED_LEFT = 8;
  private static final int FITTED_RIGHT = 56;

  private SubtitleBurnInTestFrames() {}

  /**
   * A kind of picture that a job's command draws a subtitle on, with the luma of its black and of
   * the white that a subtitle's white becomes: video white for BT.709, and the HDR reference white
   * of BT.2408 for PQ (58 % of the signal) and HLG (75 %).
   */
  public enum Picture {
    SDR_8_BIT(8, 16, 235),
    SDR_10_BIT(10, 64, 940),
    PQ(10, 64, 573),
    HLG(10, 64, 721);

    private final int bitDepth;
    private final int black;
    private final int white;

    Picture(int bitDepth, int black, int white) {
      this.bitDepth = bitDepth;
      this.black = black;
      this.white = white;
    }
  }

  /** The kind of picture that a burn-in test's command draws on; empty for any other command. */
  public static Optional<Picture> pictureOf(List<String> command) {
    var graph = command.indexOf("-filter_complex") + 1;
    if (graph == 0 || !command.get(graph).contains("[burn_in_subtitle]")) {
      return Optional.empty();
    }

    var filters = command.get(graph);
    if (filters.contains("out_transfer=smpte2084")) {
      return Optional.of(Picture.PQ);
    }

    if (filters.contains("out_transfer=arib-std-b67")) {
      return Optional.of(Picture.HLG);
    }

    if (filters.contains("yuva420p10le")) {
      return Optional.of(Picture.SDR_10_BIT);
    }

    return Optional.of(Picture.SDR_8_BIT);
  }

  /** The frame of a build that burns in: the canvas fitted, at the picture's white. */
  public static byte[] fitted(Picture picture) {
    return fittedWithWhite(picture, picture.white);
  }

  /** The fitted canvas drawn at another luma than the picture's white. */
  public static byte[] fittedWithWhite(Picture picture, int white) {
    return frame(picture, white, FITTED_LEFT, FITTED_RIGHT);
  }

  /** The canvas stretched over the whole picture. */
  public static byte[] stretched(Picture picture) {
    return frame(picture, picture.white, 0, WIDTH);
  }

  /** The picture alone. */
  public static byte[] withoutACanvas(Picture picture) {
    return frame(picture, picture.white, 0, 0);
  }

  // The luma plane, white from the left column up to the right one, then both chroma planes at
  // their neutral value.
  private static byte[] frame(Picture picture, int white, int left, int right) {
    var bytesPerSample = (picture.bitDepth + 7) / 8;
    var frame =
        ByteBuffer.allocate(WIDTH * HEIGHT * 3 / 2 * bytesPerSample).order(ByteOrder.LITTLE_ENDIAN);
    for (var sample = 0; sample < WIDTH * HEIGHT; sample++) {
      var column = sample % WIDTH;
      var luma = picture.black;
      if (column >= left && column < right) {
        luma = white;
      }

      put(frame, picture, luma);
    }

    for (var sample = 0; sample < WIDTH * HEIGHT / 2; sample++) {
      put(frame, picture, 1 << (picture.bitDepth - 1));
    }

    return frame.array();
  }

  private static void put(ByteBuffer frame, Picture picture, int sample) {
    if (picture.bitDepth > 8) {
      frame.putShort((short) sample);
      return;
    }

    frame.put((byte) sample);
  }
}
