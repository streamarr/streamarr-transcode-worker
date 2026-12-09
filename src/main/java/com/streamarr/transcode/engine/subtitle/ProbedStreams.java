package com.streamarr.transcode.engine.subtitle;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import lombok.Builder;
import lombok.NonNull;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;

/** The streams and times of a file, as ffprobe lists them in JSON. */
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

  /**
   * Where the file's media time starts on its streams' clock, from {@code format.start_time}, in
   * microseconds rounded half up; empty unless it is a string holding a decimal number of seconds.
   */
  static OptionalLong startMicros(byte @NonNull [] json) {
    return micros(tree(json).path("format").path("start_time"));
  }

  /**
   * The time of the first packet that a packet listing holds, in microseconds; empty without one.
   */
  static OptionalLong firstPacketMicros(byte @NonNull [] json) {
    return micros(tree(json).path("packets").path(0).path("pts_time"));
  }

  // ffprobe writes a time as a string of seconds, and "N/A" for a time it does not know.
  private static OptionalLong micros(JsonNode seconds) {
    if (!seconds.isString()) {
      return OptionalLong.empty();
    }

    try {
      var micros = new BigDecimal(seconds.stringValue("")).movePointRight(6);
      return OptionalLong.of(micros.setScale(0, RoundingMode.HALF_UP).longValueExact());
    } catch (NumberFormatException | ArithmeticException _) {
      return OptionalLong.empty();
    }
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
