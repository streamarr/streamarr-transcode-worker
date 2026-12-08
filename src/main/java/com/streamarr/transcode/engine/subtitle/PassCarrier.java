package com.streamarr.transcode.engine.subtitle;

import java.nio.ByteBuffer;
import java.util.List;
import lombok.NonNull;

/**
 * The Matroska carrier that a pass wrote, with its error output.
 *
 * @param tracks the carrier's tracks, so that carrier stream {@code k} is {@code tracks.get(k)}
 */
record PassCarrier(
    @NonNull ByteBuffer carrier, @NonNull PassErrors errors, @NonNull List<GatedTrack> tracks) {}
