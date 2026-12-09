package com.streamarr.transcode.worker;

import static build.buf.gen.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_ASS;
import static build.buf.gen.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_PGS;
import static build.buf.gen.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_SUBRIP;
import static build.buf.gen.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_WEBVTT;
import static build.buf.gen.streamarr.transcode.v1.SubtitleFontFailure.SUBTITLE_FONT_FAILURE_TOO_LARGE;
import static build.buf.gen.streamarr.transcode.v1.SubtitleFontFailure.SUBTITLE_FONT_FAILURE_UNREADABLE;
import static build.buf.gen.streamarr.transcode.v1.SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_DOCUMENT_TOO_LARGE;
import static build.buf.gen.streamarr.transcode.v1.SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_EXTRACTION_FAILED;
import static build.buf.gen.streamarr.transcode.v1.SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC;
import static build.buf.gen.streamarr.transcode.v1.SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_NOT_A_SUBTITLE_STREAM;
import static build.buf.gen.streamarr.transcode.v1.SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_SOURCE_UNAVAILABLE;
import static build.buf.gen.streamarr.transcode.v1.SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_UNSUPPORTED_CODEC;
import static java.nio.charset.StandardCharsets.UTF_8;

import build.buf.gen.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import build.buf.gen.streamarr.transcode.v1.SubtitleDocumentFormat;
import build.buf.gen.streamarr.transcode.v1.SubtitleDocumentMetadata;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionAttemptResult;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionFailure;
import build.buf.gen.streamarr.transcode.v1.SubtitleFontFailure;
import build.buf.gen.streamarr.transcode.v1.SubtitleTrackFailure;
import build.buf.gen.streamarr.transcode.v1.SubtitleTrackResults;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnsafeByteOperations;
import com.streamarr.transcode.engine.subtitle.ExtractedPgsTrack;
import com.streamarr.transcode.engine.subtitle.ExtractedSubtitleFont;
import com.streamarr.transcode.engine.subtitle.ExtractedSubtitleTrack;
import com.streamarr.transcode.engine.subtitle.FailedSubtitleFont;
import com.streamarr.transcode.engine.subtitle.FailedSubtitleTrack;
import com.streamarr.transcode.engine.subtitle.OriginalSubtitleDocument;
import com.streamarr.transcode.engine.subtitle.OriginalSubtitleDocument.OriginalSubtitleFormat;
import com.streamarr.transcode.engine.subtitle.SubtitleExtraction;
import com.streamarr.transcode.engine.subtitle.SubtitleFont;
import com.streamarr.transcode.engine.subtitle.SubtitleFontFailureReason;
import com.streamarr.transcode.engine.subtitle.SubtitleTrackFailureReason;
import com.streamarr.transcode.engine.subtitle.SubtitleTrackResult;
import io.grpc.StatusException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;
import lombok.NonNull;

/**
 * The frames of a subtitle extraction attempt's report call that follow its metadata
 * (streamarr/streamarr-server#60): each document and each font as a header and then the chunks of
 * its bytes, and the result last.
 */
final class SubtitleReportFrames {

  private SubtitleReportFrames() {}

  /** Writes one frame of the call. */
  @FunctionalInterface
  interface FrameWriter {
    void write(ReportSubtitleExtractionAttemptRequest frame)
        throws InterruptedException, StatusException;
  }

  /**
   * Writes the report's frames in order, each chunk holding at least 1 and at most {@code
   * chunkBytes} bytes.
   *
   * @return the bytes of every chunk written, which the server's answer states as accepted
   */
  static long write(@NonNull SubtitleReport report, int chunkBytes, @NonNull FrameWriter writer)
      throws InterruptedException, StatusException {
    return switch (report) {
      case SubtitleReport.Extracted(var extraction) ->
          extracted(extraction, new Frames(chunkBytes, writer));
      case SubtitleReport.Failed(var failure) -> failed(failure, writer);
    };
  }

  // A failed attempt carries no document and no font.
  private static long failed(SubtitleExtractionFailure failure, FrameWriter writer)
      throws InterruptedException, StatusException {
    writer.write(
        ReportSubtitleExtractionAttemptRequest.newBuilder()
            .setResult(SubtitleExtractionAttemptResult.newBuilder().setFailure(failure).build())
            .build());
    return 0L;
  }

  private static long extracted(SubtitleExtraction extraction, Frames frames)
      throws InterruptedException, StatusException {
    var tracks = extraction.tracks();
    var sent = 0L;
    for (var index = 0; index < tracks.size(); index++) {
      sent += trackDocuments(tracks.get(index), index, frames);
    }

    for (var font : extraction.fonts()) {
      sent += font(font, frames);
    }

    frames.send(resultFrame(tracks));
    return sent;
  }

  // A track's documents in the report's order: its WebVTT document, then its original document.
  private static long trackDocuments(SubtitleTrackResult result, int trackIndex, Frames frames)
      throws InterruptedException, StatusException {
    return switch (result) {
      case ExtractedSubtitleTrack(var webVttDocument, var original, _, _, _, _) ->
          writeDocument(
                  new Document(trackIndex, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, webVttDocument), frames)
              + writeOriginalDocument(original, trackIndex, frames);
      case ExtractedPgsTrack(var supDocument) -> writePgsDocument(trackIndex, supDocument, frames);
      case FailedSubtitleTrack(_, _) -> 0L;
    };
  }

  // A PGS track's SUP document is binary, written as FFmpeg wrote it; an empty one writes no frame.
  private static long writePgsDocument(int trackIndex, ByteBuffer supDocument, Frames frames)
      throws InterruptedException, StatusException {
    if (supDocument.remaining() == 0) {
      return 0L;
    }

    frames.send(
        ReportSubtitleExtractionAttemptRequest.newBuilder()
            .setDocument(
                SubtitleDocumentMetadata.newBuilder()
                    .setTrackIndex(trackIndex)
                    .setFormat(SUBTITLE_DOCUMENT_FORMAT_PGS)
                    .setContentLengthBytes(supDocument.remaining())
                    .build())
            .build());
    return frames.chunks(supDocument);
  }

  private static long writeOriginalDocument(
      Optional<OriginalSubtitleDocument> original, int trackIndex, Frames frames)
      throws InterruptedException, StatusException {
    if (original.isEmpty()) {
      return 0L;
    }

    var document = original.orElseThrow();
    return writeDocument(
        new Document(trackIndex, formatOf(document.format()), document.text()), frames);
  }

  // A document whose text encodes to no byte writes no frame at all.
  private static long writeDocument(Document document, Frames frames)
      throws InterruptedException, StatusException {
    var bytes = document.text().getBytes(UTF_8);
    if (bytes.length == 0) {
      return 0L;
    }

    frames.send(
        ReportSubtitleExtractionAttemptRequest.newBuilder()
            .setDocument(
                SubtitleDocumentMetadata.newBuilder()
                    .setTrackIndex(document.trackIndex())
                    .setFormat(document.format())
                    .setContentLengthBytes(bytes.length)
                    .build())
            .build());
    return frames.chunks(bytes);
  }

  private static long font(SubtitleFont font, Frames frames)
      throws InterruptedException, StatusException {
    return switch (font.result()) {
      case ExtractedSubtitleFont(var content) -> deliveredFont(font, content, frames);
      case FailedSubtitleFont(var reason, _) -> failedFont(font, reason, frames);
    };
  }

  private static long deliveredFont(SubtitleFont font, ByteBuffer content, Frames frames)
      throws InterruptedException, StatusException {
    frames.send(
        ReportSubtitleExtractionAttemptRequest.newBuilder()
            .setFont(fontHeader(font).setContentLengthBytes(content.remaining()).build())
            .build());
    return frames.chunks(content);
  }

  private static long failedFont(SubtitleFont font, SubtitleFontFailureReason reason, Frames frames)
      throws InterruptedException, StatusException {
    frames.send(
        ReportSubtitleExtractionAttemptRequest.newBuilder()
            .setFont(fontHeader(font).setFailure(fontFailure(reason)).build())
            .build());
    return 0L;
  }

  // The font's header names its file name and media type only when the engine states them.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static build.buf.gen.streamarr.transcode.v1.SubtitleFont.Builder fontHeader(
      SubtitleFont font) {
    var header = build.buf.gen.streamarr.transcode.v1.SubtitleFont.newBuilder();
    header.setStreamIndex(font.streamIndex());
    font.fileName().ifPresent(header::setFileName);
    font.mediaType().ifPresent(header::setMediaType);
    return header;
  }

  // The result comes last: one track result for each track of the extraction, in its order.
  private static ReportSubtitleExtractionAttemptRequest resultFrame(
      List<SubtitleTrackResult> tracks) {
    var results = tracks.stream().map(SubtitleReportFrames::trackResult).toList();
    return ReportSubtitleExtractionAttemptRequest.newBuilder()
        .setResult(
            SubtitleExtractionAttemptResult.newBuilder()
                .setTracks(SubtitleTrackResults.newBuilder().addAllTracks(results).build())
                .build())
        .build();
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static build.buf.gen.streamarr.transcode.v1.SubtitleTrackResult trackResult(
      SubtitleTrackResult result) {
    return switch (result) {
      case ExtractedSubtitleTrack(
              _,
              _,
              var cueCount,
              var lostNotUtf8,
              var lostAssDrawing,
              var lostOther) ->
          build.buf.gen.streamarr.transcode.v1.SubtitleTrackResult.newBuilder()
              .setExtracted(
                  build.buf.gen.streamarr.transcode.v1.ExtractedSubtitleTrack.newBuilder()
                      .setCueCount(cueCount)
                      .setLostNotUtf8LineCount(lostNotUtf8)
                      .setLostAssDrawingLineCount(lostAssDrawing)
                      .setLostOtherLineCount(lostOther)
                      .build())
              .build();
      case ExtractedPgsTrack _ ->
          build.buf.gen.streamarr.transcode.v1.SubtitleTrackResult.newBuilder()
              .setExtracted(
                  build.buf.gen.streamarr.transcode.v1.ExtractedSubtitleTrack.getDefaultInstance())
              .build();
      case FailedSubtitleTrack(var reason, _) ->
          build.buf.gen.streamarr.transcode.v1.SubtitleTrackResult.newBuilder()
              .setFailure(trackFailure(reason))
              .build();
    };
  }

  private static SubtitleTrackFailure trackFailure(SubtitleTrackFailureReason reason) {
    return switch (reason) {
      case SOURCE_UNAVAILABLE -> SUBTITLE_TRACK_FAILURE_SOURCE_UNAVAILABLE;
      case NOT_A_SUBTITLE_STREAM -> SUBTITLE_TRACK_FAILURE_NOT_A_SUBTITLE_STREAM;
      case IMAGE_SUBTITLE_CODEC -> SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC;
      case UNSUPPORTED_CODEC -> SUBTITLE_TRACK_FAILURE_UNSUPPORTED_CODEC;
      case EXTRACTION_FAILED -> SUBTITLE_TRACK_FAILURE_EXTRACTION_FAILED;
      case DOCUMENT_TOO_LARGE -> SUBTITLE_TRACK_FAILURE_DOCUMENT_TOO_LARGE;
    };
  }

  private static SubtitleFontFailure fontFailure(SubtitleFontFailureReason reason) {
    return switch (reason) {
      case TOO_LARGE -> SUBTITLE_FONT_FAILURE_TOO_LARGE;
      case UNREADABLE -> SUBTITLE_FONT_FAILURE_UNREADABLE;
    };
  }

  private static SubtitleDocumentFormat formatOf(OriginalSubtitleFormat format) {
    return switch (format) {
      case SUBRIP -> SUBTITLE_DOCUMENT_FORMAT_SUBRIP;
      case ASS -> SUBTITLE_DOCUMENT_FORMAT_ASS;
    };
  }

  /**
   * The report call's frames through one writer, at one chunk size; each chunk wraps the bytes it
   * carries, so sending a document or font copies no byte.
   */
  private record Frames(int chunkBytes, @NonNull FrameWriter writer) {

    void send(ReportSubtitleExtractionAttemptRequest frame)
        throws InterruptedException, StatusException {
      writer.write(frame);
    }

    // Each offset advances by the chunk just sent, so it never passes the length and never wraps.
    long chunks(byte[] bytes) throws InterruptedException, StatusException {
      var offset = 0;
      while (offset < bytes.length) {
        var length = Math.min(chunkBytes, bytes.length - offset);
        send(dataFrame(UnsafeByteOperations.unsafeWrap(bytes, offset, length)));
        offset += length;
      }

      return offset;
    }

    long chunks(ByteBuffer content) throws InterruptedException, StatusException {
      var length = content.remaining();
      var offset = 0;
      while (offset < length) {
        var chunk = Math.min(chunkBytes, length - offset);
        send(dataFrame(UnsafeByteOperations.unsafeWrap(content.slice(offset, chunk))));
        offset += chunk;
      }

      return offset;
    }

    private ReportSubtitleExtractionAttemptRequest dataFrame(ByteString data) {
      return ReportSubtitleExtractionAttemptRequest.newBuilder().setData(data).build();
    }
  }

  /** One document of the report: its track's position, its format, and its text. */
  private record Document(
      int trackIndex, @NonNull SubtitleDocumentFormat format, @NonNull String text) {}
}
