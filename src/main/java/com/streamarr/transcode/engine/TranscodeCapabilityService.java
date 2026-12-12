package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.command.EncodeFeatureCheck;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import com.streamarr.transcode.engine.command.SubtitleBurnInCheck;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.ProcessBuilder.Redirect;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;

@Slf4j
public class TranscodeCapabilityService {

  private static final List<String> REQUIRED_MP4_MUXER_OPTIONS =
      Stream.concat(Stream.of("-frag_duration"), FfmpegCommandBuilder.MP4_MOVFLAGS.stream())
          .toList();

  private static final long VALIDATION_DEADLINE_SECONDS = 10;
  private static final Duration VALIDATION_DEADLINE =
      Duration.ofSeconds(VALIDATION_DEADLINE_SECONDS);
  // A GPU reshape test encode in a fresh container spent 3.85 s of CPU time, nearly all of it the
  // NVIDIA driver compiling FFmpeg's CUDA filters, so the 10 s startup deadline needs about 0.39 of
  // a core. Its retest runs off startup and off every monitor, and an interrupt ends its wait: 60 s
  // lets the compile finish on about a sixteenth of a core (3.85 s / 60 s = 0.064).
  private static final Duration GPU_RESHAPE_RETEST_DEADLINE = Duration.ofSeconds(60);

  private static final Pattern SUBTITLE_DECODER_PATTERN =
      Pattern.compile("^\\s*S\\S+\\s+(\\w+)\\s+");
  private static final Pattern HW_ENCODER_PATTERN =
      Pattern.compile("^\\s*V\\S+\\s+(\\w+_(?:nvenc|qsv|amf|vaapi|videotoolbox))\\s+");

  private final String ffmpegPath;
  private final ProcessFactory processFactory;
  @Getter private boolean ffmpegAvailable;
  @Getter private String unavailableReason = "FFmpeg not found";

  @Getter
  private HardwareEncodingCapability hardwareEncodingCapability =
      HardwareEncodingCapability.builder().available(false).encoders(Set.of()).build();

  // Each codec family's worker-verified encoder, resolved after detection and again whenever a
  // hardware encoder is withdrawn or restored, so that every job of a codec family runs the backend
  // that the worker offers.
  private final AtomicReference<Map<CodecFamily, WorkerVerifiedEncoder>> encoders =
      new AtomicReference<>(Map.of());
  private Set<String> detectedHardwareEncoders = Set.of();
  private Set<CodecFamily> softwareEncoderFamilies = Set.of();
  // The hardware encoders that failed during a stream and have not passed their test encode since
  // (ADR 0044), each with its failures since then, so a recheck that a newer failure overtook does
  // not offer it again. The worker offers the software encoder of their families instead.
  private final Map<String, Long> withdrawnHardwareEncoders = new HashMap<>();

  // What each encoder's own test encodes showed, by encoder name.
  private final AtomicReference<Map<String, TestedEncodes>> testedEncodes =
      new AtomicReference<>(Map.of());
  private final AtomicReference<Set<ImageSubtitleFormat>> burnInSubtitleFormats =
      new AtomicReference<>(Set.of());

  public TranscodeCapabilityService(String ffmpegPath, ProcessFactory processFactory) {
    this.ffmpegPath = ffmpegPath;
    this.processFactory = processFactory;
  }

  public void detectCapabilities() {
    var versionProbe = checkFfmpegVersion();
    if (!versionProbe.successful()) {
      markUnavailable(versionProbe.unavailableReason());
      return;
    }

    var mp4MuxerProbe = probeRequiredMp4MuxerOptions();
    if (!mp4MuxerProbe.successful()) {
      markUnavailable(mp4MuxerProbe.unavailableReason());
      return;
    }

    ffmpegAvailable = true;
    unavailableReason = "";
    var hwEncoders = detectHardwareEncoders();
    var hasGpu = !hwEncoders.isEmpty();
    var accelerator = hasGpu ? detectAccelerator() : "";

    hardwareEncodingCapability =
        HardwareEncodingCapability.builder()
            .available(hasGpu)
            .encoders(hwEncoders)
            .accelerator(accelerator)
            .build();
    detectedHardwareEncoders = hwEncoders;
    softwareEncoderFamilies = detectSoftwareEncoders();
    testedEncodes.set(runFeatureTestEncodes(hwEncoders, softwareEncoderFamilies));
    encoders.set(resolveEncoders(hwEncoders, softwareEncoderFamilies));
    burnInSubtitleFormats.set(detectBurnInSubtitleFormats());

    log.info(
        "FFmpeg capabilities: GPU={}, encoders={}, accelerator={}, encoder backends={}, encode"
            + " features={}, burn-in subtitle formats={}",
        hasGpu,
        hwEncoders,
        accelerator,
        encoders.get().values(),
        testedEncodes.get(),
        burnInSubtitleFormats.get());
  }

  private void markUnavailable(String reason) {
    ffmpegAvailable = false;
    unavailableReason = reason;
    log.warn("FFmpeg capability detection failed for {}: {}", ffmpegPath, reason);
  }

  /**
   * The image subtitle formats that this FFmpeg burns into an encode's pictures (ADR 0097): those
   * whose decoder it lists, when it passed the worker's burn-in test on every kind of picture.
   */
  public Set<ImageSubtitleFormat> burnInSubtitleFormats() {
    return burnInSubtitleFormats.get();
  }

  /**
   * The encoder backend that jobs of each codec family run, for every codec family whose backend
   * passed its test encode, with its keyframe-verified trait and the encode features whose own test
   * encodes it passed.
   */
  public List<WorkerVerifiedEncoder> workerVerifiedEncoders() {
    return List.copyOf(encoders.get().values());
  }

  /**
   * The advertised encoder backend that jobs of the codec family run; empty when the worker
   * advertises no encoder for the codec family.
   */
  public Optional<EncoderBackend> resolveEncoder(String codecFamily) {
    return CodecFamily.named(codecFamily)
        .map(encoders.get()::get)
        .map(WorkerVerifiedEncoder::backend);
  }

  /**
   * The software encoder of each codec family whose software encoder passed its test encode, which
   * a job that asks for the software encoder runs (ADR 0044).
   */
  public List<WorkerVerifiedEncoder> softwareEncoders() {
    return softwareEncoderFamilies.stream()
        .sorted()
        .map(TranscodeCapabilityService::softwareBackend)
        .map(this::workerVerified)
        .toList();
  }

  /** The codec family's software encoder; empty when it did not pass its test encode. */
  public Optional<EncoderBackend> resolveSoftwareEncoder(String codecFamily) {
    return CodecFamily.named(codecFamily)
        .filter(softwareEncoderFamilies::contains)
        .map(TranscodeCapabilityService::softwareBackend);
  }

  /**
   * Whether the encoder passed the worker's own test encode of the Dolby Vision reshape on the GPU:
   * hardware decode, scale and reshape of the worker's profile 5 test frame into the encoder.
   */
  public boolean reshapesDolbyVisionOnTheGpu(String encoder) {
    return testedEncodes.get().getOrDefault(encoder, TestedEncodes.NONE).gpuDolbyVisionReshape()
        == TestEncodeOutcome.PASSED;
  }

  /**
   * Runs the GPU reshape test encode again with every offered encoder whose last one did not finish
   * within its deadline, allowing it longer than at startup, and reshapes Dolby Vision on the GPU
   * with each one that passes now. A GPU reshape test encode that ended, passed or failed, runs
   * again only when its encoder, withdrawn after a failure during a stream, is offered again.
   */
  public void retestUnfinishedGpuReshapeTestEncodes() {
    Map<String, TestedEncodes> unfinished;
    synchronized (this) {
      unfinished =
          testedEncodes.get().entrySet().stream()
              .filter(
                  entry -> entry.getValue().gpuDolbyVisionReshape() == TestEncodeOutcome.UNFINISHED)
              .filter(entry -> !withdrawnHardwareEncoders.containsKey(entry.getKey()))
              .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    if (unfinished.isEmpty()) {
      return;
    }

    var retested = retestGpuDolbyVisionReshapes(unfinished);
    synchronized (this) {
      testedEncodes.set(withRetestVerdicts(unfinished, retested));
    }

    log.info("GPU reshape test encodes run again: {}", retested);
  }

  // A worker's earlier recheck timer can still run a retest beside a later timer's. Of the retests
  // that read the same entry, the first to finish stores its verdict and the others drop theirs, so
  // the UNFINISHED verdict of a retest whose wait an interrupt ended can stand until the next one.
  private Map<String, TestedEncodes> withRetestVerdicts(
      Map<String, TestedEncodes> read, Map<String, TestEncodeOutcome> retested) {
    var tested = new HashMap<>(testedEncodes.get());
    for (var verdict : retested.entrySet()) {
      var readEntry = read.get(verdict.getKey());
      if (tested.get(verdict.getKey()) == readEntry) {
        tested.put(verdict.getKey(), new TestedEncodes(readEntry.features(), verdict.getValue()));
      }
    }

    return Collections.unmodifiableMap(tested);
  }

  private Map<String, TestEncodeOutcome> retestGpuDolbyVisionReshapes(
      Map<String, TestedEncodes> unfinished) {
    var backends =
        unfinished.keySet().stream()
            .flatMap(TranscodeCapabilityService::hardwareBackendsOf)
            .toList();
    try (var dolbyVisionFrame = SampleDolbyVisionFrame.extract()) {
      var run = new TestEncodeRun(dolbyVisionFrame.path(), GPU_RESHAPE_RETEST_DEADLINE);
      var retested = new HashMap<String, TestEncodeOutcome>();
      for (var backend : backends) {
        var features = unfinished.get(backend.encoder()).features();
        retested.put(backend.encoder(), gpuDolbyVisionReshapeTest(backend, features, run));
      }

      return retested;
    } catch (IOException e) {
      log.warn("The GPU reshape retest could not extract its Dolby Vision test frame", e);
      return Map.of();
    }
  }

  /**
   * Stops offering a hardware encoder that failed during a stream, so its codec family resolves to
   * the next usable encoder (ADR 0044). Returns whether the offered encoders changed.
   */
  public synchronized boolean withdraw(EncoderBackend failed) {
    if (!failed.hardware()
        || withdrawnHardwareEncoders.merge(failed.encoder(), 1L, Long::sum) > 1) {
      return false;
    }

    resolveOfferedEncoders();
    return true;
  }

  /** Whether a withdrawn hardware encoder waits for its test encode to pass again. */
  public synchronized boolean hasWithdrawnEncoders() {
    return !withdrawnHardwareEncoders.isEmpty();
  }

  /**
   * Runs the test encode of every withdrawn hardware encoder and offers again each one that passes,
   * with the encode features whose own test encodes it passes now: a feature that it listed before
   * its withdrawal is not offered again on the strength of the 8-bit test encode alone. The GPU
   * reshape of Dolby Vision likewise runs again only once its own test encode passes again. Returns
   * whether the offered encoders changed.
   */
  public boolean recheckWithdrawnEncoders() {
    Map<String, Long> withdrawn;
    synchronized (this) {
      withdrawn = Map.copyOf(withdrawnHardwareEncoders);
    }

    var passed =
        withdrawn.entrySet().stream().filter(entry -> canEncodeCpuFrames(entry.getKey())).toList();
    var rechecked =
        runFeatureTestEncodes(
            passed.stream()
                .map(Map.Entry::getKey)
                .flatMap(TranscodeCapabilityService::hardwareBackendsOf)
                .toList());
    synchronized (this) {
      var offeredAgain =
          passed.stream()
              .filter(entry -> withdrawnHardwareEncoders.remove(entry.getKey(), entry.getValue()))
              .map(Map.Entry::getKey)
              .toList();
      if (offeredAgain.isEmpty()) {
        return false;
      }

      var tested = new HashMap<>(testedEncodes.get());
      offeredAgain.forEach(
          encoder -> tested.put(encoder, rechecked.getOrDefault(encoder, TestedEncodes.NONE)));
      testedEncodes.set(Collections.unmodifiableMap(tested));
      resolveOfferedEncoders();
      return true;
    }
  }

  private static Stream<EncoderBackend> hardwareBackendsOf(String encoder) {
    return Arrays.stream(CodecFamily.values())
        .filter(family -> family.isHardwareEncoderOfThisFamily(encoder))
        .map(family -> hardwareBackend(family, encoder));
  }

  private void resolveOfferedEncoders() {
    var offered = new HashSet<>(detectedHardwareEncoders);
    offered.removeAll(withdrawnHardwareEncoders.keySet());
    encoders.set(resolveEncoders(offered, softwareEncoderFamilies));
    log.info("Offered encoder backends: {}", encoders.get().values());
  }

  private Map<CodecFamily, WorkerVerifiedEncoder> resolveEncoders(
      Set<String> hardwareEncoders, Set<CodecFamily> softwareEncoderFamilies) {
    var resolved = new EnumMap<CodecFamily, WorkerVerifiedEncoder>(CodecFamily.class);
    for (var family : CodecFamily.values()) {
      usableEncoders(family, hardwareEncoders, softwareEncoderFamilies)
          .min(EncoderPreference.ORDER)
          .ifPresent(encoder -> resolved.put(family, encoder));
    }

    return Collections.unmodifiableMap(resolved);
  }

  private Stream<WorkerVerifiedEncoder> usableEncoders(
      CodecFamily family, Set<String> hardwareEncoders, Set<CodecFamily> softwareEncoderFamilies) {
    return usableBackends(family, hardwareEncoders, softwareEncoderFamilies)
        .map(this::workerVerified);
  }

  private static Stream<EncoderBackend> usableBackends(
      CodecFamily family, Set<String> hardwareEncoders, Set<CodecFamily> softwareEncoderFamilies) {
    var hardware =
        hardwareEncoders.stream()
            .filter(family::isHardwareEncoderOfThisFamily)
            // The producer fails an attempt whose output differs from the job's codec profile,
            // tier and level, so a hardware encoder runs only once the command forces them on it.
            .filter(FfmpegCommandBuilder::forcesCodecProfile)
            .map(encoder -> hardwareBackend(family, encoder));
    var software =
        Stream.of(family)
            .filter(softwareEncoderFamilies::contains)
            .map(TranscodeCapabilityService::softwareBackend);
    return Stream.concat(hardware, software);
  }

  private static EncoderBackend hardwareBackend(CodecFamily family, String encoder) {
    return EncoderBackend.builder().codecFamily(family).encoder(encoder).hardware(true).build();
  }

  private static EncoderBackend softwareBackend(CodecFamily family) {
    return EncoderBackend.builder()
        .codecFamily(family)
        .encoder(family.softwareEncoder())
        .hardware(false)
        .build();
  }

  private WorkerVerifiedEncoder workerVerified(EncoderBackend backend) {
    return WorkerVerifiedEncoder.builder()
        .backend(backend)
        .keyframeVerified(FfmpegCommandBuilder.isKeyframeVerified(backend.encoder()))
        .encodeFeatures(
            testedEncodes.get().getOrDefault(backend.encoder(), TestedEncodes.NONE).features())
        .build();
  }

  private CapabilityProbeResult checkFfmpegVersion() {
    try {
      var process = processFactory.start(ffmpegReadingExitStatusOnly("-version"));
      var exitCode = process.waitFor();
      return exitCode == 0
          ? CapabilityProbeResult.success()
          : CapabilityProbeResult.failure("FFmpeg version probe failed");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.debug("FFmpeg version check interrupted", e);
      return CapabilityProbeResult.failure("FFmpeg version probe interrupted");
    } catch (IOException e) {
      log.debug("FFmpeg executable not found", e);
      return CapabilityProbeResult.failure("FFmpeg not found");
    } catch (Exception e) {
      log.debug("FFmpeg version check failed", e);
      return CapabilityProbeResult.failure("FFmpeg version probe failed");
    }
  }

  private CapabilityProbeResult probeRequiredMp4MuxerOptions() {
    try {
      var process =
          processFactory.start(ffmpegReadingStandardOutput("-hide_banner", "-h", "muxer=mp4"));
      var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      if (process.waitFor() != 0) {
        return CapabilityProbeResult.failure("FFmpeg mp4 muxer capability probe failed");
      }

      var missingOptions =
          REQUIRED_MP4_MUXER_OPTIONS.stream().filter(option -> !output.contains(option)).toList();
      if (!missingOptions.isEmpty()) {
        return CapabilityProbeResult.failure(
            "Missing mp4 muxer options: " + String.join(", ", missingOptions));
      }

      return CapabilityProbeResult.success();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.debug("FFmpeg mp4 muxer capability check interrupted", e);
      return CapabilityProbeResult.failure("FFmpeg mp4 muxer capability probe interrupted");
    } catch (Exception e) {
      log.debug("FFmpeg mp4 muxer capability check failed", e);
      return CapabilityProbeResult.failure("FFmpeg mp4 muxer capability probe failed");
    }
  }

  private record CapabilityProbeResult(boolean successful, String unavailableReason) {

    private static CapabilityProbeResult success() {
      return new CapabilityProbeResult(true, "");
    }

    private static CapabilityProbeResult failure(String reason) {
      return new CapabilityProbeResult(false, reason);
    }
  }

  private Set<String> detectHardwareEncoders() {
    try {
      var process = processFactory.start(ffmpegReadingStandardOutput("-encoders"));
      var hardwareEncoders = new HashSet<String>();

      try (var reader =
          new BufferedReader(
              new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
        String line;
        while ((line = reader.readLine()) != null) {
          var matcher = HW_ENCODER_PATTERN.matcher(line);
          if (matcher.find()) {
            hardwareEncoders.add(matcher.group(1));
          }
        }
      }

      process.waitFor();
      var usableEncoders =
          hardwareEncoders.stream()
              .filter(this::canEncodeCpuFrames)
              .collect(Collectors.toUnmodifiableSet());
      if (Thread.currentThread().isInterrupted()) {
        log.debug("Hardware encoder detection interrupted");
        return Set.of();
      }

      return usableEncoders;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.debug("Hardware encoder detection interrupted", e);
      return Set.of();
    } catch (Exception e) {
      log.debug("Hardware encoder detection failed", e);
      return Set.of();
    }
  }

  // The codec families whose software encoder passes the same test encode as a hardware encoder.
  private Set<CodecFamily> detectSoftwareEncoders() {
    var families =
        Arrays.stream(CodecFamily.values())
            .filter(family -> canEncodeCpuFrames(family.softwareEncoder()))
            .collect(Collectors.toCollection(() -> EnumSet.noneOf(CodecFamily.class)));
    if (Thread.currentThread().isInterrupted()) {
      log.debug("Software encoder detection interrupted");
      return Set.of();
    }

    return families;
  }

  // Once the thread is interrupted, a test encode fails without starting FFmpeg, so an interrupted
  // detection starts no further test encode. The caller reads the restored interrupt flag.
  private boolean canEncodeCpuFrames(String encoder) {
    if (Thread.currentThread().isInterrupted()) {
      return false;
    }

    try {
      // Match the command builder's CPU scaling path and the B-frame and lookahead options every
      // encode passes: an encoder opens only if the GPU supports them, and compiled encoders may
      // need unavailable devices.
      var arguments =
          new ArrayList<>(
              List.of(
                  "-nostdin",
                  "-v",
                  "quiet",
                  "-f",
                  "lavfi",
                  "-i",
                  "color=size=320x240:rate=30",
                  "-vf",
                  "scale=-2:240",
                  "-frames:v",
                  "1",
                  "-an",
                  "-c:v",
                  encoder));
      arguments.addAll(FfmpegCommandBuilder.frameTypeOptions(encoder));
      arguments.addAll(List.of("-f", "null", "-"));
      var process =
          processFactory.start(ffmpegReadingExitStatusOnly(arguments.toArray(String[]::new)));
      try {
        return process.waitFor(VALIDATION_DEADLINE_SECONDS, TimeUnit.SECONDS)
            && process.exitValue() == 0;
      } finally {
        terminateValidation(process);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.debug("Encoder validation interrupted for {}", encoder, e);
      return false;
    } catch (Exception e) {
      log.debug("Encoder validation failed for {}", encoder, e);
      return false;
    }
  }

  // Every usable encoder runs the feature test encodes that the command builder names for it,
  // which is none for H.264 and for a hardware encoder without recordings of its 10-bit output. A
  // software encoder runs them whether or not its family offers a hardware encoder, which a
  // failure during a stream can withdraw (ADR 0044).
  private Map<String, TestedEncodes> runFeatureTestEncodes(
      Set<String> hardwareEncoders, Set<CodecFamily> softwareFamilies) {
    return runFeatureTestEncodes(
        Arrays.stream(CodecFamily.values())
            .flatMap(family -> usableBackends(family, hardwareEncoders, softwareFamilies))
            .toList());
  }

  // The test encode results of each backend that the command builder names feature tests for.
  private Map<String, TestedEncodes> runFeatureTestEncodes(List<EncoderBackend> backends) {
    var testedBackends =
        backends.stream()
            .filter(
                backend -> !FfmpegCommandBuilder.testedEncodeFeatures(backend.encoder()).isEmpty())
            .toList();
    if (testedBackends.isEmpty()) {
      return Map.of();
    }

    try (var dolbyVisionFrame = SampleDolbyVisionFrame.extract()) {
      var run = new TestEncodeRun(dolbyVisionFrame.path(), VALIDATION_DEADLINE);
      var tested = new HashMap<String, TestedEncodes>();
      for (var backend : testedBackends) {
        tested.put(backend.encoder(), runFeatureTestEncodes(backend, run));
      }

      return Collections.unmodifiableMap(tested);
    } catch (IOException e) {
      log.warn("Encode feature detection could not extract its Dolby Vision test frame", e);
      return Map.of();
    }
  }

  private TestedEncodes runFeatureTestEncodes(EncoderBackend backend, TestEncodeRun run) {
    var features = detectEncodeFeatures(backend, run);
    var gpuDolbyVisionReshape = gpuDolbyVisionReshapeTest(backend, features, run);
    if (gpuDolbyVisionReshape == TestEncodeOutcome.UNFINISHED) {
      log.warn(
          "The GPU reshape test encode of {} did not finish: its jobs reshape Dolby Vision on the"
              + " CPU until the test runs again and passes",
          backend.encoder());
    }

    return new TestedEncodes(features, gpuDolbyVisionReshape);
  }

  // A job that the GPU filters cannot run reshapes on the CPU, so the GPU reshape is tested only
  // with an encoder that passed the CPU reshape's test encode.
  private TestEncodeOutcome gpuDolbyVisionReshapeTest(
      EncoderBackend backend, Set<EncodeFeature> features, TestEncodeRun run) {
    if (!features.contains(EncodeFeature.DOLBY_VISION_TO_PQ)
        || !FfmpegCommandBuilder.testsGpuDolbyVisionReshape(backend.encoder())) {
      return TestEncodeOutcome.UNTESTED;
    }

    return featureTest(
        backend.encoder(), EncodeFeatureCheck.ofGpuDolbyVisionReshape(backend.codecFamily()), run);
  }

  private Set<EncodeFeature> detectEncodeFeatures(EncoderBackend backend, TestEncodeRun run) {
    return FfmpegCommandBuilder.testedEncodeFeatures(backend.encoder()).stream()
        .sorted()
        .filter(
            feature ->
                featureTest(
                        backend.encoder(),
                        EncodeFeatureCheck.of(feature, backend.codecFamily()),
                        run)
                    == TestEncodeOutcome.PASSED)
        .collect(Collectors.toUnmodifiableSet());
  }

  // What an encoder's own test encodes showed: the outputs beyond 8-bit 4:2:0 SDR that it writes,
  // and how its test encode of the Dolby Vision reshape from frames that the GPU decoded, scaled
  // and reshaped ended.
  private record TestedEncodes(
      Set<EncodeFeature> features, TestEncodeOutcome gpuDolbyVisionReshape) {

    private static final TestedEncodes NONE =
        new TestedEncodes(Set.of(), TestEncodeOutcome.UNTESTED);
  }

  // A test encode is UNFINISHED when it still ran at its deadline or an interrupt ended the wait
  // for it. Only the GPU reshape test encode runs again when it ends so: FFmpeg carries its CUDA
  // filters as PTX, so the first one in a container waits while the NVIDIA driver compiles them on
  // the CPU, which outlasts the deadline when the host's CPUs are busy enough. Any other feature
  // test encode that ends so leaves its feature out of the encoder's list, as a failed one does,
  // until the encoder's test encodes run again: at the next start, or when a withdrawn hardware
  // encoder's recheck passes.
  private enum TestEncodeOutcome {
    UNTESTED,
    PASSED,
    FAILED,
    UNFINISHED
  }

  // The Dolby Vision frame that feature test encodes read, and how long each one may run.
  private record TestEncodeRun(Path dolbyVisionFrame, Duration deadline) {}

  private TestEncodeOutcome featureTest(
      String encoder, EncodeFeatureCheck check, TestEncodeRun run) {
    var test =
        new FfmpegRun<Boolean>(
            "Encode feature test for " + encoder,
            check.arguments(encoder, run.dolbyVisionFrame()),
            check::passes);
    return outcomeOf(test, run.deadline());
  }

  // One run of FFmpeg: its name for the log, FFmpeg's arguments after its path, and what its
  // caller reads from its output. A test reads whether this FFmpeg does what a job's command asks.
  private record FfmpegRun<T>(String name, List<String> arguments, Function<byte[], T> reading) {}

  // What a run left: the reading of its output when it exited with success, and whether it was
  // still at work at its deadline or its wait was interrupted.
  private record RunResult<T>(Optional<T> reading, boolean unfinished) {

    private static <T> RunResult<T> ofAFailedRun() {
      return new RunResult<>(Optional.empty(), false);
    }

    private static <T> RunResult<T> ofAnUnfinishedRun() {
      return new RunResult<>(Optional.empty(), true);
    }
  }

  private TestEncodeOutcome outcomeOf(FfmpegRun<Boolean> test, Duration deadline) {
    var result = resultOf(test, deadline);
    if (result.unfinished()) {
      return TestEncodeOutcome.UNFINISHED;
    }

    if (result.reading().orElse(false)) {
      return TestEncodeOutcome.PASSED;
    }

    return TestEncodeOutcome.FAILED;
  }

  // Waits for the run within the deadline, and stops it on every path.
  private <T> RunResult<T> resultOf(FfmpegRun<T> run, Duration deadline) {
    if (Thread.currentThread().isInterrupted()) {
      return RunResult.ofAnUnfinishedRun();
    }

    try {
      var process =
          processFactory.start(ffmpegReadingStandardOutput(run.arguments().toArray(String[]::new)));
      var output = new CompletableFuture<byte[]>();
      Thread.ofVirtual().name("ffmpeg-test-output").start(() -> readFully(process, output));
      try {
        if (!process.waitFor(deadline.toMillis(), TimeUnit.MILLISECONDS)) {
          return RunResult.ofAnUnfinishedRun();
        }

        if (process.exitValue() != 0) {
          return RunResult.ofAFailedRun();
        }

        var written = output.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
        return new RunResult<>(Optional.of(run.reading().apply(written)), false);
      } finally {
        terminateValidation(process);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.debug("{} interrupted", run.name(), e);
      return RunResult.ofAnUnfinishedRun();
    } catch (Exception e) {
      log.debug("{} failed", run.name(), e);
      return RunResult.ofAFailedRun();
    }
  }

  // One command draws every format, so the formats differ only in their decoder. The burn-in
  // tests run only for an FFmpeg that decodes a format.
  private Set<ImageSubtitleFormat> detectBurnInSubtitleFormats() {
    if (Thread.currentThread().isInterrupted()) {
      return Set.of();
    }

    var decoders = listedSubtitleDecoders();
    var decoded =
        Arrays.stream(ImageSubtitleFormat.values())
            .filter(format -> decoders.contains(format.decoder()))
            .collect(Collectors.toUnmodifiableSet());
    if (decoded.isEmpty() || !passesEveryBurnInTest()) {
      return Set.of();
    }

    return decoded;
  }

  private boolean passesEveryBurnInTest() {
    return SubtitleBurnInCheck.ofEveryPicture().stream()
        .allMatch(
            check ->
                outcomeOf(
                        new FfmpegRun<Boolean>(
                            "Subtitle burn-in test", check.arguments(), check::passes),
                        VALIDATION_DEADLINE)
                    == TestEncodeOutcome.PASSED);
  }

  private Set<String> listedSubtitleDecoders() {
    var listing =
        new FfmpegRun<Set<String>>(
            "Subtitle decoder listing",
            List.of("-hide_banner", "-decoders"),
            TranscodeCapabilityService::subtitleDecodersIn);
    return resultOf(listing, VALIDATION_DEADLINE).reading().orElse(Set.of());
  }

  // The names in FFmpeg's decoder list whose flags start with S, for a subtitle decoder.
  private static Set<String> subtitleDecodersIn(byte[] listing) {
    return new String(listing, StandardCharsets.UTF_8)
        .lines()
        .map(SUBTITLE_DECODER_PATTERN::matcher)
        .filter(Matcher::find)
        .map(matcher -> matcher.group(1))
        .collect(Collectors.toUnmodifiableSet());
  }

  private static void readFully(Process process, CompletableFuture<byte[]> output) {
    try (var stream = process.getInputStream()) {
      output.complete(stream.readAllBytes());
    } catch (IOException e) {
      output.completeExceptionally(e);
    }
  }

  private void terminateValidation(Process process) throws InterruptedException {
    if (!process.isAlive()) {
      return;
    }

    process.destroyForcibly();
    if (!process.waitFor(1, TimeUnit.SECONDS)) {
      log.warn("Encoder validation did not exit after termination");
    }
  }

  private String detectAccelerator() {
    try {
      var process = processFactory.start(ffmpegReadingStandardOutput("-hwaccels"));
      var result = getStringBuilder(process);

      process.waitFor();
      return result.toString();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.debug("Accelerator detection interrupted", e);
      return "";
    } catch (Exception e) {
      log.debug("Accelerator detection failed", e);
      return "";
    }
  }

  private static @NonNull StringBuilder getStringBuilder(Process process) throws IOException {
    var result = new StringBuilder();

    try (var reader =
        new BufferedReader(
            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        var trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("Hardware")) {
          continue;
        }

        if (!result.isEmpty()) {
          result.append(",");
        }

        result.append(trimmed);
      }
    }

    return result;
  }

  // FFmpeg blocks on a write to a full pipe, so every stream the check does not read is discarded.
  private ProcessBuilder ffmpegReadingStandardOutput(String... arguments) {
    return ffmpeg(arguments).redirectError(Redirect.DISCARD);
  }

  private ProcessBuilder ffmpegReadingExitStatusOnly(String... arguments) {
    return ffmpeg(arguments).redirectOutput(Redirect.DISCARD).redirectError(Redirect.DISCARD);
  }

  private ProcessBuilder ffmpeg(String... arguments) {
    var command = new ArrayList<String>();
    command.add(ffmpegPath);
    command.addAll(Arrays.asList(arguments));
    return new ProcessBuilder(command);
  }

  @FunctionalInterface
  public interface ProcessFactory {
    Process start(ProcessBuilder command) throws IOException;
  }
}
