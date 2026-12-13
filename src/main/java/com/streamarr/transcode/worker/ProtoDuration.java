package com.streamarr.transcode.worker;

import java.time.Duration;

final class ProtoDuration {

  private ProtoDuration() {}

  // The contract's Duration shares its simple name with java.time.Duration.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  static com.google.protobuf.Duration protoDuration(Duration duration) {
    return com.google.protobuf.Duration.newBuilder()
        .setSeconds(duration.getSeconds())
        .setNanos(duration.getNano())
        .build();
  }
}
