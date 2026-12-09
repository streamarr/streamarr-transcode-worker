package com.streamarr.transcode.probe;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import lombok.NonNull;
import tools.jackson.databind.JsonNode;

/**
 * Where a source's timeline and its streams start, as one ffprobe run reads them.
 *
 * @param inputStart the start of the source's timeline for the streams that the command uses
 * @param probedStarts each stream's probed start on that timeline, by the stream's index; a stream
 *     for which ffprobe printed no start or no time base has none
 */
public record SourceStarts(
    @NonNull InputStart inputStart, @NonNull Map<Integer, FirstSampleTime> probedStarts) {

  public SourceStarts {
    probedStarts = Map.copyOf(probedStarts);
  }

  static SourceStarts read(JsonNode ffprobeOutput, Set<Integer> usedStreams) {
    var inputStart = InputStart.read(ffprobeOutput, usedStreams);
    var probedStarts = new TreeMap<Integer, FirstSampleTime>();
    ffprobeOutput
        .path("streams")
        .valueStream()
        .forEach(
            stream ->
                FirstSampleTime.probedStart(stream, inputStart)
                    .ifPresent(start -> probedStarts.put(stream.path("index").asInt(-1), start)));
    return new SourceStarts(inputStart, probedStarts);
  }

  /** The probed start of the stream with the index, when ffprobe printed one. */
  public Optional<FirstSampleTime> probedStartOf(int streamIndex) {
    return Optional.ofNullable(probedStarts.get(streamIndex));
  }
}
