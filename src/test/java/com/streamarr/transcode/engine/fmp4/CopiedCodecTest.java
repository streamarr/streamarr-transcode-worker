package com.streamarr.transcode.engine.fmp4;

import static com.streamarr.transcode.engine.fmp4.IsoBoxes.box;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.concat;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.fullBox;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.u16;
import static com.streamarr.transcode.engine.fmp4.IsoBoxes.u32;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception.Reason;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.OptionalLong;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Copied Codec Tests")
class CopiedCodecTest {

  private static final long RATE_44_1_KHZ = 44_100;
  private static final long RATE_48_KHZ = 48_000;
  private static final int MPEG4_AUDIO = 0x40;
  private static final int DTS = 0xA9;
  private static final byte[] OPUS_ENTRY = soundEntry("Opus", box("dOps", new byte[11]));
  private static final byte[] DTS_ENTRY = mp4aEntry(DTS, new byte[0]);

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "AAC LC, 00010 0011 0010 000, 48000, 1024",
    "AAC LC of 960-sample frames, 00010 0011 0010 100, 48000, 960",
    "HE-AAC that signals SBR, 00101 0110 0010 0011 00010 000, 48000, 2048",
    "HE-AAC v2 that signals SBR and PS, 11101 0110 0001 0011 00010 000, 48000, 2048",
    "HE-AAC whose SBR only the decoder finds, 00010 0110 0010 000, 48000, 2048",
    "AAC LC whose config writes its rate out, 00010 1111 000000001010110001000100 0010 000, 44100,"
        + " 1024",
  })
  @DisplayName(
      "Should count an AAC frame's core samples at its core rate when its AudioSpecificConfig"
          + " declares them")
  void shouldCountAnAacFramesCoreSamplesWhenItsConfigDeclaresThem(
      String config, String audioSpecificConfig, long timescale, long ticks) {
    var entry = mp4aEntry(MPEG4_AUDIO, bits(audioSpecificConfig));

    assertThat(lengthOf(entry, timescale, new byte[] {0x21, 0x10}))
        .as(config)
        .isEqualTo(length(ticks, ticks));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "AAC LD, 10111 0011 0010 000",
    "USAC, 11111 001010 0011 0010",
  })
  @DisplayName(
      "Should refuse an AAC copy as an output mismatch when its object type has frames of other"
          + " lengths")
  void shouldRefuseAnAacCopyWhenItsObjectTypeHasFramesOfOtherLengths(
      String objectType, String audioSpecificConfig) {
    var entry = mp4aEntry(MPEG4_AUDIO, bits(audioSpecificConfig));

    assertRefused(() -> codecOf(entry, RATE_48_KHZ), Reason.OUTPUT_MISMATCH);
  }

  @Test
  @DisplayName(
      "Should refuse a copy as an output mismatch when its samples last no whole number of the"
          + " track's ticks")
  void shouldRefuseACopyWhenItsSamplesLastNoWholeNumberOfTicks() {
    var entry = mp4aEntry(MPEG4_AUDIO, bits("00010 0100 0010 000"));

    assertRefused(
        () -> lengthOf(entry, RATE_48_KHZ, new byte[] {0x21, 0x10}), Reason.OUTPUT_MISMATCH);
  }

  @Test
  @DisplayName(
      "Should refuse an AAC copy as malformed when its AudioSpecificConfig gives a reserved"
          + " sampling frequency index")
  void shouldRefuseAnAacCopyWhenItsConfigGivesAReservedFrequencyIndex() {
    var entry = mp4aEntry(MPEG4_AUDIO, bits("00010 1101 0010 000"));

    assertRefused(() -> codecOf(entry, RATE_48_KHZ), Reason.MALFORMED_BOX);
  }

  @Test
  @DisplayName("Should refuse an AAC copy as malformed when its entry holds no AudioSpecificConfig")
  void shouldRefuseAnAacCopyWhenItsEntryHoldsNoAudioSpecificConfig() {
    var entry = mp4aEntry(MPEG4_AUDIO, new byte[0]);

    assertRefused(() -> codecOf(entry, RATE_48_KHZ), Reason.MALFORMED_BOX);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("ac3Samples")
  @DisplayName(
      "Should count 1,536 samples for each AC-3 syncframe of a sample when the size codes place"
          + " each frame")
  void shouldCountEachAc3SyncframeWhenTheSizeCodesPlaceEachFrame(
      String sample, long timescale, byte[] bytes, long ticks) {
    assertThat(lengthOf(soundEntry("ac-3"), timescale, bytes))
        .as(sample)
        .isEqualTo(length(ticks, 1_536));
  }

  static Stream<Arguments> ac3Samples() {
    return Stream.of(
        Arguments.of("one frame at 48 kHz", RATE_48_KHZ, ac3Frame(0, 28, 1_536), 1_536),
        Arguments.of(
            "two frames at 48 kHz",
            RATE_48_KHZ,
            concat(ac3Frame(0, 28, 1_536), ac3Frame(0, 28, 1_536)),
            3_072),
        Arguments.of(
            "two frames at 44.1 kHz, whose odd size code adds a word",
            RATE_44_1_KHZ,
            concat(ac3Frame(1, 29, 1_672), ac3Frame(1, 29, 1_672)),
            3_072),
        Arguments.of(
            "two frames at 32 kHz",
            32_000L,
            concat(ac3Frame(2, 16, 768), ac3Frame(2, 16, 768)),
            3_072));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("eac3Samples")
  @DisplayName(
      "Should count 256 samples for each audio block of independent substream 0 when an E-AC-3"
          + " sample holds its frames")
  void shouldCountEachBlockOfIndependentSubstreamZeroWhenAnEac3SampleHoldsItsFrames(
      String sample, byte[] bytes) {
    assertThat(lengthOf(soundEntry("ec-3"), RATE_48_KHZ, bytes))
        .as(sample)
        .isEqualTo(length(1_536, 256));
  }

  static Stream<Arguments> eac3Samples() {
    var sixBlocks = eac3Frame(0, 0, "00 11");
    return Stream.of(
        Arguments.of("one frame of six blocks", sixBlocks),
        Arguments.of(
            "three frames of two blocks",
            concat(eac3Frame(0, 0, "00 01"), eac3Frame(0, 0, "00 01"), eac3Frame(0, 0, "00 01"))),
        Arguments.of(
            "six frames of one block",
            concat(
                eac3Frame(0, 0, "00 00"),
                eac3Frame(0, 0, "00 00"),
                eac3Frame(0, 0, "00 00"),
                eac3Frame(0, 0, "00 00"),
                eac3Frame(0, 0, "00 00"),
                eac3Frame(0, 0, "00 00"))),
        Arguments.of(
            "two frames of three blocks",
            concat(eac3Frame(0, 0, "00 10"), eac3Frame(0, 0, "00 10"))),
        Arguments.of(
            "a dependent substream beside it", concat(sixBlocks, eac3Frame(1, 0, "00 11"))),
        Arguments.of(
            "an independent substream 1 beside it", concat(sixBlocks, eac3Frame(0, 1, "00 11"))),
        Arguments.of("an AC-3 converted substream", eac3Frame(2, 0, "00 11")),
        Arguments.of(
            "an AC-3 core and its E-AC-3 extension",
            concat(ac3Frame(0, 28, 1_536), eac3Frame(1, 0, "00 11"))));
  }

  @Test
  @DisplayName(
      "Should count six blocks at the reduced rate when an E-AC-3 frame codes a rate below 32 kHz")
  void shouldCountSixBlocksAtTheReducedRateWhenAnEac3FrameCodesARateBelow32Khz() {
    var frameAt22050Hz = eac3Frame(0, 0, "11 01");

    assertThat(lengthOf(soundEntry("ec-3"), 22_050, frameAt22050Hz)).isEqualTo(length(1_536, 256));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("malformedDolbyDigitalSamples")
  @DisplayName(
      "Should refuse an AC-3 or E-AC-3 sample as malformed when its syncframes cannot be read")
  void shouldRefuseADolbyDigitalSampleWhenItsSyncframesCannotBeRead(String sample, byte[] bytes) {
    assertRefused(() -> lengthOf(soundEntry("ec-3"), RATE_48_KHZ, bytes), Reason.MALFORMED_BOX);
  }

  static Stream<Arguments> malformedDolbyDigitalSamples() {
    var noSyncword = ac3Frame(0, 28, 1_536);
    noSyncword[0] = 0x77;
    var reservedBitstreamId = eac3Frame(0, 0, "00 11");
    reservedBitstreamId[5] = (byte) (17 << 3);
    return Stream.of(
        Arguments.of("an empty sample", new byte[0]),
        Arguments.of("a frame without a syncword", noSyncword),
        Arguments.of("a frame longer than the sample", Arrays.copyOf(ac3Frame(0, 28, 1_536), 900)),
        Arguments.of("a header cut short", Arrays.copyOf(ac3Frame(0, 28, 1_536), 4)),
        Arguments.of("a reserved AC-3 sample rate code", ac3Frame(3, 28, 1_536)),
        Arguments.of("a reserved AC-3 frame size code", ac3Frame(0, 38, 1_536)),
        Arguments.of("a reserved bitstream id", reservedBitstreamId),
        Arguments.of("a reserved stream type", eac3Frame(3, 0, "00 11")),
        Arguments.of("a reserved reduced rate code", eac3Frame(0, 0, "11 11")),
        Arguments.of("a dependent substream alone", eac3Frame(1, 0, "00 11")));
  }

  @ParameterizedTest(name = "configuration {0}")
  @MethodSource("opusConfigurations")
  @DisplayName(
      "Should count the frame duration that an Opus packet's TOC configuration gives when the"
          + " packet holds one frame")
  void shouldCountTheFrameDurationOfTheTocConfigurationWhenTheOpusPacketHoldsOneFrame(
      int configuration, long samples) {
    var packet = new byte[] {(byte) (configuration << 3), 0x55, 0x55};

    assertThat(lengthOf(OPUS_ENTRY, RATE_48_KHZ, packet)).isEqualTo(length(samples, 120));
  }

  static Stream<Arguments> opusConfigurations() {
    var samples =
        new long[] {
          480, 960, 1_920, 2_880, 480, 960, 1_920, 2_880, 480, 960, 1_920, 2_880, 480, 960, 480,
          960, 120, 240, 480, 960, 120, 240, 480, 960, 120, 240, 480, 960, 120, 240, 480, 960
        };
    return IntStream.range(0, 32).mapToObj(config -> Arguments.of(config, samples[config]));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "two equal frames, F9 55 55, 1920",
    "two frames of different sizes, FA 01 55 55, 1920",
    "three frames, 83 03 55 55 55, 360",
    "three padded frames of variable size, 83 C3 01 55 55, 360",
  })
  @DisplayName(
      "Should multiply the frame duration by the frame count when an Opus packet's TOC code"
          + " packs several frames")
  void shouldMultiplyTheFrameDurationByTheFrameCountWhenTheTocCodePacksSeveralFrames(
      String packing, String packet, long samples) {
    assertThat(lengthOf(OPUS_ENTRY, RATE_48_KHZ, hex(packet)))
        .as(packing)
        .isEqualTo(length(samples, 120));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "an empty packet, ''",
    "a code 3 packet without its frame count, 83",
    "a code 3 packet of no frames, 83 00",
    "a packet longer than 120 ms, 1B 03 55",
  })
  @DisplayName("Should refuse an Opus packet as malformed when its TOC cannot give its duration")
  void shouldRefuseAnOpusPacketWhenItsTocCannotGiveItsDuration(String packet, String bytes) {
    assertRefused(() -> lengthOf(OPUS_ENTRY, RATE_48_KHZ, hex(bytes)), Reason.MALFORMED_BOX);
  }

  @ParameterizedTest(name = "block size code {0}")
  @CsvSource({
    "1, '', 192",
    "2, '', 576",
    "3, '', 1152",
    "4, '', 2304",
    "5, '', 4608",
    "6, 63, 100",
    "7, 11FF, 4608",
    "8, '', 256",
    "12, '', 4096",
    "15, '', 32768",
  })
  @DisplayName(
      "Should count a FLAC frame's block size on the grid of STREAMINFO's block size when its"
          + " stream has a fixed block size")
  void shouldCountAFlacFramesBlockSizeWhenItsStreamHasAFixedBlockSize(
      int blockSizeCode, String blockSizeBytes, long samples) {
    var frame = fixedFlacFrame(blockSizeCode, hex(blockSizeBytes));

    assertThat(lengthOf(flacEntry(), RATE_44_1_KHZ, frame)).isEqualTo(length(samples, 4_096));
  }

  @ParameterizedTest(name = "a number of {0} bytes")
  @CsvSource({
    "1, 00, 0",
    "1, 7F, 127",
    "2, C3A9, 233",
    "2, DFBF, 2047",
    "3, E282AC, 8364",
    "3, EFBFBF, 65535",
    "4, F7BFBFBF, 2097151",
    "5, FBBFBFBFBF, 67108863",
    "6, FDBFBFBFBFBF, 2147483647",
    "7, FEBFBFBFBFBFBF, 68719476735",
  })
  @DisplayName(
      "Should give a FLAC frame's coded sample number as its position when its stream has a"
          + " variable block size")
  void shouldGiveTheCodedSampleNumberAsThePositionWhenTheStreamHasAVariableBlockSize(
      int numberBytes, String codedNumber, long sampleNumber) {
    var frame = variableFlacFrame(codedNumber);

    assertThat(lengthOf(flacEntry(), RATE_44_1_KHZ, frame))
        .as("a number of %d bytes", numberBytes)
        .isEqualTo(new CopiedLength(4_096, 4_096, OptionalLong.of(sampleNumber)));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "no frame sync code, FFF0C018000042",
    "a reserved block size code, FFF80018000042",
    "a continuation byte that leads the number, FFF9C018800042",
    "a lead byte of eight ones, FFF9C018FF0042",
    "a number cut by a byte that continues nothing, FFF9C018C3290042",
    "a number cut short by the sample's end, FFF9C018E282",
    "a block size cut short by the sample's end, FFF870180011",
    "a header cut short, FFF8C0",
  })
  @DisplayName("Should refuse a FLAC frame as malformed when its header cannot be read")
  void shouldRefuseAFlacFrameWhenItsHeaderCannotBeRead(String header, String bytes) {
    assertRefused(() -> lengthOf(flacEntry(), RATE_44_1_KHZ, hex(bytes)), Reason.MALFORMED_BOX);
  }

  @Test
  @DisplayName(
      "Should refuse a FLAC copy as malformed when its dfLa opens with a block other than"
          + " STREAMINFO")
  void shouldRefuseAFlacCopyWhenItsDflaOpensWithABlockOtherThanStreaminfo() {
    var entry =
        soundEntry("fLaC", fullBox("dfLa", 0, new byte[] {(byte) 0x84, 0x00, 0x00, 0x04}, u32(0)));

    assertRefused(() -> codecOf(entry, RATE_44_1_KHZ), Reason.MALFORMED_BOX);
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "a channel pair element, 001 0000 000000000000 0 00 0, 4096",
    "a single channel element, 000 0000 000000000000 0 00 0, 4096",
    "a low-frequency element, 011 0000 000000000000 0 00 0, 4096",
    "a partial frame, 000 0000 000000000000 1 00 0 00000000000000000000001111101000, 1000",
  })
  @DisplayName(
      "Should count the cookie's frame length on its grid unless an ALAC frame's header gives its"
          + " own sample count")
  void shouldCountTheCookiesFrameLengthUnlessTheAlacFrameGivesItsOwnCount(
      String element, String header, long samples) {
    var frame = concat(bits(header), new byte[] {0x55, 0x55});

    assertThat(lengthOf(alacEntry(), RATE_44_1_KHZ, frame))
        .as(element)
        .isEqualTo(length(samples, 4_096));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "an end element first, 111 0000 000000000000 0 00 0",
    "a fill element first, 110 0000 000000000000 0 00 0",
    "a partial frame cut short, 000 0000 000000000000 1 00 0",
  })
  @DisplayName("Should refuse an ALAC frame as malformed when its first element cannot be read")
  void shouldRefuseAnAlacFrameWhenItsFirstElementCannotBeRead(String element, String header) {
    assertRefused(() -> lengthOf(alacEntry(), RATE_44_1_KHZ, bits(header)), Reason.MALFORMED_BOX);
  }

  @ParameterizedTest(name = "rate code {0} in a {1} Hz track")
  @CsvSource({"0, 48000, 40", "1, 96000, 80", "2, 192000, 160", "8, 44100, 40", "10, 176400, 160"})
  @DisplayName(
      "Should count each TrueHD access unit's samples at the rate its dmlp gives when a sample"
          + " holds several units")
  void shouldCountEachTrueHdAccessUnitWhenASampleHoldsSeveralUnits(
      int rateCode, long timescale, long samplesPerUnit) {
    var sample = concat(accessUnit(40), accessUnit(12), accessUnit(300));

    assertThat(lengthOf(trueHdEntry(rateCode), timescale, sample))
        .isEqualTo(length(3 * samplesPerUnit, samplesPerUnit));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("malformedTrueHdSamples")
  @DisplayName("Should refuse a TrueHD sample as malformed when its access units cannot be read")
  void shouldRefuseATrueHdSampleWhenItsAccessUnitsCannotBeRead(String sample, byte[] bytes) {
    assertRefused(() -> lengthOf(trueHdEntry(0), RATE_48_KHZ, bytes), Reason.MALFORMED_BOX);
  }

  static Stream<Arguments> malformedTrueHdSamples() {
    return Stream.of(
        Arguments.of("an empty sample", new byte[0]),
        Arguments.of("a unit longer than the sample", Arrays.copyOf(accessUnit(40), 50)),
        Arguments.of("a unit shorter than its header", accessUnit(1)),
        Arguments.of("a header cut short", new byte[] {(byte) 0xF0, 0x28}));
  }

  @Test
  @DisplayName("Should refuse a TrueHD copy as malformed when its dmlp gives a reserved rate code")
  void shouldRefuseATrueHdCopyWhenItsDmlpGivesAReservedRateCode() {
    assertRefused(() -> codecOf(trueHdEntry(3), RATE_48_KHZ), Reason.MALFORMED_BOX);
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "512 samples at 48 kHz, 15, 13, 48000, 512",
    "512 samples of a 48 kHz core in a 96 kHz track, 15, 13, 96000, 1024",
    "1024 samples at 44.1 kHz, 31, 8, 44100, 1024",
  })
  @DisplayName(
      "Should count the core frame's blocks at the core's rate when a DTS sample opens with a core"
          + " frame")
  void shouldCountTheCoreFramesBlocksWhenADtsSampleOpensWithACoreFrame(
      String frame, int codedBlocks, int frequencyCode, long timescale, long ticks) {
    assertThat(lengthOf(DTS_ENTRY, timescale, dtsCoreFrame(codedBlocks, frequencyCode)))
        .as(frame)
        .isEqualTo(length(ticks, ticks));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("dtsCoreLayouts")
  @DisplayName(
      "Should count the core frame's blocks at the core's rate when a DTS sample holds its core in"
          + " any layout that FFmpeg's DTS parser reads")
  void shouldCountTheCoreFramesBlocksWhenTheCoreIsInAnyLayoutThatFfmpegReads(
      String layout, byte[] sample) {
    assertThat(lengthOf(DTS_ENTRY, RATE_44_1_KHZ, sample))
        .as(layout)
        .isEqualTo(length(1_024, 1_024));
  }

  static Stream<Arguments> dtsCoreLayouts() {
    var frame = dtsCoreFrame(31, 8);
    return Stream.of(
        Arguments.of("16-bit big-endian words", frame),
        Arguments.of("16-bit little-endian words", littleEndianWords(frame)),
        Arguments.of("14 bits of 16-bit big-endian words", fourteenBitWords(frame)),
        Arguments.of(
            "14 bits of 16-bit little-endian words", littleEndianWords(fourteenBitWords(frame))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("malformedDtsSamples")
  @DisplayName("Should refuse a DTS sample as malformed when it opens with no readable core frame")
  void shouldRefuseADtsSampleWhenItOpensWithNoReadableCoreFrame(String sample, byte[] bytes) {
    assertRefused(() -> lengthOf(DTS_ENTRY, RATE_48_KHZ, bytes), Reason.MALFORMED_BOX);
  }

  static Stream<Arguments> malformedDtsSamples() {
    return Stream.of(
        Arguments.of("an extension substream without a core", hex("64582025 00000000 00000000")),
        Arguments.of("a reserved sampling frequency code", dtsCoreFrame(15, 0)),
        Arguments.of("fewer than six blocks", dtsCoreFrame(4, 13)),
        Arguments.of("a header cut short", hex("7FFE8001 FC")),
        Arguments.of("a little-endian header cut short", hex("FE7F0180 01FC")),
        Arguments.of(
            "a 14-bit sync word that its third word does not complete",
            Arrays.copyOf(hex("1FFFE800 0000"), 18)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("uncountedEntries")
  @DisplayName(
      "Should refuse a copy as an output mismatch when its sample entry is no codec whose samples"
          + " the producer counts")
  void shouldRefuseACopyWhenItsSampleEntryIsNoCodecWhoseSamplesTheProducerCounts(
      String codec, byte[] entry) {
    assertRefused(() -> codecOf(entry, RATE_48_KHZ), Reason.OUTPUT_MISMATCH);
  }

  static Stream<Arguments> uncountedEntries() {
    return Stream.of(
        Arguments.of("PCM", soundEntry("ipcm")),
        Arguments.of("MP3 in mp4a", mp4aEntry(0x6B, new byte[0])));
  }

  private static CopiedLength lengthOf(byte[] sampleEntry, long timescale, byte[] sample) {
    return codecOf(sampleEntry, timescale).lengthOf(ByteBuffer.wrap(sample));
  }

  private static CopiedCodec codecOf(byte[] sampleEntry, long timescale) {
    var type = new String(sampleEntry, 4, 4, ISO_8859_1);
    return CopiedCodec.of(
        new BoxView(type, ByteBuffer.wrap(sampleEntry, 8, sampleEntry.length - 8)), timescale);
  }

  private static void assertRefused(ThrowingCallable read, Reason reason) {
    assertThatThrownBy(read)
        .isInstanceOfSatisfying(
            FragmentedMp4Exception.class,
            exception -> assertThat(exception.getReason()).isEqualTo(reason));
  }

  private static CopiedLength length(long duration, long gridStep) {
    return new CopiedLength(duration, gridStep, OptionalLong.empty());
  }

  // An AudioSampleEntry of version 0 (ISO/IEC 14496-12 12.2.3) and its child boxes.
  private static byte[] soundEntry(String type, byte[]... children) {
    return box(type, new byte[28], concat(children));
  }

  // An esds of the object type (ISO/IEC 14496-1 7.2.6), with its DecoderSpecificInfo when given.
  private static byte[] mp4aEntry(int objectType, byte[] decoderSpecificInfo) {
    var specificInfo =
        decoderSpecificInfo.length == 0
            ? new byte[0]
            : concat(new byte[] {0x05, (byte) decoderSpecificInfo.length}, decoderSpecificInfo);
    var decoderConfig = new byte[] {0x04, 0x00, (byte) objectType, 0x15};
    return soundEntry(
        "mp4a",
        fullBox(
            "esds",
            0,
            new byte[] {0x03, 0x00, 0x00, 0x01, 0x00},
            decoderConfig,
            new byte[11],
            specificInfo));
  }

  // An AC-3 syncframe (ETSI TS 102 366 4.4.1) of the size its codes give, of bitstream id 8.
  private static byte[] ac3Frame(int sampleRateCode, int frameSizeCode, int bytes) {
    var frame = new byte[bytes];
    frame[0] = 0x0B;
    frame[1] = 0x77;
    frame[4] = (byte) (sampleRateCode << 6 | frameSizeCode);
    frame[5] = (byte) (8 << 3);
    return frame;
  }

  // A 64-byte E-AC-3 syncframe (ETSI TS 102 366 E.1.2.1) of bitstream id 16, whose rate and block
  // fields are fscod and numblkscod, or fscod 3 and fscod2.
  private static byte[] eac3Frame(int streamType, int substream, String rateAndBlocks) {
    var header =
        bits(
            "0000 1011 0111 0111"
                + binary(streamType, 2)
                + binary(substream, 3)
                + binary(31, 11)
                + rateAndBlocks
                + "010 0 10000");
    return Arrays.copyOf(header, 64);
  }

  private static byte[] flacEntry() {
    var streamInfo =
        concat(
            u16(4_096),
            u16(4_096),
            new byte[6],
            bits(binary(RATE_44_1_KHZ, 20) + "001 01111" + "0".repeat(36)),
            new byte[16]);
    return soundEntry(
        "fLaC", fullBox("dfLa", 0, new byte[] {(byte) 0x80, 0x00, 0x00, 0x22}, streamInfo));
  }

  // A FLAC frame header (RFC 9639 9.1) of frame number 0, the bytes its block size code adds, and
  // its CRC-8, before a byte of its first subframe.
  private static byte[] fixedFlacFrame(int blockSizeCode, byte[] blockSizeBytes) {
    return concat(
        new byte[] {(byte) 0xFF, (byte) 0xF8, (byte) (blockSizeCode << 4), 0x18, 0x00},
        blockSizeBytes,
        new byte[] {0x00, 0x42});
  }

  // A FLAC frame header of 4,096 samples, coded as a variable block size frame.
  private static byte[] variableFlacFrame(String codedSampleNumber) {
    return concat(
        new byte[] {(byte) 0xFF, (byte) 0xF9, (byte) 0xC0, 0x18},
        hex(codedSampleNumber),
        new byte[] {0x00, 0x42});
  }

  // An ALAC magic cookie (ALACSpecificConfig) of 4,096-sample frames at 44.1 kHz.
  private static byte[] alacEntry() {
    var cookie =
        concat(
            u32(4_096),
            new byte[] {0, 16, 40, 10, 14, 2},
            u16(255),
            u32(0),
            u32(0),
            u32(RATE_44_1_KHZ));
    return soundEntry("alac", fullBox("alac", 0, cookie));
  }

  // A dmlp whose format_info opens with the TrueHD audio_sampling_frequency code.
  private static byte[] trueHdEntry(int rateCode) {
    return soundEntry(
        "mlpa", box("dmlp", u32((long) rateCode << 28 | 0x000F_0000L), u16(0x1234), u32(0)));
  }

  // A TrueHD access unit of the given 16-bit words, its length coded beside a check nibble.
  private static byte[] accessUnit(int words) {
    var unit = new byte[words * 2];
    unit[0] = (byte) (0xF0 | ((words >> 8) & 0x0F));
    unit[1] = (byte) words;
    return unit;
  }

  // A DTS core frame header (ETSI TS 102 114 5.3.1) of the coded NBLKS and SFREQ: NBLKS + 1 blocks
  // of 32 samples.
  private static byte[] dtsCoreFrame(int codedBlocks, int frequencyCode) {
    var header =
        bits(
            "0111 1111 1111 1110 1000 0000 0000 0001 1 11111 0"
                + binary(codedBlocks, 7)
                + binary(1_023, 14)
                + "001001"
                + binary(frequencyCode, 4));
    return Arrays.copyOf(header, 32);
  }

  // The bytes with each 16-bit word's two bytes swapped.
  private static byte[] littleEndianWords(byte[] bytes) {
    var swapped = bytes.clone();
    for (var index = 0; index + 1 < swapped.length; index += 2) {
      swapped[index] = bytes[index + 1];
      swapped[index + 1] = bytes[index];
    }

    return swapped;
  }

  // The bits in the low 14 bits of 16-bit big-endian words, whose top two bits repeat bit 13.
  private static byte[] fourteenBitWords(byte[] bytes) {
    var digits = new StringBuilder();
    for (var octet : bytes) {
      digits.append(binary(octet & 0xFF, 8));
    }

    var words = new StringBuilder();
    for (var start = 0; start < digits.length(); start += 14) {
      var word = (digits.substring(start, Math.min(start + 14, digits.length())) + "0".repeat(13));
      words.append(word.charAt(0)).append(word.charAt(0)).append(word, 0, 14);
    }

    return bits(words.toString());
  }

  private static byte[] bits(String binary) {
    var digits = binary.replace(" ", "");
    var bytes = new byte[(digits.length() + 7) / 8];
    for (var index = 0; index < digits.length(); index++) {
      if (digits.charAt(index) == '1') {
        bytes[index / 8] |= (byte) (0x80 >>> (index % 8));
      }
    }

    return bytes;
  }

  private static String binary(long value, int width) {
    var digits = Long.toBinaryString(value);
    return "0".repeat(width - digits.length()) + digits;
  }

  private static byte[] hex(String hex) {
    return HexFormat.of().parseHex(hex.replace(" ", ""));
  }
}
