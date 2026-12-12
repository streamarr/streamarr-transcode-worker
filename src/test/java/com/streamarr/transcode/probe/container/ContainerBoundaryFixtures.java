package com.streamarr.transcode.probe.container;

import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.probe.container.mp4.Mp4SyncSampleReader;

public final class ContainerBoundaryFixtures {

  private ContainerBoundaryFixtures() {}

  public record Allowed(KeyframeIndex keyframes) {}

  public record Forbidden(FfprobeExecutor executor, Mp4SyncSampleReader reader) {}
}
