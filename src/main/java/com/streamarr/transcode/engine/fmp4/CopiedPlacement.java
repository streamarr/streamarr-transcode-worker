package com.streamarr.transcode.engine.fmp4;

import com.streamarr.transcode.engine.MediaTime;
import com.streamarr.transcode.engine.TimeBase;
import java.nio.ByteBuffer;
import java.util.Optional;

/**
 * Places a copied rendition's samples by their codec's sample counts on the copy's own frame grid,
 * so that the producer never moves a copied track (ADR 0037) and two attempts that both keep a
 * sample give it the same decode time.
 */
final class CopiedPlacement {

  private final CopiedCodec codec;
  private final long origin;
  private Optional<CopiedTimeline> timeline = Optional.empty();

  private CopiedPlacement(CopiedCodec codec, long origin) {
    this.codec = codec;
    this.origin = origin;
  }

  /**
   * @param origin the copy's first sample on the output's timeline, from which its grid counts
   * @throws FragmentedMp4Exception with {@link FragmentedMp4Exception.Reason#OUTPUT_MISMATCH} when
   *     the producer cannot count the samples of the rendition's codec
   */
  static CopiedPlacement of(InitializationSegment rendition, MediaTime origin) {
    var track = new TrackBox(rendition.moov().requiredChild("trak"));
    var timescale = track.timescale();
    var sampleEntry = CodecConfigurationReader.sampleEntryOf(track.trak().requiredChild("mdia"));
    return new CopiedPlacement(
        CopiedCodec.of(sampleEntry, timescale), origin.roundedIn(new TimeBase(1, timescale)));
  }

  /**
   * The sample at its rebuilt decode time and duration; empty when the copy drops it.
   *
   * @throws FragmentedMp4Exception when its frame headers cannot be read
   */
  Optional<Sample> place(Sample sample, ByteBuffer bytes) {
    var length = codec.lengthOf(bytes);
    var copy = timeline.orElseGet(() -> timelineFrom(length));
    timeline = Optional.of(copy);
    return copy.place(
            new CopiedFrame(sample.decodeTime(), length.duration(), length.headerPosition()))
        .map(
            placement ->
                sample.toBuilder()
                    .decodeTime(placement.decodeTime())
                    .duration(placement.duration())
                    .build());
  }

  // A variable block size FLAC copy is placed by its frame headers, and every other on its grid.
  private CopiedTimeline timelineFrom(CopiedLength first) {
    if (first.headerPosition().isPresent()) {
      return CopiedTimeline.byHeaderPositions(origin);
    }

    return CopiedTimeline.onGrid(origin, first.gridStep());
  }
}
