package com.streamarr.transcode.worker;

import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;

import build.buf.gen.streamarr.transcode.v1.BitrateScanChunk;
import build.buf.gen.streamarr.transcode.v1.BitrateScanChunkResult;
import build.buf.gen.streamarr.transcode.v1.BitrateScanChunkStream;
import build.buf.gen.streamarr.transcode.v1.BitrateScanChunkStreams;
import build.buf.gen.streamarr.transcode.v1.BitrateScanFlacUnavailable;
import build.buf.gen.streamarr.transcode.v1.FlacEncodeOutput;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptReport;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptResult;
import build.buf.gen.streamarr.transcode.v1.ProbeFailure;
import build.buf.gen.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.engine.AudioDecision;
import com.streamarr.transcode.engine.AudioMode;
import com.streamarr.transcode.engine.AudioRendition;
import com.streamarr.transcode.engine.AudioRenditions;
import com.streamarr.transcode.engine.ExactSegmentStarts;
import com.streamarr.transcode.engine.FlacScan;
import com.streamarr.transcode.engine.SpeakerLayout;
import com.streamarr.transcode.engine.TranscodeDecision;
import com.streamarr.transcode.engine.TranscodeMode;
import com.streamarr.transcode.engine.TranscodeRequest;
import com.streamarr.transcode.engine.VideoDecision;
import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.probe.ProbeReports;
import com.streamarr.transcode.probe.SourceStarts;
import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import lombok.NonNull;

record FlacBitrateScan(
    @NonNull FfprobeExecutor tools, @NonNull Path source, @NonNull ProbeRequest request) {
  static final int VERSION = 3;
  private static final int MAX_INTERVALS = 4096;
  private static final int PREROLL_SECONDS = 3;
  private static final Set<String> LAYOUTS =
      Set.of("mono", "stereo", "3.0", "quad", "5.0(side)", "5.1(side)", "6.1", "7.1");

  ProbeAttemptReport measure() {
    var chunk = request.getBitrateScanChunk();
    if (!valid(chunk)) {
      return ProbeReports.failed(request, ProbeFailure.PROBE_FAILURE_EXECUTION_FAILED);
    }

    try {
      return measure(chunk);
    } catch (InterruptedException | ClosedByInterruptException _) {
      Thread.currentThread().interrupt();
      throw new CancellationException("FLAC scan interrupted");
    } catch (ExecutionException
        | IOException
        | ArithmeticException
        | IllegalArgumentException
        | FfprobeExecutor.ChosenAudioException _) {
      return unavailable(BitrateScanFlacUnavailable.newBuilder());
    }
  }

  private static boolean valid(BitrateScanChunk chunk) {
    int count = chunk.getPresentationTimeDeltasCount();
    return count > 0
        && count <= MAX_INTERVALS
        && chunk.getDecodeTimeDeltasCount() == count
        && chunk.hasEndPresentationTime() == chunk.hasEndDecodeTime()
        && chunk.getMeasuredStreamIndexesCount() == 0
        && chunk.getFlacOutputsByStreamIndexCount() > 0
        && !chunk.containsFlacOutputsByStreamIndex(chunk.getChosenVideoStreamIndex());
  }

  private ProbeAttemptReport measure(BitrateScanChunk chunk)
      throws ExecutionException, InterruptedException, IOException {
    var boundaries = boundaries(chunk);
    FlacScan.validateDuration(boundaries, chunk.getFirstChunk());
    var outputs = new TreeMap<>(chunk.getFlacOutputsByStreamIndexMap());
    var starts = tools.readScanStarts(source, chunk, PREROLL_SECONDS);
    var audio = AudioRenditions.builder().defaultTrackStreamIndex(outputs.firstKey());
    for (var entry : outputs.entrySet()) {
      var index = entry.getKey();
      var track = rendition(index, entry.getValue(), starts);
      if (track.isEmpty()) {
        return unavailable(BitrateScanFlacUnavailable.newBuilder().setStreamIndex(index));
      }

      audio.rendition(track.orElseThrow());
    }

    var scan =
        new FlacScan(
            encode(boundaries, audio.build()),
            chunk.getPresentationTimeDeltasCount(),
            starts.inputStart().seconds());
    if (!tools.runEncode(scan.getArguments(), scan::take) || !scan.complete()) {
      return unavailable(BitrateScanFlacUnavailable.newBuilder());
    }

    return measured(scan);
  }

  private static ExactSegmentStarts boundaries(BitrateScanChunk chunk) {
    var ticks = new ArrayList<Long>();
    ticks.add(0L);
    long time = 0;
    for (var delta : chunk.getPresentationTimeDeltasList()) {
      if (ticks.size() > 1 && delta <= 0) {
        throw new IllegalArgumentException("FLAC keyframes must increase");
      }

      time = Math.addExact(time, delta);
      ticks.add(time);
    }

    // The first interval also owns audio before the first keyframe.
    if (chunk.getFirstChunk()) {
      ticks.remove(1);
    }

    if (chunk.hasEndPresentationTime() && chunk.getEndPresentationTime() <= time) {
      throw new IllegalArgumentException("FLAC chunk must end after the last keyframe");
    }

    if (chunk.hasEndPresentationTime()) {
      ticks.add(chunk.getEndPresentationTime());
    }

    for (int i = 1; i < ticks.size(); i++) {
      if (ticks.get(i) <= ticks.get(i - 1)) {
        throw new IllegalArgumentException("FLAC scan intervals must increase");
      }
    }

    return new ExactSegmentStarts(
        ticks, chunk.getTimeBaseNumerator(), chunk.getTimeBaseDenominator());
  }

  private Optional<AudioRendition> rendition(
      int index, FlacEncodeOutput output, SourceStarts starts)
      throws InterruptedException, ExecutionException {
    var first = starts.probedStartOf(index);
    if (index < 0 || first.isEmpty() || output.getBitDepth() != 16 && output.getBitDepth() != 24) {
      return Optional.empty();
    }

    try {
      var layout = WorkerVariantJobMapper.ffmpegName(output.getChannelLayout());
      var rate = output.getSampleRateHz();
      if (!LAYOUTS.contains(layout) || rate < 20) {
        return Optional.empty();
      }

      var observed =
          tools.readScanAudio(
              FlacScan.firstFramesInput(source, starts.inputStart().seconds()),
              index,
              first.orElseThrow());
      if (observed.isEmpty()) {
        return Optional.empty();
      }

      var read = observed.orElseThrow();
      if (read.facts().getIndex() != index || read.facts().getSampleRateHz() != rate) {
        return Optional.empty();
      }

      var facts =
          ChosenAudio.factsOf(
              read.facts(), Optional.empty(), read.firstFrames().map(ChosenAudio::trackFramesOf));
      var speakers = SpeakerLayout.named(layout);
      var decision =
          AudioDecision.builder()
              .mode(AudioMode.TRANSCODE)
              .codec("flac")
              .channelLayout(Optional.of(speakers))
              .channels(speakers.channelCount())
              .outputSampleRate(OptionalInt.of(rate))
              .outputBitDepth(OptionalInt.of(output.getBitDepth()))
              .build();
      return Optional.of(
          AudioRendition.builder()
              .streamIndex(index)
              .decision(decision)
              .firstSample(first.map(ChosenAudio::streamTimeOf))
              .sourceAudio(Optional.of(facts))
              .build());
    } catch (InvalidJobSpecificationException | FfprobeExecutor.NotAnAudioStreamException _) {
      return Optional.empty();
    }
  }

  private TranscodeRequest encode(ExactSegmentStarts starts, AudioRenditions audio) {
    var chunk = request.getBitrateScanChunk();
    var video =
        VideoDecision.Copy.builder()
            .streamIndex(chunk.getChosenVideoStreamIndex())
            .codecString("")
            .build();
    var decision =
        TranscodeDecision.builder()
            .transcodeMode(TranscodeMode.AUDIO_TRANSCODE)
            .videoDecision(video)
            .audioRenditions(Optional.of(audio))
            .build();
    return TranscodeRequest.builder()
        .sessionId(fromProto(request.getProbeAttemptId()))
        .sourcePath(source)
        .transcodeDecision(decision)
        .targetSegmentDuration(PREROLL_SECONDS)
        .startSequenceNumber(chunk.getFirstChunk() ? 0 : 1)
        .exactSegmentStarts(Optional.of(starts))
        .build();
  }

  private ProbeAttemptResult result(BitrateScanChunkResult.Builder result) {
    return ProbeAttemptResult.newBuilder()
        .setProbeAttemptId(request.getProbeAttemptId())
        .setProbeVersion(request.getProbeVersion())
        .setBitrateScanChunk(result)
        .build();
  }

  private ProbeAttemptReport unavailable(BitrateScanFlacUnavailable.Builder unavailable) {
    return ProbeReports.resultOnly(
        result(BitrateScanChunkResult.newBuilder().setFlacUnavailable(unavailable)));
  }

  private ProbeAttemptReport measured(FlacScan scan) {
    var streams = BitrateScanChunkStreams.newBuilder();
    var report = ProbeAttemptReport.newBuilder();
    for (var track : scan.tracks()) {
      var index = track.getStreamIndex();
      var output = request.getBitrateScanChunk().getFlacOutputsByStreamIndexOrThrow(index);
      var stream =
          BitrateScanChunkStream.newBuilder()
              .setStreamIndex(index)
              .setFlacOutput(output)
              .setMeasuredBytes(track.getBytes())
              .setPacketCount(track.getFrames())
              .setTimeBaseNumerator(1)
              .setTimeBaseDenominator(output.getSampleRateHz());
      track.getStartTime().ifPresent(stream::setFirstPresentationTime);
      track.getEndTime().ifPresent(stream::setEndTime);
      streams.addStreams(stream);
      report.addStreamMeasurementIntervals(
          ProbeReports.intervals(index, track.intervalBytes(), track.intervalFrames()));
    }

    return report
        .setResult(result(BitrateScanChunkResult.newBuilder().setMeasured(streams)))
        .build();
  }
}
