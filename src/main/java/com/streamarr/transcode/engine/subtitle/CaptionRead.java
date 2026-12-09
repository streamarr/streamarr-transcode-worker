package com.streamarr.transcode.engine.subtitle;

import java.nio.file.Path;
import java.util.OptionalLong;
import lombok.NonNull;

/**
 * The captions that a video stream of the media file carries, and where the file's media time
 * starts on that stream's clock; empty when the probe states no start time.
 */
record CaptionRead(
    @NonNull Path media, int videoStreamIndex, @NonNull OptionalLong mediaStartMicros) {}
