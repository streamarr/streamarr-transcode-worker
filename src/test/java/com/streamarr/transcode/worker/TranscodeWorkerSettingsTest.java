package com.streamarr.transcode.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Transcode Worker Settings Tests")
class TranscodeWorkerSettingsTest {

  private static final UUID WORKER_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID SOURCE_NAMESPACE_ID =
      UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");

  @Test
  @DisplayName("Should use the local endpoint when only worker identity and media are configured")
  void shouldUseTheLocalEndpointWhenOnlyWorkerIdentityAndMediaAreConfigured() {
    var environment =
        Map.of(
            "TRANSCODE_WORKER_ID", WORKER_ID.toString(),
            "TRANSCODE_WORKER_SOURCE_NAMESPACE_ID", SOURCE_NAMESPACE_ID.toString(),
            "TRANSCODE_WORKER_SOURCE_ROOT", "/media");

    var settings = TranscodeWorkerSettings.fromEnvironment(environment);

    assertThat(settings.controlPlaneHost()).isEqualTo("127.0.0.1");
    assertThat(settings.controlPlanePort()).isEqualTo(9090);
  }

  @Test
  @DisplayName(
      "Should map required environment values with conservative defaults when loading settings")
  void shouldMapRequiredEnvironmentValuesWithConservativeDefaultsWhenLoadingSettings() {
    var settings = TranscodeWorkerSettings.fromEnvironment(requiredEnvironment());
    var worker = settings.workerConfiguration();

    assertThat(settings.controlPlaneHost()).isEqualTo("streamarr-server");
    assertThat(settings.controlPlanePort()).isEqualTo(9090);
    assertThat(settings.ffmpegPath()).isEqualTo("ffmpeg");
    assertThat(worker.workerId()).isEqualTo(WORKER_ID);
    assertThat(worker.availableSlots()).isEqualTo(1);
    assertThat(worker.sourceNamespaces()).containsEntry(SOURCE_NAMESPACE_ID, Path.of("/media"));
  }

  @Test
  @DisplayName("Should assign a fresh boot identity when settings are loaded again")
  void shouldAssignFreshBootIdentityWhenSettingsAreLoadedAgain() {
    var first = TranscodeWorkerSettings.fromEnvironment(requiredEnvironment());
    var second = TranscodeWorkerSettings.fromEnvironment(requiredEnvironment());

    assertThat(first.workerConfiguration().workerId())
        .isEqualTo(second.workerConfiguration().workerId());
    assertThat(first.workerConfiguration().bootId())
        .isNotEqualTo(second.workerConfiguration().bootId());
  }

  @Test
  @DisplayName("Should distinguish a missing UUID from an invalid UUID when loading settings")
  void shouldDistinguishMissingUuidFromInvalidUuidWhenLoadingSettings() {
    var environment = new HashMap<>(requiredEnvironment());
    environment.remove("TRANSCODE_WORKER_SOURCE_NAMESPACE_ID");

    assertThatThrownBy(() -> TranscodeWorkerSettings.fromEnvironment(environment))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("TRANSCODE_WORKER_SOURCE_NAMESPACE_ID is required");
  }

  @Test
  @DisplayName("Should reject a non-positive worker slot count when loading settings")
  void shouldRejectNonPositiveWorkerSlotCountWhenLoadingSettings() {
    var environment = new HashMap<>(requiredEnvironment());
    environment.put("TRANSCODE_WORKER_SLOTS", "0");

    assertThatThrownBy(() -> TranscodeWorkerSettings.fromEnvironment(environment))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("TRANSCODE_WORKER_SLOTS must be positive");
  }

  @Test
  @DisplayName("Should reject a worker configuration without capacity when loading settings")
  void shouldRejectWorkerConfigurationWithoutCapacityWhenLoadingSettings() {
    var configuration =
        TranscodeWorkerConfiguration.builder()
            .workerId(UUID.randomUUID())
            .bootId(UUID.randomUUID())
            .availableSlots(0)
            .backgroundProbeCapacity(new BackgroundProbeCapacity.Fixed(1))
            .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, Path.of("/media")));

    assertThatThrownBy(configuration::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Available slots must be positive");
  }

  @Test
  @DisplayName("Should map explicit worker process settings when loading settings")
  void shouldMapExplicitWorkerProcessSettingsWhenLoadingSettings() {
    var environment = new HashMap<>(requiredEnvironment());
    environment.put("TRANSCODE_WORKER_CONTROL_PLANE_PORT", "65535");
    environment.put("TRANSCODE_WORKER_SLOTS", "2");
    environment.put("TRANSCODE_WORKER_FFMPEG_PATH", "/usr/local/bin/ffmpeg");

    var settings = TranscodeWorkerSettings.fromEnvironment(environment);

    assertThat(settings.controlPlanePort()).isEqualTo(65_535);
    assertThat(settings.ffmpegPath()).isEqualTo("/usr/local/bin/ffmpeg");
    assertThat(settings.workerConfiguration().availableSlots()).isEqualTo(2);
  }

  @ParameterizedTest(name = "{0} cores")
  @ValueSource(ints = {1, 2, 72})
  @DisplayName(
      "Should adapt the background probe capacity up to the available cores when the capacity is"
          + " not configured")
  void shouldAdaptTheBackgroundProbeCapacityUpToTheAvailableCoresWhenTheCapacityIsNotConfigured(
      int availableCores) {
    var settings = TranscodeWorkerSettings.fromEnvironment(requiredEnvironment(), availableCores);

    assertThat(settings.workerConfiguration().backgroundProbeCapacity())
        .isEqualTo(new BackgroundProbeCapacity.Adaptive(availableCores));
  }

  @Test
  @DisplayName("Should adapt the background probe capacity when the capacity setting is blank")
  void shouldAdaptTheBackgroundProbeCapacityWhenTheCapacitySettingIsBlank() {
    var environment = new HashMap<>(requiredEnvironment());
    environment.put("TRANSCODE_WORKER_PROBE_CAPACITY", " ");

    var settings = TranscodeWorkerSettings.fromEnvironment(environment, 8);

    assertThat(settings.workerConfiguration().backgroundProbeCapacity())
        .isEqualTo(new BackgroundProbeCapacity.Adaptive(8));
  }

  @Test
  @DisplayName(
      "Should reject a worker configuration without a background probe capacity when building it")
  void shouldRejectAWorkerConfigurationWithoutABackgroundProbeCapacityWhenBuildingIt() {
    var configuration =
        TranscodeWorkerConfiguration.builder()
            .workerId(UUID.randomUUID())
            .bootId(UUID.randomUUID())
            .availableSlots(1)
            .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, Path.of("/media")));

    assertThatThrownBy(configuration::build)
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("backgroundProbeCapacity");
  }

  @ParameterizedTest(name = "{0} cores")
  @ValueSource(ints = {1, 72})
  @DisplayName("Should use the configured probe capacity whatever the host's cores")
  void shouldUseTheConfiguredProbeCapacityWhateverTheHostsCores(int availableCores) {
    var environment = new HashMap<>(requiredEnvironment());
    environment.put("TRANSCODE_WORKER_PROBE_CAPACITY", "12");

    var settings = TranscodeWorkerSettings.fromEnvironment(environment, availableCores);

    assertThat(settings.workerConfiguration().backgroundProbeCapacity())
        .isEqualTo(new BackgroundProbeCapacity.Fixed(12));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "0, TRANSCODE_WORKER_PROBE_CAPACITY must be positive",
    "-1, TRANSCODE_WORKER_PROBE_CAPACITY must be positive",
    "many, TRANSCODE_WORKER_PROBE_CAPACITY must be an integer"
  })
  @DisplayName(
      "Should refuse a probe capacity that is not a positive integer when loading settings")
  void shouldRefuseAProbeCapacityThatIsNotAPositiveIntegerWhenLoadingSettings(
      String capacity, String expectedMessage) {
    assertInvalidSetting("TRANSCODE_WORKER_PROBE_CAPACITY", capacity, expectedMessage);
  }

  @Test
  @DisplayName("Should read the subtitle extraction capacity when the environment sets it")
  void shouldReadTheSubtitleExtractionCapacityWhenTheEnvironmentSetsIt() {
    var environment = new HashMap<>(requiredEnvironment());
    environment.put("TRANSCODE_WORKER_SUBTITLE_EXTRACTION_CAPACITY", "3");

    var settings = TranscodeWorkerSettings.fromEnvironment(environment);

    assertThat(settings.workerConfiguration().subtitleExtractionCapacity()).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "Should grant one subtitle extraction unit when the environment does not set the capacity")
  void shouldGrantOneSubtitleExtractionUnitWhenTheEnvironmentDoesNotSetTheCapacity() {
    var settings = TranscodeWorkerSettings.fromEnvironment(requiredEnvironment());

    assertThat(settings.workerConfiguration().subtitleExtractionCapacity()).isEqualTo(1);
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "0, TRANSCODE_WORKER_SUBTITLE_EXTRACTION_CAPACITY must be positive",
    "-1, TRANSCODE_WORKER_SUBTITLE_EXTRACTION_CAPACITY must be positive",
    "many, TRANSCODE_WORKER_SUBTITLE_EXTRACTION_CAPACITY must be an integer"
  })
  @DisplayName(
      "Should refuse a subtitle extraction capacity that is not a positive integer when loading"
          + " settings")
  void shouldRefuseASubtitleExtractionCapacityThatIsNotAPositiveIntegerWhenLoadingSettings(
      String capacity, String expectedMessage) {
    assertInvalidSetting(
        "TRANSCODE_WORKER_SUBTITLE_EXTRACTION_CAPACITY", capacity, expectedMessage);
  }

  @Test
  @DisplayName(
      "Should refuse a subtitle extraction capacity below 1 when building the configuration")
  void shouldRefuseASubtitleExtractionCapacityBelow1WhenBuildingTheConfiguration() {
    var configuration =
        TranscodeWorkerConfiguration.builder()
            .workerId(UUID.randomUUID())
            .bootId(UUID.randomUUID())
            .availableSlots(1)
            .backgroundProbeCapacity(new BackgroundProbeCapacity.Fixed(1))
            .sourceNamespaces(Map.of(SOURCE_NAMESPACE_ID, Path.of("/media")))
            .subtitleExtractionCapacity(0);

    assertThatThrownBy(configuration::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Subtitle extraction capacity must be positive");
  }

  @Test
  @DisplayName("Should keep one playback slot when only the probe capacity is configured")
  void shouldKeepOnePlaybackSlotWhenOnlyTheProbeCapacityIsConfigured() {
    var environment = new HashMap<>(requiredEnvironment());
    environment.put("TRANSCODE_WORKER_PROBE_CAPACITY", "12");

    var settings = TranscodeWorkerSettings.fromEnvironment(environment, 72);

    assertThat(settings.workerConfiguration().availableSlots()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should refuse a background probe capacity below 1 when building the configuration")
  void shouldRefuseABackgroundProbeCapacityBelow1WhenBuildingTheConfiguration() {
    assertThatThrownBy(() -> new BackgroundProbeCapacity.Fixed(0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("A fixed background probe capacity must be positive");
    assertThatThrownBy(() -> new BackgroundProbeCapacity.Adaptive(0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The maximum background probe capacity must be positive");
  }

  @Test
  @DisplayName("Should explain invalid worker process settings when loading settings")
  void shouldExplainInvalidWorkerProcessSettingsWhenLoadingSettings() {
    assertInvalidSetting("TRANSCODE_WORKER_ID", "not-a-uuid", "TRANSCODE_WORKER_ID must be a UUID");
    assertInvalidSetting(
        "TRANSCODE_WORKER_CONTROL_PLANE_PORT",
        "65536",
        "TRANSCODE_WORKER_CONTROL_PLANE_PORT must not exceed 65535");
    assertInvalidSetting(
        "TRANSCODE_WORKER_SLOTS", "two", "TRANSCODE_WORKER_SLOTS must be an integer");
  }

  @Test
  @DisplayName("Should pause as the server does today when no pause setting is configured")
  void shouldPauseAsTheServerDoesTodayWhenNoPauseSettingIsConfigured() {
    var settings = TranscodeWorkerSettings.fromEnvironment(requiredEnvironment());

    assertThat(settings.workerConfiguration().pauseSettings())
        .isEqualTo(
            PauseSettings.builder()
                .seekPriorityHoldLimit(Duration.ofSeconds(3))
                .seekPriorityPositionMargin(Duration.ofSeconds(3))
                .holdBackHighWater(Duration.ofSeconds(60))
                .holdBackLowWater(Duration.ofSeconds(30))
                .build());
  }

  @Test
  @DisplayName("Should read each pause setting when the environment sets it")
  void shouldReadEachPauseSettingWhenTheEnvironmentSetsIt() {
    var environment = new HashMap<>(requiredEnvironment());
    environment.put("TRANSCODE_WORKER_SEEK_PRIORITY_HOLD_LIMIT", "1500ms");
    environment.put("TRANSCODE_WORKER_SEEK_PRIORITY_POSITION_MARGIN", "0s");
    environment.put("TRANSCODE_WORKER_HOLD_BACK_HIGH_WATER", "3m");
    environment.put("TRANSCODE_WORKER_HOLD_BACK_LOW_WATER", "1500ms");

    var settings = TranscodeWorkerSettings.fromEnvironment(environment);

    assertThat(settings.workerConfiguration().pauseSettings())
        .isEqualTo(
            PauseSettings.builder()
                .seekPriorityHoldLimit(Duration.ofMillis(1500))
                .seekPriorityPositionMargin(Duration.ZERO)
                .holdBackHighWater(Duration.ofMinutes(3))
                .holdBackLowWater(Duration.ofMillis(1500))
                .build());
  }

  @ParameterizedTest(name = "{0}={1}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          SEEK_PRIORITY_HOLD_LIMIT      | 0s   | TRANSCODE_WORKER_SEEK_PRIORITY_HOLD_LIMIT must be positive
          SEEK_PRIORITY_POSITION_MARGIN | -1ms | TRANSCODE_WORKER_SEEK_PRIORITY_POSITION_MARGIN must not be negative
          SEEK_PRIORITY_POSITION_MARGIN | 3    | TRANSCODE_WORKER_SEEK_PRIORITY_POSITION_MARGIN must be a duration such as 1s or 500ms
          HOLD_BACK_LOW_WATER           | 0s   | TRANSCODE_WORKER_HOLD_BACK_LOW_WATER must be positive
          HOLD_BACK_LOW_WATER           | -1ms | TRANSCODE_WORKER_HOLD_BACK_LOW_WATER must be positive
          HOLD_BACK_LOW_WATER           | 60s  | The hold-back high water must exceed the low water
          HOLD_BACK_LOW_WATER           | 61s  | The hold-back high water must exceed the low water
          HOLD_BACK_HIGH_WATER          | 30s  | The hold-back high water must exceed the low water
          HOLD_BACK_LOW_WATER           | 5999ms | The hold-back low water must cover the seek priority hold limit and position margin
          """)
  @DisplayName("Should refuse a pause setting that the worker cannot keep when loading settings")
  void shouldRefuseAPauseSettingThatTheWorkerCannotKeepWhenLoadingSettings(
      String setting, String value, String expectedMessage) {
    assertInvalidSetting("TRANSCODE_WORKER_" + setting, value, expectedMessage);
  }

  @Test
  @DisplayName("Should default to ffprobe on PATH when its executable is not configured")
  void shouldDefaultToFfprobeOnPathWhenItsExecutableIsNotConfigured() {
    var settings = TranscodeWorkerSettings.fromEnvironment(requiredEnvironment());

    assertThat(settings.ffprobePath()).isEqualTo("ffprobe");
  }

  @Test
  @DisplayName("Should use the configured ffprobe executable when loading settings")
  void shouldUseTheConfiguredFfprobeExecutableWhenLoadingSettings() {
    var environment = new HashMap<>(requiredEnvironment());
    environment.put("TRANSCODE_WORKER_FFPROBE_PATH", "/usr/local/bin/ffprobe");

    var settings = TranscodeWorkerSettings.fromEnvironment(environment);

    assertThat(settings.ffprobePath()).isEqualTo("/usr/local/bin/ffprobe");
  }

  @Test
  @DisplayName("Should target 250 ms fragments when the fragmentation target is not configured")
  void shouldTarget250MillisecondFragmentsWhenTheFragmentationTargetIsNotConfigured() {
    var settings = TranscodeWorkerSettings.fromEnvironment(requiredEnvironment());

    assertThat(settings.fragmentationTarget()).isEqualTo(Duration.ofMillis(250));
  }

  @Test
  @DisplayName("Should use the configured fragmentation target when loading settings")
  void shouldUseTheConfiguredFragmentationTargetWhenLoadingSettings() {
    var environment = new HashMap<>(requiredEnvironment());
    environment.put("TRANSCODE_WORKER_FRAGMENTATION_TARGET", "1s");

    var settings = TranscodeWorkerSettings.fromEnvironment(environment);

    assertThat(settings.fragmentationTarget()).isEqualTo(Duration.ofSeconds(1));
  }

  @ParameterizedTest
  @ValueSource(strings = {"0s", "-1s", "500ns"})
  @DisplayName(
      "Should reject a fragmentation target shorter than a microsecond when loading settings")
  void shouldRejectAFragmentationTargetShorterThanAMicrosecondWhenLoadingSettings(String target) {
    assertInvalidSetting(
        "TRANSCODE_WORKER_FRAGMENTATION_TARGET",
        target,
        "TRANSCODE_WORKER_FRAGMENTATION_TARGET must be at least 1 microsecond");
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({"1500us, PT0.0015S", "250ms, PT0.25S", "2s, PT2S", "1m, PT1M", "1h, PT1H"})
  @DisplayName("Should read the fragmentation target in its unit when loading settings")
  void shouldReadTheFragmentationTargetInItsUnitWhenLoadingSettings(
      String target, Duration expected) {
    var environment = new HashMap<>(requiredEnvironment());
    environment.put("TRANSCODE_WORKER_FRAGMENTATION_TARGET", target);

    var settings = TranscodeWorkerSettings.fromEnvironment(environment);

    assertThat(settings.fragmentationTarget()).isEqualTo(expected);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"soon", "1000", "1.5s", "PT1S", "1 s", "99999999999999999999s"})
  @DisplayName("Should explain a fragmentation target that is not a duration when loading settings")
  void shouldExplainAFragmentationTargetThatIsNotADurationWhenLoadingSettings(String target) {
    assertInvalidSetting(
        "TRANSCODE_WORKER_FRAGMENTATION_TARGET",
        target,
        "TRANSCODE_WORKER_FRAGMENTATION_TARGET must be a duration such as 1s or 500ms");
  }

  @Test
  @DisplayName("Should bound every wait of a job attempt by default when loading settings")
  void shouldBoundEveryWaitOfAJobAttemptByDefaultWhenLoadingSettings() {
    var settings = TranscodeWorkerSettings.fromEnvironment(requiredEnvironment());

    assertThat(settings.encoderStallTimeout()).isEqualTo(Duration.ofSeconds(30));
    assertThat(settings.workerConfiguration().uploadDeadline()).isEqualTo(Duration.ofSeconds(60));
    assertThat(settings.workerConfiguration().audioStreamReadTimeout())
        .isEqualTo(Duration.ofSeconds(30));
  }

  @Test
  @DisplayName("Should use the configured bound of each wait when loading settings")
  void shouldUseTheConfiguredBoundOfEachWaitWhenLoadingSettings() {
    var environment = new HashMap<>(requiredEnvironment());
    environment.put("TRANSCODE_WORKER_ENCODER_STALL_TIMEOUT", "45s");
    environment.put("TRANSCODE_WORKER_UPLOAD_DEADLINE", "1500ms");
    environment.put("TRANSCODE_WORKER_AUDIO_STREAM_READ_TIMEOUT", "10s");

    var settings = TranscodeWorkerSettings.fromEnvironment(environment);

    assertThat(settings.encoderStallTimeout()).isEqualTo(Duration.ofSeconds(45));
    assertThat(settings.workerConfiguration().uploadDeadline()).isEqualTo(Duration.ofMillis(1500));
    assertThat(settings.workerConfiguration().audioStreamReadTimeout())
        .isEqualTo(Duration.ofSeconds(10));
  }

  @Test
  @DisplayName(
      "Should wait five minutes for the server to accept the session by default when loading"
          + " settings")
  void shouldWaitFiveMinutesForTheServerToAcceptTheSessionByDefaultWhenLoadingSettings() {
    var settings = TranscodeWorkerSettings.fromEnvironment(requiredEnvironment());

    assertThat(settings.workerConfiguration().sessionAcceptanceTimeout())
        .isEqualTo(Duration.ofMinutes(5));
  }

  @Test
  @DisplayName("Should use the configured session acceptance bound when loading settings")
  void shouldUseTheConfiguredSessionAcceptanceBoundWhenLoadingSettings() {
    var environment = new HashMap<>(requiredEnvironment());
    environment.put("TRANSCODE_WORKER_SESSION_ACCEPTANCE_TIMEOUT", "15m");

    var settings = TranscodeWorkerSettings.fromEnvironment(environment);

    assertThat(settings.workerConfiguration().sessionAcceptanceTimeout())
        .isEqualTo(Duration.ofMinutes(15));
  }

  @ParameterizedTest(name = "{0}={1}")
  @CsvSource({
    "TRANSCODE_WORKER_ENCODER_STALL_TIMEOUT, 0s",
    "TRANSCODE_WORKER_ENCODER_STALL_TIMEOUT, -1s",
    "TRANSCODE_WORKER_UPLOAD_DEADLINE, 0ms",
    "TRANSCODE_WORKER_AUDIO_STREAM_READ_TIMEOUT, 0s",
    "TRANSCODE_WORKER_UPLOAD_DEADLINE, -5m",
    "TRANSCODE_WORKER_UPLOAD_DEADLINE, 0ns",
    "TRANSCODE_WORKER_SESSION_ACCEPTANCE_TIMEOUT, 0s",
    "TRANSCODE_WORKER_SESSION_ACCEPTANCE_TIMEOUT, -1m"
  })
  @DisplayName("Should reject a wait bound that is not positive when loading settings")
  void shouldRejectAWaitBoundThatIsNotPositiveWhenLoadingSettings(String key, String bound) {
    assertInvalidSetting(key, bound, key + " must be positive");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "TRANSCODE_WORKER_ENCODER_STALL_TIMEOUT",
        "TRANSCODE_WORKER_UPLOAD_DEADLINE",
        "TRANSCODE_WORKER_SESSION_ACCEPTANCE_TIMEOUT"
      })
  @DisplayName("Should explain a wait bound that is not a duration when loading settings")
  void shouldExplainAWaitBoundThatIsNotADurationWhenLoadingSettings(String key) {
    assertInvalidSetting(key, "30", key + " must be a duration such as 1s or 500ms");
  }

  private void assertInvalidSetting(String key, String value, String expectedMessage) {
    var environment = new HashMap<>(requiredEnvironment());
    environment.put(key, value);

    assertThatThrownBy(() -> TranscodeWorkerSettings.fromEnvironment(environment))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(expectedMessage);
  }

  private Map<String, String> requiredEnvironment() {
    return Map.of(
        "TRANSCODE_WORKER_CONTROL_PLANE_HOST",
        "streamarr-server",
        "TRANSCODE_WORKER_ID",
        WORKER_ID.toString(),
        "TRANSCODE_WORKER_SOURCE_NAMESPACE_ID",
        SOURCE_NAMESPACE_ID.toString(),
        "TRANSCODE_WORKER_SOURCE_ROOT",
        "/media");
  }
}
