package com.streamarr.transcode.worker.support;

import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.probe.FfprobeExecutor;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.ObjectMapper;

/**
 * An ffprobe that prints nothing and survives a kill, as one blocked on an unresponsive mount does,
 * until the test closes it.
 */
public final class SilentFfprobe implements AutoCloseable {

  private final CompletableFuture<Void> launched = new CompletableFuture<>();
  private final CompletableFuture<Void> killed = new CompletableFuture<>();
  private final AtomicInteger launches = new AtomicInteger();
  private final List<ScriptedProcess> processes = new CopyOnWriteArrayList<>();

  public FfprobeExecutor executor() {
    return new FfprobeExecutor(new ObjectMapper(), _ -> launch());
  }

  /** Starts one silent process, for an executor that answers some commands and not others. */
  public Process launch() {
    var process =
        ScriptedProcess.builder()
            .output(new byte[0])
            .pauseAfter(0)
            .exitTiming(ScriptedProcess.ExitTiming.WHEN_TEST_EXITS)
            .lingersAfterKill(true)
            .build();
    processes.add(process);
    launches.incrementAndGet();
    launched.complete(null);
    return new KillSignalling(process, killed);
  }

  public int launches() {
    return launches.get();
  }

  public void awaitLaunched() throws Exception {
    launched.get(5, TimeUnit.SECONDS);
  }

  public void awaitKilled() throws Exception {
    killed.get(5, TimeUnit.SECONDS);
  }

  @Override
  public void close() {
    processes.forEach(ScriptedProcess::exit);
  }

  /** A process that completes {@code killed} when the worker kills it. */
  private static final class KillSignalling extends Process {

    private final ScriptedProcess process;
    private final CompletableFuture<Void> killed;

    private KillSignalling(ScriptedProcess process, CompletableFuture<Void> killed) {
      this.process = process;
      this.killed = killed;
    }

    @Override
    public Process destroyForcibly() {
      process.destroyForcibly();
      killed.complete(null);
      return this;
    }

    @Override
    public void destroy() {
      process.destroy();
    }

    @Override
    public OutputStream getOutputStream() {
      return process.getOutputStream();
    }

    @Override
    public InputStream getInputStream() {
      return process.getInputStream();
    }

    @Override
    public InputStream getErrorStream() {
      return process.getErrorStream();
    }

    @Override
    public int waitFor() throws InterruptedException {
      return process.waitFor();
    }

    @Override
    public CompletableFuture<Process> onExit() {
      return process.onExit().thenApply(_ -> this);
    }

    @Override
    public boolean isAlive() {
      return process.isAlive();
    }

    @Override
    public int exitValue() {
      return process.exitValue();
    }
  }
}
