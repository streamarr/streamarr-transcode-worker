package com.streamarr.transcode.worker;

import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;

import build.buf.gen.streamarr.transcode.v1.StartSubtitleExtractionCommand;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionFailure;
import build.buf.gen.streamarr.transcode.v1.WorkerSessionAccepted;
import com.streamarr.transcode.engine.subtitle.SubtitleExtractionLimits;
import com.streamarr.transcode.engine.subtitle.SubtitleExtractionRequest;
import com.streamarr.transcode.engine.subtitle.SubtitleExtractor;
import io.grpc.StatusException;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

/**
 * Runs the subtitle extraction attempts of one worker session, each on a virtual thread of its own,
 * and sends each attempt's report in a report call of its own (streamarr/streamarr-server#60, ADR
 * 0113). An attempt that the worker refuses also ends with its report, so the control stream's
 * thread never waits for the extraction or for the server. This object's monitor guards the
 * attempts, and no thread waits under it.
 */
@Slf4j
final class WorkerSubtitleExtractionSession implements AutoCloseable {

  /** The most bytes of a document or font that one chunk carries, whatever the stated limit. */
  static final int CHUNK_BYTES = 64 * 1024;

  private final SubtitleExtractor extractor;
  private final WorkerSubtitleExtractionMapper mapper;
  private final SubtitleExtractionReportCall.Opener opener;
  private final ExecutorService executor;
  private final Map<UUID, ExtractionAttempt> attempts = new HashMap<>();
  // The server states its limits when it accepts the session, before it starts any attempt.
  private final AtomicReference<SubtitleExtractionLimits> limits =
      new AtomicReference<>(limitsOf(WorkerSessionAccepted.getDefaultInstance()));

  @Builder(access = AccessLevel.PACKAGE)
  private WorkerSubtitleExtractionSession(
      @NonNull SubtitleExtractor extractor,
      @NonNull WorkerSubtitleExtractionMapper mapper,
      @NonNull SubtitleExtractionReportCall.Opener opener,
      @NonNull ExecutorService executor) {
    this.extractor = extractor;
    this.mapper = mapper;
    this.opener = opener;
    this.executor = executor;
  }

  /** Takes the subtitle extraction limits that the server stated when it accepted the session. */
  void accepted(@NonNull WorkerSessionAccepted accepted) {
    limits.set(limitsOf(accepted));
  }

  // Each stated count is a limit. No chunk can carry a byte under a data length limit of 0, so no
  // document or font of a byte or more can be reported then.
  private static SubtitleExtractionLimits limitsOf(WorkerSessionAccepted accepted) {
    var dataLengthLimit = Integer.toUnsignedLong(accepted.getSubtitleReportDataLengthLimitBytes());
    var noData = OptionalLong.of(0);
    return SubtitleExtractionLimits.builder()
        .trackLimit(Integer.toUnsignedLong(accepted.getSubtitleExtractionTrackLimit()))
        .dataLengthLimit(dataLengthLimit)
        .fontFileNameLengthLimit(
            Integer.toUnsignedLong(accepted.getSubtitleFontFileNameLengthLimitBytes()))
        .fontMediaTypeLengthLimit(
            Integer.toUnsignedLong(accepted.getSubtitleFontMediaTypeLengthLimitBytes()))
        .documentLengthLimit(
            dataLengthLimit == 0
                ? noData
                : stated(
                    accepted.hasSubtitleDocumentLengthLimitBytes(),
                    accepted.getSubtitleDocumentLengthLimitBytes()))
        .fontLengthLimit(
            dataLengthLimit == 0
                ? noData
                : stated(
                    accepted.hasSubtitleFontLengthLimitBytes(),
                    accepted.getSubtitleFontLengthLimitBytes()))
        .build();
  }

  // The limit is an unsigned 64-bit count, and one above the largest signed length allows any
  // length that the worker can hold.
  private static OptionalLong stated(boolean isStated, long unsignedLimit) {
    if (!isStated) {
      return OptionalLong.empty();
    }

    return OptionalLong.of(unsignedLimit < 0 ? Long.MAX_VALUE : unsignedLimit);
  }

  /**
   * Starts the attempt on a thread of its own. A start for an attempt that already runs is ignored,
   * and so is any start once the session has ended.
   */
  void start(@NonNull StartSubtitleExtractionCommand command) {
    var attemptId = fromProto(command.getRequest().getSubtitleExtractionAttemptId());
    synchronized (this) {
      if (executor.isShutdown()) {
        return;
      }

      if (attempts.containsKey(attemptId)) {
        log.warn("Ignoring duplicate subtitle extraction attempt {}", attemptId);
        return;
      }

      var attempt = new ExtractionAttempt(attemptId, command);
      attempts.put(attemptId, attempt);
      executor.execute(attempt);
    }
  }

  // Never waits, so the worker ends a session under its monitor. No report of the ended session is
  // ever sent: each attempt's extraction stops, its open report call ends, and a call that it has
  // yet to open finds the session ended. The server learns of these ends from the session's end.
  synchronized void shutdown() {
    var sessionEnded = new CancellationException("The worker session ended");
    attempts.values().forEach(attempt -> attempt.cancel(sessionEnded));
    executor.shutdownNow();
  }

  // Waits for the attempts' threads, which open their report calls under the worker monitor; the
  // worker therefore closes a session's extractions only after releasing it.
  @Override
  public void close() {
    shutdown();
    executor.close();
  }

  private final class ExtractionAttempt implements Runnable {

    private final UUID attemptId;
    private final StartSubtitleExtractionCommand command;
    private final AtomicReference<Thread> thread = new AtomicReference<>();
    private final AtomicReference<SubtitleExtractionReportCall> call = new AtomicReference<>();
    private volatile boolean cancelled;

    private ExtractionAttempt(UUID attemptId, StartSubtitleExtractionCommand command) {
      this.attemptId = attemptId;
      this.command = command;
    }

    private void cancel(Throwable reason) {
      cancelled = true;
      var runningThread = thread.get();
      if (runningThread != null) {
        runningThread.interrupt();
      }

      var openCall = call.get();
      if (openCall != null) {
        openCall.cancel(reason);
      }
    }

    @Override
    public void run() {
      var runningThread = Thread.currentThread();
      thread.set(runningThread);
      if (cancelled) {
        runningThread.interrupt();
      }

      try {
        report(extraction());
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      } finally {
        synchronized (WorkerSubtitleExtractionSession.this) {
          attempts.remove(attemptId, this);
        }
      }
    }

    private SubtitleReport extraction() throws InterruptedException {
      return switch (mapper.map(command, limits.get())) {
        case WorkerSubtitleExtractionMapper.Mapping.Refused(var failure) ->
            new SubtitleReport.Failed(failure);
        case WorkerSubtitleExtractionMapper.Mapping.Mapped(var request) -> extract(request);
      };
    }

    private SubtitleReport extract(SubtitleExtractionRequest request) throws InterruptedException {
      try {
        return new SubtitleReport.Extracted(extractor.extract(request));
      } catch (RuntimeException exception) {
        log.error("Subtitle extraction attempt {} failed unexpectedly", attemptId, exception);
        return new SubtitleReport.Failed(
            SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_EXECUTION_FAILED);
      }
    }

    private void report(SubtitleReport report) throws InterruptedException {
      var reportCall =
          SubtitleExtractionReportCall.builder()
              .attemptId(command.getRequest().getSubtitleExtractionAttemptId())
              .report(report)
              .chunkBytes(Math.clamp(limits.get().dataLengthLimit(), 1, CHUNK_BYTES))
              .build();
      call.set(reportCall);
      if (cancelled) {
        reportCall.cancel(new CancellationException("The subtitle extraction attempt ended"));
      }

      try {
        if (!reportCall.send(opener)) {
          log.debug(
              "Discarding the report of subtitle extraction attempt {}: its worker session has"
                  + " ended",
              attemptId);
        }
      } catch (StatusException | RuntimeException e) {
        log.warn(
            "Discarding the report of subtitle extraction attempt {}: its report call failed",
            attemptId,
            e);
      }
    }
  }
}
