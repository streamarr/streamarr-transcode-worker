package com.streamarr.transcode.engine.subtitle;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import lombok.NonNull;

/** The ffprobe and FFmpeg commands of a subtitle extraction, each at the lowest priority. */
record SubtitleCommands(@NonNull String ffmpegPath, @NonNull String ffprobePath) {

  private static final List<String> LOWEST_PRIORITY = List.of("nice", "-n", "19");
  private static final String ERRORS_ONLY = "error";
  private static final List<String> FFMPEG_OPTIONS =
      List.of("-nostdin", "-v", ERRORS_ONLY, "-copyts");
  private static final String CARRIER_FORMAT = "matroska";
  private static final String FILTER_GRAPH_FORMAT = "lavfi";
  private static final String WEBVTT = "webvtt";
  // A cue that ends by media time zero is dropped, since the carrier would give a zero-duration cue
  // at zero its neighbor's duration; a cue that spans zero starts there.
  private static final String DROP_BEFORE_ZERO_THEN_CLAMP =
      "noise=drop=lte(pts+duration\\,0)"
          + ",setts=duration=if(lt(PTS\\,0)\\,PTS+DURATION\\,DURATION)"
          + ":pts=max(PTS\\,0):dts=max(DTS\\,0)";
  private static final String CLAMP_AT_ZERO = "setts=pts=max(PTS\\,0):dts=max(DTS\\,0)";

  /**
   * Lists every stream of a media or subtitle file by its index, codec type and codec name, and the
   * file's start time.
   */
  List<String> probe(@NonNull Path media) {
    return ffprobe(List.of(), "stream=index,codec_type,codec_name:format=start_time", media);
  }

  /**
   * Lists only the media file's attachments, with their lengths, file names and media types, whose
   * tags can be of any length.
   */
  List<String> attachmentProbe(@NonNull Path media) {
    return ffprobe(
        List.of("-select_streams", "t"),
        "stream=index,codec_type,extradata_size:stream_tags=filename,mimetype",
        media);
  }

  private List<String> ffprobe(List<String> selection, String entries, Path file) {
    return Stream.of(
            LOWEST_PRIORITY,
            List.of(ffprobePath, "-v", ERRORS_ONLY),
            selection,
            List.of("-show_entries", entries, "-of", "json"),
            List.of(file.toString()))
        .flatMap(List::stream)
        .toList();
  }

  /** Copies the tracks' streams into one Matroska carrier, encoding each mov_text to WebVTT. */
  List<String> pass(@NonNull Path media, @NonNull List<GatedTrack> tracks) {
    var arguments = new ArrayList<>(List.of("-start_at_zero", "-i", media.toString()));
    // A silent filler gives the carrier a packet, so FFmpeg can read it back when no track has one.
    arguments.addAll(
        List.of("-f", FILTER_GRAPH_FORMAT, "-t", "0.001", "-i", "anullsrc=r=8000:cl=mono"));
    tracks.forEach(track -> arguments.addAll(List.of("-map", "0:" + track.streamIndex())));
    arguments.addAll(List.of("-map", "1:a", "-c", "copy"));
    for (var position = 0; position < tracks.size(); position++) {
      if (tracks.get(position).codec() == SubtitleCodec.MOV_TEXT) {
        arguments.addAll(List.of("-c:s:" + position, WEBVTT));
      }
    }

    arguments.addAll(List.of("-bsf:s", DROP_BEFORE_ZERO_THEN_CLAMP));
    // A display set has no duration, so the drop above would lose one at media time zero. FFmpeg
    // uses the last -bsf that matches a stream, so a PGS stream only clamps its times.
    for (var position = 0; position < tracks.size(); position++) {
      if (tracks.get(position).codec() == SubtitleCodec.PGS) {
        arguments.addAll(List.of("-bsf:s:" + position, CLAMP_AT_ZERO));
      }
    }

    arguments.addAll(List.of("-map_metadata", "-1", "-map_chapters", "-1"));
    arguments.addAll(List.of("-avoid_negative_ts", "disabled", "-max_error_rate", "1"));
    arguments.addAll(toStandardOutput(CARRIER_FORMAT));
    return ffmpeg(arguments);
  }

  /** Writes the document of the carrier's track at the position, from standard input. */
  List<String> document(int position, @NonNull SubtitleCodec codec) {
    var arguments = new ArrayList<>(fromStandardInput(CARRIER_FORMAT));
    arguments.addAll(List.of("-map", "0:" + position, "-c", "copy"));
    arguments.addAll(toStandardOutput(codec.format()));
    return ffmpeg(arguments);
  }

  /**
   * Writes the document of a subtitle file's first mapped subtitle stream, from the file itself; a
   * mov_text stream is encoded to WebVTT as the document is written.
   */
  List<String> subtitleFileDocument(
      @NonNull Path file, int streamIndex, @NonNull SubtitleCodec codec) {
    var arguments = new ArrayList<>(List.of("-i", file.toString(), "-map", "0:" + streamIndex));
    arguments.addAll(
        codec == SubtitleCodec.MOV_TEXT
            ? List.of("-c:s", WEBVTT, "-max_error_rate", "1")
            : List.of("-c", "copy"));
    arguments.addAll(toStandardOutput(codec.format()));
    return ffmpeg(arguments);
  }

  /** Dumps the media file's attachment stream to standard output without reading the media. */
  List<String> fontDump(@NonNull Path media, int streamIndex) {
    return ffmpeg(
        List.of(
            "-dump_attachment:" + streamIndex,
            "pipe:1",
            "-i",
            media.toString(),
            "-t",
            "0",
            "-f",
            "null",
            "-"));
  }

  /** Writes the captions that a video stream carries as WebVTT, on the stream's own clock. */
  List<String> captions(@NonNull Path media, int videoStreamIndex) {
    var arguments =
        new ArrayList<>(
            List.of(
                "-f",
                FILTER_GRAPH_FORMAT,
                "-i",
                captionGraph(media, videoStreamIndex),
                "-map",
                "0:s",
                "-c:s",
                WEBVTT));
    arguments.addAll(toStandardOutput(WEBVTT));
    return ffmpeg(arguments);
  }

  /** Lists the time of the first frame of a video stream that carries caption data. */
  List<String> firstCaptionFrame(@NonNull Path media, int videoStreamIndex) {
    return Stream.of(
            LOWEST_PRIORITY,
            List.of(ffprobePath, "-v", ERRORS_ONLY),
            List.of("-f", FILTER_GRAPH_FORMAT, "-i", captionGraph(media, videoStreamIndex)),
            List.of("-select_streams", "s", "-show_entries", "packet=pts_time"),
            List.of("-read_intervals", "%+#1", "-of", "json"))
        .flatMap(List::stream)
        .toList();
  }

  // The movie filter gives the stream's caption data as a subtitle stream. FFmpeg removes one level
  // of escaping as it parses the graph and one as it parses the filter's options.
  private static String captionGraph(Path media, int videoStreamIndex) {
    return "movie="
        + escaped(escaped(media.toString()))
        + ":streams="
        + videoStreamIndex
        + "[out0+subcc]";
  }

  private static String escaped(String text) {
    var escaped = new StringBuilder();
    text.codePoints()
        .forEach(
            codePoint -> {
              if (!isLiteral(codePoint)) {
                escaped.append('\\');
              }

              escaped.appendCodePoint(codePoint);
            });
    return escaped.toString();
  }

  private static boolean isLiteral(int codePoint) {
    return codePoint > 0x7F
        || (codePoint >= 'a' && codePoint <= 'z')
        || (codePoint >= 'A' && codePoint <= 'Z')
        || (codePoint >= '0' && codePoint <= '9')
        || "/._-".indexOf(codePoint) >= 0;
  }

  /** Converts a SubRip or ASS document on standard input to WebVTT. */
  List<String> conversion(@NonNull SubtitleCodec codec) {
    var arguments = new ArrayList<>(fromStandardInput(codec.format()));
    arguments.addAll(List.of("-c:s", WEBVTT));
    arguments.addAll(toStandardOutput(WEBVTT));
    return ffmpeg(arguments);
  }

  private static List<String> fromStandardInput(String format) {
    return List.of("-f", format, "-i", "pipe:0");
  }

  private static List<String> toStandardOutput(String format) {
    return List.of("-f", format, "pipe:1");
  }

  private List<String> ffmpeg(List<String> arguments) {
    return Stream.of(LOWEST_PRIORITY, List.of(ffmpegPath), FFMPEG_OPTIONS, arguments)
        .flatMap(List::stream)
        .toList();
  }
}
