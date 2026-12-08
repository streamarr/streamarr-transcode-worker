package com.streamarr.transcode.engine.subtitle;

/** Why a line of a source track, one of its cues, is missing from its WebVTT document. */
public enum SubtitleLineLoss {
  /** FFmpeg's decoder rejected the line, and no character set repair covers it. */
  NOT_UTF8,
  /** The line showed only an ASS drawing, which WebVTT cannot hold. */
  ASS_DRAWING,
  /** The worker cannot tell why the line is missing. */
  OTHER
}
