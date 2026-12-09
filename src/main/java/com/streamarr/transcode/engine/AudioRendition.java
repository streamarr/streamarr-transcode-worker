package com.streamarr.transcode.engine;

import java.util.Optional;
import java.util.OptionalInt;
import lombok.Builder;
import lombok.NonNull;

/**
 * One audio rendition of a job: the source stream that names it, and how the job copies or encodes
 * that stream. The decision always names the rendition's own stream, whatever stream it was built
 * with.
 *
 * @param sourceAudio what the worker read of the stream, which an encode in a named layout
 *     requires. An encode to FLAC requires the stream's sample rate, as a FLAC frame holds that
 *     rate divided by 20 (ADR 0043)
 * @param firstSample the time of the track's first sample, as the worker read it from the source:
 *     the first packet of a track that the job copies, and the probed start of one that it encodes
 */
@Builder
public record AudioRendition(
    int streamIndex,
    @NonNull AudioDecision decision,
    @NonNull Optional<SourceAudio> sourceAudio,
    @NonNull Optional<StreamTime> firstSample) {

  public AudioRendition {
    if (streamIndex < 0) {
      throw new IllegalArgumentException("A rendition names a source stream, not " + streamIndex);
    }

    if (decision.mode() != AudioMode.COPY && decision.mode() != AudioMode.TRANSCODE) {
      throw new IllegalArgumentException(
          "Rendition "
              + streamIndex
              + " copies or encodes its stream, and its mode is "
              + decision.mode());
    }

    if (decision.channelLayout().isPresent() && sourceAudio.isEmpty()) {
      throw new IllegalArgumentException(
          "Rendition "
              + streamIndex
              + " encodes in a named layout, which requires its stream's"
              + " facts");
    }

    if (encodesFlac(decision) && sampleRateOf(sourceAudio).isEmpty()) {
      throw new IllegalArgumentException(
          "Rendition " + streamIndex + " encodes FLAC, which requires its stream's sample rate");
    }

    decision = decision.toBuilder().streamIndex(OptionalInt.of(streamIndex)).build();
  }

  private static boolean encodesFlac(AudioDecision decision) {
    return decision.mode() == AudioMode.TRANSCODE && "flac".equals(decision.codec());
  }

  private static OptionalInt sampleRateOf(Optional<SourceAudio> sourceAudio) {
    return sourceAudio.map(SourceAudio::sampleRate).orElse(OptionalInt.empty());
  }

  public static AudioRenditionBuilder builder() {
    return new AudioRenditionBuilder().sourceAudio(Optional.empty()).firstSample(Optional.empty());
  }

  /** Whether the job encodes the rendition's stream; it copies the stream otherwise. */
  public boolean encodes() {
    return decision.mode() == AudioMode.TRANSCODE;
  }
}
