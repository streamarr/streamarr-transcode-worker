package com.streamarr.transcode.fakes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Scripted Process Tests")
class ScriptedProcessTest {

  @AfterEach
  void clearTheInterrupt() {
    Thread.interrupted();
  }

  @ParameterizedTest(name = "bound {0} s")
  @ValueSource(longs = {10, 60})
  @DisplayName(
      "Should throw InterruptedException and leave the process running when an interrupted caller"
          + " waits on a process with a run time")
  void shouldThrowInterruptedExceptionAndLeaveTheProcessRunningWhenAnInterruptedCallerWaits(
      long boundSeconds) {
    var process =
        ScriptedProcess.builder()
            .output(new byte[0])
            .exitTiming(ExitTiming.AFTER_ITS_RUN_TIME)
            .runTime(Duration.ofSeconds(30))
            .build();
    Thread.currentThread().interrupt();

    assertThatThrownBy(() -> process.waitFor(boundSeconds, TimeUnit.SECONDS))
        .isInstanceOf(InterruptedException.class);
    assertThat(process.isAlive()).isTrue();
  }
}
