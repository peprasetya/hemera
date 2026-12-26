package ing.aether.hemera.api;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;

import ing.aether.hemera.Log;
import ing.aether.hemera.http.HangUp;
import ing.aether.hemera.http.HttpError;
import ing.aether.hemera.json.Json;

/** HTTP client helpers for talking to local engine instances and remote providers. */
public final class Upstream
{
  private static final HttpClient HC = HttpClient.newBuilder()
      // a redirect would carry a provider's key to whichever host it names
      .followRedirects(HttpClient.Redirect.NEVER)
      .connectTimeout(Duration.ofSeconds(30))
      .build();

  private static HttpRequest.Builder request(String url, Map<String, Object> body, Map<String, String> headers)
  {
    body = withEngineModel(url, body);
    HttpRequest.Builder b = HttpRequest.newBuilder()
        .uri(URI.create(url))
        .header("Content-Type", "application/json")
        .timeout(Duration.ofHours(1))
        .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8));
    if (headers != null)
      headers.forEach(b::header);
    return b;
  }

  /**
   * A request to a local engine that knows its model by its own id (Magnitude) gets that id as
   * "model"; llama-server and the rest ignore the field, so they are left alone.
   */
  private static Map<String, Object> withEngineModel(String url, Map<String, Object> body)
  {
    if (body == null || !url.startsWith("http://127.0.0.1:"))
      return body;
    try
    {
      String rest = url.substring("http://127.0.0.1:".length());
      int end = rest.indexOf('/');
      String id = ing.aether.hemera.engine.Instance.upstreamModelAt(
          Integer.parseInt(end < 0 ? rest : rest.substring(0, end)));
      if (id == null)
        return body;
      Map<String, Object> copy = new java.util.LinkedHashMap<>(body);
      copy.put("model", id);
      return copy;
    }
    catch (NumberFormatException e)
    {
      return body;
    }
  }

  /** POST whose answer is read as it comes; the caller watches both ends (see Streams.serve). */
  static CompletableFuture<HttpResponse<InputStream>> openStream(String url, Map<String, Object> body,
      Map<String, String> headers)
  {
    if (Log.traceOn())
      Log.trace("upstream", "POST " + url + " " + abbrev(Json.write(body)));
    return HC.sendAsync(request(url, body, headers).build(), HttpResponse.BodyHandlers.ofInputStream());
  }

  /** POST returning the raw body stream. Throws HttpError on non-2xx. */
  public static InputStream postStream(String url, Map<String, Object> body, Map<String, String> headers)
      throws IOException, InterruptedException
  {
    HttpResponse<InputStream> resp = HC.send(request(url, body, headers).build(),
        HttpResponse.BodyHandlers.ofInputStream());
    if (resp.statusCode() / 100 != 2)
      throw refusal(url, resp, new String(resp.body().readAllBytes(), StandardCharsets.UTF_8));
    return resp.body();
  }

  /** What a non-2xx answer means for hemera's own client; null when the answer is fine. */
  static HttpError refusal(String url, HttpResponse<?> resp, String body)
  {
    int status = resp.statusCode();
    if (status / 100 == 2)
      return null;
    if (status / 100 == 3)
      return new HttpError(502, "upstream " + url + " redirects to "
          + resp.headers().firstValue("Location").orElse("another address") + " — use that as the baseUrl");
    return new HttpError(status >= 500 ? 502 : status, "upstream " + url + " returned " + status + ": " + abbrev(body));
  }

  /** {@link #postJson(String, Map, Map)}, given up (which stops the engine) when the client hangs up. */
  public static Map<String, Object> postJson(String url, Map<String, Object> body, Map<String, String> headers,
      HangUp client) throws IOException, InterruptedException
  {
    if (Log.traceOn())
      Log.trace("upstream", "POST " + url + " " + abbrev(Json.write(body)));
    CompletableFuture<HttpResponse<String>> pending =
        HC.sendAsync(request(url, body, headers).build(), HttpResponse.BodyHandlers.ofString());
    HttpResponse<String> resp = await(pending, client, Long.MAX_VALUE);
    HttpError refused = refusal(url, resp, resp.body());
    if (refused != null)
      throw refused;
    if (Log.traceOn())
      Log.trace("upstream", "response: " + abbrev(resp.body()));
    return Json.parseObj(resp.body());
  }

  /** The answer, or null when it takes longer than {@code ms}; a client that hangs up ends the request. */
  static <T> T await(CompletableFuture<T> pending, HangUp client, long ms) throws IOException, InterruptedException
  {
    long since = System.currentTimeMillis();
    while (true)
      try
      {
        return pending.get(Math.min(500, ms), TimeUnit.MILLISECONDS);
      }
      catch (TimeoutException e)
      {
        if (client.gone())
        {
          pending.cancel(true);
          throw new HttpError(499, "the client hung up");
        }
        if (System.currentTimeMillis() - since >= ms)
          return null;
      }
      catch (ExecutionException e)
      {
        if (e.getCause() instanceof IOException io)
          throw io;
        throw new IOException(e.getCause());
      }
      catch (InterruptedException e)
      {
        pending.cancel(true);
        throw e;
      }
  }

  /** POST returning parsed JSON. Throws HttpError on non-2xx. */
  public static Map<String, Object> postJson(String url, Map<String, Object> body, Map<String, String> headers)
      throws IOException, InterruptedException
  {
    if (Log.traceOn())
      Log.trace("upstream", "POST " + url + " " + abbrev(Json.write(body)));
    HttpResponse<String> resp = HC.send(request(url, body, headers).build(), HttpResponse.BodyHandlers.ofString());
    HttpError refused = refusal(url, resp, resp.body());
    if (refused != null)
      throw refused;
    if (Log.traceOn())
      Log.trace("upstream", "response: " + abbrev(resp.body()));
    return Json.parseObj(resp.body());
  }

  /** GET returning parsed JSON. Throws HttpError on non-2xx. */
  public static Map<String, Object> getJson(String url) throws IOException, InterruptedException
  {
    HttpRequest req = HttpRequest.newBuilder().uri(URI.create(url)).timeout(Duration.ofMinutes(2)).GET().build();
    HttpResponse<String> resp = HC.send(req, HttpResponse.BodyHandlers.ofString());
    HttpError refused = refusal(url, resp, resp.body());
    if (refused != null)
      throw refused;
    return Json.parseObj(resp.body());
  }

  /** POST a pre-encoded body (e.g. multipart) and parse the JSON reply. Throws HttpError on non-2xx. */
  public static Map<String, Object> postBytes(String url, byte[] body, String contentType)
      throws IOException, InterruptedException
  {
    if (Log.traceOn())
      Log.trace("upstream", "POST " + url + " (" + body.length + " bytes, " + contentType + ")");
    HttpRequest req = HttpRequest.newBuilder()
        .uri(URI.create(url))
        .header("Content-Type", contentType)
        .timeout(Duration.ofHours(1))
        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
        .build();
    HttpResponse<String> resp = HC.send(req, HttpResponse.BodyHandlers.ofString());
    HttpError refused = refusal(url, resp, resp.body());
    if (refused != null)
      throw refused;
    return Json.parseObj(resp.body());
  }

  /** A reply passed on as it came: its bytes and what they are. */
  public record Raw(String contentType, byte[] body)
  {
  }

  /**
   * POST a pre-encoded body and keep the reply as it is, for answers that need not be JSON
   * (SRT, VTT and plain-text transcripts). Throws HttpError on non-2xx.
   */
  public static Raw postBytesRaw(String url, byte[] body, String contentType)
      throws IOException, InterruptedException
  {
    if (Log.traceOn())
      Log.trace("upstream", "POST " + url + " (" + body.length + " bytes, " + contentType + ")");
    HttpRequest req = HttpRequest.newBuilder()
        .uri(URI.create(url))
        .header("Content-Type", contentType)
        .timeout(Duration.ofHours(1))
        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
        .build();
    HttpResponse<byte[]> resp = HC.send(req, HttpResponse.BodyHandlers.ofByteArray());
    HttpError refused = refusal(url, resp, new String(resp.body(), StandardCharsets.UTF_8));
    if (refused != null)
      throw refused;
    return new Raw(resp.headers().firstValue("Content-Type").orElse("application/octet-stream"), resp.body());
  }

  /** POST JSON and keep the reply as it is (audio, for instance). Throws HttpError on non-2xx. */
  public static Raw postJsonRaw(String url, Map<String, Object> body) throws IOException, InterruptedException
  {
    if (Log.traceOn())
      Log.trace("upstream", "POST " + url + " " + abbrev(Json.write(body)));
    HttpResponse<byte[]> resp = HC.send(request(url, body, null).build(), HttpResponse.BodyHandlers.ofByteArray());
    HttpError refused = refusal(url, resp, new String(resp.body(), StandardCharsets.UTF_8));
    if (refused != null)
      throw refused;
    return new Raw(resp.headers().firstValue("Content-Type").orElse("application/octet-stream"), resp.body());
  }

  /**
   * Read a server-sent-event stream and invoke consumer(eventName, data) per data line.
   * eventName is the most recent "event:" line (null for plain OpenAI-style streams).
   */
  public static void forEachSse(InputStream is, BiConsumer<String, String> consumer) throws IOException
  {
    try (BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8)))
    {
      String event = null;
      String line;
      while ((line = r.readLine()) != null)
      {
        if (line.startsWith("event:"))
        {
          event = line.substring(6).trim();
        }
        else if (line.startsWith("data:"))
        {
          String data = line.substring(5).trim();
          if (Log.traceOn())
            Log.trace("upstream", "sse in: " + (event != null ? event + " " : "") + abbrev(data));
          consumer.accept(event, data);
        }
        else if (line.isEmpty())
        {
          event = null;
        }
      }
    }
  }

  private static String abbrev(String s)
  {
    return ing.aether.hemera.http.Router.abbreviate(s, 4000);
  }
}
