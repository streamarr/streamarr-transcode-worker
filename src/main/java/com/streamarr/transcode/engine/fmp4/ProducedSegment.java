package com.streamarr.transcode.engine.fmp4;

import com.streamarr.transcode.engine.ProductionTiming;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.OptionalInt;
import lombok.NonNull;

/**
 * A segment the producer delivers: the name the worker uploads it under, the rendition it belongs
 * to, which the job's source stream index names, and its bytes, which view the bytes FFmpeg wrote
 * instead of copying them.
 */
public abstract sealed class ProducedSegment {

  // Read-only views that nothing moves, so each call hands out duplicates.
  private final List<ByteBuffer> parts;
  private final OptionalInt renditionStreamIndex;

  private ProducedSegment(List<ByteBuffer> parts, OptionalInt renditionStreamIndex) {
    this.parts = parts.stream().map(ByteBuffer::asReadOnlyBuffer).toList();
    this.renditionStreamIndex = renditionStreamIndex;
  }

  static Initialization of(@NonNull InitializationSegment segment) {
    return new Initialization(List.of(ByteBuffer.wrap(segment.bytes())), OptionalInt.empty());
  }

  /** The initialization segment of the rendition of this source stream. */
  static Initialization ofRendition(
      int renditionStreamIndex, @NonNull InitializationSegment segment) {
    return new Initialization(
        List.of(ByteBuffer.wrap(segment.bytes())), OptionalInt.of(renditionStreamIndex));
  }

  /**
   * The name the worker uploads the segment under, which a rendition's segment shares with the
   * variant's segment of the same kind and number.
   */
  public abstract String name();

  /**
   * The source stream index of the rendition the segment belongs to; empty for the variant's own
   * segment.
   */
  public OptionalInt renditionStreamIndex() {
    return renditionStreamIndex;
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
    var rendition =
        renditionStreamIndex.isPresent() ? " of rendition " + renditionStreamIndex.getAsInt() : "";
    return "ProducedSegment[" + name() + rendition + ", " + byteLength() + " bytes]";
  }

  /** The initialization segment. */
  public static final class Initialization extends ProducedSegment {

    private Initialization(List<ByteBuffer> parts, OptionalInt renditionStreamIndex) {
      super(parts, renditionStreamIndex);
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
      super(parts, OptionalInt.empty());
      this.sequenceNumber = sequenceNumber;
      this.timing = timing;
    }

    static Media of(
        int sequenceNumber, @NonNull List<ByteBuffer> parts, @NonNull ProductionTiming timing) {
      return new Media(sequenceNumber, parts, timing);
    }

    public int sequenceNumber() {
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

    private RenditionMedia(int renditionStreamIndex, int sequenceNumber, List<ByteBuffer> parts) {
      super(parts, OptionalInt.of(renditionStreamIndex));
      this.sequenceNumber = sequenceNumber;
    }

    static RenditionMedia of(
        int renditionStreamIndex, int sequenceNumber, @NonNull List<ByteBuffer> parts) {
      return new RenditionMedia(renditionStreamIndex, sequenceNumber, parts);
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
