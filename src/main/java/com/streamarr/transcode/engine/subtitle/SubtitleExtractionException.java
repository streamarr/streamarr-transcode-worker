package com.streamarr.transcode.engine.subtitle;

/** The extraction could not start FFmpeg or ffprobe, so no track of the attempt has a result. */
public final class SubtitleExtractionException extends RuntimeException {

  SubtitleExtractionException(String message, Throwable cause) {
    super(message, cause);
  }
}
