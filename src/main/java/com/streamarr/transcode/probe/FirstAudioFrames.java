package com.streamarr.transcode.probe;

import java.util.List;
import java.util.Optional;
import lombok.NonNull;
import tools.jackson.databind.JsonNode;

/**
 * The ffprobe run that reads an audio stream's facts also decodes the stream's first packets. This
 * record describes the frames that those packets give. The first frame starts at {@code
 * firstFrameStart}, on the timeline that FFmpeg's -copyts -start_at_zero writes, and holds {@code
 * firstFrameSamples} samples. A codec's delay can make the first frame shorter than the later
 * frames. Each later frame holds {@code frameSamples} samples.
 */
public record FirstAudioFrames(
    @NonNull FirstSampleTime firstFrameStart, int firstFrameSamples, int frameSamples) {

  /**
   * The run reads this many packets of the stream. A decoder can drop up to two whole packets of a
   * codec's delay, as an AAC decoder does for the 2,112 samples that an MP4 edit list skips. Eight
   * packets then still give the first frame and five later frames.
   */
  static final int PACKETS_READ = 8;

  /**
   * Returns the first frames that ffprobe printed for the one audio stream in its output. The
   * result is empty when ffprobe printed fewer than three frames, a first frame without a time, a
   * frame without samples, or later frames of different lengths.
   */
  static Optional<FirstAudioFrames> read(JsonNode ffprobeOutput, InputStart inputStart) {
    var frames = ffprobeOutput.path("frames").valueStream().toList();
    if (frames.size() < 3) {
      return Optional.empty();
    }

    var samples = frames.stream().map(frame -> frame.path("nb_samples").asInt(0)).toList();
    var later = samples.subList(1, samples.size());
    if (samples.contains(0) || !allEqual(later)) {
      return Optional.empty();
    }

    var stream = ffprobeOutput.path("streams").path(0);
    return FirstSampleTime.onTheTimeline(
            stream, ProbeTimeline.ticks(frames.getFirst(), "pts"), inputStart)
        .map(start -> new FirstAudioFrames(start, samples.getFirst(), later.getFirst()));
  }

  private static boolean allEqual(List<Integer> counts) {
    return counts.stream().distinct().count() == 1;
  }
}
