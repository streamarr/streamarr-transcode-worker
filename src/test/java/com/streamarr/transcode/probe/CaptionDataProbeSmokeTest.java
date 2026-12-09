package com.streamarr.transcode.probe;

import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.Presence;
import build.buf.gen.streamarr.transcode.v1.ProbeStreamInfo;
import com.streamarr.transcode.fixtures.CaptionedVideo;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

// Every media file is synthesized here with the FFmpeg on PATH, and probed with its ffprobe.
@Tag("SmokeTest")
@DisplayName("Caption Data Probe Smoke Tests")
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class CaptionDataProbeSmokeTest {

  @TempDir Path root;

  @Test
  @DisplayName(
      "Should report caption data present when the video's keyframes carry CEA-608 captions")
  void shouldReportCaptionDataPresentWhenTheVideosKeyframesCarryCea608Captions() throws Exception {
    var media = CaptionedVideo.write(root.resolve("captioned.ts"), 3600);

    assertThat(video(media).getCaptionData()).isEqualTo(Presence.PRESENCE_PRESENT);
  }

  @Test
  @DisplayName("Should report caption data absent when the video carries no captions")
  void shouldReportCaptionDataAbsentWhenTheVideoCarriesNoCaptions() throws Exception {
    var media = root.resolve("uncaptioned.ts");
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
            media.toString()));

    assertThat(video(media).getCaptionData()).isEqualTo(Presence.PRESENCE_ABSENT);
  }

  private static ProbeStreamInfo video(Path media) {
    var result =
        FfprobeExecutor.forBinaries(Path.of("ffprobe"), Path.of("ffmpeg"))
            .probe(media, RecordedFfprobe.request())
            .getResult();
    assertThat(result.hasMedia()).as("the probe succeeds").isTrue();
    return result.getMedia().getStreams(0);
  }

  private void ffmpeg(List<String> arguments) throws Exception {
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
