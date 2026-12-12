package com.streamarr.transcode.engine.fmp4;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Movie Tracks Tests")
class MovieTracksTest {

  private static final AudioTrack FIRST_SOUND_TRACK = new AudioTrack(2, 48_000);
  private static final AudioTrack SECOND_SOUND_TRACK = new AudioTrack(3, 44_100);

  @Test
  @DisplayName("Should name the movie's one sound track when the movie declares one")
  void shouldNameTheMoviesOneSoundTrackWhenTheMovieDeclaresOne() {
    var tracks = new MovieTracks(Optional.empty(), List.of(FIRST_SOUND_TRACK));

    assertThat(tracks.audio()).contains(FIRST_SOUND_TRACK);
  }

  @Test
  @DisplayName("Should name no sound track when the movie declares none")
  void shouldNameNoSoundTrackWhenTheMovieDeclaresNone() {
    var tracks = new MovieTracks(Optional.empty(), List.of());

    assertThat(tracks.audio()).isEmpty();
  }

  @Test
  @DisplayName("Should refuse to name one sound track when the movie declares several")
  void shouldRefuseToNameOneSoundTrackWhenTheMovieDeclaresSeveral() {
    var tracks = new MovieTracks(Optional.empty(), List.of(FIRST_SOUND_TRACK, SECOND_SOUND_TRACK));

    assertThatIllegalStateException().isThrownBy(tracks::audio);
  }
}
