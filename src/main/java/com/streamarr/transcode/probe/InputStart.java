package com.streamarr.transcode.probe;

import com.streamarr.transcode.probe.container.KeyframeIndex.TimeBase;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;
import tools.jackson.databind.JsonNode;

/**
 * The time, in seconds of a source's own timestamps, that FFmpeg's -copyts -start_at_zero subtracts
 * from every packet of the source: the container's start time, or, for a format whose timestamps
 * may jump, such as MPEG-TS, the earliest start among the streams that the command uses. The
 * worker's commands do not cancel that start time correction (ADR 0093).
 */
public record InputStart(@NonNull BigDecimal seconds) {

  // ffprobe's names of the demuxers that FFmpeg 8.1 flags AVFMT_TS_DISCONT.
  private static final Set<String> FORMATS_WHOSE_TIMESTAMPS_MAY_JUMP =
      Set.of(
          "dhav",
          "dvdvideo",
          "hls",
          "live_flv",
          "m4v",
          "mpeg",
          "mpegts",
          "mpegtsraw",
          "ogg",
          "rcwt",
          "ty");

  /**
   * The start of the source whose format and streams ffprobe printed, for a command that uses the
   * streams with the indexes {@code usedStreams}. A used stream without a start time counts for
   * nothing, as in FFmpeg, and a container without a start time starts at zero.
   */
  static InputStart read(JsonNode ffprobeOutput, Set<Integer> usedStreams) {
    var format = ffprobeOutput.path("format");
    var containerStart = startOf(format).orElse(BigDecimal.ZERO);
    if (!timestampsMayJump(format)) {
      return new InputStart(containerStart);
    }

    return ffprobeOutput
        .path("streams")
        .valueStream()
        .filter(stream -> usedStreams.contains(stream.path("index").asInt(-1)))
        .map(InputStart::startOf)
        .flatMap(Optional::stream)
        .min(Comparator.naturalOrder())
        .map(InputStart::new)
        .orElseGet(() -> new InputStart(containerStart));
  }

  /** This start in ticks of the time base, rounded half away from zero as FFmpeg rescales it. */
  long ticks(TimeBase timeBase) {
    return seconds
        .multiply(BigDecimal.valueOf(timeBase.denominator()))
        .divide(BigDecimal.valueOf(timeBase.numerator()), 0, RoundingMode.HALF_UP)
        .longValueExact();
  }

  private static boolean timestampsMayJump(JsonNode format) {
    return Arrays.stream(format.path("format_name").asString("").split(","))
        .anyMatch(FORMATS_WHOSE_TIMESTAMPS_MAY_JUMP::contains);
  }

  private static Optional<BigDecimal> startOf(JsonNode formatOrStream) {
    try {
      return Optional.of(new BigDecimal(formatOrStream.path("start_time").asString("")));
    } catch (NumberFormatException _) {
      return Optional.empty();
    }
  }
}
