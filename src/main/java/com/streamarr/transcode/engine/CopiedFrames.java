package com.streamarr.transcode.engine;

import java.util.Optional;

/**
 * Finds the first packet that every attempt keeps of a copied track whose every packet holds as
 * many samples as each of the track's decoded frames after its first. Every attempt drops the
 * packets that start before media time zero (streamarr/streamarr-server#503).
 */
record CopiedFrames(int sampleRate, int frameSamples) {

  /**
   * Returns the copied track's sample rate and frame length, or empty when the worker read no
   * sample rate or no frames of the track.
   */
  static Optional<CopiedFrames> of(SourceAudio source) {
    if (source.sampleRate().isEmpty() || source.frames().isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(
        new CopiedFrames(
            source.sampleRate().getAsInt(), source.frames().orElseThrow().frameSamples()));
  }

  /**
   * Returns the start of the first packet at or after zero, at the track's sample rate, when the
   * track's first packet starts at the given time.
   */
  StreamTime firstAtOrAfterZero(StreamTime firstPacket) {
    // The producer counts a copy's packets from the copy's first packet at the copy's sample rate.
    var start = firstPacket.mediaTime().roundedIn(new TimeBase(1, sampleRate));
    var dropped = Math.max(0, Math.ceilDiv(-start, frameSamples)) * frameSamples;
    return new StreamTime(start + dropped, 1, sampleRate);
  }
}
