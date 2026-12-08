package com.streamarr.transcode.engine;

import java.util.List;
import java.util.Optional;
import lombok.NonNull;

/**
 * The video and sound tracks an initialization segment declares, the sound tracks in the order of
 * their {@code trak} boxes.
 */
record MovieTracks(@NonNull Optional<VideoTrack> video, @NonNull List<AudioTrack> soundTracks) {

  MovieTracks {
    soundTracks = List.copyOf(soundTracks);
  }

  /**
   * The movie's one sound track, which a variant's media segments carry; empty when it declares
   * none.
   *
   * @throws IllegalStateException when the movie declares several sound tracks, which only a
   *     rendition job's output does, and whose variant reads only the video
   */
  Optional<AudioTrack> audio() {
    if (soundTracks.size() > 1) {
      throw new IllegalStateException(
          "the movie declares " + soundTracks.size() + " sound tracks, not one");
    }

    return soundTracks.stream().findFirst();
  }
}
