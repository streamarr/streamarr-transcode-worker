package com.streamarr.transcode.probe.container.matroska.architecturefixture;

import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.probe.container.KeyframeIndex;
import com.streamarr.transcode.probe.container.mp4.Mp4SyncSampleReader;

public final class MatroskaBoundaryFixtures {

  private MatroskaBoundaryFixtures() {}

  public record Allowed(KeyframeIndex index) {}

  public record Forbidden(FfprobeExecutor executor, Mp4SyncSampleReader reader) {}
}
