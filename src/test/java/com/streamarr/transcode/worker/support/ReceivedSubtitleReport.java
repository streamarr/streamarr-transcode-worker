package com.streamarr.transcode.worker.support;

import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import build.buf.gen.streamarr.transcode.v1.SubtitleDocumentMetadata;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionAttemptReportMetadata;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionAttemptResult;
import build.buf.gen.streamarr.transcode.v1.SubtitleFont;
import com.google.protobuf.ByteString;
import java.util.ArrayList;
import java.util.List;

/**
 * A subtitle extraction attempt's report call as the server reads it
 * (streamarr/streamarr-server#60): the metadata first, then each document and each font as a header
 * followed by its chunks, and the result last. Decoding asserts that order and that each header's
 * stated length is the length of its chunks.
 */
public record ReceivedSubtitleReport(
    SubtitleExtractionAttemptReportMetadata metadata,
    List<Document> documents,
    List<Font> fonts,
    SubtitleExtractionAttemptResult result) {

  public ReceivedSubtitleReport {
    documents = List.copyOf(documents);
    fonts = List.copyOf(fonts);
  }

  /** A document's header and the bytes of its chunks, joined. */
  public record Document(SubtitleDocumentMetadata header, ByteString content) {

    public String text() {
      return content.toStringUtf8();
    }
  }

  /** A font's header and the bytes of its chunks, joined; a failed font has none. */
  public record Font(SubtitleFont header, ByteString content) {}

  /** Decodes the frames of one report call, in the order the worker sent them. */
  public static ReceivedSubtitleReport of(List<ReportSubtitleExtractionAttemptRequest> frames) {
    assertThat(frames).as("the report call's frames").hasSizeGreaterThanOrEqualTo(2);
    assertThat(frames.getFirst().hasMetadata()).as("the first frame is the metadata").isTrue();
    assertThat(frames.getLast().hasResult()).as("the last frame is the result").isTrue();
    var decoder = new Decoder();
    frames.subList(1, frames.size() - 1).forEach(decoder::read);
    decoder.finish();
    return new ReceivedSubtitleReport(
        frames.getFirst().getMetadata(),
        decoder.documents,
        decoder.fonts,
        frames.getLast().getResult());
  }

  private static final class Decoder {

    private final List<Document> documents = new ArrayList<>();
    private final List<Font> fonts = new ArrayList<>();
    private SubtitleDocumentMetadata document;
    private SubtitleFont font;
    private ByteString content = ByteString.EMPTY;

    private void read(ReportSubtitleExtractionAttemptRequest frame) {
      switch (frame.getFrameCase()) {
        case DOCUMENT -> {
          finish();
          document = frame.getDocument();
        }
        case FONT -> {
          finish();
          font = frame.getFont();
        }
        case DATA -> {
          assertThat(document != null || font != null).as("a chunk follows a header").isTrue();
          content = content.concat(frame.getData());
        }
        default ->
            throw new AssertionError(
                "A frame between the metadata and the result is " + frame.getFrameCase());
      }
    }

    private void finish() {
      if (document != null) {
        assertThat((long) content.size())
            .as("the chunks of the document of track %d", document.getTrackIndex())
            .isEqualTo(document.getContentLengthBytes());
        documents.add(new Document(document, content));
      }

      if (font != null) {
        assertThat((long) content.size())
            .as("the chunks of the font of stream %d", font.getStreamIndex())
            .isEqualTo(font.hasContentLengthBytes() ? font.getContentLengthBytes() : 0);
        fonts.add(new Font(font, content));
      }

      document = null;
      font = null;
      content = ByteString.EMPTY;
    }
  }
}
