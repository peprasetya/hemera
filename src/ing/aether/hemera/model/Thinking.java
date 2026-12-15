package ing.aether.hemera.model;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ing.aether.hemera.config.Config;
import ing.aether.hemera.json.Json;

/**
 * What a chat model's thinking can be set to, read from its chat template, the one place each
 * family spells it out: Qwen4 checks {@code reasoning_effort} against a list of words, Inkling maps
 * words to a number between two bounds, Qwen3 and Gemma only take {@code enable_thinking}. The
 * entry's own arguments then say how the server was started (its default effort, thinking off),
 * and an entry's {@code "thinking"} object overrides whatever was read ({@code false} hides it).
 *
 * <p>The result, as clients see it:
 * <pre>
 * { "on": true,                              // thinks when the request says nothing
 *   "efforts": ["xhigh","high","low","off"], // words reasoning_effort takes, when it takes words
 *   "range": [0.0, 0.99],                    // numbers reasoning_effort takes, when it takes numbers
 *   "default": "high",                       // the effort used when the request names none
 *   "switch": true }                         // enable_thinking turns it on and off (Ollama's think)
 * </pre>
 */
public final class Thinking
{
  private static final Pattern EFFORT_TUPLE = Pattern.compile("reasoning_effort\\s+not\\s+in\\s+\\(([^)]*)\\)");
  private static final Pattern EFFORT_DICT = Pattern.compile("set\\s+\\w*effort\\w*\\s*=\\s*\\{([^}]*)\\}");
  private static final Pattern QUOTED = Pattern.compile("['\"]([^'\"]+)['\"]");
  private static final Pattern DICT_KEY = Pattern.compile("['\"]([^'\"]+)['\"]\\s*:");
  private static final Pattern RANGE_MESSAGE = Pattern.compile("reasoning_effort must be in \\[\\s*([0-9.]+)\\s*,\\s*([0-9.]+)\\s*\\]");
  private static final Pattern RANGE_CHECK = Pattern.compile("(\\w+)\\s*<\\s*([0-9.]+)\\s+or\\s+\\1\\s*>\\s*([0-9.]+)");
  private static final Pattern DEFAULT_FILTER = Pattern.compile("reasoning_effort\\s*\\|\\s*default\\(\\s*['\"]([^'\"]+)['\"]");
  private static final Pattern DEFAULT_ELSE = Pattern.compile(
      "reasoning_effort\\s+if\\s+reasoning_effort\\b[^%}]*?\\belse\\s+(?:['\"]([^'\"]+)['\"]|([0-9.]+))");
  // thinking only when a request asks for it: Gemma's "enable_thinking is defined and
  // enable_thinking" and "enable_thinking | default(false)"; Qwen3's "... and enable_thinking is
  // false" is the opposite, so a comparison right after does not count
  private static final Pattern OFF_UNLESS_ASKED = Pattern.compile(
      "enable_thinking\\s*\\|\\s*default\\(\\s*false|enable_thinking\\s+is\\s+defined\\s+and\\s+enable_thinking(?!\\s*(?:is\\b|==|!=|\\w))");

  private Thinking()
  {
  }

  /** What the template lets a request set, or null when it says nothing about thinking. */
  public static Map<String, Object> fromTemplate(String template)
  {
    if (template == null || template.isEmpty())
      return null;
    boolean effort = template.contains("reasoning_effort");
    boolean toggle = template.contains("enable_thinking");
    if (!effort && !toggle)
      return null;
    Map<String, Object> t = new LinkedHashMap<>();
    if (effort)
    {
      List<Object> words = new ArrayList<>();
      Matcher tuple = EFFORT_TUPLE.matcher(template);
      Matcher dict = EFFORT_DICT.matcher(template);
      if (tuple.find())
        addAll(words, QUOTED.matcher(tuple.group(1)));
      else if (dict.find())
        addAll(words, DICT_KEY.matcher(dict.group(1)));
      if (!words.isEmpty())
        t.put("efforts", words);
      // the bounds a number is checked against: the error message, else the comparison itself
      // (only where the template turns the effort into a number)
      Matcher range = RANGE_MESSAGE.matcher(template);
      boolean found = range.find();
      if (!found && template.contains("| float"))
      {
        range = RANGE_CHECK.matcher(template);
        found = range.find();
      }
      if (found)
      {
        int g = range.groupCount();
        t.put("range", List.of(Double.parseDouble(range.group(g - 1)), Double.parseDouble(range.group(g))));
      }
      Matcher def = DEFAULT_FILTER.matcher(template);
      if (def.find())
        t.put("default", def.group(1));
      else
      {
        def = DEFAULT_ELSE.matcher(template);
        if (def.find())
          t.put("default", def.group(1) != null ? def.group(1) : number(def.group(2)));
      }
    }
    if (!t.containsKey("efforts") && !t.containsKey("range") && !toggle)
      return null; // names reasoning_effort only in passing
    t.put("on", !OFF_UNLESS_ASKED.matcher(template).find() && !"off".equals(t.get("default")));
    t.put("switch", toggle);
    return order(t);
  }

  /**
   * A configured model's thinking: its template's (the GGUF's, or the file --chat-template-file
   * names), adjusted for how the entry starts the server, then the entry's own "thinking" object.
   * Null for models that don't think, embedding models included.
   */
  public static Map<String, Object> forModel(Map<String, Object> model, Map<String, Object> meta)
  {
    Object override = model.get("thinking");
    if (Boolean.FALSE.equals(override))
      return null;
    List<String> args = Json.strList(model, "args");
    if (args.contains("--embedding") || args.contains("--embeddings") || Boolean.TRUE.equals(meta.get("hemera.embedding")))
      return null;
    Map<String, Object> t = null;
    String file = after(args, "--chat-template-file");
    if (file != null)
    {
      try
      {
        t = fromTemplate(Files.readString(Path.of(Config.expandUser(file))));
      }
      catch (Exception ignored)
      {
      }
    }
    else if (meta.get("hemera.thinking") instanceof Map<?, ?> m)
      t = copy(m);
    if (t != null)
      applyArgs(t, args);
    if (override instanceof Map<?, ?> o)
    {
      if (t == null)
        t = new LinkedHashMap<>(Map.of("on", true, "switch", false));
      for (Map.Entry<?, ?> e : o.entrySet())
        t.put(String.valueOf(e.getKey()), e.getValue());
    }
    return t == null ? null : order(t);
  }

  /** How llama-server was told to start: its default effort, thinking on or off. */
  private static void applyArgs(Map<String, Object> t, List<String> args)
  {
    String effort = after(args, "--reasoning-effort");
    if (effort != null)
      setDefault(t, effort);
    String reasoning = after(args, "--reasoning");
    if ("off".equals(reasoning))
      t.put("on", false);
    else if ("on".equals(reasoning))
      t.put("on", true);
    if ("0".equals(after(args, "--reasoning-budget")))
      t.put("on", false);
    String kwargs = after(args, "--chat-template-kwargs");
    if (kwargs != null)
    {
      try
      {
        Map<String, Object> k = Json.parseObj(kwargs);
        if (k.get("enable_thinking") instanceof Boolean b)
          t.put("on", b);
        if (k.get("reasoning_effort") != null)
          setDefault(t, String.valueOf(k.get("reasoning_effort")));
      }
      catch (Exception ignored)
      {
      }
    }
  }

  private static void setDefault(Map<String, Object> t, String effort)
  {
    t.put("default", effort.matches("[0-9.]+") ? number(effort) : effort);
    if ("off".equals(effort))
      t.put("on", false);
  }

  private static void addAll(List<Object> out, Matcher m)
  {
    while (m.find())
      if (!out.contains(m.group(1)))
        out.add(m.group(1));
  }

  private static Object number(String s)
  {
    try
    {
      return Double.parseDouble(s);
    }
    catch (NumberFormatException e)
    {
      return s;
    }
  }

  private static String after(List<String> args, String flag)
  {
    for (int i = 0; i < args.size() - 1; i++)
      if (flag.equals(args.get(i)))
        return args.get(i + 1);
    return null;
  }

  private static Map<String, Object> copy(Map<?, ?> m)
  {
    Map<String, Object> out = new LinkedHashMap<>();
    for (Map.Entry<?, ?> e : m.entrySet())
      out.put(String.valueOf(e.getKey()), e.getValue() instanceof List<?> l ? new ArrayList<Object>(l) : e.getValue());
    return out;
  }

  /** The keys in the order the docs give them. */
  private static Map<String, Object> order(Map<String, Object> t)
  {
    Map<String, Object> out = new LinkedHashMap<>();
    for (String k : List.of("on", "efforts", "range", "default", "switch"))
      if (t.containsKey(k))
        out.put(k, t.get(k));
    t.forEach(out::putIfAbsent);
    return out;
  }
}
