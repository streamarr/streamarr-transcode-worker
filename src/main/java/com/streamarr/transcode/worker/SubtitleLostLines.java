package com.streamarr.transcode.worker;

import com.streamarr.transcode.engine.subtitle.ExtractedSubtitleTrack;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * The lines of source subtitle tracks that the worker's extractions lost, by reason
 * (streamarr/streamarr-server#60). Each reported track result states its own lost lines; these
 * counts sum them across extractions.
 */
final class SubtitleLostLines {

  /** Why a track lost a line, named by the reason tag of its meter. */
  @RequiredArgsConstructor
  private enum Reason {
    NOT_UTF8("not_utf8"),
    ASS_DRAWING("ass_drawing"),
    OTHER("other");

    private final String tag;
  }

  private final Map<Reason, AtomicLong> counts = new EnumMap<>(Reason.class);

  SubtitleLostLines() {
    for (var reason : Reason.values()) {
      counts.put(reason, new AtomicLong());
    }
  }

  void count(@NonNull ExtractedSubtitleTrack track) {
    counts.get(Reason.NOT_UTF8).addAndGet(track.lostNotUtf8LineCount());
    counts.get(Reason.ASS_DRAWING).addAndGet(track.lostAssDrawingLineCount());
    counts.get(Reason.OTHER).addAndGet(track.lostOtherLineCount());
  }

  /** Registers one counter per reason, so that each series exists before its first lost line. */
  void bindTo(@NonNull MeterRegistry registry) {
    counts.forEach(
        (reason, count) ->
            FunctionCounter.builder("streamarr.worker.subtitle_lost_lines", count, AtomicLong::get)
                .description("Lines of source subtitle tracks that extraction lost")
                .tags("reason", reason.tag)
                .register(registry));
  }
}
