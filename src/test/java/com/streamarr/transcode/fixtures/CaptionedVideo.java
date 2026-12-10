package com.streamarr.transcode.fixtures;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Writes an MPEG-TS file of generated H.264 video whose frames carry CEA-608 roll-up captions as
 * A53 caption data in SEI, as a broadcast carries them, with the FFmpeg on PATH. FFmpeg writes no
 * caption SEI from a subtitle input, so this class inserts the SEI into x264's stream itself.
 */
public final class CaptionedVideo {

  /** The video's frame rate, in frames per second. */
  public static final int FRAME_RATE = 30;

  private static final int DURATION_SECONDS = 5;
  private static final int SEI = 6;
  private static final int CODED_SLICE = 1;
  private static final int CODED_IDR_SLICE = 5;
  private static final Pair PADDING = new Pair(0x00, 0x00);
  private static final Pair ROLL_UP_TWO_ROWS = new Pair(0x14, 0x25);
  private static final Pair ROW_15_INDENTED_FOUR_COLUMNS = new Pair(0x14, 0x72);
  private static final Pair CARRIAGE_RETURN = new Pair(0x14, 0x2D);
  private static final Pair ERASE_DISPLAYED_MEMORY = new Pair(0x14, 0x2C);

  private CaptionedVideo() {}

  /**
   * Writes the file, whose first frame sits the given number of seconds into its clock. Caption
   * channel 1 rolls up HELLO, then WORLD, with carriage returns at seconds 2 and 3 and an erase at
   * second 4; every frame from the keyframe one second in carries caption data.
   */
  public static Path write(Path file, long clockStartSeconds)
      throws IOException, InterruptedException {
    return write(file, clockStartSeconds, new Captions(FRAME_RATE, helloThenWorld()));
  }

  /**
   * Writes the file at the start of its clock, with caption data on every frame. Caption channel 1
   * rolls up HELLO at second 1 and erases it at second 2, then rolls up WORLD at second 3 and
   * erases it at second 4.
   */
  public static Path writeWithCaptionDataOnEveryFrame(Path file)
      throws IOException, InterruptedException {
    return write(file, 0, new Captions(0, helloAndWorldAroundAnErase()));
  }

  private static Path write(Path file, long clockStartSeconds, Captions captions)
      throws IOException, InterruptedException {
    var encoded = file.resolveSibling(file.getFileName() + ".x264.h264");
    var captioned = file.resolveSibling(file.getFileName() + ".captioned.h264");
    ffmpeg(
        file,
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc=size=64x36:rate=" + FRAME_RATE + ":duration=" + DURATION_SECONDS,
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-bf",
            "0",
            "-g",
            String.valueOf(FRAME_RATE),
            "-f",
            "h264",
            encoded.toString()));
    Files.write(captioned, withCaptions(Files.readAllBytes(encoded), captions));
    ffmpeg(
        file,
        List.of(
            "-fflags",
            "+genpts",
            "-f",
            "h264",
            "-framerate",
            String.valueOf(FRAME_RATE),
            "-i",
            captioned.toString(),
            "-c",
            "copy",
            "-muxdelay",
            "0",
            "-muxpreload",
            "0",
            "-output_ts_offset",
            String.valueOf(clockStartSeconds),
            "-f",
            "mpegts",
            file.toString()));
    Files.delete(encoded);
    Files.delete(captioned);
    return file;
  }

  // With no B-frames, x264 writes one slice per frame in presentation order.
  private static byte[] withCaptions(byte[] stream, Captions captions) {
    var units = nalUnits(stream);
    var captioned = new ByteArrayOutputStream();
    var frame = 0;
    for (var unit : units) {
      if (unit.isSlice(stream)) {
        captioned.writeBytes(captions.seiBefore(frame));
        frame++;
      }

      captioned.write(stream, unit.start(), unit.end() - unit.start());
    }

    assertThat(frame).as("frames in x264's stream").isEqualTo(FRAME_RATE * DURATION_SECONDS);
    return captioned.toByteArray();
  }

  private static Map<Integer, Pair> helloThenWorld() {
    var pairs = new HashMap<Integer, Pair>();
    place(pairs, FRAME_RATE, rolledUp("HELLO"));
    var world = new ArrayList<>(List.of(CARRIAGE_RETURN, CARRIAGE_RETURN));
    world.addAll(text("WORLD"));
    place(pairs, 2 * FRAME_RATE, world);
    place(pairs, 3 * FRAME_RATE, List.of(CARRIAGE_RETURN, CARRIAGE_RETURN));
    place(pairs, 4 * FRAME_RATE, List.of(ERASE_DISPLAYED_MEMORY, ERASE_DISPLAYED_MEMORY));
    return pairs;
  }

  private static Map<Integer, Pair> helloAndWorldAroundAnErase() {
    var pairs = new HashMap<Integer, Pair>();
    place(pairs, FRAME_RATE, rolledUp("HELLO"));
    place(pairs, 2 * FRAME_RATE, List.of(ERASE_DISPLAYED_MEMORY, ERASE_DISPLAYED_MEMORY));
    place(pairs, 3 * FRAME_RATE, rolledUp("WORLD"));
    place(pairs, 4 * FRAME_RATE, List.of(ERASE_DISPLAYED_MEMORY, ERASE_DISPLAYED_MEMORY));
    return pairs;
  }

  private static List<Pair> rolledUp(String text) {
    var sent = new ArrayList<>(List.of(ROLL_UP_TWO_ROWS, ROLL_UP_TWO_ROWS));
    sent.addAll(List.of(ROW_15_INDENTED_FOUR_COLUMNS, ROW_15_INDENTED_FOUR_COLUMNS));
    sent.addAll(text(text));
    return sent;
  }

  private static void place(Map<Integer, Pair> pairs, int firstFrame, List<Pair> sent) {
    for (var offset = 0; offset < sent.size(); offset++) {
      pairs.put(firstFrame + offset, sent.get(offset));
    }
  }

  private static List<Pair> text(String text) {
    var bytes = (text.length() % 2 == 0 ? text : text + '\0').getBytes(StandardCharsets.US_ASCII);
    var pairs = new ArrayList<Pair>();
    for (var at = 0; at < bytes.length; at += 2) {
      pairs.add(new Pair(bytes[at], bytes[at + 1]));
    }

    return pairs;
  }

  // ITU-T T.35 user data for the United States (0xB5), provider 0x0031 and "GA94", holding one
  // field-1 cc_data triplet. Odd parity sets a bit in every caption byte, so no two zero bytes
  // meet and the NAL unit needs no emulation prevention.
  private static byte[] captionSei(Pair pair) {
    var payload = new ByteArrayOutputStream();
    payload.writeBytes(new byte[] {(byte) 0xB5, 0x00, 0x31, 'G', 'A', '9', '4', 0x03});
    payload.writeBytes(new byte[] {(byte) 0x41, (byte) 0xFF, (byte) 0xFC});
    payload.writeBytes(new byte[] {oddParity(pair.first()), oddParity(pair.second()), (byte) 0xFF});
    var unit = new ByteArrayOutputStream();
    unit.writeBytes(new byte[] {0, 0, 0, 1, SEI, 4, (byte) payload.size()});
    unit.writeBytes(payload.toByteArray());
    unit.write(0x80);
    return unit.toByteArray();
  }

  private static byte oddParity(int value) {
    var data = value & 0x7F;
    return (byte) (Integer.bitCount(data) % 2 == 0 ? data | 0x80 : data);
  }

  private static List<NalUnit> nalUnits(byte[] stream) {
    var headers = new ArrayList<Integer>();
    for (var at = 3; at < stream.length; at++) {
      if (stream[at - 3] == 0 && stream[at - 2] == 0 && stream[at - 1] == 1) {
        headers.add(at);
      }
    }

    var units = new ArrayList<NalUnit>();
    for (var index = 0; index < headers.size(); index++) {
      var end = index + 1 < headers.size() ? start(stream, headers.get(index + 1)) : stream.length;
      units.add(new NalUnit(start(stream, headers.get(index)), headers.get(index), end));
    }

    return units;
  }

  // A four-byte start code begins one zero byte before the three-byte one.
  private static int start(byte[] stream, int header) {
    return header >= 4 && stream[header - 4] == 0 ? header - 4 : header - 3;
  }

  private static void ffmpeg(Path file, List<String> arguments)
      throws IOException, InterruptedException {
    var command = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-y", "-v", "error"));
    command.addAll(arguments);
    var errors = file.resolveSibling(file.getFileName() + ".ffmpeg.log");
    var process =
        new ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(errors.toFile())
            .start();
    try {
      assertThat(process.waitFor(1, TimeUnit.MINUTES)).as("FFmpeg exits").isTrue();
      assertThat(process.exitValue()).as(Files.readString(errors)).isZero();
    } finally {
      process.destroyForcibly();
    }

    Files.delete(errors);
  }

  private record Pair(int first, int second) {}

  // Each frame from the first one on carries the pair placed on it, or padding.
  private record Captions(int firstFrame, Map<Integer, Pair> pairs) {

    byte[] seiBefore(int frame) {
      if (frame < firstFrame) {
        return new byte[0];
      }

      return captionSei(pairs.getOrDefault(frame, PADDING));
    }
  }

  private record NalUnit(int start, int header, int end) {

    boolean isSlice(byte[] stream) {
      var type = stream[header] & 0x1F;
      return type == CODED_SLICE || type == CODED_IDR_SLICE;
    }
  }
}
