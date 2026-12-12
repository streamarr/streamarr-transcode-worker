package com.streamarr.transcode.worker.support;

import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.AudioChannelLayout;
import build.buf.gen.streamarr.transcode.v1.BitrateScanChunk;
import build.buf.gen.streamarr.transcode.v1.FlacEncodeOutput;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptReport;
import build.buf.gen.streamarr.transcode.v1.ProbePriority;
import build.buf.gen.streamarr.transcode.v1.ProbeRequest;
import build.buf.gen.streamarr.transcode.v1.StreamMeasurementIntervals;
import com.streamarr.transcode.probe.FfprobeExecutor;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Builder;
import lombok.NonNull;
import lombok.Singular;

/**
 * Bitrate scan chunk requests as the server builds them from a file's stored keyframe positions,
 * and the per-interval counts that a worker's probe report carries.
 */
public final class BitrateScanChunks {

  private BitrateScanChunks() {}

  public static FlacEncodeOutput mono(int rate, int bits) {
    return flac(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_MONO, rate, bits);
  }

  public static FlacEncodeOutput flac(@NonNull AudioChannelLayout layout, int rate, int bits) {
    return FlacEncodeOutput.newBuilder()
        .setChannelLayout(layout)
        .setSampleRateHz(rate)
        .setBitDepth(bits)
        .build();
  }

  public static ProbeAttemptReport throughWorker(
      Path source, ProbeRequest scan, FfprobeExecutor tools) throws Exception {
    var runtime = new ScriptedWorkerRuntime();
    var request = scan.toBuilder();
    request.getSourceBuilder().setRelativeKey(source.getFileName().toString());
    try (var worker =
        WorkerProbeFixtures.workerBuilder(source.getParent())
            .runtime(runtime)
            .ffprobe(tools)
            .build()) {
      worker.start("localhost", 1);
      WorkerProbeFixtures.start(runtime.connection(), request.build());
      runtime.probes().drain();

      var reports = runtime.connection().reports();
      assertThat(reports).hasSize(1);
      return reports.getFirst();
    }
  }

  /** One keyframe on the contract's zero-based timeline, in the positions' time base. */
  public record Keyframe(long presentationTime, long decodeTime) {}

  /**
   * A file's stored keyframe positions: the chosen stream, its time base and every keyframe, with
   * the streams that a chunk measures: the chosen stream and every audio stream.
   */
  @Builder(toBuilder = true)
  public record Positions(
      int streamIndex,
      long timeBaseNumerator,
      long timeBaseDenominator,
      @Singular List<Keyframe> keyframes,
      @Singular List<Integer> measuredStreamIndexes) {

    /** The positions and streams that a probe reported in its result and keyframe positions. */
    public static Positions of(@NonNull ProbeAttemptReport report) {
      var media = report.getResult().getMedia();
      var positions = media.getKeyframes().getPositions();
      var measured = new ArrayList<Integer>();
      measured.add(positions.getStreamIndex());
      media.getStreamsList().stream()
          .filter(stream -> "audio".equals(stream.getCodecType()))
          .forEach(stream -> measured.add(stream.getIndex()));
      return new Positions(
          positions.getStreamIndex(),
          positions.getTimeBaseNumerator(),
          positions.getTimeBaseDenominator(),
          keyframes(report),
          measured);
    }

    private static List<Keyframe> keyframes(ProbeAttemptReport report) {
      var keyframes = new ArrayList<Keyframe>();
      long presentation = 0;
      long decode = 0;
      for (var i = 0; i < report.getKeyframePresentationTimeDeltasCount(); i++) {
        presentation += report.getKeyframePresentationTimeDeltas(i);
        decode += report.getKeyframeDecodeTimeDeltas(i);
        keyframes.add(new Keyframe(presentation, decode));
      }

      return keyframes;
    }

    public BitrateScanChunk.Builder flacChunk(int first, int end) {
      return chunk(first, end).clearMeasuredStreamIndexes().setMeasurementVersion(3);
    }

    /**
     * The chunk that holds the keyframes from {@code first} up to {@code end}, exclusive, as the
     * server sends it: the next chunk's first keyframe ends it, and the last chunk has no end.
     */
    public BitrateScanChunk.Builder chunk(int first, int end) {
      var chunk =
          BitrateScanChunk.newBuilder()
              .setMeasurementVersion(FfprobeExecutor.MEASUREMENT_VERSION)
              .setChosenVideoStreamIndex(streamIndex)
              .addAllMeasuredStreamIndexes(measuredStreamIndexes)
              .setTimeBaseNumerator(Math.toIntExact(timeBaseNumerator))
              .setTimeBaseDenominator(Math.toIntExact(timeBaseDenominator))
              .setFirstChunk(first == 0);
      var previous = new Keyframe(0, 0);
      for (var keyframe : keyframes.subList(first, end)) {
        chunk
            .addPresentationTimeDeltas(keyframe.presentationTime() - previous.presentationTime())
            .addDecodeTimeDeltas(keyframe.decodeTime() - previous.decodeTime());
        previous = keyframe;
      }

      if (end < keyframes.size()) {
        chunk
            .setEndPresentationTime(keyframes.get(end).presentationTime())
            .setEndDecodeTime(keyframes.get(end).decodeTime());
      }

      return chunk;
    }
  }

  /** A background probe request that carries the chunk. */
  public static ProbeRequest request(@NonNull BitrateScanChunk.Builder chunk) {
    return WorkerProbeFixtures.requestBuilder()
        .setPriority(ProbePriority.PROBE_PRIORITY_BACKGROUND)
        .setBitrateScanChunk(chunk)
        .build();
  }

  /** One stream's unsigned bytes and packet counts per keyframe interval. */
  public record IntervalCounts(List<Long> bytes, List<Long> packets) {

    public IntervalCounts {
      bytes = List.copyOf(bytes);
      packets = List.copyOf(packets);
    }

    IntervalCounts followedBy(IntervalCounts next) {
      var joinedBytes = new ArrayList<>(bytes);
      joinedBytes.addAll(next.bytes());
      var joinedPackets = new ArrayList<>(packets);
      joinedPackets.addAll(next.packets());
      return new IntervalCounts(joinedBytes, joinedPackets);
    }
  }

  /** Each stream's counts from a probe report's measurement, keyed in the report's order. */
  public static Map<Integer, IntervalCounts> intervalCounts(
      @NonNull List<StreamMeasurementIntervals> measured) {
    var counts = new LinkedHashMap<Integer, IntervalCounts>();
    for (var stream : measured) {
      var bytes =
          stream.getKeyframeIntervalBytesList().stream().map(Integer::toUnsignedLong).toList();
      var packets =
          stream.getKeyframeIntervalPacketCountsList().stream()
              .map(Integer::toUnsignedLong)
              .toList();
      counts.put(stream.getStreamIndex(), new IntervalCounts(bytes, packets));
    }

    return counts;
  }

  /** The counts of consecutive chunks, joined per stream in chunk order. */
  public static Map<Integer, IntervalCounts> joined(
      @NonNull List<Map<Integer, IntervalCounts>> chunks) {
    var joined = new LinkedHashMap<Integer, IntervalCounts>();
    chunks.forEach(
        chunk ->
            chunk.forEach(
                (stream, counts) -> joined.merge(stream, counts, IntervalCounts::followedBy)));
    return joined;
  }
}
