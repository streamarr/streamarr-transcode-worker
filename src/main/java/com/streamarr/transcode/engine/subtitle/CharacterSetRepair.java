package com.streamarr.transcode.engine.subtitle;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import lombok.NonNull;

/**
 * Makes the UTF-8 text of an original document from its source bytes, before FFmpeg's decoder reads
 * the document (streamarr/streamarr-server#60): each SubRip cue and ASS or SSA line on its own.
 */
final class CharacterSetRepair {

  private static final byte[] BYTE_ORDER_MARK = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

  private CharacterSetRepair() {}

  /**
   * Converts each SubRip cue that is not valid UTF-8 from the code page, and keeps every other
   * cue's bytes. A byte that the code page leaves undefined becomes U+FFFD, so the repair drops no
   * cue. Bytes before the first cue belong to the first cue; a document without a cue is read as
   * one piece and counts none. A leading UTF-8 byte order mark is dropped first.
   */
  static RepairedSubRip subRip(byte @NonNull [] document, @NonNull Charset codePage) {
    var body = withoutByteOrderMark(document);
    var cueStarts = cueStarts(body);
    if (cueStarts.isEmpty()) {
      return new RepairedSubRip(decoded(ByteBuffer.wrap(body), codePage).text(), 0, 0);
    }

    var repaired = new StringBuilder();
    var convertedCueCount = 0;
    for (var cue = 0; cue < cueStarts.size(); cue++) {
      var from = cue == 0 ? 0 : cueStarts.get(cue);
      var to = cue + 1 < cueStarts.size() ? cueStarts.get(cue + 1) : body.length;
      var decoded = decoded(ByteBuffer.wrap(body, from, to - from), codePage);
      repaired.append(decoded.text());
      convertedCueCount += decoded.converted() ? 1 : 0;
    }

    return new RepairedSubRip(repaired.toString(), cueStarts.size(), convertedCueCount);
  }

  /**
   * Converts each ASS or SSA line that is not valid UTF-8 from the code page, and keeps every other
   * line's bytes. A byte that the code page leaves undefined becomes U+FFFD.
   */
  static String ass(byte @NonNull [] document, @NonNull Charset codePage) {
    var repaired = new StringBuilder();
    var lineStart = 0;
    while (lineStart < document.length) {
      var nextLine = Math.min(lineEnd(document, lineStart) + 1, document.length);
      var line = ByteBuffer.wrap(document, lineStart, nextLine - lineStart);
      repaired.append(decoded(line, codePage).text());
      lineStart = nextLine;
    }

    return repaired.toString();
  }

  private static byte[] withoutByteOrderMark(byte[] document) {
    var mark = BYTE_ORDER_MARK.length;
    if (document.length < mark || !Arrays.equals(document, 0, mark, BYTE_ORDER_MARK, 0, mark)) {
      return document;
    }

    return Arrays.copyOfRange(document, mark, document.length);
  }

  private record Decoded(String text, boolean converted) {}

  // A cue starts at a line of digits that starts the document or follows an empty line, and that a
  // timing line follows; a line of digits inside a cue's text starts no cue.
  private static List<Integer> cueStarts(byte[] document) {
    var cueStarts = new ArrayList<Integer>();
    var afterEmptyLine = true;
    var lineStart = 0;
    while (lineStart < document.length) {
      var lineEnd = lineEnd(document, lineStart);
      var nextLineEnd = lineEnd(document, lineEnd + 1);
      if (afterEmptyLine
          && isDigits(document, lineStart, lineEnd)
          && containsTimingArrow(document, lineEnd + 1, nextLineEnd)) {
        cueStarts.add(lineStart);
      }

      afterEmptyLine = contentEnd(document, lineStart, lineEnd) == lineStart;
      lineStart = lineEnd + 1;
    }

    return cueStarts;
  }

  // The index of the line's \n, or the document's length when its last line has none.
  private static int lineEnd(byte[] document, int lineStart) {
    var end = lineStart;
    while (end < document.length && document[end] != '\n') {
      end++;
    }

    return end;
  }

  private static int contentEnd(byte[] document, int lineStart, int lineEnd) {
    if (lineEnd > lineStart && document[lineEnd - 1] == '\r') {
      return lineEnd - 1;
    }

    return lineEnd;
  }

  private static boolean isDigits(byte[] document, int lineStart, int lineEnd) {
    var end = contentEnd(document, lineStart, lineEnd);
    for (var at = lineStart; at < end; at++) {
      if (document[at] < '0' || document[at] > '9') {
        return false;
      }
    }

    return end > lineStart;
  }

  private static boolean containsTimingArrow(byte[] document, int lineStart, int lineEnd) {
    for (var at = lineStart; at + 2 < lineEnd; at++) {
      if (document[at] == '-' && document[at + 1] == '-' && document[at + 2] == '>') {
        return true;
      }
    }

    return false;
  }

  private static Decoded decoded(ByteBuffer bytes, Charset codePage) {
    var strictUtf8 =
        UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
    try {
      return new Decoded(strictUtf8.decode(bytes.duplicate()).toString(), false);
    } catch (CharacterCodingException _) {
      return new Decoded(codePage.decode(bytes).toString(), true);
    }
  }
}
