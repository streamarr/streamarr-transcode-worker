package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.streamarr.transcode.engine.AttemptOutcome.Completed;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import com.streamarr.transcode.fixtures.DetectedCapabilities;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Every source is generated here (ADR 0029). A line starts and ends 5 ms after a picture's time, as
 * a container's rounding moves a line that was timed to a picture, so it shows from that picture up
 * to the one before its end's. Pictures count in presentation order from the attempt's first: an
 * encoder that reorders pictures delays every presentation time by its reorder depth, with or
 * without a subtitle.
 */
@Tag("SmokeTest")
@DisplayName("Subtitle Burn-In Smoke Tests")
@Timeout(value = 5, unit = TimeUnit.MINUTES)
class SubtitleBurnInSmokeTest {

  private static final int FRAME_RATE = 24;
  private static final int PERIOD_SECONDS = 2;
  private static final int SOURCE_SECONDS = 16;
  private static final Duration OUTCOME_LIMIT = Duration.ofSeconds(120);
  private static final Duration FRAGMENTATION_TARGET = Duration.ofMillis(250);
  // libx264's ultrafast preset reorders no picture unless a count of B-frames follows.
  private static final String GREY_PICTURE = "-f lavfi -i color=c=0x404040:rate=24:size=";
  private static final String SUBTITLE_AS_STREAM_1 = " -i %s -map 0:v -map 1:s -copyts";
  private static final String H264 =
      " -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 48 -keyint_min 48 -sc_threshold 0";
  private static final String TONE = " -f lavfi -i sine=frequency=440:duration=";
  // libx264 at 320x180 and 24 fps in the High profile at level 1.3, and libx265 in Main 10 at level
  // 2.0 in the Main tier.
  private static final int H264_LEVEL = 13;
  private static final String H264_CODEC_STRING = "avc1.64000D";
  private static final int HEVC_LEVEL = 20;
  private static final String HEVC_MAIN_10_CODEC_STRING = "hvc1.2.4.L60.90";
  // libx265 at 64x64 and 24 fps in Main 10 at level 1.0 in the Main tier.
  private static final int PROFILE_5_HEVC_LEVEL = 10;
  private static final String PROFILE_5_HEVC_CODEC_STRING = "hvc1.2.4.L30.90";
  // The part of the lines' box that the picture shows without the box's edges, and a part above it.
  private static final Region INSIDE_THE_BOX =
      Region.builder().x(88).y(144).width(144).height(12).build();
  private static final Region ABOVE_THE_BOX =
      Region.builder().x(88).y(120).width(144).height(12).build();
  private static final PgsStream.Line EARLY_LINE = boxShownBetweenMillis(1_005, 3_005).build();
  private static final PgsStream.Line SHORT_LINE = boxShownBetweenMillis(5_005, 5_085).build();
  private static final PgsStream.Line LATE_LINE = boxShownBetweenMillis(11_005, 15_005).build();
  // The source's pictures, counted from 0, that each line shows on: from the picture whose time
  // lies nearest the line's start, 24/24 s for 1.005 s, up to the one before the picture nearest
  // its end, 72/24 s for 3.005 s. The short line ends nearest 122/24 s.
  private static final List<Integer> EARLY_LINE_PICTURES = picturesFromTo(24, 71);
  private static final List<Integer> SHORT_LINE_PICTURES = picturesFromTo(120, 121);
  private static final List<Integer> LATE_LINE_PICTURES = picturesFromTo(264, 359);
  // Segment 7 starts at 14 s, three seconds into the late line.
  private static final int SEGMENT_INSIDE_THE_LATE_LINE = 7;
  // Video white is 235 in 8 bits. Between it and the grey picture's 71 lies this bound, and the
  // one of a 10-bit picture.
  private static final double BRIGHT = 150;
  private static final double BRIGHT_IN_TEN_BITS = 430;
  // FFmpeg's MPEG-TS muxer gives its second stream this packet identifier.
  private static final int AUDIO_PACKET_IDENTIFIER = 0x101;

  @TempDir static Path root;
  private static Path earlyLine;
  private static Path pgs;
  private static Path vobSub;
  private static Path dvb;
  private static Path audioAhead;

  /**
   * The image subtitle format of a generated source and how its video lies against the clock that
   * the lines' times count on. The PGS source's video reorders its pictures and follows an audio
   * stream that no job names. The VobSub source has no audio. The transport stream's audio starts
   * the clock, and its video starts two pictures later, so each line shows two pictures earlier in
   * the video. The AAC encoder's delay adds 23 ms, which the encode's frame grid rounds to a third
   * picture: segment 7 starts with the video's picture 333, 25 pictures before the late line's end,
   * where a Matroska source's segment starts with picture 336.
   */
  private enum Format {
    PGS(0, 24),
    VOBSUB(0, 24),
    DVB(2, 25);

    private final int picturesByWhichTheVideoStartsLate;
    private final int picturesOfTheLateLineFromSegment7;

    Format(int picturesByWhichTheVideoStartsLate, int picturesOfTheLateLineFromSegment7) {
      this.picturesByWhichTheVideoStartsLate = picturesByWhichTheVideoStartsLate;
      this.picturesOfTheLateLineFromSegment7 = picturesOfTheLateLineFromSegment7;
    }

    Path source() {
      return switch (this) {
        case PGS -> pgs;
        case VOBSUB -> vobSub;
        case DVB -> dvb;
      };
    }

    int videoStream() {
      return switch (this) {
        case PGS -> 1;
        case VOBSUB, DVB -> 0;
      };
    }

    int subtitleStream() {
      return switch (this) {
        case PGS, DVB -> 2;
        case VOBSUB -> 1;
      };
    }

    // The attempt copies the transport stream's AAC audio.
    AudioDecision audio() {
      if (this != DVB) {
        return AudioDecision.builder().mode(AudioMode.NONE).build();
      }

      return AudioDecision.builder()
          .mode(AudioMode.COPY)
          .codec("aac")
          .channels(1)
          .bitrate(0L)
          .build();
    }

    // The transport stream's video ends after the clock's 16 s, in a ninth segment.
    int segmentCount() {
      if (this == DVB) {
        return 9;
      }

      return SOURCE_SECONDS / PERIOD_SECONDS;
    }

    List<Integer> picturesOfEveryLine() {
      return Stream.of(EARLY_LINE_PICTURES, SHORT_LINE_PICTURES, LATE_LINE_PICTURES)
          .flatMap(List::stream)
          .map(picture -> picture - picturesByWhichTheVideoStartsLate)
          .toList();
    }
  }

  // FFmpeg's DVD subtitle encoder writes each line's duration into its packet, so the PGS line
  // must end before it is encoded. Beside video in the same run, FFmpeg writes the subtitle's
  // packets late, so each stream is written alone and then copied. Without the two options, the
  // MPEG-TS muxer delays every timestamp by 1.4 s. FFmpeg's muxers write a line's packet before
  // audio of a later time, so the last source moves the transport stream's audio packets half a
  // second of the stream earlier.
  @BeforeAll
  static void writeTheSources() throws Exception {
    var lines = root.resolve("lines.sup");
    Files.write(lines, PgsStream.of(320, 180, List.of(EARLY_LINE, SHORT_LINE, LATE_LINE)));
    earlyLine = root.resolve("early-line.sup");
    Files.write(earlyLine, PgsStream.of(320, 180, List.of(EARLY_LINE)));
    pgs = root.resolve("pgs.mkv");
    ffmpeg(
        GREY_PICTURE
            + "320x180:duration=16"
            + TONE
            + "16 -i %s -map 1:a -map 0:v -map 2:s -copyts"
            + H264
            + " -bf 3 -c:a ac3 -c:s copy %s",
        lines,
        pgs);
    var videoPacketTimes = presentationTimesOfThePackets(pgs, Format.PGS.videoStream());
    assertThat(videoPacketTimes)
        .as("the times of the PGS source's video packets, which must not lie in time order")
        .isNotEmpty()
        .isNotEqualTo(videoPacketTimes.stream().sorted().toList());
    var vobSubAlone = root.resolve("vobsub-alone.mkv");
    ffmpeg("-copyts -fix_sub_duration -i %s -c:s dvdsub %s", lines, vobSubAlone);
    vobSub = h264Matroska("320x180:duration=16", vobSubAlone);
    var dvbAlone = root.resolve("dvb-alone.ts");
    ffmpeg(
        "-copyts -fix_sub_duration -i %s -c:s dvbsub -muxdelay 0 -muxpreload 0 -f mpegts %s",
        lines, dvbAlone);
    dvb = root.resolve("dvb.ts");
    ffmpeg(
        GREY_PICTURE
            + "320x180:duration=16,setpts=PTS+2"
            + TONE
            + "16 -copyts -i %s -map 0:v -map 1:a -map 2:s"
            + H264
            + " -bf 0 -c:a aac -c:s copy -muxdelay 0 -f mpegts %s",
        dvbAlone,
        dvb);
    var transportStream = Files.readAllBytes(dvb);
    var halfASecondOfPackets =
        TransportStream.packetCountOf(transportStream) / (SOURCE_SECONDS * 2);
    audioAhead = root.resolve("audio-ahead.ts");
    Files.write(
        audioAhead,
        TransportStream.withStreamWrittenEarlier(
            transportStream, AUDIO_PACKET_IDENTIFIER, halfASecondOfPackets));
    assertThat(secondsOfLaterAudioBeforeASubtitlePacket(audioAhead))
        .as("the most audio of a later time that lies before a subtitle packet, in seconds")
        .isBetween(0.3, 0.9);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Format.class)
  @DisplayName(
      "Should show each line on exactly the pictures of its time and place when an encode from the"
          + " source's start burns in the subtitle")
  void shouldShowEachLineOnExactlyThePicturesOfItsTimeWhenAnEncodeFromTheStartBurnsIn(Format format)
      throws Exception {
    var delivered = deliveredBy(requestOf(format).build());

    assertThat(picturesBrighterThan(BRIGHT, lumaOf(delivered, INSIDE_THE_BOX)))
        .containsExactlyElementsOf(format.picturesOfEveryLine());
    assertThat(picturesBrighterThan(BRIGHT, lumaOf(delivered, ABOVE_THE_BOX))).isEmpty();
  }

  @Test
  @DisplayName(
      "Should show each line on exactly the pictures of its time when the source holds audio of"
          + " about half a second later before each line's packet and an encode burns in the"
          + " subtitle")
  void shouldShowEachLineOnThePicturesOfItsTimeWhenLaterAudioLiesBeforeEachLinesPacket()
      throws Exception {
    var delivered = deliveredBy(requestOf(Format.DVB).sourcePath(audioAhead).build());

    assertThat(picturesBrighterThan(BRIGHT, lumaOf(delivered, INSIDE_THE_BOX)))
        .containsExactlyElementsOf(Format.DVB.picturesOfEveryLine());
  }

  // FFmpeg starts an input's timeline at the earliest start among the streams that the input's
  // outputs use. The subtitle's input uses the audio, which starts before the video, and the
  // input of a job that delivers no audio uses the video alone: left on its own timeline, the
  // subtitle's input would show each line three pictures late.
  @Test
  @DisplayName(
      "Should show each line on exactly the pictures of its time when the job delivers none of the"
          + " audio that starts the source's clock and an encode burns in the subtitle")
  void shouldShowEachLineOnThePicturesOfItsTimeWhenTheJobDeliversNoneOfTheAudioThatStartsTheClock()
      throws Exception {
    var videoAlone = burningIn(Format.DVB.subtitleStream()).build();

    var delivered = deliveredBy(request(dvb, videoAlone).build());

    assertThat(picturesBrighterThan(BRIGHT, lumaOf(delivered, INSIDE_THE_BOX)))
        .containsExactlyElementsOf(Format.DVB.picturesOfEveryLine());
  }

  // The PGS source's audio is its stream 0. A job that delivers that audio as a rendition maps it
  // into the encode's output beside the burned-in video, and the variant's segments carry the video
  // alone.
  @Test
  @DisplayName(
      "Should show each line on exactly the pictures of its time when the job copies the source's"
          + " audio as a rendition and an encode burns in the subtitle")
  void shouldShowEachLineOnExactlyThePicturesOfItsTimeWhenTheJobCopiesTheAudioAsARendition()
      throws Exception {
    var copiedAudio =
        AudioRendition.builder()
            .streamIndex(0)
            .decision(
                AudioDecision.builder()
                    .mode(AudioMode.COPY)
                    .codec("ac3")
                    .channels(1)
                    .bitrate(0L)
                    .build())
            .build();
    var encode =
        burningIn(Format.PGS.subtitleStream()).streamIndex(Format.PGS.videoStream()).build();
    var withRendition =
        TranscodeDecision.builder()
            .transcodeMode(TranscodeMode.VIDEO_TRANSCODE)
            .videoCodecFamily("h264")
            .videoDecision(encode)
            .audioRenditions(
                Optional.of(
                    AudioRenditions.builder()
                        .rendition(copiedAudio)
                        .defaultTrackStreamIndex(0)
                        .build()))
            .subtitleDecision(SubtitleDecisions.EXCLUDED)
            .build();

    var delivered = deliveredBy(requestOf(Format.PGS).transcodeDecision(withRendition).build());

    assertThat(picturesBrighterThan(BRIGHT, lumaOf(delivered, INSIDE_THE_BOX)))
        .containsExactlyElementsOf(Format.PGS.picturesOfEveryLine());
  }

  // As the worker does, the engine first finds the keyframe that the attempt reads from. It lies
  // after the line's start, so an input that seeks to it never reads the line's packet.
  @ParameterizedTest(name = "{0}")
  @EnumSource(Format.class)
  @DisplayName(
      "Should show a line that began before the attempt's keyframe from the attempt's first picture"
          + " to the line's end when an encode from a later segment burns in the subtitle")
  void shouldShowALineThatBeganBeforeTheKeyframeFromTheFirstPictureWhenALaterAttemptBurnsIn(
      Format format) throws Exception {
    var searching =
        requestOf(format)
            .startSequenceNumber(SEGMENT_INSIDE_THE_LATE_LINE)
            .readFromLastKeyframePresentingAtOrBefore(Optional.of(Duration.ofMillis(13_500)))
            .build();
    var keyframe = engine().readPosition(searching, _ -> {}).orElseThrow();
    assertThat(keyframe).isGreaterThan(LATE_LINE.start());
    var attempt =
        searching.toBuilder()
            .seekPosition(Optional.of(keyframe))
            .readFromLastKeyframePresentingAtOrBefore(Optional.empty())
            .build();

    var luma = lumaOf(deliveredBy(attempt), INSIDE_THE_BOX);

    assertThat(picturesBrighterThan(BRIGHT, luma))
        .containsExactlyElementsOf(picturesFromTo(0, format.picturesOfTheLateLineFromSegment7 - 1));
  }

  // A worker advertises burn-in only for an FFmpeg that passes its own burn-in tests, so a test
  // that the locked FFmpeg failed would leave every worker without burn-in.
  @Test
  @DisplayName(
      "Should find that FFmpeg burns in PGS, VobSub and DVB when the worker runs its own burn-in"
          + " tests with the locked FFmpeg")
  void shouldFindThatFfmpegBurnsInPgsVobSubAndDvbWhenTheWorkerRunsItsOwnBurnInTests() {
    assertThat(DetectedCapabilities.realCapabilities().burnInSubtitleFormats())
        .containsExactlyInAnyOrder(
            ImageSubtitleFormat.PGS, ImageSubtitleFormat.VOBSUB, ImageSubtitleFormat.DVB);
  }

  @Test
  @DisplayName(
      "Should scale the line with the picture when a variant of half the source's height burns in"
          + " the subtitle")
  void shouldScaleTheLineWithThePictureWhenAVariantOfHalfTheSourcesHeightBurnsInTheSubtitle()
      throws Exception {
    var request = requestOf(Format.PGS).width(160).height(90);

    var delivered = deliveredBy(request.build());

    var insideTheHalvedBox = Region.builder().x(44).y(72).width(72).height(6).build();
    var aboveTheHalvedBox = Region.builder().x(44).y(60).width(72).height(6).build();
    assertThat(picturesBrighterThan(BRIGHT, lumaOf(delivered, insideTheHalvedBox)))
        .containsExactlyElementsOf(Format.PGS.picturesOfEveryLine());
    assertThat(picturesBrighterThan(BRIGHT, lumaOf(delivered, aboveTheHalvedBox))).isEmpty();
  }

  // The 320x180 canvas keeps its shape inside the 320x136 picture: 240x136 from x 40, where the
  // box covers x 100 to 221 and y 106 to 121. FFmpeg reads the canvas's size from the stream's
  // first line, 11 s into the source, long after it has built its filters.
  @Test
  @DisplayName(
      "Should fit the canvas inside a cropped picture without stretching it when FFmpeg learns the"
          + " canvas's size only from a line far into the source")
  void shouldFitTheCanvasInsideACroppedPictureWhenFfmpegLearnsItsSizeFarIntoTheSource()
      throws Exception {
    var lateLine = root.resolve("late-line.sup");
    Files.write(lateLine, PgsStream.of(320, 180, List.of(LATE_LINE)));
    var cropped = h264Matroska("320x136:duration=16", lateLine);
    var request = request(cropped, burningIn(1).build()).height(136);

    var delivered = deliveredBy(request.build());

    var insideTheFittedBox = Region.builder().x(104).y(108).width(112).height(10).build();
    var whereAStretchedBoxWouldStart = Region.builder().x(84).y(108).width(12).height(10).build();
    assertThat(picturesBrighterThan(BRIGHT, lumaOf(delivered, insideTheFittedBox)))
        .containsExactlyElementsOf(LATE_LINE_PICTURES);
    assertThat(picturesBrighterThan(BRIGHT, lumaOf(delivered, whereAStretchedBoxWouldStart)))
        .isEmpty();
  }

  // BT.2408 places HDR reference white, 203 cd/m², at 58 % of the PQ signal and 75 % of the HLG
  // signal: 573 and 721 of a limited-range 10-bit luma. Subtitle white converted without its
  // transfer would land at the signal's peak, 940.
  @ParameterizedTest(name = "{0}")
  @CsvSource({"PQ, smpte2084, 573", "HLG, arib-std-b67, 721"})
  @DisplayName(
      "Should show subtitle white at the HDR reference white of the output's transfer when a PQ or"
          + " HLG encode burns in the subtitle")
  void shouldShowSubtitleWhiteAtTheHdrReferenceWhiteWhenAPqOrHlgEncodeBurnsInTheSubtitle(
      VideoDynamicRange.CompatibleBase base, String transfer, double referenceWhite)
      throws Exception {
    var source = tenBitMatroska(transfer, earlyLine);
    var request = request(source, hdrEncode(base).build()).mediaSegmentCount(2);

    var luma = lumaOf(deliveredBy(request.build()), INSIDE_THE_BOX);

    assertThat(picturesBrighterThan(BRIGHT_IN_TEN_BITS, luma))
        .containsExactlyElementsOf(EARLY_LINE_PICTURES);
    assertThat(luma.get(48)).isCloseTo(referenceWhite, within(6.0));
  }

  // The overlay mixes the picture's and the subtitle's code values by the subtitle's opacity, so
  // the conversion of the subtitle's colours must leave its opacity as it was.
  @Test
  @DisplayName(
      "Should mix a half-transparent line halfway between the picture and the HDR reference white"
          + " when a PQ encode burns in the subtitle")
  void shouldMixAHalfTransparentLineHalfwayBetweenThePictureAndReferenceWhiteWhenAPqEncodeBurnsIn()
      throws Exception {
    var halfTransparentLine = root.resolve("half-transparent-line.sup");
    var line = boxShownBetweenMillis(1_005, 3_005).transparency(128).build();
    Files.write(halfTransparentLine, PgsStream.of(320, 180, List.of(line)));
    var source = tenBitMatroska("smpte2084", halfTransparentLine);
    var pq = hdrEncode(VideoDynamicRange.CompatibleBase.PQ).build();

    var luma =
        lumaOf(deliveredBy(request(source, pq).mediaSegmentCount(2).build()), INSIDE_THE_BOX);

    var pictureWithoutALine = luma.get(0);
    assertThat(luma.get(48)).isCloseTo((pictureWithoutALine + 573) / 2, within(8.0));
  }

  @Test
  @DisplayName(
      "Should show subtitle white as video white on the tone-mapped picture when an encode of a PQ"
          + " source to SDR burns in the subtitle")
  void shouldShowSubtitleWhiteAsVideoWhiteWhenAnEncodeOfAPqSourceToSdrBurnsInTheSubtitle()
      throws Exception {
    var toneMapped =
        burningIn(1)
            .sourceCodecFamily(Optional.of(CodecFamily.HEVC))
            .sourceDynamicRange(range(VideoDynamicRange.CompatibleBase.PQ))
            .build();
    var request = request(tenBitMatroska("smpte2084", earlyLine), toneMapped).mediaSegmentCount(2);

    var luma = lumaOf(deliveredBy(request.build()), INSIDE_THE_BOX);

    assertThat(picturesBrighterThan(BRIGHT, luma)).containsExactlyElementsOf(EARLY_LINE_PICTURES);
    assertThat(luma.get(48)).isCloseTo(235, within(3.0));
  }

  // The test needs the host's GPU, so it runs only where the worker would send the job to
  // h264_nvenc, which takes the level that the job forces.
  @Test
  @DisplayName(
      "Should show each line on exactly the pictures of its time when h264_nvenc encodes the"
          + " pictures that the CPU filters drew the subtitle on")
  void shouldShowEachLineOnExactlyThePicturesOfItsTimeWhenH264NvencEncodesTheBurnedInPictures()
      throws Exception {
    assumeTrue(
        DetectedCapabilities.realCapabilities()
            .resolveEncoder("h264")
            .filter(backend -> backend.encoder().equals("h264_nvenc"))
            .isPresent(),
        "this host's H.264 encoder is not h264_nvenc");
    var onTheGpu =
        burningIn(Format.PGS.subtitleStream())
            .streamIndex(Format.PGS.videoStream())
            .softwareEncoder(false)
            .build();

    var delivered = deliveredBy(request(pgs, onTheGpu).build());

    assertThat(picturesBrighterThan(BRIGHT, lumaOf(delivered, INSIDE_THE_BOX)))
        .containsExactlyElementsOf(Format.PGS.picturesOfEveryLine());
  }

  // The source's video ends at 4 s, with picture 95, and its audio at 6 s. The held encode repeats
  // that picture up to the advertised end. One line starts on the video's pictures and ends
  // nearest 108/24 s, among the repeated ones, and the other shows only on repeated pictures, from
  // 120/24 s until nearest 132/24 s. The encode reads the video, the audio and the subtitle from an
  // input each.
  @Test
  @DisplayName(
      "Should start and end each line on the repeated pictures of its time when an encode that"
          + " holds its last frame to the advertised end burns in the subtitle")
  void shouldStartAndEndEachLineOnTheRepeatedPicturesOfItsTimeWhenAHeldEncodeBurnsInTheSubtitle()
      throws Exception {
    var linesAroundTheHold = root.resolve("lines-around-the-hold.sup");
    var intoTheHold = boxShownBetweenMillis(3_505, 4_505).build();
    var withinTheHold = boxShownBetweenMillis(5_005, 5_505).build();
    Files.write(linesAroundTheHold, PgsStream.of(320, 180, List.of(intoTheHold, withinTheHold)));
    var source = root.resolve("longer-audio.mkv");
    ffmpeg(
        GREY_PICTURE
            + "320x180:duration=4"
            + TONE
            + "6 -i %s -map 0:v -map 1:a -map 2:s -copyts"
            + H264
            + " -bf 0 -c:a aac -c:s copy %s",
        linesAroundTheHold,
        source);
    var held = burningIn(2).holdsLastFrameToAdvertisedEnd(true).build();
    var paddedAudio =
        AudioDecision.builder()
            .mode(AudioMode.TRANSCODE)
            .codec("aac")
            .channels(1)
            .bitrate(64_000L)
            .padsWithSilenceToAdvertisedEnd(true)
            .build();
    var request =
        request(source, held)
            .transcodeDecision(decision(held, paddedAudio))
            .mediaSegmentCount(3)
            .videoEnd(Optional.of(Duration.ofSeconds(4)))
            .advertisedEnd(Optional.of(Duration.ofSeconds(6)));

    var luma = lumaOf(deliveredBy(request.build()), INSIDE_THE_BOX);

    assertThat(luma).hasSize(6 * FRAME_RATE);
    assertThat(picturesBrighterThan(BRIGHT, luma))
        .containsExactlyElementsOf(
            Stream.concat(picturesFromTo(84, 107).stream(), picturesFromTo(120, 131).stream())
                .toList());
  }

  // The source holds no picture between 47/24 s and 121/24 s, so the frame grid repeats picture 47
  // there. The line starts and ends within the gap.
  @Test
  @DisplayName(
      "Should show a line on the repeated pictures of its time when the source's video has a gap"
          + " that the line starts and ends in")
  void shouldShowALineOnTheRepeatedPicturesOfItsTimeWhenTheSourcesVideoHasAGapAroundTheLine()
      throws Exception {
    var lineInTheGap = root.resolve("line-in-the-gap.sup");
    Files.write(
        lineInTheGap, PgsStream.of(320, 180, List.of(boxShownBetweenMillis(3_005, 4_005).build())));
    var source = root.resolve("gap.mkv");
    ffmpeg(
        GREY_PICTURE
            + "320x180:duration=8"
            + SUBTITLE_AS_STREAM_1
            + " -vf select='not(between(t,2,5))' -fps_mode vfr"
            + H264
            + " -bf 0 -c:s copy %s",
        lineInTheGap,
        source);
    var request = request(source, burningIn(1).build()).mediaSegmentCount(4);

    var luma = lumaOf(deliveredBy(request.build()), INSIDE_THE_BOX);

    assertThat(luma).hasSize(8 * FRAME_RATE);
    assertThat(picturesBrighterThan(BRIGHT, luma))
        .containsExactlyElementsOf(picturesFromTo(72, 95));
  }

  // A line 15 ms after a picture's time lies nearest that picture, and one 26 ms after it lies
  // nearest the next: half a frame is 20.8 ms.
  @Test
  @DisplayName(
      "Should start and end each line on the picture nearest its time when a line's times lie"
          + " between two pictures")
  void shouldStartAndEndEachLineOnThePictureNearestItsTimeWhenItsTimesLieBetweenTwoPictures()
      throws Exception {
    var linesBetweenPictures = root.resolve("lines-between-pictures.sup");
    var nearerThePictureBefore = boxShownBetweenMillis(1_015, 2_015).build();
    var nearerThePictureAfter = boxShownBetweenMillis(11_026, 12_026).build();
    Files.write(
        linesBetweenPictures,
        PgsStream.of(320, 180, List.of(nearerThePictureBefore, nearerThePictureAfter)));
    var source = h264Matroska("320x180:duration=16", linesBetweenPictures);

    var luma = lumaOf(deliveredBy(request(source, burningIn(1).build()).build()), INSIDE_THE_BOX);

    assertThat(picturesBrighterThan(BRIGHT, luma))
        .containsExactlyElementsOf(
            Stream.concat(picturesFromTo(24, 47).stream(), picturesFromTo(265, 288).stream())
                .toList());
  }

  // The repository's profile 5 fixture: 6 s of a 64x64 test pattern at 24 fps, whose reshaped
  // picture stays darker than the bound where the box lies. The job leaves open where the source's
  // RPUs lie, so a second process moves them. The encode reads its video from that process's pipe,
  // the source itself for its times alone, and the subtitle from a third input. Matroska refuses
  // the fixture's dvh1 tag, and every RPU stays in the copied stream. The fixture's video reorders
  // its pictures, by up to three, and the source has no audio.
  @Test
  @DisplayName(
      "Should show the line on exactly the pictures of its time when an encode burns the subtitle"
          + " into a Dolby Vision profile 5 source whose RPUs the worker moves first")
  void shouldShowTheLineOnExactlyThePicturesOfItsTimeWhenAnEncodeBurnsInAProfile5Source()
      throws Exception {
    var fixture = getClass().getResource("/sample-entries/dolby-vision-5-dvh1.mp4");
    assertThat(fixture).isNotNull();
    var line =
        PgsStream.Line.builder()
            .start(EARLY_LINE.start())
            .end(EARLY_LINE.end())
            .x(16)
            .y(4)
            .width(32)
            .height(16)
            .build();
    var subtitle = root.resolve("line-on-a-64x64-canvas.sup");
    Files.write(subtitle, PgsStream.of(64, 64, List.of(line)));
    var source = root.resolve("profile-5.mkv");
    ffmpeg(
        "-i %s -i %s -map 0:v -map 1:s -copyts -c copy -tag:v HEVC %s",
        Path.of(fixture.toURI()), subtitle, source);
    var profile5 =
        new VideoDynamicRange(
            VideoDynamicRange.CompatibleBase.NONE,
            VideoDynamicRange.Presence.ABSENT,
            new VideoDynamicRange.DolbyVision.Present(
                Optional.empty(),
                VideoDynamicRange.Presence.PRESENT,
                VideoDynamicRange.DolbyVisionRpuPlacement.UNSPECIFIED));
    var reshaped =
        hdrEncode(VideoDynamicRange.CompatibleBase.PQ)
            .sourcePacketsCarryPresentationTimes(true)
            .sourceDynamicRange(profile5)
            .level(PROFILE_5_HEVC_LEVEL)
            .codecString(PROFILE_5_HEVC_CODEC_STRING)
            .build();
    var request = request(source, reshaped).width(64).height(64).mediaSegmentCount(3);

    var insideTheBox = Region.builder().x(20).y(8).width(24).height(8).build();
    var luma = lumaOf(deliveredBy(request.build()), insideTheBox);

    assertThat(picturesBrighterThan(BRIGHT_IN_TEN_BITS, luma))
        .containsExactlyElementsOf(EARLY_LINE_PICTURES);
  }

  /** A rectangle of the delivered picture, in pixels from its top left corner. */
  @Builder
  private record Region(int x, int y, int width, int height) {

    String cropFilter() {
      return "crop=" + width + ":" + height + ":" + x + ":" + y;
    }
  }

  // A line of the lines' box on the 320x180 canvas, opaque unless the caller makes it otherwise.
  private static PgsStream.Line.LineBuilder boxShownBetweenMillis(long start, long end) {
    return PgsStream.Line.builder()
        .start(Duration.ofMillis(start))
        .end(Duration.ofMillis(end))
        .x(80)
        .y(140)
        .width(160)
        .height(20);
  }

  private static List<Integer> picturesFromTo(int first, int last) {
    return IntStream.rangeClosed(first, last).boxed().toList();
  }

  // The delivered pictures, counted from the attempt's first as 0, whose region is brighter.
  private static List<Integer> picturesBrighterThan(double bound, List<Double> luma) {
    return IntStream.range(0, luma.size())
        .filter(picture -> luma.get(picture) > bound)
        .boxed()
        .toList();
  }

  // The average luma of the region in each picture of the delivered stream, in the stream's bit
  // depth and in presentation order. The metadata key is FFmpeg's literal signalstats key.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static List<Double> lumaOf(byte[] delivered, Region region) throws Exception {
    var media = Files.createTempFile(root, "delivered", ".mp4");
    Files.write(media, delivered);
    var filters =
        region.cropFilter() + ",signalstats,metadata=mode=print:key=lavfi.signalstats.YAVG:file=-";
    return ffmpeg("-i %s -vf " + filters + " -f null -", media)
        .lines()
        .filter(line -> line.startsWith("lavfi.signalstats.YAVG="))
        .map(line -> Double.parseDouble(line.substring(line.indexOf('=') + 1)))
        .toList();
  }

  // The bytes of the variant's segments that the producer delivered, after it accepted the
  // attempt's output against the job. The sink names an audio rendition's segments by the
  // rendition's stream and a slash.
  private static byte[] deliveredBy(TranscodeRequest request) {
    var sink = new RecordingSegmentSink();
    var producer = engine().startProducer(request, sink, SegmentMemoryBudget.forSlots(1));
    try {
      assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    } finally {
      producer.stop();
    }

    var variant = new ByteArrayOutputStream();
    sink.acceptedPaths().stream()
        .filter(path -> !path.contains("/"))
        .map(sink::contentOf)
        .forEach(variant::writeBytes);
    return variant.toByteArray();
  }

  private static FfmpegTranscodeEngine engine() {
    return FfmpegTranscodeEngine.builder()
        .commandBuilder(new FfmpegCommandBuilder("ffmpeg", FRAGMENTATION_TARGET))
        .capabilityService(DetectedCapabilities.realCapabilities())
        .launcher(new ProcessBuilderLauncher())
        .encoderStallTimeout(FfmpegTranscodeEngine.DEFAULT_ENCODER_STALL_TIMEOUT)
        .build();
  }

  private static TranscodeRequest.TranscodeRequestBuilder requestOf(Format format) {
    var encode = burningIn(format.subtitleStream()).streamIndex(format.videoStream()).build();
    return request(format.source(), encode)
        .transcodeDecision(decision(encode, format.audio()))
        .mediaSegmentCount(format.segmentCount());
  }

  private static TranscodeRequest.TranscodeRequestBuilder request(
      Path source, VideoDecision.Encode encode) {
    var noAudio = AudioDecision.builder().mode(AudioMode.NONE).build();
    return TranscodeRequest.builder()
        .sessionId(UUID.randomUUID())
        .attemptId(UUID.randomUUID())
        .sourcePath(source)
        .targetSegmentDuration(PERIOD_SECONDS)
        .outputFrameRate(Optional.of(new OutputFrameRate(FRAME_RATE, 1)))
        .transcodeDecision(decision(encode, noAudio))
        .encoderPreset(EncoderPreset.SUPERFAST)
        .width(320)
        .height(180)
        .bitrate(400_000L)
        .mediaSegmentCount(SOURCE_SECONDS / PERIOD_SECONDS);
  }

  private static TranscodeDecision decision(VideoDecision.Encode encode, AudioDecision audio) {
    var mode = TranscodeMode.VIDEO_TRANSCODE;
    if (audio.mode() == AudioMode.TRANSCODE) {
      mode = TranscodeMode.FULL_TRANSCODE;
    }

    var codecFamily =
        switch (encode.codecProfile()) {
          case H264_HIGH -> "h264";
          case HEVC_MAIN, HEVC_MAIN_10 -> "hevc";
          case AV1_MAIN -> "av1";
        };
    return TranscodeDecision.builder()
        .transcodeMode(mode)
        .videoCodecFamily(codecFamily)
        .videoDecision(encode)
        .audioDecision(audio)
        .subtitleDecision(SubtitleDecisions.EXCLUDED)
        .build();
  }

  // The level and codec string are those of libx264 at the sources' size and rate.
  private static VideoDecision.Encode.EncodeBuilder burningIn(int subtitleStream) {
    return VideoDecisionFixtures.encodeBuilder()
        .level(H264_LEVEL)
        .codecString(H264_CODEC_STRING)
        .softwareEncoder(true)
        .burnedInSubtitle(Optional.of(new BurnedInSubtitle(subtitleStream)));
  }

  // The software HEVC Main 10 encode of a PQ or HLG source to its own range, which burns in
  // subtitle stream 1. A PQ encode carries static HDR metadata: a P3 D65 display of 1000 cd/m².
  private static VideoDecision.Encode.EncodeBuilder hdrEncode(
      VideoDynamicRange.CompatibleBase base) {
    var display =
        PlannedCopyOutput.MasteringDisplay.builder()
            .red(new PlannedCopyOutput.Chromaticity(34000, 16000))
            .green(new PlannedCopyOutput.Chromaticity(13250, 34500))
            .blue(new PlannedCopyOutput.Chromaticity(7500, 3000))
            .whitePoint(new PlannedCopyOutput.Chromaticity(15635, 16450))
            .maxLuminance(10_000_000)
            .minLuminance(1)
            .build();
    Optional<StaticHdrMetadata> metadata = Optional.empty();
    if (base == VideoDynamicRange.CompatibleBase.PQ) {
      metadata =
          Optional.of(
              new StaticHdrMetadata(display, new PlannedCopyOutput.ContentLightLevel(0, 0)));
    }

    return VideoDecision.Encode.builder()
        .sourceCodecFamily(Optional.of(CodecFamily.HEVC))
        .sourceDynamicRange(range(base))
        .outputDynamicRange(range(base))
        .codecProfile(VideoCodecProfile.HEVC_MAIN_10)
        .tier(Optional.of(VideoCodecTier.MAIN))
        .level(HEVC_LEVEL)
        .codecString(HEVC_MAIN_10_CODEC_STRING)
        .softwareEncoder(true)
        .outputPictureFormat(new PictureFormat(10, ChromaSubsampling.CHROMA_420))
        .staticHdrMetadata(metadata)
        .burnedInSubtitle(Optional.of(new BurnedInSubtitle(1)));
  }

  private static VideoDynamicRange range(VideoDynamicRange.CompatibleBase base) {
    return new VideoDynamicRange(
        base, VideoDynamicRange.Presence.ABSENT, new VideoDynamicRange.DolbyVision.Absent());
  }

  // A Matroska file of an H.264 grey picture of the size and length as stream 0 and the subtitle
  // file's stream as stream 1, each with its own timestamps.
  private static Path h264Matroska(String sizeAndLength, Path subtitle) throws Exception {
    var written = Files.createTempFile(root, "h264", ".mkv");
    ffmpeg(
        GREY_PICTURE + sizeAndLength + SUBTITLE_AS_STREAM_1 + H264 + " -bf 0 -c:s copy %s",
        subtitle,
        written);
    return written;
  }

  // A 4 s Matroska file of a 10-bit BT.2020 HEVC grey picture in the transfer as stream 0 and the
  // subtitle file's stream as stream 1.
  private static Path tenBitMatroska(String transfer, Path subtitle) throws Exception {
    var written = Files.createTempFile(root, transfer, ".mkv");
    var hevc =
        " -c:v libx265 -preset ultrafast -pix_fmt yuv420p10le -x265-params"
            + " keyint=48:min-keyint=48:scenecut=0:bframes=0:log-level=error:colorprim=bt2020"
            + ":colormatrix=bt2020nc:transfer="
            + transfer;
    ffmpeg(
        GREY_PICTURE + "320x180:duration=4" + SUBTITLE_AS_STREAM_1 + hevc + " -c:s copy %s",
        subtitle,
        written);
    return written;
  }

  // The presentation time of each packet of the stream, in the order the file holds them.
  private static List<Long> presentationTimesOfThePackets(Path source, int stream)
      throws IOException, InterruptedException {
    return ffmpeg("-i %s -map 0:" + stream + " -c copy -f framecrc -", source)
        .lines()
        .filter(line -> line.startsWith("0,"))
        .map(line -> Long.parseLong(line.split(",")[2].strip()))
        .toList();
  }

  // The most by which the audio that the file holds before a subtitle packet runs past that
  // packet's time, in seconds, as FFmpeg reads the transport stream's packets.
  private static double secondsOfLaterAudioBeforeASubtitlePacket(Path source)
      throws IOException, InterruptedException {
    var packets =
        printedBy(
            List.of(
                "ffprobe",
                "-v",
                "error",
                "-show_entries",
                "packet=stream_index,pts_time",
                "-of",
                "csv=p=0",
                source.toString()));
    var audioStream = "1";
    var audioSoFar = Double.NEGATIVE_INFINITY;
    var most = Double.NEGATIVE_INFINITY;
    for (var packet : packets.lines().map(line -> line.split(",")).toList()) {
      var time = Double.parseDouble(packet[1]);
      if (packet[0].equals(audioStream)) {
        audioSoFar = Math.max(audioSoFar, time);
      }

      if (packet[0].equals(String.valueOf(Format.DVB.subtitleStream()))) {
        most = Math.max(most, audioSoFar - time);
      }
    }

    return most;
  }

  // Runs FFmpeg to its end with the words of the arguments, each %s of which stands for the next
  // file, and returns what it printed.
  private static String ffmpeg(String arguments, Path... files)
      throws IOException, InterruptedException {
    var command = new ArrayList<>(List.of("ffmpeg", "-hide_banner", "-loglevel", "error", "-y"));
    var file = List.of(files).iterator();
    for (var word : arguments.split(" ")) {
      if (word.equals("%s")) {
        command.add(file.next().toString());
        continue;
      }

      command.add(word);
    }

    return printedBy(command);
  }

  // A file takes the output, so that a process that hangs blocks no read and is stopped at the
  // limit.
  private static String printedBy(List<String> command) throws IOException, InterruptedException {
    var printed = Files.createTempFile(root, "printed", ".log");
    var process =
        new ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(printed.toFile())
            .start();
    try {
      assertThat(process.waitFor(OUTCOME_LIMIT.toSeconds(), TimeUnit.SECONDS))
          .as("%s ended within the limit", command)
          .isTrue();
      var output = Files.readString(printed);
      assertThat(process.exitValue()).as("%s: %s", command, output).isZero();
      return output;
    } finally {
      process.destroyForcibly();
    }
  }
}
