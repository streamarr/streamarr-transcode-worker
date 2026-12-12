package com.streamarr.transcode.engine.fmp4;

import com.streamarr.transcode.engine.HdrTransfer;
import com.streamarr.transcode.engine.PictureFormat;
import com.streamarr.transcode.engine.VideoDynamicRange;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;

/** Checks the initialization segment FFmpeg wrote for a capability test encode. */
public final class EncodeOutputCheck {

  private EncodeOutputCheck() {}

  /** Whether FFmpeg's output declares the feature's picture format and colour description. */
  public static boolean passes(byte[] output, PictureFormat expected, VideoDynamicRange range) {
    var initialization = initializationOf(output);
    if (initialization.isEmpty()) {
      return false;
    }

    try {
      var sampleEntry =
          CodecConfigurationReader.firstVideoSampleEntryOf(initialization.get()).orElse(null);
      if (sampleEntry == null
          || !CodecConfigurationReader.videoOf(sampleEntry)
              .pictureFormat()
              .equals(Optional.of(expected))) {
        return false;
      }

      return HdrTransfer.of(range)
          .map(
              transfer ->
                  CodecConfigurationReader.colourDescriptionOf(sampleEntry)
                      .equals(
                          Optional.of(
                              new CodecConfigurationReader.ColourDescription(
                                  9, transfer.transferCharacteristics(), 9))))
          .orElse(true);
    } catch (FragmentedMp4Exception _) {
      return false;
    }
  }

  // The top-level boxes up to and including the moov; empty when the output holds no moov.
  private static Optional<InitializationSegment> initializationOf(byte[] output) {
    var boxes = ByteBuffer.wrap(output);
    while (boxes.remaining() >= 8) {
      var start = boxes.position();
      var size = Integer.toUnsignedLong(boxes.getInt());
      var type = new byte[4];
      boxes.get(type);
      if (size < 8 || size > output.length - start) {
        return Optional.empty();
      }

      boxes.position(start + (int) size);
      if (new String(type, StandardCharsets.US_ASCII).equals("moov")) {
        return Optional.of(new InitializationSegment(Arrays.copyOf(output, boxes.position())));
      }
    }

    return Optional.empty();
  }
}
