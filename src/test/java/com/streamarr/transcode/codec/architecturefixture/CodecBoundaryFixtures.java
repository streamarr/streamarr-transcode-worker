package com.streamarr.transcode.codec.architecturefixture;

import build.buf.gen.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.engine.TranscodeRequest;
import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.protocol.ProtoUuid;
import com.streamarr.transcode.worker.WorkerRuntime;
import java.util.List;

public final class CodecBoundaryFixtures {

  private CodecBoundaryFixtures() {}

  public record Forbidden(
      TranscodeRequest engine,
      FfprobeExecutor probe,
      WorkerRuntime session,
      ProtoUuid protocol,
      ProbeAttemptReport report) {}

  public record Allowed(String sampleEntry, List<Integer> constraints) {}
}
