package ing.aether.hemera.engine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import ing.aether.hemera.config.Config;
import ing.aether.hemera.http.HttpError;
import ing.aether.hemera.json.Json;

/** Resolves which installed binary a configured model uses, and the reverse cross-reference. */
public final class Engines
{
  private static final java.util.regex.Pattern FIRST_NUMBER = java.util.regex.Pattern.compile("\\d+");

  /**
   * "b10254" -> 10254, "master-897-ac45422" -> 897, for natural version ordering. Only the first
   * run of digits counts: stable-diffusion.cpp tags end in a commit hash, whose digits would
   * otherwise be glued on and make an older build sort as newer.
   */
  public static long versionKey(String tag)
  {
    String t = tag == null ? "" : tag;
    // a dotted version (Magnitude's "0.3.25") orders part by part, so 0.3.25 comes after 0.3.9
    java.util.regex.Matcher dotted = DOTTED.matcher(t);
    if (dotted.find())
    {
      long key = 0;
      for (int g = 1; g <= 3; g++)
        key = key * 100_000 + (dotted.group(g) == null ? 0 : Math.min(99_999, Long.parseLong(dotted.group(g))));
      return key;
    }
    java.util.regex.Matcher m = FIRST_NUMBER.matcher(t);
    try
    {
      return m.find() ? Long.parseLong(m.group()) : 0;
    }
    catch (NumberFormatException e)
    {
      return 0;
    }
  }

  private static final java.util.regex.Pattern DOTTED =
      java.util.regex.Pattern.compile("^v?(\\d{1,5})\\.(\\d{1,5})(?:\\.(\\d{1,5}))?$");

  /**
   * The version a release is installed under. Most tags are one already ("b13098"); a tag that
   * names its package ("@magnitudedev/cli@0.3.25") keeps only what follows the last '@', since
   * its slash would otherwise become a directory.
   */
  public static String versionOfTag(String tag)
  {
    String v = tag.contains("@") ? tag.substring(tag.lastIndexOf('@') + 1) : tag;
    return v.replaceAll("[^A-Za-z0-9._+-]", "_");
  }

  /**
   * Find the installed entry a model resolves to.
   * engineVersion "latest" (or empty) floats to the newest installed matching the variant;
   * engineVariant is a substring match ("rocm" matches "ubuntu-rocm-7.2-x64"), empty matches any.
   */
  public static Map<String, Object> resolve(Config cfg, Map<String, Object> model)
  {
    String engine = Json.str(model, "engine", "llama.cpp");
    String version = Json.str(model, "engineVersion", "latest");
    String variant = Json.str(model, "engineVariant", "");

    List<Map<String, Object>> candidates = new ArrayList<>();
    for (Map<String, Object> inst : cfg.installed(engine))
      if (variant.isEmpty() || Json.str(inst, "variant", "").contains(variant))
        candidates.add(inst);
    if (candidates.isEmpty())
      throw new HttpError(400, "no installed " + engine + " binary"
          + (variant.isEmpty() ? "" : " matching variant '" + variant + "'")
          + " — install one from the web UI (/configure/)");

    if (version.isEmpty() || "latest".equals(version))
    {
      candidates.sort(Comparator.comparingLong(m -> versionKey(Json.str(m, "version", ""))));
      return candidates.get(candidates.size() - 1);
    }
    for (Map<String, Object> inst : candidates)
      if (version.equals(Json.str(inst, "version", "")))
        return inst;
    throw new HttpError(400, "engine " + engine + " version '" + version + "'"
        + (variant.isEmpty() ? "" : " variant '" + variant + "'") + " is not installed");
  }

  /** True when this engine is run from a manually configured binary (e.g. ds4), not a managed install. */
  public static boolean isManualBinary(Config cfg, String engine)
  {
    return !Json.str(cfg.engine(engine), "binaryPath", "").isEmpty();
  }

  /**
   * How hemera builds an engine's command line: "llama" (llama-server and forks: --host/--port,
   * -m, --mmproj), "sd" (stable-diffusion.cpp's sd-server: --listen-ip/--listen-port,
   * --diffusion-model, --vae, --llm, ...), "whisper" (whisper.cpp's whisper-server: --host/--port,
   * -m), "audiocpp" (audio.cpp's audiocpp_server: a generated --config naming the model),
   * "magnitude" (magnitude-inference: a generated models config, then loaded through its API) or "custom"
   * (only the configured args). An explicit "argStyle" on the engine wins;
   * otherwise it is recognised from the server binary's name.
   */
  public static String argStyle(Config cfg, String engine)
  {
    Map<String, Object> e = cfg.engine(engine);
    String explicit = Json.str(e, "argStyle", "");
    if (!explicit.isEmpty())
      return explicit;
    String bin = isManualBinary(cfg, engine)
        ? java.nio.file.Path.of(Json.str(e, "binaryPath", "")).getFileName().toString()
        : Json.str(e, "serverBin", "llama-server");
    if (bin.contains("sd-server"))
      return "sd";
    if (bin.contains("whisper-server"))
      return "whisper";
    if (bin.contains("audiocpp_server"))
      return "audiocpp";
    if (bin.contains("magnitude-inference"))
      return "magnitude";
    if (bin.contains("llama-server"))
      return "llama";
    return "custom";
  }

  /** An image model is one served by an sd.cpp-style engine. */
  public static boolean isImageModel(Config cfg, Map<String, Object> model)
  {
    return "sd".equals(argStyle(cfg, Json.str(model, "engine", "llama.cpp")));
  }

  /** A speech-recognition model is one served by a whisper.cpp-style engine. */
  public static boolean isTranscriptionModel(Config cfg, Map<String, Object> model)
  {
    return "whisper".equals(argStyle(cfg, Json.str(model, "engine", "llama.cpp")));
  }

  /** A speech-synthesis model is a text-to-speech entry on an audio.cpp-style engine. */
  public static boolean isSpeechModel(Config cfg, Map<String, Object> model)
  {
    return "audiocpp".equals(argStyle(cfg, Json.str(model, "engine", "llama.cpp")))
        && "tts".equals(Json.str(model, "task", "tts"));
  }

  /** A speaker-separation model: who spoke when, on an audio.cpp-style engine. */
  public static boolean isDiarizationModel(Config cfg, Map<String, Object> model)
  {
    return "audiocpp".equals(argStyle(cfg, Json.str(model, "engine", "llama.cpp")))
        && "diar".equals(Json.str(model, "task", "tts"));
  }

  /** A voice-conversion model: speech in, the same speech in another voice out. */
  public static boolean isVoiceChangerModel(Config cfg, Map<String, Object> model)
  {
    return "audiocpp".equals(argStyle(cfg, Json.str(model, "engine", "llama.cpp")))
        && "vc".equals(Json.str(model, "task", "tts"));
  }

  /** A text-recognition model: reads text in pictures, with where it is; its entry says "task": "ocr". */
  public static boolean isOcrModel(Config cfg, Map<String, Object> model)
  {
    return "ocr".equals(Json.str(model, "task", ""));
  }

  /** A text-to-motion model: words in, a person's whole-body motion out; its entry says "task": "motion". */
  public static boolean isMotionModel(Config cfg, Map<String, Object> model)
  {
    return "motion".equals(Json.str(model, "task", ""));
  }

  /**
   * Whether an engine holds memory on the GPU. Not when its engine or model entry says
   * "gpu": false, nor when its arguments say --backend npu or cpu.
   */
  public static boolean usesGpu(Config cfg, Map<String, Object> model)
  {
    Map<String, Object> engine = cfg.engine(Json.str(model, "engine", ""));
    if (!Json.bool(model, "gpu", Json.bool(engine, "gpu", true)))
      return false;
    List<String> args = new java.util.ArrayList<>(Json.strList(engine, "defaultArgs"));
    args.addAll(Json.strList(model, "args"));
    int at = args.lastIndexOf("--backend");
    return at < 0 || at + 1 >= args.size() || !List.of("npu", "cpu").contains(args.get(at + 1));
  }

  /** Refuse to route a chat/completion/embedding request to an image or speech model with a useful message. */
  public static void requireTextModel(Config cfg, Map<String, Object> model)
  {
    if (isImageModel(cfg, model))
      throw new HttpError(400, "model '" + Json.str(model, "name", "?") + "' is an image model — "
          + "use POST /v1/images/generations or /v1/images/edits");
    if (isTranscriptionModel(cfg, model))
      throw new HttpError(400, "model '" + Json.str(model, "name", "?") + "' is a speech-recognition model — "
          + "use POST /v1/audio/transcriptions or /v1/audio/translations");
    if (isSpeechModel(cfg, model))
      throw new HttpError(400, "model '" + Json.str(model, "name", "?") + "' is a text-to-speech model — "
          + "use POST /v1/audio/speech");
    if (isDiarizationModel(cfg, model))
      throw new HttpError(400, "model '" + Json.str(model, "name", "?") + "' tells speakers apart — ask a speech-"
          + "recognition model for response_format=diarized_json and hemera uses it");
    if (isVoiceChangerModel(cfg, model))
      throw new HttpError(400, "model '" + Json.str(model, "name", "?") + "' changes voices — connect to the "
          + "/v1/audio/voice-changer WebSocket");
    if (isOcrModel(cfg, model))
      throw new HttpError(400, "model '" + Json.str(model, "name", "?") + "' reads text in pictures — "
          + "use POST /v1/ocr");
    if (isMotionModel(cfg, model))
      throw new HttpError(400, "model '" + Json.str(model, "name", "?") + "' makes motion — "
          + "use POST /v1/motion/generations");
  }

  /** The speech endpoint only makes sense against a text-to-speech entry on audio.cpp. */
  public static void requireSpeechModel(Config cfg, Map<String, Object> model)
  {
    if (!isSpeechModel(cfg, model))
      throw new HttpError(400, "model '" + Json.str(model, "name", "?") + "' is not a text-to-speech model "
          + "(its engine is not audio.cpp, or its task is not tts)");
  }

  /** The audio endpoints only make sense against a whisper.cpp-style engine. */
  public static void requireTranscriptionModel(Config cfg, Map<String, Object> model)
  {
    if (!isTranscriptionModel(cfg, model))
      throw new HttpError(400, "model '" + Json.str(model, "name", "?") + "' is not a speech-recognition model "
          + "(its engine is not whisper.cpp)");
  }

  /** The reverse: the images endpoints only make sense against an sd.cpp-style engine. */
  public static void requireImageModel(Config cfg, Map<String, Object> model)
  {
    if (!isImageModel(cfg, model))
      throw new HttpError(400, "model '" + Json.str(model, "name", "?") + "' is not an image model "
          + "(its engine is not sd.cpp)");
  }

  /**
   * Cross-reference: "engine/version/variant" -> names of configured models resolving to it.
   * Models pinned to "latest" count against the binary they currently resolve to.
   */
  public static Map<String, List<String>> usage(Config cfg)
  {
    Map<String, List<String>> out = new LinkedHashMap<>();
    for (String engine : cfg.engines().keySet())
      for (Map<String, Object> inst : cfg.installed(engine))
        out.put(engine + "/" + Json.str(inst, "version", "") + "/" + Json.str(inst, "variant", ""),
            new ArrayList<>());
    for (Map<String, Object> model : cfg.models())
    {
      String engine = Json.str(model, "engine", "llama.cpp");
      if (isManualBinary(cfg, engine))
        continue;
      try
      {
        Map<String, Object> inst = resolve(cfg, model);
        String key = engine + "/" + Json.str(inst, "version", "") + "/" + Json.str(inst, "variant", "");
        out.computeIfAbsent(key, k -> new ArrayList<>()).add(Json.str(model, "name", "?"));
      }
      catch (HttpError ignored)
      {
        // model has no resolvable binary — shows up as unconfigured in the UI
      }
    }
    return out;
  }
}
