package com.streamarr.transcode.engine.subtitle;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.regex.Pattern;
import lombok.NonNull;

/**
 * The WebVTT document that FFmpeg writes from a video stream's captions, with each cue time moved
 * from the stream's own clock to media time and each hard space ({@code \h}) written as U+00A0.
 */
final class CaptionCues {

  private static final Pattern BLANK_LINES = Pattern.compile("\n\n+");
  private static final String TIMING_ARROW = " --> ";
  private static final Pattern TIMING_LINE =
      Pattern.compile(
          "(?<start>%s)%s(?<end>%s)"
              .formatted(
                  WebVttCueText.TIMESTAMP.pattern(),
                  TIMING_ARROW,
                  WebVttCueText.TIMESTAMP.pattern()));
  private static final String HARD_SPACE = "\\h";
  private static final String NO_BREAK_SPACE = "\u00A0";
  private static final long MICROS_PER_MILLI = 1_000;
  private static final long MILLIS_PER_HOUR = 3_600_000;
  private static final long MILLIS_PER_MINUTE = 60_000;
  private static final long MILLIS_PER_SECOND = 1_000;

  private CaptionCues() {}

  /**
   * @param firstFrameMicros when the first frame that carries caption data shows: FFmpeg's caption
   *     decoder starts the first roll-up cue at 0, so the first cue starts no earlier
   */
  static byte[] retimed(
      byte @NonNull [] document, long firstFrameMicros, @NonNull OptionalLong mediaStartMicros) {
    var clock = new CueClock(firstFrameMicros, mediaStartMicros.orElse(0));
    var blocks = BLANK_LINES.split(new String(document, UTF_8), -1);
    var retimed = new ArrayList<>(List.of(blocks[0]));
    for (var block = 1; block < blocks.length; block++) {
      retimed.add(clock.retimed(blocks[block]));
    }

    return String.join("\n\n", retimed).getBytes(UTF_8);
  }

  private static final class CueClock {
    private final long mediaStartMicros;
    private long earliestStartMicros;

    CueClock(long firstFrameMicros, long mediaStartMicros) {
      this.earliestStartMicros = firstFrameMicros;
      this.mediaStartMicros = mediaStartMicros;
    }

    String retimed(String block) {
      var lines =
          new ArrayList<>(List.of(block.replace(HARD_SPACE, NO_BREAK_SPACE).split("\n", -1)));
      WebVttCueText.timingLineIndex(lines)
          .ifPresent(timingLine -> lines.set(timingLine, retimedTiming(lines.get(timingLine))));
      return String.join("\n", lines);
    }

    private String retimedTiming(String line) {
      var timing = TIMING_LINE.matcher(line);
      if (!timing.matches()) {
        return line;
      }

      var startMicros = Math.max(micros(timing.group("start")), earliestStartMicros);
      earliestStartMicros = Long.MIN_VALUE;
      return timestamp(startMicros) + TIMING_ARROW + timestamp(micros(timing.group("end")));
    }

    private static long micros(String timestamp) {
      return WebVttCueText.millis(timestamp).orElseThrow() * MICROS_PER_MILLI;
    }

    // Media time rounded half up to milliseconds, with hours only from one hour on.
    private String timestamp(long streamMicros) {
      var micros = streamMicros - mediaStartMicros + MICROS_PER_MILLI / 2;
      var millis = Math.floorDiv(micros, MICROS_PER_MILLI);
      var hours = millis / MILLIS_PER_HOUR;
      var minutes = millis % MILLIS_PER_HOUR / MILLIS_PER_MINUTE;
      var seconds = millis % MILLIS_PER_MINUTE / MILLIS_PER_SECOND;
      var milliseconds = millis % MILLIS_PER_SECOND;
      if (hours == 0) {
        return "%02d:%02d.%03d".formatted(minutes, seconds, milliseconds);
      }

      return "%02d:%02d:%02d.%03d".formatted(hours, minutes, seconds, milliseconds);
    }
  }
}
