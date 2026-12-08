package com.streamarr.transcode.engine.subtitle;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.NonNull;

/**
 * An ASS or SSA document prepared for FFmpeg's conversion to WebVTT, with the number of its
 * dialogues and of the dialogues that it removed (streamarr/streamarr-server#60).
 *
 * @param dialogueCount every {@code Dialogue} line of the source document
 * @param drawingDialogueCount the dialogues removed because a drawing was all they showed
 */
record AssForWebVtt(@NonNull String document, int dialogueCount, int drawingDialogueCount) {

  private static final String DIALOGUE = "Dialogue:";
  // FFmpeg's ASS muxer writes ten fields; the text is the last, so commas inside it stay text.
  private static final int FIELDS_BEFORE_TEXT = 9;
  private static final Pattern AFTER_LINE_BREAK = Pattern.compile("(?<=\n)");
  private static final Pattern DRAWING_TAG = Pattern.compile("\\\\p(\\d+)");
  private static final String HARD_SPACE = "\\h";
  private static final String NO_BREAK_SPACE = "\u00A0";
  private static final Set<String> LINE_BREAKS = Set.of("\\N", "\\n");
  private static final Set<String> ESCAPES = Set.of("\\N", "\\n", HARD_SPACE);
  private static final Set<String> BLANK_TOKENS = Set.of(" ", NO_BREAK_SPACE);

  /**
   * Turns each {@code \h} of a dialogue's text into a no-break space and removes its drawings,
   * which WebVTT cannot hold and FFmpeg would show as text. A line break of the text stays only
   * between two lines that show text, so that no line of the WebVTT cue is empty.
   */
  static AssForWebVtt from(@NonNull String assDocument) {
    var prepared = new StringBuilder();
    var dialogueCount = 0;
    var drawingDialogueCount = 0;
    for (var line : AFTER_LINE_BREAK.split(assDocument)) {
      if (!line.startsWith(DIALOGUE)) {
        prepared.append(line);
        continue;
      }

      dialogueCount++;
      var dialogue = preparedDialogue(line);
      prepared.append(dialogue.orElse(""));
      drawingDialogueCount += dialogue.isEmpty() ? 1 : 0;
    }

    return new AssForWebVtt(prepared.toString(), dialogueCount, drawingDialogueCount);
  }

  // Empty when a drawing was all that the dialogue showed.
  private static Optional<String> preparedDialogue(String line) {
    var textStart = textStart(line);
    if (textStart < 0) {
      return Optional.of(line);
    }

    var textEnd = textEnd(line);
    return preparedText(line.substring(textStart, textEnd))
        .map(text -> line.substring(0, textStart) + text + line.substring(textEnd));
  }

  private static int textStart(String line) {
    var comma = -1;
    for (var field = 0; field < FIELDS_BEFORE_TEXT; field++) {
      comma = line.indexOf(',', comma + 1);
      if (comma < 0) {
        return -1;
      }
    }

    return comma + 1;
  }

  private static int textEnd(String line) {
    if (line.endsWith("\r\n")) {
      return line.length() - 2;
    }

    return line.endsWith("\n") ? line.length() - 1 : line.length();
  }

  // Override blocks stay; text inside a drawing goes. A drawing runs from \p1 or higher to \p0 or
  // to the end of the dialogue.
  private static Optional<String> preparedText(String text) {
    var lines = new ShownLines();
    var drawing = false;
    var drew = false;
    var at = 0;
    while (at < text.length()) {
      var blockEnd = text.charAt(at) == '{' ? text.indexOf('}', at) + 1 : 0;
      if (blockEnd > 0) {
        drawing = drawingAfter(text.substring(at, blockEnd), drawing);
        drew |= drawing;
        lines.add(text.substring(at, blockEnd), false);
        at = blockEnd;
        continue;
      }

      var token = token(text, at);
      at += token.length();
      if (!drawing) {
        addShown(lines, token);
      }
    }

    if (drew && !lines.showsText()) {
      return Optional.empty();
    }

    return Optional.of(lines.text());
  }

  private static void addShown(ShownLines lines, String token) {
    if (LINE_BREAKS.contains(token)) {
      lines.breakLine(token);
      return;
    }

    var shown = HARD_SPACE.equals(token) ? NO_BREAK_SPACE : token;
    lines.add(shown, !BLANK_TOKENS.contains(shown));
  }

  private static boolean drawingAfter(String overrideBlock, boolean drawingBefore) {
    var drawing = drawingBefore;
    var tags = DRAWING_TAG.matcher(overrideBlock);
    while (tags.find()) {
      drawing = tags.group(1).chars().anyMatch(digit -> digit != '0');
    }

    return drawing;
  }

  // An escape such as \N or \h is one token, so that its letter never reads as shown text.
  private static String token(String text, int at) {
    var escape = text.substring(at, Math.min(at + 2, text.length()));
    return ESCAPES.contains(escape) ? escape : text.substring(at, at + 1);
  }
}
