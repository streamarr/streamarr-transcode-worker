package com.streamarr.transcode.engine.subtitle;

import java.util.List;
import java.util.Optional;
import lombok.NonNull;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;

/** The streams of a media file, as ffprobe lists them in JSON. */
final class ProbedStreams {

  private static final ObjectMapper JSON = new ObjectMapper();

  private ProbedStreams() {}

  /**
   * The streams in the order ffprobe lists them; empty when the JSON is malformed or lists no
   * {@code streams} array. A stream without an integer index is left out, and a missing codec type
   * or name reads as an empty string.
   */
  static Optional<List<ProbedStream>> read(byte @NonNull [] json) {
    var streams = tree(json).path("streams");
    if (!streams.isArray()) {
      return Optional.empty();
    }

    return Optional.of(
        streams.valueStream().map(ProbedStreams::streamOf).flatMap(Optional::stream).toList());
  }

  private static JsonNode tree(byte[] json) {
    try {
      return JSON.readTree(json);
    } catch (JacksonException _) {
      return MissingNode.getInstance();
    }
  }

  private static Optional<ProbedStream> streamOf(JsonNode stream) {
    var index = stream.path("index");
    if (!index.isInt()) {
      return Optional.empty();
    }

    return Optional.of(
        new ProbedStream(
            index.intValue(),
            stream.path("codec_type").stringValue(""),
            stream.path("codec_name").stringValue("")));
  }

  /** One stream of a media file, by its ffprobe index. */
  record ProbedStream(int index, @NonNull String codecType, @NonNull String codecName) {}
}
