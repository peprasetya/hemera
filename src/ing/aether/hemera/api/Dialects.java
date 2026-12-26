package ing.aether.hemera.api;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import ing.aether.hemera.json.Json;

/**
 * Request/response translation between the three dialects (Ollama, OpenAI, Anthropic).
 * OpenAI is the pivot format: everything converts to/from it, because that is what
 * llama-server natively speaks.
 */
public final class Dialects
{
  public static String now()
  {
    return Instant.now().toString();
  }

  // =========================================================================
  // Ollama -> OpenAI (requests)
  // =========================================================================

  public static Map<String, Object> ollamaChatToOpenai(Map<String, Object> body)
  {
    Map<String, Object> out = Json.map();
    out.put("model", Json.str(body, "model", ""));
    List<Object> messages = new ArrayList<>();
    // ollama's results name the tool, not the call, and its calls may have no id: both get one here
    List<String[]> open = new ArrayList<>(); // id, tool name
    int calls = 0;
    for (Map<String, Object> msg : Json.arrOfObj(body.get("messages")))
    {
      String role = Json.str(msg, "role", "user");
      String content = Json.str(msg, "content", "");
      List<Object> images = Json.arr(msg.get("images"));
      List<Map<String, Object>> toolCalls = Json.arrOfObj(msg.get("tool_calls"));

      if ("tool".equals(role))
      {
        messages.add(Json.map("role", "tool",
            "tool_call_id", answered(open, Json.str(msg, "tool_call_id", ""),
                Json.str(msg, "tool_name", Json.str(msg, "name", ""))),
            "content", content));
        continue;
      }
      Map<String, Object> m = Json.map("role", role);
      if (!images.isEmpty())
      {
        m.put("content", mediaParts(content, images));
      }
      else
        m.put("content", content);
      if (!toolCalls.isEmpty())
      {
        List<Object> tcs = new ArrayList<>();
        open.clear();
        for (Map<String, Object> tc : toolCalls)
        {
          Map<String, Object> fn = Json.obj(tc.get("function"));
          String id = Json.str(tc, "id", "");
          if (id.isEmpty())
            id = "call_" + calls++;
          open.add(new String[] { id, Json.str(fn, "name", "") });
          Object args = fn.get("arguments");
          tcs.add(Json.map("id", id, "type", "function",
              "function", Json.map("name", Json.str(fn, "name", ""),
                  "arguments", args instanceof String s ? s : Json.write(args))));
        }
        m.put("tool_calls", tcs);
      }
      messages.add(m);
    }
    out.put("messages", messages);

    boolean stream = Json.bool(body, "stream", true);
    out.put("stream", stream);
    if (stream)
      out.put("stream_options", Json.map("include_usage", true));
    Map<String, Object> options = Json.obj(body.get("options"));
    copyOption(options, "temperature", out, "temperature");
    copyOption(options, "top_p", out, "top_p");
    copyOption(options, "num_predict", out, "max_tokens");
    copyOption(options, "seed", out, "seed");
    if (options.get("stop") != null)
      out.put("stop", options.get("stop"));
    if (body.get("tools") != null)
      out.put("tools", body.get("tools"));
    format(body.get("format"), out);
    think(body.get("think"), out);
    return out;
  }

  /** The call a tool result belongs to: the one it names, else the first unanswered one of that tool. */
  private static String answered(List<String[]> open, String id, String tool)
  {
    for (String[] call : open)
      if (id.isEmpty() ? call[1].equals(tool) : call[0].equals(id))
      {
        open.remove(call);
        return call[0];
      }
    if (!id.isEmpty())
      return id;
    return open.isEmpty() ? "call_0" : open.remove(0)[0];
  }

  /** Ollama's "format": the word json, or the JSON schema the answer must follow. */
  static void format(Object format, Map<String, Object> out)
  {
    if ("json".equals(format))
      out.put("response_format", Json.map("type", "json_object"));
    else if (format instanceof Map<?, ?> schema && !schema.isEmpty())
      out.put("response_format", Json.map("type", "json_schema",
          "json_schema", Json.map("name", "answer", "schema", schema)));
  }

  /**
   * Ollama's "think": true or false switches thinking on or off (the template's enable_thinking),
   * a word ("low", "high", ...) is the effort, passed on as reasoning_effort. Which words a model
   * takes is in its "hemera.thinking".
   */
  static void think(Object think, Map<String, Object> out)
  {
    if (think instanceof Boolean on)
      out.put("chat_template_kwargs", Json.map("enable_thinking", on));
    else if (think instanceof String word && !word.isBlank())
    {
      if ("true".equals(word) || "false".equals(word))
        out.put("chat_template_kwargs", Json.map("enable_thinking", Boolean.valueOf(word)));
      else
        out.put("reasoning_effort", word);
    }
  }

  public static Map<String, Object> ollamaGenerateToOpenai(Map<String, Object> body)
  {
    Map<String, Object> out = Json.map();
    out.put("model", Json.str(body, "model", ""));
    List<Object> images = Json.arr(body.get("images"));
    String prompt = Json.str(body, "prompt", "");
    if (!images.isEmpty())
    {
      // /v1/completions is plain-text only; a media-bearing generate has to go through
      // the chat-completions endpoint instead, same as /api/chat does.
      out.put("messages", List.of(Json.map("role", "user", "content", mediaParts(prompt, images))));
      format(body.get("format"), out);
    }
    else
    {
      out.put("prompt", prompt);
      // llama-server's completions take the schema as it is; an empty one is any JSON
      if ("json".equals(body.get("format")))
        out.put("json_schema", Json.map());
      else if (body.get("format") instanceof Map<?, ?> schema && !schema.isEmpty())
        out.put("json_schema", schema);
    }
    boolean stream = Json.bool(body, "stream", true);
    out.put("stream", stream);
    if (stream)
      out.put("stream_options", Json.map("include_usage", true));
    Map<String, Object> options = Json.obj(body.get("options"));
    copyOption(options, "temperature", out, "temperature");
    copyOption(options, "top_p", out, "top_p");
    copyOption(options, "num_predict", out, "max_tokens");
    copyOption(options, "seed", out, "seed");
    if (options.get("stop") != null)
      out.put("stop", options.get("stop"));
    return out;
  }

  // Ollama's "images" field carries any attachment blob, not just images — its own runner
  // sniffs the bytes to route audio to the audio tower instead of the vision tower, so we
  // do the same rather than trusting the field name.
  private static List<Object> mediaParts(String text, List<Object> media)
  {
    List<Object> parts = new ArrayList<>();
    if (!text.isEmpty())
      parts.add(Json.map("type", "text", "text", text));
    for (Object item : media)
    {
      String b64 = String.valueOf(item);
      String audioFormat = sniffAudioFormat(b64);
      if (audioFormat != null)
        parts.add(Json.map("type", "input_audio",
            "input_audio", Json.map("data", b64, "format", audioFormat)));
      else
        parts.add(Json.map("type", "image_url",
            "image_url", Json.map("url", "data:image/jpeg;base64," + b64)));
    }
    return parts;
  }

  // Decodes only the leading bytes of the base64 blob (cheap) and checks magic numbers.
  // Returns null for anything that isn't recognized audio, so it falls back to image handling.
  private static String sniffAudioFormat(String b64)
  {
    try
    {
      int len = Math.min(b64.length() - (b64.length() % 4), 32);
      if (len < 12)
        return null;
      byte[] h = java.util.Base64.getDecoder().decode(b64.substring(0, len));
      if (h.length >= 12 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F'
          && h[8] == 'W' && h[9] == 'A' && h[10] == 'V' && h[11] == 'E')
        return "wav";
      if (h.length >= 4 && h[0] == 'f' && h[1] == 'L' && h[2] == 'a' && h[3] == 'C')
        return "flac";
      if (h.length >= 4 && h[0] == 'O' && h[1] == 'g' && h[2] == 'g' && h[3] == 'S')
        return "ogg";
      if (h.length >= 3 && h[0] == 'I' && h[1] == 'D' && h[2] == '3')
        return "mp3"; // ID3-tagged mp3
      if (h.length >= 2 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xE0) == 0xE0)
        return "mp3"; // bare MPEG frame sync
      return null;
    }
    catch (IllegalArgumentException e)
    {
      return null;
    }
  }

  private static void copyOption(Map<String, Object> from, String key, Map<String, Object> to, String toKey)
  {
    if (from.get(key) instanceof Number n)
      to.put(toKey, n);
  }

  // =========================================================================
  // OpenAI -> Ollama (non-streaming responses)
  // =========================================================================

  public static Map<String, Object> openaiRespToOllamaChat(Map<String, Object> resp, String model, long startNs)
  {
    Map<String, Object> choice = firstChoice(resp);
    Map<String, Object> message = Json.obj(choice.get("message"));
    Map<String, Object> msg = Json.map("role", "assistant", "content", Json.str(message, "content", ""));
    String reasoning = Json.str(message, "reasoning_content", "");
    if (!reasoning.isEmpty())
      msg.put("thinking", reasoning);
    List<Map<String, Object>> tcs = Json.arrOfObj(message.get("tool_calls"));
    if (!tcs.isEmpty())
      msg.put("tool_calls", openaiToolCallsToOllama(tcs));
    Map<String, Object> out = Json.map("model", model, "created_at", now(), "message", msg,
        "done", true, "done_reason", doneReason(Json.str(choice, "finish_reason", "stop")));
    putOllamaStats(out, Json.obj(resp.get("usage")), startNs);
    return out;
  }

  public static Map<String, Object> openaiRespToOllamaGenerate(Map<String, Object> resp, String model, long startNs)
  {
    Map<String, Object> choice = firstChoice(resp);
    String text = Json.str(choice, "text", "");
    if (text.isEmpty())
      text = Json.str(Json.obj(choice.get("message")), "content", "");
    Map<String, Object> out = Json.map("model", model, "created_at", now(), "response", text,
        "done", true, "done_reason", doneReason(Json.str(choice, "finish_reason", "stop")));
    putOllamaStats(out, Json.obj(resp.get("usage")), startNs);
    return out;
  }

  public static List<Object> openaiToolCallsToOllama(List<Map<String, Object>> tcs)
  {
    List<Object> out = new ArrayList<>();
    for (Map<String, Object> tc : tcs)
    {
      Map<String, Object> fn = Json.obj(tc.get("function"));
      Object args = fn.get("arguments");
      Object parsed = args;
      if (args instanceof String s)
        try
        {
          parsed = Json.parse(s.isBlank() ? "{}" : s);
        }
        catch (Exception e)
        {
          parsed = Json.map("_raw", s);
        }
      out.add(Json.map("function", Json.map("name", Json.str(fn, "name", ""), "arguments", parsed)));
    }
    return out;
  }

  public static void putOllamaStats(Map<String, Object> out, Map<String, Object> usage, long startNs)
  {
    long durNs = System.nanoTime() - startNs;
    out.put("total_duration", durNs);
    out.put("load_duration", 0L);
    out.put("prompt_eval_count", Json.num(usage, "prompt_tokens", 0));
    out.put("prompt_eval_duration", 0L);
    out.put("eval_count", Json.num(usage, "completion_tokens", 0));
    out.put("eval_duration", durNs);
  }

  public static String doneReason(String finishReason)
  {
    return switch (finishReason == null ? "stop" : finishReason)
    {
      case "length" -> "length";
      case "tool_calls" -> "tool_calls";
      default -> "stop";
    };
  }

  public static Map<String, Object> firstChoice(Map<String, Object> resp)
  {
    List<Map<String, Object>> choices = Json.arrOfObj(resp.get("choices"));
    return choices.isEmpty() ? Json.map() : choices.get(0);
  }

  // =========================================================================
  // Anthropic -> OpenAI (requests)
  // =========================================================================

  @SuppressWarnings("unchecked")
  public static Map<String, Object> anthropicToOpenai(Map<String, Object> body)
  {
    Map<String, Object> out = Json.map();
    out.put("model", Json.str(body, "model", ""));
    List<Object> messages = new ArrayList<>();

    Object system = body.get("system");
    String systemText = anthropicContentToText(system);
    if (!systemText.isEmpty())
      messages.add(Json.map("role", "system", "content", systemText));

    for (Map<String, Object> msg : Json.arrOfObj(body.get("messages")))
    {
      String role = Json.str(msg, "role", "user");
      Object content = msg.get("content");
      if (content instanceof String s)
      {
        messages.add(Json.map("role", role, "content", s));
        continue;
      }
      List<Object> parts = new ArrayList<>();     // text/image parts for this message
      List<Object> toolCalls = new ArrayList<>(); // assistant tool_use blocks
      StringBuilder text = new StringBuilder();
      for (Map<String, Object> block : Json.arrOfObj(content))
      {
        String type = Json.str(block, "type", "");
        switch (type)
        {
          case "text" -> {
            text.append(Json.str(block, "text", ""));
            parts.add(Json.map("type", "text", "text", Json.str(block, "text", "")));
          }
          case "image" -> {
            parts.add(openaiImage(block));
          }
          case "tool_use" -> toolCalls.add(Json.map(
              "id", Json.str(block, "id", "call_0"), "type", "function",
              "function", Json.map("name", Json.str(block, "name", ""),
                  "arguments", Json.write(Json.obj(block.get("input"))))));
          case "tool_result" -> {
            // a tool message is text only: pictures follow in the user message after it
            String result = anthropicContentToText(block.get("content"));
            for (Map<String, Object> b : Json.arrOfObj(block.get("content")))
              if ("image".equals(Json.str(b, "type", "")))
              {
                if (result.isEmpty())
                  result = "(a picture, in the next message)";
                parts.add(openaiImage(b));
              }
            messages.add(Json.map("role", "tool",
                "tool_call_id", Json.str(block, "tool_use_id", "call_0"), "content", result));
          }
          default -> {
            // thinking / document / unsupported block types: fold any text in
            if (block.get("text") instanceof String t)
              text.append(t);
          }
        }
      }
      boolean hasImages = parts.stream().anyMatch(
          p -> p instanceof Map && "image_url".equals(((Map<String, Object>) p).get("type")));
      if ("assistant".equals(role))
      {
        Map<String, Object> m = Json.map("role", "assistant", "content", text.toString());
        if (!toolCalls.isEmpty())
          m.put("tool_calls", toolCalls);
        if (!text.isEmpty() || !toolCalls.isEmpty())
          messages.add(m);
      }
      else if (hasImages)
        messages.add(Json.map("role", role, "content", parts));
      else if (!text.isEmpty())
        messages.add(Json.map("role", role, "content", text.toString()));
    }
    out.put("messages", messages);

    if (body.get("max_tokens") instanceof Number n)
      out.put("max_tokens", n);
    if (body.get("temperature") instanceof Number n)
      out.put("temperature", n);
    if (body.get("top_p") instanceof Number n)
      out.put("top_p", n);
    if (body.get("stop_sequences") != null)
      out.put("stop", body.get("stop_sequences"));
    boolean stream = Json.bool(body, "stream", false);
    out.put("stream", stream);
    if (stream)
      out.put("stream_options", Json.map("include_usage", true));

    List<Map<String, Object>> tools = Json.arrOfObj(body.get("tools"));
    if (!tools.isEmpty())
    {
      List<Object> outTools = new ArrayList<>();
      for (Map<String, Object> t : tools)
      {
        if (t.get("input_schema") == null)
          continue; // skip anthropic server-side tools (web_search etc.)
        outTools.add(Json.map("type", "function", "function", Json.map(
            "name", Json.str(t, "name", ""),
            "description", Json.str(t, "description", ""),
            "parameters", t.get("input_schema"))));
      }
      if (!outTools.isEmpty())
        out.put("tools", outTools);
    }
    Map<String, Object> toolChoice = Json.obj(body.get("tool_choice"));
    switch (Json.str(toolChoice, "type", ""))
    {
      case "auto" -> out.put("tool_choice", "auto");
      case "any" -> out.put("tool_choice", "required");
      case "tool" -> out.put("tool_choice", Json.map("type", "function",
          "function", Json.map("name", Json.str(toolChoice, "name", ""))));
      case "none" -> out.put("tool_choice", "none");
      default -> {
      }
    }
    return out;
  }

  /** An Anthropic image block, inline or by address, as OpenAI's. */
  private static Map<String, Object> openaiImage(Map<String, Object> block)
  {
    Map<String, Object> source = Json.obj(block.get("source"));
    String url = "url".equals(Json.str(source, "type", "")) ? Json.str(source, "url", "")
        : "data:" + Json.str(source, "media_type", "image/jpeg") + ";base64," + Json.str(source, "data", "");
    return Json.map("type", "image_url", "image_url", Json.map("url", url));
  }

  /** Anthropic content (string or list of blocks) -> plain text. */
  public static String anthropicContentToText(Object content)
  {
    if (content instanceof String s)
      return s;
    StringBuilder sb = new StringBuilder();
    for (Map<String, Object> block : Json.arrOfObj(content))
      if ("text".equals(Json.str(block, "type", "")))
        sb.append(Json.str(block, "text", ""));
    return sb.toString();
  }

  // =========================================================================
  // OpenAI -> Anthropic (responses)
  // =========================================================================

  public static Map<String, Object> openaiRespToAnthropic(Map<String, Object> resp, String model)
  {
    Map<String, Object> choice = firstChoice(resp);
    Map<String, Object> message = Json.obj(choice.get("message"));
    List<Object> content = new ArrayList<>();
    String text = Json.str(message, "content", "");
    if (!text.isEmpty())
      content.add(Json.map("type", "text", "text", text));
    for (Map<String, Object> tc : Json.arrOfObj(message.get("tool_calls")))
    {
      Map<String, Object> fn = Json.obj(tc.get("function"));
      Object input;
      try
      {
        String args = Json.str(fn, "arguments", "{}");
        input = Json.parse(args.isBlank() ? "{}" : args);
      }
      catch (Exception e)
      {
        input = Json.map();
      }
      content.add(Json.map("type", "tool_use", "id", Json.str(tc, "id", "toolu_0"),
          "name", Json.str(fn, "name", ""), "input", input));
    }
    Map<String, Object> usage = Json.obj(resp.get("usage"));
    return Json.map(
        "id", "msg_" + Long.toHexString(System.nanoTime()),
        "type", "message",
        "role", "assistant",
        "model", model,
        "content", content,
        "stop_reason", anthropicStopReason(Json.str(choice, "finish_reason", "stop")),
        "stop_sequence", null,
        "usage", Json.map(
            "input_tokens", Json.num(usage, "prompt_tokens", 0),
            "output_tokens", Json.num(usage, "completion_tokens", 0)));
  }

  public static String anthropicStopReason(String finishReason)
  {
    return switch (finishReason == null ? "stop" : finishReason)
    {
      case "length" -> "max_tokens";
      case "tool_calls" -> "tool_use";
      default -> "end_turn";
    };
  }

  public static String finishFromAnthropicStop(String stopReason)
  {
    return switch (stopReason == null ? "end_turn" : stopReason)
    {
      case "max_tokens" -> "length";
      case "tool_use" -> "tool_calls";
      default -> "stop";
    };
  }

  // =========================================================================
  // OpenAI -> Anthropic (requests, for anthropic upstream proxies)
  // =========================================================================

  public static Map<String, Object> openaiToAnthropic(Map<String, Object> body)
  {
    Map<String, Object> out = Json.map();
    out.put("model", Json.str(body, "model", ""));
    StringBuilder system = new StringBuilder();
    List<Object> messages = new ArrayList<>();
    for (Map<String, Object> msg : Json.arrOfObj(body.get("messages")))
    {
      String role = Json.str(msg, "role", "user");
      Object content = msg.get("content");
      switch (role)
      {
        case "system", "developer" -> system.append(openaiContentToText(content)).append('\n');
        case "tool" -> messages.add(Json.map("role", "user", "content", List.of(Json.map(
            "type", "tool_result",
            "tool_use_id", Json.str(msg, "tool_call_id", "call_0"),
            "content", content instanceof List ? anthropicBlocks(content) : openaiContentToText(content)))));
        case "assistant" -> {
          List<Object> blocks = new ArrayList<>();
          String text = openaiContentToText(content);
          if (!text.isEmpty())
            blocks.add(Json.map("type", "text", "text", text));
          for (Map<String, Object> tc : Json.arrOfObj(msg.get("tool_calls")))
          {
            Map<String, Object> fn = Json.obj(tc.get("function"));
            Object input;
            try
            {
              String args = Json.str(fn, "arguments", "{}");
              input = Json.parse(args.isBlank() ? "{}" : args);
            }
            catch (Exception e)
            {
              input = Json.map();
            }
            blocks.add(Json.map("type", "tool_use", "id", Json.str(tc, "id", "call_0"),
                "name", Json.str(fn, "name", ""), "input", input));
          }
          if (!blocks.isEmpty())
            messages.add(Json.map("role", "assistant", "content", blocks));
        }
        default -> {
          messages.add(Json.map("role", "user", "content", content instanceof List ? anthropicBlocks(content)
              : List.of(Json.map("type", "text", "text", openaiContentToText(content)))));
        }
      }
    }
    if (!system.isEmpty())
      out.put("system", system.toString().trim());
    out.put("messages", messages);
    out.put("max_tokens", Json.num(body, "max_completion_tokens", Json.num(body, "max_tokens", 4096)));
    if (body.get("temperature") instanceof Number n)
      out.put("temperature", n);
    if (body.get("top_p") instanceof Number n)
      out.put("top_p", n);
    if (body.get("stop") != null)
      out.put("stop_sequences", body.get("stop") instanceof List ? body.get("stop") : List.of(body.get("stop")));
    out.put("stream", Json.bool(body, "stream", false));
    List<Map<String, Object>> tools = Json.arrOfObj(body.get("tools"));
    if (!tools.isEmpty())
    {
      List<Object> outTools = new ArrayList<>();
      for (Map<String, Object> t : tools)
      {
        Map<String, Object> fn = Json.obj(t.get("function"));
        outTools.add(Json.map("name", Json.str(fn, "name", ""),
            "description", Json.str(fn, "description", ""),
            "input_schema", fn.get("parameters") != null ? fn.get("parameters")
                : Json.map("type", "object", "properties", Json.map())));
      }
      out.put("tools", outTools);
      Map<String, Object> choice = anthropicToolChoice(body.get("tool_choice"));
      if (Boolean.FALSE.equals(body.get("parallel_tool_calls")))
      {
        if (choice == null)
          choice = Json.map("type", "auto");
        if (!"none".equals(choice.get("type")))
          choice.put("disable_parallel_tool_use", true);
      }
      if (choice != null)
        out.put("tool_choice", choice);
    }
    Map<String, Object> format = Json.obj(body.get("response_format"));
    Object schema = Json.obj(format.get("json_schema")).get("schema");
    if ("json_schema".equals(Json.str(format, "type", "")) && schema != null)
      out.put("output_config", Json.map("format", Json.map("type", "json_schema", "schema", schema)));
    return out;
  }

  private static Map<String, Object> anthropicToolChoice(Object choice)
  {
    if (choice instanceof String word)
      return switch (word)
      {
        case "required" -> Json.map("type", "any");
        case "auto", "none" -> Json.map("type", word);
        default -> null;
      };
    String name = Json.str(Json.obj(Json.obj(choice).get("function")), "name", "");
    return name.isEmpty() ? null : Json.map("type", "tool", "name", name);
  }

  /** OpenAI content parts (text and pictures) as Anthropic blocks. */
  private static List<Object> anthropicBlocks(Object content)
  {
    List<Object> blocks = new ArrayList<>();
    for (Map<String, Object> part : Json.arrOfObj(content))
    {
      String type = Json.str(part, "type", "");
      if ("text".equals(type))
        blocks.add(Json.map("type", "text", "text", Json.str(part, "text", "")));
      else if ("image_url".equals(type))
      {
        Map<String, Object> src = anthropicSource(Json.str(Json.obj(part.get("image_url")), "url", ""));
        if (src != null)
          blocks.add(Json.map("type", "image", "source", src));
      }
    }
    return blocks;
  }

  private static Map<String, Object> anthropicSource(String url)
  {
    if (url.startsWith("http://") || url.startsWith("https://"))
      return Json.map("type", "url", "url", url);
    if (!url.startsWith("data:"))
      return null;
    int semi = url.indexOf(';');
    int comma = url.indexOf(',');
    if (semi < 0 || comma < 0)
      return null;
    return Json.map("type", "base64",
        "media_type", url.substring(5, semi),
        "data", url.substring(comma + 1));
  }

  /** OpenAI content (string or parts) -> plain text. */
  public static String openaiContentToText(Object content)
  {
    if (content instanceof String s)
      return s;
    StringBuilder sb = new StringBuilder();
    for (Map<String, Object> part : Json.arrOfObj(content))
      if ("text".equals(Json.str(part, "type", "")))
        sb.append(Json.str(part, "text", ""));
    return sb.toString();
  }

  // =========================================================================
  // Anthropic -> OpenAI (responses, for anthropic upstream proxies)
  // =========================================================================

  public static Map<String, Object> anthropicRespToOpenai(Map<String, Object> resp, String model)
  {
    StringBuilder text = new StringBuilder();
    List<Object> toolCalls = new ArrayList<>();
    for (Map<String, Object> block : Json.arrOfObj(resp.get("content")))
    {
      String type = Json.str(block, "type", "");
      if ("text".equals(type))
        text.append(Json.str(block, "text", ""));
      else if ("tool_use".equals(type))
        toolCalls.add(Json.map("id", Json.str(block, "id", "call_0"), "type", "function",
            "function", Json.map("name", Json.str(block, "name", ""),
                "arguments", Json.write(Json.obj(block.get("input"))))));
    }
    Map<String, Object> message = Json.map("role", "assistant", "content", text.toString());
    if (!toolCalls.isEmpty())
      message.put("tool_calls", toolCalls);
    Map<String, Object> usage = Json.obj(resp.get("usage"));
    return Json.map(
        "id", Json.str(resp, "id", "chatcmpl-hemera"),
        "object", "chat.completion",
        "created", System.currentTimeMillis() / 1000,
        "model", model,
        "choices", List.of(Json.map("index", 0, "message", message,
            "finish_reason", finishFromAnthropicStop(Json.str(resp, "stop_reason", null)))),
        "usage", Json.map(
            "prompt_tokens", Json.num(usage, "input_tokens", 0),
            "completion_tokens", Json.num(usage, "output_tokens", 0),
            "total_tokens", Json.num(usage, "input_tokens", 0) + Json.num(usage, "output_tokens", 0)));
  }
}
