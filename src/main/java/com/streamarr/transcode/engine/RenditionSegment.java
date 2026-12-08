package com.streamarr.transcode.engine;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import lombok.Builder;
import lombok.NonNull;

/**
 * A rendition's media segment: its sound track's samples, written as one {@code moof} and one
 * {@code mdat} of track 1, the track of the rendition's own initialization segment. It alone holds
 * the copies of its samples' bytes.
 */
final class RenditionSegment implements ClosedSegment {

  private static final long TRACK_ID = 1;

  private final String renditionLabel;
  private final int sequenceNumber;
  private final List<CarriedSample> samples;
  private final List<MovieFragmentWriter.Track> tracks;

  @Builder
  private RenditionSegment(
      @NonNull String renditionLabel, int sequenceNumber, @NonNull List<CarriedSample> samples) {
    this.renditionLabel = renditionLabel;
    this.sequenceNumber = sequenceNumber;
    this.samples = List.copyOf(samples);
    this.tracks =
        List.of(
            new MovieFragmentWriter.Track(
                TRACK_ID, this.samples.stream().map(CarriedSample::sample).toList()));
  }

  /** The segment's bytes once written. */
  long byteLength() {
    return MovieFragmentWriter.headerBytes(tracks) + tracks.getFirst().sampleBytes();
  }

  @Override
  public long heldBytes() {
    var copies = Collections.newSetFromMap(new IdentityHashMap<Fragment, Boolean>());
    samples.forEach(sample -> copies.add(sample.fragment()));
    return copies.stream().mapToLong(Fragment::heldBytes).sum();
  }

  @Override
  public long additionalBytes() {
    return MovieFragmentWriter.headerBytes(tracks);
  }

  @Override
  public ProducedSegment write(ProductionTimer timer) {
    var parts = new ArrayList<ByteBuffer>();
    parts.add(ByteBuffer.wrap(MovieFragmentWriter.header(sequenceNumber + 1L, tracks)));
    parts.addAll(CarriedSample.bytesOf(samples));
    return ProducedSegment.RenditionMedia.of(renditionLabel, sequenceNumber, parts);
  }
}
