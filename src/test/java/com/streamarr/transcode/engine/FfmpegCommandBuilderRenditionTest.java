package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("FFmpeg Command Builder Rendition Tests")
class FfmpegCommandBuilderRenditionTest {

  private static final String SOURCE = "/media/movie.mkv";
  private static final Duration ADVERTISED_END = Duration.ofSeconds(60);
  private static final List<String> NOT_AUDIO_OF_INPUT_0 =
      List.of("-map", "-0:s", "-map", "-0:d", "-map", "-0:t", "-map", "-0:disp:attached_pic");

  // libswresample starts its output at first_pts: it writes silence up to a first frame that
  // starts later, and drops the samples of one that starts earlier.
  private static final String PADDED_OR_TRIMMED_TO_ZERO =
      "aresample=async=1:min_comp=0:min_hard_comp=0.01:first_pts=0";
  private static final String AAC_STEREO_ENCODER_INPUT =
      "aformat=sample_fmts=fltp:sample_rates=96000|88200|64000|48000|44100|32000|24000|22050"
          + "|16000|12000|11025|8000|7350:channel_layouts=stereo";
  private static final String AAC_STEREO_INPUT = AAC_STEREO_ENCODER_INPUT + ",";
  private static final List<String> NOT_AUDIO_OF_INPUT_1 =
      List.of("-map", "-1:s", "-map", "-1:d", "-map", "-1:t", "-map", "-1:disp:attached_pic");
  private static final StreamTime MINUS_21_MS = new StreamTime(-21, 1, 1000);
  private static final StreamTime AT_21_MS = new StreamTime(21, 1, 1000);
  private static final StreamTime AT_HALF_A_SECOND = new StreamTime(500, 1, 1000);
  // The first grid point at or after 60 s, counted from -21 ms in AAC frames, as samples.
  private static final String AAC_GRID_POINT_FROM_60_S =
      "60*SR+mod(round(-21*SR/1000)-60*SR,(1024))";
  // A TOC byte names a mono packet of one CELT frame of 2.5 ms (RFC 6716, 3.1), or a packet whose
  // frame count byte follows (code 3).
  private static final int CELT_2_5_MS = 0xE0;
  private static final int NO_FRAMES = 0x03;

  private final FfmpegCommandBuilder builder =
      new FfmpegCommandBuilder("ffmpeg", Duration.ofSeconds(1));

  @Test
  @DisplayName(
      "Should map the video and then each rendition's stream in ascending stream index, and no"
          + " stream that is not audio, when the job names renditions")
  void shouldMapTheVideoThenEachRenditionsStreamInAscendingStreamIndexWhenTheJobNamesRenditions() {
    var cmd = command(TranscodeMode.REMUX, copy(3, "ac3"), copy(1, "aac"));

    assertThat(variantOutput(cmd))
        .containsSequence("-i", SOURCE, "-map", "0:0", "-map", "0:1?", "-map", "0:3?")
        .containsSequence(NOT_AUDIO_OF_INPUT_0)
        .doesNotContain("0:a:0");
    assertThat(cmd).containsOnlyOnce("-i");
  }

  @Test
  @DisplayName(
      "Should copy each copied rendition with options that name its own audio stream of the output"
          + " when the job copies its renditions")
  void shouldCopyEachCopiedRenditionWithOptionsThatNameItsOwnStreamWhenTheJobCopiesItsRenditions() {
    var cmd = command(TranscodeMode.REMUX, copy(1, "aac"), copy(3, "ac3"));

    assertThat(variantOutput(cmd))
        .containsSequence("-c:a:0", "copy", "-bsf:a:0", "aac_adtstoasc", "-b:a:0", "0")
        .containsSequence("-c:a:1", "copy", "-b:a:1", "0")
        .doesNotContain("-c:a", "-b:a", "-bsf:a", "-bsf:a:1");
  }

  @Test
  @DisplayName(
      "Should encode a rendition with the options of the same encode of a variant's audio, naming"
          + " the rendition's own audio stream, when the job encodes a rendition beside a copy")
  void shouldEncodeARenditionWithTheVariantsEncodeOptionsNamingItsOwnStreamWhenTheJobEncodesIt() {
    var stereoAac = encode("aac", "stereo").bitrate(192_000).build();
    var surround = source("eac3", "5.1(side)");
    var variantsAudio =
        variantOutput(
            command(
                decision(TranscodeMode.AUDIO_TRANSCODE)
                    .audioDecision(stereoAac.toBuilder().streamIndex(OptionalInt.of(2)).build())
                    .build(),
                Optional.of(surround)));

    var cmd =
        command(TranscodeMode.AUDIO_TRANSCODE, copy(1, "ac3"), rendition(2, stereoAac, surround));

    assertThat(variantOutput(cmd))
        .containsSequence("-c:a:0", "copy", "-b:a:0", "0")
        .containsSequence("-c:a:1", "aac", "-filter:a:1")
        .containsSequence("-ch_layout:a:1", "stereo", "-b:a:1", "192k")
        .doesNotContain("-c:a", "-af", "-ch_layout", "-b:a");
    assertThat(valueOf(cmd, "-filter:a:1"))
        .as("the variant's filters, before the filters that start the input on the grid")
        .startsWith(valueOf(variantsAudio, "-af") + ",asetpts=");
  }

  @Test
  @DisplayName(
      "Should encode a rendition to its channel count on its own audio stream when the rendition's"
          + " decision names no layout")
  void shouldEncodeARenditionToItsChannelCountOnItsOwnStreamWhenItsDecisionNamesNoLayout() {
    var stereoAac =
        AudioDecision.builder()
            .mode(AudioMode.TRANSCODE)
            .codec("aac")
            .channels(2)
            .bitrate(128_000)
            .build();

    var cmd = command(TranscodeMode.FULL_TRANSCODE, copy(1, "ac3"), rendition(4, stereoAac));

    assertThat(variantOutput(cmd))
        .containsSequence("-c:a:1", "aac", "-ac:a:1", "2", "-b:a:1", "128k")
        .doesNotContain("-ac", "-af");
  }

  @Test
  @DisplayName(
      "Should read every rendition from a second input of the source, which keeps its video in"
          + " use, when the job copies the video and encodes a rendition")
  void shouldReadEveryRenditionFromASecondInputWhenTheJobCopiesTheVideoAndEncodesARendition() {
    var cmd =
        command(
            TranscodeMode.AUDIO_TRANSCODE,
            copy(1, "ac3"),
            rendition(2, encode("aac", "stereo").build(), source("ac3", "5.1(side)")));

    assertThat(variantOutput(cmd))
        .containsSubsequence("-isync", "1", "-i", SOURCE, "-i", SOURCE)
        .containsSequence("-map", "0:0", "-map", "1:1?", "-map", "1:2?", "-map", "-1:s")
        .doesNotContain("0:1?", "0:2?");
    assertThat(cmd)
        .endsWith(
            "-map",
            "1:0",
            "-c",
            "copy",
            "-map_metadata",
            "-1",
            "-map_chapters",
            "-1",
            "-f",
            "null",
            "-");
    assertThat(
            pipeline(
                    request(
                            decisionOf(
                                TranscodeMode.AUDIO_TRANSCODE,
                                copy(1, "ac3"),
                                rendition(
                                    2,
                                    encode("aac", "stereo").build(),
                                    source("ac3", "5.1(side)"))))
                        .build())
                .audioInputReadsAhead())
        .isTrue();
  }

  @Test
  @DisplayName(
      "Should read every rendition from the source's only input when the job encodes the video"
          + " beside an encoded rendition")
  void shouldReadEveryRenditionFromTheOnlyInputWhenTheJobEncodesTheVideoBesideAnEncodedRendition() {
    var cmd =
        command(
            TranscodeMode.FULL_TRANSCODE,
            copy(1, "ac3"),
            rendition(2, encode("aac", "stereo").build(), source("ac3", "5.1(side)")));

    assertThat(cmd).containsOnlyOnce("-i").doesNotContain("-isync", "-filter_complex");
    assertThat(variantOutput(cmd)).containsSequence("-map", "0:0", "-map", "0:1?", "-map", "0:2?");
  }

  @Test
  @DisplayName(
      "Should declare the undetermined language on every rendition's audio stream when the job"
          + " names renditions")
  void shouldDeclareTheUndeterminedLanguageOnEveryRenditionsStreamWhenTheJobNamesRenditions() {
    var cmd = command(TranscodeMode.REMUX, copy(1, "aac"), copy(3, "ac3"));

    assertThat(variantOutput(cmd))
        .containsSequence("-metadata:s:a:0", "language=und")
        .containsSequence("-metadata:s:a:1", "language=und");
  }

  // The muxer writes a TrueHD track only at experimental compliance. -f_strict sets the muxer's
  // compliance alone: -strict would also reach the encoders, and FFmpeg's FLAC encoder writes 32
  // bits at experimental compliance where it otherwise writes 24.
  @Test
  @DisplayName(
      "Should set the muxer alone to experimental compliance when a rendition copies TrueHD beside"
          + " a copy of the video")
  void shouldSetTheMuxerAloneToExperimentalComplianceWhenARenditionCopiesTrueHd() {
    var cmd = command(TranscodeMode.REMUX, copy(1, "truehd"), copy(2, "ac3"));

    assertThat(variantOutput(cmd))
        .containsSequence("-f_strict", "experimental")
        .containsOnlyOnce("-f_strict")
        .doesNotContain("-strict");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("videoCopiesWithoutATrueHdCopy")
  @DisplayName(
      "Should write at unofficial compliance, as a job without renditions does, when no rendition"
          + " copies TrueHD beside a copy of the video")
  void shouldWriteAtUnofficialComplianceWhenNoRenditionCopiesTrueHd(
      String audio, TranscodeDecision decision) {
    var output = variantOutput(command(request(decision).build()));

    assertThat(output).as(audio).containsOnlyOnce("-strict").doesNotContain("-f_strict");
    assertThat(output.subList(output.lastIndexOf("-i") + 2, output.size()))
        .as("MP4 output with %s", audio)
        .containsSequence("-strict", "unofficial");
  }

  private static Stream<Arguments> videoCopiesWithoutATrueHdCopy() {
    return Stream.of(
        Arguments.of(
            "E-AC-3 and AC-3 copies",
            decisionOf(TranscodeMode.REMUX, copy(1, "eac3"), copy(2, "ac3"))),
        Arguments.of(
            "TrueHD encoded to FLAC", decisionOf(TranscodeMode.AUDIO_TRANSCODE, trueHdAsFlac())));
  }

  @Test
  @DisplayName(
      "Should leave compliance unset when the job encodes TrueHD to FLAC beside a video encode")
  void shouldLeaveComplianceUnsetWhenTheJobEncodesTrueHdToFlacBesideAVideoEncode() {
    var cmd = command(TranscodeMode.FULL_TRANSCODE, trueHdAsFlac());

    assertThat(variantOutput(cmd)).doesNotContain("-strict", "-f_strict");
  }

  private static AudioRendition trueHdAsFlac() {
    return rendition(1, encode("flac", "stereo").build(), source("truehd", "stereo"));
  }

  @Test
  @DisplayName(
      "Should set the muxer alone to experimental compliance when the job encodes the video"
          + " beside a rendition that copies TrueHD")
  void shouldSetTheMuxerAloneToExperimentalComplianceWhenTheJobEncodesTheVideoBesideATrueHdCopy() {
    var cmd = command(TranscodeMode.VIDEO_TRANSCODE, copy(1, "truehd"));

    assertThat(variantOutput(cmd))
        .containsSequence("-f_strict", "experimental")
        .doesNotContain("-strict");
  }

  @Test
  @DisplayName(
      "Should pad with silence only the rendition that the job pads when one of two encoded"
          + " renditions pads to the advertised end")
  void shouldPadWithSilenceOnlyTheRenditionThatTheJobPadsWhenOneOfTwoEncodedRenditionsPads() {
    var padded = encode("aac", "stereo").padsWithSilenceToAdvertisedEnd(true).build();
    var plain = encode("aac", "stereo").build();
    var decision =
        decisionOf(
            TranscodeMode.FULL_TRANSCODE,
            rendition(1, padded, source("aac", "stereo")),
            rendition(2, plain, source("aac", "stereo")));

    var cmd = command(request(decision).advertisedEnd(Optional.of(ADVERTISED_END)).build());

    assertThat(valueOf(cmd, "-filter:a:0")).contains(",apad,").endsWith(",atrim=end=61");
    assertThat(valueOf(cmd, "-filter:a:1")).doesNotContain("apad", "atrim");
  }

  @Test
  @DisplayName(
      "Should decode each encoded Dolby Digital rendition without dynamic range compression, and"
          + " name no copied rendition's stream, when the job encodes two of three renditions")
  void shouldDecodeEachEncodedDolbyDigitalRenditionWithoutCompressionWhenTheJobEncodesTwoOfThree() {
    var stereo = encode("aac", "stereo").build();

    var cmd =
        command(
            TranscodeMode.FULL_TRANSCODE,
            copy(1, "ac3"),
            rendition(2, stereo, source("ac3", "5.1(side)")),
            rendition(4, stereo, source("eac3", "5.1(side)")));

    assertThat(cmd.subList(0, cmd.indexOf("-i")))
        .containsSequence("-drc_scale:2", "0", "-target_level:2", "-31")
        .containsSequence("-drc_scale:4", "0", "-target_level:4", "-31")
        .doesNotContain("-drc_scale:1");
  }

  @Test
  @DisplayName(
      "Should set libopus's and FLAC's own options on the audio stream of the rendition that they"
          + " encode when the job encodes an Opus and a FLAC rendition")
  void shouldSetEachEncodersOwnOptionsOnItsRenditionsStreamWhenTheJobEncodesOpusAndFlac() {
    var cmd =
        command(
            TranscodeMode.FULL_TRANSCODE,
            rendition(1, encode("flac", "stereo").build(), source("truehd", "stereo")),
            rendition(2, encode("opus", "5.1").build(), source("truehd", "5.1")));

    assertThat(variantOutput(cmd))
        .containsSequence("-c:a:0", "flac")
        .containsSequence("-frame_size:a:0", "2400")
        .containsSequence("-c:a:1", "libopus")
        .containsSequence("-vbr:a:1", "constrained", "-mapping_family:a:1", "1")
        .doesNotContain("-vbr", "-mapping_family", "-frame_size:a", "-b:a:0");
  }

  @Test
  @DisplayName(
      "Should drop a copied rendition's packets before one segment period before the first segment"
          + " when an attempt from a later segment encodes the video")
  void shouldDropACopiedRenditionsPacketsBeforeOnePeriodBeforeTheFirstSegmentWhenItEncodesVideo() {
    var decision = decisionOf(TranscodeMode.VIDEO_TRANSCODE, copy(1, "aac"), copy(2, "ac3"));

    var cmd =
        command(
            request(decision)
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ofSeconds(57)))
                .build());

    var drop = "noise=drop='eq(st(0,ld(0)+gte(pts*tb,54)*key),0)'";
    assertThat(variantOutput(cmd))
        .containsSequence("-bsf:a:0", drop + ",aac_adtstoasc")
        .containsSequence("-bsf:a:1", drop);
  }

  @Test
  @DisplayName(
      "Should copy every rendition from the source's only input when an encode that holds its last"
          + " frame delivers copied renditions")
  void shouldCopyEveryRenditionFromTheOnlyInputWhenAnEncodeThatHoldsItsLastFrameDeliversCopies() {
    var decision =
        TranscodeDecision.builder()
            .transcodeMode(TranscodeMode.VIDEO_TRANSCODE)
            .videoCodecFamily("h264")
            .videoDecision(
                VideoDecisionFixtures.encodeBuilder().holdsLastFrameToAdvertisedEnd(true).build())
            .audioRenditions(Optional.of(renditions(copy(1, "aac"), copy(2, "ac3"))))
            .subtitleDecision(SubtitleDecisions.EXCLUDED)
            .build();

    var cmd = command(request(decision).advertisedEnd(Optional.of(ADVERTISED_END)).build());

    assertThat(cmd).containsOnlyOnce("-i").doesNotContain("-filter_complex");
    assertThat(variantOutput(cmd))
        .containsSequence("-map", "0:0", "-map", "0:1?", "-map", "0:2?")
        .containsSequence("-c:a:0", "copy")
        .containsSequence("-c:a:1", "copy");
  }

  // ADR 0094: the server holds the last frame of every video encode that has an advertised end.
  // The held encode filters an encoded rendition as an encode that holds no frame does, in a graph
  // of its own that the held video's graph takes in, and copies a copied one from the audio's
  // input. The framecrc reads every rendition's stream from the first input.
  @Test
  @DisplayName(
      "Should map the held video and then each rendition in its order, the encoded one from a graph"
          + " of its own filters and the copied one from the audio's input, when an encode that"
          + " holds its last frame encodes a rendition beside a copied one")
  void shouldMapEachRenditionInItsOrderWhenAnEncodeThatHoldsItsLastFrameEncodesOneBesideACopy() {
    var padded =
        encode("aac", "stereo").bitrate(128_000L).padsWithSilenceToAdvertisedEnd(true).build();
    var encoded = rendition(2, padded, source("aac", "stereo"));
    var unheld = decisionOf(TranscodeMode.FULL_TRANSCODE, copy(1, "aac"), encoded);
    var held = heldDecision(copy(1, "aac"), encoded);

    var unheldFilters = valueOf(command(advertised(unheld)), "-filter:a:1");
    var request = advertised(held);
    var cmd = command(request);

    assertThat(filterGraphs(cmd))
        .hasSize(2)
        .first()
        .isEqualTo(
            "[1:2]" + unheldFilters + "," + AAC_STEREO_ENCODER_INPUT + "[filtered_held_audio_1]");
    assertThat(filterGraphs(cmd).getLast())
        .startsWith("[0:0]")
        .endsWith("[held_video];[filtered_held_audio_1]anull[held_audio_1]");
    var maps =
        new ArrayList<>(List.of("-map", "[held_video]", "-map", "1:1?", "-map", "[held_audio_1]"));
    maps.addAll(NOT_AUDIO_OF_INPUT_1);
    assertThat(variantOutput(cmd))
        .containsSequence("-i", SOURCE, "-isync", "0", "-i", SOURCE)
        .containsSequence(maps)
        .containsSequence("-c:a:0", "copy")
        .containsSequence("-c:a:1", "aac")
        .doesNotContain("-vf", "-filter:a:1", "0:1?", "0:2?");
    assertThat(sourceStreamsOutput(cmd))
        .containsSequence("-map", "0:0", "-map", "0:1?", "-map", "0:2?")
        .containsSequence("-c:a:1", "pcm_f32le");
    assertThat(pipeline(request).audioInputReadsAhead()).isTrue();
  }

  // Each graph ends in its own encoder's input: the encoder and layout that name its rendition's
  // audio stream of the output.
  @Test
  @DisplayName(
      "Should filter each encoded rendition in a graph of its own that ends in its encoder's input,"
          + " and pass each through the held video's graph, when an encode that holds its last"
          + " frame encodes two renditions")
  void shouldFilterEachEncodedRenditionInAGraphOfItsOwnWhenAnEncodeThatHoldsEncodesTwo() {
    var cmd =
        command(
            advertised(
                heldDecision(
                    rendition(1, encode("aac", "stereo").build(), source("aac", "stereo")),
                    rendition(2, encode("ac3", "5.1").build(), source("truehd", "5.1")))));

    var graphs = filterGraphs(cmd);
    assertThat(graphs).hasSize(3);
    assertThat(graphs.get(0))
        .startsWith("[1:1]")
        .endsWith("," + AAC_STEREO_ENCODER_INPUT + "[filtered_held_audio_0]");
    assertThat(graphs.get(1))
        .startsWith("[1:2]")
        .endsWith(
            ",aformat=sample_fmts=fltp:sample_rates=48000|44100|32000:channel_layouts="
                + valueOf(cmd, "-ch_layout:a:1")
                + "[filtered_held_audio_1]");
    assertThat(graphs.get(2))
        .startsWith("[0:0]")
        .endsWith(
            "[held_video];[filtered_held_audio_0]anull[held_audio_0]"
                + ";[filtered_held_audio_1]anull[held_audio_1]");
    assertThat(variantOutput(cmd))
        .containsSequence(
            "-map", "[held_video]", "-map", "[held_audio_0]", "-map", "[held_audio_1]")
        .doesNotContain("-filter:a:0", "-filter:a:1");
  }

  // The subtitle's input follows the source's two inputs, and the held video's graph draws the
  // subtitle from it beside passing on each encoded rendition's graph.
  @Test
  @DisplayName(
      "Should read the subtitle from a third input and filter each encoded rendition in a graph of"
          + " its own when an encode that holds its last frame burns in a subtitle beside encoded"
          + " renditions")
  void shouldReadTheSubtitleFromAThirdInputAndFilterEachRenditionApartWhenAHeldEncodeBurnsIn() {
    var burnsIn =
        VideoDecisionFixtures.encodeBuilder()
            .holdsLastFrameToAdvertisedEnd(true)
            .burnedInSubtitle(Optional.of(new BurnedInSubtitle(3)))
            .build();
    var renditions =
        renditions(
            rendition(1, encode("aac", "stereo").build(), source("aac", "stereo")),
            copy(2, "ac3"),
            rendition(4, encode("ac3", "5.1").build(), source("truehd", "5.1")));
    var decision =
        decision(TranscodeMode.FULL_TRANSCODE)
            .videoDecision(burnsIn)
            .audioRenditions(Optional.of(renditions))
            .build();

    var cmd = command(advertised(decision));

    assertThat(cmd.stream().filter("-i"::equals)).hasSize(3);
    var graphs = filterGraphs(cmd);
    assertThat(graphs).hasSize(3);
    assertThat(graphs.get(0)).startsWith("[1:1]").endsWith("[filtered_held_audio_0]");
    assertThat(graphs.get(1)).startsWith("[1:4]").endsWith("[filtered_held_audio_2]");
    assertThat(graphs.get(2))
        .startsWith("[0:0]")
        .contains("tpad=stop=-1:stop_mode=clone", "[2:3]setpts=")
        .endsWith(
            "[held_video];[filtered_held_audio_0]anull[held_audio_0]"
                + ";[filtered_held_audio_2]anull[held_audio_2]");
    assertThat(variantOutput(cmd))
        .containsSequence(
            "-map", "[held_video]",
            "-map", "[held_audio_0]",
            "-map", "1:2?",
            "-map", "[held_audio_2]")
        .doesNotContain("[burned_video]", "-vf");
    assertThat(cmd)
        .containsSequence("-map", "0:0", "-map", "2:a:0?", "-c", "copy")
        .endsWith("-f", "null", "-");
  }

  // A rendition whose stream the worker did not read may name a stream that is no audio stream.
  // FFmpeg refuses such a stream as a graph's input, so the encode keeps the one input's optional
  // map, as for the variant's own audio, and the producer refuses the output that lacks the sound
  // track.
  @Test
  @DisplayName(
      "Should keep the one input when an encode that holds its last frame encodes a rendition whose"
          + " stream the worker did not read")
  void shouldKeepTheOneInputWhenAnEncodeThatHoldsEncodesARenditionWhoseStreamWasNotRead() {
    var unread =
        AudioDecision.builder()
            .mode(AudioMode.TRANSCODE)
            .codec("aac")
            .channels(2)
            .bitrate(128_000L)
            .build();

    var cmd = command(advertised(heldDecision(copy(1, "aac"), rendition(2, unread))));

    assertThat(cmd).containsOnlyOnce("-i").doesNotContain("-filter_complex");
    assertThat(variantOutput(cmd)).containsSequence("-map", "0:0", "-map", "0:1?", "-map", "0:2?");
  }

  // ADR 0037 (seek): a check's times lie on the attempt's zero-based timeline only when the check
  // reads the streams that the attempt reads, since the timeline's zero is the earliest start among
  // them.
  @ParameterizedTest(name = "{0}")
  @MethodSource("sourceChecks")
  @DisplayName(
      "Should read every rendition's stream beside the video, as the attempt's own command does,"
          + " when a check of the source runs for a job that names renditions")
  void shouldReadEveryRenditionsStreamBesideTheVideoWhenACheckOfTheSourceRunsForARenditionJob(
      SourceCheck check) {
    var decision = decisionOf(TranscodeMode.VIDEO_TRANSCODE, copy(3, "ac3"), copy(1, "aac"));

    var cmd = check.command().apply(builder, decision);

    var chosenStreams = new ArrayList<>(List.of("-map", "0:0", "-map", "0:1?", "-map", "0:3?"));
    chosenStreams.addAll(NOT_AUDIO_OF_INPUT_0);
    assertThat(cmd).containsSequence(chosenStreams);
  }

  static Stream<SourceCheck> sourceChecks() {
    var source = Path.of(SOURCE);
    var position = Duration.ofSeconds(30);
    return Stream.of(
        new SourceCheck(
            "the seek landing check",
            (commands, decision) -> commands.buildSeekLandingCommand(source, decision, position)),
        new SourceCheck(
            "the first picture check",
            (commands, decision) -> commands.buildFirstPictureCommand(source, decision, position)),
        new SourceCheck(
            "the keyframe scan",
            (commands, decision) ->
                commands.buildKeyframeScanCommand(
                    source, decision, position, Duration.ofSeconds(10))));
  }

  /** A command that reads the source before the attempt's own command, for a decision. */
  private record SourceCheck(
      String description,
      BiFunction<FfmpegCommandBuilder, TranscodeDecision, List<String>> command) {

    @Override
    public String toString() {
      return description;
    }
  }

  @Test
  @DisplayName(
      "Should leave a job without renditions its command when another job of the same video names"
          + " renditions")
  void shouldLeaveAJobWithoutRenditionsItsCommandWhenAnotherJobOfTheSameVideoNamesRenditions() {
    var variantsAudio =
        decision(TranscodeMode.REMUX)
            .audioDecision(
                AudioDecision.builder().mode(AudioMode.COPY).codec("aac").channels(2).build())
            .build();

    var cmd = command(variantsAudio, Optional.empty());

    assertThat(cmd)
        .containsSequence("-map", "0:0", "-map", "0:a:0", "-map", "-0:s")
        .containsSequence("-c:a", "copy", "-bsf:a", "aac_adtstoasc", "-b:a", "0")
        .doesNotContain("-c:a:0", "-metadata:s:a:0");
  }

  @Test
  @DisplayName(
      "Should start an encoded rendition's input on the last point at or before its track's first"
          + " sample that puts the encoder's frames on the grid from the copied default track's"
          + " first sample when the attempt encodes from the start")
  void shouldStartAnEncodesInputOnTheGridFromTheCopiedDefaultTracksFirstSampleWhenFromTheStart() {
    var cmd =
        command(
            TranscodeMode.AUDIO_TRANSCODE,
            startingAt(copy(1, "aac"), MINUS_21_MS),
            startingAt(
                rendition(2, encode("aac", "stereo").build(), source("ac3", "stereo")),
                AT_HALF_A_SECOND));

    assertThat(valueOf(cmd, "-filter:a:1"))
        .endsWith(
            ","
                + startingTheInputAt(
                    "round(500*SR/1000)-mod(round(500*SR/1000)-round(-21*SR/1000)+(0),(1024))"));
    assertThat(variantOutput(cmd)).doesNotContain("-filter:a:0");
  }

  // FFmpeg starts an encoder's first frame its delay before the input: a whole frame for AAC, 256
  // samples for AC-3 and E-AC-3, 6.5 ms for libopus, and nothing for FLAC and ALAC. The input of
  // the default track's encode therefore starts the rest of a frame, the encoder's lead, before
  // the track's probed start, which is the grid's own first point.
  @ParameterizedTest(name = "{0} leads by {1} of a frame of {2} samples")
  @CsvSource(
      delimiter = ';',
      value = {
        "aac; 0; 1024",
        "ac3; 1280; 1536",
        "eac3; 1280; 1536",
        "opus; SR*27/2000; SR/50",
        "flac; 0; 2400",
        "alac; 0; 4096"
      })
  @DisplayName(
      "Should start the input of the default track's encode the encoder's lead before the track's"
          + " probed start when the attempt encodes the default track from the start")
  void shouldStartTheDefaultTracksEncodeItsLeadBeforeTheTracksProbedStartWhenFromTheStart(
      String codec, String lead, String frame) {
    var cmd =
        command(
            TranscodeMode.AUDIO_TRANSCODE,
            startingAt(
                rendition(1, encode(codec, "stereo").build(), source("truehd", "stereo")),
                AT_21_MS));

    assertThat(valueOf(cmd, "-filter:a:0"))
        .endsWith(
            ","
                + startingTheInputAt(
                    "round(21*SR/1000)-mod(round(21*SR/1000)-round(21*SR/1000)+(%s),(%s))"
                        .formatted(lead, frame)));
  }

  @Test
  @DisplayName(
      "Should start an encoded rendition's input whole frames and the encoder's lead before the"
          + " first grid point at or after the first segment's start when an attempt starts at a"
          + " later segment")
  void shouldStartAnEncodesInputWholeFramesBeforeTheFirstGridPointWhenAnAttemptStartsLater() {
    var decision =
        decisionOf(
            TranscodeMode.FULL_TRANSCODE,
            startingAt(copy(1, "aac"), MINUS_21_MS),
            startingAt(
                rendition(2, encode("aac", "stereo").build(), source("ac3", "stereo")),
                AT_HALF_A_SECOND),
            startingAt(
                rendition(3, encode("ac3", "stereo").build(), source("aac", "stereo")),
                AT_HALF_A_SECOND));

    var cmd =
        command(
            request(decision)
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ofSeconds(57)))
                .build());

    assertThat(valueOf(cmd, "-filter:a:1"))
        .as("AAC: no lead, and the whole frames within the 2 s from 1 s after the seek")
        .endsWith(
            "," + startingTheInputAt(AAC_GRID_POINT_FROM_60_S + "-(0)-floor(2*SR/(1024))*(1024)"))
        .doesNotContain("atrim");
    assertThat(valueOf(cmd, "-filter:a:2"))
        .as("AC-3: a lead of 1,280 samples before frames of 1,536")
        .endsWith(
            ","
                + startingTheInputAt(
                    "60*SR+mod(round(-21*SR/1000)-60*SR,(1536))"
                        + "-(1280)-max(0,floor((2*SR-(1280))/(1536)))*(1536)"));
  }

  // The first segment's start, 852,852 ticks of 90 kHz, lies 42,852 ticks past 9 s.
  @Test
  @DisplayName(
      "Should count the first grid point from the first sample at or after the first segment's"
          + " exact start when that start falls between two samples")
  void shouldCountTheFirstGridPointFromTheFirstSampleAtOrAfterAnExactStartBetweenTwoSamples() {
    var decision =
        decisionOf(
            TranscodeMode.FULL_TRANSCODE,
            startingAt(
                rendition(1, encode("aac", "stereo").build(), source("ac3", "stereo")), AT_21_MS));

    var cmd =
        command(
            request(decision)
                .exactSegmentStarts(
                    Optional.of(new ExactSegmentStarts(List.of(0L, 312_312L, 852_852L), 1, 90_000)))
                .mediaSegmentCount(3)
                .startSequenceNumber(2)
                .seekPosition(Optional.of(Duration.ZERO))
                .build());

    var start = "(9*SR+ceil(42852*SR/90000))";
    assertThat(valueOf(cmd, "-filter:a:0"))
        .endsWith(
            ","
                + startingTheInputAt(
                    start
                        + "+mod(round(21*SR/1000)-"
                        + start
                        + ",(1024))-(0)-floor(6*SR/(1024))*(1024)"));
  }

  @Test
  @DisplayName(
      "Should pad an encoded rendition on its grid with silence up to one second past the"
          + " advertised end when the job pads the rendition")
  void shouldPadAnEncodedRenditionOnItsGridToPastTheAdvertisedEndWhenTheJobPadsIt() {
    var padded = encode("aac", "stereo").padsWithSilenceToAdvertisedEnd(true).build();
    var decision =
        decisionOf(
            TranscodeMode.FULL_TRANSCODE,
            startingAt(rendition(1, padded, source("ac3", "stereo")), AT_21_MS));
    var fromTheStart = request(decision).advertisedEnd(Optional.of(ADVERTISED_END));
    var fromSegment9 =
        request(decision)
            .advertisedEnd(Optional.of(ADVERTISED_END))
            .startSequenceNumber(9)
            .seekPosition(Optional.of(Duration.ofSeconds(51)));

    var first = valueOf(command(fromTheStart.build()), "-filter:a:0");
    var later = valueOf(command(fromSegment9.build()), "-filter:a:0");

    // Silence that follows no sample carries no time, and starts where the input starts.
    var silence = "apad,asetpts='if(isnan(PTS),N/SR/TB,PTS)',";
    var theStart = "round(21*SR/1000)-mod(round(21*SR/1000)-round(21*SR/1000)+(0),(1024))";
    assertThat(first)
        .endsWith(
            ",asetpts='PTS-round(("
                + theStart
                + ")/SR/TB)',"
                + silence
                + PADDED_OR_TRIMMED_TO_ZERO
                + ",asetpts='PTS+round(("
                + theStart
                + ")/SR/TB)',atrim=end=61");
    assertThat(later)
        .contains("'," + silence + PADDED_OR_TRIMMED_TO_ZERO + ",asetpts='PTS+round((54*SR+")
        .endsWith(",atrim=end=61")
        .doesNotContain("atrim=start");
  }

  @Test
  @DisplayName(
      "Should convert an encoded rendition to its encoder's input before the filters that start"
          + " it on the grid when its decision names no layout")
  void shouldConvertToTheEncodersInputBeforeTheGridsFiltersWhenTheDecisionNamesNoLayout() {
    var toStereo =
        AudioDecision.builder()
            .mode(AudioMode.TRANSCODE)
            .codec("aac")
            .channels(2)
            .bitrate(128_000L)
            .build();

    var cmd =
        command(
            TranscodeMode.AUDIO_TRANSCODE, startingAt(rendition(1, toStereo), AT_HALF_A_SECOND));

    assertThat(valueOf(cmd, "-filter:a:0"))
        .isEqualTo(
            AAC_STEREO_INPUT
                + startingTheInputAt(
                    "round(500*SR/1000)-mod(round(500*SR/1000)-round(500*SR/1000)+(0),(1024))"));
  }

  // The grid then counts from media time zero, which every attempt of every variant shares.
  @Test
  @DisplayName(
      "Should count each encoded rendition's grid from media time zero when the worker read no"
          + " first sample of the default track")
  void shouldCountEachEncodedRenditionsGridFromMediaTimeZeroWhenTheDefaultTrackHasNoFirstSample() {
    var decision =
        decisionOf(
            TranscodeMode.FULL_TRANSCODE,
            copy(1, "aac"),
            startingAt(
                rendition(2, encode("aac", "stereo").build(), source("ac3", "stereo")),
                AT_HALF_A_SECOND),
            rendition(3, encode("ac3", "stereo").build(), source("aac", "stereo")));

    var fromTheStart = command(request(decision).build());
    var fromSegment10 =
        command(
            request(decision)
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ofSeconds(57)))
                .build());

    assertThat(valueOf(fromTheStart, "-filter:a:1"))
        .as("a track that starts at 500 ms, from the start")
        .endsWith(
            ","
                + startingTheInputAt(
                    "round(500*SR/1000)-mod(round(500*SR/1000)-round(0*SR/1)+(0),(1024))"));
    assertThat(valueOf(fromTheStart, "-filter:a:2"))
        .as("a track without a first sample of its own, from the start")
        .endsWith(
            ","
                + startingTheInputAt(
                    "round(0*SR/1)-mod(round(0*SR/1)-round(0*SR/1)+(1280),(1536))"));
    assertThat(valueOf(fromSegment10, "-filter:a:1"))
        .as("the first grid point at or after 60 s, from segment 10")
        .endsWith(
            ","
                + startingTheInputAt(
                    "60*SR+mod(round(0*SR/1)-60*SR,(1024))-(0)-floor(2*SR/(1024))*(1024)"))
        .doesNotContain("atrim");
    assertThat(valueOf(fromSegment10, "-filter:a:2"))
        .contains("60*SR+mod(round(0*SR/1)-60*SR,(1536))")
        .doesNotContain("atrim");
  }

  // The encode then writes silence from the grid's origin up to the track's first decoded sample.
  @Test
  @DisplayName(
      "Should start an encoded rendition's input at the default track's first sample when the"
          + " worker read no first sample of the rendition's own track")
  void shouldStartAnEncodesInputAtTheDefaultTracksFirstSampleWhenItsOwnTrackHasNoFirstSample() {
    var decision =
        decisionOf(
            TranscodeMode.FULL_TRANSCODE,
            startingAt(copy(1, "aac"), MINUS_21_MS),
            rendition(2, encode("aac", "stereo").build(), source("ac3", "stereo")));

    var fromTheStart = command(request(decision).build());
    var fromSegment10 =
        command(
            request(decision)
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ofSeconds(57)))
                .build());

    assertThat(valueOf(fromTheStart, "-filter:a:1"))
        .endsWith(
            ","
                + startingTheInputAt(
                    "round(-21*SR/1000)-mod(round(-21*SR/1000)-round(-21*SR/1000)+(0),(1024))"));
    assertThat(valueOf(fromSegment10, "-filter:a:1"))
        .as("the grid of the attempt from the start")
        .endsWith(
            "," + startingTheInputAt(AAC_GRID_POINT_FROM_60_S + "-(0)-floor(2*SR/(1024))*(1024)"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("defaultTracksFromBeforeZero")
  @DisplayName(
      "Should count an encoded rendition's grid from the first sample that every attempt keeps of"
          + " the default track when that track's first packet starts before zero")
  void shouldCountAnEncodesGridFromTheDefaultTracksFirstKeptSampleWhenItStartsBeforeZero(
      String track, AudioRendition defaultTrack, String origin) {
    var encode = rendition(2, encode("aac", "stereo").build(), source("ac3", "stereo"));
    var decision =
        decisionOf(
            TranscodeMode.AUDIO_TRANSCODE, defaultTrack, startingAt(encode, AT_HALF_A_SECOND));

    var cmd = command(request(decision).build());

    assertThat(valueOf(cmd, "-filter:a:1"))
        .as(track)
        .contains("round(500*SR/1000)-" + origin + "+(");
  }

  // A copy's first packet 21 ms before zero starts 1,008 samples of 48 kHz before zero. The copied
  // AAC track's next packet then starts at 16, AC-3's at 528 and TrueHD's at 32. FFmpeg's MP4 muxer
  // writes each E-AC-3 sample with six audio blocks, 1,536 samples, whatever each frame holds.
  private static Stream<Arguments> defaultTracksFromBeforeZero() {
    var aac = trackWithFrames("aac", new TrackFrames(new StreamTime(0, 1, 1000), 1024, 1024));
    var ac3 = trackWithFrames("ac3", new TrackFrames(new StreamTime(0, 1, 1000), 1280, 1536));
    var trueHd = trackWithFrames("truehd", new TrackFrames(new StreamTime(0, 1, 1000), 40, 40));
    var eac3InFramesOfOneBlock =
        trackWithFrames("eac3", new TrackFrames(new StreamTime(0, 1, 1000), 256, 256));
    var oneBlockBeforeZero = new StreamTime(-256, 1, 48_000);
    var beforeZero = new StreamTime(-200, 1, 48_000);
    return Stream.of(
        Arguments.of(
            "a copied AAC track whose packets hold 1,024 samples",
            startingAt(copy(1, aac), MINUS_21_MS),
            "round(16*SR/48000)"),
        Arguments.of(
            "a copied E-AC-3 track whose frames hold one audio block, six to each MP4 sample",
            startingAt(copy(1, eac3InFramesOfOneBlock), oneBlockBeforeZero),
            "round(1280*SR/48000)"),
        Arguments.of(
            "a copied E-AC-3 track whose frames the worker did not read",
            startingAt(copy(1, source("eac3", "stereo")), oneBlockBeforeZero),
            "round(1280*SR/48000)"),
        Arguments.of(
            "a copied AC-3 track whose frames hold 1,536 samples",
            startingAt(copy(1, ac3), MINUS_21_MS),
            "round(528*SR/48000)"),
        Arguments.of(
            "a copied TrueHD track whose access units hold 40 samples",
            startingAt(copy(1, trueHd), MINUS_21_MS),
            "round(32*SR/48000)"),
        Arguments.of(
            "a copied Opus track whose packets of 2.5 ms start 200 samples before zero",
            startingAt(copy(1, opusWithPackets(CELT_2_5_MS, CELT_2_5_MS)), beforeZero),
            "round(40*SR/48000)"),
        Arguments.of(
            "a copied Opus track whose packets that the worker read end before zero",
            startingAt(copy(1, opusWithPackets(CELT_2_5_MS)), beforeZero),
            "round(-200*SR/48000)"),
        Arguments.of(
            "a copied Opus track with a packet that the producer's reader refuses",
            startingAt(copy(1, opusWithPackets(NO_FRAMES)), beforeZero),
            "round(-200*SR/48000)"),
        Arguments.of(
            "a copied AC-3 track whose frames the worker did not read",
            startingAt(copy(1, source("ac3", "stereo")), MINUS_21_MS),
            "round(-21*SR/1000)"),
        Arguments.of(
            "a copied AAC track whose sample rate the worker did not read",
            startingAt(
                copy(1, aac.toBuilder().sampleRate(OptionalInt.empty()).build()), MINUS_21_MS),
            "round(-21*SR/1000)"),
        Arguments.of(
            "a copied AAC track whose first packet starts at zero",
            startingAt(copy(1, aac), new StreamTime(0, 1, 1000)),
            "round(0*SR/1000)"),
        Arguments.of(
            "an encoded AAC track, which keeps its first sample",
            startingAt(rendition(1, encode("aac", "stereo").build(), aac), MINUS_21_MS),
            "round(-21*SR/1000)"));
  }

  // Matroska rounds each packet's time to the millisecond, a coarser step than a sample at 48 kHz.
  // FFmpeg's decoder can give a frame its packet's rounded time, so a decoded frame can start a few
  // samples off the frames that the worker read of the track. A bound lasts a tick and a sample.
  @ParameterizedTest(name = "{0}")
  @MethodSource("placedFrames")
  @DisplayName(
      "Should place each decoded frame of an encoded rendition on its track's frames before any"
          + " other filter when the worker read the track's frames")
  void shouldPlaceEachDecodedFrameOnItsTracksFramesBeforeAnyOtherFilterWhenTheWorkerReadThem(
      PlacedTrack placed) {
    var rendition = rendition(2, encode("flac", "stereo").build(), placed.track());
    var decision =
        decisionOf(
            TranscodeMode.AUDIO_TRANSCODE,
            startingAt(copy(1, "aac"), MINUS_21_MS),
            startingAt(rendition, AT_HALF_A_SECOND));

    var cmd = command(request(decision).startSequenceNumber(placed.startSequenceNumber()).build());

    assertThat(valueOf(cmd, "-filter:a:1"))
        .as(placed.name())
        .startsWith(placed.placement() + ",aresample=");
  }

  // A decoded track's first frame lacks the samples of the encoder's delay: 312 for Opus, and 256
  // for AC-3.
  private static Stream<PlacedTrack> placedFrames() {
    var aac = trackWithFrames("aac", new TrackFrames(AT_HALF_A_SECOND, 1024, 1024));
    var aacPlacement = placedOnTheTracksFrames("(round(500*SR/1000)+1024)", 1024, "1*SR/1000+1");
    return Stream.of(
        PlacedTrack.builder()
            .name("an attempt from the start")
            .track(aac)
            .startSequenceNumber(0)
            .placement(aacPlacement)
            .build(),
        fromSegment10("an attempt from segment 10", aac).placement(aacPlacement).build(),
        fromSegment10(
                "Opus, whose frames of 960 samples follow a first frame of 648",
                trackWithFrames("opus", new TrackFrames(new StreamTime(501, 1, 1000), 648, 960)))
            .placement(placedOnTheTracksFrames("(round(501*SR/1000)+648)", 960, "1*SR/1000+1"))
            .build(),
        fromSegment10(
                "AC-3 whose first frame starts before the source",
                trackWithFrames("ac3", new TrackFrames(MINUS_21_MS, 1280, 1536)))
            .placement(placedOnTheTracksFrames("(round(-21*SR/1000)+1280)", 1536, "1*SR/1000+1"))
            .build(),
        fromSegment10(
                "a track whose ticks last 2 ms",
                trackWithFrames("aac", new TrackFrames(new StreamTime(250, 2, 1000), 1024, 1024)))
            .placement(placedOnTheTracksFrames("(round(500*SR/1000)+1024)", 1024, "2*SR/1000+1"))
            .build(),
        fromSegment10(
                "a track whose 99-sample frames last longer than two bounds of 49 samples",
                trackWithFrames("pcm_s16le", new TrackFrames(AT_HALF_A_SECOND, 99, 99)))
            .placement(placedOnTheTracksFrames("(round(500*SR/1000)+99)", 99, "1*SR/1000+1"))
            .build());
  }

  private static PlacedTrack.PlacedTrackBuilder fromSegment10(String name, SourceAudio track) {
    return PlacedTrack.builder().name(name).track(track).startSequenceNumber(10);
  }

  @Builder
  private record PlacedTrack(
      String name, SourceAudio track, int startSequenceNumber, String placement) {

    @Override
    public String toString() {
      return name;
    }
  }

  @Test
  @DisplayName(
      "Should place each decoded frame of an encoded rendition on its track's frames before the"
          + " conversion to the encoder's input when the decision names no layout")
  void
      shouldPlaceEachDecodedFrameBeforeTheConversionToTheEncodersInputWhenTheDecisionNamesNoLayout() {
    var alac = trackWithFrames("alac", new TrackFrames(AT_HALF_A_SECOND, 4096, 4096));
    var decision =
        decisionOf(
            TranscodeMode.AUDIO_TRANSCODE,
            startingAt(copy(1, "aac"), MINUS_21_MS),
            startingAt(rendition(2, flacToTwoChannels(), alac), AT_HALF_A_SECOND));

    var cmd = command(request(decision).startSequenceNumber(10).build());

    assertThat(valueOf(cmd, "-filter:a:1"))
        .startsWith(
            placedOnTheTracksFrames("(round(500*SR/1000)+4096)", 4096, "1*SR/1000+1")
                + ",aformat=");
  }

  // An encode of the video seeks to a keyframe and decodes the audio from there untrimmed.
  @Test
  @DisplayName(
      "Should place each decoded frame of an encoded rendition on its track's frames when an"
          + " attempt of a full transcode seeks to a keyframe")
  void shouldPlaceEachDecodedFrameOnItsTracksFramesWhenAFullTranscodesAttemptSeeksToAKeyframe() {
    var opus = trackWithFrames("opus", new TrackFrames(new StreamTime(501, 1, 1000), 648, 960));
    var decision =
        decisionOf(
            TranscodeMode.FULL_TRANSCODE,
            startingAt(copy(1, "aac"), MINUS_21_MS),
            startingAt(rendition(2, encode("aac", "stereo").build(), opus), AT_HALF_A_SECOND));

    var cmd =
        command(
            request(decision)
                .startSequenceNumber(10)
                .seekPosition(Optional.of(Duration.ofSeconds(57)))
                .build());

    assertThat(cmd).contains("-noaccurate_seek");
    assertThat(valueOf(cmd, "-filter:a:1"))
        .startsWith(placedOnTheTracksFrames("(round(501*SR/1000)+648)", 960, "1*SR/1000+1") + ",");
  }

  @Test
  @DisplayName(
      "Should leave each decoded frame of an encoded rendition at its decoded time when the worker"
          + " did not read the rendition's track")
  void shouldLeaveEachDecodedFrameAtItsDecodedTimeWhenTheWorkerDidNotReadTheRenditionsTrack() {
    var aacToTwoChannels =
        AudioDecision.builder()
            .mode(AudioMode.TRANSCODE)
            .codec("aac")
            .channels(2)
            .bitrate(128_000L)
            .build();
    var decision =
        decisionOf(
            TranscodeMode.AUDIO_TRANSCODE,
            startingAt(copy(1, "aac"), MINUS_21_MS),
            startingAt(rendition(2, aacToTwoChannels), AT_HALF_A_SECOND));

    var cmd = command(request(decision).startSequenceNumber(10).build());

    assertThat(valueOf(cmd, "-filter:a:1"))
        .as("the filters of an encode that starts with its conversion to the encoder's input")
        .startsWith("aformat=");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("framesThatStay")
  @DisplayName(
      "Should leave each decoded frame of an encoded rendition at its decoded time when the worker"
          + " read no frames or no sample rate of the track, the track's ticks last no longer than"
          + " a sample, its frames last no longer than two bounds, or the track is Vorbis")
  void shouldLeaveEachDecodedFrameAtItsDecodedTimeWhenTheWorkerCannotPlaceTheTracksFrames(
      String name, SourceAudio track) {
    var decision =
        decisionOf(
            TranscodeMode.AUDIO_TRANSCODE,
            startingAt(copy(1, "aac"), MINUS_21_MS),
            startingAt(rendition(2, encode("aac", "stereo").build(), track), AT_HALF_A_SECOND));

    var cmd = command(request(decision).startSequenceNumber(10).build());

    assertThat(valueOf(cmd, "-filter:a:1")).as("the filters of %s", name).startsWith("aresample=");
  }

  // A bound lasts a tick and a sample: 49 samples for a tick of 1 ms at 48 kHz.
  private static Stream<Arguments> framesThatStay() {
    var withoutRate =
        SourceAudio.builder()
            .codec("alac")
            .channels(2)
            .channelLayout(Optional.of("stereo"))
            .frames(Optional.of(new TrackFrames(AT_HALF_A_SECOND, 4096, 4096)));
    return Stream.of(
        Arguments.of("a track whose frames the worker did not read", source("alac", "stereo")),
        Arguments.of(
            "a track whose ticks count samples",
            trackWithFrames(
                "alac", new TrackFrames(new StreamTime(24_000, 1, 48_000), 4096, 4096))),
        Arguments.of(
            "a track whose ticks count 90 kHz",
            trackWithFrames(
                "alac", new TrackFrames(new StreamTime(45_000, 1, 90_000), 4096, 4096))),
        Arguments.of(
            "TrueHD, whose 40-sample frames last less than two bounds",
            trackWithFrames("truehd", new TrackFrames(AT_HALF_A_SECOND, 40, 40))),
        Arguments.of(
            "a track whose 98-sample frames last two bounds",
            trackWithFrames("pcm_s16le", new TrackFrames(AT_HALF_A_SECOND, 98, 98))),
        Arguments.of(
            "a track whose ticks of 20 ms last longer than its 576-sample MP3 frames",
            trackWithFrames("mp3", new TrackFrames(new StreamTime(25, 1, 50), 576, 576))),
        Arguments.of(
            "Vorbis, whose encoder changes the frames' length after the frames that the worker"
                + " read",
            trackWithFrames("vorbis", new TrackFrames(AT_HALF_A_SECOND, 576, 1024))),
        Arguments.of("a track without a sample rate", withoutRate.build()));
  }

  @ParameterizedTest(name = "{0} Hz")
  @CsvSource({"44100, 2205", "48000, 2400", "96000, 4800"})
  @DisplayName(
      "Should encode FLAC frames of a twentieth of a second on the rendition's grid when a"
          + " rendition's FLAC encode names no layout and the worker read the track's sample rate")
  void shouldEncodeFlacFramesOfATwentiethOfASecondWhenARenditionsFlacEncodeNamesNoLayout(
      int sampleRate, String frame) {
    var track =
        SourceAudio.builder()
            .codec("truehd")
            .channels(2)
            .sampleRate(OptionalInt.of(sampleRate))
            .build();

    var cmd =
        command(
            TranscodeMode.AUDIO_TRANSCODE,
            startingAt(rendition(1, flacToTwoChannels(), track), AT_21_MS));

    assertThat(variantOutput(cmd))
        .containsSequence("-c:a:0", "flac", "-ac:a:0", "2")
        .containsSequence("-frame_size:a:0", frame)
        .doesNotContain("-frame_size:a", "-ch_layout:a:0");
    assertThat(valueOf(cmd, "-filter:a:0"))
        .endsWith(
            ","
                + startingTheInputAt(
                    "round(21*SR/1000)-mod(round(21*SR/1000)-round(21*SR/1000)+(0),(%s))"
                        .formatted(frame)));
  }

  @Test
  @DisplayName(
      "Should leave FLAC's encoder its own frames when a job without renditions encodes its"
          + " audio to FLAC without naming a layout")
  void shouldLeaveFlacsEncoderItsOwnFramesWhenAJobWithoutRenditionsEncodesFlacWithoutALayout() {
    var track =
        SourceAudio.builder().codec("truehd").channels(2).sampleRate(OptionalInt.of(48_000));

    var cmd =
        command(
            decision(TranscodeMode.AUDIO_TRANSCODE).audioDecision(flacToTwoChannels()).build(),
            Optional.of(track.build()));

    assertThat(variantOutput(cmd))
        .containsSequence("-c:a", "flac", "-ac", "2")
        .doesNotContain("-frame_size:a");
  }

  @Test
  @DisplayName(
      "Should add no filter to an encoded rendition from the start when the worker does not know"
          + " the frames of the rendition's encoder")
  void shouldAddNoFilterToAnEncodeFromTheStartWhenTheWorkerDoesNotKnowTheEncodersFrames() {
    var toMp3 =
        AudioDecision.builder()
            .mode(AudioMode.TRANSCODE)
            .codec("libmp3lame")
            .channels(2)
            .bitrate(128_000L)
            .build();

    var cmd =
        command(TranscodeMode.AUDIO_TRANSCODE, startingAt(rendition(1, toMp3), AT_HALF_A_SECOND));

    assertThat(variantOutput(cmd))
        .containsSequence("-c:a:0", "libmp3lame")
        .doesNotContain("-filter:a:0");
  }

  // The worker reads where each rendition's track ends from the framecrc, as it reads where the
  // audio of a variant ends. A copy that encodes a rendition reads its audio from a second input.
  @ParameterizedTest(name = "{0} from input {1}")
  @CsvSource({"AUDIO_TRANSCODE, 1", "FULL_TRANSCODE, 0"})
  @DisplayName(
      "Should map each rendition's stream to the framecrc after the video, and decode to PCM each"
          + " rendition that the job encodes, when the job names renditions")
  void shouldMapEachRenditionsStreamToTheFramecrcAndDecodeEachThatTheJobEncodes(
      TranscodeMode mode, int audioInput) {
    var stereoAac = encode("aac", "stereo").build();

    var cmd =
        command(
            mode,
            copy(1, "ac3"),
            rendition(2, stereoAac, source("ac3", "5.1(side)")),
            copy(4, "eac3"),
            rendition(5, stereoAac, source("eac3", "5.1(side)")));

    var audio = audioInput + ":";
    assertThat(sourceStreamsOutput(cmd))
        .containsExactly(
            "-map",
            "0:0",
            "-map",
            audio + "1?",
            "-map",
            audio + "2?",
            "-map",
            audio + "4?",
            "-map",
            audio + "5?",
            "-map",
            "-" + audio + "s",
            "-map",
            "-" + audio + "d",
            "-map",
            "-" + audio + "t",
            "-map",
            "-" + audio + "disp:attached_pic",
            "-c",
            "copy",
            "-copypriorss",
            "1",
            "-c:a:1",
            "pcm_f32le",
            "-c:a:3",
            "pcm_f32le",
            "-map_metadata",
            "-1",
            "-map_chapters",
            "-1",
            "-f",
            "framecrc",
            "-flush_packets",
            "1",
            "pipe:2");
  }

  @Test
  @DisplayName(
      "Should copy each rendition's stream to the framecrc and decode none when the job copies"
          + " every rendition")
  void shouldCopyEachRenditionsStreamToTheFramecrcAndDecodeNoneWhenTheJobCopiesEveryRendition() {
    var cmd = command(TranscodeMode.REMUX, copy(1, "aac"), copy(3, "ac3"));

    assertThat(sourceStreamsOutput(cmd))
        .startsWith("-map", "0:0", "-map", "0:1?", "-map", "0:3?")
        .containsSequence(NOT_AUDIO_OF_INPUT_0)
        .containsSequence("-c", "copy", "-copypriorss", "1", "-map_metadata")
        .doesNotContain("pcm_f32le");
  }

  @Test
  @DisplayName(
      "Should hold the video and every rendition in the framecrc when the job names more than 99"
          + " renditions")
  void shouldHoldTheVideoAndEveryRenditionInTheFramecrcWhenTheJobNamesMoreThan99Renditions() {
    var stereoAac = encode("aac", "stereo").build();
    var renditions =
        IntStream.rangeClosed(1, 120)
            .mapToObj(streamIndex -> rendition(streamIndex, stereoAac, source("ac3", "stereo")))
            .toArray(AudioRendition[]::new);

    var framecrc = sourceStreamsOutput(command(TranscodeMode.FULL_TRANSCODE, renditions));

    assertThat(framecrc.stream().filter(argument -> argument.matches("0:\\d+\\??")))
        .hasSize(121)
        .endsWith("0:120?");
    assertThat(framecrc)
        .containsSubsequence("-c:a:0", "pcm_f32le", "-c:a:119", "pcm_f32le")
        .doesNotContain("-c:a:120");
  }

  @Test
  @DisplayName("Should use playback's dither when a FLAC scan quantizes floating-point samples")
  void shouldUsePlaybacksDitherWhenAFlacScanQuantizesFloatingPointSamples() {
    var audio =
        encode("flac", "stereo")
            .outputBitDepth(OptionalInt.of(16))
            .outputSampleRate(OptionalInt.of(48000))
            .build();
    var track =
        startingAt(rendition(1, audio, source("aac", "stereo")), new StreamTime(0, 1, 1000));
    var request =
        request(decisionOf(TranscodeMode.AUDIO_TRANSCODE, track))
            .exactSegmentStarts(Optional.of(new ExactSegmentStarts(List.of(0L, 6L), 1, 1)))
            .build();

    var playback = valueOf(variantOutput(command(request)), "-filter:a:0");
    var scan = valueOf(new FlacScan(request, 1, BigDecimal.ZERO).getArguments(), "-filter:a:0");

    assertThat(playback).contains("dither_method=triangular");
    assertThat(scan).isEqualTo(playback);
  }

  @Test
  @DisplayName("Should seek on the normalized timeline when a FLAC chunk starts after preroll")
  void shouldSeekOnTheNormalizedTimelineWhenAFlacChunkStartsAfterPreroll() {
    var audio =
        encode("flac", "mono")
            .outputBitDepth(OptionalInt.of(16))
            .outputSampleRate(OptionalInt.of(48000))
            .build();
    var track =
        startingAt(rendition(1, audio, source("alac", "mono")), new StreamTime(0, 1, 48000));
    var later =
        request(decisionOf(TranscodeMode.AUDIO_TRANSCODE, track))
            .targetSegmentDuration(3)
            .startSequenceNumber(1)
            .exactSegmentStarts(Optional.of(new ExactSegmentStarts(List.of(0L, 8660L), 1, 1000)))
            .build();

    var scan = new FlacScan(later, 1, BigDecimal.valueOf(2)).getArguments();

    assertThat(scan)
        .containsSubsequence("-copyts", "-seek_timestamp", "1", "-ss", "5.66", "-i")
        .doesNotContain("-start_at_zero");
  }

  private List<String> command(TranscodeMode mode, AudioRendition... renditions) {
    return command(request(decisionOf(mode, renditions)).build());
  }

  private List<String> command(TranscodeDecision decision, Optional<SourceAudio> sourceAudio) {
    return command(request(decision).sourceAudio(sourceAudio).build());
  }

  private List<String> command(TranscodeRequest request) {
    return pipeline(request).command();
  }

  private FfmpegPipeline.SingleProcess pipeline(TranscodeRequest request) {
    var encoder = request.transcodeDecision().transcodeMode().encodesVideo() ? "libx264" : "copy";
    var job = TranscodeJob.builder().request(request).videoEncoder(encoder).build();
    return assertThat(builder.buildPipeline(job))
        .asInstanceOf(InstanceOfAssertFactories.type(FfmpegPipeline.SingleProcess.class))
        .actual();
  }

  // The renditions beside an encode that holds its last frame.
  private static TranscodeDecision heldDecision(AudioRendition... renditions) {
    return decision(TranscodeMode.FULL_TRANSCODE)
        .videoDecision(
            VideoDecisionFixtures.encodeBuilder().holdsLastFrameToAdvertisedEnd(true).build())
        .audioRenditions(Optional.of(renditions(renditions)))
        .build();
  }

  private static TranscodeRequest advertised(TranscodeDecision decision) {
    return request(decision).advertisedEnd(Optional.of(ADVERTISED_END)).build();
  }

  private static List<String> filterGraphs(List<String> cmd) {
    return IntStream.range(0, cmd.size() - 1)
        .filter(index -> cmd.get(index).equals("-filter_complex"))
        .mapToObj(index -> cmd.get(index + 1))
        .toList();
  }

  // The command's second output: the framecrc of the chosen source streams on standard error.
  private static List<String> sourceStreamsOutput(List<String> cmd) {
    return cmd.subList(cmd.indexOf("pipe:1") + 1, cmd.indexOf("pipe:2") + 1);
  }

  // The command up to its first output, the fragmented MP4 of the variant and its renditions.
  private static List<String> variantOutput(List<String> cmd) {
    return cmd.subList(0, cmd.indexOf("pipe:1") + 1);
  }

  private static String valueOf(List<String> cmd, String option) {
    assertThat(cmd).containsOnlyOnce(option);
    return cmd.get(cmd.indexOf(option) + 1);
  }

  private static TranscodeDecision decisionOf(TranscodeMode mode, AudioRendition... renditions) {
    return decision(mode).audioRenditions(Optional.of(renditions(renditions))).build();
  }

  // Renditions whose default track is the first one named.
  private static AudioRenditions renditions(AudioRendition... renditions) {
    return AudioRenditions.builder()
        .renditions(List.of(renditions))
        .defaultTrackStreamIndex(renditions[0].streamIndex())
        .build();
  }

  private static TranscodeDecision.TranscodeDecisionBuilder decision(TranscodeMode mode) {
    return TranscodeDecision.builder()
        .transcodeMode(mode)
        .videoCodecFamily("h264")
        .videoDecision(VideoDecisionFixtures.forMode(mode))
        .subtitleDecision(SubtitleDecisions.EXCLUDED);
  }

  private static TranscodeRequest.TranscodeRequestBuilder request(TranscodeDecision decision) {
    return TranscodeRequest.builder()
        .sessionId(UUID.randomUUID())
        .sourcePath(Path.of(SOURCE))
        .targetSegmentDuration(6)
        .outputFrameRate(Optional.of(new OutputFrameRate(24_000, 1001)))
        .mediaSegmentCount(11)
        .transcodeDecision(decision)
        .encoderPreset(EncoderPreset.FASTER)
        .width(1920)
        .height(1080)
        .bitrate(5_000_000L);
  }

  private static AudioRendition copy(int streamIndex, String codec) {
    var copy = AudioDecision.builder().mode(AudioMode.COPY).codec(codec).channels(2).build();
    return rendition(streamIndex, copy);
  }

  private static AudioRendition copy(int streamIndex, SourceAudio source) {
    var copy =
        AudioDecision.builder()
            .mode(AudioMode.COPY)
            .codec(source.codec())
            .channels(source.channels())
            .build();
    return rendition(streamIndex, copy, source);
  }

  private static AudioRendition rendition(int streamIndex, AudioDecision decision) {
    return AudioRendition.builder().streamIndex(streamIndex).decision(decision).build();
  }

  private static AudioRendition rendition(
      int streamIndex, AudioDecision decision, SourceAudio source) {
    return AudioRendition.builder()
        .streamIndex(streamIndex)
        .decision(decision)
        .sourceAudio(Optional.of(source))
        .build();
  }

  // The rendition with the first sample that the worker read of its track.
  private static AudioRendition startingAt(AudioRendition rendition, StreamTime firstSample) {
    return AudioRendition.builder()
        .streamIndex(rendition.streamIndex())
        .decision(rendition.decision())
        .sourceAudio(rendition.sourceAudio())
        .firstSample(Optional.of(firstSample))
        .build();
  }

  // Returns the filter that moves each decoded frame onto its track's frames. The track's frames
  // start at the end of its first frame and follow one another the step apart. A decoded frame
  // moves by the distance from its boundary to the nearest of the track's frame boundaries, when
  // that distance lies within the bound. The filter rounds the distance to a whole sample before
  // comparing the distance with the bound. The boundary is the end of the first decoded frame, and
  // the start of every later decoded frame.
  private static String placedOnTheTracksFrames(String firstFrameEnd, int step, String bound) {
    var boundary = "PTS*TB*SR+if(eq(N,0),NB_SAMPLES,0)";
    var distance =
        firstFrameEnd
            + "+round(("
            + boundary
            + "-"
            + firstFrameEnd
            + ")/"
            + step
            + ")*"
            + step
            + "-("
            + boundary
            + ")";
    return "asetpts='PTS+if(lte(abs(st(1,round("
        + distance
        + "))),"
        + bound
        + "),round(ld(1)/SR/TB),0)'";
  }

  // The filters that start an encoder's input at the sample that the expression of SR gives.
  private static String startingTheInputAt(String sample) {
    return "asetpts='PTS-round(("
        + sample
        + ")/SR/TB)',"
        + PADDED_OR_TRIMMED_TO_ZERO
        + ",asetpts='PTS+round(("
        + sample
        + ")/SR/TB)'";
  }

  private static AudioDecision.AudioDecisionBuilder encode(String codec, String layout) {
    var named = SpeakerLayout.named(layout);
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec(codec)
        .channels(named.channelCount())
        .bitrate(448_000)
        .channelLayout(Optional.of(named));
  }

  // A FLAC encode to two channels that names no layout.
  private static AudioDecision flacToTwoChannels() {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec("flac")
        .channels(2)
        .bitrate(128_000L)
        .build();
  }

  private static SourceAudio trackWithFrames(String codec, TrackFrames frames) {
    return SourceAudio.builder()
        .codec(codec)
        .channels(2)
        .channelLayout(Optional.of("stereo"))
        .sampleRate(OptionalInt.of(48_000))
        .frames(Optional.of(frames))
        .build();
  }

  private static SourceAudio opusWithPackets(int... tocBytes) {
    return SourceAudio.builder()
        .codec("opus")
        .channels(2)
        .channelLayout(Optional.of("stereo"))
        .sampleRate(OptionalInt.of(48_000))
        .firstPackets(
            IntStream.of(tocBytes)
                .mapToObj(toc -> ByteBuffer.wrap(new byte[] {(byte) toc, 0}).asReadOnlyBuffer())
                .toList())
        .build();
  }

  private static SourceAudio source(String codec, String layout) {
    return SourceAudio.builder()
        .codec(codec)
        .channels(SpeakerLayout.named(layout).channelCount())
        .channelLayout(Optional.of(layout))
        .sampleRate(OptionalInt.of(48_000))
        .build();
  }
}
