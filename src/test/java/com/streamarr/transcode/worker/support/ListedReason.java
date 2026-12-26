package com.streamarr.transcode.worker.support;

import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import build.buf.gen.streamarr.transcode.v1.HoldBackCommand;
import build.buf.gen.streamarr.transcode.v1.HoldBackJobAttempts;
import build.buf.gen.streamarr.transcode.v1.PauseJobAttempts;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.WorkerIdentity;
import build.buf.gen.streamarr.transcode.v1.YieldToSeekCommand;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime.Connection;
import java.time.Duration;
import java.util.List;

/**
 * Why the worker pauses a job attempt, and the command with which a server instance that does not
 * describe its job attempts says so.
 */
public enum ListedReason {
  SEEK_WAITS {
    @Override
    EstablishWorkerSessionResponse command(
        WorkerIdentity target, Duration limit, List<VariantJob> listed) {
      var pause = PauseJobAttempts.newBuilder();
      listed.stream().map(VariantJob::getJobAttemptId).forEach(pause::addJobAttemptIds);
      pause.getHoldLimitBuilder().setSeconds(limit.toSeconds()).setNanos(limit.getNano());
      return EstablishWorkerSessionResponse.newBuilder()
          .setYieldToSeek(YieldToSeekCommand.newBuilder().setTarget(target).setPause(pause))
          .build();
    }
  },
  FAR_AHEAD {
    @Override
    EstablishWorkerSessionResponse command(
        WorkerIdentity target, Duration limit, List<VariantJob> listed) {
      var hold = HoldBackJobAttempts.newBuilder();
      listed.forEach(job ->
          hold.addJobAttemptsBuilder()
              .setJobAttemptId(job.getJobAttemptId())
              .getReleaseAfterBuilder()
              .setSeconds(limit.toSeconds())
              .setNanos(limit.getNano()));
      return EstablishWorkerSessionResponse.newBuilder()
          .setHoldBack(HoldBackCommand.newBuilder().setTarget(target).setHold(hold))
          .build();
    }
  };

  abstract EstablishWorkerSessionResponse command(
      WorkerIdentity target, Duration limit, List<VariantJob> listed);

  /** Sends the server instance's list for this reason with these job attempts. */
  public void pause(Connection connection, Duration limit, VariantJob... listed) {
    connection.deliver(command(connection.registration().getWorker(), limit, List.of(listed)));
  }

  public ListedReason other() {
    return this == SEEK_WAITS ? FAR_AHEAD : SEEK_WAITS;
  }
}
