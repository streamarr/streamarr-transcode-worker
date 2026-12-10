package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.AttemptOutcome.Failed;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * One job attempt's FFmpeg. The producer asks it to quit or to terminate and destroys it once it
 * outlives the grace period, because a hung FFmpeg can ignore termination. Its error output is
 * drained throughout, so that a non-zero exit can be explained.
 */
sealed interface FfmpegProcess permits SingleFfmpegProcess, PipedFfmpegProcesses {

  /**
   * Starts FFmpeg for the job attempt.
   *
   * @param gracePeriod how long FFmpeg may take to exit once its output ends and the sink has
   *     accepted the segment in delivery, after a stop asks it to quit, and after the producer asks
   *     it to terminate
   * @throws TranscodeException when FFmpeg cannot be started
   */
  @Builder(buildMethodName = "start")
  private static FfmpegProcess launch(
      @NonNull ProcessLauncher launcher,
      @NonNull FfmpegPipeline pipeline,
      @NonNull UUID jobAttemptId,
      @NonNull Duration gracePeriod) {
    ProcessStarter starter = command -> started(launcher, command, jobAttemptId);
    return switch (pipeline) {
      case FfmpegPipeline.SingleProcess(var command, _) ->
          new SingleFfmpegProcess(starter.start(command), gracePeriod);
      case FfmpegPipeline.RpuMovingPipe pipe ->
          PipedFfmpegProcesses.start(starter, pipe, gracePeriod);
    };
  }

  private static Process started(
      ProcessLauncher launcher, List<String> command, UUID jobAttemptId) {
    try {
      return launcher.launch(command, jobAttemptId);
    } catch (IOException e) {
      throw new TranscodeException(TranscodeException.GENERIC_MESSAGE, e);
    }
  }

  /** Starts one FFmpeg process of the attempt; throws {@link TranscodeException} when it cannot. */
  @FunctionalInterface
  interface ProcessStarter {
    Process start(List<String> command);
  }

  long pid();

  /** Every FFmpeg process of the attempt, which a pause stops together. */
  List<Process> processes();

  /**
   * The FFmpeg process of the attempt that reads the source's audio and writes the attempt's
   * output: the encoding FFmpeg when two FFmpegs move a profile 5 source's RPUs.
   */
  Process audioReadingProcess();

  /**
   * Whether the reads of {@link #audioReadingProcess()} can still show that the attempt works: not
   * once the FFmpeg that copies a profile 5 source's video for it has exited with an error, after
   * which those reads scan only the source's audio.
   */
  boolean canReadsShowProgress();

  Duration gracePeriod();

  /** The fragmented MP4 that the attempt writes. */
  InputStream output();

  void requestQuit();

  /**
   * Sends FFmpeg SIGTERM. When FFmpeg's process has a handle, the error output that carries the
   * framecrc stays open until FFmpeg exits, so the drain holds what FFmpeg writes there as it ends.
   * A process without a handle gets {@link Process#destroy}, which also closes that error output.
   */
  void requestTermination();

  /** Waits for FFmpeg to exit; an interrupt of the waiting thread destroys FFmpeg at once. */
  void awaitExitEndingItOnInterrupt();

  /** Waits for FFmpeg to exit within the grace period, and destroys it when it has not. */
  default void awaitExitWithinGracePeriod() {
    if (!tryAwaitExitWithinGracePeriod()) {
      endForcibly();
    }
  }

  /** False when FFmpeg has not exited within the grace period, or an interrupt ended the wait. */
  boolean tryAwaitExitWithinGracePeriod();

  /** Destroys FFmpeg and returns once it has exited. */
  void endForcibly();

  /**
   * The failure that the exited FFmpeg's exit decides; empty after a clean exit. A non-zero exit
   * explains whatever the output lacks, so the failure takes precedence over the outcome of a clean
   * exit.
   */
  Optional<Failed> failureAtExit();

  /** Reads FFmpeg's output to the end, which lets FFmpeg flush its last fragment and exit. */
  void discardRemainingOutput();

  /**
   * What the exited FFmpeg read of the chosen source streams, from the framecrc that the FFmpeg
   * that reads the source writes to its error output. The result is empty when the worker has not
   * read that error output to its end.
   */
  Optional<ChosenSourceStreams> chosenSourceStreams();

  void stopDrainingErrorOutput();
}
