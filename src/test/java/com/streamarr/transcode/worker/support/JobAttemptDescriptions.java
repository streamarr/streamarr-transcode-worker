package com.streamarr.transcode.worker.support;

import build.buf.gen.streamarr.transcode.v1.DescribeJobAttemptCommand;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import build.buf.gen.streamarr.transcode.v1.JobAttemptDescription;
import build.buf.gen.streamarr.transcode.v1.JobAttemptPurpose;
import build.buf.gen.streamarr.transcode.v1.StartVariantCommand;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import build.buf.gen.streamarr.transcode.v1.WorkerSessionAccepted;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime.Connection;
import java.time.Duration;

/**
 * What a server instance tells the worker about its job attempts, and the commands that carry it. A
 * description has the first revision until a test sets a higher one.
 */
public final class JobAttemptDescriptions {

  private JobAttemptDescriptions() {}

  /** The acceptance of a server instance that describes its job attempts. */
  public static WorkerSessionAccepted.Builder describingAcceptance() {
    return WorkerSessionAccepted.newBuilder().setDescribesJobAttempts(true);
  }

  /** A variant that its viewer needs and that runs, whose viewer has no known position. */
  public static JobAttemptDescription.Builder neededVariant() {
    return JobAttemptDescription.newBuilder()
        .setRevision(1)
        .setPurpose(JobAttemptPurpose.JOB_ATTEMPT_PURPOSE_NEEDED_VARIANT)
        .setRequestedVariantRuns(true);
  }

  /** A needed variant for whose first media segment a seek waits. */
  public static JobAttemptDescription.Builder seekingTo(Duration position) {
    return pausedAt(position).setSeekWaitsForFirstMediaSegment(true);
  }

  /** A needed variant whose viewer plays on from this position. */
  public static JobAttemptDescription.Builder playingFrom(Duration position) {
    return neededVariant().setAdvancingMediaTime(mediaTime(position));
  }

  /** A needed variant whose viewer stays at this position. */
  public static JobAttemptDescription.Builder pausedAt(Duration position) {
    return neededVariant().setStandingMediaTime(mediaTime(position));
  }

  /** A variant that its player leaves while the variant that it asks for runs. */
  public static JobAttemptDescription.Builder leftVariant() {
    return neededVariant().setPurpose(JobAttemptPurpose.JOB_ATTEMPT_PURPOSE_LEFT_VARIANT);
  }

  // The contract's Duration shares its simple name with java.time.Duration.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.google.protobuf.Duration mediaTime(Duration position) {
    return com.google.protobuf.Duration.newBuilder()
        .setSeconds(position.getSeconds())
        .setNanos(position.getNano())
        .build();
  }

  /** Starts the job on the worker of this connection with its first description. */
  public static void startDescribed(
      Connection connection, VariantJob job, JobAttemptDescription.Builder description) {
    start(connection, StartVariantCommand.newBuilder().setJob(job).setDescription(description));
  }

  /** Starts a needed variant that may stop a left variant when the worker is full. */
  public static void startThatMayStopALeftVariant(Connection connection, VariantJob job) {
    start(
        connection,
        StartVariantCommand.newBuilder()
            .setJob(job)
            .setDescription(neededVariant())
            .setMayStopLeftVariant(true));
  }

  /** Delivers the start command to the worker of this connection. */
  public static void start(Connection connection, StartVariantCommand.Builder command) {
    connection.deliver(startCommand(connection, command));
  }

  /** The start command as the server addresses it to the worker of this connection. */
  public static EstablishWorkerSessionResponse startCommand(
      Connection connection, StartVariantCommand.Builder command) {
    return EstablishWorkerSessionResponse.newBuilder()
        .setStartVariant(command.setTarget(connection.registration().getWorker()))
        .build();
  }

  /** Describes the running job attempt to the worker of this connection. */
  public static void describe(
      Connection connection, VariantJob job, JobAttemptDescription.Builder description) {
    connection.deliver(
        EstablishWorkerSessionResponse.newBuilder()
            .setDescribeJobAttempt(
                DescribeJobAttemptCommand.newBuilder()
                    .setTarget(connection.registration().getWorker())
                    .setJobAttemptId(job.getJobAttemptId())
                    .setDescription(description))
            .build());
  }
}
