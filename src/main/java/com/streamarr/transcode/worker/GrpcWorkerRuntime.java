package com.streamarr.transcode.worker;

import com.streamarr.transcode.protocol.WorkerIdentityMetadata;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

final class GrpcWorkerRuntime implements WorkerRuntime {

  private static final int KEEPALIVE_TIME_SECONDS = 30;
  private static final int KEEPALIVE_TIMEOUT_SECONDS = 10;

  // A name that resolves to IPv4 and IPv6 addresses names each server instance once in each family,
  // so only the family that the system lists first counts.
  @Override
  public List<InetSocketAddress> lookUp(String host, int port) throws UnknownHostException {
    var resolved = InetAddress.getAllByName(host);
    var family = resolved[0].getClass();
    return Arrays.stream(resolved)
        .filter(family::isInstance)
        .map(address -> new InetSocketAddress(address, port))
        .toList();
  }

  @Override
  public ScheduledExecutorService newLookupTimer() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofVirtual().name("server-lookups").factory());
  }

  @Override
  public ScheduledExecutorService newRoomTimer() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofVirtual().name("room-limits").factory());
  }

  @Override
  public ManagedChannel openChannel(
      TranscodeWorkerConfiguration configuration, InetSocketAddress address) {
    var headers = new Metadata();
    headers.put(WorkerIdentityMetadata.WORKER_ID, configuration.workerId().toString());
    // Client keepalive detects a half-open control-plane connection (server power loss, dropped
    // NAT mapping); without it an idle worker would wait on a dead session until TCP gives up.
    // The resolved address keeps the host name that it was looked up by, which names the channel's
    // authority.
    return NettyChannelBuilder.forAddress(address)
        .usePlaintext()
        .intercept(MetadataUtils.newAttachHeadersInterceptor(headers))
        .keepAliveTime(KEEPALIVE_TIME_SECONDS, TimeUnit.SECONDS)
        .keepAliveTimeout(KEEPALIVE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build();
  }

  @Override
  public ExecutorService newProbeScope() {
    return Executors.newVirtualThreadPerTaskExecutor();
  }

  @Override
  public ExecutorService newProbeReportScope() {
    return Executors.newVirtualThreadPerTaskExecutor();
  }

  @Override
  public ExecutorService newSubtitleExtractionScope() {
    return Executors.newVirtualThreadPerTaskExecutor();
  }
}
