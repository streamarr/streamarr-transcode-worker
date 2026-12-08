package com.streamarr.transcode.engine;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;
import lombok.NonNull;

/**
 * A segment the producer delivers: the name the worker uploads it under, the rendition it belongs
 * to, and its bytes, which view the bytes FFmpeg wrote instead of copying them.
 */
public abstract sealed class ProducedSegment {

  // Read-only views that nothing moves, so each call hands out duplicates.
  private final List<ByteBuffer> parts;
  private final Optional<String> renditionLabel;

  private ProducedSegment(List<ByteBuffer> parts, Optional<String> renditionLabel) {
    this.parts = parts.stream().map(ByteBuffer::asReadOnlyBuffer).toList();
    this.renditionLabel = renditionLabel;
  }

  static Initialization of(@NonNull InitializationSegment segment) {
    return new Initialization(List.of(ByteBuffer.wrap(segment.bytes())), Optional.empty());
  }

  /** The initialization segment of the rendition with this label. */
  static Initialization ofRendition(
      @NonNull String renditionLabel, @NonNull InitializationSegment segment) {
    return new Initialization(
        List.of(ByteBuffer.wrap(segment.bytes())), Optional.of(renditionLabel));
  }

  /**
   * The name the worker uploads the segment under, which a rendition's segment shares with the
   * variant's segment of the same kind and number.
   */
  public abstract String name();

  /** The label of the rendition the segment belongs to; empty for the variant's own segment. */
  public Optional<String> renditionLabel() {
    return renditionLabel;
  }

  public long byteLength() {
    return parts.stream().mapToLong(ByteBuffer::remaining).sum();
  }

  /** The segment's bytes in order, as fresh read-only views on every call. */
  public List<ByteBuffer> content() {
    return parts.stream().map(ByteBuffer::duplicate).toList();
  }

  @Override
  public String toString() {
    var segment = renditionLabel.map(label -> name() + " of rendition " + label).orElse(name());
    return "ProducedSegment[" + segment + ", " + byteLength() + " bytes]";
  }

  /** The initialization segment. */
  public static final class Initialization extends ProducedSegment {

    private Initialization(List<ByteBuffer> parts, Optional<String> renditionLabel) {
      super(parts, renditionLabel);
    }

    @Override
    public String name() {
      return "init.mp4";
    }
  }

  /** A media segment, named after its sequence number. */
  public static final class Media extends ProducedSegment {

    private final int sequenceNumber;
    private final ProductionTiming timing;

    private Media(int sequenceNumber, List<ByteBuffer> parts, ProductionTiming timing) {
      super(parts, Optional.empty());
      this.sequenceNumber = sequenceNumber;
      this.timing = timing;
    }

    static Media of(
        int sequenceNumber, @NonNull List<ByteBuffer> parts, @NonNull ProductionTiming timing) {
      return new Media(sequenceNumber, parts, timing);
    }

    int sequenceNumber() {
      return sequenceNumber;
    }

    /** The segment's media duration and the time the producer took to produce it. */
    public ProductionTiming timing() {
      return timing;
    }

    @Override
    public String name() {
      return mediaSegmentName(sequenceNumber);
    }
  }

  /** A rendition's media segment, which carries no production time. */
  public static final class RenditionMedia extends ProducedSegment {

    private final int sequenceNumber;

    private RenditionMedia(String renditionLabel, int sequenceNumber, List<ByteBuffer> parts) {
      super(parts, Optional.of(renditionLabel));
      this.sequenceNumber = sequenceNumber;
    }

    static RenditionMedia of(
        @NonNull String renditionLabel, int sequenceNumber, @NonNull List<ByteBuffer> parts) {
      return new RenditionMedia(renditionLabel, sequenceNumber, parts);
    }

    @Override
    public String name() {
      return mediaSegmentName(sequenceNumber);
    }
  }

  private static String mediaSegmentName(int sequenceNumber) {
    return "segment" + sequenceNumber + ".m4s";
  }
}
