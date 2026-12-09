package com.streamarr.transcode.worker;

import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;

import build.buf.gen.streamarr.transcode.v1.MediaSourceRef;
import build.buf.gen.streamarr.transcode.v1.StartSubtitleExtractionCommand;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionFailure;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionTrack;
import build.buf.gen.streamarr.transcode.v1.VideoStreamCaptions;
import com.streamarr.transcode.engine.subtitle.SubtitleExtractionLimits;
import com.streamarr.transcode.engine.subtitle.SubtitleExtractionRequest;
import com.streamarr.transcode.engine.subtitle.SubtitleSource;
import com.streamarr.transcode.engine.subtitle.SubtitleTrackRequest;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Translates a start command's subtitle extraction request into the engine's request, or refuses
 * the attempt by the rules of streamarr/streamarr-server#60. Each source resolves under its source
 * namespace; one that does not resolve reaches the engine as absent, and the engine fails its
 * tracks as unavailable.
 */
@Slf4j
@RequiredArgsConstructor
final class WorkerSubtitleExtractionMapper {

  private static final int TEXT_SUBTITLES_VERSION = 1;
  private static final int CAPTIONS_VERSION = 2;
  private static final int PGS_VERSION = 3;

  /**
   * The subtitle extraction versions whose rules the worker follows; version 2 adds captions,
   * version 3 PGS tracks.
   */
  static final List<Integer> SUBTITLE_EXTRACTION_VERSIONS =
      List.of(TEXT_SUBTITLES_VERSION, CAPTIONS_VERSION, PGS_VERSION);

  private static final UUID NIL = new UUID(0, 0);

  @NonNull private final WorkerMediaSourceResolver sources;

  /** The engine's request for the attempt, or the failure that refuses it. */
  sealed interface Mapping {

    record Mapped(@NonNull SubtitleExtractionRequest request) implements Mapping {}

    record Refused(@NonNull SubtitleExtractionFailure failure) implements Mapping {}
  }

  Mapping map(
      @NonNull StartSubtitleExtractionCommand command, @NonNull SubtitleExtractionLimits limits) {
    var request = command.getRequest();
    // A later version may change any other rule, so the version decides first.
    var version = request.getSubtitleExtractionVersion();
    if (version == 0) {
      return refused(SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_INVALID_REQUEST);
    }

    if (!SUBTITLE_EXTRACTION_VERSIONS.contains(version)) {
      return refused(SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_UNSUPPORTED_VERSION);
    }

    var attemptId = fromProto(request.getSubtitleExtractionAttemptId());
    if (attemptId.equals(NIL)
        || !request.hasSource()
        || !holdsTracksWithin(request.getTracksList(), limits.trackLimit())
        || sharesASource(request.getTracksList())) {
      return refused(SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_INVALID_REQUEST);
    }

    var tracks = new ArrayList<SubtitleTrackRequest>();
    for (var track : request.getTracksList()) {
      var source = sourceOf(track, version);
      if (source.isEmpty()) {
        return refused(SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_INVALID_REQUEST);
      }

      tracks.add(
          SubtitleTrackRequest.builder()
              .source(source.get())
              .language(track.hasLanguage() ? Optional.of(track.getLanguage()) : Optional.empty())
              .rightToLeft(track.getRightToLeft())
              .build());
    }

    return new Mapping.Mapped(
        SubtitleExtractionRequest.builder()
            .attemptId(attemptId)
            .mediaFile(resolved(request.getSource()))
            .tracks(tracks)
            .limits(limits)
            .extractsPgsTracks(version >= PGS_VERSION)
            .build());
  }

  private static Mapping refused(SubtitleExtractionFailure failure) {
    return new Mapping.Refused(failure);
  }

  // Each limit is a count, so a limit of 0 allows no track.
  private static boolean holdsTracksWithin(List<SubtitleExtractionTrack> tracks, long trackLimit) {
    return !tracks.isEmpty() && tracks.size() <= trackLimit;
  }

  // Two tracks share a source when everything but their language and direction is equal.
  private static boolean sharesASource(List<SubtitleExtractionTrack> tracks) {
    var sources =
        tracks.stream()
            .map(track -> track.toBuilder().clearLanguage().clearRightToLeft().build())
            .distinct()
            .count();
    return sources < tracks.size();
  }

  // Empty when the track names no source that the request's version knows.
  private Optional<SubtitleSource> sourceOf(SubtitleExtractionTrack track, int version) {
    return switch (track.getTrackSourceCase()) {
      case STREAM_INDEX -> Optional.of(new SubtitleSource.MediaStream(track.getStreamIndex()));
      case SUBTITLE_FILE ->
          Optional.of(new SubtitleSource.SubtitleFile(resolved(track.getSubtitleFile())));
      case VIDEO_STREAM_CAPTIONS -> captionsOf(track.getVideoStreamCaptions(), version);
      case TRACKSOURCE_NOT_SET -> Optional.empty();
    };
  }

  // Version 1 knows no captions, and a caption track names the video stream that carries them.
  private static Optional<SubtitleSource> captionsOf(VideoStreamCaptions captions, int version) {
    if (version < CAPTIONS_VERSION || !captions.hasVideoStreamIndex()) {
      return Optional.empty();
    }

    return Optional.of(new SubtitleSource.VideoStreamCaptions(captions.getVideoStreamIndex()));
  }

  private Optional<Path> resolved(MediaSourceRef source) {
    try {
      return Optional.of(sources.resolve(source));
    } catch (WorkerJobException exception) {
      log.warn(
          "Subtitle extraction cannot resolve source namespace {} key {}",
          fromProto(source.getSourceNamespaceId()),
          source.getRelativeKey(),
          exception);
      return Optional.empty();
    }
  }
}
