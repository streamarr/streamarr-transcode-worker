package com.streamarr.transcode.engine.subtitle;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.NonNull;

/** What the error output of a pass says about the media file's streams that the pass maps. */
final class PassErrors {

  // FFmpeg tags a line about input file 0's stream N with [sist#0:N/ and one about output stream K
  // with [sost#0:K/; input file 1 and output stream n are the pass's filler.
  private static final Pattern INPUT_STREAM = Pattern.compile("\\[sist#0:(\\d+)/");
  private static final Pattern OUTPUT_STREAM = Pattern.compile("\\[sost#0:(\\d+)/");
  private static final String DECODING_ERROR = "Error decoding subtitles";

  private final List<Integer> passStreams;
  private final Set<Integer> namedStreams = new HashSet<>();
  private final Map<Integer, Integer> decodeErrors = new HashMap<>();

  /**
   * @param passStreams the media file's stream indices in the order the pass maps them, so that
   *     output stream {@code k} is {@code passStreams.get(k)}
   */
  PassErrors(@NonNull List<Integer> passStreams) {
    this.passStreams = List.copyOf(passStreams);
  }

  void read(@NonNull String line) {
    var input = streamTag(INPUT_STREAM, line);
    if (input.isPresent()) {
      readInputStreamLine(input.get(), line);
      return;
    }

    streamTag(OUTPUT_STREAM, line)
        .filter(output -> output < passStreams.size())
        .map(passStreams::get)
        .ifPresent(namedStreams::add);
  }

  /** The pass's streams that an error line names, besides the lines of a decoding error. */
  Set<Integer> namedStreams() {
    return Set.copyOf(namedStreams);
  }

  /** The decoding errors that the error output reports for the media file's stream. */
  int decodeErrors(int streamIndex) {
    return decodeErrors.getOrDefault(streamIndex, 0);
  }

  private void readInputStreamLine(int streamIndex, String line) {
    if (line.contains(DECODING_ERROR)) {
      decodeErrors.merge(streamIndex, 1, Integer::sum);
      return;
    }

    if (passStreams.contains(streamIndex)) {
      namedStreams.add(streamIndex);
    }
  }

  private static Optional<Integer> streamTag(Pattern tag, String line) {
    var matcher = tag.matcher(line);
    return matcher.lookingAt() ? Optional.of(Integer.parseInt(matcher.group(1))) : Optional.empty();
  }
}
