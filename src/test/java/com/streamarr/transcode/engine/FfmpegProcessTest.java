package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.fakes.ScriptedProcess;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("FFmpeg Process Tests")
class FfmpegProcessTest {

  @Test
  @DisplayName("Should terminate FFmpeg when its process has no handle")
  void shouldTerminateFfmpegWhenItsProcessHasNoHandle() {
    var process = ScriptedProcess.builder().output(new byte[0]).hasNoHandle(true).build();
    var ffmpeg =
        FfmpegProcess.builder()
            .launcher((_, _) -> process)
            .pipeline(new FfmpegPipeline.SingleProcess(List.of("ffmpeg")))
            .jobAttemptId(UUID.randomUUID())
            .gracePeriod(Duration.ofSeconds(5))
            .start();

    ffmpeg.requestTermination();

    assertThat(process.wasTerminated()).isTrue();
  }
}
