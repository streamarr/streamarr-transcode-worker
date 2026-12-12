package com.streamarr.transcode.engine.fmp4;

import com.streamarr.transcode.engine.MediaTime;
import com.streamarr.transcode.engine.OutputFrameRate;
import com.streamarr.transcode.engine.SegmentIntervals;
import com.streamarr.transcode.engine.VideoDecision;
import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception.Reason;
import com.streamarr.transcode.engine.fmp4.GroupingOutcome.NothingClosed;
import com.streamarr.transcode.engine.fmp4.GroupingOutcome.SegmentNumberSkipped;
import com.streamarr.transcode.engine.fmp4.GroupingOutcome.SegmentsClosed;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import lombok.Singular;

/**
 * Assembles the units a producer reads, in arrival order, into the segments it delivers: the
 * initialization segment, its HEVC records holding only the static HDR metadata that the copy
 * plans, and each media segment, rebuilt as one {@code moof} and one {@code mdat}, its video
 * samples rewritten as the copy's bitstream rewrites list. A media segment holds the video of the
 * fragments its grouper groups and the audio samples that start inside its interval, whichever
 * fragment carried them. It closes once its grouper has closed it and an audio sample of a later
 * segment has arrived or the video has run a margin past its end, at once when the movie has no
 * sound track, or when the output ends. No segment takes audio past its interval, not even the last
 * when the audio outlasts the video. An AV1 encode's {@code av1C} takes the sequence header of the
 * first video sample, so the assembler holds that initialization segment back until the first
 * fragment that carries video.
 */
public final class SegmentAssembler {

  private final SegmentGrouper grouper;
  private final AudioSampleQueue audio;
  private final VideoProgress video;
  // Segments whose video the grouper closed while audio of their interval may still arrive.
  private final Deque<AwaitingSegment> awaitingAudio = new ArrayDeque<>();
  private final long maximumSegmentBytes;
  private final Optional<OutputFrameRate> encodedFrameRate;
  private final VideoDecision videoDecision;
  private final boolean requiresSoundTrack;
  private final List<Integer> renditionStreamIndexes;
  private final Map<Integer, Integer> droppedPrimingSamples;
  private final List<RenditionAssembler> renditions;
  // Renditions' media segments that closed while an AV1 encode holds the initialization segments.
  private final List<ClosedSegment> renditionSegmentsAwaitingInitialization = new ArrayList<>();
  // Set by the initialization segment, which the reader returns before any fragment.
  private Optional<VideoSampleRewrite> sampleRewrite = Optional.empty();
  // An AV1 encode's initialization segments, held until the first fragment that carries video.
  private Optional<ReadInitialization> heldInitialization = Optional.empty();

  /**
   * @param intervals the media segments' intervals, which decide the segment of each keyframe and
   *     audio sample
   * @param startSequenceNumber the first segment this job attempt delivers; segments below it are
   *     preroll and are discarded
   * @param maximumSegmentBytes the largest media segment the assembler delivers, and the most bytes
   *     of fragments it holds for one
   * @param encodedFrameRate the frame rate an attempt that encodes video forces on its output, so
   *     that the assembler refuses a fragment holding a video sample shorter than half a frame, and
   *     that the video holds a segment open for the frames a reordering encoder delays; empty when
   *     the attempt copies the video, whose sample durations follow the source
   * @param videoDecision the video that the initialization segment must declare
   * @param requiresSoundTrack whether the initialization segment must declare a sound track
   * @param renditionStreamIndexes the source stream index that names each rendition, in the order
   *     of the output's sound tracks; empty for a job whose variant carries its own audio and for
   *     one that requires a sound track
   * @param copiedRenditionOrigins each copied rendition's first sample on the output's timeline, by
   *     its source stream index
   * @param droppedPrimingSamples the priming samples that each rendition drops from the start of
   *     its track, by its source stream index, by which the PreSkip of the rendition's Opus track
   *     falls
   * @param paddedAudioEnd the advertised end of an attempt that pads its audio with silence, at or
   *     after which the assembler drops every audio sample; empty for any other attempt
   * @param readsFromAKeyframeSeek whether the attempt reads the source from a positive seek
   *     position, so that an encode from a later segment that opens that segment after the first
   *     frame at or after its start fails rather than deliver a segment that misses pictures
   */
  @Builder
  private SegmentAssembler(
      @NonNull SegmentIntervals intervals,
      int startSequenceNumber,
      long maximumSegmentBytes,
      @NonNull Optional<OutputFrameRate> encodedFrameRate,
      @NonNull VideoDecision videoDecision,
      boolean requiresSoundTrack,
      @Singular("renditionStreamIndex") List<Integer> renditionStreamIndexes,
      @Singular Map<Integer, MediaTime> copiedRenditionOrigins,
      @Singular Map<Integer, Integer> droppedPrimingSamples,
      @NonNull Optional<Duration> paddedAudioEnd,
      boolean readsFromAKeyframeSeek) {
    if (requiresSoundTrack && !renditionStreamIndexes.isEmpty()) {
      throw new IllegalArgumentException(
          "a rendition job requires no sound track: its split requires one for each rendition");
    }

    this.grouper = new SegmentGrouper(intervals, startSequenceNumber, maximumSegmentBytes);
    if (readsFromAKeyframeSeek && startSequenceNumber > 0) {
      var start = intervals.startTimeOf(startSequenceNumber);
      encodedFrameRate.ifPresent(
          rate -> grouper.refuseAFirstSegmentOpenedAfter(rate.firstFrameAtOrAfter(start)));
    }

    this.audio = new AudioSampleQueue(intervals, startSequenceNumber, paddedAudioEnd);
    this.video = new VideoProgress(intervals, encodedFrameRate);
    this.maximumSegmentBytes = maximumSegmentBytes;
    this.encodedFrameRate = encodedFrameRate;
    this.videoDecision = videoDecision;
    this.requiresSoundTrack = requiresSoundTrack;
    this.renditionStreamIndexes = List.copyOf(renditionStreamIndexes);
    this.droppedPrimingSamples = Map.copyOf(droppedPrimingSamples);
    this.renditions =
        IntStream.range(0, renditionStreamIndexes.size())
            .mapToObj(
                index ->
                    RenditionAssembler.builder()
                        .streamIndex(renditionStreamIndexes.get(index))
                        .soundTrack(index)
                        .intervals(intervals)
                        .startSequenceNumber(startSequenceNumber)
                        .maximumSegmentBytes(maximumSegmentBytes)
                        .copiedOrigin(
                            Optional.ofNullable(
                                copiedRenditionOrigins.get(renditionStreamIndexes.get(index))))
                        .build())
            .toList();
  }

  /**
   * Reports the segments the unit closes, in order. A keyframe that skips a segment number closes
   * the open segment and every segment awaiting audio, and the assembler reports them with the
   * failure that ends the output once they are delivered.
   *
   * @throws FragmentedMp4Exception when the initialization segment it delivers declares no sound
   *     track that it requires or other video than the decision, when the first video sample of an
   *     AV1 encode holds no sequence header that matches its {@code av1C}, when a video sample that
   *     the copy rewrites cannot be read, when the grouper refuses the fragment, when it holds a
   *     short video sample, an audio sample that starts before the one before it or one whose
   *     segment has closed, or when the rewritten initialization segment or a segment it closes is
   *     larger than the segment cap once rebuilt, after which nothing is delivered, not even the
   *     segments it would close
   */
  public Closing accept(@NonNull Mp4Unit unit) {
    return switch (unit) {
      case InitializationSegment output -> {
        requireSoundTrack(output);
        var split =
            RenditionSplit.of(videoDecision, output, renditionStreamIndexes)
                .withoutPrimingOf(droppedPrimingSamples);
        for (var index = 0; index < renditions.size(); index++) {
          renditions.get(index).readInitialization(split.renditions().get(index).segment());
        }

        yield closingOf(new ReadInitialization(split, output.bytes().length));
      }
      case Fragment fragment -> closingOf(fragment);
    };
  }

  private Closing closingOf(ReadInitialization initialization) {
    var split = initialization.split();
    var checked =
        delivered(
            initialization.readBytes(),
            InitializationSegmentRewrite.rewrite(videoDecision, split.variant()));
    if (InitializationSegmentRewrite.awaitsFirstVideoSample(videoDecision, split.variant())) {
      // The checks have refused at once what the first video sample cannot change.
      heldInitialization = Optional.of(initialization);
      return Closing.of(List.of());
    }

    return Closing.of(initialization.closedWith(checked));
  }

  private ClosedInitialization delivered(long readBytes, InitializationSegment delivered) {
    requireWithinTheCap(delivered);
    VideoOutputCheck.requireMatch(videoDecision, delivered);
    sampleRewrite = VideoSampleRewrite.of(videoDecision, delivered, maximumSegmentBytes);
    return new ClosedInitialization(delivered, readBytes);
  }

  /**
   * The memory that the renditions' copies of the unit's samples take, which accepting it adds to
   * what the reader read; zero for a job without renditions.
   */
  public long copiedBytesOf(Mp4Unit unit) {
    if (renditions.isEmpty() || !(unit instanceof Fragment fragment)) {
      return 0;
    }

    var samples = fragment.soundTrackSamples().stream().flatMap(track -> track.samples().stream());
    var sampleBytes = samples.mapToLong(Sample::size).summaryStatistics();
    return sampleBytes.getSum() + Fragment.heapBytesOf(sampleBytes.getCount());
  }

  // The renditions copy their samples before the variant's rewrite, and the held initialization
  // segments go out ahead of whatever the first fragment with video closes.
  private Closing closingOf(Fragment fragment) {
    var renditionSegments = new ArrayList<ClosedSegment>();
    renditions.forEach(rendition -> renditionSegments.addAll(rendition.accept(fragment)));
    var view = assemblyViewOf(fragment);
    if (!renditionStreamIndexes.isEmpty() && view.videoSamples().isEmpty()) {
      return Closing.of(releasedOnceInitialized(renditionSegments));
    }

    var closed = new ArrayList<ClosedSegment>(initializationReleasedBy(view));
    closed.addAll(renditionSegments);
    var closing = closingOfRewritten(checkedForShortSamples(rewritten(view)));
    closed.addAll(closing.closedSegments());
    return new Closing(closed, closing.failure());
  }

  private List<ClosedSegment> releasedOnceInitialized(List<ClosedSegment> renditionSegments) {
    if (heldInitialization.isEmpty()) {
      return renditionSegments;
    }

    renditionSegmentsAwaitingInitialization.addAll(renditionSegments);
    return List.of();
  }

  // A rendition job's variant takes the fragment's video alone, so a fragment without video closes
  // nothing for it.
  private Fragment assemblyViewOf(Fragment fragment) {
    return renditionStreamIndexes.isEmpty() ? fragment : fragment.videoOnly();
  }

  private List<ClosedSegment> initializationReleasedBy(Fragment fragment) {
    if (heldInitialization.isEmpty() || fragment.videoSamples().isEmpty()) {
      return List.of();
    }

    var held = heldInitialization.get();
    heldInitialization = Optional.empty();
    var firstVideoSample = fragment.videoSamples().getFirst();
    var sample =
        ByteBuffer.wrap(
                fragment.mediaDataBox(),
                firstVideoSample.mediaDataPosition(),
                Math.toIntExact(firstVideoSample.size()))
            .slice();
    var released =
        new ArrayList<>(
            held.closedWith(
                delivered(
                    held.readBytes(),
                    InitializationSegmentRewrite.rewrite(
                        videoDecision, held.split().variant(), sample))));
    released.addAll(renditionSegmentsAwaitingInitialization);
    renditionSegmentsAwaitingInitialization.clear();
    return released;
  }

  private void requireSoundTrack(InitializationSegment segment) {
    if (requiresSoundTrack && !CodecConfigurationReader.declaresSoundTrack(segment)) {
      throw new FragmentedMp4Exception(
          Reason.NO_SOUND_TRACK, "the initialization segment declares no sound track");
    }
  }

  /**
   * Ends the grouping at the end of the output and drops the audio after the last segment's
   * interval, of segments no keyframe opened because the video ended first, and an AV1 encode's
   * initialization segment held for a video sample that never came, with the renditions' segments
   * behind it. The assembler then holds only what the segments that {@link #finish()} closes need.
   */
  public void dropAudioAfterTheLastSegment() {
    if (heldInitialization.isPresent()) {
      dropTheRenditionsSegments();
    }

    heldInitialization = Optional.empty();
    grouper.finish().map(AwaitingSegment::of).ifPresent(awaitingAudio::addLast);
    if (!awaitingAudio.isEmpty()) {
      audio.discardAfter(awaitingAudio.getLast().sequenceNumber());
    }
  }

  /**
   * The segments the end of the output closes: every one awaiting audio, and the last, each with
   * only the audio of its own interval, then each rendition's open segment; the audio after the
   * last segment's interval is dropped first.
   *
   * @throws FragmentedMp4Exception when one is larger than the segment cap once rebuilt
   */
  public List<ClosedSegment> finish() {
    dropAudioAfterTheLastSegment();
    var closed = closeEveryAwaiting();
    audio.discard();
    renditions.forEach(rendition -> rendition.finish().ifPresent(closed::add));
    return List.copyOf(closed);
  }

  // Without the initialization segments, no rendition's media segment is delivered.
  private void dropTheRenditionsSegments() {
    renditionSegmentsAwaitingInitialization.clear();
    renditions.forEach(RenditionAssembler::discard);
  }

  /**
   * The memory of the units the assembler holds: an initialization segment held back, the fragments
   * and their samples' heap of the open or first segment, the segments awaiting audio and the audio
   * held for later ones, and the renditions' open copies and segments awaiting initialization.
   */
  public long heldBytes() {
    return heldInitialization.map(ReadInitialization::readBytes).orElse(0L)
        + heldFragments().stream().mapToLong(Fragment::heldBytes).sum()
        + renditions.stream().mapToLong(RenditionAssembler::heldBytes).sum()
        + renditionSegmentsAwaitingInitialization.stream()
            .mapToLong(ClosedSegment::heldBytes)
            .sum();
  }

  /**
   * Drops every unit the assembler holds, which the producer then never delivers: an initialization
   * segment held back, the fragments of the open segment and of those awaiting audio, the audio
   * held for later ones, and the renditions' open and held segments.
   */
  public void discardHeldFragments() {
    heldInitialization = Optional.empty();
    dropTheRenditionsSegments();
    grouper.discardOpenFragments();
    awaitingAudio.clear();
    audio.discard();
  }

  // The reader admitted the segment as FFmpeg wrote it, before the rewrite could lengthen it.
  private void requireWithinTheCap(InitializationSegment delivered) {
    if (delivered.bytes().length > maximumSegmentBytes) {
      throw new FragmentedMp4Exception(
          Reason.EXCEEDS_SEGMENT_CAP,
          "the rewritten initialization segment takes "
              + delivered.bytes().length
              + " bytes, over the segment cap of "
              + maximumSegmentBytes);
    }
  }

  private Fragment rewritten(Fragment fragment) {
    return sampleRewrite.map(rewrite -> rewrite.rewrite(fragment)).orElse(fragment);
  }

  private Fragment checkedForShortSamples(Fragment fragment) {
    return encodedFrameRate.map(fragment::requireNoShortVideoSample).orElse(fragment);
  }

  private Closing closingOfRewritten(Fragment fragment) {
    audio
        .add(fragment)
        .ifPresent(
            sample ->
                video.addAudioArrival(
                    sample.presentationTime(),
                    fragment.tracks().audio().orElseThrow().timescale()));
    video.add(fragment);
    return switch (grouper.accept(fragment)) {
      case NothingClosed _ -> Closing.of(closeEveryCompleted());
      case SegmentsClosed(var segments) -> {
        awaitAudio(segments);
        yield Closing.of(closeEveryCompleted());
      }
      case SegmentNumberSkipped skipped -> {
        awaitAudio(skipped.closedSegments());
        yield new Closing(closeEveryAwaiting(), Optional.of(skipped.failure()));
      }
    };
  }

  private void awaitAudio(List<MediaSegment> segments) {
    segments.stream().map(AwaitingSegment::of).forEach(awaitingAudio::addLast);
  }

  // Closes each segment awaiting audio, in order, once no audio of its interval can still arrive.
  private List<ClosedSegment> closeEveryCompleted() {
    var closed = new ArrayList<ClosedSegment>();
    while (!awaitingAudio.isEmpty() && hasPassed(awaitingAudio.getFirst().sequenceNumber())) {
      closed.add(closeFirstAwaiting(List.of()));
    }

    return closed;
  }

  /** Whether the video and every rendition have passed this segment. */
  public boolean everyTrackHasPassed(long sequenceNumber) {
    return video.hasPassed(sequenceNumber)
        && renditions.stream().allMatch(rendition -> rendition.hasPassed(sequenceNumber));
  }

  private boolean hasPassed(long sequenceNumber) {
    return audio.hasPassed(sequenceNumber) || video.hasPassed(sequenceNumber);
  }

  private List<ClosedSegment> closeEveryAwaiting() {
    var closed = new ArrayList<ClosedSegment>();
    while (!awaitingAudio.isEmpty()) {
      closed.add(closeFirstAwaiting(List.of()));
    }

    return closed;
  }

  // Closes the first segment awaiting audio with the audio samples of its interval and any
  // further samples given.
  private ClosedSegment closeFirstAwaiting(List<CarriedSample> furtherAudio) {
    var segment = awaitingAudio.removeFirst();
    var audioSamples = new ArrayList<>(audio.close(segment.sequenceNumber()));
    audioSamples.addAll(furtherAudio);
    var rebuilt =
        RebuiltSegment.builder()
            .sequenceNumber(segment.sequenceNumber())
            .videoSamples(segment.videoSamples())
            .audioSamples(audioSamples)
            .stillHeld(heldFragments())
            .build();
    if (rebuilt.byteLength() > maximumSegmentBytes) {
      throw new FragmentedMp4Exception(
          Reason.EXCEEDS_SEGMENT_CAP,
          "media segment "
              + segment.sequenceNumber()
              + " takes "
              + rebuilt.byteLength()
              + " bytes as one moof and mdat, over the segment cap of "
              + maximumSegmentBytes);
    }

    return rebuilt;
  }

  private Set<Fragment> heldFragments() {
    var held = Collections.newSetFromMap(new IdentityHashMap<Fragment, Boolean>());
    held.addAll(grouper.heldFragments());
    awaitingAudio.forEach(
        segment -> segment.videoSamples().forEach(sample -> held.add(sample.fragment())));
    audio.heldFragments().forEach(held::add);
    return held;
  }

  // Keeps only the video samples, which reference the fragments that carried them, so that the
  // assembler references exactly the fragments heldFragments() counts. The audio queue holds the
  // fragments of the audio the segment still takes; the grouper's other fragments of it, such as
  // an audio-only fragment of an earlier segment's audio, hold nothing it delivers.
  private record AwaitingSegment(int sequenceNumber, List<CarriedSample> videoSamples) {

    static AwaitingSegment of(MediaSegment segment) {
      return new AwaitingSegment(segment.sequenceNumber(), segment.videoSamples());
    }
  }

  // The split of the output's initialization segment, and the output's length, which the reader
  // holds until the variant's segment is delivered.
  private record ReadInitialization(RenditionSplit split, long readBytes) {

    // The variant's segment as delivered, then each rendition's.
    List<ClosedSegment> closedWith(ClosedInitialization variant) {
      return Stream.<ClosedSegment>concat(Stream.of(variant), split.renditions().stream()).toList();
    }
  }

  /**
   * What one unit closes.
   *
   * @param closedSegments the segments to deliver next, in order; empty when the unit closed none
   * @param failure why the output fails once the closed segments are delivered; empty unless the
   *     unit skipped a segment number
   */
  public record Closing(
      @NonNull List<ClosedSegment> closedSegments,
      @NonNull Optional<FragmentedMp4Exception> failure) {

    public Closing {
      closedSegments = List.copyOf(closedSegments);
    }

    private static Closing of(List<ClosedSegment> closedSegments) {
      return new Closing(closedSegments, Optional.empty());
    }
  }
}
