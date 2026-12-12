package com.streamarr.transcode.engine.fmp4;

import com.streamarr.transcode.engine.MediaTime;
import com.streamarr.transcode.engine.SegmentIntervals;
import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception.Reason;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import lombok.Builder;
import lombok.NonNull;

/**
 * Assembles one rendition's media segments from its sound track. A segment holds copies of the
 * samples that start in its interval and closes once a sample of a later segment arrives or the
 * output ends; an interval that holds no sample gets no segment.
 */
final class RenditionAssembler {

  private final int streamIndex;
  private final int soundTrack;
  private final SegmentIntervals intervals;
  private final int startSequenceNumber;
  private final long maximumSegmentBytes;
  private final Optional<MediaTime> copiedOrigin;
  private Optional<CopiedPlacement> placement = Optional.empty();
  // The open segment's samples, each carried by a copy that holds that segment's samples alone.
  private final List<CarriedSample> openSamples = new ArrayList<>();
  private long openNumber;
  private long reachedNumber = Long.MIN_VALUE;
  private long lastPresentationTime = Long.MIN_VALUE;

  /**
   * @param streamIndex the source stream index that names the rendition
   * @param soundTrack the rendition's position among the output's sound tracks
   * @param copiedOrigin a copy's first sample on the output's timeline, from which its samples are
   *     placed by their sample counts; empty for an encode, whose samples stay where FFmpeg put
   *     them
   */
  @Builder
  private RenditionAssembler(
      int streamIndex,
      int soundTrack,
      @NonNull SegmentIntervals intervals,
      int startSequenceNumber,
      long maximumSegmentBytes,
      @NonNull Optional<MediaTime> copiedOrigin) {
    this.streamIndex = streamIndex;
    this.soundTrack = soundTrack;
    this.intervals = intervals;
    this.startSequenceNumber = startSequenceNumber;
    this.maximumSegmentBytes = maximumSegmentBytes;
    this.copiedOrigin = copiedOrigin;
  }

  /**
   * Reads a copy's codec from the rendition's own initialization segment, before any fragment.
   *
   * @throws FragmentedMp4Exception when the producer cannot count the samples of a copy's codec
   */
  void readInitialization(InitializationSegment rendition) {
    placement = copiedOrigin.map(origin -> CopiedPlacement.of(rendition, origin));
  }

  /**
   * The segments the fragment's samples close, in order. A sample before zero or the first segment,
   * or from the advertised end on, is dropped, yet shows how far the track has arrived.
   *
   * @throws FragmentedMp4Exception when a sample regresses or a segment exceeds the cap
   */
  List<RenditionSegment> accept(Fragment fragment) {
    var track = fragment.tracks().soundTracks().get(soundTrack);
    var kept = new ArrayList<NumberedSample>();
    for (var sample : placedSamplesOf(fragment)) {
      numberOfKept(sample, track.timescale())
          .ifPresent(number -> kept.add(new NumberedSample(number, sample)));
    }

    var closed = new ArrayList<RenditionSegment>();
    for (var run : runsBySegment(kept)) {
      var number = run.getFirst().number();
      if (!openSamples.isEmpty() && number != openNumber) {
        closed.add(closeOpen());
      }

      openNumber = number;
      openSamples.addAll(copiesOf(fragment, track, run));
    }

    // A sample at or after the advertised end is dropped, yet completes the open segment.
    if (!openSamples.isEmpty() && reachedNumber > openNumber) {
      closed.add(closeOpen());
    }

    return closed;
  }

  /** Whether a sample of a segment after this one has arrived. */
  boolean hasPassed(long sequenceNumber) {
    return reachedNumber > sequenceNumber;
  }

  /**
   * The open segment, which the end of the output closes; empty when it holds no sample.
   *
   * @throws FragmentedMp4Exception when it is larger than the segment cap
   */
  Optional<RenditionSegment> finish() {
    return openSamples.isEmpty() ? Optional.empty() : Optional.of(closeOpen());
  }

  /** The memory of the open segment's copies. */
  long heldBytes() {
    return CarriedSample.heldBytesOf(openSamples);
  }

  void discard() {
    openSamples.clear();
  }

  // The track's samples in the fragment, a copy's at their rebuilt times without those it drops.
  private List<Sample> placedSamplesOf(Fragment fragment) {
    var placed = new ArrayList<Sample>();
    for (var sample : fragment.soundTrackSamples().get(soundTrack).samples()) {
      requireNoRegression(sample);
      placement
          .map(copy -> copy.place(sample, bytesOf(fragment, sample)))
          .orElseGet(() -> Optional.of(sample))
          .ifPresent(placed::add);
    }

    return placed;
  }

  private static ByteBuffer bytesOf(Fragment fragment, Sample sample) {
    return ByteBuffer.wrap(
        fragment.mediaDataBox(), sample.mediaDataPosition(), Math.toIntExact(sample.size()));
  }

  private OptionalLong numberOfKept(Sample sample, long timescale) {
    var presentationTime = sample.presentationTime();
    var number = intervals.numberOfAudioSampleAt(presentationTime, timescale);
    reachedNumber = Math.max(reachedNumber, number);
    if (number < startSequenceNumber
        || intervals.startsAtOrAfterAdvertisedEnd(presentationTime, timescale)) {
      return OptionalLong.empty();
    }

    return OptionalLong.of(number);
  }

  private void requireNoRegression(Sample sample) {
    var presentationTime = sample.presentationTime();
    if (presentationTime < lastPresentationTime) {
      throw new FragmentedMp4Exception(
          Reason.PRESENTATION_TIME_REGRESSED,
          "rendition "
              + streamIndex
              + "'s sample at "
              + presentationTime
              + " follows one at "
              + lastPresentationTime);
    }

    lastPresentationTime = presentationTime;
  }

  private RenditionSegment closeOpen() {
    var segment =
        RenditionSegment.builder()
            .renditionStreamIndex(streamIndex)
            .sequenceNumber(Math.toIntExact(openNumber))
            .samples(openSamples)
            .build();
    openSamples.clear();
    if (segment.byteLength() > maximumSegmentBytes) {
      throw new FragmentedMp4Exception(
          Reason.EXCEEDS_SEGMENT_CAP,
          "rendition "
              + streamIndex
              + "'s media segment "
              + openNumber
              + " takes "
              + segment.byteLength()
              + " bytes, over the segment cap of "
              + maximumSegmentBytes);
    }

    return segment;
  }

  // The kept samples in runs that each start in one segment's interval.
  private static List<List<NumberedSample>> runsBySegment(List<NumberedSample> kept) {
    var runs = new ArrayList<List<NumberedSample>>();
    var start = 0;
    for (var index = 1; index <= kept.size(); index++) {
      if (index == kept.size() || kept.get(index).number() != kept.get(start).number()) {
        runs.add(kept.subList(start, index));
        start = index;
      }
    }

    return runs;
  }

  // Copies the run's bytes out of the fragment, so that the variant's rewrite, which moves video
  // samples in place, cannot reach them and no other segment holds what this one delivers.
  private static List<CarriedSample> copiesOf(
      Fragment fragment, AudioTrack track, List<NumberedSample> run) {
    var bytes = new byte[Math.toIntExact(run.stream().mapToLong(n -> n.sample().size()).sum())];
    var samples = new ArrayList<Sample>();
    var position = 0;
    for (var numbered : run) {
      var sample = numbered.sample();
      var size = Math.toIntExact(sample.size());
      System.arraycopy(fragment.mediaDataBox(), sample.mediaDataPosition(), bytes, position, size);
      samples.add(movedTo(sample, position));
      position += size;
    }

    var copy =
        Fragment.builder()
            .boxes(List.of(bytes))
            .tracks(new MovieTracks(Optional.empty(), List.of(track)))
            .videoSamples(List.of())
            .soundTrackSamples(List.of(new TrackSamples(track.trackId(), samples)))
            .build();
    return samples.stream().map(sample -> new CarriedSample(copy, sample)).toList();
  }

  private static Sample movedTo(Sample sample, int mediaDataPosition) {
    return sample.toBuilder().mediaDataPosition(mediaDataPosition).build();
  }

  private record NumberedSample(long number, Sample sample) {}
}
