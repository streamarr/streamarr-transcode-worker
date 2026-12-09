package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("UnitTest")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
@DisplayName("Standard Error Drainer Tests")
class StderrDrainerTest {

  // Longer than the class timeout, so a drain thread that never ends fails the test.
  private static final Duration UNTIL_END_OF_STREAM = Duration.ofMinutes(2);

  // The open stream never ends, so any wait expires; a short one keeps the test fast.
  private static final Duration UNTIL_TIMEOUT = Duration.ofMillis(50);

  private static final String FRAMECRC_OF_ONE_STREAM =
      """
      Stream mapping:
        Stream #0:3 -> #1:0 (copy)
      #tb 0: 1/1000
      0,     5000,     5000,       40,     1000, 0x0a1b2c3d
      """;

  private static final ChosenSourceStreams NO_CHOSEN_SOURCE_STREAMS =
      new ChosenSourceStreams(List.of(), List.of());

  @Test
  @DisplayName(
      "Should keep the framecrc of the source's streams out of the recent output and return the"
          + " streams it shows when the stream closes")
  void shouldKeepTheFramecrcOutOfTheRecentOutputAndReturnTheStreamsItShowsWhenTheStreamCloses() {
    var errorOutput =
        """
        Stream mapping:
          Stream #0:3 -> #1:0 (copy)
        #tb 0: 1/1000
        0,     5000,     5000,       40,     1000, 0x0a1b2c3d
        [out#1/framecrc @ 0x7f8] video:1KiB audio:0KiB
        """;

    try (var drainer =
        new StderrDrainer(new ByteArrayInputStream(errorOutput.getBytes(StandardCharsets.UTF_8)))) {
      assertThat(drainer.chosenSourceStreams().observed())
          .containsExactly(
              ObservedSourceStream.builder()
                  .sourceIndex(3)
                  .lastStart(MediaTime.of(Duration.ofSeconds(5)))
                  .end(MediaTime.of(Duration.ofMillis(5_040)))
                  .lastKeyframeStart(Optional.of(MediaTime.of(Duration.ofSeconds(5))))
                  .build());
      assertThat(drainer.awaitRecentOutput(UNTIL_END_OF_STREAM))
          .containsExactly(
              "Stream mapping:",
              "  Stream #0:3 -> #1:0 (copy)",
              "[out#1/framecrc @ 0x7f8] video:1KiB audio:0KiB");
    }
  }

  @Test
  @DisplayName(
      "Should show no chosen source streams when the error output stays open past the wait for its"
          + " end")
  void shouldShowNoChosenSourceStreamsWhenTheErrorOutputStaysOpenPastTheWaitForItsEnd()
      throws Exception {
    var output = new PipedOutputStream();
    var input = new PipedInputStream(output);

    try (var drainer = new StderrDrainer(input)) {
      output.write(FRAMECRC_OF_ONE_STREAM.getBytes(StandardCharsets.UTF_8));
      output.flush();

      assertThat(drainer.chosenSourceStreams()).isEqualTo(NO_CHOSEN_SOURCE_STREAMS);
    }
  }

  @Test
  @DisplayName("Should show no chosen source streams when reading the error output fails")
  void shouldShowNoChosenSourceStreamsWhenReadingTheErrorOutputFails() {
    var closedAfterTheFramecrc =
        new SequenceInputStream(
            new ByteArrayInputStream(FRAMECRC_OF_ONE_STREAM.getBytes(StandardCharsets.UTF_8)),
            new InputStream() {
              @Override
              public int read() throws IOException {
                throw new IOException("Stream closed");
              }
            });

    try (var drainer = new StderrDrainer(closedAfterTheFramecrc)) {
      assertThat(drainer.chosenSourceStreams()).isEqualTo(NO_CHOSEN_SOURCE_STREAMS);
    }
  }

  @Test
  @DisplayName("Should return every line written when the stream closes")
  void shouldReturnEveryLineWrittenWhenTheStreamCloses() throws Exception {
    var output = new PipedOutputStream();
    var input = new PipedInputStream(output);

    try (var drainer = new StderrDrainer(input)) {
      output.write("line1\nline2\nline3\n".getBytes(StandardCharsets.UTF_8));
      output.flush();
      output.close();

      assertThat(drainer.awaitRecentOutput(UNTIL_END_OF_STREAM))
          .containsExactly("line1", "line2", "line3");
    }
  }

  @Test
  @DisplayName("Should return the lines read so far when the stream stays open past the timeout")
  void shouldReturnTheLinesReadSoFarWhenTheStreamStaysOpenPastTheTimeout() throws Exception {
    var input = new OpenStderr("line1\nline2\n");

    try (var drainer = new StderrDrainer(input)) {
      input.awaitDrainedToEnd();

      assertThat(drainer.awaitRecentOutput(UNTIL_TIMEOUT)).containsExactly("line1", "line2");
    }
  }

  @Test
  @DisplayName("Should return empty list when stream is empty")
  void shouldReturnEmptyListWhenStreamIsEmpty() {
    var input = new ByteArrayInputStream(new byte[0]);

    try (var drainer = new StderrDrainer(input)) {
      assertThat(drainer.awaitRecentOutput(UNTIL_END_OF_STREAM)).isEmpty();
    }
  }

  @Test
  @DisplayName("Should retain only the most recent lines when output exceeds the buffer capacity")
  void shouldRetainOnlyTheMostRecentLinesWhenOutputExceedsTheBufferCapacity() {
    var lines =
        IntStream.rangeClosed(0, StderrDrainer.CAPACITY).mapToObj(index -> "line" + index).toList();
    var input =
        new ByteArrayInputStream(
            (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));

    try (var drainer = new StderrDrainer(input)) {
      // No retry loop: awaiting is the contract — the read must not race the drain thread.
      assertThat(drainer.awaitRecentOutput(UNTIL_END_OF_STREAM))
          .containsExactlyElementsOf(lines.subList(1, lines.size()));
    }
  }

  // The worker reads an attempt's hardware fault from the error output of its failure, and FFmpeg
  // can print the hardware decoder's reason more than 2000 characters before the end (ADR 0044).
  @Test
  @DisplayName(
      "Should hold every line the drain kept in the failure's error output and the end of it in the"
          + " detail when the error output is longer than 2000 characters")
  void shouldHoldEveryKeptLineInTheErrorOutputAndItsEndInTheDetailWhenTheOutputIsLong() {
    var lines =
        IntStream.range(0, StderrDrainer.CAPACITY)
            .mapToObj(index -> "line " + index + " " + "x".repeat(20))
            .toList();
    var errorOutput = String.join("\n", lines);
    var input = new ByteArrayInputStream((errorOutput + "\n").getBytes(StandardCharsets.UTF_8));

    try (var drainer = new StderrDrainer(input)) {
      var failure = drainer.exitFailure("FFmpeg", 1);

      assertThat(failure.reason()).isEqualTo(ProducerFailure.PROCESS_EXITED_WITH_ERROR);
      assertThat(failure.errorOutput()).isEqualTo(errorOutput);
      assertThat(failure.detail())
          .isEqualTo(
              "FFmpeg exited with exit code 1: "
                  + errorOutput.substring(errorOutput.length() - 2000));
    }
  }

  @Test
  @DisplayName("Should allow idempotent close")
  void shouldAllowIdempotentClose() {
    var input = new ByteArrayInputStream("line\n".getBytes(StandardCharsets.UTF_8));
    var drainer = new StderrDrainer(input);

    assertThatNoException()
        .isThrownBy(
            () -> {
              drainer.close();
              drainer.close();
              drainer.close();
            });
  }

  /**
   * Serves its text, then blocks like a stderr pipe whose writer never closes. A reader asks for
   * more bytes only after it has returned every line it holds, so that request marks the point
   * where the drainer has buffered all the text.
   */
  private static final class OpenStderr extends InputStream {

    private final ByteArrayInputStream text;
    private final CountDownLatch drainedToEnd = new CountDownLatch(1);
    private final CountDownLatch neverClosed = new CountDownLatch(1);

    OpenStderr(String text) {
      this.text = new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    void awaitDrainedToEnd() throws InterruptedException {
      drainedToEnd.await();
    }

    @Override
    public int read() throws IOException {
      var single = new byte[1];
      return read(single, 0, 1) < 0 ? -1 : single[0] & 0xFF;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
      if (text.available() > 0) {
        return text.read(bytes, offset, length);
      }

      drainedToEnd.countDown();
      try {
        neverClosed.await();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException("stderr read interrupted");
      }

      return -1;
    }
  }
}
