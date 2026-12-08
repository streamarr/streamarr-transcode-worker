package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.transcode.engine.subtitle.ProbedStreams.ProbedStream;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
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

  // ffprobe 8.1.3 of the locked runtime with the extraction's entries, on a synthesized Matroska
  // file with two font attachments.
  private static final String MATROSKA_ATTACHMENTS =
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
                  "codec_type": "video",
                  "extradata_size": 45,
                  "tags": {

                  }
              },
              {
                  "index": 1,
                  "codec_type": "attachment",
                  "extradata_size": 3000,
                  "tags": {
                      "filename": "Synthetic.ttf",
                      "mimetype": "font/ttf"
                  }
              },
              {
                  "index": 2,
                  "codec_type": "attachment",
                  "extradata_size": 1028,
                  "tags": {
                      "filename": "Fallback.OTF",
                      "mimetype": "application/octet-stream"
                  }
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
                stream(0, "video", "h264"),
                stream(1, "subtitle", "subrip"),
                stream(2, "subtitle", "ass"),
                stream(3, "subtitle", "webvtt"),
                stream(4, "attachment", "")));
  }

  @Test
  @DisplayName("Should read an empty codec type when a stream states none")
  void shouldReadAnEmptyCodecTypeWhenAStreamStatesNone() {
    var streams = ProbedStreams.read(utf8("{\"streams\": [{\"index\": 7}]}"));

    assertThat(streams).contains(List.of(stream(7, "", "")));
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

    assertThat(streams).contains(List.of(stream(3, "subtitle", "ass")));
  }

  @Test
  @DisplayName(
      "Should read an attachment's length, file name and media type when ffprobe states them")
  void shouldReadAnAttachmentsLengthFileNameAndMediaTypeWhenFfprobeStatesThem() {
    var streams = ProbedStreams.read(utf8(MATROSKA_ATTACHMENTS));

    assertThat(streams)
        .contains(
            List.of(
                ProbedStream.builder()
                    .index(0)
                    .codecType("video")
                    .codecName("h264")
                    .extradataSize(OptionalLong.of(45))
                    .fileName(Optional.empty())
                    .mediaType(Optional.empty())
                    .build(),
                ProbedStream.builder()
                    .index(1)
                    .codecType("attachment")
                    .codecName("")
                    .extradataSize(OptionalLong.of(3000))
                    .fileName(Optional.of("Synthetic.ttf"))
                    .mediaType(Optional.of("font/ttf"))
                    .build(),
                ProbedStream.builder()
                    .index(2)
                    .codecType("attachment")
                    .codecName("")
                    .extradataSize(OptionalLong.of(1028))
                    .fileName(Optional.of("Fallback.OTF"))
                    .mediaType(Optional.of("application/octet-stream"))
                    .build()));
  }

  @Test
  @DisplayName("Should read no length, file name or media type when a stream states none as such")
  void shouldReadNoLengthFileNameOrMediaTypeWhenAStreamStatesNoneAsSuch() {
    var streams =
        ProbedStreams.read(
            utf8(
                """
                {"streams": [
                  {"index": 1, "codec_type": "attachment", "tags": {}},
                  {"index": 2, "codec_type": "attachment", "extradata_size": "3000",
                   "tags": {"filename": 7, "mimetype": ["font/ttf"]}},
                  {"index": 3, "codec_type": "attachment", "extradata_size": 2.5, "tags": "x"}
                ]}
                """));

    assertThat(streams)
        .contains(
            List.of(
                stream(1, "attachment", ""),
                stream(2, "attachment", ""),
                stream(3, "attachment", "")));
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

  private static ProbedStream stream(int index, String codecType, String codecName) {
    return ProbedStream.builder()
        .index(index)
        .codecType(codecType)
        .codecName(codecName)
        .extradataSize(OptionalLong.empty())
        .fileName(Optional.empty())
        .mediaType(Optional.empty())
        .build();
  }
}
