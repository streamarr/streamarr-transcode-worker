package com.streamarr.transcode.worker;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * The seek yields and hold-backs that a worker ignored as a whole, by reason. A command that sets
 * no action or fails a check of its action changes no pause or hold: those that it found stay, and
 * their hold limits and release times bound them.
 */
final class IgnoredCommands {

  /** A command that the worker can ignore, named by the command tag of its meter. */
  @RequiredArgsConstructor
  private enum Command {
    YIELD_TO_SEEK("yield_to_seek"),
    HOLD_BACK("hold_back");

    private final String tag;
  }

  /** Why the worker ignored a command, named by the command and reason tags of its meter. */
  @RequiredArgsConstructor
  enum Reason {
    YIELD_WITHOUT_ACTION(Command.YIELD_TO_SEEK, "no_action"),
    PAUSE_WITHOUT_JOB_ATTEMPTS(Command.YIELD_TO_SEEK, "no_job_attempts"),
    PAUSE_WITHOUT_POSITIVE_HOLD_LIMIT(Command.YIELD_TO_SEEK, "hold_limit_not_positive"),
    PAUSE_WITH_TOO_LONG_HOLD_LIMIT(Command.YIELD_TO_SEEK, "hold_limit_too_long"),
    YIELD_FOR_DESCRIBED_JOB_ATTEMPTS(Command.YIELD_TO_SEEK, "job_attempts_described"),
    HOLD_BACK_WITHOUT_ACTION(Command.HOLD_BACK, "no_action"),
    HOLD_WITHOUT_JOB_ATTEMPTS(Command.HOLD_BACK, "no_job_attempts"),
    HOLD_WITHOUT_POSITIVE_RELEASE_TIME(Command.HOLD_BACK, "release_time_not_positive"),
    HOLD_WITH_TOO_LONG_RELEASE_TIME(Command.HOLD_BACK, "release_time_too_long"),
    HOLD_BACK_FOR_DESCRIBED_JOB_ATTEMPTS(Command.HOLD_BACK, "job_attempts_described");

    private final Command command;
    private final String tag;
  }

  private final Map<Reason, AtomicLong> counts = new EnumMap<>(Reason.class);

  IgnoredCommands() {
    for (var reason : Reason.values()) {
      counts.put(reason, new AtomicLong());
    }
  }

  void ignored(@NonNull Reason reason) {
    counts.get(reason).incrementAndGet();
  }

  /** Registers one counter per reason, so that each series exists before its first command. */
  void bindTo(@NonNull MeterRegistry registry) {
    counts.forEach((reason, count) ->
        FunctionCounter.builder("streamarr.worker.ignored_commands", count, AtomicLong::get)
            .description("Seek yields and hold-backs that the worker ignored as a whole")
            .tags("command", reason.command.tag, "reason", reason.tag)
            .register(registry));
  }
}
