package com.streamarr.transcode.engine.fmp4;

import com.streamarr.transcode.engine.SourceAudio;
import com.streamarr.transcode.engine.StreamTime;
import com.streamarr.transcode.engine.TimeBase;
import java.util.Optional;

/**
 * Finds the first packet that every attempt keeps of a copied track whose packets each hold the
 * same number of samples. Each packet of an E-AC-3 copy holds six audio blocks. Each packet of any
 * other copy holds as many samples as each of the track's decoded frames after its first. Every
 * attempt drops the packets that start before media time zero (streamarr/streamarr-server#503).
 */
public record CopiedFrames(int sampleRate, long frameSamples) {

  private static final String EAC3 = "eac3";

  /**
   * Returns the copied track's sample rate and the samples of each of the copy's packets, or empty
   * when the worker read no sample rate of the track, or no frames of a track other than E-AC-3.
   */
  public static Optional<CopiedFrames> of(SourceAudio source) {
    if (source.sampleRate().isEmpty()) {
      return Optional.empty();
    }

    var rate = source.sampleRate().getAsInt();
    if (EAC3.equals(source.codec())) {
      return Optional.of(new CopiedFrames(rate, DolbyDigitalFrames.EAC3_SAMPLE_SAMPLES));
    }

    return source.frames().map(frames -> new CopiedFrames(rate, frames.frameSamples()));
  }

  /**
   * Returns the start of the first packet at or after zero, at the track's sample rate, when the
   * track's first packet starts at the given time.
   */
  public StreamTime firstAtOrAfterZero(StreamTime firstPacket) {
    // The producer counts a copy's packets from the copy's first packet at the copy's sample rate.
    var start = firstPacket.mediaTime().roundedIn(new TimeBase(1, sampleRate));
    var dropped = Math.max(0, Math.ceilDiv(-start, frameSamples)) * frameSamples;
    return new StreamTime(start + dropped, 1, sampleRate);
  }
}
