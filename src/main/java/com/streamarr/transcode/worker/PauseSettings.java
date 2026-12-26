package com.streamarr.transcode.worker;

import java.time.Duration;
import lombok.Builder;
import lombok.NonNull;

/**
 * When the worker pauses a job attempt whose server instance sends viewer status (ADR 0137). Both
 * hold-back marks rise by what a media segment ahead lasts longer than the target.
 *
 * @param seekPriorityHoldLimit how long a job attempt pauses for a seek at most
 * @param seekPriorityPositionMargin the lead that a job attempt keeps after such a pause and its
 *     next media segment, because a viewer can be further than the worker knows
 * @param holdBackHighWater the lead above which the worker holds a job attempt back, unless the low
 *     mark that applies to it is higher
 * @param holdBackLowWater the lead down to which the worker keeps a held job attempt back, unless
 *     the job's target segment duration needs a longer one
 */
@Builder
public record PauseSettings(
    @NonNull Duration seekPriorityHoldLimit,
    @NonNull Duration seekPriorityPositionMargin,
    @NonNull Duration holdBackHighWater,
    @NonNull Duration holdBackLowWater) {

  static final Duration DEFAULT_SEEK_PRIORITY_HOLD_LIMIT = Duration.ofSeconds(3);
  static final Duration DEFAULT_SEEK_PRIORITY_POSITION_MARGIN = Duration.ofSeconds(3);
  static final Duration DEFAULT_HOLD_BACK_HIGH_WATER = Duration.ofSeconds(60);
  static final Duration DEFAULT_HOLD_BACK_LOW_WATER = Duration.ofSeconds(30);

  public PauseSettings {
    if (!seekPriorityHoldLimit.isPositive()) {
      throw new IllegalArgumentException("The seek priority hold limit must be positive");
    }

    if (seekPriorityPositionMargin.isNegative()) {
      throw new IllegalArgumentException("The seek priority position margin must not be negative");
    }

    if (holdBackLowWater.compareTo(seekPriorityHoldLimit.plus(seekPriorityPositionMargin)) < 0) {
      throw new IllegalArgumentException(
          "The hold-back low water must cover the seek priority hold limit and position margin");
    }

    if (holdBackHighWater.compareTo(holdBackLowWater) <= 0) {
      throw new IllegalArgumentException("The hold-back high water must exceed the low water");
    }
  }

  /** A builder that keeps each default that the caller does not change. */
  public static PauseSettingsBuilder builder() {
    return new PauseSettingsBuilder()
        .seekPriorityHoldLimit(DEFAULT_SEEK_PRIORITY_HOLD_LIMIT)
        .seekPriorityPositionMargin(DEFAULT_SEEK_PRIORITY_POSITION_MARGIN)
        .holdBackHighWater(DEFAULT_HOLD_BACK_HIGH_WATER)
        .holdBackLowWater(DEFAULT_HOLD_BACK_LOW_WATER);
  }
}
