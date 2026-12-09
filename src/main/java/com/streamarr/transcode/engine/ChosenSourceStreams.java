package com.streamarr.transcode.engine;

import java.util.List;
import lombok.NonNull;

/**
 * What FFmpeg's error output shows of the chosen source streams.
 *
 * @param streamIndexes the source index of each stream that FFmpeg's stream mapping chose for the
 *     framecrc, in the order it maps them, whether or not the framecrc shows a sample of it
 * @param observed each chosen stream that the framecrc showed with its packets or its decoded
 *     samples
 */
record ChosenSourceStreams(
    @NonNull List<Integer> streamIndexes, @NonNull List<ObservedSourceStream> observed) {

  ChosenSourceStreams {
    streamIndexes = List.copyOf(streamIndexes);
    observed = List.copyOf(observed);
  }
}
