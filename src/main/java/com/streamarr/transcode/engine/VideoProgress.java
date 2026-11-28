package com.streamarr.transcode.engine;

import java.util.Optional;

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
 * segment's end, so an encode that reorders its frames leads by no less than libx264's delay and
 * the frame it writes, counted in frames of the rate it forces on its output. A copy's sample
 * durations do not show how far its source's encoder shifted its decode times, so a copy whose
 * audio runs ahead of it, and an encoder that delays by more than libx264, can still close a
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
  private final Optional<OutputFrameRate> encodedFrameRate;
  // Before any video sample, no segment's end has passed.
  private long endTicks = Long.MIN_VALUE;
  private long timescale = 1;
  // The most the video's decode end has run ahead of an audio sample that arrived after it.
  private long leadTicks;
  private long latestPresentationTime = Long.MIN_VALUE;
  // Whether a video sample presented before one that decoded ahead of it.
  private boolean reorders;

  /**
   * @param encodedFrameRate the frame rate an attempt that encodes video forces on its output;
   *     empty when the attempt copies the video
   */
  VideoProgress(SegmentIntervals intervals, Optional<OutputFrameRate> encodedFrameRate) {
    this.intervals = intervals;
    this.encodedFrameRate = encodedFrameRate;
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
      reorders |= sample.presentationTime() < latestPresentationTime;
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
    return end.isPresent()
        && endTicks
            >= end.getAsLong() + MARGIN_SECONDS * timescale + Math.max(leadTicks, leastLead());
  }

  private long leastLead() {
    if (!reorders) {
      return 0;
    }

    return encodedFrameRate
        .map(
            rate ->
                Math.ceilDiv(
                    FRAMES_OF_A_REORDERING_LEAD * timescale * rate.denominator(), rate.numerator()))
        .orElse(0L);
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
