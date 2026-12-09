package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.AttemptOutcome.Failed;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import lombok.extern.slf4j.Slf4j;

@Slf4j
final class StderrDrainer implements AutoCloseable {

  static final int CAPACITY = 200;
  private static final Duration EXIT_DETAIL_WAIT = Duration.ofSeconds(1);
  private static final int EXIT_DETAIL_LIMIT = 2000;
  private static final ChosenSourceStreams NOTHING_SHOWN =
      new ChosenSourceStreams(List.of(), List.of());

  private final CircularLineBuffer buffer = new CircularLineBuffer(CAPACITY);
  private final SourceStreamObservation sourceStreams = new SourceStreamObservation();
  private final Thread drainThread;
  private volatile boolean readToTheEnd;

  StderrDrainer(InputStream errorStream) {
    this.drainThread = Thread.ofVirtual().name("stderr-drainer").start(() -> drain(errorStream));
  }

  private void drain(InputStream errorStream) {
    try (var reader =
        new BufferedReader(new InputStreamReader(errorStream, StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        addUnlessFramecrc(line);
      }

      readToTheEnd = true;
    } catch (Exception e) {
      log.debug("Stderr drain thread terminated: {}", e.getMessage());
    }
  }

  // The framecrc of the chosen source streams stays out of the diagnostics.
  private void addUnlessFramecrc(String line) {
    if (!sourceStreams.tryRead(line)) {
      buffer.add(line);
    }
  }

  /**
   * The chosen source streams that the error output's framecrc showed, once FFmpeg has exited: the
   * drain reads to the end of the error output first, waiting at most a second. The framecrc shows
   * no stream when the drain has not reached that end, because the framecrc may then lack the
   * records that FFmpeg wrote as FFmpeg ended.
   */
  ChosenSourceStreams chosenSourceStreams() {
    awaitRecentOutput(EXIT_DETAIL_WAIT);
    if (!readToTheEnd) {
      return NOTHING_SHOWN;
    }

    return sourceStreams.chosenStreams();
  }

  /**
   * Waits (bounded by {@code timeout}) for the drain thread to reach end of stream before reading,
   * so a dead process's stderr tail is fully captured instead of raced. On timeout the lines
   * captured so far are returned.
   */
  List<String> awaitRecentOutput(Duration timeout) {
    try {
      drainThread.join(timeout);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }

    return buffer.getLines();
  }

  /**
   * The failure of a process that exited with an error. Its detail names the process and its exit
   * code, followed by the end of its error output, where FFmpeg reports why it failed. Its error
   * output holds every line that the drain kept: FFmpeg can print the hardware decoder's reason
   * more than 2000 characters before the end.
   */
  Failed exitFailure(String process, int exitCode) {
    var recentErrorOutput = String.join("\n", awaitRecentOutput(EXIT_DETAIL_WAIT));
    var tailStart = Math.max(0, recentErrorOutput.length() - EXIT_DETAIL_LIMIT);
    return new Failed(
        ProducerFailure.PROCESS_EXITED_WITH_ERROR,
        process
            + " exited with exit code "
            + exitCode
            + ": "
            + recentErrorOutput.substring(tailStart),
        recentErrorOutput);
  }

  @Override
  public void close() {
    drainThread.interrupt();
  }
}
