package com.streamarr.transcode.worker;

import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.worker.ProtoDuration.protoDuration;

import build.buf.gen.streamarr.transcode.v1.AudioFeature;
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
import build.buf.gen.streamarr.transcode.v1.JobAttemptStopReason;
import build.buf.gen.streamarr.transcode.v1.JobAttemptStopped;
import build.buf.gen.streamarr.transcode.v1.PauseJobAttempts;
import build.buf.gen.streamarr.transcode.v1.PreemptionPolicy;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptEndedWithoutReport;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptReportMetadata;
import build.buf.gen.streamarr.transcode.v1.ProbeCapacityChanged;
import build.buf.gen.streamarr.transcode.v1.ReportProbeAttemptRequest;
import build.buf.gen.streamarr.transcode.v1.ReportProbeAttemptResponse;
import build.buf.gen.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import build.buf.gen.streamarr.transcode.v1.ReportSubtitleExtractionAttemptResponse;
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
import build.buf.gen.streamarr.transcode.v1.UpdateViewerStatusCommand;
import build.buf.gen.streamarr.transcode.v1.UploadSegmentRequest;
import build.buf.gen.streamarr.transcode.v1.UploadSegmentResponse;
import build.buf.gen.streamarr.transcode.v1.Uuid;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.VideoEncodersChanged;
import build.buf.gen.streamarr.transcode.v1.ViewerStatus;
import build.buf.gen.streamarr.transcode.v1.WorkerCapabilities;
import build.buf.gen.streamarr.transcode.v1.WorkerIdentity;
import build.buf.gen.streamarr.transcode.v1.WorkerRegistration;
import build.buf.gen.streamarr.transcode.v1.WorkerSessionAccepted;
import build.buf.gen.streamarr.transcode.v1.YieldToSeekCommand;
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
import com.streamarr.transcode.engine.SegmentSink;
import com.streamarr.transcode.engine.SourceEnd;
import com.streamarr.transcode.engine.TranscodeRequest;
import com.streamarr.transcode.engine.UnadvertisedCodecFamilyException;
import com.streamarr.transcode.engine.fmp4.ProducedSegment;
import com.streamarr.transcode.engine.subtitle.SubtitleExtractor;
import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.protocol.ProtoUuid;
import com.streamarr.transcode.worker.AttemptAdmission.VideoWork;
import com.streamarr.transcode.worker.TrackedAttempt.RunningAttempt;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.stub.BlockingClientCall;
import io.grpc.stub.StreamObserver;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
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
  private static final Duration PROBE_SUMMARY_INTERVAL = Duration.ofMinutes(1);
  private static final Duration PROBE_CAPACITY_REFRESH_INTERVAL = Duration.ofSeconds(1);
  private static final Duration JOB_ATTEMPT_PROGRESS_INTERVAL = Duration.ofSeconds(1);
  private static final Duration SERVER_LOOKUP_INTERVAL = Duration.ofSeconds(5);
  private static final Duration LONGEST_WAIT_FOR_ROOM = Duration.ofSeconds(5);

  private final TranscodeWorkerConfiguration configuration;
  private final FfmpegTranscodeEngine engine;
  private final WorkerMediaSourceResolver sources;
  private final SourceAudioReader audioReader;
  private final WorkerVariantJobMapper jobMapper;
  private final FfprobeExecutor ffprobe;
  private final SubtitleExtractor subtitleExtractor;
  private final WorkerSubtitleExtractionMapper subtitleMapper;
  private final SubtitleLostLines subtitleLostLines;
  private final WorkerRuntime runtime;
  private final AttemptAdmission admission;
  private final ProbeSummary probeSummary;
  private final ProbeCapacities probeCapacities;
  private final Semaphore subtitleExtractionUnits;
  private final IgnoredCommands ignoredCommands;
  private final JobAttemptPauses pauses;
  private final MonotonicClock clock;
  // Changed under this monitor, and concurrent so that copyFullness reads them without it: a start
  // holds the monitor while it resolves the source and launches FFmpeg, which a stalled mount can
  // block.
  private final Map<UUID, ActiveAttempt> activeAttempts = new ConcurrentHashMap<>();
  private final Map<UUID, PendingRead> pendingReads = new ConcurrentHashMap<>();
  private final Set<Room> rooms = ConcurrentHashMap.newKeySet();
  private final Set<Thread> stopThreads = new HashSet<>();

  // One worker session for each address that the server's host name resolves to. Changed under
  // this monitor, and concurrent so that the health check and the gauges read it without it.
  private final Map<InetSocketAddress, WorkerSession> sessions = new ConcurrentHashMap<>();

  private ScheduledExecutorService sessionTimers;
  private ScheduledExecutorService encoderRecheckTimer;
  private ScheduledExecutorService roomTimer;
  // Set from start() until close().
  private ServerLookup lookup;
  private CompletableFuture<Void> disconnected;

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
      Supplier<ScheduledExecutorService> pauseReleases,
      long maximumHeapBytes,
      @NonNull MonotonicClock clock) {
    this.configuration = configuration;
    this.engine = engine;
    this.ffprobe = ffprobe;
    this.subtitleExtractor = subtitleExtractor;
    this.runtime = runtime;
    this.clock = clock;
    this.probeSummary = probeSummary == null ? new ProbeSummary(clock) : probeSummary;
    this.ignoredCommands = ignoredCommands == null ? new IgnoredCommands() : ignoredCommands;
    this.subtitleLostLines =
        subtitleLostLines == null ? new SubtitleLostLines() : subtitleLostLines;
    pauses =
        JobAttemptPauses.builder()
            .releaseThreads(pauseReleases == null ? JobAttemptPauses::releaseThread : pauseReleases)
            .leadRules(new LeadRules(configuration.pauseSettings()))
            .clock(clock)
            .build();
    this.probeCapacities =
        ProbeCapacities.builder()
            .clock(clock)
            .backgroundProbeCapacity(configuration.backgroundProbeCapacity())
            .onChange(this::sendProbeCapacityChange)
            .build();
    subtitleExtractionUnits = new Semaphore(configuration.subtitleExtractionCapacity());
    admission = new AttemptAdmission(configuration.availableSlots(), maximumHeapBytes);
    log.info(
        "The worker runs up to {} copies at once: what its {} MiB heap holds after the encodes'"
            + " memory and a reserve",
        admission.forWork(VideoWork.COPY).capacity(),
        maximumHeapBytes / (1024 * 1024));
    sources = new WorkerMediaSourceResolver(configuration.sourceNamespaces());
    audioReader = new SourceAudioReader(sources, ffprobe, configuration.audioStreamReadTimeout());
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

  /**
   * The share of the copies that the worker's heap holds that run now, from 0 to 1; 1 when the heap
   * holds none, so an autoscaler reads a worker that cannot copy as full.
   */
  public double copyFullness() {
    var maximumCopies = admission.forWork(VideoWork.COPY).capacity();
    if (maximumCopies == 0) {
      return 1;
    }

    return (double) placesInUse(VideoWork.COPY) / maximumCopies;
  }

  /**
   * The segments that wait for one of the upload calls that the server accepts from the worker at
   * once to end.
   */
  public int queuedSegmentUploads() {
    return sessions.values().stream().mapToInt(open -> open.uploadLimit.get().queued()).sum();
  }

  /**
   * Looks the server's host name up, opens a worker session to each address that it resolves to,
   * and waits until the server accepts one of them. The wait spans a server that is still starting
   * and a name that does not resolve yet, up to the configured session acceptance timeout. It ends
   * early when the worker closes or when every session that it opened has ended unaccepted. The
   * worker then looks the name up again every few seconds and opens a session to each new address.
   *
   * @throws SessionAcceptanceTimeoutException when the server has not accepted a session in time
   */
  public void start(String host, int port)
      throws InterruptedException, ExecutionException, TimeoutException {
    var timeout = configuration.sessionAcceptanceTimeout();
    log.info("Waiting for the Streamarr server at {}:{} to accept a worker session", host, port);
    var started = beginLookups(host, port);
    lookUp(started);
    // Waits without the monitor, so that close() can end the wait.
    try {
      started.firstAcceptance.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException _) {
      throw new SessionAcceptanceTimeoutException(host, port, timeout);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof SessionAcceptanceTimeoutException timedOut) {
        throw timedOut;
      }

      throw e;
    }
  }

  private synchronized ServerLookup beginLookups(String host, int port) {
    if (lookup != null) {
      throw new IllegalStateException("Transcode worker is already started");
    }

    lookup = new ServerLookup(host, port);
    disconnected = new CompletableFuture<>();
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
    roomTimer = runtime.newRoomTimer();
    return lookup;
  }

  // Runs without the monitor, since a lookup can wait for DNS: on start()'s thread first, and then
  // on the lookup timer. It schedules the next lookup before it looks up, so a lookup that waits
  // delays the next one and never ends the lookups.
  private void lookUp(ServerLookup looking) {
    scheduleNextLookup(looking);
    try {
      openSessions(looking, runtime.lookUp(looking.host, looking.port));
    } catch (UnknownHostException e) {
      log.warn(
          "Could not look up the Streamarr server {}; the worker keeps its sessions and looks it up"
              + " again in {}: {}",
          looking.host,
          SERVER_LOOKUP_INTERVAL,
          e.getMessage());
    } catch (RuntimeException e) {
      log.error(
          "The lookup of the Streamarr server {} failed; the worker looks it up again in {}",
          looking.host,
          SERVER_LOOKUP_INTERVAL,
          e);
    }
  }

  private synchronized void scheduleNextLookup(ServerLookup looking) {
    if (lookup != looking || !looking.opening) {
      return;
    }

    looking.timer.schedule(
        () -> lookUp(looking), SERVER_LOOKUP_INTERVAL.toNanos(), TimeUnit.NANOSECONDS);
  }

  // A session stays open until it ends on its own, so an address that leaves the lookup keeps its
  // session, and an address whose session has ended gets a new one while it still resolves.
  private synchronized void openSessions(ServerLookup looking, List<InetSocketAddress> addresses) {
    if (lookup != looking || !looking.opening) {
      return;
    }

    addresses.stream()
        .distinct()
        .filter(address -> !sessions.containsKey(address))
        .forEach(address -> openSession(looking, address));
  }

  // Guarded by this monitor.
  private void openSession(ServerLookup looking, InetSocketAddress address) {
    var opened = new WorkerSession(address, runtime.openChannel(configuration, address));
    sessions.put(address, opened);
    var timeout = configuration.sessionAcceptanceTimeout();
    looking.timer.schedule(
        () -> endUnlessAccepted(opened, timeout), timeout.toNanos(), TimeUnit.NANOSECONDS);
    // Waiting for the channel to become ready lets the worker start before the server listens.
    opened.requests =
        TranscodeWorkerServiceGrpc.newStub(opened.channel)
            .withWaitForReady()
            .establishWorkerSession(opened);
    send(opened, registration(opened));
  }

  public boolean hasAcceptedSession() {
    return sessions.values().stream().anyMatch(open -> open.sessionAccepted);
  }

  public void awaitDisconnection() throws InterruptedException {
    try {
      disconnected.get();
    } catch (ExecutionException e) {
      throw new WorkerJobException("Worker session failed", e);
    }
  }

  private EstablishWorkerSessionRequest registration(WorkerSession registering) {
    var capabilities = WorkerCapabilities.newBuilder();
    capabilities.addProbeVersions(FfprobeExecutor.PROBE_VERSION);
    capabilities.addMeasurementVersions(FfprobeExecutor.MEASUREMENT_VERSION);
    capabilities.addAllBitstreamRewrites(BitstreamRewrites.declared());
    capabilities.addAllVideoCopyFeatures(PlannedCopies.declaredFeatures());
    capabilities.addAudioFeatures(AudioFeature.AUDIO_FEATURE_RENDITIONS);
    capabilities.setChoosesPausesAndMakesRoom(true);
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
    registering.sentCapacities = Optional.of(granted);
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
    tryReportToEverySession(
        EstablishWorkerSessionRequest.newBuilder().setVideoEncodersChanged(changed).build());
  }

  // Reads the capacities under the worker monitor that orders every message, so the last message
  // sent always carries the latest values, whichever thread changed them.
  private synchronized void sendProbeCapacityChange() {
    sessions.values().forEach(this::sendProbeCapacityChange);
  }

  // Guarded by this monitor.
  private void sendProbeCapacityChange(WorkerSession receiving) {
    var granted = probeCapacities.granted();
    var sent = receiving.sentCapacities;
    if (receiving.requests == null || sent.isEmpty() || sent.get().equals(granted)) {
      return;
    }

    receiving.sentCapacities = Optional.of(granted);
    tryReport(
        receiving,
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
        .ifPresent(interval ->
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

  @SuppressWarnings("java:S3398") // Job lifecycle belongs to the worker, not its gRPC observer.
  private void startVariant(StartVariantCommand command, WorkerSession dispatching) {
    var receivedAt = clock.nanoTime();
    var job = command.getJob();
    if (!isRunnableHere(command)) {
      reportFailure(dispatching, job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
      return;
    }

    var trackedAttempt =
        dispatching
            .viewerStatusOf(command.getViewerStatus(), receivedAt)
            .map(viewerStatus ->
                new TrackedAttempt(fromProto(job.getJobAttemptId()), dispatching, viewerStatus));
    stopWhenOrphaned(
        begin(
            VariantStart.builder()
                .job(job)
                .session(dispatching)
                .trackedAttempt(trackedAttempt)
                .preemptionPolicy(command.getPreemptionPolicy())
                .build()));
  }

  // A session's stream can deliver a start after the session has ended. No cleanup of that session
  // would end the job attempt, so such a start changes nothing.
  private synchronized AttemptStart begin(VariantStart start) {
    if (!isOpen(start.session())) {
      log.debug("Ignoring job attempt {}: its worker session has ended", start.jobAttemptId());
      return new Refused();
    }

    if (hasPlaceFor(start)) {
      start.trackedAttempt().ifPresent(pauses::add);
      return beginInItsPlace(start);
    }

    if (tryReserveRoomFor(start)) {
      return new Admitted();
    }

    return refuseForWantOfAPlace(start);
  }

  // Guarded by this monitor. Stops a left variant when that makes room for the start, which then
  // waits for the room. A player that seeks twice at once stops the start that waits and sends
  // another, which takes the room that is already on its way instead of a second left variant's.
  private boolean tryReserveRoomFor(VariantStart start) {
    if (!start.canPreemptLeftVariant()) {
      return false;
    }

    var room =
        rooms.stream()
            .filter(making -> making.isFreeFor(start))
            .findAny()
            .or(() -> leftVariantThatMakesRoomFor(start).map(this::stopToMakeRoom));
    room.ifPresent(reserved -> waitIn(reserved, start));
    return room.isPresent();
  }

  // Guarded by this monitor. Of the left variants that do the work that the start needs, the one of
  // the start's own stream session goes first. Another stream session keeps its left variant until
  // the variant that its player asks for runs.
  private Optional<ActiveAttempt> leftVariantThatMakesRoomFor(VariantStart start) {
    var candidates =
        activeAttempts.values().stream().filter(attempt -> attempt.canMakeRoomFor(start)).toList();
    return candidates.stream()
        .filter(attempt -> attempt.isOfTheStreamSessionOf(start))
        .findAny()
        .or(() -> candidates.stream().findAny());
  }

  // Guarded by this monitor. The left variant's place passes to its room in the step that chooses
  // the left variant, so no other start can get it.
  private Room stopToMakeRoom(ActiveAttempt leaving) {
    log.info("Stopping left variant job attempt {} to make room", leaving.start().jobAttemptId());
    var room = new Room(leaving);
    rooms.add(room);
    var outcome = claim(leaving);
    runBeforeClose("make-room-" + leaving.start().jobAttemptId(), () -> makeRoom(room, outcome));
    return room;
  }

  // Guarded by this monitor. A seek can wait for the start from now on.
  private void waitIn(Room room, VariantStart start) {
    log.info(
        "Job attempt {} waits until left variant job attempt {} has made room",
        start.jobAttemptId(),
        room.leaving().start().jobAttemptId());
    room.waiting = Optional.of(start);
    start.trackedAttempt().ifPresent(pauses::add);
    roomTimer.schedule(
        () -> refuseAfterTheLongestWait(start),
        LONGEST_WAIT_FOR_ROOM.toNanos(),
        TimeUnit.NANOSECONDS);
  }

  private void makeRoom(Room room, CompletableFuture<AttemptOutcome> outcome) {
    freeRoom(room, awaitOutcomeOfStop(room.leaving(), outcome))
        .ifPresent(TranscodeWorker::stopWhenOrphaned);
  }

  // The place passes to the waiting start in the step that frees it, so no other start gets it. A
  // server that learns of the stop finds the place free unless a start waited for it.
  private synchronized Optional<AttemptStart> freeRoom(
      Room room, Optional<AttemptOutcome> outcome) {
    rooms.remove(room);
    outcome.ifPresent(settled ->
        reportOutcome(
            room.leaving(), settled, JobAttemptStopReason.JOB_ATTEMPT_STOP_REASON_MADE_ROOM));
    return room.endWait().map(this::beginInItsPlace);
  }

  // A start that no longer waits has begun, stopped or lost its session.
  private synchronized void refuseAfterTheLongestWait(VariantStart waited) {
    endWaits(start -> start == waited)
        .forEach(start -> {
          log.warn(
              "Refusing job attempt {}: the left variant that stops for it has made no room in {}",
              start.jobAttemptId(),
              LONGEST_WAIT_FOR_ROOM);
          reportFailure(start.session(), start.job(), admission.forWork(start.work()).refusal());
        });
  }

  // Guarded by this monitor. No seek waits for these starts any more. The rooms stay taken until
  // their left variants' FFmpegs have exited.
  private List<VariantStart> endWaits(Predicate<VariantStart> ending) {
    var ended = rooms.stream().flatMap(room -> room.endWaitIf(ending).stream()).toList();
    ended.forEach(start -> start.trackedAttempt().ifPresent(pauses::drop));
    return ended;
  }

  // Guarded by this monitor.
  private AttemptStart beginInItsPlace(VariantStart start) {
    if (start.readsItsSource()) {
      return startReading(start);
    }

    return startAttempt(start, SourceRead.NOTHING_READ);
  }

  // The stop waits for FFmpeg to exit, so it runs without the monitor that uploads need.
  private static void stopWhenOrphaned(AttemptStart start) {
    if (start instanceof Orphaned(var producer)) {
      producer.stop();
    }
  }

  // A job that names its audio's output layout needs the source layout and sample facts (ADR 0050),
  // and a job that carries a keyframe search time searches the source for its keyframe (ADR 0037).
  // Both read on the attempt's own thread, so the control stream keeps delivering commands while
  // they read: a stop for the attempt or the session's end interrupts the read. The attempt counts
  // against the probe capacities from the read's start, since the read loads the host as the
  // encode does, and it keeps its place while it reads.
  private synchronized AttemptStart startReading(VariantStart start) {
    var jobAttemptId = start.jobAttemptId();
    var searchProgress = new KeyframeSearchProgress();
    var reading =
        Thread.ofVirtual()
            .name("read-source-" + jobAttemptId)
            .unstarted(() -> readAndStart(start, searchProgress));
    pendingReads.put(jobAttemptId, new PendingRead(start, reading, searchProgress));
    probeCapacities.jobAttemptStarted(jobAttemptId);
    reading.start();
    return new Admitted();
  }

  private void readAndStart(VariantStart start, KeyframeSearchProgress searchProgress) {
    var job = start.job();
    ChosenAudio chosenAudio = new ChosenAudio.NotRead();
    if (WorkerVariantJobMapper.readsItsAudio(job)) {
      chosenAudio = audioReader.readChosenAudio(job);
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

    stopWhenOrphaned(startAfterRead(start, new SourceRead(chosenAudio, readPosition)));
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
  private synchronized AttemptStart startAfterRead(VariantStart start, SourceRead read) {
    if (pendingReads.remove(start.jobAttemptId()) == null) {
      return new Refused();
    }

    var attempt = startAttempt(start, read);
    if (attempt instanceof Refused) {
      probeCapacities.jobAttemptEnded(start.jobAttemptId());
    }

    return attempt;
  }

  private synchronized void failAfterRead(
      VariantJob job, JobAttemptFailure failure, RuntimeException cause) {
    var jobAttemptId = fromProto(job.getJobAttemptId());
    var pending = pendingReads.remove(jobAttemptId);
    if (pending == null) {
      return;
    }

    probeCapacities.jobAttemptEnded(jobAttemptId);
    pauses.forget(jobAttemptId);
    log.error(
        "The search for the keyframe that job attempt {} reads from failed", jobAttemptId, cause);
    reportFailure(pending.session(), job, failure);
  }

  private synchronized AttemptStart startAttempt(VariantStart start, SourceRead read) {
    var job = start.job();
    var dispatching = start.session();
    var chosenAudio = read.chosenAudio();
    if (chosenAudio instanceof ChosenAudio.NotAnAudioStream) {
      log.warn(
          "Refusing job attempt {}: the stream that it names as its audio is not an audio stream",
          fromProto(job.getJobAttemptId()));
      return refuse(start, JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
    }

    if (chosenAudio instanceof ChosenAudio.Unreadable(var failure)) {
      log.error(
          "Failed to read the audio stream of job attempt {}",
          fromProto(job.getJobAttemptId()),
          failure);
      return refuse(start, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
    }

    Optional<EncoderBackend> encoder;
    Producer producer;
    StoredMedia storedMedia;
    try {
      var mapped = jobMapper.map(job, chosenAudio);
      var request =
          read.readPosition()
              .map(position ->
                  mapped.toBuilder()
                      .seekPosition(Optional.of(position))
                      .readFromLastKeyframePresentingAtOrBefore(Optional.empty())
                      .build())
              .orElse(mapped);
      encoder = engine.encoderBackendOf(request);
      storedMedia = new StoredMedia(request);
      producer =
          engine.startProducer(
              request,
              encoder,
              new ServerDelivery(start),
              admission.forWork(start.work()).memoryBudget());
    } catch (InvalidJobSpecificationException | UnadvertisedCodecFamilyException e) {
      log.warn("Refusing job attempt {}: {}", fromProto(job.getJobAttemptId()), e.getMessage());
      return refuse(start, JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
    } catch (RuntimeException e) {
      logStartupFailure(job, e);
      return refuse(start, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
    }

    var attempt = new ActiveAttempt(start, producer, encoder);
    var jobAttemptId = start.jobAttemptId();
    activeAttempts.put(jobAttemptId, attempt);
    start
        .trackedAttempt()
        .ifPresent(
            tracked -> pauses.run(tracked, new RunningAttempt(attempt.producer(), storedMedia)));
    probeCapacities.jobAttemptStarted(jobAttemptId);
    producer.outcome().whenComplete((_, _) -> probeCapacities.jobAttemptEnded(jobAttemptId));
    try {
      send(dispatching, jobAttemptStarted(job.getJobAttemptId(), encoder));
    } catch (RuntimeException e) {
      logStartupFailure(job, e);
      claim(attempt);
      reportFailure(dispatching, job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
      return new Orphaned(producer);
    }

    producer.outcome().thenAccept(outcome -> settleAttempt(attempt, outcome));
    return new Admitted();
  }

  // Guarded by this monitor. Pending reads, active attempts and rooms hold places. The server freed
  // a stopped attempt's place when it sent the stop, but the budget charges its producer until it
  // has released its segments.
  private boolean hasPlaceFor(VariantStart start) {
    return placesInUse(start.work()) < admission.forWork(start.work()).capacity();
  }

  private AttemptStart refuseForWantOfAPlace(VariantStart start) {
    var limit = admission.forWork(start.work());
    log.warn(
        "Refusing job attempt {}: the worker already runs the {} {} that it can",
        start.jobAttemptId(),
        limit.capacity(),
        start.work().plural());
    reportFailure(start.session(), start.job(), limit.refusal());
    return new Refused();
  }

  // Guarded by this monitor. Refuses a start that had its place, so a seek could wait for it.
  private AttemptStart refuse(VariantStart start, JobAttemptFailure failure) {
    start.trackedAttempt().ifPresent(pauses::drop);
    reportFailure(start.session(), start.job(), failure);
    return new Refused();
  }

  private long placesInUse(VideoWork work) {
    var attempts = activeAttempts.values().stream().map(ActiveAttempt::start);
    var reads = pendingReads.values().stream().map(PendingRead::start);
    var leaving = rooms.stream().map(room -> room.leaving().start());
    return Stream.of(attempts, reads, leaving)
        .flatMap(Function.identity())
        .filter(start -> start.work() == work)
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

  // Reports how far each active attempt's output has reached since its previous report, so the
  // server sees progress inside a long merged segment before it closes. An attempt leaves the
  // active attempts under this monitor before its outcome is reported, so no report follows it.
  private synchronized void reportJobAttemptProgress() {
    pendingReads
        .values()
        .forEach(pending ->
            pending
                .searchProgress()
                .takeAdvancedBytesRead()
                .ifPresent(bytes ->
                    tryReport(
                        pending.session(),
                        keyframeSearchProgress(pending.job().getJobAttemptId(), bytes))));
    activeAttempts
        .values()
        .forEach(attempt ->
            advancedProgressOf(attempt)
                .ifPresent(progress -> tryReport(attempt.session(), progress)));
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

    pauses.forget(fromProto(job.getJobAttemptId()));
    withdrawFailedEncoder(attempt, outcome);
    reportOutcome(attempt, outcome, JobAttemptStopReason.JOB_ATTEMPT_STOP_REASON_UNSPECIFIED);
  }

  // Runs once for each attempt, before its outcome is reported, so the server already knows the
  // encoders that the worker offers when it places the fallback (ADR 0044). A refusal at the
  // session limit, or of the job's source by the hardware decoder, keeps the encoder offered, as
  // does a GPU out of memory.
  private void withdrawFailedEncoder(ActiveAttempt attempt, AttemptOutcome outcome) {
    attempt
        .encoderFaultIn(outcome)
        .ifPresent(fault -> {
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
        });
  }

  private void reportOutcome(
      ActiveAttempt attempt, AttemptOutcome outcome, JobAttemptStopReason stopReason) {
    tryReport(attempt.session(), reportOf(attempt, outcome, stopReason));
  }

  private static EstablishWorkerSessionRequest reportOf(
      ActiveAttempt attempt, AttemptOutcome outcome, JobAttemptStopReason stopReason) {
    var job = attempt.job();
    if (attempt.encoderFaultIn(outcome).isPresent()) {
      return jobAttemptFailed(job, JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
    }

    return switch (outcome) {
      case Completed(var sourceEnd) -> jobAttemptCompleted(job.getJobAttemptId(), sourceEnd);
      case Failed(var reason, var detail, _) -> transcodeFailure(job, reason, detail);
      case StreamsWithoutSamples(var streams) -> streamsWithoutSamplesFailure(job, streams);
      case Stopped _ -> jobAttemptStopped(job.getJobAttemptId(), stopReason);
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

    var jobAttemptId = fromProto(command.getJobAttemptId());
    var attempt = activeAttempts.get(jobAttemptId);
    if (attempt != null) {
      var outcome = claim(attempt);
      runBeforeClose("stop-" + jobAttemptId, () -> finishStop(attempt, outcome));
      return;
    }

    var pending = pendingReads.remove(jobAttemptId);
    if (pending != null) {
      stopReading(pending);
      return;
    }

    stopWaiting(jobAttemptId);
  }

  // Guarded by this monitor. Runs the work on a thread of its own, which close() waits for.
  private void runBeforeClose(String name, Runnable work) {
    var thread =
        Thread.ofVirtual()
            .name(name)
            .unstarted(() -> {
              try {
                work.run();
              } finally {
                releaseStop();
              }
            });
    stopThreads.add(thread);
    thread.start();
  }

  @SuppressWarnings("java:S3398") // Job lifecycle belongs to the worker, not its gRPC observer.
  private synchronized void yieldToSeek(YieldToSeekCommand command, WorkerSession yielding) {
    // A yield from a session that has ended touches no job attempt.
    if (!command.getTarget().equals(identity()) || !isOpen(yielding)) {
      return;
    }

    if (yielding.sendsViewerStatus) {
      ignoredCommands.ignored(IgnoredCommands.Reason.YIELD_WHEN_WORKER_CHOOSES);
      return;
    }

    var ignored =
        switch (command.getActionCase()) {
          case PAUSE -> pause(command.getPause(), yielding);
          case RESUME -> resumeEvery(yielding);
          case ACTION_NOT_SET -> Optional.of(IgnoredCommands.Reason.YIELD_WITHOUT_ACTION);
        };
    ignored.ifPresent(ignoredCommands::ignored);
  }

  // Guarded by this monitor. Returns why it ignored the pause, or nothing once the pause applies.
  private Optional<IgnoredCommands.Reason> pause(PauseJobAttempts pause, WorkerSession yielding) {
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

    var limit = holdLimit.releaseDelay();
    var limits =
        pause.getJobAttemptIdsList().stream()
            .map(ProtoUuid::fromProto)
            .collect(Collectors.toMap(Function.identity(), _ -> limit, (first, _) -> first));
    pauses.replaceList(yielding, PauseReason.SEEK_WAITS, limits);
    return Optional.empty();
  }

  private Optional<IgnoredCommands.Reason> resumeEvery(WorkerSession yielding) {
    pauses.clearList(yielding, PauseReason.SEEK_WAITS);
    return Optional.empty();
  }

  @SuppressWarnings("java:S3398") // Job lifecycle belongs to the worker, not its gRPC observer.
  private synchronized void holdBack(HoldBackCommand command, WorkerSession holding) {
    // A hold-back from a session that has ended touches no job attempt.
    if (!command.getTarget().equals(identity()) || !isOpen(holding)) {
      return;
    }

    if (holding.sendsViewerStatus) {
      ignoredCommands.ignored(IgnoredCommands.Reason.HOLD_BACK_WHEN_WORKER_CHOOSES);
      return;
    }

    var ignored =
        switch (command.getActionCase()) {
          case HOLD -> hold(command.getHold(), holding);
          case RELEASE -> releaseEvery(holding);
          case ACTION_NOT_SET -> Optional.of(IgnoredCommands.Reason.HOLD_BACK_WITHOUT_ACTION);
        };
    ignored.ifPresent(ignoredCommands::ignored);
  }

  // Guarded by this monitor. Returns why it ignored the hold, or nothing once the hold applies.
  private Optional<IgnoredCommands.Reason> hold(HoldBackJobAttempts hold, WorkerSession holding) {
    if (hold.getJobAttemptsCount() == 0) {
      return Optional.of(IgnoredCommands.Reason.HOLD_WITHOUT_JOB_ATTEMPTS);
    }

    var listed =
        hold.getJobAttemptsList().stream()
            .map(held ->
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

    var limits =
        listed.stream()
            .collect(
                Collectors.toMap(
                    Map.Entry::getKey,
                    entry -> entry.getValue().releaseDelay(),
                    (first, _) -> first));
    pauses.replaceList(holding, PauseReason.FAR_AHEAD, limits);
    return Optional.empty();
  }

  private Optional<IgnoredCommands.Reason> releaseEvery(WorkerSession holding) {
    pauses.clearList(holding, PauseReason.FAR_AHEAD);
    return Optional.empty();
  }

  // Guarded by this monitor. An attempt that is still reading its audio stream has no producer, so
  // its stop is settled at once; the interrupt ends the read.
  private void stopReading(PendingRead pending) {
    var jobAttemptId = pending.start().jobAttemptId();
    pending.thread().interrupt();
    probeCapacities.jobAttemptEnded(jobAttemptId);
    pauses.forget(jobAttemptId);
    reportStoppedBeforeItRan(pending.start());
  }

  // Guarded by this monitor. A start that waits for room has no producer, so its stop is settled at
  // once.
  private void stopWaiting(UUID jobAttemptId) {
    endWaits(start -> start.jobAttemptId().equals(jobAttemptId))
        .forEach(this::reportStoppedBeforeItRan);
  }

  private void reportStoppedBeforeItRan(VariantStart start) {
    tryReport(
        start.session(),
        jobAttemptStopped(
            start.job().getJobAttemptId(),
            JobAttemptStopReason.JOB_ATTEMPT_STOP_REASON_UNSPECIFIED));
  }

  private void finishStop(ActiveAttempt attempt, CompletableFuture<AttemptOutcome> outcome) {
    awaitOutcomeOfStop(attempt, outcome)
        .ifPresent(settled ->
            reportOutcome(
                attempt, settled, JobAttemptStopReason.JOB_ATTEMPT_STOP_REASON_UNSPECIFIED));
  }

  // The claim of the attempt has requested the stop. Returns once FFmpeg has exited and its last
  // output is delivered or discarded. The producer settles the stop unless it had already recorded
  // another outcome, which the worker then reports instead: a failure stays a failure.
  private static Optional<AttemptOutcome> awaitOutcomeOfStop(
      ActiveAttempt attempt, CompletableFuture<AttemptOutcome> outcome) {
    try {
      return Optional.of(outcome.join());
    } catch (RuntimeException e) {
      log.error("Stopping job attempt {} failed", attempt.start().jobAttemptId(), e);
      return Optional.empty();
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

  private void reportFailure(WorkerSession reporting, VariantJob job, JobAttemptFailure failure) {
    tryReport(reporting, jobAttemptFailed(job, failure));
  }

  // Guarded by this monitor.
  private void tryReportToEverySession(EstablishWorkerSessionRequest report) {
    sessions.values().forEach(open -> tryReport(open, report));
  }

  // Guarded by this monitor.
  private boolean isOpen(WorkerSession candidate) {
    return sessions.get(candidate.address) == candidate;
  }

  private void tryReport(WorkerSession reporting, EstablishWorkerSessionRequest report) {
    try {
      send(reporting, report);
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

  private static EstablishWorkerSessionRequest jobAttemptStopped(
      Uuid jobAttemptId, JobAttemptStopReason reason) {
    return EstablishWorkerSessionRequest.newBuilder()
        .setJobAttemptStopped(
            JobAttemptStopped.newBuilder().setJobAttemptId(jobAttemptId).setReason(reason))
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

  private synchronized void send(WorkerSession sending, EstablishWorkerSessionRequest request) {
    if (sending.requests == null) {
      throw new IllegalStateException("Worker session is closed");
    }
    sending.requests.onNext(request);
  }

  // A session's end stops its own job attempts and no other session's, on the thread that ended
  // it. The worker exits once no session remains.
  @SuppressWarnings("java:S3398") // Session lifecycle belongs to the worker, not its gRPC observer.
  private void endSession(WorkerSession ending, SessionEnd end) {
    removeSession(ending, end).ifPresent(TranscodeWorker::finishEnd);
  }

  // Runs on the lookup timer once the session acceptance timeout has passed since the session
  // opened.
  private void endUnlessAccepted(WorkerSession waiting, Duration timeout) {
    var address = waiting.address;
    var timedOut =
        new SessionAcceptanceTimeoutException(address.getHostString(), address.getPort(), timeout);
    removeUnaccepted(waiting, timedOut).ifPresent(TranscodeWorker::finishEnd);
  }

  private synchronized Optional<EndedSession> removeUnaccepted(
      WorkerSession waiting, SessionAcceptanceTimeoutException timedOut) {
    if (waiting.sessionAccepted) {
      return Optional.empty();
    }

    return removeSession(waiting, new SessionFailed(timedOut));
  }

  private synchronized Optional<EndedSession> removeSession(WorkerSession ending, SessionEnd end) {
    if (!sessions.remove(ending.address, ending)) {
      return Optional.empty();
    }

    ending.end();
    joinLater(ending);
    var attempts = claimAttempts(dispatching -> dispatching == ending);
    if (!attempts.isEmpty()) {
      log.warn(
          "The worker session with the Streamarr server at {} ended with {} abandoned job"
              + " attempt(s)",
          ending.address,
          attempts.size());
    }

    if (!sessions.isEmpty()) {
      return Optional.of(new EndedSession(attempts, () -> {}));
    }

    return Optional.of(new EndedSession(attempts, lastSessionEnded(end)));
  }

  // Guarded by this monitor. The worker exits once its last session has stopped its job attempts,
  // and from then on its lookups open no session.
  private Runnable lastSessionEnded(SessionEnd end) {
    lookup.opening = false;
    var firstAcceptance = lookup.firstAcceptance;
    var exit = disconnected;
    return () -> end.endTheWorker(firstAcceptance, exit);
  }

  private static void finishEnd(EndedSession ended) {
    stopAll(ended.attempts());
    ended.afterStops().run();
  }

  // Guarded by this monitor. The ended session's probes and subtitle extraction attempts open their
  // report calls under this monitor, so a thread of their own waits for them; close() waits for
  // that thread.
  private void joinLater(WorkerSession ended) {
    runBeforeClose("end-session-" + ended.address, ended::join);
  }

  // Claims the attempts that the matching sessions dispatched. An attempt that is still reading its
  // audio stream ends with the read, before any report, and so does one that waits for room.
  private synchronized List<Producer> claimAttempts(Predicate<WorkerSession> dispatchedBy) {
    endWaits(start -> dispatchedBy.test(start.session()));
    var reads =
        pendingReads.entrySet().stream()
            .filter(read -> dispatchedBy.test(read.getValue().session()))
            .toList();
    reads.forEach(read -> {
      read.getValue().thread().interrupt();
      probeCapacities.jobAttemptEnded(read.getKey());
      pauses.forget(read.getKey());
      pendingReads.remove(read.getKey());
    });
    var attempts =
        activeAttempts.values().stream()
            .filter(attempt -> dispatchedBy.test(attempt.session()))
            .toList();
    attempts.forEach(this::claim);
    return attempts.stream().map(ActiveAttempt::producer).toList();
  }

  // The producer records the stop while the worker still holds the attempt, so a delivery that the
  // worker refuses once the attempt is no longer active can only fail after the stop, which the
  // producer then never reports. An encoder that has already failed is withdrawn before another
  // start can choose it, also when nobody will report the outcome. The returned outcome completes
  // after that withdrawal, so a report that waits for it comes second.
  private synchronized CompletableFuture<AttemptOutcome> claim(ActiveAttempt attempt) {
    var jobAttemptId = fromProto(attempt.job().getJobAttemptId());
    attempt.producer().requestStop();
    activeAttempts.remove(jobAttemptId);
    pauses.forget(jobAttemptId);
    return attempt
        .producer()
        .outcome()
        .whenComplete((outcome, _) -> withdrawFailedEncoder(attempt, outcome));
  }

  // Stops the producers together and returns once every FFmpeg has exited.
  private static void stopAll(List<Producer> producers) {
    try (var stops = Executors.newVirtualThreadPerTaskExecutor()) {
      producers.forEach(producer -> stops.execute(producer::stop));
    }
  }

  @Override
  public void close() {
    // A stop that a server commanded reports on its session, so every stop ends before the sessions
    // close.
    stopAll(claimAttempts(_ -> true));
    awaitStopsInProgress();
    // Probe completion needs the worker monitor, so join only after closeSessions releases it.
    closeSessions()
        .ifPresent(closed -> {
          stopAll(closed.attempts());
          awaitStopsInProgress();
          closed.sessions().forEach(WorkerSession::join);
        });
  }

  // Returns the closed sessions and any attempt that started after the stops began.
  private synchronized Optional<ClosedSessions> closeSessions() {
    if (lookup == null) {
      return Optional.empty();
    }

    var closing = lookup;
    lookup = null;
    closing.timer.shutdownNow();
    sessionTimers.shutdownNow();
    sessionTimers = null;
    encoderRecheckTimer.shutdownNow();
    encoderRecheckTimer = null;
    roomTimer.shutdownNow();
    roomTimer = null;
    var closed = List.copyOf(sessions.values());
    sessions.clear();
    closed.forEach(WorkerSession::end);
    // Ending a job attempt can still start a pause of another one, so the pauses close after them.
    var attempts = claimAttempts(_ -> true);
    pauses.close();
    closed.forEach(WorkerSession::awaitTermination);
    closing.firstAcceptance.completeExceptionally(
        new IllegalStateException("Transcode worker closed"));
    disconnected.complete(null);
    return Optional.of(new ClosedSessions(closed, attempts));
  }

  // Uploads one job attempt's segments. It keeps the worker session that dispatched the job
  // attempt: a delivery can outlive the session while FFmpeg is stopping, even if the next session
  // has already started the same job attempt id.
  private final class ServerDelivery implements SegmentSink {

    private final VariantStart start;
    private final SegmentUploader uploader;

    private ServerDelivery(VariantStart start) {
      this.start = start;
      uploader =
          new SegmentUploader(
              configuration.uploadDeadline(), start.session().uploadLimit::get, this::openUpload);
    }

    @Override
    public void deliver(ProducedSegment segment, DeliveryCancellation cancellation) {
      if (segment instanceof ProducedSegment.Media media) {
        probeCapacities.mediaSegmentProduced(start.jobAttemptId(), media.timing());
      }

      uploader.upload(start.job(), segment, cancellation);
    }

    @Override
    public void delivered(ProducedSegment segment) {
      if (segment instanceof ProducedSegment.Media media) {
        start.trackedAttempt().ifPresent(tracked -> pauses.stored(tracked, media.sequenceNumber()));
      }
    }

    // Opens the upload call, with the worker session and the worker named in the metadata, while
    // the metadata's attempt is still active in this session.
    private BlockingClientCall<UploadSegmentRequest, UploadSegmentResponse> openUpload(
        SegmentUploadMetadata.Builder metadata, Context stop) {
      var uploading = start.session();
      synchronized (TranscodeWorker.this) {
        if (uploading.requests == null
            || !activeAttempts.containsKey(fromProto(metadata.getJobAttemptId()))) {
          throw new WorkerJobException("Job attempt is no longer active");
        }

        metadata.setWorkerSessionId(uploading.accepted.getWorkerSessionId()).setWorker(identity());
        return uploading.openWithTheUploadDeadline(
            stop, TranscodeWorkerServiceBlockingV2Stub::uploadSegment);
      }
    }
  }

  // One worker session, with the server instance at one address: its channel and control stream,
  // and what the server stated when it accepted the session. The worker monitor guards the control
  // stream and the capacities that the session last reported.
  private final class WorkerSession
      implements StreamObserver<EstablishWorkerSessionResponse>, PauseSource {

    private final InetSocketAddress address;
    private final ManagedChannel channel;
    private final WorkerProbeSession probes;
    private final WorkerSubtitleExtractionSession subtitles;
    private final AtomicReference<SegmentUploadLimit> uploadLimit =
        new AtomicReference<>(new SegmentUploadLimit(0, clock));
    private volatile boolean sessionAccepted;
    // Whether the worker chooses the pauses of this server instance's job attempts itself. The
    // worker then ignores the server instance's lists, so each job attempt has one that chooses.
    private volatile boolean sendsViewerStatus;
    // Guarded by the worker monitor.
    private WorkerSessionAccepted accepted;
    // Null before the stream opens and once the session has ended.
    private StreamObserver<EstablishWorkerSessionRequest> requests;
    private Optional<GrantedCapacities> sentCapacities = Optional.empty();

    private WorkerSession(InetSocketAddress address, ManagedChannel channel) {
      this.address = address;
      this.channel = channel;
      Consumer<UUID> endedWithoutReport = this::sendEndedWithoutReport;
      probes =
          WorkerProbeSession.builder()
              .ffprobe(ffprobe)
              .sources(sources)
              .endedWithoutReport(endedWithoutReport)
              .reports(
                  ProbeReportSender.builder()
                      .opener(this::openProbeReport)
                      .endedWithoutReport(endedWithoutReport)
                      .executor(runtime.newProbeReportScope())
                      .build())
              .executor(runtime.newProbeScope())
              .capacities(probeCapacities)
              .summary(probeSummary)
              .build();
      subtitles =
          WorkerSubtitleExtractionSession.builder()
              .extractor(subtitleExtractor)
              .mapper(subtitleMapper)
              .opener(this::openSubtitleReport)
              .endedWithoutReport(this::sendSubtitleEndedWithoutReport)
              .lostLines(subtitleLostLines)
              .executor(runtime.newSubtitleExtractionScope())
              .units(subtitleExtractionUnits)
              .build();
    }

    // Opens the report call while the session that produced the report is still the accepted one.
    private Optional<BlockingClientCall<ReportProbeAttemptRequest, ReportProbeAttemptResponse>>
        openProbeReport(ProbeAttemptReportMetadata.Builder metadata, Context context) {
      synchronized (TranscodeWorker.this) {
        if (requests == null || accepted == null) {
          return Optional.empty();
        }

        metadata.setWorkerSessionId(accepted.getWorkerSessionId()).setWorker(identity());
        return Optional.of(
            openWithTheUploadDeadline(
                context, TranscodeWorkerServiceBlockingV2Stub::reportProbeAttempt));
      }
    }

    // Opens the report call while the session that started the attempt is still the accepted one.
    private Optional<
            BlockingClientCall<
                ReportSubtitleExtractionAttemptRequest, ReportSubtitleExtractionAttemptResponse>>
        openSubtitleReport(
            SubtitleExtractionAttemptReportMetadata.Builder metadata, Context context) {
      synchronized (TranscodeWorker.this) {
        if (requests == null || accepted == null) {
          return Optional.empty();
        }

        metadata.setWorkerSessionId(accepted.getWorkerSessionId()).setWorker(identity());
        return Optional.of(
            openWithTheUploadDeadline(
                context, TranscodeWorkerServiceBlockingV2Stub::reportSubtitleExtractionAttempt));
      }
    }

    // Sends the event only on the session that started the probe attempt: a later session never
    // learns of an earlier session's probe attempt.
    private void sendEndedWithoutReport(UUID probeAttemptId) {
      synchronized (TranscodeWorker.this) {
        if (requests == null) {
          return;
        }

        tryReport(
            this,
            EstablishWorkerSessionRequest.newBuilder()
                .setProbeAttemptEndedWithoutReport(
                    ProbeAttemptEndedWithoutReport.newBuilder()
                        .setProbeAttemptId(toProto(probeAttemptId)))
                .build());
      }
    }

    // Sends the event only on the session that started the subtitle extraction attempt: a later
    // session never learns of an earlier session's attempt.
    private void sendSubtitleEndedWithoutReport(UUID attemptId) {
      synchronized (TranscodeWorker.this) {
        if (requests == null) {
          return;
        }

        tryReport(
            this,
            EstablishWorkerSessionRequest.newBuilder()
                .setSubtitleExtractionAttemptEndedWithoutReport(
                    SubtitleExtractionAttemptEndedWithoutReport.newBuilder()
                        .setSubtitleExtractionAttemptId(toProto(attemptId)))
                .build());
      }
    }

    // Guarded by the worker monitor. A server instance pauses only the job attempts that it started
    // (ADR 0099).
    @Override
    public Optional<Producer> runningProducer(UUID jobAttemptId) {
      return Optional.ofNullable(activeAttempts.get(jobAttemptId))
          .filter(attempt -> attempt.session() == this)
          .map(ActiveAttempt::producer);
    }

    // Guarded by the worker monitor, and never waits. The session's work ends, and so does its
    // control stream: the session sends nothing more. Each job attempt that it paused or held back
    // resumes, since no later command of this session will release it.
    private void end() {
      sessionAccepted = false;
      accepted = null;
      probes.shutdown();
      subtitles.shutdown();
      pauses.clearEveryList(this);
      try {
        if (requests != null) {
          requests.onCompleted();
        }
      } catch (RuntimeException _) {
        // The session stream already failed; the end proceeds regardless.
      }

      requests = null;
      channel.shutdownNow();
    }

    // Guarded by the worker monitor.
    private void awaitTermination() {
      try {
        if (!channel.awaitTermination(CONNECTION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
          log.warn("gRPC channel did not terminate within {}s", CONNECTION_TIMEOUT_SECONDS);
        }
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }

    // Probe completion and report calls need the worker monitor, so this runs without it.
    private void join() {
      probes.close();
      subtitles.close();
    }

    // The report and upload calls read the acceptance under the worker monitor. The server's
    // acceptance of a session that has ended changes nothing.
    private void accept(WorkerSessionAccepted sessionAcceptance) {
      synchronized (TranscodeWorker.this) {
        if (!isOpen(this)) {
          return;
        }

        accepted = sessionAcceptance;
        uploadLimit.set(new SegmentUploadLimit(sessionAcceptance.getSegmentUploadLimit(), clock));
        probes.accepted(sessionAcceptance);
        subtitles.accepted(sessionAcceptance);
        sendsViewerStatus = sessionAcceptance.getSendsViewerStatus();
        sessionAccepted = true;
        lookup.firstAcceptance.complete(null);
      }
    }

    // Holds the worker monitor. The deadline covers the call from its opening to the server's
    // answer. The call starts in the context, so cancelling the context ends the call from any
    // thread without touching it: only the thread that opened the call uses it, as
    // BlockingClientCall allows one thread to write and one to read.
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

    @Override
    public void onNext(EstablishWorkerSessionResponse response) {
      if (response.hasSessionAccepted()) {
        accept(response.getSessionAccepted());
        return;
      }

      if (response.hasStartVariant()) {
        startVariant(response.getStartVariant(), this);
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

      if (response.hasUpdateViewerStatus()) {
        updateViewerStatus(response.getUpdateViewerStatus());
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

    // Empty for a server instance that did not say that it sends viewer status: the worker never
    // chooses one of its job attempts.
    private Optional<ReceivedViewerStatus> viewerStatusOf(
        ViewerStatus viewerStatus, long receivedAtNanos) {
      if (!sendsViewerStatus) {
        return Optional.empty();
      }

      return Optional.of(ReceivedViewerStatus.of(viewerStatus, receivedAtNanos));
    }

    // Never waits for the worker monitor, which a start holds while it launches FFmpeg.
    private void updateViewerStatus(UpdateViewerStatusCommand command) {
      var receivedAt = clock.nanoTime();
      if (!command.getTarget().equals(identity())) {
        return;
      }

      viewerStatusOf(command.getViewerStatus(), receivedAt)
          .ifPresent(viewerStatus ->
              pauses.updateViewerStatus(this, fromProto(command.getJobAttemptId()), viewerStatus));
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

      probes.start(command.getRequest());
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

      subtitles.start(command);
    }

    private void cancelSubtitleExtraction(CancelSubtitleExtractionCommand command) {
      if (!command.getTarget().equals(identity())) {
        return;
      }

      subtitles.cancel(fromProto(command.getSubtitleExtractionAttemptId()));
    }

    private void cancelProbe(CancelProbeCommand command) {
      if (!command.getTarget().equals(identity())) {
        return;
      }

      probes.cancel(fromProto(command.getProbeAttemptId()), command.getReason());
    }

    @Override
    public void onError(Throwable throwable) {
      endSession(this, new SessionFailed(throwable));
    }

    @Override
    public void onCompleted() {
      endSession(this, new SessionCompleted());
    }
  }

  // One start of the worker: the server's host name, the timer that looks it up again and ends each
  // session that the server does not accept in time, and the first acceptance that start() awaits.
  private final class ServerLookup {

    private final String host;
    private final int port;
    private final ScheduledExecutorService timer = runtime.newLookupTimer();
    private final CompletableFuture<Void> firstAcceptance = new CompletableFuture<>();
    // Guarded by the worker monitor. The lookups open no session once the worker exits.
    private boolean opening = true;

    private ServerLookup(String host, int port) {
      this.host = host;
      this.port = port;
    }
  }

  // How a session ended, which decides how the worker ends when no session remains.
  private sealed interface SessionEnd {

    // Ends start()'s wait for a first acceptance, when it still waits, and then the worker.
    void endTheWorker(CompletableFuture<Void> firstAcceptance, CompletableFuture<Void> exit);
  }

  // The server completed the session's stream.
  private record SessionCompleted() implements SessionEnd {

    @Override
    public void endTheWorker(
        CompletableFuture<Void> firstAcceptance, CompletableFuture<Void> exit) {
      firstAcceptance.completeExceptionally(new IllegalStateException("Worker session closed"));
      exit.complete(null);
    }
  }

  // The session's stream failed, or the server did not accept the session in time.
  private record SessionFailed(Throwable cause) implements SessionEnd {

    @Override
    public void endTheWorker(
        CompletableFuture<Void> firstAcceptance, CompletableFuture<Void> exit) {
      firstAcceptance.completeExceptionally(cause);
      exit.completeExceptionally(cause);
    }
  }

  // What a session's end leaves to do without the worker monitor: stopping the session's job
  // attempts, and then the worker's exit when no session remains.
  private record EndedSession(List<Producer> attempts, Runnable afterStops) {}

  private record ClosedSessions(List<WorkerSession> sessions, List<Producer> attempts) {}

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

  // A server instance's command to run a job attempt, with the worker session that carried it and,
  // when the server instance sends viewer status, the job attempt as the worker tracks it.
  @Builder
  private record VariantStart(
      VariantJob job,
      WorkerSession session,
      Optional<TrackedAttempt> trackedAttempt,
      PreemptionPolicy preemptionPolicy) {

    UUID jobAttemptId() {
      return fromProto(job.getJobAttemptId());
    }

    VideoWork work() {
      return VideoWork.of(job);
    }

    boolean readsItsSource() {
      return WorkerVariantJobMapper.readsItsAudio(job)
          || WorkerVariantJobMapper.searchesForItsKeyframe(job);
    }

    // A policy that this worker does not know allows nothing.
    boolean canPreemptLeftVariant() {
      return switch (preemptionPolicy) {
        case PREEMPTION_POLICY_LEFT_VARIANT -> true;
        case PREEMPTION_POLICY_NEVER, PREEMPTION_POLICY_UNSPECIFIED, UNRECOGNIZED -> false;
      };
    }
  }

  // The place of a left variant that stops to make room, until its FFmpeg has exited. The worker
  // monitor guards the start that waits for it.
  private static final class Room {

    private final ActiveAttempt leaving;
    // Empty once the start no longer waits.
    private Optional<VariantStart> waiting = Optional.empty();

    private Room(ActiveAttempt leaving) {
      this.leaving = leaving;
    }

    private ActiveAttempt leaving() {
      return leaving;
    }

    private boolean isFreeFor(VariantStart start) {
      return waiting.isEmpty() && leaving.start().work() == start.work();
    }

    // Returns the start whose wait ended, when one still waited.
    private Optional<VariantStart> endWait() {
      var ended = waiting;
      waiting = Optional.empty();
      return ended;
    }

    private Optional<VariantStart> endWaitIf(Predicate<VariantStart> ending) {
      return waiting.filter(ending).flatMap(_ -> endWait());
    }
  }

  private record ActiveAttempt(
      VariantStart start, Producer producer, Optional<EncoderBackend> encoder) {

    VariantJob job() {
      return start.job();
    }

    WorkerSession session() {
      return start.session();
    }

    Optional<HardwareEncoderFault> encoderFaultIn(AttemptOutcome outcome) {
      return encoder.flatMap(backend -> HardwareEncoderFault.of(backend, outcome));
    }

    boolean isOfTheStreamSessionOf(VariantStart other) {
      return job().getStreamSessionId().equals(other.job().getStreamSessionId());
    }

    // Reads the viewer status once: a later one can arrive at any time.
    boolean canMakeRoomFor(VariantStart other) {
      if (start.work() != other.work()) {
        return false;
      }

      return start
          .trackedAttempt()
          .map(TrackedAttempt::viewerStatus)
          .filter(ReceivedViewerStatus::isLeftVariant)
          .filter(
              viewerStatus -> viewerStatus.requestedVariantRuns() || isOfTheStreamSessionOf(other))
          .isPresent();
    }
  }

  /**
   * An attempt whose thread reads the job's audio stream, or searches the source for the keyframe
   * that it reads from, before the attempt starts FFmpeg.
   */
  private record PendingRead(
      VariantStart start, Thread thread, KeyframeSearchProgress searchProgress) {

    VariantJob job() {
      return start.job();
    }

    WorkerSession session() {
      return start.session();
    }
  }

  // What an attempt read from its source before it starts FFmpeg: the audio stream that its job
  // names, and the position of the keyframe that it reads from.
  private record SourceRead(ChosenAudio chosenAudio, Optional<Duration> readPosition) {

    private static final SourceRead NOTHING_READ =
        new SourceRead(new ChosenAudio.NotRead(), Optional.empty());
  }

  private sealed interface AttemptStart {}

  // The job attempt runs, reads its source or waits for room.
  private record Admitted() implements AttemptStart {}

  private record Refused() implements AttemptStart {}

  // The producer started, but the worker could not report the start and must stop it.
  private record Orphaned(Producer producer) implements AttemptStart {}
}
