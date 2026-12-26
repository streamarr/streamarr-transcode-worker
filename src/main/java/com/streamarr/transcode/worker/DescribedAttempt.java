package com.streamarr.transcode.worker;

import com.streamarr.transcode.engine.Producer;
import com.streamarr.transcode.worker.StoredMedia.Lead;
import java.util.Optional;
import java.util.UUID;
import lombok.Getter;
import lombok.NonNull;
import lombok.experimental.Accessors;

/**
 * A job attempt whose server instance describes it, from its start command until it ends. {@link
 * JobAttemptPauses} guards what changes.
 */
@Getter
@Accessors(fluent = true)
final class DescribedAttempt {

  private final UUID jobAttemptId;
  private final PauseSource describedBy;
  // Volatile, so that the worker reads it without the pauses' monitor when it makes room.
  private volatile AttemptDescription description;
  // Empty until the job attempt has started FFmpeg.
  private Optional<RunningAttempt> running = Optional.empty();

  DescribedAttempt(
      @NonNull UUID jobAttemptId,
      @NonNull PauseSource describedBy,
      @NonNull AttemptDescription description) {
    this.jobAttemptId = jobAttemptId;
    this.describedBy = describedBy;
    this.description = description;
  }

  void describe(AttemptDescription next) {
    description = next;
  }

  void run(RunningAttempt started) {
    running = Optional.of(started);
  }

  /**
   * The job attempt's lead over its viewer at this reading of the clock. Empty while the job
   * attempt does not run or a seek waits for it, and when its server instance does not say where
   * the viewer is or what the job attempt is for.
   */
  Optional<Lead> leadAt(long nowNanos) {
    if (description.seekWaits() || !description.hasKnownPurpose()) {
      return Optional.empty();
    }

    return running.flatMap(attempt ->
        description
            .viewerPosition()
            .flatMap(position -> attempt.storedMedia().leadOver(position.at(nowNanos))));
  }

  /** The producer of a job attempt that has started FFmpeg, and what the server has accepted. */
  record RunningAttempt(@NonNull Producer producer, @NonNull StoredMedia storedMedia) {}
}
