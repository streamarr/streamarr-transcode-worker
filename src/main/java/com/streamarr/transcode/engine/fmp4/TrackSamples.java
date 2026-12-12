package com.streamarr.transcode.engine.fmp4;

import java.util.List;
import lombok.NonNull;

/** The samples that one {@code traf}, or one fragment, carries for a track, in decode order. */
record TrackSamples(long trackId, @NonNull List<Sample> samples) {}
