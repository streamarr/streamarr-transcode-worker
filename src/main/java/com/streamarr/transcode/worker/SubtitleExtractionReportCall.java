package com.streamarr.transcode.worker;

import build.buf.gen.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import build.buf.gen.streamarr.transcode.v1.ReportSubtitleExtractionAttemptResponse;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionAttemptReportMetadata;
import build.buf.gen.streamarr.transcode.v1.Uuid;
import io.grpc.Context;
import io.grpc.StatusException;
import io.grpc.stub.BlockingClientCall;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * One subtitle extraction attempt's report call (ADR 0113). The first message names the worker
 * session, the worker and the attempt, the frames of the report follow, and the server then answers
 * once with the bytes of the documents and fonts that it accepted. The upload deadline covers the
 * whole call, from its opening to the server's answer.
 */
final class SubtitleExtractionReportCall {

  private final Uuid attemptId;
  private final SubtitleReport report;
  private final int chunkBytes;
  // Cancelling the context ends the open call from any thread without touching the call, which
  // only the attempt's thread uses.
  private final Context.CancellableContext cancellation = Context.ROOT.withCancellation();

  @Builder
  private SubtitleExtractionReportCall(
      @NonNull Uuid attemptId, @NonNull SubtitleReport report, int chunkBytes) {
    this.attemptId = attemptId;
    this.report = report;
    this.chunkBytes = chunkBytes;
  }

  /** Opens a report call for the worker session that started the attempt. */
  @FunctionalInterface
  interface Opener {

    /**
     * Names the worker session and the worker in the first message's metadata and opens the call in
     * the context, whose cancellation ends it, or returns nothing, and opens no call, when that
     * worker session has ended. A call that opens in a cancelled context never reaches the server.
     */
    Optional<
            BlockingClientCall<
                ReportSubtitleExtractionAttemptRequest, ReportSubtitleExtractionAttemptResponse>>
        open(SubtitleExtractionAttemptReportMetadata.Builder metadata, Context context);
  }

  /**
   * Sends the report and waits for the server's answer, which only a call that closes with OK
   * carries (streamarr/streamarr-server#60).
   *
   * @return whether the server answered; false when no call opened, because the report of a worker
   *     session that has ended is never sent
   * @throws StatusException when the call ended with a status but OK, even after an answer
   * @throws WorkerJobException when the call closed without an answer, or the server accepted
   *     another length than the report's
   */
  boolean send(Opener opener) throws InterruptedException, StatusException {
    var metadata =
        SubtitleExtractionAttemptReportMetadata.newBuilder()
            .setSubtitleExtractionAttemptId(attemptId);
    try {
      var call = opener.open(metadata, cancellation);
      if (call.isEmpty()) {
        return false;
      }

      sendOn(call.get(), metadata);
      return true;
    } finally {
      cancellation.close();
    }
  }

  // A write after the server has closed the call sends nothing, and the call's close then decides.
  // A cancelled context ends the call's stream but leaves the end of its deadline timer to the
  // call's close, which only this thread reads, so this thread cancels a call that it leaves open.
  private void sendOn(
      BlockingClientCall<
              ReportSubtitleExtractionAttemptRequest, ReportSubtitleExtractionAttemptResponse>
          call,
      SubtitleExtractionAttemptReportMetadata.Builder metadata)
      throws InterruptedException, StatusException {
    try {
      call.write(ReportSubtitleExtractionAttemptRequest.newBuilder().setMetadata(metadata).build());
      var sent = SubtitleReportFrames.write(report, chunkBytes, call::write);
      call.halfClose();
      var accepted =
          Optional.ofNullable(call.read())
              .map(ReportSubtitleExtractionAttemptResponse::getAcceptedLengthBytes);
      // Reads the call's close, which throws for a status but OK.
      call.read();
      if (accepted.filter(length -> length == sent).isEmpty()) {
        throw new WorkerJobException(
            "Server accepted "
                + accepted.map(Long::toUnsignedString).orElse("no")
                + " bytes of a subtitle extraction report of "
                + sent);
      }
    } catch (InterruptedException | RuntimeException e) {
      call.cancel("The worker left the report call", e);
      throw e;
    }
  }

  /** Ends the open call, or keeps the call from reaching the server when it has not opened yet. */
  void cancel(Throwable reason) {
    cancellation.cancel(reason);
  }
}
