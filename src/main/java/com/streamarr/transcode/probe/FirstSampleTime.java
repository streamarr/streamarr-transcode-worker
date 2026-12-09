package com.streamarr.transcode.probe;

import com.streamarr.transcode.probe.FfprobeExecutor.NotAnAudioStreamException;
import java.math.BigInteger;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/**
 * The time of a stream's first sample on the timeline that FFmpeg's -copyts -start_at_zero writes:
 * the presentation time of the stream's first packet, which a copy keeps, or the stream's probed
 * start, where decoding starts, minus the start of the source's timeline. The time counts ticks of
 * the stream's time base, whose ticks each last {@code timeBaseNumerator / timeBaseDenominator}
 * seconds.
 */
public record FirstSampleTime(long ticks, long timeBaseNumerator, long timeBaseDenominator) {

  /**
   * The first sample of the audio stream whose first packet ffprobe printed; empty when the stream
   * holds no packet with a presentation time.
   *
   * @throws NotAnAudioStreamException when ffprobe printed no audio stream
   */
  static Optional<FirstSampleTime> read(JsonNode ffprobeOutput, InputStart inputStart) {
    var stream =
        ffprobeOutput
            .path("streams")
            .valueStream()
            .filter(candidate -> "audio".equals(candidate.path("codec_type").asString("")))
            .findFirst()
            .orElseThrow(NotAnAudioStreamException::new);
    return onTheTimeline(
        stream, ProbeTimeline.ticks(ffprobeOutput.path("packets").path(0), "pts"), inputStart);
  }

  /**
   * The probed start of the stream that ffprobe printed: the time of the first sample that decoding
   * keeps. Empty when ffprobe printed no start or no time base for the stream.
   */
  static Optional<FirstSampleTime> probedStart(JsonNode stream, InputStart inputStart) {
    return onTheTimeline(stream, ProbeTimeline.ticks(stream, "start_pts"), inputStart);
  }

  private static Optional<FirstSampleTime> onTheTimeline(
      JsonNode stream, Optional<BigInteger> ticksOfTheSource, InputStart inputStart) {
    var timeBase = ProbeTimeline.timeBase(stream, "time_base");
    if (timeBase.isEmpty() || ticksOfTheSource.isEmpty()) {
      return Optional.empty();
    }

    var ticksPerSecond = timeBase.orElseThrow();
    return Optional.of(
        new FirstSampleTime(
            ticksOfTheSource.orElseThrow().longValueExact() - inputStart.ticks(ticksPerSecond),
            ticksPerSecond.numerator(),
            ticksPerSecond.denominator()));
  }
}
