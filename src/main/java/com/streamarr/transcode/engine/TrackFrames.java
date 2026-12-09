package com.streamarr.transcode.engine;

import lombok.NonNull;

/**
 * The frames that decoding a source audio track gives, as the worker read the track's first frames.
 * The first frame starts at {@code firstFrameStart} and holds {@code firstFrameSamples} samples,
 * which a codec's delay can make fewer than a later frame holds. Each later frame holds {@code
 * frameSamples} samples.
 */
public record TrackFrames(
    @NonNull StreamTime firstFrameStart, int firstFrameSamples, int frameSamples) {

  /**
   * @throws IllegalArgumentException when a frame holds no samples
   */
  public TrackFrames {
    if (firstFrameSamples <= 0 || frameSamples <= 0) {
      throw new IllegalArgumentException(
          "A frame holds samples, not " + firstFrameSamples + " or " + frameSamples);
    }
  }
}
