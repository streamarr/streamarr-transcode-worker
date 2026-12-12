package com.streamarr.transcode.engine.fmp4;

import com.streamarr.transcode.engine.VideoDecision;
import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception.Reason;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import lombok.NonNull;

/**
 * The initialization segments a job's output splits into: the variant's, and each rendition's as
 * FFmpeg writes that track alone. A rendition job's variant takes the output's video alone; a job
 * without renditions keeps the output's segment whole as its variant's.
 */
record RenditionSplit(
    @NonNull InitializationSegment variant, @NonNull List<RenditionInitialization> renditions) {

  private static final String VIDEO_HANDLER = "vide";
  private static final String SOUND_HANDLER = "soun";

  RenditionSplit {
    renditions = List.copyOf(renditions);
  }

  /**
   * Splits the output's initialization segment, pairing its sound tracks with the renditions'
   * source stream indexes in order.
   *
   * @throws FragmentedMp4Exception with {@link Reason#OUTPUT_MISMATCH} when the tracks do not match
   *     the renditions
   */
  static RenditionSplit of(
      @NonNull VideoDecision video,
      @NonNull InitializationSegment output,
      @NonNull List<Integer> renditionStreamIndexes) {
    var handlers =
        output.moov().children("trak").stream().map(trak -> new TrackBox(trak).handler()).toList();
    if (renditionStreamIndexes.isEmpty()) {
      requireOneSoundTrackAtMost(handlers);
      return new RenditionSplit(output, List.of());
    }

    requireVideoThenRenditions(handlers, renditionStreamIndexes.size());
    var split = List.copyOf(InitializationSegmentSplit.byTrack(video, output).values());
    return new RenditionSplit(split.getFirst(), renditionsOf(split, renditionStreamIndexes));
  }

  /**
   * Returns this split with a lower PreSkip in the Opus track of each rendition that drops priming
   * samples from the start of its track. The PreSkip falls by the samples that the rendition drops,
   * and never below 0.
   *
   * @param droppedPrimingSamples the priming samples that each rendition drops, by its source
   *     stream index
   * @throws FragmentedMp4Exception with {@link Reason#MALFORMED_BOX} when such a rendition's {@code
   *     dOps} box ends before its PreSkip
   */
  RenditionSplit withoutPrimingOf(@NonNull Map<Integer, Integer> droppedPrimingSamples) {
    return new RenditionSplit(
        variant,
        renditions.stream()
            .map(
                rendition ->
                    Optional.ofNullable(droppedPrimingSamples.get(rendition.renditionStreamIndex()))
                        .map(
                            dropped ->
                                new RenditionInitialization(
                                    rendition.renditionStreamIndex(),
                                    InitializationSegmentSplit.withOpusPreSkipLoweredBy(
                                        rendition.segment(), dropped)))
                        .orElse(rendition))
            .toList());
  }

  private static List<RenditionInitialization> renditionsOf(
      List<InitializationSegment> split, List<Integer> renditionStreamIndexes) {
    return IntStream.range(0, renditionStreamIndexes.size())
        .mapToObj(
            index ->
                new RenditionInitialization(
                    renditionStreamIndexes.get(index), split.get(index + 1)))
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
