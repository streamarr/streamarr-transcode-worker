package com.streamarr.transcode.probe;

import com.streamarr.transcode.probe.container.matroska.MatroskaSourceFacts;
import com.streamarr.transcode.probe.container.matroska.MatroskaSourceFacts.Colour;
import java.nio.file.Path;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Adds what the Colour element of a Matroska chosen video track holds of its static HDR metadata to
 * the track's ffprobe description, when ffprobe reports none. ffprobe reports a Matroska light
 * level only when MaxCLL and MaxFALL are both nonzero, so the probe adds the elements under {@link
 * #CONTAINER_LIGHT_LEVEL}, in the fields of ffprobe's Content light level metadata. A track that
 * holds either element reports both, with 0 for the other. FFmpeg's Matroska demuxer drops a
 * MasteringMetadata element whose primaries or luminance are incomplete, so the probe sets {@link
 * #CONTAINER_MASTERING_METADATA} when the track holds a MasteringMetadata element. When the probe
 * cannot find or read the track, it sets {@link #CONTAINER_COLOUR_UNREAD}: the track may hold
 * either value.
 */
final class MatroskaColourProbe {

  /** The key under which the chosen video stream's description holds the track's light level. */
  static final String CONTAINER_LIGHT_LEVEL = "matroska_light_level";

  /** The key whose true value says that the chosen video track holds a MasteringMetadata. */
  static final String CONTAINER_MASTERING_METADATA = "matroska_mastering_metadata";

  /** The key whose true value says that the probe could not read the chosen video track. */
  static final String CONTAINER_COLOUR_UNREAD = "matroska_colour_unread";

  private static final String CONTENT_LIGHT_LEVEL = "Content light level metadata";
  private static final String MASTERING_DISPLAY = "Mastering display metadata";

  private MatroskaColourProbe() {}

  static void addTo(JsonNode ffprobeOutput, Path source) {
    var isMatroska =
        ProbedSource.MATROSKA_FORMAT.equals(
            ffprobeOutput.path("format").path("format_name").asString(""));
    var chosen = ChosenVideoStream.find(ffprobeOutput.path("streams"));
    if (!isMatroska
        || chosen.isEmpty()
        || !(chosen.get().description() instanceof ObjectNode description)) {
      return;
    }

    var needsLightLevel = VideoStreamFacts.sideData(description, CONTENT_LIGHT_LEVEL).isEmpty();
    var needsMasteringDisplay = VideoStreamFacts.sideData(description, MASTERING_DISPLAY).isEmpty();
    if (!needsLightLevel && !needsMasteringDisplay) {
      return;
    }

    var colour = MatroskaSourceFacts.colour(source, chosen.get().videoOrdinal());
    if (colour.isEmpty()) {
      description.put(CONTAINER_COLOUR_UNREAD, true);
      return;
    }

    if (needsLightLevel) {
      colour
          .flatMap(Colour::lightLevel)
          .ifPresent(
              level ->
                  description
                      .putObject(CONTAINER_LIGHT_LEVEL)
                      .put("max_content", level.maxContent())
                      .put("max_average", level.maxAverage()));
    }

    if (needsMasteringDisplay && colour.filter(Colour::hasMasteringMetadata).isPresent()) {
      description.put(CONTAINER_MASTERING_METADATA, true);
    }
  }
}
