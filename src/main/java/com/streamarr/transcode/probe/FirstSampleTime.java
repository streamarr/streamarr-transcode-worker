package com.streamarr.transcode.probe;

import com.streamarr.transcode.probe.FfprobeExecutor.NotAnAudioStreamException;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/**
 * The time of an audio stream's first sample in media time: its first packet's presentation time
 * minus the container's start time, as FFmpeg's -copyts -start_at_zero writes it, in ticks of the
 * stream's time base, whose ticks each last {@code timeBaseNumerator / timeBaseDenominator}
 * seconds.
 */
public record FirstSampleTime(long ticks, long timeBaseNumerator, long timeBaseDenominator) {

  /**
   * The first sample of the audio stream whose first packet ffprobe printed; empty when the stream
   * holds no packet with a presentation time.
   *
   * @throws NotAnAudioStreamException when ffprobe printed no audio stream
   */
  static Optional<FirstSampleTime> read(JsonNode ffprobeOutput) {
    var stream =
        ffprobeOutput
            .path("streams")
            .valueStream()
            .filter(candidate -> "audio".equals(candidate.path("codec_type").asString("")))
            .findFirst()
            .orElseThrow(NotAnAudioStreamException::new);
    var timeBase = ProbeTimeline.timeBase(stream, "time_base");
    var presentationTime = ProbeTimeline.ticks(ffprobeOutput.path("packets").path(0), "pts");
    if (timeBase.isEmpty() || presentationTime.isEmpty()) {
      return Optional.empty();
    }

    var ticksPerSecond = timeBase.orElseThrow();
    var containerStart = KeyframePositionsReport.containerStart(ffprobeOutput, ticksPerSecond);
    return Optional.of(
        new FirstSampleTime(
            presentationTime.orElseThrow().longValueExact() - containerStart,
            ticksPerSecond.numerator(),
            ticksPerSecond.denominator()));
  }
}
