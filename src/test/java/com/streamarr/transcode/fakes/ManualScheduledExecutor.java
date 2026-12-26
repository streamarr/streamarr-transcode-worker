package com.streamarr.transcode.fakes;

import com.streamarr.transcode.engine.MonotonicClock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * A scheduled executor whose time moves only when a test advances it, and the clock that reads that
 * time. A task runs on the thread that advances time past its delay, in the order of the times its
 * delays end. It schedules one-shot runnables only, which is all that the ends of pauses need.
 */
public final class ManualScheduledExecutor extends AbstractExecutorService
    implements ScheduledExecutorService, MonotonicClock {

  // A reading far from zero, as System.nanoTime() gives, so no code may treat zero as unset.
  private static final long FIRST_READING = 7_000_000_000_000L;

  // Guarded by this monitor.
  private final List<ManualTask> pending = new ArrayList<>();
  private long now;
  private boolean shutdown;

  /** Moves time forward and runs each task whose delay ends by then. */
  public void advance(Duration elapsed) {
    var until = Math.addExact(now(), elapsed.toNanos());
    for (var due = nextDue(until); due.isPresent(); due = nextDue(until)) {
      due.get().command().run();
    }

    synchronized (this) {
      now = until;
    }
  }

  private synchronized long now() {
    return now;
  }

  @Override
  public long nanoTime() {
    return FIRST_READING + now();
  }

  // Removes the earliest task whose delay ends by the given time, and moves time to its end.
  private synchronized Optional<ManualTask> nextDue(long until) {
    var due =
        pending.stream()
            .filter(task -> task.dueAt() <= until)
            .min(Comparator.comparingLong(ManualTask::dueAt));
    due.ifPresent(task -> {
      pending.remove(task);
      now = task.dueAt();
    });
    return due;
  }

  @Override
  public synchronized ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
    if (shutdown) {
      throw new RejectedExecutionException("the executor is shut down");
    }

    var delayNanos = unit.toNanos(delay);
    var dueAt = delayNanos > Long.MAX_VALUE - now ? Long.MAX_VALUE : now + delayNanos;
    var task = new ManualTask(command, dueAt);
    pending.add(task);
    return task;
  }

  @Override
  public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
    throw new UnsupportedOperationException("schedules one-shot runnables only");
  }

  @Override
  public ScheduledFuture<?> scheduleAtFixedRate(
      Runnable command, long initialDelay, long period, TimeUnit unit) {
    throw new UnsupportedOperationException("schedules one-shot runnables only");
  }

  @Override
  public ScheduledFuture<?> scheduleWithFixedDelay(
      Runnable command, long initialDelay, long delay, TimeUnit unit) {
    throw new UnsupportedOperationException("schedules one-shot runnables only");
  }

  @Override
  public void execute(Runnable command) {
    throw new UnsupportedOperationException("schedules one-shot runnables only");
  }

  @Override
  public synchronized void shutdown() {
    shutdown = true;
  }

  @Override
  public synchronized List<Runnable> shutdownNow() {
    shutdown = true;
    var unrun = pending.stream().map(ManualTask::command).toList();
    pending.clear();
    return unrun;
  }

  @Override
  public synchronized boolean isShutdown() {
    return shutdown;
  }

  @Override
  public synchronized boolean isTerminated() {
    return shutdown && pending.isEmpty();
  }

  @Override
  public boolean awaitTermination(long timeout, TimeUnit unit) {
    return isTerminated();
  }

  private final class ManualTask implements ScheduledFuture<Void> {

    private final Runnable command;
    private final long dueAt;

    private ManualTask(Runnable command, long dueAt) {
      this.command = command;
      this.dueAt = dueAt;
    }

    private Runnable command() {
      return command;
    }

    private long dueAt() {
      return dueAt;
    }

    @Override
    public long getDelay(TimeUnit unit) {
      return unit.convert(dueAt - now(), TimeUnit.NANOSECONDS);
    }

    @Override
    public int compareTo(Delayed other) {
      return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
      synchronized (ManualScheduledExecutor.this) {
        return pending.remove(this);
      }
    }

    @Override
    public boolean isCancelled() {
      throw new UnsupportedOperationException("reports a task's delay and cancels it only");
    }

    @Override
    public boolean isDone() {
      throw new UnsupportedOperationException("reports a task's delay and cancels it only");
    }

    @Override
    public Void get() {
      throw new UnsupportedOperationException("reports a task's delay and cancels it only");
    }

    @Override
    public Void get(long timeout, TimeUnit unit) {
      throw new UnsupportedOperationException("reports a task's delay and cancels it only");
    }
  }
}
