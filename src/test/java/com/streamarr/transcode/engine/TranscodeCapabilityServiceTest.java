package com.streamarr.transcode.engine;

import static com.streamarr.transcode.fixtures.FfmpegMuxerHelpFixtures.FRAGMENTED_MP4_MUXER_HELP;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@Tag("UnitTest")
@DisplayName("Transcode Capability Service Tests")
class TranscodeCapabilityServiceTest {

  private static final EncoderBackend H264_NVENC =
      EncoderBackend.builder()
          .codecFamily(CodecFamily.H264)
          .encoder("h264_nvenc")
          .hardware(true)
          .build();

  @Test
  @DisplayName("Should report unavailable when FFmpeg not installed")
  void shouldReportUnavailableWhenFfmpegNotInstalled() {
    var service =
        new TranscodeCapabilityService(
            "ffmpeg",
            _ -> {
              throw new IOException("No such file or directory");
            });

    service.detectCapabilities();

    assertThat(service.isFfmpegAvailable()).isFalse();
    assertThat(service.getUnavailableReason()).isEqualTo("FFmpeg not found");
  }

  @Test
  @DisplayName("Should report version probe failure when version probe exits unsuccessfully")
  void shouldReportVersionProbeFailureWhenVersionProbeExitsUnsuccessfully() {
    var service = new TranscodeCapabilityService("ffmpeg", _ -> createProcess("", 1));

    service.detectCapabilities();

    assertThat(service.isFfmpegAvailable()).isFalse();
    assertThat(service.getUnavailableReason()).isEqualTo("FFmpeg version probe failed");
  }

  @Test
  @DisplayName("Should report version probe failure when version probe throws")
  void shouldReportVersionProbeFailureWhenVersionProbeThrows() {
    var service =
        new TranscodeCapabilityService(
            "ffmpeg",
            _ -> {
              throw new IllegalStateException("probe failed");
            });

    service.detectCapabilities();

    assertThat(service.isFfmpegAvailable()).isFalse();
    assertThat(service.getUnavailableReason()).isEqualTo("FFmpeg version probe failed");
  }

  @Test
  @DisplayName("Should restore interrupt when version probe is interrupted")
  void shouldRestoreInterruptWhenVersionProbeIsInterrupted() {
    var interruptedProcess =
        new FakeProcess("", 0) {
          @Override
          public int waitFor() throws InterruptedException {
            throw new InterruptedException("probe interrupted");
          }
        };
    var service = new TranscodeCapabilityService("ffmpeg", _ -> interruptedProcess);

    try {
      service.detectCapabilities();

      assertThat(service.isFfmpegAvailable()).isFalse();
      assertThat(service.getUnavailableReason()).isEqualTo("FFmpeg version probe interrupted");
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  @DisplayName("Should name the missing options when the mp4 muxer cannot fragment its output")
  void shouldNameTheMissingOptionsWhenTheMp4MuxerCannotFragmentItsOutput() {
    var outputs =
        Map.of(
            "ffmpeg",
            createProcess("ffmpeg version 4.1.11", 0),
            "mp4",
            createProcess(
                """
                mov/mp4/tgp/psp/tg2/ipod/ismv/f4v muxer AVOptions:
                  -movflags          <flags>      E.......... MOV muxer flags (default 0)
                     delay_moov                   E.......... Delay writing the initial moov
                     frag_discont                 E.......... Signal a discontinuous fragment
                     frag_keyframe                E.......... Fragment at video keyframes
                     skip_trailer                 E.......... Skip writing the trailer
                  -min_frag_duration <int>        E.......... Minimum fragment duration
                """,
                0));
    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));

    service.detectCapabilities();

    assertThat(service.isFfmpegAvailable()).isFalse();
    assertThat(service.getUnavailableReason())
        .isEqualTo("Missing mp4 muxer options: -frag_duration, cmaf");
  }

  @Test
  @DisplayName("Should report mp4 muxer probe failure when capability probe exits unsuccessfully")
  void shouldReportMp4MuxerProbeFailureWhenCapabilityProbeExitsUnsuccessfully() {
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.2", 0),
            "mp4", createProcess(FRAGMENTED_MP4_MUXER_HELP, 1));
    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));

    service.detectCapabilities();

    assertThat(service.isFfmpegAvailable()).isFalse();
    assertThat(service.getUnavailableReason())
        .isEqualTo("FFmpeg mp4 muxer capability probe failed");
  }

  @Test
  @DisplayName("Should report mp4 muxer probe failure when capability probe throws")
  void shouldReportMp4MuxerProbeFailureWhenCapabilityProbeThrows() {
    var service =
        new TranscodeCapabilityService(
            "ffmpeg",
            command -> {
              if (command.command().contains("muxer=mp4")) {
                throw new IllegalStateException("probe failed");
              }

              return createProcess("ffmpeg version 8.1.2", 0);
            });

    service.detectCapabilities();

    assertThat(service.isFfmpegAvailable()).isFalse();
    assertThat(service.getUnavailableReason())
        .isEqualTo("FFmpeg mp4 muxer capability probe failed");
  }

  @Test
  @DisplayName("Should restore interrupt when the mp4 muxer capability probe is interrupted")
  void shouldRestoreInterruptWhenTheMp4MuxerCapabilityProbeIsInterrupted() {
    var interruptedProcess =
        new FakeProcess(FRAGMENTED_MP4_MUXER_HELP, 0) {
          @Override
          public int waitFor() throws InterruptedException {
            throw new InterruptedException("probe interrupted");
          }
        };
    var outputs =
        Map.of(
            "ffmpeg",
            createProcess("ffmpeg version 8.1.2", 0),
            "mp4",
            (Process) interruptedProcess);
    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));

    try {
      service.detectCapabilities();

      assertThat(service.isFfmpegAvailable()).isFalse();
      assertThat(service.getUnavailableReason())
          .isEqualTo("FFmpeg mp4 muxer capability probe interrupted");
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  @DisplayName("Should report CPU only when no GPU detected")
  void shouldReportCpuOnlyWhenNoGpuDetected() {
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 7.0", 0),
            "hwaccels", createProcess("Hardware acceleration methods:\n", 0),
            "encoders", createProcess("", 0));

    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));

    service.detectCapabilities();

    assertThat(service.isFfmpegAvailable()).isTrue();
    assertThat(service.getHardwareEncodingCapability().available()).isFalse();
  }

  @Test
  @DisplayName("Should use software when a compiled hardware encoder cannot encode frames")
  void shouldUseSoftwareWhenACompiledHardwareEncoderCannotEncodeFrames() {
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.2", 0),
            "encoders", createProcess("V....D h264_vaapi VAAPI H.264 encoder", 0),
            "hwaccels", createProcess("Hardware acceleration methods:\nvaapi\n", 0),
            "h264_vaapi", createProcess("No usable device", 218));
    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));

    service.detectCapabilities();

    assertThat(service.isFfmpegAvailable()).isTrue();
    assertThat(service.getHardwareEncodingCapability().available()).isFalse();
    assertThat(service.getHardwareEncodingCapability().encoders()).isEmpty();
    assertThat(service.resolveEncoder("h264")).map(EncoderBackend::encoder).contains("libx264");
  }

  @Test
  @DisplayName("Should retain usable hardware when another compiled encoder fails")
  void shouldRetainUsableHardwareWhenAnotherCompiledEncoderFails() {
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.2", 0),
            "encoders",
                createProcess(
                    """
                    V....D h264_vaapi VAAPI H.264 encoder
                    V....D h264_nvenc NVENC H.264 encoder
                    """,
                    0),
            "hwaccels", createProcess("Hardware acceleration methods:\ncuda\n", 0),
            "h264_vaapi", createProcess("No usable device", 218),
            "h264_nvenc", createProcess("", 0));
    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));

    service.detectCapabilities();

    assertThat(service.getHardwareEncodingCapability().available()).isTrue();
    assertThat(service.getHardwareEncodingCapability().encoders()).containsExactly("h264_nvenc");
  }

  @Test
  @DisplayName("Should terminate encoder validation when it exceeds its deadline")
  void shouldTerminateEncoderValidationWhenItExceedsItsDeadline() {
    var encoderProcess = TimedEncoderProcess.builder().interrupted(false).build();
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.2", 0),
            "encoders", createProcess("V....D h264_nvenc NVENC H.264 encoder", 0),
            "h264_nvenc", encoderProcess);
    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));

    service.detectCapabilities();

    assertThat(encoderProcess.isAlive()).isFalse();
    assertThat(service.resolveEncoder("h264")).map(EncoderBackend::encoder).contains("libx264");
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  @DisplayName("Should report incomplete cleanup when encoder validation does not terminate")
  void shouldReportIncompleteCleanupWhenEncoderValidationDoesNotTerminate(CapturedOutput output) {
    var encoderProcess = TimedEncoderProcess.builder().ignoresTermination(true).build();
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.2", 0),
            "encoders", createProcess("V....D h264_nvenc NVENC H.264 encoder", 0),
            "h264_nvenc", encoderProcess);
    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));

    service.detectCapabilities();

    assertThat(service.resolveEncoder("h264")).map(EncoderBackend::encoder).contains("libx264");
    assertThat(output).contains("Encoder validation did not exit after termination");
  }

  @Test
  @DisplayName("Should terminate encoder validation when detection is interrupted")
  void shouldTerminateEncoderValidationWhenDetectionIsInterrupted() {
    var encoderProcess = TimedEncoderProcess.builder().interrupted(true).build();
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.2", 0),
            "encoders", createProcess("V....D h264_nvenc NVENC H.264 encoder", 0),
            "h264_nvenc", encoderProcess);
    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));

    try {
      service.detectCapabilities();

      assertThat(Thread.currentThread().isInterrupted()).isTrue();
      assertThat(encoderProcess.isAlive()).isFalse();
      assertThat(service.workerVerifiedEncoders()).isEmpty();
      assertThat(service.resolveEncoder("h264")).isEmpty();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  @DisplayName("Should leave remaining encoders unstarted when validation is interrupted")
  void shouldLeaveRemainingEncodersUnstartedWhenValidationIsInterrupted() {
    var validationProcesses =
        new ArrayDeque<Process>(
            List.of(TimedEncoderProcess.builder().interrupted(true).build(), createProcess("", 0)));
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.2", 0),
            "encoders",
                createProcess(
                    """
                    V....D h264_nvenc NVENC H.264 encoder
                    V....D h264_qsv QSV H.264 encoder
                    """,
                    0),
            "hwaccels", createProcess("Hardware acceleration methods:\ncuda\nqsv\n", 0));
    var service =
        new TranscodeCapabilityService(
            "ffmpeg",
            command -> {
              if (command.command().contains("-c:v")) {
                return validationProcesses.removeFirst();
              }

              return resolveProcess(command, outputs);
            });

    try {
      service.detectCapabilities();

      assertThat(validationProcesses).hasSize(1);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
      assertThat(service.getHardwareEncodingCapability().encoders()).isEmpty();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  @DisplayName("Should use software when encoder validation cannot start")
  void shouldUseSoftwareWhenEncoderValidationCannotStart() {
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.2", 0),
            "encoders", createProcess("V....D h264_nvenc NVENC H.264 encoder", 0));
    var service =
        new TranscodeCapabilityService(
            "ffmpeg",
            command -> {
              if (command.command().contains("h264_nvenc")) {
                throw new IOException("Cannot launch validation process");
              }

              return resolveProcess(command, outputs);
            });

    service.detectCapabilities();

    assertThat(service.isFfmpegAvailable()).isTrue();
    assertThat(service.resolveEncoder("h264")).map(EncoderBackend::encoder).contains("libx264");
  }

  @Test
  @DisplayName(
      "Should resolve libx265 when hevc_nvenc encodes a frame but refuses the B-frames and"
          + " lookahead that every NVENC job passes")
  void
      shouldResolveLibx265WhenHevcNvencEncodesAFrameButRefusesTheBFramesAndLookaheadThatEveryNvencJobPasses() {
    // A GPU whose HEVC encoder has no B-frames encodes a frame with the encoder's defaults, and
    // FFmpeg refuses to open it with -bf 3.
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.3", 0),
            "hwaccels", createProcess("Hardware acceleration methods:\ncuda\n", 0),
            "encoders",
                createProcess(
                    "V....D hevc_nvenc           NVIDIA NVENC hevc encoder (codec hevc)\n", 0));
    var service =
        new TranscodeCapabilityService(
            "ffmpeg",
            command -> {
              if (command.command().contains("hevc_nvenc") && command.command().contains("-bf")) {
                return createProcess("", 1);
              }

              return resolveProcess(command, outputs);
            });

    service.detectCapabilities();

    assertThat(service.getHardwareEncodingCapability().encoders()).isEmpty();
    assertThat(service.resolveEncoder("hevc")).map(EncoderBackend::encoder).contains("libx265");
  }

  @Test
  @DisplayName("Should detect NVENC capability when NVENC encoders are available")
  void shouldDetectNvencCapabilityWhenNvencEncodersAreAvailable() {
    var encoderOutput =
        """
        V....D h264_nvenc           NVIDIA NVENC H.264 encoder (codec h264)
        V....D hevc_nvenc           NVIDIA NVENC hevc encoder (codec hevc)
        V....D av1_nvenc            NVIDIA NVENC av1 encoder (codec av1)
        """;

    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 7.0", 0),
            "hwaccels", createProcess("Hardware acceleration methods:\ncuda\n", 0),
            "encoders", createProcess(encoderOutput, 0));

    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));

    service.detectCapabilities();

    assertThat(service.isFfmpegAvailable()).isTrue();
    assertThat(service.getHardwareEncodingCapability().available()).isTrue();
    assertThat(service.getHardwareEncodingCapability().encoders())
        .contains("h264_nvenc", "hevc_nvenc", "av1_nvenc");
  }

  @ParameterizedTest(name = "{0} resolves to {1} when FFmpeg lists [{3}]")
  @CsvSource(
      delimiterString = "|",
      textBlock =
          """
          h264 | libx264   | h264_qsv   | V....D h264_qsv             H.264 (Intel Quick Sync Video acceleration) (codec h264)
          hevc | libx265   | hevc_vaapi | V....D hevc_vaapi           H.265/HEVC (VAAPI) (codec hevc)
          av1  | libsvtav1 | av1_nvenc  | V....D av1_nvenc            NVIDIA NVENC av1 encoder (codec av1)
          av1  | libsvtav1 | h264_nvenc | V....D h264_nvenc           NVIDIA NVENC H.264 encoder (codec h264)
          av1  | libsvtav1 | ''         | ''
          h264 | libx264   | ''         | ''
          """)
  @DisplayName(
      "Should resolve the software encoder of the codec family when no hardware encoder forces the"
          + " job's codec profile and level")
  void
      shouldResolveTheSoftwareEncoderOfTheCodecFamilyWhenNoHardwareEncoderForcesTheJobsCodecProfileAndLevel(
          String codecFamily,
          String expectedEncoder,
          String detectedHardwareEncoders,
          String encoderOutput) {
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 7.0", 0),
            "hwaccels", createProcess("Hardware acceleration methods:\ncuda\n", 0),
            "encoders", createProcess(encoderOutput, 0));

    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));
    service.detectCapabilities();

    assertThat(String.join(",", service.getHardwareEncodingCapability().encoders()))
        .isEqualTo(detectedHardwareEncoders);
    assertThat(service.resolveEncoder(codecFamily))
        .map(EncoderBackend::encoder)
        .contains(expectedEncoder);
  }

  @ParameterizedTest(name = "{0} resolves to {1}")
  @CsvSource({"h264, h264_nvenc", "hevc, hevc_nvenc"})
  @DisplayName(
      "Should resolve the NVENC encoder as keyframe-verified when it passes its test encode")
  void shouldResolveTheNvencEncoderAsKeyframeVerifiedWhenItPassesItsTestEncode(
      String codecFamily, String nvencEncoder) {
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.3", 0),
            "hwaccels", createProcess("Hardware acceleration methods:\ncuda\n", 0),
            "encoders",
                createProcess(
                    """
                    V....D h264_nvenc           NVIDIA NVENC H.264 encoder (codec h264)
                    V....D hevc_nvenc           NVIDIA NVENC hevc encoder (codec hevc)
                    """,
                    0));
    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));

    service.detectCapabilities();

    var nvenc =
        EncoderBackend.builder()
            .codecFamily(CodecFamily.named(codecFamily).orElseThrow())
            .encoder(nvencEncoder)
            .hardware(true)
            .build();
    assertThat(service.resolveEncoder(codecFamily)).contains(nvenc);
    assertThat(service.workerVerifiedEncoders())
        .contains(WorkerVerifiedEncoder.builder().backend(nvenc).keyframeVerified(true).build());
  }

  @Test
  @DisplayName(
      "Should resolve the first usable hardware encoder in the preference order on every call when"
          + " FFmpeg lists several hardware encoders for H.264")
  void
      shouldResolveTheFirstUsableHardwareEncoderInThePreferenceOrderOnEveryCallWhenFfmpegListsSeveralHardwareEncodersForH264() {
    var encoderOutput =
        """
        V....D h264_amf             AMD AMF H.264 Encoder (codec h264)
        V....D h264_qsv             H.264 (Intel Quick Sync Video acceleration) (codec h264)
        V....D h264_vaapi           H.264/AVC (VAAPI) (codec h264)
        V....D h264_nvenc           NVIDIA NVENC H.264 encoder (codec h264)
        """;

    for (var detection = 0; detection < 3; detection++) {
      var outputs =
          Map.of(
              "ffmpeg", createProcess("ffmpeg version 8.1.3", 0),
              "hwaccels", createProcess("Hardware acceleration methods:\ncuda\nqsv\n", 0),
              "encoders", createProcess(encoderOutput, 0));
      var service =
          new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));
      service.detectCapabilities();

      assertThat(service.getHardwareEncodingCapability().encoders())
          .containsExactlyInAnyOrder("h264_amf", "h264_qsv", "h264_vaapi", "h264_nvenc");
      assertThat(List.of(service.resolveEncoder("h264"), service.resolveEncoder("h264")))
          .allSatisfy(
              backend -> assertThat(backend).map(EncoderBackend::encoder).contains("h264_nvenc"));
    }
  }

  @Test
  @DisplayName("Should detect QSV capability when QSV encoder is available")
  void shouldDetectQsvCapabilityWhenQsvEncoderIsAvailable() {
    var encoderOutput =
        """
        V....D h264_qsv             H.264 / AVC / MPEG-4 AVC / MPEG-4 part 10 (Intel Quick Sync Video acceleration) (codec h264)
        """;

    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 7.0", 0),
            "hwaccels", createProcess("Hardware acceleration methods:\nqsv\n", 0),
            "encoders", createProcess(encoderOutput, 0));

    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));
    service.detectCapabilities();

    assertThat(service.getHardwareEncodingCapability().available()).isTrue();
    assertThat(service.getHardwareEncodingCapability().encoders()).containsExactly("h264_qsv");
  }

  @Test
  @DisplayName("Should advertise for every codec family the encoder backend that jobs run")
  void shouldAdvertiseForEveryCodecFamilyTheEncoderBackendThatJobsRun() {
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.2", 0),
            "encoders",
                createProcess(
                    """
                    V....D h264_nvenc NVENC H.264 encoder
                    V....D hevc_vaapi VAAPI H.265 encoder
                    """,
                    0),
            "hwaccels", createProcess("Hardware acceleration methods:\ncuda\n", 0),
            "hevc_vaapi", createProcess("No usable device", 218));
    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));

    service.detectCapabilities();

    var advertised = service.workerVerifiedEncoders();
    var codecFamilies =
        Map.of("h264", CodecFamily.H264, "hevc", CodecFamily.HEVC, "av1", CodecFamily.AV1);
    assertThat(advertised)
        .extracting(encoder -> encoder.backend().codecFamily())
        .containsExactlyInAnyOrderElementsOf(codecFamilies.values());
    codecFamilies.forEach((familyName, family) ->
        assertThat(advertised)
            .filteredOn(encoder -> encoder.backend().codecFamily() == family)
            .singleElement()
            .extracting(WorkerVerifiedEncoder::backend)
            .isEqualTo(service.resolveEncoder(familyName).orElseThrow()));
    assertThat(advertised)
        .containsExactlyInAnyOrder(
            WorkerVerifiedEncoder.builder()
                .backend(
                    EncoderBackend.builder()
                        .codecFamily(CodecFamily.H264)
                        .encoder("h264_nvenc")
                        .hardware(true)
                        .build())
                .keyframeVerified(true)
                .build(),
            WorkerVerifiedEncoder.builder()
                .backend(softwareBackend(CodecFamily.HEVC, "libx265"))
                .keyframeVerified(true)
                .build(),
            WorkerVerifiedEncoder.builder()
                .backend(softwareBackend(CodecFamily.AV1, "libsvtav1"))
                .keyframeVerified(true)
                .build());
  }

  @Test
  @DisplayName(
      "Should advertise and run no encoder for a codec family when its software encoder fails its"
          + " test encode")
  void shouldAdvertiseAndRunNoEncoderForACodecFamilyWhenItsSoftwareEncoderFailsItsTestEncode() {
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.2", 0),
            "encoders", createProcess("", 0),
            "libsvtav1", createProcess("Unknown encoder 'libsvtav1'", 8));
    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));

    service.detectCapabilities();

    assertThat(service.workerVerifiedEncoders())
        .extracting(encoder -> encoder.backend().encoder())
        .containsExactlyInAnyOrder("libx264", "libx265");
    assertThat(service.resolveEncoder("av1")).isEmpty();
  }

  @Test
  @DisplayName("Should advertise no encoder when FFmpeg is unavailable")
  void shouldAdvertiseNoEncoderWhenFfmpegIsUnavailable() {
    var service = new TranscodeCapabilityService("ffmpeg", _ -> createProcess("", 1));

    service.detectCapabilities();

    assertThat(service.workerVerifiedEncoders()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep a withdrawn hardware encoder withdrawn when it fails again while its recheck runs")
  void shouldKeepAWithdrawnHardwareEncoderWithdrawnWhenItFailsAgainWhileItsRecheckRuns() {
    var nvenc =
        EncoderBackend.builder()
            .codecFamily(CodecFamily.H264)
            .encoder("h264_nvenc")
            .hardware(true)
            .build();
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 7.0", 0),
            "hwaccels", createProcess("Hardware acceleration methods:\ncuda\n", 0),
            "encoders", createProcess("V....D h264_nvenc NVENC H.264 encoder", 0));
    var duringRecheck = new AtomicReference<Runnable>(() -> {});
    var service =
        new TranscodeCapabilityService(
            "ffmpeg",
            command -> {
              if (command.command().contains("h264_nvenc")) {
                duringRecheck.get().run();
              }

              return resolveProcess(command, outputs);
            });
    service.detectCapabilities();
    service.withdraw(nvenc);
    duringRecheck.set(() -> service.withdraw(nvenc));

    var changed = service.recheckWithdrawnEncoders();

    assertThat(changed).isFalse();
    assertThat(service.hasWithdrawnEncoders()).isTrue();
    assertThat(service.workerVerifiedEncoders())
        .extracting(encoder -> encoder.backend().encoder())
        .doesNotContain("h264_nvenc");
  }

  @Test
  @DisplayName(
      "Should keep a withdrawn hardware encoder withdrawn and start no test encode when its"
          + " recheck runs on an interrupted thread")
  void
      shouldKeepAWithdrawnHardwareEncoderWithdrawnAndStartNoTestEncodeWhenItsRecheckRunsOnAnInterruptedThread() {
    var nvencTestEncodes = testEncodes(createProcess("", 0), createProcess("", 0));
    var service = detectH264Nvenc(nvencTestEncodes);
    service.withdraw(H264_NVENC);
    Thread.currentThread().interrupt();

    try {
      var changed = service.recheckWithdrawnEncoders();

      assertThat(changed).isFalse();
      assertThat(service.hasWithdrawnEncoders()).isTrue();
      assertThat(service.resolveEncoder("h264")).map(EncoderBackend::encoder).contains("libx264");
      assertThat(nvencTestEncodes).hasSize(1);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  @DisplayName(
      "Should keep a withdrawn hardware encoder withdrawn and restore the interrupt when its"
          + " recheck is interrupted during the test encode")
  void
      shouldKeepAWithdrawnHardwareEncoderWithdrawnAndRestoreTheInterruptWhenItsRecheckIsInterruptedDuringTheTestEncode() {
    var interruptedTestEncode = TimedEncoderProcess.builder().interrupted(true).build();
    var service = detectH264Nvenc(testEncodes(createProcess("", 0), interruptedTestEncode));
    service.withdraw(H264_NVENC);

    try {
      var changed = service.recheckWithdrawnEncoders();

      assertThat(changed).isFalse();
      assertThat(service.hasWithdrawnEncoders()).isTrue();
      assertThat(service.resolveEncoder("h264")).map(EncoderBackend::encoder).contains("libx264");
      assertThat(interruptedTestEncode.isAlive()).isFalse();
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  // The interrupt ends the wait for the listing's FFmpeg to exit, after detection read the listing.
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"-encoders", "-hwaccels"})
  @DisplayName(
      "Should restore the interrupt, start no further FFmpeg and offer no software encoder when"
          + " detection is interrupted during a listing")
  void
      shouldRestoreTheInterruptStartNoFurtherFfmpegAndOfferNoSoftwareEncoderWhenDetectionIsInterruptedDuringAListing(
          String listing) {
    var listings =
        Map.of(
            "-encoders", "V....D h264_nvenc NVENC H.264 encoder",
            "-hwaccels", "Hardware acceleration methods:\ncuda\n");
    var interruptedListing =
        new FakeProcess(listings.get(listing), 0) {
          @Override
          public int waitFor() throws InterruptedException {
            throw new InterruptedException("listing interrupted");
          }
        };
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.3", 0),
            "encoders", createProcess(listings.get("-encoders"), 0));
    var started = new ArrayList<List<String>>();
    var service =
        new TranscodeCapabilityService(
            "ffmpeg",
            command -> {
              started.add(List.copyOf(command.command()));
              if (command.command().contains(listing)) {
                return interruptedListing;
              }

              return resolveProcess(command, outputs);
            });

    try {
      service.detectCapabilities();

      assertThat(Thread.currentThread().isInterrupted()).isTrue();
      assertThat(started.getLast()).contains(listing);
      assertThat(service.softwareEncoders()).isEmpty();
    } finally {
      Thread.interrupted();
    }
  }

  private static Deque<Process> testEncodes(Process... inOrder) {
    return new ArrayDeque<>(List.of(inOrder));
  }

  // A service that detected h264_nvenc. Detection takes the first of the encoder's test encodes,
  // and each recheck the next.
  private TranscodeCapabilityService detectH264Nvenc(Deque<Process> nvencTestEncodes) {
    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 8.1.3", 0),
            "hwaccels", createProcess("Hardware acceleration methods:\ncuda\n", 0),
            "encoders", createProcess("V....D h264_nvenc NVENC H.264 encoder", 0));
    var service =
        new TranscodeCapabilityService(
            "ffmpeg",
            command -> {
              if (command.command().contains("h264_nvenc")) {
                return nvencTestEncodes.removeFirst();
              }

              return resolveProcess(command, outputs);
            });
    service.detectCapabilities();
    return service;
  }

  private static EncoderBackend softwareBackend(CodecFamily codecFamily, String encoder) {
    return EncoderBackend.builder()
        .codecFamily(codecFamily)
        .encoder(encoder)
        .hardware(false)
        .build();
  }

  private Process resolveProcess(ProcessBuilder command, Map<String, Process> outputs) {
    var arguments = command.command();
    var cmdStr = String.join(" ", arguments);
    if (cmdStr.contains("-version")) {
      return outputs.get("ffmpeg");
    }

    if (cmdStr.contains("muxer=mp4")) {
      return outputs.getOrDefault("mp4", createProcess(FRAGMENTED_MP4_MUXER_HELP, 0));
    }

    if (cmdStr.contains("-hwaccels")) {
      return outputs.get("hwaccels");
    }

    if (cmdStr.contains("-encoders")) {
      return outputs.get("encoders");
    }

    var encoderIndex = arguments.indexOf("-c:v");
    if (encoderIndex >= 0) {
      return outputs.getOrDefault(arguments.get(encoderIndex + 1), createProcess("", 0));
    }

    return createProcess("", 1);
  }

  @Test
  @DisplayName("Should resolve no encoder when the codec family is unknown")
  void shouldResolveNoEncoderWhenTheCodecFamilyIsUnknown() {
    var encoderOutput =
        """
        V....D h264_nvenc           NVIDIA NVENC H.264 encoder (codec h264)
        """;

    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 7.0", 0),
            "hwaccels", createProcess("Hardware acceleration methods:\ncuda\n", 0),
            "encoders", createProcess(encoderOutput, 0));

    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));
    service.detectCapabilities();

    assertThat(service.resolveEncoder("vp9")).isEmpty();
  }

  @Test
  @DisplayName("Should detect accelerator string when GPU present")
  void shouldDetectAcceleratorStringWhenGpuPresent() {
    var encoderOutput =
        """
        V....D h264_nvenc           NVIDIA NVENC H.264 encoder (codec h264)
        """;

    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 7.0", 0),
            "hwaccels", createProcess("Hardware acceleration methods:\ncuda\n", 0),
            "encoders", createProcess(encoderOutput, 0));

    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));
    service.detectCapabilities();

    assertThat(service.getHardwareEncodingCapability().accelerator()).isEqualTo("cuda");
  }

  @Test
  @DisplayName("Should concatenate multiple accelerators with comma")
  void shouldConcatenateMultipleAcceleratorsWithComma() {
    var encoderOutput =
        """
        V....D h264_nvenc           NVIDIA NVENC H.264 encoder (codec h264)
        """;

    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 7.0", 0),
            "hwaccels", createProcess("Hardware acceleration methods:\ncuda\ncuvid\n", 0),
            "encoders", createProcess(encoderOutput, 0));

    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));
    service.detectCapabilities();

    assertThat(service.getHardwareEncodingCapability().accelerator()).isEqualTo("cuda,cuvid");
  }

  @Test
  @DisplayName("Should detect VideoToolbox encoder on macOS")
  void shouldDetectVideoToolboxEncoderOnMacOs() {
    var encoderOutput =
        """
        V....D h264_videotoolbox    VideoToolbox H.264 Encoder (codec h264)
        """;

    var outputs =
        Map.of(
            "ffmpeg", createProcess("ffmpeg version 7.0", 0),
            "hwaccels", createProcess("Hardware acceleration methods:\nvideotoolbox\n", 0),
            "encoders", createProcess(encoderOutput, 0));

    var service =
        new TranscodeCapabilityService("ffmpeg", command -> resolveProcess(command, outputs));
    service.detectCapabilities();

    assertThat(service.getHardwareEncodingCapability().encoders()).contains("h264_videotoolbox");
  }

  private Process createProcess(String stdout, int exitCode) {
    return new FakeProcess(stdout, exitCode);
  }

  private static final class TimedEncoderProcess extends FakeProcess {

    private final boolean interrupted;
    private final boolean ignoresTermination;
    private boolean alive = true;
    private boolean terminationRequested;

    @Builder
    private TimedEncoderProcess(boolean interrupted, boolean ignoresTermination) {
      super("", 0);
      this.interrupted = interrupted;
      this.ignoresTermination = ignoresTermination;
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
      if (terminationRequested && !ignoresTermination) {
        alive = false;
        return true;
      }

      if (interrupted) {
        throw new InterruptedException("Encoder validation interrupted");
      }

      return false;
    }

    @Override
    public boolean isAlive() {
      return alive;
    }

    @Override
    public void destroy() {
      terminationRequested = true;
    }
  }
}
