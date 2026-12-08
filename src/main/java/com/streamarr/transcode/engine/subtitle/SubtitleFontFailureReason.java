package com.streamarr.transcode.engine.subtitle;

/** Why a font failed, as the worker contract's SubtitleFontFailure states it. */
public enum SubtitleFontFailureReason {
  /** The font holds more bytes than the attempt's font length limit. */
  TOO_LARGE,
  /** FFmpeg could not write the font, or wrote no byte of it. */
  UNREADABLE
}
