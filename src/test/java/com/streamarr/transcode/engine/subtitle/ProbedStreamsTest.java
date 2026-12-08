package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.transcode.engine.subtitle.ProbedStreams.ProbedStream;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Probed Stream Tests")
class ProbedStreamsTest {

  // ffprobe 8.1.3 of the locked runtime on a synthesized Matroska file with a font attachment.
  private static final String MATROSKA_STREAMS =
      """
      {
          "programs": [

          ],
          "stream_groups": [

          ],
          "streams": [
              {
                  "index": 0,
                  "codec_name": "h264",
                  "codec_type": "video"
              },
              {
                  "index": 1,
                  "codec_name": "subrip",
                  "codec_type": "subtitle"
              },
              {
                  "index": 2,
                  "codec_name": "ass",
                  "codec_type": "subtitle"
              },
              {
                  "index": 3,
                  "codec_name": "webvtt",
                  "codec_type": "subtitle"
              },
              {
                  "index": 4,
                  "codec_type": "attachment"
              }
          ]
      }
      """;

  @Test
  @DisplayName("Should read each stream in order when ffprobe lists the streams of a media file")
  void shouldReadEachStreamInOrderWhenFfprobeListsTheStreamsOfAMediaFile() {
    var streams = ProbedStreams.read(utf8(MATROSKA_STREAMS));

    assertThat(streams)
        .contains(
            List.of(
                new ProbedStream(0, "video", "h264"),
                new ProbedStream(1, "subtitle", "subrip"),
                new ProbedStream(2, "subtitle", "ass"),
                new ProbedStream(3, "subtitle", "webvtt"),
                new ProbedStream(4, "attachment", "")));
  }

  @Test
  @DisplayName("Should read an empty codec type when a stream states none")
  void shouldReadAnEmptyCodecTypeWhenAStreamStatesNone() {
    var streams = ProbedStreams.read(utf8("{\"streams\": [{\"index\": 7}]}"));

    assertThat(streams).contains(List.of(new ProbedStream(7, "", "")));
  }

  @Test
  @DisplayName("Should leave a stream out when it has no integer index")
  void shouldLeaveAStreamOutWhenItHasNoIntegerIndex() {
    var streams =
        ProbedStreams.read(
            utf8(
                """
                {"streams": [
                  {"codec_name": "subrip", "codec_type": "subtitle"},
                  {"index": "1", "codec_name": "subrip", "codec_type": "subtitle"},
                  {"index": 2.5, "codec_name": "subrip", "codec_type": "subtitle"},
                  {"index": 3, "codec_name": "ass", "codec_type": "subtitle"}
                ]}
                """));

    assertThat(streams).contains(List.of(new ProbedStream(3, "subtitle", "ass")));
  }

  @Test
  @DisplayName("Should read no stream when the media file has none")
  void shouldReadNoStreamWhenTheMediaFileHasNone() {
    var streams = ProbedStreams.read(utf8("{\"streams\": []}"));

    assertThat(streams).contains(List.of());
  }

  @Test
  @DisplayName("Should read nothing when ffprobe lists no streams array")
  void shouldReadNothingWhenFfprobeListsNoStreamsArray() {
    // ffprobe writes this object when it cannot open the media file.
    assertThat(ProbedStreams.read(utf8("{\n\n}\n"))).isEmpty();
    assertThat(ProbedStreams.read(utf8("{\"streams\": {\"index\": 0}}"))).isEmpty();
  }

  @Test
  @DisplayName("Should read nothing when the output is not JSON")
  void shouldReadNothingWhenTheOutputIsNotJson() {
    assertThat(ProbedStreams.read(utf8("{\"streams\": [{\"index\": 0,"))).isEmpty();
    assertThat(ProbedStreams.read(new byte[0])).isEmpty();
    assertThat(ProbedStreams.read(utf8("[]"))).isEmpty();
  }

  @Test
  @DisplayName("Should refuse the output when it is missing")
  void shouldRefuseTheOutputWhenItIsMissing() {
    assertThatNullPointerException().isThrownBy(() -> ProbedStreams.read(null));
  }
}
