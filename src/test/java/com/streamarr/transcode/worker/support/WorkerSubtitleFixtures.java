package com.streamarr.transcode.worker.support;

import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.sourceBuilder;

import build.buf.gen.streamarr.transcode.v1.CancelSubtitleExtractionCommand;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import build.buf.gen.streamarr.transcode.v1.StartSubtitleExtractionCommand;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionRequest;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionTrack;
import build.buf.gen.streamarr.transcode.v1.Uuid;
import build.buf.gen.streamarr.transcode.v1.VideoStreamCaptions;
import build.buf.gen.streamarr.transcode.v1.WorkerIdentity;
import build.buf.gen.streamarr.transcode.v1.WorkerSessionAccepted;
import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools;
import com.streamarr.transcode.engine.subtitle.SubtitleExtractor;
import java.util.UUID;

/** Subtitle extraction requests and session limits for tests of the worker session. */
public final class WorkerSubtitleFixtures {

  private WorkerSubtitleFixtures() {}

  /**
   * The subtitle extraction limits that the server states when it accepts a session, with no
   * document or font length limit (streamarr/streamarr-server#60).
   */
  public static WorkerSessionAccepted.Builder subtitleLimits() {
    return WorkerSessionAccepted.newBuilder()
        .setSubtitleExtractionTrackLimit(256)
        .setSubtitleReportDataLengthLimitBytes(65_536)
        .setSubtitleFontFileNameLengthLimitBytes(512)
        .setSubtitleFontMediaTypeLengthLimitBytes(512);
  }

  /** A version 1 request of a new attempt for the tracks of {@code movie.mkv}, with no track. */
  public static SubtitleExtractionRequest.Builder extractionRequestBuilder() {
    return SubtitleExtractionRequest.newBuilder()
        .setSubtitleExtractionAttemptId(toProto(UUID.randomUUID()))
        .setSubtitleExtractionVersion(1)
        .setSource(sourceBuilder());
  }

  /** A track of the media file's stream, with no language and not right to left. */
  public static SubtitleExtractionTrack.Builder streamTrack(int streamIndex) {
    return SubtitleExtractionTrack.newBuilder().setStreamIndex(streamIndex);
  }

  /** A track of the captions that the media file's video stream carries. */
  public static SubtitleExtractionTrack.Builder captionTrack(int videoStreamIndex) {
    return SubtitleExtractionTrack.newBuilder()
        .setVideoStreamCaptions(
            VideoStreamCaptions.newBuilder().setVideoStreamIndex(videoStreamIndex));
  }

  /** A track of the subtitle file under the media's source namespace. */
  public static SubtitleExtractionTrack.Builder fileTrack(String relativeKey) {
    return SubtitleExtractionTrack.newBuilder()
        .setSubtitleFile(sourceBuilder().setRelativeKey(relativeKey));
  }

  public static EstablishWorkerSessionResponse startExtraction(
      WorkerIdentity target, SubtitleExtractionRequest.Builder request) {
    return EstablishWorkerSessionResponse.newBuilder()
        .setStartSubtitleExtraction(
            StartSubtitleExtractionCommand.newBuilder().setTarget(target).setRequest(request))
        .build();
  }

  public static EstablishWorkerSessionResponse cancelExtraction(
      WorkerIdentity target, Uuid attemptId) {
    return EstablishWorkerSessionResponse.newBuilder()
        .setCancelSubtitleExtraction(
            CancelSubtitleExtractionCommand.newBuilder()
                .setTarget(target)
                .setSubtitleExtractionAttemptId(attemptId))
        .build();
  }

  /** An extractor that runs the scripted subtitle tools' paths through the launcher. */
  public static SubtitleExtractor subtitleExtractor(ProcessLauncher launcher) {
    return SubtitleExtractor.builder()
        .launcher(launcher)
        .ffmpegPath(ScriptedSubtitleTools.FFMPEG)
        .ffprobePath(ScriptedSubtitleTools.FFPROBE)
        .build();
  }
}
