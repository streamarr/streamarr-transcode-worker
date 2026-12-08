package com.streamarr.transcode.engine.subtitle;

import java.nio.ByteBuffer;
import lombok.NonNull;

/**
 * How a run's process ended.
 *
 * @param outputExceeded whether the output passed the run's limit, so the run destroyed the process
 * @param diagnostic the last lines of the error output
 */
record ProcessOutcome(
    int exitCode, @NonNull ByteBuffer output, boolean outputExceeded, @NonNull String diagnostic) {

  byte[] outputBytes() {
    var bytes = new byte[output.remaining()];
    output.duplicate().get(bytes);
    return bytes;
  }

  /** Why a failed run that read the media file fails its tracks. */
  SubtitleTrackFailureReason mediaFailureReason() {
    if (diagnostic.contains("No such file or directory")
        || diagnostic.contains("Permission denied")) {
      return SubtitleTrackFailureReason.SOURCE_UNAVAILABLE;
    }

    return SubtitleTrackFailureReason.EXTRACTION_FAILED;
  }
}
