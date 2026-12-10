package com.streamarr.transcode.engine;

import java.util.Optional;

/**
 * The packets of a copied track, each of which holds as many samples as each decoded frame after
 * the track's first frame. Every attempt drops the packets that start before media time zero
 * (streamarr/streamarr-server#503).
 */
record CopiedPackets(int sampleRate, int samples) {

  /**
   * Returns the copied track's packets, or empty when the worker read no sample rate or no frames
   * of the track.
   */
  static Optional<CopiedPackets> of(SourceAudio source) {
    if (source.sampleRate().isEmpty() || source.frames().isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(
        new CopiedPackets(
            source.sampleRate().getAsInt(), source.frames().orElseThrow().frameSamples()));
  }

  /**
   * Returns the samples of the packets that start before zero, at the track's sample rate, when the
   * track's first packet starts at the given time.
   */
  int samplesBeforeZero(StreamTime firstPacket) {
    var start = firstPacket.mediaTime().roundedIn(new TimeBase(1, sampleRate));
    return Math.toIntExact(Math.max(0, Math.ceilDiv(-start, samples)) * samples);
  }
}
