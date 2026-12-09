package com.streamarr.transcode.engine;

/**
 * The image subtitle that an encode draws onto every picture (ADR 0097).
 *
 * @param streamIndex the subtitle stream's absolute index in the source container
 */
public record BurnedInSubtitle(int streamIndex) {

  public BurnedInSubtitle {
    if (streamIndex < 0) {
      throw new IllegalArgumentException(
          "a burned-in subtitle names a stream of the source, not index " + streamIndex);
    }
  }
}
