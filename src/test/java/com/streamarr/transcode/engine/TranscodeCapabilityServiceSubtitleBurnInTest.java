package com.streamarr.transcode.engine;

import static com.streamarr.transcode.engine.ImageSubtitleFormat.DVB;
import static com.streamarr.transcode.engine.ImageSubtitleFormat.PGS;
import static com.streamarr.transcode.engine.ImageSubtitleFormat.VOBSUB;
import static com.streamarr.transcode.fixtures.FfmpegMuxerHelpFixtures.FRAGMENTED_MP4_MUXER_HELP;
import static com.streamarr.transcode.fixtures.SubtitleBurnInTestFrames.burnedIn;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.fixtures.SubtitleBurnInTestFrames;
import com.streamarr.transcode.fixtures.SubtitleBurnInTestFrames.Frame;
import com.streamarr.transcode.fixtures.SubtitleBurnInTestFrames.Picture;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Transcode Capability Service Subtitle Burn-In Tests")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class TranscodeCapabilityServiceSubtitleBurnInTest {

  private static final String EVERY_DECODER =
      """
      Decoders:
       V..... = Video
       S..... = Subtitle
       ------
       V....D h264                 H.264 / AVC / MPEG-4 AVC / MPEG-4 part 10
       S..... dvbsub               DVB subtitles (codec dvb_subtitle)
       S..... dvdsub               DVD subtitles (codec dvd_subtitle)
       S..... pgssub               HDMV Presentation Graphic Stream subtitles (codec hdmv_pgs_subtitle)
       S..... subrip               SubRip subtitle
      """;
  private static final byte[] EVERY_DECODER_BYTES = EVERY_DECODER.getBytes(StandardCharsets.UTF_8);
  private static final int FAILED_EXIT_CODE = 187;
  // A burn-in test and the decoder list may each run for ten seconds.
  private static final Duration A_SECOND_TO_SPARE = Duration.ofSeconds(9);
  private static final Duration A_SECOND_TOO_LONG = Duration.ofSeconds(11);

  @Test
  @DisplayName(
      "Should list PGS, VobSub and DVB when FFmpeg lists their decoders and draws the test canvas"
          + " fitted on every kind of picture")
  void shouldListPgsVobSubAndDvbWhenFfmpegListsTheirDecodersAndDrawsTheTestCanvasFitted() {
    var service = serviceWhoseBurnInTestsRun(EVERY_DECODER, BurnInTest::faithful);

    service.detectCapabilities();

    assertThat(service.burnInSubtitleFormats()).containsExactlyInAnyOrder(PGS, VOBSUB, DVB);
  }

  @ParameterizedTest(name = "without {0}")
  @MethodSource("missingDecoders")
  @DisplayName("Should list only the other formats when FFmpeg lists no decoder for one format")
  void shouldListOnlyTheOtherFormatsWhenFfmpegListsNoDecoderForOneFormat(
      String missingDecoder, Set<ImageSubtitleFormat> listed) {
    var service = serviceWhoseBurnInTestsRun(decodersWithout(missingDecoder), BurnInTest::faithful);

    service.detectCapabilities();

    assertThat(service.burnInSubtitleFormats()).isEqualTo(listed);
  }

  static Stream<Arguments> missingDecoders() {
    return Stream.of(
        Arguments.of("pgssub", Set.of(VOBSUB, DVB)),
        Arguments.of("dvdsub", Set.of(PGS, DVB)),
        Arguments.of("dvbsub", Set.of(PGS, VOBSUB)));
  }

  @Test
  @DisplayName("Should not list a format when the decoder of its name is not a subtitle decoder")
  void shouldNotListAFormatWhenTheDecoderOfItsNameIsNotASubtitleDecoder() {
    var decoders = EVERY_DECODER.replace(" S..... pgssub", " V....D pgssub");
    var service = serviceWhoseBurnInTestsRun(decoders, BurnInTest::faithful);

    service.detectCapabilities();

    assertThat(service.burnInSubtitleFormats()).containsExactlyInAnyOrder(VOBSUB, DVB);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failedBurnInTests")
  @DisplayName(
      "Should list no format when the burn-in test of one kind of picture fails or draws another"
          + " frame")
  void shouldListNoFormatWhenTheBurnInTestOfOneKindOfPictureFailsOrDrawsAnotherFrame(
      String failure, Picture failedPicture, Function<Picture, Process> failed) {
    var service =
        serviceWhoseBurnInTestsRun(
            EVERY_DECODER,
            test -> {
              if (test.picture() == failedPicture) {
                return failed.apply(failedPicture);
              }

              return test.faithful();
            });

    service.detectCapabilities();

    assertThat(service.burnInSubtitleFormats()).isEmpty();
  }

  static Stream<Arguments> failedBurnInTests() {
    return Stream.of(
        failed(
            "the PQ test draws white at the transfer's peak",
            Picture.PQ,
            picture -> writing(burnedIn(picture).white(940))),
        failed(
            "the HLG test draws white at the transfer's peak",
            Picture.HLG,
            picture -> writing(burnedIn(picture).white(940))),
        failed(
            "the 8-bit test stretches the canvas over the picture",
            Picture.SDR_8_BIT,
            picture -> writing(burnedIn(picture).left(0).right(64))),
        failed(
            "the 8-bit test draws the canvas a sample to the right",
            Picture.SDR_8_BIT,
            picture -> writing(burnedIn(picture).left(9).right(57))),
        failed(
            "the 10-bit test draws a canvas two samples wide",
            Picture.SDR_10_BIT,
            picture -> writing(burnedIn(picture).left(31).right(33))),
        failed(
            "the 10-bit test draws no canvas",
            Picture.SDR_10_BIT,
            picture -> writing(burnedIn(picture).left(0).right(0))),
        failed(
            "the PQ test draws the canvas's transparent half too",
            Picture.PQ,
            picture -> writing(burnedIn(picture).top(0))),
        failed(
            "the HLG test shifts the picture's blue difference",
            Picture.HLG,
            picture -> writing(burnedIn(picture).blueDifference(0))),
        failed(
            "the PQ test shifts the picture's red difference",
            Picture.PQ,
            picture -> writing(burnedIn(picture).redDifference(0))),
        failed(
            "the 10-bit test writes an 8-bit frame",
            Picture.SDR_10_BIT,
            _ -> writing(burnedIn(Picture.SDR_8_BIT))),
        failed(
            "the 8-bit test writes half a frame",
            Picture.SDR_8_BIT,
            picture -> writing(halfOf(burnedIn(picture).build().bytes()))),
        failed("the 8-bit test writes nothing", Picture.SDR_8_BIT, _ -> writing(new byte[0])),
        failed(
            "the HLG test exits with an error",
            Picture.HLG,
            picture -> new FakeProcess(burnedIn(picture).build().bytes(), FAILED_EXIT_CODE)),
        failed(
            "the PQ test draws its frame a second after its deadline",
            Picture.PQ,
            picture -> new LongFfmpegRun(burnedIn(picture).build().bytes(), A_SECOND_TOO_LONG)));
  }

  @Test
  @DisplayName(
      "Should list PGS, VobSub and DVB when every burn-in test draws its frame a second before its"
          + " deadline")
  void shouldListPgsVobSubAndDvbWhenEveryBurnInTestDrawsItsFrameASecondBeforeItsDeadline() {
    var service =
        serviceWhoseBurnInTestsRun(
            EVERY_DECODER,
            test -> new LongFfmpegRun(burnedIn(test.picture()).build().bytes(), A_SECOND_TO_SPARE));

    service.detectCapabilities();

    assertThat(service.burnInSubtitleFormats()).containsExactlyInAnyOrder(PGS, VOBSUB, DVB);
  }

  @Test
  @DisplayName(
      "Should stop the burn-in test and list no format when the test still runs at its deadline")
  void shouldStopTheBurnInTestAndListNoFormatWhenTheTestStillRunsAtItsDeadline() {
    var hung = HungFfmpegRun.thatNeverExits();
    var service =
        serviceWhoseBurnInTestsRun(
            EVERY_DECODER,
            test -> {
              if (test.picture() == Picture.SDR_8_BIT) {
                return hung;
              }

              return test.faithful();
            });

    service.detectCapabilities();

    assertThat(service.burnInSubtitleFormats()).isEmpty();
    assertThat(hung.isAlive()).isFalse();
  }

  @Test
  @DisplayName("Should list no format when a burn-in test cannot start")
  void shouldListNoFormatWhenABurnInTestCannotStart() {
    var service =
        new TranscodeCapabilityService(
            "ffmpeg",
            command -> {
              if (BurnInTest.of(command).isPresent()) {
                throw new IOException("Cannot run program");
              }

              return resolve(command, EVERY_DECODER, BurnInTest::faithful);
            });

    service.detectCapabilities();

    assertThat(service.burnInSubtitleFormats()).isEmpty();
  }

  @Test
  @DisplayName("Should list no format when FFmpeg's decoder list exits with an error")
  void shouldListNoFormatWhenFfmpegsDecoderListExitsWithAnError() {
    var service = serviceWhoseDecoderListIs(() -> new FakeProcess(EVERY_DECODER, FAILED_EXIT_CODE));

    service.detectCapabilities();

    assertThat(service.burnInSubtitleFormats()).isEmpty();
  }

  @Test
  @DisplayName("Should list no format when FFmpeg's decoder list cannot start")
  void shouldListNoFormatWhenFfmpegsDecoderListCannotStart() {
    var service =
        serviceWhoseDecoderListIs(
            () -> {
              throw new IOException("Cannot run program");
            });

    service.detectCapabilities();

    assertThat(service.burnInSubtitleFormats()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should list PGS, VobSub and DVB when FFmpeg's decoder list ends a second before its"
          + " deadline")
  void shouldListPgsVobSubAndDvbWhenFfmpegsDecoderListEndsASecondBeforeItsDeadline() {
    var service =
        serviceWhoseDecoderListIs(() -> new LongFfmpegRun(EVERY_DECODER_BYTES, A_SECOND_TO_SPARE));

    service.detectCapabilities();

    assertThat(service.burnInSubtitleFormats()).containsExactlyInAnyOrder(PGS, VOBSUB, DVB);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("decoderListsThatOutlastTheirDeadline")
  @DisplayName(
      "Should list no format, stop FFmpeg and keep its encoders when FFmpeg's decoder list outlasts"
          + " its deadline")
  void shouldListNoFormatStopFfmpegAndKeepItsEncodersWhenFfmpegsDecoderListOutlastsItsDeadline(
      String listing, Process decoderList) {
    var service = serviceWhoseDecoderListIs(() -> decoderList);

    service.detectCapabilities();

    assertThat(service.burnInSubtitleFormats()).isEmpty();
    assertThat(decoderList.isAlive()).isFalse();
    assertThat(service.softwareEncoders())
        .extracting(encoder -> encoder.backend().encoder())
        .containsExactlyInAnyOrder("libx264", "libx265", "libsvtav1");
  }

  static Stream<Arguments> decoderListsThatOutlastTheirDeadline() {
    return Stream.of(
        Arguments.of("a list that keeps its output open", HungFfmpegRun.thatNeverExits()),
        Arguments.of(
            "a list that never exits and whose output cannot be read",
            HungFfmpegRun.whoseOutputCannotBeRead()),
        Arguments.of(
            "a list that ends a second after its deadline",
            new LongFfmpegRun(EVERY_DECODER_BYTES, A_SECOND_TOO_LONG)));
  }

  @Test
  @DisplayName(
      "Should list no format and keep its encoders when FFmpeg's decoder list ends and its output"
          + " cannot be read")
  void shouldListNoFormatAndKeepItsEncodersWhenFfmpegsDecoderListEndsAndItsOutputCannotBeRead() {
    var service = serviceWhoseDecoderListIs(UnreadableFfmpegRun::new);

    service.detectCapabilities();

    assertThat(service.burnInSubtitleFormats()).isEmpty();
    assertThat(service.softwareEncoders())
        .extracting(encoder -> encoder.backend().encoder())
        .containsExactlyInAnyOrder("libx264", "libx265", "libsvtav1");
  }

  @Test
  @DisplayName(
      "Should list no format, stop FFmpeg and restore the interrupt when detection is interrupted"
          + " during FFmpeg's decoder list")
  void shouldListNoFormatStopFfmpegAndRestoreTheInterruptWhenInterruptedDuringTheDecoderList() {
    var decoderList = HungFfmpegRun.whoseWaitIsInterrupted();
    var service = serviceWhoseDecoderListIs(() -> decoderList);

    try {
      service.detectCapabilities();

      assertThat(service.burnInSubtitleFormats()).isEmpty();
      assertThat(decoderList.isAlive()).isFalse();
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  @DisplayName("Should list no format when FFmpeg is not available")
  void shouldListNoFormatWhenFfmpegIsNotAvailable() {
    var service =
        new TranscodeCapabilityService(
            "ffmpeg",
            command -> {
              if (command.command().contains("-version")) {
                return new FakeProcess("", FAILED_EXIT_CODE);
              }

              return resolve(command, EVERY_DECODER, BurnInTest::faithful);
            });

    service.detectCapabilities();

    assertThat(service.isFfmpegAvailable()).isFalse();
    assertThat(service.burnInSubtitleFormats()).isEmpty();
  }

  private static Arguments failed(
      String failure, Picture picture, Function<Picture, Process> process) {
    return Arguments.of(failure, picture, process);
  }

  private static Process writing(Frame.FrameBuilder frame) {
    return writing(frame.build().bytes());
  }

  private static Process writing(byte[] frame) {
    return new FakeProcess(frame, 0);
  }

  private static byte[] halfOf(byte[] frame) {
    return Arrays.copyOf(frame, frame.length / 2);
  }

  private static String decodersWithout(String decoder) {
    var listing =
        EVERY_DECODER.lines().filter(line -> !line.contains(" " + decoder + " ")).toList();
    assertThat(listing).hasSize((int) EVERY_DECODER.lines().count() - 1);
    return String.join("\n", listing);
  }

  private static TranscodeCapabilityService serviceWhoseDecoderListIs(DecoderList decoderList) {
    return new TranscodeCapabilityService(
        "ffmpeg",
        command -> {
          if (command.command().contains("-decoders")) {
            return decoderList.start();
          }

          return resolve(command, EVERY_DECODER, BurnInTest::faithful);
        });
  }

  @FunctionalInterface
  private interface DecoderList {
    Process start() throws IOException;
  }

  private static TranscodeCapabilityService serviceWhoseBurnInTestsRun(
      String decoders, Function<BurnInTest, Process> burnInTests) {
    return new TranscodeCapabilityService(
        "ffmpeg", command -> resolve(command, decoders, burnInTests));
  }

  // An FFmpeg with the required muxer options, the decoders, and no hardware encoder, whose 8-bit
  // test encodes pass.
  private static Process resolve(
      ProcessBuilder command, String decoders, Function<BurnInTest, Process> burnInTests) {
    var arguments = command.command();
    if (arguments.contains("muxer=mp4")) {
      return new FakeProcess(FRAGMENTED_MP4_MUXER_HELP, 0);
    }

    if (arguments.contains("-decoders")) {
      return new FakeProcess(decoders, 0);
    }

    return BurnInTest.of(command).map(burnInTests).orElseGet(() -> new FakeProcess("", 0));
  }

  // A burn-in test, recognized by the picture that its filter graph draws on.
  record BurnInTest(Picture picture) {

    private static Optional<BurnInTest> of(ProcessBuilder command) {
      return SubtitleBurnInTestFrames.pictureOf(List.copyOf(command.command()))
          .map(BurnInTest::new);
    }

    private Process faithful() {
      return writing(burnedIn(picture));
    }
  }
}
