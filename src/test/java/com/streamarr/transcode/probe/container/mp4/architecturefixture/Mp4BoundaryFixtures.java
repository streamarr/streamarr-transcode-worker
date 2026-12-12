package com.streamarr.transcode.probe.container.mp4.architecturefixture;

import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.probe.container.ContainerIndex;
import com.streamarr.transcode.probe.container.matroska.MatroskaCueReader;

public final class Mp4BoundaryFixtures {

  private Mp4BoundaryFixtures() {}

  public record Allowed(ContainerIndex index) {}

  public record Forbidden(FfprobeExecutor executor) {}

  public record MatroskaDependency(MatroskaCueReader cues) {}
}
