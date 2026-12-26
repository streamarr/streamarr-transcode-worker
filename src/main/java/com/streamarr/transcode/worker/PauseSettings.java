package com.streamarr.transcode.worker;

import java.time.Duration;
import lombok.Builder;
import lombok.NonNull;

/**
 * When the worker pauses the job attempts that a server instance describes (ADR 0137).
 *
 * @param seekPriorityHoldLimit how long a job attempt pauses for a seek at most
 * @param seekPriorityPositionMargin the lead that a job attempt keeps after such a pause and its
 *     next media segment, because a viewer can be further than the worker knows
 */
@Builder
public record PauseSettings(
    @NonNull Duration seekPriorityHoldLimit, @NonNull Duration seekPriorityPositionMargin) {

  static final Duration DEFAULT_SEEK_PRIORITY_HOLD_LIMIT = Duration.ofSeconds(3);
  static final Duration DEFAULT_SEEK_PRIORITY_POSITION_MARGIN = Duration.ofSeconds(3);

  /** A builder that keeps each default that the caller does not change. */
  public static PauseSettingsBuilder builder() {
    return new PauseSettingsBuilder()
        .seekPriorityHoldLimit(DEFAULT_SEEK_PRIORITY_HOLD_LIMIT)
        .seekPriorityPositionMargin(DEFAULT_SEEK_PRIORITY_POSITION_MARGIN);
  }
}
