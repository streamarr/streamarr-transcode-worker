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
import com.streamarr.transcode.fixtures.TopLevelBoxes;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Splits initialization segments that the pinned worker image wrote;
 * src/test/resources/initialization-segments/README.md describes each one and how to record them
 * again.
 */
@Tag("UnitTest")
@DisplayName("Initialization Segment Split Tests")
class InitializationSegmentSplitTest {

  // The recordings write compact box headers only.
  private static final int BOX_HEADER_BYTES = 8;
  private static final int BOX_TYPE_BYTES = 4;
  // An stsd's version, flags and entry_count, before its sample entries.
  private static final int SAMPLE_DESCRIPTION_FIELDS = 8;
  private static final int ESDS_BYTES_BEFORE_ES_ID = 9;
  // A dOps box's Version and OutputChannelCount, before its PreSkip.
  private static final int DOPS_FIELDS_BEFORE_PRE_SKIP = 2;
  // The split reads only whether a copy strips Dolby Vision, which no encode does.
  private static final VideoDecision ENCODE = VideoDecisionFixtures.encodeBuilder().build();

  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksOfRecordedOutputs")
  @DisplayName(
      "Should give each track the initialization segment that FFmpeg writes for it alone when the"
          + " output holds several tracks")
  void
      shouldGiveEachTrackTheInitializationSegmentThatFfmpegWritesForItAloneWhenTheOutputHoldsSeveralTracks(
          TrackOfOutput track) {
    var split =
        InitializationSegmentSplit.byTrack(track.video(), initializationSegment(track.output()));

    assertThat(split)
        .hasEntrySatisfying(
            track.trackId(),
            segment ->
                assertThat(segment.bytes()).inHexadecimal().isEqualTo(track.expectedAlone()));
  }

  static Stream<TrackOfOutput> tracksOfRecordedOutputs() {
    return Stream.of(
            RecordedOutput.builder()
                .file("renditions-libx264-aac-ac3-flac.mp4")
                .video(ENCODE)
                .tracksAlone(
                    List.of(
                        "track-libx264.mp4", "track-aac.mp4", "track-ac3.mp4", "track-flac.mp4"))
                .build(),
            RecordedOutput.builder()
                .file("renditions-libsvtav1-opus-eac3-alac.mp4")
                .video(
                    VideoDecisionFixtures.encodeBuilder()
                        .codecProfile(VideoCodecProfile.AV1_MAIN)
                        .tier(Optional.of(VideoCodecTier.MAIN))
                        .level(0)
                        .codecString("av01.0.00M.08")
                        .build())
                .tracksAlone(
                    List.of(
                        "track-libsvtav1.mp4",
                        "track-opus.mp4",
                        "track-eac3.mp4",
                        "track-alac.mp4"))
                .build(),
            RecordedOutput.builder()
                .file("renditions-dolby-vision-truehd-aac.mp4")
                .video(VideoDecisionFixtures.copyOf("dvh1.05.01"))
                .tracksAlone(List.of("track-dolby-vision.mp4", "track-truehd.mp4", "track-aac.mp4"))
                .build(),
            RecordedOutput.builder()
                .file("renditions-stripped-dolby-vision-ac3-aac.mp4")
                .video(
                    VideoDecisionFixtures.copyBuilder()
                        .codecString("hvc1.2.4.L60.90")
                        .bitstreamRewrites(Set.of(BitstreamRewrite.STRIP_DOLBY_VISION))
                        .build())
                .tracksAlone(
                    List.of("track-stripped-dolby-vision.mp4", "track-ac3.mp4", "track-aac.mp4"))
                .build())
        .flatMap(RecordedOutput::tracks);
  }

  // FFmpeg lists one more sample entry when a copied packet carries new codec configuration
  // (libavformat/movenc.c, mov_write_stsd_tag), and writes the track's ID into each entry's esds.
  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksOfRecordedOutputs")
  @DisplayName(
      "Should give each track the initialization segment that FFmpeg writes for it alone when its"
          + " sample description lists two sample entries")
  void
      shouldGiveEachTrackTheInitializationSegmentThatFfmpegWritesForItAloneWhenItsSampleDescriptionListsTwoSampleEntries(
          TrackOfOutput track) {
    var output =
        SampleDescription.builder()
            .trackId(track.trackId())
            .entryCount(2)
            .entries(2)
            .build()
            .appliedTo(bytesOfInitializationSegment(track.output()));

    var split =
        InitializationSegmentSplit.byTrack(track.video(), new InitializationSegment(output));

    var alone =
        SampleDescription.builder()
            .trackId(1)
            .entryCount(2)
            .entries(2)
            .build()
            .appliedTo(track.expectedAlone());
    assertThat(split)
        .hasEntrySatisfying(
            track.trackId(),
            segment -> assertThat(segment.bytes()).inHexadecimal().isEqualTo(alone));
  }

  @Test
  @DisplayName(
      "Should give every sample entry's elementary stream the lone track's ID when a sound track"
          + " lists two sample entries")
  void shouldGiveEverySampleEntrysElementaryStreamTheLoneTracksIdWhenASoundTrackListsTwoEntries() {
    var output =
        SampleDescription.builder()
            .trackId(2)
            .entryCount(2)
            .entries(2)
            .build()
            .appliedTo(bytesOfInitializationSegment("renditions-libx264-aac-ac3-flac.mp4"));

    var split = InitializationSegmentSplit.byTrack(ENCODE, new InitializationSegment(output));

    assertThat(split)
        .hasEntrySatisfying(
            2L, segment -> assertThat(elementaryStreamIdsOf(segment)).containsExactly(1, 1));
  }

  // A rendition drops every frame before media time zero, and the frames before zero hold the Opus
  // encoder's priming samples. A pre-skip above 0 would make a decoder discard source samples.
  @ParameterizedTest(name = "{0} sample entries")
  @ValueSource(ints = {1, 2})
  @DisplayName(
      "Should write a pre-skip of 0 in every sample entry of an Opus track when the output holds an"
          + " Opus track")
  void shouldWriteAPreSkipOf0InEverySampleEntryOfAnOpusTrackWhenTheOutputHoldsAnOpusTrack(
      int entries) {
    var output =
        SampleDescription.builder()
            .trackId(2)
            .entryCount(entries)
            .entries(entries)
            .build()
            .appliedTo(bytesOfInitializationSegment("renditions-libsvtav1-opus-eac3-alac.mp4"));

    var split = InitializationSegmentSplit.byTrack(ENCODE, new InitializationSegment(output));

    assertThat(split)
        .hasEntrySatisfying(
            2L,
            segment ->
                assertThat(opusPreSkipsOf(segment)).isEqualTo(Collections.nCopies(entries, 0)));
  }

  @Test
  @DisplayName("Should refuse the output when an Opus specific box ends before its pre-skip")
  void shouldRefuseTheOutputWhenAnOpusSpecificBoxEndsBeforeItsPreSkip() {
    var sampleEntry = box("Opus", new byte[28], box("dOps", new byte[] {0, 2, 1}));
    var output =
        new InitializationSegment(
            concat(
                ftyp(),
                moov(Track.video().build(), Track.audio().sampleEntry(sampleEntry).build())));

    assertThatThrownBy(() -> InitializationSegmentSplit.byTrack(ENCODE, output))
        .isInstanceOfSatisfying(
            FragmentedMp4Exception.class,
            exception -> assertThat(exception.getReason()).isEqualTo(Reason.MALFORMED_BOX));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sampleDescriptionsCountingOtherEntries")
  @DisplayName(
      "Should refuse the output when a sample description counts other sample entries than it"
          + " holds")
  void shouldRefuseTheOutputWhenASampleDescriptionCountsOtherSampleEntriesThanItHolds(
      SampleDescription description) {
    var output =
        description.appliedTo(bytesOfInitializationSegment("renditions-libx264-aac-ac3-flac.mp4"));

    assertThatThrownBy(
            () -> InitializationSegmentSplit.byTrack(ENCODE, new InitializationSegment(output)))
        .isInstanceOfSatisfying(
            FragmentedMp4Exception.class,
            exception -> assertThat(exception.getReason()).isEqualTo(Reason.MALFORMED_BOX));
  }

  @Test
  @DisplayName(
      "Should refuse the output when a video track's sample description counts other sample"
          + " entries than it holds")
  void shouldRefuseTheOutputWhenAVideoTracksSampleDescriptionCountsOtherSampleEntriesThanItHolds() {
    var output =
        SampleDescription.builder()
            .trackId(VIDEO_TRACK_ID)
            .entryCount(2)
            .entries(1)
            .build()
            .appliedTo(bytesOfInitializationSegment("libx264-1080p30.mp4"));

    assertThatThrownBy(
            () -> InitializationSegmentSplit.byTrack(ENCODE, new InitializationSegment(output)))
        .isInstanceOfSatisfying(
            FragmentedMp4Exception.class,
            exception -> assertThat(exception.getReason()).isEqualTo(Reason.MALFORMED_BOX));
  }

  @Test
  @DisplayName("Should refuse the output when a track's sample description holds no sample entry")
  void shouldRefuseTheOutputWhenATracksSampleDescriptionHoldsNoSampleEntry() {
    var output =
        SampleDescription.builder()
            .trackId(2)
            .entryCount(0)
            .entries(0)
            .build()
            .appliedTo(bytesOfInitializationSegment("renditions-libx264-aac-ac3-flac.mp4"));

    assertThatThrownBy(
            () -> InitializationSegmentSplit.byTrack(ENCODE, new InitializationSegment(output)))
        .isInstanceOfSatisfying(
            FragmentedMp4Exception.class,
            exception -> assertThat(exception.getReason()).isEqualTo(Reason.MALFORMED_BOX));
  }

  static Stream<SampleDescription> sampleDescriptionsCountingOtherEntries() {
    return Stream.of(
        SampleDescription.builder().trackId(2).entryCount(2).entries(1).build(),
        SampleDescription.builder().trackId(2).entryCount(1).entries(2).build());
  }

  @Test
  @DisplayName(
      "Should key every track by its track ID in the order of the movie box when the output holds"
          + " several tracks")
  void shouldKeyEveryTrackByItsTrackIdInTheOrderOfTheMovieBoxWhenTheOutputHoldsSeveralTracks() {
    var split =
        InitializationSegmentSplit.byTrack(
            ENCODE, initializationSegment("renditions-libsvtav1-opus-eac3-alac.mp4"));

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

    var split = InitializationSegmentSplit.byTrack(ENCODE, output);

    var trackAlone =
        concat(ftyp(), moov(Track.audio().trackId(1).headerVersion(1).alternateGroup(1).build()));
    assertThat(split)
        .hasEntrySatisfying(
            2L, segment -> assertThat(segment.bytes()).inHexadecimal().isEqualTo(trackAlone));
  }

  @Test
  @DisplayName(
      "Should keep every box of the movie extends box but the other tracks' trex boxes when the"
          + " output's movie extends box holds a movie extends header")
  void shouldKeepEveryBoxOfTheMovieExtendsBoxButTheOtherTracksTrexBoxesWhenItHoldsAHeader() {
    var mvhd = fullBox("mvhd", 0, new byte[96]);
    var mehd = fullBox("mehd", 0, u32(48_000));
    var video = Track.video().build();
    var audio = Track.audio().build();
    var output =
        new InitializationSegment(
            concat(
                ftyp(),
                box(
                    "moov",
                    mvhd,
                    video.trak(),
                    audio.trak(),
                    box("mvex", mehd, video.trex(), audio.trex()))));

    var split = InitializationSegmentSplit.byTrack(ENCODE, output);

    var audioAlone = Track.audio().trackId(1).alternateGroup(1).build();
    var trackAlone =
        concat(ftyp(), box("moov", mvhd, audioAlone.trak(), box("mvex", mehd, audioAlone.trex())));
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

    assertThatThrownBy(() -> InitializationSegmentSplit.byTrack(ENCODE, output))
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

    assertThatThrownBy(() -> InitializationSegmentSplit.byTrack(ENCODE, output))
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

    assertThatThrownBy(() -> InitializationSegmentSplit.byTrack(ENCODE, output))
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

    assertThatThrownBy(() -> InitializationSegmentSplit.byTrack(ENCODE, output))
        .isInstanceOfSatisfying(
            FragmentedMp4Exception.class,
            exception -> assertThat(exception.getReason()).isEqualTo(Reason.MALFORMED_BOX));
  }

  // The ES_ID of each sample entry of the segment's one track, read from the esds as FFmpeg writes
  // it: after its version and flags, the ES_Descriptor's tag and four length bytes
  // (libavformat/movenc.c, put_descr).
  private static List<Integer> elementaryStreamIdsOf(InitializationSegment segment) {
    return sampleEntriesOf(segment).stream()
        .map(
            entry ->
                CodecConfigurationReader.audioChildrenOf(entry)
                    .requiredChild("esds")
                    .fields()
                    .skip(ESDS_BYTES_BEFORE_ES_ID)
                    .u16())
        .toList();
  }

  // The PreSkip of each sample entry's dOps box, which follows the box's Version and
  // OutputChannelCount (Encapsulation of Opus in ISO Base Media File Format, 4.3.2).
  private static List<Integer> opusPreSkipsOf(InitializationSegment segment) {
    return sampleEntriesOf(segment).stream()
        .map(
            entry ->
                CodecConfigurationReader.audioChildrenOf(entry)
                    .requiredChild("dOps")
                    .fields()
                    .skip(DOPS_FIELDS_BEFORE_PRE_SKIP)
                    .u16())
        .toList();
  }

  // Returns every sample entry of the segment's one track.
  private static List<BoxView> sampleEntriesOf(InitializationSegment segment) {
    return new BoxView("initialization segment", ByteBuffer.wrap(segment.bytes()))
        .requiredChild("moov")
        .requiredChild("trak")
        .requiredChild("mdia")
        .requiredChild("minf")
        .requiredChild("stbl")
        .requiredChild("stsd")
        .after(SAMPLE_DESCRIPTION_FIELDS)
        .children();
  }

  // Returns the position of the first occurrence of the target in the bytes, or -1.
  private static int indexOf(byte[] bytes, byte[] target) {
    for (var start = 0; start <= bytes.length - target.length; start++) {
      if (Arrays.equals(bytes, start, start + target.length, target, 0, target.length)) {
        return start;
      }
    }

    return -1;
  }

  /**
   * The sample description of one track of a recorded output, which FFmpeg wrote with one sample
   * entry, rewritten to count {@code entryCount} entries and to hold that entry {@code entries}
   * times. Every box that holds it gets its size anew.
   */
  @Builder
  record SampleDescription(long trackId, long entryCount, int entries) {

    byte[] appliedTo(byte[] output) {
      var rebuilt = new ByteArrayOutputStream();
      for (var each : TopLevelBoxes.of(output)) {
        var bytes = Arrays.copyOfRange(output, each.start(), each.end());
        rebuilt.writeBytes(
            switch (each.type()) {
              case "moov", "mdia", "minf", "stbl" -> box(each.type(), appliedTo(bodyOf(bytes)));
              case "trak" ->
                  trackIdOf(bytes) == trackId ? box("trak", appliedTo(bodyOf(bytes))) : bytes;
              case "stsd" -> rewritten(bytes);
              default -> bytes;
            });
      }

      return rebuilt.toByteArray();
    }

    private byte[] rewritten(byte[] stsd) {
      var recordedEntries = ByteBuffer.wrap(stsd).getInt(BOX_HEADER_BYTES + Integer.BYTES);
      assertThat(recordedEntries).as("the recorded stsd's entry_count").isOne();
      var entry =
          Arrays.copyOfRange(stsd, BOX_HEADER_BYTES + SAMPLE_DESCRIPTION_FIELDS, stsd.length);
      return fullBox(
          "stsd",
          0,
          u32(entryCount),
          concat(Collections.nCopies(entries, entry).toArray(byte[][]::new)));
    }

    private static long trackIdOf(byte[] trak) {
      return new TrackBox(new BoxView("trak", ByteBuffer.wrap(bodyOf(trak)))).trackId();
    }

    private static byte[] bodyOf(byte[] box) {
      return Arrays.copyOfRange(box, BOX_HEADER_BYTES, box.length);
    }

    @Override
    public String toString() {
      return "track " + trackId + " counting " + entryCount + " entries and holding " + entries;
    }
  }

  // A recorded output and FFmpeg's own output of each of its tracks, in the order of its trak
  // boxes, whose track IDs FFmpeg counts from 1.
  @Builder
  private record RecordedOutput(String file, VideoDecision video, List<String> tracksAlone) {

    Stream<TrackOfOutput> tracks() {
      return IntStream.range(0, tracksAlone.size())
          .mapToObj(
              index ->
                  TrackOfOutput.builder()
                      .output(file)
                      .video(video)
                      .trackId(index + 1L)
                      .alone(tracksAlone.get(index))
                      .build());
    }
  }

  @Builder
  record TrackOfOutput(String output, VideoDecision video, long trackId, String alone) {

    // Returns FFmpeg's own output of the track alone, except that an Opus track's dOps box names a
    // pre-skip of 0, because a rendition drops the frame that holds the encoder's priming samples.
    byte[] expectedAlone() {
      var bytes = bytesOfInitializationSegment(alone);
      var type = indexOf(bytes, "dOps".getBytes(StandardCharsets.US_ASCII));
      if (type < 0) {
        return bytes;
      }

      ByteBuffer.wrap(bytes)
          .putShort(type + BOX_TYPE_BYTES + DOPS_FIELDS_BEFORE_PRE_SKIP, (short) 0);
      return bytes;
    }

    @Override
    public String toString() {
      return alone + " from " + output;
    }
  }
}
