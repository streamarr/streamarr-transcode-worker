package com.streamarr.transcode.engine.subtitle;

import lombok.NonNull;

/** A SubRip, ASS or SSA track's own document, after the character set repair. */
public record OriginalSubtitleDocument(
    @NonNull OriginalSubtitleFormat format, @NonNull String text) {

  /** The format of an original document; an ASS document's header tells ASS and SSA apart. */
  public enum OriginalSubtitleFormat {
    SUBRIP,
    ASS
  }
}
