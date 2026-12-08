package com.streamarr.transcode.engine.subtitle;

import lombok.NonNull;

/**
 * A font attachment that the extraction could not deliver.
 *
 * @param diagnostic what went wrong, for the worker's log
 */
public record FailedSubtitleFont(
    @NonNull SubtitleFontFailureReason reason, @NonNull String diagnostic)
    implements SubtitleFontResult {}
