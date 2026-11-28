package com.streamarr.transcode.engine;

/**
 * Tracks how far a job attempt's video has arrived, by the decode end of its latest video sample.
 * FFmpeg writes no sign that a stream has ended before the whole input ends, so once the audio ends
 * before the video, only the video shows how far the audio has arrived: the muxer interleaves each
 * audio sample with the video around it, unless the input's audio trails its video by more than the
 * muxer's interleave bound or an audio encoder flushes its last frames once the input ends.
 *
 * <p>The muxer interleaves on the input's decode times, while the output's video decode times can
 * run ahead of them: with B-frames the mp4 muxer shifts the video's decode times by the encoder's
 * reordering delay, two frames for libx264, which is two seconds at one frame per second. So the
 * video leads the audio beside it by that delay, and a segment waits for the video to run past its
 * end by the margin plus the most the video has led an audio sample that arrived beside it.
 *
 * <p>The video shows that lead only once an audio sample arrives behind it. An encoder's lookahead
 * can hold its first frames back long enough that the audio runs ahead of the video to the first
 * segment's end, so a video that reorders its frames, encoded or copied, leads by no less than
 * libx264's delay and the frame it writes, counted in the first of its frames that presents out of
 * decode order. A copy whose source's encoder delays its decode times by more, by frames longer
 * than that first one, or without ever presenting a frame out of decode order, can still close a
 * segment, or stop at the advertised end, before its last audio arrives.
 */
final class VideoProgress {

  // In the recorded outputs an audio sample trails the video written before it by at most 0.162 s,
  // apart from encoded audio that ends long before the video in a recording made from one input:
  // the muxer stops holding the video for it 10 s after its last packet, and the encoder's last
  // frames come out only once the whole input has ended. No margin short of the whole output
  // covers that audio, and the assembler fails an attempt whose audio arrives after its segment.
  private static final long MARGIN_SECONDS = 1;
  // libx264's two reordered frames and the frame it writes.
  private static final long FRAMES_OF_A_REORDERING_LEAD = 3;

  private final SegmentIntervals intervals;
  // Before any video sample, no segment's end has passed.
  private long endTicks = Long.MIN_VALUE;
  private long timescale = 1;
  // The most the video's decode end has run ahead of an audio sample that arrived after it.
  private long leadTicks;
  private long latestPresentationTime = Long.MIN_VALUE;
  // The duration of the first video sample that presented before one decoded ahead of it, 0 until
  // one has. The frames at the video's start fix the muxer's shift of its decode times, so later
  // frames, shorter or held for long, leave it as it was. A sample's duration is its decode
  // interval, which a picture held after a reordered one can stretch to minutes.
  private long firstReorderedFrameTicks;

  VideoProgress(SegmentIntervals intervals) {
    this.intervals = intervals;
  }

  /**
   * Widens the video's lead to how far its decode end has run ahead of an audio sample that arrives
   * now, before the video of the sample's fragment.
   *
   * @throws FragmentedMp4Exception when the audio sample's presentation time overflows a signed
   *     64-bit value in the video's timescale
   */
  void addAudioArrival(long presentationTime, long audioTimescale) {
    if (endTicks == Long.MIN_VALUE) {
      return;
    }

    leadTicks = Math.max(leadTicks, endTicks - inVideoTicks(presentationTime, audioTimescale));
  }

  /** Advances to the decode end of the fragment's last video sample, if it carries one. */
  void add(Fragment fragment) {
    if (fragment.videoSamples().isEmpty()) {
      return;
    }

    for (var sample : fragment.videoSamples()) {
      if (firstReorderedFrameTicks == 0 && sample.presentationTime() < latestPresentationTime) {
        firstReorderedFrameTicks = sample.duration();
      }

      latestPresentationTime = Math.max(latestPresentationTime, sample.presentationTime());
    }

    var last = fragment.videoSamples().getLast();
    endTicks = last.decodeTime() + last.duration();
    timescale = fragment.tracks().video().orElseThrow().timescale();
  }

  /**
   * Whether the video has run a margin and its lead past the end of segment {@code number}, after
   * which the segment closes without waiting for an audio sample of a later one.
   */
  boolean hasPassed(long number) {
    var end = intervals.endOf(number, timescale);
    var leastLead = FRAMES_OF_A_REORDERING_LEAD * firstReorderedFrameTicks;
    return end.isPresent()
        && endTicks
            >= end.getAsLong() + MARGIN_SECONDS * timescale + Math.max(leadTicks, leastLead);
  }

  private long inVideoTicks(long presentationTime, long audioTimescale) {
    try {
      return Math.floorDiv(Math.multiplyExact(presentationTime, timescale), audioTimescale);
    } catch (ArithmeticException _) {
      throw FragmentedMp4Exception.malformed(
          "audio sample at "
              + presentationTime
              + " overflows a signed 64-bit value in the video's timescale");
    }
  }
}
