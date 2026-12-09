package com.streamarr.transcode.probe;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Adds {@link #CAPTION_DATA} to the chosen video stream's description: whether a keyframe of its
 * first {@value #PACKETS} packets carries A53 closed captions. A read that fails, is over budget or
 * decodes no keyframe adds nothing.
 */
@RequiredArgsConstructor
@Slf4j
final class CaptionDataProbe {

  /** The key whose value says whether a decoded keyframe carried A53 closed captions. */
  static final String CAPTION_DATA = "caption_data";

  private static final String CLOSED_CAPTIONS = "ATSC A53 Part 4 Closed Captions";
  private static final String FRAME_ENTRIES = "frame=stream_index:frame_side_data=side_data_type";

  // 30 s at 60 frames per second. A count, unlike a duration, also ends the read of a stream whose
  // timestamps stop advancing.
  private static final int PACKETS = 1800;

  // The keyframes of an intra-only stream's first packets print well under 1 MiB.
  private static final int MAXIMUM_OUTPUT_BYTES = 4 << 20;

  @NonNull private final ObjectMapper objectMapper;
  @NonNull private final BoundedFfprobeRunner ffprobe;

  void addTo(JsonNode ffprobeOutput, Path source) throws ExecutionException, InterruptedException {
    var chosen = ChosenVideoStream.find(ffprobeOutput.path("streams"));
    if (chosen.isEmpty() || !(chosen.get().description() instanceof ObjectNode description)) {
      return;
    }

    var keyframes = read(source, chosen.get().streamIndex());
    if (keyframes.isEmpty() || keyframes.get().isEmpty()) {
      return;
    }

    description.put(
        CAPTION_DATA, keyframes.get().stream().anyMatch(CaptionDataProbe::carriesClosedCaptions));
  }

  /** The keyframes that the stream's first packets decode to; empty when ffprobe fails. */
  private Optional<List<JsonNode>> read(Path source, int streamIndex)
      throws ExecutionException, InterruptedException {
    var arguments = new ArrayList<>(List.of("-v", "quiet", "-print_format", "json"));
    arguments.addAll(FfprobeExecutor.READ_LIMITS);
    arguments.addAll(
        List.of(
            "-select_streams",
            String.valueOf(streamIndex),
            "-skip_frame",
            "nokey",
            "-read_intervals",
            "%+#" + PACKETS,
            "-show_entries",
            FRAME_ENTRIES,
            source.toString()));
    var bounded = ffprobe.run(arguments, MAXIMUM_OUTPUT_BYTES);
    if (bounded.isEmpty()) {
      log.warn("ffprobe's keyframe read of {} printed more than the probe holds", source);
      return Optional.empty();
    }

    var output = bounded.get();
    if (output.exitCode() != 0) {
      log.warn("ffprobe's keyframe read of {} exited with code {}", source, output.exitCode());
      return Optional.empty();
    }

    try {
      return Optional.of(
          objectMapper.readTree(output.stdout()).path("frames").valueStream().toList());
    } catch (JacksonException failure) {
      log.warn("ffprobe's keyframe read of {} printed no JSON", source, failure);
      return Optional.empty();
    }
  }

  private static boolean carriesClosedCaptions(JsonNode frame) {
    return frame
        .path("side_data_list")
        .valueStream()
        .anyMatch(data -> CLOSED_CAPTIONS.equals(data.path("side_data_type").asString("")));
  }
}
