package com.streamarr.transcode.engine;

import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * The filters that draw an image subtitle onto each picture of an encode (ADR 0097): the part of a
 * filter graph that follows the picture in its planar format.
 *
 * @param subtitleInput the subtitle stream as a filter graph names it: its input's index, a colon
 *     and the stream's index
 * @param tenBit whether the picture has 10 bits
 * @param hdrTransfer the transfer of a PQ or HLG picture; empty for a BT.709 picture
 */
@Builder
record SubtitleOverlay(
    @NonNull String subtitleInput, boolean tenBit, @NonNull Optional<HdrTransfer> hdrTransfer) {

  private static final String PICTURE = "[burn_in_picture]";
  private static final String PICTURE_SIZE = "[burn_in_size]";
  private static final String SUBTITLE = "[burn_in_subtitle]";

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

  // A subtitle's colours are full-range BT.709 RGB. Converted to BT.2020 by the matrix alone, its
  // white would be the transfer's peak: 10,000 cd/m² in PQ. Told both transfers, the scale filter
  // places SDR white at 203 cd/m², the HDR reference white of BT.2408, and keeps each pixel's
  // opacity. zscale suits neither need: a half-transparent white leaves it nearly opaque, and it
  // keeps its first output size, as the scale filter does by default, with no option to follow.
  private static final String TO_HDR_REFERENCE_WHITE =
      ":in_primaries=bt709:in_transfer=bt709:in_range=pc:out_primaries=bt2020:out_transfer=%s"
          + ":out_color_matrix=bt2020nc:out_range=tv,format=yuva420p10le";

  /**
   * The filters, from the comma after the picture's last filter to the overlay. The overlay passes
   * the picture on once the subtitle's input has ended.
   */
  String filters() {
    return "split"
        + PICTURE
        + PICTURE_SIZE
        + ";["
        + subtitleInput
        + "]"
        + PICTURE_SIZE
        + FITTED_TO_THE_PICTURE
        + subtitleColour()
        + SUBTITLE
        + ";"
        + PICTURE
        + SUBTITLE
        + "overlay=x=(W-w)/2:y=(H-h)/2:eof_action=pass:format="
        + overlayFormat();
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
