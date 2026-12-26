package com.streamarr.transcode.worker;

import com.streamarr.transcode.engine.MonotonicClock;
import com.streamarr.transcode.engine.Producer;
import com.streamarr.transcode.worker.StoredMedia.Lead;
import com.streamarr.transcode.worker.TrackedAttempt.RunningAttempt;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;

/**
 * The one owner of every reason to pause a job attempt, for all worker sessions together (ADR
 * 0137). It chooses itself among the job attempts whose server instances send viewer status. A
 * server instance that sends none lists the job attempts to pause instead: it has one list for each
 * reason, and a new list replaces the earlier one. A pause ends at its own time limit at the
 * latest.
 *
 * <p>Locks are taken in one order: the worker's monitor, this monitor, and then a producer's lock.
 * The thread that ends pauses at their time limits starts at this monitor, so it never waits for
 * the worker's. Nothing waits for a process, a file or the network under this monitor.
 */
final class JobAttemptPauses implements AutoCloseable {

  private final Supplier<ScheduledExecutorService> releaseThreads;
  private final LeadRules leadRules;
  private final MonotonicClock clock;

  // The source of the pauses that the worker chooses itself.
  private final PauseSource ownChoice = this::trackedProducer;
  // Guarded by this monitor.
  private final Map<UUID, TrackedAttempt> trackedAttempts = new LinkedHashMap<>();
  private final Map<ListedAttempt, Pause> pauses = new LinkedHashMap<>();
  private final Set<ListedAttempt> runningWhileListed = new HashSet<>();
  private long begun;
  // Null until the first pause needs it, and again after close().
  private ScheduledExecutorService releases;

  /**
   * @param releaseThreads each executor that it gives ends pauses at their time limits until {@link
   *     #close} shuts it down
   * @param clock the clock that timed the receipt of each viewer's position
   */
  @Builder
  private JobAttemptPauses(
      @NonNull Supplier<ScheduledExecutorService> releaseThreads,
      @NonNull LeadRules leadRules,
      @NonNull MonotonicClock clock) {
    this.releaseThreads = releaseThreads;
    this.leadRules = leadRules;
    this.clock = clock;
  }

  // Its own thread, so that no other task of the worker delays the end of a pause. It lives as long
  // as the worker, so it drops the task of a pause that ended early at once.
  static ScheduledThreadPoolExecutor releaseThread() {
    var releases =
        new ScheduledThreadPoolExecutor(1, Thread.ofVirtual().name("pause-releases").factory());
    releases.setRemoveOnCancelPolicy(true);
    return releases;
  }

  /**
   * Takes the job attempt into the choice from its start command on: a seek can wait for it before
   * it runs.
   */
  synchronized void add(@NonNull TrackedAttempt attempt) {
    trackedAttempts.put(attempt.jobAttemptId(), attempt);
    chooseAgain();
  }

  /**
   * Takes a later viewer status for a job attempt of the same source. One that is not newer than
   * the last changes nothing, and neither does one for a job attempt that has ended.
   */
  synchronized void updateViewerStatus(
      @NonNull PauseSource source,
      @NonNull UUID jobAttemptId,
      @NonNull ReceivedViewerStatus viewerStatus) {
    var attempt = trackedAttempts.get(jobAttemptId);
    if (attempt == null
        || attempt.source() != source
        || !viewerStatus.isNewerThan(attempt.viewerStatus())) {
      return;
    }

    attempt.updateViewerStatus(viewerStatus);
    chooseAgain();
  }

  /** The job attempt has started FFmpeg, so it can pause from now on. */
  synchronized void run(@NonNull TrackedAttempt attempt, @NonNull RunningAttempt running) {
    attempt.run(running);
  }

  /**
   * The server accepted a media segment of the job attempt. A segment that a job attempt stores
   * while it ends changes nothing.
   */
  synchronized void stored(@NonNull TrackedAttempt attempt, int sequenceNumber) {
    if (trackedAttempts.get(attempt.jobAttemptId()) != attempt) {
      return;
    }

    attempt.running().ifPresent(running -> running.storedMedia().add(sequenceNumber));
    chooseAgain();
  }

  /** Takes a job attempt that never ran out of the choice again. */
  synchronized void drop(@NonNull TrackedAttempt attempt) {
    if (trackedAttempts.remove(attempt.jobAttemptId(), attempt)) {
      chooseAgain();
    }
  }

  // Guarded by this monitor.
  private void chooseAgain() {
    var seekWaits =
        trackedAttempts.values().stream()
            .map(TrackedAttempt::viewerStatus)
            .anyMatch(ReceivedViewerStatus::seekWaits);
    var now = clock.nanoTime();
    trackedAttempts
        .values()
        .forEach(attempt -> {
          var lead = attempt.leadAt(now);
          chooseForASeek(attempt.jobAttemptId(), lead, seekWaits);
          chooseToHoldBack(attempt.jobAttemptId(), lead);
        });
  }

  // Guarded by this monitor. A job attempt that already pauses needs only the lead for what is left
  // of its pause, so the time that passes ends no pause before its time limit.
  private void chooseForASeek(UUID jobAttemptId, Optional<Lead> lead, boolean seekWaits) {
    var own = new ListedAttempt(ownChoice, PauseReason.SEEK_WAITS, jobAttemptId);
    var current = Optional.ofNullable(pauses.get(own));
    var pause = current.flatMap(Pause::remaining).orElseGet(leadRules::longestPauseForASeek);
    var hasEnoughLead = lead.filter(ahead -> leadRules.canPauseForASeek(ahead, pause)).isPresent();
    if (seekWaits && hasEnoughLead) {
      pauseUntil(own, pause);
      return;
    }

    current.ifPresent(_ -> end(own));
  }

  // Guarded by this monitor.
  private void chooseToHoldBack(UUID jobAttemptId, Optional<Lead> lead) {
    var own = new ListedAttempt(ownChoice, PauseReason.FAR_AHEAD, jobAttemptId);
    var current = pauses.get(own);
    if (current == null) {
      lead.flatMap(leadRules::holdBack).ifPresent(limit -> pauseUntil(own, limit));
      return;
    }

    lead.flatMap(leadRules::keepHoldingBack)
        .ifPresentOrElse(limit -> moveTimeLimit(own, current, limit), () -> end(own));
  }

  // Guarded by this monitor.
  private Optional<Producer> trackedProducer(UUID jobAttemptId) {
    return Optional.ofNullable(trackedAttempts.get(jobAttemptId))
        .flatMap(TrackedAttempt::running)
        .map(RunningAttempt::producer);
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
        pauseUntil(new ListedAttempt(source, reason, jobAttemptId), limit));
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
   * Forgets a job attempt that stops or has ended: its viewer status, and every reason to pause it
   * with its time limits. Its producer continues FFmpeg by itself.
   */
  synchronized void forget(@NonNull UUID jobAttemptId) {
    forgetEveryPauseOf(jobAttemptId);
    if (trackedAttempts.remove(jobAttemptId) != null) {
      chooseAgain();
    }
  }

  // Guarded by this monitor.
  private void forgetEveryPauseOf(UUID jobAttemptId) {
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

  // Guarded by this monitor.
  private void end(ListedAttempt listed) {
    var pause = pauses.remove(listed);
    pause.release().cancel(false);
    listed.reason().end(pause.producer());
  }

  // Guarded by this monitor.
  private void pauseUntil(ListedAttempt listed, ReleaseDelay limit) {
    if (runningWhileListed.contains(listed)) {
      return;
    }

    var current = pauses.get(listed);
    if (current != null) {
      moveTimeLimitEarlier(listed, current, limit);
      return;
    }

    var producer = listed.source().runningProducer(listed.jobAttemptId());
    if (producer.isEmpty()) {
      return;
    }

    var began = listed.reason().tryBegin(producer.get());
    if (began) {
      schedule(listed, producer.get(), limit);
    }
  }

  // Guarded by this monitor.
  private void moveTimeLimitEarlier(ListedAttempt listed, Pause current, ReleaseDelay limit) {
    if (!listed.reason().canALaterListEndItEarlier()
        || limit.nanos() >= current.release().getDelay(TimeUnit.NANOSECONDS)) {
      return;
    }

    moveTimeLimit(listed, current, limit);
  }

  // Guarded by this monitor.
  private void moveTimeLimit(ListedAttempt listed, Pause current, ReleaseDelay limit) {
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

    if (listed.source() == ownChoice) {
      end(listed);
      chooseAgain();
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
  }

  private record Pause(Producer producer, long number, ScheduledFuture<?> release) {

    // Empty once the time limit has passed, when the thread that ends the pause waits for the
    // monitor.
    Optional<ReleaseDelay> remaining() {
      return Optional.of(release.getDelay(TimeUnit.NANOSECONDS))
          .filter(nanos -> nanos > 0)
          .map(ReleaseDelay::new);
    }
  }
}
