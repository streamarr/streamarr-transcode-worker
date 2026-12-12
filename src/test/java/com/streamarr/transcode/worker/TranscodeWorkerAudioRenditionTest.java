package com.streamarr.transcode.worker;

import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engine;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.startVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.stopVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import build.buf.gen.streamarr.transcode.v1.AudioChannelLayout;
import build.buf.gen.streamarr.transcode.v1.AudioDecision;
import build.buf.gen.streamarr.transcode.v1.AudioFeature;
import build.buf.gen.streamarr.transcode.v1.AudioMode;
import build.buf.gen.streamarr.transcode.v1.AudioRendition;
import build.buf.gen.streamarr.transcode.v1.AudioRenditions;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest.EventCase;
import build.buf.gen.streamarr.transcode.v1.Fraction;
import build.buf.gen.streamarr.transcode.v1.JobAttemptFailure;
import build.buf.gen.streamarr.transcode.v1.SegmentContentType;
import build.buf.gen.streamarr.transcode.v1.SegmentUploadMetadata;
import build.buf.gen.streamarr.transcode.v1.SegmentUploadMetadata.ContentCase;
import build.buf.gen.streamarr.transcode.v1.SourceEndedEarly;
import build.buf.gen.streamarr.transcode.v1.SourceStreamEnd;
import build.buf.gen.streamarr.transcode.v1.SourceStreamWithoutSamples;
import build.buf.gen.streamarr.transcode.v1.TranscodeMode;
import build.buf.gen.streamarr.transcode.v1.Uuid;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.engine.RenditionOutputs;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.fixtures.Mp4Samples;
import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.probe.ProbeCommand;
import com.streamarr.transcode.probe.ProbeCommand.ProbeTool;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import com.streamarr.transcode.worker.support.SilentFfprobe;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.ObjectMapper;

/**
 * A job that delivers its audio as renditions (streamarr/streamarr-server#503): the worker writes
 * each rendition as its own decision says and uploads each rendition's segments under the source
 * stream index of its track.
 */
@Tag("UnitTest")
@DisplayName("Transcode Worker Audio Rendition Tests")
class TranscodeWorkerAudioRenditionTest {

  private static final Duration EVENT_LIMIT = Duration.ofSeconds(10);

  // The pinned ffprobe's description of AC-3 5.1 in Matroska, as the source's stream 2.
  private static final String AC3_SIDE_SURROUND =
      """
      {"streams":[{"index":2,"codec_name":"ac3","codec_type":"audio","sample_fmt":"fltp",
        "sample_rate":"48000","channels":6,"channel_layout":"5.1(side)","bits_per_sample":0}]}
      """;

  // The pinned ffprobe's description of 96 kHz 24-bit stereo FLAC in Matroska, as stream 4.
  private static final String HI_RES_FLAC =
      """
      {"streams":[{"index":4,"codec_name":"flac","codec_type":"audio","sample_fmt":"s32",
        "sample_rate":"96000","channels":2,"channel_layout":"stereo","bits_per_raw_sample":"24"}]}
      """;

  // The pinned ffprobe's description of 44.1 kHz 16-bit stereo FLAC in Matroska, as stream 2.
  private static final String CD_FLAC =
      """
      {"streams":[{"index":2,"codec_name":"flac","codec_type":"audio","sample_fmt":"s16",
        "sample_rate":"44100","channels":2,"channel_layout":"stereo","bits_per_raw_sample":"16"}]}
      """;

  // The pinned ffprobe's description, within its own read limits, of a 44.1 kHz AAC track of an
  // MPEG-TS source whose first packet comes 12 s after the source's start, as stream 2.
  private static final String LATE_AAC_WITHOUT_A_RATE =
      """
      {"streams":[{"index":2,"codec_name":"aac","codec_type":"audio","sample_rate":"0",
        "channels":0,"bits_per_sample":0}]}
      """;

  // The pinned ffprobe's description of the same track within the read limits of a probe.
  private static final String LATE_AAC =
      """
      {"streams":[{"index":2,"codec_name":"aac","profile":"LC","codec_type":"audio",
        "sample_fmt":"fltp","sample_rate":"44100","channels":1,"channel_layout":"mono",
        "bits_per_sample":0}]}
      """;

  private static final String SUBTITLE =
      """
      {"streams":[{"index":2,"codec_name":"subrip","codec_type":"subtitle"}]}
      """;

  // The pinned FFmpeg's ashowinfo line for an AC-3 frame that signals Lo/Ro levels.
  private static final String AC3_LEVELS =
      "[Parsed_ashowinfo_0 @ 0x1]   side data - downmix: preferred downmix type - unknown Mix"
          + " levels: center 0.594604 (0.707107 ltrt) - surround 0.500000 (0.707107 ltrt) - lfe"
          + " 0.000000\n";

  // The pinned ffprobe's answer to the read of an audio stream's first packet, here at 0 in a
  // container that starts at 0.
  private static final String FIRST_PACKET_AT_ZERO = firstPacket(0, "1/48000");

  // The pinned ffprobe decodes these first eight frames of Opus stereo in Matroska, from a track
  // that starts 0.5 s late.
  private static final String OPUS_FRAMES =
      """
      [{"pts":501,"nb_samples":648},{"pts":514,"nb_samples":960},{"pts":534,"nb_samples":960},
        {"pts":554,"nb_samples":960},{"pts":574,"nb_samples":960},{"pts":594,"nb_samples":960},
        {"pts":614,"nb_samples":960},{"pts":634,"nb_samples":960}]""";

  // The pinned ffprobe prints this for the read of a Matroska AAC track's facts and first frames.
  // The track's first packet, at -21 ms, holds the encoder's priming, and the decoder drops that
  // packet's samples.
  private static final String AAC_FROM_BEFORE_ZERO =
      """
      {"frames":[{"pts":0,"nb_samples":1024},{"pts":21,"nb_samples":1024},
          {"pts":43,"nb_samples":1024},{"pts":64,"nb_samples":1024},{"pts":85,"nb_samples":1024},
          {"pts":107,"nb_samples":1024},{"pts":128,"nb_samples":1024}],
        "streams":[{"index":1,"codec_name":"aac","profile":"LC","codec_type":"audio",
          "sample_fmt":"fltp","sample_rate":"48000","channels":1,"channel_layout":"mono",
          "bits_per_sample":0,"initial_padding":1024,"time_base":"1/1000","start_pts":0,
          "start_time":"0.000000"}]}
      """;

  // The pinned ffprobe prints this for the read of a Matroska E-AC-3 track's facts. The track's
  // first packet starts at -5 ms.
  private static final String EAC3_FACTS =
      """
      {"streams":[{"index":1,"codec_name":"eac3","codec_type":"audio","sample_fmt":"fltp",
          "sample_rate":"48000","channels":2,"channel_layout":"stereo","bits_per_sample":0,
          "initial_padding":256,"time_base":"1/1000","start_pts":0,"start_time":"0.000000"}]}
      """;

  private static final String FIRST_PACKET_ONLY = "%+#1";
  // Each TOC byte names a mono packet of one CELT frame of 5 or 20 ms (RFC 6716, 3.1).
  private static final int CELT_5_MS = 0xE8;
  private static final int CELT_20_MS = 0xF8;
  private static final String STARTS_AT_ZERO = starts("matroska,webm", "0.000000", Map.of());
  private static final String STREAM_2_STARTS_AT_HALF_A_SECOND =
      starts("matroska,webm", "0.000000", Map.of(1, "0.000000", 2, "0.500000"));

  @TempDir Path tempDir;

  private final ScriptedWorkerRuntime runtime = new ScriptedWorkerRuntime();
  private final List<ProbeCommand> probeCommands = new CopyOnWriteArrayList<>();
  private final List<TranscodeWorker> workers = new ArrayList<>();
  private final List<SilentFfprobe> silentFfprobes = new ArrayList<>();

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(tempDir.resolve("movie.mkv"), "media");
  }

  @AfterEach
  void tearDown() {
    workers.forEach(TranscodeWorker::close);
    silentFfprobes.forEach(SilentFfprobe::close);
  }

  @Test
  @DisplayName("Should advertise audio renditions when the worker registers")
  void shouldAdvertiseAudioRenditionsWhenTheWorkerRegisters() throws Exception {
    var connection = connect(worker(ScriptedProcessLauncher.running(), ffprobeAnswering(Map.of())));

    assertThat(connection.registration().getCapabilities().getAudioFeaturesList())
        .containsExactly(AudioFeature.AUDIO_FEATURE_RENDITIONS);
  }

  @Test
  @DisplayName(
      "Should map the video and each rendition's stream in ascending stream index, and no audio"
          + " for the variant, when the job copies its renditions")
  void shouldMapTheVideoAndEachRenditionsStreamInAscendingOrderWhenTheJobCopiesItsRenditions()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(2, copied("aac"))
            .putRenditionsByStreamIndex(1, copied("ac3"))
            .setDefaultTrackStreamIndex(2);
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_REMUX, renditions).build();

    var connection = start(launcher, ffprobeAnswering(Map.of()), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(launcher.command(fromProto(job.getJobAttemptId())))
        .containsSequence("-map", "0:0", "-map", "0:1?", "-map", "0:2?")
        .containsSequence("-c:a:0", "copy")
        .containsSequence("-c:a:1", "copy")
        .doesNotContain("-c:a", "0:a:0");
  }

  @Test
  @DisplayName(
      "Should start FFmpeg with its muxer at experimental compliance when a rendition of the job"
          + " copies a TrueHD track")
  void shouldStartFfmpegWithItsMuxerAtExperimentalComplianceWhenARenditionCopiesATrueHdTrack()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copied("truehd"))
            .setDefaultTrackStreamIndex(1);
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_REMUX, renditions).build();

    var connection = start(launcher, ffprobeAnswering(Map.of()), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(launcher.command(fromProto(job.getJobAttemptId())))
        .containsSequence("-f_strict", "experimental")
        .doesNotContain("-strict");
  }

  @Test
  @DisplayName(
      "Should encode the rendition whose decision encodes and copy the other when the job's"
          + " renditions differ")
  void shouldEncodeTheRenditionWhoseDecisionEncodesAndCopyTheOtherWhenTheJobsRenditionsDiffer()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(3, copied("ac3"))
            .putRenditionsByStreamIndex(1, renditionOf(encoded("aac")))
            .setDefaultTrackStreamIndex(3);
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditions).build();

    var connection = start(launcher, ffprobeAnswering(Map.of()), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(launcher.command(fromProto(job.getJobAttemptId())))
        .containsSequence("-map", "1:1?", "-map", "1:3?")
        .containsSequence("-c:a:0", "aac", "-ac:a:0", "2", "-b:a:0", "128k")
        .containsSequence("-c:a:1", "copy");
    assertThat(probeCommands)
        .as("nothing of stream 1, whose encode names no layout")
        .filteredOn(TranscodeWorkerAudioRenditionTest::selectsAStream)
        .extracting(TranscodeWorkerAudioRenditionTest::selectedStreamOf)
        .containsExactly("3");
  }

  @Test
  @DisplayName(
      "Should take a rendition's stream from its key when its decision names another stream")
  void shouldTakeARenditionsStreamFromItsKeyWhenItsDecisionNamesAnotherStream() throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var decision = copied("aac").getDecision().toBuilder().setStreamIndex(9);
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(2, renditionOf(decision))
            .setDefaultTrackStreamIndex(2);
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_REMUX, renditions).build();

    var connection = start(launcher, ffprobeAnswering(Map.of()), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(launcher.command(fromProto(job.getJobAttemptId())))
        .containsSequence("-map", "0:0", "-map", "0:2?")
        .doesNotContain("0:9?", "0:9");
  }

  @Test
  @DisplayName(
      "Should read each encoded rendition's stream and its first decoded frames in one ffprobe run"
          + " before FFmpeg, and of a copied rendition's only the first packet, when the encoded"
          + " renditions name their layouts")
  void shouldReadEachEncodedRenditionsStreamBeforeFfmpegWhenTheEncodedRenditionsNameTheirLayouts()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var stereoAac = encoded("aac").setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    var stereoFlac =
        encoded("flac").setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(4, renditionOf(stereoFlac))
            .putRenditionsByStreamIndex(1, copied("aac"))
            .putRenditionsByStreamIndex(2, renditionOf(stereoAac))
            .setDefaultTrackStreamIndex(1);
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditions).build();
    var ffprobe = ffprobeAnswering(Map.of("2", AC3_SIDE_SURROUND, "4", HI_RES_FLAC));

    var connection = start(launcher, ffprobe, job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertReadsThroughStream4();
    assertThat(launcher.command(fromProto(job.getJobAttemptId())))
        .containsSubsequence("-drc_scale:2", "0", "-target_level:2", "-31", "-i")
        .containsSequence("-map", "1:1?", "-map", "1:2?", "-map", "1:4?")
        .containsSequence("-c:a:0", "copy")
        .containsSequence("-ch_layout:a:1", "stereo")
        .containsSequence("-frame_size:a:2", "4800");
  }

  @Test
  @DisplayName(
      "Should pad with silence the rendition whose decision pads when the job carries the"
          + " advertised end")
  void shouldPadWithSilenceTheRenditionWhoseDecisionPadsWhenTheJobCarriesTheAdvertisedEnd()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var padded = renditionOf(encoded("aac").setPadWithSilenceToAdvertisedEnd(true));
    var job =
        withAdvertisedEnd(jobWithStream2As(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, padded));

    var connection = start(launcher, ffprobeAnswering(Map.of()), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    var command = launcher.command(fromProto(job.getJobAttemptId()));
    assertThat(command).containsOnlyOnce("-filter:a:1").doesNotContain("-filter:a:0", "-af");
    assertThat(command.get(command.indexOf("-filter:a:1") + 1)).contains("apad");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("jobsThatBreakARenditionRule")
  @DisplayName(
      "Should refuse the job as an invalid specification and start no FFmpeg when it breaks a rule"
          + " of the contract for audio renditions")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenItBreaksARuleForAudioRenditions(
      String description, VariantJob job) throws Exception {
    var launcher = ScriptedProcessLauncher.running();

    var connection = start(launcher, ffprobeAnswering(Map.of("2", AC3_SIDE_SURROUND)), job);

    assertFailedAs(connection, JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  static Stream<Arguments> jobsThatBreakARenditionRule() {
    var remux = TranscodeMode.TRANSCODE_MODE_REMUX;
    var audioEncode = TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE;
    var oneCopy = AudioRenditions.newBuilder().putRenditionsByStreamIndex(1, copied("aac"));
    var none = AudioDecision.newBuilder().setMode(AudioMode.AUDIO_MODE_NONE);
    var paddedCopy = copied("aac").getDecision().toBuilder().setPadWithSilenceToAdvertisedEnd(true);
    var sixChannelStereo =
        encoded("aac")
            .setChannels(6)
            .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    return Stream.of(
        Arguments.of(
            "no rendition",
            renditionJob(remux, AudioRenditions.newBuilder().setDefaultTrackStreamIndex(1))
                .build()),
        Arguments.of("no default track", renditionJob(remux, oneCopy.clone()).build()),
        Arguments.of(
            "a default track that is no rendition",
            renditionJob(remux, oneCopy.clone().setDefaultTrackStreamIndex(2)).build()),
        Arguments.of(
            "a stream index past a signed 32-bit value",
            renditionJob(
                    remux,
                    AudioRenditions.newBuilder()
                        .putRenditionsByStreamIndex(-1, copied("aac"))
                        .setDefaultTrackStreamIndex(-1))
                .build()),
        Arguments.of(
            "a rendition without a decision",
            jobWithStream2As(remux, AudioRendition.getDefaultInstance())),
        Arguments.of(
            "a rendition whose decision carries no audio",
            jobWithStream2As(remux, renditionOf(none))),
        Arguments.of(
            "an encoded rendition under a mode that names no audio encode",
            jobWithStream2As(remux, renditionOf(encoded("aac")))),
        Arguments.of(
            "only copies under a mode that names an audio encode",
            jobWithStream2As(audioEncode, copied("ac3"))),
        Arguments.of(
            "a copied rendition that pads with silence",
            withAdvertisedEnd(jobWithStream2As(remux, renditionOf(paddedCopy)))),
        Arguments.of(
            "an encoded rendition that pads with silence without an advertised end",
            jobWithStream2As(
                audioEncode, renditionOf(encoded("aac").setPadWithSilenceToAdvertisedEnd(true)))),
        Arguments.of(
            "an encoded rendition whose layout has another channel count",
            jobWithStream2As(audioEncode, renditionOf(sixChannelStereo))));
  }

  @Test
  @DisplayName(
      "Should refuse the job as an invalid specification and start no FFmpeg when the stream of an"
          + " encoded rendition is not an audio stream")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenAnEncodedRenditionsStreamIsNotAnAudioStream()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();

    var connection = start(launcher, ffprobeAnswering(Map.of("2", SUBTITLE)), stereoEncodeJob());

    assertFailedAs(connection, JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName(
      "Should fail the attempt at startup and start no FFmpeg when ffprobe cannot read the stream"
          + " of an encoded rendition")
  void shouldFailTheAttemptAtStartupWhenFfprobeCannotReadAnEncodedRenditionsStream()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var failing =
        new FfprobeExecutor(
            new ObjectMapper(),
            _ -> ScriptedProcess.builder().output(new byte[0]).exitCode(1).build());

    var connection = start(launcher, failing, stereoEncodeJob());

    assertFailedAs(connection, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName(
      "Should fail at startup, read no later stream and start no FFmpeg when ffprobe cannot read"
          + " the second of three streams that a job's encoded renditions name")
  void shouldFailAtStartupAndReadNoLaterStreamWhenFfprobeCannotReadTheSecondOfThreeStreams()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var ffprobe =
        ffprobeReadingStream4With(
            () -> ScriptedProcess.builder().output(new byte[0]).exitCode(1).build());

    var connection = start(launcher, ffprobe, threeStereoEncodesJob());

    assertFailedAs(connection, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
    assertReadsThroughStream4();
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName(
      "Should report the attempt stopped, end ffprobe and start no FFmpeg when a stop arrives while"
          + " ffprobe reads the stream of a later rendition")
  void shouldReportTheAttemptStoppedAndEndFfprobeWhenAStopArrivesWhileFfprobeReadsALaterStream()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var blocked = silentFfprobe();
    var job = threeStereoEncodesJob();
    var connection = connect(worker(launcher, ffprobeReadingStream4With(blocked::launch)));
    startVariant(connection, job);
    blocked.awaitLaunched();

    stopVariant(connection, job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STOPPED);
    blocked.awaitKilled();
    assertReadsThroughStream4();
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName(
      "Should end ffprobe and start no FFmpeg when the session ends while ffprobe reads the stream"
          + " of a later rendition")
  void shouldEndFfprobeAndStartNoFfmpegWhenTheSessionEndsWhileFfprobeReadsALaterStream()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var blocked = silentFfprobe();
    var connection = connect(worker(launcher, ffprobeReadingStream4With(blocked::launch)));
    startVariant(connection, threeStereoEncodesJob());
    blocked.awaitLaunched();

    connection.fail("control connection lost while ffprobe reads a rendition's stream");

    // The default read timeout is 30 s, so only the session's end can kill ffprobe this soon.
    blocked.awaitKilled();
    assertReadsThroughStream4();
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName(
      "Should fail the attempt at startup, end ffprobe and start no FFmpeg when the read of a later"
          + " rendition's stream outlasts the audio stream read timeout")
  void shouldFailTheAttemptAtStartupAndEndFfprobeWhenALaterStreamsReadOutlastsTheReadTimeout()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var blocked = silentFfprobe();
    // One timeout bounds all of a job's reads: the read of stream 2 has a second to finish in.
    var configuration =
        workerConfigurationBuilder()
            .availableSlots(2)
            .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, tempDir))
            .audioStreamReadTimeout(Duration.ofSeconds(1))
            .build();
    var worker =
        worker(launcher, ffprobeReadingStream4With(blocked::launch)).configuration(configuration);
    var connection = connect(worker);

    startVariant(connection, threeStereoEncodesJob());
    blocked.awaitLaunched();

    await()
        .atMost(EVENT_LIMIT)
        .untilAsserted(
            () -> assertFailedAs(connection, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED));
    blocked.awaitKilled();
    assertReadsThroughStream4();
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName(
      "Should upload each rendition's segments under the source stream index of its track, without"
          + " a content type, media duration or production time, when the job names renditions")
  void shouldUploadEachRenditionsSegmentsUnderItsSourceStreamIndexWhenTheJobNamesRenditions()
      throws Exception {
    var job = twoCopiedRenditionsOfOneSecondSegments();

    var connection = start(writingTwoSecondsOfTwoSoundTracks(), ffprobeAnswering(Map.of()), job);

    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    assertThat(connection.uploads())
        .extracting(TranscodeWorkerAudioRenditionTest::placeOf)
        .startsWith("init.mp4", "2/init.mp4", "5/init.mp4")
        .containsExactlyInAnyOrder(
            "init.mp4",
            "2/init.mp4",
            "5/init.mp4",
            "segment0.m4s",
            "2/segment0.m4s",
            "5/segment0.m4s",
            "segment1.m4s",
            "2/segment1.m4s",
            "5/segment1.m4s");
    assertThat(renditionUploadsOf(connection))
        .hasSize(6)
        .allSatisfy(
            metadata -> {
              assertThat(metadata.getContentCase()).isEqualTo(ContentCase.AUDIO_RENDITION_SEGMENT);
              assertThat(metadata.hasMediaDuration()).isFalse();
              assertThat(metadata.hasProductionTime()).isFalse();
              assertThat(metadata.getJobAttemptId()).isEqualTo(job.getJobAttemptId());
              assertThat(metadata.getVariantLabel()).isEqualTo(job.getVariant().getVariantLabel());
            });
    assertThat(connection.uploads())
        .allSatisfy(
            upload ->
                assertThat(upload.metadata().getContentLengthBytes())
                    .isEqualTo(upload.content().length));
  }

  @Test
  @DisplayName(
      "Should upload the variant's segments as video, with a media duration and production time on"
          + " each media segment, when the job names renditions")
  void shouldUploadTheVariantsSegmentsAsVideoWithTheirTimingWhenTheJobNamesRenditions()
      throws Exception {
    var job = twoCopiedRenditionsOfOneSecondSegments();

    var connection = start(writingTwoSecondsOfTwoSoundTracks(), ffprobeAnswering(Map.of()), job);

    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    var variantUploads =
        connection.uploads().stream()
            .map(ScriptedWorkerRuntime.UploadCall::metadata)
            .filter(metadata -> !metadata.hasAudioRenditionSegment())
            .toList();
    assertThat(variantUploads)
        .extracting(SegmentUploadMetadata::getSegmentName)
        .containsExactly("init.mp4", "segment0.m4s", "segment1.m4s");
    assertThat(variantUploads)
        .allSatisfy(
            metadata ->
                assertThat(metadata.getContentType())
                    .isEqualTo(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4));
    assertThat(variantUploads.subList(1, 3))
        .allSatisfy(
            metadata -> {
              assertThat(metadata.hasMediaDuration()).isTrue();
              assertThat(metadata.hasProductionTime()).isTrue();
            });
  }

  // The job advertises four segments of 1 s and FFmpeg writes two, so the variant's last segment,
  // 1, ends at 2 s. The last packet of stream 1 and the last decoded samples of stream 2 both run
  // from 1.99 s to 2.022 s. The producer places the copied rendition's packet whole in the segment
  // that holds its start, and the encode converts the other rendition's samples over their whole
  // duration.
  @Test
  @DisplayName(
      "Should report each rendition's stream end, and after the last segment only the rendition"
          + " that the job encodes, when the last sample of each track crosses that segment's end")
  void shouldReportEachRenditionsEndAndOnlyTheEncodedOneAfterTheLastSegmentWhenBothCrossItsEnd()
      throws Exception {
    var job = aacEncodeOfStream2BesideTheCopiedDefaultTrack().toBuilder();
    job.getExecutionBuilder().setMediaSegmentCount(4);
    var launcher =
        new ScriptedProcessLauncher(
            _ ->
                ScriptedProcess.builder()
                    .output(RenditionOutputs.videoWithSoundTracks(2, 2))
                    .stderr(
                        """
                        Stream mapping:
                          Stream #0:0 -> #0:0 (copy)
                          Stream #1:1 -> #0:1 (copy)
                          Stream #1:2 -> #0:2 (ac3 (native) -> aac (native))
                          Stream #0:0 -> #1:0 (copy)
                          Stream #1:1 -> #1:1 (copy)
                          Stream #1:2 -> #1:2 (ac3 (native) -> pcm_f32le (native))
                        #tb 0: 1/1000
                        #tb 1: 1/1000
                        #tb 2: 1/48000
                        0, 1000, 1000, 1000, 1000, 0x0a1b2c3d
                        1, 1990, 1990, 32, 300, 0x0a1b2c3d
                        2, 95520, 95520, 1536, 12288, 0x0a1b2c3d
                        """)
                    .build());

    var connection = start(launcher, ffprobeAnsweringFirstPackets(Map.of()), job.build());

    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    var completed = connection.events().getLast().getJobAttemptCompleted();
    assertThat(completed.getSourceEndedEarly())
        .isEqualTo(
            SourceEndedEarly.newBuilder()
                .setLastSegmentWithSourceMedia(1)
                .addStreamIndexesWithMediaAfterLastSegment(2)
                .build());
    assertThat(completed.getStreamEndsList())
        .containsExactly(
            streamEnd(0, Duration.ofSeconds(2)),
            streamEnd(1, Duration.ofMillis(2_022)),
            streamEnd(2, Duration.ofMillis(2_022)));
  }

  @Test
  @DisplayName(
      "Should fail the attempt as a stream without samples, naming the stream and the first"
          + " segment's start, when the attempt reads no sample of a track that its rendition does"
          + " not pad")
  void shouldFailAsAStreamWithoutSamplesWhenTheAttemptReadsNoSampleOfAnUnpaddedRenditionsTrack()
      throws Exception {
    var connection =
        start(
            writingAFramecrcWithoutASampleOfStream2(),
            ffprobeAnsweringFirstPackets(Map.of()),
            aacEncodeOfStream2BesideTheCopiedDefaultTrack());

    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
    var failed = connection.events().getLast().getJobAttemptFailed();
    assertThat(failed.getFailure())
        .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_STREAM_WITHOUT_SAMPLES);
    assertThat(failed.getStreamsWithoutSamplesList())
        .containsExactly(streamWithoutSamples(2, Duration.ZERO));
  }

  @Test
  @DisplayName(
      "Should complete the attempt and list the stream without samples from the first segment's"
          + " start when the attempt reads no sample of a track that its rendition pads")
  void shouldCompleteAndListTheStreamWhenTheAttemptReadsNoSampleOfATrackThatItsRenditionPads()
      throws Exception {
    var padded = renditionOf(encoded("aac").setPadWithSilenceToAdvertisedEnd(true));
    var job =
        withAdvertisedEnd(jobWithStream2As(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, padded));

    var connection =
        start(
            writingAFramecrcWithoutASampleOfStream2(), ffprobeAnsweringFirstPackets(Map.of()), job);

    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    assertThat(
            connection.events().getLast().getJobAttemptCompleted().getStreamsWithoutSamplesList())
        .containsExactly(streamWithoutSamples(2, Duration.ZERO));
  }

  // The attempt starts at segment 1, whose exact start lies at 240,240 ticks of 1/24,000 s, at
  // 10.01 s.
  @Test
  @DisplayName(
      "Should fail the attempt as a stream without samples, naming each stream and the first"
          + " segment's start, when the attempt reads no sample of two tracks that it does not pad")
  void shouldFailNamingEachStreamWithoutSamplesWhenTheAttemptReadsNoSampleOfTwoUnpaddedTracks()
      throws Exception {
    var job = jobWithStreams2And4As(renditionOf(encoded("aac"))).toBuilder();
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(10)
        .setMediaSegmentCount(3)
        .addAllSegmentStartTicks(List.of(0L, 240_240L, 480_480L))
        .setSegmentStartTimeBase(Fraction.newBuilder().setNumerator(1).setDenominator(24_000))
        .setStartSequenceNumber(1);
    var firstSegmentStart = Duration.ofMillis(10_010);

    var connection =
        start(
            writingNoSampleOfStreams2And4From(firstSegmentStart),
            ffprobeAnsweringFirstPackets(Map.of()),
            job.build());

    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_FAILED);
    var failed = connection.events().getLast().getJobAttemptFailed();
    assertThat(failed.getFailure())
        .isEqualTo(JobAttemptFailure.JOB_ATTEMPT_FAILURE_STREAM_WITHOUT_SAMPLES);
    assertThat(failed.getStreamsWithoutSamplesList())
        .containsExactly(
            streamWithoutSamples(2, firstSegmentStart), streamWithoutSamples(4, firstSegmentStart));
  }

  // The attempt starts at segment 1, at 1 s on the plain grid of 1 s segments.
  @Test
  @DisplayName(
      "Should complete the attempt and list each stream without samples from the first segment's"
          + " start when the attempt reads no sample of two tracks that it pads")
  void shouldCompleteAndListEachStreamWhenTheAttemptReadsNoSampleOfTwoTracksThatItPads()
      throws Exception {
    var padded = renditionOf(encoded("aac").setPadWithSilenceToAdvertisedEnd(true));
    var job = jobWithStreams2And4As(padded).toBuilder();
    job.getExecutionBuilder()
        .setTargetSegmentDurationSeconds(1)
        .setMediaSegmentCount(66)
        .setStartSequenceNumber(1);
    var firstSegmentStart = Duration.ofSeconds(1);

    var connection =
        start(
            writingNoSampleOfStreams2And4From(firstSegmentStart),
            ffprobeAnsweringFirstPackets(Map.of()),
            withAdvertisedEnd(job.build()));

    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    assertThat(
            connection.events().getLast().getJobAttemptCompleted().getStreamsWithoutSamplesList())
        .containsExactly(
            streamWithoutSamples(2, firstSegmentStart), streamWithoutSamples(4, firstSegmentStart));
  }

  // The contract: the worker opens a media segment's upload only after the server has accepted
  // every initialization segment of the job attempt, the variant's and each rendition's.
  @Test
  @DisplayName(
      "Should open no media segment's upload when the server has not yet accepted every"
          + " initialization segment of the attempt")
  void shouldOpenNoMediaSegmentsUploadWhenTheServerHasNotYetAcceptedEveryInitializationSegment()
      throws Exception {
    var job = twoCopiedRenditionsOfOneSecondSegments();
    var connection =
        connect(worker(writingTwoSecondsOfTwoSoundTracks(), ffprobeAnswering(Map.of())));
    connection.withholdAcknowledgements();
    var initializationSegments = List.of("init.mp4", "2/init.mp4", "5/init.mp4");

    startVariant(connection, job);

    for (var opened = 1; opened <= initializationSegments.size(); opened++) {
      var expected = opened;
      await().atMost(EVENT_LIMIT).until(() -> connection.uploads().size() == expected);
      connection.uploads().getLast().awaitSentWhole();
      assertThat(connection.uploads())
          .extracting(TranscodeWorkerAudioRenditionTest::placeOf)
          .containsExactlyElementsOf(initializationSegments.subList(0, opened));
      connection.acknowledgeAwaitingUploads();
    }

    connection.releaseAcknowledgements();
    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
  }

  @Test
  @DisplayName(
      "Should place a copied rendition's samples on the grid that counts from the track's first"
          + " sample when the source's first packet lies off the output's sample times")
  void shouldPlaceACopiedRenditionOnTheGridFromItsFirstSampleWhenTheFirstPacketLiesOffTheOutput()
      throws Exception {
    var job = twoCopiedRenditionsOfOneSecondSegments();
    // Matroska rounds an AAC priming packet at -1,024 samples of 48 kHz to -21 ms: -1,008 samples.
    var ffprobe = ffprobeAnsweringFirstPackets(Map.of("2", firstPacket(-21, "1/1000")));

    var connection = start(writingTwoSecondsOfTwoSoundTracks(), ffprobe, job);

    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    assertThat(decodeTimesOf(connection, job, "2/segment0.m4s"))
        .as("FFmpeg wrote the sample at 0, 16 samples before the grid point -1,008 + 1,024")
        .containsExactly(16L);
    assertThat(decodeTimesOf(connection, job, "2/segment1.m4s"))
        .as("FFmpeg wrote the sample at 48,000, and the nearest grid point is -1,008 + 48 x 1,024")
        .containsExactly(48_144L);
    assertThat(decodeTimesOf(connection, job, "5/segment0.m4s"))
        .as("stream 5's first packet lies at 0")
        .containsExactly(0L);
  }

  @Test
  @DisplayName(
      "Should count a copied rendition's first sample from the container's start time when the"
          + " container starts after zero")
  void shouldCountACopiedRenditionsFirstSampleFromTheContainersStartWhenTheContainerStartsLate()
      throws Exception {
    var job = twoCopiedRenditionsOfOneSecondSegments();
    // A Matroska source that starts at 1.4 s, whose stream 2 starts 1 ms later. Its video starts
    // later still, and FFmpeg counts a Matroska source from the container's start all the same.
    var ffprobe =
        ffprobeOfSource(
            starts("matroska,webm", "1.400000", Map.of(0, "1.520000", 2, "1.401000")),
            Map.of("2", firstPacket(1_401, "1/1000")));

    var connection = start(writingTwoSecondsOfTwoSoundTracks(), ffprobe, job);

    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    assertThat(decodeTimesOf(connection, job, "2/segment0.m4s"))
        .as("1 ms is 48 samples of 48 kHz")
        .containsExactly(48L);
  }

  // FFmpeg starts the timeline of an input whose timestamps may jump, such as MPEG-TS, at the
  // earliest start among the streams that the job uses: here the video, stream 0, and the
  // renditions' streams 2 and 5. Stream 2's first packet lies 90 ticks of 90 kHz after that start.
  @ParameterizedTest(name = "{0}")
  @MethodSource("jumpingSourcesWhoseUsedStreamsStartAt152")
  @DisplayName(
      "Should count a copied rendition's first sample from the earliest start among the streams"
          + " that the job uses when the source's timestamps may jump")
  void shouldCountACopiedRenditionsFirstSampleFromTheEarliestUsedStreamWhenTimestampsMayJump(
      String description, String starts) throws Exception {
    var job = twoCopiedRenditionsOfOneSecondSegments();
    var ffprobe = ffprobeOfSource(starts, Map.of("2", firstPacket(136_890, "1/90000")));

    var connection = start(writingTwoSecondsOfTwoSoundTracks(), ffprobe, job);

    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    assertThat(decodeTimesOf(connection, job, "2/segment0.m4s"))
        .as("90 ticks of 90 kHz are 1 ms, 48 samples of 48 kHz")
        .containsExactly(48L);
  }

  static Stream<Arguments> jumpingSourcesWhoseUsedStreamsStartAt152() {
    var videoFirst = Map.of(0, "1.520000", 1, "1.400000", 2, "1.521000", 5, "1.600000");
    var otherRenditionFirst = Map.of(0, "1.600000", 1, "1.400000", 2, "1.521000", 5, "1.520000");
    var renditionItselfFirst = Map.of(0, "", 1, "1.400000", 2, "1.520000", 5, "1.600000");
    return Stream.of(
        Arguments.of(
            "an MPEG-TS whose unused stream 1 starts before the video",
            starts("mpegts", "1.400000", videoFirst)),
        Arguments.of(
            "an MPEG-TS whose other rendition starts first",
            starts("mpegts", "1.400000", otherRenditionFirst)),
        Arguments.of(
            "an MPEG-TS whose video has no start time",
            starts("mpegts", "1.400000", renditionItselfFirst)),
        Arguments.of("an MPEG program stream", starts("mpeg", "1.400000", videoFirst)),
        Arguments.of("an Ogg source", starts("ogg", "1.400000", videoFirst)),
        Arguments.of(
            "an MPEG-TS whose used streams have no start time, counted from the container's",
            starts("mpegts", "1.520000", Map.of(1, "1.520000"))));
  }

  @Test
  @DisplayName(
      "Should read the source's start times once, then the first packet of each copied"
          + " rendition's stream in ascending stream index, and nothing else, when the job copies"
          + " its renditions")
  void shouldReadTheFirstPacketOfEachCopiedRenditionsStreamWhenTheJobCopiesItsRenditions()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();

    var connection =
        start(launcher, ffprobeAnswering(Map.of()), twoCopiedRenditionsOfOneSecondSegments());

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(probeCommands)
        .allSatisfy(command -> assertThat(command.tool()).isEqualTo(ProbeCommand.ProbeTool.FFPROBE))
        .extracting(ProbeCommand::arguments)
        .satisfiesExactly(
            startTimes ->
                assertThat(startTimes)
                    .doesNotContain("-select_streams", "-read_intervals")
                    .containsSubsequence(
                        "-show_entries",
                        "format=format_name,start_time:stream=index,start_time,start_pts,time_base"),
            firstPacketOfStream2 ->
                assertThat(firstPacketOfStream2)
                    .containsSubsequence("-select_streams", "2", "-read_intervals", "%+#1"),
            firstPacketOfStream5 ->
                assertThat(firstPacketOfStream5)
                    .containsSubsequence("-select_streams", "5", "-read_intervals", "%+#1"));
  }

  @Test
  @DisplayName(
      "Should read the source's start times once, then each encoded rendition's stream with its"
          + " first decoded frames, and no first packet, when the job copies no rendition")
  void shouldReadTheStartTimesOnceAndNoFirstPacketWhenTheJobCopiesNoRendition() throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var stereo =
        renditionOf(
            encoded("aac").setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO));
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(2, stereo)
            .putRenditionsByStreamIndex(4, stereo)
            .setDefaultTrackStreamIndex(2);
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditions).build();
    var ffprobe = ffprobeAnswering(Map.of("2", AC3_SIDE_SURROUND, "4", HI_RES_FLAC));

    var connection = start(launcher, ffprobe, job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(probeCommands)
        .filteredOn(command -> command.tool() == ProbeCommand.ProbeTool.FFPROBE)
        .extracting(ProbeCommand::arguments)
        .satisfiesExactly(
            startTimes ->
                assertThat(startTimes).contains("-show_entries").doesNotContain("-select_streams"),
            ffprobeOfStream2 -> {
              assertReadsTheStreamAndItsFirstFrames(ffprobeOfStream2, "2");
              assertThat(ffprobeOfStream2).doesNotContain(FIRST_PACKET_ONLY);
            },
            ffprobeOfStream4 -> {
              assertReadsTheStreamAndItsFirstFrames(ffprobeOfStream4, "4");
              assertThat(ffprobeOfStream4).doesNotContain(FIRST_PACKET_ONLY);
            });
  }

  @Test
  @DisplayName(
      "Should read the source's start times and nothing else when the job encodes every rendition"
          + " without naming a layout and holds no frame")
  void shouldReadTheStartTimesAndNothingElseWhenEveryRenditionsEncodeNamesNoLayoutAndHoldsNoFrame()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = twoEncodedRenditions();

    var connection = start(launcher, ffprobeAnswering(Map.of()), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(probeCommands)
        .extracting(ProbeCommand::arguments)
        .satisfiesExactly(
            startTimes ->
                assertThat(startTimes).contains("-show_entries").doesNotContain("-select_streams"));
    assertThat(launcher.command(fromProto(job.getJobAttemptId())))
        .containsSequence("-c:a:0", "aac", "-ac:a:0", "2", "-b:a:0", "128k")
        .containsSequence("-c:a:1", "ac3", "-ac:a:1", "2", "-b:a:1", "128k");
  }

  // ADR 0094: the server holds the last frame of every video encode that has an advertised end.
  // The held encode filters each encoded rendition in a graph of its own, which names the
  // rendition's stream as its input. The read takes the stream's facts and decodes none of its
  // frames, so the rendition's filters stay those of an encode that holds no frame.
  @Test
  @DisplayName(
      "Should read only the facts of the stream of a rendition that the job encodes without naming"
          + " a layout, and filter that rendition in a graph of its own, when the encode holds its"
          + " last frame")
  void shouldReadOnlyTheFactsOfAnEncodeThatNamesNoLayoutAndFilterItApartWhenTheEncodeHoldsItsFrame()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = heldEncodeWithStream2As(renditionOf(encoded("aac")));

    var connection = start(launcher, ffprobeAnswering(Map.of("2", AC3_SIDE_SURROUND)), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(readsOfStream2())
        .singleElement()
        .satisfies(
            read ->
                assertThat(read)
                    .containsSubsequence("-show_streams", "-select_streams", "2")
                    .doesNotContain("-read_intervals", "-show_entries"));
    var command = launcher.command(fromProto(job.getJobAttemptId()));
    assertThat(command.get(command.indexOf("-filter_complex") + 1))
        .startsWith("[1:2]")
        .endsWith(":channel_layouts=stereo[filtered_held_audio_1]");
    assertThat(command)
        .containsSequence("-map", "[held_video]", "-map", "1:1?", "-map", "[held_audio_1]");
  }

  // A rendition in a named layout needs its stream's first decoded frames, held or not, and that
  // one read also gives the held encode the facts that its graph needs.
  @Test
  @DisplayName(
      "Should read the stream of a rendition that the job encodes in a named layout once, with its"
          + " first decoded frames, when the encode holds its last frame")
  void shouldReadTheStreamOfAnEncodeInANamedLayoutOnceWhenTheEncodeHoldsItsFrame()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var stereo = encoded("aac").setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    var job = heldEncodeWithStream2As(renditionOf(stereo));

    var connection = start(launcher, ffprobeAnswering(Map.of("2", AC3_SIDE_SURROUND)), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(readsOfStream2())
        .singleElement()
        .satisfies(read -> assertReadsTheStreamAndItsFirstFrames(read, "2"));
    var command = launcher.command(fromProto(job.getJobAttemptId()));
    assertThat(command.get(command.indexOf("-filter_complex") + 1)).startsWith("[1:2]");
  }

  @Test
  @DisplayName(
      "Should refuse the job as an invalid specification and start no FFmpeg when an encode that"
          + " holds its last frame encodes, without naming a layout, a stream that is not an audio"
          + " stream")
  void shouldRefuseTheJobWhenAHeldEncodeEncodesAStreamThatIsNotAudioWithoutNamingALayout()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = heldEncodeWithStream2As(renditionOf(encoded("aac")));

    var connection = start(launcher, ffprobeAnswering(Map.of("2", SUBTITLE)), job);

    assertFailedAs(connection, JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  // Every attempt drops the copy's first packet, which starts 1,008 samples of 48 kHz before zero.
  // The copy's next packet starts 1,024 samples later, at 16.
  @Test
  @DisplayName(
      "Should count an encoded rendition's grid from the copied default track's first packet at or"
          + " after zero, and the rendition's own start from its stream's probed start, when the"
          + " copied default track's first packet starts before zero")
  void
      shouldCountAnEncodesGridFromTheCopiedDefaultTracksFirstKeptPacketWhenTheTrackStartsBeforeZero()
          throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = aacEncodeOfStream2BesideTheCopiedDefaultTrack();

    var connection = start(launcher, matroskaWhoseCopiedAacStartsBeforeZero(), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(optionOf(launcher, job, "-filter:a:1"))
        .as(
            "stream 2 starts 500 ms after the source's start, and the copy's first kept packet 16"
                + " samples of 48 kHz after zero")
        .contains("round(500*SR/1000)-round(16*SR/48000)+");
  }

  // Every attempt drops the copy's first packet, a CELT frame of 5 ms. That packet starts 192
  // samples of 48 kHz before zero, and the copy's next packet starts 240 samples later, at 48.
  @Test
  @DisplayName(
      "Should count an encoded rendition's grid from the copied Opus default track's first packet"
          + " at or after zero when that track's first packet starts before zero")
  void
      shouldCountAnEncodesGridFromTheCopiedOpusDefaultTracksFirstKeptPacketWhenTheTrackStartsBeforeZero()
          throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, renditionOf(encoded("aac")))
            .putRenditionsByStreamIndex(2, copied("opus"))
            .setDefaultTrackStreamIndex(2);
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditions).build();
    var ffprobe =
        opusStream2Of(firstPacket(-4, "1/1000"), () -> printing(opusPacketsOf(List.of(CELT_5_MS))));

    var connection = start(launcher, ffprobe, job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(optionOf(launcher, job, "-filter:a:0"))
        .as("the copy's first kept packet starts 48 samples of 48 kHz after zero")
        .contains("-round(48*SR/48000)+");
  }

  @Test
  @DisplayName(
      "Should start the attempt without decoding the copied default track when the job copies every"
          + " rendition")
  void shouldStartTheAttemptWithoutDecodingTheCopiedDefaultTrackWhenTheJobCopiesEveryRendition()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = jobWithStream2As(TranscodeMode.TRANSCODE_MODE_REMUX, copied("ac3"));
    var ffprobe =
        ffprobeStarting(
            command ->
                decodesStream1(command)
                    ? ScriptedProcess.builder().output(new byte[0]).exitCode(1).build()
                    : printing(copiedAacAnswerOf(command)));

    var connection = start(launcher, ffprobe, job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
  }

  // FFmpeg's MP4 muxer writes each E-AC-3 sample with six audio blocks, 1,536 samples. Every
  // attempt drops the copy's first sample, which starts 240 samples of 48 kHz before zero, so the
  // copy's first kept sample starts at 1,296.
  @Test
  @DisplayName(
      "Should count an encoded rendition's grid from the copied E-AC-3 default track's first kept"
          + " sample without decoding that track when the track's first packet starts before zero")
  void shouldCountAnEncodesGridWithoutDecodingTheCopiedEac3DefaultTrackWhenItStartsBeforeZero()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copied("eac3"))
            .putRenditionsByStreamIndex(2, renditionOf(encoded("aac")))
            .setDefaultTrackStreamIndex(1);
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditions).build();
    var ffprobe =
        ffprobeStarting(
            command ->
                decodesStream1(command)
                    ? ScriptedProcess.builder().output(new byte[0]).exitCode(1).build()
                    : printing(
                        copiedDefaultAnswerOf(command, firstPacket(-5, "1/1000"), EAC3_FACTS)));

    var connection = start(launcher, ffprobe, job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(optionOf(launcher, job, "-filter:a:1"))
        .as(
            "stream 2 starts 500 ms after the source's start, and the copy's first kept sample"
                + " starts at sample 1,296 of 48 kHz")
        .contains("round(500*SR/1000)-round(1296*SR/48000)+");
  }

  @Test
  @DisplayName(
      "Should count an encoded rendition's grid from the copied default track's first packet when"
          + " ffprobe decodes no frames of the copied default track")
  void shouldCountAnEncodesGridFromTheCopiedDefaultTracksFirstPacketWhenFfprobeDecodesNoFrames()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = aacEncodeOfStream2BesideTheCopiedDefaultTrack();

    var connection = start(launcher, matroskaWhoseStream2StartsAtHalfASecond(), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(optionOf(launcher, job, "-filter:a:1"))
        .as("stream 2 starts 500 ms, and the copy's first packet -21 ms, after the source's start")
        .contains("round(500*SR/1000)-round(-21*SR/1000)+");
  }

  // FFmpeg starts the timeline of an MPEG-TS at the earliest start among the streams that the job
  // uses: here stream 1, at 1.41 s, which is 126,900 ticks of 90 kHz. Stream 2 starts 498 ticks
  // later, and the unused stream 3 starts before both.
  @Test
  @DisplayName(
      "Should count every encoded rendition's grid from the default track's probed start, on the"
          + " timeline that starts at the earliest used stream, when the job encodes the default"
          + " track of a source whose timestamps may jump")
  void shouldCountEveryEncodesGridFromTheDefaultTracksProbedStartWhenTheJobEncodesTheDefault()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = twoEncodedRenditions();
    var starts = Map.of(0, "1.421333", 1, "1.410000", 2, "1.415533", 3, "1.400000");
    var ffprobe = ffprobeOfSource(starts("mpegts", "1.400000", starts), Map.of());

    var connection = start(launcher, ffprobe, job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(optionOf(launcher, job, "-filter:a:0"))
        .contains("round(0*SR/90000)-round(0*SR/90000)+");
    assertThat(optionOf(launcher, job, "-filter:a:1"))
        .contains("round(498*SR/90000)-round(0*SR/90000)+");
  }

  @Test
  @DisplayName(
      "Should count an encoded rendition's grid from the same first packet, and read the source"
          + " alike, when a second attempt of the same source starts at a later segment")
  void shouldCountAnEncodesGridFromTheSameFirstPacketWhenAnAttemptStartsAtALaterSegment()
      throws Exception {
    var fromSegment0 = aacEncodeOfStream2BesideTheCopiedDefaultTrack();
    var later = fromSegment0.toBuilder().setJobAttemptId(randomUuid());
    later.getExecutionBuilder().setStartSequenceNumber(1).getSeekPositionBuilder().setSeconds(1);
    var fromSegment1 = later.build();
    var launcher = writingTwoSecondsOfTwoSoundTracks();
    var connection = start(launcher, matroskaWhoseCopiedAacStartsBeforeZero(), fromSegment0);
    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    var readsOfTheFirstAttempt = List.copyOf(probeCommands);

    startVariant(connection, fromSegment1);

    awaitEvents(
        connection,
        EventCase.JOB_ATTEMPT_STARTED,
        EventCase.JOB_ATTEMPT_COMPLETED,
        EventCase.JOB_ATTEMPT_STARTED,
        EventCase.JOB_ATTEMPT_COMPLETED);
    assertThat(optionOf(launcher, fromSegment0, "-filter:a:1")).contains("-round(16*SR/48000)+");
    assertThat(optionOf(launcher, fromSegment1, "-filter:a:1"))
        .as("the first grid point at or after the first segment's start, at 1 s")
        .contains("1*SR+mod(round(16*SR/48000)-1*SR,(");
    assertThat(probeCommands.subList(readsOfTheFirstAttempt.size(), probeCommands.size()))
        .as("the second attempt's reads name neither its first segment nor its seek")
        .isEqualTo(readsOfTheFirstAttempt);
  }

  @Test
  @DisplayName(
      "Should start an encoded rendition's input at the copied default track's first packet when"
          + " ffprobe prints no start time for the rendition's stream")
  void shouldStartAnEncodesInputAtTheDefaultTracksFirstPacketWhenFfprobePrintsNoStartForItsStream()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = aacEncodeOfStream2BesideTheCopiedDefaultTrack();
    var starts = starts("matroska,webm", "0.000000", Map.of(1, "0.000000", 2, ""));
    var ffprobe = ffprobeOfSource(starts, Map.of("1", firstPacket(-21, "1/1000")));

    var connection = start(launcher, ffprobe, job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(optionOf(launcher, job, "-filter:a:1"))
        .as("the copy's first packet, -21 ms after the source's start, as both times")
        .contains("round(-21*SR/1000)-mod(round(-21*SR/1000)-round(-21*SR/1000)+(");
  }

  @Test
  @DisplayName(
      "Should count an encoded rendition's grid from media time zero when ffprobe prints no first"
          + " packet for the copied default track's stream")
  void shouldCountAnEncodesGridFromMediaTimeZeroWhenFfprobePrintsNoFirstPacketForTheDefaultTrack()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = aacEncodeOfStream2BesideTheCopiedDefaultTrack();
    var starts = starts("matroska,webm", "0.000000", Map.of(1, "", 2, "0.500000"));
    var noPacket =
        """
        {"packets":[],"programs":[],"stream_groups":[],
          "streams":[{"codec_type":"audio","time_base":"1/1000"}]}
        """;

    var connection = start(launcher, ffprobeOfSource(starts, Map.of("1", noPacket)), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(optionOf(launcher, job, "-filter:a:1"))
        .as("stream 2 starts 500 ms after the source's start, and the grid counts from zero")
        .contains("round(500*SR/1000)-round(0*SR/1)+");
  }

  @Test
  @DisplayName(
      "Should read the track's sample rate and encode FLAC frames of a twentieth of a second when"
          + " a rendition's FLAC encode names no layout")
  void shouldReadTheTracksSampleRateAndEncodeFlacFramesOfATwentiethOfASecondWhenItNamesNoLayout()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job =
        jobWithStream2As(
            TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditionOf(encoded("flac")));

    var connection = start(launcher, ffprobeAnswering(Map.of("2", CD_FLAC)), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(probeCommands)
        .extracting(ProbeCommand::arguments)
        .satisfiesExactly(
            startTimes ->
                assertThat(startTimes).contains("-show_entries").doesNotContain("-select_streams"),
            firstPacketOfStream1 ->
                assertThat(firstPacketOfStream1)
                    .containsSubsequence("-select_streams", "1", "-read_intervals", "%+#1"),
            ffprobeOfStream2 -> assertReadsTheStreamAndItsFirstFrames(ffprobeOfStream2, "2"));
    assertThat(launcher.command(fromProto(job.getJobAttemptId())))
        .containsSequence("-c:a:1", "flac", "-ac:a:1", "2")
        .containsSequence("-frame_size:a:1", "2205");
    assertThat(optionOf(launcher, job, "-filter:a:1")).contains("+(0),(2205))");
  }

  // ffprobe names no sample rate, within its own read limits, for a track whose first packet
  // comes late. The read limits of a probe reach that packet.
  @ParameterizedTest(name = "{0}")
  @MethodSource("flacEncodesOfALateTrack")
  @DisplayName(
      "Should read the track again with the read limits of a probe, and encode FLAC frames of a"
          + " twentieth of a second, when ffprobe names no sample rate for a FLAC rendition's"
          + " track")
  void shouldReadTheTrackAgainWithTheReadLimitsOfAProbeWhenFfprobeNamesNoSampleRateForAFlacTrack(
      String encode, AudioDecision.Builder flac) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = jobWithStream2As(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditionOf(flac));

    var connection = start(launcher, ffprobeOfALateTrack(LATE_AAC), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(readsOfStream2())
        .satisfiesExactly(
            withinFfprobesOwnLimits -> {
              assertReadsTheStreamAndItsFirstFrames(withinFfprobesOwnLimits, "2");
              assertThat(withinFfprobesOwnLimits).doesNotContain("-analyzeduration");
            },
            withinAProbesLimits -> {
              assertReadsTheStreamAndItsFirstFrames(withinAProbesLimits, "2");
              assertThat(withinAProbesLimits)
                  .containsSubsequence("-analyzeduration", "200M", "-probesize", "1G")
                  .containsSubsequence("-scan_all_pmts", "0");
            });
    assertThat(launcher.command(fromProto(job.getJobAttemptId())))
        .as("%s: a twentieth of a second at 44.1 kHz", encode)
        .containsSequence("-frame_size:a:1", "2205");
  }

  private static Stream<Arguments> flacEncodesOfALateTrack() {
    var inANamedLayout =
        encoded("flac")
            .setChannels(1)
            .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_MONO);
    return Stream.of(
        Arguments.of("to a channel count", encoded("flac")),
        Arguments.of("in a named layout", inANamedLayout));
  }

  // ffprobe prints the times of Opus's frames in Matroska's whole milliseconds. The first frame
  // lacks the 312 samples of the encoder's delay. Three frames show one length after the first.
  @ParameterizedTest(name = "{0}")
  @MethodSource("encodesOfAnOpusTrack")
  @DisplayName(
      "Should place each decoded frame on the frames that ffprobe read of the track when an"
          + " encoded rendition's track holds frames of one length after the first")
  void shouldPlaceEachDecodedFrameOnTheFramesThatFfprobeReadWhenTheyHoldOneLengthAfterTheFirst(
      String encode, AudioDecision.Builder decision, String frames) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = jobWithStream2As(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditionOf(decision));

    var connection = start(launcher, ffprobeAnswering(Map.of("2", opusDecodedAs(frames))), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(optionOf(launcher, job, "-filter:a:1"))
        .as("%s: frames 960 samples apart from the end of a first frame of 648 at 501 ms", encode)
        .startsWith("asetpts='PTS+if(lte(abs(st(1,round((round(501*SR/1000)+648)+round((")
        .contains(")/960)*960-(")
        .contains("))),1*SR/1000+1),round(ld(1)/SR/TB),0)',");
  }

  private static Stream<Arguments> encodesOfAnOpusTrack() {
    var inANamedLayout =
        encoded("aac").setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    return Stream.of(
        Arguments.of("in a named layout", inANamedLayout, OPUS_FRAMES),
        Arguments.of("to FLAC of a channel count", encoded("flac"), OPUS_FRAMES),
        Arguments.of(
            "in a named layout, from three frames", inANamedLayout, framesHolding(648, 960, 960)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("firstFramesThatPlaceNothing")
  @DisplayName(
      "Should leave each decoded frame at its decoded time when the frames that ffprobe read of an"
          + " encoded rendition's track change length after the first, number fewer than three,"
          + " lack samples or times, or belong to a Vorbis track")
  void shouldLeaveEachDecodedFrameAtItsDecodedTimeWhenFfprobesFramesOfTheTrackCannotPlaceIt(
      String name, String stream2) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job = stereoEncodeJob();

    var connection = start(launcher, ffprobeAnswering(Map.of("2", stream2)), job);

    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_STARTED);
    assertThat(optionOf(launcher, job, "-filter:a:1")).as(name).doesNotContain("st(1,");
  }

  // An Opus stream can change its frames' length from one frame to the next. A Vorbis encoder
  // switches between short and long blocks as the signal changes, so a Vorbis track can change its
  // frames' length after the frames that ffprobe read.
  private static Stream<Arguments> firstFramesThatPlaceNothing() {
    var withoutATimeBase = opusDecodedAs(OPUS_FRAMES).replace("\"time_base\":\"1/1000\",", "");
    var vorbis =
        opusDecodedAs(framesHolding(576, 1024, 1024, 1024, 1024, 1024, 1024))
            .replace("\"codec_name\":\"opus\"", "\"codec_name\":\"vorbis\"");
    var firstWithoutATime =
        OPUS_FRAMES.replace("{\"pts\":501,\"nb_samples\":648}", "{\"nb_samples\":648}");
    return Stream.of(
        Arguments.of(
            "frames that change length after the first",
            opusDecodedAs(framesHolding(648, 960, 960, 480, 480, 960, 960, 960))),
        Arguments.of("two frames", opusDecodedAs(framesHolding(648, 960))),
        Arguments.of(
            "a first frame without samples",
            opusDecodedAs(framesHolding(0, 960, 960, 960, 960, 960, 960, 960))),
        Arguments.of("a first frame without a time", opusDecodedAs(firstWithoutATime)),
        Arguments.of("a stream without a time base", withoutATimeBase),
        Arguments.of("Vorbis frames that hold one length after the first", vorbis));
  }

  @Test
  @DisplayName(
      "Should fail the attempt at startup and start no FFmpeg when ffprobe names no sample rate"
          + " for a FLAC rendition's track within the read limits of a probe")
  void shouldFailTheAttemptAtStartupWhenFfprobeNamesNoSampleRateForAFlacTrackWithinAProbesLimits()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var job =
        jobWithStream2As(
            TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditionOf(encoded("flac")));

    var connection = start(launcher, ffprobeOfALateTrack(LATE_AAC_WITHOUT_A_RATE), job);

    assertFailedAs(connection, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
    assertThat(readsOfStream2()).hasSize(2);
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName(
      "Should fail the attempt at startup and start no FFmpeg when ffprobe cannot read the start"
          + " times of a source whose job encodes every rendition")
  void shouldFailTheAttemptAtStartupWhenFfprobeCannotReadTheStartTimesForAJobOfEncodes()
      throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var ffprobe =
        ffprobeStarting(_ -> ScriptedProcess.builder().output(new byte[0]).exitCode(1).build());

    var connection = start(launcher, ffprobe, twoEncodedRenditions());

    assertFailedAs(connection, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName(
      "Should give a segment's samples the decode times of the attempt from segment 0 when a"
          + " second attempt of the same source starts at a later segment")
  void shouldGiveASegmentsSamplesTheFirstAttemptsDecodeTimesWhenAnAttemptStartsAtALaterSegment()
      throws Exception {
    var fromSegment0 = twoCopiedRenditionsOfOneSecondSegments();
    var later = fromSegment0.toBuilder().setJobAttemptId(randomUuid());
    later.getExecutionBuilder().setStartSequenceNumber(1).getSeekPositionBuilder().setSeconds(1);
    var fromSegment1 = later.build();
    var ffprobe = ffprobeAnsweringFirstPackets(Map.of("2", firstPacket(-21, "1/1000")));
    var connection = start(writingTwoSecondsOfTwoSoundTracks(), ffprobe, fromSegment0);
    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    var readsOfTheFirstAttempt = List.copyOf(probeCommands);

    startVariant(connection, fromSegment1);

    awaitEvents(
        connection,
        EventCase.JOB_ATTEMPT_STARTED,
        EventCase.JOB_ATTEMPT_COMPLETED,
        EventCase.JOB_ATTEMPT_STARTED,
        EventCase.JOB_ATTEMPT_COMPLETED);
    assertThat(decodeTimesOf(connection, fromSegment1, "2/segment1.m4s"))
        .as("the grid counts from the source's first packet, not from the attempt's first segment")
        .containsExactly(48_144L)
        .isEqualTo(decodeTimesOf(connection, fromSegment0, "2/segment1.m4s"));
    assertThat(probeCommands.subList(readsOfTheFirstAttempt.size(), probeCommands.size()))
        .as("the second attempt's reads name neither its first segment nor its seek")
        .isEqualTo(readsOfTheFirstAttempt);
  }

  // Every attempt drops each copied packet that starts before zero, and a copied Opus track's
  // PreSkip falls by the samples of those packets. Each packet's TOC byte gives the packet's
  // length.
  @ParameterizedTest(name = "{0}")
  @MethodSource("copiedOpusTracks")
  @DisplayName(
      "Should upload a copied Opus rendition's initialization segment with the PreSkip that the"
          + " track's packets before zero leave when the job copies an Opus track")
  void
      shouldUploadACopiedOpusRenditionWithThePreSkipThatItsPacketsBeforeZeroLeaveWhenTheJobCopiesAnOpusTrack(
          String copy, CopiedOpus track, int preSkip) throws Exception {
    var job = jobWithStream2As(TranscodeMode.TRANSCODE_MODE_REMUX, copied("opus"));
    var launcher =
        new ScriptedProcessLauncher(
            _ ->
                ScriptedProcess.builder()
                    .output(RenditionOutputs.videoWithOpusTracks(2, 2, track.preSkip()))
                    .build());
    var ffprobe =
        opusStream2Of(track.firstPacket(), () -> printing(opusPacketsOf(track.tocBytes())));

    var connection = start(launcher, ffprobe, job);

    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    assertThat(preSkipOf(contentOf(connection, job, "2/init.mp4"))).as(copy).isEqualTo(preSkip);
  }

  private static Stream<Arguments> copiedOpusTracks() {
    return Stream.of(
        Arguments.of(
            "a packet of 5 ms before packets of 20 ms",
            new CopiedOpus(
                312, firstPacket(-5, "1/1000"), List.of(CELT_5_MS, CELT_20_MS, CELT_20_MS)),
            72),
        Arguments.of(
            "a PreSkip of 5,760 that outlasts the packet before zero",
            new CopiedOpus(5_760, firstPacket(-20, "1/1000"), Collections.nCopies(8, CELT_20_MS)),
            4_800),
        Arguments.of(
            "a first packet at zero",
            new CopiedOpus(312, firstPacket(0, "1/1000"), List.of()),
            312));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failingPacketReads")
  @DisplayName(
      "Should fail the attempt at startup and start no FFmpeg when ffprobe cannot read the first"
          + " packets of a copied Opus track that starts before zero")
  void shouldFailTheAttemptAtStartupWhenFfprobeCannotReadTheFirstPacketsOfACopiedOpusTrack(
      String read, Supplier<Process> packetsRead) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var ffprobe = opusStream2Of(firstPacket(-5, "1/1000"), packetsRead);

    var connection =
        start(
            launcher,
            ffprobe,
            jobWithStream2As(TranscodeMode.TRANSCODE_MODE_REMUX, copied("opus")));

    assertFailedAs(connection, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
    assertThat(launcher.hasLaunchedAny()).as(read).isFalse();
  }

  // The read holds at most 32 MiB of ffprobe's output.
  private static Stream<Arguments> failingPacketReads() {
    Supplier<Process> failing =
        () -> ScriptedProcess.builder().output(new byte[0]).exitCode(1).build();
    Supplier<Process> oversized =
        () -> ScriptedProcess.builder().output(new byte[(32 << 20) + 1]).build();
    return Stream.of(
        Arguments.of("ffprobe exits with an error", failing),
        Arguments.of("ffprobe prints more than the read holds", oversized));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failingReadsOfACopiedRendition")
  @DisplayName(
      "Should fail the attempt at startup and start no FFmpeg when ffprobe cannot read the"
          + " source's start times or the first packet of a copied rendition's stream")
  void shouldFailTheAttemptAtStartupWhenFfprobeCannotReadWhatACopiedRenditionsGridNeeds(
      String description, Predicate<ProbeCommand> fails) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var ffprobe =
        ffprobeStarting(
            command ->
                fails.test(command)
                    ? ScriptedProcess.builder().output(new byte[0]).exitCode(1).build()
                    : answerOf(Map.of(), command));

    var connection = start(launcher, ffprobe, twoCopiedRenditionsOfOneSecondSegments());

    assertFailedAs(connection, JobAttemptFailure.JOB_ATTEMPT_FAILURE_STARTUP_FAILED);
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  static Stream<Arguments> failingReadsOfACopiedRendition() {
    Predicate<ProbeCommand> startTimes = command -> !selectsAStream(command);
    Predicate<ProbeCommand> firstPacketOfStream5 =
        command -> selectsAStream(command) && "5".equals(selectedStreamOf(command));
    return Stream.of(
        Arguments.of("the read of the source's start times", startTimes),
        Arguments.of("the read of the second rendition's first packet", firstPacketOfStream5));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("firstPacketReadsWithoutAnAudioStream")
  @DisplayName(
      "Should refuse the job as an invalid specification and start no FFmpeg when a copied"
          + " rendition's stream is not an audio stream of the source")
  void shouldRefuseTheJobAsAnInvalidSpecificationWhenACopiedRenditionsStreamIsNotAnAudioStream(
      String description, String answer) throws Exception {
    var launcher = ScriptedProcessLauncher.running();
    var ffprobe = ffprobeAnsweringFirstPackets(Map.of("5", answer));

    var connection = start(launcher, ffprobe, twoCopiedRenditionsOfOneSecondSegments());

    assertFailedAs(connection, JobAttemptFailure.JOB_ATTEMPT_FAILURE_INVALID_SPECIFICATION);
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  static Stream<Arguments> firstPacketReadsWithoutAnAudioStream() {
    return Stream.of(
        Arguments.of(
            "the stream is a subtitle stream",
            """
            {"packets":[{"pts":0}],"programs":[],"stream_groups":[],
              "streams":[{"codec_type":"subtitle","time_base":"1/1000"}]}
            """),
        Arguments.of(
            "the source has no such stream",
            """
            {"packets":[],"programs":[],"stream_groups":[],"streams":[]}
            """));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("firstPacketReadsWithoutAFirstSample")
  @DisplayName(
      "Should leave a copied rendition's samples where FFmpeg wrote them when ffprobe prints no"
          + " first sample for the rendition's stream")
  void
      shouldLeaveACopiedRenditionsSamplesWhereFfmpegWroteThemWhenFfprobePrintsNoFirstSampleForItsStream(
          String description, String answer) throws Exception {
    var job = twoCopiedRenditionsOfOneSecondSegments();

    var connection =
        start(
            writingTwoSecondsOfTwoSoundTracks(),
            ffprobeAnsweringFirstPackets(Map.of("2", answer)),
            job);

    awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
    assertThat(decodeTimesOf(connection, job, "2/segment1.m4s")).containsExactly(48_000L);
  }

  static Stream<Arguments> firstPacketReadsWithoutAFirstSample() {
    return Stream.of(
        Arguments.of(
            "the stream holds no packet",
            """
            {"packets":[],"programs":[],"stream_groups":[],
              "streams":[{"codec_type":"audio","time_base":"1/1000"}]}
            """),
        Arguments.of(
            "the first packet states no presentation time",
            """
            {"packets":[{"side_data_list":[{}]}],"programs":[],"stream_groups":[],
              "streams":[{"codec_type":"audio","time_base":"1/1000"}]}
            """),
        Arguments.of(
            "the stream states no time base",
            """
            {"packets":[{"pts":-21}],"programs":[],"stream_groups":[],
              "streams":[{"codec_type":"audio"}]}
            """));
  }

  // A copy of renditions 5 and 2, whose output's sound tracks follow in ascending stream index.
  private static VariantJob twoCopiedRenditionsOfOneSecondSegments() {
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(5, copied("aac"))
            .putRenditionsByStreamIndex(2, copied("aac"))
            .setDefaultTrackStreamIndex(2);
    var job = renditionJob(TranscodeMode.TRANSCODE_MODE_REMUX, renditions);
    job.getExecutionBuilder().setTargetSegmentDurationSeconds(1);
    return job.build();
  }

  // AAC and AC-3 encodes, to a channel count, of streams 1, the default track, and 2.
  private static VariantJob twoEncodedRenditions() {
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, renditionOf(encoded("aac")))
            .putRenditionsByStreamIndex(2, renditionOf(encoded("ac3")))
            .setDefaultTrackStreamIndex(1);
    return renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditions).build();
  }

  // A copy of stream 1, the default track, beside an AAC encode of stream 2, in segments of 1 s.
  private static VariantJob aacEncodeOfStream2BesideTheCopiedDefaultTrack() {
    var job =
        jobWithStream2As(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditionOf(encoded("aac")))
            .toBuilder();
    job.getExecutionBuilder().setTargetSegmentDurationSeconds(1);
    return job.build();
  }

  // A Matroska source whose stream 1 holds its first packet 21 ms before the source's start, as an
  // AAC priming packet lies, and whose stream 2 starts half a second after that start.
  private FfprobeExecutor matroskaWhoseStream2StartsAtHalfASecond() {
    return ffprobeOfSource(
        STREAM_2_STARTS_AT_HALF_A_SECOND, Map.of("1", firstPacket(-21, "1/1000")));
  }

  // Returns the source of matroskaWhoseStream2StartsAtHalfASecond. The read of stream 1's facts and
  // first frames names that stream as a 48 kHz AAC track.
  private FfprobeExecutor matroskaWhoseCopiedAacStartsBeforeZero() {
    return ffprobeStarting(
        command ->
            ScriptedProcess.builder()
                .output(copiedAacAnswerOf(command).getBytes(StandardCharsets.UTF_8))
                .build());
  }

  // For stream 1, ffprobe prints the first packet at -21 ms or the AAC track's facts and first
  // frames.
  private static String copiedAacAnswerOf(ProbeCommand command) {
    return copiedDefaultAnswerOf(command, firstPacket(-21, "1/1000"), AAC_FROM_BEFORE_ZERO);
  }

  // ffprobe prints the start times for the read that selects no stream. For stream 1, the copied
  // default track, ffprobe prints the given first packet or the given facts. Every other read finds
  // a first packet at 0.
  private static String copiedDefaultAnswerOf(
      ProbeCommand command, String firstPacket, String facts) {
    if (!selectsAStream(command)) {
      return STREAM_2_STARTS_AT_HALF_A_SECOND;
    }

    if (!"1".equals(selectedStreamOf(command))) {
      return FIRST_PACKET_AT_ZERO;
    }

    return command.arguments().contains(FIRST_PACKET_ONLY) ? firstPacket : facts;
  }

  // A read that decodes a stream reads the stream's first packets beyond the first.
  private static boolean decodesStream1(ProbeCommand command) {
    return selectsAStream(command)
        && "1".equals(selectedStreamOf(command))
        && command.arguments().contains("-read_intervals")
        && !command.arguments().contains(FIRST_PACKET_ONLY);
  }

  private static String optionOf(ScriptedProcessLauncher launcher, VariantJob job, String option) {
    var command = launcher.command(fromProto(job.getJobAttemptId()));
    assertThat(command).containsOnlyOnce(option);
    return command.get(command.indexOf(option) + 1);
  }

  // FFmpeg writes two seconds of two sound tracks. Its stream mapping chooses streams 0, 1 and 2
  // for the framecrc, and the framecrc shows samples of streams 0 and 1 only.
  private static ScriptedProcessLauncher writingAFramecrcWithoutASampleOfStream2() {
    return new ScriptedProcessLauncher(
        _ ->
            ScriptedProcess.builder()
                .output(RenditionOutputs.videoWithSoundTracks(2, 2))
                .stderr(
                    """
                    Stream mapping:
                      Stream #0:0 -> #0:0 (copy)
                      Stream #1:1 -> #0:1 (copy)
                      Stream #1:2 -> #0:2 (ac3 (native) -> aac (native))
                      Stream #0:0 -> #1:0 (copy)
                      Stream #1:1 -> #1:1 (copy)
                      Stream #1:2 -> #1:2 (ac3 (native) -> pcm_f32le (native))
                    #tb 0: 1/1000
                    #tb 1: 1/1000
                    #tb 2: 1/48000
                    0, 1000, 1000, 1000, 1000, 0x0a1b2c3d
                    1, 1990, 1990, 32, 300, 0x0a1b2c3d
                    """)
                .build());
  }

  // FFmpeg writes two seconds of three sound tracks. Its stream mapping chooses streams 0, 1, 2
  // and 4 for the framecrc, and the framecrc shows samples of streams 0 and 1 alone, from the
  // given start.
  private static ScriptedProcessLauncher writingNoSampleOfStreams2And4From(Duration start) {
    var framecrc =
        """
        Stream mapping:
          Stream #0:0 -> #0:0 (copy)
          Stream #1:1 -> #0:1 (copy)
          Stream #1:2 -> #0:2 (ac3 (native) -> aac (native))
          Stream #1:4 -> #0:3 (ac3 (native) -> aac (native))
          Stream #0:0 -> #1:0 (copy)
          Stream #1:1 -> #1:1 (copy)
          Stream #1:2 -> #1:2 (ac3 (native) -> pcm_f32le (native))
          Stream #1:4 -> #1:3 (ac3 (native) -> pcm_f32le (native))
        #tb 0: 1/1000
        #tb 1: 1/1000
        #tb 2: 1/48000
        #tb 3: 1/48000
        0, %1$d, %1$d, 1000, 1000, 0x0a1b2c3d
        1, %1$d, %1$d, 32, 300, 0x0a1b2c3d
        """
            .formatted(start.toMillis());
    return new ScriptedProcessLauncher(
        _ ->
            ScriptedProcess.builder()
                .output(RenditionOutputs.videoWithSoundTracks(3, 2))
                .stderr(framecrc)
                .build());
  }

  private static ScriptedProcessLauncher writingTwoSecondsOfTwoSoundTracks() {
    return new ScriptedProcessLauncher(
        _ -> ScriptedProcess.builder().output(RenditionOutputs.videoWithSoundTracks(2, 2)).build());
  }

  // A copy of stream 1 beside an AAC stereo encode, in a named layout, of stream 2.
  private static VariantJob stereoEncodeJob() {
    var stereo = encoded("aac").setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    return jobWithStream2As(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditionOf(stereo));
  }

  // A copy of stream 1 beside AAC stereo encodes, in a named layout, of streams 2, 4 and 6.
  private static VariantJob threeStereoEncodesJob() {
    var stereo =
        renditionOf(
            encoded("aac").setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO));
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copied("ac3"))
            .putRenditionsByStreamIndex(2, stereo)
            .putRenditionsByStreamIndex(4, stereo)
            .putRenditionsByStreamIndex(6, stereo)
            .setDefaultTrackStreamIndex(1);
    return renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditions).build();
  }

  // A copy of stream 1, the default track, beside the rendition of stream 2.
  private static VariantJob jobWithStream2As(TranscodeMode mode, AudioRendition rendition) {
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copied("ac3"))
            .putRenditionsByStreamIndex(2, rendition)
            .setDefaultTrackStreamIndex(1);
    return renditionJob(mode, renditions).build();
  }

  // A copy of stream 1, the default track, beside the rendition of stream 2, in an encode that
  // holds its last frame to the advertised end.
  private static VariantJob heldEncodeWithStream2As(AudioRendition rendition) {
    var job = jobWithStream2As(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE, rendition).toBuilder();
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    return withAdvertisedEnd(job.build());
  }

  // A copy of stream 1, the default track, beside the same rendition of streams 2 and 4.
  private static VariantJob jobWithStreams2And4As(AudioRendition rendition) {
    var renditions =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(1, copied("ac3"))
            .putRenditionsByStreamIndex(2, rendition)
            .putRenditionsByStreamIndex(4, rendition)
            .setDefaultTrackStreamIndex(1);
    return renditionJob(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE, renditions).build();
  }

  // The job with an advertised end at the end of its last media segment, at 66 s.
  private static VariantJob withAdvertisedEnd(VariantJob job) {
    var advertised = job.toBuilder();
    advertised.getExecutionBuilder().getAdvertisedEndBuilder().setSeconds(66);
    return advertised.build();
  }

  private static VariantJob.Builder renditionJob(
      TranscodeMode mode, AudioRenditions.Builder renditions) {
    var job = variantJobBuilder(mode);
    job.getDecisionBuilder().setAudioRenditions(renditions);
    return job;
  }

  private static AudioRendition copied(String codec) {
    return renditionOf(
        AudioDecision.newBuilder()
            .setMode(AudioMode.AUDIO_MODE_COPY)
            .setCodec(codec)
            .setChannels(2));
  }

  // A stereo encode at 128 kb/s that names no layout.
  private static AudioDecision.Builder encoded(String codec) {
    return AudioDecision.newBuilder()
        .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
        .setCodec(codec)
        .setChannels(2)
        .setBitrateBitsPerSecond(128_000);
  }

  private static AudioRendition renditionOf(AudioDecision.Builder decision) {
    return AudioRendition.newBuilder().setDecision(decision).build();
  }

  // The upload's segment name, behind its rendition's source stream index for a rendition's.
  private static String placeOf(ScriptedWorkerRuntime.UploadCall upload) {
    var metadata = upload.metadata();
    if (!metadata.hasAudioRenditionSegment()) {
      return metadata.getSegmentName();
    }

    return metadata.getAudioRenditionSegment().getStreamIndex() + "/" + metadata.getSegmentName();
  }

  // The decode times, in ticks of the track's timescale, of the samples that the attempt uploaded
  // at the place: a rendition's media segment behind the same rendition's initialization segment.
  private static List<Long> decodeTimesOf(
      ScriptedWorkerRuntime.Connection connection, VariantJob job, String place) {
    var initialization = place.substring(0, place.indexOf('/')) + "/init.mp4";
    var movie =
        Mp4Samples.read(
            concat(contentOf(connection, job, initialization), contentOf(connection, job, place)));
    return movie.samplesOf(movie.audioTrack()).stream().map(Mp4Samples.Sample::decodeTime).toList();
  }

  private static byte[] contentOf(
      ScriptedWorkerRuntime.Connection connection, VariantJob job, String place) {
    return connection.uploads().stream()
        .filter(upload -> upload.metadata().getJobAttemptId().equals(job.getJobAttemptId()))
        .filter(upload -> placeOf(upload).equals(place))
        .findFirst()
        .orElseThrow()
        .content();
  }

  private static byte[] concat(byte[] first, byte[] second) {
    var both = Arrays.copyOf(first, first.length + second.length);
    System.arraycopy(second, 0, both, first.length, second.length);
    return both;
  }

  private static Uuid randomUuid() {
    return toProto(UUID.randomUUID());
  }

  private static List<SegmentUploadMetadata> renditionUploadsOf(
      ScriptedWorkerRuntime.Connection connection) {
    return connection.uploads().stream()
        .map(ScriptedWorkerRuntime.UploadCall::metadata)
        .filter(SegmentUploadMetadata::hasAudioRenditionSegment)
        .toList();
  }

  private ScriptedWorkerRuntime.Connection start(
      ScriptedProcessLauncher launcher, FfprobeExecutor ffprobe, VariantJob job) throws Exception {
    var connection = connect(worker(launcher, ffprobe));
    startVariant(connection, job);
    // An attempt that reads a rendition's stream starts on its own thread, after the command
    // returns.
    await().atMost(EVENT_LIMIT).until(() -> !eventsOf(connection).isEmpty());
    return connection;
  }

  private TranscodeWorker.TranscodeWorkerBuilder worker(
      ScriptedProcessLauncher launcher, FfprobeExecutor ffprobe) {
    return workerBuilder(tempDir).engine(engine(launcher)).ffprobe(ffprobe);
  }

  private ScriptedWorkerRuntime.Connection connect(TranscodeWorker.TranscodeWorkerBuilder builder)
      throws Exception {
    var worker = builder.runtime(runtime).build();
    worker.start("localhost", 1);
    workers.add(worker);
    return runtime.connection();
  }

  private SilentFfprobe silentFfprobe() {
    var ffprobe = new SilentFfprobe();
    silentFfprobes.add(ffprobe);
    return ffprobe;
  }

  // ffprobe prints the stream that the command selects, or no stream, on standard output, and
  // FFmpeg's ashowinfo prints the AC-3 stream's levels on standard error.
  private FfprobeExecutor ffprobeAnswering(Map<String, String> streamsBySpecifier) {
    return ffprobeStarting(command -> answerOf(streamsBySpecifier, command));
  }

  // ffprobe prints, for the read of a stream's first packet, the answer for the stream that the
  // command selects, or a first packet at 0. The source's streams all start at 0.
  private FfprobeExecutor ffprobeAnsweringFirstPackets(Map<String, String> answersBySpecifier) {
    return ffprobeOfSource(STARTS_AT_ZERO, answersBySpecifier);
  }

  // ffprobe prints the given first packet for the read of stream 2's first packet, and the given
  // process is its read of stream 2's first packets. Every other read answers as answerOf does,
  // with the Opus track of opusDecodedAs as stream 2.
  private FfprobeExecutor opusStream2Of(String firstPacket, Supplier<Process> packetsRead) {
    var opus = Map.of("2", opusDecodedAs("[]"));
    return ffprobeStarting(
        command -> {
          if (readsTheFirstPacketOfStream2(command)) {
            return printing(firstPacket);
          }

          return readsThePacketsOfStream2(command) ? packetsRead.get() : answerOf(opus, command);
        });
  }

  private static boolean readsThePacketsOfStream2(ProbeCommand command) {
    return selectsAStream(command)
        && "2".equals(selectedStreamOf(command))
        && command.arguments().contains("packet=data");
  }

  private static Process printing(String output) {
    return ScriptedProcess.builder().output(output.getBytes(StandardCharsets.UTF_8)).build();
  }

  // Returns what the pinned ffprobe prints for the read of stream 2's first packets, Opus stereo in
  // Matroska. Each packet holds the given TOC byte and one more byte.
  private static String opusPacketsOf(List<Integer> tocBytes) {
    var packets =
        tocBytes.stream()
            .map(
                "{\"data\":\"\\n00000000: %02x00                                     ..\\n\"}"
                    ::formatted)
            .collect(Collectors.joining(","));
    return """
        {"packets":[%s],
          "streams":[{"index":2,"codec_name":"opus","codec_type":"audio","sample_fmt":"fltp",
            "sample_rate":"48000","channels":2,"channel_layout":"stereo","bits_per_sample":0,
            "time_base":"1/1000"}]}
        """
        .formatted(packets);
  }

  // Returns the PreSkip of the initialization segment's one dOps box, which follows the box's
  // Version and OutputChannelCount (Encapsulation of Opus in ISO Base Media File Format, 4.3.2).
  private static int preSkipOf(byte[] initialization) {
    var dOps = new String(initialization, StandardCharsets.ISO_8859_1).indexOf("dOps");
    return Short.toUnsignedInt(ByteBuffer.wrap(initialization).getShort(dOps + 6));
  }

  // FFmpeg copies an Opus track with the given PreSkip. ffprobe prints the track's first packet as
  // firstPacket, and the track's first packets hold the given TOC bytes.
  private record CopiedOpus(int preSkip, String firstPacket, List<Integer> tocBytes) {}

  private static boolean readsTheFirstPacketOfStream2(ProbeCommand command) {
    return selectsAStream(command)
        && "2".equals(selectedStreamOf(command))
        && command.arguments().contains(FIRST_PACKET_ONLY);
  }

  // ffprobe prints the given start times for the read that selects no stream.
  private FfprobeExecutor ffprobeOfSource(String starts, Map<String, String> firstPackets) {
    return ffprobeStarting(
        command -> {
          var answer =
              selectsAStream(command)
                  ? firstPackets.getOrDefault(selectedStreamOf(command), FIRST_PACKET_AT_ZERO)
                  : starts;
          return ScriptedProcess.builder().output(answer.getBytes(StandardCharsets.UTF_8)).build();
        });
  }

  // What the pinned ffprobe prints for the read of an audio stream's first packet.
  private static String firstPacket(long pts, String timeBase) {
    return """
        {"packets":[{"pts":%d,"side_data_list":[{}]}],"programs":[],"stream_groups":[],
          "streams":[{"codec_type":"audio","time_base":"%s"}]}
        """
        .formatted(pts, timeBase);
  }

  // The pinned ffprobe describes Opus stereo in Matroska as stream 2. The JSON array holds the
  // stream's first decoded frames.
  private static String opusDecodedAs(String frames) {
    return """
        {"frames":%s,
          "streams":[{"index":2,"codec_name":"opus","codec_type":"audio","sample_fmt":"fltp",
            "sample_rate":"48000","channels":2,"channel_layout":"stereo","bits_per_sample":0,
            "time_base":"1/1000","start_pts":501,"start_time":"0.501000"}]}
        """
        .formatted(frames);
  }

  // The frames start at 501 ms, 20 ms apart.
  private static String framesHolding(int... samples) {
    return IntStream.range(0, samples.length)
        .mapToObj(
            index -> "{\"pts\":%d,\"nb_samples\":%d}".formatted(501 + 20 * index, samples[index]))
        .collect(Collectors.joining(",", "[", "]"));
  }

  // What the pinned ffprobe prints for the read of a source's start time and of its streams', in
  // ticks of 1 ms for Matroska and of 90 kHz for any other format. It prints no start for a stream
  // that has none, here one whose start is empty.
  private static String starts(
      String formatName, String containerStart, Map<Integer, String> startsByStreamIndex) {
    var streams =
        startsByStreamIndex.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(start -> streamStart(formatName, start))
            .collect(Collectors.joining(","));
    return """
        {"programs":[],"stream_groups":[],"streams":[%s],
          "format":{"format_name":"%s","start_time":"%s"}}
        """
        .formatted(streams, formatName, containerStart);
  }

  private static String streamStart(String formatName, Map.Entry<Integer, String> start) {
    if (start.getValue().isEmpty()) {
      return "{\"index\":%d}".formatted(start.getKey());
    }

    var ticksPerSecond = formatName.startsWith("matroska") ? 1_000 : 90_000;
    var startPts =
        new BigDecimal(start.getValue())
            .multiply(BigDecimal.valueOf(ticksPerSecond))
            .setScale(0, RoundingMode.HALF_UP);
    return "{\"index\":%d,\"start_pts\":%s,\"start_time\":\"%s\",\"time_base\":\"1/%d\"}"
        .formatted(start.getKey(), startPts, start.getValue(), ticksPerSecond);
  }

  // ffprobe names no sample rate for stream 2 within its own read limits, and prints the given
  // answer within the read limits of a probe.
  private FfprobeExecutor ffprobeOfALateTrack(String withinAProbesLimits) {
    return ffprobeStarting(
        command -> {
          var widened = command.arguments().contains("-analyzeduration");
          var stream2 = widened ? withinAProbesLimits : LATE_AAC_WITHOUT_A_RATE;
          return answerOf(Map.of("2", stream2), command);
        });
  }

  // The arguments of each ffprobe run that read stream 2 itself, in the order of the runs.
  private List<List<String>> readsOfStream2() {
    return probeCommands.stream()
        .filter(command -> selectsAStream(command) && "2".equals(selectedStreamOf(command)))
        .map(ProbeCommand::arguments)
        .filter(arguments -> !arguments.contains(FIRST_PACKET_ONLY))
        .toList();
  }

  private static void assertReadsTheStreamAndItsFirstFrames(List<String> arguments, String stream) {
    assertThat(arguments)
        .contains("-show_streams")
        .containsSubsequence("-select_streams", stream)
        .containsSubsequence("-read_intervals", "%+#8")
        .containsSubsequence("-show_entries", "frame=pts,nb_samples");
  }

  private void assertReadsThroughStream4() {
    var source = tempDir.resolve("movie.mkv").toString();
    assertThat(probeCommands)
        .containsExactly(
            new ProbeCommand(
                ProbeTool.FFPROBE,
                List.of(
                    "-v",
                    "quiet",
                    "-print_format",
                    "json",
                    "-show_entries",
                    "format=format_name,start_time:stream=index,start_time,start_pts,time_base",
                    source)),
            new ProbeCommand(
                ProbeTool.FFPROBE,
                List.of(
                    "-v",
                    "quiet",
                    "-print_format",
                    "json",
                    "-select_streams",
                    "1",
                    "-read_intervals",
                    "%+#1",
                    "-show_entries",
                    "stream=codec_type,time_base:packet=pts",
                    source)),
            firstFramesRead(source, "2"),
            new ProbeCommand(
                ProbeTool.FFMPEG,
                List.of(
                    "-nostdin",
                    "-hide_banner",
                    "-v",
                    "info",
                    "-i",
                    source,
                    "-map",
                    "0:2",
                    "-frames:a",
                    "1",
                    "-af",
                    "ashowinfo",
                    "-f",
                    "null",
                    "-")),
            firstFramesRead(source, "4"));
  }

  private static ProbeCommand firstFramesRead(String source, String stream) {
    return new ProbeCommand(
        ProbeTool.FFPROBE,
        List.of(
            "-v",
            "quiet",
            "-print_format",
            "json",
            "-read_intervals",
            "%+#8",
            "-show_entries",
            "frame=pts,nb_samples",
            "-show_streams",
            "-select_streams",
            stream,
            source));
  }

  // ffprobe answers for stream 2, and the given process is its read of stream 4.
  private FfprobeExecutor ffprobeReadingStream4With(Supplier<Process> readOfStream4) {
    var answers = Map.of("2", AC3_SIDE_SURROUND);
    return ffprobeStarting(
        command -> readsStream4(command) ? readOfStream4.get() : answerOf(answers, command));
  }

  private FfprobeExecutor ffprobeStarting(Function<ProbeCommand, Process> processes) {
    return new FfprobeExecutor(
        new ObjectMapper(),
        command -> {
          probeCommands.add(command);
          return processes.apply(command);
        });
  }

  // The source's streams all start at 0, and the read of a stream's first packet finds one at 0,
  // whichever stream the command selects.
  private static Process answerOf(Map<String, String> streamsBySpecifier, ProbeCommand command) {
    if (command.tool() == ProbeCommand.ProbeTool.FFMPEG) {
      return ScriptedProcess.builder().output(new byte[0]).stderr(AC3_LEVELS).build();
    }

    return ScriptedProcess.builder()
        .output(ffprobeAnswerOf(streamsBySpecifier, command).getBytes(StandardCharsets.UTF_8))
        .build();
  }

  private static String ffprobeAnswerOf(
      Map<String, String> streamsBySpecifier, ProbeCommand command) {
    if (!selectsAStream(command)) {
      return STARTS_AT_ZERO;
    }

    if (command.arguments().contains(FIRST_PACKET_ONLY)) {
      return FIRST_PACKET_AT_ZERO;
    }

    return streamsBySpecifier.getOrDefault(selectedStreamOf(command), "{\"streams\":[]}");
  }

  private static boolean readsStream4(ProbeCommand command) {
    return command.tool() == ProbeCommand.ProbeTool.FFPROBE
        && selectsAStream(command)
        && "4".equals(selectedStreamOf(command));
  }

  private static boolean selectsAStream(ProbeCommand command) {
    return command.arguments().contains("-select_streams");
  }

  private static String selectedStreamOf(ProbeCommand command) {
    var arguments = command.arguments();
    return arguments.get(arguments.indexOf("-select_streams") + 1);
  }

  private static SourceStreamEnd streamEnd(int streamIndex, Duration endTime) {
    var streamEnd = SourceStreamEnd.newBuilder().setStreamIndex(streamIndex);
    streamEnd.getEndTimeBuilder().setSeconds(endTime.getSeconds()).setNanos(endTime.getNano());
    return streamEnd.build();
  }

  private static SourceStreamWithoutSamples streamWithoutSamples(
      int streamIndex, Duration readFrom) {
    var stream = SourceStreamWithoutSamples.newBuilder().setStreamIndex(streamIndex);
    stream.getReadFromBuilder().setSeconds(readFrom.getSeconds()).setNanos(readFrom.getNano());
    return stream.build();
  }

  private static void awaitEvents(
      ScriptedWorkerRuntime.Connection connection, EventCase... expected) {
    await()
        .atMost(EVENT_LIMIT)
        .untilAsserted(() -> assertThat(eventsOf(connection)).containsExactly(expected));
  }

  private static void assertFailedAs(
      ScriptedWorkerRuntime.Connection connection, JobAttemptFailure failure) {
    assertThat(eventsOf(connection)).containsExactly(EventCase.JOB_ATTEMPT_FAILED);
    assertThat(
            connection.events().stream()
                .filter(EstablishWorkerSessionRequest::hasJobAttemptFailed)
                .findFirst()
                .map(event -> event.getJobAttemptFailed().getFailure()))
        .isEqualTo(Optional.of(failure));
  }

  // The job attempt events, without the registration, the probe capacity changes and the progress.
  private static List<EventCase> eventsOf(ScriptedWorkerRuntime.Connection connection) {
    return connection.events().stream()
        .map(EstablishWorkerSessionRequest::getEventCase)
        .filter(
            eventCase ->
                eventCase != EventCase.REGISTRATION
                    && eventCase != EventCase.PROBE_CAPACITY_CHANGED
                    && eventCase != EventCase.JOB_ATTEMPT_PROGRESS)
        .toList();
  }
}
