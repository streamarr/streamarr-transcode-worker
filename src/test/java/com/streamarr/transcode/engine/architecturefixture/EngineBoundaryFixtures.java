package com.streamarr.transcode.engine.architecturefixture;

import build.buf.gen.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.engine.TranscodeRequest;
import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.protocol.ProtoUuid;
import com.streamarr.transcode.worker.WorkerRuntime;
import io.grpc.Channel;
import org.springframework.context.ApplicationContext;

public final class EngineBoundaryFixtures {

  private EngineBoundaryFixtures() {}

  public record Forbidden(
      WorkerRuntime session,
      FfprobeExecutor probe,
      ProtoUuid protocol,
      ApplicationContext spring,
      Channel channel,
      ProbeAttemptReport report) {}

  public record Allowed(TranscodeRequest request) {}
}
