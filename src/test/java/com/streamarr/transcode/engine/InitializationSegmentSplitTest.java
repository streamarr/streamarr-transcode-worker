package com.streamarr.transcode.engine;

import static com.streamarr.transcode.engine.InitializationSegmentFixtures.bytesOfInitializationSegment;
import static com.streamarr.transcode.engine.InitializationSegmentFixtures.initializationSegment;
import static com.streamarr.transcode.engine.IsoBoxes.VIDEO_TRACK_ID;
import static com.streamarr.transcode.engine.IsoBoxes.box;
import static com.streamarr.transcode.engine.IsoBoxes.concat;
import static com.streamarr.transcode.engine.IsoBoxes.fourcc;
import static com.streamarr.transcode.engine.IsoBoxes.ftyp;
import static com.streamarr.transcode.engine.IsoBoxes.fullBox;
import static com.streamarr.transcode.engine.IsoBoxes.moov;
import static com.streamarr.transcode.engine.IsoBoxes.u32;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.transcode.engine.FragmentedMp4Exception.Reason;
import com.streamarr.transcode.engine.IsoBoxes.Track;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Splits initialization segments that the pinned worker image wrote;
 * src/test/resources/initialization-segments/README.md describes each one and how to record them
 * again.
 */
@Tag("UnitTest")
@DisplayName("Initialization Segment Split Tests")
class InitializationSegmentSplitTest {

  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksOfRecordedOutputs")
  @DisplayName(
      "Should give each track the initialization segment that FFmpeg writes for it alone when the"
          + " output holds several tracks")
  void
      shouldGiveEachTrackTheInitializationSegmentThatFfmpegWritesForItAloneWhenTheOutputHoldsSeveralTracks(
          TrackOfOutput track) {
    var split = InitializationSegmentSplit.byTrack(initializationSegment(track.output()));

    assertThat(split)
        .hasEntrySatisfying(
            track.trackId(),
            segment ->
                assertThat(segment.bytes())
                    .inHexadecimal()
                    .isEqualTo(bytesOfInitializationSegment(track.alone())));
  }

  static Stream<TrackOfOutput> tracksOfRecordedOutputs() {
    return Stream.of(
            RecordedOutput.builder()
                .file("renditions-libx264-aac-ac3-flac.mp4")
                .tracksAlone(
                    List.of(
                        "track-libx264.mp4", "track-aac.mp4", "track-ac3.mp4", "track-flac.mp4"))
                .build(),
            RecordedOutput.builder()
                .file("renditions-libsvtav1-opus-eac3-alac.mp4")
                .tracksAlone(
                    List.of(
                        "track-libsvtav1.mp4",
                        "track-opus.mp4",
                        "track-eac3.mp4",
                        "track-alac.mp4"))
                .build(),
            RecordedOutput.builder()
                .file("renditions-dolby-vision-truehd-aac.mp4")
                .tracksAlone(List.of("track-dolby-vision.mp4", "track-truehd.mp4", "track-aac.mp4"))
                .build())
        .flatMap(RecordedOutput::tracks);
  }

  @Test
  @DisplayName(
      "Should key every track by its track ID in the order of the movie box when the output holds"
          + " several tracks")
  void shouldKeyEveryTrackByItsTrackIdInTheOrderOfTheMovieBoxWhenTheOutputHoldsSeveralTracks() {
    var split =
        InitializationSegmentSplit.byTrack(
            initializationSegment("renditions-libsvtav1-opus-eac3-alac.mp4"));

    assertThat(split.sequencedKeySet()).containsExactly(1L, 2L, 3L, 4L);
  }

  @Test
  @DisplayName(
      "Should renumber the track and put it in the alternate group of a lone sound track when its"
          + " track header is version 1")
  void
      shouldRenumberTheTrackAndPutItInTheAlternateGroupOfALoneSoundTrackWhenItsTrackHeaderIsVersion1() {
    var output =
        new InitializationSegment(
            concat(
                ftyp(),
                moov(
                    Track.video().build(),
                    Track.audio().trackId(2).headerVersion(1).alternateGroup(2).build())));

    var split = InitializationSegmentSplit.byTrack(output);

    var trackAlone =
        concat(ftyp(), moov(Track.audio().trackId(1).headerVersion(1).alternateGroup(1).build()));
    assertThat(split)
        .hasEntrySatisfying(
            2L, segment -> assertThat(segment.bytes()).inHexadecimal().isEqualTo(trackAlone));
  }

  @Test
  @DisplayName("Should refuse the output when its movie extends box holds no trex of a track")
  void shouldRefuseTheOutputWhenItsMovieExtendsBoxHoldsNoTrexOfATrack() {
    var video = Track.video().build();
    var audio = Track.audio().build();
    var output =
        new InitializationSegment(
            concat(
                ftyp(),
                box(
                    "moov",
                    fullBox("mvhd", 0, new byte[96]),
                    video.trak(),
                    audio.trak(),
                    box("mvex", video.trex()))));

    assertThatThrownBy(() -> InitializationSegmentSplit.byTrack(output))
        .isInstanceOfSatisfying(
            FragmentedMp4Exception.class,
            exception -> assertThat(exception.getReason()).isEqualTo(Reason.MALFORMED_BOX));
  }

  @Test
  @DisplayName("Should refuse the output when a track is neither video nor sound")
  void shouldRefuseTheOutputWhenATrackIsNeitherVideoNorSound() {
    var output =
        new InitializationSegment(
            concat(
                ftyp(),
                moov(Track.video().build(), Track.audio().trackId(2).handler("text").build())));

    assertThatThrownBy(() -> InitializationSegmentSplit.byTrack(output))
        .isInstanceOfSatisfying(
            FragmentedMp4Exception.class,
            exception -> assertThat(exception.getReason()).isEqualTo(Reason.OUTPUT_MISMATCH));
  }

  @Test
  @DisplayName("Should refuse the output when a track header ends before its alternate group")
  void shouldRefuseTheOutputWhenATrackHeaderEndsBeforeItsAlternateGroup() {
    var handler =
        fullBox("hdlr", 0, u32(0), fourcc("vide"), new byte[12], fourcc("name"), new byte[1]);
    var trak =
        box("trak", fullBox("tkhd", 0, u32(0), u32(0), u32(VIDEO_TRACK_ID)), box("mdia", handler));
    var output =
        new InitializationSegment(
            concat(
                ftyp(),
                box(
                    "moov",
                    fullBox("mvhd", 0, new byte[96]),
                    trak,
                    box("mvex", Track.video().build().trex()))));

    assertThatThrownBy(() -> InitializationSegmentSplit.byTrack(output))
        .isInstanceOfSatisfying(
            FragmentedMp4Exception.class,
            exception -> assertThat(exception.getReason()).isEqualTo(Reason.MALFORMED_BOX));
  }

  @Test
  @DisplayName(
      "Should refuse the output when an elementary stream descriptor ends before its ES_ID")
  void shouldRefuseTheOutputWhenAnElementaryStreamDescriptorEndsBeforeItsEsId() {
    var sampleEntry = box("mp4a", new byte[28], fullBox("esds", 0, new byte[] {3, 0}));
    var output =
        new InitializationSegment(
            concat(
                ftyp(),
                moov(Track.video().build(), Track.audio().sampleEntry(sampleEntry).build())));

    assertThatThrownBy(() -> InitializationSegmentSplit.byTrack(output))
        .isInstanceOfSatisfying(
            FragmentedMp4Exception.class,
            exception -> assertThat(exception.getReason()).isEqualTo(Reason.MALFORMED_BOX));
  }

  // A recorded output and FFmpeg's own output of each of its tracks, in the order of its trak
  // boxes, whose track IDs FFmpeg counts from 1.
  @Builder
  private record RecordedOutput(String file, List<String> tracksAlone) {

    Stream<TrackOfOutput> tracks() {
      return IntStream.range(0, tracksAlone.size())
          .mapToObj(index -> new TrackOfOutput(file, index + 1L, tracksAlone.get(index)));
    }
  }

  record TrackOfOutput(String output, long trackId, String alone) {

    @Override
    public String toString() {
      return alone + " from " + output;
    }
  }
}
