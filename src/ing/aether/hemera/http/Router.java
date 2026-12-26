package ing.aether.hemera.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import ing.aether.hemera.Log;
import ing.aether.hemera.json.Json;

/**
 * Tiny routing layer over the JDK's built-in HttpServer.
 * Every request runs on a virtual thread.
 */
public final class Router
{
  @FunctionalInterface
  public interface Handler
  {
    void handle(HttpExchange ex) throws Exception;
  }

  private record Route(String method, String path, boolean prefix, Handler handler)
  {
  }

  private final List<Route> routes = new ArrayList<>();
  private HttpServer server;

  public void add(String method, String path, Handler h)
  {
    routes.add(new Route(method, path, false, h));
  }

  public void addPrefix(String method, String path, Handler h)
  {
    routes.add(new Route(method, path, true, h));
  }

  public void start(int port) throws IOException
  {
    server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 256);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", this::dispatch);
    server.start();
  }

  public void stop()
  {
    if (server != null)
      server.stop(0);
  }

  private void dispatch(HttpExchange ex)
  {
    String method = ex.getRequestMethod();
    String path = ex.getRequestURI().getPath();
    Log.trace("http", method + " " + ex.getRequestURI());
    try
    {
      if ("OPTIONS".equals(method))
      {
        // The admin API is same-origin only (the /configure/ UI); granting it CORS would let any
        // web page a browser has open drive it cross-origin. Answer its preflight without the
        // Allow-* headers so a cross-origin browser PUT/DELETE is refused by the browser.
        if (!isAdmin(path))
        {
          cors(ex);
          ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, HEAD, OPTIONS");
          ex.getResponseHeaders().set("Access-Control-Allow-Headers", "*");
        }
        ex.sendResponseHeaders(204, -1);
        ex.close();
        return;
      }
      // A state-changing admin request that a browser marks as cross-site (or whose Origin does
      // not match the Host) is cross-site request forgery: refuse it. Non-browser clients (the
      // ollama/OpenAI/Anthropic SDKs, aether.ing server-side, curl) send neither header and pass.
      if (isAdmin(path) && isWrite(method) && isCrossSite(ex))
      {
        Log.warn("http", "refused cross-site " + method + " " + path + " (origin="
            + ex.getRequestHeaders().getFirst("Origin") + ", sec-fetch-site="
            + ex.getRequestHeaders().getFirst("Sec-Fetch-Site") + ")");
        sendJson(ex, 403, Json.map("error", "cross-site request to the admin API is refused"));
        return;
      }
      Route match = null;
      for (Route r : routes)
      {
        if (!r.method.equals(method) && !("HEAD".equals(method) && r.method.equals("GET")))
          continue;
        if (r.prefix ? path.startsWith(r.path) : path.equals(r.path))
        {
          match = r;
          break;
        }
      }
      if (match == null)
      {
        sendJson(ex, 404, Json.map("error", "not found: " + method + " " + path));
        return;
      }
      match.handler.handle(ex);
    }
    catch (HttpError e)
    {
      Log.debug("http", method + " " + path + " -> " + e.status + " " + e.getMessage());
      trySendError(ex, e.status, e.getMessage());
    }
    catch (Exception e)
    {
      Log.error("http", method + " " + path + " failed", e);
      trySendError(ex, 500, String.valueOf(e.getMessage()));
    }
    finally
    {
      ex.close();
    }
  }

  private void trySendError(HttpExchange ex, int status, String msg)
  {
    try
    {
      sendJson(ex, status, Json.map("error", msg));
    }
    catch (Exception ignored)
    {
      // response already started (e.g. mid-stream) — nothing more we can do
    }
  }

  // ---- helpers ------------------------------------------------------------

  public static void cors(HttpExchange ex)
  {
    // Never advertise CORS for the admin API: its responses (config, secrets) must not be
    // readable by a cross-origin page, and it has no cross-origin use.
    if (isAdmin(ex.getRequestURI().getPath()))
      return;
    ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
  }

  /** Admin + configuration endpoints that run programs, delete files or hold secrets. */
  static boolean isAdmin(String path)
  {
    return path.startsWith("/hemera/api/");
  }

  private static boolean isWrite(String method)
  {
    return !"GET".equals(method) && !"HEAD".equals(method) && !"OPTIONS".equals(method);
  }

  /**
   * True when a request is a browser request from another site. Browsers set Sec-Fetch-Site on
   * every request (same-origin/same-site/cross-site/none); older ones at least send Origin on
   * writes. A request carrying neither is not a browser request (an SDK, aether.ing server-side,
   * curl), and is allowed.
   */
  static boolean isCrossSite(HttpExchange ex)
  {
    String site = ex.getRequestHeaders().getFirst("Sec-Fetch-Site");
    if (site != null)
      return !"same-origin".equals(site) && !"none".equals(site);
    String origin = ex.getRequestHeaders().getFirst("Origin");
    if (origin == null || origin.isBlank())
      return false; // no browser markers at all: a non-browser client (SDK, server-side, curl)
    if ("null".equals(origin))
      return true; // an opaque origin (e.g. a sandboxed page) is cross-site
    String host = ex.getRequestHeaders().getFirst("Host");
    return !originMatchesHost(origin, host);
  }

  /** Does an Origin header (scheme://host[:port]) address the same host:port as the Host header? */
  private static boolean originMatchesHost(String origin, String host)
  {
    if (host == null)
      return false;
    int scheme = origin.indexOf("://");
    String originAuthority = scheme < 0 ? origin : origin.substring(scheme + 3);
    return originAuthority.equals(host);
  }

  /** The largest request body taken, in bytes ("maxRequestMB"): a request is held in memory whole. */
  private static volatile java.util.function.LongSupplier maxBody = () -> 1L << 30;

  public static void limitBody(java.util.function.LongSupplier bytes)
  {
    maxBody = bytes;
  }

  private static byte[] limited(HttpExchange ex, InputStream is) throws IOException
  {
    int max = (int) Math.max(1, Math.min(maxBody.getAsLong(), Integer.MAX_VALUE - 16));
    String length = ex.getRequestHeaders().getFirst("Content-Length");
    byte[] body = length != null && length.matches("\\d{1,18}") && Long.parseLong(length) > max
        ? null : is.readNBytes(max);
    if (body == null || body.length == max && is.read() >= 0)
      throw new HttpError(413, "the request is larger than " + (max >> 20)
          + " MB — raise \"maxRequestMB\" in hemera.json if it is meant to be");
    return body;
  }

  public static String readBody(HttpExchange ex) throws IOException
  {
    try (InputStream is = ex.getRequestBody())
    {
      String body = new String(limited(ex, is), StandardCharsets.UTF_8);
      if (Log.traceOn() && !body.isEmpty())
        Log.trace("http", "request body: " + abbreviate(body, 8000));
      return body;
    }
  }

  /** Raw request bytes, for bodies that are not text (multipart uploads). */
  public static byte[] readBytes(HttpExchange ex) throws IOException
  {
    try (InputStream is = ex.getRequestBody())
    {
      byte[] body = limited(ex, is);
      if (Log.traceOn())
        Log.trace("http", "request body: " + body.length + " bytes");
      return body;
    }
  }

  public static Map<String, Object> readJson(HttpExchange ex) throws IOException
  {
    String body = readBody(ex);
    if (body.isBlank())
      return new LinkedHashMap<>();
    try
    {
      return Json.parseObj(body);
    }
    catch (IllegalArgumentException e)
    {
      throw new HttpError(400, "invalid JSON body: " + e.getMessage());
    }
  }

  public static void sendJson(HttpExchange ex, int status, Object body) throws IOException
  {
    String json = Json.write(body);
    if (Log.traceOn())
      Log.trace("http", "response " + status + ": " + abbreviate(json, 8000));
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    cors(ex);
    ex.getResponseHeaders().set("Content-Type", "application/json");
    if ("HEAD".equals(ex.getRequestMethod()))
    {
      ex.sendResponseHeaders(status, -1);
      return;
    }
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = ex.getResponseBody())
    {
      os.write(bytes);
    }
  }

  public static void sendText(HttpExchange ex, int status, String text, String contentType) throws IOException
  {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    cors(ex);
    ex.getResponseHeaders().set("Content-Type", contentType);
    if ("HEAD".equals(ex.getRequestMethod()))
    {
      ex.sendResponseHeaders(status, -1);
      return;
    }
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = ex.getResponseBody())
    {
      os.write(bytes);
    }
  }

  public static void sendBytes(HttpExchange ex, int status, byte[] bytes, String contentType) throws IOException
  {
    cors(ex);
    ex.getResponseHeaders().set("Content-Type", contentType);
    if ("HEAD".equals(ex.getRequestMethod()))
    {
      ex.sendResponseHeaders(status, -1);
      return;
    }
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = ex.getResponseBody())
    {
      os.write(bytes);
    }
  }

  /** Begin a chunked streaming response and return the stream to write to. */
  public static OutputStream startStream(HttpExchange ex, String contentType) throws IOException
  {
    cors(ex);
    ex.getResponseHeaders().set("Content-Type", contentType);
    ex.getResponseHeaders().set("Cache-Control", "no-cache");
    ex.sendResponseHeaders(200, 0);
    return ex.getResponseBody();
  }

  public static void sse(OutputStream os, String event, Object data) throws IOException
  {
    StringBuilder sb = new StringBuilder();
    if (event != null)
      sb.append("event: ").append(event).append('\n');
    String payload = data instanceof String s ? s : Json.write(data);
    sb.append("data: ").append(payload).append("\n\n");
    if (Log.traceOn())
      Log.trace("http", "sse out: " + abbreviate(sb.toString().trim(), 2000));
    os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
    os.flush();
  }

  /**
   * An SSE comment line, which every client discards. Its use is as a heartbeat: writing is the
   * only way to find out that the client has gone, because the server is never told when a
   * connection closes.
   */
  public static void sseComment(OutputStream os, String text) throws IOException
  {
    os.write((": " + text.replace('\n', ' ') + "\n\n").getBytes(StandardCharsets.UTF_8));
    os.flush();
  }

  public static void ndjson(OutputStream os, Object obj) throws IOException
  {
    String line = Json.write(obj) + "\n";
    if (Log.traceOn())
      Log.trace("http", "ndjson out: " + abbreviate(line.trim(), 2000));
    os.write(line.getBytes(StandardCharsets.UTF_8));
    os.flush();
  }

  public static String query(HttpExchange ex, String key)
  {
    String q = ex.getRequestURI().getRawQuery();
    if (q == null)
      return null;
    for (String part : q.split("&"))
    {
      int i = part.indexOf('=');
      String k = i < 0 ? part : part.substring(0, i);
      if (k.equals(key))
        return i < 0 ? "" : java.net.URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8);
    }
    return null;
  }

  public static String abbreviate(String s, int max)
  {
    return s.length() <= max ? s : s.substring(0, max) + "…(" + s.length() + " chars)";
  }
}
