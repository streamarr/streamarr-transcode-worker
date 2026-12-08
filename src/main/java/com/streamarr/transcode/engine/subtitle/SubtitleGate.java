package com.streamarr.transcode.engine.subtitle;

import com.streamarr.transcode.engine.subtitle.ProbedStreams.ProbedStream;
import com.streamarr.transcode.engine.subtitle.SubtitleSource.MediaStream;
import java.util.ArrayList;
import java.util.List;
import lombok.NonNull;

/** The codec gate: the codec of the stream that a track reads decides whether it is extracted. */
final class SubtitleGate {

  private static final String SUBTITLE = "subtitle";

  private SubtitleGate() {}

  /**
   * Settles each media stream track that fails the gate, and returns the others in the request's
   * order; a subtitle file track is left to the subtitle file's own run.
   */
  static List<GatedTrack> gate(
      @NonNull List<SubtitleTrackRequest> tracks,
      @NonNull List<ProbedStream> streams,
      @NonNull TrackResults results) {
    var gated = new ArrayList<GatedTrack>();
    for (var requestIndex = 0; requestIndex < tracks.size(); requestIndex++) {
      var track = tracks.get(requestIndex);
      if (!(track.source() instanceof MediaStream(var streamIndex))) {
        continue;
      }

      switch (decideStream(streamIndex, streams)) {
        case Passed(_, var codec) ->
            gated.add(new GatedTrack(requestIndex, streamIndex, track, codec));
        case Failed(var reason, var diagnostic) ->
            results.settle(requestIndex, new FailedSubtitleTrack(reason, diagnostic));
      }
    }

    return gated;
  }

  /** Decides a subtitle file's track by the first subtitle stream of the file's probe. */
  static Decision decideFile(@NonNull List<ProbedStream> streams) {
    var first = streams.stream().filter(probed -> probed.codecType().equals(SUBTITLE)).findFirst();
    if (first.isEmpty()) {
      return new Failed(
          SubtitleTrackFailureReason.NOT_A_SUBTITLE_STREAM,
          "the subtitle file has no subtitle stream");
    }

    return decideCodec(first.get(), "the subtitle file's stream");
  }

  private static Decision decideStream(int streamIndex, List<ProbedStream> streams) {
    var stream = streams.stream().filter(probed -> probed.index() == streamIndex).findFirst();
    if (stream.isEmpty()) {
      return new Failed(
          SubtitleTrackFailureReason.NOT_A_SUBTITLE_STREAM,
          "the media file has no stream " + streamIndex);
    }

    var streamName = "stream " + streamIndex;
    var codecType = stream.get().codecType();
    if (!codecType.equals(SUBTITLE)) {
      return new Failed(
          SubtitleTrackFailureReason.NOT_A_SUBTITLE_STREAM,
          streamName + " has the codec type '" + codecType + "'");
    }

    return decideCodec(stream.get(), streamName);
  }

  private static Decision decideCodec(ProbedStream stream, String streamName) {
    var codecName = stream.codecName();
    return switch (codecName) {
      case "subrip" -> new Passed(stream.index(), TextSubtitleCodec.SUBRIP);
      case "ass", "ssa" -> new Passed(stream.index(), TextSubtitleCodec.ASS);
      case "webvtt" -> new Passed(stream.index(), TextSubtitleCodec.WEBVTT);
      case "mov_text" -> new Passed(stream.index(), TextSubtitleCodec.MOV_TEXT);
      case "hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "xsub" ->
          new Failed(
              SubtitleTrackFailureReason.IMAGE_SUBTITLE_CODEC,
              streamName + " has the image subtitle codec " + codecName);
      default ->
          new Failed(
              SubtitleTrackFailureReason.UNSUPPORTED_CODEC,
              streamName + " has the subtitle codec '" + codecName + "'");
    };
  }

  sealed interface Decision {}

  record Passed(int streamIndex, TextSubtitleCodec codec) implements Decision {}

  record Failed(SubtitleTrackFailureReason reason, String diagnostic) implements Decision {}
}
