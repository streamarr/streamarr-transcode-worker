package com.streamarr.transcode.engine.fmp4;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/** The sound track an initialization segment declares: its track id and timescale. */
record AudioTrack(long trackId, long timescale) {

  private static final String AUDIO_HANDLER = "soun";

  /** Finds the first sound track of a {@code moov}; empty when it declares none. */
  static Optional<AudioTrack> of(BoxView moov) {
    return soundTracksOf(moov).findFirst();
  }

  /** Every sound track of a {@code moov}, in the order of their {@code trak} boxes. */
  static List<AudioTrack> allOf(BoxView moov) {
    return soundTracksOf(moov).toList();
  }

  private static Stream<AudioTrack> soundTracksOf(BoxView moov) {
    return moov.children("trak").stream()
        .map(TrackBox::new)
        .filter(trak -> trak.handler().equals(AUDIO_HANDLER))
        .map(trak -> new AudioTrack(trak.trackId(), trak.timescale()));
  }
}
