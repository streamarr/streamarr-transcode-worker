package com.streamarr.transcode.worker;

import com.streamarr.transcode.engine.Producer;
import com.streamarr.transcode.worker.StoredMedia.Lead;
import java.util.Optional;
import java.util.UUID;
import lombok.Getter;
import lombok.NonNull;
import lombok.experimental.Accessors;

/**
 * A job attempt whose server instance sends viewer status, from its start command until it ends.
 * {@link JobAttemptPauses} guards what changes.
 */
@Getter
@Accessors(fluent = true)
final class TrackedAttempt {

  private final UUID jobAttemptId;
  private final PauseSource source;
  // Volatile, so that the worker reads it without the pauses' monitor when it makes room.
  private volatile ReceivedViewerStatus viewerStatus;
  // Empty until the job attempt has started FFmpeg.
  private Optional<RunningAttempt> running = Optional.empty();

  TrackedAttempt(
      @NonNull UUID jobAttemptId,
      @NonNull PauseSource source,
      @NonNull ReceivedViewerStatus viewerStatus) {
    this.jobAttemptId = jobAttemptId;
    this.source = source;
    this.viewerStatus = viewerStatus;
  }

  void updateViewerStatus(ReceivedViewerStatus next) {
    viewerStatus = next;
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
    if (viewerStatus.seekWaits() || !viewerStatus.hasKnownPurpose()) {
      return Optional.empty();
    }

    return running.flatMap(attempt ->
        viewerStatus
            .viewerPosition()
            .flatMap(position -> attempt.storedMedia().leadOver(position, nowNanos)));
  }

  /** The producer of a job attempt that has started FFmpeg, and what the server has accepted. */
  record RunningAttempt(@NonNull Producer producer, @NonNull StoredMedia storedMedia) {}
}
