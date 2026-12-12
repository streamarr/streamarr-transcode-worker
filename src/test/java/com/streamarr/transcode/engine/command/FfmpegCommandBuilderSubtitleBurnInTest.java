package com.streamarr.transcode.engine.command;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.AudioDecision;
import com.streamarr.transcode.engine.AudioMode;
import com.streamarr.transcode.engine.BurnedInSubtitle;
import com.streamarr.transcode.engine.ChromaSubsampling;
import com.streamarr.transcode.engine.CodecFamily;
import com.streamarr.transcode.engine.EncoderPreset;
import com.streamarr.transcode.engine.FfmpegPipeline;
import com.streamarr.transcode.engine.OutputFrameRate;
import com.streamarr.transcode.engine.PictureFormat;
import com.streamarr.transcode.engine.PlannedCopyOutput;
import com.streamarr.transcode.engine.StaticHdrMetadata;
import com.streamarr.transcode.engine.SubtitleDecisions;
import com.streamarr.transcode.engine.TranscodeDecision;
import com.streamarr.transcode.engine.TranscodeJob;
import com.streamarr.transcode.engine.TranscodeMode;
import com.streamarr.transcode.engine.TranscodeRequest;
import com.streamarr.transcode.engine.VideoCodecProfile;
import com.streamarr.transcode.engine.VideoCodecTier;
import com.streamarr.transcode.engine.VideoDecision;
import com.streamarr.transcode.engine.VideoDecisionFixtures;
import com.streamarr.transcode.engine.VideoDynamicRange;
import com.streamarr.transcode.engine.VideoDynamicRange.DolbyVisionRpuPlacement;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

// streamarr/streamarr-server#506: the command of an encode that burns in an image subtitle. The
// smoke tests show what the pictures of such a command look like.
@Tag("UnitTest")
@DisplayName("FFmpeg Command Builder Subtitle Burn-In Tests")
class FfmpegCommandBuilderSubtitleBurnInTest {

  private static final String SOURCE = "/media/movie.mkv";
  private static final int SUBTITLE_STREAM = 3;
  private static final String FITTED_TO_THE_PICTURE =
      "scale=w='if(lt(abs(a-ref_a),0.01),rw,if(gt(a,rdar),rw,trunc(rh*a/ref_sar/2)*2))'"
          + ":h='if(lt(abs(a-ref_a),0.01),rh,if(gt(a,rdar),trunc(rw*ref_sar/a/2)*2,rh))'"
          + ":eval=frame";
  private static final String IN_BT709 = ":out_color_matrix=bt709:out_range=tv,format=yuva420p";
  private static final String SIZED_BY_THE_FIRST_PICTURE =
      "settb=AVTB,split[burn_in_picture][burn_in_pictures];"
          + "[burn_in_pictures]trim=end_frame=1[burn_in_size];";
  private static final String ON_THE_FRAME_GRID_IN_MICROSECONDS =
      "fps=24/1:eof_action=pass," + SIZED_BY_THE_FIRST_PICTURE;
  private static final List<String> A_MILLION_SECONDS_AHEAD_WITH_ITS_AUDIO_A_SECOND_BEHIND =
      List.of("-itsoffset", "1000000", "-itsscale:a:0", "0.999999");
  private static final String DRAWN_ON_THE_PICTURE =
      "[burn_in_subtitle];[burn_in_picture][burn_in_subtitle]"
          + "overlay=x=(W-w)/2:y=(H-h)/2:eof_action=pass:format=";
  private static final List<String> NO_SOURCE_METADATA =
      List.of("-map_metadata", "-1", "-map_chapters", "-1");
  private static final AudioDecision NO_AUDIO =
      AudioDecision.builder().mode(AudioMode.NONE).build();
  private static final AudioDecision ENCODED_AUDIO =
      AudioDecision.builder()
          .mode(AudioMode.TRANSCODE)
          .codec("aac")
          .channels(2)
          .bitrate(128_000L)
          .build();

  private final FfmpegCommandBuilder builder =
      new FfmpegCommandBuilder("ffmpeg", Duration.ofSeconds(1));

  @Test
  @DisplayName(
      "Should read the subtitle from a second input of the source on the first input's timeline"
          + " and map the filter graph's video when an encode burns in a subtitle")
  void shouldReadTheSubtitleFromASecondInputAndMapTheGraphsVideoWhenAnEncodeBurnsInASubtitle() {
    var command = commandOf(request(sdrEncode().build()).build(), "libx264");

    assertThat(command.subList(command.indexOf("-i"), command.indexOf("-map_metadata")))
        .containsExactly(
            "-i",
            SOURCE,
            "-isync",
            "0",
            "-itsoffset",
            "1000000",
            "-itsscale:a:0",
            "0.999999",
            "-i",
            SOURCE,
            "-map",
            "[burned_video]",
            "-map",
            "-0:s");
    assertThat(command).doesNotContain("-vf");
  }

  @Test
  @DisplayName(
      "Should count the subtitle's input a million seconds ahead and its first audio stream a"
          + " second behind that when an encode burns in a subtitle")
  void shouldCountTheSubtitlesInputAheadAndItsFirstAudioStreamASecondBehindWhenAnEncodeBurnsIn() {
    var command = commandOf(request(sdrEncode().build()).build(), "libx264");

    assertThat(command)
        .containsSubsequence(
            "-isync", "0", "-itsoffset", "1000000", "-itsscale:a:0", "0.999999", "-i", SOURCE);
  }

  @ParameterizedTest(name = "a seek to {0} s")
  @CsvSource({"30, 20", "10.5, 0.5"})
  @DisplayName(
      "Should seek the subtitle's input ten seconds before the attempt's seek when the attempt"
          + " starts at a later segment")
  void shouldSeekTheSubtitlesInputTenSecondsBeforeTheAttemptsSeekWhenTheAttemptStartsLater(
      String attemptSeek, String subtitleSeek) {
    var command = commandOf(attemptFromSegment6(secondsOf(attemptSeek)), "libx264");

    assertThat(command)
        .containsSubsequence(
            "-ss",
            attemptSeek,
            "-noaccurate_seek",
            "-i",
            SOURCE,
            "-isync",
            "0",
            "-ss",
            subtitleSeek,
            "-i",
            SOURCE);
  }

  @ParameterizedTest(name = "a seek to {0} s")
  @CsvSource({"10", "4"})
  @DisplayName(
      "Should read the subtitle's input from the source's start when the attempt's seek lies"
          + " within ten seconds of it")
  void shouldReadTheSubtitlesInputFromTheSourcesStartWhenTheAttemptsSeekLiesWithinTenSeconds(
      String attemptSeek) {
    var command = commandOf(attemptFromSegment6(secondsOf(attemptSeek)), "libx264");

    assertThat(command)
        .containsSubsequence(
            "-ss", attemptSeek, "-noaccurate_seek", "-i", SOURCE, "-isync", "0", "-i", SOURCE);
    assertThat(command.stream().filter("-ss"::equals)).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should fit the subtitle to the scaled BT.709 picture and draw it on the frame grid's"
          + " pictures, in microseconds and half a frame early, when an SDR encode burns in a"
          + " subtitle")
  void shouldFitTheSubtitleToTheScaledPictureAndDrawItOnTheFrameGridWhenAnSdrEncodeBurnsIn() {
    var command = commandOf(request(sdrEncode().build()).build(), "libx264");

    assertThat(graphOf(command))
        .isEqualTo(
            "[0:0]scale=-2:1080:out_color_matrix=bt709:out_range=tv:out_primaries=bt709"
                + ":out_transfer=bt709,format=yuv420p,"
                + ON_THE_FRAME_GRID_IN_MICROSECONDS
                + canvasOf("1:3")
                + FITTED_TO_THE_PICTURE
                + IN_BT709
                + DRAWN_ON_THE_PICTURE
                + "yuv420,settb=1/24[burned_video]");
  }

  @Test
  @DisplayName(
      "Should size the subtitle by the encode's first picture alone when an encode burns in a"
          + " subtitle")
  void shouldSizeTheSubtitleByTheEncodesFirstPictureAloneWhenAnEncodeBurnsInASubtitle() {
    var command = commandOf(request(sdrEncode().build()).build(), "libx264");

    assertThat(graphOf(command))
        .contains(
            "split[burn_in_picture][burn_in_pictures];[burn_in_pictures]trim=end_frame=1"
                + "[burn_in_size];"
                + canvasOf("1:3")
                + "scale=");
  }

  @ParameterizedTest(name = "{0} frames a second")
  @CsvSource({
    "24000/1001, 1000000020854, 1001/24000",
    "25/1, 1000000020000, 1/25",
    "60/1, 1000000008333, 1/60"
  })
  @DisplayName(
      "Should move the subtitle back by its input's million seconds and half a frame of the"
          + " output's rate, and hand on the rate's time base, when an encode at another rate"
          + " burns in a subtitle")
  void shouldMoveTheSubtitleHalfAFrameOfTheOutputsRateEarlierWhenAnEncodeAtAnotherRateBurnsIn(
      String rate, String microsecondsBack, String timeBase) {
    var numeratorAndDenominator = rate.split("/");
    var frameRate =
        new OutputFrameRate(
            Long.parseLong(numeratorAndDenominator[0]), Long.parseLong(numeratorAndDenominator[1]));
    var atTheRate = request(sdrEncode().build()).outputFrameRate(Optional.of(frameRate)).build();

    var command = commandOf(atTheRate, "libx264");

    assertThat(graphOf(command))
        .contains("[1:3]setpts=PTS-" + microsecondsBack + "[burn_in_canvas]")
        .endsWith(":format=yuv420,settb=" + timeBase + "[burned_video]");
  }

  @Test
  @DisplayName(
      "Should draw the subtitle on the stream that the encode decodes when the source's video is"
          + " not its first stream")
  void shouldDrawTheSubtitleOnTheStreamThatTheEncodeDecodesWhenTheVideoIsNotTheFirstStream() {
    var command = commandOf(request(sdrEncode().streamIndex(2).build()).build(), "libx264");

    assertThat(graphOf(command)).startsWith("[0:2]scale=").contains(canvasOf("1:3"));
    assertThat(command).endsWith(subtitleClockOf("0:2", 1));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({"PQ, smpte2084", "HLG, arib-std-b67"})
  @DisplayName(
      "Should convert the subtitle's colours from BT.709 to BT.2020 in the output's transfer when"
          + " a PQ or HLG encode burns in a subtitle")
  void shouldConvertTheSubtitlesColoursToBt2020InTheOutputsTransferWhenAPqOrHlgEncodeBurnsIn(
      VideoDynamicRange.CompatibleBase base, String transfer) {
    var command = commandOf(request(hdrEncode(base).build()).build(), "libx265");

    assertThat(graphOf(command))
        .contains(
            ",format=yuv420p10le,"
                + ON_THE_FRAME_GRID_IN_MICROSECONDS
                + canvasOf("1:3")
                + FITTED_TO_THE_PICTURE
                + ":in_primaries=bt709:in_transfer=bt709:in_range=pc:out_primaries=bt2020"
                + ":out_transfer="
                + transfer
                + ":out_color_matrix=bt2020nc:out_range=tv,format=yuva420p10le"
                + DRAWN_ON_THE_PICTURE
                + "yuv420p10,settb=1/24,setparams=color_primaries=bt2020:color_trc="
                + transfer);
  }

  @Test
  @DisplayName(
      "Should draw the BT.709 subtitle on the tone-mapped picture when an encode of a PQ source to"
          + " SDR burns in a subtitle")
  void shouldDrawTheBt709SubtitleOnTheToneMappedPictureWhenAnEncodeOfAPqSourceToSdrBurnsIn() {
    var toneMapped =
        sdrEncode().sourceDynamicRange(range(VideoDynamicRange.CompatibleBase.PQ)).build();

    var command = commandOf(request(toneMapped).build(), "libx264");

    assertThat(graphOf(command))
        .contains(
            ":format=yuv420p,sidedata=mode=delete:type=AMBIENT_VIEWING_ENVIRONMENT,"
                + ON_THE_FRAME_GRID_IN_MICROSECONDS
                + canvasOf("1:3")
                + FITTED_TO_THE_PICTURE
                + IN_BT709
                + DRAWN_ON_THE_PICTURE
                + "yuv420,settb=1/24[burned_video]");
  }

  @Test
  @DisplayName(
      "Should hand QSV its biplanar format after the overlay when an 8-bit hardware encode burns in"
          + " a subtitle")
  void shouldHandQsvItsBiplanarFormatAfterTheOverlayWhenAnEightBitHardwareEncodeBurnsIn() {
    var command = commandOf(request(sdrEncode().build()).build(), "h264_qsv");

    assertThat(graphOf(command))
        .contains(",format=yuv420p," + ON_THE_FRAME_GRID_IN_MICROSECONDS)
        .endsWith(DRAWN_ON_THE_PICTURE + "yuv420,settb=1/24,format=nv12[burned_video]");
  }

  @Test
  @DisplayName(
      "Should reshape on the CPU, draw the subtitle on the planar PQ picture and hand hevc_nvenc"
          + " p010 when a profile 5 encode that the GPU could reshape burns in a subtitle")
  void shouldReshapeOnTheCpuAndDrawTheSubtitleOnThePqPictureWhenAProfile5EncodeBurnsIn() {
    var job =
        TranscodeJob.builder()
            .request(request(profile5Encode(DolbyVisionRpuPlacement.AFTER_OWN_PICTURE)).build())
            .videoEncoder("hevc_nvenc")
            .gpuDolbyVisionReshapeVerified(true)
            .build();

    var command = singleCommandOf(job);

    assertThat(command).doesNotContain("-hwaccel");
    assertThat(graphOf(command))
        .contains(
            "scale=-2:1080,format=yuv420p10le,"
                + "tonemapx=t=smpte2084:p=bt2020:m=bt2020:r=tv:format=yuv420p10le,"
                + ON_THE_FRAME_GRID_IN_MICROSECONDS
                + canvasOf("1:3"),
            DRAWN_ON_THE_PICTURE + "yuv420p10,settb=1/24,format=p010le,setparams=");
  }

  @Test
  @DisplayName(
      "Should keep the first audio stream of the subtitle's input in use when the source has one,"
          + " through a copy to the null muxer beside the encode's own video, when an encode burns"
          + " in a subtitle")
  void shouldKeepTheFirstAudioStreamOfTheSubtitlesInputInUseWhenAnEncodeBurnsInASubtitle() {
    var command = commandOf(request(sdrEncode().build()).build(), "libx264");

    assertThat(command).endsWith(subtitleClockOf("0:0", 1)).doesNotContain("1:0");
  }

  @Test
  @DisplayName(
      "Should read the subtitle from a third input and draw it on the held pictures when an"
          + " encode that holds its last frame beside encoded audio burns in a subtitle")
  void shouldReadTheSubtitleFromAThirdInputAndDrawItOnTheHeldPicturesWhenAHeldEncodeBurnsIn() {
    var held = sdrEncode().holdsLastFrameToAdvertisedEnd(true).build();
    var besideEncodedAudio =
        TranscodeDecision.builder()
            .transcodeMode(TranscodeMode.FULL_TRANSCODE)
            .videoCodecFamily("h264")
            .videoDecision(held)
            .audioDecision(ENCODED_AUDIO)
            .subtitleDecision(SubtitleDecisions.EXCLUDED)
            .build();
    var request =
        request(held)
            .transcodeDecision(besideEncodedAudio)
            .advertisedEnd(Optional.of(Duration.ofSeconds(66)))
            .build();

    var command = commandOf(request, "libx264");

    assertThat(command.subList(command.indexOf("-i"), command.indexOf("-map_metadata")))
        .startsWith("-i", SOURCE, "-isync", "0", "-i", SOURCE, "-isync", "0")
        .containsSubsequence(A_MILLION_SECONDS_AHEAD_WITH_ITS_AUDIO_A_SECOND_BEHIND)
        .endsWith("-i", SOURCE)
        .hasSize(14);
    assertThat(command.get(command.lastIndexOf("-filter_complex") + 1))
        .startsWith("[0:0]scale=-2:1080")
        .contains(
            ",fps=24/1:eof_action=pass,tpad=stop=-1:stop_mode=clone,trim=end_pts=1584,"
                + SIZED_BY_THE_FIRST_PICTURE
                + canvasOf("2:3"))
        .endsWith(
            DRAWN_ON_THE_PICTURE
                + "yuv420,settb=1/24[held_video];[filtered_held_audio]anull[held_audio]");
    assertThat(command)
        .doesNotContain("[burned_video]")
        .containsSubsequence(videoInUseOf(1))
        .endsWith(subtitleClockOf("0:0", 2));
  }

  @Test
  @DisplayName(
      "Should read the subtitle from a third input on the source's timeline and draw it on the"
          + " copy's pictures when the worker moves the RPUs of a profile 5 source")
  void shouldReadTheSubtitleFromAThirdInputOnTheSourcesTimelineWhenTheWorkerMovesTheRpus() {
    var job =
        TranscodeJob.builder()
            .request(request(profile5Encode(DolbyVisionRpuPlacement.STARTS_SAMPLE)).build())
            .videoEncoder("libx265")
            .build();

    var pipeline = builder.buildPipeline(job);

    var command =
        assertThat(pipeline)
            .asInstanceOf(InstanceOfAssertFactories.type(FfmpegPipeline.RpuMovingPipe.class))
            .actual()
            .encodeCommand();
    assertThat(command.subList(command.indexOf("pipe:0"), command.indexOf("-map_metadata")))
        .startsWith("pipe:0", "-i", SOURCE, "-isync", "1")
        .containsSubsequence(A_MILLION_SECONDS_AHEAD_WITH_ITS_AUDIO_A_SECOND_BEHIND)
        .endsWith("-i", SOURCE, "-map", "[burned_video]")
        .hasSize(13);
    assertThat(graphOf(command))
        .startsWith("[0:v:0]trim=start=0,")
        .contains(canvasOf("2:3"))
        .endsWith("[burned_video]");
    assertThat(command).endsWith(subtitleClockOf("0:v:0", 2));
  }

  // The canvases of the subtitle stream, moved back by the million seconds that their input counts
  // ahead and by half a frame at 24 frames a second, beside the picture that sizes them.
  private static String canvasOf(String subtitleStream) {
    return "["
        + subtitleStream
        + "]setpts=PTS-1000000020833[burn_in_canvas];[burn_in_canvas][burn_in_size]";
  }

  private static String[] videoInUseOf(int input) {
    return copiedToTheNullMuxer(List.of("-map", input + ":0"));
  }

  private static String[] subtitleClockOf(String decodedVideo, int subtitleInput) {
    return copiedToTheNullMuxer(List.of("-map", decodedVideo, "-map", subtitleInput + ":a:0?"));
  }

  private static String[] copiedToTheNullMuxer(List<String> maps) {
    return Stream.of(maps, List.of("-c", "copy"), NO_SOURCE_METADATA, List.of("-f", "null", "-"))
        .flatMap(List::stream)
        .toArray(String[]::new);
  }

  // The graph that maps the encode's video, which is the command's only graph unless the encode
  // holds its last frame beside encoded audio.
  private static String graphOf(List<String> command) {
    assertThat(command.stream().filter("-filter_complex"::equals)).hasSize(1);
    return command.get(command.indexOf("-filter_complex") + 1);
  }

  private List<String> commandOf(TranscodeRequest request, String encoder) {
    return singleCommandOf(TranscodeJob.builder().request(request).videoEncoder(encoder).build());
  }

  private List<String> singleCommandOf(TranscodeJob job) {
    return assertThat(builder.buildPipeline(job))
        .asInstanceOf(InstanceOfAssertFactories.type(FfmpegPipeline.SingleProcess.class))
        .actual()
        .command();
  }

  private static TranscodeRequest attemptFromSegment6(Duration seekPosition) {
    return request(sdrEncode().build())
        .startSequenceNumber(6)
        .seekPosition(Optional.of(seekPosition))
        .build();
  }

  private static TranscodeRequest.TranscodeRequestBuilder request(VideoDecision.Encode encode) {
    return TranscodeRequest.builder()
        .sessionId(UUID.randomUUID())
        .sourcePath(Path.of(SOURCE))
        .targetSegmentDuration(6)
        .outputFrameRate(Optional.of(new OutputFrameRate(24, 1)))
        .mediaSegmentCount(11)
        .transcodeDecision(decision(encode))
        .encoderPreset(EncoderPreset.FASTER)
        .width(1920)
        .height(1080)
        .bitrate(5_000_000L);
  }

  private static TranscodeDecision decision(VideoDecision.Encode encode) {
    return TranscodeDecision.builder()
        .transcodeMode(TranscodeMode.VIDEO_TRANSCODE)
        .videoCodecFamily("h264")
        .videoDecision(encode)
        .audioDecision(NO_AUDIO)
        .subtitleDecision(SubtitleDecisions.EXCLUDED)
        .build();
  }

  private static VideoDecision.Encode.EncodeBuilder sdrEncode() {
    return VideoDecisionFixtures.encodeBuilder()
        .burnedInSubtitle(Optional.of(new BurnedInSubtitle(SUBTITLE_STREAM)));
  }

  private static VideoDecision.Encode.EncodeBuilder hdrEncode(
      VideoDynamicRange.CompatibleBase base) {
    return VideoDecision.Encode.builder()
        .sourceCodecFamily(Optional.of(CodecFamily.HEVC))
        .sourceDynamicRange(range(base))
        .outputDynamicRange(range(base))
        .codecProfile(VideoCodecProfile.HEVC_MAIN_10)
        .tier(Optional.of(VideoCodecTier.MAIN))
        .level(40)
        .codecString("hvc1.2.4.L120.90")
        .outputPictureFormat(new PictureFormat(10, ChromaSubsampling.CHROMA_420))
        .staticHdrMetadata(staticHdrMetadataOf(base))
        .burnedInSubtitle(Optional.of(new BurnedInSubtitle(SUBTITLE_STREAM)));
  }

  private static VideoDecision.Encode profile5Encode(DolbyVisionRpuPlacement placement) {
    return hdrEncode(VideoDynamicRange.CompatibleBase.PQ)
        .sourcePacketsCarryPresentationTimes(true)
        .sourceDynamicRange(
            new VideoDynamicRange(
                VideoDynamicRange.CompatibleBase.NONE,
                VideoDynamicRange.Presence.ABSENT,
                new VideoDynamicRange.DolbyVision.Present(
                    Optional.empty(), VideoDynamicRange.Presence.PRESENT, placement)))
        .build();
  }

  // A PQ encode carries static HDR metadata: a P3 D65 display of 1000 cd/m² and unknown light
  // levels.
  private static Optional<StaticHdrMetadata> staticHdrMetadataOf(
      VideoDynamicRange.CompatibleBase base) {
    if (base != VideoDynamicRange.CompatibleBase.PQ) {
      return Optional.empty();
    }

    return Optional.of(
        new StaticHdrMetadata(
            PlannedCopyOutput.MasteringDisplay.builder()
                .red(new PlannedCopyOutput.Chromaticity(34000, 16000))
                .green(new PlannedCopyOutput.Chromaticity(13250, 34500))
                .blue(new PlannedCopyOutput.Chromaticity(7500, 3000))
                .whitePoint(new PlannedCopyOutput.Chromaticity(15635, 16450))
                .maxLuminance(10_000_000)
                .minLuminance(1)
                .build(),
            new PlannedCopyOutput.ContentLightLevel(0, 0)));
  }

  private static VideoDynamicRange range(VideoDynamicRange.CompatibleBase base) {
    return new VideoDynamicRange(
        base, VideoDynamicRange.Presence.ABSENT, new VideoDynamicRange.DolbyVision.Absent());
  }

  private static Duration secondsOf(String seconds) {
    return Duration.ofMillis(new BigDecimal(seconds).movePointRight(3).longValueExact());
  }
}
