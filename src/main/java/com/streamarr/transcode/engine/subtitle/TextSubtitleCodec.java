package com.streamarr.transcode.engine.subtitle;

/** A subtitle codec the extraction extracts, with the FFmpeg format name of its document. */
enum TextSubtitleCodec {
  SUBRIP("srt"),
  ASS("ass"),
  WEBVTT("webvtt"),
  MOV_TEXT("webvtt");

  private final String format;

  TextSubtitleCodec(String format) {
    this.format = format;
  }

  String format() {
    return format;
  }
}
