package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The timeout abandons the test's thread, because an interrupt ends no wait for a monitor. */
@Tag("UnitTest")
@DisplayName("Stall Watchdog Tests")
@Timeout(value = 1, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StallWatchdogTest {

  // Has always passed by the time that another thread has asked for a count.
  private static final Duration PASSED_AT_ONCE = Duration.ofNanos(10);

  @Test
  @DisplayName("Should find no stall when the watch ends while a count of the read bytes is stuck")
  void shouldFindNoStallWhenTheWatchEndsWhileACountOfTheReadBytesIsStuck() throws Exception {
    var count = new StuckCount();
    var watchdog = StallWatchdog.watchingReads(PASSED_AT_ONCE, count);
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      var stalled = threads.submit(watchdog::awaitStall);
      count.asked.await();

      watchdog.end();

      count.answered.countDown();
      assertThat(stalled.get()).isFalse();
    }
  }

  /** Finds no byte read, and answers only once the test lets it. */
  private static final class StuckCount implements Supplier<OptionalLong> {

    private final CountDownLatch asked = new CountDownLatch(1);
    private final CountDownLatch answered = new CountDownLatch(1);

    @Override
    public OptionalLong get() {
      asked.countDown();
      try {
        answered.await();
      } catch (InterruptedException interruption) {
        Thread.currentThread().interrupt();
        throw new AssertionError("Interrupted while the count was stuck", interruption);
      }

      return OptionalLong.of(0);
    }
  }
}
