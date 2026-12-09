package com.streamarr.transcode.engine;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

// An FFmpeg run that writes its output and exits after its run time, on the clock of a bounded
// wait for it: a wait whose bound is at least the run time sees it exit, and a shorter one finds
// it still at work.
final class LongFfmpegRun extends FakeProcess {

  private final Duration runTime;
  private boolean alive = true;

  LongFfmpegRun(byte[] output, Duration runTime) {
    super(output, 0);
    this.runTime = runTime;
  }

  @Override
  public boolean waitFor(long timeout, TimeUnit unit) {
    if (unit.toNanos(timeout) >= runTime.toNanos()) {
      alive = false;
    }

    return !alive;
  }

  @Override
  public boolean isAlive() {
    return alive;
  }

  @Override
  public void destroy() {
    alive = false;
  }
}
