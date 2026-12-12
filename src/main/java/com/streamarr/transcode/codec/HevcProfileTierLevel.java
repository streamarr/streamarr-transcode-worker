package com.streamarr.transcode.codec;

import java.util.Locale;

/** HEVC general profile, tier and level fields in their signaled bit order. */
public record HevcProfileTierLevel(int spaceTierAndProfile, int compatibilityFlags, int level) {

  /**
   * RFC 6381 spelling for the caller's sample entry and six constraint bytes (ISO/IEC 14496-15
   * E.3).
   */
  public String codecString(String sampleEntry, byte[] constraints) {
    return String.format(
        Locale.ROOT,
        "%s.%s%d.%X.%s%d%s",
        sampleEntry,
        profileSpace(),
        spaceTierAndProfile & 0x1F,
        Integer.reverse(compatibilityFlags),
        (spaceTierAndProfile & 0x20) != 0 ? "H" : "L",
        level,
        constraintSuffix(constraints));
  }

  private String profileSpace() {
    return switch (spaceTierAndProfile >> 6) {
      case 1 -> "A";
      case 2 -> "B";
      case 3 -> "C";
      default -> "";
    };
  }

  private static String constraintSuffix(byte[] constraints) {
    var last = constraints.length;
    while (last > 0 && constraints[last - 1] == 0) {
      last--;
    }

    var suffix = new StringBuilder();
    for (var index = 0; index < last; index++) {
      suffix.append(String.format(Locale.ROOT, ".%X", Byte.toUnsignedInt(constraints[index])));
    }

    return suffix.toString();
  }
}
