package com.streamarr.transcode.worker;

import com.streamarr.transcode.engine.Producer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import lombok.NonNull;

/**
 * The job attempts that a worker session holds back because they run far ahead of their viewers
 * (ADR 0044, hold-back). Each hold-back replaces the previous one's attempts, and each held attempt
 * resumes at its release time, or at an earlier one that a later hold-back listing it sets. An
 * attempt whose hold ended at its release time stays unheld until a hold-back leaves it out, since
 * a hold-back sent before that time can arrive after it.
 */
final class HoldBacks implements AutoCloseable {

  private final ScheduledExecutorService releases;

  // Guarded by this monitor.
  private final Map<UUID, HeldAttempt> held = new HashMap<>();
  private final Set<UUID> releasedAtTheirTime = new HashSet<>();
  private long holds;

  /** Schedules each release on {@code releases}, which {@link #close()} shuts down. */
  HoldBacks(@NonNull ScheduledExecutorService releases) {
    this.releases = releases;
  }

  // Its own thread, so that no task that waits for the worker's monitor delays a release.
  static ScheduledExecutorService releaseThread() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofVirtual().name("hold-back-releases").factory());
  }

  /**
   * Holds back each listed attempt that runs until its release time, counted from now, and resumes
   * each held attempt that is not listed.
   */
  synchronized void holdBack(
      @NonNull Map<UUID, ReleaseDelay> releaseAfter,
      @NonNull Function<UUID, Optional<Producer>> runningProducers) {
    releaseEachBut(releaseAfter.keySet());
    releaseAfter.forEach(
        (attemptId, after) -> {
          if (!releasedAtTheirTime.contains(attemptId)) {
            hold(attemptId, after, runningProducers);
          }
        });
  }

  /** Resumes every held attempt. */
  synchronized void releaseEvery() {
    releaseEachBut(Set.of());
  }

  // Guarded by this monitor. An attempt whose hold ended at its release time stays unheld only
  // while hold-backs keep listing it.
  private void releaseEachBut(Set<UUID> kept) {
    var released = held.entrySet().iterator();
    while (released.hasNext()) {
      var entry = released.next();
      if (!kept.contains(entry.getKey())) {
        entry.getValue().release().cancel(false);
        entry.getValue().producer().releaseHeldFfmpeg();
        released.remove();
      }
    }

    releasedAtTheirTime.retainAll(kept);
  }

  // Guarded by this monitor. Listing a held attempt again only moves its release earlier: a
  // command that arrives late must not extend a hold while the viewer's lead runs down.
  private void hold(
      UUID attemptId,
      ReleaseDelay releaseAfter,
      Function<UUID, Optional<Producer>> runningProducers) {
    var current = held.get(attemptId);
    if (current != null) {
      moveReleaseEarlier(attemptId, current, releaseAfter);
      return;
    }

    runningProducers
        .apply(attemptId)
        .filter(Producer::holdBackFfmpeg)
        .ifPresent(producer -> schedule(attemptId, producer, releaseAfter));
  }

  // Guarded by this monitor.
  private void moveReleaseEarlier(UUID attemptId, HeldAttempt current, ReleaseDelay releaseAfter) {
    if (releaseAfter.nanos() >= current.release().getDelay(TimeUnit.NANOSECONDS)) {
      return;
    }

    current.release().cancel(false);
    schedule(attemptId, current.producer(), releaseAfter);
  }

  // Guarded by this monitor.
  private void schedule(UUID attemptId, Producer producer, ReleaseDelay releaseAfter) {
    var hold = ++holds;
    var release =
        releases.schedule(
            () -> release(attemptId, hold), releaseAfter.nanos(), TimeUnit.NANOSECONDS);
    held.put(attemptId, new HeldAttempt(producer, hold, release));
  }

  // A release that a later hold-back moved finds the later hold and leaves it.
  private synchronized void release(UUID attemptId, long hold) {
    var current = held.get(attemptId);
    if (current == null || current.hold() != hold) {
      return;
    }

    held.remove(attemptId);
    releasedAtTheirTime.add(attemptId);
    current.producer().releaseHeldFfmpeg();
  }

  /** Cancels every pending release; the worker stops the attempts that the session ran. */
  @Override
  public void close() {
    releases.shutdownNow();
  }

  private record HeldAttempt(Producer producer, long hold, ScheduledFuture<?> release) {}
}
