package com.streamarr.transcode.engine.fmp4.rpu;

import lombok.NonNull;

/**
 * Converts Dolby Vision RPUs in decode order. Use one converter per stream across fragments and
 * discard it when the attempt ends or conversion fails.
 */
public final class Profile81Converter {

  private final DefinedRpuMappings definedMappings = new DefinedRpuMappings();

  /**
   * @param payload unescaped RPU bytes starting with the prefix byte 25
   * @param randomAccessPoint whether a decoder can start at this picture with no earlier mappings
   * @return the unescaped profile 8.1 payload with a fresh CRC32 and final byte 0x80
   * @throws DolbyVisionRpuException if the payload is malformed, unsupported or reuses a mapping
   *     unavailable since the last random access point
   */
  public byte[] convert(@NonNull byte[] payload, boolean randomAccessPoint) {
    if (randomAccessPoint) {
      definedMappings.startAtRandomAccessPoint();
    }

    var rpu = DolbyVisionRpu.parse(payload);
    definedMappings.resolve(rpu);
    return rpu.convertedToProfile81().write();
  }
}
