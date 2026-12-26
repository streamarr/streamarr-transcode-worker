package com.streamarr.transcode.worker;

import com.streamarr.transcode.engine.FfmpegTranscodeEngine;
import java.nio.file.Path;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.Builder;

@Builder
record TranscodeWorkerSettings(
    String controlPlaneHost,
    int controlPlanePort,
    String ffmpegPath,
    String ffprobePath,
    Duration fragmentationTarget,
    Duration encoderStallTimeout,
    TranscodeWorkerConfiguration workerConfiguration) {

  private static final String PREFIX = "TRANSCODE_WORKER_";
  private static final String PROBE_CAPACITY = PREFIX + "PROBE_CAPACITY";
  private static final Duration DEFAULT_FRAGMENTATION_TARGET = Duration.ofMillis(250);
  private static final Pattern DURATION = Pattern.compile("(-?\\d+)(ns|us|ms|s|m|h)");
  private static final Map<String, ChronoUnit> DURATION_UNITS =
      Map.of(
          "ns", ChronoUnit.NANOS,
          "us", ChronoUnit.MICROS,
          "ms", ChronoUnit.MILLIS,
          "s", ChronoUnit.SECONDS,
          "m", ChronoUnit.MINUTES,
          "h", ChronoUnit.HOURS);

  static TranscodeWorkerSettings fromEnvironment(Map<String, String> environment) {
    return fromEnvironment(environment, Runtime.getRuntime().availableProcessors());
  }

  /** Reads the settings for a host whose JVM has {@code availableCores} cores available. */
  static TranscodeWorkerSettings fromEnvironment(
      Map<String, String> environment, int availableCores) {
    var sourceNamespaceId = uuid(environment, PREFIX + "SOURCE_NAMESPACE_ID");
    var workerConfiguration =
        TranscodeWorkerConfiguration.builder()
            .workerId(uuid(environment, PREFIX + "ID"))
            .bootId(UUID.randomUUID())
            .availableSlots(positiveInteger(environment, PREFIX + "SLOTS", 1))
            .backgroundProbeCapacity(backgroundProbeCapacity(environment, availableCores))
            .sourceNamespaces(Map.of(sourceNamespaceId, path(environment, PREFIX + "SOURCE_ROOT")))
            .uploadDeadline(
                positiveDuration(
                    environment,
                    PREFIX + "UPLOAD_DEADLINE",
                    TranscodeWorkerConfiguration.DEFAULT_UPLOAD_DEADLINE))
            .sessionAcceptanceTimeout(
                positiveDuration(
                    environment,
                    PREFIX + "SESSION_ACCEPTANCE_TIMEOUT",
                    TranscodeWorkerConfiguration.DEFAULT_SESSION_ACCEPTANCE_TIMEOUT))
            .audioStreamReadTimeout(
                positiveDuration(
                    environment,
                    PREFIX + "AUDIO_STREAM_READ_TIMEOUT",
                    TranscodeWorkerConfiguration.DEFAULT_AUDIO_STREAM_READ_TIMEOUT))
            .subtitleExtractionCapacity(
                positiveInteger(
                    environment,
                    PREFIX + "SUBTITLE_EXTRACTION_CAPACITY",
                    TranscodeWorkerConfiguration.DEFAULT_SUBTITLE_EXTRACTION_CAPACITY))
            .pauseSettings(pauseSettings(environment))
            .build();
    return TranscodeWorkerSettings.builder()
        .controlPlaneHost(optional(environment, PREFIX + "CONTROL_PLANE_HOST", "127.0.0.1"))
        .controlPlanePort(port(environment, PREFIX + "CONTROL_PLANE_PORT", 9090))
        .ffmpegPath(optional(environment, PREFIX + "FFMPEG_PATH", "ffmpeg"))
        .ffprobePath(optional(environment, PREFIX + "FFPROBE_PATH", "ffprobe"))
        .fragmentationTarget(fragmentationTarget(environment, PREFIX + "FRAGMENTATION_TARGET"))
        .encoderStallTimeout(
            positiveDuration(
                environment,
                PREFIX + "ENCODER_STALL_TIMEOUT",
                FfmpegTranscodeEngine.DEFAULT_ENCODER_STALL_TIMEOUT))
        .workerConfiguration(workerConfiguration)
        .build();
  }

  private static PauseSettings pauseSettings(Map<String, String> environment) {
    return PauseSettings.builder()
        .seekPriorityHoldLimit(
            positiveDuration(
                environment,
                PREFIX + "SEEK_PRIORITY_HOLD_LIMIT",
                PauseSettings.DEFAULT_SEEK_PRIORITY_HOLD_LIMIT))
        .seekPriorityPositionMargin(
            nonNegativeDuration(
                environment,
                PREFIX + "SEEK_PRIORITY_POSITION_MARGIN",
                PauseSettings.DEFAULT_SEEK_PRIORITY_POSITION_MARGIN))
        .holdBackHighWater(
            positiveDuration(
                environment,
                PREFIX + "HOLD_BACK_HIGH_WATER",
                PauseSettings.DEFAULT_HOLD_BACK_HIGH_WATER))
        .holdBackLowWater(
            positiveDuration(
                environment,
                PREFIX + "HOLD_BACK_LOW_WATER",
                PauseSettings.DEFAULT_HOLD_BACK_LOW_WATER))
        .build();
  }

  // The setting fixes the capacity; without it, the worker adapts the capacity up to its cores.
  private static BackgroundProbeCapacity backgroundProbeCapacity(
      Map<String, String> environment, int availableCores) {
    var configured = environment.get(PROBE_CAPACITY);
    if (configured == null || configured.isBlank()) {
      return new BackgroundProbeCapacity.Adaptive(Math.max(1, availableCores));
    }

    return new BackgroundProbeCapacity.Fixed(positiveInteger(environment, PROBE_CAPACITY, 1));
  }

  private static String required(Map<String, String> environment, String key) {
    var value = environment.get(key);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(key + " is required");
    }
    return value;
  }

  private static String optional(Map<String, String> environment, String key, String defaultValue) {
    var value = environment.get(key);
    return value == null || value.isBlank() ? defaultValue : value;
  }

  private static Path path(Map<String, String> environment, String key) {
    return Path.of(required(environment, key));
  }

  private static UUID uuid(Map<String, String> environment, String key) {
    var value = required(environment, key);
    try {
      return UUID.fromString(value);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(key + " must be a UUID", e);
    }
  }

  // FFmpeg reads the target in whole microseconds, and treats zero as no target.
  private static Duration fragmentationTarget(Map<String, String> environment, String key) {
    var target =
        duration(environment, key, DEFAULT_FRAGMENTATION_TARGET).truncatedTo(ChronoUnit.MICROS);
    if (!target.isPositive()) {
      throw new IllegalArgumentException(key + " must be at least 1 microsecond");
    }

    return target;
  }

  private static Duration positiveDuration(
      Map<String, String> environment, String key, Duration defaultValue) {
    var value = duration(environment, key, defaultValue);
    if (!value.isPositive()) {
      throw new IllegalArgumentException(key + " must be positive");
    }

    return value;
  }

  private static Duration nonNegativeDuration(
      Map<String, String> environment, String key, Duration defaultValue) {
    var value = duration(environment, key, defaultValue);
    if (value.isNegative()) {
      throw new IllegalArgumentException(key + " must not be negative");
    }

    return value;
  }

  private static Duration duration(
      Map<String, String> environment, String key, Duration defaultValue) {
    var configured = environment.get(key);
    if (configured == null || configured.isBlank()) {
      return defaultValue;
    }

    return parseDuration(key, configured);
  }

  // A whole number of one unit, from nanoseconds to hours, such as 1s or 500ms.
  private static Duration parseDuration(String key, String text) {
    var matcher = DURATION.matcher(text);
    if (!matcher.matches()) {
      throw invalidDuration(key);
    }

    try {
      return Duration.of(Long.parseLong(matcher.group(1)), DURATION_UNITS.get(matcher.group(2)));
    } catch (NumberFormatException | ArithmeticException _) {
      throw invalidDuration(key);
    }
  }

  private static IllegalArgumentException invalidDuration(String key) {
    return new IllegalArgumentException(key + " must be a duration such as 1s or 500ms");
  }

  private static int positiveInteger(
      Map<String, String> environment, String key, int defaultValue) {
    var value = integer(environment, key, defaultValue);
    if (value < 1) {
      throw new IllegalArgumentException(key + " must be positive");
    }
    return value;
  }

  private static int port(Map<String, String> environment, String key, int defaultValue) {
    var value = positiveInteger(environment, key, defaultValue);
    if (value > 65_535) {
      throw new IllegalArgumentException(key + " must not exceed 65535");
    }
    return value;
  }

  private static int integer(Map<String, String> environment, String key, int defaultValue) {
    try {
      return Integer.parseInt(optional(environment, key, String.valueOf(defaultValue)));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(key + " must be an integer", e);
    }
  }
}
