package com.streamarr.transcode.engine.subtitle;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * A track's WebVTT document as the worker delivers it, with the number of its cues and of the cues
 * that it leaves out (streamarr/streamarr-server#60).
 *
 * @param zeroDurationCueCount the cues left out because they end no later than they start
 * @param unreadableCueCount the cues left out because their timing line holds no two WebVTT
 *     timestamps
 */
@Builder
record DeliveredWebVtt(
    @NonNull String document, int cueCount, int zeroDurationCueCount, int unreadableCueCount) {

  private static final String HEADER = "WEBVTT\n";
  private static final String TIMING_ARROW = "-->";
  private static final String RIGHT_TO_LEFT_EMBEDDING = "\u202B";
  private static final String POP_DIRECTIONAL_FORMATTING = "\u202C";
  private static final Pattern BLANK_LINES = Pattern.compile("\n\n+");
  private static final Pattern TIMING = Pattern.compile("(\\S+)[ \\t]+-->[ \\t]+(\\S+)");
  private static final Pattern REGION_OR_STYLE = Pattern.compile("(?:REGION|STYLE)[ \\t]*");

  /**
   * Delivers a WebVTT document as FFmpeg writes it: a bare {@code WEBVTT} header, the region and
   * style blocks before the first cue unchanged, and each cue with its text escaped and with each
   * cue line wrapped in U+202B and U+202C when the track runs from right to left. A byte sequence
   * that is not valid UTF-8 becomes U+FFFD.
   */
  static DeliveredWebVtt from(byte @NonNull [] webVtt, boolean rightToLeft) {
    var text = new String(webVtt, UTF_8).replace("\r\n", "\n").replace('\r', '\n');
    var blocks = BLANK_LINES.split(text);

    var delivery = new Delivery(rightToLeft);
    for (var block = 1; block < blocks.length; block++) {
      delivery.add(List.of(blocks[block].split("\n")));
    }

    return delivery.delivered();
  }

  @RequiredArgsConstructor
  private static final class Delivery {
    private final boolean rightToLeft;
    private final StringBuilder document = new StringBuilder(HEADER);
    private int cueCount;
    private int zeroDurationCueCount;
    private int unreadableCueCount;
    private boolean cueSeen;
    private Optional<Cue> openCue = Optional.empty();

    void add(List<String> lines) {
      var cue = Cue.parsed(lines);
      if (cue.isPresent()) {
        closeCue();
        addCue(cue.get());
        return;
      }

      if (cueSeen) {
        openCue = openCue.map(open -> open.continuedBy(lines));
        return;
      }

      if (Cue.timingIndex(lines).isPresent()) {
        unreadableCueCount++;
        return;
      }

      addHeaderBlock(lines);
    }

    DeliveredWebVtt delivered() {
      closeCue();
      return DeliveredWebVtt.builder()
          .document(document.toString())
          .cueCount(cueCount)
          .zeroDurationCueCount(zeroDurationCueCount)
          .unreadableCueCount(unreadableCueCount)
          .build();
    }

    // A WebVTT parser reads a region or style block only in the header, before the first cue.
    private void addHeaderBlock(List<String> lines) {
      if (!REGION_OR_STYLE.matcher(lines.getFirst()).matches()) {
        return;
      }

      document.append('\n');
      for (var line : lines) {
        document.append(line).append('\n');
      }
    }

    private void addCue(Cue cue) {
      cueSeen = true;
      if (cue.endMillis() <= cue.startMillis()) {
        zeroDurationCueCount++;
        return;
      }

      openCue = Optional.of(cue);
      cueCount++;
    }

    private void closeCue() {
      openCue.ifPresent(cue -> cue.appendTo(document, rightToLeft));
      openCue = Optional.empty();
    }
  }

  private record Cue(List<String> lines, int timingIndex, long startMillis, long endMillis) {

    // A cue's timing line is its first line, or its second after a cue identifier. A block
    // without one, such as a note, is no cue.
    static OptionalInt timingIndex(List<String> lines) {
      if (lines.getFirst().contains(TIMING_ARROW)) {
        return OptionalInt.of(0);
      }

      if (lines.size() > 1 && lines.get(1).contains(TIMING_ARROW)) {
        return OptionalInt.of(1);
      }

      return OptionalInt.empty();
    }

    // Empty when the block has no timing line, or its timing line holds no two WebVTT timestamps.
    static Optional<Cue> parsed(List<String> lines) {
      var timingIndex = timingIndex(lines);
      return timingIndex.isEmpty() ? Optional.empty() : of(lines, timingIndex.getAsInt());
    }

    private static Optional<Cue> of(List<String> lines, int timingIndex) {
      var timing = TIMING.matcher(lines.get(timingIndex));
      if (!timing.lookingAt()) {
        return Optional.empty();
      }

      var start = millis(timing.group(1));
      var end = millis(timing.group(2));
      if (start.isEmpty() || end.isEmpty()) {
        return Optional.empty();
      }

      return Optional.of(new Cue(lines, timingIndex, start.getAsLong(), end.getAsLong()));
    }

    Cue continuedBy(List<String> textLines) {
      var continued = Stream.concat(lines.stream(), textLines.stream()).toList();
      return new Cue(continued, timingIndex, startMillis, endMillis);
    }

    void appendTo(StringBuilder delivered, boolean rightToLeft) {
      delivered.append('\n');
      for (var line : lines.subList(0, timingIndex + 1)) {
        delivered.append(line).append('\n');
      }

      for (var line : lines.subList(timingIndex + 1, lines.size())) {
        delivered.append(payload(line, rightToLeft)).append('\n');
      }
    }

    private static OptionalLong millis(String timestamp) {
      var parts = WebVttCueText.TIMESTAMP.matcher(timestamp);
      if (!parts.matches()) {
        return OptionalLong.empty();
      }

      var hours = parts.group(1) == null ? 0 : Long.parseLong(parts.group(1));
      var minutes = hours * 60 + Long.parseLong(parts.group(2));
      var seconds = minutes * 60 + Long.parseLong(parts.group(3));
      return OptionalLong.of(seconds * 1_000 + Long.parseLong(parts.group(4)));
    }

    private static String payload(String line, boolean rightToLeft) {
      var escaped = WebVttCueText.escaped(line);
      if (!rightToLeft) {
        return escaped;
      }

      return RIGHT_TO_LEFT_EMBEDDING + escaped + POP_DIRECTIONAL_FORMATTING;
    }
  }
}
