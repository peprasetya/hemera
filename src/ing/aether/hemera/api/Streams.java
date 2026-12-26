package ing.aether.hemera.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

import com.sun.net.httpserver.HttpExchange;

import ing.aether.hemera.Log;
import ing.aether.hemera.http.HangUp;
import ing.aether.hemera.http.HttpError;
import ing.aether.hemera.http.Router;
import ing.aether.hemera.json.Json;

/**
 * Streaming plumbing. Sources produce OpenAI-style chunk maps (from an OpenAI SSE
 * stream or synthesized from an Anthropic SSE stream); sinks render them into the
 * client's dialect (Ollama NDJSON, OpenAI SSE, Anthropic SSE).
 */
public final class Streams
{
  public interface ChunkSink
  {
    void chunk(Map<String, Object> openaiChunk) throws IOException;

    void done() throws IOException;

    /** The answer broke off: say so, instead of ending as if it were whole. */
    void error(String message) throws IOException;
  }

  /** How a client's API spells a stream, and an error in the middle of one. */
  public enum Dialect
  {
    OPENAI("text/event-stream"), OLLAMA("application/x-ndjson"), ANTHROPIC("text/event-stream");

    final String contentType;

    Dialect(String contentType)
    {
      this.contentType = contentType;
    }

    void error(OutputStream os, String message) throws IOException
    {
      switch (this)
      {
        case OPENAI -> Router.sse(os, null, Json.map("error",
            Json.map("message", message, "type", "server_error", "code", null)));
        case OLLAMA -> Router.ndjson(os, Json.map("error", message));
        case ANTHROPIC -> Router.sse(os, "error", Json.map("type", "error",
            "error", Json.map("type", "api_error", "message", message)));
      }
    }
  }

  /** Turns the upstream's answer into the client's. */
  public interface Pump
  {
    void run(InputStream is, OutputStream os) throws IOException;
  }

  /** How long the client waits for a status line; a refusal comes at once, a long prompt takes minutes. */
  private static final long STATUS_WAIT_MS = 10_000;

  /**
   * Answer a streaming request. The stream only starts once the upstream has accepted, so that a
   * refusal keeps its status; when that takes long it starts anyway, and a refusal becomes an error
   * in the stream. A client that hangs up ends the upstream's work, also while that is silent.
   */
  public static void serve(HttpExchange ex, Dialect dialect, String url, Map<String, Object> body,
      Map<String, String> headers, Pump pump) throws IOException, InterruptedException
  {
    if (Log.traceOn())
      Log.trace("upstream", "POST " + url + " " + Router.abbreviate(Json.write(body), 4000));
    HangUp client = HangUp.watch(ex);
    CompletableFuture<HttpResponse<InputStream>> pending = Upstream.openStream(url, body, headers);
    HttpResponse<InputStream> resp = Upstream.await(pending, client, STATUS_WAIT_MS);
    OutputStream os = null;
    if (resp == null)
    {
      os = Router.startStream(ex, dialect.contentType);
      os.flush();
      try
      {
        resp = Upstream.await(pending, client, Long.MAX_VALUE);
      }
      catch (IOException e)
      {
        dialect.error(os, "upstream " + url + " failed: " + e.getMessage());
        return;
      }
    }
    try (InputStream is = resp.body())
    {
      if (resp.statusCode() / 100 != 2)
      {
        HttpError refused = Upstream.refusal(url, resp, new String(is.readAllBytes(), StandardCharsets.UTF_8));
        if (os == null)
          throw refused;
        dialect.error(os, refused.getMessage());
        return;
      }
      if (os == null)
        os = Router.startStream(ex, dialect.contentType);
      Thread.ofVirtual().name("client-watch").start(() -> {
        try
        {
          while (!client.stopped())
          {
            if (client.gone())
            {
              is.close();
              return;
            }
            Thread.sleep(500);
          }
        }
        catch (InterruptedException | IOException ignored)
        {
        }
      });
      try
      {
        pump.run(is, os);
      }
      catch (IOException e) // the upstream's own failures are told in the stream
      {
        Log.debug("stream", "client left: " + e.getMessage());
      }
      finally
      {
        client.stop();
      }
    }
  }

  /** Writing to the client failed, as opposed to reading from the upstream. */
  private static final class ClientGone extends IOException
  {
    private static final long serialVersionUID = 1L;

    ClientGone(IOException cause)
    {
      super(cause.getMessage(), cause);
    }
  }

  /** One event of an upstream stream; returns true once the answer is known to be whole. */
  private interface Event
  {
    boolean accept(String event, String data) throws IOException;
  }

  /**
   * Read an upstream's events to the end. Null when the answer came whole, else what went wrong: the
   * connection ending proves nothing, since an engine that dies ends it too.
   */
  private static String read(InputStream is, Event events) throws ClientGone
  {
    boolean[] whole = { false };
    try
    {
      Upstream.forEachSse(is, (event, data) -> {
        try
        {
          whole[0] |= events.accept(event, data);
        }
        catch (IOException e)
        {
          throw new UncheckedIOException(e);
        }
      });
    }
    catch (UpstreamError e)
    {
      return e.getMessage();
    }
    catch (UncheckedIOException e)
    {
      throw new ClientGone(e.getCause());
    }
    catch (IOException e)
    {
      return whole[0] ? null : "the answer broke off: " + e.getMessage();
    }
    return whole[0] ? null : "the answer broke off before it was finished";
  }

  /** The upstream reported an error in the middle of its stream. */
  private static final class UpstreamError extends RuntimeException
  {
    private static final long serialVersionUID = 1L;

    UpstreamError(Object error)
    {
      super(error instanceof Map<?, ?> m && m.get("message") != null ? String.valueOf(m.get("message"))
          : error instanceof String s ? s : Json.write(error));
    }
  }

  private static void finish(String problem, ChunkSink sink) throws ClientGone
  {
    try
    {
      if (problem == null)
        sink.done();
      else
        sink.error(problem);
    }
    catch (IOException e)
    {
      throw new ClientGone(e);
    }
  }


  // =========================================================================
  // Sources
  // =========================================================================

  /** Pump an OpenAI-style SSE stream ("data: {...}" ... "data: [DONE]") into a sink. */
  public static void pumpOpenAiSse(InputStream is, ChunkSink sink) throws IOException
  {
    finish(read(is, (event, data) -> {
      if ("[DONE]".equals(data))
        return true;
      Map<String, Object> chunk;
      try
      {
        chunk = Json.parseObj(data);
      }
      catch (IllegalArgumentException e)
      {
        Log.debug("stream", "unparseable chunk: " + Router.abbreviate(data, 300));
        return false;
      }
      if (chunk.get("error") != null)
        throw new UpstreamError(chunk.get("error"));
      sink.chunk(chunk);
      return finished(chunk);
    }), sink);
  }

  private static boolean finished(Map<String, Object> chunk)
  {
    return Json.str(Dialects.firstChoice(chunk), "finish_reason", null) != null;
  }

  /** Pump an Anthropic SSE stream, synthesizing OpenAI-style chunks into the sink. */
  public static void pumpAnthropicSse(InputStream is, ChunkSink sink) throws IOException
  {
    int[] toolIndex = { -1 };
    long[] inputTokens = { 0 };
    finish(read(is, (event, data) -> {
      Map<String, Object> ev;
      try
      {
        ev = Json.parseObj(data);
      }
      catch (IllegalArgumentException e)
      {
        return false;
      }
      String type = Json.str(ev, "type", event == null ? "" : event);
      switch (type)
      {
        case "message_start" -> {
          Map<String, Object> usage = Json.obj(Json.obj(ev.get("message")).get("usage"));
          // what came from the prompt cache is counted apart, but was in the prompt all the same
          inputTokens[0] = Json.num(usage, "input_tokens", 0) + Json.num(usage, "cache_read_input_tokens", 0)
              + Json.num(usage, "cache_creation_input_tokens", 0);
          sink.chunk(chunk(Json.map("role", "assistant"), null, null));
        }
        case "content_block_start" -> {
          Map<String, Object> block = Json.obj(ev.get("content_block"));
          if ("tool_use".equals(Json.str(block, "type", "")))
          {
            toolIndex[0]++;
            sink.chunk(chunk(Json.map("tool_calls", List.of(Json.map(
                "index", toolIndex[0], "id", Json.str(block, "id", "call_" + toolIndex[0]),
                "type", "function",
                "function", Json.map("name", Json.str(block, "name", ""), "arguments", "")))),
                null, null));
          }
        }
        case "content_block_delta" -> {
          Map<String, Object> delta = Json.obj(ev.get("delta"));
          String dt = Json.str(delta, "type", "");
          if ("text_delta".equals(dt))
            sink.chunk(chunk(Json.map("content", Json.str(delta, "text", "")), null, null));
          else if ("input_json_delta".equals(dt))
            sink.chunk(chunk(Json.map("tool_calls", List.of(Json.map(
                "index", Math.max(toolIndex[0], 0),
                "function", Json.map("arguments", Json.str(delta, "partial_json", ""))))),
                null, null));
        }
        case "message_delta" -> {
          String stop = Json.str(Json.obj(ev.get("delta")), "stop_reason", null);
          Map<String, Object> usage = Json.obj(ev.get("usage"));
          sink.chunk(chunk(Json.map(), Dialects.finishFromAnthropicStop(stop), Json.map(
              "prompt_tokens", inputTokens[0],
              "completion_tokens", Json.num(usage, "output_tokens", 0))));
        }
        case "message_stop" -> {
          return true;
        }
        case "error" -> throw new UpstreamError(ev.get("error"));
        default -> {
        }
      }
      return false;
    }), sink);
  }

  private static Map<String, Object> chunk(Map<String, Object> delta, String finishReason, Map<String, Object> usage)
  {
    Map<String, Object> c = Json.map("object", "chat.completion.chunk",
        "choices", List.of(Json.map("index", 0, "delta", delta, "finish_reason", finishReason)));
    if (usage != null)
      c.put("usage", usage);
    return c;
  }

  /**
   * Relay an SSE stream unchanged except for the model identifier, which is rewritten to the
   * name the client asked for. Engines report the file path they were launched with, and
   * upstream providers report their own ids; neither is meaningful to the caller.
   */
  public static void relaySseWithModel(InputStream is, OutputStream os, String model, Dialect dialect)
      throws IOException
  {
    String problem = read(is, (event, data) -> {
      if (data.isEmpty() || data.startsWith("["))
      {
        Router.sse(os, event, data); // [DONE] and other sentinels pass straight through
        return "[DONE]".equals(data);
      }
      Map<String, Object> chunk;
      try
      {
        chunk = Json.parseObj(data);
      }
      catch (IllegalArgumentException e)
      {
        Router.sse(os, event, data); // not JSON: forward verbatim
        return false;
      }
      applyModel(chunk, model);
      Router.sse(os, event, chunk);
      // an error the upstream reports itself has reached the client as it is: nothing to add
      return finished(chunk) || chunk.get("error") != null || "message_stop".equals(Json.str(chunk, "type", ""));
    });
    if (problem != null)
      dialect.error(os, problem);
  }

  /**
   * Replace the model identifier in a response body with the configured name.
   * Covers the OpenAI shape ({@code model}) and the Anthropic streaming shape
   * ({@code message.model} inside message_start).
   */
  @SuppressWarnings("unchecked")
  public static void applyModel(Map<String, Object> body, String model)
  {
    if (body == null || model == null)
      return;
    if (body.containsKey("model"))
      body.put("model", model);
    if (body.get("message") instanceof Map<?, ?> msg && ((Map<String, Object>) msg).containsKey("model"))
      ((Map<String, Object>) msg).put("model", model);
  }

  // =========================================================================
  // Sinks
  // =========================================================================

  /** Renders OpenAI chunks back out as OpenAI SSE (for proxied cross-dialect streams). */
  public static final class OpenAiSseSink implements ChunkSink
  {
    private final OutputStream os;
    private final String model;

    public OpenAiSseSink(OutputStream os, String model)
    {
      this.os = os;
      this.model = model;
    }

    @Override
    public void chunk(Map<String, Object> c) throws IOException
    {
      // chunks synthesized from another dialect carry no identifier of their own
      if (model != null)
        c.put("model", model);
      Router.sse(os, null, c);
    }

    @Override
    public void done() throws IOException
    {
      Router.sse(os, null, "[DONE]");
    }

    @Override
    public void error(String message) throws IOException
    {
      Dialect.OPENAI.error(os, message);
    }
  }

  /** Base for the two Ollama NDJSON sinks: accumulates tool calls, usage, finish reason. */
  private abstract static class OllamaSink implements ChunkSink
  {
    final OutputStream os;
    final String model;
    final long startNs = System.nanoTime();
    String finishReason = "stop";
    Map<String, Object> usage = Json.map();
    final TreeMap<Integer, Map<String, Object>> tools = new TreeMap<>();

    OllamaSink(OutputStream os, String model)
    {
      this.os = os;
      this.model = model;
    }

    @Override
    public void chunk(Map<String, Object> c) throws IOException
    {
      if (c.get("usage") instanceof Map)
        usage = Json.obj(c.get("usage"));
      Map<String, Object> choice = Dialects.firstChoice(c);
      String fr = Json.str(choice, "finish_reason", null);
      if (fr != null)
        finishReason = fr;
      Map<String, Object> delta = Json.obj(choice.get("delta"));
      String content = Json.str(delta, "content", "");
      if (!content.isEmpty())
        content(content);
      String reasoning = Json.str(delta, "reasoning_content", "");
      if (!reasoning.isEmpty())
        thinking(reasoning);
      for (Map<String, Object> tc : Json.arrOfObj(delta.get("tool_calls")))
      {
        int idx = (int) Json.num(tc, "index", 0);
        Map<String, Object> acc = tools.computeIfAbsent(idx,
            k -> Json.map("id", "", "name", "", "args", new StringBuilder()));
        if (!Json.str(tc, "id", "").isEmpty())
          acc.put("id", Json.str(tc, "id", ""));
        Map<String, Object> fn = Json.obj(tc.get("function"));
        if (!Json.str(fn, "name", "").isEmpty())
          acc.put("name", Json.str(fn, "name", ""));
        ((StringBuilder) acc.get("args")).append(Json.str(fn, "arguments", ""));
      }
    }

    abstract void content(String text) throws IOException;

    @Override
    public void error(String message) throws IOException
    {
      Dialect.OLLAMA.error(os, message);
    }

    void thinking(String text) throws IOException
    {
      // sinks that support ollama's thinking field override this
    }

    List<Object> finishedToolCalls()
    {
      List<Object> out = new ArrayList<>();
      for (Map<String, Object> acc : tools.values())
      {
        String args = acc.get("args").toString();
        Object parsed;
        try
        {
          parsed = Json.parse(args.isBlank() ? "{}" : args);
        }
        catch (Exception e)
        {
          parsed = Json.map("_raw", args);
        }
        out.add(Json.map("function", Json.map("name", acc.get("name"), "arguments", parsed)));
      }
      return out;
    }
  }

  /** Renders OpenAI chunks as Ollama /api/chat NDJSON. */
  public static final class OllamaChatSink extends OllamaSink
  {
    public OllamaChatSink(OutputStream os, String model)
    {
      super(os, model);
    }

    @Override
    void content(String text) throws IOException
    {
      Router.ndjson(os, Json.map("model", model, "created_at", Dialects.now(),
          "message", Json.map("role", "assistant", "content", text), "done", false));
    }

    @Override
    void thinking(String text) throws IOException
    {
      Router.ndjson(os, Json.map("model", model, "created_at", Dialects.now(),
          "message", Json.map("role", "assistant", "content", "", "thinking", text), "done", false));
    }

    @Override
    public void done() throws IOException
    {
      if (!tools.isEmpty())
        Router.ndjson(os, Json.map("model", model, "created_at", Dialects.now(),
            "message", Json.map("role", "assistant", "content", "", "tool_calls", finishedToolCalls()),
            "done", false));
      Map<String, Object> fin = Json.map("model", model, "created_at", Dialects.now(),
          "message", Json.map("role", "assistant", "content", ""),
          "done", true, "done_reason", Dialects.doneReason(finishReason));
      Dialects.putOllamaStats(fin, usage, startNs);
      Router.ndjson(os, fin);
    }
  }

  /** Renders OpenAI chunks as Ollama /api/generate NDJSON. */
  public static final class OllamaGenerateSink extends OllamaSink
  {
    public OllamaGenerateSink(OutputStream os, String model)
    {
      super(os, model);
    }

    @Override
    public void chunk(Map<String, Object> c) throws IOException
    {
      // completions chunks carry "text" instead of delta.content
      Map<String, Object> choice = Dialects.firstChoice(c);
      String text = Json.str(choice, "text", "");
      if (!text.isEmpty())
        content(text);
      else
        super.chunk(c);
    }

    @Override
    void content(String text) throws IOException
    {
      Router.ndjson(os, Json.map("model", model, "created_at", Dialects.now(),
          "response", text, "done", false));
    }

    @Override
    public void done() throws IOException
    {
      Map<String, Object> fin = Json.map("model", model, "created_at", Dialects.now(),
          "response", "", "done", true, "done_reason", Dialects.doneReason(finishReason));
      Dialects.putOllamaStats(fin, usage, startNs);
      Router.ndjson(os, fin);
    }
  }

  /** Renders OpenAI chunks as an Anthropic /v1/messages SSE event stream. */
  public static final class AnthropicSseSink implements ChunkSink
  {
    private final OutputStream os;
    private final String model;
    private int blockIndex = -1;
    private String blockType = null; // "text" | "tool_use"
    private final Map<Integer, Integer> toolToBlock = new LinkedHashMap<>();
    private String finishReason = "stop";
    private Map<String, Object> usage = Json.map();
    private boolean started = false;

    public AnthropicSseSink(OutputStream os, String model)
    {
      this.os = os;
      this.model = model;
    }

    private void ensureStarted() throws IOException
    {
      if (started)
        return;
      started = true;
      Router.sse(os, "message_start", Json.map("type", "message_start", "message", Json.map(
          "id", "msg_" + Long.toHexString(System.nanoTime()),
          "type", "message", "role", "assistant", "model", model,
          "content", List.of(), "stop_reason", null, "stop_sequence", null,
          "usage", Json.map("input_tokens", 0, "output_tokens", 0))));
      Router.sse(os, "ping", Json.map("type", "ping"));
    }

    private void closeBlock() throws IOException
    {
      if (blockType != null)
      {
        Router.sse(os, "content_block_stop", Json.map("type", "content_block_stop", "index", blockIndex));
        blockType = null;
      }
    }

    @Override
    public void chunk(Map<String, Object> c) throws IOException
    {
      ensureStarted();
      if (c.get("usage") instanceof Map)
        usage = Json.obj(c.get("usage"));
      Map<String, Object> choice = Dialects.firstChoice(c);
      String fr = Json.str(choice, "finish_reason", null);
      if (fr != null)
        finishReason = fr;
      Map<String, Object> delta = Json.obj(choice.get("delta"));
      String content = Json.str(delta, "content", "");
      if (!content.isEmpty())
      {
        if (!"text".equals(blockType))
        {
          closeBlock();
          blockIndex++;
          blockType = "text";
          Router.sse(os, "content_block_start", Json.map("type", "content_block_start",
              "index", blockIndex, "content_block", Json.map("type", "text", "text", "")));
        }
        Router.sse(os, "content_block_delta", Json.map("type", "content_block_delta",
            "index", blockIndex, "delta", Json.map("type", "text_delta", "text", content)));
      }
      for (Map<String, Object> tc : Json.arrOfObj(delta.get("tool_calls")))
      {
        int idx = (int) Json.num(tc, "index", 0);
        Map<String, Object> fn = Json.obj(tc.get("function"));
        String name = Json.str(fn, "name", "");
        if (!toolToBlock.containsKey(idx))
        {
          closeBlock();
          blockIndex++;
          blockType = "tool_use";
          toolToBlock.put(idx, blockIndex);
          Router.sse(os, "content_block_start", Json.map("type", "content_block_start",
              "index", blockIndex, "content_block", Json.map("type", "tool_use",
                  "id", Json.str(tc, "id", "toolu_" + idx), "name", name, "input", Json.map())));
        }
        String args = Json.str(fn, "arguments", "");
        if (!args.isEmpty())
          Router.sse(os, "content_block_delta", Json.map("type", "content_block_delta",
              "index", toolToBlock.get(idx),
              "delta", Json.map("type", "input_json_delta", "partial_json", args)));
      }
    }

    @Override
    public void done() throws IOException
    {
      ensureStarted();
      closeBlock();
      Router.sse(os, "message_delta", Json.map("type", "message_delta",
          "delta", Json.map("stop_reason", Dialects.anthropicStopReason(finishReason), "stop_sequence", null),
          // known only now: message_start had to go out before the prompt was counted
          "usage", Json.map("input_tokens", Json.num(usage, "prompt_tokens", 0),
              "output_tokens", Json.num(usage, "completion_tokens", 0))));
      Router.sse(os, "message_stop", Json.map("type", "message_stop"));
    }

    @Override
    public void error(String message) throws IOException
    {
      Dialect.ANTHROPIC.error(os, message);
    }
  }
}
