package com.streamarr.transcode.engine;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Pattern;
import lombok.NonNull;

/** Counts FLAC frames of one bitrate scan chunk on the keyframes' exact presentation timeline. */
public final class FlacScan {
  private static final Duration MAX_DURATION = Duration.ofSeconds(30);
  private static final Duration FRAME_LOOKAHEAD = Duration.ofSeconds(1);
  private static final Pattern HEADER =
      Pattern.compile("#(tb|codec_id|channel_layout_name|media_type) (\\d+): (.+)");
  private final List<Track> tracks;
  private final SegmentIntervals intervals;
  private final int first;
  private final MediaTime start;
  private final Optional<MediaTime> end;
  private final MediaTime limit;
  private final MediaTime lastBoundary;
  private final List<String> arguments;
  private Optional<TimeBase> videoTimeBase = Optional.empty();
  private boolean videoMapped;
  private boolean reachedStart;
  private boolean reachedEnd;

  public FlacScan(@NonNull TranscodeRequest request, int count, @NonNull BigDecimal inputStart) {
    intervals = request.segmentIntervals();
    first = request.startSequenceNumber();
    start = intervals.startTimeOf(first);
    var last = request.exactSegmentStarts().orElseThrow().ticks().size() - 1;
    lastBoundary = intervals.startTimeOf(last);
    end = last == first + count ? Optional.of(lastBoundary) : Optional.empty();
    limit = limitFrom(start);

    var until = end.orElse(limit).truncatedToNanoseconds().plus(FRAME_LOOKAHEAD);
    arguments =
        FfmpegCommandBuilder.flacScanArguments(
            request, until, input(request.sourcePath(), inputStart, until));
    tracks =
        request.transcodeDecision().renditions().stream()
            .map(track -> new Track(track, count))
            .toList();
  }

  public static void validateDuration(@NonNull ExactSegmentStarts starts, boolean firstChunk) {
    var first = new MediaTime(starts.ticks().get(firstChunk ? 0 : 1), starts.timeBase());
    var last = new MediaTime(starts.ticks().getLast(), starts.timeBase());
    if (last.compareTo(limitFrom(first)) > 0) {
      throw new IllegalArgumentException("FLAC chunk exceeds the duration bound");
    }
  }

  private static MediaTime limitFrom(MediaTime start) {
    return MediaTime.of(start.truncatedToNanoseconds().plus(MAX_DURATION).plusNanos(1));
  }

  /** The beginning of the same input, bounded even when a selected stream has no packets. */
  public static List<String> firstFramesInput(
      @NonNull Path source, @NonNull BigDecimal inputStart) {
    return input(source, inputStart, FRAME_LOOKAHEAD);
  }

  // -t closes each stream separately. Concat's outpoint sends EOF to all decoders on the
  // first DTS past the video boundary plus FFmpeg's 10 s interleave buffer and frame lookahead.
  // An explicit duration lets the demuxer seek without reading the file up to the chunk.
  private static List<String> input(Path source, BigDecimal inputStart, Duration until) {
    var path = source.toAbsolutePath().toString();
    if (path.contains("\n") || path.contains("\r")) {
      throw new IllegalArgumentException("A concat file name must occupy one line");
    }

    var duration = BigDecimal.valueOf(until.plusSeconds(10).toNanos(), 9);
    var script =
        """
        file 'file:%s'
        duration %s
        outpoint %s
        """
            .formatted(
                path.replace("'", "'\\''"),
                duration.toPlainString(),
                inputStart.add(duration).toPlainString());
    var data = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_8));
    return List.of(
        "-f",
        "concat",
        "-safe",
        "0",
        "-auto_convert",
        "0",
        "-protocol_whitelist",
        "data,file",
        "-i",
        "data:text/plain;base64," + data);
  }

  public List<String> arguments() {
    return arguments;
  }

  public void take(@NonNull String line) {
    if (line.startsWith("#")) {
      header(line);
      return;
    }

    var fields = line.split(",", 7);
    if (fields.length < 6 || !fields[5].strip().matches("0x[0-9a-fA-F]{8}")) {
      throw new IllegalArgumentException("Malformed framecrc packet");
    }

    var index = Integer.parseInt(fields[0].strip());
    var pts = Long.parseLong(fields[2].strip());
    if (index == tracks.size()) {
      video(new MediaTime(pts, videoTimeBase.orElseThrow()));
      return;
    }

    tracks.get(index).packet(pts, fields);
  }

  private void header(String line) {
    var match = HEADER.matcher(line);
    if (!match.matches()) {
      return;
    }

    var index = Integer.parseInt(match.group(2));
    var name = match.group(1);
    var value = match.group(3);
    if (index != tracks.size()) {
      tracks.get(index).header(name, value);
      return;
    }

    if (name.equals("media_type")) {
      videoMapped = value.equals("video");
    }

    if (name.equals("tb")) {
      var parts = value.split("/");
      videoTimeBase = Optional.of(new TimeBase(Long.parseLong(parts[0]), Long.parseLong(parts[1])));
    }
  }

  private void video(MediaTime time) {
    if (time.ticks() == Long.MIN_VALUE) {
      throw new IllegalArgumentException("Missing video presentation time");
    }

    withinLastChunk(time);
    reachedStart |= first == 0 || time.compareTo(start) <= 0;
    reachedEnd |= time.compareTo(lastBoundary) >= 0;
  }

  private void withinLastChunk(MediaTime time) {
    if (end.isEmpty() && time.compareTo(limit) > 0) {
      throw new IllegalArgumentException("The last FLAC chunk runs past the duration bound");
    }
  }

  public boolean complete() {
    return videoMapped && reachedStart && reachedEnd && tracks.stream().allMatch(Track::complete);
  }

  public List<Track> tracks() {
    if (!complete()) {
      throw new IllegalStateException("Incomplete FLAC measurement");
    }

    return tracks;
  }

  public final class Track {
    private final int streamIndex;
    private final String layout;
    private final int rate;
    private final int frameSize;
    private final long maximumBytes;
    private final long firstFrame;
    private final boolean startsInChunk;
    private final int[] intervalBytes;
    private final int[] intervalFrames;
    private boolean timeBaseMatches;
    private boolean layoutMatches;
    private boolean isFlac;
    private boolean finished;
    private boolean shortFrame;
    private OptionalLong next = OptionalLong.empty();
    private OptionalLong startTime = OptionalLong.empty();
    private OptionalLong endTime = OptionalLong.empty();
    private long bytes;
    private long frames;

    private Track(AudioRendition track, int count) {
      streamIndex = track.streamIndex();
      layout = track.decision().channelLayout().orElseThrow().name();
      rate = track.decision().outputSampleRate().orElseThrow();
      frameSize = AudioEncodeOptions.flacFrameSamples(rate);
      var samples = new TimeBase(1, rate);
      var origin = track.firstSample().orElseThrow().mediaTime().roundedIn(samples);
      var from = start.ceilIn(samples);
      var skipped = Math.max(0L, Math.ceilDiv(Math.subtractExact(from, origin), frameSize));
      firstFrame = Math.addExact(origin, Math.multiplyExact(skipped, frameSize));
      startsInChunk =
          origin >= from && (end.isEmpty() || origin < end.orElseThrow().ceilIn(samples));
      var channels = track.decision().channels();
      var depth = track.decision().outputBitDepth().orElseThrow();
      // FFmpeg's flac_get_max_frame_size includes the header, subframe headers and CRC.
      // Stereo decorrelation can store a side channel one bit wider than the written samples.
      var bits = (long) frameSize * (channels * depth + (channels == 2 ? 1 : 0));
      maximumBytes = 16 + channels * ((depth + 14) / Byte.SIZE) + Math.ceilDiv(bits, Byte.SIZE) + 2;
      intervalBytes = new int[count];
      intervalFrames = new int[count];
    }

    private void header(String name, String value) {
      if (name.equals("tb")) {
        timeBaseMatches = value.equals("1/" + rate);
      }

      if (name.equals("channel_layout_name")) {
        layoutMatches = value.equals(layout);
      }

      if (name.equals("codec_id")) {
        isFlac = value.equals("flac");
      }
    }

    private void packet(long pts, String[] fields) {
      var duration = Integer.parseInt(fields[3].strip());
      var size = Integer.parseInt(fields[4].strip());
      if (finished || pts != Long.parseLong(fields[1].strip()) || pts != next.orElse(pts)) {
        throw new IllegalArgumentException("Discontinuous FLAC frame listing");
      }

      // The pinned encoder flushes one empty packet carrying the final STREAMINFO.
      if (duration == 0
          && size == 0
          && pts == next.orElse(0)
          && fields.length == 7
          && fields[6].strip().matches("S=1, New Extradata, +34, 0x[0-9a-fA-F]{8}")) {
        finished = true;
        return;
      }

      if (shortFrame || size <= 0 || size > maximumBytes || duration <= 0 || duration > frameSize) {
        throw new IllegalArgumentException("Invalid FLAC frame");
      }

      withinLastChunk(new MediaTime(pts, new TimeBase(1, rate)));
      shortFrame = duration < frameSize;
      next = OptionalLong.of(Math.addExact(pts, duration));
      long interval = intervals.numberAt(pts, rate) - first;
      if (interval < 0 || interval >= intervalBytes.length) {
        return;
      }

      var i = (int) interval;
      intervalBytes[i] = Math.addExact(intervalBytes[i], size);
      intervalFrames[i] = Math.incrementExact(intervalFrames[i]);
      bytes = Math.addExact(bytes, size);
      frames++;
      startTime = OptionalLong.of(startTime.orElse(pts));
      endTime = next;
    }

    private boolean complete() {
      var startsOnGrid =
          startTime.isPresent() ? startTime.getAsLong() == firstFrame : !startsInChunk;
      return finished && timeBaseMatches && layoutMatches && isFlac && startsOnGrid;
    }

    public int streamIndex() {
      return streamIndex;
    }

    public long bytes() {
      return bytes;
    }

    public long frames() {
      return frames;
    }

    public OptionalLong start() {
      return startTime;
    }

    public OptionalLong end() {
      return endTime;
    }

    public int[] intervalBytes() {
      return intervalBytes.clone();
    }

    public int[] intervalFrames() {
      return intervalFrames.clone();
    }
  }
}
