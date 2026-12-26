# Hemera

**A flexible wrapper and router for local AI engines — part of the [aether.ing](https://aether.ing) project.**

Website: **[aether.ing/hemera](https://aether.ing/hemera/)** · Docs: [aether.ing/hemera/docs](https://aether.ing/hemera/docs/) · Download:
**[hemera.jar](https://github.com/peprasetya/hemera/releases/latest/download/hemera.jar)** (latest release) ·
Client contract: [docs/media-api.md](docs/media-api.md)

## Where the idea came from

To be honest about it, the concept is not new. Two servers shaped it:

- **[Ollama](https://ollama.com)** made a local model one command away, and its API became the one
  every tool speaks. Hemera keeps that API — the `ollama` CLI works against it unchanged — along
  with loading on the first request, unloading when idle, and reading ollama's own model store.
- **[Lemonade Server](https://lemonade-server.ai)** showed that one local OpenAI-compatible server
  can sit in front of several engines, serve more than text, and treat AMD hardware, NPU included,
  as first class.

Both choose the engine build for you. Hemera wanted more flexibility than that: any release of
llama.cpp next to any other, pinned per model; several different binaries (stable-diffusion.cpp,
whisper.cpp, audio.cpp, ds4, ollama's own fork, anything you built yourself) behind the same port;
a backend chosen per model rather than per machine; a bridge to ComfyUI for the models that only
exist as workflows; and, where the OpenAI specification has no endpoint at all, one of its own —
`/v1/3d/generations` for image-to-3D.

## Why

llama.cpp moves fast. On a single day (2026-08-04) it shipped `b10253`, `b10254`, and `b10255` —
three releases, each with a dozen platform variants. That pace is a gift and a problem: new
architectures and quantizations land almost immediately, but a build that ran your model perfectly
yesterday can regress today, and every distro package trails weeks behind.

Most wrappers pin one binary and hide it. Hemera does the opposite:

- **Every release stays available.** Binaries install side by side under
  `binary/llama.cpp/<version>/<variant>/`. Updating never removes what worked — pin a model back to
  an older build in one click when a new one misbehaves.
- **Multiple backends at once.** Keep ROCm and Vulkan (or CUDA, SYCL, CPU) installed together and
  choose per model, not per machine.
- **Routing is the point.** One GGUF file becomes as many named models as you want, each with its
  own context size, offload settings, chat template, and environment. Point a client at a name;
  Hemera starts the right binary with the right arguments and gets out of the way.
- **One endpoint, three dialects.** Ollama, OpenAI, and Anthropic APIs on the same port, so every
  tool in the stack — the `ollama` CLI, OpenAI SDKs, Claude Code — talks to the same models.
- **Remote models look local.** DeepSeek, OpenAI, Gemini, and Claude can be routed as ordinary
  model names alongside your local ones.
- **Not only text.** Images and video through stable-diffusion.cpp, and — by fronting a ComfyUI
  install — the image, video and 3D models that only exist as ComfyUI workflows. They are all
  just model names in the same list, each saying what it makes and which endpoint to call.

The engine layer is deliberately generic: llama.cpp and stable-diffusion.cpp are managed
release by release, [ds4](https://github.com/antirez/ds4) and other servers plug in as a binary
path, and ComfyUI is bridged rather than managed.

Hemera is a router, not an application: it has no gallery, no chat window and no viewer beyond
what configuring it needs. Applications such as [aether.ing](https://aether.ing) sit on top and
discover what a hemera server offers through its API.

Zero dependencies: no Maven, no Gradle, no frameworks, no web server library — just a JDK 21+ and
one jar of about 370 KB you can drop on any machine.

## Supported engines

| Engine | Makes | How hemera gets it | Backends | Served on |
|---|---|---|---|---|
| [llama.cpp](https://github.com/ggml-org/llama.cpp) | text, tools, reasoning, vision/audio input, embeddings | managed: every release and variant side by side | ROCm, Vulkan, CUDA, SYCL, CPU | `/v1/chat/completions` `/api/chat` `/v1/messages` `/v1/embeddings` |
| [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp) | images, edits, video | managed, like llama.cpp | Vulkan, ROCm | `/v1/images/*` `/v1/videos` |
| [Magnitude](https://github.com/magnitudedev/magnitude)'s `magnitude-inference` | text from mixture-of-experts models, in less memory | managed, like llama.cpp | Vulkan, CUDA | `/v1/chat/completions` `/api/chat` `/api/generate` |
| [whisper.cpp](https://github.com/ggml-org/whisper.cpp) `whisper-server` | transcription, translation, live dictation | `binaryPath` (build with `-DGGML_VULKAN=ON`) | Vulkan, CPU | `/v1/audio/transcriptions` `/v1/audio/translations` `/v1/realtime` |
| [audio.cpp](https://github.com/0xShug0/audio.cpp) `audiocpp_server`; on the NPU, our fork [hemera-audio.cpp](https://github.com/peprasetya/hemera-audio.cpp) | text to speech, diarization, voice conversion | `binaryPath` (you build it) | Vulkan, CPU; XDNA NPU with the fork | `/v1/audio/speech` `/v1/audio/voices` `/v1/audio/voice-changer` |
| [hemera-ocr-server](https://github.com/peprasetya/hemera-ocr-server) (PaddleOCR models on ONNX Runtime) | text in pictures, with positions | `binaryPath` (a Python venv), `"task": "ocr"` | CPU | `/v1/ocr` |
| [hemera-motion-server](https://github.com/peprasetya/hemera-motion-server) (Tencent's [HY-Motion 1.0](https://github.com/Tencent-Hunyuan/HY-Motion-1.0) in PyTorch) | a person's whole-body motion from words, as JSON, glTF or BVH | `binaryPath` (a Python venv), `"task": "motion"` | ROCm, CUDA | `/v1/motion/generations` |
| ollama's bundled `llama-server` | models upstream llama.cpp rejects yet, embedded vision towers | `binaryPath` + `libraryPaths` | ROCm, Vulkan, CUDA | as llama.cpp |
| [ds4](https://github.com/antirez/ds4), any OpenAI-style server | whatever it serves | **Add engine** / `binaryPath` | your build | as llama.cpp |
| [ComfyUI](https://github.com/comfyanonymous/ComfyUI) | image, video and 3D workflows | bridged, not managed | whatever it runs on | `/v1/images/*` `/v1/videos` `/v1/3d/generations` |
| remote providers | DeepSeek, OpenAI, Gemini, Claude | `proxies`, `type` `openai` or `anthropic` | — | all three dialects |

Each is described in its own section below.

Every engine is a separate program: hemera starts it, passes requests and answers through, and stops
it. hemera holds no engine code of its own. Three of the engines are ours, each in its own
repository with its whole setup there:
- **[hemera-ocr-server](https://github.com/peprasetya/hemera-ocr-server):** the text in pictures.
- **[hemera-motion-server](https://github.com/peprasetya/hemera-motion-server):** motion from words.
- **[hemera-audio.cpp](https://github.com/peprasetya/hemera-audio.cpp):** audio.cpp with its large
  matrix multiplies on AMD's XDNA2 NPU.

Each README lists every download with its source, revision, size, licence and checksum, then the
Python packages or the build, and the `hemera.json` entry.

## Install

Download the jar from the [latest release](https://github.com/peprasetya/hemera/releases/latest)
and run it with any JDK 21 or newer (Linux x86-64; the reference machine is an AMD Ryzen AI Max+
395 with a Radeon 8060S, 128 GB and an XDNA NPU on Ubuntu):

```sh
mkdir -p /opt/hemera && cd /opt/hemera
curl -LO https://github.com/peprasetya/hemera/releases/latest/download/hemera.jar
java -jar hemera.jar [--home <dir>] [--port 12434] [--log info|debug|trace]
```

Then open `http://host:12434/`: install a llama.cpp release in **Engines**, add model folders in
**Directories**, configure models in **Models**. GPU runtimes (Mesa/Vulkan, ROCm, CUDA) must be
installed on the machine; hemera finds their libraries itself. ffmpeg on the PATH is optional,
for speech formats other than WAV.

Data (config `hemera.json`, engine binaries under `binary/`) lives next to the jar by default;
override with `--home` or `HEMERA_HOME`. For systemd, install [hemera.service](hemera.service) to
`/etc/systemd/system/` — logs land in `journalctl -u hemera`. That unit sets
`OOMPolicy=continue`: engines are children of hemera and share its cgroup, so without it a model
too large for RAM takes the whole gateway down with it. Hemera also marks engine processes as
preferred OOM victims, so an oversized model costs you that model rather than every loaded model.

Or build it yourself — one `javac` and one `jar` call, no build system:

```sh
./build.sh                  # -> hemera.jar (compiles into bin/, same output dir as Eclipse)
```

### Connecting clients

Hemera does not check API keys: give clients any value, and put it behind your own proxy if it
faces a network you do not trust.

```sh
OLLAMA_HOST=host:12434 ollama list                                  # Ollama CLI and clients
OPENAI_BASE_URL=http://host:12434/v1 OPENAI_API_KEY=local python app.py   # OpenAI SDKs
ANTHROPIC_BASE_URL=http://host:12434 ANTHROPIC_AUTH_TOKEN=local claude --model qwen3-coder  # Claude Code
```

## Web UI

Open `http://host:12434/` in a browser → redirected to `/configure/`. Vanilla HTML/CSS/JS, no
third-party assets, follows your OS light/dark theme, works on phone and desktop.

- **Dashboard** — running models with ports, PIDs, and stop buttons, plus anything currently
  loading and any load that failed.
- **Models** — scanned GGUF files (multi-part grouped, vision projectors paired automatically,
  ollama repositories read natively) with per-file usage cross-reference; configure one file as
  several named variants with different args, environment, and engine pins. **Load** starts a
  model immediately instead of waiting for the first API request — useful for warming a large
  model or for checking that a new configuration actually runs; the load happens in the
  background and its progress, or its error, is reported as it goes. Models found in ComfyUI
  are listed here too, read-only: there is nothing to configure about them.
- **Engines** — installed versions/variants showing which models use each binary, whether the GPU
  runtime each build needs was actually found, a GitHub release browser filtered to your tracked
  variants, download progress, and the full rollback history. **Add engine** registers a binary you
  installed yourself, such as ds4.
- **Images** — try an image model without writing a curl command: generate, edit with
  reference images, stop a generation.
- **Voices** — the voice library: listen to each recording, see whose voice it is and the consent
  it was given under, add a voice by uploading a recording, delete one, and hear any speech
  model say a sentence in any voice.
- **Directories** — model search paths, including ollama repositories, and where ComfyUI is:
  what hemera found there, which models it offers from it, and what is missing for the rest.
- **Proxies** — external providers exposed as local model names.
- **Settings** — port, log level, keep-alive, per-engine default arguments.

## Vision projectors

An `mmproj` projector only works with the model it shipped with — pairing one model's projector
with another produces garbage output. So hemera pairs them for you rather than offering a list to
choose from: a projector found in a model's own directory is attached to that model, and for
ollama models the projector layer is read from the manifest. Configuring a model shows the
detected projector with a checkbox to leave it off; there is no cross-directory picker.

Some models have no separate projector because the vision (or audio) tower is embedded in the
model file itself. Hemera detects that from the GGUF metadata and labels it, rather than implying
the model is text-only. Whether images then work depends on the engine build: upstream llama.cpp
rejects the combined file, while ollama's fork loads it when `file` and `mmproj` point at the same
path — see Custom engines.

## Mixture-of-experts models on Magnitude

[Magnitude](https://github.com/magnitudedev/magnitude)'s engine keeps in memory what a
mixture-of-experts model's tokens need and reads the rest from the model file: Qwen4 35B-A3B at
Q4_K_M and 32K context holds about 25 GB on it, against about 50 GB in llama-server at 262K.
hemera installs it like llama.cpp — **Check releases** on the `magnitude` engine in the Engines tab
— and runs the bare engine, without Magnitude's CLI or background service. A model on it:

```json
{ "name": "qwen4:magnitude", "engine": "magnitude",
  "file": "/models/Qwen4-35B-A3B-Q4_K_M-00001-of-00002.gguf",
  "args": ["-c", "32768", "--drafter", "auto"] }
```

`file` is the GGUF (its first part, if split); the engine looks only in that file's folder. Its
`args` are not flags but settings hemera hands the engine's API: `-c` is the context, one of the
engine's steps (32768, 65536, 131072, ...; leave it out and the engine takes the largest that fits,
up to the model's whole context, which can cost much more memory), and `--drafter` is `auto` (the
engine may download a speculative-decoding drafter) or `none`. Once the engine is up, hemera asks
it what loading will take and makes room for exactly that, so `memoryMB` is not needed. The
engine's first load of a model tunes its kernels for the GPU and takes minutes; the tuned kernels
are kept in the engine's `cacheDir`. Drafters it downloads go to its `modelStore`. Both default to
`magnitude/` under hemera's home; point them at a bigger disk in the engine's settings:

```json
"magnitude": { "modelStore": "/data/magnitude/store", "cacheDir": "/data/magnitude/cache" }
```

Each Magnitude model may hold at most 30 GB (`memoryMB` 30720 on the `magnitude` engine; a model's
own `memoryMB` overrides it). What does not fit stays in the file and is read as tokens need it, so a
model larger than its ceiling still loads, only slower, and leaves the rest of memory to other models.
On a Strix Halo, Qwen3.8 Flash-Next at UD-Q4_K_XL (106 GB) runs at about 7.5 tok/s with 30 GB,
13 with 45 GB and 20 with 60 GB. The ceiling is set when the model loads: change it, then reload the
model (lowered under a loaded model, Magnitude drops the model, and hemera stops the engine when it
notices). Without a ceiling Magnitude can take far more GPU memory while loading than its plan says,
enough to exhaust the amdgpu driver.

hemera's `keepAliveSeconds` decides when a Magnitude model is unloaded, as for any other model:
hemera turns off the engine's own idle unloading, which would otherwise drop the model after an
hour without requests.

It serves chat only: `/v1/chat/completions`, ollama's `/api/chat`, and `/api/generate` (a prompt
is sent as one user message). It runs only the model architectures Magnitude supports.

## Custom engines

Engines with a `repo` are downloaded and version-managed by hemera. Engines with a `binaryPath`
run a binary you installed yourself — **Add engine** in the Engines tab, with a preset for
[ds4](https://github.com/antirez/ds4) (DwarfStar). Use `{port}`, `{file}` and `{mmproj}` in the
arguments and hemera substitutes them at launch:

```jsonc
"ds4": {
  "binaryPath": "binary/ds4/ds4-server",
  "healthPath": "/v1/models",
  "defaultArgs": ["--host", "127.0.0.1", "--port", "{port}", "-m", "{file}"]
}
```

Runtime library detection applies to these too, so a self-installed engine gets the same
ROCm/CUDA handling as a managed one. Any binary whose name contains `llama-server` is driven in
llama.cpp style — `-m` and `--mmproj` are supplied automatically — which the `argStyle` key can
override.

That covers a useful case: **ollama's bundled fork**. Models pulled with `ollama pull` sometimes
carry metadata upstream llama.cpp does not accept yet (`qwen3.5:9b` fails with
`qwen35.rope.dimension_sections has wrong array length`), and models whose vision tower lives
inside the model file rather than a separate projector need a runtime that understands that
layout. Registering ollama's own `llama-server` as an engine runs those models, vision included:

```jsonc
"ollama-runner": {
  "binaryPath": "/usr/local/lib/ollama/llama-server",
  "healthPath": "/health",
  "defaultArgs": ["--no-webui", "--offline", "-np", "1"],
  "libraryPaths": ["/usr/local/lib/ollama", "/usr/local/lib/ollama/rocm_v7_2"]
}
```

Point `libraryPaths` at the backend subdirectory for your GPU (`rocm_v*`, `vulkan`, `cuda_v*`).
For a model with an embedded tower, set both `file` and `mmproj` to the same path.

Ollama's backends are plugins (`libggml-hip.so`, `libggml-vulkan.so`, ...) that ggml loads with
`dlopen` at its own discretion rather than binaries linked at startup, so being on
`LD_LIBRARY_PATH` is not enough to get one picked up — without more information the process
loads fine and quietly runs on CPU. Hemera looks for a `libggml-<backend>.so` directly inside
the configured `libraryPaths` (first match wins) and points `GGML_BACKEND_PATH` at it, the same
way ollama's own launcher does.

## Finding GPU runtimes

A llama.cpp ROCm or CUDA build needs vendor libraries that are usually *not* on the default loader
path — and when they are missing the engine does not fail, it quietly runs on CPU at a fraction of
the speed. Hemera detects this instead of leaving you to guess.

Before launching an engine it reads the ELF headers of the build's own binaries to learn which
shared libraries they ask for, discards the ones the dynamic loader can already resolve, and
searches well-known runtime locations for the rest, following transitive dependencies. Whatever it
finds is added to `LD_LIBRARY_PATH` for that process only; whatever it cannot find is reported:

```
INFO  [instance] Runtime libraries for 'qwen3-coder' found in /opt/rocm/lib
WARN  [instance] 'qwen3-coder' may fall back to CPU: 3 libraries not found
                 (libamdhip64.so.7, librocblas.so.5, libhipblas.so.3) ...
```

Nothing is vendor-specific or version-specific: ROCm, CUDA, oneAPI/SYCL and OpenVINO are covered by
the same mechanism, versioned and symlinked layouts (`/opt/rocm/lib` → `core-7.14`,
`/usr/local/cuda-12.4`) are matched by glob, and a build linked against ROCm 7.2 happily uses a
ROCm 7.14 install because only the SONAME major versions have to agree. Nothing is written outside
`hemera.json` and no root is required.

The Engines tab shows the result per installed binary. To cover an unusual location, add a glob to
`librarySearchRoots` (global) or a directory to an engine's `libraryPaths` (highest priority), both
editable under Settings; `libraryAutoDetect: false` turns the search off entirely.

## APIs

| Dialect | Endpoints |
|---|---|
| Ollama | `/api/tags` `/api/ps` `/api/show` `/api/chat` `/api/generate` `/api/embed` `/api/delete` `/api/stop` `/api/version` |
| OpenAI | `/v1/models` `/v1/chat/completions` `/v1/completions` `/v1/embeddings` `/v1/images/generations` `/v1/images/edits` `/v1/videos` `/v1/audio/transcriptions` `/v1/audio/translations` `/v1/audio/speech` `/v1/realtime` (transcription) |
| hemera | `/v1/3d/generations` (OpenAI has no 3D endpoint), `/v1/audio/voices` (the voice library), `/v1/audio/voice-changer` (WebSocket); see [docs/media-api.md](docs/media-api.md). `/v1/ocr` (the text in pictures, with lines, words and characters placed); see [docs/ocr-api.md](docs/ocr-api.md). `/v1/motion/generations` (a person's motion from words, on SMPL's 22 joints); see [docs/media-api.md](docs/media-api.md) section 10 |
| Anthropic | `/v1/messages` `/v1/messages/count_tokens` |

**What is each model for?** A server now holds chat models next to image, video, 3D and speech ones, and
neither OpenAI's nor Ollama's model list has a field for that, so hemera adds one to each, in
that dialect's own style. `/v1/models` entries carry a `hemera` object — `kind` (`text`, `image`,
`video`, `3d`, `transcription`, `speech`, `voice-changer`, `diarization`), the `endpoint` to call, and for ComfyUI models their request `parameters`, enough
to generate a form. `/api/tags` and `/api/show` carry Ollama's `capabilities` list, with `image`,
`video`, `3d`, `transcription` and `speech` added to its `completion` / `tools` / `vision`: a chat client offers the models
that have `completion` and ignores the rest. Asking a model for the wrong thing is answered with
the endpoint that would have worked. [docs/media-api.md](docs/media-api.md) spells all of it out.

The ollama CLI works unchanged: `OLLAMA_HOST=host:12434 ollama list / ps / run / stop / rm`.
Unlike upstream ollama, `ollama rm` (and **Remove** in the UI) only drops the configuration —
model files are never deleted, since they are shared between configurations and expensive to
re-obtain. Deleting a file is a separate, deliberate action in the Models tab that names every
configured model it will take with it and asks you to type the filename to confirm. Files inside
an ollama repository and files outside your configured model directories can never be deleted.

Streaming, tool calling, and reasoning tokens translate across all three dialects, which is what
lets Claude Code drive a local GGUF through `/v1/messages`. Vision and other multimodal input
follow the model's own capabilities: configure an `mmproj` file and send images the ollama or
OpenAI way.

## Image generation (stable-diffusion.cpp)

The `sd.cpp` engine runs [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp)'s
`sd-server` and is managed exactly like llama.cpp — pick a release in the Engines tab. A diffusion
model is recognised by its tensor names (these GGUFs often carry no metadata at all), and the VAE
and text encoder sitting beside it in `vae/` and `text_encoders/` are offered automatically, so
configuring one is a single click from the scan list.

```bash
curl http://host:12434/v1/images/generations -H 'Content-Type: application/json' -d '{
  "model": "qwen-image-2.1", "prompt": "a lovely cat holding a sign that says hemera",
  "size": "1024x1024", "steps": 20, "seed": 7 }'
```

The reply is OpenAI-shaped: `data[].b64_json`. Editing takes one or more reference images, as
multipart (`image[]`, what the OpenAI SDKs send) or as JSON with base64/data-URL strings, which is
easier to drive from `curl`:

```bash
curl http://host:12434/v1/images/edits -H 'Content-Type: application/json' -d '{
  "model": "qwen-image-2.1", "prompt": "put the fox from the second image on the apple",
  "images": ["'"$(base64 -w0 apple.png)"'", "'"$(base64 -w0 fox.png)"'"], "size": "768x512" }'
```

Beyond the OpenAI fields (`prompt`, `n`, `size`, `output_format`, `output_compression`), hemera
accepts `steps`, `seed`, `cfg_scale`, `sampler`, `scheduler`, `negative_prompt` and `strength`,
and folds them into stable-diffusion.cpp's own `<sd_cpp_extra_args>` block — which you can still
write yourself for anything else in its
[API](https://github.com/leejet/stable-diffusion.cpp/blob/master/examples/server/api.md), LoRAs
and hires included.

Two behaviours are hemera's own, because the underlying endpoint is surprising:

- **Edits default to `strength: 1.0`.** `sd-server` makes the first upload an *init* image as well
  as a reference, so at its own default an instruction like "put the fox on the apple" comes back
  as a mild img2img redraw of the apple with the second image ignored. A full-strength denoise
  leaves the uploads as pure conditioning, which is what instruction-edit models are trained for.
  Pass `strength` yourself for classic img2img.
- **`background: "transparent"` works through the prompt.** Models such as Qwen-Image 2.1 emit an
  alpha channel because the prompt asked for it; there is no flag. Each model carries a
  `transparentPrompt` template (pre-filled for Qwen-Image, `{prompt}` marks the insertion point),
  and hemera wraps the request's text with it and forces a format that can hold alpha. Asking for
  transparency with `output_format: "jpeg"`, or on a model with no template, is an error rather
  than a silently opaque image.

Image models are refused by the chat, completion and embedding endpoints with a message pointing
at the right one, and vice versa.

### Cancelling

OpenAI's Images API has no cancel endpoint; hemera supports both ways a client can stop a
generation, and either one actually frees the GPU rather than just abandoning the wait:

- **Streaming** (`"stream": true`, the OpenAI way): the reply is a stream of
  `image_generation.completed` / `image_edit.completed` events, with a comment heartbeat every
  second while the image is drawn. Closing the stream is the cancel — hemera notices within about
  two seconds. `partial_images` is accepted but sd.cpp produces no previews, so only the finished
  image is sent.
- **Explicitly**, for clients that don't stream: name the request with an
  `X-Hemera-Request-Id: <your-id>` header (hemera generates one and returns it in the same header
  otherwise), then

  ```bash
  curl -X POST http://host:12434/hemera/api/images/cancel -H 'Content-Type: application/json' -d '{"id":"<your-id>"}'
  ```

  The cancelled request answers `409` with `"was cancelled"`. `{"model":"..."}` instead of an id
  stops whatever is generating on that model. `GET /hemera/api/images/jobs` lists what is running
  and queued.

sd-server cannot interrupt a generation over HTTP (it rejects that with 409 "cannot be interrupted
yet"), so a cancel stops the engine process. That costs little — sd.cpp loads its weights lazily
on the next image, from page cache — and hemera queues image requests itself, one per model, so
only the cancelled job is ever inside the engine: a request still waiting just leaves the queue,
and nobody else's work is lost.

### Video

Video models (LTX, Wan, ...) run on the same `sd.cpp` engine and are driven in the shape of
OpenAI's Videos API. A clip takes minutes, so it is a job rather than one long request:

```bash
curl http://host:12434/v1/videos -H 'Content-Type: application/json' -d '{
  "model": "ltx-2.5", "prompt": "a red convertible on a coastal road at sunset",
  "size": "1280x720", "seconds": 5, "steps": 8 }'          # -> {"id":"video_...","status":"queued"}
curl http://host:12434/v1/videos/video_...                  # queued | in_progress | completed | failed
curl http://host:12434/v1/videos/video_.../content -o clip.webm
curl -X DELETE http://host:12434/v1/videos/video_...        # cancel, or discard a finished one
```

`input_reference` (or `image`) is the start frame for image-to-video and `end_image` the last
one, as base64 or an uploaded file. `fps`, `frames`, `seed`, `cfg_scale`, `sampler`,
`negative_prompt` and `output_format` (`webm`, `webp`, `avi`) are accepted, and
`sd_cpp_extra_args` passes anything else in sd.cpp's native `vid_gen` schema. Finished videos
are held in memory for two hours. Jobs share the per-model queue with image requests, and
deleting a running one frees the GPU the same way cancelling an image does.

The same endpoint serves the video models ComfyUI offers (next section), which is where newer
ones run when stable-diffusion.cpp cannot load them yet. Those return `video/mp4` with a
soundtrack and report real `progress`.

## ComfyUI (image, video and 3D models)

Some models only run as a ComfyUI workflow — the 3D ones, and video models newer than
stable-diffusion.cpp supports. hemera does not replace ComfyUI for these; it fronts it. Tell it
where ComfyUI is, in the Directories tab or in `hemera.json`:

```jsonc
"comfyui": {
  "dir": "/opt/ComfyUI",            // the folder with main.py: hemera starts it when needed
  "url": "http://127.0.0.1:8188"    // or just this, for a ComfyUI that is already running somewhere
}
```

That is the whole setup for the families a recipe covers: hemera's own, yours, and ComfyUI's own
workflow templates (see *Recipes* and *Templates* below); any other model needs a recipe first, made
once from a workflow that runs it. Nothing is installed into
ComfyUI and none of its files are touched.
hemera asks it, over the same HTTP API its own page uses, which model files and which nodes it
has, and every model it knows a workflow for appears in `/v1/models` under the name of its file:

```bash
curl -s http://host:12434/v1/models | jq -r '.data[] | select(.owned_by=="comfyui") | "\(.hemera.kind)\t\(.id)"'
3d      trellis_2_bf16
3d      pixal3d_bf16
3d      hunyuan_3d_v2.1
video   ltx-2.5-dev-fp8
video   minimax_h3_bf16
image   qwen_image_fp8_e4m3fn
```

The list follows ComfyUI: drop another file into its `diffusion_models` folder (or any folder
its `extra_model_paths.yaml` names) and it is offered within half a minute; remove one and it is
gone. Image models answer on `/v1/images/generations`, video models on `/v1/videos`, exactly
like the sd.cpp ones, and 3D models on an endpoint of hemera's own:

```bash
curl http://host:12434/v1/3d/generations -F model=trellis_2_bf16 -F image=@teapot.png
                                                             # -> {"id":"3d_...","status":"queued"}
curl http://host:12434/v1/3d/generations/3d_...             # queued | in_progress (progress 0-100) | completed
curl http://host:12434/v1/3d/generations/3d_.../content -o teapot.glb
curl -X DELETE http://host:12434/v1/3d/generations/3d_...   # cancel, or discard
```

The full contract for client authors — discovery, every field, the job objects — is in
[docs/media-api.md](docs/media-api.md).

**Recipes.** What turns a file into a model is a *recipe*: a small JSON document naming the files
a family needs (by pattern, per ComfyUI folder), the request parameters and where each lands, the
workflow itself in ComfyUI's API format, and optionally `memoryMB`, what one job needs at its peak
(see memory below). Built-in recipes cover TRELLIS.2, Pixal3D,
Hunyuan3D 2.1, LTX-2.5, MiniMax H3 (plain, and turbo-merged checkpoints), Qwen-Image and
Qwen-Image 2.1 Turbo; they are the files in [resources/comfyui/](resources/comfyui/), and the jar
lists them itself, so adding one is adding a file. Recipes are managed in the Directories tab, under
*Recipes*, and nobody has to write one by hand: **New recipe** takes a workflow exported from
ComfyUI with *Save (API Format)*, reads it against what ComfyUI says about each node, and drafts the
recipe — which inputs choose model files (and the pattern that finds them, so a bf16 and an int8 of
the same family are both offered), which take the prompt, seed, steps, size or image, and which node
saves the result. The editor is a form: the model files with a live check of what they match in
ComfyUI right now, the settings a client may change (names, defaults and ranges, the ranges taken
from ComfyUI), and the result node. Any other input of any node in the workflow can be added as a
setting from a list, so nothing ComfyUI can do is out of reach; *Edit as JSON* is there for the odd
thing a form cannot say. A built-in saved in the editor is stored as your own version and **Revert**
brings the original back; **Switch off** hides a built-in without deleting it. Saving checks that the
recipe parses and that its output exists, and warns about nodes ComfyUI lacks. The same is
available over HTTP — `GET /hemera/api/comfyui/recipes`, `PUT` and `DELETE`
`/hemera/api/comfyui/recipes/{id}`, `POST …/recipes/draft` with a
workflow, `POST …/recipes/check` — and underneath it is just `<home>/comfyui/<id>.json`, so a recipe
can also be written by hand or handed to someone as a file. A model is offered only when ComfyUI has every file and node its recipe
needs; the Directories tab says what is missing otherwise.

**Templates.** ComfyUI ships its authors' workflow templates for the models it supports (the
`comfyui_workflow_templates` packages, served at `/templates/`), and each local one names the files
it needs, with their folder and download link. hemera reads them when ComfyUI or its set of nodes
changes, converts each from the editor's format into the API format — subgraphs flattened, notes,
reroutes and primitives resolved, a switch fixed in the workflow folded into the branch it selects,
widget values matched to inputs by ComfyUI's own node definitions — and drafts a recipe from it the
way *New recipe* does. Every value is checked against those definitions, and a template that does
not line up exactly is left out rather than guessed at. Only templates that can run from a request
are used: one result (image, video or 3D), at most one image in, no audio or video in, nothing that
calls a paid service. They offer the settings every client knows (prompt, negative prompt, seed,
steps, cfg, size, frames, fps, image); everything else stays as the template's authors set it, and a
3D template's sampling stages keep their own steps while one seed reaches all of them. Measured
against ComfyUI 0.42 with templates 0.11.96, 163 of the 254 local templates convert.

Template recipes come after every other recipe: they only take files no built-in or own recipe
claims, so they never change what an existing model is or how it runs. When several templates name
the same file, the one needing no picture wins for images and video, the one taking a picture for
3D, then the one ComfyUI's users run most. A template whose files or nodes are not all there leaves
the file to the next one, and to *Not recognised* with the reason if none fits. Their memory figure
is a guess (twice what the template downloads) that can only raise `comfyui.memoryMB`, never lower
it; edit the recipe to set a measured `memoryMB`. In the Directories tab they are listed under *From
ComfyUI's workflow templates*: **Edit** keeps your own version, **Switch off** hides one, and
`"comfyui": {"templates": false}` turns them all off.

Community checkpoints rarely follow a naming scheme, so a file no pattern recognises is listed
under *Not recognised*, where it can be assigned to a family by hand (stored as
`comfyui.assign: {"file.safetensors": "minimax-h3"}`) or hidden.

**Memory.** ComfyUI keeps its last models loaded. On a machine it shares with language models
that is memory they cannot use, so after `comfyui.keepAliveSeconds` (default 300, `-1` never) of
no jobs hemera asks it to unload. Results are written to `output/hemera/` and uploads to
`input/hemera/` inside ComfyUI; hemera never deletes there, so clear them out now and then.

**Image edits.** An image recipe with an `image` setting also answers `/v1/images/edits`: the
uploaded files fill `image`, `image_2` and `image_3` in order. The built-in Qwen-Image 2.1 Turbo
recipe takes up to three reference images this way.

**Hung jobs.** A healthy job reports every sampling step, so a job that ComfyUI has said nothing
about for `comfyui.stallSeconds` (default 900 for images, 1800 for video and 3D) is taken as hung:
hemera restarts ComfyUI and runs the job once more, and answers 504 if that hangs too. Each finished
job logs its longest quiet spell (`journalctl -u hemera | grep "quiet spell"`), which is the number
to set the limit from. The hung job's last output goes to the log first, as the restart clears it.
While ComfyUI is stopped its models stay listed, and the next job starts it.

**Cancelling.** A cancelled job is removed from ComfyUI's queue or interrupted. If it is still
running after `comfyui.cancelSeconds` (default 15), as a hung one will be, hemera kills ComfyUI
to free the GPU. The next job starts it again, and a job that was waiting behind the cancelled one
runs again by itself.

**Engines changing under ComfyUI.** A running ComfyUI (ROCm) has hung on its next job after a Vulkan
engine loaded or stopped, while a fresh one runs fine beside the same engines. So if any engine
started or stopped since ComfyUI's last job, hemera restarts ComfyUI before running the new one,
unless another job is in progress. That costs about 7 s, plus reloading its models if they were
still in memory.

Other keys: `python` (interpreter, when ComfyUI's virtualenv is not `venv/` or `.venv/` in or
beside its folder), `args` (extra arguments for `main.py`), `env`, `autoStart` (default `true`:
start with hemera rather than at the first request), `memoryMB` (what a job is expected to need when
its recipe does not say, default 24576; see memory below), `exclusiveGpu` (default `false`: when
`true`, every other engine is unloaded before a ComfyUI job and an idle ComfyUI is stopped before
another engine loads), `templates` (default `true`: use ComfyUI's workflow templates as recipes).

If ComfyUI dies — typically the kernel killing it when memory runs out — the Directories tab says
so, with the exit code and ComfyUI's last output, and offers **Start**; **Restart** and **Stop** are
there while it runs. The next job that needs it also starts it again by itself. These controls
work on a ComfyUI hemera started from its `dir`; one only reached by `url` has to be restarted where
it runs (`POST /hemera/api/comfyui/control` with `{"action": "start|restart|stop"}`).

## Speech recognition (whisper.cpp)

`/v1/audio/transcriptions` and `/v1/audio/translations` run on whisper.cpp's `whisper-server`,
which already takes OpenAI's form fields and answers in OpenAI's formats (`json`, `text`, `srt`,
`vtt`, `verbose_json`). hemera starts it on demand like any other engine, unloads it when idle,
and counts it in the memory guard.

whisper.cpp publishes GPU builds only for Windows, so on Linux it is built from source (cmake,
`-DGGML_VULKAN=ON`) and configured as a manual binary:

```json
"engines": { "whisper.cpp": { "binaryPath": "/path/to/whisper.cpp/build/bin/whisper-server" } },
"models": [ { "name": "whisper-large-v3-turbo", "engine": "whisper.cpp",
              "file": "/path/to/ggml-large-v3-turbo-q8_0.bin" } ]
```

A binary named `whisper-server` is recognised by its name (`"argStyle": "whisper"` otherwise).
hemera starts it with `-l auto`, so a request without `language` is detected rather than
assumed English, and with `--convert` when ffmpeg is on the PATH, so WebM, Ogg and M4A work
as well as WAV, MP3 and FLAC; either can be overridden in the model's `args`. Its `text` comes
back as one clean line, as OpenAI's does, instead of whisper's line per segment.

`/v1/realtime` (WebSocket) is the live version: OpenAI's Realtime transcription session,
audio streamed in (16-bit PCM at any rate, or telephone G.711), utterances cut at the pauses,
words sent while they are spoken and the whole text when the speaker stops — typically 0.3–0.7 s
later. The JDK's HTTP server cannot upgrade a connection to a WebSocket by itself, so hemera
answers the handshake on its raw connection; the jar's manifest opens `jdk.httpserver` for that,
which `java -jar hemera.jar` honours. Details for clients are in
[docs/media-api.md](docs/media-api.md).

Whisper's turbo models only transcribe; `/v1/audio/translations` refuses them with a pointer to
a full model. Set `"translates": true` on a model to override the guess, which goes by "turbo"
in the file name.

On the reference machine (Ryzen AI Max+ 395, Vulkan), 100 Indonesian FLEURS sentences
(21 minutes), one request per sentence:

| Model | Word errors | Speed | One utterance | Memory |
|---|---|---|---|---|
| large-v3, `-bs 5` | 7.0% | 13× realtime | 0.91 s | 3.9 GB |
| large-v3 | 7.5% | 16× | 0.77 s | 3.3 GB |
| large-v3-turbo q8_0, `-bs 5` | 8.1% | 37× | 0.33 s | 1.2 GB |
| large-v3-turbo q8_0 | 8.7% | 44× | 0.26 s | 1.0 GB |
| large-v3-turbo | 8.5% | 36× | 0.33 s | 1.7 GB |
| medium | 13.7% | 24× | 0.49 s | 1.9 GB |
| *whisperX large-v3 int8, CPU (for comparison)* | *7.0%* | *3×* | *4.1 s* | — |

Beam search (`-bs 5` in the model's args; clients cannot ask for it through OpenAI's API) is
worth its small cost. Turbo is the one for dictation and anything live; large-v3 for the last
bit of accuracy and for translation. Medium is both slower and less accurate than turbo.

## Text to speech (audio.cpp)

`/v1/audio/speech` runs on [audio.cpp](https://github.com/0xShug0/audio.cpp)'s `audiocpp_server`,
a ggml engine for dozens of speech model families (VoxCPM2, OmniVoice, Kokoro, Chatterbox,
Qwen3-TTS, ...). It reads its models from a config file rather than flags, so hemera writes one
per model under `run/` and starts the server on it. A model names its audio.cpp `family`, and
`"mode": "streaming"` for families that can stream:

```json
"engines": { "audio.cpp": { "binaryPath": "/path/to/audiocpp_server", "defaultArgs": ["--backend", "vulkan"] } },
"voicesDir": "/path/to/voices",
"models": [
  { "name": "voxcpm2", "engine": "audio.cpp", "family": "voxcpm2", "mode": "streaming",
    "file": "/path/to/VoxCPM2-GGUF/voxcpm2-q8_0.gguf", "default_request_options": { "retry_badcase": false } },
  { "name": "omnivoice", "engine": "audio.cpp", "family": "omnivoice",
    "file": "/path/to/OmniVoice-GGUF/omnivoice-q8_0.gguf", "voice": "narrator" }
]
```

`load_options`, `session_options` and `default_request_options` on a model go to audio.cpp as they
are; `voice` is the model's default voice. audio.cpp defaults to CUDA, hence `--backend`.

What hemera adds on top:

- **A voice library** (`voicesDir`, default `voices/`): `/v1/audio/voices` takes a recording, its
  transcript (written by the speech recogniser when left out) and a consent note, and any
  model can then speak in that voice by name. Requests reach audio.cpp with the recording's path
  and transcript, so no engine has to be told about new voices.
- **OpenAI's formats.** audio.cpp writes WAV; ffmpeg turns it into MP3 (OpenAI's default), Opus,
  AAC or FLAC. Raw and streamed PCM is brought to OpenAI's 24 kHz whatever the model speaks at
  (VoxCPM2: 48 kHz).
- **`instructions`** become a voice description the way each family takes one (VoxCPM2:
  parentheses before the text; OmniVoice: its `instruct` option).
- OpenAI's built-in voice names (`alloy`, ...) mean the model's default voice, since SDKs send one.

Measured on the reference machine, Vulkan, Indonesian and English, each spoken result read back
by whisper-large-v3:

| Model | License | Word errors | Speed | First streamed audio |
|---|---|---|---|---|
| VoxCPM2 Q8_0 (2.8 GB) | Apache-2.0 | 5–8% | 2.5× realtime | 0.15 s |
| OmniVoice Q8_0 (1.3 GB) | CC-BY-NC | 5–6% | 2.3–3.9× | — (answers whole) |

Most of those "errors" are the recogniser writing numbers as digits; English and Indonesian came
back word-perfect, including Indonesian–English mixtures. Latin ("Kyrie") is the weak spot.

### LLMs wait while speech is made

On one GPU under Vulkan an LLM crowds out speech almost completely. Measured with `voxcpm2`: alone,
2.4× realtime; next to a generating LLM, 0.5×, which a listener hears as seconds of silence in a
ten-second sentence, while the LLM loses only 5–10%. So hemera freezes its llama.cpp engines
(`SIGSTOP`) for the few seconds a `/v1/audio/speech` request takes, and resumes them (`SIGCONT`) when
it ends. Speech then runs at 2.4× with no dropouts next to any LLM. llama.cpp notices nothing but
the wait, and an LLM writes faster than anyone speaks, so a reply being spoken loses nothing.

Requests marked `X-Hemera-Priority: background` freeze nothing. Overlapping requests stay frozen
until the last ends. `"speechPauseMaxSeconds"` (default 120) bounds one freeze, so a stuck speech
engine cannot hold the LLMs for ever, and `"speechPausesLlm": false` turns all this off. The voice
changer and live transcription do not freeze anything: they keep up next to an LLM (voice changer
0.14 s behind instead of 0.11 s; a push-to-talk transcript in 0.7 s instead of 0.3 s).

### Speech on the NPU

An engine started with `--backend npu` or `cpu` leaves the GPU alone and freezes nothing. The NPU
build for Ryzen AI chips (XDNA2: Strix, Strix Halo, Krackan) is our fork,
[hemera-audio.cpp](https://github.com/peprasetya/hemera-audio.cpp). It is audio.cpp v0.9.3 with its
large matrix multiplies on the NPU, and its `docs/build/xdna-npu.md` has the build, which needs AMD's
XRT and IRON. The fork keeps audio.cpp's Apache-2.0; its own new files are MIT. So the same voice
model can be set up twice, once on each engine, and each client chooses by the model's name, as
between any two models. Next to the `voxcpm2` above:

```json
"engines": { "audio.cpp-npu": { "binaryPath": "/path/to/npu-build/audiocpp_server", "argStyle": "audiocpp",
                                "healthPath": "/health", "defaultArgs": ["--backend", "npu", "--threads", "2"] } },
"models": [ { "name": "voxcpm2-npu", "engine": "audio.cpp-npu", "family": "voxcpm2", "mode": "streaming",
              "file": "/path/to/voxcpm2-q8_0.gguf",
              "session_options": { "voxcpm2.perf_mode": "cuda_perf", "voxcpm2.lm_threads": 8,
                "voxcpm2.exec_plan": "{\"audiovae\":{\"impl\":\"ggml\",\"backend\":\"cpu\",\"params\":{\"threads\":2}}}" },
              "default_request_options": { "retry_badcase": false, "stream_chunk_policy": "fixed",
                                           "stream_frames_per_event": 1 } } ]
```

Whether a request freezes the LLMs follows from its model's engine: with `--backend npu` or `cpu`
it does not. Measured through hemera with 7 s of Indonesian, 10 flow steps on both, next to Qwen3.8
27B generating on the GPU. Word errors, reading back seven hard sentences: 3.3% on Vulkan, 2.1% on
the NPU.

| | Alone | Next to the LLM | The LLM meanwhile |
|---|---|---|---|
| `voxcpm2`, Vulkan | 2.4× realtime, first audio 0.24 s | 2.3×, first audio 0.27 s | frozen |
| `voxcpm2-npu`, NPU | 1.8×, first audio 0.23 s | 1.03–1.25×, first audio 0.35 s | keeps generating, about 20 tokens/s |

On the NPU there were no dropouts over 240 requests in a row next to the LLM. The margin is smallest
in the LLM's first half minute of work (1.03–1.07×). Both engines also need the CPU and memory, which
everything shares: with the LLM idle but a compile on all cores, `voxcpm2` fell to 1.1–1.2× and
`voxcpm2-npu` to 0.8–0.9×, which a listener hears as gaps. If the NPU stops answering, the engine
carries on on the CPU, slowly, and goes back by itself.

### Who said what

`response_format=diarized_json` on `/v1/audio/transcriptions` gives OpenAI's speaker-labelled
transcript. It needs a speaker-separation model on audio.cpp, such as NVIDIA's Nemotron 3
Diarization (up to eight speakers, OpenMDW license, 190 MB):

```json
{ "name": "nemotron-diarization", "engine": "audio.cpp", "family": "nemotron_3_diar", "task": "diar",
  "file": "/path/to/nemotron-3-diarization-bf16.gguf" }
```

hemera asks it who spoke when, then transcribes each speaker's turn on its own with the speech
model the request named, and labels the speakers A, B, C... Transcribing per turn rather than
labelling one long transcript afterwards is deliberate: whisper's word timestamps drift by
seconds across pauses, which is exactly where speakers change. A speech model can name its
partner with `"diarizer": "<model>"`; otherwise the first one configured is used. An
80-second, two-speaker recording takes under 4 s.

### Voice changer

`/v1/audio/voice-changer` is a WebSocket: 16-bit PCM in, the same speech in a library voice out.
It runs on an audio.cpp voice-conversion model in streaming mode, such as MeanVC2 (zero-shot, so
any library voice works; Apache-2.0; 1.5 GB):

```json
{ "name": "meanvc2", "engine": "audio.cpp", "family": "meanvc2", "task": "vc", "mode": "streaming",
  "file": "/path/to/meanvc2-120ms-40ms-fp32.gguf" }
```

audio.cpp's live endpoint streams a chunked request body and the converted audio back on one
connection at once, which the JDK's HTTP client cannot do, so hemera speaks that HTTP itself over
a socket. It points audio.cpp's own voice folder at hemera's library, which is how a live session
names its voice, and lifts audio.cpp's ten-minute and thirty-second-silence limits for voice
changers (`live_ingest` on the model overrides). `outputSampleRate` on the model is the rate it
speaks at (MeanVC2: 16000, the default); hemera converts to and from the client's rate. Measured
at 48 kHz: the converted voice runs 0.11 s behind the speaker (median), 0.15 s at p90.

### Live work first

Clients mark bulk requests with `X-Hemera-Priority: background`. While anything live is running —
a `/v1/realtime` transcription, a voice changer, a streamed `/v1/audio/speech` — those requests
wait before they start, and go once the last live session ends; one already running finishes.
A subtitle job that sends its film a piece at a time therefore pauses within seconds of a call
starting. Unmarked requests are never held.

## Text in pictures (hemera-ocr-server)

`/v1/ocr` reads the text in a picture and says where each line, word and character is, in reading
order: for Live Text, where a person selects, copies or looks up what a picture says. The engine
is [hemera-ocr-server](https://github.com/peprasetya/hemera-ocr-server). It runs PaddleOCR's ONNX
models (221 MB, Apache-2.0) on the CPU, so it never waits for the GPU. It answers `/v1/ocr` itself;
hemera picks the model and passes the request through.

```bash
git clone https://github.com/peprasetya/hemera-ocr-server /media/shared/AIModels/ocr/server
/media/shared/AIModels/ocr/server/setup/fetch.sh /media/shared/AIModels/ocr      # the models, pinned and checked
uv venv --python 3.13 /media/shared/AIModels/ocr/venv
uv pip install --python /media/shared/AIModels/ocr/venv/bin/python -r /media/shared/AIModels/ocr/server/requirements.txt
```

The `hemera.json` entry is in [docs/ocr-api.md](docs/ocr-api.md) section 3, with the API.
- **Accuracy:** Latin 0.3% of characters wrong, other scripts 0.7–4.7%; 261 of 262 digit strings
  exact.
- **Time:** about a second for a phone screenshot or a 1080p frame.
- **Memory:** 0.6 GB idle.

## Motion from words (hemera-motion-server)

`/v1/motion/generations` turns words ("a slow twirl, arms out") into a few seconds of a person's
whole-body motion on SMPL's 22 joints, as JSON, glTF or BVH, for a client to play on its own
figure. The engine is [hemera-motion-server](https://github.com/peprasetya/hemera-motion-server):
Tencent's [HY-Motion 1.0](https://github.com/Tencent-Hunyuan/HY-Motion-1.0) in PyTorch, with Qwen3-8B
and CLIP-L as text encoders. It answers the API itself; hemera starts it on first use and passes the
requests through.

```bash
git clone https://github.com/peprasetya/hemera-motion-server /media/shared/AIModels/motion/server
/media/shared/AIModels/motion/server/setup/fetch.sh /media/shared/AIModels/motion   # 22.3 GB, pinned and checked
# then a Python 3.12 venv with PyTorch for the GPU and requirements.txt: see the README
```

- **Setup:** the `hemera.json` entry and the venv for each kind of GPU are in that README. The API
  is [docs/media-api.md](docs/media-api.md) section 10.
- **Licence:** HY-Motion is under Tencent's community licence, which does not apply in the EU, the
  UK or South Korea.
- **Time:** about 6 s a clip on a Radeon 8060S, once loaded.
- **Memory:** about 21 GB of GPU memory, beside the chat models.

## Memory

Before an engine starts, hemera estimates what it needs — its files, plus 2 GB of working memory
for a language model or 8 GB for an image model (or the model's own `memoryMB`) — and compares that
with what is free: the smaller of the kernel's available memory and, on a GPU that shares system
RAM, the GPU's own counter. When it fits, nothing happens. When it does not, hemera unloads the
model idle the longest, then the next, and finally asks an idle ComfyUI to drop its cached models,
until it fits with `memoryReserveMB` (default 2048) to spare. A model answering a request is never
unloaded; if nothing idle is left, hemera loads anyway and logs a warning. ComfyUI jobs ask for
room the same way before they run, for their recipe's `memoryMB` (else `comfyui.memoryMB`). This
cannot be left to ComfyUI: the free memory it reads from ROCm leaves out what the Vulkan engines
and everything else on the machine hold, so beside a language model it starts a 70 GB video job in
65 GB and the kernel kills it. The built-in recipes carry figures measured on a 128 GB Strix Halo at
their default settings; a much longer or larger job than that needs more.

What each running engine actually holds is measured, not estimated: its GPU memory as the kernel
counts it per process (the DRM `fdinfo`), plus the RAM it has written to itself (`RssAnon`; a model
file read through mmap is left out, since the kernel can drop those pages). The dashboard shows it
per model, `/hemera/api/status` gives it as `memory` (`gpuBytes`, `ramBytes`, `totalBytes`, and
for Magnitude `engineReportedBytes`, what the engine says it allocated), and ollama's `/api/ps`
gives it as `size` and `size_vram`.

## Configuration

Everything is one JSON document (`hemera.json`), editable in the UI or by hand:

```jsonc
{
  "port": 12434,
  "logLevel": "info",              // info | debug (engine output) | trace (+ http bodies)
  "keepAliveSeconds": 300,
  "loadTimeoutSeconds": 600,
  "memoryReserveMB": 2048,          // memory kept free when making room for a model
  "maxRequestMB": 1024,             // the largest request taken; a bigger one is answered 413
  "modelDirs": ["/srv/models/gguf", "/usr/share/ollama/.ollama/models"],
  "librarySearchRoots": [],         // extra globs for GPU runtimes; built-ins cover the usual paths
  "comfyui": {                      // optional; see ComfyUI above
    "dir": "/opt/ComfyUI",          // hemera starts it from here; or "url" for one already running
    "keepAliveSeconds": 300,        // idle time before it is asked to unload its models
    "stallSeconds": 900,            // silence before a job counts as hung (default 900 image, 1800 video/3D)
    "cancelSeconds": 15,            // how long a cancelled job may keep running before ComfyUI is killed
    "assign": {}                    // file name -> recipe id, for files no pattern recognises
  },
  "engines": {
    "llama.cpp": {
      "repo": "ggml-org/llama.cpp",
      "serverBin": "llama-server",
      "trackedVariants": ["ubuntu-rocm", "ubuntu-vulkan-x64"],
      "defaultArgs": ["--no-webui"],
      "libraryAutoDetect": true,    // find ROCm/CUDA/oneAPI/OpenVINO libs automatically
      "libraryPaths": [],           // explicit dirs, prepended to the search
      "installed": [ /* managed by hemera; every version kept for rollback */ ]
    },
    "sd.cpp": {
      "repo": "leejet/stable-diffusion.cpp",
      "serverBin": "sd-server",
      "argStyle": "sd",             // --listen-ip/--listen-port, --diffusion-model, --vae, --llm
      "healthPath": "/v1/models",   // sd-server has no /health, and only listens once loaded
      "trackedVariants": ["x86_64-vulkan", "x86_64-rocm"]
    },
    "ds4": { "binaryPath": "/opt/ds4/ds4", "healthPath": "/health",
             "defaultArgs": ["serve", "--port", "{port}", "--model", "{file}"] }
  },
  "models": [
    {
      "name": "qwen3-coder",
      "engine": "llama.cpp",
      "engineVersion": "latest",       // or a pinned tag like "b10254" to roll back
      "engineVariant": "rocm",         // substring match against installed variants
      "file": "/models/Qwen3-Coder-Q4_K_M.gguf",
      "mmproj": "",                    // optional projector for vision/audio
      "extraFiles": { "model-draft": "/models/mtp-draft.gguf" },   // extra flag=path pairs
      "args": ["-c", "32768", "-ngl", "99", "--jinja", "--spec-type", "draft-mtp", "--spec-draft-n-max", "3"],
      // --spec-type draft-mtp is suggested whenever an MTP head is detected, whether it is
      // baked into the model's own file ("mtp" in the filename, no much-smaller sibling) or
      // lives in a separate draft gguf beside it (bound above as extraFiles.model-draft)
      "env": { "HSA_OVERRIDE_GFX_VERSION": "11.5.1" },
      "keepAliveSeconds": 300
    },
    {
      "name": "qwen-image-2.1",
      "engine": "sd.cpp",
      "file": "/models/Qwen-Image-2.1/qwen-image-2.1-Q8_0.gguf",   // --diffusion-model
      "extraFiles": {                                              // the rest of the pipeline
        "vae": "/models/Qwen-Image-2.1/vae/qwen_image_2.1_vae_bf16.safetensors",
        "llm": "/models/Qwen-Image-2.1/text_encoders/qwen3vl_8b_bf16.safetensors"
      },
      "args": ["--cfg-scale", "6.0", "--sampling-method", "euler"],
      // wording that makes an RGBA-capable model paint an alpha channel; see Image generation
      "transparentPrompt": "This is an RGBA image with transparency. {prompt}. The image has alpha channel and the background is transparent.",
      "keepAliveSeconds": 900
    }
  ],
  "proxies": [
    { "name": "deepseek-chat", "type": "openai",
      "baseUrl": "https://api.deepseek.com/v1", "apiKey": "sk-…", "upstreamModel": "deepseek-chat" }
  ]
}
```

Engines with a `binaryPath` (like ds4) run as-is with `{port}`, `{file}`, and `{mmproj}`
placeholders substituted into their arguments. llama.cpp binaries are downloaded per
version/variant and launched with `LD_LIBRARY_PATH` pointed at their own directory, so several
backends coexist without interfering.

## Layout

```
src/ing/aether/hemera/
  Hemera.java          entry point, route wiring
  Log.java             stdout logging (journalctl-friendly, no timestamps)
  json/Json.java       hand-rolled JSON parser/writer
  http/Router.java     routing over com.sun.net.httpserver, virtual threads
  config/Config.java   hemera.json load/save
  engine/              GitHub releases, tar/zip extraction, ELF/library discovery,
                       process supervision
  model/               directory scanning, GGUF metadata, safe deletion
  api/                 Ollama / OpenAI / Anthropic dialects, translation, proxying
  comfy/               the ComfyUI bridge: discovery, recipes, running workflows
  web/                 admin endpoints + embedded UI
resources/web/         index.html, app.css, app.js
resources/comfyui/     built-in recipes, one per model family
docs/media-api.md      the image / video / 3D / speech / motion contract for client authors
docs/ocr-api.md        the text-in-pictures contract
docs/integrate-*.md    hand-off notes for aether.ing and spatiand: which endpoints, how, and what stays in the app
site/                  the website at aether.ing/hemera, no external assets:
  index.html           start page, features only
  docs/index.html      setup, engines, ComfyUI, speech, 3D API and configuration
  style.css            shared by both; bump ?v= in the pages when it changes
```

## License

[MIT](LICENSE)
