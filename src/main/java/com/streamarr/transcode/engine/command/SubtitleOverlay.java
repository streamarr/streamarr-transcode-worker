package com.streamarr.transcode.engine.command;

import com.streamarr.transcode.engine.HdrTransfer;
import com.streamarr.transcode.engine.OutputFrameRate;
import java.util.List;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * The filters that draw an image subtitle onto each picture of an encode (ADR 0097): the part of a
 * filter graph that follows the picture in its planar format on the output's frame grid.
 *
 * @param subtitleInput the subtitle stream as a filter graph names it: its input's index, a colon
 *     and the stream's index. The input carries {@link #inputTiming()}.
 * @param frameRate the rate of the frame grid that the pictures lie on
 * @param tenBit whether the picture has 10 bits
 * @param hdrTransfer the transfer of a PQ or HLG picture; empty for a BT.709 picture
 */
@Builder
record SubtitleOverlay(
    @NonNull String subtitleInput,
    @NonNull OutputFrameRate frameRate,
    boolean tenBit,
    @NonNull Optional<HdrTransfer> hdrTransfer) {

  private static final String PICTURE = "[burn_in_picture]";
  private static final String PICTURES = "[burn_in_pictures]";
  private static final String PICTURE_SIZE = "[burn_in_size]";
  private static final String CANVAS = "[burn_in_canvas]";
  private static final String SUBTITLE = "[burn_in_subtitle]";

  // FFmpeg draws a subtitle's canvas up to the time of each packet that it reads from a stream in
  // use of the subtitle's input, less one microsecond: it takes a line's packet to lie in the file
  // before every packet of a later time. Where audio of a later time lay before a line's packet,
  // the line started that much late, on a picture that differed between runs. FFmpeg has no option
  // that widens the microsecond, so two input options do. The input counts a million seconds
  // ahead, and its first audio stream, which times the canvases, counts 0.999999 of that: a second
  // less, and a microsecond more for each second of the source. The canvases move back by the
  // million seconds before any filter reads their times. A line starts on time when up to a second
  // of later audio lies before its packet, and late by the rest when more does.
  private static final long INPUT_OFFSET_SECONDS = 1_000_000;
  private static final String FIRST_AUDIO_STREAMS_SHARE_OF_THE_TIME = "0.999999";

  // The scale filter reads its second input only for the picture's size, shape and pixel shape. A
  // canvas of the picture's stored shape takes the picture's size, anamorphic or not. Any other
  // canvas keeps its shape and fits inside the picture, as a player shows a full-frame canvas over
  // a picture whose black bars were cropped. Until FFmpeg has decoded a line, it assumes a canvas
  // of the source picture's size when the stream names none, as a PGS stream in Matroska does. The
  // filter therefore evaluates the size for every frame: by default it keeps the size it first
  // computed and stretches a canvas of any other size to it.
  private static final String FITTED_TO_THE_PICTURE =
      "scale=w='if(lt(abs(a-ref_a),0.01),rw,if(gt(a,rdar),rw,trunc(rh*a/ref_sar/2)*2))'"
          + ":h='if(lt(abs(a-ref_a),0.01),rh,if(gt(a,rdar),trunc(rw*ref_sar/a/2)*2,rh))'"
          + ":eval=frame";

  // Before the scale filter sizes a canvas, it takes from its second input a picture at or after
  // the canvas's time. Given every picture, it drew FFmpeg through the pictures up to the next
  // line's time whenever nothing else timed the canvases, as in a source without audio, and the
  // overlay's input held them all until that line. A variant's pictures have one size, so the
  // scale filter gets the first picture alone and waits for no other.
  private static final String FIRST_ALONE = "trim=end_frame=1";

  // A subtitle's colours are full-range BT.709 RGB. Converted to BT.2020 by the matrix alone, its
  // white would be the transfer's peak: 10,000 cd/m² in PQ. Told both transfers, the scale filter
  // places SDR white at 203 cd/m², the HDR reference white of BT.2408, and keeps each pixel's
  // opacity. zscale suits neither need: a half-transparent white leaves it nearly opaque, and it
  // keeps its first output size, as the scale filter does by default, with no option to follow.
  private static final String TO_HDR_REFERENCE_WHITE =
      ":in_primaries=bt709:in_transfer=bt709:in_range=pc:out_primaries=bt2020:out_transfer=%s"
          + ":out_color_matrix=bt2020nc:out_range=tv,format=yuva420p10le";

  // The overlay counts in its picture input's time base alone and rounds each canvas's time to
  // the nearest count, and it draws on a picture the first canvas of that picture's count. On the
  // frame grid's own time base, a canvas that starts a line shares its count with a blank canvas
  // that FFmpeg sent for a packet shortly before it. Which blank canvases FFmpeg sends differs
  // between runs, so the line showed on that picture in some runs and from the next in others.
  // In microseconds, the time base of FFmpeg's canvases, no two canvases share a count.
  private static final String IN_MICROSECONDS = "settb=AVTB";

  /**
   * The options of the input that the subtitle is read from, which {@link #filters()} relies on.
   */
  static List<String> inputTiming() {
    return List.of(
        "-itsoffset",
        String.valueOf(INPUT_OFFSET_SECONDS),
        "-itsscale:a:0",
        FIRST_AUDIO_STREAMS_SHARE_OF_THE_TIME);
  }

  /**
   * The filters, from the comma after the picture's last filter to the overlay and the frame grid's
   * time base, which every later filter and the encoder count in. The overlay passes the picture on
   * once the subtitle's input has ended.
   */
  String filters() {
    return IN_MICROSECONDS
        + ",split"
        + PICTURE
        + PICTURES
        + ";"
        + PICTURES
        + FIRST_ALONE
        + PICTURE_SIZE
        + ";["
        + subtitleInput
        + "]setpts=PTS-"
        + (INPUT_OFFSET_SECONDS * 1_000_000 + halfAFrameInMicroseconds())
        + CANVAS
        + ";"
        + CANVAS
        + PICTURE_SIZE
        + FITTED_TO_THE_PICTURE
        + subtitleColour()
        + SUBTITLE
        + ";"
        + PICTURE
        + SUBTITLE
        + "overlay=x=(W-w)/2:y=(H-h)/2:eof_action=pass:format="
        + overlayFormat()
        + ",settb="
        + frameRate.denominator()
        + "/"
        + frameRate.numerator();
  }

  // The frame grid moved each picture to the grid time nearest its own, up to half a frame away,
  // so a line starts and ends on the picture nearest its time once its canvases lie half a frame
  // earlier. Compared with the grid times as they are, a line timed to a picture whose container
  // rounds that time up, as Matroska's milliseconds do for 1.041667 s, would start a picture late.
  private long halfAFrameInMicroseconds() {
    return 500_000 * frameRate.denominator() / frameRate.numerator();
  }

  private String subtitleColour() {
    return hdrTransfer
        .map(transfer -> TO_HDR_REFERENCE_WHITE.formatted(transfer.ffmpegName()))
        .orElseGet(() -> ":out_color_matrix=bt709:out_range=tv,format=" + subtitleFormat());
  }

  private String subtitleFormat() {
    if (tenBit) {
      return "yuva420p10le";
    }

    return "yuva420p";
  }

  private String overlayFormat() {
    if (tenBit) {
      return "yuv420p10";
    }

    return "yuv420";
  }
}
