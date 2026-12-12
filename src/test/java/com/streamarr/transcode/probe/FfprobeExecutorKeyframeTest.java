package com.streamarr.transcode.probe;

import static com.streamarr.transcode.probe.EbmlElements.CUES;
import static com.streamarr.transcode.probe.EbmlElements.CUE_POINT;
import static com.streamarr.transcode.probe.EbmlElements.CUE_TIME;
import static com.streamarr.transcode.probe.EbmlElements.CUE_TRACK;
import static com.streamarr.transcode.probe.EbmlElements.CUE_TRACK_POSITIONS;
import static com.streamarr.transcode.probe.EbmlElements.DURATION;
import static com.streamarr.transcode.probe.EbmlElements.INFO;
import static com.streamarr.transcode.probe.EbmlElements.MUXING_APP;
import static com.streamarr.transcode.probe.EbmlElements.SEEK_HEAD;
import static com.streamarr.transcode.probe.EbmlElements.SEGMENT;
import static com.streamarr.transcode.probe.EbmlElements.TIMESTAMP_SCALE;
import static com.streamarr.transcode.probe.EbmlElements.TRACKS;
import static com.streamarr.transcode.probe.EbmlElements.VOID;
import static com.streamarr.transcode.probe.EbmlElements.concat;
import static com.streamarr.transcode.probe.EbmlElements.document;
import static com.streamarr.transcode.probe.EbmlElements.element;
import static com.streamarr.transcode.probe.EbmlElements.header;
import static com.streamarr.transcode.probe.EbmlElements.unsigned;
import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import build.buf.gen.streamarr.transcode.v1.Fraction;
import build.buf.gen.streamarr.transcode.v1.KeyframePacketScanReason;
import build.buf.gen.streamarr.transcode.v1.KeyframePositionSource;
import build.buf.gen.streamarr.transcode.v1.KeyframePositions;
import build.buf.gen.streamarr.transcode.v1.KeyframesUnavailable;
import build.buf.gen.streamarr.transcode.v1.KeyframesUnavailableReason;
import build.buf.gen.streamarr.transcode.v1.MeasuredStream;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptReport;
import build.buf.gen.streamarr.transcode.v1.ProbeAttemptResult;
import build.buf.gen.streamarr.transcode.v1.ProbeFailure;
import build.buf.gen.streamarr.transcode.v1.ProbeKeyframes;
import build.buf.gen.streamarr.transcode.v1.ProbeRequest;
import build.buf.gen.streamarr.transcode.v1.ProbeStreamInfo;
import build.buf.gen.streamarr.transcode.v1.StreamMeasurementIntervals;
import build.buf.gen.streamarr.transcode.v1.StreamMeasurementSource;
import com.streamarr.transcode.probe.EbmlElements.TrackEntry;
import com.streamarr.transcode.probe.SyntheticMp4.CompositionRun;
import com.streamarr.transcode.probe.SyntheticMp4.DurationRun;
import com.streamarr.transcode.probe.SyntheticMp4.Edit;
import com.streamarr.transcode.probe.SyntheticMp4.GroupRun;
import com.streamarr.transcode.probe.SyntheticMp4.SampleToGroup;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.Singular;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

@Tag("UnitTest")
@DisplayName("Ffprobe Executor Keyframe Tests")
class FfprobeExecutorKeyframeTest {

  private static final String MP4_STREAMS =
      """
      {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","start_time":"0.000000",
                 "duration":"4.000000"},
       "streams":[
        {"index":0,"codec_type":"video","codec_name":"h264","id":"0x1","r_frame_rate":"24/1",
         "disposition":{"attached_pic":0}},
        {"index":1,"codec_type":"audio","codec_name":"aac","id":"0x2",
         "disposition":{"attached_pic":0}}]}
      """;
  private static final String MATROSKA_STREAMS =
      """
      {"format":{"format_name":"matroska,webm","start_time":"-0.023000","duration":"4.023000"},
       "streams":[
        {"index":0,"codec_type":"video","codec_name":"h264","r_frame_rate":"24/1",
         "time_base":"1/1000","has_b_frames":2,"disposition":{"attached_pic":0}},
        {"index":1,"codec_type":"audio","codec_name":"aac","disposition":{"attached_pic":0}}]}
      """;
  private static final String MP4_LAST_KEYFRAME =
      """
      {"packets":[{"pts":35840,"dts":34816,"flags":"K__"}]}
      """;
  private static final String MATROSKA_LAST_KEYFRAME =
      """
      {"packets":[{"pts":2917,"flags":"K__"}]}
      """;
  private static final String MPEGTS_STREAMS =
      """
      {"format":{"format_name":"mpegts","start_time":"1.460111","duration":"4.000000"},
       "streams":[
        {"index":0,"codec_type":"video","codec_name":"h264","id":"0x100","r_frame_rate":"24/1",
         "time_base":"1/90000","has_b_frames":2,"disposition":{"attached_pic":0}},
        {"index":1,"codec_type":"audio","codec_name":"aac","id":"0x101","time_base":"1/90000",
         "disposition":{"attached_pic":0}}]}
      """;
  private static final String TWO_AUDIO_STREAMS =
      """
      {"format":{"format_name":"mpegts","start_time":"0.000000"},
       "streams":[
        {"index":0,"codec_type":"video","codec_name":"h264","time_base":"1/90000",
         "has_b_frames":2},
        {"index":1,"codec_type":"audio","codec_name":"aac","sample_rate":"48000",
         "time_base":"1/48000"},
        {"index":2,"codec_type":"subtitle","codec_name":"dvb_subtitle","time_base":"1/90000"},
        {"index":3,"codec_type":"audio","codec_name":"mp2","sample_rate":"44100",
         "time_base":"1/1000"}]}
      """;
  private static final String AVI_STREAMS_WITHOUT_REORDERING =
      """
      {"format":{"format_name":"avi","start_time":"0.000000"},
       "streams":[{"index":0,"codec_type":"video","codec_name":"h264",
                   "time_base":"1/24","has_b_frames":0}]}
      """;
  private static final String MATROSKA_FLAC_STREAMS =
      """
      {"format":{"format_name":"matroska,webm","start_time":"0.000000"},
       "streams":[
        {"index":0,"codec_type":"video","codec_name":"h264","time_base":"1/1000",
         "has_b_frames":2},
        {"index":1,"codec_type":"audio","codec_name":"flac","sample_rate":"44100",
         "time_base":"1/1000"}]}
      """;
  private static final String MP4_FORMAT = "mov,mp4,m4a,3gp,3g2,mj2";
  private static final String MPEG_TS_OPTION = "-scan_all_pmts";
  private static final List<String> READ_LIMIT_OPTIONS =
      List.of("-analyzeduration", "-probesize", MPEG_TS_OPTION);
  private static final String NO_PACKETS =
      """
      {"packets":[]}
      """;

  @Test
  @DisplayName(
      "Should report keyframe positions from the sync-sample table when the source is an MP4 with"
          + " B-frames and an edit list")
  void shouldReportKeyframePositionsFromSyncSampleTableWhenSourceIsMp4WithBFramesAndEditList() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MP4_STREAMS)
            .packet("2.916667%+#1", MP4_LAST_KEYFRAME)
            .build();
    var request = keyframeRequest();

    var report = ffprobe.executor().probe(fixture("mp4-bframes-editlist.mp4"), request);

    assertThat(report.getResult().getMedia().getKeyframes())
        .isEqualTo(
            ProbeKeyframes.newBuilder()
                .setPositions(
                    KeyframePositions.newBuilder()
                        .setStreamIndex(0)
                        .setTimeBaseNumerator(1)
                        .setTimeBaseDenominator(12_288)
                        .setSource(KeyframePositionSource.KEYFRAME_POSITION_SOURCE_CONTAINER_INDEX)
                        .setKeyframeCount(4))
                .build());
    assertThat(report.getKeyframePresentationTimeDeltasList())
        .containsExactly(0L, 8_704L, 16_896L, 10_240L);
    assertThat(report.getKeyframeDecodeTimeDeltasList())
        .containsExactly(-1_024L, 8_704L, 16_896L, 10_240L);
  }

  // An open-GOP HEVC MP4 can list only its first IDR picture in the stss and mark each later CRA
  // picture in a 'rap ' sample group (ISO/IEC 14496-12, 10.4). FFmpeg's mov demuxer gives the
  // packets of that group the keyframe flag.
  @Test
  @DisplayName(
      "Should report each random-access sample as a keyframe position when the stss lists only the"
          + " first sample")
  void shouldReportEachRandomAccessSampleAsKeyframePositionWhenStssListsOnlyFirstSample(
      @TempDir Path directory) throws Exception {
    var request = keyframeRequest();

    var report = randomAccessFfprobe().executor().probe(randomAccessSource(directory), request);

    assertThat(report.getResult().getMedia().getKeyframes().getPositions().getKeyframeCount())
        .isEqualTo(3);
    assertThat(report.getKeyframePresentationTimeDeltasList()).containsExactly(0L, 1_000L, 1_000L);
    assertThat(report.getKeyframeDecodeTimeDeltasList()).containsExactly(0L, 1_000L, 1_000L);
  }

  // A stream copy's keyframe intervals start at the packets that the demuxer flags as keyframes.
  @Test
  @DisplayName(
      "Should measure an interval from each random-access sample when the stss lists only the first"
          + " sample")
  void shouldMeasureIntervalFromEachRandomAccessSampleWhenStssListsOnlyFirstSample(
      @TempDir Path directory) throws Exception {
    var report =
        randomAccessFfprobe().executor().probe(randomAccessSource(directory), keyframeRequest());

    assertThat(intervalPacketCounts(report, 0)).containsExactly(2, 2, 2);
  }

  /**
   * An MP4 of six 500 ms video samples whose stss lists only sample 1 and whose 'rap ' group holds
   * samples 3 and 5.
   */
  private static Path randomAccessSource(Path directory) throws IOException {
    return Files.write(
        directory.resolve("source.mp4"),
        SyntheticMp4.builder()
            .mediaTimescale(1_000)
            .sampleDurations(6, 500)
            .syncSamples(List.of(1L))
            .randomAccessDescription(true)
            .sampleToGroup(
                SampleToGroup.builder()
                    .groupingType(SyntheticMp4.RANDOM_ACCESS)
                    .run(new GroupRun(2, 0))
                    .run(new GroupRun(1, 1))
                    .run(new GroupRun(1, 0))
                    .run(new GroupRun(1, 1))
                    .run(new GroupRun(1, 0))
                    .build())
            .build()
            .bytes());
  }

  /** ffprobe for {@link #randomAccessSource}: a keyframe packet at 0 s and at 2 s. */
  private static ScriptedFfprobe randomAccessFfprobe() {
    return ScriptedFfprobe.builder()
        .streams(streamsBesideVideoTrack(""))
        .packet("0.000000%+#1", "{\"packets\":[{\"pts\":0,\"dts\":0,\"flags\":\"K__\"}]}")
        .packet("2.000000%+#1", "{\"packets\":[{\"pts\":2000,\"dts\":2000,\"flags\":\"K__\"}]}")
        .build();
  }

  @Test
  @DisplayName(
      "Should report keyframe positions from the Cues when a libavformat Matroska source lists"
          + " every keyframe")
  void shouldReportKeyframePositionsFromCuesWhenLibavformatMatroskaSourceListsEveryKeyframe() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MATROSKA_STREAMS)
            .packet("2.917000%+#1", MATROSKA_LAST_KEYFRAME)
            .build();
    var request = keyframeRequest();

    var report = ffprobe.executor().probe(fixture("mkv-libavformat.mkv"), request);

    assertThat(report.getResult().getMedia().getKeyframes())
        .isEqualTo(
            ProbeKeyframes.newBuilder()
                .setPositions(
                    KeyframePositions.newBuilder()
                        .setStreamIndex(0)
                        .setTimeBaseNumerator(1)
                        .setTimeBaseDenominator(1_000)
                        .setSource(KeyframePositionSource.KEYFRAME_POSITION_SOURCE_CONTAINER_INDEX)
                        .setKeyframeCount(4))
                .build());
    // The container starts 23 ms before the video, at the first audio packet.
    assertThat(report.getKeyframePresentationTimeDeltasList())
        .containsExactly(23L, 708L, 1_375L, 834L);
    assertThat(report.getKeyframeDecodeTimeDeltasList()).containsExactly(23L, 708L, 1_375L, 834L);
  }

  @ParameterizedTest
  @CsvSource({
    "mpegts.ts, mpegts",
    "avi.avi, avi",
    "mkv-pipe.mkv, 'matroska,webm'",
    "mp4-fragmented.mp4, 'mov,mp4,m4a,3gp,3g2,mj2'"
  })
  @DisplayName("Should require a packet scan when the source has no container index")
  void shouldRequirePacketScanWhenSourceHasNoContainerIndex(String fixture, String formatName) {
    var ffprobe = ScriptedFfprobe.builder().streams(streamsOf(formatName)).build();

    var report = ffprobe.executor().probe(fixture(fixture), keyframeRequest());

    assertThat(report.getResult().getMedia().getKeyframes())
        .isEqualTo(
            ProbeKeyframes.newBuilder()
                .setPacketScanRequired(
                    KeyframePacketScanReason.KEYFRAME_PACKET_SCAN_REASON_NO_CONTAINER_INDEX)
                .build());
    assertThat(report.getKeyframePresentationTimeDeltasList()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"mp4-truncated.mp4, 2.916667%+#1", "mkv-truncated-cues-front.mkv, 2.917000%+#1"})
  @DisplayName(
      "Should require a packet scan when a truncated source lists a last keyframe that cannot be"
          + " read")
  void shouldRequirePacketScanWhenTruncatedSourceListsLastKeyframeThatCannotBeRead(
      String fixture, String lastKeyframeInterval) {
    var streams = fixture.endsWith(".mkv") ? MATROSKA_STREAMS : MP4_STREAMS;
    var ffprobe =
        ScriptedFfprobe.builder().streams(streams).packet(lastKeyframeInterval, NO_PACKETS).build();

    var report = ffprobe.executor().probe(fixture(fixture), keyframeRequest());

    assertThat(report.getResult().getMedia().getKeyframes())
        .isEqualTo(
            ProbeKeyframes.newBuilder()
                .setPacketScanRequired(
                    KeyframePacketScanReason
                        .KEYFRAME_PACKET_SCAN_REASON_UNREADABLE_LAST_INDEXED_KEYFRAME)
                .build());
    assertThat(report.getKeyframePresentationTimeDeltasList()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName("Should report no video stream when every video stream is an attached picture")
  void shouldReportNoVideoStreamWhenEveryVideoStreamIsAttachedPicture(boolean scanKeyframePackets) {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2"},
                 "streams":[{"index":0,"codec_type":"video","codec_name":"mjpeg","id":"0x1",
                             "disposition":{"attached_pic":1}}]}
                """)
            .build();

    var request = keyframeRequest().toBuilder().setScanKeyframePackets(scanKeyframePackets).build();

    var report = ffprobe.executor().probe(fixture("mp4-bframes-editlist.mp4"), request);

    assertThat(report.getResult().getFailure())
        .isEqualTo(ProbeFailure.PROBE_FAILURE_NO_VIDEO_STREAM);
    assertThat(report.getResult().hasMedia()).isFalse();
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiterString = "|",
      textBlock =
          """
          no track id                  | N/A      | {"index":0,"codec_type":"video","codec_name":"h264"}
          a non-hexadecimal track id   | 0.000000 | {"index":0,"codec_type":"video","codec_name":"h264","id":"0xZZ"}
          an unreadable track id       | 0.000000 | {"index":0,"codec_type":"video","codec_name":"h264","id":"0xzz"}
          """)
  @DisplayName(
      "Should require a packet scan when ffprobe reports no usable track id for an MP4 stream")
  void shouldRequirePacketScanWhenFfprobeReportsNoUsableTrackIdForMp4Stream(
      String trackIdCase, String startTime, String stream) {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","start_time":"%s"},
                 "streams":[%s]}
                """
                    .formatted(startTime, stream))
            .build();

    var report = ffprobe.executor().probe(fixture("mp4-bframes-editlist.mp4"), keyframeRequest());

    assertThat(report.getResult().getMedia().getKeyframes().getPacketScanRequired())
        .as(trackIdCase)
        .isEqualTo(KeyframePacketScanReason.KEYFRAME_PACKET_SCAN_REASON_INCOMPLETE_CONTAINER_INDEX);
  }

  @Test
  @DisplayName(
      "Should report every keyframe position in the one probe report when the source has many"
          + " keyframes")
  void shouldReportEveryKeyframePositionInTheOneProbeReportWhenSourceHasManyKeyframes(
      @TempDir Path directory) throws Exception {
    var source =
        Files.write(
            directory.resolve("source.mp4"),
            SyntheticMp4.builder().mediaTimescale(1_000).sampleDurations(5_000, 1).build().bytes());
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","start_time":"0.000000"},
                 "streams":[{"index":0,"codec_type":"video","id":"0x1"}]}
                """)
            .packet("4.999000%+#1", "{\"packets\":[{\"pts\":4999,\"dts\":4999,\"flags\":\"K__\"}]}")
            .build();

    var report = ffprobe.executor().probe(source, keyframeRequest());

    assertThat(report.getResult().getMedia().getKeyframes().getPositions().getKeyframeCount())
        .isEqualTo(5_000);
    assertThat(report.getKeyframePresentationTimeDeltasCount()).isEqualTo(5_000);
    assertThat(report.getKeyframeDecodeTimeDeltasCount()).isEqualTo(5_000);
    assertThat(report.getKeyframeDecodeTimeDeltas(4_096)).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should report every interval of a stream in the one probe report when a three-hour source"
          + " has a keyframe every half second")
  void shouldReportEveryIntervalOfAStreamInTheOneProbeReportWhenThreeHourSourceHasManyKeyframes(
      @TempDir Path directory) throws Exception {
    var source =
        Files.write(
            directory.resolve("source.mp4"),
            SyntheticMp4.builder()
                .mediaTimescale(1_000)
                .sampleDurations(21_600, 500)
                .sampleSizes(21_600, 4_000)
                .build()
                .bytes());
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","start_time":"0.000000"},
                 "streams":[{"index":0,"codec_type":"video","id":"0x1"}]}
                """)
            .packet(
                "10799.500000%+#1",
                "{\"packets\":[{\"pts\":10799500,\"dts\":10799500,\"flags\":\"K__\"}]}")
            .build();

    var report = ffprobe.executor().probe(source, keyframeRequest());

    var video = report.getResult().getMedia().getStreamMeasurements().getStreams(0);
    assertThat(video.getMeasuredBytes()).isEqualTo(86_400_000L);
    assertThat(video.getMeasuredDuration()).isEqualTo(10_800_000L);
    assertThat(report.getStreamMeasurementIntervalsList())
        .singleElement()
        .satisfies(
            intervals -> {
              assertThat(intervals.getKeyframeIntervalBytesCount()).isEqualTo(21_600);
              assertThat(intervals.getKeyframeIntervalPacketCountsCount()).isEqualTo(21_600);
            });
  }

  @Test
  @DisplayName("Should measure another video stream when the MP4 holds a second video track")
  void shouldMeasureAnotherVideoStreamWhenMp4HoldsSecondVideoTrack(@TempDir Path directory)
      throws Exception {
    var ffprobe = twoTrackFfprobe("{\"index\":1,\"codec_type\":\"video\",\"id\":\"0x2\"}");

    var report = ffprobe.executor().probe(twoTrackSource(directory), keyframeRequest());

    assertThat(report.getResult().getMedia().getStreamMeasurements().getStreamsList())
        .extracting(MeasuredStream::getStreamIndex)
        .containsExactly(0, 1);
  }

  // FFmpeg marks a QuickTime chapter image track as an attached picture, and the track has
  // samples that the sample tables list.
  @Test
  @DisplayName(
      "Should measure no attached picture when the attached picture's track is in the movie box")
  void shouldMeasureNoAttachedPictureWhenAttachedPicturesTrackIsInMovieBox(@TempDir Path directory)
      throws Exception {
    var ffprobe =
        twoTrackFfprobe(
            """
            {"index":1,"codec_type":"video","id":"0x2","disposition":{"attached_pic":1}}
            """);

    var report = ffprobe.executor().probe(twoTrackSource(directory), keyframeRequest());

    assertThat(report.getResult().getMedia().getStreamMeasurements().getStreamsList())
        .extracting(MeasuredStream::getStreamIndex)
        .containsExactly(0);
  }

  // ADR 0054: the measurement does not cover subtitle streams or data streams.
  @ParameterizedTest(name = "{0} stream")
  @CsvSource({"subtitle, sbtl", "data, tmcd"})
  @DisplayName(
      "Should measure only the video when the MP4's other track holds a subtitle or data stream")
  void shouldMeasureOnlyVideoWhenMp4sOtherTrackHoldsSubtitleOrDataStream(
      String codecType, String handler, @TempDir Path directory) throws Exception {
    var source =
        sourceBeside(
            directory,
            SyntheticMp4.builder().handler(handler).mediaTimescale(1_000).sampleDurations(4, 500));
    var ffprobe =
        twoTrackFfprobe("{\"index\":1,\"codec_type\":\"%s\",\"id\":\"0x2\"}".formatted(codecType));

    var report = ffprobe.executor().probe(source, keyframeRequest());

    assertThat(report.getResult().getMedia().getStreamMeasurements().getStreamsList())
        .extracting(MeasuredStream::getStreamIndex)
        .containsExactly(0);
  }

  @Test
  @DisplayName(
      "Should report no measurement when ffprobe names E-AC-3 for audio whose samples each hold one"
          + " block")
  void shouldReportNoMeasurementWhenFfprobeNamesEac3ForAudioWhoseSamplesEachHoldOneBlock(
      @TempDir Path directory) throws Exception {
    var source = sourceBeside(directory, audioAt48Kilohertz().sampleDurations(4, 256));

    var report = eac3Ffprobe().executor().probe(source, keyframeRequest());

    assertThat(report.getResult().getMedia().hasStreamMeasurements()).isFalse();
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should measure the audio when ffprobe names E-AC-3 at a sample rate whose six blocks fill"
          + " each sample")
  void shouldMeasureAudioWhenFfprobeNamesEac3AtSampleRateWhoseSixBlocksFillEachSample(
      @TempDir Path directory) throws Exception {
    var source = sourceBeside(directory, audioAt48Kilohertz().sampleDurations(4, 1_536));

    var report = eac3Ffprobe().executor().probe(source, keyframeRequest());

    assertThat(report.getResult().getMedia().getStreamMeasurements().getStreamsList())
        .extracting(MeasuredStream::getStreamIndex)
        .containsExactly(0, 1);
  }

  // A MeasuredStream's time base denominator is a uint32 that the contract keeps positive as an
  // int32.
  @Test
  @DisplayName(
      "Should report no measurement when an audio track's timescale exceeds the largest signed"
          + " 32-bit value")
  void shouldReportNoMeasurementWhenAudioTracksTimescaleExceedsLargestSigned32BitValue(
      @TempDir Path directory) throws Exception {
    var source =
        sourceBeside(
            directory,
            SyntheticMp4.builder()
                .handler("soun")
                .mediaTimescale(2_147_483_648L)
                .sampleDurations(4, 1_024));
    var ffprobe = twoTrackFfprobe("{\"index\":1,\"codec_type\":\"audio\",\"id\":\"0x2\"}");

    var report = ffprobe.executor().probe(source, keyframeRequest());

    assertThat(report.getResult().getMedia().getKeyframes().hasPositions()).isTrue();
    assertThat(report.getResult().getMedia().hasStreamMeasurements()).isFalse();
  }

  @Test
  @DisplayName("Should report the measurement of every stream when it measures 1,025 streams")
  void shouldReportTheMeasurementOfEveryStreamWhenItMeasures1025Streams(@TempDir Path directory)
      throws Exception {
    var source = sourceBeside(directory, audioAt48Kilohertz().sampleDurations(4, 24_000));
    var ffprobe = twoTrackFfprobe(audioStreamsOfSecondTrack(1_024));

    var report = ffprobe.executor().probe(source, keyframeRequest());

    assertThat(report.getResult().getMedia().getStreamMeasurements().getStreamsCount())
        .isEqualTo(1_025);
    assertThat(report.getStreamMeasurementIntervalsList()).hasSize(1_025);
  }

  @Test
  @DisplayName(
      "Should report the measurement when its streams hold 8,389,632 keyframe intervals in all")
  void shouldReportTheMeasurementWhenItsStreamsHold8389632KeyframeIntervalsInAll(
      @TempDir Path directory) throws Exception {
    // 8,193 keyframe intervals in each of 1,024 streams.
    var source =
        Files.write(
            directory.resolve("source.mp4"),
            SyntheticMp4.builder()
                .mediaTimescale(1_000)
                .sampleDurations(8_193, 1)
                .secondTrack(audioAt48Kilohertz().sampleDurations(4, 24_000).build())
                .build()
                .bytes());
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(streamsBesideVideoTrack(audioStreamsOfSecondTrack(1_023)))
            .packet("8.192000%+#1", "{\"packets\":[{\"pts\":8192,\"dts\":8192,\"flags\":\"K__\"}]}")
            .build();

    var report = ffprobe.executor().probe(source, keyframeRequest());

    assertThat(report.getResult().getMedia().getStreamMeasurements().getStreamsCount())
        .isEqualTo(1_024);
    assertThat(
            report.getStreamMeasurementIntervalsList().stream()
                .mapToLong(StreamMeasurementIntervals::getKeyframeIntervalBytesCount)
                .sum())
        .isEqualTo(8_389_632L);
  }

  @Test
  @DisplayName(
      "Should report every keyframe position when an MP4 without a sync-sample table holds"
          + " 1,048,577 samples")
  void shouldReportEveryKeyframePositionWhenMp4WithoutSyncSampleTableHolds1048577Samples(
      @TempDir Path directory) throws Exception {
    // No stss: every sample is a sync sample, as in an intra-only track.
    var source =
        Files.write(
            directory.resolve("source.mp4"),
            SyntheticMp4.builder()
                .mediaTimescale(1_000)
                .sampleDurations(1_048_577, 1)
                .build()
                .bytes());
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(streamsBesideVideoTrack(""))
            .packet(
                "1048.576000%+#1",
                "{\"packets\":[{\"pts\":1048576,\"dts\":1048576,\"flags\":\"K__\"}]}")
            .build();

    var report = ffprobe.executor().probe(source, keyframeRequest());

    assertThat(report.getResult().getMedia().getKeyframes().getPositions().getKeyframeCount())
        .isEqualTo(1_048_577);
    assertThat(report.getKeyframePresentationTimeDeltasCount()).isEqualTo(1_048_577);
    assertThat(report.getKeyframeDecodeTimeDeltasCount()).isEqualTo(1_048_577);
  }

  // FFmpeg walks the stss in order, as the keyframe reader does, so a sync sample that the stss
  // lists after a later one is no keyframe, and a copy drops the samples before the keyframe.
  @Test
  @DisplayName(
      "Should report no measurement when the stss lists a sync sample after a later sync sample")
  void shouldReportNoMeasurementWhenStssListsSyncSampleAfterLaterSyncSample(@TempDir Path directory)
      throws Exception {
    var source =
        Files.write(
            directory.resolve("source.mp4"),
            SyntheticMp4.builder()
                .mediaTimescale(1_000)
                .sampleDurations(6, 100)
                .syncSamples(List.of(3L, 1L))
                .build()
                .bytes());
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(streamsBesideVideoTrack(""))
            .packet("0.200000%+#1", "{\"packets\":[{\"pts\":200,\"dts\":200,\"flags\":\"K__\"}]}")
            .build();

    var report = ffprobe.executor().probe(source, keyframeRequest());

    assertThat(report.getResult().getMedia().getKeyframes().getPositions().getKeyframeCount())
        .isEqualTo(1);
    assertThat(report.getResult().getMedia().hasStreamMeasurements()).isFalse();
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  @Test
  @DisplayName("Should report no measurement when ffprobe names no track for an audio stream")
  void shouldReportNoMeasurementWhenFfprobeNamesNoTrackForAudioStream(@TempDir Path directory)
      throws Exception {
    var ffprobe = twoTrackFfprobe("{\"index\":1,\"codec_type\":\"audio\"}");

    var report = ffprobe.executor().probe(twoTrackSource(directory), keyframeRequest());

    assertThat(report.getResult().getMedia().getKeyframes().hasPositions()).isTrue();
    assertThat(report.getResult().getMedia().hasStreamMeasurements()).isFalse();
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  /** An MP4 whose video track 1 has keyframes at 0, 0.5, 1 and 1.5 s, beside video track 2. */
  private static Path twoTrackSource(Path directory) throws IOException {
    return sourceBeside(
        directory, SyntheticMp4.builder().mediaTimescale(1_000).sampleDurations(4, 500));
  }

  /** An MP4 whose video track 1 has keyframes at 0, 0.5, 1 and 1.5 s, beside this track 2. */
  private static Path sourceBeside(Path directory, SyntheticMp4.SyntheticMp4Builder secondTrack)
      throws IOException {
    return Files.write(
        directory.resolve("source.mp4"),
        SyntheticMp4.builder()
            .mediaTimescale(1_000)
            .sampleDurations(4, 500)
            .secondTrack(secondTrack.build())
            .build()
            .bytes());
  }

  private static SyntheticMp4.SyntheticMp4Builder audioAt48Kilohertz() {
    return SyntheticMp4.builder().handler("soun").mediaTimescale(48_000);
  }

  private static ScriptedFfprobe eac3Ffprobe() {
    return twoTrackFfprobe(
        """
        {"index":1,"codec_type":"audio","codec_name":"eac3","sample_rate":"48000","id":"0x2"}
        """);
  }

  /** This many audio streams after the video stream, each of which names track 2. */
  private static String audioStreamsOfSecondTrack(int count) {
    return IntStream.rangeClosed(1, count)
        .mapToObj("{\"index\":%d,\"codec_type\":\"audio\",\"id\":\"0x2\"}"::formatted)
        .collect(Collectors.joining(","));
  }

  private static ScriptedFfprobe twoTrackFfprobe(String otherStreams) {
    return ScriptedFfprobe.builder()
        .streams(streamsBesideVideoTrack(otherStreams))
        .packet("1.500000%+#1", "{\"packets\":[{\"pts\":1500,\"dts\":1500,\"flags\":\"K__\"}]}")
        .build();
  }

  /** The ffprobe output of an MP4 whose stream 0 is video track 1, followed by these streams. */
  private static String streamsBesideVideoTrack(String otherStreams) {
    var streams =
        otherStreams.isBlank()
            ? "{\"index\":0,\"codec_type\":\"video\",\"id\":\"0x1\"}"
            : "{\"index\":0,\"codec_type\":\"video\",\"id\":\"0x1\"}," + otherStreams;
    return """
    {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","start_time":"0.000000"},
     "streams":[%s]}
    """
        .formatted(streams);
  }

  @ParameterizedTest
  @CsvSource({"mp4-bframes-editlist.mp4, MP4", "mkv-libavformat.mkv, MATROSKA"})
  @DisplayName("Should end as cancelled when the attempt is cancelled before the index read")
  void shouldEndAsCancelledWhenAttemptIsCancelledBeforeIndexRead(String fixture, String container) {
    var streams = "MP4".equals(container) ? MP4_STREAMS : MATROSKA_STREAMS;
    var ffprobe = ScriptedFfprobe.builder().streams(streams).cancelAfterStreams(true).build();

    try {
      var executor = ffprobe.executor();
      var source = fixture(fixture);
      var request = keyframeRequest();

      assertThatThrownBy(() -> executor.probe(source, request))
          .isInstanceOf(CancellationException.class);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName(
      "Should require a packet scan when the decode durations declare more samples than the track"
          + " has")
  void shouldRequirePacketScanWhenDecodeDurationsDeclareMoreSamplesThanTrackHas(
      @TempDir Path directory) throws Exception {
    var source =
        Files.write(
            directory.resolve("source.mp4"),
            SyntheticMp4.builder()
                .mediaTimescale(1_000)
                .sampleDurations(-1, 1)
                .sampleSizes(2, 100)
                .syncSamples(List.of(1L))
                .build()
                .bytes());
    var ffprobe = ScriptedFfprobe.builder().streams(streamsOf(MP4_FORMAT)).build();

    var report = ffprobe.executor().probe(source, keyframeRequest());

    assertThat(report.getResult().getMedia().getKeyframes())
        .isEqualTo(
            ProbeKeyframes.newBuilder()
                .setPacketScanRequired(
                    KeyframePacketScanReason.KEYFRAME_PACKET_SCAN_REASON_INCOMPLETE_CONTAINER_INDEX)
                .build());
  }

  @ParameterizedTest(name = "exit code {1}: {0}")
  @CsvSource(
      delimiter = '|',
      value = {
        "{\"packets\":[{\"pts\":35840,\"dts\":34816,\"flags\":\"K__\"}]} | 1",
        "{\"packets\":[{\"pts\":35328,\"dts\":34816,\"flags\":\"K__\"}]} | 0",
        "{\"packets\":[{\"pts\":35840,\"dts\":34816,\"flags\":\"___\"}]} | 0"
      })
  @DisplayName(
      "Should require a packet scan when the read at the last indexed keyframe finds no such"
          + " keyframe")
  void shouldRequirePacketScanWhenReadAtLastIndexedKeyframeFindsNoSuchKeyframe(
      String packets, int exitCode) {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MP4_STREAMS)
            .packet("2.916667%+#1", packets)
            .packetReadExitCode(exitCode)
            .build();

    var report = ffprobe.executor().probe(fixture("mp4-bframes-editlist.mp4"), keyframeRequest());

    assertThat(report.getResult().getMedia().getKeyframes())
        .isEqualTo(
            ProbeKeyframes.newBuilder()
                .setPacketScanRequired(
                    KeyframePacketScanReason
                        .KEYFRAME_PACKET_SCAN_REASON_UNREADABLE_LAST_INDEXED_KEYFRAME)
                .build());
    assertThat(report.getKeyframePresentationTimeDeltasList()).isEmpty();
  }

  @Test
  @DisplayName("Should keep the index times when ffprobe reports no container start time")
  void shouldKeepIndexTimesWhenFfprobeReportsNoContainerStartTime() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MP4_STREAMS.replace("\"start_time\":\"0.000000\",", ""))
            .packet("2.916667%+#1", MP4_LAST_KEYFRAME)
            .build();
    var request = keyframeRequest();

    var report = ffprobe.executor().probe(fixture("mp4-bframes-editlist.mp4"), request);

    assertThat(report.getKeyframePresentationTimeDeltasList())
        .containsExactly(0L, 8_704L, 16_896L, 10_240L);
    assertThat(report.getKeyframeDecodeTimeDeltasList())
        .containsExactly(-1_024L, 8_704L, 16_896L, 10_240L);
  }

  @Test
  @DisplayName(
      "Should report the first video stream that is not a picture when audio and a picture precede"
          + " it")
  void shouldReportFirstVideoStreamThatIsNotPictureWhenAudioAndPicturePrecedeIt() {
    var source = fixture("mp4-bframes-editlist.mp4");
    var interval = "2.916667%+#1";
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","start_time":"0.000000"},
                 "streams":[
                  {"index":0,"codec_type":"audio","codec_name":"aac","id":"0x2",
                   "disposition":{"attached_pic":0}},
                  {"index":1,"codec_type":"video","codec_name":"mjpeg","id":"0x3",
                   "disposition":{"attached_pic":1}},
                  {"index":2,"codec_type":"video","codec_name":"h264","id":"0x1",
                   "disposition":{"attached_pic":0}}]}
                """)
            .packet(interval, MP4_LAST_KEYFRAME)
            .build();

    var report = ffprobe.executor().probe(source, keyframeRequest());

    assertThat(ffprobe.intervalReads())
        .anySatisfy(
            read ->
                assertThat(read)
                    .containsSequence("-select_streams", "2")
                    .containsSequence("-read_intervals", interval)
                    .containsSequence("-show_entries", "packet=pts,dts,flags")
                    .endsWith(source.toString()));
    assertThat(report.getResult().getMedia().getKeyframes().getPositions())
        .extracting(KeyframePositions::getStreamIndex, KeyframePositions::getKeyframeCount)
        .containsExactly(2, 4);
  }

  @Test
  @DisplayName("Should report no video stream when a keyframe probe finds only audio")
  void shouldReportNoVideoStreamWhenKeyframeProbeFindsOnlyAudio() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","start_time":"0.000000"},
                 "streams":[{"index":0,"codec_type":"audio","codec_name":"aac","id":"0x2"}]}
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mp4-bframes-editlist.mp4"), keyframeRequest());

    assertThat(report)
        .extracting(
            found -> found.getResult().getFailure(),
            ProbeAttemptReport::getKeyframePresentationTimeDeltasList)
        .containsExactly(ProbeFailure.PROBE_FAILURE_NO_VIDEO_STREAM, List.of());
  }

  @Test
  @DisplayName("Should report keyframe positions from a packet scan when the request asks for one")
  void shouldReportKeyframePositionsFromPacketScanWhenRequestAsksForOne() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MPEGTS_STREAMS)
            .packetScan(
                """
                #tb 0: 1/90000
                0,     126000,     133500,     3750,      100, 0x00000000
                0,     129750,     144750,     3750,      100, 0x00000000, F=0x0
                0,     189750,     197250,     3750,      100, 0x00000000
                0,     313500,     321000,     3750,      100, 0x00000000
                0,     388500,     396000,     3750,      100, 0x00000000
                """)
            .build();
    var request = packetScanRequest();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), request);

    assertThat(report.getResult().getMedia().getKeyframes())
        .isEqualTo(
            ProbeKeyframes.newBuilder()
                .setPositions(
                    KeyframePositions.newBuilder()
                        .setStreamIndex(0)
                        .setTimeBaseNumerator(1)
                        .setTimeBaseDenominator(90_000)
                        .setSource(KeyframePositionSource.KEYFRAME_POSITION_SOURCE_PACKET_SCAN)
                        .setKeyframeCount(4))
                .build());
    // The container starts at 1.460111 s, which is 131,410 ticks, at the first audio packet.
    assertThat(report.getKeyframePresentationTimeDeltasList())
        .containsExactly(2_090L, 63_750L, 123_750L, 75_000L);
    assertThat(report.getKeyframeDecodeTimeDeltasList())
        .containsExactly(-5_410L, 63_750L, 123_750L, 75_000L);
  }

  // ffprobe states no sample rate for the fixture's audio stream, so the scan copies the video
  // stream alone. The last packet presents at 396,000 ticks of 1/90000 s for 3,750 ticks, and the
  // container starts at 1.460111 s: 399,750 / 90,000 s - 1.460111 s = 2.981555667 s.
  @Test
  @DisplayName(
      "Should report where the chosen video stream ends on the keyframes' timeline when a packet"
          + " scan reads its packets")
  void shouldReportWhereTheChosenVideoStreamEndsOnTheKeyframesTimelineWhenAPacketScanReadsIt() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MPEGTS_STREAMS)
            .packetScan(
                """
                0,     126000,     133500,     3750,      100, 0x00000000
                0,     388500,     396000,     3750,      100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(scannedEnds(report)).containsExactly(entry(0, Duration.ofNanos(2_981_555_667L)));
    assertThat(ffprobe.packetScanArguments())
        .containsSubsequence("-copyts", "-map", "0:0", "-c", "copy", "-f", "framecrc")
        .containsOnlyOnce("-map");
  }

  // The source's streams 1 and 3 are audio and stream 2 is a subtitle, so FFmpeg's output streams
  // 1 and 2 are the source's streams 1 and 3. The video ends at 4 s. Each audio stream's last
  // packet ends 2 ms before the stream's reported end, in the stream's own time base: the first
  // audio stream's at 6.016 s and the second's at 5.015 s (ADR 0032, probe version 9).
  @Test
  @DisplayName(
      "Should report where the chosen video stream and each audio stream ends when a packet scan"
          + " reads a source with two audio streams")
  void shouldReportWhereTheChosenVideoStreamAndEachAudioStreamEndsWhenAScanReadsTwoAudioStreams() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(TWO_AUDIO_STREAMS)
            .packetScan(
                """
                #tb 0: 1/90000
                #tb 1: 1/48000
                #tb 2: 1/1000
                0,          0,          0,     3750,      100, 0x00000000
                1,          0,          0,     1024,      100, 0x00000000
                2,          0,          0,       23,      100, 0x00000000
                1,     287744,     287744,     1024,      100, 0x00000000
                0,     356250,     356250,     3750,      100, 0x00000000, F=0x0
                2,       4992,       4992,       23,      100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(scannedEnds(report))
        .containsExactly(
            entry(0, Duration.ofSeconds(4)),
            entry(1, Duration.ofMillis(6_018)),
            entry(3, Duration.ofMillis(5_017)));
    assertThat(ffprobe.packetScanArguments())
        .containsSubsequence("-map", "0:0", "-map", "0:1", "-map", "0:3", "-c", "copy");
    assertThat(report.getResult().getMedia().getKeyframes().getPositions().getKeyframeCount())
        .isEqualTo(1);
  }

  @Test
  @DisplayName("Should retain source audio presentation times when the packet scan copies audio")
  void shouldRetainSourceAudioPresentationTimesWhenThePacketScanCopiesAudio() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(TWO_AUDIO_STREAMS)
            .packetScan(
                """
                0, 0, 0, 3750, 100, 0x00000000
                1, 3072, 3072, 1024, 100, 0x00000000
                1, 4096, 4096, 1024, 100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(scannedEnds(report)).containsEntry(1, Duration.ofNanos(108_666_667));
    assertThat(ffprobe.packetScanArguments())
        .containsSubsequence("-bsf:a", "setts=dts=if(eq(PTS\\,NOPTS)\\,DTS\\,PTS)", "-i");
  }

  @ParameterizedTest
  @CsvSource({"1/1000, 112000000", "1/100, 1120000000", "3/1000, 336000000", "1/90000, 3222222"})
  @DisplayName(
      "Should cover two ticks and two milliseconds when a scanned audio end needs a rounding margin")
  void shouldCoverTwoTicksAndTwoMillisecondsWhenAScannedAudioEndNeedsARoundingMargin(
      String timeBase, long expectedNanos) {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"matroska,webm","start_time":"0"},
                 "streams":[
                  {"index":0,"codec_type":"video","codec_name":"h264","time_base":"1/1000"},
                  {"index":1,"codec_type":"audio","codec_name":"flac","sample_rate":"44100",
                   "time_base":"%s"}]}
                """
                    .formatted(timeBase))
            .packetScan(
                """
                0, 0, 0, 40, 100, 0x00000000
                1, 0, 0, 10, 100, 0x00000000
                1, 100, 100, 5, 100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mkv-pipe.mkv"), packetScanRequest());

    assertThat(scannedEnds(report)).containsEntry(1, Duration.ofNanos(expectedNanos));
  }

  @ParameterizedTest
  @CsvSource({"0, 0", "1024, 0", "0, 1024", "-1, 1024"})
  @DisplayName(
      "Should leave the audio end unknown when fewer than two packets state positive durations")
  void shouldLeaveTheAudioEndUnknownWhenFewerThanTwoPacketsStatePositiveDurations(
      int firstDuration, int lastDuration) {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(TWO_AUDIO_STREAMS)
            .packetScan(
                """
                0, 0, 0, 3750, 100, 0x00000000
                1, 0, 0, %d, 100, 0x00000000
                1, 1024, 1024, %d, 100, 0x00000000
                """
                    .formatted(firstDuration, lastDuration))
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(scannedEnds(report)).containsOnlyKeys(0);
  }

  // FFmpeg refuses to write an audio stream whose sample rate it does not know, which would fail
  // the whole scan. Without a time base, the scan could not place the stream's end.
  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      value = {
        "a sample rate of zero | \"sample_rate\":\"0\",\"time_base\":\"1/48000\"",
        "no sample rate | \"time_base\":\"1/48000\"",
        "no time base | \"sample_rate\":\"48000\""
      })
  @DisplayName("Should leave an audio stream out of the packet scan when FFmpeg cannot copy it")
  void shouldLeaveAnAudioStreamOutOfThePacketScanWhenFfmpegCannotCopyIt(
      String description, String audioFields) {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"mpegts","start_time":"0.000000"},
                 "streams":[
                  {"index":0,"codec_type":"video","codec_name":"h264","time_base":"1/90000",
                   "has_b_frames":2},
                  {"index":1,"codec_type":"audio","codec_name":"aac",%s}]}
                """
                    .formatted(audioFields))
            .packetScan("0, 0, 0, 3750, 100, 0x00000000\n")
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(scannedEnds(report)).containsOnlyKeys(0);
    assertThat(ffprobe.packetScanArguments()).containsOnlyOnce("-map");
  }

  // The scan maps the streams that ffprobe described. With its smaller default limits, FFmpeg can
  // stop reading before the first packet of a late stream, and then not know that stream's
  // parameters.
  @Test
  @DisplayName(
      "Should open the source with the read limits of ffprobe when a packet scan reads an MPEG-TS"
          + " source")
  void shouldOpenTheSourceWithTheReadLimitsOfFfprobeWhenAPacketScanReadsAnMpegTsSource() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(TWO_AUDIO_STREAMS)
            .packetScan("0, 0, 0, 3750, 100, 0x00000000\n")
            .build();

    ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(readLimits(inputOptions(ffprobe.packetScanArguments())))
        .containsOnlyKeys(READ_LIMIT_OPTIONS)
        .isEqualTo(readLimits(ffprobe.streamProbeArguments()));
  }

  // FFmpeg, unlike ffprobe, refuses an option that the source's demuxer does not have, and
  // -scan_all_pmts is an option of the MPEG-TS demuxer alone.
  @Test
  @DisplayName(
      "Should open the source with the read limits of ffprobe less the MPEG-TS option when a packet"
          + " scan reads a Matroska source")
  void shouldOpenTheSourceWithTheReadLimitsOfFfprobeLessTheMpegTsOptionWhenAScanReadsMatroska() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MATROSKA_STREAMS)
            .packetScan("0, 0, 0, 42, 100, 0x00000000\n")
            .build();

    ffprobe.executor().probe(fixture("mkv-pipe.mkv"), packetScanRequest());

    var probeLimits = readLimits(ffprobe.streamProbeArguments());
    assertThat(probeLimits).containsOnlyKeys(READ_LIMIT_OPTIONS);
    probeLimits.remove(MPEG_TS_OPTION);
    assertThat(readLimits(inputOptions(ffprobe.packetScanArguments()))).isEqualTo(probeLimits);
  }

  // The packets come in decode order. The second packet presents last, at 144,750 ticks for 3,750
  // ticks, and the two B-frames after it present earlier: 148,500 / 90,000 s - 1.460111 s.
  @Test
  @DisplayName(
      "Should end the scanned stream at the packet that presents last when later packets present"
          + " before it")
  void shouldEndTheScannedStreamAtThePacketThatPresentsLastWhenLaterPacketsPresentBeforeIt() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MPEGTS_STREAMS)
            .packetScan(
                """
                0,     126000,     133500,     3750,      100, 0x00000000
                0,     129750,     144750,     3750,      100, 0x00000000, F=0x0
                0,     133500,     137250,     3750,      100, 0x00000000, F=0x0
                0,     137250,     141000,     3750,      100, 0x00000000, F=0x0
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(scannedEnds(report)).containsExactly(entry(0, Duration.ofNanos(189_889_000)));
  }

  // The pinned FFmpeg printed these four lines for the tail of an H.264 MPEG-TS stream with
  // B-frames, after the PES header of the packet that presents last lost its presentation time.
  // FFmpeg fills the packet's decode time, 478,500 ticks, from the packets before it and prints no
  // presentation time, and the fMP4 muxer writes the packet at its decode time. The stream then
  // ends where the packet before it ends, at 489,750 ticks, in the scan and in a copy:
  // 489,750 / 90,000 s - 1.460111 s.
  @Test
  @DisplayName(
      "Should count a packet at its decode time when it has no presentation time in a stream that"
          + " reorders frames")
  void shouldCountAPacketAtItsDecodeTimeWhenItHasNoPresentationTimeInAStreamThatReordersFrames() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MPEGTS_STREAMS)
            .packetScan(
                """
                0,     126000,     133500,     3750,      100, 0x00000000
                0,     471000,     486000,     3750,      100, 0x00000000, F=0x0
                0,     474750,     478500,     3750,      100, 0x00000000, F=0x0
                0,     478500, -9223372036854775808,     3750,      100, 0x00000000, F=0x0
                0,     482250,     482250,     3750,      100, 0x00000000, F=0x0
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(scannedEnds(report)).containsExactly(entry(0, Duration.ofNanos(3_981_555_667L)));
    assertThat(report.getResult().getMedia().getKeyframes().getPositions().getKeyframeCount())
        .isEqualTo(1);
  }

  // The time base is 1/24 and the container starts at zero. The last packet decodes at 18 ticks for
  // one tick and has no presentation time, so the stream ends at 19 / 24 s.
  @Test
  @DisplayName(
      "Should end the scanned stream by its last packet's decode time when that packet has no"
          + " presentation time")
  void shouldEndTheScannedStreamByItsLastPacketsDecodeTimeWhenThatPacketHasNoPresentationTime() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(AVI_STREAMS_WITHOUT_REORDERING)
            .packetScan(
                """
                0, 0, 0, 1, 100, 0x00000000
                0, 18, -9223372036854775808, 1, 100, 0x00000000, F=0x0
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("avi.avi"), packetScanRequest());

    assertThat(scannedEnds(report)).containsExactly(entry(0, Duration.ofNanos(791_666_667)));
  }

  // The end of a packet without a positive duration is unknown, and the scan never guesses one.
  // FFmpeg's Matroska demuxer prints 0 for a block without a duration.
  @ParameterizedTest
  @CsvSource({"0", "-42"})
  @DisplayName(
      "Should report the keyframe positions without the stream's end when the packet that presents"
          + " last has no positive duration")
  void
      shouldReportKeyframePositionsWithoutStreamsEndWhenPacketThatPresentsLastHasNoPositiveDuration(
          long duration) {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MATROSKA_STREAMS)
            .packetScan(
                """
                0, 0, 0, 42, 100, 0x00000000
                0, 2917, 2917, %d, 100, 0x00000000
                """
                    .formatted(duration))
            .build();

    var report = ffprobe.executor().probe(fixture("mkv-pipe.mkv"), packetScanRequest());

    assertThat(scannedEnds(report)).isEmpty();
    assertThat(report.getResult().getMedia().getKeyframes().getPositions().getKeyframeCount())
        .isEqualTo(2);
  }

  // An earlier packet without a duration hides nothing: the packet that presents last ends the
  // stream, at 2,959 ticks of 1/1000 s, 23 ms after the container's start.
  @Test
  @DisplayName(
      "Should end the scanned stream at the packet that presents last when an earlier packet has no"
          + " duration")
  void shouldEndTheScannedStreamAtThePacketThatPresentsLastWhenAnEarlierPacketHasNoDuration() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MATROSKA_STREAMS)
            .packetScan(
                """
                0, 0, 0, 0, 100, 0x00000000
                0, 2917, 2917, 42, 100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mkv-pipe.mkv"), packetScanRequest());

    assertThat(scannedEnds(report)).containsExactly(entry(0, Duration.ofMillis(2_982)));
  }

  // A packet with neither time has no place on the timeline. An end beyond the long range, or
  // beyond the 315,576,000,000 s that the contract's duration holds, cannot be reported.
  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      value = {
        "a packet with neither a presentation time nor a decode time"
            + " | 0, -9223372036854775808, -9223372036854775808, 3750, 100, 0x00000000, F=0x0",
        "a packet whose end exceeds the long range"
            + " | 0, 129750, 9223372036854775806, 3750, 100, 0x00000000, F=0x0",
        "a packet whose end exceeds the contract's duration range"
            + " | 0, 129750, 9223372036854772057, 3750, 100, 0x00000000, F=0x0"
      })
  @DisplayName(
      "Should report the keyframe positions without the stream's end when the end of a scanned"
          + " packet is unknown")
  void shouldReportTheKeyframePositionsWithoutTheStreamsEndWhenTheEndOfAScannedPacketIsUnknown(
      String description, String packetWithoutAnEnd) {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MPEGTS_STREAMS)
            .packetScan(
                "0, 126000, 133500, 3750, 100, 0x00000000\n"
                    + packetWithoutAnEnd
                    + "\n0, 189750, 197250, 3750, 100, 0x00000000\n")
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(scannedEnds(report)).isEmpty();
    assertThat(report.getResult().getMedia().getKeyframes().getPositions().getKeyframeCount())
        .isEqualTo(2);
  }

  // The video's unknown end leaves the audio stream's end in place: each stream ends on its own.
  @Test
  @DisplayName("Should report the audio stream's end when only the video stream's end is unknown")
  void shouldReportTheAudioStreamsEndWhenOnlyTheVideoStreamsEndIsUnknown() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(TWO_AUDIO_STREAMS)
            .packetScan(
                """
                0,          0,          0,        0,      100, 0x00000000
                1,          0,          0,     1024,      100, 0x00000000
                1,     287744,     287744,     1024,      100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(scannedEnds(report)).containsExactly(entry(1, Duration.ofMillis(6_018)));
  }

  // The FLAC encoder writes 4,608 samples a frame at 44.1 kHz, and Matroska states each frame's
  // duration in whole milliseconds: 104 ms. The source holds 180,810 samples, so the last frame
  // holds 1,098 samples, 24.9 ms, and states 24 ms. Its samples end at 4.100 s, after the 4.099 s
  // that the packet states. Counted at the stream's longest packet duration, 104 ms, plus 2 ms, the
  // last packet starts at 4.075 s and the stream ends at 4.181 s (ADR 0032, probe version 9).
  @Test
  @DisplayName(
      "Should count an audio stream's last packet at the stream's longest packet duration plus"
          + " 2 ms when that packet states less time than the others")
  void shouldCountAnAudioStreamsLastPacketAtItsLongestPacketDurationWhenThatPacketStatesLess() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MATROSKA_FLAC_STREAMS)
            .packetScan(
                """
                0,    0,    0,  42, 100, 0x00000000
                1,    0,    0, 104, 100, 0x00000000
                1, 3971, 3971, 104, 100, 0x00000000
                0, 3958, 3958,  42, 100, 0x00000000, F=0x0
                1, 4075, 4075,  24, 100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mkv-pipe.mkv"), packetScanRequest());

    assertThat(scannedEnds(report))
        .containsExactly(entry(0, Duration.ofSeconds(4)), entry(1, Duration.ofMillis(4_181)));
  }

  // FFmpeg's Matroska demuxer prints 0 for a block without a duration. The audio stream's last
  // packet still counts at the stream's longest packet duration: 287,744 + 1,024 ticks of
  // 1/48000 s is 6.016 s, and 2 ms more is 6.018 s. The video's own rule leaves no end for a packet
  // that presents last without a duration.
  @Test
  @DisplayName(
      "Should count an audio stream's last packet at the stream's longest packet duration when"
          + " that packet states no duration")
  void shouldCountAnAudioStreamsLastPacketAtTheStreamsLongestPacketDurationWhenItStatesNone() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(TWO_AUDIO_STREAMS)
            .packetScan(
                """
                0,          0,          0,     3750,      100, 0x00000000
                1,          0,          0,     1024,      100, 0x00000000
                1,       1024,       1024,     1024,      100, 0x00000000
                1,     287744,     287744,        0,      100, 0x00000000
                0,       3750,       3750,        0,      100, 0x00000000, F=0x0
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(scannedEnds(report)).containsExactly(entry(1, Duration.ofMillis(6_018)));
  }

  // Without a positive duration on any packet, the scan cannot count the last packet's samples.
  @Test
  @DisplayName(
      "Should report no end for an audio stream when none of the stream's packets states a"
          + " duration")
  void shouldReportNoEndForAnAudioStreamWhenNoneOfTheStreamsPacketsStatesADuration() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(TWO_AUDIO_STREAMS)
            .packetScan(
                """
                0,          0,          0,     3750,      100, 0x00000000
                1,          0,          0,        0,      100, 0x00000000
                1,       1024,       1024,      -42,      100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(scannedEnds(report)).containsOnlyKeys(0);
  }

  // The container starts at 10 s and the stream's only packet ends at 3,750 ticks of 1/90000 s,
  // before that start. The contract carries a positive end only.
  @Test
  @DisplayName(
      "Should report the keyframe positions without the stream's end when the stream ends before"
          + " the container's start")
  void shouldReportKeyframePositionsWithoutStreamsEndWhenStreamEndsBeforeTheContainersStart() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"mpegts","start_time":"10.000000"},
                 "streams":[{"index":0,"codec_type":"video","codec_name":"h264",
                             "time_base":"1/90000","has_b_frames":2}]}
                """)
            .packetScan("0, 0, 0, 3750, 100, 0x00000000\n")
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(scannedEnds(report)).isEmpty();
    assertThat(report.getResult().getMedia().getKeyframes().getPositions().getKeyframeCount())
        .isEqualTo(1);
  }

  @Test
  @DisplayName("Should fail the packet scan when FFmpeg prints a packet of a stream it did not map")
  void shouldFailThePacketScanWhenFfmpegPrintsAPacketOfAStreamItDidNotMap() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MPEGTS_STREAMS)
            .packetScan(
                """
                0, 126000, 133500, 3750, 100, 0x00000000
                1, 126000, 133500, 3750, 100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report.getResult().getFailure())
        .isEqualTo(ProbeFailure.PROBE_FAILURE_EXECUTION_FAILED);
  }

  @Test
  @DisplayName(
      "Should take each keyframe's presentation time from its decode time when the scanned stream"
          + " does not reorder frames")
  void shouldTakeEachKeyframePresentationTimeFromDecodeTimeWhenScannedStreamDoesNotReorderFrames() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"avi","start_time":"0.000000"},
                 "streams":[{"index":0,"codec_type":"video","codec_name":"h264",
                             "time_base":"1/24","has_b_frames":0}]}
                """)
            .packetScan(
                """
                0, 0, -9223372036854775808, 1, 100, 0x00000000
                0, 1, -9223372036854775808, 1, 100, 0x00000000, F=0x0
                0, 18, -9223372036854775808, 1, 100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("avi.avi"), packetScanRequest());

    assertThat(report.getKeyframePresentationTimeDeltasList()).containsExactly(0L, 18L);
    assertThat(report.getKeyframeDecodeTimeDeltasList()).containsExactly(0L, 18L);
  }

  @Test
  @DisplayName(
      "Should report each Matroska keyframe's decode time as its presentation time when a packet"
          + " scan reads a Matroska source")
  void shouldReportEachMatroskaKeyframeDecodeTimeAsPresentationTimeWhenPacketScanReadsMatroska() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MATROSKA_STREAMS)
            .packetScan(
                """
                0, -9223372036854775808, 0, 42, 100, 0x00000000
                0, 625, 708, 42, 100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mkv-pipe.mkv"), packetScanRequest());

    assertThat(report.getKeyframePresentationTimeDeltasList()).containsExactly(23L, 708L);
    assertThat(report.getKeyframeDecodeTimeDeltasList()).containsExactly(23L, 708L);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {
        "0, 189750, -9223372036854775808, 3750, 100, 0x00000000",
        "0, -9223372036854775808, 197250, 3750, 100, 0x00000000"
      })
  @DisplayName(
      "Should report the keyframes unavailable when a keyframe packet has no presentation or decode"
          + " time")
  void shouldReportKeyframesUnavailableWhenKeyframePacketHasNoPresentationOrDecodeTime(
      String keyframePacket) {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MPEGTS_STREAMS)
            .packetScan(
                """
                0, 126000, 133500, 3750, 100, 0x00000000
                0, 129750, -9223372036854775808, 3750, 100, 0x00000000, F=0x0
                %s
                0, 313500, 321000, 3750, 100, 0x00000000
                """
                    .formatted(keyframePacket))
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report.getResult().getMedia().getKeyframes())
        .isEqualTo(
            ProbeKeyframes.newBuilder()
                .setUnavailable(
                    KeyframesUnavailable.newBuilder()
                        .setReason(
                            KeyframesUnavailableReason
                                .KEYFRAMES_UNAVAILABLE_REASON_KEYFRAME_WITHOUT_TIMESTAMP))
                .build());
    assertThat(report.getKeyframePresentationTimeDeltasList()).isEmpty();
  }

  @Test
  @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName(
      "Should stop FFmpeg and report the keyframes unavailable when the packet scan finds a"
          + " keyframe without a time")
  void shouldStopFfmpegAndReportKeyframesUnavailableWhenPacketScanFindsKeyframeWithoutTime() {
    var ffmpeg =
        new EndlessPacketScan(
            "0, 126000, -9223372036854775808, 3750, 100, 0x00000000\n",
            "0, 129750, 144750, 3750, 100, 0x00000000, F=0x0\n");
    var executor =
        new FfprobeExecutor(
            new ObjectMapper(),
            command ->
                command.tool() == ProbeCommand.ProbeTool.FFMPEG
                    ? ffmpeg
                    : new CompletedProcess(MPEGTS_STREAMS, 0, false));

    var report = executor.probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report.getResult().getMedia().getKeyframes().getUnavailable().getReason())
        .isEqualTo(
            KeyframesUnavailableReason.KEYFRAMES_UNAVAILABLE_REASON_KEYFRAME_WITHOUT_TIMESTAMP);
    assertThat(ffmpeg.isAlive()).isFalse();
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {
        "0, 4004, 4004, 1001, 100, 0x00000002",
        "0, 4004, 6006, 1001, 100, 0x00000002",
        "0, 6006, 4004, 1001, 100, 0x00000002",
        "0, 2002, 6006, 1001, 100, 0x00000002",
        "0, 6006, 2002, 1001, 100, 0x00000002"
      })
  @DisplayName(
      "Should report invalid media when a scanned keyframe's times do not both come after the"
          + " previous keyframe's")
  void shouldReportInvalidMediaWhenScannedKeyframeTimesDoNotBothComeAfterPreviousKeyframe(
      String keyframePacket) {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MPEGTS_STREAMS)
            .packetScan(
                """
                0, 0, 0, 1001, 100, 0x00000000
                0, 1001, 1001, 1001, 100, 0x00000000, F=0x0
                0, 2002, 2002, 1001, 100, 0x00000000
                0, 4004, 4004, 1001, 100, 0x00000001
                %s
                0, 8008, 8008, 1001, 100, 0x00000000
                """
                    .formatted(keyframePacket))
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report)
        .isEqualTo(
            ProbeReports.resultOnly(
                ProbeAttemptResult.newBuilder()
                    .setProbeAttemptId(report.getResult().getProbeAttemptId())
                    .setProbeVersion(FfprobeExecutor.PROBE_VERSION)
                    .setFailure(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA)
                    .build()));
  }

  @Test
  @DisplayName(
      "Should report invalid media when a Matroska keyframe repeats the previous keyframe's"
          + " presentation time")
  void shouldReportInvalidMediaWhenMatroskaKeyframeRepeatsPreviousKeyframePresentationTime() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MATROSKA_STREAMS)
            .packetScan(
                """
                0, 0, 0, 42, 100, 0x00000000
                0, 12012, 12012, 42, 119090, 0x00000001
                0, 12013, 12012, 42, 119090, 0x00000002
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mkv-pipe.mkv"), packetScanRequest());

    assertThat(report.getResult().getFailure()).isEqualTo(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA);
    assertThat(report.getKeyframePresentationTimeDeltasList()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should report keyframe positions when Matroska keyframes repeat a decode time and their"
          + " presentation times increase")
  void
      shouldReportKeyframePositionsWhenMatroskaKeyframesRepeatDecodeTimeAndPresentationIncreases() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MATROSKA_STREAMS)
            .packetScan(
                """
                0, 0, 0, 42, 100, 0x00000000
                0, 0, 625, 42, 100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mkv-pipe.mkv"), packetScanRequest());

    assertThat(report.getKeyframePresentationTimeDeltasList()).containsExactly(23L, 625L);
    assertThat(report.getKeyframeDecodeTimeDeltasList()).containsExactly(23L, 625L);
  }

  @Test
  @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName(
      "Should stop FFmpeg and report invalid media when the packet scan finds a keyframe at the"
          + " previous keyframe's times")
  void shouldStopFfmpegAndReportInvalidMediaWhenPacketScanFindsKeyframeAtPreviousKeyframeTimes() {
    var ffmpeg =
        new EndlessPacketScan(
            "0, 0, 0, 1001, 100, 0x00000000\n", "0, 2002, 2002, 1001, 100, 0x00000000\n");
    var executor =
        new FfprobeExecutor(
            new ObjectMapper(),
            command ->
                command.tool() == ProbeCommand.ProbeTool.FFMPEG
                    ? ffmpeg
                    : new CompletedProcess(MPEGTS_STREAMS, 0, false));

    var report = executor.probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report.getResult().getFailure()).isEqualTo(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA);
    assertThat(ffmpeg.isAlive()).isFalse();
  }

  @Test
  @DisplayName("Should report an execution failure when the packet scan exits with an error")
  void shouldReportExecutionFailureWhenPacketScanExitsWithError() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MPEGTS_STREAMS)
            .packetScan("0, 126000, 133500, 3750, 100, 0x00000000\n")
            .packetScanExitCode(1)
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report)
        .isEqualTo(
            ProbeReports.resultOnly(
                ProbeAttemptResult.newBuilder()
                    .setProbeAttemptId(report.getResult().getProbeAttemptId())
                    .setProbeVersion(FfprobeExecutor.PROBE_VERSION)
                    .setFailure(ProbeFailure.PROBE_FAILURE_EXECUTION_FAILED)
                    .build()));
  }

  @Test
  @DisplayName(
      "Should report an execution failure when FFmpeg reports a demuxing error after the keyframes"
          + " it printed")
  void shouldReportExecutionFailureWhenFfmpegReportsDemuxingErrorAfterKeyframesItPrinted() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MPEGTS_STREAMS)
            .packetScan(
                """
                0, 126000, 133500, 3750, 100, 0x00000000
                0, 189750, 197250, 3750, 100, 0x00000000
                """)
            .packetScanDiagnostics(
                "[in#0/mpegts @ 0x1] Error during demuxing: Input/output error\n")
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report)
        .isEqualTo(
            ProbeReports.resultOnly(
                ProbeAttemptResult.newBuilder()
                    .setProbeAttemptId(report.getResult().getProbeAttemptId())
                    .setProbeVersion(FfprobeExecutor.PROBE_VERSION)
                    .setFailure(ProbeFailure.PROBE_FAILURE_EXECUTION_FAILED)
                    .build()));
  }

  @Test
  @DisplayName(
      "Should report keyframe positions when FFmpeg reports a diagnostic other than a demuxing"
          + " error")
  void shouldReportKeyframePositionsWhenFfmpegReportsDiagnosticOtherThanDemuxingError() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(MPEGTS_STREAMS)
            .packetScan("0, 126000, 133500, 3750, 100, 0x00000000\n")
            .packetScanDiagnostics("[h264 @ 0x1] non-existing PPS 0 referenced\n")
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report.getResult().getMedia().getKeyframes().getPositions().getKeyframeCount())
        .isEqualTo(1);
  }

  @Test
  @DisplayName("Should report an execution failure when FFmpeg prints an unreadable packet line")
  void shouldReportExecutionFailureWhenFfmpegPrintsUnreadablePacketLine() {
    var ffprobe =
        ScriptedFfprobe.builder().streams(MPEGTS_STREAMS).packetScan("0, 126000, 133500\n").build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report.getResult().getFailure())
        .isEqualTo(ProbeFailure.PROBE_FAILURE_EXECUTION_FAILED);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "\"index\":0",
        "\"index\":0,\"time_base\":\"0:1\"",
        "\"index\":0,\"time_base\":\"1/x\""
      })
  @DisplayName(
      "Should report an execution failure when ffprobe gives the scanned stream no readable time"
          + " base")
  void shouldReportExecutionFailureWhenFfprobeGivesScannedStreamNoReadableTimeBase(
      String description) {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"mpegts","start_time":"0.000000"},
                 "streams":[{"codec_type":"video",%s}]}
                """
                    .formatted(description))
            .packetScan("0, 0, 0, 3750, 100, 0x00000000\n")
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report.getResult().getFailure())
        .isEqualTo(ProbeFailure.PROBE_FAILURE_EXECUTION_FAILED);
  }

  @Test
  @DisplayName(
      "Should take each keyframe's decode time from its presentation time when the scanned stream"
          + " does not reorder frames")
  void shouldTakeEachKeyframeDecodeTimeFromPresentationTimeWhenScannedStreamDoesNotReorderFrames() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"mpegts","start_time":"0.000000"},
                 "streams":[{"index":0,"codec_type":"video","codec_name":"h264",
                             "time_base":"1/90000","has_b_frames":0}]}
                """)
            .packetScan(
                """
                0, -9223372036854775808, 0, 3750, 100, 0x00000000
                0, 3750, 3750, 3750, 100, 0x00000000, F=0x0
                0, -9223372036854775808, 67500, 3750, 100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report.getKeyframePresentationTimeDeltasList()).containsExactly(0L, 67_500L);
    assertThat(report.getKeyframeDecodeTimeDeltasList()).containsExactly(0L, 67_500L);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {"h264-sei-1.h264", "hevc-food.hevc", "h264-ref_10.avi", "avi-bframes.avi"})
  @DisplayName(
      "Should report the keyframes unavailable when the recorded packet scan of a stream that"
          + " reorders frames finds a keyframe whose demuxer gives it no presentation time")
  void
      shouldReportTheKeyframesUnavailableWhenTheRecordedPacketScanOfAStreamThatReordersFramesFindsAKeyframeWhoseDemuxerGivesItNoPresentationTime(
          String recording) {
    var report = recordedScan(recording).executor().probe(Path.of(recording), packetScanRequest());

    assertThat(report.getResult().getMedia().getKeyframes())
        .isEqualTo(
            ProbeKeyframes.newBuilder()
                .setUnavailable(
                    KeyframesUnavailable.newBuilder()
                        .setReason(
                            KeyframesUnavailableReason
                                .KEYFRAMES_UNAVAILABLE_REASON_KEYFRAME_WITHOUT_TIMESTAMP))
                .build());
    assertThat(report.getKeyframePresentationTimeDeltasList()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      value = {"hevc-pir.hevc | 0", "avi.avi | 0, 18, 33, 20"})
  @DisplayName(
      "Should report the scanned keyframe positions when the recorded packet scan gives each"
          + " keyframe both of its times")
  void shouldReportTheScannedKeyframePositionsWhenTheRecordedPacketScanGivesEachKeyframeBothTimes(
      String recording, String deltas) {
    // These streams do not reorder frames, and FFmpeg fills the time their demuxer leaves out, so
    // the probe's own rule for a missing time is left to the scripted scans.
    var expected = Arrays.stream(deltas.split(", ")).map(Long::valueOf).toList();

    var report = recordedScan(recording).executor().probe(Path.of(recording), packetScanRequest());

    assertThat(report.getResult().getMedia().getKeyframes().getPositions().getSource())
        .isEqualTo(KeyframePositionSource.KEYFRAME_POSITION_SOURCE_PACKET_SCAN);
    assertThat(report.getKeyframePresentationTimeDeltasList()).isEqualTo(expected);
    assertThat(report.getKeyframeDecodeTimeDeltasList()).isEqualTo(expected);
  }

  // The AVI file's video ends at 97 ticks of 1/24 s, as its duration_ts states. Every audio packet
  // lasts one tick of 32/1225 s. Its last packet ends at 155 ticks, so two ticks of margin put
  // the audio end at 157 ticks. The raw HEVC stream's last packet presents at 216,000 ticks of
  // 1/1200000 s for 24,000 ticks.
  @ParameterizedTest(name = "{0}")
  @MethodSource("recordedStreamEnds")
  @DisplayName(
      "Should end each scanned stream from its recorded packets when a packet scan reads a"
          + " recording")
  void shouldEndEachScannedStreamFromItsRecordedPacketsWhenAPacketScanReadsARecording(
      String recording, Map<Integer, Duration> expectedEnds) {
    var report = recordedScan(recording).executor().probe(Path.of(recording), packetScanRequest());

    assertThat(scannedEnds(report)).isEqualTo(expectedEnds);
  }

  private static Stream<Arguments> recordedStreamEnds() {
    return Stream.of(
        arguments(
            "avi.avi",
            Map.of(0, Duration.ofNanos(4_041_666_667L), 1, Duration.ofNanos(4_101_224_490L))),
        arguments("hevc-pir.hevc", Map.of(0, Duration.ofMillis(200))));
  }

  @Test
  @DisplayName(
      "Should report the keyframes unavailable when ffprobe does not say whether the scanned stream"
          + " reorders frames")
  void shouldReportKeyframesUnavailableWhenFfprobeDoesNotSayWhetherScannedStreamReordersFrames() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"avi","start_time":"0.000000"},
                 "streams":[{"index":0,"codec_type":"video","codec_name":"h264",
                             "time_base":"1/24"}]}
                """)
            .packetScan("0, 0, -9223372036854775808, 1, 100, 0x00000000\n")
            .build();

    var report = ffprobe.executor().probe(fixture("avi.avi"), packetScanRequest());

    assertThat(report.getResult().getMedia().getKeyframes().getUnavailable().getReason())
        .isEqualTo(
            KeyframesUnavailableReason.KEYFRAMES_UNAVAILABLE_REASON_KEYFRAME_WITHOUT_TIMESTAMP);
    assertThat(report.getKeyframePresentationTimeDeltasList()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should report the scanned keyframe times unchanged when ffprobe gives the source no start"
          + " time")
  void shouldReportScannedKeyframeTimesUnchangedWhenFfprobeGivesSourceNoStartTime() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"mpegts","start_time":"N/A"},
                 "streams":[{"index":0,"codec_type":"video","codec_name":"h264",
                             "time_base":"1/90000","has_b_frames":2}]}
                """)
            .packetScan(
                """
                0, 126000, 133500, 3750, 100, 0x00000000
                0, 189750, 197250, 3750, 100, 0x00000000
                """)
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report.getKeyframePresentationTimeDeltasList()).containsExactly(133_500L, 63_750L);
    assertThat(report.getKeyframeDecodeTimeDeltasList()).containsExactly(126_000L, 63_750L);
  }

  @Test
  @DisplayName("Should scan the first video stream when another stream comes before it")
  void shouldScanFirstVideoStreamWhenAnotherStreamComesBeforeIt() {
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"mpegts","start_time":"0.000000"},
                 "streams":[
                  {"index":0,"codec_type":"audio","codec_name":"aac","time_base":"1/90000"},
                  {"index":1,"codec_type":"video","codec_name":"h264","time_base":"1/90000",
                   "has_b_frames":2,"disposition":{"attached_pic":0}}]}
                """)
            .packetScan("0, 0, 0, 3750, 100, 0x00000000\n")
            .build();

    var report = ffprobe.executor().probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report.getResult().getMedia().getKeyframes().getPositions().getStreamIndex())
        .isEqualTo(1);
    assertThat(ffprobe.packetScanArguments()).containsSubsequence("-map", "0:1", "-c", "copy");
  }

  @Test
  @DisplayName("Should report an execution failure when FFmpeg's diagnostics cannot be read")
  void shouldReportExecutionFailureWhenFfmpegDiagnosticsCannotBeRead() {
    var ffmpeg =
        new CompletedProcess("0, 126000, 133500, 3750, 100, 0x00000000\n", 0, false)
            .withUnreadableDiagnostics();
    var executor =
        new FfprobeExecutor(
            new ObjectMapper(),
            command ->
                command.tool() == ProbeCommand.ProbeTool.FFMPEG
                    ? ffmpeg
                    : new CompletedProcess(MPEGTS_STREAMS, 0, false));

    var report = executor.probe(fixture("mpegts.ts"), packetScanRequest());

    assertThat(report.getResult().getFailure())
        .isEqualTo(ProbeFailure.PROBE_FAILURE_EXECUTION_FAILED);
  }

  @Nested
  @DisplayName("Maximum Frame Rate Tests")
  class MaximumFrameRateTests {

    /** Declared rates that agree on nothing, so the frame-rate rule takes no constant rate. */
    private static final String UNAGREED_RATES =
        "\"r_frame_rate\":\"50/1\",\"avg_frame_rate\":\"30/1\"";

    @Test
    @DisplayName(
        "Should report the rate of the fastest second when an MP4 at 25 fps holds a second at 50"
            + " fps")
    void shouldReportTheRateOfTheFastestSecondWhenAnMp4At25FpsHoldsASecondAt50Fps(
        @TempDir Path directory) throws Exception {
      var intervals =
          IntStream.concat(IntStream.concat(repeated(40, 50), repeated(20, 50)), repeated(40, 25))
              .toArray();

      var video = probedVideo(directory, UNAGREED_RATES, SampleTimes.inMilliseconds(intervals));

      assertThat(video.getMaximumFrameRate()).isEqualTo(fraction(50, 1));
    }

    @Test
    @DisplayName("Should keep 25 fps when an MP4 holds only eight consecutive intervals at 50 fps")
    void shouldKeep25FpsWhenAnMp4HoldsOnlyEightConsecutiveIntervalsAt50Fps(@TempDir Path directory)
        throws Exception {
      var intervals =
          IntStream.concat(IntStream.concat(repeated(40, 16), repeated(20, 8)), repeated(40, 16))
              .toArray();

      var video = probedVideo(directory, UNAGREED_RATES, SampleTimes.inMilliseconds(intervals));

      assertThat(video.getMaximumFrameRate()).isEqualTo(fraction(25, 1));
    }

    @Test
    @DisplayName(
        "Should report the nearest supported rate when undeclared sample times alternate between 16 and 17 ms")
    void shouldReportTheNearestSupportedRateWhenUndeclaredTimesAlternateBetween16And17Ms(
        @TempDir Path directory) throws Exception {
      // A single 16 ms interval alone would give 62.5 fps.
      var intervals = IntStream.range(0, 120).map(frame -> frame % 3 == 0 ? 16 : 17).toArray();

      var video = probedVideo(directory, UNAGREED_RATES, SampleTimes.inMilliseconds(intervals));

      assertThat(video.getMaximumFrameRate()).isEqualTo(fraction(60_000, 1001));
    }

    @Test
    @DisplayName("Should report 45 fps when the nearest listed rate exceeds the one-tick tolerance")
    void shouldReport45FpsWhenTheNearestListedRateExceedsTheOneTickTolerance(
        @TempDir Path directory) throws Exception {
      // 900 / 20 = 45 fps. Even at 19 ticks the rate is only 47.37 fps, below 48000/1001.
      var times = new SampleTimes(900, repeated(20, 24).boxed().toList());

      var video = probedVideo(directory, UNAGREED_RATES, times);

      assertThat(video.getMaximumFrameRate()).isEqualTo(fraction(45, 1));
    }

    @Test
    @DisplayName(
        "Should report no measured maximum when an undeclared stream has fewer than 25 pictures")
    void shouldReportNoMeasuredMaximumWhenAnUndeclaredStreamHasFewerThan25Pictures(
        @TempDir Path directory) throws Exception {
      var video = probedVideo(directory, UNAGREED_RATES, new SampleTimes(60, List.of(2, 1, 2, 2)));

      assertThat(video.hasMaximumFrameRate()).isFalse();
    }

    @Test
    @DisplayName(
        "Should keep the declared base rate when 1 ms sample times of a constant-rate stream"
            + " round it to another rate")
    void shouldKeepTheDeclaredBaseRateWhen1MsSampleTimesOfAConstantRateStreamRoundIt(
        @TempDir Path directory) throws Exception {
      // Sample times of 29.97 fps rounded to 1 ms: 24 intervals span 800 or 801 ms, and 800 ms
      // alone would give exactly 30 fps.
      var intervals =
          IntStream.range(0, 120)
              .map(frame -> Math.round((frame + 1) * 1001 / 30f) - Math.round(frame * 1001 / 30f))
              .toArray();

      var video =
          probedVideo(
              directory,
              "\"r_frame_rate\":\"30000/1001\",\"avg_frame_rate\":\"30000/1001\"",
              SampleTimes.inMilliseconds(intervals));

      assertThat(video.getMaximumFrameRate()).isEqualTo(fraction(30_000, 1001));
    }

    @Test
    @DisplayName("Should keep the declared base rate when only one picture interval is faster")
    void shouldKeepTheDeclaredBaseRateWhenOnlyOnePictureIntervalIsFaster(@TempDir Path directory)
        throws Exception {
      // 24 fps in 1/12288 s ticks, with one frame that lasts half as long: at least 47.8 fps.
      var video =
          probedVideo(
              directory,
              "\"r_frame_rate\":\"24/1\",\"avg_frame_rate\":\"24/1\"",
              new SampleTimes(12_288, List.of(512, 512, 256, 512, 512)));

      assertThat(video.getMaximumFrameRate()).isEqualTo(fraction(24, 1));
    }

    @ParameterizedTest
    @CsvSource({"23,24", "24,48"})
    @DisplayName(
        "Should raise the declared base rate only when 24 consecutive picture intervals are faster")
    void shouldRaiseTheDeclaredBaseRateOnlyWhen24ConsecutivePictureIntervalsAreFaster(
        int fastIntervals, int expectedRate, @TempDir Path directory) throws Exception {
      var intervals =
          IntStream.concat(
                  IntStream.concat(repeated(512, 30), repeated(256, fastIntervals)),
                  repeated(512, 30))
              .boxed()
              .toList();

      var video =
          probedVideo(
              directory,
              "\"r_frame_rate\":\"24/1\",\"avg_frame_rate\":\"24/1\"",
              new SampleTimes(12_288, intervals));

      assertThat(video.getMaximumFrameRate()).isEqualTo(fraction(expectedRate, 1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName(
        "Should measure retained presentation times when composition offsets reorder an edited MP4")
    void shouldMeasureRetainedPresentationTimesWhenCompositionOffsetsReorderAnEditedMp4(
        boolean trimFasterSection, @TempDir Path directory) throws Exception {
      var mp4 =
          SyntheticMp4.builder()
              .mediaTimescale(1_000)
              .movieTimescale(1_000)
              .durationRun(new DurationRun(25, 20))
              .durationRun(new DurationRun(25, 40))
              .sampleSizes(50, 10)
              .syncSamples(List.of(1L, 26L, 50L))
              .compositionRun(new CompositionRun(1, 0))
              .compositionRun(new CompositionRun(1, 40))
              .compositionRun(new CompositionRun(2, -20))
              .compositionRun(new CompositionRun(46, 0));
      if (trimFasterSection) {
        mp4.edit(new Edit(1_000, 500));
      }

      var source = Files.write(directory.resolve("reordered.mp4"), mp4.build().bytes());
      var lastTime = trimFasterSection ? 960 : 1_460;
      var lastSeconds = BigDecimal.valueOf(lastTime, 3).setScale(6).toPlainString();
      var ffprobe =
          ScriptedFfprobe.builder()
              .streams(
                  """
              {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","start_time":"0.000000"},
               "streams":[{"index":0,"codec_type":"video","id":"0x1",%s}]}
              """
                      .formatted(UNAGREED_RATES))
              .packet(
                  lastSeconds + "%+#1",
                  "{\"packets\":[{\"pts\":%d,\"dts\":%d,\"flags\":\"K__\"}]}"
                      .formatted(lastTime, lastTime))
              .build();

      var media = ffprobe.executor().probe(source, keyframeRequest()).getResult().getMedia();

      assertThat(media.getKeyframes().hasPositions()).isTrue();
      assertThat(media.getStreams(0).getMaximumFrameRate())
          .isEqualTo(fraction(trimFasterSection ? 25 : 50, 1));
    }

    @Test
    @DisplayName(
        "Should report no maximum for a second video track when the probe does not choose it")
    void shouldReportNoMaximumForASecondVideoTrackWhenTheProbeDoesNotChooseIt(
        @TempDir Path directory) throws Exception {
      var ffprobe = twoTrackFfprobe("{\"index\":1,\"codec_type\":\"video\",\"id\":\"0x2\"}");

      var media =
          ffprobe.executor().probe(twoTrackSource(directory), keyframeRequest()).getResult();

      assertThat(media.getMedia().getStreamsList())
          .filteredOn(stream -> stream.getIndex() == 1)
          .singleElement()
          .satisfies(stream -> assertThat(stream.hasMaximumFrameRate()).isFalse());
    }

    private static IntStream repeated(int interval, int count) {
      return IntStream.generate(() -> interval).limit(count);
    }

    /**
     * Probes an MP4 whose single video track holds one keyframe sample per interval, and one more,
     * with these declared rates, and returns its video stream.
     */
    private static ProbeStreamInfo probedVideo(
        Path directory, String declaredRates, SampleTimes times) throws IOException {
      var mp4 = SyntheticMp4.builder().mediaTimescale(times.timescale());
      times.intervals().forEach(interval -> mp4.durationRun(new DurationRun(1, interval)));
      mp4.durationRun(new DurationRun(1, times.intervals().getFirst()));
      var source = Files.write(directory.resolve("source.mp4"), mp4.build().bytes());
      var lastTime = times.intervals().stream().mapToInt(Integer::intValue).sum();
      var lastSeconds =
          BigDecimal.valueOf(lastTime)
              .divide(BigDecimal.valueOf(times.timescale()), 6, RoundingMode.CEILING);
      var ffprobe =
          ScriptedFfprobe.builder()
              .streams(
                  """
                  {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","start_time":"0.000000"},
                   "streams":[{"index":0,"codec_type":"video","id":"0x1",%s}]}
                  """
                      .formatted(declaredRates))
              .packet(
                  lastSeconds.toPlainString() + "%+#1",
                  "{\"packets\":[{\"pts\":%d,\"dts\":%d,\"flags\":\"K__\"}]}"
                      .formatted(lastTime, lastTime))
              .build();

      var media = ffprobe.executor().probe(source, keyframeRequest()).getResult().getMedia();

      assertThat(media.getKeyframes().hasPositions())
          .as("keyframes from the sample table")
          .isTrue();
      return media.getStreams(0);
    }

    /** Sample durations in ticks of 1 / {@code timescale} seconds. */
    private record SampleTimes(int timescale, List<Integer> intervals) {
      static SampleTimes inMilliseconds(int[] intervals) {
        return new SampleTimes(1_000, Arrays.stream(intervals).boxed().toList());
      }
    }

    private static Fraction fraction(int numerator, int denominator) {
      return Fraction.newBuilder().setNumerator(numerator).setDenominator(denominator).build();
    }
  }

  @Nested
  @DisplayName("Matroska Cues Tests")
  class MatroskaCuesTests {

    private static final String ONE_VIDEO_STREAM =
        """
        {"format":{"format_name":"matroska,webm","start_time":"0.000000"},
         "streams":[{"index":0,"codec_type":"video","codec_name":"hevc","time_base":"1/1000",
                     "disposition":{"attached_pic":0}}]}
        """;

    @TempDir Path temporaryDirectory;

    @ParameterizedTest(name = "{0}")
    @MethodSource("infosThatFfmpegReadsInMilliseconds")
    @DisplayName(
        "Should report the cue times in milliseconds when the Info's last TimestampScale is empty,"
            + " zero or missing")
    void shouldReportTheCueTimesInMillisecondsWhenTheInfosLastTimestampScaleIsEmptyZeroOrMissing(
        String description, byte[] info) throws IOException {
      var report = probe(document(info, videoTrack(1), cues(cue(0, 1), cue(2_000, 1))));

      assertThat(report.getResult().getMedia().getKeyframes().getPositions())
          .as(description)
          .isEqualTo(cuePositions(1_000, 2));
      assertThat(report.getKeyframePresentationTimeDeltasList()).containsExactly(0L, 2_000L);
    }

    static Stream<Arguments> infosThatFfmpegReadsInMilliseconds() {
      return Stream.of(
          Arguments.of(
              "an empty repeat",
              info(element(TIMESTAMP_SCALE, unsigned(1_000)), element(TIMESTAMP_SCALE))),
          Arguments.of(
              "a zero repeat",
              info(
                  element(TIMESTAMP_SCALE, unsigned(1_000)),
                  element(TIMESTAMP_SCALE, new byte[1]))),
          // FFmpeg reads an empty float as zero.
          Arguments.of("no TimestampScale and an empty Duration", info(element(DURATION))));
    }

    @Test
    @DisplayName("Should report the cue times in the last TimestampScale when the Info repeats it")
    void shouldReportTheCueTimesInTheLastTimestampScaleWhenTheInfoRepeatsIt() throws IOException {
      var info =
          info(
              element(TIMESTAMP_SCALE, unsigned(1_000_000)),
              element(TIMESTAMP_SCALE, unsigned(100_000)));

      var report = probe(document(info, videoTrack(1), cues(cue(41, 1))));

      assertThat(report.getResult().getMedia().getKeyframes().getPositions())
          .isEqualTo(cuePositions(10_000, 1));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformedChildrenAheadOfARepeat")
    @DisplayName(
        "Should require a packet scan when a malformed child precedes a repeat in the Info or a"
            + " CuePoint")
    void shouldRequireAPacketScanWhenAMalformedChildPrecedesARepeatInTheInfoOrACuePoint(
        String description, byte[] file) throws IOException {
      var report = probe(file);

      assertThat(report.getResult().getMedia().getKeyframes())
          .as(description)
          .isEqualTo(
              ProbeKeyframes.newBuilder()
                  .setPacketScanRequired(
                      KeyframePacketScanReason
                          .KEYFRAME_PACKET_SCAN_REASON_INCOMPLETE_CONTAINER_INDEX)
                  .build());
    }

    static Stream<Arguments> malformedChildrenAheadOfARepeat() {
      // FFmpeg's parse of the element stops at the malformed child, so it never reads the repeat.
      var malformedDuration =
          info(
              element(TIMESTAMP_SCALE, unsigned(1_000_000)),
              element(DURATION, new byte[3]),
              element(TIMESTAMP_SCALE, unsigned(1_000)));
      var malformedCueTrack =
          element(
              CUE_POINT,
              element(CUE_TIME, unsigned(2_000)),
              element(CUE_TRACK_POSITIONS, element(CUE_TRACK, unsigned(1))),
              element(CUE_TRACK_POSITIONS, element(CUE_TRACK, new byte[9])),
              element(CUE_TIME, unsigned(5_000)));
      return Stream.of(
          Arguments.of(
              "a three-byte Duration ahead of a TimestampScale",
              document(malformedDuration, videoTrack(1), cues(cue(0, 1)))),
          Arguments.of(
              "a nine-byte CueTrack ahead of a CueTime",
              document(info(), videoTrack(1), element(CUES, malformedCueTrack, cue(10_000, 1)))));
    }

    @Test
    @DisplayName("Should report the cue times when a Void element precedes the Segment")
    void shouldReportTheCueTimesWhenAVoidElementPrecedesTheSegment() throws IOException {
      var file =
          concat(
              header(),
              element(VOID, new byte[4]),
              element(SEGMENT, info(), videoTrack(1), cues(cue(0, 1), cue(2_000, 1))));

      var report = probe(file);

      assertThat(report.getResult().getMedia().getKeyframes().getPositions())
          .isEqualTo(cuePositions(1_000, 2));
    }

    @Test
    @DisplayName(
        "Should report the cue times of the chosen track when FFmpeg skips an earlier video"
            + " TrackEntry without a CodecID")
    void shouldReportTheCueTimesOfTheChosenTrackWhenFfmpegSkipsAnEarlierVideoTrackEntry()
        throws IOException {
      // FFmpeg makes no stream of a video track without a CodecID, so ffprobe's first video
      // stream is track 2.
      var tracks =
          element(
              TRACKS,
              TrackEntry.video().codecId(null).build().bytes(),
              TrackEntry.video().number(2).build().bytes());

      var report = probe(document(info(), tracks, cues(cue(0, 1, 2), cue(500, 1), cue(2_000, 2))));

      assertThat(report.getKeyframePresentationTimeDeltasList()).containsExactly(0L, 2_000L);
    }

    @Test
    @DisplayName(
        "Should report the cue times when a malformed element follows the Info, Tracks and Cues")
    void shouldReportTheCueTimesWhenAMalformedElementFollowsTheInfoTracksAndCues()
        throws IOException {
      // A zero byte starts no EBML element ID.
      var malformed = element(SEEK_HEAD, new byte[] {0x00, 0x00});

      var report =
          probe(document(info(), videoTrack(1), cues(cue(0, 1), cue(2_000, 1)), malformed));

      assertThat(report.getResult().getMedia().getKeyframes().getPositions())
          .isEqualTo(cuePositions(1_000, 2));
    }

    /**
     * Probes the file for its keyframes, with ffprobe finding the last cue's keyframe where the
     * Cues place it.
     */
    private ProbeAttemptReport probe(byte[] file) throws IOException {
      var source = Files.write(temporaryDirectory.resolve("source.mkv"), file);
      var lastKeyframes =
          Map.of(
              "2.000000%+#1", "{\"packets\":[{\"pts\":2000,\"flags\":\"K__\"}]}",
              "0.004100%+#1", "{\"packets\":[{\"pts\":41,\"flags\":\"K__\"}]}");
      return ScriptedFfprobe.builder()
          .streams(ONE_VIDEO_STREAM)
          .packets(lastKeyframes)
          .build()
          .executor()
          .probe(source, keyframeRequest());
    }

    private static KeyframePositions cuePositions(int denominator, int keyframeCount) {
      return KeyframePositions.newBuilder()
          .setStreamIndex(0)
          .setTimeBaseNumerator(1)
          .setTimeBaseDenominator(denominator)
          .setSource(KeyframePositionSource.KEYFRAME_POSITION_SOURCE_CONTAINER_INDEX)
          .setKeyframeCount(keyframeCount)
          .build();
    }

    /** An Info written by libavformat, which writes a cue for every video keyframe. */
    private static byte[] info(byte[]... children) {
      return element(
          INFO,
          element(MUXING_APP, "Lavf62.12.103".getBytes(StandardCharsets.UTF_8)),
          concat(children));
    }

    private static byte[] videoTrack(long number) {
      return element(TRACKS, TrackEntry.video().number(number).build().bytes());
    }

    private static byte[] cues(byte[]... points) {
      return element(CUES, points);
    }

    private static byte[] cue(long time, long... tracks) {
      var children = new ArrayList<byte[]>();
      children.add(element(CUE_TIME, unsigned(time)));
      for (var track : tracks) {
        children.add(element(CUE_TRACK_POSITIONS, element(CUE_TRACK, unsigned(track))));
      }

      return element(CUE_POINT, children.toArray(byte[][]::new));
    }
  }

  private static String streamsOf(String formatName) {
    return """
    {"format":{"format_name":"%s","start_time":"0.000000"},
     "streams":[{"index":0,"codec_type":"video","codec_name":"h264","id":"0x1",
                 "disposition":{"attached_pic":0}}]}
    """
        .formatted(formatName);
  }

  private static ProbeRequest packetScanRequest() {
    return keyframeRequest().toBuilder().setScanKeyframePackets(true).build();
  }

  // The end that the scan reports for each source stream, by stream index, in the report's order.
  private static Map<Integer, Duration> scannedEnds(ProbeAttemptReport report) {
    var ends = new LinkedHashMap<Integer, Duration>();
    for (var end : report.getResult().getMedia().getStreamEndsList()) {
      ends.put(
          end.getStreamIndex(),
          Duration.ofSeconds(end.getEndTime().getSeconds(), end.getEndTime().getNanos()));
    }

    return ends;
  }

  // The value of each read limit option among the arguments, by option.
  private static Map<String, String> readLimits(List<String> arguments) {
    var limits = new LinkedHashMap<String, String>();
    for (var option : READ_LIMIT_OPTIONS) {
      var at = arguments.indexOf(option);
      if (at >= 0 && at + 1 < arguments.size()) {
        limits.put(option, arguments.get(at + 1));
      }
    }

    return limits;
  }

  // FFmpeg applies only the options before -i to the source.
  private static List<String> inputOptions(List<String> ffmpegArguments) {
    assertThat(ffmpegArguments).as("FFmpeg's arguments").contains("-i");
    return ffmpegArguments.subList(0, ffmpegArguments.indexOf("-i"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"mp4-h264-aac-ac3.mp4", "mov-hevc-aac.mov"})
  @DisplayName(
      "Should measure every video and audio stream as ffprobe lists its packets when the sample"
          + " tables of an MP4 or MOV source list every sample")
  void shouldMeasureEveryVideoAndAudioStreamAsFfprobeListsItsPacketsWhenSampleTablesListEverySample(
      String source) throws IOException {
    var listing = RecordedPackets.read(fixture("measurements/" + source + ".packets.json"));
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(Files.readString(fixture("measurements/" + source + ".json")))
            .anyPacket(listing.lastKeyframePacketJson())
            .build();
    var request = keyframeRequest();

    var report = ffprobe.executor().probe(fixture(source), request);

    var measurements = report.getResult().getMedia().getStreamMeasurements();
    assertThat(measurements.getSource())
        .isEqualTo(StreamMeasurementSource.STREAM_MEASUREMENT_SOURCE_SAMPLE_TABLE);
    assertThat(measurements.getStreamsList()).hasSize(listing.streams().size());
    for (var stream : listing.streams().values()) {
      var measured =
          measurements.getStreamsList().stream()
              .filter(candidate -> candidate.getStreamIndex() == stream.index())
              .findFirst()
              .orElseThrow();
      assertThat(measured.getMeasuredBytes())
          .as("stream %d bytes", stream.index())
          .isEqualTo(stream.bytes());
      assertThat(measured.getPacketCount())
          .as("stream %d packets", stream.index())
          .isEqualTo(stream.packets().size());
      assertThat(measured.getTimeBaseDenominator()).isEqualTo((int) stream.timeBaseDenominator());
      // FFmpeg re-parses an AC-3 packet and lists the samples its frame header declares, so the
      // last packet that ffprobe lists can outlast the duration that the sample table gives it.
      assertThat(measured.getMeasuredDuration())
          .as("stream %d duration", stream.index())
          .isGreaterThan(stream.spanToLastPacket())
          .isLessThanOrEqualTo(stream.duration());
      assertThat(intervalBytes(report, stream.index()))
          .as("stream %d bytes per keyframe interval", stream.index())
          .containsExactly(listing.intervalBytes(stream.index()));
      assertThat(intervalPacketCounts(report, stream.index()))
          .as("stream %d packets per keyframe interval", stream.index())
          .containsExactly(listing.intervalPacketCounts(stream.index()));
    }
  }

  @Test
  @DisplayName("Should report scanned keyframes when a fragmented MP4 needs a packet scan")
  void shouldReportScannedKeyframesWhenAFragmentedMp4NeedsAPacketScan() {
    var source = fixture("mp4-fragmented.mp4");
    var ffprobe =
        ScriptedFfprobe.builder()
            .streams(
                """
                {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","start_time":"0.000000"},
                 "streams":[{"index":0,"codec_type":"video","codec_name":"h264","id":"0x1",
                             "time_base":"1/12288","has_b_frames":2}]}
                """)
            .packetScan(
                """
                #tb 0: 1/12288
                0, 0, 1024, 512, 100, 0x00000000
                0, 512, 2560, 512, 50, 0x00000000, F=0x0
                0, 12288, 13312, 512, 100, 0x00000000
                """)
            .build();

    var indexed = ffprobe.executor().probe(source, keyframeRequest());
    assertThat(indexed.getResult().getMedia().getKeyframes().getPacketScanRequired())
        .isEqualTo(KeyframePacketScanReason.KEYFRAME_PACKET_SCAN_REASON_NO_CONTAINER_INDEX);
    assertThat(ffprobe.packetScanArguments()).isEmpty();

    var scanned = ffprobe.executor().probe(source, packetScanRequest());
    assertThat(scanned.getResult().getMedia().getKeyframes().getPositions().getSource())
        .isEqualTo(KeyframePositionSource.KEYFRAME_POSITION_SOURCE_PACKET_SCAN);
    assertThat(scanned.getKeyframePresentationTimeDeltasList()).containsExactly(1024L, 12_288L);
    assertThat(scanned.getKeyframeDecodeTimeDeltasList()).containsExactly(0L, 12_288L);
  }

  @Test
  @DisplayName("Should report no measurement when the MP4 is fragmented")
  void shouldReportNoMeasurementWhenMp4IsFragmented() {
    var ffprobe = ScriptedFfprobe.builder().streams(MP4_STREAMS).build();

    var report = ffprobe.executor().probe(fixture("mp4-fragmented.mp4"), keyframeRequest());

    assertThat(report.getResult().getMedia().hasStreamMeasurements()).isFalse();
    assertThat(report.getStreamMeasurementIntervalsList()).isEmpty();
  }

  private static long[] intervalBytes(ProbeAttemptReport report, int streamIndex) {
    return report.getStreamMeasurementIntervalsList().stream()
        .filter(intervals -> intervals.getStreamIndex() == streamIndex)
        .flatMap(intervals -> intervals.getKeyframeIntervalBytesList().stream())
        .mapToLong(Integer::toUnsignedLong)
        .toArray();
  }

  private static long[] intervalPacketCounts(ProbeAttemptReport report, int streamIndex) {
    return report.getStreamMeasurementIntervalsList().stream()
        .filter(intervals -> intervals.getStreamIndex() == streamIndex)
        .flatMap(intervals -> intervals.getKeyframeIntervalPacketCountsList().stream())
        .mapToLong(Integer::toUnsignedLong)
        .toArray();
  }

  private static ProbeRequest keyframeRequest() {
    return ProbeRequest.newBuilder()
        .setProbeAttemptId(toProto(UUID.randomUUID()))
        .setProbeVersion(FfprobeExecutor.PROBE_VERSION)
        .build();
  }

  /**
   * The probe's ffprobe output and packet scan that the pinned worker image recorded into {@code
   * src/test/resources/keyframes/scans}.
   */
  private static ScriptedFfprobe recordedScan(String recording) {
    var diagnostics =
        fixture("scans/" + recording + ".json").resolveSibling(recording + ".diagnostics");
    try {
      return ScriptedFfprobe.builder()
          .streams(Files.readString(fixture("scans/" + recording + ".json")))
          .packetScan(Files.readString(fixture("scans/" + recording + ".framecrc")))
          .packetScanDiagnostics(Files.exists(diagnostics) ? Files.readString(diagnostics) : "")
          .build();
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    }
  }

  private static Path fixture(String name) {
    try {
      var resource = FfprobeExecutorKeyframeTest.class.getResource("/keyframes/" + name);
      assertThat(resource).as("fixture %s", name).isNotNull();
      return Path.of(resource.toURI());
    } catch (URISyntaxException exception) {
      throw new AssertionError(exception);
    }
  }

  /**
   * Answers the probe command with recorded stream JSON, a last-keyframe read with the packets
   * recorded for its exact read interval and {@code packetReadExitCode}, and FFmpeg's packet scan
   * with recorded framecrc lines and diagnostics. Any other read interval finds {@code anyPacket},
   * or no packet without it.
   */
  @Builder
  private record ScriptedFfprobe(
      String streams,
      @Singular Map<String, String> packets,
      String anyPacket,
      int packetReadExitCode,
      String packetScan,
      String packetScanDiagnostics,
      int packetScanExitCode,
      boolean cancelAfterStreams,
      List<List<String>> intervalReads,
      List<String> packetScanArguments,
      List<String> streamProbeArguments) {

    // Record the interval reads, packet scan and stream description independently.
    ScriptedFfprobe {
      intervalReads = new ArrayList<>();
      packetScanArguments = new ArrayList<>();
      streamProbeArguments = new ArrayList<>();
    }

    FfprobeExecutor executor() {
      return new FfprobeExecutor(new ObjectMapper(), this::answer);
    }

    private Process answer(ProbeCommand command) {
      var arguments = command.arguments();
      var interval = arguments.indexOf("-read_intervals");
      if (interval >= 0) {
        intervalReads.add(arguments);
        return new CompletedProcess(
            packets.getOrDefault(
                arguments.get(interval + 1), anyPacket == null ? NO_PACKETS : anyPacket),
            packetReadExitCode,
            false);
      }

      if (command.tool() == ProbeCommand.ProbeTool.FFMPEG) {
        assertThat(packetScan).as("a scripted packet scan").isNotNull();
        packetScanArguments.addAll(arguments);
        return new CompletedProcess(packetScan, packetScanExitCode, false)
            .withDiagnostics(packetScanDiagnostics == null ? "" : packetScanDiagnostics);
      }

      if (arguments.contains("-show_format")) {
        streamProbeArguments.addAll(arguments);
      }

      return new CompletedProcess(streams, 0, cancelAfterStreams);
    }
  }

  /**
   * A process that has already exited with {@code exitCode}. With {@code cancelOnExit}, the attempt
   * is cancelled when the executor finds that the process has exited, after it has read the whole
   * output.
   */
  private static final class CompletedProcess extends Process {
    private final InputStream stdout;
    private final int exitCode;
    private final boolean cancelOnExit;
    private InputStream stderr = InputStream.nullInputStream();

    private CompletedProcess(String stdout, int exitCode, boolean cancelOnExit) {
      this.stdout = new ByteArrayInputStream(stdout.getBytes(StandardCharsets.UTF_8));
      this.exitCode = exitCode;
      this.cancelOnExit = cancelOnExit;
    }

    private CompletedProcess withDiagnostics(String diagnostics) {
      stderr = new ByteArrayInputStream(diagnostics.getBytes(StandardCharsets.UTF_8));
      return this;
    }

    private CompletedProcess withUnreadableDiagnostics() {
      stderr =
          new InputStream() {
            @Override
            public int read() throws IOException {
              throw new IOException("Diagnostics pipe unavailable");
            }
          };
      return this;
    }

    @Override
    public OutputStream getOutputStream() {
      return OutputStream.nullOutputStream();
    }

    @Override
    public InputStream getInputStream() {
      return stdout;
    }

    @Override
    public InputStream getErrorStream() {
      return stderr;
    }

    @Override
    public int waitFor() {
      return exitCode;
    }

    @Override
    public int exitValue() {
      return exitCode;
    }

    @Override
    public boolean isAlive() {
      if (cancelOnExit) {
        Thread.currentThread().interrupt();
      }

      return false;
    }

    @Override
    public void destroy() {
      // This fake has already exited.
    }
  }

  /**
   * A packet scan that prints its first line and then repeats the next line until the process is
   * destroyed, as FFmpeg does while it reads a long source. Like the JDK's process, destroying it
   * closes its standard error, so a blocked read of standard error fails.
   */
  private static final class EndlessPacketScan extends Process {
    private final CountDownLatch destroyed = new CountDownLatch(1);
    private final InputStream stdout;

    private EndlessPacketScan(String firstLine, String repeatedLine) {
      var first = firstLine.getBytes(StandardCharsets.UTF_8);
      var repeated = repeatedLine.getBytes(StandardCharsets.UTF_8);
      this.stdout =
          new InputStream() {
            private long position;

            @Override
            public int read() {
              if (destroyed.getCount() == 0) {
                return -1;
              }

              var index = position++;
              if (index < first.length) {
                return first[(int) index];
              }

              return repeated[(int) ((index - first.length) % repeated.length)];
            }
          };
    }

    @Override
    public OutputStream getOutputStream() {
      return OutputStream.nullOutputStream();
    }

    @Override
    public InputStream getInputStream() {
      return stdout;
    }

    @Override
    public InputStream getErrorStream() {
      return new InputStream() {
        @Override
        public int read() throws IOException {
          try {
            destroyed.await();
          } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
          }

          throw new IOException("Stream closed");
        }
      };
    }

    @Override
    public int waitFor() throws InterruptedException {
      destroyed.await();
      return 137;
    }

    @Override
    public int exitValue() {
      if (isAlive()) {
        throw new IllegalThreadStateException("FFmpeg is still scanning");
      }

      return 137;
    }

    @Override
    public boolean isAlive() {
      return destroyed.getCount() > 0;
    }

    @Override
    public void destroy() {
      destroyed.countDown();
    }
  }
}
