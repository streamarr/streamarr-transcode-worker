package com.streamarr.transcode.worker;

import static com.streamarr.transcode.engine.FfmpegRecordings.bytesOf;
import static com.streamarr.transcode.engine.FfmpegRecordings.recording;
import static com.streamarr.transcode.fixtures.RecordingEdits.withEachHevcRecordUnit;
import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.engine;
import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.copyJobBuilderFor;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.startVariant;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest.EventCase;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.engine.FfmpegRecordings.Recording;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import com.streamarr.transcode.fixtures.TopLevelBoxes;
import com.streamarr.transcode.worker.support.ScriptedWorkerRuntime;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs HEVC copy jobs through the worker, with a scripted FFmpeg that writes a recorded libx265
 * copy under {@code hvc1}, and reads the parameter sets of the record and samples it delivers.
 */
@Tag("UnitTest")
@DisplayName("Transcode Worker HEVC Parameter Set Tests")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class TranscodeWorkerHevcParameterSetTest {

  private static final Recording KEEPING_PACKET_BYTES =
      recording("18-copy-hevc-keeping-packet-bytes.fmp4");
  private static final Duration EVENT_LIMIT = Duration.ofSeconds(10);
  private static final int VPS = 32;
  private static final int PPS = 34;
  // The hvcC record's fields before its count of NAL unit arrays (ISO/IEC 14496-15 8.3.2.1.2).
  private static final int HVCC_FIELDS_BEFORE_ARRAYS = 22;

  @TempDir Path tempDir;

  private final ScriptedWorkerRuntime runtime = new ScriptedWorkerRuntime();

  @BeforeEach
  void setUp() throws Exception {
    Files.writeString(tempDir.resolve("movie.mkv"), "media");
  }

  // FFmpeg's raw HEVC reader keeps the first zero of a four-byte start code in the NAL unit before
  // it, and its mp4 muxer then writes that unit into the source's record and the copy's record.
  @Test
  @DisplayName(
      "Should deliver the record's VPS, SPS and PPS without trailing zero bytes when the record"
          + " that FFmpeg wrote ends them with zero bytes")
  void
      shouldDeliverTheRecordsParameterSetsWithoutTrailingZeroBytesWhenFfmpegsRecordEndsThemWithZeros()
          throws Exception {
    var recorded = bytesOf(KEEPING_PACKET_BYTES.file());
    var withTrailingZeros = withEachHevcRecordUnit(recorded, unit -> withZeroBytes(unit, 2));
    assertThat(recordParameterSetsOf(withTrailingZeros))
        .as("the parameter sets of the record that FFmpeg wrote")
        .hasSize(3)
        .allSatisfy(unit -> assertThat(unit).endsWith("0000"));

    var initializationSegment = initializationSegmentOf(copyJob().build(), withTrailingZeros);

    assertThat(recordParameterSetsOf(initializationSegment))
        .containsExactlyElementsOf(recordParameterSetsOf(recorded));
  }

  private static VariantJob.Builder copyJob() {
    var job = copyJobBuilderFor(KEEPING_PACKET_BYTES);
    job.getDecisionBuilder().getVideoBuilder().setCopyKeepsPacketBytes(true);
    return job;
  }

  private static byte[] withZeroBytes(byte[] unit, int zeros) {
    var type = (unit[0] >> 1) & 0x3F;
    if (type < VPS || type > PPS) {
      return unit;
    }

    return Arrays.copyOf(unit, unit.length + zeros);
  }

  // Runs the job over FFmpeg output and returns the initialization segment that the worker uploads.
  private byte[] initializationSegmentOf(VariantJob job, byte[] ffmpegOutput) throws Exception {
    var uploads = uploadsOf(job, ffmpegOutput);
    var moov =
        TopLevelBoxes.of(uploads).stream()
            .filter(box -> box.type().equals("moov"))
            .findFirst()
            .orElseThrow();
    return Arrays.copyOf(uploads, moov.end());
  }

  // Runs the job over FFmpeg output and returns every segment that the worker uploads, in order.
  private byte[] uploadsOf(VariantJob job, byte[] ffmpegOutput) throws Exception {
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

  private TranscodeWorker worker(ScriptedProcessLauncher launcher) {
    return workerBuilder(tempDir).runtime(runtime).engine(engine(launcher)).build();
  }

  private static void awaitEvents(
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

  // The VPS, SPS and PPS of the first hvcC record, in the order of its arrays, in upper-case hex.
  private static List<String> recordParameterSetsOf(byte[] output) {
    var hvcC = indexOf(output, "hvcC");
    assertThat(hvcC).as("the hvcC box").isNotNegative();
    var configuration = ByteBuffer.wrap(output).position(hvcC + 4 + HVCC_FIELDS_BEFORE_ARRAYS);
    var arrays = Byte.toUnsignedInt(configuration.get());
    var parameterSets = new ArrayList<String>();
    for (var array = 0; array < arrays; array++) {
      parameterSets.addAll(parameterSetsOfArray(configuration));
    }

    return parameterSets;
  }

  // The NAL units, in upper-case hex, of the array at the record's position when it holds VPS, SPS
  // or PPS; the position moves past the array.
  private static List<String> parameterSetsOfArray(ByteBuffer configuration) {
    var type = configuration.get() & 0x3F;
    var count = Short.toUnsignedInt(configuration.getShort());
    var units = new ArrayList<String>();
    for (var nalUnit = 0; nalUnit < count; nalUnit++) {
      var bytes = new byte[Short.toUnsignedInt(configuration.getShort())];
      configuration.get(bytes);
      units.add(HexFormat.of().withUpperCase().formatHex(bytes));
    }

    return type >= VPS && type <= PPS ? units : List.of();
  }

  // Where the four-character code first appears in the bytes, or -1.
  private static int indexOf(byte[] bytes, String fourcc) {
    var pattern = fourcc.getBytes(StandardCharsets.US_ASCII);
    for (var start = 0; start <= bytes.length - pattern.length; start++) {
      if (Arrays.equals(bytes, start, start + pattern.length, pattern, 0, pattern.length)) {
        return start;
      }
    }

    return -1;
  }
}
