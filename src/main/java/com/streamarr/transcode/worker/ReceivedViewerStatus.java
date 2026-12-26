package com.streamarr.transcode.worker;

import build.buf.gen.streamarr.transcode.v1.JobAttemptPurpose;
import build.buf.gen.streamarr.transcode.v1.ViewerStatus;
import com.streamarr.transcode.worker.ViewerPosition.Movement;
import java.time.Duration;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What a server instance last told the worker about a viewer, for one of its job attempts (ADR
 * 0137). The position is empty when the server knows none or sends an impossible one.
 */
@Builder
record ReceivedViewerStatus(
    long revision,
    @NonNull JobAttemptPurpose purpose,
    boolean seekWaits,
    @NonNull Optional<ViewerPosition> viewerPosition,
    boolean requestedVariantRuns) {

  // The longest time that the contract's Duration may hold, about 10,000 years.
  private static final long LONGEST_SECONDS = 315_576_000_000L;
  private static final int NANOS_PER_SECOND = 1_000_000_000;

  // Every viewer status that counts has a higher revision.
  private static final ReceivedViewerStatus UNKNOWN =
      ReceivedViewerStatus.builder()
          .purpose(JobAttemptPurpose.JOB_ATTEMPT_PURPOSE_UNSPECIFIED)
          .viewerPosition(Optional.empty())
          .build();

  /** A viewer status with revision 0 says nothing, like a start without one. */
  static ReceivedViewerStatus of(@NonNull ViewerStatus viewerStatus, long receivedAtNanos) {
    if (viewerStatus.getRevision() == 0) {
      return UNKNOWN;
    }

    return ReceivedViewerStatus.builder()
        .revision(viewerStatus.getRevision())
        .purpose(viewerStatus.getPurpose())
        .seekWaits(viewerStatus.getSeekWaitsForFirstMediaSegment())
        .viewerPosition(positionOf(viewerStatus, receivedAtNanos))
        .requestedVariantRuns(viewerStatus.getRequestedVariantRuns())
        .build();
  }

  private static Optional<ViewerPosition> positionOf(
      ViewerStatus viewerStatus, long receivedAtNanos) {
    return switch (viewerStatus.getViewerPositionCase()) {
      case ADVANCING_MEDIA_TIME ->
          mediaTimeOf(viewerStatus.getAdvancingMediaTime())
              .map(time -> new ViewerPosition(time, Movement.ADVANCES, receivedAtNanos));
      case STANDING_MEDIA_TIME ->
          mediaTimeOf(viewerStatus.getStandingMediaTime())
              .map(time -> new ViewerPosition(time, Movement.STANDS_STILL, receivedAtNanos));
      case VIEWERPOSITION_NOT_SET -> Optional.empty();
    };
  }

  // The contract's Duration shares its simple name with java.time.Duration.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static Optional<Duration> mediaTimeOf(com.google.protobuf.Duration time) {
    var hasPossibleSeconds = time.getSeconds() >= 0 && time.getSeconds() <= LONGEST_SECONDS;
    var hasPossibleNanos = time.getNanos() >= 0 && time.getNanos() < NANOS_PER_SECOND;
    if (!hasPossibleSeconds || !hasPossibleNanos) {
      return Optional.empty();
    }

    return Optional.of(Duration.ofSeconds(time.getSeconds(), time.getNanos()));
  }

  /** Revisions are unsigned, as the contract carries them. */
  boolean isNewerThan(@NonNull ReceivedViewerStatus other) {
    return Long.compareUnsigned(revision, other.revision) > 0;
  }

  boolean isLeftVariant() {
    return purpose == JobAttemptPurpose.JOB_ATTEMPT_PURPOSE_LEFT_VARIANT;
  }

  /** Whether the server said what the job attempt is for, in words that this worker knows. */
  boolean hasKnownPurpose() {
    return switch (purpose) {
      case JOB_ATTEMPT_PURPOSE_NEEDED_VARIANT, JOB_ATTEMPT_PURPOSE_LEFT_VARIANT -> true;
      case JOB_ATTEMPT_PURPOSE_UNSPECIFIED, UNRECOGNIZED -> false;
    };
  }
}
