package com.streamarr.transcode.probe;

import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;

import build.buf.gen.streamarr.transcode.v1.BitrateScanChunk;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptReport;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptResult;
import build.buf.gen.streamarr.transcode.v1.ProbeFailure;
import build.buf.gen.streamarr.transcode.v1.ProbeRequest;
import build.buf.gen.streamarr.transcode.v1.ProbeStreamInfo;
import com.streamarr.transcode.probe.KeyframeIndex.TimeBase;
import com.streamarr.transcode.probe.ProbeCommand.ProbeTool;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RequiredArgsConstructor
@Slf4j
public final class FfprobeExecutor {

  /** The only probe version that this worker answers. */
  public static final int PROBE_VERSION = 10;

  /** The packet measurement version of a bitrate scan (ADR 0054). */
  public static final int MEASUREMENT_VERSION = 2;

  /**
   * How far a read of a source goes to find each stream's parameters. The limits let ffprobe reach
   * streams whose first packet comes late, such as PGS subtitles.
   */
  static final List<String> STREAM_READ_LIMITS =
      List.of("-analyzeduration", "200M", "-probesize", "1G");

  /**
   * An option of the MPEG-TS demuxer alone. Without -scan_all_pmts 0, ffprobe reads an MPEG-TS
   * source to the stream read limits.
   */
  static final List<String> MPEG_TS_READ_LIMITS = List.of("-scan_all_pmts", "0");

  /** The read limits of ffprobe, which ignores an option that the source's demuxer lacks. */
  static final List<String> READ_LIMITS =
      Stream.concat(STREAM_READ_LIMITS.stream(), MPEG_TS_READ_LIMITS.stream()).toList();

  private static final List<String> QUIET_JSON_OUTPUT =
      List.of("-v", "quiet", "-print_format", "json");

  private static final String SHOW_STREAMS = "-show_streams";
  private static final String SELECT_STREAMS = "-select_streams";
  private static final String SHOW_ENTRIES = "-show_entries";
  private static final String READ_INTERVALS = "-read_intervals";
  private static final String TIMELINE =
      "format=format_name,start_time:stream=index,start_time,start_pts,time_base";
  private static final TimeBase MICROSECONDS = new TimeBase(1, 1_000_000);

  // The run decodes the stream's first packets beside reading the stream's facts.
  private static final List<String> FIRST_FRAMES =
      List.of(
          READ_INTERVALS,
          "%+#" + FirstAudioFrames.PACKETS_READ,
          SHOW_ENTRIES,
          "frame=pts,nb_samples");
  private static final List<String> FIRST_FRAMES_WITHIN_READ_LIMITS =
      Stream.concat(READ_LIMITS.stream(), FIRST_FRAMES.stream()).toList();

  // The run prints the stream's first packets beside the stream's facts.
  private static final List<String> FIRST_PACKETS =
      List.of(
          READ_INTERVALS,
          "%+#" + CopiedAudioStream.PACKETS_READ,
          SHOW_ENTRIES,
          "packet=data",
          "-show_data");

  private static final List<String> LOWEST_CPU_PRIORITY = List.of("nice", "-n", "19");

  // 30 s of fields at the 1000 fps limit of a usable rate, twice over.
  private static final int MAXIMUM_SCANNED_PACKETS = 120_000;

  private static final int AVERROR_INVALIDDATA = -1094995529;
  private static final int AVERROR_EOF = -541478725;

  // The object that ffprobe prints in place of its result when it fails.
  private static final String ERROR_FIELD = "error";

  // ffprobe's log level that prints only errors.
  private static final String ERRORS_ONLY = "error";

  @NonNull private final ObjectMapper objectMapper;
  @NonNull private final Function<ProbeCommand, Process> processFactory;

  public static FfprobeExecutor forBinaries(@NonNull Path ffprobe, @NonNull Path ffmpeg) {
    return new FfprobeExecutor(
        new ObjectMapper(),
        command ->
            start(
                switch (command.tool()) {
                  case FFPROBE -> ffprobe;
                  case FFMPEG -> ffmpeg;
                },
                command));
  }

  // A process needs no privilege to lower its own priority, so nice works in every container.
  private static Process start(Path binary, ProbeCommand probeCommand) {
    var command = new ArrayList<String>();
    if (probeCommand.cpuPriority() == ProbeCommand.CpuPriority.LOWEST) {
      command.addAll(LOWEST_CPU_PRIORITY);
    }

    command.add(binary.toString());
    command.addAll(probeCommand.arguments());
    // The packet scan and the bitrate scan read the diagnostics to find a source that stopped
    // being readable; every run drains them.
    try {
      return new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.PIPE).start();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to start " + binary, e);
    }
  }

  /**
   * Probes {@code source} as {@code request} asks.
   *
   * @throws CancellationException when the calling thread is interrupted, which leaves its
   *     interrupt flag set: a cancelled probe attempt has no probe report
   */
  public ProbeAttemptReport probe(Path source, ProbeRequest request) {
    var result =
        ProbeAttemptResult.newBuilder()
            .setProbeAttemptId(request.getProbeAttemptId())
            .setProbeVersion(request.getProbeVersion());
    if (request.getProbeVersion() != PROBE_VERSION) {
      return ProbeReports.resultOnly(
          result.setFailure(ProbeFailure.PROBE_FAILURE_UNSUPPORTED_VERSION).build());
    }

    if (Thread.currentThread().isInterrupted()) {
      throw cancelled(request);
    }

    var attempt = new Attempt(source, request, result);
    try {
      return atCpuPriorityOf(request).execute(attempt);
    } catch (InterruptedException | ClosedByInterruptException _) {
      // An interrupt closes a FileChannel that the keyframe step is reading.
      Thread.currentThread().interrupt();
      throw cancelled(request);
    } catch (Exception failure) {
      log.warn(
          "ffprobe attempt {} failed for source {}",
          fromProto(request.getProbeAttemptId()),
          source,
          failure);
      return ProbeReports.resultOnly(
          result.setFailure(ProbeFailure.PROBE_FAILURE_EXECUTION_FAILED).build());
    }
  }

  private static CancellationException cancelled(ProbeRequest request) {
    return new CancellationException(
        "Probe attempt " + fromProto(request.getProbeAttemptId()) + " was cancelled");
  }

  /**
   * The facts of the source stream that a job attempt encodes, which {@code streamSpecifier}
   * specifies as FFmpeg does, as one ffprobe run with FFmpeg's default read limits reads them, so
   * that ffprobe sees the stream as the attempt's FFmpeg does.
   *
   * @throws ChosenAudioException when ffprobe fails
   * @throws NotAnAudioStreamException when the specifier specifies no audio stream of the source
   */
  public ProbeStreamInfo readChosenAudio(@NonNull Path source, @NonNull String streamSpecifier)
      throws ExecutionException, InterruptedException {
    return audioStreamOf(readAudioStream(source, streamSpecifier, List.of()));
  }

  /**
   * Returns the facts of the source stream that a job attempt encodes, as {@link #readChosenAudio}
   * reads them, and the stream's first decoded frames on the timeline that starts at {@code
   * inputStart}. One ffprobe run reads both.
   *
   * @throws ChosenAudioException when ffprobe fails
   * @throws NotAnAudioStreamException when the specifier specifies no audio stream of the source
   */
  public ChosenAudioStream readChosenAudioAndItsFirstFrames(
      @NonNull Path source, @NonNull String streamSpecifier, @NonNull InputStart inputStart)
      throws ExecutionException, InterruptedException {
    return chosenAudioStreamOf(readAudioStream(source, streamSpecifier, FIRST_FRAMES), inputStart);
  }

  /**
   * Returns the facts of the source stream that a job attempt encodes, with the stream's sample
   * rate, and the stream's first decoded frames on the timeline that starts at {@code inputStart}.
   * Within FFmpeg's default read limits, ffprobe names no sample rate for a stream whose first
   * packet comes late. This read then runs ffprobe again with the read limits of a probe, which
   * reach that packet. Each run reads the stream's first frames as well.
   *
   * @throws ChosenAudioException when ffprobe fails, or names no sample rate within either limits
   * @throws NotAnAudioStreamException when the specifier specifies no audio stream of the source
   */
  public ChosenAudioStream readChosenAudioWithItsSampleRate(
      @NonNull Path source, @NonNull String streamSpecifier, @NonNull InputStart inputStart)
      throws ExecutionException, InterruptedException {
    var stream =
        chosenAudioStreamOf(readAudioStream(source, streamSpecifier, FIRST_FRAMES), inputStart);
    if (stream.facts().hasSampleRateHz()) {
      return stream;
    }

    var late =
        chosenAudioStreamOf(
            readAudioStream(source, streamSpecifier, FIRST_FRAMES_WITHIN_READ_LIMITS), inputStart);
    if (!late.facts().hasSampleRateHz()) {
      throw new ChosenAudioException("ffprobe named no sample rate for the stream");
    }

    return late;
  }

  /**
   * Returns the facts of a source stream that a job attempt copies, as {@link #readChosenAudio}
   * reads them, and the stream's first packets. One ffprobe run reads both.
   *
   * @throws ChosenAudioException when ffprobe fails or prints more than the read holds
   * @throws NotAnAudioStreamException when the specifier specifies no audio stream of the source
   */
  public CopiedAudioStream readCopiedAudioAndItsFirstPackets(
      @NonNull Path source, @NonNull String streamSpecifier)
      throws ExecutionException, InterruptedException {
    var arguments = new ArrayList<>(QUIET_JSON_OUTPUT);
    arguments.addAll(FIRST_PACKETS);
    arguments.addAll(List.of(SHOW_STREAMS, SELECT_STREAMS, streamSpecifier, source.toString()));
    var output =
        runWithinOutputBudget(arguments, CopiedAudioStream.MAXIMUM_OUTPUT_BYTES)
            .orElseThrow(
                () -> new ChosenAudioException("ffprobe printed more than the read holds"));
    if (output.exitCode() != 0) {
      throw new ChosenAudioException("ffprobe exited with code " + output.exitCode());
    }

    var ffprobeOutput = objectMapper.readTree(output.stdout());
    return new CopiedAudioStream(
        audioStreamOf(ffprobeOutput), CopiedAudioStream.firstPacketsOf(ffprobeOutput));
  }

  private static ChosenAudioStream chosenAudioStreamOf(
      JsonNode ffprobeOutput, InputStart inputStart) {
    return new ChosenAudioStream(
        audioStreamOf(ffprobeOutput), FirstAudioFrames.read(ffprobeOutput, inputStart));
  }

  /** Empty if a default start of zero could hide a track beyond the first-frame read. */
  public Optional<ChosenAudioStream> readScanAudio(
      @NonNull List<String> input, int index, @NonNull FirstSampleTime start)
      throws ExecutionException, InterruptedException {
    var audio = readAudioStream(input, String.valueOf(index), FIRST_FRAMES);
    if (start.ticks() <= 0 && !audio.path("frames").path(0).path("pts").isIntegralNumber()) {
      return Optional.empty();
    }

    // Concat already presents decoded times relative to the source's start.
    return Optional.of(chosenAudioStreamOf(audio, new InputStart(BigDecimal.ZERO)));
  }

  private JsonNode readAudioStream(Path source, String streamSpecifier, List<String> options)
      throws ExecutionException, InterruptedException {
    return readAudioStream(List.of(source.toString()), streamSpecifier, options);
  }

  private JsonNode readAudioStream(List<String> input, String streamSpecifier, List<String> options)
      throws ExecutionException, InterruptedException {
    var arguments = new ArrayList<>(QUIET_JSON_OUTPUT);
    arguments.addAll(options);
    arguments.addAll(List.of(SHOW_STREAMS, SELECT_STREAMS, streamSpecifier));
    arguments.addAll(input);
    var output = run(arguments);
    if (output.exitCode() != 0) {
      throw new ChosenAudioException("ffprobe exited with code " + output.exitCode());
    }

    return objectMapper.readTree(output.stdout());
  }

  private static ProbeStreamInfo audioStreamOf(JsonNode ffprobeOutput) {
    return ProbeMediaReader.read(ffprobeOutput).getStreamsList().stream()
        .filter(stream -> "audio".equals(stream.getCodecType()))
        .findFirst()
        .orElseThrow(NotAnAudioStreamException::new);
  }

  /**
   * Where FFmpeg starts the timeline of the source for a command that uses the streams with the
   * indexes {@code usedStreams}, and each stream's probed start on that timeline, as one ffprobe
   * run reads the start of the container and of each stream.
   *
   * @throws ChosenAudioException when ffprobe fails
   */
  public SourceStarts readSourceStarts(@NonNull Path source, @NonNull Set<Integer> usedStreams)
      throws ExecutionException, InterruptedException {
    return SourceStarts.read(readTimeline(source, TIMELINE), usedStreams);
  }

  /** A later FLAC read needs a seekable video index before FFmpeg can open the input. */
  public SourceStarts readScanStarts(
      @NonNull Path source, @NonNull BitrateScanChunk chunk, int prerollSeconds)
      throws ExecutionException, InterruptedException, IOException {
    try {
      // A fragmented movie can make even ffprobe's stream discovery read through every fragment.
      var movie = Mp4MovieBox.forScan(source);
      if (movie.filter(Mp4MovieBox::fragmented).isPresent()) {
        throw new ChosenAudioException("Fragmented movie cannot bound FLAC reads");
      }

      var streams = new HashSet<>(chunk.getFlacOutputsByStreamIndexMap().keySet());
      streams.add(chunk.getChosenVideoStreamIndex());
      var base = new TimeBase(chunk.getTimeBaseNumerator(), chunk.getTimeBaseDenominator());
      var first = chunk.getFirstChunk() ? 0 : chunk.getPresentationTimeDeltas(0);
      var seek = base.rescaleUp(first, MICROSECONDS) - prerollSeconds * 1_000_000L;
      if (seek <= 0) {
        return readSourceStarts(source, streams);
      }

      var timeline =
          readTimeline(source, TIMELINE + ",codec_type,id:stream_disposition=attached_pic");
      var starts = SourceStarts.read(timeline, streams);
      var video =
          ChosenVideoStream.find(timeline.path("streams"))
              .filter(stream -> stream.streamIndex() == chunk.getChosenVideoStreamIndex())
              .orElseThrow(() -> new ChosenAudioException("Missing video for FLAC seek"));
      var indexes =
          switch (timeline.path("format").path("format_name").asString("")) {
            case ProbedSource.MATROSKA_FORMAT ->
                Stream.of(MatroskaCueReader.read(source, video.videoOrdinal()));
            case ProbedSource.MP4_FORMAT ->
                movieIndexes(
                    timeline,
                    movie.orElseThrow(() -> new ChosenAudioException("Missing movie box")));
            default -> throw new ChosenAudioException("No trusted index for FLAC seek");
          };
      var origin = starts.inputStart().ticks(MICROSECONDS);
      if (!indexes.allMatch(
          index ->
              index instanceof KeyframeIndex.Listed listed && coversSeek(listed, origin, seek))) {
        throw new ChosenAudioException("No nearby indexed video keyframe for FLAC seek");
      }

      return starts;
    } catch (ContainerIndexException | BufferUnderflowException _) {
      throw new ChosenAudioException("Unreadable movie index");
    }
  }

  // The MOV demuxer seeks every video track, including ones absent from the output maps.
  private static Stream<KeyframeIndex> movieIndexes(JsonNode timeline, ByteBuffer movie) {
    return timeline
        .path("streams")
        .valueStream()
        .filter(stream -> "video".equals(stream.path("codec_type").asString("")))
        .filter(stream -> stream.path("disposition").path("attached_pic").asInt() != 1)
        .map(
            stream ->
                ChosenVideoStream.trackId(stream)
                    .orElseThrow(() -> new ChosenAudioException("Missing MP4 video track ID")))
        .map(id -> Mp4SyncSampleReader.read(movie, id));
  }

  // Beyond the last cue the demuxer may extend the index by reading packets. Allow a GOP
  // of at most one chunk before the target, including FFmpeg's 3/23 s rollback for B-frames.
  private static boolean coversSeek(KeyframeIndex.Listed index, long origin, long seek) {
    var target = Math.addExact(origin, seek);
    var last = index.keyframes().getLast().presentationTime();
    if (index.timeBase().rescaleUp(last, MICROSECONDS) < target) {
      return false;
    }

    var earliest = Math.subtractExact(target, 30_000_000);
    var latest = Math.addExact(origin, Math.max(0, seek - 131_000));
    return index.keyframes().reversed().stream()
        .mapToLong(frame -> index.timeBase().rescaleUp(frame.presentationTime(), MICROSECONDS))
        .takeWhile(time -> time >= earliest)
        .anyMatch(time -> time <= latest);
  }

  private JsonNode readTimeline(Path source, String entries)
      throws ExecutionException, InterruptedException {
    var arguments = new ArrayList<>(QUIET_JSON_OUTPUT);
    arguments.addAll(List.of(SHOW_ENTRIES, entries, source.toString()));
    var output = run(arguments);
    if (output.exitCode() != 0) {
      throw new ChosenAudioException("ffprobe exited with code " + output.exitCode());
    }

    return objectMapper.readTree(output.stdout());
  }

  /**
   * The time of the first sample of the audio stream that {@code streamSpecifier} specifies, on the
   * timeline that starts at {@code inputStart}, as one ffprobe run reads it: the run reads the
   * source up to the stream's first packet. Every job attempt of a stream session reads the same
   * packet, whatever segment the attempt starts at. Empty when the stream holds no packet with a
   * presentation time.
   *
   * @throws ChosenAudioException when ffprobe fails
   * @throws NotAnAudioStreamException when the specifier specifies no audio stream of the source
   */
  public Optional<FirstSampleTime> readFirstSampleTime(
      @NonNull Path source, @NonNull String streamSpecifier, @NonNull InputStart inputStart)
      throws ExecutionException, InterruptedException {
    var arguments = new ArrayList<>(QUIET_JSON_OUTPUT);
    arguments.addAll(
        List.of(
            SELECT_STREAMS,
            streamSpecifier,
            READ_INTERVALS,
            "%+#1",
            SHOW_ENTRIES,
            "stream=codec_type,time_base:packet=pts",
            source.toString()));
    var output = run(arguments);
    if (output.exitCode() != 0) {
      throw new ChosenAudioException("ffprobe exited with code " + output.exitCode());
    }

    return FirstSampleTime.read(objectMapper.readTree(output.stdout()), inputStart);
  }

  /**
   * The centre and surround levels of the Lo/Ro downmix that the first frame of the audio stream
   * that {@code streamSpecifier} specifies signals, as FFmpeg's AC-3 and E-AC-3 decoders export
   * them (ADR 0050). Every job attempt of a stream session reads the same frame, so every attempt
   * mixes with the same levels.
   *
   * @throws ChosenAudioException when FFmpeg fails or prints no levels
   */
  public DownmixLevels readDownmixLevels(@NonNull Path source, @NonNull String streamSpecifier)
      throws ExecutionException, InterruptedException {
    var arguments =
        List.of(
            "-nostdin",
            "-hide_banner",
            "-v",
            "info",
            "-i",
            source.toString(),
            "-map",
            "0:" + streamSpecifier,
            "-frames:a",
            "1",
            "-af",
            "ashowinfo",
            "-f",
            "null",
            "-");
    var levels = new AtomicReference<Optional<DownmixLevels>>(Optional.empty());
    var process = processFactory.apply(new ProbeCommand(ProbeTool.FFMPEG, arguments));
    var finished =
        run(
            process,
            InputStream::readAllBytes,
            stderr ->
                readLines(
                    stderr,
                    line ->
                        DownmixLevels.parse(line)
                            .filter(_ -> levels.get().isEmpty())
                            .ifPresent(read -> levels.set(Optional.of(read)))));
    if (finished.exitCode() != 0) {
      throw new ChosenAudioException("FFmpeg exited with code " + finished.exitCode());
    }

    return levels
        .get()
        .orElseThrow(() -> new ChosenAudioException("The first audio frame signals no levels"));
  }

  /** A read of the chosen audio stream that failed. */
  public static final class ChosenAudioException extends RuntimeException {

    ChosenAudioException(String message) {
      super(message);
    }
  }

  /** A read of the chosen audio stream that found no audio stream where the specifier points. */
  public static final class NotAnAudioStreamException extends RuntimeException {

    NotAnAudioStreamException() {
      super("The stream specifier specifies no audio stream of the source");
    }
  }

  // Every process of a probe that no playback request waits for starts at the lowest priority.
  public FfprobeExecutor atCpuPriorityOf(ProbeRequest request) {
    if (ProbeKind.of(request) == ProbeKind.PLAYBACK) {
      return this;
    }

    return new FfprobeExecutor(
        objectMapper, command -> processFactory.apply(command.atLowestCpuPriority()));
  }

  private ProbeAttemptReport execute(Attempt attempt)
      throws ExecutionException, InterruptedException, IOException {
    if (attempt.request().hasBitrateScanChunk()) {
      return scanChunk(attempt);
    }

    var arguments = new ArrayList<>(QUIET_JSON_OUTPUT);
    arguments.addAll(READ_LIMITS);
    arguments.addAll(
        List.of(
            SHOW_STREAMS,
            "-show_format",
            "-show_chapters",
            "-show_error",
            attempt.source().toString()));
    var output = run(arguments);
    JsonNode json;
    try {
      json = objectMapper.readTree(output.stdout());
    } catch (RuntimeException failure) {
      return ProbeReports.resultOnly(unusableOutput(output, attempt, failure));
    }

    if (output.exitCode() == 0) {
      new StreamExtradataProbe(objectMapper, this::run).addTo(json, attempt.source());
      addFirstFramesAndPackets(json, attempt.source());
      new CaptionDataProbe(objectMapper, this::runWithinOutputBudget).addTo(json, attempt.source());
      MatroskaColourProbe.addTo(json, attempt.source());
      MatroskaWritingApp.addTo(json, attempt.source());
      Mp4SampleEntries.addTo(json, attempt.source());
      Mp4SourceFacts.addMajorBrand(json, attempt.source());
    }

    var result = readResult(json, output, attempt);
    if (!result.hasMedia()) {
      return ProbeReports.resultOnly(result);
    }

    var chosen = ChosenVideoStream.find(json.path("streams"));
    if (chosen.isPresent()) {
      var frameRate =
          new FrameRateRule(streamIndex -> packetTimings(attempt.source(), streamIndex))
              .choose(chosen.get());
      result =
          MaximumFrameRate.withDeclaredRate(
              result.toBuilder()
                  .setMedia(result.getMedia().toBuilder().setFrameRateRule(frameRate))
                  .build());
    }

    var probed =
        ProbedSource.builder().source(attempt.source()).ffprobeOutput(json).result(result).build();
    if (attempt.request().getScanKeyframePackets()) {
      return new KeyframePacketScan(
              this::runPacketScan, new CopiedPacketCheck(this::runWithinOutputBudget, objectMapper))
          .addKeyframes(probed);
    }

    return new ContainerIndexProbe(objectMapper, this::run).addKeyframes(probed);
  }

  /**
   * Measures one bitrate scan chunk. The chunk's copy checks read the descriptions and extradata of
   * the source's streams, which the probe's first ffprobe run prints.
   */
  private ProbeAttemptReport scanChunk(Attempt attempt)
      throws ExecutionException, InterruptedException {
    var arguments = new ArrayList<>(QUIET_JSON_OUTPUT);
    arguments.addAll(READ_LIMITS);
    arguments.addAll(
        List.of(SHOW_STREAMS, "-show_format", "-show_error", attempt.source().toString()));
    var output = run(arguments);
    JsonNode json;
    try {
      json = objectMapper.readTree(output.stdout());
    } catch (RuntimeException failure) {
      return ProbeReports.resultOnly(unusableOutput(output, attempt, failure));
    }

    if (output.exitCode() != 0) {
      return ProbeReports.resultOnly(
          attempt
              .result()
              .setFailure(failureFor(json.path(ERROR_FIELD).path("code").asInt()))
              .build());
    }

    new StreamExtradataProbe(objectMapper, this::run).addTo(json, attempt.source());
    // Unknown sample entries say nothing about what a copy does to a track's packets, so the
    // chunk fails for a retry rather than report a changed copy.
    if (!Mp4SampleEntries.addTo(json, attempt.source())) {
      throw new PacketScanException("The chunk could not read the MP4 sample entries");
    }

    var probed =
        ProbedSource.builder()
            .source(attempt.source())
            .ffprobeOutput(json)
            .result(attempt.result().build())
            .build();
    return new BitrateScanChunkRun(
            (listing, lines, diagnostics) ->
                runPacketLines(new ProbeCommand(ProbeTool.FFPROBE, listing), lines, diagnostics),
            this::runWithinOutputBudget,
            objectMapper)
        .measure(probed, attempt.request().getBitrateScanChunk());
  }

  /** The packets that the probe reads hold the first frames, so their read follows the frames'. */
  private void addFirstFramesAndPackets(JsonNode json, Path source)
      throws ExecutionException, InterruptedException {
    var framesPackets =
        new FirstFramesProbe(objectMapper, this::runWithinOutputBudget).addTo(json, source);
    if (framesPackets.isPresent()) {
      new FirstPacketsProbe(objectMapper, this::runWithinOutputBudget)
          .addTo(json, source, framesPackets.getAsInt());
    }
  }

  /**
   * ffprobe's packet lines, pts,dts,size,flags, for the first 30 s of one stream, and at most
   * 120,000 of them. The read interval ends only when the timestamps pass 30 s, so a stream whose
   * timestamps stop advancing would otherwise print every packet in the file.
   */
  private List<String> packetTimings(Path source, int streamIndex)
      throws ExecutionException, InterruptedException {
    var arguments =
        List.of(
            "-v",
            ERRORS_ONLY,
            SELECT_STREAMS,
            String.valueOf(streamIndex),
            READ_INTERVALS,
            "%+30",
            SHOW_ENTRIES,
            "packet=pts,dts,size,flags",
            "-of",
            "csv=p=0",
            source.toString());
    var process = processFactory.apply(new ProbeCommand(ProbeTool.FFPROBE, arguments));
    var lines = new ArrayList<String>();
    var stopped = new AtomicBoolean();
    OutputReader<Void> reader =
        stdout -> {
          KeyframePacketScan.PacketLines take =
              line -> {
                lines.add(line);
                return lines.size() < MAXIMUM_SCANNED_PACKETS;
              };
          if (!readLinesWhileNeeded(stdout, take)) {
            stopped.set(true);
            process.destroyForcibly();
          }

          return null;
        };
    var exitCode = run(process, reader, diagnosticsUntilStopped(stopped, _ -> {})).exitCode();
    if (!stopped.get() && exitCode != 0) {
      throw new PacketScanException("ffprobe's frame-rate scan exited with code " + exitCode);
    }

    return lines;
  }

  private ProcessOutput run(List<String> arguments)
      throws ExecutionException, InterruptedException {
    var finished = run(arguments, InputStream::readAllBytes);
    return new ProcessOutput(finished.output(), finished.exitCode());
  }

  /** Stops ffprobe once it prints more than {@code maximumOutputBytes}, and then gives nothing. */
  private Optional<ProcessOutput> runWithinOutputBudget(
      List<String> arguments, int maximumOutputBytes)
      throws ExecutionException, InterruptedException {
    var process = processFactory.apply(new ProbeCommand(ProbeTool.FFPROBE, arguments));
    var stopped = new AtomicBoolean();
    OutputReader<byte[]> reader =
        stdout -> {
          var output = stdout.readNBytes(maximumOutputBytes + 1);
          if (output.length > maximumOutputBytes) {
            stopped.set(true);
            process.destroyForcibly();
          }

          return output;
        };
    var finished = run(process, reader, diagnosticsUntilStopped(stopped, _ -> {}));
    if (stopped.get()) {
      return Optional.empty();
    }

    return Optional.of(new ProcessOutput(finished.output(), finished.exitCode()));
  }

  /** Streams the encoded packets of a bitrate scan. The command logs only errors. */
  public boolean runEncode(@NonNull List<String> arguments, @NonNull Consumer<String> packets)
      throws ExecutionException, InterruptedException {
    var error = new AtomicBoolean();
    var status =
        runPacketScan(
            arguments,
            line -> {
              packets.accept(line);
              return true;
            },
            _ -> error.set(true));
    return status == 0 && !error.get();
  }

  private int runPacketScan(
      List<String> arguments,
      KeyframePacketScan.PacketLines packetLines,
      Consumer<String> diagnosticLines)
      throws ExecutionException, InterruptedException {
    return runPacketLines(
        new ProbeCommand(ProbeTool.FFMPEG, arguments), packetLines, diagnosticLines);
  }

  private int runPacketLines(
      ProbeCommand command,
      KeyframePacketScan.PacketLines packetLines,
      Consumer<String> diagnosticLines)
      throws ExecutionException, InterruptedException {
    var process = processFactory.apply(command);
    var stopped = new AtomicBoolean();
    OutputReader<Void> reader =
        stdout -> {
          if (!readLinesWhileNeeded(stdout, packetLines)) {
            // The scan needs no more packets, so FFmpeg stops before it reads the rest of the
            // source.
            stopped.set(true);
            process.destroyForcibly();
          }

          return null;
        };
    return run(process, reader, diagnosticsUntilStopped(stopped, diagnosticLines)).exitCode();
  }

  private static OutputReader<Void> diagnosticsUntilStopped(
      AtomicBoolean stopped, Consumer<String> diagnosticLines) {
    return stderr -> {
      try {
        return readLines(stderr, diagnosticLines);
      } catch (IOException | UncheckedIOException failure) {
        // Destroying a process closes its standard error, so the read fails once the output's
        // reader has stopped the process.
        if (stopped.get()) {
          return null;
        }

        throw failure;
      }
    };
  }

  private <T> Finished<T> run(List<String> arguments, OutputReader<T> reader)
      throws ExecutionException, InterruptedException {
    var process = processFactory.apply(new ProbeCommand(ProbeTool.FFPROBE, arguments));
    return run(process, reader, stderr -> readLines(stderr, _ -> {}));
  }

  private <T> Finished<T> run(
      Process process, OutputReader<T> reader, OutputReader<Void> diagnosticsReader)
      throws ExecutionException, InterruptedException {
    try (var readers = Executors.newVirtualThreadPerTaskExecutor()) {
      var diagnostics =
          readers.submit(() -> readOutput(process, process.getErrorStream(), diagnosticsReader));
      var output = readers.submit(() -> readOutput(process, process.getInputStream(), reader));
      try {
        var exitCode = process.waitFor();
        var finished = new Finished<>(output.get(), exitCode);
        diagnostics.get();
        return finished;
      } finally {
        if (process.isAlive()) {
          terminate(process);
        }
      }
    }
  }

  private static boolean readLinesWhileNeeded(
      InputStream stream, KeyframePacketScan.PacketLines lines) throws IOException {
    try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
      for (var line = reader.readLine(); line != null; line = reader.readLine()) {
        if (!lines.take(line)) {
          return false;
        }
      }
    }

    return true;
  }

  private static Void readLines(InputStream stream, Consumer<String> lines) throws IOException {
    try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
      reader.lines().forEach(lines);
    }

    return null;
  }

  private <T> T readOutput(Process process, InputStream output, OutputReader<T> reader)
      throws IOException {
    var completed = false;
    try {
      T result;
      try (output) {
        result = reader.read(output);
      }

      completed = true;
      return result;
    } finally {
      if (!completed && process.isAlive()) {
        terminate(process);
      }
    }
  }

  private void terminate(Process process) {
    process.destroyForcibly();
    process.onExit().join();
  }

  private ProbeAttemptResult readResult(JsonNode json, ProcessOutput output, Attempt attempt) {
    try {
      return interpret(json, output.exitCode(), attempt);
    } catch (Exception failure) {
      return unusableOutput(output, attempt, failure);
    }
  }

  private ProbeAttemptResult unusableOutput(
      ProcessOutput output, Attempt attempt, Exception failure) {
    log.warn(
        "ffprobe attempt {} for source {} returned unusable output with exit code {}",
        fromProto(attempt.result().getProbeAttemptId()),
        attempt.source(),
        output.exitCode(),
        failure);
    return attempt.result().setFailure(ProbeFailure.PROBE_FAILURE_EXECUTION_FAILED).build();
  }

  private ProbeAttemptResult interpret(JsonNode json, int exitCode, Attempt attempt) {
    var result = attempt.result();
    if (json == null || !json.isObject()) {
      throw new IllegalArgumentException("ffprobe returned no result object");
    }

    if (exitCode != 0) {
      var error = json.path(ERROR_FIELD);
      var errorCode = error.path("code").asInt();
      log.warn(
          "ffprobe attempt {} for source {} exited with code {}: error {} ({})",
          fromProto(result.getProbeAttemptId()),
          attempt.source(),
          exitCode,
          errorCode,
          error.path("string").asString());
      return result.setFailure(failureFor(errorCode)).build();
    }

    var media = ProbeMediaReader.read(json);
    if (!media.hasChosenVideoStreamIndex()) {
      return result.setFailure(ProbeFailure.PROBE_FAILURE_NO_VIDEO_STREAM).build();
    }

    return result.setMedia(media).build();
  }

  private ProbeFailure failureFor(int errorCode) {
    return switch (errorCode) {
      case AVERROR_INVALIDDATA, AVERROR_EOF -> ProbeFailure.PROBE_FAILURE_INVALID_MEDIA;
      // FFmpeg returns negative ENOENT, EIO, EACCES, or ENOTDIR for these source failures.
      case -2, -5, -13, -20 -> ProbeFailure.PROBE_FAILURE_SOURCE_UNAVAILABLE;
      default -> ProbeFailure.PROBE_FAILURE_EXECUTION_FAILED;
    };
  }

  private record Attempt(Path source, ProbeRequest request, ProbeAttemptResult.Builder result) {}

  @FunctionalInterface
  private interface OutputReader<T> {
    T read(InputStream output) throws IOException;
  }

  private record Finished<T>(T output, int exitCode) {}
}
