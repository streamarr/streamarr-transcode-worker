package com.streamarr.transcode.engine;

/** An image subtitle format that the engine burns into an encode's pictures (ADR 0097). */
public enum ImageSubtitleFormat {
  PGS("pgssub"),
  VOBSUB("dvdsub"),
  DVB("dvbsub");

  private final String decoder;

  ImageSubtitleFormat(String decoder) {
    this.decoder = decoder;
  }

  /** The name of FFmpeg's decoder of the format. */
  String decoder() {
    return decoder;
  }
}
