package com.streamarr.transcode.engine.fmp4;

import java.nio.ByteBuffer;
import java.util.OptionalLong;

/**
 * FLAC (RFC 9639 9.1), whose every sample holds one frame of the block size its header codes, on
 * the grid of STREAMINFO's block size; a variable block size frame's number places it instead.
 */
record FlacFrames(long blockSize, long rate, long timescale) implements CopiedCodec {

  private static final int STREAMINFO = 0;
  // The 14-bit frame sync code and the reserved bit after it.
  private static final long FRAME_SYNC = 0x7FFC;
  private static final int LONGEST_CODED_NUMBER = 7;
  private static final long CONTINUATION = 0x80;

  static FlacFrames of(BoxView dfLa, long timescale) {
    var fields = dfLa.fields().skip(4);
    var blockType = fields.u8() & 0x7F;
    if (blockType != STREAMINFO) {
      throw FragmentedMp4Exception.malformed(
          "dfLa opens with metadata block type " + blockType + ", not STREAMINFO");
    }

    fields.skip(5);
    var blockSize = fields.u16();
    fields.skip(6);
    return new FlacFrames(blockSize, fields.u24() >>> 4, timescale);
  }

  @Override
  public CopiedLength lengthOf(ByteBuffer sample) {
    var header = new HeaderBits("a FLAC frame header", sample);
    if (header.read(15) != FRAME_SYNC) {
      throw FragmentedMp4Exception.malformed("a FLAC frame opens with no frame sync code");
    }

    var variableBlockSize = header.read(1) == 1;
    var blockSizeCode = (int) header.read(4);
    header.skip(12);
    var number = codedNumberOf(header);
    var duration = CopiedCodec.ticksOf(blockSizeOf(blockSizeCode, header), rate, timescale);
    var position =
        variableBlockSize
            ? OptionalLong.of(CopiedCodec.ticksOf(number, rate, timescale))
            : OptionalLong.empty();
    return new CopiedLength(duration, CopiedCodec.ticksOf(blockSize, rate, timescale), position);
  }

  // A number coded as UTF-8 codes a character, in up to 7 bytes for 36 bits.
  private static long codedNumberOf(HeaderBits header) {
    var lead = (int) header.read(8);
    var bytes = Integer.numberOfLeadingZeros(~lead << 24);
    if (bytes == 0) {
      return lead;
    }

    if (bytes == 1 || bytes > LONGEST_CODED_NUMBER) {
      throw FragmentedMp4Exception.malformed("a FLAC frame's number opens with byte " + lead);
    }

    var number = (long) (lead & (0x7F >> bytes));
    for (var index = 1; index < bytes; index++) {
      var continuation = header.read(8);
      if ((continuation & 0xC0) != CONTINUATION) {
        throw FragmentedMp4Exception.malformed("a FLAC frame's number breaks off");
      }

      number = number << 6 | (continuation & 0x3F);
    }

    return number;
  }

  private static long blockSizeOf(int code, HeaderBits header) {
    return switch (code) {
      case 0 -> throw FragmentedMp4Exception.malformed("a FLAC frame of block size code 0");
      case 1 -> 192;
      case 2, 3, 4, 5 -> 576L << (code - 2);
      case 6 -> header.read(8) + 1;
      case 7 -> header.read(16) + 1;
      default -> 256L << (code - 8);
    };
  }
}
