package com.streamarr.transcode.probe;

import static com.streamarr.transcode.probe.FirstReads.frames;
import static com.streamarr.transcode.probe.FirstReads.framesOf;
import static com.streamarr.transcode.probe.FirstReads.output;
import static com.streamarr.transcode.probe.RecordedFfprobe.probe;
import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.Presence;
import build.buf.gen.streamarr.transcode.v1.ProbeStreamInfo;
import com.streamarr.transcode.probe.RecordedFfprobe.Answers;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Ffprobe Executor Caption Data Tests")
class FfprobeExecutorCaptionDataTest {

  private static final String CLOSED_CAPTIONS =
      """
      {"side_data_type":"ATSC A53 Part 4 Closed Captions"}\
      """;
  private static final String UNREGISTERED_USER_DATA =
      """
      {"side_data_type":"H.26[45] User Data Unregistered SEI message"}\
      """;
  private static final String H264 = "\"codec_name\":\"h264\"";
  // The most that the keyframe read may print: 4 MiB.
  private static final int KEYFRAME_READ_LIMIT = 4 << 20;

  @Test
  @DisplayName("Should report caption data present when a decoded keyframe carries closed captions")
  void shouldReportCaptionDataPresentWhenADecodedKeyframeCarriesClosedCaptions() {
    var video = video(frames(UNREGISTERED_USER_DATA, "", CLOSED_CAPTIONS));

    assertThat(video.getCaptionData()).isEqualTo(Presence.PRESENCE_PRESENT);
  }

  @Test
  @DisplayName(
      "Should report caption data absent when the probe decodes keyframes and none carries closed"
          + " captions")
  void shouldReportCaptionDataAbsentWhenTheProbeDecodesKeyframesAndNoneCarriesClosedCaptions() {
    var video = video(frames(UNREGISTERED_USER_DATA, ""));

    assertThat(video.getCaptionData()).isEqualTo(Presence.PRESENCE_ABSENT);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("keyframeReadsThatDecodeNoKeyframe")
  @DisplayName("Should leave caption data unspecified when the keyframe read decodes no keyframe")
  void shouldLeaveCaptionDataUnspecifiedWhenTheKeyframeReadDecodesNoKeyframe(
      String read, Answers.AnswersBuilder answers) {
    var video = probe(answers.ffprobeOutput(output(H264)).build()).getStreams(0);

    assertThat(video.getCaptionData()).isEqualTo(Presence.PRESENCE_UNSPECIFIED);
  }

  static Stream<Arguments> keyframeReadsThatDecodeNoKeyframe() {
    return Stream.of(
        Arguments.of("no keyframe", Answers.builder().keyframes(frames())),
        Arguments.of("ffprobe fails", Answers.builder()),
        Arguments.of(
            "ffprobe exits with an error after it prints",
            Answers.builder().keyframes(frames(CLOSED_CAPTIONS)).keyframesExitCode(1)),
        Arguments.of("no JSON", Answers.builder().keyframes("frames")),
        Arguments.of(
            "more than the read may print",
            Answers.builder()
                .keyframes(paddedTo(frames(CLOSED_CAPTIONS), KEYFRAME_READ_LIMIT + 1))));
  }

  @Test
  @DisplayName(
      "Should read caption data only for the chosen video stream when it follows an audio stream"
          + " and a cover picture")
  void
      shouldReadCaptionDataOnlyForTheChosenVideoStreamWhenItFollowsAnAudioStreamAndACoverPicture() {
    var media =
        probe(
            Answers.builder()
                .ffprobeOutput(
                    """
                    {"streams":[
                      {"index":0,"codec_type":"audio","codec_name":"ac3","time_base":"1/1000"},
                      {"index":1,"codec_type":"video","codec_name":"mjpeg","time_base":"1/1000",
                       "disposition":{"attached_pic":1}},
                      {"index":2,"codec_type":"video","time_base":"1/1000",%s},
                      {"index":3,"codec_type":"video","time_base":"1/1000",%s}
                    ]}
                    """
                        .formatted(H264, H264))
                .keyframes(framesOf(2, CLOSED_CAPTIONS))
                .build());

    assertThat(media.getStreamsList())
        .extracting(ProbeStreamInfo::getCaptionData)
        .containsExactly(
            Presence.PRESENCE_UNSPECIFIED,
            Presence.PRESENCE_UNSPECIFIED,
            Presence.PRESENCE_PRESENT,
            Presence.PRESENCE_UNSPECIFIED);
  }

  private static ProbeStreamInfo video(String keyframes) {
    return probe(Answers.builder().ffprobeOutput(output(H264)).keyframes(keyframes).build())
        .getStreams(0);
  }

  // JSON whitespace after the frames, so that the read prints the given count of bytes.
  private static String paddedTo(String frames, int bytes) {
    return frames + " ".repeat(bytes - frames.length());
  }
}
