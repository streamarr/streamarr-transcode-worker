package com.streamarr.transcode.engine;

import static com.streamarr.transcode.engine.FfmpegRecordings.bytesOf;
import static com.streamarr.transcode.engine.FfmpegRecordings.recording;
import static com.streamarr.transcode.fixtures.DeliveredSamples.assertCarriesTheRecordedSamples;
import static com.streamarr.transcode.fixtures.RecordingFixtures.ENCODED_RECORDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.streamarr.transcode.engine.AttemptOutcome.Completed;
import com.streamarr.transcode.engine.AttemptOutcome.Failed;
import com.streamarr.transcode.engine.AttemptOutcome.Stopped;
import com.streamarr.transcode.engine.fmp4.HevcCopies;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fixtures.RecordingFixtures;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@Tag("UnitTest")
@DisplayName("Process Builder Launcher Tests")
class ProcessBuilderLauncherTest {

  // A scripted FFmpeg writes no framecrc of the source's streams.
  private static final SourceEnd NOTHING_READ_FROM_THE_SOURCE =
      new SourceEnd(List.of(), Optional.empty());

  private static final Duration OUTCOME_LIMIT = Duration.ofSeconds(10);
  private static final Duration LONG_GRACE_PERIOD = Duration.ofMinutes(10);

  // Bash runs this loop on one thread, and its builtins read nothing but standard input. Once it
  // has answered a block, it has read everything it reads to start and waits in a read of its
  // standard input, so only the blocks written next are read after the first count. dd cannot
  // serve: the uutils dd of Ubuntu 26.04 starts a thread that reads a message catalog while dd
  // copies. The loop answers each block of 100 bytes with one byte, so the bytes it reads differ
  // from the bytes it writes and from its read and write calls, which /proc/<pid>/io counts beside
  // them. The bytes are not NUL, which read drops.
  private static final String BLOCK_READER = "while IFS= read -r -N 100 block; do printf .; done";
  private static final byte[] BLOCK = "x".repeat(100).getBytes(StandardCharsets.US_ASCII);

  @TempDir Path tempDir;

  private final ProcessBuilderLauncher launcher = new ProcessBuilderLauncher();
  private final RecordingSegmentSink sink = new RecordingSegmentSink();

  @Test
  @DisplayName("Should name the job attempt in the process environment when launching")
  void shouldNameTheJobAttemptInTheProcessEnvironmentWhenLaunching()
      throws IOException, InterruptedException {
    var jobAttemptId = UUID.randomUUID();

    var process =
        launcher.launch(
            List.of("bash", "-c", "printf %s \"$STREAMARR_JOB_ATTEMPT_ID\""), jobAttemptId);

    assertThat(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
        .isEqualTo(jobAttemptId.toString());
    assertThat(process.waitFor(OUTCOME_LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  @DisplayName(
      "Should count the bytes that a launched process has read when it reads more of its input")
  void shouldCountTheBytesThatALaunchedProcessHasReadWhenItReadsMoreOfItsInput()
      throws IOException {
    var process = launcher.launch(List.of("bash", "-c", BLOCK_READER), UUID.randomUUID());
    try (var input = process.getOutputStream()) {
      var readToStart = bytesReadOnceStarted(process);

      input.write("x".repeat(10_000).getBytes(StandardCharsets.US_ASCII));
      input.flush();
      assertThat(process.getInputStream().readNBytes(100))
          .as("one answer to each block")
          .hasSize(100);

      assertThat(launcher.bytesRead(process)).hasValue(readToStart + 10_000);
    } finally {
      process.destroyForcibly();
    }
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  @DisplayName("Should count the same bytes again when a launched process reads nothing more")
  void shouldCountTheSameBytesAgainWhenALaunchedProcessReadsNothingMore() throws IOException {
    var process = launcher.launch(List.of("bash", "-c", BLOCK_READER), UUID.randomUUID());
    try {
      var read = bytesReadOnceStarted(process);

      assertThat(launcher.bytesRead(process)).hasValue(read);
    } finally {
      process.destroyForcibly();
    }
  }

  // FFmpeg reads its sources on demuxer threads, not on its first thread. The process here is this
  // JVM, and a thread that the test starts reads a file from the page cache. Other threads of the
  // JVM may read meanwhile, so the count grows by at least the bytes that this thread reads.
  @Test
  @EnabledOnOs(OS.LINUX)
  @DisplayName(
      "Should count the bytes that a process has read when a thread other than its first reads"
          + " them")
  void shouldCountTheBytesThatAProcessHasReadWhenAThreadOtherThanItsFirstReadsThem()
      throws Exception {
    var file = Files.write(tempDir.resolve("read-on-another-thread"), new byte[10_000]);
    var self = ProcessHandle.current();
    var process = new ProcessNamingPid(self.pid(), self);
    var readBefore = launcher.bytesRead(process);
    assertThat(readBefore).as("the bytes that this JVM had read before").isPresent();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var bytes = executor.submit(() -> Files.readAllBytes(file));
      assertThat(bytes.get(OUTCOME_LIMIT.toSeconds(), TimeUnit.SECONDS)).hasSize(10_000);
    }

    var read = launcher.bytesRead(process);
    assertThat(read).isPresent();
    assertThat(read.getAsLong() - readBefore.getAsLong())
        .as("the bytes that this JVM has read since")
        .isGreaterThanOrEqualTo(10_000);
  }

  // A child that has exited and been reaped, whose pid now names this JVM: /proc/<pid>/io then
  // holds another process's count.
  @Test
  @EnabledOnOs(OS.LINUX)
  @DisplayName(
      "Should count no bytes read when the pid of a process that has exited names another process")
  void shouldCountNoBytesReadWhenThePidOfAProcessThatHasExitedNamesAnotherProcess() {
    var self = ProcessHandle.current();
    var exited = mock(ProcessHandle.class);
    when(exited.pid()).thenReturn(self.pid());
    when(exited.isAlive()).thenReturn(false);
    assertThat(launcher.bytesRead(new ProcessNamingPid(self.pid(), self)))
        .as("the count of the process that the pid names")
        .isPresent();

    assertThat(launcher.bytesRead(new ProcessNamingPid(self.pid(), exited))).isEmpty();
  }

  @Test
  @DisplayName("Should count no bytes read for a launched process that has exited")
  void shouldCountNoBytesReadForALaunchedProcessThatHasExited()
      throws IOException, InterruptedException {
    var process = launcher.launch(List.of("true"), UUID.randomUUID());
    assertThat(process.waitFor(OUTCOME_LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

    assertThat(launcher.bytesRead(process)).isEmpty();
  }

  // A process without a handle names no process whose count the system keeps.
  @Test
  @DisplayName("Should count no bytes read for a process that has no handle")
  void shouldCountNoBytesReadForAProcessThatHasNoHandle() {
    var process = ScriptedProcess.builder().output(new byte[0]).hasNoHandle(true).build();

    assertThat(launcher.bytesRead(process)).isEmpty();
  }

  @Test
  @DisabledOnOs(OS.LINUX)
  @DisplayName("Should count no bytes read for a launched process outside Linux")
  void shouldCountNoBytesReadForALaunchedProcessOutsideLinux() throws IOException {
    var process = launcher.launch(List.of("dd", "bs=1", "status=none"), UUID.randomUUID());
    try {
      assertThat(launcher.bytesRead(process)).isEmpty();
    } finally {
      process.destroyForcibly();
    }
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  @DisplayName(
      "Should stop a launched process's output while it is paused and continue it once resumed")
  void shouldStopALaunchedProcesssOutputWhileItIsPausedAndContinueItOnceResumed()
      throws IOException {
    var process =
        launcher.launch(
            List.of("bash", "-c", "while :; do printf x; sleep 0.01; done"), UUID.randomUUID());
    try {
      var output = process.getInputStream();
      await().atMost(OUTCOME_LIMIT).until(() -> output.available() > 0);

      var paused = launcher.pause(process).orElseThrow();
      var lastSeen = new AtomicInteger(-1);
      await()
          .pollInterval(Duration.ofMillis(100))
          .atMost(OUTCOME_LIMIT)
          .until(() -> {
            var available = output.available();
            return available == lastSeen.getAndSet(available);
          });
      var settled = output.available();

      await()
          .during(Duration.ofMillis(300))
          .atMost(OUTCOME_LIMIT)
          .until(() -> output.available() == settled);
      paused.resume();
      await().atMost(OUTCOME_LIMIT).until(() -> output.available() > settled);
    } finally {
      process.destroyForcibly();
    }
  }

  @Test
  @DisabledOnOs(OS.LINUX)
  @DisplayName("Should leave a launched process running when pausing it where no pidfd names it")
  void shouldLeaveALaunchedProcessRunningWhenPausingItWhereNoPidfdNamesIt() throws IOException {
    var process =
        launcher.launch(
            List.of("bash", "-c", "while :; do printf x; sleep 0.01; done"), UUID.randomUUID());
    try {
      var output = process.getInputStream();
      var paused = launcher.pause(process);
      var before = output.available();

      assertThat(paused).isEmpty();
      await().atMost(OUTCOME_LIMIT).until(() -> output.available() > before);
    } finally {
      process.destroyForcibly();
    }
  }

  @Test
  @DisplayName("Should leave a process that has exited alone when pausing it")
  void shouldLeaveAProcessThatHasExitedAloneWhenPausingIt() throws Exception {
    var process = launcher.launch(List.of("bash", "-c", "exit 0"), UUID.randomUUID());
    assertThat(process.waitFor(OUTCOME_LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

    var paused = launcher.pause(process);

    assertThat(paused).isEmpty();
    assertThat(process.exitValue()).isZero();
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  @DisplayName("Should continue a paused process when its liveness can no longer be read at resume")
  void shouldContinueAPausedProcessWhenItsLivenessCanNoLongerBeReadAtResume() throws Exception {
    var exited = launcher.launch(List.of("bash", "-c", "exit 0"), UUID.randomUUID());
    assertThat(exited.waitFor(OUTCOME_LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    var running = launcher.launch(List.of("sleep", "60"), UUID.randomUUID());
    var observed = new LivenessTurnsUnreadable(running, exited);
    try {
      var paused = launcher.pause(observed).orElseThrow();
      await().atMost(OUTCOME_LIMIT).until(() -> linuxProcessState(running.pid()) == 'T');
      observed.makeLivenessUnreadable();

      paused.resume();

      await().atMost(OUTCOME_LIMIT).until(() -> linuxProcessState(running.pid()) != 'T');
    } finally {
      running.destroyForcibly();
    }
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  @DisplayName("Should report no pause when the kernel refuses the stop signal")
  void shouldReportNoPauseWhenTheKernelRefusesTheStopSignal() {
    // An unprivileged worker may open a pidfd for init but may not signal it.
    assumeFalse("root".equals(System.getProperty("user.name")));
    var init = ProcessHandle.of(1).orElseThrow();

    var paused = launcher.pause(new ProcessNamingPid(init.pid(), init));

    assertThat(paused).isEmpty();
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  @DisplayName(
      "Should leave the process that took a child's pid alone when the child is reaped before it"
          + " is paused")
  void shouldLeaveTheProcessThatTookAChildsPidAloneWhenTheChildIsReapedBeforeItIsPaused()
      throws Exception {
    var child = launcher.launch(List.of("bash", "-c", "exit 0"), UUID.randomUUID());
    assertThat(child.waitFor(OUTCOME_LIMIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    var successor = launcher.launch(List.of("sleep", "60"), UUID.randomUUID());
    try {
      var paused = launcher.pause(new ProcessNamingPid(successor.pid(), child.toHandle()));

      assertThat(paused).isEmpty();
      await()
          .during(Duration.ofMillis(500))
          .atMost(OUTCOME_LIMIT)
          .until(() -> linuxProcessState(successor.pid()) != 'T');
    } finally {
      successor.destroyForcibly();
    }
  }

  @Test
  @DisplayName(
      "Should complete the attempt when a launched process writes a recorded output and exits")
  void shouldCompleteTheAttemptWhenALaunchedProcessWritesARecordedOutputAndExits()
      throws IOException {
    var recordingFile = Files.write(tempDir.resolve(ENCODED_RECORDING), bytesOf(ENCODED_RECORDING));

    var producer = producerRunning("cat \"$0\"", recordingFile.toString()).start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertCarriesTheRecordedSamples(sink.acceptedBytes(), recording(ENCODED_RECORDING));
  }

  @Test
  @DisplayName("Should report the launched process's error output when it exits non-zero")
  void shouldReportTheLaunchedProcesssErrorOutputWhenItExitsNonZero() {
    var producer = producerRunning("echo 'Conversion failed!' >&2; exit 1", "ffmpeg").start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .asInstanceOf(InstanceOfAssertFactories.type(Failed.class))
        .satisfies(failure -> {
          assertThat(failure.reason()).isEqualTo(ProducerFailure.PROCESS_EXITED_WITH_ERROR);
          assertThat(failure.detail()).endsWith("Conversion failed!");
        });
  }

  @Test
  @DisplayName(
      "Should settle the stop within the grace period when a launched process ignores termination")
  void shouldSettleTheStopWithinTheGracePeriodWhenALaunchedProcessIgnoresTermination()
      throws IOException {
    var producer = startedProducerIgnoringTermination();

    producer.requestStop();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  @DisplayName(
      "Should settle the stop within the grace period when a launched process is held back")
  void shouldSettleTheStopWithinTheGracePeriodWhenALaunchedProcessIsHeldBack() throws IOException {
    var producer = startedProducerIgnoringTermination();
    assertThat(producer.holdBackFfmpeg()).isTrue();

    producer.requestStop();

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isEqualTo(new Stopped());
  }

  @Test
  @DisplayName(
      "Should fail the attempt within the grace period when FFmpeg stops writing and ignores"
          + " termination")
  void shouldFailTheAttemptWithinTheGracePeriodWhenFfmpegStopsWritingAndIgnoresTermination()
      throws IOException {
    var recordingFile = Files.write(tempDir.resolve(ENCODED_RECORDING), bytesOf(ENCODED_RECORDING));
    var initializationSegmentLength =
        recording(ENCODED_RECORDING).initializationSegment().byteLength();
    // Ignoring SIGTERM survives the exec, as a hung FFmpeg ignores it.
    var producer =
        producerRunning(
                "head -c " + initializationSegmentLength + " \"$0\"; trap '' TERM; exec sleep 60",
                recordingFile.toString())
            .stallTimeout(Duration.ofMillis(300))
            .gracePeriod(LONG_GRACE_PERIOD)
            .start();

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .asInstanceOf(InstanceOfAssertFactories.type(Failed.class))
        .extracting(Failed::reason)
        .isEqualTo(ProducerFailure.ENCODER_STALLED);
  }

  // FFmpeg writes the framecrc records that its muxer still holds as it ends on SIGTERM. The script
  // writes its record only from its trap, once the signal has arrived.
  @Test
  @Timeout(value = 10, unit = TimeUnit.SECONDS)
  @DisplayName(
      "Should read the framecrc record that FFmpeg writes after the termination request when"
          + " FFmpeg exits")
  void shouldReadTheFramecrcRecordThatFfmpegWritesAfterTheTerminationRequestWhenFfmpegExits()
      throws IOException {
    var ffmpeg =
        ffmpegRunning(
                """
                trap 'printf "0, 1000, 1000, 40, 100, 0x0a1b2c3d\\n" >&2; exit 0' TERM
                printf 'Stream mapping:\\n  Stream #0:0 -> #1:0 (copy)\\n#tb 0: 1/1000\\n' >&2
                echo trapped
                while :; do sleep 0.05; done
                """)
            .gracePeriod(Duration.ofSeconds(5))
            .start();
    try {
      awaitTheTrap(ffmpeg);

      ffmpeg.requestTermination();

      assertThat(ffmpeg.tryAwaitExitWithinGracePeriod()).isTrue();
      assertThat(ffmpeg.chosenSourceStreams().orElseThrow().observed())
          .singleElement()
          .extracting(ObservedSourceStream::end)
          .isEqualTo(MediaTime.of(Duration.ofMillis(1_040)));
    } finally {
      ffmpeg.endForcibly();
      ffmpeg.closeErrorAndTimingReaders();
    }
  }

  // The script answers SIGTERM with a line on its error output and runs on, as a hung FFmpeg
  // does, so only the forced end after the grace period ends the script. The script then creates a
  // file, which shows that the line has reached the error output before the forced end.
  @Test
  @Timeout(value = 10, unit = TimeUnit.SECONDS)
  @DisplayName(
      "Should end FFmpeg and report its error output up to the forced end when FFmpeg outlives the"
          + " grace period after the termination request")
  void shouldEndFfmpegAndReportItsErrorOutputWhenItOutlivesTheGracePeriodAfterTermination()
      throws IOException {
    var answered = tempDir.resolve("answered");
    var ffmpeg =
        ffmpegRunning(
                """
                trap 'echo "Received the termination request" >&2; : > "%s"' TERM
                echo trapped
                while :; do sleep 0.05; done
                """
                    .formatted(answered))
            .gracePeriod(Duration.ofMillis(300))
            .start();
    try {
      awaitTheTrap(ffmpeg);

      ffmpeg.requestTermination();

      await().atMost(OUTCOME_LIMIT).until(() -> Files.exists(answered));
      assertThat(ffmpeg.tryAwaitExitWithinGracePeriod()).isFalse();
      ffmpeg.endForcibly();
      assertThat(ffmpeg.failureAtExit())
          .get()
          .extracting(Failed::detail)
          .asString()
          .startsWith("FFmpeg exited with exit code 137")
          .endsWith("Received the termination request");
    } finally {
      ffmpeg.endForcibly();
      ffmpeg.closeErrorAndTimingReaders();
    }
  }

  @Test
  @DisplayName("Should refuse to start the attempt when the process cannot be launched")
  void shouldRefuseToStartTheAttemptWhenTheProcessCannotBeLaunched() {
    var producer =
        producerRunning("unused", "unused")
            .pipeline(
                new FfmpegPipeline.SingleProcess(
                    List.of(tempDir.resolve("missing-ffmpeg").toString())));

    assertThatThrownBy(producer::start)
        .isInstanceOf(TranscodeException.class)
        .hasCauseInstanceOf(IOException.class);
  }

  @Test
  @DisplayName(
      "Should end both FFmpegs when they ignore termination while the copy waits for the encoding"
          + " FFmpeg to read")
  void shouldEndBothFfmpegsWhenTheyIgnoreTerminationWhileTheCopyWaitsForTheEncodingFfmpegToRead()
      throws IOException {
    var initializationSegment = tempDir.resolve("init.mp4");
    var fragment = tempDir.resolve("fragment.m4s");
    Files.write(initializationSegment, HevcCopies.initializationSegment());
    var sample = HevcCopies.sample(HevcCopies.slice(0), new byte[64 * 1024]);
    Files.write(fragment, HevcCopies.fragmentBuilder().video(0, sample).build());
    var endlessCopy = "trap '' TERM; cat \"$0\"; while :; do cat \"$1\"; done";
    // The fragment's one sample is no keyframe and lasts 1001 ticks of the copy's 24000 Hz
    // timescale; every repeat of the fragment repeats its record.
    var timingPastWhatThePipeHolds =
        "#tb 0: 1/48000\n"
            + ("0,          0,       4004,     2002, %8d, 0x00000000, F=0x0"
                        .formatted(sample.length)
                    + "\n")
                .repeat(64);
    var launched = new CopyOnWriteArrayList<Process>();
    ProcessLauncher copyWritingTiming =
        (command, jobAttemptId) -> {
          if (command.contains(endlessCopy)) {
            CopiedVideoTiming.writeTo(command, timingPastWhatThePipeHolds);
          }

          var process = launcher.launch(command, jobAttemptId);
          launched.add(process);
          return process;
        };
    var producer =
        producerRunning("unused", "unused")
            .launcher(copyWritingTiming)
            .pipeline(
                new FfmpegPipeline.RpuMovingPipe(
                    List.of(
                        "bash",
                        "-c",
                        endlessCopy,
                        initializationSegment.toString(),
                        fragment.toString()),
                    List.of("bash", "-c", "trap '' TERM; exec sleep 600"),
                    false))
            .stallTimeout(Duration.ofMillis(300))
            .gracePeriod(LONG_GRACE_PERIOD)
            .start();

    try {
      assertThat(producer.outcome())
          .succeedsWithin(OUTCOME_LIMIT)
          .asInstanceOf(InstanceOfAssertFactories.type(Failed.class))
          .extracting(Failed::reason)
          .isEqualTo(ProducerFailure.ENCODER_STALLED);
      assertThat(launched).hasSize(2);
      assertThat(launched.getFirst().isAlive()).as("the copying FFmpeg is alive").isFalse();
      assertThat(launched.getLast().isAlive()).as("the encoding FFmpeg is alive").isFalse();
    } finally {
      launched.forEach(Process::destroyForcibly);
    }
  }

  // The bytes that a launched BLOCK_READER has read once it has answered its first block.
  private long bytesReadOnceStarted(Process process) throws IOException {
    var input = process.getOutputStream();
    input.write(BLOCK);
    input.flush();
    assertThat(process.getInputStream().readNBytes(1))
        .as("the answer to the first block")
        .hasSize(1);
    var readToStart = launcher.bytesRead(process);
    assertThat(readToStart).as("the bytes that bash had read once it had started").isPresent();
    return readToStart.getAsLong();
  }

  // The state letter of /proc/<pid>/stat; T is stopped by a signal.
  private static char linuxProcessState(long pid) throws IOException {
    var stat = Files.readString(Path.of("/proc", Long.toString(pid), "stat"));
    return stat.charAt(stat.lastIndexOf(')') + 2);
  }

  // A running child whose liveness a check can no longer read, as when no file descriptor is free
  // to open its /proc entry: its handle then answers as an exited process's does.
  private static final class LivenessTurnsUnreadable extends Process {

    private final Process running;
    private final Process exited;
    private volatile boolean unreadable;

    private LivenessTurnsUnreadable(Process running, Process exited) {
      this.running = running;
      this.exited = exited;
    }

    private void makeLivenessUnreadable() {
      unreadable = true;
    }

    @Override
    public long pid() {
      return running.pid();
    }

    @Override
    public boolean isAlive() {
      return running.isAlive();
    }

    @Override
    public ProcessHandle toHandle() {
      return unreadable ? exited.toHandle() : running.toHandle();
    }

    @Override
    public OutputStream getOutputStream() {
      return running.getOutputStream();
    }

    @Override
    public InputStream getInputStream() {
      return running.getInputStream();
    }

    @Override
    public InputStream getErrorStream() {
      return running.getErrorStream();
    }

    @Override
    public int waitFor() throws InterruptedException {
      return running.waitFor();
    }

    @Override
    public int exitValue() {
      return running.exitValue();
    }

    @Override
    public void destroy() {
      running.destroy();
    }
  }

  // A child that the kernel has reaped, whose pid another process took before the JDK recorded
  // the exit: Process.isAlive still answers true, and the pid names the successor.
  // A process that names this pid and answers liveness through this handle, which may belong to
  // another process: a reaped child whose pid was taken, or a process the worker did not start.
  private static final class ProcessNamingPid extends Process {

    private final long pid;
    private final ProcessHandle handle;

    private ProcessNamingPid(long pid, ProcessHandle handle) {
      this.pid = pid;
      this.handle = handle;
    }

    @Override
    public long pid() {
      return pid;
    }

    @Override
    public boolean isAlive() {
      return true;
    }

    @Override
    public ProcessHandle toHandle() {
      return handle;
    }

    @Override
    public OutputStream getOutputStream() {
      return OutputStream.nullOutputStream();
    }

    @Override
    public InputStream getInputStream() {
      return InputStream.nullInputStream();
    }

    @Override
    public InputStream getErrorStream() {
      return InputStream.nullInputStream();
    }

    @Override
    public int waitFor() {
      return 0;
    }

    @Override
    public int exitValue() {
      return 0;
    }

    @Override
    public void destroy() {
      // The test never destroys a process that it did not start.
    }
  }

  private FfmpegProcess.FfmpegProcessBuilder ffmpegRunning(String script) {
    return FfmpegProcess.builder()
        .launcher(launcher)
        .pipeline(new FfmpegPipeline.SingleProcess(List.of("bash", "-c", script)))
        .jobAttemptId(UUID.randomUUID());
  }

  // The script writes its first line to its output once its trap is set.
  private static void awaitTheTrap(FfmpegProcess ffmpeg) throws IOException {
    var output = new BufferedReader(new InputStreamReader(ffmpeg.output(), StandardCharsets.UTF_8));
    assertThat(output.readLine()).isEqualTo("trapped");
  }

  // Ignoring SIGTERM survives the exec, as a hung FFmpeg ignores it, and sleep reads no command
  // from its standard input. The process has written its initialization segment by then.
  private Producer startedProducerIgnoringTermination() throws IOException {
    var recordingFile = Files.write(tempDir.resolve(ENCODED_RECORDING), bytesOf(ENCODED_RECORDING));
    var initializationSegmentLength =
        recording(ENCODED_RECORDING).initializationSegment().byteLength();
    var producer =
        producerRunning(
                "trap '' TERM; head -c " + initializationSegmentLength + " \"$0\"; exec sleep 60",
                recordingFile.toString())
            .gracePeriod(LONG_GRACE_PERIOD)
            .start();
    await().atMost(OUTCOME_LIMIT).until(() -> sink.acceptedNames().contains("init.mp4"));
    return producer;
  }

  // A producer whose FFmpeg is this bash script, with $0 bound to the argument.
  private Producer.ProducerBuilder producerRunning(String script, String argument) {
    return Producer.builder()
        .launcher(launcher)
        .pipeline(new FfmpegPipeline.SingleProcess(List.of("bash", "-c", script, argument)))
        .jobAttemptId(UUID.randomUUID())
        .intervals(SegmentIntervals.onPlainGrid(6))
        .startSequenceNumber(0)
        .gracePeriod(Duration.ofSeconds(5))
        .stallTimeout(Duration.ofMinutes(1))
        .encodedFrameRate(Optional.<OutputFrameRate>empty())
        .videoDecision(
            VideoDecisionFixtures.copyOf(RecordingFixtures.ENCODED_RECORDING_CODEC_STRING))
        .paddedAudioEnd(Optional.empty())
        .memoryBudget(SegmentMemoryBudget.forSlots(1))
        .pauses(new ProducerPauses())
        .sink(sink)
        .clock(MonotonicClock.system());
  }
}
