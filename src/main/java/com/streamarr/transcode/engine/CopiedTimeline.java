package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.FragmentedMp4Exception.Reason;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Places a copied track's samples, which the producer never moves (ADR 0037): each duration comes
 * from the sample's count and each decode time from the running sum of those before it.
 */
sealed interface CopiedTimeline permits CopiedTimeline.OnGrid, CopiedTimeline.ByHeaderPositions {

  /** The timeline of a copy whose frames start on the grid {@code origin + k × step}. */
  static CopiedTimeline onGrid(long origin, long step) {
    return new OnGrid(origin, step);
  }

  /** The timeline of a variable-block FLAC copy, placed by its frame headers' sample numbers. */
  static CopiedTimeline byHeaderPositions(long origin) {
    return new ByHeaderPositions(origin);
  }

  /**
   * Where the sample goes; empty when it overlaps the samples before it by more than half its
   * duration.
   *
   * @throws FragmentedMp4Exception when the timeline needs a header position the frame lacks
   */
  Optional<Placement> place(CopiedFrame frame);

  /** A rebuilt decode time and duration, in the track's timescale. */
  record Placement(long decodeTime, long duration) {}

  /**
   * An attempt starts the sum at the grid point nearest its first sample, and a source time more
   * than half a duration after the sum restarts it there, so every attempt keeps a source's gaps.
   */
  final class OnGrid implements CopiedTimeline {

    private final long origin;
    private final long step;
    private OptionalLong runningSum = OptionalLong.empty();

    private OnGrid(long origin, long step) {
      this.origin = origin;
      this.step = step;
    }

    @Override
    public Optional<Placement> place(CopiedFrame frame) {
      var start = startOf(frame);
      if (start.isEmpty()) {
        return Optional.empty();
      }

      runningSum = OptionalLong.of(start.getAsLong() + frame.duration());
      return Optional.of(new Placement(start.getAsLong(), frame.duration()));
    }

    private OptionalLong startOf(CopiedFrame frame) {
      if (runningSum.isEmpty()) {
        return OptionalLong.of(nearestGridPoint(frame.sourceTime()));
      }

      var sum = runningSum.getAsLong();
      var lead = frame.sourceTime() - sum;
      if (2 * lead > frame.duration()) {
        return OptionalLong.of(nearestGridPoint(frame.sourceTime()));
      }

      if (-2 * lead > frame.duration()) {
        return OptionalLong.empty();
      }

      return OptionalLong.of(sum);
    }

    private long nearestGridPoint(long time) {
      return origin + Math.floorDiv(time - origin + step / 2, step) * step;
    }
  }

  /** Every attempt agrees on a header's sample number, though a source's gaps are lost. */
  record ByHeaderPositions(long origin) implements CopiedTimeline {

    @Override
    public Optional<Placement> place(CopiedFrame frame) {
      var position =
          frame
              .headerPosition()
              .orElseThrow(
                  () ->
                      new FragmentedMp4Exception(
                          Reason.MALFORMED_BOX,
                          "a variable-block FLAC frame's header gives no sample number"));
      return Optional.of(new Placement(origin + position, frame.duration()));
    }
  }
}
