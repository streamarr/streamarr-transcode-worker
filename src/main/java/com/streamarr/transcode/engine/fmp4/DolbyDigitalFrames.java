package com.streamarr.transcode.engine.fmp4;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/**
 * AC-3 and E-AC-3 (ETSI TS 102 366), whose sample may hold several syncframes: an AC-3 syncframe
 * holds 1,536 samples, and an E-AC-3 frame of independent substream 0 holds 256 for each of its
 * audio blocks. The program's other substreams add none.
 */
record DolbyDigitalFrames(long gridStepSamples, long timescale) implements CopiedCodec {

  static final long AC3_FRAME_SAMPLES = 1_536;
  static final long BLOCK_SAMPLES = 256;
  // FFmpeg's MP4 muxer writes each E-AC-3 sample with six audio blocks, whatever number of blocks
  // each of the copy's frames holds.
  static final long EAC3_SAMPLE_SAMPLES = 6 * BLOCK_SAMPLES;

  private static final String HEADER = "an AC-3 or E-AC-3 syncframe header";
  private static final long SYNCWORD = 0x0B77;
  // The bitstream_id sits at the same bits in both syntaxes, after the syncword and 24 bits.
  private static final int BITS_BEFORE_BITSTREAM_ID = 40;
  private static final long LAST_AC3_BITSTREAM_ID = 10;
  private static final long LAST_EAC3_BITSTREAM_ID = 16;
  private static final int DEPENDENT = 1;
  private static final int RESERVED_STREAM_TYPE = 3;
  private static final int REDUCED_RATE_CODE = 3;
  private static final int RESERVED_REDUCED_RATE_CODE = 3;
  private static final int LARGEST_FRAME_SIZE_CODE = 37;
  private static final long[] RATES = {48_000, 44_100, 32_000};
  private static final long[] REDUCED_RATES = {24_000, 22_050, 16_000};
  private static final long[] BLOCKS = {1, 2, 3, 6};
  private static final long REDUCED_RATE_BLOCKS = 6;
  // AC-3's bit rates in kb/s by half its frame size code (ETSI TS 102 366 table 4.13).
  private static final long[] BIT_RATES = {
    32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 576, 640
  };

  @Override
  public CopiedLength lengthOf(ByteBuffer sample) {
    var counted = syncframesOf(sample).stream().filter(frame -> frame.samples() > 0).toList();
    if (counted.isEmpty()) {
      throw FragmentedMp4Exception.malformed(
          "an AC-3 or E-AC-3 sample holds no frame of independent substream 0");
    }

    var duration =
        counted.stream().mapToLong(frame -> ticksOf(frame.samples(), frame.rate())).sum();
    return new CopiedLength(
        duration, ticksOf(gridStepSamples, counted.getFirst().rate()), OptionalLong.empty());
  }

  private long ticksOf(long samples, long rate) {
    return CopiedCodec.ticksOf(samples, rate, timescale);
  }

  private static List<Syncframe> syncframesOf(ByteBuffer sample) {
    var content = sample.slice();
    var frames = new ArrayList<Syncframe>();
    while (content.hasRemaining()) {
      var frame = syncframeAt(content);
      if (frame.bytes() > content.remaining()) {
        throw FragmentedMp4Exception.malformed(
            "a syncframe of " + frame.bytes() + " bytes in " + content.remaining());
      }

      content.position(content.position() + frame.bytes());
      frames.add(frame);
    }

    return frames;
  }

  private static Syncframe syncframeAt(ByteBuffer content) {
    var bitstreamId = new HeaderBits(HEADER, content);
    bitstreamId.skip(BITS_BEFORE_BITSTREAM_ID);
    var id = bitstreamId.read(5);
    var header = new HeaderBits(HEADER, content);
    if (header.read(16) != SYNCWORD) {
      throw FragmentedMp4Exception.malformed("an AC-3 or E-AC-3 frame opens with no syncword");
    }

    if (id <= LAST_AC3_BITSTREAM_ID) {
      return ac3Syncframe(header);
    }

    if (id <= LAST_EAC3_BITSTREAM_ID) {
      return eac3Syncframe(header);
    }

    throw FragmentedMp4Exception.malformed("a syncframe of bitstream id " + id);
  }

  private static Syncframe ac3Syncframe(HeaderBits header) {
    header.skip(16);
    var rateCode = (int) header.read(2);
    var sizeCode = (int) header.read(6);
    if (rateCode >= RATES.length || sizeCode > LARGEST_FRAME_SIZE_CODE) {
      throw FragmentedMp4Exception.malformed(
          "an AC-3 syncframe of rate code " + rateCode + " and frame size code " + sizeCode);
    }

    var bitRate = BIT_RATES[sizeCode >> 1];
    var words =
        switch (rateCode) {
          case 0 -> bitRate * 2;
          case 1 -> bitRate * 320 / 147 + (sizeCode & 1);
          default -> bitRate * 3;
        };
    return new Syncframe(Math.toIntExact(2 * words), AC3_FRAME_SAMPLES, RATES[rateCode]);
  }

  private static Syncframe eac3Syncframe(HeaderBits header) {
    var streamType = (int) header.read(2);
    var substream = header.read(3);
    var bytes = 2 * ((int) header.read(11) + 1);
    if (streamType == RESERVED_STREAM_TYPE) {
      throw FragmentedMp4Exception.malformed("an E-AC-3 frame of the reserved stream type");
    }

    var blockSamples = streamType != DEPENDENT && substream == 0 ? BLOCK_SAMPLES : 0;
    var rateCode = (int) header.read(2);
    if (rateCode != REDUCED_RATE_CODE) {
      return new Syncframe(bytes, blockSamples * BLOCKS[(int) header.read(2)], RATES[rateCode]);
    }

    var reducedRateCode = (int) header.read(2);
    if (reducedRateCode == RESERVED_REDUCED_RATE_CODE) {
      throw FragmentedMp4Exception.malformed("an E-AC-3 frame of the reserved reduced rate code");
    }

    return new Syncframe(bytes, blockSamples * REDUCED_RATE_BLOCKS, REDUCED_RATES[reducedRateCode]);
  }

  // A syncframe's bytes, and the samples it adds to its sample at its rate.
  private record Syncframe(int bytes, long samples, long rate) {}
}
