package com.streamarr.transcode.engine.fmp4;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;

/**
 * A rendition's media segment: its sound track's samples, written as one {@code moof} and one
 * {@code mdat} of track 1, the track of the rendition's own initialization segment. It alone holds
 * the copies of its samples' bytes.
 */
final class RenditionSegment implements ClosedSegment {

  private static final long TRACK_ID = 1;

  private final int renditionStreamIndex;
  private final int sequenceNumber;
  private final List<CarriedSample> samples;
  private final List<MovieFragmentWriter.Track> tracks;

  @Builder
  private RenditionSegment(
      int renditionStreamIndex, int sequenceNumber, @NonNull List<CarriedSample> samples) {
    this.renditionStreamIndex = renditionStreamIndex;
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
    return CarriedSample.heldBytesOf(samples);
  }

  @Override
  public long additionalBytes() {
    return MovieFragmentWriter.headerBytes(tracks);
  }

  @Override
  public ProducedSegment write(Supplier<Duration> lap) {
    var parts = new ArrayList<ByteBuffer>();
    parts.add(ByteBuffer.wrap(MovieFragmentWriter.header(sequenceNumber + 1L, tracks)));
    parts.addAll(CarriedSample.bytesOf(samples));
    return ProducedSegment.RenditionMedia.of(renditionStreamIndex, sequenceNumber, parts);
  }
}
