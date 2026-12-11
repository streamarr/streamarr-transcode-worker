package com.streamarr.transcode.worker;

import static build.buf.gen.streamarr.transcode.v1.AudioMode.AUDIO_MODE_TRANSCODE;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;

import build.buf.gen.streamarr.transcode.v1.AudioChannelLayout;
import build.buf.gen.streamarr.transcode.v1.TranscodeExecution;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.engine.AudioDecision;
import com.streamarr.transcode.engine.AudioMode;
import com.streamarr.transcode.engine.AudioRendition;
import com.streamarr.transcode.engine.AudioRenditions;
import com.streamarr.transcode.engine.EncoderPreset;
import com.streamarr.transcode.engine.ExactSegmentStarts;
import com.streamarr.transcode.engine.ImageSubtitleFormat;
import com.streamarr.transcode.engine.OutputFrameRate;
import com.streamarr.transcode.engine.SpeakerLayout;
import com.streamarr.transcode.engine.SubtitleDecision;
import com.streamarr.transcode.engine.SubtitleMode;
import com.streamarr.transcode.engine.TranscodeDecision;
import com.streamarr.transcode.engine.TranscodeMode;
import com.streamarr.transcode.engine.TranscodeRequest;
import java.math.BigInteger;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.function.Supplier;

// Domain and protobuf contracts intentionally share simple names.
final class WorkerVariantJobMapper {

  // ADR 0050 caps an AAC encode at 5.1.
  private static final int AAC_MAXIMUM_CHANNELS = 6;
  private static final Set<String> LOSSLESS_ENCODERS = Set.of("flac", "alac");
  private static final Set<Integer> OUTPUT_BIT_DEPTHS = Set.of(16, 24);
  private static final BigInteger NANOSECONDS_PER_SECOND = BigInteger.valueOf(1_000_000_000L);

  private final WorkerMediaSourceResolver sourceResolver;
  private final Supplier<Set<ImageSubtitleFormat>> burnedInFormats;

  /**
   * @param burnedInFormats the image subtitle formats that the worker advertises burn-in of, read
   *     for each job
   */
  WorkerVariantJobMapper(
      WorkerMediaSourceResolver sourceResolver,
      Supplier<Set<ImageSubtitleFormat>> burnedInFormats) {
    this.sourceResolver = sourceResolver;
    this.burnedInFormats = burnedInFormats;
  }

  /**
   * @throws InvalidJobSpecificationException when the job names no transcode, audio or subtitle
   *     mode, when its subtitle decision asks for burn-in, when it burns in a subtitle without
   *     encoding its video or one that names no stream, the video stream or a format that the
   *     worker does not advertise, when its video decision is missing, contradicts the rest of the
   *     job, or lacks a value that the worker forces or checks, or when it holds the last frame or
   *     pads its audio without encoding that stream or without a positive advertised end, or when
   *     its exact segment starts are not empty and do not hold one start for each media segment,
   *     from 0 and strictly increasing, or when its exact starts come without a positive time base
   *     or a time base without exact starts, or when its advertised end does not lie after the last
   *     listed segment's start, or when it encodes video from a later segment without a keyframe
   *     search time, or carries a keyframe search time on any other attempt, or when it names audio
   *     renditions and names none, names a stream index past a signed 32-bit value, names no
   *     default track or one that is no rendition, names a rendition that neither copies nor
   *     encodes its stream, or names an audio encode in its mode when no rendition encodes or none
   *     when one does
   */
  TranscodeRequest map(VariantJob job) {
    return map(job, new ChosenAudio.NotRead());
  }

  /**
   * Maps the job with what the worker read of the audio that it encodes, which a job that names an
   * output layout for its audio or for an audio rendition needs.
   *
   * @throws InvalidJobSpecificationException as {@link #map(VariantJob)} does
   */
  TranscodeRequest map(VariantJob job, ChosenAudio chosenAudio) {
    var variant = job.getVariant();
    var execution = job.getExecution();
    return TranscodeRequest.builder()
        .sessionId(fromProto(job.getStreamSessionId()))
        .attemptId(fromProto(job.getJobAttemptId()))
        .sourcePath(sourceResolver.resolve(job.getSource()))
        .targetSegmentDuration(execution.getTargetSegmentDurationSeconds())
        .outputFrameRate(outputFrameRate(job))
        .transcodeDecision(decision(job.getDecision(), chosenAudio))
        .encoderPreset(encoderPresetOf(variant.getEncoderPreset()).orElse(null))
        .width(variant.getWidth())
        .height(variant.getHeight())
        .bitrate(variant.getBitrateBitsPerSecond())
        .variantLabel(variant.getVariantLabel())
        // The start sequence number decides the seek of a job without a sub-second seek position,
        // so seek_position_seconds, which the server sets to that segment's boundary, is not read.
        .startSequenceNumber(execution.getStartSequenceNumber())
        .mediaSegmentCount(execution.getMediaSegmentCount())
        .exactSegmentStarts(exactSegmentStarts(execution))
        .seekPosition(seekPosition(execution))
        .readFromLastKeyframePresentingAtOrBefore(keyframeSearchTime(job))
        .videoEnd(videoEnd(execution))
        .sourceAudio(chosenAudio.variantAudio())
        .advertisedEnd(advertisedEnd(job))
        .build();
  }

  private static boolean carriesExactSegmentStarts(TranscodeExecution execution) {
    return execution.getSegmentStartTicksCount() > 0 || execution.hasSegmentStartTimeBase();
  }

  // The contract's ticks are uint64, which Java reads as long; a tick count past a signed 64-bit
  // value reads as negative, and the worker refuses it rather than compare it as unsigned.
  private static Optional<ExactSegmentStarts> exactSegmentStarts(TranscodeExecution execution) {
    if (!carriesExactSegmentStarts(execution)) {
      return Optional.empty();
    }

    var ticks = execution.getSegmentStartTicksList();
    if (ticks.isEmpty() || !execution.hasSegmentStartTimeBase()) {
      throw new InvalidJobSpecificationException(
          "The exact segment starts and their time base come together, got "
              + ticks.size()
              + " starts and "
              + (execution.hasSegmentStartTimeBase() ? "a" : "no")
              + " time base");
    }

    if (ticks.stream().anyMatch(tick -> tick < 0)) {
      throw new InvalidJobSpecificationException(
          "The exact segment starts hold a tick count past a signed 64-bit value");
    }

    requireSegmentList(ticks, execution.getMediaSegmentCount());
    var timeBase = execution.getSegmentStartTimeBase();
    if (timeBase.getNumerator() == 0 || timeBase.getDenominator() == 0) {
      throw new InvalidJobSpecificationException(
          "The exact segment starts' time base needs a positive numerator and denominator, got "
              + Integer.toUnsignedString(timeBase.getNumerator())
              + "/"
              + Integer.toUnsignedString(timeBase.getDenominator()));
    }

    return Optional.of(
        new ExactSegmentStarts(
            ticks,
            Integer.toUnsignedLong(timeBase.getNumerator()),
            Integer.toUnsignedLong(timeBase.getDenominator())));
  }

  // A non-empty segment list holds one start for each media segment, from 0 and strictly
  // increasing.
  private static void requireSegmentList(List<Long> starts, int mediaSegmentCount) {
    if (starts.isEmpty()) {
      return;
    }

    if (starts.size() != mediaSegmentCount) {
      throw new InvalidJobSpecificationException(
          "The segment list holds "
              + starts.size()
              + " starts for "
              + mediaSegmentCount
              + " media segments");
    }

    if (starts.getFirst() != 0) {
      throw new InvalidJobSpecificationException(
          "The segment list starts at tick " + starts.getFirst() + " instead of 0");
    }

    for (var index = 1; index < starts.size(); index++) {
      requireLaterStart(starts, index);
    }
  }

  private static void requireLaterStart(List<Long> starts, int index) {
    if (starts.get(index) <= starts.get(index - 1)) {
      throw new InvalidJobSpecificationException(
          "Segment "
              + index
              + " starts at tick "
              + starts.get(index)
              + ", not after segment "
              + (index - 1)
              + "'s tick "
              + starts.get(index - 1));
    }
  }

  // The worker reads the advertised end from every job that carries it, a copy's included: the
  // last listed segment's audio ends there (ADR 0037, media end). A job that holds the last frame
  // or pads its audio requires it.
  private static Optional<Duration> advertisedEnd(VariantJob job) {
    var execution = job.getExecution();
    if (!execution.hasAdvertisedEnd()) {
      requireNoEarlyEndInstruction(job);
      return Optional.empty();
    }

    var end = execution.getAdvertisedEnd();
    var advertisedEnd = Duration.ofSeconds(end.getSeconds(), end.getNanos());
    if (!advertisedEnd.isPositive()) {
      throw new InvalidJobSpecificationException(
          "The advertised end must be positive, got: " + advertisedEnd);
    }

    requireAfterTheLastListedStart(advertisedEnd, execution);
    return Optional.of(advertisedEnd);
  }

  private static void requireNoEarlyEndInstruction(VariantJob job) {
    var decision = job.getDecision();
    var padsARendition =
        decision.getAudioRenditions().getRenditionsByStreamIndexMap().values().stream()
            .anyMatch(rendition -> rendition.getDecision().getPadWithSilenceToAdvertisedEnd());
    if (!decision.getVideo().getHoldLastFrameToAdvertisedEnd()
        && !decision.getAudio().getPadWithSilenceToAdvertisedEnd()
        && !padsARendition) {
      return;
    }

    throw new InvalidJobSpecificationException(
        "A job that holds the last frame or pads its audio requires the advertised end");
  }

  // The last listed segment's audio ends at the advertised end, which must follow its start. The
  // mapping has checked the list's shape before it reads the advertised end.
  private static void requireAfterTheLastListedStart(
      Duration advertisedEnd, TranscodeExecution execution) {
    var lastStart = lastListedStart(execution);
    if (lastStart.isEmpty() || lastStart.get().endsBefore(advertisedEnd)) {
      return;
    }

    throw new InvalidJobSpecificationException(
        "The advertised end "
            + advertisedEnd
            + " does not lie after the last listed segment's start at "
            + lastStart.get());
  }

  private static Optional<ListedStart> lastListedStart(TranscodeExecution execution) {
    var ticks = execution.getSegmentStartTicksList();
    if (ticks.isEmpty()) {
      return Optional.empty();
    }

    var timeBase = execution.getSegmentStartTimeBase();
    return Optional.of(
        new ListedStart(
            ticks.getLast(),
            Integer.toUnsignedLong(timeBase.getNumerator()),
            Integer.toUnsignedLong(timeBase.getDenominator())));
  }

  // A listed start of ticks that each last numerator / denominator seconds.
  private record ListedStart(long ticks, long numerator, long denominator) {

    // Compares by cross-multiplication in nanoseconds, so that neither time is rounded.
    boolean endsBefore(Duration end) {
      var endNanoseconds =
          BigInteger.valueOf(end.getSeconds())
              .multiply(NANOSECONDS_PER_SECOND)
              .add(BigInteger.valueOf(end.getNano()));
      var start =
          BigInteger.valueOf(ticks)
              .multiply(BigInteger.valueOf(numerator))
              .multiply(NANOSECONDS_PER_SECOND);
      return start.compareTo(endNanoseconds.multiply(BigInteger.valueOf(denominator))) < 0;
    }

    @Override
    public String toString() {
      return ticks + " x " + numerator + "/" + denominator + " s";
    }
  }

  private static Optional<OutputFrameRate> outputFrameRate(VariantJob job) {
    if (!encodesVideo(job)) {
      return Optional.empty();
    }

    var rate = job.getExecution().getOutputFrameRate();
    return Optional.of(
        new OutputFrameRate(
            Integer.toUnsignedLong(rate.getNumerator()),
            Integer.toUnsignedLong(rate.getDenominator())));
  }

  private static Optional<Duration> seekPosition(TranscodeExecution execution) {
    if (!execution.hasSeekPosition()) {
      return Optional.empty();
    }

    var position = execution.getSeekPosition();
    return Optional.of(Duration.ofSeconds(position.getSeconds(), position.getNanos()));
  }

  // ADR 0037 (seek): an attempt that encodes video from a later segment reads from the last
  // keyframe that presents at or before the search time and whose read shows a picture by then. A
  // stored keyframe seek position beside the search time is where the worker checks that read
  // first.
  private static Optional<Duration> keyframeSearchTime(VariantJob job) {
    var execution = job.getExecution();
    var encodesFromALaterSegment = encodesVideo(job) && execution.getStartSequenceNumber() > 0;
    var searches = execution.hasReadFromLastKeyframePresentingAtOrBefore();
    if (encodesFromALaterSegment && !searches) {
      throw new InvalidJobSpecificationException(
          "An attempt that encodes video from a later segment carries a keyframe search time");
    }

    if (!searches) {
      return Optional.empty();
    }

    if (!encodesFromALaterSegment) {
      throw new InvalidJobSpecificationException(
          "Only an attempt that encodes video from a later segment carries a keyframe search time");
    }

    var time = execution.getReadFromLastKeyframePresentingAtOrBefore();
    var searchTime = Duration.ofSeconds(time.getSeconds(), time.getNanos());
    if (searchTime.isNegative()) {
      throw new InvalidJobSpecificationException(
          "The keyframe search time must not be negative, got: " + searchTime);
    }

    return Optional.of(searchTime);
  }

  // ADR 0037 (seek): where the chosen video stream ends, by a keyframe packet scan. A first picture
  // check stops reading there. Without it, the video's end is unknown.
  private static Optional<Duration> videoEnd(TranscodeExecution execution) {
    if (!execution.hasVideoEnd()) {
      return Optional.empty();
    }

    var end = execution.getVideoEnd();
    var videoEnd = Duration.ofSeconds(end.getSeconds(), end.getNanos());
    if (videoEnd.isNegative()) {
      throw new InvalidJobSpecificationException(
          "The video's end must not be negative, got: " + videoEnd);
    }

    return Optional.of(videoEnd);
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private TranscodeDecision decision(
      build.buf.gen.streamarr.transcode.v1.TranscodeDecision decision, ChosenAudio chosenAudio) {
    var mode = mode(decision.getMode());
    return TranscodeDecision.builder()
        .transcodeMode(mode)
        .videoCodecFamily(codecFamily(decision))
        .videoDecision(
            VideoDecisions.of(
                decision, mode, BurnedInSubtitles.of(decision, burnedInFormats.get())))
        .audioDecision(variantAudio(decision))
        .audioRenditions(renditions(decision, chosenAudio))
        .subtitleDecision(subtitle(decision))
        .build();
  }

  // The variant's own segments carry no audio when the job names audio renditions.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static AudioDecision variantAudio(
      build.buf.gen.streamarr.transcode.v1.TranscodeDecision decision) {
    if (decision.hasAudioRenditions()) {
      return AudioDecision.builder().mode(AudioMode.NONE).build();
    }

    return audio(decision.getAudio());
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static Optional<AudioRenditions> renditions(
      build.buf.gen.streamarr.transcode.v1.TranscodeDecision decision, ChosenAudio chosenAudio) {
    if (!decision.hasAudioRenditions()) {
      return Optional.empty();
    }

    var renditions =
        AudioRenditions.builder()
            .defaultTrackStreamIndex(decision.getAudioRenditions().getDefaultTrackStreamIndex());
    renditionDecisions(decision)
        .forEach(
            (streamIndex, rendition) ->
                renditions.rendition(
                    AudioRendition.builder()
                        .streamIndex(streamIndex)
                        .decision(rendition)
                        .sourceAudio(chosenAudio.renditionAudio(streamIndex))
                        .firstSample(chosenAudio.renditionFirstSample(streamIndex))
                        .build()));
    return Optional.of(renditions.build());
  }

  // The contract's rules for a job that names audio renditions (streamarr/streamarr-server#503).
  // A rendition's stream is its key: the stream index of its decision is not read. The contract's
  // stream indexes are uint32, which Java reads as int; an index past a signed 32-bit value reads
  // as negative, and the worker refuses it rather than name a stream that FFmpeg cannot.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static SortedMap<Integer, AudioDecision> renditionDecisions(
      build.buf.gen.streamarr.transcode.v1.TranscodeDecision decision) {
    var named = decision.getAudioRenditions();
    var byStreamIndex = named.getRenditionsByStreamIndexMap();
    if (byStreamIndex.isEmpty()) {
      throw new InvalidJobSpecificationException(
          "A job that names audio renditions names at least one");
    }

    if (byStreamIndex.keySet().stream().anyMatch(streamIndex -> streamIndex < 0)) {
      throw new InvalidJobSpecificationException(
          "An audio rendition names a stream index past a signed 32-bit value");
    }

    if (!named.hasDefaultTrackStreamIndex()
        || !byStreamIndex.containsKey(named.getDefaultTrackStreamIndex())) {
      throw new InvalidJobSpecificationException(
          "The default track of a job that names audio renditions is one of its renditions");
    }

    var decisions = new TreeMap<Integer, AudioDecision>();
    byStreamIndex.forEach(
        (streamIndex, rendition) ->
            decisions.put(streamIndex, renditionDecision(streamIndex, rendition)));
    requireAnAudioEncodeInTheModeExactlyWhenARenditionEncodes(decision, decisions);
    return decisions;
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static AudioDecision renditionDecision(
      int streamIndex, build.buf.gen.streamarr.transcode.v1.AudioRendition rendition) {
    var decision = audio(rendition.getDecision());
    if (decision.mode() == AudioMode.NONE) {
      throw new InvalidJobSpecificationException(
          "Audio rendition " + streamIndex + " neither copies nor encodes its stream");
    }

    return decision;
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static void requireAnAudioEncodeInTheModeExactlyWhenARenditionEncodes(
      build.buf.gen.streamarr.transcode.v1.TranscodeDecision decision,
      SortedMap<Integer, AudioDecision> renditions) {
    var namesAnAudioEncode =
        switch (decision.getMode()) {
          case TRANSCODE_MODE_AUDIO_TRANSCODE, TRANSCODE_MODE_FULL_TRANSCODE -> true;
          case TRANSCODE_MODE_REMUX,
              TRANSCODE_MODE_VIDEO_TRANSCODE,
              TRANSCODE_MODE_UNSPECIFIED,
              UNRECOGNIZED ->
              false;
        };
    var encodesARendition =
        renditions.values().stream().anyMatch(rendition -> rendition.mode() == AudioMode.TRANSCODE);
    if (namesAnAudioEncode == encodesARendition) {
      return;
    }

    throw new InvalidJobSpecificationException(
        "A job that names audio renditions names an audio encode in its mode exactly when a"
            + " rendition encodes, and its mode is "
            + decision.getMode());
  }

  // The video decision's codec family replaces the string; while the server sends both, they agree.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static String codecFamily(
      build.buf.gen.streamarr.transcode.v1.TranscodeDecision decision) {
    var legacy = decision.getVideoCodecFamily();
    var named = VideoDecisions.codecFamilyName(decision.getVideo().getCodecFamily());
    if (named.isEmpty()) {
      return legacy;
    }

    if (!legacy.isEmpty() && !legacy.equals(named.orElseThrow())) {
      throw new InvalidJobSpecificationException(
          "The video decision names codec family "
              + named.orElseThrow()
              + " but the job names "
              + legacy);
    }

    return named.orElseThrow();
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static AudioDecision audio(build.buf.gen.streamarr.transcode.v1.AudioDecision audio) {
    var mode = audioMode(audio.getMode());
    var pads = audio.getPadWithSilenceToAdvertisedEnd();
    if (pads && mode != AudioMode.TRANSCODE) {
      throw new InvalidJobSpecificationException(
          "Only an audio encode pads with silence, and the job's audio mode is " + mode);
    }

    return AudioDecision.builder()
        .mode(mode)
        .codec(audio.hasCodec() ? audio.getCodec() : null)
        .channels(audio.getChannels())
        .bitrate(audio.getBitrateBitsPerSecond())
        .streamIndex(
            audio.hasStreamIndex() ? OptionalInt.of(audio.getStreamIndex()) : OptionalInt.empty())
        .channelLayout(channelLayout(audio))
        .outputSampleRate(outputSampleRate(audio))
        .outputBitDepth(outputBitDepth(audio))
        .padsWithSilenceToAdvertisedEnd(pads)
        .build();
  }

  // The contract sets an output rate only on an encode that names its layout, and never 0 Hz.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static OptionalInt outputSampleRate(
      build.buf.gen.streamarr.transcode.v1.AudioDecision audio) {
    if (!audio.hasOutputSampleRateHz()) {
      return OptionalInt.empty();
    }

    if (!namesLayout(audio) || audio.getOutputSampleRateHz() == 0) {
      throw new InvalidJobSpecificationException(
          "Only an audio encode that names its layout names a sample rate, and never 0 Hz");
    }

    return OptionalInt.of(audio.getOutputSampleRateHz());
  }

  // The contract sets an output depth of 16 or 24 bits only on a FLAC or ALAC encode that names its
  // layout.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static OptionalInt outputBitDepth(
      build.buf.gen.streamarr.transcode.v1.AudioDecision audio) {
    if (!audio.hasOutputBitDepth()) {
      return OptionalInt.empty();
    }

    if (!namesLayout(audio)
        || !LOSSLESS_ENCODERS.contains(audio.getCodec())
        || !OUTPUT_BIT_DEPTHS.contains(audio.getOutputBitDepth())) {
      throw new InvalidJobSpecificationException(
          "Only a FLAC or ALAC encode that names its layout names a bit depth, of 16 or 24 bits");
    }

    return OptionalInt.of(audio.getOutputBitDepth());
  }

  /**
   * Whether the job carries a keyframe search time, so that the engine searches the source for the
   * keyframe that the attempt reads from before it starts (ADR 0037, seek).
   */
  static boolean searchesForItsKeyframe(VariantJob job) {
    return job.getExecution().hasReadFromLastKeyframePresentingAtOrBefore();
  }

  /** Whether the job encodes its audio, or an audio rendition, in a layout that it names. */
  static boolean namesAudioLayout(VariantJob job) {
    var decision = job.getDecision();
    return namesLayout(decision.getAudio())
        || decision.getAudioRenditions().getRenditionsByStreamIndexMap().values().stream()
            .anyMatch(rendition -> namesLayout(rendition.getDecision()));
  }

  /**
   * Whether the worker reads the job's audio from the source before FFmpeg starts: the facts of a
   * stream that the job encodes in a layout that it names, and the first sample of each rendition's
   * track.
   */
  static boolean readsItsAudio(VariantJob job) {
    return namesAudioLayout(job) || job.getDecision().hasAudioRenditions();
  }

  /** Whether the job names the source stream of the audio that it copies or encodes. */
  static boolean namesItsAudioStreams(VariantJob job) {
    var decision = job.getDecision();
    return decision.hasAudioRenditions() || decision.getAudio().hasStreamIndex();
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static boolean namesLayout(build.buf.gen.streamarr.transcode.v1.AudioDecision audio) {
    return audio.getMode() == AUDIO_MODE_TRANSCODE
        && audio.getChannelLayout() != AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_UNSPECIFIED;
  }

  /** FFmpeg's specifier of the source stream that the job copies or encodes as its audio. */
  static String audioStreamSpecifierOf(VariantJob job) {
    return audio(job.getDecision().getAudio()).sourceStreamSpecifier();
  }

  /**
   * The layout that the job names for its audio.
   *
   * @throws InvalidJobSpecificationException when the contract refuses the job's audio decision
   */
  static Optional<SpeakerLayout> audioLayoutOf(VariantJob job) {
    return audio(job.getDecision().getAudio()).channelLayout();
  }

  /**
   * The layout that each audio rendition of the job names for its encode, by the rendition's source
   * stream index in ascending order; empty when no rendition names a layout.
   *
   * @throws InvalidJobSpecificationException when the contract refuses the job's audio renditions
   */
  static SortedMap<Integer, SpeakerLayout> renditionLayoutsOf(VariantJob job) {
    var layouts = new TreeMap<Integer, SpeakerLayout>();
    renditionDecisions(job.getDecision())
        .forEach(
            (streamIndex, rendition) ->
                rendition.channelLayout().ifPresent(layout -> layouts.put(streamIndex, layout)));
    return layouts;
  }

  /**
   * The source stream index of each audio rendition that the job encodes to FLAC, in ascending
   * order. The track's sample rate sets the length of such an encode's frames, so the encode needs
   * that rate.
   *
   * @throws InvalidJobSpecificationException when the contract refuses the job's audio renditions
   */
  static SortedSet<Integer> flacRenditionsOf(VariantJob job) {
    return renditionStreamsWhere(job, WorkerVariantJobMapper::encodesFlac);
  }

  private static boolean encodesFlac(AudioDecision rendition) {
    return rendition.mode() == AudioMode.TRANSCODE && "flac".equals(rendition.codec());
  }

  /**
   * The source stream index of each audio rendition that the job encodes, in ascending order, when
   * the job holds the last frame to the advertised end; empty for any other job. The encode that
   * holds the last frame names each such stream as the input of a filter graph, which FFmpeg
   * refuses for a stream that is no audio stream.
   *
   * @throws InvalidJobSpecificationException when the contract refuses the job's audio renditions
   */
  static SortedSet<Integer> encodedRenditionStreamsOfAHold(VariantJob job) {
    if (!job.getDecision().getVideo().getHoldLastFrameToAdvertisedEnd()) {
      return new TreeSet<>();
    }

    return renditionStreamsWhere(job, rendition -> rendition.mode() == AudioMode.TRANSCODE);
  }

  /**
   * The source stream index of each audio rendition of the job, in ascending order.
   *
   * @throws InvalidJobSpecificationException when the contract refuses the job's audio renditions
   */
  static SortedSet<Integer> renditionStreamsOf(VariantJob job) {
    return new TreeSet<>(renditionDecisions(job.getDecision()).keySet());
  }

  /**
   * The source stream index of each audio rendition that the job copies, in ascending order.
   *
   * @throws InvalidJobSpecificationException when the contract refuses the job's audio renditions
   */
  static SortedSet<Integer> copiedRenditionStreamsOf(VariantJob job) {
    return renditionStreamsWhere(job, rendition -> rendition.mode() == AudioMode.COPY);
  }

  /**
   * Returns the source stream index of each Opus audio rendition that the job copies, in ascending
   * order.
   *
   * @throws InvalidJobSpecificationException when the contract refuses the job's audio renditions
   */
  static SortedSet<Integer> copiedOpusRenditionStreamsOf(VariantJob job) {
    return copiedRenditionStreamsOf(job, "opus");
  }

  /**
   * Returns the source stream index of each E-AC-3 audio rendition that the job copies, in
   * ascending order.
   *
   * @throws InvalidJobSpecificationException when the contract refuses the job's audio renditions
   */
  static SortedSet<Integer> copiedEac3RenditionStreamsOf(VariantJob job) {
    return copiedRenditionStreamsOf(job, "eac3");
  }

  private static SortedSet<Integer> copiedRenditionStreamsOf(VariantJob job, String codec) {
    return renditionStreamsWhere(
        job, rendition -> rendition.mode() == AudioMode.COPY && codec.equals(rendition.codec()));
  }

  private static SortedSet<Integer> renditionStreamsWhere(
      VariantJob job, Predicate<AudioDecision> condition) {
    var streams = new TreeSet<Integer>();
    renditionDecisions(job.getDecision())
        .forEach(
            (streamIndex, rendition) -> {
              if (condition.test(rendition)) {
                streams.add(streamIndex);
              }
            });
    return streams;
  }

  /**
   * The index of each source stream that the FFmpeg command of a job with audio renditions uses:
   * the video stream and every rendition's stream.
   *
   * @throws InvalidJobSpecificationException when the contract refuses the job's audio renditions
   */
  static Set<Integer> usedStreamsOf(VariantJob job) {
    var decision = job.getDecision();
    var streams = new TreeSet<>(renditionDecisions(decision).keySet());
    streams.add(decision.getVideo().getStreamIndex());
    return streams;
  }

  // The contract refuses a layout on a job that does not encode audio, a value that it does not
  // define, a channel count other than the layout's, and an AAC layout of more than 6 channels.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static Optional<SpeakerLayout> channelLayout(
      build.buf.gen.streamarr.transcode.v1.AudioDecision audio) {
    var value = audio.getChannelLayout();
    if (value == AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_UNSPECIFIED) {
      return Optional.empty();
    }

    if (audio.getMode() != AUDIO_MODE_TRANSCODE) {
      throw new InvalidJobSpecificationException("Only an audio encode names a channel layout");
    }

    var layout = SpeakerLayout.named(ffmpegName(value));
    if (layout.channelCount() != audio.getChannels()) {
      throw new InvalidJobSpecificationException(
          "Channel layout "
              + layout.name()
              + " has "
              + layout.channelCount()
              + " channels, but the job names "
              + audio.getChannels());
    }

    if ("aac".equals(audio.getCodec()) && layout.channelCount() > AAC_MAXIMUM_CHANNELS) {
      throw new InvalidJobSpecificationException(
          "AAC carries at most 6 channels, but the job names " + layout.name());
    }

    return Optional.of(layout);
  }

  private static String ffmpegName(AudioChannelLayout layout) {
    return switch (layout) {
      case AUDIO_CHANNEL_LAYOUT_MONO -> "mono";
      case AUDIO_CHANNEL_LAYOUT_STEREO -> "stereo";
      case AUDIO_CHANNEL_LAYOUT_TWO_POINT_ONE -> "2.1";
      case AUDIO_CHANNEL_LAYOUT_THREE_POINT_ZERO -> "3.0";
      case AUDIO_CHANNEL_LAYOUT_THREE_POINT_ZERO_BACK -> "3.0(back)";
      case AUDIO_CHANNEL_LAYOUT_FOUR_POINT_ZERO -> "4.0";
      case AUDIO_CHANNEL_LAYOUT_QUAD -> "quad";
      case AUDIO_CHANNEL_LAYOUT_QUAD_SIDE -> "quad(side)";
      case AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE -> "5.1";
      case AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE_SIDE -> "5.1(side)";
      case AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE -> "7.1";
      case AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ZERO -> "5.0";
      case AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ZERO_SIDE -> "5.0(side)";
      case AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE -> "6.1";
      case AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE_BACK -> "6.1(back)";
      case AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE_WIDE -> "7.1(wide)";
      case AUDIO_CHANNEL_LAYOUT_UNSPECIFIED, UNRECOGNIZED ->
          throw new InvalidJobSpecificationException("The job names an undefined channel layout");
    };
  }

  // A job that burns in a subtitle delivers no other one, and carries no subtitle decision. The
  // subtitle decision names no format, so the worker burns in nothing for it.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private SubtitleDecision subtitle(
      build.buf.gen.streamarr.transcode.v1.TranscodeDecision decision) {
    if (decision.hasBurnedInSubtitle()) {
      return new SubtitleDecision(
          SubtitleMode.EXCLUDE, Optional.empty(), OptionalInt.empty(), Optional.empty());
    }

    var subtitle = decision.getSubtitle();
    var mode = subtitleMode(subtitle.getMode());
    if (mode == SubtitleMode.BURN_IN) {
      throw new InvalidJobSpecificationException(
          "A job burns in the subtitle that its burned-in subtitle names, not one that its"
              + " subtitle decision names");
    }

    return new SubtitleDecision(
        mode,
        subtitle.hasCodec() ? Optional.of(subtitle.getCodec()) : Optional.empty(),
        subtitle.hasStreamIndex() ? OptionalInt.of(subtitle.getStreamIndex()) : OptionalInt.empty(),
        subtitle.hasLanguage() ? Optional.of(subtitle.getLanguage()) : Optional.empty());
  }

  // Whether the job encodes video, by the engine's rule; a job that names no mode encodes none.
  static boolean encodesVideo(VariantJob job) {
    return modeOf(job.getDecision().getMode()).map(TranscodeMode::encodesVideo).orElse(false);
  }

  // Whether the job copies the video, with or without an audio encode; a job that names no mode
  // copies none.
  static boolean copiesVideo(VariantJob job) {
    return modeOf(job.getDecision().getMode()).map(mode -> !mode.encodesVideo()).orElse(false);
  }

  static boolean hasEncoderPreset(VariantJob job) {
    return encoderPresetOf(job.getVariant().getEncoderPreset()).isPresent();
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static Optional<EncoderPreset> encoderPresetOf(
      build.buf.gen.streamarr.transcode.v1.EncoderPreset preset) {
    return switch (preset) {
      case ENCODER_PRESET_SUPERFAST -> Optional.of(EncoderPreset.SUPERFAST);
      case ENCODER_PRESET_VERYFAST -> Optional.of(EncoderPreset.VERYFAST);
      case ENCODER_PRESET_FASTER -> Optional.of(EncoderPreset.FASTER);
      case ENCODER_PRESET_FAST -> Optional.of(EncoderPreset.FAST);
      case ENCODER_PRESET_MEDIUM -> Optional.of(EncoderPreset.MEDIUM);
      case ENCODER_PRESET_SLOW -> Optional.of(EncoderPreset.SLOW);
      case ENCODER_PRESET_SLOWER -> Optional.of(EncoderPreset.SLOWER);
      case ENCODER_PRESET_VERYSLOW -> Optional.of(EncoderPreset.VERYSLOW);
      case ENCODER_PRESET_ULTRAFAST, ENCODER_PRESET_UNSPECIFIED, UNRECOGNIZED -> Optional.empty();
    };
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static TranscodeMode mode(build.buf.gen.streamarr.transcode.v1.TranscodeMode mode) {
    return modeOf(mode)
        .orElseThrow(() -> new InvalidJobSpecificationException("Transcode mode is required"));
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static Optional<TranscodeMode> modeOf(
      build.buf.gen.streamarr.transcode.v1.TranscodeMode mode) {
    return switch (mode) {
      case TRANSCODE_MODE_REMUX -> Optional.of(TranscodeMode.REMUX);
      case TRANSCODE_MODE_AUDIO_TRANSCODE -> Optional.of(TranscodeMode.AUDIO_TRANSCODE);
      case TRANSCODE_MODE_VIDEO_TRANSCODE -> Optional.of(TranscodeMode.VIDEO_TRANSCODE);
      case TRANSCODE_MODE_FULL_TRANSCODE -> Optional.of(TranscodeMode.FULL_TRANSCODE);
      case TRANSCODE_MODE_UNSPECIFIED, UNRECOGNIZED -> Optional.empty();
    };
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static AudioMode audioMode(build.buf.gen.streamarr.transcode.v1.AudioMode mode) {
    return switch (mode) {
      case AUDIO_MODE_COPY -> AudioMode.COPY;
      case AUDIO_MODE_TRANSCODE -> AudioMode.TRANSCODE;
      case AUDIO_MODE_NONE -> AudioMode.NONE;
      case AUDIO_MODE_UNSPECIFIED, UNRECOGNIZED ->
          throw new InvalidJobSpecificationException("Audio mode is required");
    };
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private SubtitleMode subtitleMode(build.buf.gen.streamarr.transcode.v1.SubtitleMode mode) {
    return switch (mode) {
      case SUBTITLE_MODE_EXCLUDE -> SubtitleMode.EXCLUDE;
      case SUBTITLE_MODE_BURN_IN -> SubtitleMode.BURN_IN;
      case SUBTITLE_MODE_SIDECAR -> SubtitleMode.SIDECAR;
      case SUBTITLE_MODE_HLS -> SubtitleMode.HLS;
      case SUBTITLE_MODE_EMBED -> SubtitleMode.EMBED;
      case SUBTITLE_MODE_UNSPECIFIED, UNRECOGNIZED ->
          throw new InvalidJobSpecificationException("Subtitle mode is required");
    };
  }
}
