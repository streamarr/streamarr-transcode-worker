package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.FragmentedMp4Exception.Reason;
import java.util.List;
import java.util.stream.IntStream;
import lombok.NonNull;

/**
 * The initialization segments a job's output splits into: the variant's, and each rendition's as
 * FFmpeg writes that track alone. A rendition job's variant takes the output's video alone; a job
 * without renditions keeps the output's segment whole as its variant's.
 */
record RenditionSplit(
    @NonNull InitializationSegment variant,
    @NonNull List<ClosedSegment.RenditionInitialization> renditions) {

  private static final String VIDEO_HANDLER = "vide";
  private static final String SOUND_HANDLER = "soun";

  RenditionSplit {
    renditions = List.copyOf(renditions);
  }

  /**
   * Splits the output's initialization segment, pairing its sound tracks with the labels in order.
   *
   * @throws FragmentedMp4Exception with {@link Reason#OUTPUT_MISMATCH} when a job without
   *     renditions gets several sound tracks, or a rendition job other than its video then one
   *     sound track for each rendition
   */
  static RenditionSplit of(
      @NonNull VideoDecision video,
      @NonNull InitializationSegment output,
      @NonNull List<String> renditionLabels) {
    var handlers =
        output.moov().children("trak").stream().map(trak -> new TrackBox(trak).handler()).toList();
    if (renditionLabels.isEmpty()) {
      requireOneSoundTrackAtMost(handlers);
      return new RenditionSplit(output, List.of());
    }

    requireVideoThenRenditions(handlers, renditionLabels.size());
    var split = List.copyOf(InitializationSegmentSplit.byTrack(video, output).values());
    return new RenditionSplit(split.getFirst(), renditionsOf(split, renditionLabels));
  }

  private static List<ClosedSegment.RenditionInitialization> renditionsOf(
      List<InitializationSegment> split, List<String> renditionLabels) {
    return IntStream.range(0, renditionLabels.size())
        .mapToObj(
            index ->
                new ClosedSegment.RenditionInitialization(
                    renditionLabels.get(index), split.get(index + 1)))
        .toList();
  }

  // The variant's segments carry the output's one sound track as its audio.
  private static void requireOneSoundTrackAtMost(List<String> handlers) {
    var soundTracks = handlers.stream().filter(SOUND_HANDLER::equals).count();
    if (soundTracks > 1) {
      throw new FragmentedMp4Exception(
          Reason.OUTPUT_MISMATCH,
          "the output declares "
              + soundTracks
              + " sound tracks, but a job without renditions takes one at most");
    }
  }

  private static void requireVideoThenRenditions(List<String> handlers, int renditionCount) {
    if (declaresVideoThenRenditions(handlers, renditionCount)) {
      return;
    }

    throw new FragmentedMp4Exception(
        Reason.OUTPUT_MISMATCH,
        "the output declares the tracks "
            + handlers
            + ", not the video followed by one sound track for each of the "
            + renditionCount
            + " renditions");
  }

  private static boolean declaresVideoThenRenditions(List<String> handlers, int renditionCount) {
    return handlers.size() == renditionCount + 1
        && handlers.getFirst().equals(VIDEO_HANDLER)
        && handlers.stream().skip(1).allMatch(SOUND_HANDLER::equals);
  }
}
