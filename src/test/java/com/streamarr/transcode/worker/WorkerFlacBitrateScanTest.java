package com.streamarr.transcode.worker;

import static build.buf.gen.streamarr.transcode.v1.AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_MONO;
import static build.buf.gen.streamarr.transcode.v1.AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO;
import static com.streamarr.transcode.worker.support.BitrateScanChunks.intervalCounts;
import static com.streamarr.transcode.worker.support.BitrateScanChunks.request;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.cancel;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.processBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.start;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.AudioChannelLayout;
import build.buf.gen.streamarr.transcode.v1.BitrateScanChunk;
import build.buf.gen.streamarr.transcode.v1.BitrateScanChunkStream;
import build.buf.gen.streamarr.transcode.v1.FlacEncodeOutput;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptReport;
import build.buf.gen.streamarr.transcode.v1.ProbeFailure;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.probe.ProbeCommand;
import com.streamarr.transcode.worker.support.BitrateScanChunks;
import com.streamarr.transcode.worker.support.BitrateScanChunks.IntervalCounts;
import com.streamarr.transcode.worker.support.BitrateScanChunks.Keyframe;
import com.streamarr.transcode.worker.support.BitrateScanChunks.Positions;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

@Tag("UnitTest")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
@DisplayName("Worker FLAC Bitrate Scan Tests")
class WorkerFlacBitrateScanTest {
  private static final FlacEncodeOutput MAIN =
      FlacEncodeOutput.newBuilder()
          .setChannelLayout(AUDIO_CHANNEL_LAYOUT_STEREO)
          .setSampleRateHz(48000)
          .setBitDepth(24)
          .build();
  private static final FlacEncodeOutput COMMENTARY =
      FlacEncodeOutput.newBuilder()
          .setChannelLayout(AUDIO_CHANNEL_LAYOUT_MONO)
          .setSampleRateHz(44100)
          .setBitDepth(16)
          .build();
  private static final String SOURCE =
      """
      {"format":{"start_time":"2.000"},
       "frames":[{"pts":0,"nb_samples":1024},{"pts":21,"nb_samples":1024},
                 {"pts":43,"nb_samples":1024}],
       "streams":[{"index":1,"codec_type":"video","time_base":"1/1000","start_pts":2000},
         {"index":0,"codec_type":"audio","codec_name":"flac","channels":2,
          "channel_layout":"stereo","sample_rate":"48000","bits_per_raw_sample":"24",
          "time_base":"1/1000","start_pts":2000},
         {"index":3,"codec_type":"audio","codec_name":"aac","channels":1,
          "channel_layout":"mono","sample_rate":"44100","sample_fmt":"fltp",
          "time_base":"1/1000","start_pts":2100}]}
      """;
  private static final String LISTING =
      """
      #software: Lavf62
      #media_type 0: audio
      #tb 0: 1/48000
      #codec_id 0: flac
      #channel_layout_name 0: stereo
      #tb 1: 1/44100
      #codec_id 1: flac
      #channel_layout_name 1: mono
      #media_type 2: video
      #tb 2: 1/1000
      #codec_id 2: h264
      2, 0, 0, 50, 4200, 0x12345678
      0, 0, 0, 2400, 905, 0x12345678
      0, 2400, 2400, 2400, 701, 0x12345678
      0, 4800, 4800, 480, 283, 0x12345678
      1, 4410, 4410, 2205, 140, 0x12345678
      2, 100, 100, 40, 500, 0x12345678
      0, 5280, 5280, 0, 0, 0x00000000, S=1, New Extradata, 34, 0x12345678
      1, 6615, 6615, 0, 0, 0x00000000, S=1, New Extradata, 34, 0x12345678
      """;

  private static final String EMPTY_COMMENTARY =
      LISTING
          .replace("1, 4410, 4410, 2205, 140, 0x12345678\n", "")
          .replace("1, 6615, 6615", "1, 0, 0");

  private final List<ProbeCommand> starts = new ArrayList<>();
  @TempDir Path root;

  private static BitrateScanChunk.Builder chunk() {
    return Positions.builder()
        .streamIndex(1)
        .timeBaseNumerator(1)
        .timeBaseDenominator(1000)
        .keyframe(new Keyframe(20, 0))
        .keyframe(new Keyframe(51, 40))
        .keyframe(new Keyframe(100, 90))
        .build()
        .flacChunk(0, 3)
        .putFlacOutputsByStreamIndex(3, COMMENTARY)
        .putFlacOutputsByStreamIndex(0, MAIN);
  }

  @Test
  @DisplayName("Should measure every audio track when lossless audio sits beside AAC commentary")
  void shouldMeasureEveryAudioTrackWhenLosslessAudioSitsBesideAacCommentary() throws Exception {
    var report = measure(chunk(), processBuilder().stdout(LISTING).build());

    assertThat(report.getResult().getBitrateScanChunk().getMeasured().getStreamsList())
        .containsExactly(
            BitrateScanChunkStream.newBuilder()
                .setStreamIndex(0)
                .setFlacOutput(MAIN)
                .setMeasuredBytes(1889)
                .setPacketCount(3)
                .setTimeBaseNumerator(1)
                .setTimeBaseDenominator(48000)
                .setFirstPresentationTime(0)
                .setEndTime(5280)
                .build(),
            BitrateScanChunkStream.newBuilder()
                .setStreamIndex(3)
                .setFlacOutput(COMMENTARY)
                .setMeasuredBytes(140)
                .setPacketCount(1)
                .setTimeBaseNumerator(1)
                .setTimeBaseDenominator(44100)
                .setFirstPresentationTime(4410)
                .setEndTime(6615)
                .build());
    assertThat(intervalCounts(report.getStreamMeasurementIntervalsList()))
        .isEqualTo(
            Map.of(
                0, new IntervalCounts(List.of(1606L, 0L, 283L), List.of(2L, 0L, 1L)),
                3, new IntervalCounts(List.of(0L, 0L, 140L), List.of(0L, 0L, 1L))));
  }

  @Test
  @DisplayName("Should keep empty intervals when an audio track starts late or ends early")
  void shouldKeepEmptyIntervalsWhenAnAudioTrackStartsLateOrEndsEarly() throws Exception {
    var report =
        measure(
            chunk()
                .clearPresentationTimeDeltas()
                .addPresentationTimeDeltas(10)
                .addPresentationTimeDeltas(20)
                .addPresentationTimeDeltas(20)
                .setEndPresentationTime(90)
                .setEndDecodeTime(90),
            processBuilder().stdout(EMPTY_COMMENTARY + "2, 90, 90, 50, 200, 0x12345678\n").build());

    var empty = report.getResult().getBitrateScanChunk().getMeasured().getStreams(1);
    assertThat(empty.getPacketCount()).isZero();
    assertThat(empty.getMeasuredBytes()).isZero();
    assertThat(empty.hasFirstPresentationTime()).isFalse();
    assertThat(empty.hasEndTime()).isFalse();
    assertThat(intervalCounts(report.getStreamMeasurementIntervalsList()).get(3))
        .isEqualTo(new IntervalCounts(List.of(0L, 0L, 0L), List.of(0L, 0L, 0L)));
  }

  @Test
  @DisplayName("Should decline a FLAC measurement when a zero start has no decoded sample")
  void shouldDeclineAFlacMeasurementWhenAZeroStartHasNoDecodedSample() throws Exception {
    var file = Files.writeString(root.resolve("movie.mkv"), "media");
    var missing = SOURCE.replace("\"frames\"", "\"absent\"");
    var tools = tools(processBuilder().stdout(LISTING).build(), missing);

    var report = BitrateScanChunks.throughWorker(file, request(chunk()), tools);

    var unavailable = report.getResult().getBitrateScanChunk().getFlacUnavailable();
    assertThat(unavailable.hasStreamIndex()).isTrue();
    assertThat(unavailable.getStreamIndex()).isZero();
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @DisplayName(
      "Should decline before probing when the movie box is missing or beyond the header limit")
  void shouldDeclineBeforeProbingWhenTheMovieBoxIsMissingOrBeyondTheHeaderLimit(boolean missing)
      throws Exception {
    var boxes = missing ? "\0\0\0\bftyp" : "\0\0\0\bfree".repeat(257);
    var file = Files.writeString(root.resolve("movie.bin"), boxes);
    var tools = tools(processBuilder().stdout(LISTING).build());

    var report = BitrateScanChunks.throughWorker(file, request(chunk()), tools);

    assertThat(starts).isEmpty();
    assertThat(report.getResult().getBitrateScanChunk().hasFlacUnavailable()).isTrue();
  }

  @ParameterizedTest
  @CsvSource({"100,true", "101,false"})
  @DisplayName("Should reject an empty flush only when the declared start falls inside the chunk")
  void shouldRejectAnEmptyFlushOnlyWhenTheDeclaredStartFallsInsideTheChunk(
      int end, boolean measured) throws Exception {
    var file = Files.writeString(root.resolve("movie.mkv"), "media");
    var scan =
        chunk()
            .removeFlacOutputsByStreamIndex(0)
            .setPresentationTimeDeltas(2, 39)
            .setEndPresentationTime(end)
            .setEndDecodeTime(end);
    var listing =
        """
        #tb 0: 1/44100
        #codec_id 0: flac
        #channel_layout_name 0: mono
        #media_type 1: video
        #tb 1: 1/1000
        1, 0, 0, 50, 4200, 0x12345678
        1, 101, 101, 40, 500, 0x12345678
        0, 0, 0, 0, 0, 0x00000000, S=1, New Extradata, 34, 0x12345678
        """;
    var tools =
        tools(processBuilder().stdout(listing).build(), SOURCE.replace("\"frames\"", "\"absent\""));

    var report = BitrateScanChunks.throughWorker(file, request(scan), tools);

    var result = report.getResult().getBitrateScanChunk();
    assertThat(result.hasMeasured()).isEqualTo(measured);
    assertThat(result.hasFlacUnavailable()).isNotEqualTo(measured);
  }

  @ParameterizedTest
  @MethodSource("incompleteEncodes")
  @DisplayName(
      "Should report FLAC unavailable when the encoder cannot produce the requested output")
  void shouldReportFlacUnavailableWhenTheEncoderCannotProduceTheRequestedOutput(Process encoder)
      throws Exception {
    var report = measure(chunk(), encoder);

    assertThat(report.getResult().getBitrateScanChunk().hasFlacUnavailable()).isTrue();
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  private static Stream<Process> incompleteEncodes() {
    return Stream.of(
        processBuilder().stdout(LISTING).exitCode(1).build(),
        ScriptedProcess.builder()
            .output(LISTING.getBytes(StandardCharsets.UTF_8))
            .stderr("Error during demuxing: Input/output error\n")
            .exitCode(0)
            .build(),
        processBuilder()
            .stdout(LISTING.replace("New Extradata, 34, 0x12345678", "New Extradata"))
            .build(),
        processBuilder().stdout(LISTING.replace("2, 100, 100, 40, 500, 0x12345678\n", "")).build(),
        processBuilder()
            .stdout(LISTING.replace("1, 4410, 4410, 2205, 140, 0x12345678\n", ""))
            .build(),
        processBuilder().stdout(EMPTY_COMMENTARY).build(),
        processBuilder().stdout(LISTING.replace("0, 0, 0, 2400, 905, 0x12345678\n", "")).build(),
        processBuilder().stdout(LISTING.replace("2: video", "2: audio")).build(),
        processBuilder().stdout(LISTING.replace("905,", "20000,")).build(),
        processBuilder()
            .stdout(LISTING.replace("2, 0, 0,", "2, 0, " + Long.MIN_VALUE + ","))
            .build(),
        processBuilder().stdout(LISTING.replace("2, 0, 0,", "2, 0, 30001,")).build(),
        processBuilder().stdout(LISTING.replace("New Extradata", "Discard Padding")).build(),
        processBuilder().stdout(LISTING.replace("4410, 4410", "4411, 4410")).build(),
        processBuilder().stdout(LISTING.replace("2205, 140", "2206, 140")).build(),
        processBuilder().stdout(LISTING.replace("480, 283", "-1, 283")).build(),
        processBuilder().stdout(LISTING.replace("2400, 905", "2399, 905")).build(),
        processBuilder().stdout(LISTING.replace("0x12345678", "0x12")).build(),
        processBuilder().stdout(LISTING + "1, 6615, 6615, 12, 50, 0x12345678").build(),
        processBuilder().stdout(LISTING + "0, 5280").build(),
        processBuilder().stdout(LISTING.substring(0, LISTING.indexOf("1, 6615"))).build(),
        processBuilder().stdout(LISTING.replace("1/44100", "1/48000")).build(),
        processBuilder().stdout(LISTING.replace("mono", "stereo")).build(),
        processBuilder().stdout(LISTING.replace("flac", "aac")).build(),
        processBuilder().stdout(LISTING.replace("905,", "bad,")).build(),
        processBuilder().stdout(LISTING.replace("701,", "4294967296,")).build(),
        processBuilder().stdout(LISTING.replace("283,", "0,")).build(),
        processBuilder().stdout(LISTING.replace("4800, 4800", "4801, 4801")).build(),
        processBuilder().stdout(LISTING.replace("1, 4410", "5, 4410")).build());
  }

  @Test
  @DisplayName("Should stop the encoder when the server cancels a FLAC chunk")
  void shouldStopTheEncoderWhenTheServerCancelsAFlacChunk() throws Exception {
    Files.writeString(root.resolve("movie.mkv"), "media");
    var request = request(chunk());
    var encoder = processBuilder().stdout(LISTING).running(true).build();
    var runtime = new ScriptedWorkerRuntime();
    try (var worker = workerBuilder(root).runtime(runtime).ffprobe(tools(encoder)).build()) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      start(connection, request);
      var task = runtime.probes().runNext();
      encoder.awaitStarted(task);

      cancel(connection, request);
      task.get();

      assertThat(encoder.isAlive()).isFalse();
      assertThat(connection.attemptsEndedWithoutReport())
          .containsExactly(request.getProbeAttemptId());
      assertThat(connection.reports()).isEmpty();
    }
  }

  @ParameterizedTest
  @MethodSource("unavailableTracks")
  @DisplayName("Should reject the whole measurement when a requested output cannot be encoded")
  void shouldRejectTheWholeMeasurementWhenARequestedOutputCannotBeEncoded(FlacEncodeOutput output)
      throws Exception {
    var report =
        measure(
            chunk().putFlacOutputsByStreamIndex(0, output),
            processBuilder().stdout(LISTING).build());

    assertThat(report.getResult().getBitrateScanChunk().getFlacUnavailable().hasStreamIndex())
        .isTrue();
    assertThat(report.getResult().getBitrateScanChunk().getFlacUnavailable().getStreamIndex())
        .isZero();
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  private static Stream<FlacEncodeOutput> unavailableTracks() {
    return Stream.of(
        MAIN.toBuilder().setSampleRateHz(96000).build(),
        MAIN.toBuilder().clearSampleRateHz().build(),
        MAIN.toBuilder()
            .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_TWO_POINT_ONE)
            .build(),
        MAIN.toBuilder().setBitDepth(32).build(),
        MAIN.toBuilder().clearChannelLayout().build());
  }

  @ParameterizedTest
  @MethodSource("malformed")
  @DisplayName("Should reject the probe when a FLAC chunk mixes modes or has an invalid shape")
  void shouldRejectTheProbeWhenAFlacChunkMixesModesOrHasAnInvalidShape(
      BitrateScanChunk.Builder scan) throws Exception {
    var report = measure(scan, processBuilder().stdout(LISTING).build());
    assertThat(report.getResult().getFailure())
        .isEqualTo(ProbeFailure.PROBE_FAILURE_EXECUTION_FAILED);
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  private static Stream<BitrateScanChunk.Builder> malformed() {
    return Stream.of(
        chunk().clearPresentationTimeDeltas(),
        chunk().clearDecodeTimeDeltas(),
        chunk()
            .addAllPresentationTimeDeltas(Collections.nCopies(4094, 1L))
            .addAllDecodeTimeDeltas(Collections.nCopies(4094, 1L)),
        chunk().clearFlacOutputsByStreamIndex(),
        chunk().addMeasuredStreamIndexes(0),
        chunk().setChosenVideoStreamIndex(3),
        chunk().setEndDecodeTime(101));
  }

  @ParameterizedTest
  @MethodSource("unmeasurable")
  @DisplayName("Should withhold counts when the scan cannot establish the whole interval")
  void shouldWithholdCountsWhenTheScanCannotEstablishTheWholeInterval(BitrateScanChunk.Builder scan)
      throws Exception {
    var report = measure(scan, processBuilder().stdout(LISTING).build());

    assertThat(report.getResult().getBitrateScanChunk().hasFlacUnavailable()).isTrue();
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  private static Stream<BitrateScanChunk.Builder> unmeasurable() {
    return Stream.of(
        chunk().setTimeBaseDenominator(0),
        chunk().setPresentationTimeDeltas(1, 0),
        chunk().putFlacOutputsByStreamIndex(7, MAIN),
        chunk().setPresentationTimeDeltas(1, Long.MAX_VALUE),
        chunk().setEndPresentationTime(200).setEndDecodeTime(200));
  }

  @ParameterizedTest
  @CsvSource({
    "30000,1000,true",
    "30001,1000,false",
    "30000000001,1000000000,true",
    "30000000002,1000000000,false"
  })
  @DisplayName("Should withhold counts when the chunk spans more than thirty seconds")
  void shouldWithholdCountsWhenTheChunkSpansMoreThanThirtySeconds(
      long end, int rate, boolean measured) throws Exception {
    var scan =
        chunk().setTimeBaseDenominator(rate).setEndPresentationTime(end).setEndDecodeTime(end);
    var video = LISTING.replace("2, 100, 100,", "2, 30001, 30001,");

    var report = measure(scan, processBuilder().stdout(video).build());

    if (measured) {
      assertThat(report.getResult().getBitrateScanChunk().hasMeasured()).isTrue();
      return;
    }

    assertThat(starts).isEmpty();
    assertThat(report.getResult().getBitrateScanChunk().hasFlacUnavailable()).isTrue();
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  @Test
  @DisplayName("Should withhold counts when a seek lands past the first interval")
  void shouldWithholdCountsWhenASeekLandsPastTheFirstInterval() throws Exception {
    var scan = chunk().setFirstChunk(false).setPresentationTimeDeltas(0, 3050);
    var listing =
        LISTING.replace("2, 0, 0,", "2, 3100, 3100,").replace("2, 100, 100,", "2, 3200, 3200,");
    var report = seek("mkv-libavformat.mkv", scan, listing);
    assertThat(report.getResult().getBitrateScanChunk().hasFlacUnavailable()).isTrue();
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({
    "mkv-libavformat.mkv,3050,true",
    "mp4-bframes-editlist.mp4,3050,true",
    "mkv-pipe.mkv,3050,false",
    "mp4-fragmented.mp4,3050,false",
    "avi.avi,3050,false",
    "mkv-libavformat.mkv,3917,true",
    "mkv-libavformat.mkv,3918,false"
  })
  @DisplayName("Should measure a later chunk only when the video index covers the seek")
  void shouldMeasureALaterChunkOnlyWhenTheVideoIndexCoversTheSeek(
      String fixture, int first, boolean covered) throws Exception {
    var scan = chunk().setFirstChunk(false).setPresentationTimeDeltas(0, first);
    var listing = LISTING.replace("2, 100, 100,", "2, 0, " + (first + 150) + ",");

    var report = seek(fixture, scan, listing);

    var result = report.getResult().getBitrateScanChunk();
    assertThat(result.hasMeasured()).isEqualTo(covered);
    assertThat(result.hasFlacUnavailable()).isNotEqualTo(covered);
  }

  private ProbeAttemptReport seek(String fixture, BitrateScanChunk.Builder scan, String listing)
      throws Exception {
    var format =
        switch (fixture.substring(fixture.lastIndexOf('.') + 1)) {
          case "mkv" -> "matroska,webm";
          case "mp4" -> "mov,mp4,m4a,3gp,3g2,mj2";
          default -> "avi";
        };
    var source =
        SOURCE
            .replace("\"format\":{", "\"format\":{\"format_name\":\"" + format + "\",")
            .replace("\"index\":1", "\"index\":1,\"id\":\"0x1\"");
    return BitrateScanChunks.throughWorker(
        Path.of("src/test/resources/keyframes", fixture).toAbsolutePath(),
        request(scan),
        tools(processBuilder().stdout(listing).build(), source));
  }

  @ParameterizedTest
  @ValueSource(strings = {"\n", "\r"})
  @DisplayName("Should withhold counts when a source path could add another input line")
  void shouldWithholdCountsWhenASourcePathCouldAddAnotherInputLine(String separator)
      throws Exception {
    root = Files.createDirectory(root.resolve("a'" + separator + "file 'b"));

    var report = measure(chunk(), processBuilder().stdout(LISTING).build());

    assertThat(report.getResult().getBitrateScanChunk().hasFlacUnavailable()).isTrue();
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  @Test
  @DisplayName("Should exclude preroll when the chunk starts between two audio samples")
  void shouldExcludePrerollWhenTheChunkStartsBetweenTwoAudioSamples() throws Exception {
    var scan =
        chunk()
            .setFirstChunk(false)
            .setTimeBaseDenominator(1000000)
            .setPresentationTimeDeltas(0, 50001)
            .setPresentationTimeDeltas(1, 49999);
    var report =
        measure(
            scan, processBuilder().stdout(LISTING.replace("2, 100, 100,", "2, 101, 101,")).build());
    assertThat(intervalCounts(report.getStreamMeasurementIntervalsList()).get(0))
        .isEqualTo(new IntervalCounts(List.of(0L, 283L, 0L), List.of(0L, 1L, 0L)));
  }

  private ProbeAttemptReport measure(BitrateScanChunk.Builder scan, Process encoder)
      throws Exception {
    var file = Files.writeString(root.resolve("movie.mkv"), "media");
    return BitrateScanChunks.throughWorker(file, request(scan), tools(encoder));
  }

  private FfprobeExecutor tools(Process encoder) {
    return tools(encoder, SOURCE);
  }

  private FfprobeExecutor tools(Process encoder, String source) {
    return new FfprobeExecutor(
        new ObjectMapper(),
        command -> {
          starts.add(command);
          assertThat(command.cpuPriority()).isEqualTo(ProbeCommand.CpuPriority.LOWEST);
          if (command.tool() == ProbeCommand.ProbeTool.FFMPEG) {
            return encoder;
          }

          var args = command.arguments();
          var selected = args.indexOf("-select_streams");
          if (selected < 0 || args.get(selected + 1).equals("0")) {
            return processBuilder().stdout(source).build();
          }

          return processBuilder()
              .stdout(
                  source.replace(
                      "\"index\":0,\"codec_type\":\"audio\"",
                      "\"index\":0,\"codec_type\":\"data\""))
              .build();
        });
  }
}
