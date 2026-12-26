package com.streamarr.transcode.worker;

import com.streamarr.transcode.worker.StoredMedia.Lead;
import java.time.Duration;
import java.util.Optional;
import lombok.NonNull;

/** When a tracked job attempt's lead over its viewer lets it pause (ADR 0137). */
final class LeadRules {

  // A viewer who stands still never comes nearer, so only a new viewer status ends the hold.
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
   * Whether a job attempt with this lead can pause for this long. The viewer plays on during the
   * pause and while the job attempt then produces its next media segment, which takes real time at
   * worst.
   */
  boolean canPauseForASeek(@NonNull Lead lead, @NonNull ReleaseDelay pause) {
    var needed =
        pause
            .duration()
            .plus(lead.longestSegmentAhead())
            .plus(settings.seekPriorityPositionMargin());
    return lead.stored().compareTo(needed) > 0;
  }

  /**
   * How long the worker holds back a job attempt that runs with this lead: until its viewer, who
   * plays on, is at the low mark. Empty when the lead does not exceed the high mark.
   */
  Optional<ReleaseDelay> holdBack(@NonNull Lead lead) {
    var highMark = settings.holdBackHighWater().plus(lead.longerThanTheTarget());
    return holdAbove(longerOf(highMark, lowMark(lead)), lead);
  }

  /** How much longer the worker holds back a job attempt that it already holds back. */
  Optional<ReleaseDelay> keepHoldingBack(@NonNull Lead lead) {
    return holdAbove(lowMark(lead), lead);
  }

  // After the hold, the job attempt can still pause for a seek before it produces its next media
  // segment, which takes real time at worst. So the mark covers a media segment of the target
  // duration, and one ahead that lasts longer raises both marks only by the difference.
  private Duration lowMark(Lead lead) {
    var needed =
        settings
            .seekPriorityHoldLimit()
            .plus(settings.seekPriorityPositionMargin())
            .plus(lead.targetSegmentDuration());
    return longerOf(settings.holdBackLowWater(), needed).plus(lead.longerThanTheTarget());
  }

  private static Duration longerOf(Duration first, Duration second) {
    if (first.compareTo(second) < 0) {
      return second;
    }

    return first;
  }

  private Optional<ReleaseDelay> holdAbove(Duration mark, Lead lead) {
    if (lead.stored().compareTo(mark) <= 0) {
      return Optional.empty();
    }

    return switch (lead.viewerMovement()) {
      case ADVANCES -> Optional.of(new ReleaseDelay(lead.stored().minus(lowMark(lead)).toNanos()));
      case STANDS_STILL -> Optional.of(UNTIL_THE_VIEWER_MOVES);
    };
  }
}
