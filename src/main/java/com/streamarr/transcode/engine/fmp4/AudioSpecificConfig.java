package com.streamarr.transcode.engine.fmp4;

import java.util.Set;

/**
 * The frame length and core sampling frequency of an MPEG-4 AudioSpecificConfig (ISO/IEC 14496-3
 * 1.6.2.1). SBR doubles the samples a frame decodes to, which shows only in a track timescale above
 * the core's rate, so a frame always lasts its core samples at the core's rate.
 */
record AudioSpecificConfig(long frameLength, long coreRate) {

  private static final long ESCAPED_OBJECT_TYPE = 31;
  private static final int EXPLICIT_FREQUENCY = 0xF;
  private static final long[] FREQUENCIES = {
    96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000, 11_025, 8_000,
    7_350
  };
  // SBR and PS, whose configs carry the extension's frequency before the core's object type.
  private static final Set<Long> EXTENSIONS = Set.of(5L, 29L);
  // The object types whose GASpecificConfig opens with frameLengthFlag (ISO/IEC 14496-3 4.4.1).
  private static final Set<Long> GENERAL_AUDIO = Set.of(1L, 2L, 3L, 4L, 6L, 7L, 17L, 19L, 20L, 21L);

  /**
   * @throws FragmentedMp4Exception with {@link FragmentedMp4Exception.Reason#OUTPUT_MISMATCH} when
   *     its object type has frames of other lengths, or malformed when its fields cannot be read
   */
  static AudioSpecificConfig read(HeaderBits config) {
    var objectType = objectTypeOf(config);
    var coreRate = frequencyOf(config);
    config.skip(4);
    if (EXTENSIONS.contains(objectType)) {
      frequencyOf(config);
      objectType = objectTypeOf(config);
    }

    if (!GENERAL_AUDIO.contains(objectType)) {
      throw CopiedCodec.uncounted("AAC of object type " + objectType);
    }

    return new AudioSpecificConfig(config.read(1) == 1 ? 960 : 1_024, coreRate);
  }

  private static long objectTypeOf(HeaderBits config) {
    var objectType = config.read(5);
    return objectType == ESCAPED_OBJECT_TYPE ? 32 + config.read(6) : objectType;
  }

  private static long frequencyOf(HeaderBits config) {
    var index = (int) config.read(4);
    if (index == EXPLICIT_FREQUENCY) {
      return config.read(24);
    }

    if (index >= FREQUENCIES.length) {
      throw FragmentedMp4Exception.malformed(
          "an AudioSpecificConfig of the reserved sampling frequency index " + index);
    }

    return FREQUENCIES[index];
  }
}
