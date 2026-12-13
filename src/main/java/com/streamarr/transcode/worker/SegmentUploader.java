package com.streamarr.transcode.worker;

import static com.streamarr.transcode.worker.ProtoDuration.protoDuration;

import build.buf.gen.streamarr.transcode.v1.AudioRenditionSegment;
import build.buf.gen.streamarr.transcode.v1.SegmentContentType;
import build.buf.gen.streamarr.transcode.v1.SegmentUploadMetadata;
import build.buf.gen.streamarr.transcode.v1.UploadSegmentRequest;
import build.buf.gen.streamarr.transcode.v1.UploadSegmentResponse;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnsafeByteOperations;
import com.streamarr.transcode.engine.DeliveryCancellation;
import com.streamarr.transcode.engine.fmp4.ProducedSegment;
import io.grpc.Context;
import io.grpc.StatusException;
import io.grpc.stub.BlockingClientCall;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
final class SegmentUploader {

  private static final int UPLOAD_MESSAGE_BYTES = 64 * 1024;

  @NonNull private final Duration deadline;
  @NonNull private final Supplier<SegmentUploadLimit> uploadLimit;
  @NonNull private final Opener opener;

  @FunctionalInterface
  interface Opener {
    /** Names the worker and session in the metadata and starts this try in the given context. */
    BlockingClientCall<UploadSegmentRequest, UploadSegmentResponse> open(
        SegmentUploadMetadata.Builder metadata, Context stop);
  }

  // One context spans all tries, so a stop cancels both an open call and any later try.
  void upload(VariantJob job, ProducedSegment segment, DeliveryCancellation cancellation) {
    try (var stop = Context.ROOT.withCancellation();
        var turn = awaitTurn(cancellation, stop)) {
      var refusal = sendSegmentUnlessRefusedAtTheLimit(job, segment, stop);
      while (refusal.isPresent()) {
        awaitAgainInItsPlace(turn, refusal.get());
        refusal = sendSegmentUnlessRefusedAtTheLimit(job, segment, stop);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new WorkerJobException("Interrupted while uploading " + segment, e);
    } catch (StatusException | TimeoutException e) {
      throw new WorkerJobException("Upload of " + segment + " failed", e);
    }
  }

  // The producer holds the bytes throughout the wait. Its deadline is separate from each
  // call's deadline and runs from the first wait, including any refusals.
  private SegmentUploadLimit.Turn awaitTurn(
      DeliveryCancellation cancellation, Context.CancellableContext stop)
      throws InterruptedException, TimeoutException {
    var turn = uploadLimit.get().turn();
    cancellation.onCancel(
        () -> {
          turn.cancel();
          stop.cancel(new CancellationException("The job attempt stopped"));
        });
    return turn.await(deadline);
  }

  private Optional<StatusException> sendSegmentUnlessRefusedAtTheLimit(
      VariantJob job, ProducedSegment segment, Context stop)
      throws InterruptedException, StatusException {
    try {
      sendSegment(job, segment, stop);
      return Optional.empty();
    } catch (StatusException e) {
      if (!SegmentUploadLimit.isRefusalAtTheLimit(e)) {
        throw e;
      }

      return Optional.of(e);
    }
  }

  private static void awaitAgainInItsPlace(SegmentUploadLimit.Turn turn, StatusException refusal)
      throws InterruptedException, StatusException, TimeoutException {
    // A server that states no limit has none to refuse a call at.
    if (!turn.tryAwaitAgainInItsPlace()) {
      throw refusal;
    }
  }

  // A write after the server has closed the call sends nothing, and the answer then decides.
  private void sendSegment(VariantJob job, ProducedSegment segment, Context stop)
      throws InterruptedException, StatusException {
    var metadata = metadataOf(job, segment);
    var upload = opener.open(metadata, stop);
    upload.write(UploadSegmentRequest.newBuilder().setMetadata(metadata).build());
    sendContent(upload, segment);
    var accepted = CallAnswers.answerOf(upload);
    if (accepted
        .filter(answer -> answer.getAcceptedLengthBytes() == segment.byteLength())
        .isEmpty()) {
      throw new WorkerJobException("Server did not accept the whole segment");
    }
  }

  private static SegmentUploadMetadata.Builder metadataOf(VariantJob job, ProducedSegment segment) {
    var metadata =
        SegmentUploadMetadata.newBuilder()
            .setStreamSessionId(job.getStreamSessionId())
            .setJobId(job.getJobId())
            .setJobAttemptId(job.getJobAttemptId())
            .setVariantLabel(job.getVariant().getVariantLabel())
            .setSegmentName(segment.name())
            .setContentLengthBytes(segment.byteLength());
    // A rendition's segment names its rendition by the source stream index of its track, in place
    // of the variant's content type.
    segment
        .renditionStreamIndex()
        .ifPresentOrElse(
            streamIndex ->
                metadata.setAudioRenditionSegment(
                    AudioRenditionSegment.newBuilder().setStreamIndex(streamIndex)),
            () -> metadata.setContentType(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4));
    if (segment instanceof ProducedSegment.Media media) {
      metadata
          .setMediaDuration(protoDuration(media.timing().mediaDuration()))
          .setProductionTime(protoDuration(media.timing().productionTime()));
    }

    return metadata;
  }

  private static void sendContent(
      BlockingClientCall<UploadSegmentRequest, UploadSegmentResponse> upload,
      ProducedSegment segment)
      throws InterruptedException, StatusException {
    var pending = ByteString.EMPTY;
    for (var part : segment.content()) {
      // The producer never changes a segment's bytes after delivering it, so wrapping them copies
      // nothing.
      pending =
          sendWholeDataMessages(upload, pending.concat(UnsafeByteOperations.unsafeWrap(part)));
    }

    if (!pending.isEmpty()) {
      upload.write(dataMessage(pending));
    }
  }

  // Sends every full-sized data message and returns the remainder.
  private static ByteString sendWholeDataMessages(
      BlockingClientCall<UploadSegmentRequest, UploadSegmentResponse> upload, ByteString content)
      throws InterruptedException, StatusException {
    var remaining = content;
    while (remaining.size() >= UPLOAD_MESSAGE_BYTES) {
      upload.write(dataMessage(remaining.substring(0, UPLOAD_MESSAGE_BYTES)));
      remaining = remaining.substring(UPLOAD_MESSAGE_BYTES);
    }

    return remaining;
  }

  private static UploadSegmentRequest dataMessage(ByteString data) {
    return UploadSegmentRequest.newBuilder().setData(data).build();
  }
}
