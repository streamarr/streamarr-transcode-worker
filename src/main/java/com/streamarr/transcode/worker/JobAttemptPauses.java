package com.streamarr.transcode.worker;

import com.streamarr.transcode.engine.Producer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * The one owner of every reason to pause a job attempt, for all worker sessions together (ADR
 * 0137). Each source has one list of job attempts for each reason, and a new list replaces the
 * earlier one. A pause ends at its own time limit at the latest.
 *
 * <p>Locks are taken in one order: the worker's monitor, this monitor, and then a producer's lock.
 * The thread that ends pauses at their time limits starts at this monitor, so it never waits for
 * the worker's. Nothing waits for a process, a file or the network under this monitor.
 */
@RequiredArgsConstructor
final class JobAttemptPauses implements AutoCloseable {

  // Each executor that it gives ends pauses at their time limits until close() shuts it down.
  private final @NonNull Supplier<ScheduledExecutorService> releaseThreads;

  // Guarded by this monitor.
  private final Map<ListedAttempt, Pause> pauses = new LinkedHashMap<>();
  private long begun;
  // Null until the first pause needs it, and again after close().
  private ScheduledExecutorService releases;

  // Its own thread, so that no other task of the worker delays the end of a pause. It lives as long
  // as the worker, so it drops the task of a pause that ended early at once.
  static ScheduledThreadPoolExecutor releaseThread() {
    var releases =
        new ScheduledThreadPoolExecutor(1, Thread.ofVirtual().name("pause-releases").factory());
    releases.setRemoveOnCancelPolicy(true);
    return releases;
  }

  /**
   * Replaces the source's list for the reason: ends its pause of each job attempt that the new list
   * leaves out, and pauses each listed one that runs until its time limit, counted from now. A job
   * attempt that is still paused keeps the time limit that it has.
   */
  synchronized void replaceList(
      @NonNull PauseSource source,
      @NonNull PauseReason reason,
      @NonNull Map<UUID, ReleaseDelay> limits) {
    endEach(
        listed -> listed.isListedBy(source, reason) && !limits.containsKey(listed.jobAttemptId()));
    limits.forEach(
        (jobAttemptId, limit) -> begin(new ListedAttempt(source, reason, jobAttemptId), limit));
  }

  /** Ends each pause that the source's list for the reason began, and drops the list. */
  synchronized void clearList(@NonNull PauseSource source, @NonNull PauseReason reason) {
    endEach(listed -> listed.isListedBy(source, reason));
  }

  /** Ends each pause that the source began, reason by reason, and drops its lists. */
  synchronized void clearEveryList(@NonNull PauseSource source) {
    for (var reason : PauseReason.values()) {
      clearList(source, reason);
    }
  }

  // Guarded by this monitor.
  private void endEach(Predicate<ListedAttempt> ending) {
    pauses.keySet().stream().filter(ending).toList().forEach(this::end);
  }

  // Guarded by this monitor.
  private void end(ListedAttempt listed) {
    var pause = pauses.remove(listed);
    pause.release().cancel(false);
    listed.reason().end(pause.producer());
  }

  // Guarded by this monitor.
  private void begin(ListedAttempt listed, ReleaseDelay limit) {
    if (pauses.containsKey(listed)) {
      return;
    }

    listed
        .source()
        .runningProducer(listed.jobAttemptId())
        .filter(listed.reason()::tryBegin)
        .ifPresent(producer -> schedule(listed, producer, limit));
  }

  // Guarded by this monitor.
  private void schedule(ListedAttempt listed, Producer producer, ReleaseDelay limit) {
    if (releases == null) {
      releases = releaseThreads.get();
    }

    var number = ++begun;
    var release =
        releases.schedule(
            () -> endAtItsTimeLimit(listed, number), limit.nanos(), TimeUnit.NANOSECONDS);
    pauses.put(listed, new Pause(producer, number, release));
  }

  // The time limit of an earlier pause, which ended before it, finds the later pause and leaves it.
  private synchronized void endAtItsTimeLimit(ListedAttempt listed, long number) {
    var pause = pauses.get(listed);
    if (pause == null || pause.number() != number) {
      return;
    }

    end(listed);
  }

  /** Cancels every time limit that is left; the worker stops the job attempts that it runs. */
  @Override
  public synchronized void close() {
    if (releases == null) {
      return;
    }

    releases.shutdownNow();
    releases = null;
  }

  private record ListedAttempt(PauseSource source, PauseReason reason, UUID jobAttemptId) {

    boolean isListedBy(PauseSource otherSource, PauseReason otherReason) {
      return source == otherSource && reason == otherReason;
    }
  }

  private record Pause(Producer producer, long number, ScheduledFuture<?> release) {}
}
