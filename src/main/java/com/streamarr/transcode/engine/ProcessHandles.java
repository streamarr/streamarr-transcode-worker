package com.streamarr.transcode.engine;

import java.util.Optional;

final class ProcessHandles {

  private ProcessHandles() {}

  // Process.toHandle throws for a class that does not support handles, such as a wrapper of the
  // JDK's process that does not pass the handle on.
  static Optional<ProcessHandle> handleOf(Process process) {
    try {
      return Optional.of(process.toHandle());
    } catch (UnsupportedOperationException _) {
      return Optional.empty();
    }
  }
}
