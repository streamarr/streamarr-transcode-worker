package com.streamarr.transcode.engine.subtitle;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import lombok.Builder;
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
        ProbedStream.builder()
            .index(index.intValue())
            .codecType(stream.path("codec_type").stringValue(""))
            .codecName(stream.path("codec_name").stringValue(""))
            .extradataSize(extradataSize(stream.path("extradata_size")))
            .fileName(tag(stream, "filename"))
            .mediaType(tag(stream, "mimetype"))
            .build());
  }

  // A string such as "3000" or a number such as 2.5 states no integer length.
  private static OptionalLong extradataSize(JsonNode extradata) {
    if (!extradata.isInt()) {
      return OptionalLong.empty();
    }

    return OptionalLong.of(extradata.longValue());
  }

  private static Optional<String> tag(JsonNode stream, String name) {
    var tags = stream.path("tags");
    if (!tags.isObject()) {
      return Optional.empty();
    }

    var member = tags.path(name);
    if (!member.isString()) {
      return Optional.empty();
    }

    return Optional.of(member.stringValue(""));
  }

  /**
   * One stream of a media file, by its ffprobe index.
   *
   * @param extradataSize the stream's extradata length, which is an attachment's own length
   * @param fileName an attachment's file name tag
   * @param mediaType an attachment's media type tag
   */
  @Builder
  record ProbedStream(
      int index,
      @NonNull String codecType,
      @NonNull String codecName,
      @NonNull OptionalLong extradataSize,
      @NonNull Optional<String> fileName,
      @NonNull Optional<String> mediaType) {}
}
