package com.streamarr.transcode.engine;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Detects an encoder stall: FFmpeg writing nothing to its standard output for the stall timeout
 * while the producer reads it. The producer pauses the watchdog while its reader waits for the
 * producer rather than for FFmpeg and while the worker pauses FFmpeg, and ends it once the attempt
 * no longer needs watching. Pauses may overlap, and watching resumes once every pause has ended.
 *
 * <p>A watchdog that also watches FFmpeg's reading counts the bytes that FFmpeg reads as progress:
 * such an FFmpeg has stalled once it has neither written nor, as far as the samples show, read for
 * the stall timeout. The watchdog samples the bytes read only while it watches, several times
 * within the stall timeout, and dates bytes that a sample finds to that sample. So an FFmpeg that a
 * sample finds reading never stalls sooner than the stall timeout after that sample, even when the
 * system runs the sample late. An FFmpeg that stops reading stalls within the stall timeout plus
 * one sample interval of its last read.
 *
 * <p>A sample comes from a file, so the watchdog holds no lock while it reads one, and a pause
 * never waits for it. The watchdog drops a sample that a pause overlapped and takes another one
 * once no pause lasts, as if the pause had begun before the sample.
 */
final class StallWatchdog {

  private static final int READ_SAMPLES_PER_STALL_TIMEOUT = 10;
  // The worker reports an attempt's progress to the server once a second.
  private static final Duration LONGEST_READ_SAMPLE_INTERVAL = Duration.ofSeconds(1);

  private final Duration stallTimeout;
  private final boolean watchesReads;
  private final Supplier<OptionalLong> bytesRead;
  private final long readSampleIntervalNanos;

  // When FFmpeg last wrote output, or the reader last resumed reading.
  private volatile long lastOutputNanos = System.nanoTime();
  // The bytes read that the latest sample found; 0 before any sample found a count.
  private volatile long sampledBytesRead;

  // Guarded by this monitor.
  private int pauses;
  private boolean ended;
  private long lastReadNanos = lastOutputNanos;
  private long nextLookNanos = lastOutputNanos;
  // Whether a pause began since the latest look at FFmpeg started.
  private boolean pausedDuringLook;

  StallWatchdog(Duration stallTimeout) {
    this(stallTimeout, false, OptionalLong::empty);
  }

  /**
   * A watchdog for an FFmpeg whose reading counts as progress too.
   *
   * @param bytesRead the bytes that FFmpeg has read so far, which grow only while it reads; empty
   *     while no count is known
   */
  static StallWatchdog watchingReads(Duration stallTimeout, Supplier<OptionalLong> bytesRead) {
    return new StallWatchdog(stallTimeout, true, bytesRead);
  }

  private StallWatchdog(
      Duration stallTimeout, boolean watchesReads, Supplier<OptionalLong> bytesRead) {
    this.stallTimeout = stallTimeout;
    this.watchesReads = watchesReads;
    this.bytesRead = bytesRead;
    this.readSampleIntervalNanos =
        Math.min(
            stallTimeout.dividedBy(READ_SAMPLES_PER_STALL_TIMEOUT).toNanos(),
            LONGEST_READ_SAMPLE_INTERVAL.toNanos());
  }

  /** Whether the bytes that FFmpeg reads count as its progress too. */
  boolean watchesReads() {
    return watchesReads;
  }

  /** The bytes read that the latest sample found; 0 for a watchdog that watches no reading. */
  long sampledBytesRead() {
    return sampledBytesRead;
  }

  /** FFmpeg's standard output, noting when each byte arrives. */
  InputStream watch(InputStream output) {
    return new WatchedOutput(output);
  }

  synchronized void pause() {
    pauses++;
    pausedDuringLook = true;
  }

  /** Ends one pause, and resumes watching once none lasts, counting the stall timeout afresh. */
  synchronized void resume() {
    pauses--;
    if (pauses == 0) {
      lastOutputNanos = System.nanoTime();
      nextLookNanos = lastOutputNanos;
      notifyAll();
    }
  }

  synchronized void end() {
    ended = true;
    notifyAll();
  }

  /**
   * Returns true once FFmpeg has written nothing, and read nothing that the watchdog counts, for
   * the stall timeout while the watchdog was neither paused nor ended, and false once it ends.
   * Nothing interrupts the producer's watchdog thread; an interrupt ends the watch.
   */
  boolean awaitStall() {
    while (tryAwaitNextLook()) {
      var sampled = bytesRead.get();
      if (isStalledAt(sampled)) {
        return true;
      }
    }

    return false;
  }

  // Waits until FFmpeg is due for the next look and no pause lasts. False once the watch has ended
  // or an interrupt ends it.
  private synchronized boolean tryAwaitNextLook() {
    try {
      while (!ended && (pauses > 0 || untilNextLook() > 0)) {
        awaitChange();
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return false;
    }

    pausedDuringLook = false;
    return !ended;
  }

  // Holds this monitor. Returns once a pause or the watch has ended or the next look is due, and
  // sometimes sooner.
  @SuppressWarnings({"java:S2273", "java:S2274"}) // Called in tryAwaitNextLook's loop.
  private void awaitChange() throws InterruptedException {
    if (pauses > 0) {
      wait();
      return;
    }

    TimeUnit.NANOSECONDS.timedWait(this, untilNextLook());
  }

  // Holds this monitor.
  private long untilNextLook() {
    return nextLookNanos - System.nanoTime();
  }

  // Whether FFmpeg has neither written nor, as far as the samples show, read for the stall timeout.
  // Plans the next look when it has not.
  private synchronized boolean isStalledAt(OptionalLong sampled) {
    if (ended || pausedDuringLook) {
      return false;
    }

    dateBytesRead(sampled);
    var now = System.nanoTime();
    var silence = Math.min(now - lastOutputNanos, now - lastReadNanos);
    nextLookNanos = now + untilTheNextLook(stallTimeout.toNanos() - silence);
    return silence >= stallTimeout.toNanos();
  }

  // Holds this monitor.
  private void dateBytesRead(OptionalLong sampled) {
    if (sampled.orElse(sampledBytesRead) > sampledBytesRead) {
      sampledBytesRead = sampled.getAsLong();
      lastReadNanos = System.nanoTime();
    }
  }

  private long untilTheNextLook(long untilStalled) {
    if (!watchesReads) {
      return untilStalled;
    }

    return Math.min(untilStalled, readSampleIntervalNanos);
  }

  private final class WatchedOutput extends FilterInputStream {

    private WatchedOutput(InputStream output) {
      super(output);
    }

    @Override
    public int read() throws IOException {
      var value = super.read();
      if (value >= 0) {
        lastOutputNanos = System.nanoTime();
      }

      return value;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      var read = super.read(buffer, offset, length);
      if (read > 0) {
        lastOutputNanos = System.nanoTime();
      }

      return read;
    }
  }
}
