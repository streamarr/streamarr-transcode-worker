package com.streamarr.transcode.engine.fmp4;

import com.streamarr.transcode.engine.OutputFrameRate;
import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception.Reason;
import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import lombok.Builder;
import lombok.NonNull;

/**
 * One {@code moof} with the {@code mdat} that follows it, each box's bytes exactly as read, the
 * tracks its movie declares, and the samples of its video and of each sound track in decode order,
 * the sound tracks in the order of {@link MovieTracks#soundTracks()}.
 */
@Builder
record Fragment(
    @NonNull List<byte[]> boxes,
    @NonNull MovieTracks tracks,
    @NonNull List<Sample> videoSamples,
    @NonNull List<TrackSamples> soundTrackSamples)
    implements Mp4Unit {

  // What reading, holding and rebuilding one sample takes from the heap, besides its bytes in the
  // boxes: the sample, the run entry parsed for it, the sample a segment carries, and the list
  // slots that reference them. A fragment's boxes can describe a sample in as little as one byte.
  static final long HEAP_BYTES_PER_SAMPLE = 128;

  Fragment {
    boxes = List.copyOf(boxes);
    videoSamples = List.copyOf(videoSamples);
    soundTrackSamples = List.copyOf(soundTrackSamples);
  }

  /** The samples of every sound track, track by track in the movie's order. */
  List<Sample> audioSamples() {
    return soundTrackSamples.stream().flatMap(track -> track.samples().stream()).toList();
  }

  /** The fragment as a rendition job's variant reads it: the output's video alone. */
  Fragment videoOnly() {
    return Fragment.builder()
        .boxes(boxes)
        .tracks(new MovieTracks(tracks.video(), List.of()))
        .videoSamples(videoSamples)
        .soundTrackSamples(List.of())
        .build();
  }

  /** The {@code mdat} box's bytes, where each sample's position counts from. */
  byte[] mediaDataBox() {
    return boxes.getLast();
  }

  long byteLength() {
    return boxes.stream().mapToLong(box -> box.length).sum();
  }

  /** The memory the fragment holds: its boxes' bytes and the heap its samples take. */
  long heldBytes() {
    var soundSamples = soundTrackSamples.stream().mapToLong(track -> track.samples().size()).sum();
    return byteLength() + heapBytesOf(videoSamples.size() + soundSamples);
  }

  /** The heap that this many samples take once the reader builds them. */
  static long heapBytesOf(long sampleCount) {
    return Math.multiplyExact(sampleCount, HEAP_BYTES_PER_SAMPLE);
  }

  /** The start of the fragment's video track; empty when it carries no video sample. */
  Optional<VideoStart> videoStart() {
    return tracks.video().flatMap(track -> track.startOf(videoSamples));
  }

  /** The shortest duration among the fragment's video samples, in the video track's timescale. */
  OptionalLong shortestVideoSampleDuration() {
    return videoSamples.stream().mapToLong(Sample::duration).min();
  }

  // SVT-AV1 can emit packets out of decode order; FFmpeg then rewrites their timestamps into
  // samples of a tick or so, which fail to decode even when FFmpeg exits cleanly (upstream #2385).
  Fragment requireNoShortVideoSample(OutputFrameRate frameRate) {
    var timescale = videoStart().map(VideoStart::timescale);
    var shortest = shortestVideoSampleDuration();
    if (timescale.isEmpty() || shortest.isEmpty()) {
      return this;
    }

    var twiceSample =
        BigInteger.valueOf(shortest.getAsLong())
            .multiply(BigInteger.TWO)
            .multiply(BigInteger.valueOf(frameRate.numerator()));
    var frame =
        BigInteger.valueOf(timescale.orElseThrow())
            .multiply(BigInteger.valueOf(frameRate.denominator()));
    if (twiceSample.compareTo(frame) >= 0) {
      return this;
    }

    throw new FragmentedMp4Exception(
        Reason.SHORT_VIDEO_SAMPLE,
        "a video sample of "
            + shortest.getAsLong()
            + " ticks lasts less than half a frame at "
            + frameRate.ffmpegArgument()
            + " frames per second and a timescale of "
            + timescale.orElseThrow());
  }
}
