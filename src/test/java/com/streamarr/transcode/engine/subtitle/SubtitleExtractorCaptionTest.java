package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.FFMPEG;
import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.FFPROBE;
import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.utf8;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.ATTEMPT_ID;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.captionTrack;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.extracted;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.extractor;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.interruptedWhileAwaiting;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.limits;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.lostLines;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.outcomes;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.request;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.stalled;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.track;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.Run;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Subtitle Extractor Caption Tests")
@Timeout(value = 10, unit = TimeUnit.SECONDS)
class SubtitleExtractorCaptionTest {

  private static final int VIDEO = 0;
  private static final int AUDIO = 1;
  private static final int SUBRIP = 2;
  private static final int MISSING = 42;

  // The media file starts 3601.4 s into its streams' clock, as an MPEG-TS recording often does.
  private static final String FAR_FROM_ZERO = "\"format\": {\"start_time\": \"3601.400000\"}";
  private static final String FIRST_CAPTION_FRAME = "3602.399989";

  private static final String CAPTIONS_AFTER_FIRST_FRAME =
      """
      WEBVTT

      01:00:03.400 --> 01:00:04.400
      HELLO

      01:00:04.400 --> 01:00:05.400
      WORLD
      """;

  // FFmpeg's caption decoder starts the first roll-up cue at time zero, before any frame.
  private static final String ROLL_UP_CAPTIONS =
      """
      WEBVTT

      00:00.000 --> 01:00:03.400
      HELLO

      01:00:03.400 --> 01:00:04.400
      WORLD
      """;

  private static final String DELIVERED_FROM_SECOND_TWO =
      """
      WEBVTT

      00:02.000 --> 00:03.000
      HELLO

      00:03.000 --> 00:04.000
      WORLD
      """;

  @Test
  @DisplayName("Should place each caption cue on media time when the media file starts at 3601.4 s")
  void shouldPlaceEachCaptionCueOnMediaTimeWhenTheMediaFileStartsAt36014Seconds()
      throws InterruptedException {
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(VIDEO, CAPTIONS_AFTER_FIRST_FRAME)
            .firstCaptionFrame(VIDEO, FIRST_CAPTION_FRAME);

    var extraction = extractor(tools.launcher()).extract(request(captionTrack(VIDEO)).build());

    var track = extracted(extraction, 0);
    assertThat(track.webVttDocument()).isEqualTo(DELIVERED_FROM_SECOND_TWO);
    assertThat(track.cueCount()).isEqualTo(2);
    assertThat(track.originalDocument()).isEmpty();
    assertThat(lostLines(track)).containsExactly(0, 0, 0);
  }

  @Test
  @DisplayName(
      "Should start the first cue at the first frame that carries caption data when FFmpeg starts"
          + " it at zero")
  void shouldStartTheFirstCueAtTheFirstFrameThatCarriesCaptionDataWhenFfmpegStartsItAtZero()
      throws InterruptedException {
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(VIDEO, ROLL_UP_CAPTIONS)
            .firstCaptionFrame(VIDEO, FIRST_CAPTION_FRAME);

    var extraction = extractor(tools.launcher()).extract(request(captionTrack(VIDEO)).build());

    assertThat(extracted(extraction, 0).webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            00:01.000 --> 00:02.000
            HELLO

            00:02.000 --> 00:03.000
            WORLD
            """);
  }

  @Test
  @DisplayName(
      "Should keep a caption line that reads like a timing line as text when it follows a cue's"
          + " timing line")
  void shouldKeepACaptionLineThatReadsLikeATimingLineAsTextWhenItFollowsACuesTimingLine()
      throws InterruptedException {
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(
                VIDEO,
                """
                WEBVTT

                01:00:03.400 --> 01:00:04.400
                01:00:20.000 --> 01:00:21.000
                """)
            .firstCaptionFrame(VIDEO, FIRST_CAPTION_FRAME);

    var extraction = extractor(tools.launcher()).extract(request(captionTrack(VIDEO)).build());

    assertThat(extracted(extraction, 0).webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            00:02.000 --> 00:03.000
            01:00:20.000 --&gt; 01:00:21.000
            """);
  }

  @Test
  @DisplayName("Should count a caption cue as lost when its timing line holds no end time")
  void shouldCountACaptionCueAsLostWhenItsTimingLineHoldsNoEndTime() throws InterruptedException {
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(
                VIDEO,
                """
                WEBVTT

                01:00:03.400 --> soon
                HELLO

                01:00:04.400 --> 01:00:05.400
                WORLD
                """)
            .firstCaptionFrame(VIDEO, FIRST_CAPTION_FRAME);

    var extraction = extractor(tools.launcher()).extract(request(captionTrack(VIDEO)).build());

    var track = extracted(extraction, 0);
    assertThat(track.webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            00:03.000 --> 00:04.000
            WORLD
            """);
    assertThat(lostLines(track)).containsExactly(0, 0, 1);
  }

  // Matroska and MP4 files start below zero when an audio codec's delay comes before the video.
  @Test
  @DisplayName(
      "Should start the first cue at the first frame that carries caption data when the media file"
          + " starts below zero")
  void shouldStartTheFirstCueAtTheFirstFrameThatCarriesCaptionDataWhenTheMediaFileStartsBelowZero()
      throws InterruptedException {
    var tools =
        captionTools("\"format\": {\"start_time\": \"-0.007000\"}")
            .captions(
                VIDEO,
                """
                WEBVTT

                00:00.000 --> 00:02.000
                HELLO

                00:02.000 --> 00:03.000
                WORLD
                """)
            .firstCaptionFrame(VIDEO, "1.000000");

    var extraction = extractor(tools.launcher()).extract(request(captionTrack(VIDEO)).build());

    assertThat(extracted(extraction, 0).webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            00:01.007 --> 00:02.007
            HELLO

            00:02.007 --> 00:03.007
            WORLD
            """);
  }

  @Test
  @DisplayName("Should write each hard space as a no-break space when a caption line is indented")
  void shouldWriteEachHardSpaceAsANoBreakSpaceWhenACaptionLineIsIndented()
      throws InterruptedException {
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(
                VIDEO,
                """
                WEBVTT

                01:00:03.400 --> 01:00:04.400
                \\h\\h\\h\\hHELLO
                WORLD \\h
                """)
            .firstCaptionFrame(VIDEO, FIRST_CAPTION_FRAME);

    var extraction = extractor(tools.launcher()).extract(request(captionTrack(VIDEO)).build());

    assertThat(extracted(extraction, 0).webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            00:02.000 --> 00:03.000
            \u00A0\u00A0\u00A0\u00A0HELLO
            WORLD \u00A0
            """);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "\"format\": {}",
        "\"format\": {\"start_time\": \"N/A\"}",
        "\"format\": {\"start_time\": 3601.4}"
      })
  @DisplayName(
      "Should take the stream's own times as media time when the probe states no start time")
  void shouldTakeTheStreamsOwnTimesAsMediaTimeWhenTheProbeStatesNoStartTime(String format)
      throws InterruptedException {
    var tools =
        captionTools(format)
            .captions(
                VIDEO,
                """
                WEBVTT

                00:03.400 --> 00:04.400
                HELLO
                """)
            .firstCaptionFrame(VIDEO, "2.400000");

    var extraction = extractor(tools.launcher()).extract(request(captionTrack(VIDEO)).build());

    assertThat(extracted(extraction, 0).webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            00:03.400 --> 00:04.400
            HELLO
            """);
  }

  @Test
  @DisplayName("Should write the hours of a cue when the cue starts an hour or more into the file")
  void shouldWriteTheHoursOfACueWhenTheCueStartsAnHourOrMoreIntoTheFile()
      throws InterruptedException {
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(
                VIDEO,
                """
                WEBVTT

                02:00:03.400 --> 02:00:04.400
                LATE
                """)
            .firstCaptionFrame(VIDEO, FIRST_CAPTION_FRAME);

    var extraction = extractor(tools.launcher()).extract(request(captionTrack(VIDEO)).build());

    assertThat(extracted(extraction, 0).webVttDocument())
        .isEqualTo(
            """
            WEBVTT

            01:00:02.000 --> 01:00:03.000
            LATE
            """);
  }

  @Test
  @DisplayName("Should report no cue and read no first frame when the captions hold no cue")
  void shouldReportNoCueAndReadNoFirstFrameWhenTheCaptionsHoldNoCue() throws InterruptedException {
    var tools = captionTools(FAR_FROM_ZERO).captions(VIDEO, "WEBVTT\n");
    var launcher = tools.launcher();

    var extraction = extractor(launcher).extract(request(captionTrack(VIDEO)).build());

    var track = extracted(extraction, 0);
    assertThat(track.webVttDocument()).isEqualTo("WEBVTT\n");
    assertThat(track.cueCount()).isZero();
    assertThat(lostLines(track)).containsExactly(0, 0, 0);
    assertThat(launcher.commands(ATTEMPT_ID)).extracting(Run::of).doesNotContain(Run.CAPTION_FRAME);
  }

  @Test
  @DisplayName(
      "Should fail a caption track as unavailable when its stream is missing or not a video stream")
  void shouldFailACaptionTrackAsUnavailableWhenItsStreamIsMissingOrNotAVideoStream()
      throws InterruptedException {
    var launcher = captionTools(FAR_FROM_ZERO).launcher();

    var extraction =
        extractor(launcher).extract(request(captionTrack(MISSING), captionTrack(AUDIO)).build());

    assertThat(outcomes(extraction)).containsExactly("SOURCE_UNAVAILABLE", "SOURCE_UNAVAILABLE");
    assertThat(diagnostics(extraction))
        .containsExactly("the media file has no stream 42", "stream 1 has the codec type 'audio'");
    assertThat(launcher.commands(ATTEMPT_ID)).extracting(Run::of).containsExactly(Run.PROBE);
  }

  @Test
  @DisplayName(
      "Should fail a caption track with FFmpeg's error when FFmpeg cannot read its captions")
  void shouldFailACaptionTrackWithFfmpegsErrorWhenFfmpegCannotReadItsCaptions()
      throws InterruptedException {
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(
                VIDEO,
                ScriptedProcess.builder()
                    .output(new byte[0])
                    .exitCode(1)
                    .stderr("Error opening input: Invalid data found when processing input"));

    var extraction = extractor(tools.launcher()).extract(request(captionTrack(VIDEO)).build());

    assertThat(outcomes(extraction)).containsExactly("EXTRACTION_FAILED");
    assertThat(diagnostics(extraction))
        .containsExactly("Error opening input: Invalid data found when processing input");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"No such file or directory", "Permission denied"})
  @DisplayName("Should fail a caption track as unavailable when FFmpeg cannot open the media file")
  void shouldFailACaptionTrackAsUnavailableWhenFfmpegCannotOpenTheMediaFile(String error)
      throws InterruptedException {
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(
                VIDEO,
                ScriptedProcess.builder()
                    .output(new byte[0])
                    .exitCode(254)
                    .stderr(
                        """
                        [Parsed_movie_0 @ 0x5581] Failed to avformat_open_input '/media/video.ts'
                        [in#0 @ 0x5582] Error opening input: %s
                        Error opening input files: %s"""
                            .formatted(error, error)));

    var extraction = extractor(tools.launcher()).extract(request(captionTrack(VIDEO)).build());

    assertThat(outcomes(extraction)).containsExactly("SOURCE_UNAVAILABLE");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("readsThatFindNoFirstCaptionFrame")
  @DisplayName(
      "Should fail a caption track when ffprobe finds no first frame that carries caption data")
  void shouldFailACaptionTrackWhenFfprobeFindsNoFirstFrameThatCarriesCaptionData(
      String read, ScriptedProcess.ScriptedProcessBuilder firstFrame) throws InterruptedException {
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(VIDEO, ROLL_UP_CAPTIONS)
            .firstCaptionFrame(VIDEO, firstFrame);

    var extraction = extractor(tools.launcher()).extract(request(captionTrack(VIDEO)).build());

    assertThat(outcomes(extraction)).containsExactly("EXTRACTION_FAILED");
  }

  static Stream<Arguments> readsThatFindNoFirstCaptionFrame() {
    return Stream.of(
        Arguments.of(
            "ffprobe fails",
            ScriptedProcess.builder()
                .output(utf8("{\n\n}\n"))
                .exitCode(1)
                .stderr("Error opening input: Invalid argument")),
        Arguments.of(
            "no packet", ScriptedProcess.builder().output(utf8("{\"packets\": [\n\n]}\n"))),
        Arguments.of(
            "no time",
            ScriptedProcess.builder().output(utf8("{\"packets\": [{\"pts_time\": \"N/A\"}]}"))),
        Arguments.of(
            "a time that is no string",
            ScriptedProcess.builder().output(utf8("{\"packets\": [{\"pts_time\": 3602.4}]}"))),
        Arguments.of("no JSON", ScriptedProcess.builder().output(utf8("packets"))));
  }

  @Test
  @DisplayName(
      "Should stop FFmpeg and fail a caption track as too large when its captions pass twice the"
          + " limit")
  void shouldStopFfmpegAndFailACaptionTrackAsTooLargeWhenItsCaptionsPassTwiceTheLimit()
      throws InterruptedException {
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(
                VIDEO,
                ScriptedProcess.builder()
                    .output(utf8("x".repeat(41)))
                    .exitTiming(ExitTiming.WHEN_TEST_EXITS));
    var request = request(captionTrack(VIDEO)).limits(documentLengthLimit(20)).build();

    var extraction = extractor(tools.launcher()).extract(request);

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE");
    assertThat(tools.captionsProcess(VIDEO).wasDestroyedForcibly()).isTrue();
  }

  @Test
  @DisplayName(
      "Should fail a caption track as too large when its delivered document passes the limit")
  void shouldFailACaptionTrackAsTooLargeWhenItsDeliveredDocumentPassesTheLimit()
      throws InterruptedException {
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(
                VIDEO,
                """
                WEBVTT

                01:00:03.400 --> 01:00:04.400
                HELLO
                """)
            .firstCaptionFrame(VIDEO, FIRST_CAPTION_FRAME);
    var request = request(captionTrack(VIDEO)).limits(documentLengthLimit(30)).build();

    var extraction = extractor(tools.launcher()).extract(request);

    assertThat(outcomes(extraction)).containsExactly("DOCUMENT_TOO_LARGE");
  }

  @Test
  @DisplayName(
      "Should fail a caption track as unavailable without a launch when the media file is absent")
  void shouldFailACaptionTrackAsUnavailableWithoutALaunchWhenTheMediaFileIsAbsent()
      throws InterruptedException {
    var launcher = new ScriptedSubtitleTools().launcher();
    var request = request(captionTrack(VIDEO)).mediaFile(Optional.empty()).build();

    var extraction = extractor(launcher).extract(request);

    assertThat(outcomes(extraction)).containsExactly("SOURCE_UNAVAILABLE");
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName("Should fail a caption track as unavailable when ffprobe cannot read the media file")
  void shouldFailACaptionTrackAsUnavailableWhenFfprobeCannotReadTheMediaFile()
      throws InterruptedException {
    var tools = new ScriptedSubtitleTools().probeFailing("media.ts: No such file or directory");

    var extraction = extractor(tools.launcher()).extract(request(captionTrack(VIDEO)).build());

    assertThat(outcomes(extraction)).containsExactly("SOURCE_UNAVAILABLE");
  }

  @Test
  @DisplayName(
      "Should return each track's result in request order when caption tracks join a subtitle"
          + " stream")
  void shouldReturnEachTracksResultInRequestOrderWhenCaptionTracksJoinASubtitleStream()
      throws InterruptedException {
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(VIDEO, CAPTIONS_AFTER_FIRST_FRAME)
            .firstCaptionFrame(VIDEO, FIRST_CAPTION_FRAME)
            .document(SUBRIP, utf8("1\n00:00:01,000 --> 00:00:02,000\nBye\n\n"))
            .conversion(SUBRIP, "WEBVTT\n\n00:01.000 --> 00:02.000\nBye\n");

    var extraction =
        extractor(tools.launcher())
            .extract(request(captionTrack(VIDEO), captionTrack(AUDIO), track(SUBRIP)).build());

    assertThat(outcomes(extraction))
        .containsExactly("extracted", "SOURCE_UNAVAILABLE", "extracted");
    assertThat(extracted(extraction, 0).webVttDocument()).isEqualTo(DELIVERED_FROM_SECOND_TWO);
    assertThat(extracted(extraction, 2).webVttDocument())
        .isEqualTo("WEBVTT\n\n00:01.000 --> 00:02.000\nBye\n");
  }

  @Test
  @DisplayName(
      "Should run each caption process at the lowest priority when the extraction reads captions")
  void shouldRunEachCaptionProcessAtTheLowestPriorityWhenTheExtractionReadsCaptions()
      throws InterruptedException {
    var media = Path.of("/media/captions.ts");
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(VIDEO, ROLL_UP_CAPTIONS)
            .firstCaptionFrame(VIDEO, FIRST_CAPTION_FRAME);
    var launcher = tools.launcher();

    extractor(launcher).extract(request(captionTrack(VIDEO)).mediaFile(Optional.of(media)).build());

    var graph = "movie=/media/captions.ts:streams=0[out0+subcc]";
    assertThat(launcher.commands(ATTEMPT_ID))
        .containsExactly(
            List.of(
                "nice",
                "-n",
                "19",
                FFPROBE,
                "-v",
                "error",
                "-show_entries",
                "stream=index,codec_type,codec_name:format=start_time",
                "-of",
                "json",
                media.toString()),
            List.of(
                "nice",
                "-n",
                "19",
                FFMPEG,
                "-nostdin",
                "-v",
                "error",
                "-copyts",
                "-f",
                "lavfi",
                "-i",
                graph,
                "-map",
                "0:s",
                "-c:s",
                "webvtt",
                "-f",
                "webvtt",
                "pipe:1"),
            List.of(
                "nice",
                "-n",
                "19",
                FFPROBE,
                "-v",
                "error",
                "-f",
                "lavfi",
                "-i",
                graph,
                "-select_streams",
                "s",
                "-show_entries",
                "packet=pts_time",
                "-read_intervals",
                "%+#1",
                "-of",
                "json"));
  }

  @Test
  @DisplayName(
      "Should escape each special character of the media file's path twice when the caption graph"
          + " names the file")
  void shouldEscapeEachSpecialCharacterOfTheMediaFilesPathTwiceWhenTheCaptionGraphNamesTheFile()
      throws InterruptedException {
    var media = Path.of("/media/it's [a], b; c:d=e\\f %g ~é.ts");
    var launcher = captionTools(FAR_FROM_ZERO).captions(VIDEO, "WEBVTT\n").launcher();

    extractor(launcher).extract(request(captionTrack(VIDEO)).mediaFile(Optional.of(media)).build());

    // FFmpeg removes one level of escaping as it parses the graph, and one as it parses the movie
    // filter's options. A non-ASCII character needs no escape.
    assertThat(launcher.commands(ATTEMPT_ID).get(1))
        .containsSubsequence(
            "-i",
            "movie=/media/it\\\\\\'s\\\\\\ \\\\\\[a\\\\\\]\\\\\\,\\\\\\ b\\\\\\;\\\\\\ c\\\\\\:d\\\\\\=e\\\\\\\\f\\\\\\ \\\\\\%g\\\\\\ \\\\\\~é.ts:streams=0[out0+subcc]");
  }

  @ParameterizedTest
  @EnumSource(
      value = Run.class,
      names = {"CAPTIONS", "CAPTION_FRAME"})
  @DisplayName(
      "Should destroy a silent caption process that never exits and throw when the extraction is"
          + " interrupted")
  void shouldDestroyASilentCaptionProcessThatNeverExitsAndThrowWhenTheExtractionIsInterrupted(
      Run kind) throws InterruptedException, ExecutionException {
    var stalled = stalled();
    var tools =
        captionTools(FAR_FROM_ZERO)
            .captions(VIDEO, ROLL_UP_CAPTIONS)
            .firstCaptionFrame(VIDEO, FIRST_CAPTION_FRAME);
    var extractor = extractor(tools.launcherStarting(kind, stalled));

    var thrown = interruptedWhileAwaiting(extractor, request(captionTrack(VIDEO)).build(), stalled);

    assertThat(thrown).isInstanceOf(InterruptedException.class);
    assertThat(stalled.wasDestroyedForcibly()).isTrue();
    assertThat(stalled.isAlive()).isFalse();
  }

  // A video stream, an audio stream and a subtitle stream, under the format member that ffprobe
  // writes for the file.
  private static ScriptedSubtitleTools captionTools(String format) {
    return new ScriptedSubtitleTools()
        .probing(
            """
            {"streams": [
              {"index": 0, "codec_name": "h264", "codec_type": "video"},
              {"index": 1, "codec_name": "ac3", "codec_type": "audio"},
              {"index": 2, "codec_name": "subrip", "codec_type": "subtitle"}
            ],
            %s}
            """
                .formatted(format));
  }

  private static SubtitleExtractionLimits documentLengthLimit(long limit) {
    return limits().documentLengthLimit(OptionalLong.of(limit)).build();
  }

  private static List<String> diagnostics(SubtitleExtraction extraction) {
    return extraction.tracks().stream()
        .flatMap(
            result ->
                result instanceof FailedSubtitleTrack failed
                    ? Stream.of(failed.diagnostic())
                    : Stream.empty())
        .toList();
  }
}
