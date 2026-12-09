package com.streamarr.transcode.worker;

import static build.buf.gen.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_ASS;
import static build.buf.gen.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_SUBRIP;
import static build.buf.gen.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_WEBVTT;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.extractionRequestBuilder;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.startExtraction;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.streamTrack;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.subtitleLimits;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import build.buf.gen.streamarr.transcode.v1.ExtractedSubtitleTrack;
import build.buf.gen.streamarr.transcode.v1.SubtitleFont;
import build.buf.gen.streamarr.transcode.v1.SubtitleTrackResult;
import com.google.protobuf.ByteString;
import com.streamarr.transcode.engine.ProcessBuilderLauncher;
import com.streamarr.transcode.engine.subtitle.SubtitleExtractor;
import com.streamarr.transcode.worker.support.ReceivedSubtitleReport;
import com.streamarr.transcode.worker.support.ReceivedSubtitleReport.Document;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

// The media file is synthesized here with the FFmpeg and ffprobe on PATH.
@Tag("SmokeTest")
@DisplayName("Worker Subtitle Extraction Smoke Tests")
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class WorkerSubtitleExtractionSmokeTest {

  private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");

  private static final int SUBRIP = 1;
  private static final int ASS = 2;
  private static final int TRUETYPE = 3;

  // Written in Windows-1252, which the worker reads a SubRip track in when it names no language.
  private static final String SUBRIP_DOCUMENT =
      """
      1
      00:00:01,000 --> 00:00:02,000
      Café crème

      2
      00:00:03,000 --> 00:00:04,000
      Tom & Jerry

      """;

  private static final String ASS_DOCUMENT =
      """
      [Script Info]
      ScriptType: v4.00+

      [V4+ Styles]
      Format: Name, Fontname, Fontsize, PrimaryColour, Bold, Alignment, MarginL, MarginR, MarginV
      Style: Default,Synthetic,20,&H00FFFFFF,0,2,10,10,10

      [Events]
      Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
      Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hello
      """;

  // Synthetic bytes stand in for a font: the font rule reads only the media type and file name.
  private static final byte[] FONT = "synthetic TrueType ".repeat(150).getBytes(UTF_8);

  @TempDir Path root;

  @Test
  @DisplayName(
      "Should report each track's documents and the media file's font when the worker extracts a"
          + " Matroska file with the real FFmpeg")
  void shouldReportEachTracksDocumentsAndTheMediaFilesFontWhenTheWorkerExtractsWithTheRealFfmpeg()
      throws Exception {
    synthesizeMovie();
    var runtime = ScriptedWorkerRuntime.accepting(subtitleLimits());
    var request =
        extractionRequestBuilder().addTracks(streamTrack(SUBRIP)).addTracks(streamTrack(ASS));

    try (var worker = worker(runtime)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      connection.deliver(startExtraction(connection.registration().getWorker(), request));

      var report = connection.awaitAnsweredSubtitleReportCall().report();

      assertThat(report.documents())
          .extracting(
              document -> document.header().getTrackIndex(),
              document -> document.header().getFormat())
          .containsExactly(
              tuple(0, SUBTITLE_DOCUMENT_FORMAT_WEBVTT),
              tuple(0, SUBTITLE_DOCUMENT_FORMAT_SUBRIP),
              tuple(1, SUBTITLE_DOCUMENT_FORMAT_WEBVTT),
              tuple(1, SUBTITLE_DOCUMENT_FORMAT_ASS));
      assertThat(report.documents())
          .extracting(Document::text)
          .startsWith(
              """
              WEBVTT

              00:01.000 --> 00:02.000
              Café crème

              00:03.000 --> 00:04.000
              Tom &amp; Jerry
              """,
              SUBRIP_DOCUMENT,
              """
              WEBVTT

              00:01.000 --> 00:02.000
              Hello
              """);
      assertThat(report.documents().getLast().text().lines())
          .anyMatch(line -> line.endsWith(",,Hello"));
      assertThat(report.fonts())
          .containsExactly(
              new ReceivedSubtitleReport.Font(
                  SubtitleFont.newBuilder()
                      .setStreamIndex(TRUETYPE)
                      .setFileName("Synthetic.ttf")
                      .setMediaType("font/ttf")
                      .setContentLengthBytes(FONT.length)
                      .build(),
                  ByteString.copyFrom(FONT)));
      assertThat(report.result().getTracks().getTracksList())
          .extracting(SubtitleTrackResult::getExtracted)
          .containsExactly(
              ExtractedSubtitleTrack.newBuilder().setCueCount(2).build(),
              ExtractedSubtitleTrack.newBuilder().setCueCount(1).build());
    }
  }

  // A Windows-1252 SubRip track, an ASS track and a TrueType attachment beside the video.
  private void synthesizeMovie() throws Exception {
    var subRip =
        Files.write(root.resolve("windows-1252.srt"), SUBRIP_DOCUMENT.getBytes(WINDOWS_1252));
    var ass = Files.writeString(root.resolve("styled.ass"), ASS_DOCUMENT);
    var font = Files.write(root.resolve("Synthetic.ttf"), FONT);
    var arguments =
        new ArrayList<>(List.of("-f", "lavfi", "-i", "testsrc=size=64x36:rate=12:duration=5"));
    arguments.addAll(List.of("-i", subRip.toString(), "-i", ass.toString()));
    arguments.addAll(List.of("-attach", font.toString(), "-metadata:s:t:0", "mimetype=font/ttf"));
    arguments.addAll(List.of("-map", "0:v", "-map", "1", "-map", "2", "-c:s", "copy"));
    arguments.addAll(List.of("-c:v", "libx264", "-preset", "ultrafast"));
    arguments.add(root.resolve("movie.mkv").toString());
    ffmpeg(arguments);
  }

  private TranscodeWorker worker(ScriptedWorkerRuntime runtime) {
    return workerBuilder(root)
        .configuration(
            workerConfigurationBuilder()
                .availableSlots(1)
                .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, root))
                .build())
        .subtitleExtractor(
            SubtitleExtractor.builder()
                .launcher(new ProcessBuilderLauncher())
                .ffmpegPath("ffmpeg")
                .ffprobePath("ffprobe")
                .build())
        .runtime(runtime)
        .build();
  }

  private void ffmpeg(List<String> arguments) throws Exception {
    var command = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-y", "-v", "error"));
    command.addAll(arguments);
    var errors = root.resolve("ffmpeg.log");
    var process =
        new ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(errors.toFile())
            .start();
    assertThat(process.waitFor(1, TimeUnit.MINUTES)).as("FFmpeg exits").isTrue();
    assertThat(process.exitValue()).as(Files.readString(errors)).isZero();
  }
}
