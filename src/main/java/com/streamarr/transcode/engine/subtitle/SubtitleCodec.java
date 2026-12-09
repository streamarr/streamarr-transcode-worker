package com.streamarr.transcode.engine.subtitle;

/** A subtitle codec the extraction extracts, with the FFmpeg format name of its document. */
enum SubtitleCodec {
  SUBRIP("srt"),
  ASS("ass"),
  WEBVTT("webvtt"),
  MOV_TEXT("webvtt"),
  PGS("sup");

  private final String format;

  SubtitleCodec(String format) {
    this.format = format;
  }

  String format() {
    return format;
  }
}
