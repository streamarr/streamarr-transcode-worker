package com.streamarr.transcode.engine.fmp4;

import java.util.OptionalLong;
import lombok.Builder;
import lombok.NonNull;
import lombok.With;

/**
 * A copied sample as FFmpeg wrote it: its source time and its duration rebuilt from its sample
 * count, in the track's timescale, and the position its frame header gives, if any.
 */
@Builder
@With
record CopiedFrame(long sourceTime, long duration, @NonNull OptionalLong headerPosition) {}
