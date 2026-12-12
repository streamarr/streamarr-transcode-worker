package com.streamarr.transcode.engine;

import static com.streamarr.transcode.engine.FfmpegRecordings.bytesOf;
import static com.streamarr.transcode.engine.FfmpegRecordings.recording;
import static com.streamarr.transcode.engine.fmp4.InitializationSegmentFixtures.opusPreSkipsOf;
import static com.streamarr.transcode.fixtures.FfmpegMuxerHelpFixtures.FRAGMENTED_MP4_MUXER_HELP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.streamarr.transcode.engine.AttemptOutcome.Completed;
import com.streamarr.transcode.engine.AttemptOutcome.Failed;
import com.streamarr.transcode.engine.SourceEnd.EndedEarly;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import com.streamarr.transcode.engine.fmp4.IsoBoxes;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.fixtures.Mp4Samples;
import com.streamarr.transcode.fixtures.Mp4Samples.Sample;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("FFmpeg Transcode Engine Tests")
class FfmpegTranscodeEngineTest {

  // A scripted FFmpeg writes no framecrc of the source's streams.
  private static final SourceEnd NOTHING_READ_FROM_THE_SOURCE =
      new SourceEnd(List.of(), Optional.empty());

  private static final Duration OUTCOME_LIMIT = Duration.ofSeconds(10);
  // An Opus sample entry holds 28 bytes of AudioSampleEntry fields and then a dOps box, which names
  // 2 channels, libopus's pre-skip of 312 samples and an input rate of 48 kHz.
  private static final int LIBOPUS_PRE_SKIP = 312;
  // Each TOC byte names a mono packet of one CELT frame of 2.5, 5 or 20 ms (RFC 6716, 3.1), or a
  // packet whose frame count byte follows (code 3).
  private static final int CELT_2_5_MS = 0xE0;
  private static final int CELT_5_MS = 0xE8;
  private static final int CELT_20_MS = 0xF8;
  private static final int NO_FRAMES = 0x03;
  private static final byte[] OPUS_ENTRY =
      IsoBoxes.box(
          "Opus",
          new byte[28],
          IsoBoxes.box(
              "dOps", new byte[] {0, 2, 0x01, 0x38, 0, 0, (byte) 0xBB, (byte) 0x80, 0, 0, 0}));

  private ScriptedProcessLauncher launcher;
  private FfmpegTranscodeEngine executor;

  @BeforeEach
  void setUp() {
    var hwCapability =
        HardwareEncodingCapability.builder()
            .available(true)
            .encoders(Set.of("h264_nvenc", "av1_nvenc"))
            .accelerator("cuda")
            .build();

    var capabilityService = createCapabilityService(true, hwCapability);

    executor = engineLaunching(runningProcess(), capabilityService);
  }

  @Test
  @DisplayName("Should refuse to build an engine without an encoder stall timeout")
  void shouldRefuseToBuildAnEngineWithoutAnEncoderStallTimeout() {
    var builder =
        FfmpegTranscodeEngine.builder()
            .commandBuilder(new FfmpegCommandBuilder("ffmpeg", Duration.ofSeconds(1)))
            .capabilityService(createCapabilityService(true, noHardware()))
            .launcher(new ScriptedProcessLauncher(_ -> runningProcess()));

    assertThatNullPointerException()
        .isThrownBy(builder::build)
        .withMessageContaining("encoderStallTimeout");
  }

  private TranscodeRequest createRequest(TranscodeMode mode, String codecFamily) {
    return createRequest(mode, codecFamily, null);
  }

  private TranscodeRequest createRequest(
      TranscodeMode mode, String codecFamily, String variantLabel) {
    return requestBuilder(mode, codecFamily).variantLabel(variantLabel).build();
  }

  private static TranscodeRequest.TranscodeRequestBuilder requestBuilder(
      TranscodeMode mode, String codecFamily) {
    return requestBuilder(mode, codecFamily, stereoAac().build());
  }

  private static TranscodeRequest.TranscodeRequestBuilder requestBuilder(
      TranscodeMode mode, String codecFamily, AudioDecision audio) {
    return TranscodeRequest.builder()
        .sessionId(UUID.randomUUID())
        .sourcePath(Path.of("/media/movie.mkv"))
        .targetSegmentDuration(6)
        .outputFrameRate(Optional.of(new OutputFrameRate(24_000, 1001)))
        .transcodeDecision(
            TranscodeDecision.builder()
                .transcodeMode(mode)
                .videoCodecFamily(codecFamily)
                .videoDecision(VideoDecisionFixtures.forMode(mode))
                .audioDecision(audio)
                .subtitleDecision(SubtitleDecisions.EXCLUDED)
                .build())
        .encoderPreset(EncoderPreset.FASTER)
        .width(1920)
        .height(1080)
        .bitrate(5_000_000L);
  }

  // An encode of the source's first audio stream to stereo AAC, which names no stream.
  private static AudioDecision.AudioDecisionBuilder stereoAac() {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec("aac")
        .channels(2)
        .bitrate(128_000L);
  }

  @Test
  @DisplayName(
      "Should deliver the job attempt's media segments from its own FFmpeg when starting a"
          + " producer")
  void shouldDeliverTheJobAttemptsMediaSegmentsFromItsOwnFfmpegWhenStartingAProducer() {
    var recording = recording("01-encode-cfr-seek30.fmp4");
    var process = ScriptedProcess.builder().output(bytesOf(recording.file())).build();
    executor = engineLaunching(process, createCapabilityService(true, noHardware()));
    var request =
        requestBuilder(TranscodeMode.FULL_TRANSCODE, "h264")
            .attemptId(UUID.randomUUID())
            .startSequenceNumber(recording.startSequenceNumber())
            .seekPosition(Optional.of(Duration.ofSeconds(24)))
            .build();
    var sink = new RecordingSegmentSink();

    var producer = executor.startProducer(request, sink, SegmentMemoryBudget.forSlots(1));

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(launcher.command(request.attemptId()))
        .startsWith("ffmpeg")
        .containsSubsequence("-ss", "24", "-i", "/media/movie.mkv", "pipe:1");
    assertThat(sink.acceptedNames())
        .containsExactly(
            "init.mp4",
            "segment5.m4s",
            "segment6.m4s",
            "segment7.m4s",
            "segment8.m4s",
            "segment9.m4s",
            "segment10.m4s");
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"VIDEO_TRANSCODE", "FULL_TRANSCODE"})
  @DisplayName(
      "Should fail the attempt as a short video sample when it encodes video and its output holds"
          + " one")
  void shouldFailTheAttemptAsAShortVideoSampleWhenItEncodesVideoAndItsOutputHoldsOne(
      TranscodeMode mode) {
    var producer = startProducerOverAOneTickVideoSample(mode);

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .asInstanceOf(InstanceOfAssertFactories.type(Failed.class))
        .extracting(Failed::reason)
        .isEqualTo(ProducerFailure.SHORT_VIDEO_SAMPLE);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"REMUX", "AUDIO_TRANSCODE"})
  @DisplayName(
      "Should complete the attempt when it copies the video and its output holds a short sample")
  void shouldCompleteTheAttemptWhenItCopiesTheVideoAndItsOutputHoldsAShortSample(
      TranscodeMode mode) {
    var producer = startProducerOverAOneTickVideoSample(mode);

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
  }

  // FFmpeg writes three 1 s segments of 23.976 fps video whose second holds a 1-tick sample.
  private Producer startProducerOverAOneTickVideoSample(TranscodeMode mode) {
    var output =
        IsoBoxes.oneSecondKeyframeFragments(
            List.of(List.of(1001, 1001), List.of(1001, 1, 1001), List.of(1001)));
    executor =
        engineLaunching(
            ScriptedProcess.builder().output(output).build(),
            createCapabilityService(true, noHardware()));
    var request =
        requestBuilder(mode, "h264")
            .targetSegmentDuration(1)
            .outputFrameRate(Optional.of(new OutputFrameRate(24_000, 1001)))
            .build();
    return executor.startProducer(
        request, new RecordingSegmentSink(), SegmentMemoryBudget.forSlots(1));
  }

  @Test
  @DisplayName("Should refuse to start a producer without launching FFmpeg when it is unavailable")
  void shouldRefuseToStartAProducerWithoutLaunchingFfmpegWhenItIsUnavailable() {
    executor = engineLaunching(runningProcess(), createCapabilityService(false, noHardware()));
    var request = createRequest(TranscodeMode.FULL_TRANSCODE, "h264");

    var thrown =
        catchThrowable(
            () ->
                executor.startProducer(
                    request, new RecordingSegmentSink(), SegmentMemoryBudget.forSlots(1)));

    assertThat(thrown)
        .isInstanceOf(TranscodeException.class)
        .hasMessageStartingWith("FFmpeg is unavailable");
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName(
      "Should refuse to start a producer on an encoder backend resolved earlier without launching"
          + " FFmpeg when it is unavailable")
  void
      shouldRefuseToStartAProducerOnAnEncoderBackendResolvedEarlierWithoutLaunchingFfmpegWhenItIsUnavailable() {
    executor =
        engineLaunching(
            ScriptedProcess.builder().output(new byte[0]).build(),
            createCapabilityService(false, noHardware()));
    var request = createRequest(TranscodeMode.REMUX, "h264");

    var thrown =
        catchThrowable(
            () ->
                executor.startProducer(
                    request,
                    Optional.empty(),
                    new RecordingSegmentSink(),
                    SegmentMemoryBudget.forSlots(1)));

    assertThat(thrown)
        .isInstanceOf(TranscodeException.class)
        .hasMessageStartingWith("FFmpeg is unavailable");
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName(
      "Should have an encoder waiting for its recheck only when a hardware encoder has been"
          + " withdrawn")
  void shouldHaveAnEncoderWaitingForItsRecheckOnlyWhenAHardwareEncoderHasBeenWithdrawn() {
    var request = createRequest(TranscodeMode.FULL_TRANSCODE, "h264");
    var nvenc = executor.encoderBackendOf(request).orElseThrow();
    var waitingBefore = executor.hasWithdrawnEncoders();

    executor.withdraw(nvenc);

    assertThat(waitingBefore).isFalse();
    assertThat(executor.hasWithdrawnEncoders()).isTrue();
  }

  @Test
  @DisplayName(
      "Should report no change when a hardware encoder that is already withdrawn fails again")
  void shouldReportNoChangeWhenAHardwareEncoderThatIsAlreadyWithdrawnFailsAgain() {
    var request = createRequest(TranscodeMode.FULL_TRANSCODE, "h264");
    var nvenc = executor.encoderBackendOf(request).orElseThrow();
    var changedFirst = executor.withdraw(nvenc);

    var changedAgain = executor.withdraw(nvenc);

    assertThat(changedFirst).isTrue();
    assertThat(changedAgain).isFalse();
    assertThat(executor.encoderBackendOf(request)).map(EncoderBackend::encoder).contains("libx264");
  }

  // FFmpeg delivers segment 0 of three 1 s segments. The source's audio, stream 1, ends with a
  // packet that starts 8 ms before segment 0's end and ends 13 ms after it. The producer places a
  // copied packet whole by its start, and an encode converts each sample over its whole duration.
  @ParameterizedTest(name = "{0}")
  @MethodSource("audioWhoseLastPacketCrossesTheLastDeliveredSegmentsEnd")
  @DisplayName(
      "Should report the audio as having media after the last delivered segment only when the"
          + " attempt encodes it, when the audio's last packet crosses that segment's end")
  void shouldReportTheAudioAsHavingMediaAfterTheLastDeliveredSegmentOnlyWhenTheAttemptEncodesIt(
      TranscodeMode mode, AudioMode audioMode, List<Integer> streamsWithMediaAfterSegment0) {
    var process =
        ScriptedProcess.builder()
            .output(IsoBoxes.oneSecondKeyframeFragments(List.of(List.of(1001))))
            .stderr(
                """
                Stream mapping:
                  Stream #0:0 -> #1:0 (copy)
                  Stream #0:1 -> #1:1 (copy)
                #tb 0: 1/1000
                #tb 1: 1/48000
                0, 0, 0, 40, 1000, 0x0a1b2c3d
                0, 960, 960, 40, 1000, 0x0a1b2c3d
                1, 47616, 47616, 1024, 300, 0x0a1b2c3d
                """)
            .build();
    executor = engineLaunching(process, createCapabilityService(true, noHardware()));
    var request =
        requestBuilder(mode, "h264", stereoAac().mode(audioMode).build())
            .targetSegmentDuration(1)
            .mediaSegmentCount(3)
            .build();

    var producer =
        executor.startProducer(
            request, new RecordingSegmentSink(), SegmentMemoryBudget.forSlots(1));

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .asInstanceOf(InstanceOfAssertFactories.type(Completed.class))
        .extracting(completed -> completed.sourceEnd().endedEarly())
        .isEqualTo(Optional.of(new EndedEarly(0, streamsWithMediaAfterSegment0)));
  }

  static Stream<Arguments> audioWhoseLastPacketCrossesTheLastDeliveredSegmentsEnd() {
    return Stream.of(
        Arguments.of(TranscodeMode.REMUX, AudioMode.COPY, List.of()),
        Arguments.of(TranscodeMode.AUDIO_TRANSCODE, AudioMode.TRANSCODE, List.of(1)));
  }

  @Test
  @DisplayName(
      "Should complete the attempt when the job names no audio stream and FFmpeg's output declares"
          + " no sound track")
  void shouldCompleteTheAttemptWhenTheJobNamesNoAudioStreamAndTheOutputDeclaresNoSoundTrack() {
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.moov(IsoBoxes.Track.video().build()),
            IsoBoxes.moof(oneSecondOfVideoFrom(0)),
            IsoBoxes.mdat(1));
    executor =
        engineLaunching(
            ScriptedProcess.builder().output(output).build(),
            createCapabilityService(true, noHardware()));
    var request = requestBuilder(TranscodeMode.REMUX, "h264").targetSegmentDuration(1).build();
    var sink = new RecordingSegmentSink();

    var producer = executor.startProducer(request, sink, SegmentMemoryBudget.forSlots(1));

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(sink.acceptedNames()).containsExactly("init.mp4", "segment0.m4s");
  }

  // FFmpeg writes two 1 s segments whose audio runs on to 2 s; the job advertises 1.5 s.
  @Test
  @DisplayName(
      "Should deliver no audio that starts at or after the advertised end when the job pads its"
          + " audio with silence up to that end")
  void shouldDeliverNoAudioThatStartsAtOrAfterTheAdvertisedEndWhenTheJobPadsItsAudioWithSilence() {
    var output =
        IsoBoxes.concat(
            IsoBoxes.ftyp(),
            IsoBoxes.videoAndAudioMoov(),
            oneSecondOfVideoWithAudio(0, 24_000, 24_000),
            oneSecondOfVideoWithAudio(1, 12_000, 12_000, 12_000, 12_000));
    executor =
        engineLaunching(
            ScriptedProcess.builder().output(output).build(),
            createCapabilityService(true, noHardware()));
    var paddedAudio = stereoAac().padsWithSilenceToAdvertisedEnd(true).build();
    var request =
        requestBuilder(TranscodeMode.AUDIO_TRANSCODE, "h264", paddedAudio)
            .targetSegmentDuration(1)
            .advertisedEnd(Optional.of(Duration.ofMillis(1_500)))
            .build();
    var sink = new RecordingSegmentSink();

    var producer = executor.startProducer(request, sink, SegmentMemoryBudget.forSlots(1));

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    var lastSegment =
        Mp4Samples.read(
            IsoBoxes.concat(sink.contentOf("init.mp4"), sink.contentOf("segment1.m4s")));
    assertThat(lastSegment.samplesOf(lastSegment.audioTrack()))
        .extracting(Sample::presentationTime)
        .as("segment 1's audio, in 48 kHz ticks, up to the advertised end at 72,000")
        .containsExactly(48_000L, 60_000L);
  }

  // FFmpeg writes the video and the two renditions' sound tracks of two 1 s segments.
  @Test
  @DisplayName(
      "Should deliver each rendition's segments under its source stream index, and the variant's"
          + " without audio, when the job names renditions")
  void shouldDeliverEachRenditionsSegmentsUnderItsSourceStreamIndexWhenTheJobNamesRenditions() {
    var output = RenditionOutputs.videoWithSoundTracks(2, 2);
    executor =
        engineLaunching(
            ScriptedProcess.builder().output(output).build(),
            createCapabilityService(true, noHardware()));
    var renditions =
        AudioRenditions.builder()
            .rendition(copiedRendition(5))
            .rendition(copiedRendition(2))
            .defaultTrackStreamIndex(2)
            .build();
    var request = remuxOfOneSecondSegments(renditions);
    var sink = new RecordingSegmentSink();

    var producer = executor.startProducer(request, sink, SegmentMemoryBudget.forSlots(1));

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(launcher.command(request.attemptId()))
        .containsSequence("-map", "0:0", "-map", "0:2?", "-map", "0:5?");
    assertThat(sink.acceptedPaths())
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
    var variant =
        Mp4Samples.read(
            IsoBoxes.concat(sink.contentOf("init.mp4"), sink.contentOf("segment0.m4s")));
    assertThat(variant.tracks()).as("the variant's tracks").hasSize(1);
  }

  // FFmpeg writes each sound track's samples at 0 and at 48,000 ticks of 48 kHz.
  @Test
  @DisplayName(
      "Should deliver a copied rendition's samples on the grid that counts from the track's first"
          + " sample, and leave another copy's where FFmpeg wrote them, when the request names the"
          + " first sample of one")
  void shouldDeliverACopiedRenditionOnTheGridFromItsFirstSampleWhenTheRequestNamesThatSample() {
    executor =
        engineLaunching(
            ScriptedProcess.builder().output(RenditionOutputs.videoWithSoundTracks(2, 2)).build(),
            createCapabilityService(true, noHardware()));
    // -21 ms is -1,008 samples of 48 kHz, so the grid of 1,024-sample frames passes through 16.
    var offTheOutputsTimes =
        copiedRenditionBuilder(2).firstSample(Optional.of(new StreamTime(-21, 1, 1000))).build();
    var renditions =
        AudioRenditions.builder()
            .rendition(offTheOutputsTimes)
            .rendition(copiedRendition(5))
            .defaultTrackStreamIndex(2)
            .build();
    var sink = new RecordingSegmentSink();

    var producer =
        executor.startProducer(
            remuxOfOneSecondSegments(renditions), sink, SegmentMemoryBudget.forSlots(1));

    assertThat(producer.outcome())
        .succeedsWithin(OUTCOME_LIMIT)
        .isEqualTo(new Completed(NOTHING_READ_FROM_THE_SOURCE));
    assertThat(
            List.of(decodeTimesOf(sink, "2/segment0.m4s"), decodeTimesOf(sink, "2/segment1.m4s")))
        .as("stream 2's samples on the grid points nearest to where FFmpeg wrote them")
        .containsExactly(List.of(16L), List.of(48_144L));
    assertThat(
            List.of(decodeTimesOf(sink, "5/segment0.m4s"), decodeTimesOf(sink, "5/segment1.m4s")))
        .as("stream 5's samples where FFmpeg wrote them")
        .containsExactly(List.of(0L), List.of(48_000L));
  }

  // Each sound track holds an Opus sample entry whose dOps box names libopus's pre-skip of 312
  // samples. Every attempt drops each copied packet that starts before zero. Stream 2's first
  // packet starts at -7 ms, and the worker read no packet of stream 2. Stream 3's first packet
  // starts at zero, and the worker read no first sample of stream 4. The job encodes stream 5.
  // Stream 6's first packet of 120 samples starts 120 samples before zero. Stream 7's first packet
  // of 240 samples starts at -5 ms, and a packet of 960 samples follows it. The first 2 packets of
  // stream 8, of 120 samples each, start before zero. Stream 9's first packet names 0 frames in its
  // frame count byte, which the producer's reader refuses.
  @Test
  @DisplayName(
      "Should lower each Opus rendition's pre-skip by the priming samples that the rendition drops"
          + " when a job holds Opus renditions")
  void
      shouldLowerEachOpusRenditionsPreSkipByThePrimingSamplesThatTheRenditionDropsWhenAJobHoldsOpusRenditions() {
    executor =
        engineLaunching(
            ScriptedProcess.builder()
                .output(RenditionOutputs.videoWithSoundTracks(8, 2, OPUS_ENTRY))
                .build(),
            createCapabilityService(true, noHardware()));
    var renditions =
        AudioRenditions.builder()
            .rendition(copiedOpusFrom(2, new StreamTime(-7, 1, 1000)))
            .rendition(copiedOpusFrom(3, new StreamTime(0, 1, 1000)))
            .rendition(copiedOpusBuilder(4).build())
            .rendition(
                AudioRendition.builder()
                    .streamIndex(5)
                    .decision(stereoAac().codec("opus").build())
                    .build())
            .rendition(copiedOpusOfPackets(6, new StreamTime(-120, 1, 48_000), CELT_2_5_MS))
            .rendition(copiedOpusOfPackets(7, new StreamTime(-5, 1, 1000), CELT_5_MS, CELT_20_MS))
            .rendition(
                copiedOpusOfPackets(
                    8, new StreamTime(-200, 1, 48_000), CELT_2_5_MS, CELT_2_5_MS, CELT_2_5_MS))
            .rendition(copiedOpusOfPackets(9, new StreamTime(-120, 1, 48_000), NO_FRAMES))
            .defaultTrackStreamIndex(2)
            .build();
    var sink = new RecordingSegmentSink();

    var producer =
        executor.startProducer(
            oneSecondSegmentsOf(TranscodeMode.AUDIO_TRANSCODE, renditions),
            sink,
            SegmentMemoryBudget.forSlots(1));

    assertThat(producer.outcome()).succeedsWithin(OUTCOME_LIMIT).isInstanceOf(Completed.class);
    assertThat(
            Stream.of(2, 3, 4, 5, 6, 7, 8, 9)
                .map(stream -> opusPreSkipsOf(sink.contentOf(stream + "/init.mp4"))))
        .containsExactly(
            List.of(0),
            List.of(LIBOPUS_PRE_SKIP),
            List.of(LIBOPUS_PRE_SKIP),
            List.of(0),
            List.of(LIBOPUS_PRE_SKIP - 120),
            List.of(LIBOPUS_PRE_SKIP - 240),
            List.of(LIBOPUS_PRE_SKIP - 240),
            List.of(0));
  }

  private static AudioRendition copiedOpusFrom(int streamIndex, StreamTime firstSample) {
    return copiedOpusBuilder(streamIndex).firstSample(Optional.of(firstSample)).build();
  }

  // Returns a copy of 48 kHz Opus whose first packet starts at the given time, with the first
  // packets that the worker read. Each packet holds the given TOC byte and one more byte.
  private static AudioRendition copiedOpusOfPackets(
      int streamIndex, StreamTime firstSample, int... tocBytes) {
    var packets =
        IntStream.of(tocBytes)
            .mapToObj(toc -> ByteBuffer.wrap(new byte[] {(byte) toc, 0}).asReadOnlyBuffer())
            .toList();
    var source =
        SourceAudio.builder()
            .codec("opus")
            .channels(2)
            .sampleRate(OptionalInt.of(48_000))
            .firstPackets(packets)
            .build();
    return copiedOpusBuilder(streamIndex)
        .firstSample(Optional.of(firstSample))
        .sourceAudio(Optional.of(source))
        .build();
  }

  private static AudioRendition.AudioRenditionBuilder copiedOpusBuilder(int streamIndex) {
    return AudioRendition.builder()
        .streamIndex(streamIndex)
        .decision(AudioDecision.builder().mode(AudioMode.COPY).codec("opus").channels(2).build());
  }

  private static TranscodeRequest remuxOfOneSecondSegments(AudioRenditions renditions) {
    return oneSecondSegmentsOf(TranscodeMode.REMUX, renditions);
  }

  private static TranscodeRequest oneSecondSegmentsOf(
      TranscodeMode mode, AudioRenditions renditions) {
    return requestBuilder(mode, "h264")
        .transcodeDecision(
            TranscodeDecision.builder()
                .transcodeMode(mode)
                .videoCodecFamily("h264")
                .videoDecision(VideoDecisionFixtures.forMode(mode))
                .audioRenditions(Optional.of(renditions))
                .subtitleDecision(SubtitleDecisions.EXCLUDED)
                .build())
        .attemptId(UUID.randomUUID())
        .targetSegmentDuration(1)
        .build();
  }

  // The decode times of the samples of a rendition's media segment at the path.
  private static List<Long> decodeTimesOf(RecordingSegmentSink sink, String path) {
    var initialization = path.substring(0, path.indexOf('/')) + "/init.mp4";
    var movie =
        Mp4Samples.read(IsoBoxes.concat(sink.contentOf(initialization), sink.contentOf(path)));
    return movie.samplesOf(movie.audioTrack()).stream().map(Sample::decodeTime).toList();
  }

  private static AudioRendition copiedRendition(int streamIndex) {
    return copiedRenditionBuilder(streamIndex).build();
  }

  private static AudioRendition.AudioRenditionBuilder copiedRenditionBuilder(int streamIndex) {
    return AudioRendition.builder()
        .streamIndex(streamIndex)
        .decision(AudioDecision.builder().mode(AudioMode.COPY).codec("aac").channels(2).build());
  }

  // A fragment of the second's video from a keyframe and the audio samples it carries from the
  // second's start.
  private static byte[] oneSecondOfVideoWithAudio(int second, Integer... audioDurations) {
    return IsoBoxes.concat(
        IsoBoxes.moof(
            oneSecondOfVideoFrom(second),
            IsoBoxes.audioTraf()
                .baseMediaDecodeTime(second * 48_000L)
                .sampleDurations(List.of(audioDurations))
                .build()),
        IsoBoxes.mdat(1 + audioDurations.length));
  }

  private static IsoBoxes.TrackFragment oneSecondOfVideoFrom(int second) {
    return IsoBoxes.videoTraf()
        .baseMediaDecodeTime(second * 24_000L)
        .sampleDurations(List.of(24_000))
        .firstSampleFlags(IsoBoxes.SYNC_SAMPLE_FLAGS)
        .build();
  }

  @Test
  @DisplayName(
      "Should refuse to start a producer without launching FFmpeg when no encoder of the codec"
          + " family is advertised")
  void
      shouldRefuseToStartAProducerWithoutLaunchingFfmpegWhenNoEncoderOfTheCodecFamilyIsAdvertised() {
    executor = engineLaunching(runningProcess(), createCapabilityService(true, noHardware()));
    var request = createRequest(TranscodeMode.FULL_TRANSCODE, "vp9");

    var thrown =
        catchThrowable(
            () ->
                executor.startProducer(
                    request, new RecordingSegmentSink(), SegmentMemoryBudget.forSlots(1)));

    assertThat(thrown)
        .isInstanceOf(UnadvertisedCodecFamilyException.class)
        .hasMessage("The worker advertises no encoder for codec family vp9");
    assertThat(launcher.hasLaunchedAny()).isFalse();
  }

  @Test
  @DisplayName(
      "Should launch FFmpeg with the software encoder when the available hardware encoder does not"
          + " force the job's codec profile and level")
  void
      shouldLaunchFfmpegWithTheSoftwareEncoderWhenTheAvailableHardwareEncoderDoesNotForceTheJobsCodecProfileAndLevel() {
    var hardware =
        HardwareEncodingCapability.builder()
            .available(true)
            .encoders(Set.of("h264_qsv"))
            .accelerator("qsv")
            .build();
    executor = engineLaunching(runningProcess(), createCapabilityService(true, hardware));
    var request = createRequest(TranscodeMode.FULL_TRANSCODE, "h264");

    var producer =
        executor.startProducer(
            request, new RecordingSegmentSink(), SegmentMemoryBudget.forSlots(1));

    producer.stop();
    assertThat(launcher.command(request.attemptId())).containsSubsequence("-c:v", "libx264");
  }

  @Test
  @DisplayName(
      "Should launch FFmpeg with the software encoder when no hardware encoder is available")
  void shouldLaunchFfmpegWithTheSoftwareEncoderWhenNoHardwareEncoderIsAvailable() {
    executor = engineLaunching(runningProcess(), createCapabilityService(true, noHardware()));
    var request = createRequest(TranscodeMode.FULL_TRANSCODE, "av1");

    var producer =
        executor.startProducer(
            request, new RecordingSegmentSink(), SegmentMemoryBudget.forSlots(1));

    producer.stop();
    assertThat(launcher.command(request.attemptId())).containsSubsequence("-c:v", "libsvtav1");
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = TranscodeMode.class,
      names = {"REMUX", "AUDIO_TRANSCODE"})
  @DisplayName("Should launch FFmpeg copying the video when the mode keeps the video stream")
  void shouldLaunchFfmpegCopyingTheVideoWhenTheModeKeepsTheVideoStream(TranscodeMode mode) {
    executor = engineLaunching(runningProcess(), createCapabilityService(true, noHardware()));
    var request = createRequest(mode, "h264");

    var producer =
        executor.startProducer(
            request, new RecordingSegmentSink(), SegmentMemoryBudget.forSlots(1));

    producer.stop();
    assertThat(launcher.command(request.attemptId())).containsSubsequence("-c:v", "copy");
  }

  @Test
  @DisplayName("Should reject producer start when FFmpeg cannot fragment mp4 output")
  void shouldRejectProducerStartWhenFfmpegCannotFragmentMp4Output() {
    var capabilityService =
        new TranscodeCapabilityService(
            "ffmpeg",
            command -> {
              if (String.join(" ", command.command()).contains("muxer=mp4")) {
                return new FakeProcess("Muxer mp4 [MP4 (MPEG-4 Part 14)]:", 0);
              }

              return new FakeProcess("ffmpeg version 4.4.2", 0);
            });
    capabilityService.detectCapabilities();
    executor = engineLaunching(runningProcess(), capabilityService);
    var request = createRequest(TranscodeMode.FULL_TRANSCODE, "av1");

    var thrown =
        catchThrowable(
            () ->
                executor.startProducer(
                    request, new RecordingSegmentSink(), SegmentMemoryBudget.forSlots(1)));

    assertThat(launcher.hasLaunchedAny()).isFalse();
    assertThat(thrown)
        .isInstanceOf(TranscodeException.class)
        .hasMessage(
            "FFmpeg is unavailable: Missing mp4 muxer options: "
                + "-frag_duration, cmaf, delay_moov, skip_trailer, frag_keyframe, frag_discont");
  }

  private FfmpegTranscodeEngine engineLaunching(
      ScriptedProcess process, TranscodeCapabilityService capabilities) {
    launcher = new ScriptedProcessLauncher(_ -> process);
    return FfmpegTranscodeEngine.builder()
        .commandBuilder(new FfmpegCommandBuilder("ffmpeg", Duration.ofSeconds(1)))
        .capabilityService(capabilities)
        .launcher(launcher)
        .encoderStallTimeout(FfmpegTranscodeEngine.DEFAULT_ENCODER_STALL_TIMEOUT)
        .build();
  }

  private static ScriptedProcess runningProcess() {
    return ScriptedProcessLauncher.runningProcessBuilder().build();
  }

  private static HardwareEncodingCapability noHardware() {
    return HardwareEncodingCapability.builder().available(false).encoders(Set.of()).build();
  }

  private TranscodeCapabilityService createCapabilityService(
      boolean available, HardwareEncodingCapability hwCapability) {
    var service =
        new TranscodeCapabilityService(
            "ffmpeg", command -> new FakeProcess("ffmpeg version 7.0", available ? 0 : 1));
    if (!available) {
      return service;
    }

    var outputs =
        Map.of(
            "ffmpeg", (Process) new FakeProcess("ffmpeg version 7.0", 0),
            "mp4", (Process) new FakeProcess(FRAGMENTED_MP4_MUXER_HELP, 0),
            "hwaccels",
                (Process)
                    new FakeProcess(
                        hwCapability.available()
                            ? "Hardware acceleration methods:\ncuda\n"
                            : "Hardware acceleration methods:\n",
                        0),
            "encoders", (Process) new FakeProcess(buildEncoderOutput(hwCapability.encoders()), 0));

    var testService =
        new TranscodeCapabilityService(
            "ffmpeg",
            command -> {
              var cmdStr = String.join(" ", command.command());
              if (cmdStr.contains("-version")) {
                return outputs.get("ffmpeg");
              }

              if (cmdStr.contains("muxer=mp4")) {
                return outputs.get("mp4");
              }

              if (cmdStr.contains("-hwaccels")) {
                return outputs.get("hwaccels");
              }

              if (cmdStr.contains("-encoders")) {
                return outputs.get("encoders");
              }

              // The trial encode that proves a listed hardware encoder works.
              if (cmdStr.contains("-f null")) {
                return new FakeProcess("", 0);
              }

              return new FakeProcess("", 1);
            });
    testService.detectCapabilities();
    return testService;
  }

  private String buildEncoderOutput(Set<String> encoders) {
    var sb = new StringBuilder();
    for (var encoder : encoders) {
      sb.append(" V....D ")
          .append(encoder)
          .append("           ")
          .append(encoder)
          .append(" encoder\n");
    }

    return sb.toString();
  }
}
