package com.streamarr.transcode.probe.container;

import java.util.List;
import lombok.NonNull;

/**
 * What a container index gives: the keyframes of the chosen video stream and, when the index lists
 * every sample, the measurement of each video and audio stream. An empty list measures nothing.
 */
public record ContainerIndex(
    @NonNull KeyframeIndex keyframes, @NonNull List<StreamMeasurement> measured) {

  public ContainerIndex {
    measured = List.copyOf(measured);
  }

  public static ContainerIndex keyframesOnly(@NonNull KeyframeIndex keyframes) {
    return new ContainerIndex(keyframes, List.of());
  }
}
