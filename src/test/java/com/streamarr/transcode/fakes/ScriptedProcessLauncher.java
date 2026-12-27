package com.streamarr.transcode.fakes;

import static com.streamarr.transcode.fixtures.RecordingFixtures.ENCODED_RECORDING;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.FfmpegRecordings;
import com.streamarr.transcode.engine.PausedProcess;
import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Launches a scripted process in place of FFmpeg for each job attempt and keeps it, so a test can
 * observe what happened to one attempt's FFmpeg.
 */
public final class ScriptedProcessLauncher implements ProcessLauncher {

  // The output of a read check or keyframe scan, which the media FFmpeg never writes.
  private static final List<String> FRAMECRC_TO_STANDARD_OUTPUT =
      List.of("-f", "framecrc", "pipe:1");

  private final CommandScript script;
  private final Map<UUID, List<Launch>> launches = new ConcurrentHashMap<>();

  public ScriptedProcessLauncher(Script script) {
    this.script = (_, jobAttemptId) -> script.launch(jobAttemptId);
  }

  private ScriptedProcessLauncher(CommandScript script) {
    this.script = script;
  }

  /** FFmpeg that the script stands in for according to the command it is launched with. */
  public static ScriptedProcessLauncher forCommands(CommandScript script) {
    return new ScriptedProcessLauncher(script);
  }

  /** FFmpeg that writes nothing and runs until the worker ends it. */
  public static ScriptedProcessLauncher running() {
    return new ScriptedProcessLauncher(_ -> runningProcessBuilder().build());
  }

  /**
   * FFmpeg that writes nothing and runs until the worker ends it, but for a read check, which reads
   * a keyframe at its seek position and shows its picture.
   */
  public static ScriptedProcessLauncher runningFromAKeyframeAtEachSeek() {
    return forCommands((command, _) ->
        ScriptedKeyframeSource.isReadCheck(command)
            ? ScriptedKeyframeSource.keyframeAtTheSeekOf(command)
            : runningProcessBuilder().build());
  }

  /** FFmpeg that writes the recording to its standard output and exits cleanly. */
  public static ScriptedProcessLauncher writing(String recording) {
    return new ScriptedProcessLauncher(
        _ -> ScriptedProcess.builder().output(FfmpegRecordings.bytesOf(recording)).build());
  }

  /** A process that holds its whole output back and runs until the worker or the test ends it. */
  public static ScriptedProcess.ScriptedProcessBuilder runningProcessBuilder() {
    return ScriptedProcess.builder()
        .output(FfmpegRecordings.bytesOf(ENCODED_RECORDING))
        .pauseAfter(0)
        .exitTiming(ExitTiming.WHEN_TEST_EXITS);
  }

  @Override
  public Process launch(List<String> command, UUID jobAttemptId) throws IOException {
    var process = script.launch(command, jobAttemptId);
    launches
        .computeIfAbsent(jobAttemptId, _ -> new CopyOnWriteArrayList<>())
        .add(new Launch(List.copyOf(command), process));
    return process;
  }

  @Override
  public Optional<PausedProcess> pause(Process process) {
    var scripted = (ScriptedProcess) process;
    if (scripted.keepsRunningWhenPaused()) {
      return Optional.empty();
    }

    scripted.pauseBySignal();
    return Optional.of(scripted::resumeBySignal);
  }

  @Override
  public OptionalLong bytesRead(Process process) {
    return OptionalLong.of(((ScriptedProcess) process).countBytesRead());
  }

  /**
   * Lets every FFmpeg launched so far exit once the scope closes. A test opens the scope after its
   * worker, so that a failed assertion leaves no lingering FFmpeg that the worker's close waits
   * for.
   */
  public ExitScope exitScope() {
    return () ->
        launches.values().stream()
            .flatMap(List::stream)
            .map(Launch::process)
            .forEach(ScriptedProcess::exit);
  }

  public boolean hasLaunched(UUID jobAttemptId) {
    return launches.containsKey(jobAttemptId);
  }

  public boolean hasLaunchedAny() {
    return !launches.isEmpty();
  }

  /** The process launched last for the job attempt: the one whose output the worker reads. */
  public ScriptedProcess process(UUID jobAttemptId) {
    return recordedLaunches(jobAttemptId).getLast().process();
  }

  /** The command FFmpeg was launched with for the job attempt, which launched one FFmpeg. */
  public List<String> command(UUID jobAttemptId) {
    var attemptLaunches = recordedLaunches(jobAttemptId);
    assertThat(attemptLaunches).as("FFmpegs launched for job attempt %s", jobAttemptId).hasSize(1);
    return attemptLaunches.getFirst().command();
  }

  /**
   * The command of the one FFmpeg that produced the job attempt's media, besides the read checks
   * and keyframe scans before it, which write a framecrc to standard output.
   */
  public List<String> mediaCommand(UUID jobAttemptId) {
    var media =
        commands(jobAttemptId).stream()
            .filter(command -> Collections.indexOfSubList(command, FRAMECRC_TO_STANDARD_OUTPUT) < 0)
            .toList();
    assertThat(media).as("media FFmpegs launched for job attempt %s", jobAttemptId).hasSize(1);
    return media.getFirst();
  }

  /** The commands of every FFmpeg launched for the job attempt, in launch order. */
  public List<List<String>> commands(UUID jobAttemptId) {
    return recordedLaunches(jobAttemptId).stream().map(Launch::command).toList();
  }

  private List<Launch> recordedLaunches(UUID jobAttemptId) {
    var attemptLaunches = launches.get(jobAttemptId);
    assertThat(attemptLaunches).as("FFmpeg launched for job attempt %s", jobAttemptId).isNotNull();
    return attemptLaunches;
  }

  /** Stands in for FFmpeg when a job attempt launches it. */
  @FunctionalInterface
  public interface Script {
    ScriptedProcess launch(UUID jobAttemptId) throws IOException;
  }

  /** Stands in for FFmpeg when a job attempt launches it with the command. */
  @FunctionalInterface
  public interface CommandScript {
    ScriptedProcess launch(List<String> command, UUID jobAttemptId) throws IOException;
  }

  /** Ends with every launched FFmpeg's exit. */
  @FunctionalInterface
  public interface ExitScope extends AutoCloseable {
    @Override
    void close();
  }

  private record Launch(List<String> command, ScriptedProcess process) {}
}
