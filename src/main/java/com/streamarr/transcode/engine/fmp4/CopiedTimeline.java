package com.streamarr.transcode.engine.fmp4;

import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception.Reason;
import java.util.Optional;

/**
 * Places a copied track's samples, which the producer never moves (ADR 0037): each duration comes
 * from the sample's count and each decode time from the running sum of those before it.
 */
sealed interface CopiedTimeline permits GridTimeline, CopiedTimeline.ByHeaderPositions {

  /** The timeline of a copy whose frames start on the grid {@code origin + k × step}. */
  static CopiedTimeline onGrid(long origin, long step) {
    return new GridTimeline(origin, step);
  }

  /** The timeline of a variable-block FLAC copy, placed by its frame headers' sample numbers. */
  static CopiedTimeline byHeaderPositions(long origin) {
    return new ByHeaderPositions(origin);
  }

  /**
   * Where the sample goes; empty when it overlaps the samples before it by half a grid step or
   * more.
   *
   * @throws FragmentedMp4Exception when the timeline needs a header position the frame lacks
   */
  Optional<Placement> place(CopiedFrame frame);

  /** A rebuilt decode time and duration, in the track's timescale. */
  record Placement(long decodeTime, long duration) {}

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
