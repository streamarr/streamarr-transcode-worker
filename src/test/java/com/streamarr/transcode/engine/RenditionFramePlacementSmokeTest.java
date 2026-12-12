package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Real FFmpeg runs the filter that places an encoded rendition's decoded frames on its track's
 * frames. Each test gives the filter one decoded frame of 1,024 samples at 48 kHz. The track's
 * ticks last 1 ms, and its first frame starts at zero, so its frames end at each multiple of 1,024
 * samples. A bound lasts a tick and a sample, which comes to 49 samples.
 */
@Tag("SmokeTest")
@DisplayName("Rendition Frame Placement Smoke Tests")
class RenditionFramePlacementSmokeTest {

  private static final int FRAME_SAMPLES = 1_024;
  private static final StreamTime TRACK_START = new StreamTime(0, 1, 1000);

  @TempDir Path root;

  // A frame at sample 7,119 ends at sample 8,143, 49 samples before the track's frame boundary at
  // 8,192. FFmpeg computes the frame's end from the frame's time in seconds. FFmpeg's arithmetic
  // then gives the distance as 49.00000000000091 samples.
  @ParameterizedTest(
      name = "a first frame at sample {0}: {1} samples from the frame's end to 8,192")
  @CsvSource({"7119, 49, 7168", "7217, -49, 7168", "7118, 50, 7118", "7218, -50, 7218"})
  @DisplayName(
      "Should move a rendition's first decoded frame onto its track's frames when the frame's end"
          + " lies the bound or less from the track's frame boundary, and leave the frame at its"
          + " decoded time when the end lies farther")
  void shouldMoveAFirstDecodedFrameOntoItsTracksFramesWhenItsEndLiesTheBoundOrLessFromTheirBoundary(
      int decodedStart, int samplesToTheBoundary, long placedStart) throws Exception {
    var filters =
        String.join(
            ",",
            "atrim=end_sample=" + FRAME_SAMPLES,
            "asetpts=PTS+" + decodedStart,
            placementOfTheRenditionsFrames());

    var starts = frameStarts(filters);

    assertThat(starts)
        .as("the start of a frame %d samples from its end to 8,192", samplesToTheBoundary)
        .containsExactly(placedStart);
  }

  // The worker places each decoded frame first, so the placement is the first filter of the
  // rendition's encode.
  private static String placementOfTheRenditionsFrames() {
    var track =
        SourceAudio.builder()
            .codec("aac")
            .channels(2)
            .channelLayout(Optional.of("stereo"))
            .sampleRate(OptionalInt.of(48_000))
            .frames(Optional.of(new TrackFrames(TRACK_START, FRAME_SAMPLES, FRAME_SAMPLES)))
            .build();
    var toStereoAac =
        AudioDecision.builder()
            .mode(AudioMode.TRANSCODE)
            .codec("aac")
            .channels(2)
            .bitrate(128_000L)
            .build();
    var rendition =
        AudioRendition.builder()
            .streamIndex(1)
            .decision(toStereoAac)
            .sourceAudio(Optional.of(track))
            .firstSample(Optional.of(TRACK_START))
            .build();
    var decision =
        TranscodeDecision.builder()
            .transcodeMode(TranscodeMode.AUDIO_TRANSCODE)
            .videoCodecFamily("h264")
            .videoDecision(VideoDecisionFixtures.forMode(TranscodeMode.AUDIO_TRANSCODE))
            .subtitleDecision(SubtitleDecisions.EXCLUDED)
            .audioRenditions(
                Optional.of(
                    AudioRenditions.builder()
                        .renditions(List.of(rendition))
                        .defaultTrackStreamIndex(1)
                        .build()))
            .build();
    var request =
        TranscodeRequest.builder()
            .sessionId(UUID.randomUUID())
            .sourcePath(Path.of("/media/movie.mkv"))
            .targetSegmentDuration(6)
            .mediaSegmentCount(1)
            .transcodeDecision(decision)
            .build();
    var job = TranscodeJob.builder().request(request).videoEncoder("copy").build();
    var command =
        ((FfmpegPipeline.SingleProcess)
                new FfmpegCommandBuilder("ffmpeg", Duration.ofSeconds(1)).buildPipeline(job))
            .command();
    assertThat(command).containsOnlyOnce("-filter:a:0");
    var filters = command.get(command.indexOf("-filter:a:0") + 1);
    assertThat(filters).startsWith("asetpts='PTS+if(");
    return filters.substring(0, filters.indexOf("',") + 1);
  }

  // The framecrc muxer writes each frame's start in samples at 48 kHz, in the third column.
  private List<Long> frameStarts(String filters) throws Exception {
    var framecrc = root.resolve("placed.framecrc");
    var errors = root.resolve("ffmpeg.log");
    var command =
        List.of(
            "ffmpeg",
            "-nostdin",
            "-y",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "anullsrc=r=48000:cl=mono",
            "-af",
            filters,
            "-f",
            "framecrc",
            framecrc.toString());
    var process =
        new ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(errors.toFile())
            .start();
    try {
      assertThat(process.waitFor(1, TimeUnit.MINUTES)).as("FFmpeg exits").isTrue();
    } finally {
      process.destroyForcibly();
    }

    assertThat(process.exitValue()).as(Files.readString(errors)).isZero();
    var starts = new ArrayList<Long>();
    for (var line : Files.readAllLines(framecrc)) {
      if (!line.startsWith("#")) {
        starts.add(Long.parseLong(line.split(",")[2].trim()));
      }
    }

    return starts;
  }
}
