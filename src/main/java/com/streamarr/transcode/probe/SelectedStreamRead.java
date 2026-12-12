package com.streamarr.transcode.probe;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/** ffprobe arguments for a stream index or a stream specifier such as V or a. */
record SelectedStreamRead(Path source, String selector) {

  private static final List<String> JSON_WITH_READ_LIMITS =
      Stream.concat(
              FfprobeExecutor.QUIET_JSON_OUTPUT.stream(), FfprobeExecutor.READ_LIMITS.stream())
          .toList();

  SelectedStreamRead(Path source, int streamIndex) {
    this(source, Integer.toString(streamIndex));
  }

  List<String> firstPackets(int count, String entries, String... flags) {
    var options =
        new ArrayList<>(List.of("-read_intervals", "%+#" + count, "-show_entries", entries));
    options.addAll(List.of(flags));
    return jsonWithinReadLimits(options);
  }

  List<String> jsonWithinReadLimits(List<String> options) {
    return arguments(JSON_WITH_READ_LIMITS, options);
  }

  List<String> json(List<String> options) {
    return arguments(FfprobeExecutor.QUIET_JSON_OUTPUT, options);
  }

  List<String> arguments(List<String> beforeSelection, List<String> afterSelection) {
    var arguments = new ArrayList<>(beforeSelection);
    arguments.add("-select_streams");
    arguments.add(selector);
    arguments.addAll(afterSelection);
    arguments.add(source.toString());
    return arguments;
  }
}
