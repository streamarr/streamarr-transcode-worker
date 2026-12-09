package com.streamarr.transcode.engine;

import java.util.concurrent.TimeUnit;

// An FFmpeg run that writes nothing and never exits until it is killed; or one whose wait the
// detection's interrupt ends.
final class HungFfmpegRun extends FakeProcess {

  private final boolean interrupted;
  private boolean alive = true;

  private HungFfmpegRun(boolean interrupted) {
    super("", 0);
    this.interrupted = interrupted;
  }

  static HungFfmpegRun thatNeverExits() {
    return new HungFfmpegRun(false);
  }

  static HungFfmpegRun whoseWaitIsInterrupted() {
    return new HungFfmpegRun(true);
  }

  @Override
  public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
    if (interrupted) {
      throw new InterruptedException("Detection interrupted");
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
