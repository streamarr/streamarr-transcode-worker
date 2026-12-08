package com.streamarr.transcode.engine;

import java.nio.ByteBuffer;
import java.util.Arrays;
import lombok.NonNull;

/** The {@code ftyp} and {@code moov} boxes exactly as read; equal when their bytes are equal. */
record InitializationSegment(byte @NonNull [] bytes) implements Mp4Unit {

  /** The segment's {@code moov} box. */
  BoxView moov() {
    return new BoxView("initialization segment", ByteBuffer.wrap(bytes)).requiredChild("moov");
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof InitializationSegment(var otherBytes)
        && Arrays.equals(bytes, otherBytes);
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(bytes);
  }

  @Override
  public String toString() {
    return "InitializationSegment[" + bytes.length + " bytes]";
  }
}
