package com.streamarr.transcode.worker;

import static com.streamarr.transcode.worker.support.BitrateScanChunks.flac;
import static com.streamarr.transcode.worker.support.BitrateScanChunks.intervalCounts;
import static com.streamarr.transcode.worker.support.BitrateScanChunks.joined;
import static com.streamarr.transcode.worker.support.BitrateScanChunks.mono;
import static com.streamarr.transcode.worker.support.BitrateScanChunks.request;
import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.AudioChannelLayout;
import build.buf.gen.streamarr.transcode.v1.BitrateScanChunk;
import build.buf.gen.streamarr.transcode.v1.BitrateScanChunkResult;
import build.buf.gen.streamarr.transcode.v1.BitrateScanChunkStream;
import build.buf.gen.streamarr.transcode.v1.BitrateScanCopyChangesPackets;
import build.buf.gen.streamarr.transcode.v1.FlacEncodeOutput;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptReport;
import build.buf.gen.streamarr.transcode.v1.ProbeFailure;
import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.probe.ProbeCommand;
import com.streamarr.transcode.worker.support.BitrateScanChunks;
import com.streamarr.transcode.worker.support.BitrateScanChunks.IntervalCounts;
import com.streamarr.transcode.worker.support.BitrateScanChunks.Keyframe;
import com.streamarr.transcode.worker.support.BitrateScanChunks.Positions;
import com.streamarr.transcode.worker.support.WorkerProbeFixtures;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

@Tag("SmokeTest")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
@DisplayName("Worker Bitrate Scan Smoke Tests")
class WorkerBitrateScanSmokeTest {

  // 20 s at 24 fps with a keyframe at least every second, read as three chunks.
  private static final int SECONDS = 20;
  private static final List<Integer> CHUNK_STARTS = List.of(0, 6, 13);

  // The ID of a Matroska Tags element, and the start of the DURATION SimpleTag that FFmpeg's
  // muxer writes for a track: SimpleTag, TagName "DURATION", and a 19-byte TagString.
  private static final byte[] TAGS = {0x12, 0x54, (byte) 0xC3, 0x67};
  private static final byte[] FFMPEG_DURATION = {
    0x67,
    (byte) 0xC8,
    (byte) 0xA1,
    0x45,
    (byte) 0xA3,
    (byte) 0x88,
    'D',
    'U',
    'R',
    'A',
    'T',
    'I',
    'O',
    'N',
    0x44,
    (byte) 0x87,
    (byte) 0x93
  };
  private static final int FFMPEG_DURATION_BYTES = FFMPEG_DURATION.length + 19;

  private static final FfprobeExecutor FFPROBE =
      FfprobeExecutor.forBinaries(Path.of("ffprobe"), Path.of("ffmpeg"));

  private static final boolean LINUX = "Linux".equals(System.getProperty("os.name"));

  // Linux adds a reaped child's reads to its parent. Kill the child on wrapper cancellation,
  // including a cancellation before setpriv gets to install the parent-death signal.
  private static final String COUNT_READS =
      """
      setpriv --pdeathsig KILL bash -c '[[ $PPID == "$0" ]] && exec "$@"' "$$" "$@"
      result=$?
      read -r key bytes < /proc/$$/io
      [[ $key == rchar: ]] && echo "$bytes" > "$0"
      exit "$result"
      """;

  @TempDir Path root;

  /**
   * Synthetic sources whose streams a stream copy keeps unchanged, so that a chunk measures them.
   * The Matroska source reorders frames, the MPEG-TS source starts at a container start time that
   * is not zero, and the AVI source gives its video packets no presentation time.
   */
  enum Source {
    MATROSKA(
        "mkv",
        List.of("-c:v", "libx264", "-bf", "2", "-g", "24", "-c:a:0", "aac", "-c:a:1", "libopus")),
    MPEG_TS(
        "ts",
        List.of("-c:v", "mpeg2video", "-bf", "2", "-g", "24", "-c:a:0", "mp2", "-c:a:1", "ac3")),
    AVI("avi", List.of("-c:v", "mpeg4", "-bf", "0", "-g", "24", "-c:a:0", "libmp3lame"));

    private final String extension;
    private final List<String> codecs;

    Source(String extension, List<String> codecs) {
      this.extension = extension;
      this.codecs = codecs;
    }

    Path generate(Path directory) throws Exception {
      var output = directory.resolve("source." + extension);
      var audioStreams = codecs.contains("-c:a:1") ? 2 : 1;
      var command =
          new ArrayList<>(
              List.of(
                  "ffmpeg",
                  "-nostdin",
                  "-v",
                  "error",
                  "-y",
                  "-f",
                  "lavfi",
                  "-i",
                  "testsrc2=s=320x240:r=24:d=" + SECONDS,
                  "-f",
                  "lavfi",
                  "-i",
                  "sine=frequency=440:sample_rate=48000:d=" + SECONDS,
                  "-map",
                  "0:v"));
      for (var i = 0; i < audioStreams; i++) {
        command.addAll(List.of("-map", "1:a"));
      }

      command.addAll(codecs);
      command.add(output.toString());
      run(command);
      return output;
    }
  }

  @ParameterizedTest
  @EnumSource(Source.class)
  @DisplayName(
      "Should count every packet in the interval of the whole file's packet listing when the chunks"
          + " of a synthetic source are read one by one")
  void shouldCountEveryPacketInTheIntervalOfTheWholeFilesPacketListingWhenTheChunksAreReadOneByOne(
      Source source) throws Exception {
    var file = source.generate(root);

    var positions = positions(file);

    assertThat(chunkCounts(file, positions, CHUNK_STARTS))
        .isEqualTo(WholeFileListing.read(file, positions.streamIndex()).intervalCounts());
  }

  @Test
  @DisplayName(
      "Should count every audio packet once when a synthetic Matroska source places its audio more"
          + " than 120 s behind the video")
  void shouldCountEveryAudioPacketOnceWhenASyntheticMatroskaSourcePlacesItsAudioFarBehind()
      throws Exception {
    // areverse holds back every audio frame until the input ends, so the muxer writes the first
    // audio packet after at least 200 s of video: a frame every 40 s, each one a keyframe. The
    // first chunk ends at 40 s, so its audio lies more than 120 s behind its end in the file.
    var file = root.resolve("late-audio.mkv");
    run(
        List.of(
            "ffmpeg",
            "-nostdin",
            "-v",
            "error",
            "-y",
            "-f",
            "lavfi",
            "-i",
            "testsrc2=s=160x120:r=0.025:d=600",
            "-f",
            "lavfi",
            "-i",
            "sine=sample_rate=48000:d=600",
            "-map",
            "0:v",
            "-map",
            "1:a",
            "-af",
            "areverse",
            "-c:v",
            "libx264",
            "-g",
            "1",
            "-c:a",
            "aac",
            file.toString()));

    var positions = positions(file);

    assertThat(chunkCounts(file, positions, List.of(0, 1, 2, 8)))
        .isEqualTo(WholeFileListing.read(file, positions.streamIndex()).intervalCounts());
  }

  @Test
  @DisplayName(
      "Should measure a chunk after the audio's end without reading to the file's end when the"
          + " audio of a synthetic Matroska source ends before its video")
  void shouldMeasureAChunkAfterTheAudiosEndWithoutReadingToTheFilesEndWhenTheAudioEndsEarly()
      throws Exception {
    // FFmpeg writes each track's DURATION tag, after the 30 s one it copies for the AAC stream,
    // and its Cues in space reserved before the first Cluster, so that a cut keeps them. The AAC
    // stream ends after 4 s and the Opus stream, whose first packet presents before zero, after
    // 9 s, while the video runs for 40 s with a keyframe every second.
    var file = root.resolve("short-audio.mkv");
    run(
        List.of(
            "ffmpeg",
            "-nostdin",
            "-v",
            "error",
            "-y",
            "-f",
            "lavfi",
            "-i",
            "testsrc2=s=320x240:r=24:d=40",
            "-f",
            "lavfi",
            "-i",
            "sine=sample_rate=48000:d=4",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=880:sample_rate=48000:d=9",
            "-map",
            "0:v",
            "-map",
            "1:a",
            "-map",
            "2:a",
            "-c:v",
            "libx264",
            "-bf",
            "2",
            "-g",
            "24",
            "-sc_threshold",
            "0",
            "-c:a:0",
            "aac",
            "-c:a:1",
            "libopus",
            "-metadata:s:a:0",
            "DURATION-und=00:00:30.000000000",
            "-reserve_index_space",
            "50000",
            file.toString()));
    var positions = positions(file);
    var wholeFile = WholeFileListing.read(file, positions.streamIndex()).intervalCounts();
    assertThat(chunkCounts(file, positions, List.of(0, 6, 13, 25))).isEqualTo(wholeFile);
    // A chunk that reads on to the end of the cut file fails as invalid media.
    var bytes = Files.readAllBytes(file);
    Files.write(file, Arrays.copyOf(bytes, bytes.length * 8 / 10));

    var afterTheAudio = FFPROBE.probe(file, request(positions.chunk(13, 25)));

    assertThat(afterTheAudio.getResult().getBitrateScanChunk().getResultCase())
        .as("%s", afterTheAudio.getResult())
        .isEqualTo(BitrateScanChunkResult.ResultCase.MEASURED);
    assertThat(intervalCounts(afterTheAudio.getStreamMeasurementIntervalsList()))
        .isEqualTo(intervals(wholeFile, 13, 25));
  }

  @Test
  @DisplayName(
      "Should count every audio packet of a later chunk when an FFmpeg run stopped before it wrote"
          + " its own DURATION over a copied one")
  void shouldCountEveryAudioPacketOfALaterChunkWhenAnFfmpegRunStoppedBeforeItWroteItsDuration()
      throws Exception {
    // The muxer copies the key DURATION-und as a DURATION tag with a language, which ends the 20 s
    // audio after 2 s. Its trailer writes the Cues into the space reserved for them before it
    // writes each track's DURATION, so a run stopped between the two keeps the copied tag.
    var file = root.resolve("stopped.mkv");
    run(
        List.of(
            "ffmpeg",
            "-nostdin",
            "-v",
            "error",
            "-y",
            "-f",
            "lavfi",
            "-i",
            "testsrc2=s=320x240:r=24:d=" + SECONDS,
            "-f",
            "lavfi",
            "-i",
            "sine=sample_rate=48000:d=" + SECONDS,
            "-c:v",
            "libx264",
            "-g",
            "24",
            "-c:a",
            "aac",
            "-metadata:s:a:0",
            "DURATION-und=00:00:02.000000000",
            "-reserve_index_space",
            "50000",
            file.toString()));
    undoTheTrailersTagsWrites(file);
    assertThat(audioDuration(file)).isEqualTo("00:00:02.000000000");
    var positions = positions(file);

    var counts = chunkCounts(file, positions, CHUNK_STARTS);

    assertThat(counts)
        .isEqualTo(WholeFileListing.read(file, positions.streamIndex()).intervalCounts());
  }

  /**
   * Puts the Tags element back as FFmpeg's Matroska muxer writes it before its trailer: a 6-byte
   * Void where the trailer writes the CRC-32, and a 36-byte Void where it writes each track's
   * DURATION SimpleTag, the one without a TagLanguage.
   */
  private static void undoTheTrailersTagsWrites(Path file) throws Exception {
    var bytes = Files.readAllBytes(file);
    var segment = EbmlElement.at(bytes, EbmlElement.at(bytes, 0).end());
    var tags = EbmlElement.at(bytes, segment.payload());
    while (!Arrays.equals(bytes, tags.start(), tags.start() + TAGS.length, TAGS, 0, TAGS.length)) {
      tags = EbmlElement.at(bytes, tags.end());
    }

    assertThat(Arrays.copyOfRange(bytes, tags.payload(), tags.payload() + 2))
        .as("the CRC-32 that starts the Tags")
        .isEqualTo(new byte[] {(byte) 0xBF, (byte) 0x84});
    System.arraycopy(
        new byte[] {(byte) 0xEC, (byte) 0x84, 0, 0, 0, 0}, 0, bytes, tags.payload(), 6);
    var placeholder = new byte[FFMPEG_DURATION_BYTES];
    placeholder[0] = (byte) 0xEC;
    placeholder[1] = (byte) (0x80 | (FFMPEG_DURATION_BYTES - 2));
    var durations = 0;
    for (var i = tags.payload(); i + FFMPEG_DURATION_BYTES <= tags.end(); i++) {
      if (Arrays.equals(
          bytes, i, i + FFMPEG_DURATION.length, FFMPEG_DURATION, 0, FFMPEG_DURATION.length)) {
        System.arraycopy(placeholder, 0, bytes, i, FFMPEG_DURATION_BYTES);
        durations++;
      }
    }

    assertThat(durations).as("the DURATION of the video and of the audio").isEqualTo(2);
    Files.write(file, bytes);
  }

  /** The bounds of the EBML element that starts at {@code start}: its payload's start and end. */
  private record EbmlElement(int start, int payload, int end) {

    static EbmlElement at(byte[] bytes, int start) {
      var sizeStart = start + vintLength(bytes[start]);
      var sizeLength = vintLength(bytes[sizeStart]);
      long size = bytes[sizeStart] & (0xFF >> sizeLength);
      for (var i = 1; i < sizeLength; i++) {
        size = (size << 8) | (bytes[sizeStart + i] & 0xFF);
      }

      var payload = sizeStart + sizeLength;
      return new EbmlElement(start, payload, Math.toIntExact(payload + size));
    }

    private static int vintLength(byte first) {
      return Integer.numberOfLeadingZeros(first & 0xFF) - 23;
    }
  }

  /** The DURATION tag of the file's audio stream, as ffprobe reports it. */
  private static String audioDuration(Path file) throws Exception {
    return run(List.of(
            "ffprobe",
            "-v",
            "error",
            "-select_streams",
            "a:0",
            "-show_entries",
            "stream_tags=DURATION",
            "-of",
            "default=noprint_wrappers=1:nokey=1",
            file.toString()))
        .strip();
  }

  /** Each stream's counts of the intervals from {@code from} up to {@code to}. */
  private static Map<Integer, IntervalCounts> intervals(
      Map<Integer, IntervalCounts> counts, int from, int to) {
    var intervals = new LinkedHashMap<Integer, IntervalCounts>();
    counts.forEach(
        (stream, streamCounts) ->
            intervals.put(
                stream,
                new IntervalCounts(
                    streamCounts.bytes().subList(from, to),
                    streamCounts.packets().subList(from, to))));
    return intervals;
  }

  /** The counts of the chunks that start at the keyframes, joined per stream; each is measured. */
  private static Map<Integer, IntervalCounts> chunkCounts(
      Path file, Positions positions, List<Integer> chunkStarts) {
    var chunks = new ArrayList<Map<Integer, IntervalCounts>>();
    for (var i = 0; i < chunkStarts.size(); i++) {
      var end = i + 1 < chunkStarts.size() ? chunkStarts.get(i + 1) : positions.keyframes().size();
      var report = FFPROBE.probe(file, request(positions.chunk(chunkStarts.get(i), end)));
      assertThat(report.getResult().getBitrateScanChunk().getResultCase())
          .as("chunk %d: %s", i, report.getResult())
          .isEqualTo(BitrateScanChunkResult.ResultCase.MEASURED);
      chunks.add(intervalCounts(report.getStreamMeasurementIntervalsList()));
    }

    return joined(chunks);
  }

  @Test
  @DisplayName(
      "Should fail only the chunks that reach the truncation when a synthetic Matroska source is"
          + " cut short after its probe")
  void shouldFailOnlyTheChunksThatReachTheTruncationWhenASyntheticMatroskaSourceIsCutShort()
      throws Exception {
    var file = Source.MATROSKA.generate(root);
    var positions = positions(file);
    var bytes = Files.readAllBytes(file);
    Files.write(file, Arrays.copyOf(bytes, bytes.length * 6 / 10));

    var first = FFPROBE.probe(file, request(positions.chunk(0, 6)));
    var middle = FFPROBE.probe(file, request(positions.chunk(6, 13)));
    var last = FFPROBE.probe(file, request(positions.chunk(13, positions.keyframes().size())));

    assertThat(first.getResult().getBitrateScanChunk().getResultCase())
        .isEqualTo(BitrateScanChunkResult.ResultCase.MEASURED);
    assertThat(List.of(middle.getResult().getFailure(), last.getResult().getFailure()))
        .containsOnly(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA);
    assertThat(middle.getStreamMeasurementIntervalsList()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should report that a copy changes the packets when a chunk reads H.264 in MPEG-TS, which is"
          + " in Annex B form")
  void shouldReportThatACopyChangesThePacketsWhenAChunkReadsH264InMpegTs() throws Exception {
    var file = root.resolve("annex-b.ts");
    run(
        List.of(
            "ffmpeg",
            "-nostdin",
            "-v",
            "error",
            "-y",
            "-f",
            "lavfi",
            "-i",
            "testsrc2=s=320x240:r=24:d=4",
            "-c:v",
            "libx264",
            "-g",
            "24",
            file.toString()));
    var positions = positions(file);

    var report = FFPROBE.probe(file, request(positions.chunk(0, positions.keyframes().size())));

    assertThat(report.getResult().getBitrateScanChunk())
        .isEqualTo(
            BitrateScanChunkResult.newBuilder()
                .setCopyChangesPackets(
                    BitrateScanCopyChangesPackets.newBuilder()
                        .setStreamIndex(positions.streamIndex()))
                .build());
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"mov,0,6", "mov,30,60", "mkv,0,6", "mkv,30,60"})
  @DisplayName("Should bound every input read when a track ends early and another starts late")
  void shouldBoundEveryInputReadWhenATrackEndsEarlyAndAnotherStartsLate(
      String container, int first, int end) throws Exception {
    var file = root.resolve("a track's timing." + container);
    synthesize(
        file,
        """
        -f lavfi -i testsrc2=s=160x90:r=25:d=108.04
        -itsoffset 0.007 -f lavfi -i sine=f=407:r=48000:d=108
        -f lavfi -i sine=f=503:r=48000:d=1.2
        -itsoffset 95 -f lavfi -i sine=f=602:r=48000:d=7
        -map 0 -map 1 -map 2 -map 3 -c:v libx264 -threads:v 1 -g 25 -sc_threshold 0 -c:a pcm_s16le
        """);
    var chunk = positions(file).flacChunk(first, end);
    for (var track = 1; track <= 3; track++) {
      chunk.putFlacOutputsByStreamIndex(track, mono(48000, 16));
    }

    var counters = new ArrayList<Path>();
    var report = BitrateScanChunks.throughWorker(file, request(chunk), recordingReads(counters));

    assertBoundedReads(file, counters);
    var result = report.getResult().getBitrateScanChunk();
    // Matroska gives this track a start of zero. MOV's edit list identifies its real start.
    if (container.equals("mkv")) {
      assertThat(result.getFlacUnavailable().getStreamIndex()).isEqualTo(3);
      assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
      return;
    }

    assertThat(result.hasMeasured()).isTrue();
    assertThat(counters).isNotEmpty();
    var streams = report.getResult().getBitrateScanChunk().getMeasured().getStreamsList();
    assertThat(streams)
        .extracting(BitrateScanChunkStream::getPacketCount)
        .containsExactly(20L * (end - first), first == 0 ? 24L : 0L, 0L);
    var active = streams.getFirst();
    assertThat(active.getFirstPresentationTime()).isEqualTo(first * 48000L + 336);
    assertThat(active.getEndTime()).isEqualTo(end * 48000L + 336);
    assertThat(streams.getLast().getMeasuredBytes()).isZero();
    if (first > 0) {
      assertThat(streams.get(1).getMeasuredBytes()).isZero();
      return;
    }

    var reference = continuous(file, 1, mono(48000, 16));
    assertThat(active.getMeasuredBytes())
        .isEqualTo(reference.stream().limit(120).mapToLong(EncodedFrame::bytes).sum());
  }

  private static void assertBoundedReads(Path file, List<Path> counters) throws IOException {
    if (!LINUX) {
      return;
    }

    var size = Files.size(file);
    for (var path : counters) {
      assertThat(Long.parseLong(Files.readString(path).strip()))
          .as("%s of %d bytes", path.getFileName(), size)
          .isPositive()
          .isLessThan(size / 2);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName(
      "Should decline later FLAC chunks before starting an encoder when Matroska has no cues")
  void shouldDeclineLaterFlacChunksBeforeStartingAnEncoderWhenMatroskaHasNoCues(boolean live)
      throws Exception {
    var file = scanSource("mkv", 108, "-live " + (live ? 1 : 0));
    checkScanReads(file, positions(file), live ? Coverage.FIRST : Coverage.ALL);
  }

  @Test
  @DisplayName("Should decline a seek inside the index when the previous keyframe is too far away")
  void shouldDeclineASeekInsideTheIndexWhenThePreviousKeyframeIsTooFarAway() throws Exception {
    var file = scanSource("mkv", 108, "-g 4000 -force_key_frames 90,91");
    var grid = positions(file);
    assertThat(grid.keyframes())
        .extracting(Keyframe::presentationTime)
        .containsExactly(0L, 90000L, 91000L);
    var chunk = grid.flacChunk(1, 2).putFlacOutputsByStreamIndex(1, mono(48000, 16));
    var counters = new ArrayList<Path>();

    var report = BitrateScanChunks.throughWorker(file, request(chunk), recordingReads(counters));

    assertThat(report.getResult().getBitrateScanChunk().hasFlacUnavailable()).isTrue();
    assertThat(counters).noneMatch(path -> path.getFileName().toString().startsWith("ffmpeg"));
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 30_000_000_000L, 30_000_000_001L, 30_000_000_002L, 30_001_000_000L})
  @DisplayName("Should decline before reading when the only keyframe exceeds the duration limit")
  void shouldDeclineBeforeReadingWhenTheOnlyKeyframeExceedsTheDurationLimit(long pts)
      throws Throwable {
    var file = root.toRealPath().resolve("late.mov");
    synthesize(
        file,
        """
        -f lavfi -i testsrc2=s=160x90:r=25:d=0.04 -f lavfi -i sine=f=407:r=48000:d=30
        -vf settb=1/1000000000,setpts=PTS+%d -enc_time_base:v filter -fps_mode:v passthrough
        -video_track_timescale 1000000000 -movie_timescale 1000000000 -c:v libx264 -c:a pcm_s16le
        """
            .formatted(pts));
    var grid = positions(file);
    assertThat(grid.timeBaseDenominator()).isEqualTo(1_000_000_000L);
    assertThat(grid.keyframes()).containsExactly(new Keyframe(pts, pts));
    var scan = grid.flacChunk(0, 1).putFlacOutputsByStreamIndex(1, mono(48000, 16));
    if (pts <= 30_000_000_001L) {
      var report = flacReport(file, scan, FFPROBE);
      assertThat(report.getStreamMeasurementIntervals(0).getKeyframeIntervalPacketCountsList())
          .containsExactly(600);
      return;
    }

    var counters = new ArrayList<Path>();
    var bytes =
        sourceReads(
            file,
            () -> {
              var report =
                  BitrateScanChunks.throughWorker(file, request(scan), recordingReads(counters));
              assertThat(report.getResult().getBitrateScanChunk().hasFlacUnavailable()).isTrue();
              assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
            });
    assertThat(counters).isEmpty();
    assertThat(bytes).isZero();
  }

  @ParameterizedTest
  @CsvSource({"mp4,108", "mov,108", "mp4,216", "mov,216"})
  @DisplayName("Should decline before any media process when a movie has fragments")
  void shouldDeclineBeforeAnyMediaProcessWhenAMovieHasFragments(String format, int seconds)
      throws Throwable {
    var file =
        scanSource(
            format, seconds, "-movflags +frag_keyframe+empty_moov+default_base_moof+skip_trailer");
    var source = Files.move(file, root.resolve("fragments.bin")).toRealPath();
    var grid = positions(source);
    var bytes = sourceReads(source, () -> checkScanReads(source, grid, Coverage.NONE));
    assertThat(bytes).isPositive().isLessThan(Files.size(source));
  }

  private long sourceReads(Path source, Executable scan) throws Throwable {
    var events = root.resolve("reads.jfr");
    try (var recording = new Recording()) {
      recording.enable("jdk.FileRead").withoutThreshold();
      recording.start();
      scan.execute();
      recording.stop();
      recording.dump(events);
    }

    return RecordingFile.readAllEvents(events).stream()
        .filter(event -> event.getEventType().getName().equals("jdk.FileRead"))
        .filter(event -> source.toString().equals(event.getString("path")))
        .mapToLong(event -> event.getLong("bytesRead"))
        .sum();
  }

  @ParameterizedTest
  @CsvSource({
    "mov,25,0", "mov,25,1", "mp4,25,0", "mp4,25,1",
    "mov,4000,0", "mov,4000,1", "mp4,4000,0", "mp4,4000,1"
  })
  @DisplayName("Should bound seeks on both video tracks when either one is the default")
  void shouldBoundSeeksOnBothVideoTracksWhenEitherOneIsTheDefault(
      String format, int gop, int preferred) throws Exception {
    var file =
        scanSource(
            format,
            108,
            "-map 3 -g:v:1 %d -disposition:v:0 %d -disposition:v:1 %d"
                .formatted(gop, 1 - preferred, preferred));
    checkScanReads(file, positions(file), gop == 25 ? Coverage.ALL : Coverage.FIRST);
  }

  @ParameterizedTest
  @CsvSource({"mov,''", "mp4,''", "mp4,'-map 3 -c:v:1 mjpeg -disposition:v:1 attached_pic'"})
  @DisplayName("Should keep bounded seeks when a movie has one moving video")
  void shouldKeepBoundedSeeksWhenAMovieHasOneMovingVideo(String format, String options)
      throws Exception {
    var file = scanSource(format, 108, options);
    checkScanReads(file, positions(file), Coverage.ALL);
  }

  private Path scanSource(String format, int seconds, String options) throws Exception {
    var file = root.resolve("scan." + format);
    synthesize(
        file,
        """
        -f lavfi -i testsrc2=s=160x90:r=25:d=%1$d.04
        -f lavfi -i sine=f=407:r=48000:d=%1$d.012 -f lavfi -i sine=f=503:r=48000:d=1.2
        -f lavfi -i color=c=red:s=128x80:r=25:d=%2$s
        -map 0 -map 1 -map 2 -c:v libx264 -threads:v 1 -g 25 -sc_threshold 0 -c:a %3$s %4$s
        """
            .formatted(
                seconds,
                options.contains("attached_pic") ? "0.04" : seconds + ".04",
                format.equals("mp4") ? "alac" : "pcm_s16le",
                options));
    return file;
  }

  private enum Coverage {
    ALL,
    FIRST,
    NONE
  }

  private void checkScanReads(Path file, Positions grid, Coverage coverage) throws Exception {
    for (var first : List.of(0, 30, 60, 90, grid.keyframes().size() - 1)) {
      var chunk =
          grid.flacChunk(first, Math.min(first + 6, grid.keyframes().size()))
              .putFlacOutputsByStreamIndex(1, mono(48000, 16))
              .putFlacOutputsByStreamIndex(2, mono(48000, 16));
      var counters = new ArrayList<Path>();
      var report = BitrateScanChunks.throughWorker(file, request(chunk), recordingReads(counters));
      var result = report.getResult().getBitrateScanChunk();

      if (coverage == Coverage.NONE) {
        assertThat(counters).isEmpty();
      }

      assertBoundedReads(file, counters);
      if (coverage == Coverage.NONE || coverage == Coverage.FIRST && first > 0) {
        assertThat(result.hasFlacUnavailable()).as("from %d s", first).isTrue();
        assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
        assertThat(counters).noneMatch(path -> path.getFileName().toString().startsWith("ffmpeg"));
        continue;
      }

      assertThat(counters).isNotEmpty();
      assertThat(result.getMeasured().getStreamsList())
          .as("from %d s", first)
          .extracting(BitrateScanChunkStream::getPacketCount)
          .containsExactly(first == 108 ? 1L : 120L, first == 0 ? 24L : 0L);
    }
  }

  private FfprobeExecutor recordingReads(List<Path> counters) {
    return recording(
        builder -> {
          var args = builder.command();
          var path = root.resolve(args.getFirst() + UUID.randomUUID());
          counters.add(path);
          if (LINUX) {
            args.addAll(0, List.of("bash", "-c", COUNT_READS, path.toString()));
          }
        });
  }

  private static FfprobeExecutor recording(Consumer<ProcessBuilder> configure) {
    return new FfprobeExecutor(
        new ObjectMapper(),
        command -> {
          var args = new ArrayList<>(command.arguments());
          args.addFirst(command.tool() == ProbeCommand.ProbeTool.FFMPEG ? "ffmpeg" : "ffprobe");
          var builder = new ProcessBuilder(args);
          configure.accept(builder);
          try {
            return builder.start();
          } catch (IOException failure) {
            throw new UncheckedIOException(failure);
          }
        });
  }

  @Test
  @DisplayName("Should count each frame once when a chunk boundary falls inside a FLAC frame")
  void shouldCountEachFrameOnceWhenAChunkBoundaryFallsInsideAFlacFrame() throws Exception {
    var file = root.resolve("crossing.mkv");
    synthesize(
        file,
        """
        -f lavfi -i testsrc2=s=160x90:r=25:d=6.28
        -f lavfi -i sine=f=407:r=48000:d=6.271
        -itsoffset 1.127 -f lavfi -i sine=f=503:r=44100:d=2.013
        -map 0 -map 1 -map 2 -c:v libx264 -g 23 -sc_threshold 0
        -c:a:0 pcm_s16le -c:a:1 pcm_s24le
        """);
    var grid = positions(file);
    assertThat(grid.keyframes())
        .extracting(Keyframe::presentationTime)
        .containsExactly(0L, 920L, 1840L, 2760L, 3680L, 4600L, 5520L);
    var main = mono(48000, 16);
    var late = mono(44100, 24);
    var reference = Map.of(1, continuous(file, 1, main), 2, continuous(file, 2, late));
    for (var i = 0; i < grid.keyframes().size(); i++) {
      var scan =
          grid.flacChunk(i, i + 1)
              .putFlacOutputsByStreamIndex(2, late)
              .putFlacOutputsByStreamIndex(1, main);
      var report = flacReport(file, scan, FFPROBE);
      var counts = intervalCounts(report.getStreamMeasurementIntervalsList());
      assertThat(counts).containsOnlyKeys(1, 2);
      for (var stream : report.getResult().getBitrateScanChunk().getMeasured().getStreamsList()) {
        var interval = i;
        var frames =
            reference.get(stream.getStreamIndex()).stream()
                .filter(frame -> frame.interval() == interval)
                .toList();
        assertInterval(stream, counts.get(stream.getStreamIndex()), frames);
      }
    }
  }

  private static void assertInterval(
      BitrateScanChunkStream stream, IntervalCounts counts, List<EncodedFrame> frames) {
    var bytes = frames.stream().mapToLong(EncodedFrame::bytes).sum();
    assertThat(counts)
        .as("track %s", stream.getStreamIndex())
        .isEqualTo(new IntervalCounts(List.of(bytes), List.of((long) frames.size())));
    assertThat(stream.hasFirstPresentationTime()).isEqualTo(!frames.isEmpty());
    assertThat(stream.hasEndTime()).isEqualTo(!frames.isEmpty());
    if (!frames.isEmpty()) {
      assertThat(stream.getFirstPresentationTime()).isEqualTo(frames.getFirst().start());
      assertThat(stream.getEndTime()).isEqualTo(frames.getLast().end());
    }
  }

  @Builder
  private record EncodedFrame(long start, long end, long bytes, int interval) {}

  private static String csv(Path file, String entries, List<String> options) throws Exception {
    var command = new ArrayList<>(List.of("ffprobe", "-v", "error", "-of", "csv=p=0"));
    command.addAll(options);
    command.addAll(List.of("-show_entries", entries, file.toString()));
    return run(command);
  }

  private List<EncodedFrame> continuous(Path file, int index, FlacEncodeOutput output)
      throws Exception {
    var encoded = root.resolve(index + ".flac");
    var rate = output.getSampleRateHz();
    var command = ffmpeg();
    command.addAll(List.of("-i", file.toString(), "-map", "0:" + index));
    command.addAll(List.of("-c:a", "flac", "-frame_size:a", String.valueOf(rate / 20)));
    command.add(encoded.toString());
    run(command);
    var packets = csv(encoded, "packet=pts,duration,size", List.of("-show_packets"));
    var frames = new ArrayList<EncodedFrame>();
    for (var line : packets.lines().toList()) {
      var values = line.split(",");
      var start = Long.parseLong(values[0]) + (index == 2 ? 49701 : 0);
      var interval = (int) (start * 1000 / (rate * 920L));
      frames.add(
          EncodedFrame.builder()
              .start(start)
              .end(start + Long.parseLong(values[1]))
              .bytes(Long.parseLong(values[2]))
              .interval(interval)
              .build());
    }

    return frames;
  }

  private ProbeAttemptReport flacReport(
      Path file, BitrateScanChunk.Builder chunk, FfprobeExecutor executor) throws Exception {
    var report = BitrateScanChunks.throughWorker(file, request(chunk), executor);
    assertThat(report.getResult().getBitrateScanChunk().hasMeasured())
        .as(report.getResult().toString())
        .isTrue();
    return report;
  }

  @Test
  @DisplayName(
      "Should encode the requested layout, depth and rate when FLAC pads, renames or downmixes")
  void shouldEncodeTheRequestedLayoutDepthAndRateWhenFlacPadsRenamesOrDownmixes() throws Exception {
    var file = root.resolve("layouts.mov");
    synthesize(
        file,
        """
        -f lavfi -i testsrc2=s=160x90:r=25:d=1.13
        -f lavfi -i aevalsrc=sin(320*t)|0|0|0|0|0|0|0:c=7.1(wide):s=96000:d=1.12
        -f lavfi -i aevalsrc=sin(320*t)|0|0|0:c=4.0:s=44100:d=1.12
        -f lavfi -i aevalsrc=sin(320*t)|0|0|0|0|0:c=5.1:s=48000:d=1.12
        -map 0 -map 1 -map 2 -map 3 -c:v libx264
        -c:a:0 pcm_f32le -c:a:1 pcm_s16le -c:a:2 pcm_s24le
        """);
    var grid = positions(file);
    var chunk =
        grid.flacChunk(0, grid.keyframes().size())
            .putFlacOutputsByStreamIndex(
                1, flac(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE, 96000, 24))
            .putFlacOutputsByStreamIndex(
                2, flac(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE, 44100, 16))
            .putFlacOutputsByStreamIndex(
                3, flac(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE_SIDE, 48000, 24));
    var recording = root.resolve("encoded.nut");

    var report = flacReport(file, chunk, recordingTo(recording));

    var streams =
        csv(
            recording,
            "stream=codec_name,sample_rate,channel_layout,bits_per_raw_sample",
            List.of());
    assertThat(streams.lines())
        .containsExactly("flac,96000,7.1,24", "flac,44100,6.1,16", "flac,48000,5.1(side),24");
    for (var stream : report.getResult().getBitrateScanChunk().getMeasured().getStreamsList()) {
      var index = stream.getStreamIndex();
      assertThat(stream.getFlacOutput()).isEqualTo(chunk.getFlacOutputsByStreamIndexOrThrow(index));
      var packets =
          csv(recording, "packet=pts,size", List.of("-select_streams", "a:" + (index - 1)));
      var sizes =
          packets.lines().map(line -> line.split(",")).filter(row -> !row[1].equals("0")).toList();
      assertThat(sizes).hasSize(23);
      assertThat(stream.getPacketCount()).isEqualTo(sizes.size());
      assertThat(stream.getMeasuredBytes())
          .isEqualTo(sizes.stream().mapToLong(row -> Long.parseLong(row[1])).sum());
      var step = stream.getFlacOutput().getSampleRateHz() / 20;
      assertThat(sizes)
          .extracting(row -> Integer.parseInt(row[0]))
          .containsExactlyElementsOf(IntStream.range(0, 23).mapToObj(i -> i * step).toList());
    }
  }

  // Tee the very same packets to a second muxer. A second encode can use different dither.
  private static FfprobeExecutor recordingTo(Path file) {
    return recording(
        builder -> {
          var args = builder.command();
          if (args.getFirst().equals("ffmpeg")) {
            args.subList(args.size() - 2, args.size()).clear();
            args.addAll(List.of("tee", "[f=framecrc]pipe:1|[select=a:f=nut]" + file));
          }
        });
  }

  @Test
  @DisplayName("Should measure FLAC when a copy would change packets")
  void shouldMeasureFlacWhenACopyWouldChangePackets() throws Exception {
    var file = root.resolve("with-commentary.ts");
    synthesize(
        file,
        """
        -f lavfi -i testsrc2=s=160x90:r=25:d=2
        -f lavfi -i sine=r=48000:d=2
        -map 0 -map 1 -c:v libx264 -g 25 -c:a aac
        """);
    var grid = positions(file);
    var chunk = grid.chunk(0, grid.keyframes().size());
    assertThat(
            FFPROBE
                .probe(file, request(chunk))
                .getResult()
                .getBitrateScanChunk()
                .hasCopyChangesPackets())
        .isTrue();

    var scan =
        grid.flacChunk(0, grid.keyframes().size()).putFlacOutputsByStreamIndex(1, mono(48000, 16));
    var report = flacReport(file, scan, FFPROBE);

    assertThat(report.getResult().getBitrateScanChunk().getMeasured().getStreamsList())
        .singleElement()
        .satisfies(
            stream -> {
              assertThat(stream.getStreamIndex()).isOne();
              assertThat(stream.getPacketCount()).isEqualTo(41);
              assertThat(stream.getFirstPresentationTime()).isZero();
              assertThat(stream.getEndTime()).isEqualTo(97280);
            });
  }

  private static List<String> ffmpeg() {
    return new ArrayList<>(List.of("ffmpeg", "-v", "error", "-nostdin"));
  }

  private static void synthesize(Path file, String options) throws Exception {
    var command = ffmpeg();
    command.addAll(List.of(options.strip().split("\\s+")));
    command.add(file.toString());
    run(command);
  }

  private static Positions positions(Path file) {
    var scan = WorkerProbeFixtures.requestBuilder().setScanKeyframePackets(true).build();
    return Positions.of(FFPROBE.probe(file, scan));
  }

  private static String run(List<String> command) throws Exception {
    var process = new ProcessBuilder(command).redirectErrorStream(true).start();
    var output = new String(process.getInputStream().readAllBytes());
    assertThat(process.waitFor(2, TimeUnit.MINUTES)).as("%s finished", command).isTrue();
    assertThat(process.exitValue()).as(output).isZero();
    return output;
  }

  /**
   * One ffprobe listing of every packet of the file, counted into the keyframe intervals of the
   * chosen video stream: a video packet in the interval of the last keyframe packet before it in
   * decode order, and an audio packet in the interval of the last keyframe that presents at or
   * before it, or the first interval before the first keyframe.
   */
  private record WholeFileListing(int chosen, List<Packet> packets, Map<Integer, Fraction> bases) {

    static WholeFileListing read(Path file, int chosen) throws Exception {
      var streams =
          run(
              List.of(
                  "ffprobe",
                  "-v",
                  "error",
                  "-show_entries",
                  "stream=index,codec_type,time_base",
                  "-of",
                  "compact=p=0",
                  file.toString()));
      var bases = new TreeMap<Integer, Fraction>();
      var audio = new ArrayList<Integer>();
      for (var line : streams.lines().filter(line -> line.contains("index=")).toList()) {
        var fields = fields(line);
        var index = Integer.parseInt(fields.get("index"));
        bases.put(index, Fraction.parse(fields.get("time_base")));
        if ("audio".equals(fields.get("codec_type"))) {
          audio.add(index);
        }
      }

      var listing =
          run(
              List.of(
                  "ffprobe",
                  "-v",
                  "error",
                  "-show_entries",
                  "packet=stream_index,pts,dts,size,flags",
                  "-of",
                  "compact=p=0",
                  file.toString()));
      var packets =
          listing
              .lines()
              .filter(line -> line.startsWith("stream_index="))
              .map(Packet::parse)
              .filter(packet -> packet.stream() == chosen || audio.contains(packet.stream()))
              .toList();
      return new WholeFileListing(chosen, packets, bases);
    }

    Map<Integer, IntervalCounts> intervalCounts() {
      var keyframeTimes =
          packets.stream()
              .filter(packet -> packet.stream() == chosen && packet.isKeyframe())
              .map(packet -> bases.get(chosen).times(packet.time()))
              .sorted()
              .toList();
      var counted = new LinkedHashMap<Integer, long[][]>();
      counted.put(chosen, new long[2][keyframeTimes.size()]);
      var keyframesSeen = 0;
      for (var packet : packets) {
        var isVideo = packet.stream() == chosen;
        if (isVideo && packet.isKeyframe()) {
          keyframesSeen++;
        }

        var time = bases.get(packet.stream()).times(packet.time());
        var keyframesAtOrBefore =
            isVideo
                ? keyframesSeen
                : (int) keyframeTimes.stream().filter(t -> t.compareTo(time) <= 0).count();
        var interval = Math.max(0, keyframesAtOrBefore - 1);
        var counts =
            counted.computeIfAbsent(packet.stream(), _ -> new long[2][keyframeTimes.size()]);
        counts[0][interval] += packet.size();
        counts[1][interval]++;
      }

      var result = new LinkedHashMap<Integer, IntervalCounts>();
      counted.forEach(
          (stream, counts) ->
              result.put(
                  stream,
                  new IntervalCounts(
                      Arrays.stream(counts[0]).boxed().toList(),
                      Arrays.stream(counts[1]).boxed().toList())));
      return result;
    }

    private static Map<String, String> fields(String line) {
      var fields = new LinkedHashMap<String, String>();
      for (var field : line.split("\\|")) {
        var separator = field.indexOf('=');
        if (separator > 0) {
          fields.put(field.substring(0, separator), field.substring(separator + 1));
        }
      }

      return fields;
    }
  }

  /**
   * A packet's stream, its time (its presentation time, or else its decode time), size and key
   * flag.
   */
  private record Packet(int stream, long time, long size, boolean isKeyframe) {

    static Packet parse(String line) {
      var fields = WholeFileListing.fields(line);
      var timeField = "pts";
      if ("N/A".equals(fields.get(timeField))) {
        timeField = "dts";
      }

      return new Packet(
          Integer.parseInt(fields.get("stream_index")),
          Long.parseLong(fields.get(timeField)),
          Long.parseLong(fields.get("size")),
          fields.get("flags").startsWith("K"));
    }
  }

  /** An exact rational number of seconds. */
  private record Fraction(BigInteger numerator, BigInteger denominator)
      implements Comparable<Fraction> {

    static Fraction parse(String value) {
      var parts = value.split("/");
      return new Fraction(new BigInteger(parts[0]), new BigInteger(parts[1]));
    }

    Fraction times(long ticks) {
      return new Fraction(numerator.multiply(BigInteger.valueOf(ticks)), denominator);
    }

    @Override
    public int compareTo(Fraction other) {
      return numerator
          .multiply(other.denominator())
          .compareTo(other.numerator().multiply(denominator));
    }
  }
}
