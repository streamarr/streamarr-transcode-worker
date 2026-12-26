package com.streamarr.transcode.worker;

import io.grpc.ManagedChannel;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;

public interface WorkerRuntime {

  /**
   * The addresses that the server's host name resolves to now: one for each server instance.
   *
   * @throws UnknownHostException when the name resolves to no address
   */
  List<InetSocketAddress> lookUp(String host, int port) throws UnknownHostException;

  /**
   * The timer that looks the server's host name up again and ends each worker session that the
   * server does not accept in time.
   */
  ScheduledExecutorService newLookupTimer();

  /**
   * The timer that ends the wait of each start for the room that a left variant makes. Nothing else
   * runs on it, so no other task delays a refusal.
   */
  ScheduledExecutorService newRoomTimer();

  ManagedChannel openChannel(TranscodeWorkerConfiguration configuration, InetSocketAddress address);

  ExecutorService newProbeScope();

  /** The executor whose threads send one worker session's probe reports. */
  ExecutorService newProbeReportScope();

  /** The executor whose threads run one worker session's subtitle extraction attempts. */
  ExecutorService newSubtitleExtractionScope();
}
