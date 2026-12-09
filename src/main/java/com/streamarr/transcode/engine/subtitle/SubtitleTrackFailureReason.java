package com.streamarr.transcode.engine.subtitle;

/** Why a track failed, as the worker contract's SubtitleTrackFailure states it. */
public enum SubtitleTrackFailureReason {
  /**
   * The worker cannot read the file that holds the track, or a caption track's stream is no video
   * stream of the media file.
   */
  SOURCE_UNAVAILABLE,
  /**
   * The media file has no subtitle stream at the track's stream index, or the subtitle file holds
   * no subtitle stream.
   */
  NOT_A_SUBTITLE_STREAM,
  /** The track's codec is an image subtitle codec, such as PGS, VobSub or DVB. */
  IMAGE_SUBTITLE_CODEC,
  /** The track's codec is a subtitle codec that the extraction does not extract. */
  UNSUPPORTED_CODEC,
  /** FFmpeg could not read the track, or wrote no WebVTT document for it. */
  EXTRACTION_FAILED,
  /** A document of the track is longer than the attempt's document length limit. */
  DOCUMENT_TOO_LARGE
}
