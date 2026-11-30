package com.streamarr.transcode.fixtures;

import static java.nio.charset.StandardCharsets.US_ASCII;

import com.streamarr.transcode.fixtures.TopLevelBoxes.Box;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.UnaryOperator;

/** Changes a recorded FFmpeg output in the ways that worker tests need. */
public final class RecordingEdits {

  // An hvcC record's fields before its count of NAL unit arrays (ISO/IEC 14496-15 8.3.2.1.2).
  private static final int HVCC_FIELDS_BEFORE_ARRAYS = 22;

  private RecordingEdits() {}

  /**
   * The recording with these bytes appended to the first video sample of its first fragment. The
   * sample's size, the mdat's size and the data offsets of the runs after the video run grow to
   * match.
   */
  public static byte[] withBytesAfterTheFirstVideoSample(byte[] recording, byte[] appended) {
    var growth = appended.length;
    var boxes = TopLevelBoxes.of(recording);
    var moof = boxes.stream().filter(box -> box.type().equals("moof")).findFirst().orElseThrow();
    var mdat = boxes.get(boxes.indexOf(moof) + 1);
    var fields = ByteBuffer.wrap(recording.clone());
    var runs = runsOf(fields, moof);
    var videoRun = runs.getFirst();
    var firstSampleEnd =
        moof.start() + fields.getInt(videoRun + 16) + firstSampleSize(fields, videoRun);
    fields.putInt(
        sizeFieldOfFirstSample(fields, videoRun), firstSampleSize(fields, videoRun) + growth);
    runs.subList(1, runs.size())
        .forEach(run -> fields.putInt(run + 16, fields.getInt(run + 16) + growth));
    fields.putInt(mdat.start(), mdat.size() + growth);
    var grown = new ByteArrayOutputStream();
    grown.write(fields.array(), 0, firstSampleEnd);
    grown.writeBytes(appended);
    grown.write(fields.array(), firstSampleEnd, recording.length - firstSampleEnd);
    return grown.toByteArray();
  }

  /**
   * The recording with each NAL unit of its first {@code hvcC} record changed. The record's NAL
   * unit lengths and the sizes of the boxes that hold it change to match; the fragments after the
   * movie box address their data from their own {@code moof}, so they stay as they were.
   */
  public static byte[] withEachHevcRecordUnit(byte[] recording, UnaryOperator<byte[]> change) {
    var fields = ByteBuffer.wrap(recording.clone());
    var search = new RecordSearch(fields, new ArrayList<>());
    var holders = search.holders();
    var hvcC =
        search
            .recordBoxIn(0, recording.length)
            .orElseThrow(() -> new IllegalArgumentException("The recording holds no hvcC record"));
    var body = Arrays.copyOfRange(recording, hvcC + 8, hvcC + fields.getInt(hvcC));
    var changed = withEachUnit(body, change);
    var growth = changed.length - body.length;
    holders.forEach(holder -> fields.putInt(holder, fields.getInt(holder) + growth));
    var edited = new ByteArrayOutputStream();
    edited.write(fields.array(), 0, hvcC + 8);
    edited.writeBytes(changed);
    edited.write(fields.array(), hvcC + 8 + body.length, recording.length - hvcC - 8 - body.length);
    return edited.toByteArray();
  }

  // A search of the recording's boxes for its first hvcC box; each box on the way, the hvcC box
  // included, joins the holders.
  private record RecordSearch(ByteBuffer fields, List<Integer> holders) {

    // Where the first hvcC box between these offsets starts. The children of a sample description
    // follow its 8 bytes of fields, and those of a visual sample entry its 78.
    private Optional<Integer> recordBoxIn(int start, int end) {
      for (var box = start; box + 8 <= end; box += fields.getInt(box)) {
        var type = fourccAt(fields, box);
        var childrenStart =
            switch (type) {
              case "moov", "trak", "mdia", "minf", "stbl" -> OptionalInt.of(box + 8);
              case "stsd" -> OptionalInt.of(box + 16);
              case "hvc1", "hev1", "dvh1", "dvhe" -> OptionalInt.of(box + 8 + 78);
              default -> OptionalInt.empty();
            };
        if (type.equals("hvcC")) {
          holders.add(box);
          return Optional.of(box);
        }

        if (childrenStart.isEmpty()) {
          continue;
        }

        holders.add(box);
        var found = recordBoxIn(childrenStart.getAsInt(), box + fields.getInt(box));
        if (found.isPresent()) {
          return found;
        }

        holders.removeLast();
      }

      return Optional.empty();
    }
  }

  // The hvcC body with each NAL unit of its arrays changed (ISO/IEC 14496-15 8.3.2.1.2).
  private static byte[] withEachUnit(byte[] hvcC, UnaryOperator<byte[]> change) {
    var reading = ByteBuffer.wrap(hvcC).position(HVCC_FIELDS_BEFORE_ARRAYS);
    var written = new ByteArrayOutputStream();
    written.write(hvcC, 0, HVCC_FIELDS_BEFORE_ARRAYS);
    var arrays = Byte.toUnsignedInt(reading.get());
    written.write(arrays);
    for (var array = 0; array < arrays; array++) {
      written.write(reading.get());
      var units = Short.toUnsignedInt(reading.getShort());
      writeU16(written, units);
      for (var unit = 0; unit < units; unit++) {
        var bytes = new byte[Short.toUnsignedInt(reading.getShort())];
        reading.get(bytes);
        var changed = change.apply(bytes);
        writeU16(written, changed.length);
        written.writeBytes(changed);
      }
    }

    written.write(hvcC, reading.position(), reading.remaining());
    return written.toByteArray();
  }

  private static void writeU16(ByteArrayOutputStream written, int value) {
    written.write(value >>> 8);
    written.write(value);
  }

  private static String fourccAt(ByteBuffer fields, int box) {
    var type = new byte[4];
    fields.get(box + 4, type);
    return new String(type, US_ASCII);
  }

  /**
   * The recording with its sound track's handler type replaced, as FFmpeg writes a track of the
   * stream that a job maps as its audio when that stream is not an audio stream.
   */
  public static byte[] withSoundTrackHandledAs(byte[] recording, String handlerType) {
    var edited = recording.clone();
    var hdlr = "hdlr".getBytes(US_ASCII);
    var soun = "soun".getBytes(US_ASCII);
    // The handler type follows the hdlr box's type, version, flags and pre_defined field.
    for (var type = 0; type + 16 <= edited.length; type++) {
      if (matches(edited, type, hdlr) && matches(edited, type + 12, soun)) {
        System.arraycopy(handlerType.getBytes(US_ASCII), 0, edited, type + 12, 4);
        return edited;
      }
    }

    throw new IllegalArgumentException("The recording declares no sound track");
  }

  private static boolean matches(byte[] bytes, int offset, byte[] expected) {
    for (var i = 0; i < expected.length; i++) {
      if (bytes[offset + i] != expected[i]) {
        return false;
      }
    }

    return true;
  }

  // Where each trun of the moof starts, in traf order: the video traf's first, as FFmpeg writes it.
  private static List<Integer> runsOf(ByteBuffer fields, Box moof) {
    return childrenOf(fields, moof.start(), "traf").stream()
        .flatMap(traf -> childrenOf(fields, traf, "trun").stream())
        .toList();
  }

  // Where each child box of this type starts inside the box that starts here.
  private static List<Integer> childrenOf(ByteBuffer fields, int box, String type) {
    var children = new ArrayList<Integer>();
    var fourcc = ByteBuffer.wrap(type.getBytes(US_ASCII)).getInt();
    for (var child = box + 8; child < box + fields.getInt(box); child += fields.getInt(child)) {
      if (fields.getInt(child + 4) == fourcc) {
        children.add(child);
      }
    }

    return children;
  }

  // A trun's first sample entry follows its data offset and first-sample flags; the recordings'
  // video runs carry each sample's size, after its duration when they carry durations.
  private static int sizeFieldOfFirstSample(ByteBuffer fields, int run) {
    var flags = fields.getInt(run + 8) & 0xFF_FFFF;
    var field = run + 16;
    for (var presentField : new int[] {0x1, 0x4, 0x100}) {
      if ((flags & presentField) != 0) {
        field += 4;
      }
    }

    return field;
  }

  private static int firstSampleSize(ByteBuffer fields, int run) {
    return fields.getInt(sizeFieldOfFirstSample(fields, run));
  }
}
