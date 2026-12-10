package com.streamarr.transcode.engine;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

// An FFmpeg run that never exits until it is killed. A bounded wait finds it still at work, and a
// wait without a bound ends only once it is killed, as do the reads of the output it keeps open.
final class HungFfmpegRun extends Process {

  private static final int KILLED_EXIT_CODE = 137;

  private final CountDownLatch killed = new CountDownLatch(1);
  private final boolean outputFails;
  private final boolean waitInterrupted;

  private HungFfmpegRun(boolean outputFails, boolean waitInterrupted) {
    this.outputFails = outputFails;
    this.waitInterrupted = waitInterrupted;
  }

  static HungFfmpegRun thatNeverExits() {
    return new HungFfmpegRun(false, false);
  }

  static HungFfmpegRun whoseOutputCannotBeRead() {
    return new HungFfmpegRun(true, false);
  }

  /** A run whose every wait the detection's interrupt ends. */
  static HungFfmpegRun whoseWaitIsInterrupted() {
    return new HungFfmpegRun(false, true);
  }

  @Override
  public OutputStream getOutputStream() {
    return OutputStream.nullOutputStream();
  }

  @Override
  public InputStream getInputStream() {
    return new InputStream() {
      @Override
      public int read() throws IOException {
        if (outputFails) {
          throw new IOException("The output cannot be read");
        }

        awaitKill();
        return -1;
      }
    };
  }

  @Override
  public InputStream getErrorStream() {
    return InputStream.nullInputStream();
  }

  @Override
  public int waitFor() throws InterruptedException {
    if (waitInterrupted) {
      throw new InterruptedException("Detection interrupted");
    }

    killed.await();
    return KILLED_EXIT_CODE;
  }

  @Override
  public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
    if (waitInterrupted) {
      throw new InterruptedException("Detection interrupted");
    }

    return !isAlive();
  }

  @Override
  public int exitValue() {
    if (isAlive()) {
      throw new IllegalThreadStateException("The run is still at work");
    }

    return KILLED_EXIT_CODE;
  }

  @Override
  public boolean isAlive() {
    return killed.getCount() > 0;
  }

  @Override
  public void destroy() {
    killed.countDown();
  }

  private void awaitKill() throws InterruptedIOException {
    try {
      killed.await();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted while the run kept its output open");
    }
  }
}
