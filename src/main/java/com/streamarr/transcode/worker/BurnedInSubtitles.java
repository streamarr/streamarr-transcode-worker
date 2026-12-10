package com.streamarr.transcode.worker;

import build.buf.gen.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.engine.BurnedInSubtitle;
import com.streamarr.transcode.engine.ImageSubtitleFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;

// Translates the image subtitle that a job burns in (ADR 0097) into the engine's, and refuses one
// that the worker cannot burn in. Domain and protobuf contracts intentionally share simple names.
final class BurnedInSubtitles {

  private BurnedInSubtitles() {}

  /** The formats as the worker advertises them when it registers. */
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  static List<build.buf.gen.streamarr.transcode.v1.ImageSubtitleFormat> advertised(
      Set<ImageSubtitleFormat> formats) {
    return formats.stream().sorted().map(BurnedInSubtitles::toProto).toList();
  }

  /**
   * The subtitle that the job burns in; empty for a job that burns in none.
   *
   * @param burnedInFormats the formats that the worker advertises
   * @throws InvalidJobSpecificationException when the burned-in subtitle names no stream, the job's
   *     video stream, no format, or a format that the worker does not advertise
   */
  static Optional<BurnedInSubtitle> of(
      TranscodeDecision decision, Set<ImageSubtitleFormat> burnedInFormats) {
    if (!decision.hasBurnedInSubtitle()) {
      return Optional.empty();
    }

    var subtitle = decision.getBurnedInSubtitle();
    if (!subtitle.hasStreamIndex() || subtitle.getStreamIndex() < 0) {
      throw new InvalidJobSpecificationException(
          "The burned-in subtitle requires a stream index in FFmpeg's nonnegative integer range");
    }

    if (decision.getVideo().getStreamIndex() == subtitle.getStreamIndex()) {
      throw new InvalidJobSpecificationException(
          "The burned-in subtitle names the job's video stream");
    }

    var format = of(subtitle.getFormat());
    if (!burnedInFormats.contains(format)) {
      throw new InvalidJobSpecificationException(
          "The worker does not advertise burn-in of " + format);
    }

    return Optional.of(new BurnedInSubtitle(subtitle.getStreamIndex()));
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static ImageSubtitleFormat of(
      build.buf.gen.streamarr.transcode.v1.ImageSubtitleFormat format) {
    return switch (format) {
      case IMAGE_SUBTITLE_FORMAT_PGS -> ImageSubtitleFormat.PGS;
      case IMAGE_SUBTITLE_FORMAT_VOBSUB -> ImageSubtitleFormat.VOBSUB;
      case IMAGE_SUBTITLE_FORMAT_DVB -> ImageSubtitleFormat.DVB;
      case IMAGE_SUBTITLE_FORMAT_UNSPECIFIED, UNRECOGNIZED ->
          throw new InvalidJobSpecificationException(
              "The burned-in subtitle names no image subtitle format that the worker knows");
    };
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static build.buf.gen.streamarr.transcode.v1.ImageSubtitleFormat toProto(
      ImageSubtitleFormat format) {
    return switch (format) {
      case PGS ->
          build.buf.gen.streamarr.transcode.v1.ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_PGS;
      case VOBSUB ->
          build.buf.gen.streamarr.transcode.v1.ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_VOBSUB;
      case DVB ->
          build.buf.gen.streamarr.transcode.v1.ImageSubtitleFormat.IMAGE_SUBTITLE_FORMAT_DVB;
    };
  }
}
