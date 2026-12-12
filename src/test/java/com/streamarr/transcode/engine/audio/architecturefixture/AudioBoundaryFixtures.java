package com.streamarr.transcode.engine.audio.architecturefixture;

import com.streamarr.transcode.engine.AudioDecision;
import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.engine.Producer;
import com.streamarr.transcode.engine.SourceAudio;
import com.streamarr.transcode.engine.SpeakerLayout;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import com.streamarr.transcode.engine.fmp4.CopiedFrames;

public final class AudioBoundaryFixtures {

  private AudioBoundaryFixtures() {}

  public record Allowed(SourceAudio source, AudioDecision decision, SpeakerLayout layout) {}

  public record Forbidden(
      FfmpegCommandBuilder commands,
      CopiedFrames frames,
      Producer producer,
      ProcessLauncher launcher) {}
}
