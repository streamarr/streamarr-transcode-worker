package com.streamarr.transcode.probe.architecturefixture;

import build.buf.gen.streamarr.transcode.v1.ProbeAttemptReport;
import build.buf.gen.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.engine.TranscodeRequest;
import com.streamarr.transcode.protocol.ProtoUuid;
import com.streamarr.transcode.protocol.WorkerIdentityMetadata;
import com.streamarr.transcode.worker.WorkerRuntime;
import io.grpc.Channel;
import java.util.UUID;
import org.springframework.context.ApplicationContext;

public final class ProbeBoundaryFixtures {

  private ProbeBoundaryFixtures() {}

  public record Forbidden(
      WorkerRuntime session,
      TranscodeRequest engine,
      WorkerIdentityMetadata protocol,
      ApplicationContext spring,
      Channel channel) {
    public UUID attemptId(Uuid value) {
      return ProtoUuid.fromProto(value);
    }
  }

  public record Allowed(ProbeAttemptReport report) {}
}
