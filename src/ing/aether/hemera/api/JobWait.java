package ing.aether.hemera.api;

import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import com.sun.net.httpserver.HttpExchange;
import ing.aether.hemera.http.HttpError;
import ing.aether.hemera.http.Router;

/**
 * A waiting read for a job's status: {@code GET .../{id}?wait=N} answers as soon as the job's status
 * or progress changes, when it has already finished, or after N seconds (at most {@link #MAX_SECONDS}),
 * whichever comes first. Without {@code wait} the job is described at once, as before. Requests run
 * on virtual threads, so a waiting client costs no more than a parked thread.
 */
final class JobWait
{
  static final int MAX_SECONDS = 60;
  private static final long STEP_MS = 200;

  private JobWait()
  {
  }

  /** The job object, after waiting for a change if the request asks to. */
  static Map<String, Object> describe(HttpExchange ex, Supplier<Map<String, Object>> describe)
      throws InterruptedException
  {
    long seconds = seconds(Router.query(ex, "wait"));
    Map<String, Object> first = describe.get();
    if (seconds == 0 || finished(first))
      return first;
    long deadline = System.nanoTime() + seconds * 1_000_000_000L;
    while (System.nanoTime() < deadline)
    {
      Thread.sleep(STEP_MS);
      Map<String, Object> now = describe.get();
      if (finished(now) || !Objects.equals(now.get("status"), first.get("status"))
          || !Objects.equals(now.get("progress"), first.get("progress")))
        return now;
    }
    return describe.get();
  }

  private static boolean finished(Map<String, Object> job)
  {
    Object s = job.get("status");
    return !"queued".equals(s) && !"in_progress".equals(s);
  }

  private static long seconds(String wait)
  {
    if (wait == null)
      return 0;
    try
    {
      double s = Double.parseDouble(wait.trim());
      if (s < 0 || Double.isNaN(s))
        throw new NumberFormatException();
      return Math.min(MAX_SECONDS, (long) Math.ceil(s));
    }
    catch (NumberFormatException e)
    {
      throw new HttpError(400, "'wait' must be a number of seconds (0–" + MAX_SECONDS + "), got '" + wait + "'");
    }
  }
}
