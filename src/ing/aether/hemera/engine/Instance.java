package ing.aether.hemera.engine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** One running engine process serving one configured model. */
public final class Instance
{
  public final String name;
  public final Process process;
  public final int port;
  public final long startedAt;
  public final String engineDesc; // e.g. "llama.cpp b10254 ubuntu-rocm-7.2-x64"

  public volatile long lastUsed;
  public volatile long keepAliveSec;

  /** The model name the engine knows this model by, when it is not hemera's (Magnitude's ids); null otherwise. */
  public volatile String upstreamModel;

  /** Bytes the engine itself says it holds for the model, for engines that can tell (Magnitude); null otherwise. */
  public volatile java.util.function.LongSupplier engineMemory;

  /**
   * Whether the engine still serves the model, for engines that can drop it while their process
   * runs on (Magnitude); null otherwise. Asked by the reaper, which then sets {@link #dropped}.
   */
  public volatile java.util.function.BooleanSupplier engineServes;

  /** The engine dropped the model although its process still runs: the instance is dead. */
  public volatile boolean dropped;

  /** Stopped by hand while it was still loading: the load is abandoned, not failed. */
  public volatile boolean cancelled;

  /** Asked to unload while it was answering: it goes once it is idle. */
  public volatile boolean unloadWhenIdle;

  private final ArrayDeque<String> recentOutput = new ArrayDeque<>();

  /** Engines whose model hemera must name their way, by port, for requests sent there. */
  private static final java.util.Map<Integer, Instance> BY_PORT = new java.util.concurrent.ConcurrentHashMap<>();

  static void servedAt(int port, Instance instance)
  {
    BY_PORT.put(port, instance);
  }

  /** The model name the engine on this local port wants in a request's "model", or null to leave it. */
  public static String upstreamModelAt(int port)
  {
    Instance i = BY_PORT.get(port);
    if (i == null)
      return null;
    if (!i.alive())
    {
      BY_PORT.remove(port, i);
      return null;
    }
    return i.upstreamModel;
  }

  public Instance(String name, Process process, int port, String engineDesc, long keepAliveSec)
  {
    this.name = name;
    this.process = process;
    this.port = port;
    this.engineDesc = engineDesc;
    this.keepAliveSec = keepAliveSec;
    this.startedAt = System.currentTimeMillis();
    this.lastUsed = startedAt;
  }

  public boolean alive()
  {
    return process.isAlive() && !dropped;
  }

  public void touch()
  {
    lastUsed = System.currentTimeMillis();
  }

  /**
   * Requests currently being served. The keep-alive clock only restarts when a request finishes,
   * so without this an image that takes longer to draw than the model's keep-alive has its engine
   * unloaded under it half way through.
   */
  private final java.util.concurrent.atomic.AtomicInteger busy = new java.util.concurrent.atomic.AtomicInteger();

  public void beginRequest()
  {
    busy.incrementAndGet();
    touch();
  }

  public void endRequest()
  {
    busy.decrementAndGet();
    touch();
  }

  /** A request being served: closing it ends the request. */
  public interface Serving extends AutoCloseable
  {
    @Override
    void close();
  }

  /** {@link #beginRequest()} now and {@link #endRequest()} on close, for try-with-resources. */
  public Serving serving()
  {
    beginRequest();
    return this::endRequest;
  }

  public boolean busy()
  {
    return busy.get() > 0;
  }

  public void addOutput(String line)
  {
    synchronized (recentOutput)
    {
      recentOutput.addLast(line);
      while (recentOutput.size() > 80)
        recentOutput.removeFirst();
    }
  }

  public List<String> recentOutput()
  {
    synchronized (recentOutput)
    {
      return new ArrayList<>(recentOutput);
    }
  }
}
