package com.streamarr.transcode.engine;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import lombok.Builder;
import lombok.NonNull;

/**
 * Writes a PGS subtitle stream, as a .sup file holds it, whose every line is one box of video
 * white. ADR 0029 keeps image subtitles of real media out of the repository, so the burn-in tests
 * generate theirs: a test reads where and when the picture shows a box.
 */
final class PgsStream {

  private static final int PALETTE_SEGMENT = 0x14;
  private static final int OBJECT_SEGMENT = 0x15;
  private static final int COMPOSITION_SEGMENT = 0x16;
  private static final int WINDOW_SEGMENT = 0x17;
  private static final int END_SEGMENT = 0x80;
  private static final int EPOCH_START = 0x80;
  private static final int NORMAL_CASE = 0x00;
  private static final int FIRST_AND_LAST_IN_SEQUENCE = 0xC0;
  private static final int FRAME_RATE_CODE = 0x10;
  private static final int BOX_COLOUR = 1;
  // Limited-range white: Y 235 with neutral chroma.
  private static final byte[] WHITE = {(byte) 235, (byte) 128, (byte) 128};
  private static final int OPAQUE = 255;
  private static final long TICKS_PER_SECOND = 90_000;
  private static final int LONGEST_SHORT_RUN = 63;

  private PgsStream() {}

  /**
   * A box that the stream shows from its start until its end, which no other line overlaps. The box
   * is opaque unless the line names how much of 255 parts it lets through.
   */
  @Builder
  record Line(
      @NonNull Duration start,
      @NonNull Duration end,
      int x,
      int y,
      int width,
      int height,
      int transparency) {}

  /**
   * The stream's bytes for a canvas of the size, with a display set at each line's start and end.
   */
  static byte[] of(int canvasWidth, int canvasHeight, List<Line> lines) {
    var stream = new ByteArrayOutputStream();
    var canvas = new Canvas(canvasWidth, canvasHeight);
    var compositionNumber = 0;
    for (var line : lines) {
      writeShown(stream, canvas.composition(compositionNumber++, EPOCH_START), line);
      writeCleared(stream, canvas.composition(compositionNumber++, NORMAL_CASE), line);
    }

    return stream.toByteArray();
  }

  private static void writeShown(ByteArrayOutputStream stream, ByteBuffer composition, Line line) {
    var displaySet = new DisplaySet(stream, line.start());
    composition.put((byte) 1).putShort((short) 0).put((byte) 0).put((byte) 0);
    composition.putShort((short) line.x()).putShort((short) line.y());
    displaySet.write(COMPOSITION_SEGMENT, composition);
    displaySet.write(WINDOW_SEGMENT, window(line));
    displaySet.write(PALETTE_SEGMENT, palette(line));
    displaySet.write(OBJECT_SEGMENT, object(line));
    displaySet.write(END_SEGMENT, ByteBuffer.allocate(0));
  }

  private static void writeCleared(
      ByteArrayOutputStream stream, ByteBuffer composition, Line line) {
    var displaySet = new DisplaySet(stream, line.end());
    composition.put((byte) 0);
    displaySet.write(COMPOSITION_SEGMENT, composition);
    displaySet.write(WINDOW_SEGMENT, window(line));
    displaySet.write(END_SEGMENT, ByteBuffer.allocate(0));
  }

  private static ByteBuffer window(Line line) {
    return ByteBuffer.allocate(10)
        .put((byte) 1)
        .put((byte) 0)
        .putShort((short) line.x())
        .putShort((short) line.y())
        .putShort((short) line.width())
        .putShort((short) line.height());
  }

  private static ByteBuffer palette(Line line) {
    return ByteBuffer.allocate(4 + WHITE.length)
        .put((byte) 0)
        .put((byte) 0)
        .put((byte) BOX_COLOUR)
        .put(WHITE)
        .put((byte) (OPAQUE - line.transparency()));
  }

  // The object's data length counts its width, its height and its run-length-coded rows.
  private static ByteBuffer object(Line line) {
    var row = runLengthCodedRow(line.width());
    var dataLength = 4 + row.length * line.height();
    var object =
        ByteBuffer.allocate(7 + dataLength)
            .putShort((short) 0)
            .put((byte) 0)
            .put((byte) FIRST_AND_LAST_IN_SEQUENCE)
            .put((byte) (dataLength >> 16))
            .putShort((short) dataLength)
            .putShort((short) line.width())
            .putShort((short) line.height());
    for (var rows = 0; rows < line.height(); rows++) {
      object.put(row);
    }

    return object;
  }

  // One run of the box's colour, as a short run of up to 63 pixels or a long one, then the row end.
  private static byte[] runLengthCodedRow(int width) {
    if (width > LONGEST_SHORT_RUN) {
      return new byte[] {0, (byte) (0xC0 | width >> 8), (byte) width, BOX_COLOUR, 0, 0};
    }

    return new byte[] {0, (byte) (0x80 | width), BOX_COLOUR, 0, 0};
  }

  // The segments of one display set carry the same presentation time.
  private record DisplaySet(ByteArrayOutputStream stream, Duration at) {

    void write(int type, ByteBuffer payload) {
      var presentationTime = at.toNanos() * TICKS_PER_SECOND / Duration.ofSeconds(1).toNanos();
      var segment =
          ByteBuffer.allocate(13 + payload.position())
              .put((byte) 'P')
              .put((byte) 'G')
              .putInt((int) presentationTime)
              .putInt(0)
              .put((byte) type)
              .putShort((short) payload.position())
              .put(payload.array(), 0, payload.position());
      stream.writeBytes(segment.array());
    }
  }

  private record Canvas(int width, int height) {

    // The composition up to its object count, which the caller writes with the objects.
    ByteBuffer composition(int number, int state) {
      return ByteBuffer.allocate(19)
          .putShort((short) width)
          .putShort((short) height)
          .put((byte) FRAME_RATE_CODE)
          .putShort((short) number)
          .put((byte) state)
          .put((byte) 0)
          .put((byte) 0);
    }
  }
}
