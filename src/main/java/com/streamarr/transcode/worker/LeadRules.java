package com.streamarr.transcode.worker;

import java.time.Duration;
import java.util.Optional;
import lombok.NonNull;

/** When a described job attempt's lead over its viewer lets it pause (ADR 0137). */
final class LeadRules {

  // A viewer who stands still never comes nearer, so only a description ends the hold.
  private static final ReleaseDelay UNTIL_THE_VIEWER_MOVES = new ReleaseDelay(Long.MAX_VALUE);

  private final PauseSettings settings;
  private final ReleaseDelay longestPauseForASeek;

  LeadRules(@NonNull PauseSettings settings) {
    this.settings = settings;
    longestPauseForASeek = new ReleaseDelay(settings.seekPriorityHoldLimit().toNanos());
  }

  /** How long a job attempt pauses for a seek at most. */
  ReleaseDelay longestPauseForASeek() {
    return longestPauseForASeek;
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

  /**
   * How long the worker holds back a job attempt that runs now: until its viewer, who plays on, is
   * at the low mark. Empty when its lead does not exceed the high mark.
   */
  Optional<ReleaseDelay> holdBack(@NonNull DescribedAttempt attempt, long nowNanos) {
    return holdAbove(settings.holdBackHighWater(), attempt, nowNanos);
  }

  /** How much longer the worker holds back a job attempt that it already holds back. */
  Optional<ReleaseDelay> keepHoldingBack(@NonNull DescribedAttempt attempt, long nowNanos) {
    return holdAbove(settings.holdBackLowWater(), attempt, nowNanos);
  }

  // A media segment ahead that outlasts the target takes that much longer to produce at real time,
  // so both marks rise by the difference.
  private Optional<ReleaseDelay> holdAbove(Duration mark, DescribedAttempt attempt, long nowNanos) {
    return attempt
        .leadAt(nowNanos)
        .filter(lead -> lead.stored().compareTo(mark.plus(lead.longerThanTheTarget())) > 0)
        .map(lead -> {
          if (!attempt.description().saysThatTheViewerPlaysOn()) {
            return UNTIL_THE_VIEWER_MOVES;
          }

          var lowMark = settings.holdBackLowWater().plus(lead.longerThanTheTarget());
          return new ReleaseDelay(lead.stored().minus(lowMark).toNanos());
        });
  }
}
