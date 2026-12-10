package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.AttemptOutcome.Failed;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** A job attempt's FFmpeg that runs as one process. */
final class SingleFfmpegProcess implements FfmpegProcess {

  private final Process process;
  private final StderrDrainer errorOutput;
  private final Duration gracePeriod;

  SingleFfmpegProcess(Process process, Duration gracePeriod) {
    this.process = process;
    this.errorOutput = new StderrDrainer(process.getErrorStream());
    this.gracePeriod = gracePeriod;
  }

  @Override
  public long pid() {
    return process.pid();
  }

  @Override
  public List<Process> processes() {
    return List.of(process);
  }

  @Override
  public Process audioReadingProcess() {
    return process;
  }

  @Override
  public boolean canReadsShowProgress() {
    return true;
  }

  @Override
  public Duration gracePeriod() {
    return gracePeriod;
  }

  @Override
  public InputStream output() {
    return process.getInputStream();
  }

  @Override
  public void requestQuit() {
    try {
      var input = process.getOutputStream();
      input.write('q');
      input.flush();
    } catch (IOException _) {
      // FFmpeg has already closed its input; the exit wait observes it ending.
    }
  }

  // Process.destroy closes the worker's end of FFmpeg's error output once it sends SIGTERM, which
  // loses what FFmpeg writes there as it ends: the framecrc records that its muxer still holds,
  // and its last diagnostics. The handle only sends the signal. Closing FFmpeg's input and output,
  // as Process.destroy does, still ends a write of FFmpeg's that waits for the reader.
  // Process.destroy alone signals a process that has no handle.
  @Override
  public void requestTermination() {
    ProcessHandles.handleOf(process).ifPresentOrElse(ProcessHandle::destroy, process::destroy);
    closeQuietly(process.getOutputStream());
    closeQuietly(process.getInputStream());
  }

  private static void closeQuietly(Closeable stream) {
    try {
      stream.close();
    } catch (IOException _) {
      // FFmpeg's exit, or the forced end after the grace period, ends the attempt either way.
    }
  }

  @Override
  public void awaitExitEndingItOnInterrupt() {
    try {
      process.waitFor();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      process.destroyForcibly();
    }
  }

  @Override
  public boolean tryAwaitExitWithinGracePeriod() {
    try {
      return process.waitFor(gracePeriod.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  @Override
  public void endForcibly() {
    process.destroyForcibly();
    process.onExit().join();
  }

  @Override
  public Optional<Failed> failureAtExit() {
    var exitCode = process.onExit().join().exitValue();
    if (exitCode == 0) {
      return Optional.empty();
    }

    return Optional.of(errorOutput.exitFailure("FFmpeg", exitCode));
  }

  @Override
  public void discardRemainingOutput() {
    try {
      process.getInputStream().transferTo(OutputStream.nullOutputStream());
    } catch (IOException _) {
      // Nothing read after the attempt's outcome was decided matters.
    }
  }

  @Override
  public Optional<ChosenSourceStreams> chosenSourceStreams() {
    return errorOutput.chosenSourceStreams();
  }

  @Override
  public void stopDrainingErrorOutput() {
    errorOutput.close();
  }
}
