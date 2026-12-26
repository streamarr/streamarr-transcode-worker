package com.streamarr.transcode.worker;

import com.streamarr.transcode.engine.Producer;
import java.util.Optional;
import java.util.UUID;

/**
 * Whoever gives reasons to pause job attempts, such as a worker session. {@link JobAttemptPauses}
 * keeps each source's reasons apart by the source's identity.
 */
@FunctionalInterface
interface PauseSource {

  /**
   * The producer of the job attempt when it runs and this source may pause it. The implementation
   * takes no lock and never waits: {@link JobAttemptPauses} calls it under its own monitor.
   */
  Optional<Producer> runningProducer(UUID jobAttemptId);
}
