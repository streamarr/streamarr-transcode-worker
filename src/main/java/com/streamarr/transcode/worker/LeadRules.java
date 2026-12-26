package com.streamarr.transcode.worker;

import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/** When a described job attempt's lead over its viewer lets it pause (ADR 0137). */
@RequiredArgsConstructor
final class LeadRules {

  private final @NonNull PauseSettings settings;

  /** How long a job attempt pauses for a seek at most. */
  ReleaseDelay longestPauseForASeek() {
    return new ReleaseDelay(settings.seekPriorityHoldLimit().toNanos());
  }

  /**
   * Whether the job attempt's viewer has media for a pause of this length. The viewer plays on
   * during the pause and while the job attempt then produces its next media segment, which takes
   * real time at worst.
   */
  boolean canPauseForASeek(
      @NonNull DescribedAttempt attempt, @NonNull ReleaseDelay pause, long nowNanos) {
    return attempt
        .leadAt(nowNanos)
        .filter(lead ->
            lead.stored()
                    .compareTo(
                        pause
                            .duration()
                            .plus(lead.longestSegmentAhead())
                            .plus(settings.seekPriorityPositionMargin()))
                > 0)
        .isPresent();
  }
}
