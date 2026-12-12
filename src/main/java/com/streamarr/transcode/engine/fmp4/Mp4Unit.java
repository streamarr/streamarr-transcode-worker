package com.streamarr.transcode.engine.fmp4;

import java.util.List;

/** A unit of FFmpeg's fragmented MP4 output: the initialization segment, then each fragment. */
public sealed interface Mp4Unit permits InitializationSegment, Fragment {

  @FunctionalInterface
  interface TrackEndConsumer {
    void accept(long ticks, long timescale);
  }

  /**
   * Visits the latest presentation end of each nonempty track, video first, then audio in movie
   * order.
   */
  default void forEachTrackEnd(TrackEndConsumer consumer) {
    if (!(this instanceof Fragment fragment)) {
      return;
    }

    var tracks = fragment.tracks();
    tracks
        .video()
        .ifPresent(video -> visitEnd(fragment.videoSamples(), video.timescale(), consumer));
    for (var index = 0; index < tracks.soundTracks().size(); index++) {
      visitEnd(
          fragment.soundTrackSamples().get(index).samples(),
          tracks.soundTracks().get(index).timescale(),
          consumer);
    }
  }

  private static void visitEnd(List<Sample> samples, long timescale, TrackEndConsumer consumer) {
    samples.stream()
        .mapToLong(sample -> sample.presentationTime() + sample.duration())
        .max()
        .ifPresent(end -> consumer.accept(end, timescale));
  }
}
