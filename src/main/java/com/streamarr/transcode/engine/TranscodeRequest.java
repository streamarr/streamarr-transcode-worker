package com.streamarr.transcode.engine;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

@Builder(toBuilder = true)
public record TranscodeRequest(
    @NonNull UUID sessionId,
    UUID attemptId,
    @NonNull Path sourcePath,
    int targetSegmentDuration,
    @NonNull Optional<OutputFrameRate> outputFrameRate,
    @NonNull TranscodeDecision transcodeDecision,
    EncoderPreset encoderPreset,
    int width,
    int height,
    long bitrate,
    String variantLabel,
    int startSequenceNumber,
    int mediaSegmentCount,
    @NonNull Optional<ExactSegmentStarts> exactSegmentStarts,
    @NonNull Optional<Duration> seekPosition,
    @NonNull Optional<Duration> readFromLastKeyframePresentingAtOrBefore,
    @NonNull Optional<Duration> videoEnd,
    @NonNull Optional<SourceAudio> sourceAudio,
    @NonNull Optional<Duration> advertisedEnd) {

  public TranscodeRequest {
    if (encoderPreset == null && encodesVideo(transcodeDecision)) {
      throw new IllegalArgumentException("A video encode requires an encoder preset");
    }

    if (variantLabel == null) {
      variantLabel = "default";
    }

    if (attemptId == null) {
      attemptId = UUID.randomUUID();
    }

    var audio = transcodeDecision.audioDecision();
    if (audio != null && audio.channelLayout().isPresent() && sourceAudio.isEmpty()) {
      throw new IllegalArgumentException(
          "An audio encode in a named layout requires the chosen audio stream's facts");
    }

    if (advertisedEnd.isEmpty() && holdsOrPads(transcodeDecision)) {
      throw new IllegalArgumentException(
          "Holding the last frame or padding with silence requires the advertised end");
    }

    if (holdsLastFrame(transcodeDecision) && encodesARendition(transcodeDecision)) {
      throw new IllegalArgumentException(
          "An encode that holds its last frame delivers copied audio renditions only");
    }

    if (burnsInASubtitle(transcodeDecision) && !encodesVideo(transcodeDecision)) {
      throw new IllegalArgumentException(
          "Burning in a subtitle requires a mode that encodes the video");
    }
  }

  public static TranscodeRequestBuilder builder() {
    return new TranscodeRequestBuilder()
        .exactSegmentStarts(Optional.empty())
        .seekPosition(Optional.empty())
        .readFromLastKeyframePresentingAtOrBefore(Optional.empty())
        .videoEnd(Optional.empty())
        .outputFrameRate(Optional.empty())
        .sourceAudio(Optional.empty())
        .advertisedEnd(Optional.empty());
  }

  /**
   * The media segments' intervals: the job's exact segment starts, whose last segment ends at the
   * advertised end when the job carries one, or the plain grid when it carries no exact starts.
   */
  SegmentIntervals segmentIntervals() {
    var intervals =
        exactSegmentStarts
            .map(starts -> SegmentIntervals.onExactStarts(targetSegmentDuration, starts))
            .orElseGet(() -> SegmentIntervals.onPlainGrid(targetSegmentDuration));
    return advertisedEnd.map(intervals::withAdvertisedEnd).orElse(intervals);
  }

  private static boolean holdsOrPads(TranscodeDecision decision) {
    var audio = decision.audioDecision();
    var padsARendition =
        decision.renditions().stream()
            .anyMatch(rendition -> rendition.decision().padsWithSilenceToAdvertisedEnd());
    return holdsLastFrame(decision)
        || padsARendition
        || (audio != null && audio.padsWithSilenceToAdvertisedEnd());
  }

  private static boolean holdsLastFrame(TranscodeDecision decision) {
    return decision.videoDecision() instanceof VideoDecision.Encode encode
        && encode.holdsLastFrameToAdvertisedEnd();
  }

  private static boolean encodesARendition(TranscodeDecision decision) {
    return decision.renditions().stream().anyMatch(AudioRendition::encodes);
  }

  private static boolean burnsInASubtitle(TranscodeDecision decision) {
    return decision.videoDecision() instanceof VideoDecision.Encode encode
        && encode.burnedInSubtitle().isPresent();
  }

  private static boolean encodesVideo(TranscodeDecision decision) {
    var mode = decision.transcodeMode();
    return mode != null && mode.encodesVideo();
  }
}
