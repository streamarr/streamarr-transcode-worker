package com.streamarr.transcode.worker;

import com.streamarr.transcode.engine.Producer;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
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
 * earlier one. A pause ends at its own time limit at the latest, and the job attempt runs once no
 * reason is left.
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
  private final Set<ListedAttempt> runningWhileListed = new HashSet<>();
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
   * leaves out, and pauses each listed one that runs until its time limit, counted from now. The
   * reason decides what a new list changes for a job attempt that the earlier list paused.
   */
  synchronized void replaceList(
      @NonNull PauseSource source,
      @NonNull PauseReason reason,
      @NonNull Map<UUID, ReleaseDelay> limits) {
    endEach(
        listed -> listed.isListedBy(source, reason) && !limits.containsKey(listed.jobAttemptId()));
    limits.forEach((jobAttemptId, limit) ->
        applyLimit(new ListedAttempt(source, reason, jobAttemptId), limit));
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

  /**
   * Forgets every reason to pause a job attempt that stops or has ended, with its time limits. Its
   * producer continues FFmpeg by itself.
   */
  synchronized void forget(@NonNull UUID jobAttemptId) {
    runningWhileListed.removeIf(listed -> listed.jobAttemptId().equals(jobAttemptId));
    pauses.entrySet().stream()
        .filter(paused -> paused.getKey().jobAttemptId().equals(jobAttemptId))
        .toList()
        .forEach(paused -> {
          paused.getValue().release().cancel(false);
          pauses.remove(paused.getKey());
        });
  }

  // Guarded by this monitor.
  private void endEach(Predicate<ListedAttempt> ending) {
    runningWhileListed.removeIf(ending);
    pauses.keySet().stream().filter(ending).toList().forEach(this::end);
  }

  // Guarded by this monitor. A producer keeps one pause for each reason, whichever sources give it,
  // so that pause ends with the last of them.
  private void end(ListedAttempt listed) {
    var pause = pauses.remove(listed);
    pause.release().cancel(false);
    if (pauses.keySet().stream().noneMatch(listed::hasTheSameReasonAs)) {
      listed.reason().end(pause.producer());
    }
  }

  // Guarded by this monitor.
  private void applyLimit(ListedAttempt listed, ReleaseDelay limit) {
    if (runningWhileListed.contains(listed)) {
      return;
    }

    var current = pauses.get(listed);
    if (current != null) {
      moveTimeLimitEarlier(listed, current, limit);
      return;
    }

    listed
        .source()
        .runningProducer(listed.jobAttemptId())
        .filter(listed.reason()::tryBegin)
        .ifPresent(producer -> schedule(listed, producer, limit));
  }

  // Guarded by this monitor.
  private void moveTimeLimitEarlier(ListedAttempt listed, Pause current, ReleaseDelay limit) {
    if (!listed.reason().canALaterListEndItEarlier()
        || limit.nanos() >= current.release().getDelay(TimeUnit.NANOSECONDS)) {
      return;
    }

    current.release().cancel(false);
    schedule(listed, current.producer(), limit);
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

  // A time limit that was cancelled too late, because its pause ended or a list moved it, finds
  // another number and changes nothing.
  private synchronized void endAtItsTimeLimit(ListedAttempt listed, long number) {
    var pause = pauses.get(listed);
    if (pause == null || pause.number() != number) {
      return;
    }

    if (listed.reason().staysRunningWhileListed()) {
      runningWhileListed.add(listed);
    }

    end(listed);
  }

  /**
   * Ends the thread that ends pauses at their time limits, once every source has cleared its lists.
   * The next pause starts another.
   */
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

    boolean hasTheSameReasonAs(ListedAttempt other) {
      return reason == other.reason && jobAttemptId.equals(other.jobAttemptId);
    }
  }

  private record Pause(Producer producer, long number, ScheduledFuture<?> release) {}
}
