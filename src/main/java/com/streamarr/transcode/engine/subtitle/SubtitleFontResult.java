package com.streamarr.transcode.engine.subtitle;

/** What reading a font attachment came to. */
public sealed interface SubtitleFontResult permits ExtractedSubtitleFont, FailedSubtitleFont {}
