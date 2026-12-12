package com.streamarr.transcode.engine.fmp4;

import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception.Reason;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Counts the audio of a copied sound track's samples from its sample entry and each sample's own
 * frame headers, the counts by which the producer places a copy (ADR 0037). A count that cannot be
 * read fails the attempt rather than being guessed.
 */
sealed interface CopiedCodec
    permits CopiedCodec.AacFrames,
        CopiedCodec.OpusPackets,
        CopiedCodec.AlacFrames,
        CopiedCodec.TrueHdAccessUnits,
        CopiedCodec.DtsCoreFrames,
        DolbyDigitalFrames,
        FlacFrames {

  int MPEG4_AUDIO = 0x40;
  // The object type that FFmpeg's MP4 muxer gives DTS in an mp4a entry, without a ddts box.
  int DTS = 0xA9;

  /**
   * @throws FragmentedMp4Exception with {@link Reason#OUTPUT_MISMATCH} when the entry is no codec
   *     whose samples the producer counts, or malformed when its configuration cannot be read
   */
  static CopiedCodec of(BoxView soundSampleEntry, long timescale) {
    return switch (soundSampleEntry.type()) {
      case "mp4a" -> mpeg4AudioOf(soundSampleEntry, timescale);
      case "ac-3" -> new DolbyDigitalFrames(DolbyDigitalFrames.AC3_FRAME_SAMPLES, timescale);
      case "ec-3" -> new DolbyDigitalFrames(DolbyDigitalFrames.BLOCK_SAMPLES, timescale);
      case "Opus" -> new OpusPackets(timescale);
      case "fLaC" -> FlacFrames.of(configurationOf(soundSampleEntry, "dfLa"), timescale);
      case "alac" -> AlacFrames.of(configurationOf(soundSampleEntry, "alac"), timescale);
      case "mlpa" -> TrueHdAccessUnits.of(configurationOf(soundSampleEntry, "dmlp"), timescale);
      default -> throw uncounted(soundSampleEntry.type());
    };
  }

  /**
   * @throws FragmentedMp4Exception when the sample's frame headers cannot be read
   */
  CopiedLength lengthOf(ByteBuffer sample);

  /**
   * The ticks of the timescale that the samples at the rate last.
   *
   * @throws FragmentedMp4Exception with {@link Reason#OUTPUT_MISMATCH} when they end between ticks
   */
  static long ticksOf(long samples, long rate, long timescale) {
    if (rate <= 0) {
      throw FragmentedMp4Exception.malformed("a copied track declares a rate of " + rate + " Hz");
    }

    var scaled = Math.multiplyExact(samples, timescale);
    if (scaled % rate != 0) {
      throw new FragmentedMp4Exception(
          Reason.OUTPUT_MISMATCH,
          samples
              + " samples at "
              + rate
              + " Hz end between two ticks of a timescale of "
              + timescale);
    }

    return scaled / rate;
  }

  static FragmentedMp4Exception uncounted(String codec) {
    return new FragmentedMp4Exception(
        Reason.OUTPUT_MISMATCH,
        "the output copies " + codec + ", whose samples the producer cannot count");
  }

  private static BoxView configurationOf(BoxView soundSampleEntry, String box) {
    return CodecConfigurationReader.audioChildrenOf(soundSampleEntry).requiredChild(box);
  }

  private static CopiedCodec mpeg4AudioOf(BoxView entry, long timescale) {
    var decoderConfig = CodecConfigurationReader.decoderConfigOf(entry);
    var objectType = decoderConfig.u8();
    return switch (objectType) {
      case MPEG4_AUDIO -> AacFrames.of(decoderConfig.skip(12), timescale);
      case DTS -> new DtsCoreFrames(timescale);
      default -> throw uncounted("mp4a of object type " + objectType);
    };
  }

  /** AAC, whose every sample holds one frame of the length its AudioSpecificConfig declares. */
  record AacFrames(CopiedLength length) implements CopiedCodec {

    static AacFrames of(BoxFields decoderConfig, long timescale) {
      CodecConfigurationReader.requireDescriptor(
          decoderConfig, CodecConfigurationReader.DECODER_SPECIFIC_INFO);
      var bytes = ByteBuffer.wrap(decoderConfig.bytes(decoderConfig.remaining()));
      var config = AudioSpecificConfig.read(new HeaderBits("an AudioSpecificConfig", bytes));
      var duration = ticksOf(config.frameLength(), config.coreRate(), timescale);
      return new AacFrames(new CopiedLength(duration, duration, OptionalLong.empty()));
    }

    @Override
    public CopiedLength lengthOf(ByteBuffer sample) {
      return length;
    }
  }

  /**
   * Opus (RFC 6716 3.1), whose packet's TOC byte gives its frames' duration and count; the grid
   * steps by the shortest frame, 120 samples at 48 kHz.
   */
  record OpusPackets(long timescale) implements CopiedCodec {

    private static final long RATE = 48_000;
    private static final long SHORTEST_FRAME = 120;
    private static final long LONGEST_PACKET = 5_760;
    private static final long[] FRAME_SAMPLES = {
      480, 960, 1_920, 2_880, 480, 960, 1_920, 2_880, 480, 960, 1_920, 2_880, 480, 960, 480, 960,
      120, 240, 480, 960, 120, 240, 480, 960, 120, 240, 480, 960, 120, 240, 480, 960
    };

    @Override
    public CopiedLength lengthOf(ByteBuffer sample) {
      var toc = new HeaderBits("an Opus packet's TOC", sample);
      var frameSamples = FRAME_SAMPLES[(int) toc.read(5)];
      toc.skip(1);
      var frames =
          switch ((int) toc.read(2)) {
            case 0 -> 1;
            case 3 -> {
              toc.skip(2);
              yield toc.read(6);
            }
            default -> 2;
          };
      var samples = frames * frameSamples;
      if (samples == 0 || samples > LONGEST_PACKET) {
        throw FragmentedMp4Exception.malformed(
            "an Opus packet of " + frames + " frames of " + frameSamples + " samples");
      }

      return new CopiedLength(
          ticksOf(samples, RATE, timescale),
          ticksOf(SHORTEST_FRAME, RATE, timescale),
          OptionalLong.empty());
    }
  }

  /**
   * ALAC, whose frames hold the magic cookie's frame length unless their first element's header
   * gives a sample count of its own.
   */
  record AlacFrames(long frameLength, long rate, long timescale) implements CopiedCodec {

    // The elements that hold audio: single channel, channel pair and low-frequency.
    private static final Set<Long> AUDIO_ELEMENTS = Set.of(0L, 1L, 3L);

    static AlacFrames of(BoxView cookie, long timescale) {
      var fields = cookie.fields().skip(4);
      var frameLength = fields.u32();
      fields.skip(16);
      return new AlacFrames(frameLength, fields.u32(), timescale);
    }

    @Override
    public CopiedLength lengthOf(ByteBuffer sample) {
      var element = new HeaderBits("an ALAC frame's first element", sample);
      var tag = element.read(3);
      if (!AUDIO_ELEMENTS.contains(tag)) {
        throw FragmentedMp4Exception.malformed("an ALAC frame opens with element " + tag);
      }

      element.skip(16);
      var partialFrame = element.read(1) == 1;
      element.skip(3);
      var samples = partialFrame ? element.read(32) : frameLength;
      return new CopiedLength(
          ticksOf(samples, rate, timescale),
          ticksOf(frameLength, rate, timescale),
          OptionalLong.empty());
    }
  }

  /**
   * Dolby TrueHD, whose access units each hold 40 samples at its 48 or 44.1 kHz base rate; a sample
   * may hold several units.
   */
  record TrueHdAccessUnits(long unitSamples, long rate, long timescale) implements CopiedCodec {

    private static final Set<Integer> RATE_CODES = Set.of(0, 1, 2, 8, 9, 10);
    private static final long BASE_UNIT_SAMPLES = 40;
    private static final int SMALLEST_UNIT_BYTES = 4;

    // The dmlp's format_info opens with the major sync's audio_sampling_frequency code.
    static TrueHdAccessUnits of(BoxView dmlp, long timescale) {
      var code = (int) (dmlp.fields().u32() >>> 28);
      if (!RATE_CODES.contains(code)) {
        throw FragmentedMp4Exception.malformed("a dmlp of the reserved rate code " + code);
      }

      var multiple = code & 0x7;
      var baseRate = (code & 0x8) == 0 ? 48_000L : 44_100L;
      return new TrueHdAccessUnits(BASE_UNIT_SAMPLES << multiple, baseRate << multiple, timescale);
    }

    @Override
    public CopiedLength lengthOf(ByteBuffer sample) {
      var content = sample.slice();
      var units = 0L;
      while (content.hasRemaining()) {
        var header = new HeaderBits("a TrueHD access unit's header", content);
        header.skip(4);
        var unitBytes = 2 * (int) header.read(12);
        if (unitBytes < SMALLEST_UNIT_BYTES || unitBytes > content.remaining()) {
          throw FragmentedMp4Exception.malformed(
              "a TrueHD access unit of " + unitBytes + " bytes in " + content.remaining());
        }

        content.position(content.position() + unitBytes);
        units++;
      }

      if (units == 0) {
        throw FragmentedMp4Exception.malformed("a TrueHD sample holds no access unit");
      }

      return new CopiedLength(
          ticksOf(units * unitSamples, rate, timescale),
          ticksOf(unitSamples, rate, timescale),
          OptionalLong.empty());
    }
  }

  /**
   * DTS, whose samples each open with a core frame (ETSI TS 102 114 5.3) of 32-sample blocks at the
   * core's rate; an extension at a higher rate lasts as long as its core.
   */
  record DtsCoreFrames(long timescale) implements CopiedCodec {

    private static final long CORE_SYNC = 0x7FFE_8001L;
    private static final int LITTLE_ENDIAN_CORE_SYNC = 0xFE7F_0180;
    private static final int FOURTEEN_BIT_CORE_SYNC = 0x1FFF_E800;
    private static final int FOURTEEN_BIT_LITTLE_ENDIAN_CORE_SYNC = 0xFF1F_00E8;
    private static final int HEADER_BYTES = 18;
    private static final long FEWEST_BLOCKS_CODE = 5;
    private static final long BLOCK_SAMPLES = 32;
    private static final long[] FREQUENCIES = {
      0, 8_000, 16_000, 32_000, 0, 0, 11_025, 22_050, 44_100, 0, 0, 12_000, 24_000, 48_000, 0, 0
    };

    @Override
    public CopiedLength lengthOf(ByteBuffer sample) {
      var header = new HeaderBits("a DTS core frame header", bigEndianHeaderOf(sample));
      if (header.read(32) != CORE_SYNC) {
        throw FragmentedMp4Exception.malformed("a DTS sample opens with no core frame");
      }

      header.skip(7);
      var codedBlocks = header.read(7);
      header.skip(20);
      var rate = FREQUENCIES[(int) header.read(4)];
      if (codedBlocks < FEWEST_BLOCKS_CODE) {
        throw FragmentedMp4Exception.malformed(
            "a DTS core frame of " + (codedBlocks + 1) + " blocks");
      }

      var duration = ticksOf((codedBlocks + 1) * BLOCK_SAMPLES, rate, timescale);
      return new CopiedLength(duration, duration, OptionalLong.empty());
    }

    // As FFmpeg's avpriv_dca_convert_bitstream does, rewrites only the header's bytes of a core in
    // little-endian words, or in the low 14 bits of each word, as 16-bit big-endian words.
    private static ByteBuffer bigEndianHeaderOf(ByteBuffer sample) {
      var marker = (int) new HeaderBits("a DTS sample's sync word", sample).read(32);
      return switch (marker) {
        case LITTLE_ENDIAN_CORE_SYNC -> new Words(ByteOrder.LITTLE_ENDIAN, 16).headerOf(sample);
        case FOURTEEN_BIT_CORE_SYNC -> new Words(ByteOrder.BIG_ENDIAN, 14).headerOf(sample);
        case FOURTEEN_BIT_LITTLE_ENDIAN_CORE_SYNC ->
            new Words(ByteOrder.LITTLE_ENDIAN, 14).headerOf(sample);
        default -> sample;
      };
    }

    /** 16-bit words of this byte order whose low bits carry the core's bitstream. */
    private record Words(ByteOrder order, int bits) {

      ByteBuffer headerOf(ByteBuffer sample) {
        var source = sample.slice().order(order);
        var words = Math.min(source.remaining(), HEADER_BYTES) / 2;
        var header = new byte[(words * bits + 7) / 8];
        var pending = 0L;
        var pendingBits = 0;
        var written = 0;
        for (var word = 0; word < words; word++) {
          pending = pending << bits | (source.getShort(2 * word) & ((1L << bits) - 1));
          pendingBits += bits;
          while (pendingBits >= 8) {
            pendingBits -= 8;
            header[written] = (byte) (pending >>> pendingBits);
            written++;
          }
        }

        if (pendingBits > 0) {
          header[written] = (byte) (pending << (8 - pendingBits));
        }

        return ByteBuffer.wrap(header);
      }
    }
  }
}
