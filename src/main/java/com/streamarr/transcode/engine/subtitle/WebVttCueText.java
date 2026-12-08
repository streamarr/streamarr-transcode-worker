package com.streamarr.transcode.engine.subtitle;

import java.util.Set;
import java.util.regex.Pattern;
import lombok.NonNull;

/** The escaping of a WebVTT cue's text lines as the worker delivers them. */
final class WebVttCueText {

  /** A WebVTT timestamp, with its hours, minutes, seconds and milliseconds in groups 1 to 4. */
  // At most twelve digits of hours keep the millisecond count within a long.
  static final Pattern TIMESTAMP = Pattern.compile("(?:(\\d{2,12}):)?(\\d{2}):(\\d{2})\\.(\\d{3})");

  private static final Set<String> TAG_NAMES =
      Set.of("c", "i", "b", "u", "ruby", "rt", "v", "lang");
  private static final Pattern CHARACTER_REFERENCE =
      Pattern.compile("&(?:#\\d+|#[xX][0-9a-fA-F]+|[A-Za-z][A-Za-z0-9]*);");
  private static final Pattern WHITESPACE = Pattern.compile("\\s");

  private WebVttCueText() {}

  /**
   * Escapes each {@code &} of a cue text line that begins no character reference and each {@code <}
   * that begins no WebVTT tag. A kept tag is read as a unit, as a WebVTT parser reads it:
   * everything up to its first {@code >} belongs to the tag, so a {@code <} inside it begins no tag
   * and is escaped like any other.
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
