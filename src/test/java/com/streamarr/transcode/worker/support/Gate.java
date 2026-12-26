package com.streamarr.transcode.worker.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** A place where the first thread that arrives waits until the test opens it. */
public final class Gate {

  private static final int ARRIVAL_LIMIT_SECONDS = 10;

  private final AtomicBoolean passed = new AtomicBoolean();
  private final CountDownLatch arrived = new CountDownLatch(1);
  private final CountDownLatch opened = new CountDownLatch(1);

  /** A gate that holds no thread. */
  public static Gate standingOpen() {
    var gate = new Gate();
    gate.open();
    return gate;
  }

  public void pass() {
    if (passed.getAndSet(true)) {
      return;
    }

    arrived.countDown();
    try {
      opened.await();
    } catch (InterruptedException interruption) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted at the closed gate", interruption);
    }
  }

  public void awaitArrival() throws InterruptedException {
    assertThat(arrived.await(ARRIVAL_LIMIT_SECONDS, TimeUnit.SECONDS))
        .as("a thread reached the gate")
        .isTrue();
  }

  public void open() {
    opened.countDown();
  }
}
