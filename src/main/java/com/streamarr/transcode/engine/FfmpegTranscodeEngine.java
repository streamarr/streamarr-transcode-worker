package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import com.streamarr.transcode.engine.fmp4.CopiedOpusPackets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class FfmpegTranscodeEngine {

  // How long FFmpeg may take to exit before the producer ends it, once its output ends and the
  // segment in delivery is accepted, and after the producer asks it to terminate at the advertised
  // end. A stop and a stall end it at once.
  private static final Duration GRACE_PERIOD = Duration.ofSeconds(5);
  // dOps holds its PreSkip in 16 bits, so a PreSkip lowered by this many samples is 0.
  private static final int EVERY_PRIMING_SAMPLE = 0xFFFF;

  /** How long FFmpeg may write nothing while its producer reads its output, unless configured. */
  public static final Duration DEFAULT_ENCODER_STALL_TIMEOUT = Duration.ofSeconds(30);

  private final FfmpegCommandBuilder commandBuilder;
  private final TranscodeCapabilityService capabilityService;
  private final ProcessLauncher launcher;
  private final Duration encoderStallTimeout;
  private final MonotonicClock clock;
  private final ProducerPauses producerPauses = new ProducerPauses();

  /**
   * @param encoderStallTimeout how long FFmpeg may write nothing to its standard output while its
   *     producer reads it before the producer fails the attempt
   * @param clock the clock that times each producer's work and pauses; the system's when null
   */
  @Builder
  private FfmpegTranscodeEngine(
      @NonNull FfmpegCommandBuilder commandBuilder,
      @NonNull TranscodeCapabilityService capabilityService,
      @NonNull ProcessLauncher launcher,
      @NonNull Duration encoderStallTimeout,
      MonotonicClock clock) {
    this.commandBuilder = commandBuilder;
    this.capabilityService = capabilityService;
    this.launcher = launcher;
    this.encoderStallTimeout = encoderStallTimeout;
    this.clock = clock == null ? MonotonicClock.system() : clock;
  }

  /** The pauses and holds of every producer that this engine started. */
  public ProducerPauses producerPauses() {
    return producerPauses;
  }

  /**
   * Starts FFmpeg for the job attempt and a producer that delivers its initialization segment and
   * media segments to the sink, holding FFmpeg's output within the worker's memory budget.
   *
   * @throws TranscodeException when FFmpeg is unavailable or cannot be started
   * @throws UnadvertisedCodecFamilyException when the job attempt encodes a codec family that the
   *     worker does not advertise
   */
  public Producer startProducer(
      TranscodeRequest request, SegmentSink sink, SegmentMemoryBudget memoryBudget) {
    return startProducer(request, encoderBackendOf(request), sink, memoryBudget);
  }

  /**
   * Starts FFmpeg for the job attempt on the encoder backend that {@link #encoderBackendOf}
   * resolved for it, so that a hardware encoder withdrawn meanwhile cannot change the encoder that
   * the attempt reports.
   */
  public Producer startProducer(
      TranscodeRequest request,
      Optional<EncoderBackend> encoderBackend,
      SegmentSink sink,
      SegmentMemoryBudget memoryBudget) {
    requireAvailableFfmpeg();
    var videoEncoder = encoderBackend.map(EncoderBackend::encoder).orElse("copy");
    var job =
        TranscodeJob.builder()
            .request(request)
            .videoEncoder(videoEncoder)
            .gpuDolbyVisionReshapeVerified(
                capabilityService.reshapesDolbyVisionOnTheGpu(videoEncoder))
            .build();
    var pipeline = commandBuilder.buildPipeline(job);
    log.debug("FFmpeg command for job attempt {}: {}", request.attemptId(), pipeline.commandLine());
    var producer =
        Producer.builder()
            .launcher(launcher)
            .pipeline(pipeline)
            .jobAttemptId(request.attemptId())
            .intervals(request.segmentIntervals())
            .startSequenceNumber(request.startSequenceNumber())
            .mediaSegmentCount(request.mediaSegmentCount())
            .copiesAudio(request.transcodeDecision().audioDecision().mode() == AudioMode.COPY)
            .gracePeriod(GRACE_PERIOD)
            .stallTimeout(encoderStallTimeout)
            .encodedFrameRate(encodedFrameRateOf(request))
            .videoDecision(request.transcodeDecision().videoDecision())
            .requiresSoundTrack(namesItsAudioStream(request))
            .renditionStreamIndexes(renditionStreamIndexesOf(request))
            .copiedRenditionOrigins(copiedRenditionOriginsOf(request))
            .droppedPrimingSamples(droppedPrimingSamplesOf(request))
            .copiedRenditionStreamIndexes(copiedRenditionStreamIndexesOf(request))
            .paddedAudioEnd(paddedAudioEndOf(request))
            .paddedRenditionStreamIndexes(paddedRenditionStreamIndexesOf(request))
            .memoryBudget(memoryBudget)
            .pauses(producerPauses)
            .sink(sink)
            .clock(clock)
            .readsFromAKeyframeSeek(request.seekPosition().filter(Duration::isPositive).isPresent())
            .start();
    log.info(
        "Started transcode for session {} variant {} job attempt {} (encoder: {}, PID: {})",
        request.sessionId(),
        request.variantLabel(),
        request.attemptId(),
        job.videoEncoder(),
        producer.pid());
    return producer;
  }

  /**
   * Where an encode from a later segment that carries a keyframe search time reads from: the
   * server's stored seek position when the attempt's read from it shows a picture at or before that
   * time, else a seek position whose read shows such a picture from a keyframe of the chosen video
   * that presents at or before that time, or zero, which reads from the source's start (ADR 0037,
   * seek). Empty when the attempt carries no search time.
   *
   * @param bytesRead takes the bytes of each packet that the checks and scans read, as they read
   *     them
   * @throws TranscodeException when a check's or scan's FFmpeg cannot start or exits with an error
   */
  public Optional<Duration> readPosition(TranscodeRequest request, LongConsumer bytesRead)
      throws InterruptedException {
    var searchTime = request.readFromLastKeyframePresentingAtOrBefore();
    if (searchTime.isEmpty()) {
      return Optional.empty();
    }

    var nanosecondsPerSecond = Duration.ofSeconds(1).toNanos();
    var target =
        LastKeyframeSearch.Target.builder()
            .searchTime(searchTime.get())
            .firstSegmentStart(
                Duration.ofNanos(
                    request
                        .segmentIntervals()
                        .startOf(request.startSequenceNumber(), nanosecondsPerSecond)))
            .firstInterval(Duration.ofSeconds(Math.max(1, request.targetSegmentDuration())))
            .storedSeekPosition(request.seekPosition())
            .holdsTheLastPicture(
                request.transcodeDecision().videoDecision().holdsLastFrameToAdvertisedEnd())
            .build();
    var scan =
        KeyframeScan.builder()
            .commandBuilder(commandBuilder)
            .launcher(launcher)
            .request(request)
            .bytesRead(bytesRead)
            .build();
    return Optional.of(LastKeyframeSearch.readPosition(target, scan));
  }

  private void requireAvailableFfmpeg() {
    if (!capabilityService.isFfmpegAvailable()) {
      throw new TranscodeException(
          "FFmpeg is unavailable: " + capabilityService.getUnavailableReason());
    }
  }

  /**
   * The encoder backend that the job attempt runs; empty when it copies the video.
   *
   * @throws TranscodeException when FFmpeg is unavailable
   * @throws UnadvertisedCodecFamilyException when the job attempt encodes a codec family that the
   *     worker does not advertise
   */
  public Optional<EncoderBackend> encoderBackendOf(TranscodeRequest request) {
    requireAvailableFfmpeg();
    if (!request.transcodeDecision().transcodeMode().encodesVideo()) {
      return Optional.empty();
    }

    var codecFamily = request.transcodeDecision().videoCodecFamily();
    var resolved =
        asksForTheSoftwareEncoder(request)
            ? capabilityService.resolveSoftwareEncoder(codecFamily)
            : capabilityService.resolveEncoder(codecFamily);
    return Optional.of(
        resolved.orElseThrow(() -> new UnadvertisedCodecFamilyException(codecFamily)));
  }

  private static boolean asksForTheSoftwareEncoder(TranscodeRequest request) {
    return request.transcodeDecision().videoDecision() instanceof VideoDecision.Encode encode
        && encode.softwareEncoder();
  }

  /** The encoder backends that this engine runs, one for each codec family it can encode. */
  public List<WorkerVerifiedEncoder> workerVerifiedEncoders() {
    return capabilityService.workerVerifiedEncoders();
  }

  /** The image subtitle formats that this engine burns into an encode's pictures (ADR 0097). */
  public Set<ImageSubtitleFormat> burnInSubtitleFormats() {
    return capabilityService.burnInSubtitleFormats();
  }

  /** The software encoder of each codec family that a job can ask for (ADR 0044). */
  public List<WorkerVerifiedEncoder> softwareEncoders() {
    return capabilityService.softwareEncoders();
  }

  /**
   * Stops offering a hardware encoder that failed during a stream. Returns whether the encoders
   * that this engine runs changed.
   */
  public boolean withdraw(EncoderBackend failed) {
    return capabilityService.withdraw(failed);
  }

  /** Whether a withdrawn hardware encoder waits for its test encode to pass again. */
  public boolean hasWithdrawnEncoders() {
    return capabilityService.hasWithdrawnEncoders();
  }

  /**
   * Offers again each withdrawn hardware encoder whose test encode passes. Returns whether the
   * encoders that this engine runs changed.
   */
  public boolean recheckWithdrawnEncoders() {
    return capabilityService.recheckWithdrawnEncoders();
  }

  /**
   * Runs again each GPU reshape test encode that did not finish within its deadline, so that jobs
   * reshape Dolby Vision on the GPU once it passes. The encoders that this engine runs stay the
   * same.
   */
  public void retestUnfinishedGpuReshapeTestEncodes() {
    capabilityService.retestUnfinishedGpuReshapeTestEncodes();
  }

  private static List<Integer> renditionStreamIndexesOf(TranscodeRequest request) {
    return request
        .transcodeDecision()
        .audioRenditions()
        .map(AudioRenditions::streamIndexes)
        .orElse(List.of());
  }

  // The producer places a copied rendition's samples on the grid that counts from the track's
  // first sample in the source, which is the same for every job attempt (ADR 0043).
  private static Map<Integer, MediaTime> copiedRenditionOriginsOf(TranscodeRequest request) {
    return request.transcodeDecision().renditions().stream()
        .filter(rendition -> !rendition.encodes() && rendition.firstSample().isPresent())
        .collect(
            Collectors.toMap(
                AudioRendition::streamIndex,
                rendition -> rendition.firstSample().orElseThrow().mediaTime()));
  }

  // Every attempt drops each copied packet that starts before zero, so the PreSkip of a copy falls
  // by the samples of those packets (RFC 7845, 4.2). An Opus track decodes at 48 kHz, the rate of
  // the PreSkip. A copy whose first packet starts at or after zero, or whose first sample the
  // worker did not read, keeps FFmpeg's PreSkip, as the variant does. A copy gets a PreSkip of 0
  // when the packets that the worker read end before zero, or when the producer's reader refuses
  // one of those packets: in every Opus track that FFmpeg's encoders write, the packets before zero
  // hold the whole PreSkip. An encode gets a PreSkip of 0. The encode's first packet starts before
  // zero, unless the encode's track starts late, and the priming samples of a later first packet
  // decode to the codec's pre-echo of the track's start.
  private static Map<Integer, Integer> droppedPrimingSamplesOf(TranscodeRequest request) {
    return request.transcodeDecision().renditions().stream()
        .flatMap(rendition ->
            droppedPrimingSamplesOf(rendition).stream()
                .map(samples -> Map.entry(rendition.streamIndex(), samples)))
        .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  private static Optional<Integer> droppedPrimingSamplesOf(AudioRendition rendition) {
    if (rendition.encodes()) {
      return Optional.of(EVERY_PRIMING_SAMPLE);
    }

    return rendition
        .firstSample()
        .filter(firstSample -> firstSample.ticks() < 0)
        .map(firstSample ->
            rendition
                .sourceAudio()
                .flatMap(source ->
                    CopiedOpusPackets.samplesBeforeZero(firstSample, source.firstPackets()))
                .orElse(EVERY_PRIMING_SAMPLE));
  }

  private static Set<Integer> copiedRenditionStreamIndexesOf(TranscodeRequest request) {
    return request.transcodeDecision().renditions().stream()
        .filter(rendition -> !rendition.encodes())
        .map(AudioRendition::streamIndex)
        .collect(Collectors.toUnmodifiableSet());
  }

  private static Set<Integer> paddedRenditionStreamIndexesOf(TranscodeRequest request) {
    return request.transcodeDecision().renditions().stream()
        .filter(rendition -> rendition.decision().padsWithSilenceToAdvertisedEnd())
        .map(AudioRendition::streamIndex)
        .collect(Collectors.toUnmodifiableSet());
  }

  private static boolean namesItsAudioStream(TranscodeRequest request) {
    var audio = request.transcodeDecision().audioDecision();
    return audio.mode() != AudioMode.NONE && audio.streamIndex().isPresent();
  }

  private static Optional<Duration> paddedAudioEndOf(TranscodeRequest request) {
    var audio = request.transcodeDecision().audioDecision();
    if (!audio.padsWithSilenceToAdvertisedEnd()) {
      return Optional.empty();
    }

    return request.advertisedEnd();
  }

  // An encode forces the probed frame rate on its output; a copy keeps the source's durations.
  private static Optional<OutputFrameRate> encodedFrameRateOf(TranscodeRequest request) {
    if (!request.transcodeDecision().transcodeMode().encodesVideo()) {
      return Optional.empty();
    }

    return request.outputFrameRate();
  }
}
