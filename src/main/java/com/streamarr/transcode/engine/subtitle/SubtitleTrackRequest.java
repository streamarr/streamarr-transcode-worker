package com.streamarr.transcode.engine.subtitle;

import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * One track of a subtitle extraction attempt.
 *
 * @param language the track's BCP 47 language tag, which chooses the code page of the character set
 *     repair; empty when the track states none
 * @param rightToLeft whether each cue line of the delivered WebVTT document is wrapped in U+202B
 *     and U+202C
 */
@Builder
public record SubtitleTrackRequest(
    int trackNumber,
    @NonNull SubtitleSource source,
    @NonNull Optional<String> language,
    boolean rightToLeft) {}
