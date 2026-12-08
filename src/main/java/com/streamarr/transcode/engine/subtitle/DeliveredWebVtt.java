package com.streamarr.transcode.engine.subtitle;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.NonNull;

/**
 * A track's WebVTT document as the worker delivers it, with the number of its cues and of the cues
 * that it leaves out (streamarr/streamarr-server#60).
 *
 * @param zeroDurationCueCount the cues left out because they end no later than they start
 */
record DeliveredWebVtt(@NonNull String document, int cueCount, int zeroDurationCueCount) {

  private static final String HEADER = "WEBVTT\n";
  private static final String TIMING_ARROW = "-->";
  private static final String RIGHT_TO_LEFT_EMBEDDING = "‫";
  private static final String POP_DIRECTIONAL_FORMATTING = "‬";
  private static final Set<String> TAG_NAMES =
      Set.of("c", "i", "b", "u", "ruby", "rt", "v", "lang");
  private static final Pattern BLANK_LINES = Pattern.compile("\n\n+");
  private static final Pattern TIMING = Pattern.compile("(\\S+)[ \\t]+-->[ \\t]+(\\S+)");
  // At most twelve digits of hours keep the millisecond count within a long.
  private static final Pattern TIMESTAMP =
      Pattern.compile("(?:([0-9]{2,12}):)?([0-9]{2}):([0-9]{2})\\.([0-9]{3})");
  private static final Pattern CHARACTER_REFERENCE =
      Pattern.compile("&(?:#[0-9]+|#[xX][0-9a-fA-F]+|[A-Za-z][A-Za-z0-9]*);");
  private static final Pattern WHITESPACE = Pattern.compile("\\s");

  /**
   * Delivers a WebVTT document as FFmpeg writes it: a bare {@code WEBVTT} header, each cue with
   * every {@code &} that begins no character reference and every {@code <} that begins no WebVTT
   * tag escaped, and with each cue line wrapped in U+202B and U+202C when the track runs from right
   * to left. A byte sequence that is not valid UTF-8 becomes U+FFFD.
   */
  static DeliveredWebVtt from(byte @NonNull [] webVtt, boolean rightToLeft) {
    var text = new String(webVtt, UTF_8).replace("\r\n", "\n").replace('\r', '\n');
    var blocks = BLANK_LINES.split(text);

    var delivered = new StringBuilder(HEADER);
    var cueCount = 0;
    var zeroDurationCueCount = 0;
    for (var block = 1; block < blocks.length; block++) {
      var cue = Cue.of(List.of(blocks[block].split("\n")));
      if (cue.isEmpty()) {
        continue;
      }

      if (cue.get().endMillis() <= cue.get().startMillis()) {
        zeroDurationCueCount++;
        continue;
      }

      cue.get().appendTo(delivered, rightToLeft);
      cueCount++;
    }

    return new DeliveredWebVtt(delivered.toString(), cueCount, zeroDurationCueCount);
  }

  private record Cue(List<String> lines, int timingIndex, long startMillis, long endMillis) {

    // Empty for the header, a note, a style block, or a block whose timing line does not parse.
    static Optional<Cue> of(List<String> lines) {
      var timingIndex = lines.getFirst().contains(TIMING_ARROW) ? 0 : 1;
      if (timingIndex >= lines.size()) {
        return Optional.empty();
      }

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

    void appendTo(StringBuilder delivered, boolean rightToLeft) {
      delivered.append('\n');
      for (var line : lines.subList(0, timingIndex + 1)) {
        delivered.append(line).append('\n');
      }

      for (var line : lines.subList(timingIndex + 1, lines.size())) {
        delivered.append(payload(line, rightToLeft)).append('\n');
      }
    }
  }

  private static OptionalLong millis(String timestamp) {
    var parts = TIMESTAMP.matcher(timestamp);
    if (!parts.matches()) {
      return OptionalLong.empty();
    }

    var hours = parts.group(1) == null ? 0 : Long.parseLong(parts.group(1));
    var minutes = hours * 60 + Long.parseLong(parts.group(2));
    var seconds = minutes * 60 + Long.parseLong(parts.group(3));
    return OptionalLong.of(seconds * 1_000 + Long.parseLong(parts.group(4)));
  }

  private static String payload(String line, boolean rightToLeft) {
    var escaped = escaped(line);
    if (!rightToLeft) {
      return escaped;
    }

    return RIGHT_TO_LEFT_EMBEDDING + escaped + POP_DIRECTIONAL_FORMATTING;
  }

  // A kept tag is read as a unit, as a WebVTT parser reads it: everything up to its first > belongs
  // to the tag, so a < inside it begins no tag and is escaped like any other.
  private static String escaped(String line) {
    var escaped = new StringBuilder();
    var at = 0;
    while (at < line.length()) {
      var tagEnd = keptTagEnd(line, at);
      if (tagEnd < 0) {
        escaped.append(escapedCharacter(line, at));
        at++;
        continue;
      }

      escaped.append('<');
      appendEscaped(line, at + 1, tagEnd, escaped);
      escaped.append('>');
      at = tagEnd + 1;
    }

    return escaped.toString();
  }

  // The index of the > that ends the kept tag starting at the index, or -1 when none starts there.
  private static int keptTagEnd(String line, int at) {
    if (line.charAt(at) != '<') {
      return -1;
    }

    var end = line.indexOf('>', at);
    if (end < 0 || !isKeptTag(line.substring(at + 1, end))) {
      return -1;
    }

    return end;
  }

  private static boolean isKeptTag(String inside) {
    if (inside.startsWith("/")) {
      return TAG_NAMES.contains(inside.substring(1));
    }

    if (TIMESTAMP.matcher(inside).matches()) {
      return true;
    }

    var nameAndClasses = WHITESPACE.split(inside, 2)[0];
    return TAG_NAMES.contains(nameAndClasses.split("\\.", 2)[0]);
  }

  private static void appendEscaped(String line, int from, int to, StringBuilder escaped) {
    for (var at = from; at < to; at++) {
      escaped.append(escapedCharacter(line, at));
    }
  }

  private static String escapedCharacter(String line, int at) {
    return switch (line.charAt(at)) {
      case '<' -> "&lt;";
      case '&' -> beginsCharacterReference(line, at) ? "&" : "&amp;";
      default -> String.valueOf(line.charAt(at));
    };
  }

  private static boolean beginsCharacterReference(String line, int at) {
    return CHARACTER_REFERENCE.matcher(line).region(at, line.length()).lookingAt();
  }
}
