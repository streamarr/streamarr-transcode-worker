package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.SourceEnd.EndedEarly;
import com.streamarr.transcode.engine.SourceEnd.StreamEnd;
import com.streamarr.transcode.engine.SourceEnd.StreamWithoutSamples;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import lombok.Singular;

/**
 * Decides where an attempt's source ended from what FFmpeg read of its chosen streams. An attempt
 * that holds no frame delivers only source samples, so its last delivered media segment is the last
 * one that holds source media. Before it delivers any, the last segment is the one whose interval
 * holds the start of the last keyframe that a stream copy reads, as a copy opens its segments only
 * at keyframes, or the last instant that the last video frame an encode reads covers, as the encode
 * repeats that frame at the output rate up to its end. An encode that holds the last frame carries
 * the samples of every stream it reads to the advertised end, each audio rendition's included, so
 * the latest of them decides: the last instant that the video's or encoded audio's last sample
 * covers, as the encode converts each sample over its whole duration, or the start of the last
 * copied audio packet, which the producer places whole by its start.
 *
 * <p>The segment that holds the video's last keyframe or frame carries every video sample after it,
 * so only the audio can have source media after the last segment: encoded audio whose last sample
 * covers an instant at or after that segment's end, or copied audio whose last packet starts there.
 * Each audio rendition's stream counts as the variant's own audio does, copied or encoded as the
 * job decides for that rendition. A rendition's media segments are its own, so the last segment of
 * an attempt that holds no frame stays the variant's, and a rendition has source media after it
 * wherever its track runs on.
 *
 * <p>A chosen stream has no sample for the attempt when the framecrc shows no sample of the stream
 * at or after the start of the attempt's first media segment, and no record that may show the
 * stream. The rule counts a stream's media there as the rule counts media after the last segment. A
 * copied packet that starts before the first segment's start goes whole into an earlier segment.
 */
@Builder
record SourceEndRule(
    @NonNull SegmentIntervals intervals,
    int startSequenceNumber,
    int mediaSegmentCount,
    @NonNull VideoDecision video,
    boolean copiesAudio,
    boolean padsAudio,
    @NonNull @Singular("copiedRenditionStreamIndex") Set<Integer> copiedRenditionStreamIndexes,
    @NonNull @Singular("paddedRenditionStreamIndex") Set<Integer> paddedRenditionStreamIndexes) {

  SourceEnd reportOn(ChosenSourceStreams chosen, OptionalInt lastDeliveredMediaSegment) {
    var streams = chosen.observed();
    var ends =
        streams.stream()
            .map(
                stream ->
                    new StreamEnd(stream.sourceIndex(), stream.end().truncatedToNanoseconds()))
            .toList();
    var endedEarly =
        lastSegmentWithSourceMedia(streams, lastDeliveredMediaSegment)
            .filter(segment -> segment >= 0 && segment < mediaSegmentCount - 1L)
            .map(segment -> endedEarlyIn(segment, streams));
    return new SourceEnd(ends, endedEarly, paddedStreamsWithoutSamples(chosen));
  }

  /**
   * The report of an attempt that the worker stopped at the advertised end. The stop does not
   * establish where the source ends, so the report lists no stream end. It lists each chosen stream
   * that has no sample for the attempt and that the attempt pads with silence.
   */
  SourceEnd reportAtAdvertisedEnd(ChosenSourceStreams chosen) {
    return new SourceEnd(List.of(), Optional.empty(), paddedStreamsWithoutSamples(chosen));
  }

  /**
   * Each chosen stream that has no sample for the attempt, and that the attempt neither pads with
   * silence nor holds as its last frame.
   */
  List<StreamWithoutSamples> unfilledStreamsWithoutSamples(ChosenSourceStreams chosen) {
    return streamsWithoutSamples(chosen)
        .filter(stream -> !pads(stream.streamIndex()))
        .filter(stream -> !holdsTheLastFrameOf(stream.streamIndex()))
        .toList();
  }

  // A transport stream seek can yield only audio preroll even when the video is mapped.
  List<StreamWithoutSamples> unfilledStreamsOnMissingAudioPacket(
      @NonNull ChosenSourceStreams chosen) {
    if (!chosen.hasCompleteTimingHeader()
        || !chosen.streamIndexes().contains(video.streamIndex())
        || chosen.observed().isEmpty()) {
      return List.of();
    }

    var unfilled = unfilledStreamsWithoutSamples(chosen);
    return unfilled.stream().anyMatch(stream -> stream.streamIndex() != video.streamIndex())
        ? unfilled
        : List.of();
  }

  private List<StreamWithoutSamples> paddedStreamsWithoutSamples(ChosenSourceStreams chosen) {
    return streamsWithoutSamples(chosen).filter(stream -> pads(stream.streamIndex())).toList();
  }

  private Stream<StreamWithoutSamples> streamsWithoutSamples(ChosenSourceStreams chosen) {
    var firstSegmentStart = intervals.startTimeOf(startSequenceNumber);
    var observed =
        chosen.observed().stream()
            .collect(
                Collectors.toMap(
                    ObservedSourceStream::sourceIndex, Function.identity(), (first, _) -> first));
    return chosen.streamIndexes().stream()
        .filter(index -> !chosen.possiblyShown().contains(index))
        .filter(
            index ->
                Optional.ofNullable(observed.get(index))
                    .filter(stream -> hasSourceMediaFrom(stream, firstSegmentStart))
                    .isEmpty())
        .map(index -> new StreamWithoutSamples(index, firstSegmentStart.truncatedToNanoseconds()));
  }

  private boolean holdsTheLastFrameOf(int streamIndex) {
    return streamIndex == video.streamIndex()
        && video instanceof VideoDecision.Encode encode
        && encode.holdsLastFrameToAdvertisedEnd();
  }

  // A job may leave its audio stream unnamed, so every chosen stream besides the video counts as
  // the variant's own audio. A job with renditions carries no audio of its own.
  private boolean pads(int streamIndex) {
    if (streamIndex == video.streamIndex()) {
      return false;
    }

    return padsAudio || paddedRenditionStreamIndexes.contains(streamIndex);
  }

  private Optional<Long> lastSegmentWithSourceMedia(
      List<ObservedSourceStream> streams, OptionalInt lastDeliveredMediaSegment) {
    if (video instanceof VideoDecision.Encode encode && encode.holdsLastFrameToAdvertisedEnd()) {
      return streams.stream().map(this::segmentOfLastSourceInstant).max(Comparator.naturalOrder());
    }

    if (lastDeliveredMediaSegment.isPresent()) {
      return Optional.of((long) lastDeliveredMediaSegment.getAsInt());
    }

    var videoStream =
        streams.stream().filter(stream -> stream.sourceIndex() == video.streamIndex()).findFirst();
    return switch (video) {
      case VideoDecision.Copy _ ->
          videoStream.flatMap(ObservedSourceStream::lastKeyframeStart).map(intervals::numberAt);
      case VideoDecision.Encode _ -> videoStream.map(this::segmentOfLastCoveredInstant);
    };
  }

  private EndedEarly endedEarlyIn(long segment, List<ObservedSourceStream> streams) {
    var segmentEnd = intervals.endTimeOf(segment).orElseThrow();
    var streamsWithMediaAfter =
        streams.stream()
            .filter(stream -> stream.sourceIndex() != video.streamIndex())
            .filter(stream -> hasSourceMediaFrom(stream, segmentEnd))
            .map(ObservedSourceStream::sourceIndex)
            .sorted()
            .toList();
    return new EndedEarly(Math.toIntExact(segment), streamsWithMediaAfter);
  }

  private long segmentOfLastSourceInstant(ObservedSourceStream stream) {
    if (placesWholeByStart(stream)) {
      return intervals.numberAt(stream.lastStart());
    }

    return segmentOfLastCoveredInstant(stream);
  }

  // The last instant that the stream's last sample covers lies just before its end, or at its
  // start when it lasts no time.
  private long segmentOfLastCoveredInstant(ObservedSourceStream stream) {
    return Math.max(
        intervals.numberJustBefore(stream.end()), intervals.numberAt(stream.lastStart()));
  }

  private boolean hasSourceMediaFrom(ObservedSourceStream stream, MediaTime time) {
    if (placesWholeByStart(stream)) {
      return stream.lastStart().compareTo(time) >= 0;
    }

    return stream.end().compareTo(time) > 0 || stream.lastStart().compareTo(time) >= 0;
  }

  // The producer places a copied audio packet whole by its start: every packet of the variant's
  // own audio that the attempt copies, and every packet of a rendition that it copies.
  private boolean placesWholeByStart(ObservedSourceStream stream) {
    if (stream.sourceIndex() == video.streamIndex()) {
      return false;
    }

    return copiesAudio || copiedRenditionStreamIndexes.contains(stream.sourceIndex());
  }
}
