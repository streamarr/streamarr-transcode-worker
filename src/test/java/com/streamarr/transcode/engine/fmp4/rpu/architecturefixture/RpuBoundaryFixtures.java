package com.streamarr.transcode.engine.fmp4.rpu.architecturefixture;

import com.streamarr.transcode.engine.Producer;
import com.streamarr.transcode.engine.fmp4.ProducedSegment;
import java.util.Set;

public final class RpuBoundaryFixtures {

  private RpuBoundaryFixtures() {}

  public record Allowed(Set<Long> mappings) {}

  public record Forbidden(ProducedSegment segment, Producer producer) {}
}
