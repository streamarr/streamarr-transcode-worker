package com.streamarr.transcode.engine.subtitle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// The lines are FFmpeg 8.1.3's error output at -v error. The pass maps media streams 2, 5 and 7 to
// outputs 0, 1 and 2, and the filler from input 1 to output 3.
@Tag("UnitTest")
@DisplayName("Pass Error Tests")
class PassErrorsTest {

  private static final List<Integer> PASS_STREAMS = List.of(2, 5, 7);

  @Test
  @DisplayName("Should name the media stream when an error line names its input stream")
  void shouldNameTheMediaStreamWhenAnErrorLineNamesItsInputStream() {
    var errors = new PassErrors(PASS_STREAMS);

    errors.read(
        "[sist#0:5/none @ 0xaaaad2ec9f40] Decoding requested, but no decoder found for: none");

    assertThat(errors.namedStreams()).containsExactly(5);
  }

  @Test
  @DisplayName("Should name the output's media stream when an error line names an output stream")
  void shouldNameTheOutputsMediaStreamWhenAnErrorLineNamesAnOutputStream() {
    var errors = new PassErrors(PASS_STREAMS);

    errors.read("[sost#0:2/webvtt @ 0xaaaad2ecaa40] Error binding an input stream");

    assertThat(errors.namedStreams()).containsExactly(7);
  }

  @Test
  @DisplayName("Should name each media stream once when several error lines name streams")
  void shouldNameEachMediaStreamOnceWhenSeveralErrorLinesNameStreams() {
    var errors = new PassErrors(PASS_STREAMS);

    errors.read("[sist#0:2/subrip @ 0xaaaab48e0a10] Invalid data found when processing input");
    errors.read("[sost#0:0/copy @ 0xaaaac25ac350] Error submitting a packet to the muxer");
    errors.read("[sost#0:1/copy @ 0xaaaac25ac350] Error submitting a packet to the muxer");

    assertThat(errors.namedStreams()).containsExactlyInAnyOrder(2, 5);
  }

  @Test
  @DisplayName("Should name no stream when an error line names the filler")
  void shouldNameNoStreamWhenAnErrorLineNamesTheFiller() {
    var errors = new PassErrors(PASS_STREAMS);

    errors.read("[sost#0:3/copy @ 0xaaaac25ac350] Error submitting a packet to the muxer");
    errors.read("[sist#1:0/pcm_s16le @ 0xaaaab48e0a10] Error while decoding stream");

    assertThat(errors.namedStreams()).isEmpty();
  }

  @Test
  @DisplayName("Should name no stream when an error line names a stream outside the pass")
  void shouldNameNoStreamWhenAnErrorLineNamesAStreamOutsideThePass() {
    var errors = new PassErrors(PASS_STREAMS);

    errors.read("[sist#0:0/h264 @ 0xaaaab48e0a10] Invalid data found when processing input");
    errors.read("[sost#0:4/copy @ 0xaaaac25ac350] Error submitting a packet to the muxer");

    assertThat(errors.namedStreams()).isEmpty();
  }

  @Test
  @DisplayName("Should name no stream when an error line is about a file")
  void shouldNameNoStreamWhenAnErrorLineIsAboutAFile() {
    var errors = new PassErrors(PASS_STREAMS);

    errors.read("[in#0 @ 0xaaaaf4208a10] Error opening input: No such file or directory");
    errors.read("[matroska @ 0xaaab1cd946f0] Subtitle codec mov_text (94213) is not supported.");
    errors.read(
        "[out#0/matroska @ 0xaaab1cd106a0] Could not write header (incorrect codec parameters ?):"
            + " Function not implemented");

    assertThat(errors.namedStreams()).isEmpty();
  }

  @Test
  @DisplayName("Should name no stream when a stream tag comes later in the line")
  void shouldNameNoStreamWhenAStreamTagComesLaterInTheLine() {
    var errors = new PassErrors(PASS_STREAMS);

    errors.read("[in#0 @ 0xaaaaf4208a10] Error opening input: /media/[sist#0:5/x]: No such file");

    assertThat(errors.namedStreams()).isEmpty();
  }

  @Test
  @DisplayName("Should count each decoding error without naming the stream when a cue is rejected")
  void shouldCountEachDecodingErrorWithoutNamingTheStreamWhenACueIsRejected() {
    var errors = new PassErrors(PASS_STREAMS);
    var decodingError =
        "[sist#0:7/mov_text @ 0xaaaab48e0a10] [dec:mov_text @ 0xaaaab48e0f20] Error decoding"
            + " subtitles: Invalid data found when processing input";

    errors.read(decodingError);
    errors.read(
        "[mov_text @ 0xaaaab4968570] Invalid UTF-8 in decoded subtitles text; maybe missing"
            + " -sub_charenc option");
    errors.read(decodingError);

    assertThat(errors.decodeErrors(7)).isEqualTo(2);
    assertThat(errors.decodeErrors(5)).isZero();
    assertThat(errors.namedStreams()).isEmpty();
  }

  @Test
  @DisplayName("Should refuse the streams of the pass when they are missing")
  void shouldRefuseTheStreamsOfThePassWhenTheyAreMissing() {
    assertThatNullPointerException().isThrownBy(() -> new PassErrors(null));
  }

  @Test
  @DisplayName("Should refuse an error line when it is missing")
  void shouldRefuseAnErrorLineWhenItIsMissing() {
    var errors = new PassErrors(PASS_STREAMS);

    assertThatNullPointerException().isThrownBy(() -> errors.read(null));
  }
}
