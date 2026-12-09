package com.streamarr.transcode.engine;

import java.util.Comparator;
import java.util.List;
import lombok.Builder;
import lombok.NonNull;
import lombok.Singular;

/**
 * The audio of a job that delivers each audio track as a rendition of its own, beside a variant
 * whose segments carry video alone.
 *
 * @param renditions the renditions in ascending source stream index, which is the order of the
 *     output's sound tracks, whatever order they were built in
 * @param defaultTrackStreamIndex the source stream index of the default track's rendition
 */
@Builder
public record AudioRenditions(
    @NonNull @Singular List<AudioRendition> renditions, int defaultTrackStreamIndex) {

  public AudioRenditions {
    renditions =
        renditions.stream().sorted(Comparator.comparingInt(AudioRendition::streamIndex)).toList();
    if (renditions.isEmpty()) {
      throw new IllegalArgumentException("A job that names audio renditions names at least one");
    }

    var streamIndexes = renditions.stream().map(AudioRendition::streamIndex).toList();
    if (streamIndexes.stream().distinct().count() != streamIndexes.size()) {
      throw new IllegalArgumentException(
          "Each rendition names a source stream of its own, and the job names " + streamIndexes);
    }

    if (!streamIndexes.contains(defaultTrackStreamIndex)) {
      throw new IllegalArgumentException(
          "The default track's stream "
              + defaultTrackStreamIndex
              + " is none of the renditions' streams "
              + streamIndexes);
    }
  }

  /** Each rendition's source stream index, in the order of the output's sound tracks. */
  public List<Integer> streamIndexes() {
    return renditions.stream().map(AudioRendition::streamIndex).toList();
  }
}
