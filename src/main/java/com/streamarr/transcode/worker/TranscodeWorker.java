package com.streamarr.transcode.worker;

import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.protocol.ProtoUuid.toProto;

import build.buf.gen.streamarr.transcode.v1.AudioFeature;
import build.buf.gen.streamarr.transcode.v1.AudioRenditionSegment;
import build.buf.gen.streamarr.transcode.v1.CancelProbeCommand;
import build.buf.gen.streamarr.transcode.v1.CancelSubtitleExtractionCommand;
import build.buf.gen.streamarr.transcode.v1.ContainerFormat;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import build.buf.gen.streamarr.transcode.v1.HoldBackCommand;
import build.buf.gen.streamarr.transcode.v1.HoldBackJobAttempts;
import build.buf.gen.streamarr.transcode.v1.JobAttemptCompleted;
import build.buf.gen.streamarr.transcode.v1.JobAttemptFailed;
import build.buf.gen.streamarr.transcode.v1.JobAttemptFailure;
import build.buf.gen.streamarr.transcode.v1.JobAttemptProgress;
import build.buf.gen.streamarr.transcode.v1.JobAttemptStarted;
import build.buf.gen.streamarr.transcode.v1.JobAttemptStopped;
import build.buf.gen.streamarr.transcode.v1.PauseJobAttempts;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptEndedWithoutReport;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptReportMetadata;
import build.buf.gen.streamarr.transcode.v1.ProbeCapacityChanged;
import build.buf.gen.streamarr.transcode.v1.ProbeStreamInfo;
import build.buf.gen.streamarr.transcode.v1.ReportProbeAttemptRequest;
import build.buf.gen.streamarr.transcode.v1.ReportProbeAttemptResponse;
import build.buf.gen.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import build.buf.gen.streamarr.transcode.v1.ReportSubtitleExtractionAttemptResponse;
import build.buf.gen.streamarr.transcode.v1.SegmentContentType;
import build.buf.gen.streamarr.transcode.v1.SegmentUploadMetadata;
import build.buf.gen.streamarr.transcode.v1.SourceEndedEarly;
import build.buf.gen.streamarr.transcode.v1.SourceStreamEnd;
import build.buf.gen.streamarr.transcode.v1.SourceStreamWithoutSamples;
import build.buf.gen.streamarr.transcode.v1.StartProbeCommand;
import build.buf.gen.streamarr.transcode.v1.StartSubtitleExtractionCommand;
import build.buf.gen.streamarr.transcode.v1.StartVariantCommand;
import build.buf.gen.streamarr.transcode.v1.StopVariantCommand;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionAttemptEndedWithoutReport;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionAttemptReportMetadata;
import build.buf.gen.streamarr.transcode.v1.TranscodeWorkerServiceGrpc;
import build.buf.gen.streamarr.transcode.v1.TranscodeWorkerServiceGrpc.TranscodeWorkerServiceBlockingV2Stub;
import build.buf.gen.streamarr.transcode.v1.UploadSegmentRequest;
import build.buf.gen.streamarr.transcode.v1.UploadSegmentResponse;
import build.buf.gen.streamarr.transcode.v1.Uuid;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.VideoEncodersChanged;
import build.buf.gen.streamarr.transcode.v1.WorkerCapabilities;
import build.buf.gen.streamarr.transcode.v1.WorkerIdentity;
import build.buf.gen.streamarr.transcode.v1.WorkerRegistration;
import build.buf.gen.streamarr.transcode.v1.WorkerSessionAccepted;
import build.buf.gen.streamarr.transcode.v1.YieldToSeekCommand;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnsafeByteOperations;
import com.streamarr.transcode.engine.AttemptOutcome;
import com.streamarr.transcode.engine.AttemptOutcome.Completed;
import com.streamarr.transcode.engine.AttemptOutcome.Failed;
import com.streamarr.transcode.engine.AttemptOutcome.Stopped;
import com.streamarr.transcode.engine.AttemptOutcome.StreamsWithoutSamples;
import com.streamarr.transcode.engine.DeliveryCancellation;
import com.streamarr.transcode.engine.EncoderBackend;
import com.streamarr.transcode.engine.FfmpegTranscodeEngine;
import com.streamarr.transcode.engine.HardwareEncoderFault;
import com.streamarr.transcode.engine.MonotonicClock;
import com.streamarr.transcode.engine.Producer;
import com.streamarr.transcode.engine.ProducerFailure;
import com.streamarr.transcode.engine.SegmentMemoryBudget;
import com.streamarr.transcode.engine.SourceAudio;
import com.streamarr.transcode.engine.SourceEnd;
import com.streamarr.transcode.engine.Speaker;
import com.streamarr.transcode.engine.SpeakerLayout;
import com.streamarr.transcode.engine.StreamTime;
import com.streamarr.transcode.engine.TrackFrames;
import com.streamarr.transcode.engine.TranscodeRequest;
import com.streamarr.transcode.engine.UnadvertisedCodecFamilyException;
import com.streamarr.transcode.engine.fmp4.ProducedSegment;
import com.streamarr.transcode.engine.subtitle.SubtitleExtractor;
import com.streamarr.transcode.probe.DownmixLevels;
import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.probe.FirstAudioFrames;
import com.streamarr.transcode.probe.FirstSampleTime;
import com.streamarr.transcode.probe.SourceStarts;
import com.streamarr.transcode.protocol.ProtoUuid;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.StatusException;
import io.grpc.stub.BlockingClientCall;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

@Slf4j
// The worker's monitor guards the whole session, so each operation that the session carries
// reaches this class: jobs, probes and subtitle extractions.
@SuppressWarnings("java:S6539")
public final class TranscodeWorker implements AutoCloseable {

  private static final int CONNECTION_TIMEOUT_SECONDS = 5;
  // The most bytes of a segment that one upload message carries.
  private static final int UPLOAD_MESSAGE_BYTES = 64 * 1024;
  private static final Duration PROBE_SUMMARY_INTERVAL = Duration.ofMinutes(1);
  private static final Duration PROBE_CAPACITY_REFRESH_INTERVAL = Duration.ofSeconds(1);
  private static final Duration JOB_ATTEMPT_PROGRESS_INTERVAL = Duration.ofSeconds(1);
  // The heap that the worker keeps for everything besides FFmpeg's output.
  private static final long HEAP_RESERVE_BYTES = 512L * 1024 * 1024;

  private final TranscodeWorkerConfiguration configuration;
  private final FfmpegTranscodeEngine engine;
  private final WorkerMediaSourceResolver sources;
  private final WorkerVariantJobMapper jobMapper;
  private final FfprobeExecutor ffprobe;
  private final SubtitleExtractor subtitleExtractor;
  private final WorkerSubtitleExtractionMapper subtitleMapper;
  private final SubtitleLostLines subtitleLostLines;
  private final WorkerRuntime runtime;
  private final SegmentMemoryBudget memoryBudget;
  private final int maximumCopies;
  private final SegmentMemoryBudget copyMemoryBudget;
  private final ProbeSummary probeSummary;
  private final ProbeCapacities probeCapacities;
  private final IgnoredCommands ignoredCommands;
  private final Supplier<ScheduledExecutorService> holdBackReleases;
  private final MonotonicClock clock;
  // Changed under this monitor, and concurrent so that copyFullness reads them without it: a start
  // holds the monitor while it resolves the source and launches FFmpeg, which a stalled mount can
  // block.
  private final Map<UUID, ActiveAttempt> activeAttempts = new ConcurrentHashMap<>();
  private final Map<UUID, PendingRead> pendingReads = new ConcurrentHashMap<>();
  private final Set<Thread> stopThreads = new HashSet<>();

  private ManagedChannel channel;
  private StreamObserver<EstablishWorkerSessionRequest> requests;
  private WorkerSessionAccepted workerSession;
  private final AtomicReference<SegmentUploadLimit> uploadLimit;
  private WorkerProbeSession probeSession;
  private WorkerSubtitleExtractionSession subtitleSession;
  private ScheduledExecutorService sessionTimers;
  private ScheduledExecutorService encoderRecheckTimer;
  private Optional<GrantedCapacities> sentCapacities = Optional.empty();
  private CompletableFuture<Void> disconnected;
  private final AtomicReference<WorkerResponseObserver> responseObserver = new AtomicReference<>();

  @Builder
  private TranscodeWorker(
      @NonNull TranscodeWorkerConfiguration configuration,
      @NonNull FfmpegTranscodeEngine engine,
      @NonNull FfprobeExecutor ffprobe,
      @NonNull SubtitleExtractor subtitleExtractor,
      @NonNull WorkerRuntime runtime,
      ProbeSummary probeSummary,
      IgnoredCommands ignoredCommands,
      SubtitleLostLines subtitleLostLines,
      Supplier<ScheduledExecutorService> holdBackReleases,
      long maximumHeapBytes,
      @NonNull MonotonicClock clock) {
    this.configuration = configuration;
    this.engine = engine;
    this.ffprobe = ffprobe;
    this.subtitleExtractor = subtitleExtractor;
    this.runtime = runtime;
    this.clock = clock;
    uploadLimit = new AtomicReference<>(new SegmentUploadLimit(0, clock));
    this.probeSummary = probeSummary == null ? new ProbeSummary(clock) : probeSummary;
    this.ignoredCommands = ignoredCommands == null ? new IgnoredCommands() : ignoredCommands;
    this.subtitleLostLines =
        subtitleLostLines == null ? new SubtitleLostLines() : subtitleLostLines;
    this.holdBackReleases = holdBackReleases == null ? HoldBacks::releaseThread : holdBackReleases;
    this.probeCapacities =
        ProbeCapacities.builder()
            .clock(clock)
            .backgroundProbeCapacity(configuration.backgroundProbeCapacity())
            .onChange(this::sendProbeCapacityChange)
            .build();
    memoryBudget = SegmentMemoryBudget.forSlots(configuration.availableSlots());
    maximumCopies = copiesWithin(maximumHeapBytes, configuration.availableSlots());
    copyMemoryBudget = SegmentMemoryBudget.forCopies(maximumCopies);
    log.info(
        "The worker runs up to {} copies at once: what its {} MiB heap holds after the encodes'"
            + " memory and a reserve",
        maximumCopies,
        maximumHeapBytes / (1024 * 1024));
    sources = new WorkerMediaSourceResolver(configuration.sourceNamespaces());
    jobMapper = new WorkerVariantJobMapper(sources, engine::burnInSubtitleFormats);
    subtitleMapper = new WorkerSubtitleExtractionMapper(sources);
  }

  /**
   * A builder for a worker that connects over gRPC and holds the copies that fit in the JVM's
   * maximum heap, which the JVM sizes from the container's memory limit.
   */
  public static TranscodeWorkerBuilder builder() {
    return new TranscodeWorkerBuilder()
        .runtime(new GrpcWorkerRuntime())
        .maximumHeapBytes(Runtime.getRuntime().maxMemory());
  }

  // Copies hold FFmpeg's output in the heap, beside the encodes' memory and the reserve.
  private static int copiesWithin(long heapBytes, int slots) {
    var copyBytes = heapBytes - HEAP_RESERVE_BYTES - slots * SegmentMemoryBudget.PRODUCER_BYTES;
    return Math.clamp(copyBytes / SegmentMemoryBudget.PRODUCER_BYTES, 0, Integer.MAX_VALUE);
  }

  /**
   * The share of the copies that the worker's heap holds that run now, from 0 to 1; 1 when the heap
   * holds none, so an autoscaler reads a worker that cannot copy as full.
   */
  public double copyFullness() {
    if (maximumCopies == 0) {
      return 1;
    }

    return (double) placesInUse(true) / maximumCopies;
  }

  /**
   * The segments that wait for one of the upload calls that the server accepts from the worker at
   * once to end.
   */
  public int queuedSegmentUploads() {
    return uploadLimit.get().queued();
  }

  /**
   * Connects to the server and waits until it accepts the worker session. The wait spans a server
   * that is still starting, up to the configured session acceptance timeout, and ends early when
   * the worker closes.
   *
   * @throws SessionAcceptanceTimeoutException when the server has not accepted the session in time
   */
  public void start(String host, int port)
      throws IOException, InterruptedException, ExecutionException, TimeoutException {
    var timeout = configuration.sessionAcceptanceTimeout();
    log.info("Waiting for the Streamarr server at {}:{} to accept the worker session", host, port);
    // Waits without the monitor, so that close() can end the wait.
    var accepted = openSession(host, port);
    try {
      accepted.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException _) {
      throw new SessionAcceptanceTimeoutException(host, port, timeout);
    }
  }

  private synchronized CompletableFuture<WorkerSessionAccepted> openSession(String host, int port)
      throws IOException {
    if (channel != null) {
      throw new IllegalStateException("Transcode worker is already started");
    }

    channel = runtime.openChannel(configuration, InetSocketAddress.createUnresolved(host, port));
    var accepted = new CompletableFuture<WorkerSessionAccepted>();
    var sessionRequests = new AtomicReference<StreamObserver<EstablishWorkerSessionRequest>>();
    Consumer<UUID> endedWithoutReport =
        attemptId -> sendEndedWithoutReport(sessionRequests.get(), attemptId);
    probeSession =
        WorkerProbeSession.builder()
            .ffprobe(ffprobe)
            .sources(sources)
            .endedWithoutReport(endedWithoutReport)
            .reports(
                ProbeReportSender.builder()
                    .opener(
                        (metadata, context) ->
                            openProbeReport(sessionRequests.get(), metadata, context))
                    .endedWithoutReport(endedWithoutReport)
                    .executor(runtime.newProbeReportScope())
                    .build())
            .executor(runtime.newProbeScope())
            .capacities(probeCapacities)
            .summary(probeSummary)
            .build();
    subtitleSession =
        WorkerSubtitleExtractionSession.builder()
            .extractor(subtitleExtractor)
            .mapper(subtitleMapper)
            .opener(
                (metadata, context) -> openSubtitleReport(sessionRequests.get(), metadata, context))
            .endedWithoutReport(
                attemptId -> sendSubtitleEndedWithoutReport(sessionRequests.get(), attemptId))
            .lostLines(subtitleLostLines)
            .executor(runtime.newSubtitleExtractionScope())
            .capacity(configuration.subtitleExtractionCapacity())
            .build();
    sessionTimers =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofVirtual().name("session-timers").factory());
    sessionTimers.scheduleAtFixedRate(
        this::logProbeSummary,
        PROBE_SUMMARY_INTERVAL.toMillis(),
        PROBE_SUMMARY_INTERVAL.toMillis(),
        TimeUnit.MILLISECONDS);
    sessionTimers.scheduleAtFixedRate(
        probeCapacities::reopenKeyframePacketScansWhenIdle,
        PROBE_CAPACITY_REFRESH_INTERVAL.toMillis(),
        PROBE_CAPACITY_REFRESH_INTERVAL.toMillis(),
        TimeUnit.MILLISECONDS);
    // The test encode of a withdrawn hardware encoder runs off the worker monitor (ADR 0044), and
    // on its own thread: it can take its whole deadline, and progress reports must not wait for it.
    // A GPU reshape test encode that did not finish within its deadline runs again on that thread,
    // with a longer deadline of its own, which can hold back a withdrawn encoder's recheck as long.
    encoderRecheckTimer =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofVirtual().name("encoder-recheck").factory());
    encoderRecheckTimer.scheduleWithFixedDelay(
        runAgainAfterAFailure("recheck of withdrawn encoders", this::recheckWithdrawnEncoders),
        configuration.hardwareEncoderRecheckInterval().toMillis(),
        configuration.hardwareEncoderRecheckInterval().toMillis(),
        TimeUnit.MILLISECONDS);
    encoderRecheckTimer.scheduleWithFixedDelay(
        runAgainAfterAFailure(
            "retest of unfinished GPU reshape test encodes",
            engine::retestUnfinishedGpuReshapeTestEncodes),
        configuration.hardwareEncoderRecheckInterval().toMillis(),
        configuration.hardwareEncoderRecheckInterval().toMillis(),
        TimeUnit.MILLISECONDS);
    // A fixed delay keeps a second between reports even after the monitor delayed one.
    sessionTimers.scheduleWithFixedDelay(
        this::reportJobAttemptProgress,
        JOB_ATTEMPT_PROGRESS_INTERVAL.toMillis(),
        JOB_ATTEMPT_PROGRESS_INTERVAL.toMillis(),
        TimeUnit.MILLISECONDS);
    disconnected = new CompletableFuture<>();
    var observer = new WorkerResponseObserver(accepted, probeSession, subtitleSession);
    responseObserver.set(observer);
    // Waiting for the channel to become ready lets the worker start before the server listens.
    requests =
        TranscodeWorkerServiceGrpc.newStub(channel)
            .withWaitForReady()
            .establishWorkerSession(observer);
    sessionRequests.set(requests);
    send(registration());
    return accepted;
  }

  public boolean hasAcceptedSession() {
    var observer = responseObserver.get();
    return observer != null && observer.sessionAccepted && !observer.sessionDisconnected.isDone();
  }

  public void awaitDisconnection() throws InterruptedException {
    try {
      disconnected.get();
    } catch (ExecutionException e) {
      throw new WorkerJobException("Worker session failed", e);
    }
  }

  private EstablishWorkerSessionRequest registration() {
    var capabilities = WorkerCapabilities.newBuilder();
    capabilities.addProbeVersions(FfprobeExecutor.PROBE_VERSION);
    capabilities.addMeasurementVersions(FfprobeExecutor.MEASUREMENT_VERSION);
    capabilities.addAllBitstreamRewrites(BitstreamRewrites.declared());
    capabilities.addAllVideoCopyFeatures(PlannedCopies.declaredFeatures());
    capabilities.addAudioFeatures(AudioFeature.AUDIO_FEATURE_RENDITIONS);
    capabilities.addAllSubtitleExtractionVersions(
        WorkerSubtitleExtractionMapper.SUBTITLE_EXTRACTION_VERSIONS);
    engine.workerVerifiedEncoders().stream()
        .map(WorkerVideoEncoders::toProto)
        .forEach(capabilities::addVideoEncoders);
    engine.softwareEncoders().stream()
        .map(WorkerVideoEncoders::toProto)
        .forEach(capabilities::addSoftwareVideoEncoders);
    capabilities.addAllBurnInSubtitleFormats(
        BurnedInSubtitles.advertised(engine.burnInSubtitleFormats()));
    configuration.sourceNamespaces().keySet().stream()
        .map(ProtoUuid::toProto)
        .forEach(capabilities::addSourceNamespaceIds);
    var granted = probeCapacities.granted();
    sentCapacities = Optional.of(granted);
    var registration =
        WorkerRegistration.newBuilder()
            .setWorker(identity())
            .setCapabilities(capabilities)
            .setAvailableSlots(configuration.availableSlots())
            .setBackgroundProbeCapacity(granted.backgroundProbeCapacity())
            .setPlaybackProbeCapacity(granted.playbackProbeCapacity())
            .setKeyframePacketScanCapacity(granted.keyframePacketScanCapacity())
            .setBackgroundProbeCapacityControl(granted.backgroundProbeCapacityControl())
            .setSubtitleExtractionCapacity(configuration.subtitleExtractionCapacity());
    return EstablishWorkerSessionRequest.newBuilder().setRegistration(registration).build();
  }

  // A scheduled task that throws runs no more, and its failure stays in a future that nobody reads.
  private static Runnable runAgainAfterAFailure(String task, Runnable work) {
    return () -> runLoggingAFailure(task, work);
  }

  private static void runLoggingAFailure(String task, Runnable work) {
    try {
      work.run();
    } catch (RuntimeException e) {
      log.error("The {} failed; it runs again at its next interval", task, e);
    }
  }

  private void recheckWithdrawnEncoders() {
    if (engine.hasWithdrawnEncoders() && engine.recheckWithdrawnEncoders()) {
      reportVideoEncodersChanged();
    }
  }

  // Reads and sends the encoders under the worker monitor that orders every message, so the last
  // change sent always lists the encoders that the worker offers now.
  private synchronized void reportVideoEncodersChanged() {
    var changed = VideoEncodersChanged.newBuilder();
    engine.workerVerifiedEncoders().stream()
        .map(WorkerVideoEncoders::toProto)
        .forEach(changed::addVideoEncoders);
    tryReport(EstablishWorkerSessionRequest.newBuilder().setVideoEncodersChanged(changed).build());
  }

  // Reads the capacities under the worker monitor that orders every message, so the last message
  // sent always carries the latest values, whichever thread changed them.
  private synchronized void sendProbeCapacityChange() {
    var granted = probeCapacities.granted();
    if (requests == null || sentCapacities.isEmpty() || sentCapacities.get().equals(granted)) {
      return;
    }

    sentCapacities = Optional.of(granted);
    tryReport(
        EstablishWorkerSessionRequest.newBuilder()
            .setProbeCapacityChanged(
                ProbeCapacityChanged.newBuilder()
                    .setBackgroundProbeCapacity(granted.backgroundProbeCapacity())
                    .setKeyframePacketScanCapacity(granted.keyframePacketScanCapacity()))
            .build());
  }

  private void logProbeSummary() {
    probeSummary
        .takeInterval()
        .ifPresent(
            interval ->
                log.info(
                    "Probes in the last {}: {} started, {} finished, {} cancelled, failures {},"
                        + " average time {} ms, {} running; {} playback slots, capacities {}; {}"
                        + " brakes",
                    PROBE_SUMMARY_INTERVAL,
                    interval.started(),
                    interval.finished(),
                    interval.cancelled(),
                    interval.failures(),
                    interval.averageDuration().toMillis(),
                    interval.running(),
                    configuration.availableSlots(),
                    probeCapacities.granted(),
                    probeCapacities.takeBrakeCount()));
  }

  private WorkerIdentity identity() {
    return WorkerIdentity.newBuilder()
        .setWorkerId(toProto(configuration.workerId()))
        .setBootId(toProto(configuration.bootId()))
        .build();
  }

  // Opens the report call while the session that produced the report is still the accepted one.
  private synchronized Optional<
          BlockingClientCall<ReportProbeAttemptRequest, ReportProbeAttemptResponse>>
      openProbeReport(
          StreamObserver<EstablishWorkerSessionRequest> sessionRequests,
          ProbeAttemptReportMetadata.Builder metadata,
          Context context) {
    if (requests == null || requests != sessionRequests || workerSession == null) {
      return Optional.empty();
    }

    metadata.setWorkerSessionId(workerSession.getWorkerSessionId()).setWorker(identity());
    return Optional.of(
        openWithTheUploadDeadline(
            context, TranscodeWorkerServiceBlockingV2Stub::reportProbeAttempt));
  }

  // Opens the report call while the session that started the attempt is still the accepted one.
  private synchronized Optional<
          BlockingClientCall<
              ReportSubtitleExtractionAttemptRequest, ReportSubtitleExtractionAttemptResponse>>
      openSubtitleReport(
          StreamObserver<EstablishWorkerSessionRequest> sessionRequests,
          SubtitleExtractionAttemptReportMetadata.Builder metadata,
          Context context) {
    if (requests == null || requests != sessionRequests || workerSession == null) {
      return Optional.empty();
    }

    metadata.setWorkerSessionId(workerSession.getWorkerSessionId()).setWorker(identity());
    return Optional.of(
        openWithTheUploadDeadline(
            context, TranscodeWorkerServiceBlockingV2Stub::reportSubtitleExtractionAttempt));
  }

  // Holds this monitor. The deadline covers the call from its opening to the server's answer. The
  // call starts in the context, so cancelling the context ends the call from any thread without
  // touching it: only the thread that opened the call uses it, as BlockingClientCall allows one
  // thread to write and one to read.
  private <Q, R> BlockingClientCall<Q, R> openWithTheUploadDeadline(
      Context context,
      Function<TranscodeWorkerServiceBlockingV2Stub, BlockingClientCall<Q, R>> open) {
    var stub =
        TranscodeWorkerServiceGrpc.newBlockingV2Stub(channel)
            .withDeadlineAfter(configuration.uploadDeadline());
    var previous = context.attach();
    try {
      return open.apply(stub);
    } finally {
      context.detach(previous);
    }
  }

  // Sends the event only on the session that started the probe attempt: a later session never
  // learns of an earlier session's probe attempt.
  private synchronized void sendEndedWithoutReport(
      StreamObserver<EstablishWorkerSessionRequest> sessionRequests, UUID probeAttemptId) {
    if (requests == null || requests != sessionRequests) {
      return;
    }

    tryReport(
        EstablishWorkerSessionRequest.newBuilder()
            .setProbeAttemptEndedWithoutReport(
                ProbeAttemptEndedWithoutReport.newBuilder()
                    .setProbeAttemptId(toProto(probeAttemptId)))
            .build());
  }

  // Sends the event only on the session that started the subtitle extraction attempt: a later
  // session never learns of an earlier session's attempt.
  private synchronized void sendSubtitleEndedWithoutReport(
      StreamObserver<EstablishWorkerSessionRequest> sessionRequests, UUID attemptId) {
    if (requests == null || requests != sessionRequests) {
      return;
    }

    tryReport(
        EstablishWorkerSessionRequest.newBuilder()
            .setSubtitleExtractionAttemptEndedWithoutReport(
                SubtitleExtractionAttemptEndedWithoutReport.newBuilder()
                    .setSubtitleExtractionAttemptId(toProto(attemptId)))
            .build());
  }

  @SuppressWarnings("java:S3398") // Job lifecycle belongs to the worker, not its gRPC observer.
  private void startVariant(StartVariantCommand command, WorkerProbeSession session) {
    var job = command.getJob();
    if (!isRunnableHere(command)) {
      reportFailure(job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
      return;
    }

    if (WorkerVariantJobMapper.readsItsAudio(job)
        || WorkerVariantJobMapper.searchesForItsKeyframe(job)) {
      startReading(command, session);
      return;
    }

    startWith(command, new ChosenAudio.NotRead(), Optional.empty());
  }

  // The stop waits for FFmpeg to exit, so it runs without the monitor that uploads need.
  private void startWith(
      StartVariantCommand command, ChosenAudio chosenAudio, Optional<Duration> readPosition) {
    if (startAttempt(command, chosenAudio, readPosition) instanceof Orphaned(var producer)) {
      producer.stop();
    }
  }

  // A job that names its audio's output layout needs the source layout and sample facts (ADR 0050),
  // and a job that carries a keyframe search time searches the source for its keyframe (ADR 0037).
  // Both read on the attempt's own thread, so the control stream keeps delivering commands while
  // they read: a stop for the attempt or the session's end interrupts the read. The attempt counts
  // against the probe capacities from the read's start, since the read loads the host as the
  // encode does. A start that its session's stream delivers after the session ended starts no
  // read: no cleanup of that session would end it.
  private synchronized void startReading(StartVariantCommand command, WorkerProbeSession session) {
    var jobAttemptId = fromProto(command.getJob().getJobAttemptId());
    if (probeSession != session || requests == null) {
      log.debug("Ignoring job attempt {}: its worker session has ended", jobAttemptId);
      return;
    }

    if (refuseWhenFull(command.getJob())) {
      return;
    }

    var searchProgress = new KeyframeSearchProgress();
    var reading =
        Thread.ofVirtual()
            .name("read-source-" + jobAttemptId)
            .unstarted(() -> readAndStart(command, searchProgress));
    pendingReads.put(jobAttemptId, new PendingRead(command.getJob(), reading, searchProgress));
    probeCapacities.jobAttemptStarted(jobAttemptId);
    reading.start();
  }

  private void readAndStart(StartVariantCommand command, KeyframeSearchProgress searchProgress) {
    var job = command.getJob();
    ChosenAudio chosenAudio = new ChosenAudio.NotRead();
    if (WorkerVariantJobMapper.readsItsAudio(job)) {
      chosenAudio = readChosenAudio(job);
    }

    Optional<Duration> readPosition;
    try {
      readPosition = readPosition(job, chosenAudio, searchProgress);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return;
    } catch (RuntimeException e) {
      failAfterRead(job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED, e);
      return;
    }

    if (startAfterRead(command, chosenAudio, readPosition) instanceof Orphaned(var producer)) {
      producer.stop();
    }
  }

  // A job that the mapper refuses, or whose audio could not be read, is refused when the attempt
  // starts, as without a search.
  private Optional<Duration> readPosition(
      VariantJob job, ChosenAudio chosenAudio, KeyframeSearchProgress searchProgress)
      throws InterruptedException {
    if (!WorkerVariantJobMapper.searchesForItsKeyframe(job)
        || chosenAudio instanceof ChosenAudio.NotAnAudioStream
        || chosenAudio instanceof ChosenAudio.Unreadable) {
      return Optional.empty();
    }

    TranscodeRequest request;
    try {
      request = jobMapper.map(job, chosenAudio);
    } catch (InvalidJobSpecificationException _) {
      return Optional.empty();
    }

    return engine.readPosition(request, searchProgress::add);
  }

  // A stop or the session's end that claimed the attempt during the read already settled it.
  private synchronized AttemptStart startAfterRead(
      StartVariantCommand command, ChosenAudio chosenAudio, Optional<Duration> readPosition) {
    var jobAttemptId = fromProto(command.getJob().getJobAttemptId());
    if (pendingReads.remove(jobAttemptId) == null) {
      return new Refused();
    }

    var start = startAttempt(command, chosenAudio, readPosition);
    if (start instanceof Refused) {
      probeCapacities.jobAttemptEnded(jobAttemptId);
    }

    return start;
  }

  private synchronized void failAfterRead(
      VariantJob job, JobAttemptFailure failure, RuntimeException cause) {
    var jobAttemptId = fromProto(job.getJobAttemptId());
    if (pendingReads.remove(jobAttemptId) == null) {
      return;
    }

    probeCapacities.jobAttemptEnded(jobAttemptId);
    log.error(
        "The search for the keyframe that job attempt {} reads from failed", jobAttemptId, cause);
    reportFailure(job, failure);
  }

  // ffprobe runs on a thread of its own, so the wait for it ends at the timeout even when the
  // process cannot exit, as one blocked on an unresponsive mount cannot; the interrupt then asks
  // the process to die.
  private ChosenAudio readChosenAudio(VariantJob job) {
    var read = new FutureTask<ChosenAudio>(() -> readSourceAudio(job));
    Thread.ofVirtual().name("ffprobe-audio-" + fromProto(job.getJobAttemptId())).start(read);
    var timeout = configuration.audioStreamReadTimeout();
    try {
      return read.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new ChosenAudio.Unreadable(e);
    } catch (ExecutionException e) {
      return chosenAudioAfter(e, job);
    } catch (TimeoutException e) {
      return new ChosenAudio.Unreadable(e);
    } finally {
      read.cancel(true);
    }
  }

  // The mapper refuses the job for the same reason. A source without the audio stream that the
  // job names, as each rendition does, makes the job invalid; a job that names none fails as it
  // did before names existed.
  private static ChosenAudio chosenAudioAfter(ExecutionException failure, VariantJob job) {
    return switch (failure.getCause()) {
      case InvalidJobSpecificationException _ -> new ChosenAudio.NotRead();
      case FfprobeExecutor.NotAnAudioStreamException _
          when WorkerVariantJobMapper.namesItsAudioStreams(job) ->
          new ChosenAudio.NotAnAudioStream();
      case null, default -> new ChosenAudio.Unreadable(failure);
    };
  }

  private ChosenAudio readSourceAudio(VariantJob job)
      throws ExecutionException, InterruptedException {
    if (job.getDecision().hasAudioRenditions()) {
      return readRenditionAudio(job);
    }

    var output = WorkerVariantJobMapper.audioLayoutOf(job).orElseThrow();
    var source = sources.resolve(job.getSource());
    var specifier = WorkerVariantJobMapper.audioStreamSpecifierOf(job);
    return new ChosenAudio.Read(readStream(source, specifier, output));
  }

  // Reads the first sample of each rendition's track, from which the renditions' grids count (ADR
  // 0043), and then, in ascending source stream index, the stream of each rendition that the job
  // encodes in a layout that it names or to FLAC. A FLAC frame holds its track's sample rate
  // divided by 20, so the read of a FLAC rendition's stream must name that rate. Every attempt
  // drops each copied packet that starts before zero, and the grids count from the copied default
  // track's first packet at or after zero. So when the copied default track starts before zero and
  // is neither Opus nor E-AC-3, the reads include that track's stream. The read of each of those
  // streams also decodes the stream's first packets. The engine counts a copied E-AC-3 track's
  // packets from the track's sample rate alone, so the worker reads such a default track's facts
  // and decodes none of the track's packets. A copied Opus track's PreSkip falls by the samples
  // of the packets before zero. The worker then reads each copied Opus track whose first packet
  // starts before zero, with the track's first packets, in ascending source stream index.
  //
  // An encode that holds its last frame filters each encoded rendition in a graph of its own, which
  // names the rendition's stream as its input. The engine keeps the one input for a stream that the
  // worker did not read as audio, and the held pictures of that input wait for all of the audio.
  // So the reads of such an encode include the stream of every rendition that it encodes, and take
  // only the facts of a stream that no rule above reads.
  private ChosenAudio readRenditionAudio(VariantJob job)
      throws ExecutionException, InterruptedException {
    var source = sources.resolve(job.getSource());
    var starts = ffprobe.readSourceStarts(source, WorkerVariantJobMapper.usedStreamsOf(job));
    var firstSamples = readFirstSamples(job, source, starts);
    var layouts = WorkerVariantJobMapper.renditionLayoutsOf(job);
    var flac = WorkerVariantJobMapper.flacRenditionsOf(job);
    var copiedDefault = copiedDefaultFromBeforeZero(job, firstSamples);
    var copiedEac3 = WorkerVariantJobMapper.copiedEac3RenditionStreamsOf(job);
    var decodedDefault = copiedDefault.filter(Predicate.not(copiedEac3::contains));
    var decoded =
        Stream.of(layouts.keySet().stream(), flac.stream(), decodedDefault.stream())
            .flatMap(Function.identity())
            .collect(Collectors.toSet());
    var held = WorkerVariantJobMapper.encodedRenditionStreamsOfAHold(job);
    var streams = Stream.concat(decoded.stream(), held.stream()).sorted().distinct().toList();
    var facts = new TreeMap<Integer, SourceAudio>();
    for (var streamIndex : streams) {
      var specifier = String.valueOf(streamIndex);
      if (!decoded.contains(streamIndex)) {
        var stream = ffprobe.readChosenAudio(source, specifier);
        facts.put(streamIndex, ChosenAudio.factsOf(stream, Optional.empty()));
        continue;
      }

      var read =
          flac.contains(streamIndex)
              ? ffprobe.readChosenAudioWithItsSampleRate(source, specifier, starts.inputStart())
              : ffprobe.readChosenAudioAndItsFirstFrames(source, specifier, starts.inputStart());
      var stream = read.facts();
      var mixes =
          Optional.ofNullable(layouts.get(streamIndex))
              .filter(layout -> mixesWithLoRoLevels(stream, layout))
              .isPresent();
      var levels = downmixLevelsWhen(mixes, source, specifier);
      var frames = read.firstFrames().map(TranscodeWorker::trackFramesOf);
      facts.put(streamIndex, ChosenAudio.factsOf(stream, levels, frames));
    }

    var eac3Default = copiedDefault.filter(copiedEac3::contains);
    if (eac3Default.isPresent()) {
      var streamIndex = eac3Default.orElseThrow();
      var stream = ffprobe.readChosenAudio(source, String.valueOf(streamIndex));
      facts.put(streamIndex, ChosenAudio.factsOf(stream, Optional.empty()));
    }

    for (var streamIndex : copiedOpusFromBeforeZero(job, firstSamples)) {
      var copied = ffprobe.readCopiedAudioAndItsFirstPackets(source, String.valueOf(streamIndex));
      facts.put(streamIndex, ChosenAudio.factsOf(copied));
    }

    return new ChosenAudio.RenditionsRead(facts, firstSamples);
  }

  // Returns the copied default track's stream when the job encodes a rendition, the track is not
  // Opus, and the track's first packet starts before zero. Only an encoded rendition counts a grid.
  // The worker reads a copied Opus track's first packets instead of its frames.
  private static Optional<Integer> copiedDefaultFromBeforeZero(
      VariantJob job, Map<Integer, StreamTime> firstSamples) {
    var copies = WorkerVariantJobMapper.copiedRenditionStreamsOf(job);
    if (copies.containsAll(WorkerVariantJobMapper.renditionStreamsOf(job))) {
      return Optional.empty();
    }

    var defaultTrack = job.getDecision().getAudioRenditions().getDefaultTrackStreamIndex();
    return Optional.ofNullable(firstSamples.get(defaultTrack))
        .filter(firstSample -> firstSample.ticks() < 0)
        .map(_ -> defaultTrack)
        .filter(copies::contains)
        .filter(
            streamIndex ->
                !WorkerVariantJobMapper.copiedOpusRenditionStreamsOf(job).contains(streamIndex));
  }

  private static List<Integer> copiedOpusFromBeforeZero(
      VariantJob job, Map<Integer, StreamTime> firstSamples) {
    return WorkerVariantJobMapper.copiedOpusRenditionStreamsOf(job).stream()
        .filter(
            streamIndex ->
                Optional.ofNullable(firstSamples.get(streamIndex))
                    .filter(firstSample -> firstSample.ticks() < 0)
                    .isPresent())
        .toList();
  }

  // A copied track's first sample is its first packet, which one more ffprobe run reads, in
  // ascending source stream index. An encoded track's is its stream's probed start, which the read
  // of the source's start times already holds.
  private Map<Integer, StreamTime> readFirstSamples(
      VariantJob job, Path source, SourceStarts starts)
      throws ExecutionException, InterruptedException {
    var firstSamples = new TreeMap<Integer, StreamTime>();
    var copies = WorkerVariantJobMapper.copiedRenditionStreamsOf(job);
    for (var streamIndex : WorkerVariantJobMapper.renditionStreamsOf(job)) {
      var first =
          copies.contains(streamIndex)
              ? ffprobe.readFirstSampleTime(
                  source, String.valueOf(streamIndex), starts.inputStart())
              : starts.probedStartOf(streamIndex);
      first.ifPresent(time -> firstSamples.put(streamIndex, streamTimeOf(time)));
    }

    return firstSamples;
  }

  private static StreamTime streamTimeOf(FirstSampleTime first) {
    return new StreamTime(first.ticks(), first.timeBaseNumerator(), first.timeBaseDenominator());
  }

  private static TrackFrames trackFramesOf(FirstAudioFrames frames) {
    return new TrackFrames(
        streamTimeOf(frames.firstFrameStart()), frames.firstFrameSamples(), frames.frameSamples());
  }

  private SourceAudio readStream(Path source, String specifier, SpeakerLayout output)
      throws ExecutionException, InterruptedException {
    var stream = ffprobe.readChosenAudio(source, specifier);
    var levels = downmixLevelsWhen(mixesWithLoRoLevels(stream, output), source, specifier);
    return ChosenAudio.factsOf(stream, levels);
  }

  // The levels of the stream's downmix, which one more ffprobe run reads when the encode mixes with
  // them.
  private Optional<DownmixLevels> downmixLevelsWhen(boolean mixes, Path source, String specifier)
      throws ExecutionException, InterruptedException {
    if (!mixes) {
      return Optional.empty();
    }

    return Optional.of(ffprobe.readDownmixLevels(source, specifier));
  }

  // ADR 0050: a stereo or mono downmix of AC-3 or E-AC-3 mixes its centre and surrounds at the
  // levels that the track signals. FFmpeg's decoder exports them only for a track with more than
  // two channels besides the low-frequency channel, which is the only kind that has either.
  private static boolean mixesWithLoRoLevels(ProbeStreamInfo stream, SpeakerLayout output) {
    var codec = stream.getCodec();
    if (!"ac3".equals(codec) && !"eac3".equals(codec) || output.channelCount() > 2) {
      return false;
    }

    var mainChannels =
        ChosenAudio.factsOf(stream, Optional.empty())
            .speakerLayout()
            .map(
                layout ->
                    layout.speakers().stream()
                        .filter(speaker -> speaker != Speaker.LFE && speaker != Speaker.LFE2)
                        .count())
            .orElse((long) stream.getChannels());
    return mainChannels > 2;
  }

  private synchronized AttemptStart startAttempt(
      StartVariantCommand command, ChosenAudio chosenAudio, Optional<Duration> readPosition) {
    var job = command.getJob();
    if (refuseWhenFull(job)) {
      return new Refused();
    }

    if (chosenAudio instanceof ChosenAudio.NotAnAudioStream) {
      log.warn(
          "Refusing job attempt {}: the stream that it names as its audio is not an audio stream",
          fromProto(job.getJobAttemptId()));
      reportFailure(job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
      return new Refused();
    }

    if (chosenAudio instanceof ChosenAudio.Unreadable(var failure)) {
      log.error(
          "Failed to read the audio stream of job attempt {}",
          fromProto(job.getJobAttemptId()),
          failure);
      reportFailure(job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
      return new Refused();
    }

    Optional<EncoderBackend> encoder;
    Producer producer;
    try {
      var mapped = jobMapper.map(job, chosenAudio);
      var request =
          readPosition
              .map(
                  position ->
                      mapped.toBuilder()
                          .seekPosition(Optional.of(position))
                          .readFromLastKeyframePresentingAtOrBefore(Optional.empty())
                          .build())
              .orElse(mapped);
      encoder = engine.encoderBackendOf(request);
      producer =
          engine.startProducer(
              request,
              encoder,
              (segment, cancellation) -> deliverToServer(job, segment, cancellation),
              memoryBudgetFor(WorkerVariantJobMapper.copiesVideo(job)));
    } catch (InvalidJobSpecificationException | UnadvertisedCodecFamilyException e) {
      log.warn("Refusing job attempt {}: {}", fromProto(job.getJobAttemptId()), e.getMessage());
      reportFailure(job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
      return new Refused();
    } catch (RuntimeException e) {
      logStartupFailure(job, e);
      reportFailure(job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
      return new Refused();
    }

    var attempt = new ActiveAttempt(job, producer, encoder);
    var jobAttemptId = fromProto(job.getJobAttemptId());
    activeAttempts.put(jobAttemptId, attempt);
    probeCapacities.jobAttemptStarted(jobAttemptId);
    producer.outcome().whenComplete((_, _) -> probeCapacities.jobAttemptEnded(jobAttemptId));
    try {
      send(jobAttemptStarted(job.getJobAttemptId(), encoder));
    } catch (RuntimeException e) {
      logStartupFailure(job, e);
      claim(attempt);
      reportFailure(job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
      return new Orphaned(producer);
    }

    producer.outcome().thenAccept(outcome -> settleAttempt(attempt, outcome));
    return new Started();
  }

  // Encodes share the slots' memory and copies their own, so a copy never waits for room that
  // only an encode can free.
  private SegmentMemoryBudget memoryBudgetFor(boolean copiesVideo) {
    if (copiesVideo) {
      return copyMemoryBudget;
    }

    return memoryBudget;
  }

  // Holds this monitor. Encodes take the advertised slots, and copies the places that the heap
  // holds. Only active attempts and audio reads hold either: the server freed a stopped attempt's
  // slot when it sent the stop, and the worker's memory budgets charge its producer until it has
  // released its segments. A refused copy is reported as a full copy cap, and a refused encode as
  // a startup failure.
  private boolean refuseWhenFull(VariantJob job) {
    var copiesVideo = WorkerVariantJobMapper.copiesVideo(job);
    var kind = "encodes";
    var capacity = configuration.availableSlots();
    var refusal = JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED;
    if (copiesVideo) {
      kind = "copies";
      capacity = maximumCopies;
      refusal = JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED;
    }

    if (placesInUse(copiesVideo) < capacity) {
      return false;
    }

    log.warn(
        "Refusing job attempt {}: the worker already runs the {} {} that it can",
        fromProto(job.getJobAttemptId()),
        capacity,
        kind);
    reportFailure(job, refusal);
    return true;
  }

  // The active attempts and audio reads that copy the video, or those that do not.
  private long placesInUse(boolean copiesVideo) {
    var attempts = activeAttempts.values().stream().map(ActiveAttempt::job);
    var reads = pendingReads.values().stream().map(PendingRead::job);
    return Stream.concat(attempts, reads)
        .filter(job -> WorkerVariantJobMapper.copiesVideo(job) == copiesVideo)
        .count();
  }

  private boolean isRunnableHere(StartVariantCommand command) {
    var job = command.getJob();
    return command.getTarget().equals(identity())
        && job.getDecision().getContainer() == ContainerFormat.CONTAINER_FORMAT_FMP4
        && hasUsableFrameRate(job)
        && hasEncoderPresetForVideoEncode(job)
        && startsAtAnAdvertisedMediaSegment(job);
  }

  // A job that copies the video ignores its preset.
  private static boolean hasEncoderPresetForVideoEncode(VariantJob job) {
    return !WorkerVariantJobMapper.encodesVideo(job)
        || WorkerVariantJobMapper.hasEncoderPreset(job);
  }

  // The server advertises the variant's media segment count to every job attempt; zero is unset.
  private static boolean startsAtAnAdvertisedMediaSegment(VariantJob job) {
    var execution = job.getExecution();
    return execution.getMediaSegmentCount() > execution.getStartSequenceNumber();
  }

  // The worker encodes video at the probed frame rate and counts its GOP from that rate.
  private static boolean hasUsableFrameRate(VariantJob job) {
    if (!WorkerVariantJobMapper.encodesVideo(job)) {
      return true;
    }

    var frameRate = job.getExecution().getOutputFrameRate();
    return frameRate.getNumerator() != 0 && frameRate.getDenominator() != 0;
  }

  private static void logStartupFailure(VariantJob job, RuntimeException failure) {
    log.error(
        "Failed to start variant {} of stream session {}",
        job.getVariant().getVariantLabel(),
        fromProto(job.getStreamSessionId()),
        failure);
  }

  // The attempt's producer delivers each segment here and waits until the server accepts it.
  private void deliverToServer(
      VariantJob job, ProducedSegment segment, DeliveryCancellation cancellation) {
    if (segment instanceof ProducedSegment.Media media) {
      probeCapacities.mediaSegmentProduced(fromProto(job.getJobAttemptId()), media.timing());
    }

    try {
      uploadSegment(job, segment, cancellation);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new WorkerJobException("Interrupted while uploading " + segment, e);
    } catch (StatusException | TimeoutException e) {
      throw new WorkerJobException("Upload of " + segment + " failed", e);
    }
  }

  // Every call of the segment opens in one context, so a stop ends the open call and keeps any
  // later call from reaching the server. Closing the context ends a call that an interrupt or a
  // failure of the worker's own left open.
  private void uploadSegment(
      VariantJob job, ProducedSegment segment, DeliveryCancellation cancellation)
      throws InterruptedException, StatusException, TimeoutException {
    var turn = uploadLimit.get().turn();
    try (var stop = Context.ROOT.withCancellation()) {
      cancellation.onCancel(
          () -> {
            turn.cancel();
            stop.cancel(new CancellationException("The job attempt stopped"));
          });
      // A segment that waits for its turn stays the producer's delivery in flight, so its bytes
      // stay charged to the memory budgets. The upload deadline bounds that wait apart from the
      // deadline of the call.
      try (var _ = turn.await(configuration.uploadDeadline())) {
        var refusal = sendSegmentUnlessRefusedAtTheLimit(job, segment, stop);
        while (refusal.isPresent()) {
          awaitAgainInItsPlace(turn, refusal.get());
          refusal = sendSegmentUnlessRefusedAtTheLimit(job, segment, stop);
        }
      }
    }
  }

  // Returns the server's refusal when it refused the call because the worker holds its limit.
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

  private void awaitAgainInItsPlace(SegmentUploadLimit.Turn turn, StatusException refusal)
      throws InterruptedException, StatusException, TimeoutException {
    // A server that states no limit has none to refuse a call at.
    if (!turn.tryAwaitAgainInItsPlace()) {
      throw refusal;
    }
  }

  // A write after the server has closed the call sends nothing, and the answer then decides.
  private void sendSegment(VariantJob job, ProducedSegment segment, Context stop)
      throws InterruptedException, StatusException {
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

    var upload = openUpload(metadata, stop);
    upload.write(UploadSegmentRequest.newBuilder().setMetadata(metadata).build());
    sendContent(upload, segment);
    var accepted = CallAnswers.answerOf(upload);
    if (accepted
        .filter(answer -> answer.getAcceptedLengthBytes() == segment.byteLength())
        .isEmpty()) {
      throw new WorkerJobException("Server did not accept the whole segment");
    }
  }

  // Opens the upload call, with the worker session and the worker named in the metadata, while
  // the metadata's attempt is still active in this session.
  private synchronized BlockingClientCall<UploadSegmentRequest, UploadSegmentResponse> openUpload(
      SegmentUploadMetadata.Builder metadata, Context stop) {
    if (!activeAttempts.containsKey(fromProto(metadata.getJobAttemptId()))) {
      throw new WorkerJobException("Job attempt is no longer active");
    }

    metadata.setWorkerSessionId(workerSession.getWorkerSessionId()).setWorker(identity());
    return openWithTheUploadDeadline(stop, TranscodeWorkerServiceBlockingV2Stub::uploadSegment);
  }

  // The contract's Duration shares its simple name with java.time.Duration.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.google.protobuf.Duration protoDuration(Duration duration) {
    return com.google.protobuf.Duration.newBuilder()
        .setSeconds(duration.getSeconds())
        .setNanos(duration.getNano())
        .build();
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

  // Reports how far each active attempt's output has reached since its previous report, so the
  // server sees progress inside a long merged segment before it closes. An attempt leaves the
  // active attempts under this monitor before its outcome is reported, so no report follows it.
  private synchronized void reportJobAttemptProgress() {
    pendingReads
        .values()
        .forEach(
            pending ->
                pending
                    .searchProgress()
                    .takeAdvancedBytesRead()
                    .ifPresent(
                        bytes ->
                            tryReport(
                                keyframeSearchProgress(pending.job().getJobAttemptId(), bytes))));
    activeAttempts
        .values()
        .forEach(attempt -> advancedProgressOf(attempt).ifPresent(this::tryReport));
  }

  // FFmpeg writes nothing while an attempt's audio input reads ahead, so the bytes that it has read
  // are the attempt's progress then, and the server restarts its stall clock for them as it does
  // for output. The producer stops counting them once FFmpeg stops reading.
  private static Optional<EstablishWorkerSessionRequest> advancedProgressOf(ActiveAttempt attempt) {
    var outputEnd = attempt.producer().takeAdvancedOutputEnd();
    var bytesRead = attempt.producer().takeAdvancedBytesRead();
    if (outputEnd.isEmpty() && bytesRead.isEmpty()) {
      return Optional.empty();
    }

    var progress = JobAttemptProgress.newBuilder().setJobAttemptId(attempt.job().getJobAttemptId());
    outputEnd.ifPresent(end -> progress.setOutputEnd(protoDuration(end)));
    bytesRead.ifPresent(progress::setFfmpegBytesRead);
    return Optional.of(
        EstablishWorkerSessionRequest.newBuilder().setJobAttemptProgress(progress).build());
  }

  // The search for the keyframe that an encode reads from ends before its producer starts.
  private static EstablishWorkerSessionRequest keyframeSearchProgress(
      Uuid jobAttemptId, long bytesRead) {
    return EstablishWorkerSessionRequest.newBuilder()
        .setJobAttemptProgress(
            JobAttemptProgress.newBuilder()
                .setJobAttemptId(jobAttemptId)
                .setKeyframeSearchBytesRead(bytesRead))
        .build();
  }

  // Reports the producer's outcome unless a stop or the session's end has already claimed it.
  private synchronized void settleAttempt(ActiveAttempt attempt, AttemptOutcome outcome) {
    var job = attempt.job();
    if (!activeAttempts.remove(fromProto(job.getJobAttemptId()), attempt)) {
      return;
    }

    var hardwareFault =
        attempt.encoder().flatMap(encoder -> HardwareEncoderFault.of(encoder, outcome));
    if (hardwareFault.isEmpty()) {
      tryReport(reportOf(job, outcome));
      return;
    }

    reportHardwareEncoderFailure(attempt, hardwareFault.get());
  }

  // A refusal at the session limit, or of the job's source by the hardware decoder, keeps the
  // encoder offered, as does a GPU out of memory. A failed encoder is withdrawn first, so the
  // server already knows the encoders that the worker offers when it places the fallback (ADR
  // 0044).
  private void reportHardwareEncoderFailure(ActiveAttempt attempt, HardwareEncoderFault fault) {
    var encoder = attempt.encoder().orElseThrow();
    log.warn(
        "Variant {} of stream session {} lost its hardware encoder {}: {}",
        attempt.job().getVariant().getVariantLabel(),
        fromProto(attempt.job().getStreamSessionId()),
        encoder.encoder(),
        fault);
    if (fault == HardwareEncoderFault.FAILED && engine.withdraw(encoder)) {
      reportVideoEncodersChanged();
    }

    reportFailure(attempt.job(), JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
  }

  private static EstablishWorkerSessionRequest reportOf(VariantJob job, AttemptOutcome outcome) {
    return switch (outcome) {
      case Completed(var sourceEnd) -> jobAttemptCompleted(job.getJobAttemptId(), sourceEnd);
      case Failed(var reason, var detail, _) -> transcodeFailure(job, reason, detail);
      case StreamsWithoutSamples(var streams) -> streamsWithoutSamplesFailure(job, streams);
      case Stopped _ -> jobAttemptStopped(job.getJobAttemptId());
    };
  }

  // Every attempt that starts at the same segment reads the same samples, so the server does not
  // replace the attempt with another of the same job.
  private static EstablishWorkerSessionRequest streamsWithoutSamplesFailure(
      VariantJob job, List<SourceEnd.StreamWithoutSamples> streams) {
    log.warn(
        "Variant {} of stream session {} read no sample of source streams {}",
        job.getVariant().getVariantLabel(),
        fromProto(job.getStreamSessionId()),
        streams);
    var failed =
        JobAttemptFailed.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_STREAM_WITHOUT_SAMPLES);
    streams.stream()
        .map(TranscodeWorker::sourceStreamWithoutSamples)
        .forEach(failed::addStreamsWithoutSamples);
    return EstablishWorkerSessionRequest.newBuilder().setJobAttemptFailed(failed).build();
  }

  private static EstablishWorkerSessionRequest transcodeFailure(
      VariantJob job, ProducerFailure reason, String detail) {
    log.warn(
        "Variant {} of stream session {} failed ({}): {}",
        job.getVariant().getVariantLabel(),
        fromProto(job.getStreamSessionId()),
        reason,
        detail);
    return jobAttemptFailed(job, jobAttemptFailureOf(reason));
  }

  // The server does not replace an attempt whose output differs from the job: the same decision on
  // the same encoder backend produces the same output. Nor one whose job names a stream that is not
  // an audio stream as its audio. Nor one whose output outgrew the segment cap: in a stream session
  // with merged segments every replacement repeats it, so the server falls back to an encode on the
  // plain grid instead. Nor one whose Dolby Vision conversion failed: it moves to the copy with
  // Dolby Vision stripped. Nor one whose first segment opened late: another attempt that reads the
  // source the same way misses the same pictures.
  private static JobAttemptFailure jobAttemptFailureOf(ProducerFailure reason) {
    return switch (reason) {
      case FIRST_SEGMENT_OPENED_LATE ->
          JobAttemptFailure.JOB_ATTEMPT_FAILURE_FIRST_SEGMENT_OPENED_LATE;
      case OUTPUT_MISMATCH -> JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
      case DOLBY_VISION_CONVERSION_FAILED ->
          JobAttemptFailure.JOB_ATTEMPT_FAILURE_DOLBY_VISION_CONVERSION_FAILED;
      case NOT_AN_AUDIO_STREAM -> JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION;
      case SEGMENT_CAP_EXCEEDED -> JobAttemptFailure.JOB_ATTEMPT_FAILURE_SEGMENT_CAP_EXCEEDED;
      case PROCESS_EXITED_WITH_ERROR,
          COPY_UNIT_TOO_LARGE,
          NO_MEDIA_SEGMENT,
          SEGMENT_NOT_ACCEPTED,
          TRUNCATED_OUTPUT,
          SKIPPED_SEGMENT_NUMBER,
          SHORT_VIDEO_SAMPLE,
          AUDIO_ARRIVED_AFTER_ITS_SEGMENT,
          MALFORMED_OUTPUT,
          OUTPUT_UNREADABLE,
          ENCODER_STALLED,
          PROCESS_DID_NOT_EXIT,
          UNEXPECTED_ERROR ->
          JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED;
    };
  }

  // Claims the attempt so that its producer's own outcome is never reported, and finishes its stop
  // on its own thread: the stop waits for FFmpeg to exit, which must hold neither the control
  // stream nor the monitor that uploads need. close() waits for every stop in progress.
  @SuppressWarnings("java:S3398") // Job lifecycle belongs to the worker, not its gRPC observer.
  private synchronized void stopVariant(StopVariantCommand command) {
    if (!command.getTarget().equals(identity())) {
      return;
    }

    var attempt = activeAttempts.get(fromProto(command.getJobAttemptId()));
    if (attempt == null) {
      stopReading(command);
      return;
    }

    claim(attempt);
    var stop = new ClaimedStop(attempt, requests);
    var stopping =
        Thread.ofVirtual()
            .name("stop-" + fromProto(command.getJobAttemptId()))
            .unstarted(() -> finishStop(stop));
    stopThreads.add(stopping);
    stopping.start();
  }

  @SuppressWarnings("java:S3398") // Job lifecycle belongs to the worker, not its gRPC observer.
  private synchronized void yieldToSeek(
      YieldToSeekCommand command, WorkerResponseObserver session) {
    // A yield from a session that close() ended must not touch the session that replaced it.
    if (!command.getTarget().equals(identity()) || responseObserver.get() != session) {
      return;
    }

    var ignored =
        switch (command.getActionCase()) {
          case PAUSE -> pause(command.getPause(), session);
          case RESUME -> resumeEvery(session);
          case ACTION_NOT_SET -> Optional.of(IgnoredCommands.Reason.YIELD_WITHOUT_ACTION);
        };
    ignored.ifPresent(ignoredCommands::ignored);
  }

  // Guarded by this monitor. Returns why it ignored the pause, or nothing once the pause applies.
  private Optional<IgnoredCommands.Reason> pause(
      PauseJobAttempts pause, WorkerResponseObserver session) {
    if (pause.getJobAttemptIdsCount() == 0) {
      return Optional.of(IgnoredCommands.Reason.PAUSE_WITHOUT_JOB_ATTEMPTS);
    }

    var holdLimit = ContractDuration.of(pause.getHoldLimit());
    if (!holdLimit.isPositive()) {
      return Optional.of(IgnoredCommands.Reason.PAUSE_WITHOUT_POSITIVE_HOLD_LIMIT);
    }

    if (!holdLimit.isSchedulable()) {
      return Optional.of(IgnoredCommands.Reason.PAUSE_WITH_TOO_LONG_HOLD_LIMIT);
    }

    var attemptIds =
        pause.getJobAttemptIdsList().stream().map(ProtoUuid::fromProto).collect(Collectors.toSet());
    session.sessionYields.yieldTo(attemptIds, holdLimit.releaseDelay(), this::runningProducer);
    return Optional.empty();
  }

  private static Optional<IgnoredCommands.Reason> resumeEvery(WorkerResponseObserver session) {
    session.sessionYields.resumeEvery();
    return Optional.empty();
  }

  @SuppressWarnings("java:S3398") // Job lifecycle belongs to the worker, not its gRPC observer.
  private synchronized void holdBack(HoldBackCommand command, WorkerResponseObserver session) {
    // A hold-back from a session that close() ended must not touch the session that replaced it.
    if (!command.getTarget().equals(identity()) || responseObserver.get() != session) {
      return;
    }

    var ignored =
        switch (command.getActionCase()) {
          case HOLD -> hold(command.getHold(), session);
          case RELEASE -> releaseEvery(session);
          case ACTION_NOT_SET -> Optional.of(IgnoredCommands.Reason.HOLD_BACK_WITHOUT_ACTION);
        };
    ignored.ifPresent(ignoredCommands::ignored);
  }

  // Guarded by this monitor. Returns why it ignored the hold, or nothing once the hold applies.
  private Optional<IgnoredCommands.Reason> hold(
      HoldBackJobAttempts hold, WorkerResponseObserver session) {
    if (hold.getJobAttemptsCount() == 0) {
      return Optional.of(IgnoredCommands.Reason.HOLD_WITHOUT_JOB_ATTEMPTS);
    }

    var listed =
        hold.getJobAttemptsList().stream()
            .map(
                held ->
                    Map.entry(
                        ProtoUuid.fromProto(held.getJobAttemptId()),
                        ContractDuration.of(held.getReleaseAfter())))
            .toList();
    if (listed.stream().anyMatch(entry -> !entry.getValue().isPositive())) {
      return Optional.of(IgnoredCommands.Reason.HOLD_WITHOUT_POSITIVE_RELEASE_TIME);
    }

    if (listed.stream().anyMatch(entry -> !entry.getValue().isSchedulable())) {
      return Optional.of(IgnoredCommands.Reason.HOLD_WITH_TOO_LONG_RELEASE_TIME);
    }

    var releaseAfter =
        listed.stream()
            .collect(
                Collectors.toMap(
                    Map.Entry::getKey,
                    entry -> entry.getValue().releaseDelay(),
                    (first, _) -> first));
    session.sessionHoldBacks.holdBack(releaseAfter, this::runningProducer);
    return Optional.empty();
  }

  private static Optional<IgnoredCommands.Reason> releaseEvery(WorkerResponseObserver session) {
    session.sessionHoldBacks.releaseEvery();
    return Optional.empty();
  }

  // Guarded by this monitor.
  private Optional<Producer> runningProducer(UUID attemptId) {
    return Optional.ofNullable(activeAttempts.get(attemptId)).map(ActiveAttempt::producer);
  }

  // An attempt that is still reading its audio stream has no producer, so its stop is settled at
  // once; the interrupt ends the read.
  private synchronized void stopReading(StopVariantCommand command) {
    var pending = pendingReads.remove(fromProto(command.getJobAttemptId()));
    if (pending == null) {
      return;
    }

    pending.thread().interrupt();
    probeCapacities.jobAttemptEnded(fromProto(command.getJobAttemptId()));
    tryReport(jobAttemptStopped(pending.job().getJobAttemptId()));
  }

  // The producer settles the stop unless it had already recorded another outcome, which the worker
  // then reports instead: a failure recorded before the stop stays a failure.
  private void finishStop(ClaimedStop stop) {
    try {
      var producer = stop.attempt().producer();
      producer.stop();
      reportClaimed(stop, producer.outcome().join());
    } catch (RuntimeException e) {
      log.error(
          "Stopping job attempt {} failed", fromProto(stop.attempt().job().getJobAttemptId()), e);
    } finally {
      releaseStop();
    }
  }

  private synchronized void releaseStop() {
    stopThreads.remove(Thread.currentThread());
  }

  private synchronized List<Thread> stopsInProgress() {
    return List.copyOf(stopThreads);
  }

  private void awaitStopsInProgress() {
    stopsInProgress().forEach(this::awaitStop);
  }

  private void awaitStop(Thread stopping) {
    try {
      stopping.join();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  // A stop that outlives its session reports nothing; the server learned of the end on disconnect.
  private synchronized void reportClaimed(ClaimedStop stop, AttemptOutcome outcome) {
    if (requests != stop.session()) {
      return;
    }

    tryReport(reportOf(stop.attempt().job(), outcome));
  }

  private void reportFailure(VariantJob job, JobAttemptFailure failure) {
    tryReport(jobAttemptFailed(job, failure));
  }

  private void tryReport(EstablishWorkerSessionRequest report) {
    try {
      send(report);
    } catch (RuntimeException e) {
      // The control stream is gone (shutdown or connection loss). The server learns of the
      // attempt's end from the disconnect itself, so the lost report costs precision, not safety.
      log.debug("Could not report {}", report, e);
    }
  }

  private static EstablishWorkerSessionRequest jobAttemptStarted(
      Uuid jobAttemptId, Optional<EncoderBackend> encoderBackend) {
    var started = JobAttemptStarted.newBuilder().setJobAttemptId(jobAttemptId);
    encoderBackend.map(WorkerVideoEncoders::toProto).ifPresent(started::setEncoderBackend);
    return EstablishWorkerSessionRequest.newBuilder().setJobAttemptStarted(started).build();
  }

  private static EstablishWorkerSessionRequest jobAttemptCompleted(
      Uuid jobAttemptId, SourceEnd sourceEnd) {
    var completed = JobAttemptCompleted.newBuilder().setJobAttemptId(jobAttemptId);
    sourceEnd.streamEnds().stream()
        .map(TranscodeWorker::sourceStreamEnd)
        .forEach(completed::addStreamEnds);
    sourceEnd
        .endedEarly()
        .map(TranscodeWorker::sourceEndedEarly)
        .ifPresent(completed::setSourceEndedEarly);
    sourceEnd.streamsWithoutSamples().stream()
        .map(TranscodeWorker::sourceStreamWithoutSamples)
        .forEach(completed::addStreamsWithoutSamples);
    return EstablishWorkerSessionRequest.newBuilder().setJobAttemptCompleted(completed).build();
  }

  private static SourceStreamWithoutSamples sourceStreamWithoutSamples(
      SourceEnd.StreamWithoutSamples stream) {
    return SourceStreamWithoutSamples.newBuilder()
        .setStreamIndex(stream.streamIndex())
        .setReadFrom(protoDuration(stream.readFrom()))
        .build();
  }

  private static SourceStreamEnd sourceStreamEnd(SourceEnd.StreamEnd streamEnd) {
    return SourceStreamEnd.newBuilder()
        .setStreamIndex(streamEnd.streamIndex())
        .setEndTime(protoDuration(streamEnd.endTime()))
        .build();
  }

  private static SourceEndedEarly sourceEndedEarly(SourceEnd.EndedEarly endedEarly) {
    return SourceEndedEarly.newBuilder()
        .setLastSegmentWithSourceMedia(endedEarly.lastSegmentWithSourceMedia())
        .addAllStreamIndexesWithMediaAfterLastSegment(
            endedEarly.streamIndexesWithMediaAfterLastSegment())
        .build();
  }

  private static EstablishWorkerSessionRequest jobAttemptStopped(Uuid jobAttemptId) {
    return EstablishWorkerSessionRequest.newBuilder()
        .setJobAttemptStopped(JobAttemptStopped.newBuilder().setJobAttemptId(jobAttemptId))
        .build();
  }

  private static EstablishWorkerSessionRequest jobAttemptFailed(
      VariantJob job, JobAttemptFailure failure) {
    return EstablishWorkerSessionRequest.newBuilder()
        .setJobAttemptFailed(
            JobAttemptFailed.newBuilder()
                .setJobAttemptId(job.getJobAttemptId())
                .setFailure(failure))
        .build();
  }

  private synchronized void send(EstablishWorkerSessionRequest request) {
    if (requests == null) {
      throw new IllegalStateException("Worker session is closed");
    }
    requests.onNext(request);
  }

  @SuppressWarnings("java:S3398") // Session lifecycle belongs to the worker, not its gRPC observer.
  private void endSession(WorkerProbeSession sessionProbes) {
    stopAll(claimSessionAttempts(sessionProbes));
  }

  @SuppressWarnings("java:S3398") // The fence shares the worker monitor with close() and start().
  private synchronized List<Producer> claimSessionAttempts(WorkerProbeSession sessionProbes) {
    if (probeSession != sessionProbes) {
      return List.of();
    }

    requests = null;
    workerSession = null;
    sessionProbes.shutdown();
    subtitleSession.shutdown();

    if (!activeAttempts.isEmpty()) {
      log.warn(
          "Worker session ended with {} abandoned job attempt(s): {}",
          activeAttempts.size(),
          activeAttempts.keySet());
    }

    return claimActiveAttempts();
  }

  // An attempt that is still reading its audio stream ends with the read, before any report.
  private synchronized List<Producer> claimActiveAttempts() {
    pendingReads.values().forEach(pending -> pending.thread().interrupt());
    pendingReads.keySet().forEach(probeCapacities::jobAttemptEnded);
    pendingReads.clear();
    var attempts = List.copyOf(activeAttempts.values());
    attempts.forEach(this::claim);
    return attempts.stream().map(ActiveAttempt::producer).toList();
  }

  // The producer records the stop while the worker still holds the attempt, so a delivery that the
  // worker refuses once the attempt is no longer active can only fail after the stop, which the
  // producer then never reports.
  private synchronized void claim(ActiveAttempt attempt) {
    attempt.producer().requestStop();
    activeAttempts.remove(fromProto(attempt.job().getJobAttemptId()));
  }

  // Stops the producers together and returns once every FFmpeg has exited.
  private static void stopAll(List<Producer> producers) {
    try (var stops = Executors.newVirtualThreadPerTaskExecutor()) {
      producers.forEach(producer -> stops.execute(producer::stop));
    }
  }

  @Override
  public void close() {
    // Stopping first lets FFmpeg quit while the session can still carry its uploads.
    stopAll(claimActiveAttempts());
    awaitStopsInProgress();
    // Probe completion needs the worker monitor, so join only after closeConnection releases it.
    closeConnection()
        .ifPresent(
            closed -> {
              stopAll(closed.attempts());
              awaitStopsInProgress();
              closed.probes().close();
              closed.subtitles().close();
            });
  }

  // Returns the closed session's probes and any attempt that started after the stops began.
  private synchronized Optional<ClosedSession> closeConnection() {
    var observer = responseObserver.getAndSet(null);

    if (channel == null) {
      return Optional.empty();
    }

    probeSession.shutdown();
    subtitleSession.shutdown();
    sessionTimers.shutdownNow();
    sessionTimers = null;
    encoderRecheckTimer.shutdownNow();
    encoderRecheckTimer = null;
    observer.sessionYields.close();
    observer.sessionHoldBacks.close();
    var attempts = claimActiveAttempts();
    try {
      if (requests != null) {
        requests.onCompleted();
      }
    } catch (RuntimeException _) {
      // The session stream already failed; shutdown proceeds regardless.
    }
    channel.shutdownNow();
    try {
      if (!channel.awaitTermination(CONNECTION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        log.warn("gRPC channel did not terminate within {}s", CONNECTION_TIMEOUT_SECONDS);
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
    disconnected.complete(null);
    requests = null;
    workerSession = null;
    channel = null;
    var closedProbes = probeSession;
    probeSession = null;
    var closedSubtitles = subtitleSession;
    subtitleSession = null;
    return Optional.of(
        ClosedSession.builder()
            .probes(closedProbes)
            .subtitles(closedSubtitles)
            .attempts(attempts)
            .build());
  }

  private final class WorkerResponseObserver
      implements StreamObserver<EstablishWorkerSessionResponse> {

    private final CompletableFuture<WorkerSessionAccepted> accepted;
    private volatile boolean sessionAccepted;
    private final WorkerProbeSession sessionProbes;
    private final WorkerSubtitleExtractionSession sessionSubtitles;
    private final SeekYields sessionYields = new SeekYields();
    private final HoldBacks sessionHoldBacks = new HoldBacks(holdBackReleases.get());
    private final CompletableFuture<Void> sessionDisconnected = disconnected;

    private WorkerResponseObserver(
        CompletableFuture<WorkerSessionAccepted> accepted,
        WorkerProbeSession sessionProbes,
        WorkerSubtitleExtractionSession sessionSubtitles) {
      this.accepted = accepted;
      this.sessionProbes = sessionProbes;
      this.sessionSubtitles = sessionSubtitles;
    }

    @Override
    public void onNext(EstablishWorkerSessionResponse response) {
      if (response.hasSessionAccepted()) {
        workerSession = response.getSessionAccepted();
        uploadLimit.set(new SegmentUploadLimit(workerSession.getSegmentUploadLimit(), clock));
        sessionProbes.accepted(workerSession);
        sessionSubtitles.accepted(workerSession);
        sessionAccepted = true;
        accepted.complete(workerSession);
        return;
      }

      if (response.hasStartVariant()) {
        startVariant(response.getStartVariant(), sessionProbes);
        return;
      }

      if (response.hasStartProbe()) {
        startProbe(response.getStartProbe());
        return;
      }

      if (response.hasCancelProbe()) {
        cancelProbe(response.getCancelProbe());
        return;
      }

      if (response.hasStopVariant()) {
        stopVariant(response.getStopVariant());
        return;
      }

      if (response.hasYieldToSeek()) {
        yieldToSeek(response.getYieldToSeek(), this);
        return;
      }

      if (response.hasHoldBack()) {
        holdBack(response.getHoldBack(), this);
        return;
      }

      if (response.hasStartSubtitleExtraction()) {
        startSubtitleExtraction(response.getStartSubtitleExtraction());
        return;
      }

      if (response.hasCancelSubtitleExtraction()) {
        cancelSubtitleExtraction(response.getCancelSubtitleExtraction());
        return;
      }

      log.warn("Worker received unexpected control command {}", response.getCommandCase());
    }

    private void startProbe(StartProbeCommand command) {
      if (!command.getTarget().equals(identity())) {
        log.warn(
            "Ignoring probe {} addressed to worker {} boot {}",
            fromProto(command.getRequest().getProbeAttemptId()),
            fromProto(command.getTarget().getWorkerId()),
            fromProto(command.getTarget().getBootId()));
        return;
      }

      sessionProbes.start(command.getRequest());
    }

    private void startSubtitleExtraction(StartSubtitleExtractionCommand command) {
      if (!command.getTarget().equals(identity())) {
        log.warn(
            "Ignoring subtitle extraction attempt {} addressed to worker {} boot {}",
            fromProto(command.getRequest().getSubtitleExtractionAttemptId()),
            fromProto(command.getTarget().getWorkerId()),
            fromProto(command.getTarget().getBootId()));
        return;
      }

      sessionSubtitles.start(command);
    }

    private void cancelSubtitleExtraction(CancelSubtitleExtractionCommand command) {
      if (!command.getTarget().equals(identity())) {
        return;
      }

      sessionSubtitles.cancel(fromProto(command.getSubtitleExtractionAttemptId()));
    }

    private void cancelProbe(CancelProbeCommand command) {
      if (!command.getTarget().equals(identity())) {
        return;
      }

      sessionProbes.cancel(fromProto(command.getProbeAttemptId()), command.getReason());
    }

    @Override
    public void onError(Throwable throwable) {
      sessionAccepted = false;
      accepted.completeExceptionally(throwable);
      endSession(sessionProbes);
      sessionDisconnected.completeExceptionally(throwable);
    }

    @Override
    public void onCompleted() {
      sessionAccepted = false;
      if (!accepted.isDone()) {
        accepted.completeExceptionally(new IllegalStateException("Worker session closed"));
      }
      endSession(sessionProbes);
      sessionDisconnected.complete(null);
    }
  }

  @Builder
  private record ClosedSession(
      WorkerProbeSession probes,
      WorkerSubtitleExtractionSession subtitles,
      List<Producer> attempts) {}

  // A hold limit or release time as the contract carries it, counted exactly so that none
  // overflows before the worker checks that it makes a release delay.
  private record ContractDuration(@NonNull BigInteger nanos) {

    private static final BigInteger NANOS_PER_SECOND = BigInteger.valueOf(1_000_000_000);
    private static final BigInteger LONGEST = BigInteger.valueOf(Long.MAX_VALUE);

    // The contract's Duration shares its simple name with java.time.Duration.
    @SuppressWarnings("checkstyle:fullyQualifiedName")
    static ContractDuration of(com.google.protobuf.Duration duration) {
      return new ContractDuration(
          BigInteger.valueOf(duration.getSeconds())
              .multiply(NANOS_PER_SECOND)
              .add(BigInteger.valueOf(duration.getNanos())));
    }

    boolean isPositive() {
      return nanos.signum() > 0;
    }

    boolean isSchedulable() {
      return nanos.compareTo(LONGEST) <= 0;
    }

    ReleaseDelay releaseDelay() {
      return new ReleaseDelay(nanos.longValueExact());
    }
  }

  private record ActiveAttempt(
      VariantJob job, Producer producer, Optional<EncoderBackend> encoder) {}

  private record ClaimedStop(
      ActiveAttempt attempt, StreamObserver<EstablishWorkerSessionRequest> session) {}

  /**
   * An attempt whose thread reads the job's audio stream, or searches the source for the keyframe
   * that it reads from, before the attempt starts FFmpeg.
   */
  private record PendingRead(
      VariantJob job, Thread thread, KeyframeSearchProgress searchProgress) {}

  private sealed interface AttemptStart {}

  private record Started() implements AttemptStart {}

  private record Refused() implements AttemptStart {}

  // The producer started, but the worker could not report the start and must stop it.
  private record Orphaned(Producer producer) implements AttemptStart {}
}
