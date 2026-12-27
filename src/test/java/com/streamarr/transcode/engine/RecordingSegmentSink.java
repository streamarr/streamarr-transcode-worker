package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.fmp4.ProducedSegment;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Accepts each segment the producer delivers and keeps its bytes under its path: its name, after a
 * rendition's source stream index and a slash. A test can hold one delivery until it releases it or
 * the producer cancels it, or until it releases it regardless, refuse one, or throw an error from
 * one.
 */
public final class RecordingSegmentSink implements SegmentSink {

  private static final long HOLD_LIMIT_SECONDS = 10;

  private final List<Accepted> accepted = new CopyOnWriteArrayList<>();
  private final List<ProductionTiming> mediaTimings = new CopyOnWriteArrayList<>();
  private final Map<String, byte[]> acceptedContent = new ConcurrentHashMap<>();
  private final ByteArrayOutputStream acceptedBytes = new ByteArrayOutputStream();
  private final AtomicInteger deliveries = new AtomicInteger();
  private final List<String> startedNames = new CopyOnWriteArrayList<>();
  private final List<String> returnedNames = new CopyOnWriteArrayList<>();
  private final CountDownLatch release = new CountDownLatch(1);
  private final CountDownLatch held = new CountDownLatch(1);
  private final CompletableFuture<Void> cancellation = new CompletableFuture<>();
  private volatile OptionalInt heldDelivery = OptionalInt.empty();
  private volatile OptionalInt refusedDelivery = OptionalInt.empty();
  private volatile OptionalInt failedDelivery = OptionalInt.empty();
  private volatile Error failure;
  private volatile Runnable cancelling = () -> {};
  private volatile boolean cancelled;
  private volatile boolean holdsPastCancellation;

  /** Holds the delivery at this zero-based position, counting the initialization segment. */
  public RecordingSegmentSink holding(int delivery) {
    heldDelivery = OptionalInt.of(delivery);
    return this;
  }

  /** Refuses the delivery at this zero-based position, counting the initialization segment. */
  RecordingSegmentSink refusing(int delivery) {
    refusedDelivery = OptionalInt.of(delivery);
    return this;
  }

  /** Throws the error from the delivery at this zero-based position. */
  RecordingSegmentSink failing(int delivery, Error error) {
    failure = error;
    failedDelivery = OptionalInt.of(delivery);
    return this;
  }

  /**
   * Holds the delivery at this zero-based position until the test releases it, even after the
   * producer cancels it, as an upload slow to abandon would.
   */
  RecordingSegmentSink holdingPastCancellation(int delivery) {
    holdsPastCancellation = true;
    return holding(delivery);
  }

  /**
   * Runs this action when the producer cancels the held delivery, on the thread that cancels it.
   * While the action blocks, and once it throws, the delivery stays held.
   */
  public RecordingSegmentSink cancellingWith(Runnable action) {
    cancelling = action;
    return this;
  }

  /** Completes once the producer cancels the held delivery, before the delivery ends. */
  public CompletableFuture<Void> cancellation() {
    return cancellation.copy();
  }

  boolean isHolding() {
    return held.getCount() == 0 && release.getCount() > 0;
  }

  /** Waits until the sink holds the delivery. */
  public void awaitHeldDelivery() {
    try {
      if (!held.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS)) {
        throw new AssertionError("the delivery was never held");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while waiting for a held delivery", e);
    }
  }

  void release() {
    release.countDown();
  }

  /** Whether the producer cancelled the held delivery. */
  boolean wasCancelled() {
    return cancelled;
  }

  /** The name of every segment the producer has handed to the sink, returned or not. */
  List<String> startedNames() {
    return List.copyOf(startedNames);
  }

  /**
   * The name of every delivery that has returned or thrown, noted just before it does, so never
   * later than the producer learns of it.
   */
  List<String> returnedNames() {
    return List.copyOf(returnedNames);
  }

  @Override
  public void deliver(ProducedSegment segment, DeliveryCancellation cancellation) {
    startedNames.add(segment.name());
    try {
      receive(segment, cancellation);
    } finally {
      returnedNames.add(segment.name());
    }
  }

  private void receive(ProducedSegment segment, DeliveryCancellation cancellation) {
    var delivery = OptionalInt.of(deliveries.getAndIncrement());
    if (delivery.equals(refusedDelivery)) {
      throw new IllegalStateException("the server refused " + segment.name());
    }

    if (delivery.equals(failedDelivery)) {
      throw failure;
    }

    if (delivery.equals(heldDelivery)) {
      cancellation.onCancel(
          holdsPastCancellation ? this::noteCancellation : this::cancelHeldDelivery);
      held.countDown();
      awaitRelease();
    }

    if (cancelled) {
      throw new CancellationException(segment.name() + " was cancelled");
    }

    var bytes = bytesOf(segment);
    synchronized (acceptedBytes) {
      acceptedBytes.writeBytes(bytes);
    }

    var path = pathOf(segment);
    acceptedContent.put(path, bytes);
    accepted.add(new Accepted(segment.name(), path, segment.byteLength(), bytes.length));
    if (segment instanceof ProducedSegment.Media media) {
      mediaTimings.add(media.timing());
    }
  }

  private void cancelHeldDelivery() {
    noteCancellation();
    release.countDown();
  }

  private void noteCancellation() {
    cancelled = true;
    cancellation.complete(null);
    cancelling.run();
  }

  private void awaitRelease() {
    try {
      if (!release.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS)) {
        throw new AssertionError("the test never released the held delivery");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while holding a delivery", e);
    }
  }

  List<Accepted> accepted() {
    return List.copyOf(accepted);
  }

  /** The timing of each accepted media segment, in delivery order. */
  List<ProductionTiming> mediaTimings() {
    return List.copyOf(mediaTimings);
  }

  public List<String> acceptedNames() {
    return accepted.stream().map(Accepted::name).toList();
  }

  /** The path of every accepted segment, in delivery order. */
  List<String> acceptedPaths() {
    return accepted.stream().map(Accepted::path).toList();
  }

  /** The bytes of the accepted segment at this path, as {@link #acceptedPaths()} lists it. */
  public byte[] contentOf(String path) {
    return Optional.ofNullable(acceptedContent.get(path))
        .orElseThrow(() -> new AssertionError("the sink accepted no " + path));
  }

  private static String pathOf(ProducedSegment segment) {
    var rendition = segment.renditionStreamIndex();
    if (rendition.isEmpty()) {
      return segment.name();
    }

    return rendition.getAsInt() + "/" + segment.name();
  }

  /** Every accepted segment's bytes, concatenated in delivery order. */
  public byte[] acceptedBytes() {
    synchronized (acceptedBytes) {
      return acceptedBytes.toByteArray();
    }
  }

  private static byte[] bytesOf(ProducedSegment segment) {
    var bytes = new ByteArrayOutputStream();
    segment
        .content()
        .forEach(view -> {
          var copy = new byte[view.remaining()];
          view.get(copy);
          bytes.writeBytes(copy);
        });
    return bytes.toByteArray();
  }

  /**
   * A segment the sink accepted, with its path, the length the producer declared and the length it
   * held.
   */
  record Accepted(String name, String path, long declaredLength, long contentLength) {}
}
