package com.streamarr.transcode.probe.container;

import build.buf.gen.streamarr.transcode.v1.KeyframePacketScanReason;
import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.probe.container.mp4.Mp4SyncSampleReader;

public final class ContainerBoundaryFixtures {

  private ContainerBoundaryFixtures() {}

  public record Allowed(KeyframeIndex keyframes, KeyframePacketScanReason reason) {}

  public record Forbidden(FfprobeExecutor executor, Mp4SyncSampleReader reader) {}
}
