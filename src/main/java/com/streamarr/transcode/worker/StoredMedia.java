package com.streamarr.transcode.worker;

import com.streamarr.transcode.engine.SegmentIntervals;
import com.streamarr.transcode.engine.TranscodeRequest;
import com.streamarr.transcode.worker.ViewerPosition.Movement;
import java.time.Duration;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * The media that one job attempt stored itself. It has no gap, because a producer delivers its
 * media segments in order, and each one only after the server has accepted the one before it.
 */
final class StoredMedia {

  private final SegmentIntervals intervals;
  private final int mediaSegmentCount;
  private final Duration targetSegmentDuration;
  private final Duration start;
  private Duration end;
  private Duration longestSegmentAhead;

  StoredMedia(@NonNull TranscodeRequest request) {
    intervals = request.segmentIntervals();
    mediaSegmentCount = request.mediaSegmentCount();
    targetSegmentDuration = Duration.ofSeconds(request.targetSegmentDuration());
    var firstSegment = request.startSequenceNumber();
    start = intervals.startTimeOf(firstSegment).truncatedToNanoseconds();
    end = start;
    longestSegmentAhead = intervals.longestIntervalFrom(firstSegment, mediaSegmentCount);
  }

  /** The server accepted the job attempt's media segment with this number. */
  void add(int sequenceNumber) {
    // The job does not say where a last segment ends that runs to the end of the media. The job
    // attempt ends with that segment, so no pause needs to know.
    end =
        intervals
            .endTimeOf(sequenceNumber)
            .orElseGet(() -> intervals.startTimeOf(sequenceNumber))
            .truncatedToNanoseconds();
    longestSegmentAhead = intervals.longestIntervalFrom(sequenceNumber + 1, mediaSegmentCount);
  }

  /**
   * The job attempt's lead over its viewer at this reading of the clock; empty while the viewer is
   * before the job attempt's first media segment, because the media between them is not its own.
   */
  Optional<Lead> leadOver(@NonNull ViewerPosition viewer, long nowNanos) {
    var position = viewer.at(nowNanos);
    if (position.compareTo(start) < 0) {
      return Optional.empty();
    }

    return Optional.of(
        Lead.builder()
            .stored(end.minus(position))
            .longestSegmentAhead(longestSegmentAhead)
            .targetSegmentDuration(targetSegmentDuration)
            .viewerMovement(viewer.movement())
            .build());
  }

  /**
   * The media that a job attempt stored itself after its viewer's position, negative when the
   * viewer is past it, and the longest media segment that the job attempt has still to store, zero
   * once none is left. A viewer who plays on uses the lead up.
   */
  @Builder
  record Lead(
      @NonNull Duration stored,
      @NonNull Duration longestSegmentAhead,
      @NonNull Duration targetSegmentDuration,
      @NonNull Movement viewerMovement) {

    /** What the longest media segment ahead lasts longer than the target; zero when none does. */
    Duration longerThanTheTarget() {
      var longer = longestSegmentAhead.minus(targetSegmentDuration);
      return longer.isPositive() ? longer : Duration.ZERO;
    }
  }
}
