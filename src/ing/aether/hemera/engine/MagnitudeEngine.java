package ing.aether.hemera.engine;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import ing.aether.hemera.Log;
import ing.aether.hemera.config.Config;
import ing.aether.hemera.http.HttpError;
import ing.aether.hemera.json.Json;

/**
 * Magnitude's bare inference engine (magnitude-inference), run by hemera without Magnitude's CLI
 * and service. It does not take a model on its command line: it is given a folder to look in, and
 * once it answers /health, hemera finds the model's id among what it found, sets the context and
 * drafter, asks it how much memory loading will take (making room for that), and asks it to load.
 *
 * <p>A model entry's args take two of llama-server's spellings: {@code -c N} (or {@code --ctx-size})
 * for the context, which must be one of the engine's rungs (32768, 65536, ...; without it the
 * engine picks the largest that fits, up to the model's whole context), and {@code --drafter
 * auto|none} for speculative decoding.
 */
public final class MagnitudeEngine
{
  private static final HttpClient HC = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  private MagnitudeEngine()
  {
  }

  /** The command line: serve on the port, find models where the generated config says. */
  static List<String> command(Config cfg, Map<String, Object> engineCfg, String name, Path bin, int port, String file)
      throws IOException, InterruptedException
  {
    if (file.isEmpty())
      throw new HttpError(400, "model '" + name + "' needs a \"file\": the model's GGUF (its first part, if split)");
    Path root = bin.getParent().getParent();
    Path installation = root.resolve("installation.json");
    if (!Files.isRegularFile(installation))
      EngineDownloader.writeMagnitudeInstallation(bin, root);
    Path store = cfg.resolve(Json.str(engineCfg, "modelStore", "magnitude/store"));
    Path cache = cfg.resolve(Json.str(engineCfg, "cacheDir", "magnitude/cache"));
    Files.createDirectories(store);
    Files.createDirectories(cache);
    // only the model's own folder: the engine would otherwise also look through the Hugging Face,
    // LM Studio, llama.cpp and ollama caches of whoever runs it
    Path conf = cfg.home.resolve("run").resolve(name.replaceAll("[^A-Za-z0-9._-]", "_") + ".magnitude.json");
    Files.createDirectories(conf.getParent());
    Files.writeString(conf, Json.writePretty(Json.map(
        "roots", List.of(Json.map("enabled", true, "kind", "Folder",
            "path", Path.of(file).toAbsolutePath().getParent().toString())),
        "added", List.of(), "hidden", List.of(), "contexts", List.of(), "drafters", List.of())));
    List<String> cmd = new ArrayList<>();
    // The engine quits when hemera does (its stdin closes), rather than holding its memory with
    // nobody to stop it, but only as the leader of its own process group: setsid makes it that,
    // exec'ing in place, so the process hemera started is still the engine.
    Path setsid = Path.of("/usr/bin/setsid");
    boolean lead = Files.isExecutable(setsid);
    if (lead)
      cmd.add(setsid.toString());
    cmd.addAll(List.of(bin.toString(), "serve",
        "--bind", "127.0.0.1:" + port,
        "--instance-id", name));
    if (lead)
      cmd.add("--exit-on-stdin-eof");
    cmd.addAll(List.of(
        "--installation", installation.toString(),
        "--model-store", store.toString(),
        "--cache-root", cache.toString(),
        "--local-models-config", conf.toString(),
        // hemera's keepAliveSeconds decides when the model goes; the engine's own idle clock
        // (60 minutes by default) would drop it regardless, and hemera would then stop the engine
        "--model-idle-timeout-minutes", "never"));
    return cmd;
  }

  /**
   * After /health answers: load the model and wait until it serves. {@code makeRoom} is handed the
   * model's name and the bytes the engine says loading takes.
   * <p>
   * The engine may hold at most {@link #ceilingMB} of memory; what does not fit stays on disk and is
   * read as it is needed, so a model larger than that still loads, only slower.
   */
  static void load(Instance instance, Map<String, Object> engineCfg, Map<String, Object> model, String file,
      long deadline, BiConsumer<String, Long> makeRoom) throws Exception
  {
    String base = "http://127.0.0.1:" + instance.port;
    long ceiling = ceilingMB(engineCfg, model);
    if (ceiling > 0)
    {
      Reply lim = send("PUT", base + "/api/v1/hardware/memory-limits",
          Json.map("host", Json.map("maxBytes", ceiling << 20)));
      if (lim.status / 100 != 2)
        throw new HttpError(500, "magnitude refused a memory ceiling of " + ceiling + " MB for '"
            + instance.name + "': " + errorOf(lim.body));
    }
    String id = findModel(base, file, deadline);
    List<String> args = Json.strList(model, "args");
    String ctx = argAfter(args, "-c", "--ctx-size");
    String drafter = argAfter(args, "--drafter", null);

    Map<String, Object> conf = get(base + "/api/v1/local-models/configuration");
    conf.put("contexts", ctx == null ? List.of() : List.of(Json.map("modelId", id,
        "context", Json.map("_tag", "Fixed", "tokens", Long.parseLong(ctx)))));
    if (drafter != null && !List.of("auto", "none").contains(drafter))
      throw new HttpError(400, "model '" + instance.name + "': --drafter takes auto or none, not " + drafter);
    conf.put("drafters", "none".equals(drafter)
        ? List.of(Json.map("modelId", id, "drafter", Json.map("_tag", "None"))) : List.of());
    Reply set = send("PUT", base + "/api/v1/local-models/configuration", conf);
    if (set.status / 100 != 2)
      throw new HttpError(400, "magnitude refused the settings for '" + instance.name + "': " + errorOf(set.body));

    // the engine prices a load by measuring this machine first; until it has, the plan is "pending"
    Map<String, Object> plan;
    while (true)
    {
      Reply r = send("POST", base + "/api/v1/models/" + id + "/load-plan", Json.map());
      if (r.status / 100 == 2)
      {
        plan = Json.parseObj(r.body);
        break;
      }
      if (!r.body.contains("prices_pending"))
        throw new HttpError(500, "magnitude cannot load '" + instance.name + "': " + errorOf(r.body));
      pause(deadline, instance, 2000);
    }
    long need = Json.num(plan, "requiredMemoryBytes", 0);
    Log.info("instance", "'" + instance.name + "' (magnitude " + id + ") needs " + need / (1L << 20)
        + " MB at " + Json.num(plan, "contextWindowTokens", 0) + " tokens of context");
    if (Json.num(model, "memoryMB", 0) <= 0)
      makeRoom.accept(instance.name, need);

    Reply r = send("POST", base + "/api/v1/instances", Json.map("modelId", id));
    if (r.status / 100 != 2)
      throw new HttpError(500, "magnitude would not load '" + instance.name + "': " + errorOf(r.body));
    String engineInstance = Json.str(Json.parseObj(r.body), "id", "");
    while (true)
    {
      Map<String, Object> state = get(base + "/api/v1/instances/" + engineInstance);
      Map<String, Object> lifecycle = Json.obj(state.get("lifecycle"));
      String tag = Json.str(lifecycle, "_tag", "");
      if ("Ready".equals(tag))
        break;
      if ("Stopped".equals(tag) || "Stopping".equals(tag))
        throw new HttpError(500, "magnitude stopped loading '" + instance.name + "': " + Json.write(lifecycle));
      pause(deadline, instance, 1000);
    }
    instance.upstreamModel = id;
    instance.engineMemory = () -> allocated(base + "/api/v1/instances/" + engineInstance);
    instance.engineServes = () -> serves(base, engineInstance);
  }

  /**
   * False once the engine has let the model go while running on: it unloads it, for one, when its
   * memory ceiling is lowered below what the model holds. True while it cannot be asked.
   */
  private static boolean serves(String base, String engineInstance)
  {
    try
    {
      for (Map<String, Object> i : Json.arrOfObj(get(base + "/api/v1/instances").get("instances")))
        if (engineInstance.equals(Json.str(i, "id", "")))
          return !List.of("Stopped", "Stopping").contains(Json.str(Json.obj(i.get("lifecycle")), "_tag", ""));
      return false;
    }
    catch (Exception e)
    {
      return true;
    }
  }

  /**
   * The most memory, in MB, the engine may hold for this model: the model's {@code memoryMB}, else the
   * engine's (30720 by default), 0 for no ceiling.
   */
  static long ceilingMB(Map<String, Object> engineCfg, Map<String, Object> model)
  {
    long m = Json.num(model, "memoryMB", 0);
    return m > 0 ? m : Json.num(engineCfg, "memoryMB", 0);
  }

  /** The model id the engine gave the file, once it has looked through the folder. */
  private static String findModel(String base, String file, long deadline) throws Exception
  {
    Path want = Path.of(file).toAbsolutePath().normalize();
    while (true)
    {
      Map<String, Object> list = get(base + "/api/v1/local-models");
      for (Map<String, Object> m : Json.arrOfObj(list.get("models")))
        for (Map<String, Object> f : Json.arrOfObj(m.get("files")))
          if (Path.of(Json.str(f, "path", "")).toAbsolutePath().normalize().equals(want))
            return Json.str(m, "modelId", "");
      if (Json.bool(list, "reconciliationComplete", false))
      {
        for (Map<String, Object> u : Json.arrOfObj(list.get("unsupported")))
          if (Json.write(u).contains(want.getFileName().toString()))
            throw new HttpError(400, "magnitude cannot run " + want.getFileName() + ": " + Json.write(u));
        throw new HttpError(400, "magnitude did not find a model in " + want
            + " (it reads GGUF mixture-of-experts models it supports; see its /api/v1/local-models)");
      }
      if (System.currentTimeMillis() > deadline)
        throw new HttpError(500, "magnitude took too long to look through " + want.getParent());
      Thread.sleep(500);
    }
  }

  /** What the engine says the loaded model holds: weights, context and working memory, in bytes. */
  private static long allocated(String url)
  {
    try
    {
      Map<String, Object> alloc = Json.obj(Json.obj(get(url).get("lifecycle")).get("allocation"));
      long sum = 0;
      for (Map<String, Object> d : Json.arrOfObj(alloc.get("memoryDomains")))
        sum += Json.num(d, "modelBytes", 0) + Json.num(d, "contextBytes", 0)
            + Json.num(d, "computeBytes", 0) + Json.num(d, "auxiliaryBytes", 0);
      return sum;
    }
    catch (Exception e)
    {
      return 0;
    }
  }

  private static String argAfter(List<String> args, String flag, String alt)
  {
    for (int i = 0; i + 1 < args.size(); i++)
      if (args.get(i).equals(flag) || args.get(i).equals(alt))
        return args.get(i + 1);
    return null;
  }

  private static void pause(long deadline, Instance instance, long ms) throws InterruptedException
  {
    if (instance.cancelled)
      throw new HttpError(499, "loading '" + instance.name + "' was stopped");
    if (!instance.alive())
      throw new HttpError(500, "magnitude exited while loading '" + instance.name + "'. Recent output:\n"
          + String.join("\n", instance.recentOutput()));
    if (System.currentTimeMillis() > deadline)
      throw new HttpError(500, "timeout waiting for magnitude to load '" + instance.name
          + "' (adjust loadTimeoutSeconds in hemera.json; its first load tunes kernels for this GPU)");
    Thread.sleep(ms);
  }

  private static String errorOf(String body)
  {
    try
    {
      Map<String, Object> err = Json.obj(Json.parseObj(body).get("error"));
      if (!err.isEmpty())
        return Json.str(err, "message", body);
    }
    catch (RuntimeException ignored)
    {
    }
    return body;
  }

  private record Reply(int status, String body)
  {
  }

  private static Map<String, Object> get(String url) throws IOException, InterruptedException
  {
    HttpResponse<String> resp = HC.send(HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
    if (resp.statusCode() / 100 != 2)
      throw new HttpError(500, "magnitude answered " + resp.statusCode() + " for " + url + ": " + errorOf(resp.body()));
    return Json.parseObj(resp.body());
  }

  private static Reply send(String method, String url, Map<String, Object> body) throws IOException, InterruptedException
  {
    HttpResponse<String> resp = HC.send(HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofMinutes(5))
        .header("Content-Type", "application/json")
        .method(method, HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8))
        .build(), HttpResponse.BodyHandlers.ofString());
    return new Reply(resp.statusCode(), resp.body());
  }
}
