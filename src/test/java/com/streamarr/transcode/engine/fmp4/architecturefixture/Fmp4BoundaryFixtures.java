package com.streamarr.transcode.engine.fmp4.architecturefixture;

import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.engine.Producer;
import com.streamarr.transcode.engine.SegmentMemoryBudget;
import com.streamarr.transcode.engine.SegmentSink;
import com.streamarr.transcode.engine.VideoDecision;
import com.streamarr.transcode.engine.VideoPacketTimings;
import com.streamarr.transcode.engine.audio.AudioEncodeOptions;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;

public final class Fmp4BoundaryFixtures {

  private Fmp4BoundaryFixtures() {}

  public record Allowed(VideoDecision.Copy copy, VideoPacketTimings timings) {}

  public record Forbidden(
      Producer producer,
      ProcessLauncher launcher,
      SegmentMemoryBudget budget,
      SegmentSink sink,
      AudioEncodeOptions audio,
      FfmpegCommandBuilder command) {}
}
