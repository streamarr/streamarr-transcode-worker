package com.streamarr.transcode.engine.command.architecturefixture;

import com.streamarr.transcode.engine.FfmpegTranscodeEngine;
import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.engine.Producer;
import com.streamarr.transcode.engine.SegmentMemoryBudget;
import com.streamarr.transcode.engine.TranscodeCapabilityService;
import com.streamarr.transcode.engine.TranscodeJob;
import com.streamarr.transcode.engine.audio.AudioEncodeOptions;
import com.streamarr.transcode.engine.fmp4.CopiedFrames;
import com.streamarr.transcode.engine.fmp4.FragmentedMp4Reader;
import com.streamarr.transcode.engine.fmp4.SegmentAssembler;

public final class CommandBoundaryFixtures {

  private CommandBoundaryFixtures() {}

  public record Allowed(TranscodeJob job, AudioEncodeOptions options, CopiedFrames frames) {}

  public record Forbidden(
      FfmpegTranscodeEngine engine,
      ProcessLauncher launcher,
      Producer producer,
      SegmentMemoryBudget budget,
      TranscodeCapabilityService capabilities,
      FragmentedMp4Reader reader,
      SegmentAssembler assembler) {}
}
