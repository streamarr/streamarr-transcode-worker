package com.streamarr.transcode.engine;

import static com.streamarr.transcode.engine.ImageSubtitleFormat.DVB;
import static com.streamarr.transcode.engine.ImageSubtitleFormat.PGS;
import static com.streamarr.transcode.engine.ImageSubtitleFormat.VOBSUB;
import static com.streamarr.transcode.fixtures.FfmpegMuxerHelpFixtures.FRAGMENTED_MP4_MUXER_HELP;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.fixtures.SubtitleBurnInTestFrames;
import com.streamarr.transcode.fixtures.SubtitleBurnInTestFrames.Picture;
import java.io.IOException;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Detects the image subtitle formats that a worker burns in (ADR 0097) with an FFmpeg whose decoder
 * list and burn-in tests each test scripts. A burn-in test draws a white canvas on a black picture
 * of one kind and writes the frame; {@link SubtitleBurnInTestFrames} writes such frames.
 */
@Tag("UnitTest")
@DisplayName("Transcode Capability Service Subtitle Burn-In Tests")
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
  private static final int FAILED_EXIT_CODE = 187;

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
  @DisplayName("Should list only the formats whose decoder FFmpeg lists")
  void shouldListOnlyTheFormatsWhoseDecoderFfmpegLists(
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

  // A decoder of another kind with a subtitle decoder's name burns in nothing.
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
            picture -> writing(SubtitleBurnInTestFrames.fittedWithWhite(picture, 940))),
        failed(
            "the HLG test draws white at the transfer's peak",
            Picture.HLG,
            picture -> writing(SubtitleBurnInTestFrames.fittedWithWhite(picture, 940))),
        failed(
            "the 8-bit test stretches the canvas over the picture",
            Picture.SDR_8_BIT,
            picture -> writing(SubtitleBurnInTestFrames.stretched(picture))),
        failed(
            "the 10-bit test draws no canvas",
            Picture.SDR_10_BIT,
            picture -> writing(SubtitleBurnInTestFrames.withoutACanvas(picture))),
        failed(
            "the 10-bit test writes an 8-bit frame",
            Picture.SDR_10_BIT,
            _ -> writing(SubtitleBurnInTestFrames.fitted(Picture.SDR_8_BIT))),
        failed(
            "the 8-bit test writes half a frame",
            Picture.SDR_8_BIT,
            picture -> writing(halfOf(SubtitleBurnInTestFrames.fitted(picture)))),
        failed("the 8-bit test writes nothing", Picture.SDR_8_BIT, _ -> writing(new byte[0])),
        failed(
            "the HLG test exits with an error",
            Picture.HLG,
            picture -> new FakeProcess(SubtitleBurnInTestFrames.fitted(picture), FAILED_EXIT_CODE)),
        failed("the PQ test still runs at its deadline", Picture.PQ, _ -> new HungBurnInTest()));
  }

  @Test
  @DisplayName("Should stop a burn-in test that still runs at its deadline")
  void shouldStopABurnInTestThatStillRunsAtItsDeadline() {
    var hung = new HungBurnInTest();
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
  @DisplayName("Should list no format when FFmpeg cannot list its decoders")
  void shouldListNoFormatWhenFfmpegCannotListItsDecoders() {
    var service =
        new TranscodeCapabilityService(
            "ffmpeg",
            command -> {
              if (command.command().contains("-decoders")) {
                return new FakeProcess(EVERY_DECODER, FAILED_EXIT_CODE);
              }

              return resolve(command, EVERY_DECODER, BurnInTest::faithful);
            });

    service.detectCapabilities();

    assertThat(service.burnInSubtitleFormats()).isEmpty();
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
      return writing(SubtitleBurnInTestFrames.fitted(picture));
    }
  }

  // A burn-in test that writes nothing and never exits until it is killed.
  private static final class HungBurnInTest extends FakeProcess {

    private boolean alive = true;

    private HungBurnInTest() {
      super("", 0);
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) {
      return !alive;
    }

    @Override
    public boolean isAlive() {
      return alive;
    }

    @Override
    public void destroy() {
      alive = false;
    }
  }
}
