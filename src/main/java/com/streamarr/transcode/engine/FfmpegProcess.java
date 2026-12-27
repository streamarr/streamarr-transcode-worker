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
 * One job attempt's FFmpeg. The producer destroys it once the attempt uses nothing more that it
 * writes. Only at the advertised end does the producer first ask it to terminate and give it the
 * grace period, because the attempt then uses what FFmpeg writes as it ends. Its error output is
 * drained throughout, so that a non-zero exit can be explained.
 */
sealed interface FfmpegProcess permits SingleFfmpegProcess, PipedFfmpegProcesses {

  /**
   * Starts FFmpeg for the job attempt.
   *
   * @param gracePeriod how long FFmpeg may take to exit once its output ends and the sink has
   *     accepted the segment in delivery, and after a request to terminate it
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

  /**
   * Sends FFmpeg SIGTERM. When FFmpeg's process has a handle, the error output that carries the
   * framecrc stays open until FFmpeg exits, so the drain holds what FFmpeg writes there as it ends.
   * A process without a handle gets {@link Process#destroy}, which also closes that error output.
   */
  void requestTermination();

  /** False when FFmpeg has not exited within the grace period, or an interrupt ended the wait. */
  boolean tryAwaitExitWithinGracePeriod();

  /** Kills FFmpeg and returns at once, before it has exited. */
  void kill();

  /** Returns once FFmpeg has exited. An interrupt does not end the wait. */
  void awaitExit();

  /** Kills FFmpeg and returns once it has exited. */
  default void endForcibly() {
    kill();
    awaitExit();
  }

  /**
   * The failure that the exited FFmpeg's exit decides; empty after a clean exit. A non-zero exit
   * explains whatever the output lacks, so the failure takes precedence over the outcome of a clean
   * exit.
   */
  Optional<Failed> failureAtExit();

  /**
   * What the exited FFmpeg read of the chosen source streams, from the framecrc that the FFmpeg
   * that reads the source writes to its error output. The result is empty when the worker has not
   * read that error output to its end.
   */
  Optional<ChosenSourceStreams> chosenSourceStreams();

  /**
   * Closes what the worker reads beside FFmpeg's output: its error output and, for a profile 5
   * source, the copy's video timing. A transfer of the copy that still waits for that timing then
   * fails, which terminates both FFmpegs.
   */
  void closeErrorAndTimingReaders();
}
