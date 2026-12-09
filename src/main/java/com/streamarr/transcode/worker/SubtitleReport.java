package com.streamarr.transcode.worker;

import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionFailure;
import com.streamarr.transcode.engine.subtitle.SubtitleExtraction;
import lombok.NonNull;

/**
 * What a subtitle extraction attempt's report call carries: the engine's extraction, or the failure
 * of the whole attempt, which carries no document and no font (streamarr/streamarr-server#60).
 */
sealed interface SubtitleReport {

  record Extracted(@NonNull SubtitleExtraction extraction) implements SubtitleReport {}

  record Failed(@NonNull SubtitleExtractionFailure failure) implements SubtitleReport {}
}
