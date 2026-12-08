package com.streamarr.transcode.engine.subtitle;

import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * A font attachment of the media file.
 *
 * @param streamIndex the ffprobe index of the attachment stream
 * @param fileName the attachment's file name as the media file states it; empty when it is missing
 *     or holds more bytes of UTF-8 than the stated limit
 * @param mediaType the attachment's media type as the media file states it; empty when it is
 *     missing or holds more bytes of UTF-8 than the stated limit
 */
@Builder
public record SubtitleFont(
    int streamIndex,
    @NonNull Optional<String> fileName,
    @NonNull Optional<String> mediaType,
    @NonNull SubtitleFontResult result) {}
