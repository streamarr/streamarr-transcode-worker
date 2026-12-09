package com.streamarr.transcode.engine.subtitle;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.NonNull;

/** Reads WebVTT cue lines, and escapes cue text lines as the worker delivers them. */
final class WebVttCueText {

  /**
   * A WebVTT timestamp, with its hours, minutes, seconds and milliseconds in groups 1 to 4. Minutes
   * and seconds are at most 59.
   */
  // At most twelve digits of hours keep the millisecond count within a long.
  static final Pattern TIMESTAMP =
      Pattern.compile("(?:(\\d{2,12}):)?([0-5]\\d):([0-5]\\d)\\.(\\d{3})");

  private static final String TIMING_ARROW = "-->";
  private static final String REFERENCE_NAMES_RESOURCE = "html-character-reference-names.txt";
  private static final Set<String> TAG_NAMES =
      Set.of("c", "i", "b", "u", "ruby", "rt", "v", "lang");
  private static final Set<String> REFERENCE_NAMES = referenceNames();
  // Group 1 holds a named reference's name, which begins a reference only when HTML names it.
  private static final Pattern CHARACTER_REFERENCE =
      Pattern.compile("&(?:#\\d+|#[xX][0-9a-fA-F]+|([A-Za-z][A-Za-z0-9]*));");
  private static final Pattern WHITESPACE = Pattern.compile("\\s");

  private WebVttCueText() {}

  /** The milliseconds that a WebVTT timestamp states; empty when the text is no timestamp. */
  static OptionalLong millis(@NonNull String timestamp) {
    var parts = TIMESTAMP.matcher(timestamp);
    if (!parts.matches()) {
      return OptionalLong.empty();
    }

    var hours = parts.group(1) == null ? 0 : Long.parseLong(parts.group(1));
    var minutes = hours * 60 + Long.parseLong(parts.group(2));
    var seconds = minutes * 60 + Long.parseLong(parts.group(3));
    return OptionalLong.of(seconds * 1_000 + Long.parseLong(parts.group(4)));
  }

  /**
   * The index of a cue block's timing line: its first line, or its second after a cue identifier.
   * Empty for a block without one, such as a note, which is no cue.
   */
  static OptionalInt timingLineIndex(List<String> block) {
    if (block.getFirst().contains(TIMING_ARROW)) {
      return OptionalInt.of(0);
    }

    if (block.size() > 1 && block.get(1).contains(TIMING_ARROW)) {
      return OptionalInt.of(1);
    }

    return OptionalInt.empty();
  }

  /**
   * Escapes each {@code &} of a cue text line that begins no character reference, numeric or named
   * by HTML, and each {@code <} that begins no WebVTT tag. A kept tag is read as a unit, as a
   * WebVTT parser reads it: everything up to its first {@code >} belongs to the tag, so a {@code <}
   * inside it begins no tag and is escaped like any other. No escaped line holds {@code -->}, which
   * a parser would read as the next cue's timing: the {@code >} of each one becomes {@code &gt;},
   * and a tag that would end in it is no tag.
   */
  static String escaped(@NonNull String line) {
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
      for (var inside = at + 1; inside < tagEnd; inside++) {
        escaped.append(escapedCharacter(line, inside));
      }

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
    if (end < 0) {
      return -1;
    }

    var inside = line.substring(at + 1, end);
    if (inside.endsWith("--") || !isKeptTag(inside)) {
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

  private static String escapedCharacter(String line, int at) {
    return switch (line.charAt(at)) {
      case '<' -> "&lt;";
      case '&' -> beginsCharacterReference(line, at) ? "&" : "&amp;";
      case '>' -> endsTimingArrow(line, at) ? "&gt;" : ">";
      default -> String.valueOf(line.charAt(at));
    };
  }

  private static boolean endsTimingArrow(String line, int at) {
    return at >= 2 && line.charAt(at - 1) == '-' && line.charAt(at - 2) == '-';
  }

  private static boolean beginsCharacterReference(String line, int at) {
    var reference = CHARACTER_REFERENCE.matcher(line).region(at, line.length());
    if (!reference.lookingAt()) {
      return false;
    }

    var name = reference.group(1);
    return name == null || REFERENCE_NAMES.contains(name);
  }

  private static Set<String> referenceNames() {
    var resource =
        Objects.requireNonNull(
            WebVttCueText.class.getResourceAsStream(REFERENCE_NAMES_RESOURCE),
            REFERENCE_NAMES_RESOURCE);
    try (var reader = new BufferedReader(new InputStreamReader(resource, UTF_8))) {
      return Set.copyOf(reader.lines().filter(line -> !line.startsWith("#")).toList());
    } catch (IOException e) {
      throw new UncheckedIOException("Could not read " + REFERENCE_NAMES_RESOURCE, e);
    }
  }
}
