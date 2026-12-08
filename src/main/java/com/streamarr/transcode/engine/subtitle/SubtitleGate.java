package com.streamarr.transcode.engine.subtitle;

import com.streamarr.transcode.engine.subtitle.ProbedStreams.ProbedStream;
import com.streamarr.transcode.engine.subtitle.SubtitleSource.MediaStream;
import java.util.ArrayList;
import java.util.List;
import lombok.NonNull;

/** The codec gate: the codec of the stream that a track reads decides whether it is extracted. */
final class SubtitleGate {

  private SubtitleGate() {}

  /** Settles each track that fails the gate, and returns the others in the request's order. */
  static List<GatedTrack> gate(
      @NonNull List<SubtitleTrackRequest> tracks,
      @NonNull List<ProbedStream> streams,
      @NonNull TrackResults results) {
    var gated = new ArrayList<GatedTrack>();
    for (var requestIndex = 0; requestIndex < tracks.size(); requestIndex++) {
      var track = tracks.get(requestIndex);
      switch (decide(track.source(), streams)) {
        case Passed(var codec) -> gated.add(new GatedTrack(requestIndex, track, codec));
        case Failed(var reason, var diagnostic) ->
            results.settle(
                requestIndex, new FailedSubtitleTrack(track.trackNumber(), reason, diagnostic));
      }
    }

    return gated;
  }

  private static Decision decide(SubtitleSource source, List<ProbedStream> streams) {
    return switch (source) {
      case MediaStream(var streamIndex) -> decideStream(streamIndex, streams);
    };
  }

  private static Decision decideStream(int streamIndex, List<ProbedStream> streams) {
    var stream = streams.stream().filter(probed -> probed.index() == streamIndex).findFirst();
    if (stream.isEmpty()) {
      return new Failed(
          SubtitleTrackFailureReason.NOT_A_SUBTITLE_STREAM,
          "the media file has no stream " + streamIndex);
    }

    var codecType = stream.get().codecType();
    if (!codecType.equals("subtitle")) {
      return new Failed(
          SubtitleTrackFailureReason.NOT_A_SUBTITLE_STREAM,
          streamName(streamIndex) + " has the codec type '" + codecType + "'");
    }

    var codecName = stream.get().codecName();
    return switch (codecName) {
      case "subrip" -> new Passed(TextSubtitleCodec.SUBRIP);
      case "ass", "ssa" -> new Passed(TextSubtitleCodec.ASS);
      case "webvtt" -> new Passed(TextSubtitleCodec.WEBVTT);
      case "mov_text" -> new Passed(TextSubtitleCodec.MOV_TEXT);
      case "hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "xsub" ->
          new Failed(
              SubtitleTrackFailureReason.IMAGE_SUBTITLE_CODEC,
              streamName(streamIndex) + " has the image subtitle codec " + codecName);
      default ->
          new Failed(
              SubtitleTrackFailureReason.UNSUPPORTED_CODEC,
              streamName(streamIndex) + " has the subtitle codec '" + codecName + "'");
    };
  }

  private static String streamName(int streamIndex) {
    return "stream " + streamIndex;
  }

  private sealed interface Decision {}

  private record Passed(TextSubtitleCodec codec) implements Decision {}

  private record Failed(SubtitleTrackFailureReason reason, String diagnostic) implements Decision {}
}
