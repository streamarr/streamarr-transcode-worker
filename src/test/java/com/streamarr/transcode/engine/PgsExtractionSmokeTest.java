package com.streamarr.transcode.engine;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.subtitle.ExtractedPgsTrack;
import com.streamarr.transcode.engine.subtitle.ExtractedSubtitleTrack;
import com.streamarr.transcode.engine.subtitle.SubtitleExtraction;
import com.streamarr.transcode.engine.subtitle.SubtitleExtractionLimits;
import com.streamarr.transcode.engine.subtitle.SubtitleExtractionRequest;
import com.streamarr.transcode.engine.subtitle.SubtitleExtractor;
import com.streamarr.transcode.engine.subtitle.SubtitleSource.MediaStream;
import com.streamarr.transcode.engine.subtitle.SubtitleTrackRequest;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

// The media file is synthesized here with the FFmpeg and ffprobe on PATH.
@Tag("SmokeTest")
@DisplayName("PGS Extraction Smoke Tests")
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class PgsExtractionSmokeTest {

  private static final int SUBRIP = 1;
  private static final int PGS = 2;
  private static final int COMPOSITION_SEGMENT = 0x16;
  private static final long TICKS_PER_MILLISECOND = 90;

  @TempDir static Path root;
  private static Path media;

  @BeforeAll
  static void synthesizeMedia() throws Exception {
    media = synthesizeMediaStartingAt6014Seconds();
  }

  @Test
  @DisplayName(
      "Should write each PGS display set at its media time, the first at zero, when the media file"
          + " starts at 601.4 seconds")
  void shouldWriteEachPgsDisplaySetAtItsMediaTimeWhenTheMediaFileStartsAt6014Seconds()
      throws Exception {
    var extraction = extract(track(SUBRIP), track(PGS));

    assertThat(extraction.tracks().getFirst())
        .isInstanceOfSatisfying(
            ExtractedSubtitleTrack.class,
            text ->
                assertThat(text.webVttDocument())
                    .isEqualTo("WEBVTT\n\n00:01.000 --> 00:02.000\nHello\n"));
    assertThat(extraction.tracks().getLast())
        .isInstanceOfSatisfying(
            ExtractedPgsTrack.class,
            pgs ->
                assertThat(compositionMillis(pgs.supDocument()))
                    .containsExactly(0L, 1000L, 2000L, 3000L));
  }

  // The video, a SubRip track and a PGS track all start 601.4 s into the file.
  private static Path synthesizeMediaStartingAt6014Seconds() throws Exception {
    var subRip = write("hello.srt", "1\n00:00:01,000 --> 00:00:02,000\nHello\n\n".getBytes(UTF_8));
    var sup = write("boxes.sup", PgsStream.of(64, 36, List.of(box(0, 1), box(2, 3))));
    var file = root.resolve("pgs.mkv");
    var arguments =
        new ArrayList<>(List.of("-f", "lavfi", "-i", "testsrc=size=64x36:rate=12:duration=4"));
    arguments.addAll(List.of("-i", subRip.toString(), "-f", "sup", "-i", sup.toString()));
    arguments.addAll(List.of("-map", "0:v", "-map", "1", "-map", "2", "-c:s", "copy"));
    arguments.addAll(List.of("-c:v", "libx264", "-preset", "ultrafast"));
    arguments.addAll(List.of("-output_ts_offset", "601.4", file.toString()));
    ffmpeg(arguments);
    return file;
  }

  private static PgsStream.Line box(int startSecond, int endSecond) {
    return PgsStream.Line.builder()
        .start(Duration.ofSeconds(startSecond))
        .end(Duration.ofSeconds(endSecond))
        .x(8)
        .y(8)
        .width(16)
        .height(8)
        .build();
  }

  // A segment is "PG", its 90 kHz presentation time, its decoding time, its type and its length.
  private static List<Long> compositionMillis(ByteBuffer sup) {
    var times = new ArrayList<Long>();
    while (sup.hasRemaining()) {
      assertThat(new byte[] {sup.get(), sup.get()}).as("a segment's magic").isEqualTo(magic());
      var presentationTime = Integer.toUnsignedLong(sup.getInt());
      sup.getInt();
      var type = Byte.toUnsignedInt(sup.get());
      var length = Short.toUnsignedInt(sup.getShort());
      sup.position(sup.position() + length);
      if (type == COMPOSITION_SEGMENT) {
        times.add(presentationTime / TICKS_PER_MILLISECOND);
      }
    }

    return times;
  }

  private static byte[] magic() {
    return "PG".getBytes(UTF_8);
  }

  private static SubtitleTrackRequest.SubtitleTrackRequestBuilder track(int streamIndex) {
    return SubtitleTrackRequest.builder()
        .source(new MediaStream(streamIndex))
        .language(Optional.empty())
        .rightToLeft(false);
  }

  private static SubtitleExtraction extract(
      SubtitleTrackRequest.SubtitleTrackRequestBuilder... tracks) throws Exception {
    var request =
        SubtitleExtractionRequest.builder()
            .attemptId(UUID.randomUUID())
            .mediaFile(Optional.of(media))
            .tracks(
                Stream.of(tracks)
                    .map(SubtitleTrackRequest.SubtitleTrackRequestBuilder::build)
                    .toList())
            .limits(
                SubtitleExtractionLimits.builder()
                    .trackLimit(256)
                    .dataLengthLimit(65_536)
                    .fontFileNameLengthLimit(512)
                    .fontMediaTypeLengthLimit(512)
                    .documentLengthLimit(OptionalLong.empty())
                    .pgsDocumentLengthLimit(OptionalLong.empty())
                    .fontLengthLimit(OptionalLong.empty())
                    .build())
            .extractsPgsTracks(true)
            .build();
    return SubtitleExtractor.builder()
        .launcher(new ProcessBuilderLauncher())
        .ffmpegPath("ffmpeg")
        .ffprobePath("ffprobe")
        .build()
        .extract(request);
  }

  private static Path write(String name, byte[] bytes) throws Exception {
    return Files.write(root.resolve(name), bytes);
  }

  private static void ffmpeg(List<String> arguments) throws Exception {
    var command = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-y", "-v", "error"));
    command.addAll(arguments);
    var errors = root.resolve("ffmpeg-" + System.nanoTime() + ".log");
    var process =
        new ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(errors.toFile())
            .start();
    assertThat(process.waitFor(1, TimeUnit.MINUTES)).as("FFmpeg exits").isTrue();
    assertThat(process.exitValue()).as(Files.readString(errors)).isZero();
  }
}
