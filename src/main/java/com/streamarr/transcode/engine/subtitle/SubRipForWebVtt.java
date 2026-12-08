package com.streamarr.transcode.engine.subtitle;

import java.util.List;
import java.util.regex.Pattern;
import lombok.NonNull;

/**
 * A SubRip document prepared for FFmpeg's conversion to WebVTT, with the number of its cues
 * (streamarr/streamarr-server#60). FFmpeg reads each cue as one WebVTT cue at most, so the WebVTT
 * document never holds more cues than the count.
 *
 * @param cueCount the cues of the document: a cue starts at a line of digits that starts the
 *     document or follows an empty line, and that a line holding a timing arrow follows
 */
record SubRipForWebVtt(@NonNull String document, int cueCount) {

  private static final Pattern LINE_END = Pattern.compile("\r\n|\r|\n");
  private static final Pattern CUE_NUMBER = Pattern.compile("\\d+");
  private static final String TIMING_ARROW = "-->";
  private static final String ESCAPED_TIMING_ARROW = "--&gt;";
  // Tags, override blocks and MicroDVD styles show no text: FFmpeg shows any other brace block. A
  // \N or \n breaks a line where FFmpeg's WebVTT encoder does, and a <br> where its SubRip decoder
  // reads one (htmlsubtitles.c).
  private static final Pattern MARKUP =
      Pattern.compile("<[^<>]*>|\\{(?:\\\\|[CcFfoPSsYy]:)[^}]*}|\\\\[nN]");
  private static final Pattern LINE_BREAK_TAG = Pattern.compile("(?i)</?\\s*br/?(?:\\s[^<>]*)?>");

  /**
   * Escapes each timing arrow of a cue's text, which FFmpeg's SubRip demuxer could read as a cue's
   * timing line, and keeps a line break of the text only between two lines that show text, so that
   * no line of the WebVTT cue is empty. Lines end in a line feed, and the lines before the first
   * cue, which FFmpeg reads as no cue's text, are left out.
   */
  static SubRipForWebVtt from(@NonNull String subRip) {
    var lines = List.of(LINE_END.split(subRip, -1));
    var prepared = new StringBuilder();
    var cueCount = 0;
    var cueStart = nextCueStart(lines, 0);
    while (cueStart < lines.size()) {
      var nextCueStart = nextCueStart(lines, cueStart + 2);
      prepared.append(lines.get(cueStart)).append('\n');
      prepared.append(lines.get(cueStart + 1)).append('\n');
      prepared.append(text(lines.subList(cueStart + 2, nextCueStart))).append("\n\n");
      cueCount++;
      cueStart = nextCueStart;
    }

    return new SubRipForWebVtt(prepared.toString(), cueCount);
  }

  private static int nextCueStart(List<String> lines, int from) {
    for (var at = from; at + 1 < lines.size(); at++) {
      var afterEmptyLine = at == 0 || lines.get(at - 1).isEmpty();
      if (afterEmptyLine
          && CUE_NUMBER.matcher(lines.get(at)).matches()
          && lines.get(at + 1).contains(TIMING_ARROW)) {
        return at;
      }
    }

    return lines.size();
  }

  private static String text(List<String> textLines) {
    var shown = new ShownLines();
    for (var line : textLines) {
      addLine(shown, line.replace(TIMING_ARROW, ESCAPED_TIMING_ARROW));
      shown.breakLine("\n");
    }

    return shown.text();
  }

  private static void addLine(ShownLines shown, String line) {
    var markup = MARKUP.matcher(line);
    var at = 0;
    while (markup.find()) {
      addText(shown, line.substring(at, markup.start()));
      addMarkup(shown, markup.group());
      at = markup.end();
    }

    addText(shown, line.substring(at));
  }

  private static void addMarkup(ShownLines shown, String markup) {
    if (markup.startsWith("\\") || LINE_BREAK_TAG.matcher(markup).matches()) {
      shown.breakLine(markup);
      return;
    }

    shown.add(markup, false);
  }

  private static void addText(ShownLines shown, String text) {
    shown.add(text, !text.isBlank());
  }
}
