package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.FFMPEG;
import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.FFPROBE;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.engine.subtitle.SubtitleSource.MediaStream;
import com.streamarr.transcode.engine.subtitle.SubtitleSource.SubtitleFile;
import com.streamarr.transcode.engine.subtitle.SubtitleSource.VideoStreamCaptions;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * The extractor, requests, session limits and readings that the subtitle extraction tests share.
 */
final class SubtitleExtractionFixtures {

  static final UUID ATTEMPT_ID = UUID.fromString("00000000-0000-0000-0000-000000000060");
  static final Path MEDIA = Path.of("/media/movies/Synthetic (2026)/Synthetic (2026).mkv");

  private SubtitleExtractionFixtures() {}

  static SubtitleExtractor extractor(ProcessLauncher launcher) {
    return SubtitleExtractor.builder()
        .launcher(launcher)
        .ffmpegPath(FFMPEG)
        .ffprobePath(FFPROBE)
        .build();
  }

  /** A process that writes nothing and never exits until it is destroyed. */
  static ScriptedProcess stalled() {
    return ScriptedProcess.builder()
        .output(new byte[0])
        .exitTiming(ExitTiming.WHEN_TEST_EXITS)
        .build();
  }

  /**
   * Runs the extraction on a thread of its own, interrupts that thread, as a cancel or a shutdown
   * does, once the extraction waits for the stalled process to exit, and returns what it threw.
   */
  static Throwable interruptedWhileAwaiting(
      SubtitleExtractor extractor, SubtitleExtractionRequest request, ScriptedProcess stalled)
      throws InterruptedException, ExecutionException {
    var thrown = new CompletableFuture<Throwable>();
    var extracting =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    extractor.extract(request);
                    thrown.complete(new AssertionError("the extraction ended uninterrupted"));
                  } catch (Throwable failure) {
                    thrown.complete(failure);
                  }
                });

    CompletableFuture.anyOf(stalled.exitAwaited(), thrown).get();
    extracting.interrupt();
    return thrown.get();
  }

  /** A request for the tracks of {@link #MEDIA}, under the limits of {@link #limits()}. */
  static SubtitleExtractionRequest.SubtitleExtractionRequestBuilder request(
      SubtitleTrackRequest.SubtitleTrackRequestBuilder... tracks) {
    return SubtitleExtractionRequest.builder()
        .attemptId(ATTEMPT_ID)
        .mediaFile(Optional.of(MEDIA))
        .tracks(
            List.of(tracks).stream()
                .map(SubtitleTrackRequest.SubtitleTrackRequestBuilder::build)
                .toList())
        .limits(limits().build());
  }

  /** A track of the media stream, with no language and not right to left. */
  static SubtitleTrackRequest.SubtitleTrackRequestBuilder track(int streamIndex) {
    return SubtitleTrackRequest.builder()
        .source(new MediaStream(streamIndex))
        .language(Optional.empty())
        .rightToLeft(false);
  }

  /** A track of the captions that the video stream carries, with no language, not right to left. */
  static SubtitleTrackRequest.SubtitleTrackRequestBuilder captionTrack(int videoStreamIndex) {
    return SubtitleTrackRequest.builder()
        .source(new VideoStreamCaptions(videoStreamIndex))
        .language(Optional.empty())
        .rightToLeft(false);
  }

  /** A track of the subtitle file's first subtitle stream, with no language, not right to left. */
  static SubtitleTrackRequest.SubtitleTrackRequestBuilder fileTrack(Path subtitleFile) {
    return SubtitleTrackRequest.builder()
        .source(new SubtitleFile(Optional.of(subtitleFile)))
        .language(Optional.empty())
        .rightToLeft(false);
  }

  /**
   * The limits that the server states when it accepts a session, with no document, PGS document or
   * font length limit.
   */
  static SubtitleExtractionLimits.SubtitleExtractionLimitsBuilder limits() {
    return SubtitleExtractionLimits.builder()
        .trackLimit(256)
        .dataLengthLimit(65_536)
        .fontFileNameLengthLimit(512)
        .fontMediaTypeLengthLimit(512)
        .documentLengthLimit(OptionalLong.empty())
        .pgsDocumentLengthLimit(OptionalLong.empty())
        .fontLengthLimit(OptionalLong.empty());
  }

  static ExtractedSubtitleTrack extracted(SubtitleExtraction extraction, int position) {
    assertThat(extraction.tracks().get(position)).isInstanceOf(ExtractedSubtitleTrack.class);
    return (ExtractedSubtitleTrack) extraction.tracks().get(position);
  }

  /** Each track's outcome: {@code extracted}, or the reason it failed. */
  static List<String> outcomes(SubtitleExtraction extraction) {
    return extraction.tracks().stream()
        .map(
            result ->
                switch (result) {
                  case ExtractedSubtitleTrack _, ExtractedPgsTrack _ -> "extracted";
                  case FailedSubtitleTrack(var reason, _) -> reason.name();
                })
        .toList();
  }

  /** A track's lost lines in the contract's order: not UTF-8, ASS drawings, then other. */
  static List<Integer> lostLines(ExtractedSubtitleTrack track) {
    return List.of(
        track.lostNotUtf8LineCount(), track.lostAssDrawingLineCount(), track.lostOtherLineCount());
  }
}
