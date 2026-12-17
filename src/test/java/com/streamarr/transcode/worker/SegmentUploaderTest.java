package com.streamarr.transcode.worker;

import static com.streamarr.transcode.engine.fmp4.ProducedSegmentFixtures.mediaSegment;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import build.buf.gen.streamarr.transcode.v1.SegmentContentType;
import build.buf.gen.streamarr.transcode.v1.SegmentUploadLimitReached;
import build.buf.gen.streamarr.transcode.v1.TranscodeWorkerServiceGrpc;
import build.buf.gen.streamarr.transcode.v1.UploadSegmentRequest;
import build.buf.gen.streamarr.transcode.v1.UploadSegmentResponse;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.rpc.Code;
import com.streamarr.transcode.engine.DeliveryCancellation;
import com.streamarr.transcode.engine.MonotonicClock;
import com.streamarr.transcode.fixtures.SteppedClock;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientCall.Listener;
import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.BlockingClientCall;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Segment Uploader Tests")
@Timeout(10)
class SegmentUploaderTest {

  private static final Duration DEADLINE = Duration.ofSeconds(30);
  private static final int MESSAGE_BYTES = 64 * 1024;
  private final SegmentUploadLimit limit = new SegmentUploadLimit(1, MonotonicClock.system());

  @Test
  @DisplayName("Should frame consecutive bytes in 64 KiB messages when a segment spans buffers")
  void shouldFrameConsecutiveBytesIn64KiBMessagesWhenASegmentSpansBuffers() {
    var job = variantJobBuilder().build();
    var bytes = new byte[2 * MESSAGE_BYTES + 3];
    var split = MESSAGE_BYTES - 1;
    ByteBuffer.wrap(bytes).putInt(split - 1, 0x12345678).putInt(2 * MESSAGE_BYTES - 1, 0x76543210);
    var segment =
        mediaSegment(
            7,
            ByteBuffer.wrap(bytes, 0, split),
            ByteBuffer.wrap(bytes, split, bytes.length - split));
    var call = accepting(bytes.length);
    var uploader = new SegmentUploader(DEADLINE, () -> limit, (_, _) -> call.open());

    uploader.upload(job, segment, new DeliveryCancellation());

    assertThat(call.messages).hasSize(4);
    var metadata = call.messages.getFirst().getMetadata();
    assertThat(metadata.getJobAttemptId()).isEqualTo(job.getJobAttemptId());
    assertThat(metadata.getStreamSessionId()).isEqualTo(job.getStreamSessionId());
    assertThat(metadata.getJobId()).isEqualTo(job.getJobId());
    assertThat(metadata.getVariantLabel()).isEqualTo("original");
    assertThat(metadata.getContentType())
        .isEqualTo(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4);
    assertThat(metadata.getSegmentName()).isEqualTo("segment7.m4s");
    assertThat(metadata.getContentLengthBytes()).isEqualTo(bytes.length);
    assertThat(metadata.getMediaDuration().getSeconds()).isEqualTo(3);
    assertThat(metadata.getMediaDuration().getNanos()).isEqualTo(125_000_000);
    assertThat(metadata.getProductionTime().getNanos()).isEqualTo(625_000_000);
    assertThat(call.messages.subList(1, 4))
        .extracting(UploadSegmentRequest::getData)
        .containsExactly(
            ByteString.copyFrom(bytes, 0, MESSAGE_BYTES),
            ByteString.copyFrom(bytes, MESSAGE_BYTES, MESSAGE_BYTES),
            ByteString.copyFrom(bytes, 2 * MESSAGE_BYTES, 3));
  }

  @ParameterizedTest
  @ValueSource(ints = {2, 4})
  @DisplayName("Should reject a segment when the acknowledgement states a different length")
  void shouldRejectASegmentWhenTheAcknowledgementStatesADifferentLength(int accepted) {
    assertRejected(accepting(accepted));
  }

  @Test
  @DisplayName("Should reject a segment when the call closes without an acknowledgement")
  void shouldRejectASegmentWhenTheCallClosesWithoutAnAcknowledgement() {
    assertRejected(new Upload(listener -> listener.onClose(Status.OK, new Metadata())));
  }

  private void assertRejected(Upload call) {
    var uploader = new SegmentUploader(DEADLINE, () -> limit, (_, _) -> call.open());

    assertThatThrownBy(() -> upload(uploader, 3))
        .isInstanceOf(WorkerJobException.class)
        .hasNoCause();
  }

  @Test
  @DisplayName("Should retry in the same place when another segment already waits at the limit")
  void shouldRetryInTheSamePlaceWhenAnotherSegmentAlreadyWaitsAtTheLimit() throws Exception {
    var sent = new CompletableFuture<Void>();
    var refused =
        new Upload(
            listener -> {
              sent.complete(null);
              await().until(() -> limit.queued() == 1);
              refuseAtTheLimit(listener);
            });
    var retry = accepting(3);
    var waiting = accepting(4);
    var calls = new ConcurrentLinkedQueue<>(List.of(refused, retry, waiting));
    var contexts = new CopyOnWriteArrayList<Context>();
    var uploader =
        new SegmentUploader(
            DEADLINE,
            () -> limit,
            (_, stop) -> {
              contexts.add(stop);
              return calls.remove().open();
            });

    try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
      var first = tasks.submit(() -> upload(uploader, 3));
      sent.get();
      upload(uploader, 4);
      first.get();
    }

    assertThat(retry.messages).containsExactlyElementsOf(refused.messages);
    assertThat(waiting.messages.getFirst().getMetadata().getContentLengthBytes()).isEqualTo(4);
    assertThat(contexts.getFirst()).isSameAs(contexts.get(1)).isNotSameAs(contexts.getLast());
    assertThat(limit.queued()).isZero();
  }

  @Test
  @DisplayName("Should exhaust the original wait deadline when the server refuses a retry")
  void shouldExhaustTheOriginalWaitDeadlineWhenTheServerRefusesARetry() {
    var clock = new SteppedClock();
    var queue = new SegmentUploadLimit(1, clock);
    var refused = new Upload(SegmentUploaderTest::refuseAtTheLimit);
    var retry =
        new Upload(
            listener -> {
              clock.advance(DEADLINE.minusSeconds(1));
              refuseAtTheLimit(listener);
            });
    var calls = List.of(refused, retry).iterator();
    var uploader = new SegmentUploader(DEADLINE, () -> queue, (_, _) -> calls.next().open());

    try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
      var result = tasks.submit(() -> upload(uploader, 3));
      await().until(() -> queue.queued() == 1);
      clock.advance(Duration.ofSeconds(1));
      assertThatThrownBy(result::get)
          .cause()
          .isInstanceOf(WorkerJobException.class)
          .hasCauseInstanceOf(TimeoutException.class);
    }

    assertThat(retry.messages).containsExactlyElementsOf(refused.messages);
    assertThat(queue.queued()).isZero();
  }

  @Test
  @DisplayName("Should propagate the refusal when the next segment has no negotiated limit")
  void shouldPropagateTheRefusalWhenTheNextSegmentHasNoNegotiatedLimit() {
    var current = new AtomicReference<>(limit);
    var calls = List.of(accepting(3), new Upload(SegmentUploaderTest::refuseAtTheLimit)).iterator();
    var uploader = new SegmentUploader(DEADLINE, current::get, (_, _) -> calls.next().open());
    upload(uploader, 3);
    current.set(new SegmentUploadLimit(0, MonotonicClock.system()));

    assertFailure(uploader, Status.RESOURCE_EXHAUSTED);
  }

  @ParameterizedTest
  @EnumSource(
      value = Status.Code.class,
      names = {"RESOURCE_EXHAUSTED", "UNAVAILABLE"})
  @DisplayName("Should fail without retrying when the error carries no upload limit marker")
  void shouldFailWithoutRetryingWhenTheErrorCarriesNoUploadLimitMarker(Status.Code code) {
    var failure = Status.fromCode(code);
    var call = new Upload(listener -> listener.onClose(failure, new Metadata()));
    var calls = List.of(call).iterator();
    var uploader = new SegmentUploader(DEADLINE, () -> limit, (_, _) -> calls.next().open());

    assertFailure(uploader, failure);
  }

  @Test
  @DisplayName("Should restore the interrupt flag when interrupted while waiting for a turn")
  void shouldRestoreTheInterruptFlagWhenInterruptedWhileWaitingForATurn() throws Exception {
    var call = accepting(3);
    var uploader = new SegmentUploader(DEADLINE, () -> limit, (_, _) -> call.open());
    try (var _ = limit.turn().await(DEADLINE)) {
      Thread.currentThread().interrupt();
      assertThatThrownBy(() -> upload(uploader, 3))
          .isInstanceOf(WorkerJobException.class)
          .hasCauseInstanceOf(InterruptedException.class);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }

    assertThat(call.messages).isEmpty();
    assertThat(limit.queued()).isZero();
  }

  private static void assertFailure(SegmentUploader uploader, Status failure) {
    assertThatThrownBy(() -> upload(uploader, 3))
        .isInstanceOf(WorkerJobException.class)
        .cause()
        .isInstanceOfSatisfying(
            StatusException.class,
            e -> assertThat(e.getStatus().getCode()).isEqualTo(failure.getCode()));
  }

  private static void upload(SegmentUploader uploader, int length) {
    uploader.upload(
        variantJobBuilder().build(),
        mediaSegment(1, ByteBuffer.allocate(length)),
        new DeliveryCancellation());
  }

  // The status with details shares its name with the transport status.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static void refuseAtTheLimit(Listener<UploadSegmentResponse> listener) {
    var refusal =
        StatusProto.toStatusException(
            com.google.rpc.Status.newBuilder()
                .setCode(Code.RESOURCE_EXHAUSTED_VALUE)
                .addDetails(Any.pack(SegmentUploadLimitReached.getDefaultInstance()))
                .build());
    listener.onClose(refusal.getStatus(), refusal.getTrailers());
  }

  private static Upload accepting(long length) {
    return new Upload(
        listener -> {
          listener.onMessage(
              UploadSegmentResponse.newBuilder().setAcceptedLengthBytes(length).build());
          listener.onClose(Status.OK, new Metadata());
        });
  }

  @RequiredArgsConstructor
  private static final class Upload
      extends ClientCall<UploadSegmentRequest, UploadSegmentResponse> {
    private final Consumer<Listener<UploadSegmentResponse>> answer;
    private final List<UploadSegmentRequest> messages = new ArrayList<>();
    private Listener<UploadSegmentResponse> listener;

    BlockingClientCall<UploadSegmentRequest, UploadSegmentResponse> open() {
      var channel = mock(Channel.class);
      when(channel.newCall(eq(TranscodeWorkerServiceGrpc.getUploadSegmentMethod()), any()))
          .thenReturn(this);
      return TranscodeWorkerServiceGrpc.newBlockingV2Stub(channel).uploadSegment();
    }

    @Override
    public void start(Listener<UploadSegmentResponse> responseListener, Metadata headers) {
      listener = responseListener;
    }

    @Override
    public void sendMessage(UploadSegmentRequest message) {
      messages.add(message);
    }

    @Override
    public void halfClose() {
      answer.accept(listener);
    }

    @Override
    public void request(int count) {
      // Half-close delivers the scripted response synchronously regardless of demand.
    }

    @Override
    public void cancel(String message, Throwable cause) {
      // The fake has no live transport or pending asynchronous work to cancel.
    }
  }
}
