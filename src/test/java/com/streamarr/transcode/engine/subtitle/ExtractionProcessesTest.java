package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.utf8;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("UnitTest")
@DisplayName("Extraction Process Tests")
@Timeout(value = 10, unit = TimeUnit.SECONDS)
class ExtractionProcessesTest {

  private static final UUID ATTEMPT_ID = UUID.fromString("00000000-0000-0000-0000-000000000060");
  private static final List<String> COMMAND = List.of("nice", "-n", "19", "ffmpeg", "-v", "error");

  @Test
  @DisplayName("Should return the output and exit code when the process exits")
  void shouldReturnTheOutputAndExitCodeWhenTheProcessExits() throws InterruptedException {
    var launcher =
        launching(ScriptedProcess.builder().output(utf8("WEBVTT\n")).exitCode(3).build());

    var outcome = processes(launcher).run(run().build());

    assertThat(outcome.exitCode()).isEqualTo(3);
    assertThat(new String(outcome.outputBytes(), UTF_8)).isEqualTo("WEBVTT\n");
    assertThat(outcome.outputExceeded()).isFalse();
    assertThat(launcher.commands(ATTEMPT_ID)).containsExactly(COMMAND);
  }

  @Test
  @DisplayName("Should write the input to standard input and close it when the run has input")
  void shouldWriteTheInputToStandardInputAndCloseItWhenTheRunHasInput()
      throws InterruptedException {
    var launcher = launching(readingInput().build());

    processes(launcher).run(run().input(ByteBuffer.wrap(utf8("1\n00:00:01,000"))).build());

    var process = launcher.process(ATTEMPT_ID);
    assertThat(process.stdinText()).isEqualTo("1\n00:00:01,000");
    assertThat(process.hasInputEnded()).isTrue();
  }

  @Test
  @DisplayName("Should close standard input when the run has no input")
  void shouldCloseStandardInputWhenTheRunHasNoInput() throws InterruptedException {
    var launcher = launching(readingInput().build());

    processes(launcher).run(run().build());

    var process = launcher.process(ATTEMPT_ID);
    assertThat(process.stdinBytes()).isEmpty();
    assertThat(process.hasInputEnded()).isTrue();
  }

  @Test
  @DisplayName("Should finish the run when the process exits before it reads its input")
  void shouldFinishTheRunWhenTheProcessExitsBeforeItReadsItsInput() throws InterruptedException {
    var launcher =
        launching(
            ScriptedProcess.builder()
                .output(new byte[0])
                .exitCode(1)
                .exitTiming(ExitTiming.AT_LAUNCH)
                .stdinCapacity(0)
                .build());

    var outcome = processes(launcher).run(run().input(ByteBuffer.wrap(utf8("never"))).build());

    assertThat(outcome.exitCode()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should pass each error line to the run when the process writes error output")
  void shouldPassEachErrorLineToTheRunWhenTheProcessWritesErrorOutput()
      throws InterruptedException {
    var launcher = launching(writingErrors("first\nsecond\nthird\n"));
    var errorLines = Collections.synchronizedList(new ArrayList<String>());

    processes(launcher).run(run().errorLines(errorLines::add).build());

    assertThat(errorLines).containsExactly("first", "second", "third");
  }

  @Test
  @DisplayName("Should keep the last error lines as the diagnostic when the error output is long")
  void shouldKeepTheLastErrorLinesAsTheDiagnosticWhenTheErrorOutputIsLong()
      throws InterruptedException {
    var lines = IntStream.rangeClosed(1, 30).mapToObj(line -> "line " + line).toList();
    var launcher = launching(writingErrors(String.join("\n", lines) + "\n"));

    var outcome = processes(launcher).run(run().build());

    assertThat(outcome.diagnostic()).isEqualTo(String.join("\n", lines.subList(10, 30)));
  }

  @Test
  @DisplayName("Should keep the output when it holds exactly the limit")
  void shouldKeepTheOutputWhenItHoldsExactlyTheLimit() throws InterruptedException {
    var launcher = launching(ScriptedProcess.builder().output(utf8("0123456789")).build());

    var outcome = processes(launcher).run(run().outputLimit(10).build());

    assertThat(outcome.outputExceeded()).isFalse();
    assertThat(new String(outcome.outputBytes(), UTF_8)).isEqualTo("0123456789");
    assertThat(launcher.process(ATTEMPT_ID).wasDestroyedForcibly()).isFalse();
  }

  @Test
  @DisplayName("Should destroy the process when its output exceeds the limit")
  void shouldDestroyTheProcessWhenItsOutputExceedsTheLimit() throws InterruptedException {
    var launcher =
        launching(
            ScriptedProcess.builder()
                .output(utf8("0123456789A"))
                .exitTiming(ExitTiming.WHEN_TEST_EXITS)
                .build());

    var outcome = processes(launcher).run(run().outputLimit(10).build());

    assertThat(outcome.outputExceeded()).isTrue();
    assertThat(launcher.process(ATTEMPT_ID).wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName("Should keep the output read so far when reading the output fails")
  void shouldKeepTheOutputReadSoFarWhenReadingTheOutputFails() throws InterruptedException {
    var launcher =
        launching(
            ScriptedProcess.builder()
                .output(utf8("WEBVTT\n\nlost"))
                .failReadAfter(7)
                .exitCode(1)
                .exitTiming(ExitTiming.AT_LAUNCH)
                .build());

    var outcome = processes(launcher).run(run().build());

    assertThat(outcome.exitCode()).isEqualTo(1);
    assertThat(new String(outcome.outputBytes(), UTF_8)).isEqualTo("WEBVTT\n");
  }

  @Test
  @DisplayName("Should refuse the run when it is missing")
  void shouldRefuseTheRunWhenItIsMissing() {
    var processes = processes(launching(ScriptedProcess.builder().output(new byte[0]).build()));

    assertThatNullPointerException().isThrownBy(() -> processes.run(null));
  }

  @Test
  @DisplayName("Should throw when the process cannot start")
  void shouldThrowWhenTheProcessCannotStart() {
    var launcher =
        ScriptedProcessLauncher.forCommands(
            (_, _) -> {
              throw new IOException("No such file or directory");
            });
    var processes = processes(launcher);
    var run = run().build();

    assertThatThrownBy(() -> processes.run(run))
        .isInstanceOf(SubtitleExtractionException.class)
        .hasCauseInstanceOf(IOException.class);
  }

  @Test
  @DisplayName("Should destroy the process and throw when the run is interrupted")
  void shouldDestroyTheProcessAndThrowWhenTheRunIsInterrupted()
      throws InterruptedException, ExecutionException {
    var process =
        ScriptedProcess.builder()
            .output(new byte[0])
            .exitTiming(ExitTiming.WHEN_TEST_EXITS)
            .build();
    var processes = processes(launching(process));
    var thrown = new CompletableFuture<Throwable>();
    var runner =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    processes.run(run().build());
                    thrown.complete(null);
                  } catch (Throwable failure) {
                    thrown.complete(failure);
                  }
                });

    CompletableFuture.anyOf(process.exitAwaited(), thrown).get();
    runner.interrupt();

    assertThat(thrown.get()).isInstanceOf(InterruptedException.class);
    assertThat(process.wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName("Should launch nothing and throw when the thread is already interrupted")
  void shouldLaunchNothingAndThrowWhenTheThreadIsAlreadyInterrupted() {
    var launcher = launching(ScriptedProcess.builder().output(new byte[0]).build());
    var processes = processes(launcher);
    var run = run().build();

    Thread.currentThread().interrupt();

    assertThatThrownBy(() -> processes.run(run)).isInstanceOf(InterruptedException.class);
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  private static ExtractionProcesses processes(ScriptedProcessLauncher launcher) {
    return new ExtractionProcesses(launcher, ATTEMPT_ID);
  }

  private static ProcessRun.ProcessRunBuilder run() {
    return ProcessRun.builder()
        .command(COMMAND)
        .input(ByteBuffer.allocate(0))
        .outputLimit(Long.MAX_VALUE)
        .errorLines(_ -> {});
  }

  private static ScriptedProcessLauncher launching(ScriptedProcess process) {
    return ScriptedProcessLauncher.forCommands((_, _) -> process);
  }

  private static ScriptedProcess.ScriptedProcessBuilder readingInput() {
    return ScriptedProcess.builder()
        .output(new byte[0])
        .readsMediaFromStdin(true)
        .exitTiming(ExitTiming.AT_END_OF_INPUT);
  }

  private static ScriptedProcess writingErrors(String errorOutput) {
    return ScriptedProcess.builder().output(new byte[0]).stderr(errorOutput).build();
  }
}
