package com.streamarr.transcode.engine.subtitle;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.streamarr.transcode.engine.ProcessLauncher;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/** Runs the processes of one extraction attempt, one at a time. */
@RequiredArgsConstructor
final class ExtractionProcesses {

  private static final int DIAGNOSTIC_LINES = 20;
  private static final int READ_SIZE = 64 * 1024;

  @NonNull private final ProcessLauncher launcher;
  @NonNull private final UUID attemptId;

  /**
   * Runs the process to its exit. An interrupt destroys the process and ends the run with the
   * {@link InterruptedException}; a process that cannot start ends it with a {@link
   * SubtitleExtractionException}.
   */
  ProcessOutcome run(@NonNull ProcessRun run) throws InterruptedException {
    if (Thread.interrupted()) {
      throw new InterruptedException("the extraction was interrupted before " + run.command());
    }

    var process = launch(run);
    var output = new BoundedOutput(process, run.outputLimit());
    var errors = new ErrorOutput(run.errorLines());
    int exitCode;
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      threads.execute(output::read);
      threads.execute(() -> errors.read(process));
      threads.execute(() -> write(process, run.input()));
      exitCode = awaitExit(process);
    }

    return new ProcessOutcome(exitCode, output.bytes(), output.exceeded(), errors.diagnostic());
  }

  private Process launch(ProcessRun run) {
    try {
      return launcher.launch(run.command(), attemptId);
    } catch (IOException e) {
      throw new SubtitleExtractionException("Could not start " + run.command(), e);
    }
  }

  private static int awaitExit(Process process) throws InterruptedException {
    try {
      return process.waitFor();
    } catch (InterruptedException e) {
      process.destroyForcibly();
      throw e;
    }
  }

  // A process that exits without reading its whole input breaks the pipe; its exit decides.
  private static void write(Process process, ByteBuffer input) {
    try (var stdin = Channels.newChannel(process.getOutputStream())) {
      stdin.write(input.duplicate());
    } catch (IOException _) {
      // The exit code and error output report why the process stopped reading.
    }
  }

  private static final class BoundedOutput {
    private final Process process;
    private final long limit;
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private boolean exceeded;

    BoundedOutput(Process process, long limit) {
      this.process = process;
      this.limit = limit;
    }

    void read() {
      try (var stdout = process.getInputStream()) {
        readWithinLimit(stdout);
      } catch (IOException _) {
        // A destroyed process closes its output; the exit code reports the failure.
      }
    }

    private void readWithinLimit(InputStream stdout) throws IOException {
      var buffer = new byte[READ_SIZE];
      for (var read = stdout.read(buffer); read >= 0; read = stdout.read(buffer)) {
        if (!keptWithinLimit(buffer, read)) {
          process.destroyForcibly();
          return;
        }
      }
    }

    private synchronized boolean keptWithinLimit(byte[] buffer, int read) {
      if (bytes.size() + (long) read > limit) {
        exceeded = true;
        return false;
      }

      bytes.write(buffer, 0, read);
      return true;
    }

    synchronized ByteBuffer bytes() {
      return ByteBuffer.wrap(bytes.toByteArray());
    }

    synchronized boolean exceeded() {
      return exceeded;
    }
  }

  @RequiredArgsConstructor
  private static final class ErrorOutput {
    private final Consumer<String> errorLines;
    private final Deque<String> lastLines = new ArrayDeque<>();

    void read(Process process) {
      try (var reader =
          new BufferedReader(new InputStreamReader(process.getErrorStream(), UTF_8))) {
        var line = reader.readLine();
        while (line != null) {
          add(line);
          line = reader.readLine();
        }
      } catch (IOException _) {
        // A destroyed process closes its error output; the lines read so far remain.
      }
    }

    private synchronized void add(String line) {
      errorLines.accept(line);
      lastLines.addLast(line);
      if (lastLines.size() > DIAGNOSTIC_LINES) {
        lastLines.removeFirst();
      }
    }

    synchronized String diagnostic() {
      return String.join("\n", lastLines);
    }
  }
}
