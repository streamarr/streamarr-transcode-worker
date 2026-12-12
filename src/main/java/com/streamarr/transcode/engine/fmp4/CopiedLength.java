package com.streamarr.transcode.engine.fmp4;

import java.util.OptionalLong;
import lombok.NonNull;

/**
 * One copied sample's duration, the step of its codec's frame grid, and the position its frame
 * header gives, if any, in ticks of the track's timescale.
 */
record CopiedLength(long duration, long gridStep, @NonNull OptionalLong headerPosition) {}
