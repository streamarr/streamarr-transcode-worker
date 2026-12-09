package com.streamarr.transcode.worker;

import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;

import build.buf.gen.streamarr.transcode.v1.StartSubtitleExtractionCommand;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionFailure;
import build.buf.gen.streamarr.transcode.v1.WorkerSessionAccepted;
import com.streamarr.transcode.engine.subtitle.ExtractedSubtitleTrack;
import com.streamarr.transcode.engine.subtitle.SubtitleExtraction;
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
import java.util.function.Consumer;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

/**
 * Runs the subtitle extraction attempts of one worker session, each on a virtual thread of its own,
 * and sends each attempt's report in a report call of its own (streamarr/streamarr-server#60, ADR
 * 0113). An attempt that the worker refuses also ends with its report, so the control stream's
 * thread never waits for the extraction or for the server. An attempt that ends without the
 * server's answer, or that the server cancels, ends with one event instead. This object's monitor
 * guards the attempts and the capacity's units, and no thread waits under it.
 */
@Slf4j
final class WorkerSubtitleExtractionSession implements AutoCloseable {

  /** The most bytes of a document or font that one chunk carries, whatever the stated limit. */
  static final int CHUNK_BYTES = 64 * 1024;

  private final SubtitleExtractor extractor;
  private final WorkerSubtitleExtractionMapper mapper;
  private final SubtitleExtractionReportCall.Opener opener;
  // Sends the event that an attempt has ended without a report. It takes the worker monitor, so it
  // never runs under this object's monitor.
  private final Consumer<UUID> endedWithoutReport;
  private final SubtitleLostLines lostLines;
  private final ExecutorService executor;
  private final int capacity;
  private final Map<UUID, ExtractionAttempt> attempts = new HashMap<>();
  // Guarded by this object's monitor.
  private int unitsInUse;
  // The server states its limits when it accepts the session, before it starts any attempt.
  private final AtomicReference<SubtitleExtractionLimits> limits =
      new AtomicReference<>(limitsOf(WorkerSessionAccepted.getDefaultInstance()));

  @Builder(access = AccessLevel.PACKAGE)
  private WorkerSubtitleExtractionSession(
      @NonNull SubtitleExtractor extractor,
      @NonNull WorkerSubtitleExtractionMapper mapper,
      @NonNull SubtitleExtractionReportCall.Opener opener,
      @NonNull Consumer<UUID> endedWithoutReport,
      @NonNull SubtitleLostLines lostLines,
      @NonNull ExecutorService executor,
      int capacity) {
    this.extractor = extractor;
    this.mapper = mapper;
    this.opener = opener;
    this.endedWithoutReport = endedWithoutReport;
    this.lostLines = lostLines;
    this.executor = executor;
    this.capacity = capacity;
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
        .pgsDocumentLengthLimit(
            dataLengthLimit == 0
                ? noData
                : stated(
                    accepted.hasSubtitlePgsDocumentLengthLimitBytes(),
                    accepted.getSubtitlePgsDocumentLengthLimitBytes()))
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
   * Starts the attempt on a thread of its own, holding a unit of the capacity when one is free. A
   * start for an attempt that already runs is ignored, and so is any start once the session has
   * ended.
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

      var attempt = new ExtractionAttempt(attemptId, command, tryTakeUnit());
      attempts.put(attemptId, attempt);
      executor.execute(attempt);
    }
  }

  // Guarded by this object's monitor. The server sends an attempt only against a free unit, so an
  // attempt finds none only when the server counts its attempts differently from the worker.
  private boolean tryTakeUnit() {
    if (unitsInUse >= capacity) {
      return false;
    }

    unitsInUse++;
    return true;
  }

  /**
   * Answers a cancel command on the control stream's thread, which waits for neither FFmpeg nor the
   * server. The attempt's extraction stops, its open report call ends, and it sends no report.
   */
  void cancel(@NonNull UUID attemptId) {
    if (cancelAttempt(attemptId)) {
      endedWithoutReport.accept(attemptId);
    }
  }

  // Decides in one section who sends the event that answers the cancel command: the attempt's own
  // thread while the worker knows the attempt, or the caller at once when it knows none, as when
  // the attempt's own event has already left.
  private synchronized boolean cancelAttempt(UUID attemptId) {
    var attempt = attempts.get(attemptId);
    if (attempt == null) {
      return true;
    }

    attempt.cancel(new CancellationException("The server cancelled the attempt"));
    return false;
  }

  // Never waits, so the worker ends a session under its monitor. No report of the ended session is
  // ever sent: each attempt's extraction stops, its open report call ends, and a call that it has
  // yet to open finds the session ended. The server learns of these ends from the session's end, so
  // the worker drops the events that they would send.
  synchronized void shutdown() {
    var sessionEnded = new CancellationException("The worker session ended");
    attempts.values().forEach(attempt -> attempt.cancel(sessionEnded));
    executor.shutdownNow();
  }

  // Waits for the attempts' threads, which open their report calls and send their events under the
  // worker monitor; the worker therefore closes a session's extractions only after releasing it.
  @Override
  public void close() {
    shutdown();
    executor.close();
  }

  private final class ExtractionAttempt implements Runnable {

    private final UUID attemptId;
    private final StartSubtitleExtractionCommand command;
    private final boolean holdsUnit;
    private final AtomicReference<Thread> thread = new AtomicReference<>();
    private final AtomicReference<SubtitleExtractionReportCall> call = new AtomicReference<>();
    // Set under WorkerSubtitleExtractionSession.this, where the attempt's end also reads it.
    private volatile boolean cancelled;

    private ExtractionAttempt(
        UUID attemptId, StartSubtitleExtractionCommand command, boolean holdsUnit) {
      this.attemptId = attemptId;
      this.command = command;
      this.holdsUnit = holdsUnit;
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

      var answered = false;
      try {
        answered = report(extracted());
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      } finally {
        end(answered);
      }
    }

    // The server counts the attempt until its report call ends, so freeing the unit before the
    // call opens or the event leaves keeps the worker's count from exceeding the server's.
    private SubtitleReport extracted() throws InterruptedException {
      try {
        return extraction();
      } finally {
        releaseUnit();
      }
    }

    private SubtitleReport extraction() throws InterruptedException {
      if (!holdsUnit) {
        log.debug("Refusing subtitle extraction attempt {}: every unit is in use", attemptId);
        return new SubtitleReport.Failed(
            SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_NO_FREE_CAPACITY);
      }

      return switch (mapper.map(command, limits.get())) {
        case WorkerSubtitleExtractionMapper.Mapping.Refused(var failure) ->
            new SubtitleReport.Failed(failure);
        case WorkerSubtitleExtractionMapper.Mapping.Mapped(var request) -> extract(request);
      };
    }

    private void releaseUnit() {
      if (!holdsUnit) {
        return;
      }

      synchronized (WorkerSubtitleExtractionSession.this) {
        unitsInUse--;
      }
    }

    private SubtitleReport extract(SubtitleExtractionRequest request) throws InterruptedException {
      try {
        var extraction = extractor.extract(request);
        countLostLines(extraction);
        return new SubtitleReport.Extracted(extraction);
      } catch (RuntimeException exception) {
        log.error("Subtitle extraction attempt {} failed unexpectedly", attemptId, exception);
        return new SubtitleReport.Failed(
            SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_EXECUTION_FAILED);
      }
    }

    private void countLostLines(SubtitleExtraction extraction) {
      var tracks = extraction.tracks();
      for (var position = 0; position < tracks.size(); position++) {
        if (tracks.get(position) instanceof ExtractedSubtitleTrack track) {
          countLostLines(position, track);
        }
      }
    }

    // A damaged track is an extracted track that lost lines of its source.
    private void countLostLines(int position, ExtractedSubtitleTrack track) {
      lostLines.count(track);
      var lost =
          track.lostNotUtf8LineCount()
              + track.lostAssDrawingLineCount()
              + track.lostOtherLineCount();
      if (lost == 0) {
        return;
      }

      log.warn(
          "Subtitle extraction attempt {} lost lines of track {}: {} not UTF-8, {} ASS drawings,"
              + " {} for another reason",
          attemptId,
          position,
          track.lostNotUtf8LineCount(),
          track.lostAssDrawingLineCount(),
          track.lostOtherLineCount());
    }

    // Returns whether the server answered the report. A cancel that comes before the call is set
    // finds no call to end, so the attempt opens none.
    private boolean report(SubtitleReport report) throws InterruptedException {
      var reportCall =
          SubtitleExtractionReportCall.builder()
              .attemptId(command.getRequest().getSubtitleExtractionAttemptId())
              .report(report)
              .chunkBytes(Math.clamp(limits.get().dataLengthLimit(), 1, CHUNK_BYTES))
              .build();
      call.set(reportCall);
      if (cancelled) {
        return false;
      }

      try {
        return reportCall.send(opener);
      } catch (StatusException | RuntimeException e) {
        log.warn(
            "Subtitle extraction attempt {} ended without the server's answer to its report",
            attemptId,
            e);
        return false;
      }
    }

    // An attempt that sends the event stays known until the event has left, so a cancel command
    // either finds the attempt, whose thread sends the one event, or finds none and sends the event
    // itself.
    private void end(boolean answered) {
      if (forgetIfAnswered(answered)) {
        return;
      }

      try {
        endedWithoutReport.accept(attemptId);
      } finally {
        forget();
      }
    }

    // Decides and forgets in one section, so no cancel finds an attempt that sends no event.
    private boolean forgetIfAnswered(boolean answered) {
      synchronized (WorkerSubtitleExtractionSession.this) {
        if (cancelled || !answered) {
          return false;
        }

        attempts.remove(attemptId, this);
        return true;
      }
    }

    private void forget() {
      synchronized (WorkerSubtitleExtractionSession.this) {
        attempts.remove(attemptId, this);
      }
    }
  }
}
