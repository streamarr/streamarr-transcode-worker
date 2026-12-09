package com.streamarr.transcode.probe;

import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.ProbeAttemptResult;
import build.buf.gen.streamarr.transcode.v1.ProbeMediaInfo;
import build.buf.gen.streamarr.transcode.v1.ProbeRequest;
import build.buf.gen.streamarr.transcode.v1.ProbeStreamInfo;
import com.streamarr.transcode.fakes.EndlessOutputProcess;
import com.streamarr.transcode.fakes.ScriptedProcess;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.NonNull;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Probes with ffprobe output that the pinned worker image recorded into {@code
 * src/test/resources/probe}, or with output a test writes itself. The request asks for a packet
 * scan, which finds no packets. By default the probe reads an empty source file, so its own reads
 * of the container find nothing.
 */
final class RecordedFfprobe {

  private static final Path SOURCE = emptySource();
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final int NARROWEST_READ = 3;
  private static final int WIDER_READ_FACTOR = 4;
  private static final Properties READ_ENTRIES = readEntries();
  private static final String KEYFRAME_ENTRIES =
      "frame=stream_index:frame_side_data=side_data_type";

  /**
   * The packet count of each recording whose first-frames read stopped past {@link #NARROWEST_READ}
   * packets, from {@code src/test/resources/probe/frames-kept-reads.csv}.
   */
  private static final Map<String, Integer> KEPT_FRAMES_READS = keptFramesReads();

  private RecordedFfprobe() {}

  private static Path emptySource() {
    try {
      var source = Files.createTempFile("recorded-ffprobe-source", ".media");
      source.toFile().deleteOnExit();
      return source;
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  static ProbeMediaInfo probeFixture(String fixture) {
    return probe(recordedAnswers(fixture).build());
  }

  /**
   * The answers that the pinned worker image recorded for the fixture, for a test to customize. A
   * recording whose first-frames read stopped past 3 packets prints no frame for the narrower
   * reads, so the probe widens its read as it widened when the image recorded it.
   */
  static Answers.AnswersBuilder recordedAnswers(String fixture) {
    return Answers.builder()
        .ffprobeOutput(fixture(fixture))
        .packetLines(packets(fixture))
        .prerollPackets(KEPT_FRAMES_READS.getOrDefault(fixture, NARROWEST_READ) / WIDER_READ_FACTOR)
        .firstFrames(recordedFirstFrames(fixture))
        .firstPackets(recordedFirstPackets(fixture));
  }

  static ProbeStreamInfo streamOf(String fixture, int index) {
    return probeFixture(fixture).getStreamsList().stream()
        .filter(stream -> stream.getIndex() == index)
        .findFirst()
        .orElseThrow(() -> new AssertionError(fixture + " has no stream " + index));
  }

  static ProbeMediaInfo probeOutput(String ffprobeOutput) {
    return probeOutput(ffprobeOutput, "");
  }

  /**
   * Probes with the given ffprobe output, and answers the frame-rate rule's packet scan with the
   * given packet lines.
   */
  static ProbeMediaInfo probeOutput(String ffprobeOutput, String packetLines) {
    return probe(Answers.builder().ffprobeOutput(ffprobeOutput).packetLines(packetLines).build());
  }

  /** Probes with the answers that the scripted ffprobe gives, and expects the probe to succeed. */
  static ProbeMediaInfo probe(Answers answers) {
    var result = probeResult(answers);
    assertThat(result.hasMedia()).as("the probe succeeds").isTrue();
    return result.getMedia();
  }

  /**
   * What the scripted ffprobe prints. The first-frames read prints {@code firstFrames}, or fails
   * when the answers hold none, so that the probe reads no frames. A read of no more than {@code
   * prerollPackets} packets prints {@code prerollFrames}, by default no frame, as when an edit list
   * discards the first packets, and a first-frames read of more than {@code
   * failingReadsBeyondPackets} packets fails. A first-frames or first-packets read exits with
   * {@code firstFramesExitCode} or {@code firstPacketsExitCode} after it prints. Each of those
   * reads fails unless it asks for the stream that the first frames come from and for the entries
   * that {@code read-entries.properties} lists. The keyframe read of the first 1800 packets prints
   * {@code keyframes} and exits with {@code keyframesExitCode}, and fails without them or unless it
   * asks for the stream that the keyframes come from. The probe reads {@code source}, by default an
   * empty file.
   */
  @Builder
  record Answers(
      @NonNull String ffprobeOutput,
      String packetLines,
      Optional<String> firstFrames,
      int prerollPackets,
      Optional<String> prerollFrames,
      int firstFramesExitCode,
      Integer failingReadsBeyondPackets,
      Optional<String> firstPackets,
      int firstPacketsExitCode,
      Optional<String> keyframes,
      int keyframesExitCode,
      Path source) {

    Answers {
      source = source == null ? SOURCE : source;
      packetLines = packetLines == null ? "" : packetLines;
      failingReadsBeyondPackets =
          failingReadsBeyondPackets == null ? Integer.MAX_VALUE : failingReadsBeyondPackets;
      firstFrames = firstFrames == null ? Optional.empty() : firstFrames;
      prerollFrames = prerollFrames == null ? Optional.empty() : prerollFrames;
      firstPackets = firstPackets == null ? Optional.empty() : firstPackets;
      keyframes = keyframes == null ? Optional.empty() : keyframes;
    }

    static final class AnswersBuilder {
      AnswersBuilder firstFrames(String output) {
        this.firstFrames = Optional.of(output);
        return this;
      }

      private AnswersBuilder firstFrames(Optional<String> output) {
        this.firstFrames = output;
        return this;
      }

      /** What a first-frames read of no more than {@code prerollPackets} packets prints. */
      AnswersBuilder prerollFrames(String output) {
        this.prerollFrames = Optional.of(output);
        return this;
      }

      /**
       * What the first-packets read prints; without it, the read fails. A read of fewer packets
       * prints only the first of them.
       */
      AnswersBuilder firstPackets(String output) {
        this.firstPackets = Optional.of(output);
        return this;
      }

      private AnswersBuilder firstPackets(Optional<String> output) {
        this.firstPackets = output;
        return this;
      }

      /** What the keyframe read of the first 1800 packets prints; without it, the read fails. */
      AnswersBuilder keyframes(String output) {
        this.keyframes = Optional.of(output);
        return this;
      }

      private AnswersBuilder keyframes(Optional<String> output) {
        this.keyframes = output;
        return this;
      }
    }
  }

  static ProbeAttemptResult probeResult(String ffprobeOutput) {
    return probeResult(Answers.builder().ffprobeOutput(ffprobeOutput).build());
  }

  /** Probes with the given ffprobe output while the frame-rate scan prints packets forever. */
  static ProbeAttemptResult probeResultWithEndlessScan(
      String ffprobeOutput, IntFunction<String> packetLines) {
    return probeResultWithScan(ffprobeOutput, () -> new EndlessOutputProcess(packetLines));
  }

  /** Probes with the given ffprobe output while the given process runs the frame-rate scan. */
  static ProbeAttemptResult probeResultWithScan(
      String ffprobeOutput, Supplier<? extends Process> frameRateScan) {
    var executor =
        new FfprobeExecutor(
            new ObjectMapper(),
            command -> {
              if (isFrameRateScan(command.arguments())) {
                return frameRateScan.get();
              }

              if (isFirstFramesRead(command.arguments()) || isKeyframeRead(command.arguments())) {
                return failing();
              }

              var output =
                  switch (command.tool()) {
                    case FFPROBE -> answer(ffprobeOutput, command.arguments());
                    case FFMPEG -> "";
                  };
              return ScriptedProcess.builder()
                  .output(output.getBytes(StandardCharsets.UTF_8))
                  .build();
            });
    return executor.probe(SOURCE, request()).getResult();
  }

  /** Probes with the given ffprobe output while the frame-rate scan exits with the given code. */
  static ProbeAttemptResult probeResultWithScanExitCode(String ffprobeOutput, int exitCode) {
    var executor =
        new FfprobeExecutor(
            new ObjectMapper(),
            command -> {
              var isScan = isFrameRateScan(command.arguments());
              return ScriptedProcess.builder()
                  .output(isScan ? new byte[0] : ffprobeOutput.getBytes(StandardCharsets.UTF_8))
                  .exitCode(isScan ? exitCode : 0)
                  .build();
            });
    return executor.probe(SOURCE, request()).getResult();
  }

  static ProbeAttemptResult probeResult(Answers answers) {
    var chosenStream = answers.firstFrames().flatMap(RecordedFfprobe::streamIndexOf).orElse("0");
    var executor =
        new FfprobeExecutor(
            new ObjectMapper(),
            command -> {
              if (command.tool() == ProbeCommand.ProbeTool.FFMPEG) {
                return ScriptedProcess.builder().output(new byte[0]).build();
              }

              if (isFirstPacketsRead(command.arguments())) {
                return firstPacketsRead(answers, command.arguments(), chosenStream);
              }

              if (isKeyframeRead(command.arguments())) {
                return keyframeRead(answers, command.arguments(), chosenStream);
              }

              if (isFirstFramesRead(command.arguments())) {
                return firstFramesRead(answers, command.arguments(), chosenStream);
              }

              var output =
                  isFrameRateScan(command.arguments())
                      ? answers.packetLines()
                      : answer(answers.ffprobeOutput(), command.arguments());
              return printing(output, 0);
            });
    return executor.probe(answers.source(), request()).getResult();
  }

  private static Process firstFramesRead(
      Answers answers, List<String> arguments, String chosenStream) {
    var packets = packetsRead(arguments);
    if (!isRequested(arguments, chosenStream, "frames")
        || packets > answers.failingReadsBeyondPackets()) {
      return failing();
    }

    if (packets <= answers.prerollPackets()) {
      return printing(answers.prerollFrames().orElse("{\"frames\":[]}"), 0);
    }

    return answers
        .firstFrames()
        .map(frames -> printing(frames, answers.firstFramesExitCode()))
        .orElseGet(RecordedFfprobe::failing);
  }

  private static Process firstPacketsRead(
      Answers answers, List<String> arguments, String chosenStream) {
    if (!isRequested(arguments, chosenStream, "packets") || !arguments.contains("-show_data")) {
      return failing();
    }

    var count = packetsRead(arguments);
    return answers
        .firstPackets()
        .map(printed -> printing(firstOf(printed, count), answers.firstPacketsExitCode()))
        .orElseGet(RecordedFfprobe::failing);
  }

  // Only a read of the keyframes' stream over its first 1800 packets, printing each frame's side
  // data types, gets the scripted keyframes.
  private static Process keyframeRead(
      Answers answers, List<String> arguments, String chosenStream) {
    var keyframeStream = answers.keyframes().flatMap(RecordedFfprobe::streamIndexOf);
    if (!keyframeStream.orElse(chosenStream).equals(valueOf(arguments, "-select_streams"))
        || !"%+#1800".equals(valueOf(arguments, "-read_intervals"))
        || !KEYFRAME_ENTRIES.equals(valueOf(arguments, "-show_entries"))) {
      return failing();
    }

    return answers
        .keyframes()
        .map(frames -> printing(frames, answers.keyframesExitCode()))
        .orElseGet(RecordedFfprobe::failing);
  }

  private static boolean isKeyframeRead(List<String> arguments) {
    return Collections.indexOfSubList(arguments, List.of("-skip_frame", "nokey")) >= 0;
  }

  /** Whether a read asks for the chosen stream and for the entries that the recordings hold. */
  private static boolean isRequested(List<String> arguments, String chosenStream, String read) {
    return chosenStream.equals(valueOf(arguments, "-select_streams"))
        && READ_ENTRIES.getProperty(read).equals(valueOf(arguments, "-show_entries"));
  }

  /** The stream_index of the first frame that the read prints; empty when it prints none. */
  private static Optional<String> streamIndexOf(String frames) {
    try {
      var index = MAPPER.readTree(frames).path("frames").path(0).path("stream_index");
      return index.isIntegralNumber() ? Optional.of(index.asString()) : Optional.empty();
    } catch (JacksonException _) {
      return Optional.empty();
    }
  }

  private static Process printing(String output, int exitCode) {
    return ScriptedProcess.builder()
        .output(output.getBytes(StandardCharsets.UTF_8))
        .exitCode(exitCode)
        .build();
  }

  private static Process failing() {
    return ScriptedProcess.builder().output(new byte[0]).exitCode(1).build();
  }

  private static boolean isFrameRateScan(List<String> arguments) {
    return arguments.contains("packet=pts,dts,size,flags");
  }

  /** The printed packets as a read of only the first {@code count} packets prints them. */
  private static String firstOf(String printed, int count) {
    try {
      if (!(new ObjectMapper().readTree(printed) instanceof ObjectNode output)
          || !(output.path("packets") instanceof ArrayNode packets)
          || packets.size() <= count) {
        return printed;
      }

      var first = output.arrayNode();
      packets.valueStream().limit(count).forEach(first::add);
      return output.set("packets", first).toString();
    } catch (JacksonException _) {
      return printed;
    }
  }

  /** A read of the first packets' bytes: a read of a packet count whose entries name packets. */
  private static boolean isFirstPacketsRead(List<String> arguments) {
    return isCountedRead(arguments) && valueOf(arguments, "-show_entries").startsWith("packet=");
  }

  private static boolean isFirstFramesRead(List<String> arguments) {
    return isCountedRead(arguments) && valueOf(arguments, "-show_entries").startsWith("frame=");
  }

  private static boolean isCountedRead(List<String> arguments) {
    return valueOf(arguments, "-read_intervals").startsWith("%+#");
  }

  /** The packet count of a read's {@code %+#count} interval. */
  private static int packetsRead(List<String> arguments) {
    return Integer.parseInt(valueOf(arguments, "-read_intervals").substring("%+#".length()));
  }

  /** The argument after the option; empty when the arguments hold no such option. */
  private static String valueOf(List<String> arguments, String option) {
    var at = arguments.indexOf(option);
    return at < 0 ? "" : arguments.get(at + 1);
  }

  /**
   * The first-packets read that the pinned worker image recorded into {@code
   * src/test/resources/probe/packet-data}; none when the fixture has no recorded read.
   */
  static Optional<String> recordedFirstPackets(String fixture) {
    try (InputStream recorded =
        RecordedFfprobe.class.getResourceAsStream("/probe/packet-data/" + fixture + ".json")) {
      return recorded == null
          ? Optional.empty()
          : Optional.of(new String(recorded.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * The first-frames read that the pinned worker image recorded into {@code
   * src/test/resources/probe/frames}; none when the fixture has no recorded read.
   */
  static Optional<String> recordedFirstFrames(String fixture) {
    try (InputStream recorded =
        RecordedFfprobe.class.getResourceAsStream("/probe/frames/" + fixture + ".json")) {
      return recorded == null
          ? Optional.empty()
          : Optional.of(new String(recorded.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * What ffprobe prints for the arguments, given its output with -show_data for every stream:
   * extradata only with -show_data, and with -select_streams only the index and extradata of the
   * selected streams. V selects the video streams that are not attached pictures, and a the audio
   * streams. Output that is not JSON comes back unchanged.
   */
  private static String answer(String recorded, List<String> arguments) {
    JsonNode output;
    try {
      output = MAPPER.readTree(recorded);
    } catch (JacksonException _) {
      return recorded;
    }

    if (!(output instanceof ObjectNode answer)) {
      return recorded;
    }

    var selector = arguments.indexOf("-select_streams");
    if (selector < 0) {
      return withoutExtradataUnlessShown(answer, arguments.contains("-show_data")).toString();
    }

    var selected = MAPPER.createArrayNode();
    answer
        .path("streams")
        .valueStream()
        .filter(stream -> isSelected(stream, arguments.get(selector + 1)))
        .forEach(
            stream ->
                selected
                    .addObject()
                    .put("index", stream.path("index").asInt())
                    .setAll(
                        stream.has("extradata")
                            ? MAPPER
                                .createObjectNode()
                                .put("extradata", stream.path("extradata").asString())
                            : MAPPER.createObjectNode()));
    return MAPPER.createObjectNode().set("streams", selected).toString();
  }

  private static ObjectNode withoutExtradataUnlessShown(ObjectNode output, boolean shown) {
    if (!shown) {
      output.path("streams").forEach(stream -> ((ObjectNode) stream).remove("extradata"));
    }

    return output;
  }

  private static boolean isSelected(JsonNode stream, String selector) {
    var type = stream.path("codec_type").asString("");
    return switch (selector) {
      case "V" ->
          "video".equals(type) && stream.path("disposition").path("attached_pic").asInt() != 1;
      case "a" -> "audio".equals(type);
      default -> throw new AssertionError("an unexpected stream selector " + selector);
    };
  }

  /**
   * The frame-rate scan that the pinned worker image recorded into {@code
   * src/test/resources/probe/packets}; no packets when the fixture has no recorded scan.
   */
  static String packets(String fixture) {
    try (InputStream recorded =
        RecordedFfprobe.class.getResourceAsStream("/probe/packets/" + fixture + ".csv")) {
      return recorded == null ? "" : new String(recorded.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Properties readEntries() {
    try (InputStream entries =
        RecordedFfprobe.class.getResourceAsStream("/probe/read-entries.properties")) {
      assertThat(entries).as("the recordings' read entries").isNotNull();
      var properties = new Properties();
      properties.load(entries);
      return properties;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Map<String, Integer> keptFramesReads() {
    try (InputStream reads =
        RecordedFfprobe.class.getResourceAsStream("/probe/frames-kept-reads.csv")) {
      assertThat(reads).as("the recordings' kept first-frames reads").isNotNull();
      return new String(reads.readAllBytes(), StandardCharsets.UTF_8)
          .lines()
          .map(line -> line.split(","))
          .collect(Collectors.toMap(fields -> fields[0], fields -> Integer.valueOf(fields[1])));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static String fixture(String fixture) {
    try (InputStream recorded =
        RecordedFfprobe.class.getResourceAsStream("/probe/" + fixture + ".json")) {
      assertThat(recorded).as("recorded fixture " + fixture).isNotNull();
      return new String(recorded.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static ProbeRequest request() {
    return ProbeRequest.newBuilder()
        .setProbeAttemptId(toProto(UUID.randomUUID()))
        .setProbeVersion(FfprobeExecutor.PROBE_VERSION)
        .setScanKeyframePackets(true)
        .build();
  }

  /**
   * The bytes as ffprobe's -show_data prints them, escaped for a JSON string: each line holds an
   * offset, up to 16 bytes in groups of two, and the bytes as ASCII after column 51.
   */
  static String ffprobeDump(byte[] bytes) {
    var dump = new StringBuilder("\\n");
    for (var offset = 0; offset < bytes.length; offset += 16) {
      var line = new StringBuilder("%08x: ".formatted(offset));
      var end = Math.min(offset + 16, bytes.length);
      for (var index = offset; index < end; index++) {
        line.append(HexFormat.of().toHexDigits(bytes[index]));
        if ((index - offset) % 2 == 1) {
          line.append(' ');
        }
      }

      line.append(" ".repeat(51 - line.length())).append(".".repeat(end - offset));
      dump.append(line).append("\\n");
    }

    return dump.toString();
  }
}
