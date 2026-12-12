package com.streamarr.transcode.engine;

import java.util.List;
import java.util.Set;
import lombok.Builder;
import lombok.NonNull;

/**
 * What FFmpeg's error output shows of the chosen source streams.
 *
 * @param streamIndexes the source index of each stream that FFmpeg's stream mapping chose for the
 *     framecrc, in the order it maps them, whether or not the framecrc shows a sample of it
 * @param observed each chosen stream that the framecrc showed with its packets or its decoded
 *     samples
 * @param possiblyShown the source index of each chosen stream that a record may show whose digits
 *     name more than one stream, as when part of a log line runs into the record
 * @param hasCompleteTimingHeader whether each framecrc output stream has a usable time base
 */
@Builder
record ChosenSourceStreams(
    @NonNull List<Integer> streamIndexes,
    @NonNull List<ObservedSourceStream> observed,
    @NonNull Set<Integer> possiblyShown,
    boolean hasCompleteTimingHeader) {

  ChosenSourceStreams {
    streamIndexes = List.copyOf(streamIndexes);
    observed = List.copyOf(observed);
    possiblyShown = Set.copyOf(possiblyShown);
  }
}
