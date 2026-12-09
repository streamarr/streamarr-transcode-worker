package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.captionTrack;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.limits;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.ProcessBuilderLauncher;
import com.streamarr.transcode.fixtures.CaptionedVideo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

// Every media file is synthesized here with the FFmpeg and ffprobe on PATH.
@Tag("SmokeTest")
@DisplayName("Caption Extraction Smoke Tests")
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class CaptionExtractionSmokeTest {

  private static final int VIDEO = 0;

  // A caption's first character shows four frames, 0.133 s, after its roll-up command. FFmpeg's
  // decoder writes four leading spaces of a row as hard spaces, delivered as U+00A0.
  private static final String DELIVERED_CAPTIONS =
      """
      WEBVTT

      00:01.133 --> 00:02.000
      HELLO

      00:02.000 --> 00:03.000
      \u00A0\u00A0\u00A0\u00A0HELLO
      WORLD

      00:03.000 --> 00:04.000
      WORLD
      """;

  @TempDir static Path root;
  private static Path startingAtZero;
  private static Path farFromZero;

  @BeforeAll
  static void synthesizeMedia() throws Exception {
    startingAtZero = CaptionedVideo.write(root.resolve("zero.ts"), 0);
    farFromZero = CaptionedVideo.write(root.resolve("far.ts"), 3600);
  }

  @Test
  @DisplayName("Should deliver the captions on media time when the file starts at zero")
  void shouldDeliverTheCaptionsOnMediaTimeWhenTheFileStartsAtZero() throws Exception {
    var track = extractedTrack(startingAtZero);

    assertThat(track.webVttDocument()).isEqualTo(DELIVERED_CAPTIONS);
    assertThat(track.cueCount()).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "Should deliver the captions on media time when the file starts 3600 s into its clock")
  void shouldDeliverTheCaptionsOnMediaTimeWhenTheFileStarts3600SecondsIntoItsClock()
      throws Exception {
    var track = extractedTrack(farFromZero);

    assertThat(track.webVttDocument()).isEqualTo(DELIVERED_CAPTIONS);
    assertThat(track.cueCount()).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "Should start each roll-up cue at its first character when every frame carries caption data")
  void shouldStartEachRollUpCueAtItsFirstCharacterWhenEveryFrameCarriesCaptionData()
      throws Exception {
    var media = CaptionedVideo.writeWithCaptionDataOnEveryFrame(root.resolve("every-frame.ts"));

    var track = extractedTrack(media);

    assertThat(track.webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            00:01.133 --> 00:02.000
            HELLO

            00:03.133 --> 00:04.000
            WORLD
            """);
  }

  @Test
  @DisplayName(
      "Should read the captions when the file's name holds characters that a filter graph escapes")
  void shouldReadTheCaptionsWhenTheFilesNameHoldsCharactersThatAFilterGraphEscapes()
      throws Exception {
    var named = root.resolve(" it's [a], b; c:d=e\\f %g ~é ");
    Files.copy(startingAtZero, named);

    var track = extractedTrack(named);

    assertThat(track.webVttDocument()).isEqualTo(DELIVERED_CAPTIONS);
  }

  @Test
  @DisplayName("Should report no cue when the video stream carries no caption data")
  void shouldReportNoCueWhenTheVideoStreamCarriesNoCaptionData() throws Exception {
    var uncaptioned = root.resolve("uncaptioned.ts");
    ffmpeg(
        List.of(
            "-f",
            "lavfi",
            "-i",
            "testsrc=size=64x36:rate=30:duration=2",
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            uncaptioned.toString()));

    var track = extractedTrack(uncaptioned);

    assertThat(track.webVttDocument()).isEqualTo("WEBVTT\n");
    assertThat(track.cueCount()).isZero();
  }

  private static ExtractedSubtitleTrack extractedTrack(Path media) throws Exception {
    var request =
        SubtitleExtractionRequest.builder()
            .attemptId(UUID.randomUUID())
            .mediaFile(Optional.of(media))
            .tracks(List.of(captionTrack(VIDEO).build()))
            .limits(limits().build())
            .build();
    var result =
        SubtitleExtractor.builder()
            .launcher(new ProcessBuilderLauncher())
            .ffmpegPath("ffmpeg")
            .ffprobePath("ffprobe")
            .build()
            .extract(request)
            .tracks()
            .getFirst();
    assertThat(result).isInstanceOf(ExtractedSubtitleTrack.class);
    return (ExtractedSubtitleTrack) result;
  }

  private static void ffmpeg(List<String> arguments) throws Exception {
    var command = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-y", "-v", "error"));
    command.addAll(arguments);
    var process =
        new ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    assertThat(process.waitFor(1, TimeUnit.MINUTES)).as("FFmpeg exits").isTrue();
    assertThat(process.exitValue()).isZero();
  }
}
