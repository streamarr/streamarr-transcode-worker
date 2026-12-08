package com.streamarr.transcode.engine.subtitle;

import lombok.NonNull;

/**
 * A track that the extraction could not produce.
 *
 * @param diagnostic what went wrong, for the worker's log: the codec it rejected, or the end of
 *     FFmpeg's or ffprobe's error output
 */
public record FailedSubtitleTrack(
    int trackNumber, @NonNull SubtitleTrackFailureReason reason, @NonNull String diagnostic)
    implements SubtitleTrackResult {}
