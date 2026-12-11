package ing.aether.hemera.engine;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What an engine process (and its children) holds, as the kernel counts it: GPU memory from the
 * DRM file descriptors' fdinfo (drm-total-gtt and drm-total-vram; on a machine whose GPU shares
 * system RAM, that is RAM too), and the RAM it has written to itself (RssAnon). A model file read
 * through mmap is not counted: the kernel can drop those pages whenever it needs the room.
 */
public final class ProcessMemory
{
  public record Usage(long gpuBytes, long ramBytes)
  {
    public long total()
    {
      return gpuBytes + ramBytes;
    }
  }

  private ProcessMemory()
  {
  }

  public static Usage of(Process process)
  {
    long gpu = 0, ram = 0;
    List<ProcessHandle> all = new java.util.ArrayList<>();
    all.add(process.toHandle());
    process.descendants().forEach(all::add);
    for (ProcessHandle h : all)
    {
      gpu += gpu(h.pid());
      ram += rssAnon(h.pid());
    }
    return new Usage(gpu, ram);
  }

  /** The sum over the process's DRM clients; several descriptors can share one client, counted once. */
  private static long gpu(long pid)
  {
    Map<String, Long> clients = new HashMap<>();
    try (DirectoryStream<Path> fds = Files.newDirectoryStream(Path.of("/proc/" + pid + "/fdinfo")))
    {
      for (Path fd : fds)
      {
        String client = null, pdev = "";
        long bytes = 0;
        List<String> lines;
        try
        {
          lines = Files.readAllLines(fd);
        }
        catch (IOException | RuntimeException e)
        {
          continue; // the descriptor closed while we looked
        }
        for (String line : lines)
          if (line.startsWith("drm-client-id:"))
            client = line.substring(line.indexOf(':') + 1).trim();
          else if (line.startsWith("drm-pdev:"))
            pdev = line.substring(line.indexOf(':') + 1).trim();
          else if (line.startsWith("drm-total-gtt:") || line.startsWith("drm-total-vram:"))
            bytes += size(line.substring(line.indexOf(':') + 1).trim());
        if (client != null)
          clients.merge(pdev + "/" + client, bytes, Math::max);
      }
    }
    catch (IOException | RuntimeException e)
    {
      return 0;
    }
    return clients.values().stream().mapToLong(Long::longValue).sum();
  }

  private static long rssAnon(long pid)
  {
    try
    {
      for (String line : Files.readAllLines(Path.of("/proc/" + pid + "/status")))
        if (line.startsWith("RssAnon:"))
          return size(line.substring(line.indexOf(':') + 1).trim());
    }
    catch (IOException | RuntimeException ignored)
    {
    }
    return 0;
  }

  /** "20066446 KiB" -> bytes. */
  private static long size(String v)
  {
    String[] parts = v.split("\\s+");
    long n = Long.parseLong(parts[0]);
    String unit = parts.length > 1 ? parts[1] : "";
    return switch (unit)
    {
      case "KiB", "kB" -> n << 10;
      case "MiB" -> n << 20;
      case "GiB" -> n << 30;
      default -> n;
    };
  }
}
