package com.streamarr.transcode.engine.fmp4;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * An {@code hvcC} record (ISO/IEC 14496-15 8.3.2.1.2) as its fields before the arrays, its NAL unit
 * arrays and any bytes after them, so that a rewrite can change the arrays and write the rest back
 * as it was.
 */
final class HevcConfigurationRecord {

  private final byte[] fieldsBeforeArrays;
  private final List<NalUnitArray> arrays;
  private final byte[] bytesAfterArrays;

  private HevcConfigurationRecord(
      byte[] fieldsBeforeArrays, List<NalUnitArray> arrays, byte[] bytesAfterArrays) {
    this.fieldsBeforeArrays = fieldsBeforeArrays;
    this.arrays = List.copyOf(arrays);
    this.bytesAfterArrays = bytesAfterArrays;
  }

  /**
   * Reads the record from the body of an {@code hvcC} box.
   *
   * @throws FragmentedMp4Exception with {@link FragmentedMp4Exception.Reason#MALFORMED_BOX} when
   *     the record ends before its arrays do
   */
  static HevcConfigurationRecord read(ByteBuffer hvcC) {
    var fields = new BoxFields("hvcC", hvcC.duplicate());
    var fieldsBeforeArrays = fields.bytes(CodecConfigurationReader.HVCC_FIELDS_BEFORE_ARRAYS);
    var count = fields.u8();
    var arrays = new ArrayList<NalUnitArray>(count);
    for (var array = 0; array < count; array++) {
      var header = fields.u8();
      var nalUnits = fields.u16();
      var units = new ArrayList<byte[]>(nalUnits);
      for (var nalUnit = 0; nalUnit < nalUnits; nalUnit++) {
        units.add(fields.bytes(fields.u16()));
      }

      arrays.add(new NalUnitArray(header, units));
    }

    return new HevcConfigurationRecord(
        fieldsBeforeArrays, arrays, fields.bytes(fields.remaining()));
  }

  List<NalUnitArray> arrays() {
    return arrays;
  }

  /** The record with its arrays changed, and its other fields as they were. */
  HevcConfigurationRecord withArrays(UnaryOperator<List<NalUnitArray>> change) {
    return new HevcConfigurationRecord(fieldsBeforeArrays, change.apply(arrays), bytesAfterArrays);
  }

  /**
   * The record with each of its arrays changed, in their order, and its other fields as they were.
   */
  HevcConfigurationRecord withEachArray(UnaryOperator<NalUnitArray> change) {
    return withArrays(each -> each.stream().map(change).toList());
  }

  byte[] bytes() {
    var written = new ByteArrayOutputStream();
    written.writeBytes(fieldsBeforeArrays);
    written.write(arrays.size());
    for (var array : arrays) {
      written.write(array.header());
      writeU16(written, array.nalUnits().size());
      for (var unit : array.nalUnits()) {
        writeU16(written, unit.length);
        written.writeBytes(unit);
      }
    }

    written.writeBytes(bytesAfterArrays);
    return written.toByteArray();
  }

  private static void writeU16(ByteArrayOutputStream written, int value) {
    written.write(value >>> 8);
    written.write(value);
  }

  /**
   * One array of the record: its first byte, which holds array_completeness and the NAL unit type,
   * and its NAL units, each without its length.
   */
  record NalUnitArray(int header, List<byte[]> nalUnits) {

    private static final int TYPE = 0x3F;

    NalUnitArray {
      nalUnits = List.copyOf(nalUnits);
    }

    int type() {
      return header & TYPE;
    }

    /** The array with each of its NAL units changed, and its header as it was. */
    NalUnitArray withEachNalUnit(UnaryOperator<byte[]> change) {
      return new NalUnitArray(header, nalUnits.stream().map(change).toList());
    }
  }
}
