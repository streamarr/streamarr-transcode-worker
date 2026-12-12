package com.streamarr.transcode.probe;

import com.streamarr.transcode.probe.container.mp4.Mp4File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Adds to the ffprobe description of each H.264 and HEVC track of an MP4 or MOV file the number of
 * sample entries in its sample description box (stsd), under {@link #SAMPLE_ENTRY_COUNT_FIELD}.
 * ffprobe describes a track by its first sample entry and does not report the others. The probe
 * adds nothing when it cannot read the movie box, or when no single track or stream carries the
 * stream's ID.
 */
@Slf4j
final class Mp4SampleEntries {

  /** The field under which a stream's description holds its track's number of sample entries. */
  static final String SAMPLE_ENTRY_COUNT_FIELD = "mp4_sample_entries";

  private Mp4SampleEntries() {}

  /**
   * Adds the counts, and returns false when an I/O error stopped the read of the movie box, so that
   * the counts are unknown rather than absent. A malformed movie box adds nothing and returns true.
   */
  static boolean addTo(JsonNode ffprobeOutput, Path source) {
    if (!ProbedSource.MP4_FORMAT.equals(
        ffprobeOutput.path("format").path("format_name").asString(""))) {
      return true;
    }

    // FFmpeg also reads a trak outside the movie box, so a track ID that several streams carry
    // names no single track the probe can count.
    var trackIds = new ArrayList<Long>();
    ffprobeOutput
        .path("streams")
        .forEach(stream -> ChosenVideoStream.trackId(stream).ifPresent(trackIds::add));
    var streams = new HashMap<Long, ObjectNode>();
    for (var stream : ffprobeOutput.path("streams")) {
      var family = ProbedCodecFamily.of(stream);
      var trackId = ChosenVideoStream.trackId(stream);
      if ((family == ProbedCodecFamily.H264 || family == ProbedCodecFamily.HEVC)
          && stream instanceof ObjectNode description
          && trackId.filter(id -> Collections.frequency(trackIds, id) == 1).isPresent()) {
        streams.put(trackId.get(), description);
      }
    }

    if (streams.isEmpty()) {
      return true;
    }

    Optional<Map<Long, Long>> counts;
    try {
      counts = Mp4File.sampleEntryCounts(source);
    } catch (IOException failure) {
      log.warn("The probe could not read the MP4 sample entries of {}", source, failure);
      return false;
    }

    counts.ifPresent(
        byTrack ->
            streams.forEach(
                (trackId, description) ->
                    Optional.ofNullable(byTrack.get(trackId))
                        .ifPresent(count -> description.put(SAMPLE_ENTRY_COUNT_FIELD, count))));
    return true;
  }
}
