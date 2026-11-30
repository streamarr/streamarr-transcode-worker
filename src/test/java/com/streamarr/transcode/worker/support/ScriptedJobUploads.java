package com.streamarr.transcode.worker.support;

import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engine;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.startVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest.EventCase;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.fixtures.TopLevelBoxes;
import com.streamarr.transcode.worker.TranscodeWorker;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * Runs a variant job on a worker of its own whose scripted FFmpeg writes the given output, and
 * reads what the worker uploads.
 */
@RequiredArgsConstructor
public final class ScriptedJobUploads {

  private static final Duration EVENT_LIMIT = Duration.ofSeconds(10);

  @NonNull private final ScriptedWorkerRuntime runtime;
  @NonNull private final Path sourceRoot;

  /** Every segment that the worker uploads for the job, in order, once the attempt completes. */
  public byte[] uploadsOf(VariantJob job, byte[] ffmpegOutput) throws Exception {
    var launcher =
        new ScriptedProcessLauncher(_ -> ScriptedProcess.builder().output(ffmpegOutput).build());

    try (var worker = worker(launcher)) {
      worker.start("localhost", 1);
      var connection = runtime.connection();
      startVariant(connection, job);

      awaitEvents(connection, EventCase.JOB_ATTEMPT_STARTED, EventCase.JOB_ATTEMPT_COMPLETED);
      assertThat(launcher.hasLaunched(fromProto(job.getJobAttemptId()))).isTrue();
      var uploaded = new ByteArrayOutputStream();
      connection.uploads().forEach(upload -> uploaded.writeBytes(upload.content()));
      return uploaded.toByteArray();
    }
  }

  /** The initialization segment that the worker uploads for the job. */
  public byte[] initializationSegmentOf(VariantJob job, byte[] ffmpegOutput) throws Exception {
    var uploads = uploadsOf(job, ffmpegOutput);
    var moov =
        TopLevelBoxes.of(uploads).stream()
            .filter(box -> box.type().equals("moov"))
            .findFirst()
            .orElseThrow();
    return Arrays.copyOf(uploads, moov.end());
  }

  /** A worker on the runtime whose engine launches FFmpeg through the launcher. */
  public TranscodeWorker worker(ScriptedProcessLauncher launcher) {
    return workerBuilder(sourceRoot).runtime(runtime).engine(engine(launcher)).build();
  }

  /**
   * Waits until the connection's events, other than registration and probe capacity changes, are
   * exactly the expected ones.
   */
  public static void awaitEvents(
      ScriptedWorkerRuntime.Connection connection, EventCase... expected) {
    await()
        .atMost(EVENT_LIMIT)
        .untilAsserted(
            () ->
                assertThat(
                        connection.events().stream()
                            .map(EstablishWorkerSessionRequest::getEventCase)
                            .filter(
                                eventCase ->
                                    eventCase != EventCase.REGISTRATION
                                        && eventCase != EventCase.PROBE_CAPACITY_CHANGED))
                    .containsExactly(expected));
  }

  /** Where the four-character code first appears in the bytes, or -1. */
  public static int indexOf(byte[] bytes, String fourcc) {
    var pattern = fourcc.getBytes(StandardCharsets.US_ASCII);
    for (var start = 0; start <= bytes.length - pattern.length; start++) {
      if (Arrays.equals(bytes, start, start + pattern.length, pattern, 0, pattern.length)) {
        return start;
      }
    }

    return -1;
  }
}
