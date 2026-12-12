package com.streamarr.transcode.engine.fmp4;

import static com.streamarr.transcode.engine.fmp4.IsoBoxes.NON_SYNC_SAMPLE_FLAGS;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.SYNC_SAMPLE_FLAGS;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.TFHD_BASE_DATA_OFFSET;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.TFHD_DEFAULT_SAMPLE_DURATION;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.TFHD_DEFAULT_SAMPLE_FLAGS;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.TFHD_DEFAULT_SAMPLE_SIZE;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.TFHD_SAMPLE_DESCRIPTION_INDEX;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.TRUN_DATA_OFFSET;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.TRUN_FIRST_SAMPLE_FLAGS;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.TRUN_SAMPLE_COMPOSITION_TIME_OFFSET;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.TRUN_SAMPLE_DURATION;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.TRUN_SAMPLE_FLAGS;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.TRUN_SAMPLE_SIZE;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.VERSION_1;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.VIDEO_TRACK_ID;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.audioTraf;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.box;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.concat;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.ftyp;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.fullBox;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.header;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.largeSizeBox;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.largeSizeHeader;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.mdat;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.moof;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.moofFollowedBy;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.moofPointingAtItsMdat;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.moov;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.tfdt;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.tfhd;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.u32;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.u64;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.videoAndAudioMoov;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.videoTraf;
import static com.streamarr.transcode.engine.fmp4.Mp4Stream.nextFragment;
import static com.streamarr.transcode.engine.fmp4.Mp4Stream.readerOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception.Reason;
import com.streamarr.transcode.engine.fmp4.IsoBoxes.Track;
import com.streamarr.transcode.engine.fmp4.IsoBoxes.TrackFragment;
import com.streamarr.transcode.fakes.ScriptedProcess;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
class FragmentedMp4ReaderTest {

  private static final long VIDEO_TIMESCALE = 24_000;
  private static final int SECOND_SOUND_TRACK_ID = 3;

  @Test
  @DisplayName("Should read the initialization segment when the stream starts with ftyp and moov")
  void shouldReadTheInitializationSegmentWhenTheStreamStartsWithFtypAndMoov() throws IOException {
    var initialization = concat(ftyp(), videoAndAudioMoov());
    var reader = readerOf(initialization);

    assertThat(reader.next()).contains(new InitializationSegment(initialization));
  }

  @Test
  @DisplayName("Should read each fragment as its moof and mdat when they follow the initialization")
  void shouldReadEachFragmentAsItsMoofAndMdatWhenTheyFollowTheInitialization() throws IOException {
    var firstMoof = moof(videoTraf().baseMediaDecodeTime(0L).build());
    var firstMdat = mdat(64);
    var secondMoof = moof(videoTraf().baseMediaDecodeTime(24_000L).build());
    var secondMdat = mdat(32);
    var reader =
        readerOf(concat(ftyp(), videoAndAudioMoov(), firstMoof, firstMdat, secondMoof, secondMdat));

    reader.next();

    assertThat(nextFragment(reader).boxes()).containsExactly(firstMoof, firstMdat);
    assertThat(nextFragment(reader).boxes()).containsExactly(secondMoof, secondMdat);
  }

  @Test
  @DisplayName("Should report the end when the stream ends on a box boundary after a fragment")
  void shouldReportTheEndWhenTheStreamEndsOnABoxBoundaryAfterAFragment() throws IOException {
    var reader = readerOf(concat(ftyp(), videoAndAudioMoov(), videoMoof(0), mdat(8)));

    reader.next();
    reader.next();

    assertThat(reader.next()).isEmpty();
    assertThat(reader.next()).isEmpty();
  }

  @Test
  @DisplayName("Should report the end when the stream is empty")
  void shouldReportTheEndWhenTheStreamIsEmpty() throws IOException {
    assertThat(readerOf(new byte[0]).next()).isEmpty();
  }

  @Test
  @DisplayName("Should report a fragment's byte length when it holds a moof and an mdat")
  void shouldReportAFragmentsByteLengthWhenItHoldsAMoofAndAnMdat() throws IOException {
    var moof = videoMoof(0);
    var reader = readerOf(concat(ftyp(), videoAndAudioMoov(), moof, mdat(100)));

    reader.next();

    assertThat(nextFragment(reader).byteLength()).isEqualTo(moof.length + 108L);
  }

  @Test
  @DisplayName("Should fail when the stream ends inside a box header")
  void shouldFailWhenTheStreamEndsInsideABoxHeader() {
    var moof = videoMoof(0);
    var reader = readerOf(concat(ftyp(), videoAndAudioMoov(), Arrays.copyOf(moof, 5)));

    assertFailure(reader, Reason.END_OF_FILE_IN_BOX_HEADER);
  }

  @Test
  @DisplayName("Should fail when the stream ends inside a 64-bit box header")
  void shouldFailWhenTheStreamEndsInsideA64BitBoxHeader() {
    var header = largeSizeHeader(4096, "moof");
    var reader = readerOf(concat(ftyp(), videoAndAudioMoov(), Arrays.copyOf(header, 12)));

    assertFailure(reader, Reason.END_OF_FILE_IN_BOX_HEADER);
  }

  @Test
  @DisplayName("Should fail when the stream ends inside a box body")
  void shouldFailWhenTheStreamEndsInsideABoxBody() {
    var mdat = mdat(64);
    var reader =
        readerOf(
            concat(
                ftyp(), videoAndAudioMoov(), videoMoof(0), Arrays.copyOf(mdat, mdat.length - 1)));

    assertFailure(reader, Reason.END_OF_FILE_IN_BOX_BODY);
  }

  @Test
  @DisplayName("Should fail when the stream ends after a moof with no mdat")
  void shouldFailWhenTheStreamEndsAfterAMoofWithNoMdat() {
    var reader = readerOf(concat(ftyp(), videoAndAudioMoov(), videoMoof(0)));

    assertFailure(reader, Reason.END_OF_FILE_AFTER_MOVIE_FRAGMENT);
  }

  @Test
  @DisplayName("Should read an mdat as it arrived when the mdat declares a 64-bit size")
  void shouldReadAnMdatAsItArrivedWhenTheMdatDeclaresA64BitSize() throws IOException {
    var moof = moofFollowedBy(16, videoTraf().baseMediaDecodeTime(0L).build());
    var mdat = largeSizeBox("mdat", new byte[40]);
    var reader = readerOf(concat(ftyp(), videoAndAudioMoov(), moof, mdat));

    reader.next();

    assertThat(nextFragment(reader).boxes()).containsExactly(moof, mdat);
  }

  @Test
  @DisplayName("Should fail when a box declares size zero")
  void shouldFailWhenABoxDeclaresSizeZero() {
    var reader =
        readerOf(concat(ftyp(), videoAndAudioMoov(), videoMoof(0), header(0, "mdat"), new byte[8]));

    assertFailure(reader, Reason.UNSIZED_BOX);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 7})
  @DisplayName("Should fail when a box declares a size smaller than its header")
  void shouldFailWhenABoxDeclaresASizeSmallerThanItsHeader(long size) {
    var reader =
        readerOf(concat(ftyp(), videoAndAudioMoov(), largeSizeHeader(size, "moof"), new byte[16]));

    assertFailure(reader, Reason.MALFORMED_BOX);
  }

  @Test
  @DisplayName("Should fail before reading the body when a box exceeds the segment cap")
  void shouldFailBeforeReadingTheBodyWhenABoxExceedsTheSegmentCap() {
    var reader =
        readerOf(
            new ByteArrayInputStream(concat(ftyp(), videoAndAudioMoov(), header(1025, "moof"))),
            1024);

    assertFailure(reader, Reason.EXCEEDS_SEGMENT_CAP);
  }

  @ParameterizedTest
  @ValueSource(longs = {1L << 40, Long.MAX_VALUE, -1})
  @DisplayName("Should fail without allocating when a box declares a size far above the heap")
  void shouldFailWithoutAllocatingWhenABoxDeclaresASizeFarAboveTheHeap(long size) {
    var reader =
        readerOf(concat(ftyp(), videoAndAudioMoov(), videoMoof(0), largeSizeHeader(size, "mdat")));

    assertFailure(reader, Reason.EXCEEDS_SEGMENT_CAP);
  }

  @Test
  @DisplayName("Should fail when a fragment's moof and mdat together exceed the segment cap")
  void shouldFailWhenAFragmentsMoofAndMdatTogetherExceedTheSegmentCap() {
    var initialization = concat(ftyp(), videoAndAudioMoov());
    var moof = videoMoof(0);
    var cap = Math.max(initialization.length, moof.length + 100);
    var reader =
        readerOf(
            new ByteArrayInputStream(concat(initialization, moof, mdat(cap - moof.length))), cap);

    assertFailure(reader, Reason.EXCEEDS_SEGMENT_CAP);
  }

  @Test
  @DisplayName("Should fail when the initialization segment exceeds the segment cap")
  void shouldFailWhenTheInitializationSegmentExceedsTheSegmentCap() {
    var initialization = concat(ftyp(), videoAndAudioMoov());
    var reader = readerOf(new ByteArrayInputStream(initialization), initialization.length - 1L);

    assertFailure(reader, Reason.EXCEEDS_SEGMENT_CAP);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -1, Integer.MAX_VALUE})
  @DisplayName("Should reject a segment cap when no array can hold it")
  void shouldRejectASegmentCapWhenNoArrayCanHoldIt(long cap) {
    var stream = new ByteArrayInputStream(new byte[0]);

    assertThatIllegalArgumentException().isThrownBy(() -> readerOf(stream, cap));
  }

  @Test
  @DisplayName("Should end reading when the admission refuses a box")
  void shouldEndReadingWhenTheAdmissionRefusesABox() {
    var stream = new ByteArrayInputStream(concat(ftyp(), videoAndAudioMoov()));
    var reader = new FragmentedMp4Reader(stream, Mp4Stream.SEGMENT_CAP, _ -> false);

    assertThatExceptionOfType(FragmentedMp4Reader.ReadingCancelled.class).isThrownBy(reader::next);
  }

  @ParameterizedTest(name = "{0} bytes after the moof")
  @ValueSource(ints = {0, 100})
  @DisplayName(
      "Should end reading without returning the fragment when reading is cancelled while the"
          + " reader waits inside it")
  void shouldEndReadingWithoutReturningTheFragmentWhenReadingIsCancelledWhileTheReaderWaitsInsideIt(
      int bytesAfterMoof) throws IOException {
    var initialization = concat(ftyp(), videoAndAudioMoov());
    var moof = videoMoof(0);
    var process =
        ScriptedProcess.builder()
            .output(concat(initialization, moof, mdat(1024)))
            .pauseAfter(initialization.length + moof.length + bytesAfterMoof)
            .build();
    var reader = readerOf(process.getInputStream(), Mp4Stream.SEGMENT_CAP);
    assertThat(reader.next()).containsInstanceOf(InitializationSegment.class);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var reading = executor.submit(reader::next);
      assertThat(process.pauseReached()).succeedsWithin(Duration.ofSeconds(10));

      reader.cancel();
      process.resume();

      assertThat(reading)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableOfType(ExecutionException.class)
          .withCauseInstanceOf(FragmentedMp4Reader.ReadingCancelled.class);
    }
  }

  @Test
  @DisplayName("Should fail when the stream starts with a box other than ftyp")
  void shouldFailWhenTheStreamStartsWithABoxOtherThanFtyp() {
    var reader = readerOf(concat(videoMoof(0), mdat(8)));

    assertFailure(reader, Reason.MISSING_INITIALIZATION_SEGMENT);
  }

  @Test
  @DisplayName("Should fail when a box other than moov follows ftyp")
  void shouldFailWhenABoxOtherThanMoovFollowsFtyp() {
    var reader = readerOf(concat(ftyp(), videoMoof(0), mdat(8)));

    assertFailure(reader, Reason.MISSING_INITIALIZATION_SEGMENT);
  }

  @Test
  @DisplayName("Should fail when the stream ends after ftyp")
  void shouldFailWhenTheStreamEndsAfterFtyp() {
    assertFailure(readerOf(ftyp()), Reason.END_OF_FILE_AFTER_FILE_TYPE);
  }

  @ParameterizedTest
  @ValueSource(strings = {"ftyp", "moov"})
  @DisplayName("Should fail when an initialization box arrives after the initialization segment")
  void shouldFailWhenAnInitializationBoxArrivesAfterTheInitializationSegment(String type) {
    var reader = readerOf(concat(ftyp(), videoAndAudioMoov(), videoMoof(0), mdat(8), box(type)));

    assertFailure(reader, Reason.MISPLACED_INITIALIZATION_SEGMENT);
  }

  @ParameterizedTest
  @ValueSource(strings = {"mdat", "free", "styp", "sidx", "mfra"})
  @DisplayName("Should fail when a box other than moof starts a fragment")
  void shouldFailWhenABoxOtherThanMoofStartsAFragment(String type) {
    var reader = readerOf(concat(ftyp(), videoAndAudioMoov(), box(type)));

    assertFailure(reader, Reason.UNEXPECTED_BOX);
  }

  @Test
  @DisplayName("Should describe an unprintable box type with printable characters when it fails")
  void shouldDescribeAnUnprintableBoxTypeWithPrintableCharactersWhenItFails() {
    var type = concat(new byte[] {'\n', (byte) 0xC3}, "o!".getBytes(StandardCharsets.ISO_8859_1));
    var reader = readerOf(concat(ftyp(), videoAndAudioMoov(), u32(8), type));

    assertThatExceptionOfType(FragmentedMp4Exception.class)
        .isThrownBy(() -> Mp4Stream.read(reader))
        .withMessageContaining("??o!")
        .withMessageNotContaining("\n");
  }

  @Test
  @DisplayName("Should fail when a box other than mdat follows a moof")
  void shouldFailWhenABoxOtherThanMdatFollowsAMoof() {
    var reader = readerOf(concat(ftyp(), videoAndAudioMoov(), videoMoof(0), videoMoof(1)));

    assertFailure(reader, Reason.UNEXPECTED_BOX);
  }

  @Test
  @DisplayName(
      "Should start a fragment at tfdt plus the first sample's signed offset when trun is v1")
  void shouldStartAFragmentAtTfdtPlusTheFirstSamplesSignedOffsetWhenTrunIsV1() throws IOException {
    var traf = syncVideoTraf().decodeTimeVersion(1).baseMediaDecodeTime(48_048L).runVersion(1);

    assertThat(videoStartOf(traf.compositionOffset(-2002)))
        .contains(new VideoStart(46_046, VIDEO_TIMESCALE, true));
  }

  @Test
  @DisplayName("Should read the first sample's offset as unsigned when trun is version 0")
  void shouldReadTheFirstSamplesOffsetAsUnsignedWhenTrunIsVersion0() throws IOException {
    var traf = syncVideoTraf().baseMediaDecodeTime(0L).runVersion(0).compositionOffset(0x8000_0000);

    assertThat(videoStartOf(traf)).map(VideoStart::presentationTime).contains(2_147_483_648L);
  }

  @Test
  @DisplayName("Should read tfdt as an unsigned 32-bit decode time when tfdt is version 0")
  void shouldReadTfdtAsAnUnsigned32BitDecodeTimeWhenTfdtIsVersion0() throws IOException {
    var traf = syncVideoTraf().decodeTimeVersion(0).baseMediaDecodeTime(0xFFFF_FFF0L);

    assertThat(videoStartOf(traf)).map(VideoStart::presentationTime).contains(4_294_967_280L);
  }

  @Test
  @DisplayName("Should keep a negative decode time when a version 1 tfdt holds one")
  void shouldKeepANegativeDecodeTimeWhenAVersion1TfdtHoldsOne() throws IOException {
    var traf = syncVideoTraf().decodeTimeVersion(1).baseMediaDecodeTime(-1024L);

    assertThat(videoStartOf(traf)).map(VideoStart::presentationTime).contains(-1024L);
  }

  @Test
  @DisplayName("Should start a fragment at tfdt when trun carries no composition offsets")
  void shouldStartAFragmentAtTfdtWhenTrunCarriesNoCompositionOffsets() throws IOException {
    var traf = syncVideoTraf().decodeTimeVersion(1).baseMediaDecodeTime(24_024L);

    assertThat(videoStartOf(traf)).map(VideoStart::presentationTime).contains(24_024L);
  }

  @Test
  @DisplayName("Should read the video timescale when the media header uses 64-bit times")
  void shouldReadTheVideoTimescaleWhenTheMediaHeaderUses64BitTimes() throws IOException {
    var moov = moov(Track.video().headerVersion(1).timescale(90_000).build());

    assertThat(videoStartOf(moov, moof(syncVideoTraf().baseMediaDecodeTime(0L).build())))
        .map(VideoStart::timescale)
        .contains(90_000L);
  }

  @Test
  @DisplayName(
      "Should mark a fragment sync when first-sample flags are sync over a non-sync default")
  void shouldMarkAFragmentSyncWhenFirstSampleFlagsAreSyncOverANonSyncDefault() throws IOException {
    var traf =
        videoTraf()
            .baseMediaDecodeTime(0L)
            .firstSampleFlags(SYNC_SAMPLE_FLAGS)
            .defaultSampleFlags(NON_SYNC_SAMPLE_FLAGS);

    assertThat(videoStartOf(traf)).map(VideoStart::syncSample).contains(true);
  }

  @Test
  @DisplayName(
      "Should mark a fragment non-sync when first-sample flags are non-sync over sync flags")
  void shouldMarkAFragmentNonSyncWhenFirstSampleFlagsAreNonSyncOverSyncFlags() throws IOException {
    var traf =
        videoTraf()
            .baseMediaDecodeTime(0L)
            .firstSampleFlags(NON_SYNC_SAMPLE_FLAGS)
            .sampleFlags(SYNC_SAMPLE_FLAGS);

    assertThat(videoStartOf(traf)).map(VideoStart::syncSample).contains(false);
  }

  @ParameterizedTest
  @CsvSource({"0x02000000, true", "0x01010000, false"})
  @DisplayName("Should read sync from the first sample's flags when trun has no first-sample flags")
  void shouldReadSyncFromTheFirstSamplesFlagsWhenTrunHasNoFirstSampleFlags(
      String sampleFlags, boolean sync) throws IOException {
    var traf =
        videoTraf()
            .baseMediaDecodeTime(0L)
            .sampleCount(3)
            .sampleFlags(Integer.decode(sampleFlags))
            .defaultSampleFlags(sync ? NON_SYNC_SAMPLE_FLAGS : SYNC_SAMPLE_FLAGS);

    assertThat(videoStartOf(traf)).map(VideoStart::syncSample).contains(sync);
  }

  @ParameterizedTest
  @CsvSource({"0x02000000, true", "0x01010000, false"})
  @DisplayName("Should read sync from the tfhd default when trun carries no sample flags")
  void shouldReadSyncFromTheTfhdDefaultWhenTrunCarriesNoSampleFlags(
      String defaultFlags, boolean sync) throws IOException {
    var moov = moov(Track.video().defaultSampleFlags(sync ? NON_SYNC_SAMPLE_FLAGS : 0).build());
    var traf = videoTraf().baseMediaDecodeTime(0L).defaultSampleFlags(Integer.decode(defaultFlags));

    assertThat(videoStartOf(moov, moof(traf.build()))).map(VideoStart::syncSample).contains(sync);
  }

  @ParameterizedTest
  @CsvSource({"0x02000000, true", "0x01010000, false"})
  @DisplayName("Should read sync from the trex default when neither trun nor tfhd carries flags")
  void shouldReadSyncFromTheTrexDefaultWhenNeitherTrunNorTfhdCarriesFlags(
      String trexFlags, boolean sync) throws IOException {
    var moov = moov(Track.video().defaultSampleFlags(Integer.decode(trexFlags)).build());

    assertThat(videoStartOf(moov, moof(videoTraf().baseMediaDecodeTime(0L).build())))
        .map(VideoStart::syncSample)
        .contains(sync);
  }

  @Test
  @DisplayName("Should read the tfhd default flags when every optional tfhd field precedes them")
  void shouldReadTheTfhdDefaultFlagsWhenEveryOptionalTfhdFieldPrecedesThem() throws IOException {
    var moov = moov(Track.video().defaultSampleFlags(SYNC_SAMPLE_FLAGS).build());
    var everyField =
        TFHD_BASE_DATA_OFFSET
            | TFHD_SAMPLE_DESCRIPTION_INDEX
            | TFHD_DEFAULT_SAMPLE_DURATION
            | TFHD_DEFAULT_SAMPLE_SIZE
            | TFHD_DEFAULT_SAMPLE_FLAGS;
    var sampleDescriptionIndex = u32(1);
    var defaultDuration = u32(1001);
    var defaultSize = u32(8);
    var defaultFlags = u32(NON_SYNC_SAMPLE_FLAGS);
    var trun = fullBox("trun", VERSION_1, u32(1));
    var moof =
        moofPointingAtItsMdat(
            ftyp().length + moov.length,
            baseDataOffset ->
                box(
                    "moof",
                    box(
                        "traf",
                        fullBox(
                            "tfhd",
                            everyField,
                            u32(VIDEO_TRACK_ID),
                            u64(baseDataOffset),
                            sampleDescriptionIndex,
                            defaultDuration,
                            defaultSize,
                            defaultFlags),
                        tfdt(3003),
                        trun)));

    assertThat(videoStartOf(moov, moof)).contains(new VideoStart(3003, VIDEO_TIMESCALE, false));
  }

  @Test
  @DisplayName("Should read the first sample's flags and offset when every per-sample field is set")
  void shouldReadTheFirstSamplesFlagsAndOffsetWhenEveryPerSampleFieldIsSet() throws IOException {
    var everyField =
        VERSION_1
            | TRUN_DATA_OFFSET
            | TRUN_SAMPLE_DURATION
            | TRUN_SAMPLE_SIZE
            | TRUN_SAMPLE_FLAGS
            | TRUN_SAMPLE_COMPOSITION_TIME_OFFSET;
    var sampleCount = u32(2);
    // Each entry holds the duration, size, flags and composition offset, in that order.
    var firstSample = concat(u32(1001), u32(5), u32(NON_SYNC_SAMPLE_FLAGS), u32(-1001));
    var secondSample = concat(u32(1001), u32(3), u32(SYNC_SAMPLE_FLAGS), u32(0));
    var moov = moov(Track.video().defaultSampleFlags(SYNC_SAMPLE_FLAGS).build());
    var moof =
        moofPointingAtItsMdat(
            0,
            dataOffset ->
                box(
                    "moof",
                    box(
                        "traf",
                        tfhd(VIDEO_TRACK_ID),
                        tfdt(3003),
                        fullBox(
                            "trun",
                            everyField,
                            sampleCount,
                            u32(dataOffset),
                            firstSample,
                            secondSample))));

    assertThat(videoStartOf(moov, moof)).contains(new VideoStart(2002, VIDEO_TIMESCALE, false));
  }

  @Test
  @DisplayName("Should read the video start when an audio traf precedes the video traf")
  void shouldReadTheVideoStartWhenAnAudioTrafPrecedesTheVideoTraf() throws IOException {
    var moof =
        moof(
            audioTraf().baseMediaDecodeTime(-1024L).decodeTimeVersion(1).build(),
            syncVideoTraf().baseMediaDecodeTime(0L).build());

    assertThat(videoStartOf(videoAndAudioMoov(), moof))
        .contains(new VideoStart(0, VIDEO_TIMESCALE, true));
  }

  @Test
  @DisplayName("Should give a fragment no video start when it carries only audio")
  void shouldGiveAFragmentNoVideoStartWhenItCarriesOnlyAudio() throws IOException {
    var moof = moof(audioTraf().baseMediaDecodeTime(96_000L).build());

    assertThat(videoStartOf(videoAndAudioMoov(), moof)).isEmpty();
  }

  @Test
  @DisplayName("Should give a fragment no video start when its video traf has no samples")
  void shouldGiveAFragmentNoVideoStartWhenItsVideoTrafHasNoSamples() throws IOException {
    var moof =
        moof(
            videoTraf().baseMediaDecodeTime(0L).sampleCount(0).build(),
            audioTraf().baseMediaDecodeTime(0L).build());

    assertThat(videoStartOf(videoAndAudioMoov(), moof)).isEmpty();
  }

  @Test
  @DisplayName("Should give fragments no video start when the movie has no video track")
  void shouldGiveFragmentsNoVideoStartWhenTheMovieHasNoVideoTrack() throws IOException {
    var moov = moov(Track.audio().build());

    assertThat(videoStartOf(moov, moof(audioTraf().baseMediaDecodeTime(0L).build()))).isEmpty();
  }

  @Test
  @DisplayName(
      "Should read the shortest video sample duration from the trun when it carries each sample's"
          + " duration")
  void shouldReadTheShortestVideoSampleDurationFromTheTrunWhenItCarriesEachSamplesDuration()
      throws IOException {
    var moof =
        moof(
            syncVideoTraf()
                .baseMediaDecodeTime(0L)
                .sampleDurations(List.of(1001, 1, 1001))
                .defaultSampleDuration(1001)
                .build(),
            audioTraf().baseMediaDecodeTime(0L).build());

    assertThat(fragmentOf(videoAndAudioMoov(), moof).shortestVideoSampleDuration()).hasValue(1);
  }

  @Test
  @DisplayName(
      "Should read the tfhd default as the shortest video sample duration when the trun carries no"
          + " durations")
  void shouldReadTheTfhdDefaultAsTheShortestVideoSampleDurationWhenTheTrunCarriesNoDurations()
      throws IOException {
    var moov = moov(Track.video().defaultSampleDuration(2002).build());
    var moof =
        moof(
            syncVideoTraf()
                .baseMediaDecodeTime(0L)
                .sampleCount(3)
                .defaultSampleDuration(1001)
                .build());

    assertThat(fragmentOf(moov, moof).shortestVideoSampleDuration()).hasValue(1001);
  }

  @Test
  @DisplayName(
      "Should read the trex default as the shortest video sample duration when no fragment box"
          + " carries one")
  void shouldReadTheTrexDefaultAsTheShortestVideoSampleDurationWhenNoFragmentBoxCarriesOne()
      throws IOException {
    var moov = moov(Track.video().defaultSampleDuration(1001).build());

    assertThat(
            fragmentOf(moov, moof(syncVideoTraf().baseMediaDecodeTime(0L).build()))
                .shortestVideoSampleDuration())
        .hasValue(1001);
  }

  @Test
  @DisplayName(
      "Should measure only video samples when an audio traf carries shorter sample durations")
  void shouldMeasureOnlyVideoSamplesWhenAnAudioTrafCarriesShorterSampleDurations()
      throws IOException {
    var moof =
        moof(
            audioTraf().baseMediaDecodeTime(0L).sampleDurations(List.of(1, 1)).build(),
            syncVideoTraf().baseMediaDecodeTime(0L).sampleDurations(List.of(1001)).build());

    assertThat(fragmentOf(videoAndAudioMoov(), moof).shortestVideoSampleDuration()).hasValue(1001);
  }

  @Test
  @DisplayName(
      "Should give a fragment no shortest video sample duration when it carries only audio")
  void shouldGiveAFragmentNoShortestVideoSampleDurationWhenItCarriesOnlyAudio() throws IOException {
    var moof = moof(audioTraf().baseMediaDecodeTime(0L).sampleDurations(List.of(1024)).build());

    assertThat(fragmentOf(videoAndAudioMoov(), moof).shortestVideoSampleDuration()).isEmpty();
  }

  @Test
  @DisplayName("Should read the first sample of the next run when an earlier run has no samples")
  void shouldReadTheFirstSampleOfTheNextRunWhenAnEarlierRunHasNoSamples() throws IOException {
    var emptyRun =
        fullBox("trun", VERSION_1 | TRUN_FIRST_SAMPLE_FLAGS, u32(0), u32(NON_SYNC_SAMPLE_FLAGS));
    var run =
        fullBox(
            "trun",
            VERSION_1 | TRUN_FIRST_SAMPLE_FLAGS | TRUN_SAMPLE_COMPOSITION_TIME_OFFSET,
            u32(1),
            u32(SYNC_SAMPLE_FLAGS),
            u32(-1001));
    var traf = box("traf", tfhd(VIDEO_TRACK_ID), tfdt(3003), emptyRun, run);

    assertThat(videoStartOf(videoAndAudioMoov(), box("moof", traf)))
        .contains(new VideoStart(2002, VIDEO_TIMESCALE, true));
  }

  @Test
  @DisplayName("Should read nested boxes when they declare 64-bit sizes")
  void shouldReadNestedBoxesWhenTheyDeclare64BitSizes() throws IOException {
    var traf = largeSizeBox("traf", concat(tfhd(VIDEO_TRACK_ID), tfdt(1001), syncRun()));

    assertThat(videoStartOf(videoAndAudioMoov(), box("moof", traf)))
        .contains(new VideoStart(1001, VIDEO_TIMESCALE, true));
  }

  @Test
  @DisplayName("Should fail when the movie declares more than one video track")
  void shouldFailWhenTheMovieDeclaresMoreThanOneVideoTrack() {
    var moov = moov(Track.video().build(), Track.video().trackId(3).build());

    assertFailure(readerOf(concat(ftyp(), moov)), Reason.MULTIPLE_VIDEO_TRACKS);
  }

  @Test
  @DisplayName("Should fail when the movie declares no defaults for its video track")
  void shouldFailWhenTheMovieDeclaresNoDefaultsForItsVideoTrack() {
    var moov = box("moov", Track.video().build().trak(), box("mvex", Track.audio().build().trex()));

    assertFailure(readerOf(concat(ftyp(), moov)), Reason.MALFORMED_BOX);
  }

  @Test
  @DisplayName("Should fail when the movie declares two sets of defaults for one track")
  void shouldFailWhenTheMovieDeclaresTwoSetsOfDefaultsForOneTrack() {
    var video = Track.video().build();
    var audio = Track.audio().build();
    var moov =
        box(
            "moov",
            video.trak(),
            audio.trak(),
            box("mvex", video.trex(), audio.trex(), audio.trex()));

    assertFailure(readerOf(concat(ftyp(), moov)), Reason.MALFORMED_BOX);
  }

  @Test
  @DisplayName("Should fail when an audio track's defaults end before its default sample flags")
  void shouldFailWhenAnAudioTracksDefaultsEndBeforeItsDefaultSampleFlags() {
    var video = Track.video().build();
    var audio = Track.audio().build();
    var truncatedTrex = fullBox("trex", 0, u32(IsoBoxes.AUDIO_TRACK_ID), u32(1), u32(0), u32(0));
    var moov = box("moov", video.trak(), audio.trak(), box("mvex", video.trex(), truncatedTrex));

    assertFailure(readerOf(concat(ftyp(), moov)), Reason.MALFORMED_BOX);
  }

  @Test
  @DisplayName("Should fail when the video track's timescale is zero")
  void shouldFailWhenTheVideoTracksTimescaleIsZero() {
    assertFailure(
        readerOf(concat(ftyp(), moov(Track.video().timescale(0).build()))), Reason.MALFORMED_BOX);
  }

  @Test
  @DisplayName(
      "Should fail when an audio sample's presentation time overflows a signed 64-bit value")
  void shouldFailWhenAnAudioSamplesPresentationTimeOverflowsASigned64BitValue() {
    var moof =
        moof(
            syncVideoTraf().baseMediaDecodeTime(0L).build(),
            audioTraf()
                .decodeTimeVersion(1)
                .baseMediaDecodeTime(Long.MAX_VALUE - 1024)
                .sampleDurations(List.of(1024))
                .compositionOffset(2048)
                .build());

    assertFailure(
        readerOf(concat(ftyp(), videoAndAudioMoov(), moof, mdat(2))), Reason.MALFORMED_BOX);
  }

  @Test
  @DisplayName("Should fail when a video traf holds samples but no tfdt")
  void shouldFailWhenAVideoTrafHoldsSamplesButNoTfdt() {
    var moof = moof(syncVideoTraf().build());

    assertFailure(
        readerOf(concat(ftyp(), videoAndAudioMoov(), moof, mdat(8))), Reason.MALFORMED_BOX);
  }

  @Test
  @DisplayName("Should fail when a video traf's fields end before its flags promise")
  void shouldFailWhenAVideoTrafsFieldsEndBeforeItsFlagsPromise() {
    var traf = box("traf", fullBox("tfhd", TFHD_DEFAULT_SAMPLE_FLAGS, u32(VIDEO_TRACK_ID)));

    assertFailure(
        readerOf(concat(ftyp(), videoAndAudioMoov(), box("moof", traf), mdat(8))),
        Reason.MALFORMED_BOX);
  }

  @ParameterizedTest
  @ValueSource(longs = {3, 0xFFFF_FFFFL})
  @DisplayName("Should fail when a video trun declares more samples than its table holds")
  void shouldFailWhenAVideoTrunDeclaresMoreSamplesThanItsTableHolds(long sampleCount) {
    var trun =
        fullBox(
            "trun",
            VERSION_1 | TRUN_FIRST_SAMPLE_FLAGS | TRUN_SAMPLE_SIZE,
            u32(sampleCount),
            u32(SYNC_SAMPLE_FLAGS),
            u32(100),
            u32(100));
    var traf = box("traf", tfhd(VIDEO_TRACK_ID), tfdt(0), trun);

    assertFailure(
        readerOf(concat(ftyp(), videoAndAudioMoov(), box("moof", traf), mdat(8))),
        Reason.MALFORMED_BOX);
  }

  @Test
  @DisplayName("Should fail when a later video trun overruns its table after one that has samples")
  void shouldFailWhenALaterVideoTrunOverrunsItsTableAfterOneThatHasSamples() {
    var overrun = fullBox("trun", VERSION_1 | TRUN_SAMPLE_SIZE, u32(2), u32(100));
    var traf = box("traf", tfhd(VIDEO_TRACK_ID), tfdt(0), syncRun(), overrun);

    assertFailure(
        readerOf(concat(ftyp(), videoAndAudioMoov(), box("moof", traf), mdat(8))),
        Reason.MALFORMED_BOX);
  }

  @Test
  @DisplayName("Should fail when the video start does not fit a signed 64-bit time")
  void shouldFailWhenTheVideoStartDoesNotFitASigned64BitTime() {
    var moof =
        moof(
            syncVideoTraf()
                .decodeTimeVersion(1)
                .baseMediaDecodeTime(Long.MAX_VALUE)
                .runVersion(1)
                .compositionOffset(1)
                .build());

    assertFailure(
        readerOf(concat(ftyp(), videoAndAudioMoov(), moof, mdat(8))), Reason.MALFORMED_BOX);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 4, 4096})
  @DisplayName("Should fail when a nested box's size does not fit inside its parent")
  void shouldFailWhenANestedBoxsSizeDoesNotFitInsideItsParent(long size) {
    var moof = box("moof", header(size, "traf"), new byte[8]);

    assertFailure(
        readerOf(concat(ftyp(), videoAndAudioMoov(), moof, mdat(8))), Reason.MALFORMED_BOX);
  }

  @Test
  @DisplayName("Should fail when a video run's data offset points into its moof")
  void shouldFailWhenAVideoRunsDataOffsetPointsIntoItsMoof() {
    var run =
        fullBox(
            "trun",
            VERSION_1 | TRUN_DATA_OFFSET | TRUN_FIRST_SAMPLE_FLAGS | TRUN_SAMPLE_SIZE,
            u32(1),
            u32(0),
            u32(SYNC_SAMPLE_FLAGS),
            u32(4));
    var moof = box("moof", box("traf", tfhd(VIDEO_TRACK_ID), tfdt(0), run));

    assertFailure(
        readerOf(concat(ftyp(), videoAndAudioMoov(), moof, mdat(8))),
        Reason.SAMPLE_DATA_OUTSIDE_MDAT);
  }

  @Test
  @DisplayName(
      "Should give each sound track its own samples in the movie's order when the movie declares"
          + " several sound tracks")
  void shouldGiveEachSoundTrackItsOwnSamplesWhenTheMovieDeclaresSeveralSoundTracks()
      throws IOException {
    var moof =
        moof(
            syncVideoTraf().baseMediaDecodeTime(0L).build(),
            audioTraf().baseMediaDecodeTime(0L).sampleDurations(List.of(1024, 1024)).build(),
            secondSoundTrackTraf().baseMediaDecodeTime(0L).sampleDurations(List.of(4096)).build());

    var fragment = fragmentOf(movieOfTwoSoundTracks(), moof);

    assertThat(fragment.tracks().soundTracks())
        .containsExactly(new AudioTrack(2, 48_000), new AudioTrack(3, 44_100));
    assertThat(fragment.soundTrackSamples())
        .extracting(
            TrackSamples::trackId, track -> track.samples().stream().map(Sample::duration).toList())
        .containsExactly(tuple(2L, List.of(1024L, 1024L)), tuple(3L, List.of(4096L)));
  }

  @Test
  @DisplayName(
      "Should give a sound track no samples when the fragment carries none of that track's samples")
  void shouldGiveASoundTrackNoSamplesWhenTheFragmentCarriesNoneOfThatTracksSamples()
      throws IOException {
    var moof =
        moof(
            syncVideoTraf().baseMediaDecodeTime(0L).build(),
            secondSoundTrackTraf().baseMediaDecodeTime(0L).sampleDurations(List.of(4096)).build());

    var fragment = fragmentOf(movieOfTwoSoundTracks(), moof);

    assertThat(fragment.soundTrackSamples())
        .extracting(TrackSamples::trackId, track -> track.samples().size())
        .containsExactly(tuple(2L, 0), tuple(3L, 1));
  }

  @Test
  @DisplayName("Should fail when an audio run's samples end past its mdat")
  void shouldFailWhenAnAudioRunsSamplesEndPastItsMdat() {
    var moof =
        moof(
            syncVideoTraf().baseMediaDecodeTime(0L).build(),
            audioTraf().baseMediaDecodeTime(0L).sampleCount(3).build());

    assertFailure(
        readerOf(concat(ftyp(), videoAndAudioMoov(), moof, mdat(3))),
        Reason.SAMPLE_DATA_OUTSIDE_MDAT);
  }

  @Test
  @DisplayName("Should read the fragment when its samples fill its mdat exactly")
  void shouldReadTheFragmentWhenItsSamplesFillItsMdatExactly() throws IOException {
    var moof =
        moof(
            syncVideoTraf().baseMediaDecodeTime(0L).build(),
            audioTraf().baseMediaDecodeTime(0L).sampleCount(3).build());
    var reader = readerOf(concat(ftyp(), videoAndAudioMoov(), moof, mdat(4)));

    reader.next();

    assertThat(nextFragment(reader).videoStart())
        .contains(new VideoStart(0, VIDEO_TIMESCALE, true));
  }

  @Test
  @DisplayName("Should place a traf's data at its tfhd base when the tfhd declares one")
  void shouldPlaceATrafsDataAtItsTfhdBaseWhenTheTfhdDeclaresOne() throws IOException {
    var reader =
        readerOf(concat(ftyp(), videoAndAudioMoov(), moofWithTfhdBaseShiftedBy(0), mdat(8)));

    reader.next();

    assertThat(nextFragment(reader).videoStart()).isPresent();
  }

  @Test
  @DisplayName("Should fail when a tfhd base places a traf's data before its mdat body")
  void shouldFailWhenATfhdBasePlacesATrafsDataBeforeItsMdatBody() {
    var reader =
        readerOf(concat(ftyp(), videoAndAudioMoov(), moofWithTfhdBaseShiftedBy(-1), mdat(8)));

    assertFailure(reader, Reason.SAMPLE_DATA_OUTSIDE_MDAT);
  }

  @Test
  @DisplayName(
      "Should continue a run and a traf after the previous one's data when they declare no offset")
  void shouldContinueARunAndATrafAfterThePreviousOnesDataWhenTheyDeclareNoOffset()
      throws IOException {
    var reader = readerOf(concat(ftyp(), videoAndAudioMoov(), moofOfRunsWithoutOffsets(), mdat(5)));

    reader.next();

    assertThat(nextFragment(reader).videoStart()).isPresent();
  }

  @Test
  @DisplayName("Should fail when a run that continues the previous one's data ends past its mdat")
  void shouldFailWhenARunThatContinuesThePreviousOnesDataEndsPastItsMdat() {
    var reader = readerOf(concat(ftyp(), videoAndAudioMoov(), moofOfRunsWithoutOffsets(), mdat(4)));

    assertFailure(reader, Reason.SAMPLE_DATA_OUTSIDE_MDAT);
  }

  @Test
  @DisplayName("Should start a traf's data at its moof when no offset or base places it")
  void shouldStartATrafsDataAtItsMoofWhenNoOffsetOrBasePlacesIt() {
    var traf =
        box(
            "traf",
            fullBox("tfhd", 0, u32(VIDEO_TRACK_ID)),
            tfdt(0),
            fullBox("trun", VERSION_1 | TRUN_SAMPLE_SIZE, u32(1), u32(1)));

    assertFailure(
        readerOf(concat(ftyp(), videoAndAudioMoov(), box("moof", traf), mdat(8))),
        Reason.SAMPLE_DATA_OUTSIDE_MDAT);
  }

  @Test
  @DisplayName("Should fail when a run's samples need a default size no box declares")
  void shouldFailWhenARunsSamplesNeedADefaultSizeNoBoxDeclares() {
    var undeclaredTrack =
        box("traf", tfhd(IsoBoxes.AUDIO_TRACK_ID), tfdt(0), fullBox("trun", VERSION_1, u32(1)));

    assertFailure(
        readerOf(
            concat(ftyp(), moov(Track.video().build()), box("moof", undeclaredTrack), mdat(8))),
        Reason.MALFORMED_BOX);
  }

  @Test
  @DisplayName("Should fail when a tfhd base lies beyond any stream position")
  void shouldFailWhenATfhdBaseLiesBeyondAnyStreamPosition() {
    var tfhd =
        fullBox(
            "tfhd",
            TFHD_BASE_DATA_OFFSET | TFHD_DEFAULT_SAMPLE_SIZE,
            u32(VIDEO_TRACK_ID),
            u64(Long.MIN_VALUE),
            u32(8));
    var moof = box("moof", box("traf", tfhd, tfdt(0), syncRun()));

    assertFailure(
        readerOf(concat(ftyp(), videoAndAudioMoov(), moof, mdat(8))),
        Reason.SAMPLE_DATA_OUTSIDE_MDAT);
  }

  @Test
  @DisplayName("Should fail when a tfhd base beyond any stream position wraps onto its mdat body")
  void shouldFailWhenATfhdBaseBeyondAnyStreamPositionWrapsOntoItsMdatBody() {
    var moov = videoAndAudioMoov();
    var largestUnsignedBase = u64(0xFFFF_FFFF_FFFF_FFFFL);
    var moof =
        moofPointingAtItsMdat(
            ftyp().length + moov.length,
            mdatBody ->
                box(
                    "moof",
                    box(
                        "traf",
                        fullBox(
                            "tfhd",
                            TFHD_BASE_DATA_OFFSET | TFHD_DEFAULT_SAMPLE_SIZE,
                            u32(VIDEO_TRACK_ID),
                            largestUnsignedBase,
                            u32(1)),
                        tfdt(0),
                        fullBox(
                            "trun",
                            VERSION_1 | TRUN_DATA_OFFSET | TRUN_FIRST_SAMPLE_FLAGS,
                            u32(1),
                            u32(mdatBody + 1),
                            u32(SYNC_SAMPLE_FLAGS)))));

    assertFailure(readerOf(concat(ftyp(), moov, moof, mdat(8))), Reason.SAMPLE_DATA_OUTSIDE_MDAT);
  }

  @Test
  @DisplayName("Should fail when a run declares more sample bytes than any mdat could hold")
  void shouldFailWhenARunDeclaresMoreSampleBytesThanAnyMdatCouldHold() {
    var tfhd =
        fullBox(
            "tfhd",
            IsoBoxes.TFHD_DEFAULT_BASE_IS_MOOF | TFHD_DEFAULT_SAMPLE_SIZE,
            u32(VIDEO_TRACK_ID),
            u32(0xFFFF_FFFFL));
    var run = fullBox("trun", VERSION_1, u32(0xFFFF_FFFFL));
    var moof = box("moof", box("traf", tfhd, tfdt(0), run));

    assertFailure(
        readerOf(concat(ftyp(), videoAndAudioMoov(), moof, mdat(8))),
        Reason.SAMPLE_DATA_OUTSIDE_MDAT);
  }

  private static void assertFailure(FragmentedMp4Reader reader, Reason reason) {
    assertThatExceptionOfType(FragmentedMp4Exception.class)
        .isThrownBy(() -> Mp4Stream.read(reader))
        .extracting(FragmentedMp4Exception::getReason)
        .isEqualTo(reason);
  }

  /** A moof whose tfhd base lies the given number of bytes after the mdat body it precedes. */
  private static byte[] moofWithTfhdBaseShiftedBy(long shift) {
    return moofPointingAtItsMdat(
        ftyp().length + videoAndAudioMoov().length,
        mdatBody ->
            box(
                "moof",
                box(
                    "traf",
                    fullBox(
                        "tfhd",
                        TFHD_BASE_DATA_OFFSET | TFHD_DEFAULT_SAMPLE_SIZE,
                        u32(VIDEO_TRACK_ID),
                        u64(mdatBody + shift),
                        u32(8)),
                    tfdt(0),
                    syncRun())));
  }

  /**
   * A moof whose video traf's second run and whose audio traf declare no data offset: 1 video byte
   * at the first run's offset, 1 after it, then 3 audio bytes.
   */
  private static byte[] moofOfRunsWithoutOffsets() {
    var sizedRun = VERSION_1 | TRUN_SAMPLE_SIZE;
    return moofPointingAtItsMdat(
        0,
        dataOffset ->
            box(
                "moof",
                box(
                    "traf",
                    tfhd(VIDEO_TRACK_ID),
                    tfdt(0),
                    fullBox(
                        "trun",
                        sizedRun | TRUN_DATA_OFFSET | TRUN_FIRST_SAMPLE_FLAGS,
                        u32(1),
                        u32(dataOffset),
                        u32(SYNC_SAMPLE_FLAGS),
                        u32(1)),
                    fullBox("trun", sizedRun, u32(1), u32(1))),
                box(
                    "traf",
                    fullBox("tfhd", 0, u32(IsoBoxes.AUDIO_TRACK_ID)),
                    tfdt(0),
                    fullBox("trun", sizedRun, u32(1), u32(3)))));
  }

  private static TrackFragment.TrackFragmentBuilder syncVideoTraf() {
    return videoTraf().firstSampleFlags(SYNC_SAMPLE_FLAGS);
  }

  // A rendition job's movie: the video, then a 48 kHz and a 44.1 kHz sound track.
  private static byte[] movieOfTwoSoundTracks() {
    return moov(
        Track.video().build(),
        Track.audio().build(),
        Track.audio().trackId(SECOND_SOUND_TRACK_ID).timescale(44_100).build());
  }

  private static TrackFragment.TrackFragmentBuilder secondSoundTrackTraf() {
    return TrackFragment.builder()
        .trackId(SECOND_SOUND_TRACK_ID)
        .defaultSampleFlags(SYNC_SAMPLE_FLAGS);
  }

  private static byte[] syncRun() {
    return fullBox("trun", VERSION_1 | TRUN_FIRST_SAMPLE_FLAGS, u32(1), u32(SYNC_SAMPLE_FLAGS));
  }

  private static Optional<VideoStart> videoStartOf(TrackFragment.TrackFragmentBuilder videoTraf)
      throws IOException {
    return videoStartOf(
        videoAndAudioMoov(), moof(videoTraf.build(), audioTraf().baseMediaDecodeTime(0L).build()));
  }

  private static Optional<VideoStart> videoStartOf(byte[] moov, byte[] moof) throws IOException {
    return fragmentOf(moov, moof).videoStart();
  }

  private static Fragment fragmentOf(byte[] moov, byte[] moof) throws IOException {
    var reader = readerOf(concat(ftyp(), moov, moof, mdat(8)));
    reader.next();
    return nextFragment(reader);
  }

  private static byte[] videoMoof(long baseMediaDecodeTime) {
    return moof(videoTraf().baseMediaDecodeTime(baseMediaDecodeTime).build());
  }
}
