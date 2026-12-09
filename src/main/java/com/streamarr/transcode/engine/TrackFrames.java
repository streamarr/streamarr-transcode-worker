package com.streamarr.transcode.engine;

import lombok.NonNull;

/**
 * This record describes the decoded frames of a source audio track from the first frames that the
 * worker read. The first frame starts at {@code firstFrameStart} and holds {@code
 * firstFrameSamples} samples. A codec's delay can make the first frame hold fewer samples than a
 * later frame. Each later frame holds {@code frameSamples} samples.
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
