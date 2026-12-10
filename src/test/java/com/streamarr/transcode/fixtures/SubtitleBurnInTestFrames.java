package com.streamarr.transcode.fixtures;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * The frames that FFmpeg writes for the worker's burn-in tests, for an FFmpeg that a test scripts.
 * A burn-in test draws a square white canvas, transparent in its upper half, on a black 64x48
 * picture as a job's command draws a subtitle, and writes the first frame as raw planar 4:2:0
 * video. Fitted, the canvas takes the picture's height and lies centred, 48 samples wide.
 */
public final class SubtitleBurnInTestFrames {

  private static final int WIDTH = 64;
  private static final int HEIGHT = 48;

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
    if (graph == 0 || !command.contains("rawvideo")) {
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

  /**
   * The frame of a build that burns in: the canvas fitted, its opaque lower half at the picture's
   * white, and no colour anywhere. A test changes what a faulty build draws.
   */
  public static Frame.FrameBuilder burnedIn(Picture picture) {
    return Frame.builder()
        .picture(picture)
        .white(picture.white)
        .left(8)
        .right(56)
        .top(HEIGHT / 2)
        .blueDifference(1 << (picture.bitDepth - 1))
        .redDifference(1 << (picture.bitDepth - 1));
  }

  /**
   * One frame: the picture's black, and the canvas's white from the left column up to the right one
   * and from the top row down.
   *
   * @param white the luma of the canvas
   * @param blueDifference the value of every sample of the first colour difference plane
   * @param redDifference the value of every sample of the second colour difference plane
   */
  @Builder
  public record Frame(
      @NonNull Picture picture,
      int white,
      int left,
      int right,
      int top,
      int blueDifference,
      int redDifference) {

    /** The frame as raw planar 4:2:0 video: the luma plane, then both colour difference planes. */
    public byte[] bytes() {
      var bytesPerSample = (picture.bitDepth + 7) / 8;
      var frame =
          ByteBuffer.allocate(WIDTH * HEIGHT * 3 / 2 * bytesPerSample)
              .order(ByteOrder.LITTLE_ENDIAN);
      for (var sample = 0; sample < WIDTH * HEIGHT; sample++) {
        put(frame, lumaAt(sample / WIDTH, sample % WIDTH));
      }

      for (var sample = 0; sample < WIDTH * HEIGHT / 4; sample++) {
        put(frame, blueDifference);
      }

      for (var sample = 0; sample < WIDTH * HEIGHT / 4; sample++) {
        put(frame, redDifference);
      }

      return frame.array();
    }

    private int lumaAt(int row, int column) {
      if (row >= top && column >= left && column < right) {
        return white;
      }

      return picture.black;
    }

    private void put(ByteBuffer frame, int sample) {
      if (picture.bitDepth > 8) {
        frame.putShort((short) sample);
        return;
      }

      frame.put((byte) sample);
    }
  }
}
