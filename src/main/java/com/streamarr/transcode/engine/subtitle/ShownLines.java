package com.streamarr.transcode.engine.subtitle;

/**
 * A cue's text built line by line for FFmpeg's WebVTT encoder, which writes each line break as a
 * line: a break stays only between two lines that show text, so no line of the cue is empty, and a
 * line that shows no text joins the line before it.
 */
final class ShownLines {

  private final StringBuilder text = new StringBuilder();
  private final StringBuilder line = new StringBuilder();
  private String lineBreak = "";
  private boolean lineShowsText;
  private boolean showsText;

  /** Adds a part to the current line, which shows text once a part does. */
  void add(String part, boolean partShowsText) {
    line.append(part);
    lineShowsText |= partShowsText;
  }

  /** Ends the current line; the break stays as given when text shows on both sides of it. */
  void breakLine(String lineBreak) {
    endLine();
    this.lineBreak = lineBreak;
  }

  boolean showsText() {
    return showsText || lineShowsText;
  }

  /** The text, after its last line ends. */
  String text() {
    endLine();
    return text.toString();
  }

  private void endLine() {
    if (lineShowsText && showsText) {
      text.append(lineBreak);
    }

    text.append(line);
    showsText |= lineShowsText;
    line.setLength(0);
    lineShowsText = false;
  }
}
