/* Hemera configure UI — vanilla JS, no dependencies. */
"use strict";

const $ = (sel, el) => (el || document).querySelector(sel);
const $$ = (sel, el) => Array.from((el || document).querySelectorAll(sel));

// ---------------------------------------------------------------- api helpers

async function api(method, path, body, headers) {
  const opts = { method, headers: { ...(headers || {}) } };
  if (body !== undefined) {
    opts.headers["Content-Type"] = "application/json";
    opts.body = JSON.stringify(body);
  }
  const resp = await fetch(path, opts);
  let data = null;
  try { data = await resp.json(); } catch (e) { /* empty body */ }
  if (!resp.ok) throw new Error((data && data.error) || (method + " " + path + " -> " + resp.status));
  return data;
}
/** Multipart POST — the browser sets its own boundary, so no Content-Type here. */
async function postForm(path, form, headers) {
  const resp = await fetch(path, { method: "POST", body: form, headers: headers || {} });
  let data = null;
  try { data = await resp.json(); } catch (e) { /* empty body */ }
  if (!resp.ok) throw new Error((data && data.error) || ("POST " + path + " -> " + resp.status));
  return data;
}
const GET = p => api("GET", p);
const POST = (p, b, h) => api("POST", p, b, h);
const PUT = (p, b) => api("PUT", p, b);
const DEL = p => api("DELETE", p);

// ---------------------------------------------------------------- state

let CONFIG = null;   // full hemera.json document
let STATUS = null;   // /status
let SCAN = null;     // /scan result
let USAGE = {};      // engine binary -> [model names]
let RELEASES = {};   // engine -> releases list
let COMFY = null;    // /comfyui: what the ComfyUI bridge currently offers
let LIBS = {};      // engine binary -> runtime library status
let showAllAssets = false;

function esc(s) {
  return String(s == null ? "" : s).replace(/[&<>"']/g,
    c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
}
function humanSize(n) {
  if (!n) return "-";
  const u = ["B", "KB", "MB", "GB", "TB"];
  let i = 0, v = n;
  while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
  return v.toFixed(v >= 100 || i === 0 ? 0 : 1) + " " + u[i];
}
function basename(p) { return String(p || "").split("/").pop(); }

/**
 * What to show for a configured model's file. An ollama blob is named after its 64-character
 * hash, which says nothing and is too long to fit: show the ollama model it belongs to when the
 * scan knows it, otherwise a shortened hash. The full path stays in the tooltip.
 */
function fileLabel(path) {
  const hit = (SCAN && SCAN.files || []).find(f => f.path === path);
  if (hit && hit.source === "ollama") return "ollama: " + hit.name;
  const name = basename(path);
  const m = /^sha256-([0-9a-f]{64})$/.exec(name);
  return m ? "sha256-" + m[1].slice(0, 12) + "…" + m[1].slice(-4) : name;
}

let toastTimer = null;
function toast(msg, isError) {
  const t = $("#toast");
  t.textContent = msg;
  t.className = isError ? "error" : "";
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.add("hidden"), isError ? 8000 : 3500);
}
function fail(e) { toast(String(e.message || e), true); console.error(e); }

let modalDirty = false;
function openModal(html) {
  $("#modal-card").innerHTML = html;
  $("#modal").classList.remove("hidden");
  $("#modal").scrollTop = 0;
  modalDirty = false;
}
function closeModal() { $("#modal").classList.add("hidden"); $("#modal-card").classList.remove("wide"); $("#modal-card").oninput = $("#modal-card").onchange = null; modalDirty = false; }
function modalOpen() { return !$("#modal").classList.contains("hidden"); }

// Tapping outside is a convenient dismiss for a read-only dialog, but on a phone the backdrop
// is exactly where you tap to put the keyboard away — doing that silently threw away a
// half-filled form. Once anything has been typed, only Save/Cancel closes the dialog.
$("#modal-card").addEventListener("input", () => { modalDirty = true; });
$("#modal").addEventListener("click", e => {
  if (e.target.id === "modal" && !modalDirty) closeModal();
});

/**
 * Swap a section's markup while keeping the page where the user had scrolled to.
 * Background refreshes re-render whole sections, and on a phone that otherwise jumps
 * the reader back to the top of a long table every couple of seconds.
 */
function paint(el, html) {
  const y = window.scrollY;
  el.innerHTML = html;
  if (y) window.scrollTo(0, y);
}

// ---------------------------------------------------------------- navigation

const SECTIONS = ["dashboard", "models", "engines", "images", "voices", "dirs", "proxies", "settings"];

function currentSection() {
  const h = location.hash.replace("#", "");
  return SECTIONS.includes(h) ? h : "dashboard";
}

async function navigate() {
  const sec = currentSection();
  $$("#nav a").forEach(a => a.classList.toggle("active", a.hash === "#" + sec));
  SECTIONS.forEach(s => $("#sec-" + s).classList.toggle("visible", s === sec));
  try {
    CONFIG = await GET("/hemera/api/config");
    if (sec === "models" || sec === "images") COMFY = await GET("/hemera/api/comfyui").catch(() => COMFY);
    if (sec === "dashboard") await renderDashboard();
    if (sec === "models") await renderModels();
    if (sec === "engines") await renderEngines();
    if (sec === "dirs") renderDirs();
    if (sec === "images") renderImages();
    if (sec === "voices") await renderVoices();
    if (sec === "proxies") renderProxies();
    if (sec === "settings") renderSettings();
  } catch (e) { fail(e); }
}
// paint() deliberately preserves scroll for background refreshes, so switching tabs has to
// ask for the top of the page explicitly.
window.addEventListener("hashchange", () => { window.scrollTo(0, 0); navigate(); });

async function refreshStatusChip() {
  try {
    STATUS = await GET("/hemera/api/status");
    $("#statuschip").className = "ok";
    $("#statuschip").textContent =
      "v" + STATUS.version + " · " + STATUS.instances.length + " running · log " + STATUS.logLevel;
  } catch (e) {
    $("#statuschip").className = "err";
    $("#statuschip").textContent = "offline";
  }
}

// ---------------------------------------------------------------- dashboard

async function renderDashboard() {
  STATUS = await GET("/hemera/api/status");
  const el = $("#sec-dashboard");
  const loadRows = (STATUS.loading || []).map(l => `
    <tr>
      <td class="mono" data-label="Model">${esc(l.name)}</td>
      <td colspan="6" class="small ${l.error ? "" : "muted"}" data-label="Status" ${l.error ? 'style="color:var(--danger)"' : ""}>
        ${l.error ? "load failed: " + esc(l.error) : "loading… " + l.elapsedSeconds + "s"}</td>
      <td class="actions">${l.error ? `<button class="btn xs" data-dismiss="${esc(l.name)}">Dismiss</button>`
        : '<span class="badge warn">starting</span>'}</td>
    </tr>`).join("");
  const rows = STATUS.instances.map(i => `
    <tr>
      <td class="mono" data-label="Model">${esc(i.name)}</td>
      <td data-label="Engine binary">${esc(i.engine)}</td>
      <td class="mono" data-label="Port">${i.port}</td>
      <td class="mono" data-label="PID">${i.pid}</td>
      <td class="mono small" data-label="Memory" title="${i.memory ? "GPU " + humanSize(i.memory.gpuBytes) + " + RAM " + humanSize(i.memory.ramBytes)
        + (i.memory.engineReportedBytes ? "; the engine says " + humanSize(i.memory.engineReportedBytes) : "") : ""}">${i.memory ? humanSize(i.memory.totalBytes) : ""}</td>
      <td class="small muted" data-label="Started">${esc(i.startedAt.replace("T", " ").slice(0, 19))}</td>
      <td class="small muted" data-label="Keep-alive">${i.keepAliveSeconds < 0 ? "forever" : i.keepAliveSeconds + "s"}</td>
      <td class="actions"><button class="btn danger xs" data-stop="${esc(i.name)}">Stop</button></td>
    </tr>`).join("");
  paint(el, `
    <h2>Dashboard</h2>
    <div class="card">
      <div class="row spread">
        <h3>Running models</h3>
        <button class="btn xs" id="dash-refresh">Refresh</button>
      </div>
      <div class="tablewrap"><table class="stack">
        <thead><tr><th>Model</th><th>Engine binary</th><th>Port</th><th>PID</th><th>Memory</th><th>Started</th><th>Keep-alive</th><th></th></tr></thead>
        <tbody>
        ${loadRows}
        ${rows || (loadRows ? "" : '<tr><td colspan="8" class="muted">Nothing loaded. Load a model from the Models tab, or it starts on the first API request.</td></tr>')}
        </tbody>
      </table></div>
    </div>
    <div class="card small muted">
      Hemera ${esc(STATUS.version)} · home <span class="mono">${esc(STATUS.home)}</span>
      · port ${STATUS.port} · uptime ${Math.floor(STATUS.uptimeSeconds / 60)} min
      · API endpoints: <span class="mono">/api/*</span> (ollama), <span class="mono">/v1/chat/completions</span> (openai),
      <span class="mono">/v1/messages</span> (claude)
    </div>`);
  $("#dash-refresh").onclick = () => renderDashboard().catch(fail);
  $$("[data-dismiss]", el).forEach(b => b.onclick = async () => {
    try { await POST("/hemera/api/models/stop", { name: b.dataset.dismiss }); renderDashboard(); }
    catch (e) { fail(e); }
  });
  if ((STATUS.loading || []).some(l => !l.error)) pollLoading();
  $$("[data-stop]", el).forEach(b => b.onclick = async () => {
    try { await POST("/hemera/api/models/stop", { name: b.dataset.stop }); toast("Stopped " + b.dataset.stop); renderDashboard(); }
    catch (e) { fail(e); }
  });
}

// ---------------------------------------------------------------- models

function modelBinaryDesc(m) {
  const v = m.engineVersion || "latest", va = m.engineVariant || "";
  return (m.engine || "llama.cpp") + " " + v + (va ? " (" + va + ")" : "");
}

function fileRefCount(path) {
  let n = 0;
  for (const m of CONFIG.models || []) {
    const refs = [m.file, m.mmproj, ...(Object.values(m.extraFiles || {}))];
    if (refs.includes(path)) n++;
  }
  return n;
}

async function renderModels(reuseScan) {
  SCAN = (reuseScan && SCAN) ? SCAN : await GET("/hemera/api/scan");
  STATUS = await GET("/hemera/api/status").catch(() => STATUS);
  const el = $("#sec-models");
  const running = new Set((STATUS && STATUS.instances || []).map(i => i.name));
  const loading = new Map(((STATUS && STATUS.loading) || []).map(l => [l.name, l]));

  const cfgRows = (CONFIG.models || []).map(m => `
    <tr>
      <td class="mono" data-label="Name">${esc(m.name)}</td>
      <td class="small" data-label="Engine binary">${esc(modelBinaryDesc(m))}</td>
      <td class="small mono wrap" data-label="File" title="${esc(m.file || "")}">${esc(fileLabel(m.file))}${m.mmproj ? '<br><span class="badge">mmproj</span>' : ""}</td>
      <td class="small mono wrap" data-label="Args">${esc((m.args || []).join(" "))}</td>
      <td class="actions nowrap">
        ${running.has(m.name)
          ? `<span class="badge ok">loaded</span><button class="btn xs" data-unload="${esc(m.name)}">Unload</button>`
          : loading.has(m.name) && !loading.get(m.name).error
          ? `<span class="badge warn">loading ${loading.get(m.name).elapsedSeconds}s</span>`
          : `<button class="btn xs" data-load="${esc(m.name)}">Load</button>`}
        ${loading.has(m.name) && loading.get(m.name).error
          ? `<span class="badge danger" title="${esc(loading.get(m.name).error)}">failed</span>` : ""}
        <button class="btn xs" data-edit="${esc(m.name)}">Edit</button>
        <button class="btn danger xs" data-del="${esc(m.name)}">Remove</button>
      </td>
    </tr>`).join("");

  const modelFiles = (SCAN.files || []).filter(f => f.role === "model" && !f.error);
  const scanRows = modelFiles.map((f, idx) => {
    const meta = f.meta || {};
    const used = (f.usedBy || []).map(u => `<span class="badge ok">${esc(u)}</span>`).join("");
    const metaTxt = [meta["hemera.arch"], meta["hemera.params"], meta["hemera.quant"],
      meta["hemera.context"] ? "ctx " + meta["hemera.context"] : null].filter(Boolean).join(" · ");
    return `
    <tr>
      <td class="mono small wrap" data-label="File" title="${esc(f.path)}">${esc(f.name)}
        ${f.source === "ollama" ? '<span class="badge">ollama repo</span>' : ""}
        ${f.mmprojPath ? '<span class="badge ok" title="' + esc(f.mmprojPath) + '">+ vision (projector)</span>'
          : (f.meta && f.meta["hemera.vision"]) ? '<span class="badge warn" title="vision tower is inside the model file; no separate projector exists">+ vision (embedded)</span>' : ""}
        ${f.mtpPath ? '<span class="badge ok" title="' + esc(f.mtpPath) + '">+ mtp draft (' + esc(basename(f.mtpPath)) + ')</span>'
          : f.mtpEmbedded ? '<span class="badge ok" title="MTP head baked into this file — loaded with --spec-type draft-mtp, no companion needed">+ mtp (embedded)</span>' : ""}
        ${(f.meta && f.meta["hemera.audio"]) ? '<span class="badge warn">+ audio</span>' : ""}
        ${(f.meta && f.meta["hemera.embedding"]) ? '<span class="badge" title="needs --embedding to serve /api/embed correctly">embedding</span>' : ""}
        ${(f.meta && f.meta["hemera.kind"] === "image") ? '<span class="badge warn" title="diffusion model — runs on sd.cpp, serves /v1/images/*">image</span>' : ""}
        ${f.imageComponents ? '<span class="badge ok" title="' + esc(Object.keys(f.imageComponents).join(", ")) + ' found beside it">+ ' + esc(Object.keys(f.imageComponents).join(" + ")) + '</span>' : ""}
        ${f.parts > 1 ? '<span class="badge">' + f.parts + " parts</span>" : ""}</td>
      <td class="small" data-label="Size">${humanSize(f.size)}</td>
      <td class="small muted" data-label="Metadata">${esc(metaTxt)}</td>
      <td data-label="Used by">${used || '<span class="muted small">unused</span>'}</td>
      <td class="actions nowrap">
        <button class="btn xs primary" data-cfg="${idx}">Configure</button>
        ${f.source === "ollama"
          ? '<button class="btn danger xs" disabled title="managed by ollama — use ollama rm">Delete file</button>'
          : `<button class="btn danger xs" data-delfile="${idx}">Delete file</button>`}
      </td>
    </tr>`;
  }).join("");

  const companions = (SCAN.files || []).filter(f => f.role !== "model");
  const compRows = companions.map((f, ci) => `
    <tr>
      <td class="mono small wrap" data-label="File" title="${esc(f.path)}">${esc(f.name)}</td>
      <td data-label="Type"><span class="badge warn">${esc(f.role)}</span></td>
      <td class="small" data-label="Size">${humanSize(f.size)}</td>
      <td data-label="Paired with">${(f.boundTo || []).map(u => `<span class="badge">${esc(u)}</span>`).join("")
        || (f.usedBy || []).map(u => `<span class="badge ok">${esc(u)}</span>`).join("")
        || '<span class="muted small">unpaired</span>'}</td>
      <td class="actions">${f.source === "ollama"
        ? '<button class="btn danger xs" disabled title="managed by ollama">Delete file</button>'
        : `<button class="btn danger xs" data-delcomp="${ci}">Delete file</button>`}</td>
    </tr>`).join("");

  const comfyRows = ((COMFY && COMFY.models) || []).filter(m => m.ready).map(m => `
    <tr>
      <td class="mono" data-label="Name">${esc(m.id)}</td>
      <td data-label="Makes"><span class="badge warn">${esc(m.kind)}</span></td>
      <td data-label="Family">${esc(m.title)}</td>
      <td class="small mono wrap" data-label="File">${esc(m.folder + "/" + m.file)}</td>
    </tr>`).join("");

  paint(el, `
    <h2>Models</h2>
    <div class="card">
      <div class="row spread">
        <h3>Configured models</h3>
        <button class="btn xs primary" id="model-new">New model</button>
      </div>
      <div class="tablewrap"><table class="stack">
        <thead><tr><th>Name</th><th>Engine binary</th><th>File</th><th>Args</th><th></th></tr></thead>
        <tbody>${cfgRows || '<tr><td colspan="5" class="muted">No models configured yet — pick a scanned file below.</td></tr>'}</tbody>
      </table></div>
      <p class="small muted">One model file can be configured several times under different names
      to vary parameters. Models are reachable via all three APIs by name.
      <strong>Remove</strong> only deletes the configuration — the file on disk is kept.</p>
    </div>
    ${comfyRows ? `<div class="card">
      <h3>ComfyUI models</h3>
      <div class="tablewrap"><table class="stack">
        <thead><tr><th>Name</th><th>Makes</th><th>Family</th><th>File</th></tr></thead>
        <tbody>${comfyRows}</tbody>
      </table></div>
      <p class="small muted">Found in ComfyUI and offered under these names, in <span class="mono">/v1/models</span>
      like the ones above. Nothing to configure here: the list follows ComfyUI's model folders.
      ComfyUI itself is set up in the <a href="#dirs">Directories</a> tab.</p>
    </div>` : ""}
    <div class="card">
      <div class="row spread">
        <h3>Scanned model files</h3>
        <span class="small"><a href="https://ollama.com/search" target="_blank" rel="noopener">Browse ollama library &#8599;</a></span>
      </div>
      <div class="tablewrap"><table class="stack">
        <thead><tr><th>File</th><th>Size</th><th>Metadata</th><th>Used by</th><th>Actions</th></tr></thead>
        <tbody>${scanRows || '<tr><td colspan="5" class="muted">Nothing found. Add model directories in the Directories tab.</td></tr>'}</tbody>
      </table></div>
      ${companions.length ? `<h3 style="margin-top:14px">Companion files (mmproj / mtp)</h3>
      <div class="tablewrap"><table class="stack">
        <thead><tr><th>File</th><th>Type</th><th>Size</th><th>Paired with</th><th>Actions</th></tr></thead>
        <tbody>${compRows}</tbody>
      </table></div>` : ""}
    </div>`);

  $("#model-new").onclick = () => modelForm(null, null);
  $$("[data-cfg]", el).forEach(b => b.onclick = () => modelForm(null, modelFiles[+b.dataset.cfg]));
  $$("[data-edit]", el).forEach(b => b.onclick = () => {
    const m = (CONFIG.models || []).find(x => x.name === b.dataset.edit);
    if (m) modelForm(m, null);
  });
  $$("[data-load]", el).forEach(b => b.onclick = async () => {
    try {
      await POST("/hemera/api/models/load", { name: b.dataset.load });
      toast("Loading '" + b.dataset.load + "' — this can take a while for large models");
      pollLoading();
    } catch (e) { fail(e); }
  });
  $$("[data-unload]", el).forEach(b => b.onclick = async () => {
    try { await POST("/hemera/api/models/stop", { name: b.dataset.unload }); toast("Unloaded"); navigate(); }
    catch (e) { fail(e); }
  });
  if (loading.size) pollLoading();
  $$("[data-del]", el).forEach(b => b.onclick = () => removeModelDialog(b.dataset.del));
  $$("[data-delfile]", el).forEach(b => b.onclick = () => deleteFileDialog(modelFiles[+b.dataset.delfile]));
  $$("[data-delcomp]", el).forEach(b => b.onclick = () => deleteFileDialog(companions[+b.dataset.delcomp]));
}

function findDetectedMmproj(file) {
  const hit = (SCAN && SCAN.files || []).find(f => f.path === file);
  return hit ? (hit.mmprojPath || "") : "";
}
function findDetectedMtp(file) {
  const hit = (SCAN && SCAN.files || []).find(f => f.path === file);
  return hit ? (hit.mtpPath || "") : "";
}

/** True for an engine that runs stable-diffusion.cpp's sd-server (image generation, not chat). */
function isSdEngine(name) {
  const e = (CONFIG.engines || {})[name] || {};
  return e.argStyle ? e.argStyle === "sd" : /sd-server/.test(e.serverBin || e.binaryPath || "");
}
/** True for an engine that runs whisper.cpp's whisper-server (speech recognition). */
function isWhisperEngine(name) {
  const e = (CONFIG.engines || {})[name] || {};
  return e.argStyle ? e.argStyle === "whisper" : /whisper-server/.test(e.serverBin || e.binaryPath || "");
}
/** True for an engine that runs audio.cpp's audiocpp_server (text to speech, voice cloning). */
function isAudiocppEngine(name) {
  const e = (CONFIG.engines || {})[name] || {};
  return e.argStyle ? e.argStyle === "audiocpp" : /audiocpp_server/.test(e.serverBin || e.binaryPath || "");
}
function firstSdEngine() {
  return Object.keys(CONFIG.engines || {}).find(isSdEngine) || "sd.cpp";
}

/** Qwen's own recommended wording for RGBA output; {prompt} is where the request's text goes. */
const RGBA_PROMPT_TEMPLATE = "This is an RGBA image with transparency. {prompt}. "
  + "The image has alpha channel and the background is transparent.";

function suggestArgs(scanFile) {
  const meta = (scanFile && scanFile.meta) || {};
  // An image model takes no context size — its defaults are sampler and guidance instead.
  if (meta["hemera.kind"] === "image")
    return meta["hemera.arch"] === "qwen-image" ? "--cfg-scale 6.0 --sampling-method euler" : "";
  // Follow the model's own trained context straight from its gguf metadata — no arbitrary cap.
  const ctx = meta["hemera.context"] || 8192;
  let extra = meta["hemera.embedding"] ? " --embedding" : "";
  // --spec-type draft-mtp is needed whether the head is baked into this same file
  // (mtpEmbedded) or lives in a separate draft gguf paired via --model-draft (mtpPath) —
  // llama-server needs the flag either way to actually use the head for speculative decoding.
  if (scanFile && (scanFile.mtpEmbedded || scanFile.mtpPath))
    extra += " --spec-type draft-mtp --spec-draft-n-max 3";
  return "-c " + ctx + extra;
}
function suggestName(fname) {
  return String(fname || "").replace(/\.gguf$/i, "").replace(/-\d{5}-of-\d{5}$/, "")
    .toLowerCase().replace(/[^a-z0-9._-]+/g, "-");
}

function modelForm(existing, scanFile) {
  const m = existing || {};
  const engines = Object.keys(CONFIG.engines || { "llama.cpp": {} });
  const scanMeta = (scanFile && scanFile.meta) || {};
  // A diffusion model can only run on an sd.cpp engine, so don't make the user notice that.
  const engine = m.engine || (scanMeta["hemera.kind"] === "image" ? firstSdEngine() : "llama.cpp");
  const installed = ((CONFIG.engines || {})[engine] || {}).installed || [];
  const versions = [...new Set(installed.map(i => i.version))].sort().reverse();
  const variants = [...new Set(installed.map(i => i.variant))];
  const name = m.name || (scanFile ? (scanFile.source === "ollama" ? scanFile.name : suggestName(scanFile.name)) : "");
  const file = m.file || (scanFile ? scanFile.path : "");
  // A projector belongs to the model it shipped with, so it is detected from the model's own
  // directory (or the ollama manifest) and attached automatically — never chosen from a list.
  const detected = scanFile ? (scanFile.mmprojPath || "") : (existing ? findDetectedMmproj(m.file) : "");
  const detectedName = scanFile ? (scanFile.mmprojName || basename(scanFile.mmprojPath))
    : basename(detected);
  const mmproj = m.mmproj || detected;
  const args = (m.args || []).join(" ") || (scanFile ? suggestArgs(scanFile) : "");
  const envLines = Object.entries(m.env || {}).map(([k, v]) => k + "=" + v).join("\n");
  // A separate MTP draft file is bound by directory the same way mmproj is (see
  // ModelScanner.bindCompanions) — prefill it as --model-draft unless the user already set/cleared
  // "model-draft" themselves. This is a genuinely separate small draft checkpoint, distinct from
  // the "mtpEmbedded" case above where the head lives inside the main file itself.
  const detectedMtp = scanFile ? (scanFile.mtpPath || "") : (existing ? findDetectedMtp(m.file) : "");
  const extraFiles = { ...(m.extraFiles || {}) };
  if (detectedMtp && !extraFiles["model-draft"])
    extraFiles["model-draft"] = detectedMtp;
  // A diffusion transformer is only part of a pipeline: prefill the VAE and text encoder found
  // beside it (vae/, text_encoders/) so the flags don't have to be typed out by hand.
  const components = (scanFile && scanFile.imageComponents) || {};
  for (const [flag, paths] of Object.entries(components))
    if (!extraFiles[flag] && paths.length)
      extraFiles[flag] = paths[0];
  const extraLines = Object.entries(extraFiles).map(([k, v]) => k + "=" + v).join("\n");
  const alternatives = Object.entries(components).filter(([, p]) => p.length > 1)
    .map(([flag, p]) => flag + ": " + p.slice(1).map(basename).join(", "));
  const transparentPrompt = m.transparentPrompt
    || (scanMeta["hemera.arch"] === "qwen-image" ? RGBA_PROMPT_TEMPLATE : "");

  openModal(`
    <h3>${existing ? "Edit model" : "New model"}</h3>
    <div class="formgrid">
      <div class="full"><label>Name (as exposed to clients)</label>
        <input type="text" id="mf-name" value="${esc(name)}" ${existing ? "readonly" : ""}></div>
      <div><label>Engine</label>
        <select id="mf-engine">${engines.map(e => `<option ${e === engine ? "selected" : ""}>${esc(e)}</option>`).join("")}</select></div>
      <div class="mf-managed"><label>Engine version</label>
        <select id="mf-version">
          <option value="latest">latest (follow updates)</option>
          ${versions.map(v => `<option ${v === m.engineVersion ? "selected" : ""}>${esc(v)}</option>`).join("")}
        </select></div>
      <div class="full mf-managed"><label>Engine variant filter (substring, e.g. "rocm" or "vulkan"; empty = any)</label>
        <input type="text" id="mf-variant" value="${esc(m.engineVariant || "")}" list="mf-variants">
        <datalist id="mf-variants">${variants.map(v => `<option>${esc(v)}</option>`).join("")}</datalist></div>
      <div class="full"><label>Model file (.gguf — first part for split models; whisper.cpp takes its ggml .bin)</label>
        <input type="text" id="mf-file" class="mono" value="${esc(file)}"></div>
      <div class="full mf-text"><label>Vision projector (mmproj)</label>
        ${mmproj ? `<div class="row" style="gap:8px">
            <input type="checkbox" id="mf-mmproj-on" checked style="width:auto">
            <span class="small">attach <span class="mono">${esc(detectedName || basename(mmproj))}</span>
            ${detected ? '<span class="badge ok">auto-detected</span>' : '<span class="badge">configured</span>'}</span>
          </div>
          <input type="hidden" id="mf-mmproj" value="${esc(mmproj)}">
          <p class="small muted mono" style="word-break:break-all">${esc(mmproj)}</p>`
        : (scanFile && scanFile.meta && scanFile.meta["hemera.vision"])
        ? `<input type="hidden" id="mf-mmproj" value="">
           <p class="small muted">This model's vision tower is <strong>embedded in the model file</strong> —
           there is no separate projector to attach. Whether images work depends on the engine build
           supporting this architecture; upstream llama.cpp may need a newer release than the one you pinned.</p>`
        : `<input type="hidden" id="mf-mmproj" value="">
           <p class="small muted">No projector found next to this model — it will run text-only.
           Projectors are paired from the model's own directory, so they are never mixed between models.</p>`}
      </div>
      <div class="mf-speech"><label>audio.cpp family (e.g. voxcpm2, omnivoice, kokoro)</label>
        <input type="text" id="mf-family" class="mono" value="${esc(m.family || "")}"></div>
      <div class="mf-speech"><label>Mode</label>
        <select id="mf-mode">${["offline", "streaming"].map(v => `<option ${v === (m.mode || "offline") ? "selected" : ""}>${v}</option>`).join("")}</select></div>
      <div class="full mf-speech"><label>Default voice (a voice-library name, or one the model has built in)</label>
        <input type="text" id="mf-voice" class="mono" value="${esc(m.voice || "")}">
        <p class="small muted">Streaming mode lets <span class="mono">/v1/audio/speech</span> send audio while it is
        still being made; it is only for families that support it (VoxCPM2 does, OmniVoice does not).</p></div>
      <div class="full"><label>Extra files (one per line: flag=path, e.g. vae=/path/vae.safetensors)</label>
        <textarea id="mf-extra" class="mono">${esc(extraLines)}</textarea>
        ${alternatives.length ? `<p class="small muted">Also found beside this model — swap a path above to use one:
          ${alternatives.map(a => `<span class="mono">${esc(a)}</span>`).join("; ")}</p>` : ""}</div>
      <div class="full mf-image"><label>Transparent-background prompt (for background=transparent)</label>
        <textarea id="mf-transparent" class="mono">${esc(transparentPrompt)}</textarea>
        <p class="small muted">Models like Qwen-Image 2.1 decide to paint an alpha channel because the
        <strong>prompt</strong> asked for it — there is no switch. Hemera wraps the request's text with this
        template when a client sends <span class="mono">"background": "transparent"</span>;
        <span class="mono">{prompt}</span> is where that text goes. Leave empty if the model cannot do RGBA.</p></div>
      <div class="full"><label>Arguments for the engine (space separated)</label>
        <textarea id="mf-args" class="mono">${esc(args)}</textarea></div>
      <div class="full"><label>Environment overrides (one per line: KEY=value, e.g. HSA_OVERRIDE_GFX_VERSION=11.5.1)</label>
        <textarea id="mf-env" class="mono">${esc(envLines)}</textarea></div>
      <div><label>Keep-alive seconds (-1 = never unload)</label>
        <input type="number" id="mf-keepalive" value="${m.keepAliveSeconds != null ? m.keepAliveSeconds : (CONFIG.keepAliveSeconds != null ? CONFIG.keepAliveSeconds : 300)}"></div>
    </div>
    <div class="row actions">
      <button class="btn primary" id="mf-save">Save</button>
      <button class="btn" id="mf-cancel">Cancel</button>
    </div>`);

  const versionSelect = $("#mf-version");
  const variantList = $("#mf-variants");
  const syncEngineFields = () => {
    const sel = $("#mf-engine").value;
    const manual = !!(CONFIG.engines[sel] || {}).binaryPath;
    $$(".mf-managed").forEach(d => d.style.display = manual ? "none" : "");
    // A diffusion pipeline or a speech model has no mmproj, and only a diffusion pipeline can
    // do prompt-driven transparency.
    const image = isSdEngine(sel);
    const speech = isAudiocppEngine(sel);
    $$(".mf-text").forEach(d => d.style.display = image || speech || isWhisperEngine(sel) ? "none" : "");
    $$(".mf-speech").forEach(d => d.style.display = speech ? "" : "none");
    $$(".mf-image").forEach(d => d.style.display = image ? "" : "none");
    // Version/variant options were only ever built for the model's original engine, so
    // switching engines has to rebuild them for whichever one is now selected.
    const curVersion = versionSelect.value;
    const selInstalled = ((CONFIG.engines[sel] || {}).installed || []);
    const selVersions = [...new Set(selInstalled.map(i => i.version))].sort().reverse();
    const selVariants = [...new Set(selInstalled.map(i => i.variant))];
    versionSelect.innerHTML = `<option value="latest">latest (follow updates)</option>` +
      selVersions.map(v => `<option ${v === curVersion ? "selected" : ""}>${esc(v)}</option>`).join("");
    variantList.innerHTML = selVariants.map(v => `<option>${esc(v)}</option>`).join("");
  };
  $("#mf-engine").onchange = syncEngineFields;
  syncEngineFields();

  $("#mf-cancel").onclick = closeModal;
  $("#mf-save").onclick = async () => {
    try {
      const parseKv = txt => Object.fromEntries(txt.split("\n").map(l => l.trim()).filter(l => l && l.includes("="))
        .map(l => [l.slice(0, l.indexOf("=")).trim(), l.slice(l.indexOf("=") + 1).trim()]));
      // Start from the saved model, so settings this form does not show (memoryMB, translates,
      // ...) survive an edit; then the form's own fields win.
      const body = Object.assign({}, existing || {}, {
        name: $("#mf-name").value.trim(),
        engine: $("#mf-engine").value,
        engineVersion: $("#mf-version").value,
        engineVariant: $("#mf-variant").value.trim(),
        file: $("#mf-file").value.trim(),
        mmproj: ($("#mf-mmproj-on") && !$("#mf-mmproj-on").checked) ? "" : $("#mf-mmproj").value.trim(),
        extraFiles: parseKv($("#mf-extra").value),
        args: $("#mf-args").value.trim().split(/\s+/).filter(Boolean),
        env: parseKv($("#mf-env").value),
        keepAliveSeconds: parseInt($("#mf-keepalive").value, 10)
      });
      const transparent = $("#mf-transparent").value.trim();
      if (transparent && isSdEngine(body.engine)) body.transparentPrompt = transparent;
      else delete body.transparentPrompt;
      if (isAudiocppEngine(body.engine)) {
        body.family = $("#mf-family").value.trim();
        body.mode = $("#mf-mode").value;
        body.voice = $("#mf-voice").value.trim();
        if (!body.voice) delete body.voice;
      }
      if (!body.mmproj) delete body.mmproj;
      if (!Object.keys(body.extraFiles).length) delete body.extraFiles;
      if (!Object.keys(body.env).length) delete body.env;
      await POST("/hemera/api/models", body);
      closeModal();
      toast("Model '" + body.name + "' saved");
      navigate();
    } catch (e) { fail(e); }
  };
}

function removeModelDialog(name) {
  const m = (CONFIG.models || []).find(x => x.name === name);
  openModal(`
    <h3>Remove model '${esc(name)}'</h3>
    <p class="small">Removes the configuration entry only. <strong>The model file stays on disk</strong>
    and can be configured again at any time.</p>
    ${m && m.file ? `<p class="small mono muted">${esc(m.file)}</p>` : ""}
    <div class="row" style="margin-top:14px">
      <button class="btn danger" id="dm-ok">Remove configuration</button>
      <button class="btn" id="dm-cancel">Cancel</button>
    </div>`);
  $("#dm-cancel").onclick = closeModal;
  $("#dm-ok").onclick = async () => {
    try {
      await DEL("/hemera/api/models?name=" + encodeURIComponent(name));
      closeModal();
      toast("Removed configuration for '" + name + "' (file kept)");
      navigate();
    } catch (e) { fail(e); }
  };
}

function deleteFileDialog(file) {
  const users = file.usedBy || [];
  openModal(`
    <h3>Delete file from disk</h3>
    <p class="small mono">${esc(file.path)}</p>
    <p class="small">This permanently deletes ${file.parts > 1 ? "all <strong>" + file.parts + " parts</strong> of this model" : "the file"}
    (${humanSize(file.size)}) from disk. It cannot be undone — you would have to download the model again.</p>
    ${users.length ? `<div class="card" style="border-color:var(--danger)">
        <strong class="small">These ${users.length} configured model${users.length > 1 ? "s" : ""} will also be deleted:</strong>
        <div style="margin-top:6px">${users.map(u => `<span class="badge danger">${esc(u)}</span>`).join("")}</div>
      </div>` : '<p class="small muted">No configured model uses this file.</p>'}
    <label>Type the file name to confirm: <span class="mono">${esc(file.name)}</span></label>
    <input type="text" id="df-confirm" class="mono" autocomplete="off">
    <div class="row" style="margin-top:14px">
      <button class="btn danger" id="df-ok" disabled>Delete permanently</button>
      <button class="btn" id="df-cancel">Cancel</button>
    </div>`);
  $("#df-cancel").onclick = closeModal;
  $("#df-confirm").oninput = ev => { $("#df-ok").disabled = ev.target.value.trim() !== file.name; };
  $("#df-ok").onclick = async () => {
    try {
      const res = await DEL("/hemera/api/files?path=" + encodeURIComponent(file.path));
      closeModal();
      toast("Deleted " + res.deletedFiles.length + " file(s)"
        + (res.removedModels.length ? " and " + res.removedModels.length + " configured model(s)" : ""));
      navigate();
    } catch (e) { fail(e); }
  };
}

let loadTimer = null;
function pollLoading() {
  clearTimeout(loadTimer);
  loadTimer = setTimeout(async () => {
    try {
      const st = await GET("/hemera/api/status");
      const active = (st.loading || []).filter(l => !l.error);
      // Re-rendering replaces the whole section. Doing that under an open dialog resets the
      // form the user is filling in, so hold off until they are done — polling continues, the
      // list just catches up when the dialog closes.
      if (!modalOpen()) {
        const sec = currentSection();
        // The scan re-reads gguf headers off disk; far too heavy to repeat every 2s, and
        // nothing it returns changes while a model is loading.
        if (sec === "models") await renderModels(true);
        else if (sec === "dashboard") await renderDashboard();
      }
      if (active.length) pollLoading();
    } catch (e) { /* transient */ }
  }, 2000);
}

// ---------------------------------------------------------------- engines

async function renderEngines() {
  USAGE = await GET("/hemera/api/engines/usage");
  LIBS = await GET("/hemera/api/engines/libraries").catch(() => ({}));
  const el = $("#sec-engines");
  const engines = CONFIG.engines || {};

  const blocks = Object.entries(engines).map(([name, e]) => {
    const installed = (e.installed || []).slice().sort((a, b) => (b.version || "").localeCompare(a.version || "", undefined, { numeric: true }));
    const rows = installed.map(i => {
      const key = name + "/" + i.version + "/" + i.variant;
      const used = USAGE[key] || [];
      const lib = LIBS[key];
      let libCell = '<span class="muted small">-</span>';
      if (lib) {
        if (lib.complete) {
          const dirs = Object.values(lib.resolved || {});
          const where = [...new Set(dirs)];
          libCell = where.length
            ? `<span class="badge ok" title="${esc(where.join("\n"))}">found: ${esc(where.map(basename).join(", "))}</span>`
            : '<span class="badge ok">self-contained</span>';
        } else {
          libCell = `<span class="badge danger" title="${esc(lib.missing.join("\n"))}">missing ${lib.missing.length}</span>`;
        }
      }
      return `
      <tr>
        <td class="mono">${esc(i.version)}</td>
        <td class="mono small">${esc(i.variant)}</td>
        <td class="small muted">${esc((i.installedAt || "").slice(0, 10))}</td>
        <td>${libCell}</td>
        <td>${used.map(u => `<span class="badge ok">${esc(u)}</span>`).join("") || '<span class="badge">unused</span>'}</td>
        <td><button class="btn danger xs" data-rm-engine="${esc(name)}" data-version="${esc(i.version)}"
             data-variant="${esc(i.variant)}" ${used.length ? "disabled title='in use'" : ""}>Remove</button></td>
      </tr>`;
    }).join("");
    return `
    <div class="card">
      <div class="row spread">
        <h3>${esc(name)} <span class="muted small">${esc(e.repo || (e.binaryPath ? "manual binary" : ""))}</span></h3>
        <span>
          ${e.repo ? `<button class="btn xs primary" data-releases="${esc(name)}">Check releases</button>` : ""}
          ${e.binaryPath !== undefined ? `<button class="btn xs" data-editengine="${esc(name)}">Edit</button>
            <button class="btn danger xs" data-delengine="${esc(name)}">Remove</button>` : ""}
        </span>
      </div>
      ${e.binaryPath !== undefined ? `<div class="small muted mono" style="word-break:break-all">${esc(e.binaryPath)}
        ${e.healthPath ? " · health " + esc(e.healthPath) : ""}
        ${(() => { const l = LIBS[name + "//"]; if (!l) return "";
          return l.complete ? '<span class="badge ok">libraries ok</span>'
            : '<span class="badge danger" title="' + esc(l.missing.join("\n")) + '">missing ' + l.missing.length + ' librar' + (l.missing.length === 1 ? "y" : "ies") + '</span>'; })()}</div>
        <div class="small mono muted" style="margin-top:4px">${esc((e.defaultArgs || []).join(" "))}</div>` : ""}
      ${e.repo ? `<div class="tablewrap"><table>
        <tr><th>Version</th><th>Variant</th><th>Installed</th><th>Runtime libs</th><th>Used by models</th><th></th></tr>
        ${rows || '<tr><td colspan="6" class="muted">No binaries installed yet.</td></tr>'}
      </table></div>` : ""}
      ${e.repo ? `<p class="small muted">Older versions are kept as rollback history — pin a model to a previous
      version in its edit form if a new binary misbehaves.
      <strong>Runtime libs</strong> shows whether the GPU runtime this build needs (ROCm, CUDA, oneAPI…)
      was found on this machine; if it says <em>missing</em>, the engine would silently fall back to CPU —
      hover for the exact library names, and add its directory under Settings.</p>` : ""}
      <div id="releases-${esc(name)}"></div>
    </div>`;
  }).join("");

  paint(el, `
    <div class="row spread"><h2>Engines</h2>
      <button class="btn xs primary" id="engine-new">Add engine</button></div>
    <div id="engine-progress"></div>${blocks}
    <div class="card small muted">
      <strong>Managed engines</strong> (with a GitHub repo) are downloaded and version-managed by hemera.
      <strong>Custom engines</strong> point at a binary you installed yourself — use
      <span class="mono">{port}</span>, <span class="mono">{file}</span> and <span class="mono">{mmproj}</span>
      in the arguments and hemera substitutes them when launching a model.
    </div>`);
  $("#engine-new").onclick = () => engineForm(null);
  $$("[data-editengine]", el).forEach(b => b.onclick = () => engineForm(b.dataset.editengine));
  $$("[data-delengine]", el).forEach(b => b.onclick = async () => {
    const n = b.dataset.delengine;
    const inUse = (CONFIG.models || []).filter(m => (m.engine || "llama.cpp") === n).map(m => m.name);
    if (inUse.length) { toast("Engine is used by: " + inUse.join(", "), true); return; }
    if (!confirm("Remove engine '" + n + "' from the configuration? The binary itself is not deleted.")) return;
    delete CONFIG.engines[n];
    try { await PUT("/hemera/api/config", CONFIG); toast("Engine removed"); navigate(); } catch (e) { fail(e); }
  });
  $$("[data-releases]", el).forEach(b => b.onclick = () => loadReleases(b.dataset.releases).catch(fail));
  $$("[data-rm-engine]", el).forEach(b => b.onclick = async () => {
    if (!confirm("Remove " + b.dataset.rmEngine + " " + b.dataset.version + " " + b.dataset.variant + " from disk?")) return;
    try {
      await DEL("/hemera/api/engines?engine=" + encodeURIComponent(b.dataset.rmEngine)
        + "&version=" + encodeURIComponent(b.dataset.version) + "&variant=" + encodeURIComponent(b.dataset.variant));
      toast("Removed"); navigate();
    } catch (e) { fail(e); }
  });
  renderProgress();
}

const ENGINE_PRESETS = {
  ds4: {
    binaryPath: "binary/ds4/ds4-server",
    healthPath: "/v1/models",
    defaultArgs: "--host 127.0.0.1 --port {port} -m {file}",
    note: "DwarfStar serves OpenAI and Anthropic APIs itself. Add --rocm, --metal or --cpu to pin a backend."
  },
  "ollama-runner": {
    binaryPath: "/usr/local/lib/ollama/llama-server",
    healthPath: "/health",
    defaultArgs: "--no-webui --offline -np 1",
    libraryPaths: "/usr/local/lib/ollama, /usr/local/lib/ollama/rocm_v7_2",
    note: "The llama.cpp fork bundled with ollama. Useful for models ollama can load but upstream " +
          "llama.cpp cannot yet. -m and --mmproj are added automatically. Point libraryPaths at the " +
          "backend subdirectory for your GPU (rocm_v*, vulkan, cuda_v*)."
  },
  custom: { binaryPath: "", healthPath: "/health", defaultArgs: "--host 127.0.0.1 --port {port} -m {file}", note: "" }
};

function engineForm(existingName) {
  const e = existingName ? (CONFIG.engines[existingName] || {}) : {};
  const preset = existingName ? null : "ds4";
  const p = ENGINE_PRESETS[preset] || {};
  openModal(`
    <h3>${existingName ? "Edit engine '" + esc(existingName) + "'" : "Add custom engine"}</h3>
    ${existingName ? "" : `<label>Start from</label>
      <select id="ef-preset">
        <option value="ds4">ds4 / DwarfStar</option>
        <option value="ollama-runner">ollama's bundled llama-server</option>
        <option value="custom">custom binary</option>
      </select>`}
    <div class="formgrid">
      <div class="full"><label>Engine name (referenced by models)</label>
        <input type="text" id="ef-name" value="${esc(existingName || "ds4")}" ${existingName ? "readonly" : ""}></div>
      <div class="full"><label>Server binary path (relative to hemera home, or absolute)</label>
        <input type="text" id="ef-bin" class="mono" value="${esc(e.binaryPath || p.binaryPath || "")}"></div>
      <div><label>Health check path</label>
        <input type="text" id="ef-health" class="mono" value="${esc(e.healthPath || p.healthPath || "/health")}"></div>
      <div><label>Server binary name (for library detection)</label>
        <input type="text" id="ef-serverbin" class="mono" value="${esc(e.serverBin || "")}" placeholder="optional"></div>
      <div class="full"><label>Launch arguments — {port}, {file}, {mmproj} are substituted</label>
        <textarea id="ef-args" class="mono">${esc((e.defaultArgs || []).join(" ") || p.defaultArgs || "")}</textarea></div>
      <div class="full"><label>Extra library directories (comma separated)</label>
        <input type="text" id="ef-libs" class="mono" value="${esc((e.libraryPaths || []).join(", ") || p.libraryPaths || "")}"></div>
    </div>
    <p class="small muted" id="ef-note">${esc(p.note || "")}</p>
    <div class="row" style="margin-top:14px">
      <button class="btn primary" id="ef-save">Save</button>
      <button class="btn" id="ef-cancel">Cancel</button>
    </div>`);
  $("#ef-cancel").onclick = closeModal;
  if ($("#ef-preset")) $("#ef-preset").onchange = ev => {
    const q = ENGINE_PRESETS[ev.target.value] || {};
    $("#ef-name").value = ev.target.value === "custom" ? "" : ev.target.value;
    $("#ef-bin").value = q.binaryPath || "";
    $("#ef-health").value = q.healthPath || "/health";
    $("#ef-args").value = q.defaultArgs || "";
    $("#ef-libs").value = q.libraryPaths || "";
    $("#ef-note").textContent = q.note || "";
  };
  $("#ef-save").onclick = async () => {
    const name = $("#ef-name").value.trim();
    const bin = $("#ef-bin").value.trim();
    if (!name || !bin) { toast("name and binary path are required", true); return; }
    const entry = Object.assign({}, existingName ? e : {}, {
      binaryPath: bin,
      healthPath: $("#ef-health").value.trim() || "/health",
      defaultArgs: $("#ef-args").value.trim().split(/\s+/).filter(Boolean)
    });
    const sb = $("#ef-serverbin").value.trim();
    if (sb) entry.serverBin = sb;
    if (entry.libraryAutoDetect === undefined) entry.libraryAutoDetect = true;
    entry.libraryPaths = $("#ef-libs").value.split(",").map(x => x.trim()).filter(Boolean);
    CONFIG.engines[name] = entry;
    try { await PUT("/hemera/api/config", CONFIG); closeModal(); toast("Engine '" + name + "' saved"); navigate(); }
    catch (err) { fail(err); }
  };
}

async function loadReleases(engine) {
  const holder = $("#releases-" + CSS.escape(engine));
  holder.innerHTML = '<p class="muted small">Loading releases from GitHub…</p>';
  try {
    const data = await GET("/hemera/api/engines/releases?engine=" + encodeURIComponent(engine) + "&count=8");
    RELEASES[engine] = data.releases || [];
    renderReleaseList(engine);
  } catch (e) {
    holder.innerHTML = "";
    fail(e);
  }
}

function renderReleaseList(engine) {
  const holder = $("#releases-" + CSS.escape(engine));
  const tracked = ((CONFIG.engines || {})[engine] || {}).trackedVariants || [];
  const installedKeys = new Set((((CONFIG.engines || {})[engine] || {}).installed || [])
    .map(i => i.version + "/" + i.variant));
  const rows = (RELEASES[engine] || []).map(rel => {
    const assets = (rel.assets || []).filter(a =>
      showAllAssets || tracked.some(t => a.name.includes(t)));
    if (!assets.length) return "";
    const assetRows = assets.map(a => {
      // a tag naming its package ("@magnitudedev/cli@0.3.25") is installed under its version alone
      const version = rel.tag.includes("@") ? rel.tag.slice(rel.tag.lastIndexOf("@") + 1) : rel.tag;
      const installed = [...installedKeys].some(k => k.startsWith(version + "/") && a.name.includes(k.split("/")[1]));
      return `<div class="row spread" style="padding:3px 0">
        <span class="mono small">${esc(a.name)} <span class="muted">(${humanSize(a.size)})</span></span>
        <button class="btn xs ${installed ? "" : "primary"}" data-install="${esc(engine)}"
          data-tag="${esc(rel.tag)}" data-asset="${esc(a.name)}" data-url="${esc(a.url)}">
          ${installed ? "Reinstall" : "Install"}</button>
      </div>`;
    }).join("");
    return `<div style="margin-top:10px"><strong class="mono">${esc(rel.tag)}</strong>
      <span class="muted small">${esc((rel.published || "").slice(0, 10))}</span>${assetRows}</div>`;
  }).join("");
  holder.innerHTML = `
    <div class="row spread" style="margin-top:10px">
      <h3>Available releases</h3>
      <label class="row small" style="margin:0"><input type="checkbox" id="rel-all-${esc(engine)}"
        ${showAllAssets ? "checked" : ""} style="width:auto"> show all assets (not just tracked variants)</label>
    </div>
    ${rows || '<p class="muted small">No assets match the tracked variants (' + esc(tracked.join(", ")) + '). Enable "show all assets".</p>'}`;
  $("#rel-all-" + CSS.escape(engine)).onchange = ev => { showAllAssets = ev.target.checked; renderReleaseList(engine); };
  $$("[data-install]", holder).forEach(b => b.onclick = async () => {
    try {
      await POST("/hemera/api/engines/install",
        { engine: b.dataset.install, tag: b.dataset.tag, asset: b.dataset.asset, url: b.dataset.url });
      toast("Download started: " + b.dataset.asset);
      pollProgress();
    } catch (e) { fail(e); }
  });
}

let progressTimer = null;
async function renderProgress() {
  const holder = $("#engine-progress");
  if (!holder) return;
  try {
    const jobs = await GET("/hemera/api/engines/progress");
    const active = Object.values(jobs).filter(j => j.status === "downloading" || j.status === "extracting" || j.status === "starting");
    const recent = Object.values(jobs).filter(j => j.status === "error");
    const items = [...active, ...recent].map(j => {
      const pct = j.total > 0 ? Math.round(100 * j.done / j.total) : 0;
      return `<div class="card">
        <div class="row spread"><span class="mono small">${esc(j.engine)} ${esc(j.version)} — ${esc(j.asset)}</span>
        <span class="badge ${j.status === "error" ? "danger" : "warn"}">${esc(j.status)}</span></div>
        ${j.status === "downloading" ? `<div class="bar"><div class="fill" style="width:${pct}%"></div></div>
          <div class="small muted">${humanSize(j.done)} / ${humanSize(j.total)} (${pct}%)</div>` : ""}
        ${j.error ? `<div class="small" style="color:var(--danger)">${esc(j.error)}</div>` : ""}
      </div>`;
    }).join("");
    holder.innerHTML = items;
    if (active.length) pollProgress();
    else if (progressTimer) { clearTimeout(progressTimer); progressTimer = null; }
  } catch (e) { /* ignore */ }
}
function pollProgress() {
  clearTimeout(progressTimer);
  progressTimer = setTimeout(async () => {
    await renderProgress();
    // refresh installed table when a job finished
    const jobs = await GET("/hemera/api/engines/progress").catch(() => ({}));
    if (Object.values(jobs).every(j => j.status !== "downloading" && j.status !== "extracting" && j.status !== "starting")
      && currentSection() === "engines" && !modalOpen()) navigate();
  }, 1500);
}

// ---------------------------------------------------------------- directories

function renderDirs() {
  const el = $("#sec-dirs");
  const dirs = CONFIG.modelDirs || [];
  paint(el, `
    <h2>Model directories</h2>
    <div class="card">
      <div class="tablewrap"><table>
        <tr><th>Directory</th><th></th></tr>
        ${dirs.map((d, i) => `<tr><td class="mono">${esc(d)}</td>
          <td><button class="btn danger xs" data-rmdir="${i}">Remove</button></td></tr>`).join("")
          || '<tr><td colspan="2" class="muted">No directories configured.</td></tr>'}
      </table></div>
      <div class="row" style="margin-top:12px">
        <input type="text" id="dir-new" class="mono grow" placeholder="/path/to/gguf-models or /usr/share/ollama/.ollama/models">
        <button class="btn primary" id="dir-add">Add</button>
      </div>
      <p class="small muted">Directories are scanned recursively for <span class="mono">.gguf</span> files
      (multi-part models are grouped; mmproj/mtp companions detected).
      A directory containing <span class="mono">manifests/</span> + <span class="mono">blobs/</span>
      is read as an ollama repository — its models appear in the scan, and files inside it are never deleted by hemera.</p>
    </div>
    <div id="comfy"></div>`);
  renderComfy();
  $("#dir-add").onclick = async () => {
    const v = $("#dir-new").value.trim();
    if (!v) return;
    CONFIG.modelDirs = [...dirs, v];
    try { await PUT("/hemera/api/config", CONFIG); toast("Directory added"); navigate(); } catch (e) { fail(e); }
  };
  $$("[data-rmdir]", el).forEach(b => b.onclick = async () => {
    CONFIG.modelDirs = dirs.filter((_, i) => i !== +b.dataset.rmdir);
    try { await PUT("/hemera/api/config", CONFIG); toast("Directory removed"); navigate(); } catch (e) { fail(e); }
  });
}

// ---------------------------------------------------------------- comfyui

/**
 * ComfyUI is pointed at rather than configured: hemera asks it what it has, so this card is
 * two fields and a report of what came back.
 */
async function renderComfy(refresh) {
  const el = $("#comfy");
  if (!el) return;
  const c = CONFIG.comfyui || {};
  let st = null;
  try { st = await GET("/hemera/api/comfyui" + (refresh ? "?refresh=1" : "")); } catch (e) { fail(e); }
  let recipes = [];
  try { recipes = (await GET("/hemera/api/comfyui/recipes")).data; } catch (e) { fail(e); }
  if (!$("#comfy")) return;
  const models = (st && st.models) || [];
  const loose = (st && st.unassigned) || [];
  const state = !st || !st.configured ? '<span class="badge">not configured</span>'
    : st.reachable ? `<span class="badge ok">connected</span> <span class="small muted">ComfyUI ${esc(st.version || "")}${st.startedByHemera ? ", started by hemera" : ""}</span>`
    : `<span class="badge danger">unreachable</span> <span class="small muted">${esc(st.error || "")}</span>`;
  const ctl = !st || !st.canControl ? ""
    : st.starting ? `<span class="badge warn">starting…</span>`
    : st.reachable ? (st.startedByHemera ? `<button class="btn" id="comfy-restart">Restart</button> <button class="btn" id="comfy-stop">Stop</button>` : "")
    : `<button class="btn primary" id="comfy-start">Start ComfyUI</button>`;
  const crashed = st && st.exited
    ? `<p class="small" style="color:var(--danger);margin-top:10px">ComfyUI stopped on its own — ${esc(st.exited.reason)} (exit code ${esc(st.exited.code)}). ` +
      `It starts again by itself when a job needs it, or press Start.</p>` : "";
  const output = st && st.output && st.output.length
    ? `<details style="margin-top:8px"><summary class="small muted">ComfyUI's last output</summary>
        <pre class="mono small" style="white-space:pre-wrap;max-height:240px;overflow:auto">${esc(st.output.join("\n"))}</pre></details>` : "";
  const byId = Object.fromEntries(recipes.map(r => [r.id, r]));
  const rows = models.map(m => `<tr>
      <td data-label="Model" class="mono">${esc(m.id)}</td>
      <td data-label="Makes"><span class="badge warn">${esc(m.kind)}</span></td>
      <td data-label="Family">${esc(m.title)}${byId[m.recipe] && byId[m.recipe].source === "ComfyUI template"
        ? '<div class="small muted">from a ComfyUI template</div>' : ""}</td>
      <td data-label="Status">${m.ready ? '<span class="badge ok">offered</span>'
        : `<span class="badge danger">incomplete</span><div class="small muted">${m.problems.map(esc).join("<br>")}</div>`}</td>
    </tr>`).join("");
  const looseRows = loose.map((f, i) => `<tr>
      <td data-label="File" class="mono">${esc(f.file)}${(f.templates || []).map(t =>
        `<div class="small muted" style="font-family:inherit">ComfyUI template “${esc(t.title)}” fits, but: ${t.problems.map(esc).join("; ")}</div>`).join("")}</td>
      <td data-label="Use as"><div class="row"><select data-comfy-recipe="${i}">
        ${f.recipes.map(r => `<option>${esc(r)}</option>`).join("")}</select>
        <button class="btn xs" data-comfy-assign="${i}">Assign</button>
        <button class="btn xs" data-comfy-hide="${i}">Hide</button></div></td>
    </tr>`).join("");
  const recipeRow = (r) => {
    const i = recipes.indexOf(r);
    const used = models.filter(m => m.recipe === r.id).length;
    const original = r.builtin || !!r.template;
    const act = r.disabled ? `<button class="btn xs" data-recipe-restore="${i}">Switch on</button>`
      : `<button class="btn xs" data-recipe-edit="${i}">Edit</button>` + (r.source === "built-in" || r.source === "ComfyUI template"
        ? ` <button class="btn xs danger" data-recipe-off="${i}">Switch off</button>`
        : ` <button class="btn xs danger" data-recipe-del="${i}">${original ? "Revert" : "Delete"}</button>`);
    return `<tr>
      <td data-label="Recipe" class="mono">${esc(r.template ? r.title : r.id)}${r.template ? `<div class="small muted">${esc(r.id)}</div>` : ""}${r.error ? `<div class="small" style="color:var(--danger)">${esc(r.error)}</div>` : ""}</td>
      <td data-label="Makes">${r.kind ? `<span class="badge warn">${esc(r.kind)}</span>` : ""}</td>
      <td data-label="Source">${esc(r.source)}</td>
      <td data-label="Models">${r.disabled ? "" : used}</td>
      <td data-label="">${act}</td>
    </tr>`;
  };
  // ComfyUI's own templates number in the hundreds: the ones in use first, all of them folded away
  const fromTemplate = (r) => r.source === "ComfyUI template";
  const inUse = (r) => models.some(m => m.recipe === r.id);
  const recipeRows = recipes.filter(r => !fromTemplate(r)).map(recipeRow).join("");
  const tplRecipes = recipes.filter(fromTemplate).sort((a, b) => inUse(b) - inUse(a) || a.title.localeCompare(b.title));
  const tplState = st && st.templates;
  const tplLine = !tplState ? ""
    : tplState.state === "read" ? `${tplState.usable} of the ${tplState.local} templates that run on this machine can serve as recipes; ${tplRecipes.filter(inUse).length} are in use.`
    : tplState.state === "switched off" ? "Switched off (comfyui.templates is false)."
    : tplState.state === "unavailable" ? `Not available from this ComfyUI: ${esc(tplState.error || "")}`
    : "Not read yet — hemera reads them once ComfyUI is running.";
  const tplBlock = `<details style="margin-top:12px"${tplRecipes.some(inUse) ? " open" : ""}>
      <summary><strong>From ComfyUI's workflow templates</strong> <span class="small muted">${tplLine}</span></summary>
      <p class="small muted">ComfyUI ships workflow templates for the models it supports, each naming the files it needs.
      hemera turns each one that can run unattended (one result, at most one image in) into a recipe, and uses it for
      files no recipe above claims. Edit one to keep your own version of it.</p>
      ${tplRecipes.length ? `<div class="tablewrap"><table class="stack">
        <tr><th>Template</th><th>Makes</th><th>Source</th><th>Models</th><th></th></tr>${tplRecipes.map(recipeRow).join("")}</table></div>` : ""}
    </details>`;
  paint(el, `
    <h2>ComfyUI</h2>
    <div class="card">
      <p class="small muted">Image, video and 3D models that live in a ComfyUI install. hemera asks ComfyUI which
      model files and nodes it has and offers every model a recipe covers — hemera's built-in recipes, your own, and
      ComfyUI's own workflow templates. Nothing is installed into ComfyUI, and a file of a known family added to its
      folders appears here by itself.</p>
      <div class="formgrid">
        <div><label>ComfyUI folder (the one containing main.py) — hemera starts it when needed</label>
          <input type="text" id="comfy-dir" class="mono" value="${esc(c.dir || "")}" placeholder="/path/to/ComfyUI"></div>
        <div><label>URL (only if it runs elsewhere, or on another port)</label>
          <input type="text" id="comfy-url" class="mono" value="${esc(c.url || "")}" placeholder="http://127.0.0.1:8188"></div>
      </div>
      <div class="row" style="margin-top:12px">
        <button class="btn primary" id="comfy-save">Save</button>
        <button class="btn" id="comfy-refresh">Look again</button>
        ${ctl}
        <span>${state}</span>
      </div>
      ${crashed}${output}
      ${rows ? `<div class="tablewrap" style="margin-top:12px"><table class="stack">
        <tr><th>Model</th><th>Makes</th><th>Family</th><th>Status</th></tr>${rows}</table></div>` : ""}
      <h3 style="margin-top:16px">Recipes</h3>
      <p class="small muted">A recipe tells hemera how to run one family of models: which files make it up, the
      workflow to build, and the parameters a client may set. Edit one, add your own, or switch a built-in off.</p>
      <div class="tablewrap"><table class="stack">
        <tr><th>Recipe</th><th>Makes</th><th>Source</th><th>Models</th><th></th></tr>${recipeRows}</table></div>
      <div class="row" style="margin-top:8px"><button class="btn" id="recipe-new">New recipe</button></div>
      ${tplBlock}
      ${looseRows ? `<h3 style="margin-top:16px">Not recognised</h3>
        <p class="small muted">Model files no recipe recognises, and no ComfyUI template either. If one is a variant
        of a family hemera knows, say which; otherwise make a recipe for it from a workflow that runs it.</p>
        <div class="tablewrap"><table class="stack"><tr><th>File</th><th>Use as</th></tr>${looseRows}</table></div>` : ""}
    </div>`);
  const save = async (msg) => {
    try { await PUT("/hemera/api/config", CONFIG); toast(msg); renderComfy(true); } catch (e) { fail(e); }
  };
  $("#comfy-save").onclick = () => {
    const dir = $("#comfy-dir").value.trim(), url = $("#comfy-url").value.trim();
    const next = Object.assign({}, c);
    if (dir) next.dir = dir; else delete next.dir;
    if (url) next.url = url; else delete next.url;
    if (Object.keys(next).length) CONFIG.comfyui = next; else delete CONFIG.comfyui;
    save("ComfyUI settings saved");
  };
  $("#comfy-refresh").onclick = () => renderComfy(true);
  const control = async (action, force) => {
    try {
      await POST("/hemera/api/comfyui/control", { action, force: !!force });
      toast(action === "stop" ? "ComfyUI stopped" : "Starting ComfyUI — it can take a minute or two");
      renderComfy(true);
    } catch (e) {
      const m = String(e.message || e);
      if (m.includes("force=1") && confirm(m.replace(/ Send force=1.*$/, "") + "\n\nDo it anyway?")) return control(action, true);
      fail(e);
    }
  };
  [["start", "#comfy-start"], ["restart", "#comfy-restart"], ["stop", "#comfy-stop"]].forEach(([a, sel]) => {
    if ($(sel)) $(sel).onclick = () => control(a);
  });
  if (st && st.starting) setTimeout(() => { if ($("#comfy-refresh")) renderComfy(true); }, 3000);
  const assign = (i, recipe) => {
    CONFIG.comfyui = Object.assign({}, c, { assign: Object.assign({}, c.assign, { [loose[i].file]: recipe }) });
    save(recipe === "-" ? "File hidden" : "File assigned");
  };
  $$("[data-comfy-assign]", el).forEach(b => b.onclick = () =>
    assign(+b.dataset.comfyAssign, $(`[data-comfy-recipe="${b.dataset.comfyAssign}"]`, el).value));
  $$("[data-comfy-hide]", el).forEach(b => b.onclick = () => assign(+b.dataset.comfyHide, "-"));

  const done = async (p, msg) => {
    try { const r = await p; toast(msg + (r && r.warnings && r.warnings.length ? " — " + r.warnings.join("; ") : "")); renderComfy(true); }
    catch (e) { fail(e); }
  };
  $$("[data-recipe-edit]", el).forEach(b => b.onclick = () => editRecipe(recipes[+b.dataset.recipeEdit]));
  $$("[data-recipe-off]", el).forEach(b => b.onclick = () => {
    const r = recipes[+b.dataset.recipeOff];
    if (confirm("Switch off '" + r.id + "'? Models that use it stop being offered; it can be switched on again."))
      done(PUT("/hemera/api/comfyui/recipes/" + encodeURIComponent(r.id), { id: r.id, disabled: true }), "Recipe switched off");
  });
  $$("[data-recipe-restore]", el).forEach(b => b.onclick = () =>
    done(DEL("/hemera/api/comfyui/recipes/" + encodeURIComponent(recipes[+b.dataset.recipeRestore].id)), "Recipe switched on"));
  $$("[data-recipe-del]", el).forEach(b => b.onclick = () => {
    const r = recipes[+b.dataset.recipeDel];
    const original = r.builtin || !!r.template;
    if (confirm(original ? "Drop your changes to '" + r.id + "' and use the " + (r.builtin ? "built-in" : "ComfyUI template") + " again?" : "Delete recipe '" + r.id + "'?"))
      done(DEL("/hemera/api/comfyui/recipes/" + encodeURIComponent(r.id)), original ? "Back to the original" : "Recipe deleted");
  });
  $("#recipe-new").onclick = () => editRecipe(null);
}

/**
 * The recipe editor. A recipe is a form here, not a document: the files a model family needs, the
 * settings a client may change, and which node produces the result. It is filled in from a
 * workflow exported from ComfyUI ("Save (API Format)") — hemera reads the workflow against what
 * ComfyUI knows about each node, drafts the recipe, and the user adjusts it. Any other input of
 * any node in the workflow can be added as a setting with one click, so nothing ComfyUI can do is
 * out of reach. The JSON itself stays available for the odd thing a form cannot say.
 */
async function editRecipe(r) {
  let rec = r ? JSON.parse(JSON.stringify(r.recipe)) : null;
  const isNew = !r;
  let cands = [], outs = [], notes = [], asJson = false, previewTimer = null;
  const card = $("#modal-card");
  const API = "/hemera/api/comfyui/recipes";
  openModal(`<p class="muted">Reading the workflow…</p>`);
  card.classList.add("wide");

  const draft = (workflow, title) => POST(API + "/draft", { workflow, title });
  if (rec) {
    try { const d = await draft(rec.graph); cands = d.candidates; outs = d.outputs; }
    catch (e) { notes = ["Settings can't be added from the workflow right now: " + e.message]; }
  }

  const refsOf = p => {
    const out = [...(p.set || []), ...Object.keys(p.link || {})];
    for (const v of Object.values(p.apply || {})) out.push(...Object.keys(v));
    if (p.values && !Array.isArray(p.values)) for (const v of Object.values(p.values)) out.push(...Object.keys(v));
    return out;
  };
  const used = () => {
    const s = new Set(rec.model.set || []);
    Object.values(rec.components || {}).forEach(c => (c.set || []).forEach(x => s.add(x)));
    Object.values(rec.params || {}).forEach(p => refsOf(p).forEach(x => s.add(x)));
    return s;
  };
  const where = ref => {
    const [node, ...rest] = ref.split("."), n = (rec.graph || {})[node] || {};
    return ((n._meta && n._meta.title) || n.class_type || "node " + node) + " · " + rest.join(".");
  };
  const lines = m => (Array.isArray(m) ? m : m ? [m] : []).join("\n");
  const numOrText = v => v === "" ? undefined : (isFinite(+v) ? +v : v);

  function paramRow(name, p) {
    const num = p.type === "int" || p.type === "number";
    const vals = Array.isArray(p.values) ? p.values : p.values ? Object.keys(p.values) : null;
    const dflt = p.type === "bool"
      ? `<label><input type="checkbox" data-p="${esc(name)}" data-k="default" ${p.default ? "checked" : ""}> on by default</label>`
      : p.type === "enum" && vals
      ? `<select data-p="${esc(name)}" data-k="default">${vals.map(v => `<option ${v === p.default ? "selected" : ""}>${esc(v)}</option>`).join("")}</select>`
      : p.type === "image" ? `<span class="small muted">an image</span>`
      : `<input type="text" data-p="${esc(name)}" data-k="default" value="${esc(p.default == null ? "" : p.default)}" ${p.type === "string" ? 'placeholder="(empty)"' : ""}>`;
    const advanced = p.apply || p.link && p.type !== "image" || p.requires || (p.values && !Array.isArray(p.values));
    return `<div class="rc-prm">
      <div class="grid">
        <div><label>Name clients use</label><input type="text" data-pname="${esc(name)}" value="${esc(name)}"></div>
        <div><label>${esc(p.type)} — default</label>${dflt}</div>
        <div>${num ? `<label>Min</label><input type="text" data-p="${esc(name)}" data-k="min" value="${esc(p.min == null ? "" : p.min)}">` : ""}</div>
        <div>${num ? `<label>Max</label><input type="text" data-p="${esc(name)}" data-k="max" value="${esc(p.max == null ? "" : p.max)}">` : ""}</div>
        <div><button class="btn xs danger" data-pdel="${esc(name)}">Remove</button></div>
      </div>
      <div class="row" style="margin-top:6px">
        <input type="text" style="flex:1;min-width:200px" data-p="${esc(name)}" data-k="description" value="${esc(p.description || "")}" placeholder="What it does (shown to the client's developers)">
        ${p.type === "string" || p.type === "image" ? `<label style="margin:0"><input type="checkbox" data-p="${esc(name)}" data-k="required" ${p.required ? "checked" : ""}> required</label>` : ""}
      </div>
      <div class="small muted" style="margin-top:4px">${advanced ? "Does more than set one field — edit as JSON to change how. " : ""}fills ${(p.set || []).map(x => esc(where(x))).join(", ") || "—"}</div>
    </div>`;
  }

  function draw() {
    const top = $("#modal").scrollTop;
    const importBox = `<details ${rec ? "" : "open"} class="rc-sec" style="border-top:0;margin-top:8px;padding-top:0">
        <summary><strong>${rec ? "Use a different workflow" : "Start from a ComfyUI workflow"}</strong></summary>
        <p class="small muted">Build and test the workflow in ComfyUI, then use its menu's <em>Save (API Format)</em> and give
        hemera the file (or paste its contents). hemera works out the model files, the prompt, seed and size, and which node
        makes the result; you adjust the rest below.</p>
        <input type="file" id="rc-file" accept=".json,application/json">
        <textarea id="rc-wf" class="mono" style="min-height:90px;margin-top:8px" spellcheck="false" placeholder='{ "1": { "class_type": "UNETLoader", … } }'></textarea>
        <div class="row" style="margin-top:8px"><button class="btn" id="rc-read">Read workflow</button></div>
      </details>`;
    if (asJson) {
      card.innerHTML = `<h2>${isNew ? "New recipe" : "Edit recipe — " + esc(rec.id)} <span class="small muted">(JSON)</span></h2>
        <textarea id="rc-json" class="mono" style="width:100%;min-height:55vh;white-space:pre" spellcheck="false">${esc(JSON.stringify(rec, null, 1))}</textarea>
        <div class="row actions"><button class="btn primary" id="rc-save">Save</button>
          <button class="btn" id="rc-form">Back to the form</button><button class="btn" id="rc-cancel">Cancel</button></div>`;
    } else if (!rec) {
      card.innerHTML = `<h2>New recipe</h2>${importBox}
        <div class="row actions"><button class="btn" id="rc-blank">Start without a workflow</button><button class="btn" id="rc-cancel">Cancel</button></div>`;
    } else {
      const u = used(), fileRefs = new Set([...(rec.model.set || [])]);
      Object.values(rec.components || {}).forEach(c => (c.set || []).forEach(x => fileRefs.add(x)));
      const free = cands.filter(c => !u.has(c.ref) && !fileRefs.has(c.ref) && c.type !== "image" || c.type === "image" && !u.has(c.ref));
      const groups = {};
      free.forEach(c => (groups[c.node + " " + c.title] = groups[c.node + " " + c.title] || []).push(c));
      const comps = Object.entries(rec.components || {});
      const outOpts = outs.length ? outs.map(o => `<option value="${esc(o.node)}" data-kind="${esc(o.kind)}" ${o.node === rec.output.node ? "selected" : ""}>${esc(o.title)} (${esc(o.class)}, node ${esc(o.node)}) — ${esc(o.kind)}</option>`).join("")
        : "";
      card.innerHTML = `<h2>${isNew ? "New recipe" : "Edit recipe — " + esc(rec.id)}</h2>
        ${r && r.builtin ? `<p class="small muted">Built in: saving stores your version beside it, and <em>Revert</em> brings the original back.</p>` : ""}
        ${r && r.template && !r.builtin ? `<p class="small muted">Drafted from ComfyUI's template “${esc(r.template)}”: saving stores your version, used instead of it, and <em>Revert</em> brings the template's back.</p>` : ""}
        ${notes.length ? `<ul class="small" style="color:var(--accent);margin:6px 0 0 18px">${notes.map(n => `<li>${esc(n)}</li>`).join("")}</ul>` : ""}
        ${importBox}
        <div class="rc-sec"><h3>About</h3>
          <div class="formgrid">
            <div><label>Id (what the recipe is called)</label><input type="text" data-f="id" value="${esc(rec.id)}" ${isNew ? "" : "disabled"}></div>
            <div><label>Name</label><input type="text" data-f="title" value="${esc(rec.title || "")}"></div>
            <div><label>Makes</label><select data-f="kind">${["image", "video", "3d"].map(k => `<option ${k === rec.kind ? "selected" : ""}>${k}</option>`).join("")}</select></div>
            <div class="full"><label>Description (shown to clients)</label><input type="text" data-f="description" value="${esc(rec.description || "")}"></div>
          </div></div>
        <div class="rc-sec"><h3>Model files</h3>
          <p class="small muted">Patterns are regular expressions matched against file names in ComfyUI's folders. A file that
          matches becomes a model; if several do, each is offered under its own file name.</p>
          <div class="formgrid">
            <div><label>The model — folder</label><input type="text" class="mono" data-f="mfolder" value="${esc(rec.model.folder || "")}"></div>
            <div><label>File name pattern</label><input type="text" class="mono" data-f="mmatch" value="${esc(rec.model.match || "")}"></div>
          </div>
          <div class="small" id="pv-model"></div>
          ${comps.map(([n, c], i) => `<div class="rc-prm"><div class="grid" style="grid-template-columns:1fr 1fr 2fr auto">
              <div><label>Also needs</label><input type="text" data-pcname="${esc(n)}" value="${esc(n)}"></div>
              <div><label>Folder</label><input type="text" class="mono" data-c="${esc(n)}" data-k="folder" value="${esc(c.folder || "")}"></div>
              <div><label>Patterns, best first (one per line)</label><textarea class="mono" wrap="off" style="min-height:44px" data-c="${esc(n)}" data-k="match">${esc(lines(c.match))}</textarea></div>
              <div><label style="margin:0"><input type="checkbox" data-c="${esc(n)}" data-k="optional" ${c.optional ? "checked" : ""}> optional</label></div>
            </div><div class="small muted">used by ${(c.set || []).map(x => esc(where(x))).join(", ") || "—"} · <span id="pv-c-${i}"></span></div></div>`).join("")}
        </div>
        <div class="rc-sec"><h3>Settings a client can change</h3>
          <p class="small muted">Everything else in the workflow keeps the value it had when you exported it.</p>
          ${Object.entries(rec.params || {}).map(([n, p]) => paramRow(n, p)).join("") || `<p class="small muted">None yet.</p>`}
          ${Object.keys(groups).length ? `<div style="margin-top:10px"><select id="rc-add"><option value="">Add a setting from the workflow…</option>
            ${Object.entries(groups).map(([g, list]) => `<optgroup label="${esc(list[0].title)} (node ${esc(list[0].node)})">${list.map(c =>
              `<option value="${esc(c.ref)}">${esc(c.input)} — ${esc(c.type)}${c.value !== "" && c.value != null && c.type !== "string" ? " = " + esc(String(c.value)) : ""}</option>`).join("")}</optgroup>`).join("")}
          </select></div>` : ""}
        </div>
        <div class="rc-sec"><h3>Result</h3>
          ${outs.length ? `<select data-f="output">${outOpts}</select>` : `<label>Output node</label><input type="text" data-f="output" value="${esc(rec.output.node || "")}">`}
          <div class="small muted" id="pv-warn" style="margin-top:6px"></div>
        </div>
        <div class="row actions"><button class="btn primary" id="rc-save">Save</button>
          <button class="btn" id="rc-cancel">Cancel</button><button class="btn" id="rc-asjson">Edit as JSON</button></div>`;
    }
    $("#modal").scrollTop = top;
    bind();
    if (rec && !asJson) schedulePreview();
  }

  function schedulePreview() {
    clearTimeout(previewTimer);
    previewTimer = setTimeout(async () => {
      if (!rec || asJson || !$("#pv-model")) return;
      let c;
      try { c = await POST(API + "/check", rec); } catch (e) { return; }
      if (!$("#pv-model")) return;
      const set = (el, html) => { if (el) el.innerHTML = html; };
      if (!c.ok) { set($("#pv-model"), `<span style="color:var(--danger)">${esc(c.error)}</span>`); return; }
      if (!c.reachable) { set($("#pv-model"), `<span class="muted">ComfyUI is not reachable, so nothing can be checked.</span>`); return; }
      set($("#pv-model"), c.models.length
        ? `<span style="color:var(--ok)">Matches ${c.models.length} file${c.models.length > 1 ? "s" : ""} in ${esc(c.modelFolder)}: ${c.models.map(esc).join(", ")}</span>`
        : `<span style="color:var(--danger)">No file in ${esc(c.modelFolder)} matches yet.</span>`);
      c.components.forEach((k, i) => set($("#pv-c-" + i), k.found
        ? `<span style="color:var(--ok)">found ${esc(k.found)}</span>`
        : `<span style="color:${k.optional ? "var(--muted)" : "var(--danger)"}">${k.optional ? "not found (optional)" : "not found in " + esc(k.folder)}</span>`));
      set($("#pv-warn"), c.missingNodes.length ? `<span style="color:var(--danger)">This ComfyUI has no node ${c.missingNodes.map(esc).join(", ")} — update it or install the custom node.</span>` : "");
    }, 400);
  }

  const unique = (base, taken) => { let n = base, i = 2; while (taken[n]) n = base + "_" + i++; return n; };
  const rename = (obj, from, to) => Object.fromEntries(Object.entries(obj).map(([k, v]) => [k === from ? to : k, v]));

  function bind() {
    $("#rc-cancel").onclick = closeModal;
    const file = $("#rc-file");
    if (file) file.onchange = async () => { if (file.files[0]) $("#rc-wf").value = await file.files[0].text(); };
    if ($("#rc-read")) $("#rc-read").onclick = async () => {
      let wf;
      try { wf = JSON.parse($("#rc-wf").value); } catch (e) { return fail("That is not valid JSON: " + e.message); }
      if (rec && Object.keys(rec.params || {}).length && !confirm("Replace this recipe's files, settings and workflow with the new workflow's?")) return;
      try {
        const d = await draft(wf, rec && rec.title);
        const keep = rec && !isNew ? { id: rec.id, title: rec.title, description: rec.description, memoryMB: rec.memoryMB } : {};
        rec = Object.assign(d.recipe, keep.id ? keep : {}); cands = d.candidates; outs = d.outputs; notes = d.notes;
        draw();
      } catch (e) { fail(e); }
    };
    if ($("#rc-blank")) $("#rc-blank").onclick = () => {
      rec = { id: "", title: "", kind: "image", description: "", model: { folder: "diffusion_models", match: "", set: [] },
        components: {}, params: {}, output: { node: "" }, graph: {} };
      draw();
    };
    if ($("#rc-asjson")) $("#rc-asjson").onclick = () => { asJson = true; draw(); };
    if ($("#rc-form")) $("#rc-form").onclick = () => {
      try { rec = JSON.parse($("#rc-json").value); } catch (e) { return fail("That is not valid JSON: " + e.message); }
      asJson = false; draw();
    };
    const add = $("#rc-add");
    if (add) add.onchange = () => {
      const c = cands.find(x => x.ref === add.value);
      if (!c) return;
      const p = { type: c.type };
      if (c.type !== "image" && c.value != null) p.default = c.value;
      ["min", "max", "step"].forEach(k => { if (c[k] != null) p[k] = c[k]; });
      if (c.type === "enum") p.values = c.values;
      p.set = [c.ref];
      const name = unique(c.input.replace(/[^A-Za-z0-9_]/g, "_"), rec.params);
      rec.params[name] = p;
      draw();
    };
    $$("[data-pdel]", card).forEach(b => b.onclick = () => { delete rec.params[b.dataset.pdel]; draw(); });
    if ($("#rc-save")) $("#rc-save").onclick = save;
  }

  card.oninput = card.onchange = e => {
    const t = e.target, d = t.dataset;
    if (!rec || asJson) return;
    const val = t.type === "checkbox" ? t.checked : t.value;
    if (d.f) {
      if (d.f === "mfolder") rec.model.folder = val;
      else if (d.f === "mmatch") rec.model.match = val;
      else if (d.f === "output") {
        rec.output.node = val;
        const o = outs.find(x => x.node === val);
        if (o && e.type === "change") { rec.kind = o.kind; draw(); return; }
      } else rec[d.f] = val;
      if (d.f === "kind" && e.type === "change") draw();
    } else if (d.c && rec.components[d.c]) {
      const c = rec.components[d.c];
      if (d.k === "match") { const l = val.split("\n").map(s => s.trim()).filter(Boolean); c.match = l.length === 1 ? l[0] : l; }
      else if (d.k === "optional") { if (val) c.optional = true; else delete c.optional; }
      else c[d.k] = val;
    } else if (d.p && rec.params[d.p]) {
      const p = rec.params[d.p];
      if (d.k === "default") {
        if (p.type === "bool") p.default = val;
        else if (p.type === "int" || p.type === "number") { const v = numOrText(val); if (v === undefined) delete p.default; else p.default = v; }
        else if (val === "" && p.type !== "string") delete p.default; else p.default = val;
      } else if (d.k === "min" || d.k === "max") { const v = numOrText(val); if (v === undefined) delete p[d.k]; else p[d.k] = v; }
      else if (d.k === "required") { if (val) p.required = true; else delete p.required; }
      else if (d.k === "description") { if (val) p.description = val; else delete p.description; }
    } else if (d.pname !== undefined && e.type === "change") {
      const to = val.trim().replace(/[^A-Za-z0-9_]/g, "_");
      if (to && to !== d.pname && !rec.params[to]) rec.params = rename(rec.params, d.pname, to);
      draw(); return;
    } else if (d.pcname !== undefined && e.type === "change") {
      const to = val.trim().replace(/[^A-Za-z0-9_]/g, "_");
      if (to && to !== d.pcname && !rec.components[to]) rec.components = rename(rec.components, d.pcname, to);
      draw(); return;
    }
    schedulePreview();
  };

  async function save() {
    if (asJson) {
      try { rec = JSON.parse($("#rc-json").value); } catch (e) { return fail("That is not valid JSON: " + e.message); }
    }
    if (!rec.id || !/^[A-Za-z0-9][A-Za-z0-9._-]*$/.test(rec.id)) return fail("The id is needed: letters, digits, '.', '_' and '-'.");
    if (!rec.output.node) return fail("Pick the node that makes the result, under Result.");
    try {
      if (isNew) {
        const have = (await GET(API)).data.find(x => x.id === rec.id);
        if (have && !confirm("A recipe called '" + rec.id + "' already exists (" + have.source + "). Replace it?")) return;
      }
      const out = await PUT(API + "/" + encodeURIComponent(rec.id), rec);
      closeModal();
      toast("Recipe saved" + (out.warnings && out.warnings.length ? " — " + out.warnings.join("; ") : ""));
      renderComfy(true);
    } catch (e) { fail(e); }
  }

  draw();
}

// ---------------------------------------------------------------- proxies

// ---------------------------------------------------------------- images

// Kept outside the render so switching tabs (or a background refresh) doesn't throw away a
// result that took minutes to produce.
let IMG_STATE = { results: [], busy: false };

function renderImages() {
  const el = $("#sec-images");
  const models = (CONFIG.models || []).filter(m => isSdEngine(m.engine)).concat(
    ((COMFY && COMFY.models) || []).filter(m => m.ready && m.kind === "image").map(m => ({ name: m.id })));
  if (!models.length) {
    paint(el, `<h2>Images</h2>
      <div class="card"><p>No image models configured yet.</p>
      <p class="small muted">Install the <strong>sd.cpp</strong> engine in the Engines tab, then pick a
      diffusion model (badged <span class="badge warn">image</span>) in the Models tab. Its VAE and text
      encoder are detected automatically.</p></div>`);
    return;
  }
  const sel = IMG_STATE.model && models.some(m => m.name === IMG_STATE.model)
    ? IMG_STATE.model : models[0].name;
  const transparentCapable = (models.find(m => m.name === sel) || {}).transparentPrompt;

  paint(el, `
    <h2>Images</h2>
    <div class="card">
      <div class="formgrid">
        <div class="full"><label>Prompt</label>
          <textarea id="im-prompt" placeholder="a lovely cat holding a sign that says hemera">${esc(IMG_STATE.prompt || "")}</textarea></div>
        <div><label>Model</label>
          <select id="im-model">${models.map(m => `<option ${m.name === sel ? "selected" : ""}>${esc(m.name)}</option>`).join("")}</select></div>
        <div><label>Size (must divide by 32)</label>
          <input type="text" id="im-size" class="mono" value="${esc(IMG_STATE.size || "1024x1024")}"></div>
        <div><label>Steps</label>
          <input type="number" id="im-steps" value="${esc(IMG_STATE.steps || 20)}"></div>
        <div><label>Seed (-1 = random)</label>
          <input type="number" id="im-seed" value="${esc(IMG_STATE.seed != null ? IMG_STATE.seed : -1)}"></div>
        <div class="full"><label>Reference images — attach to edit instead of generate</label>
          <input type="file" id="im-files" accept="image/*" multiple>
          <p class="small muted">Several are allowed, and the prompt can refer to them in order
          ("put the person from the first image next to the person from the second").</p>
          <label class="row" style="margin:6px 0 0;gap:8px">
            <input type="checkbox" id="im-keepsize" style="width:auto" ${IMG_STATE.keepSize ? "checked" : ""}>
            <span class="small">Keep each reference's own framing — by default they are centre-cropped
            to the output size, which cuts the edges off photos of a different shape (faces included)</span>
          </label></div>
        <div class="full"><label class="row" style="margin:0;gap:8px">
          <input type="checkbox" id="im-transparent" style="width:auto" ${IMG_STATE.transparent ? "checked" : ""}
            ${transparentCapable ? "" : "disabled"}>
          <span>Transparent background${transparentCapable ? "" : " — needs a transparent-prompt template on this model"}</span>
        </label></div>
      </div>
      <div class="row actions">
        <button class="btn primary" id="im-go">${IMG_STATE.busy ? "Working…" : "Generate"}</button>
        <button class="btn danger" id="im-stop" style="${IMG_STATE.busy ? "" : "display:none"}">Stop</button>
        <span class="small muted" id="im-status"></span>
      </div>
    </div>
    <div id="im-results"></div>`);

  const filesInput = $("#im-files");
  const go = $("#im-go");
  const stop = $("#im-stop");
  const status = $("#im-status");

  const label = () => go.textContent = filesInput.files.length
    ? "Edit " + filesInput.files.length + " image" + (filesInput.files.length > 1 ? "s" : "") : "Generate";
  filesInput.onchange = label;
  label();
  $("#im-model").onchange = ev => { IMG_STATE.model = ev.target.value; renderImages(); };

  go.onclick = async () => {
    if (IMG_STATE.busy) return;
    const prompt = $("#im-prompt").value.trim();
    if (!prompt) { toast("Enter a prompt first", true); return; }
    // Naming the request up front is what makes Stop possible: the id is known before the
    // (minutes-long) response arrives, so the cancel endpoint can be told which job to drop.
    const reqId = "ui_" + Date.now().toString(36) + Math.random().toString(36).slice(2, 8);
    const idHeader = { "X-Hemera-Request-Id": reqId };
    IMG_STATE = { ...IMG_STATE, busy: true, stopped: false, reqId, prompt, model: $("#im-model").value,
      size: $("#im-size").value.trim(), steps: +$("#im-steps").value, seed: +$("#im-seed").value,
      transparent: $("#im-transparent").checked, keepSize: $("#im-keepsize").checked };
    go.disabled = true;
    stop.style.display = "";
    const started = Date.now();
    // Generation is slow enough that silence looks like a hang — count up while we wait.
    const tick = setInterval(() => status.textContent =
      "running " + Math.round((Date.now() - started) / 1000) + "s — the first request also loads the model",
      500);
    try {
      const body = { model: IMG_STATE.model, prompt, size: IMG_STATE.size, steps: IMG_STATE.steps };
      if (IMG_STATE.seed >= 0) body.seed = IMG_STATE.seed;
      if (IMG_STATE.transparent) body.background = "transparent";
      let data;
      if (filesInput.files.length) {
        const form = new FormData();
        Object.entries(body).forEach(([k, v]) => form.append(k, v));
        // Multipart fields are all text, so the native option rides along in the prompt's own
        // escape hatch rather than as a form field.
        if (IMG_STATE.keepSize)
          form.set("prompt", prompt + ' <sd_cpp_extra_args>{"auto_resize_ref_image":false}</sd_cpp_extra_args>');
        for (const f of filesInput.files) form.append("image[]", f, f.name);
        data = await postForm("/v1/images/edits", form, idHeader);
      } else {
        data = await POST("/v1/images/generations", body, idHeader);
      }
      const secs = Math.round((Date.now() - started) / 1000);
      IMG_STATE.results = (data.data || []).map(d => ({
        src: "data:image/" + (data.output_format || "png") + ";base64," + d.b64_json,
        prompt, secs, at: new Date().toLocaleTimeString()
      })).concat(IMG_STATE.results).slice(0, 8);
      status.textContent = "done in " + secs + "s";
    } catch (e) {
      // A request we cancelled ourselves comes back as an error; that is the expected outcome.
      if (IMG_STATE.stopped) status.textContent = "stopped — the GPU has been released";
      else { status.textContent = ""; fail(e); }
    } finally {
      clearInterval(tick);
      IMG_STATE.busy = false;
      go.disabled = false;
      stop.style.display = "none";
      paintResults();
    }
  };
  stop.onclick = async () => {
    if (!IMG_STATE.busy || !IMG_STATE.reqId) return;
    IMG_STATE.stopped = true;
    stop.disabled = true;
    try { await POST("/hemera/api/images/cancel", { id: IMG_STATE.reqId }); }
    catch (e) { IMG_STATE.stopped = false; fail(e); }
    finally { stop.disabled = false; }
  };
  paintResults();
}

function paintResults() {
  const holder = $("#im-results");
  if (!holder) return;
  holder.innerHTML = IMG_STATE.results.map((r, i) => `
    <div class="card">
      <img src="${r.src}" alt="${esc(r.prompt)}" style="max-width:100%;border-radius:8px;display:block">
      <div class="row spread" style="margin-top:8px">
        <span class="small muted">${esc(r.at)} · ${r.secs}s · ${esc(r.prompt).slice(0, 80)}</span>
        <a class="btn xs" download="hemera-${i}.png" href="${r.src}">Download</a>
      </div>
    </div>`).join("");
}

function renderProxies() {
  const el = $("#sec-proxies");
  const proxies = CONFIG.proxies || [];
  paint(el, `
    <h2>External model proxies</h2>
    <div class="card">
      <div class="row spread">
        <h3>Configured proxies</h3>
        <button class="btn xs primary" id="proxy-new">New proxy</button>
      </div>
      <div class="tablewrap"><table>
        <tr><th>Name</th><th>Type</th><th>Base URL</th><th>Upstream model</th><th></th></tr>
        ${proxies.map((p, i) => `<tr>
          <td class="mono">${esc(p.name)}</td>
          <td><span class="badge">${esc(p.type || "openai")}</span></td>
          <td class="mono small">${esc(p.baseUrl || "")}</td>
          <td class="mono small">${esc(p.upstreamModel || "")}</td>
          <td><button class="btn xs" data-pedit="${i}">Edit</button>
              <button class="btn danger xs" data-pdel="${i}">Delete</button></td>
        </tr>`).join("") || '<tr><td colspan="5" class="muted">No proxies configured.</td></tr>'}
      </table></div>
      <p class="small muted">Proxy models appear in all three APIs under their name.
      Type <b>openai</b> covers OpenAI, DeepSeek (<span class="mono">https://api.deepseek.com/v1</span>),
      Gemini's OpenAI endpoint (<span class="mono">https://generativelanguage.googleapis.com/v1beta/openai</span>) and
      other OpenAI-compatible services. Type <b>anthropic</b> is the Claude API
      (<span class="mono">https://api.anthropic.com</span>).</p>
    </div>`);
  $("#proxy-new").onclick = () => proxyForm(null);
  $$("[data-pedit]", el).forEach(b => b.onclick = () => proxyForm(proxies[+b.dataset.pedit]));
  $$("[data-pdel]", el).forEach(b => b.onclick = async () => {
    if (!confirm("Delete proxy '" + proxies[+b.dataset.pdel].name + "'?")) return;
    CONFIG.proxies = proxies.filter((_, i) => i !== +b.dataset.pdel);
    try { await PUT("/hemera/api/config", CONFIG); toast("Proxy deleted"); navigate(); } catch (e) { fail(e); }
  });
}

function proxyForm(existing) {
  const p = existing || {};
  openModal(`
    <h3>${existing ? "Edit proxy" : "New proxy"}</h3>
    <div class="formgrid">
      <div><label>Name (model name exposed to clients)</label>
        <input type="text" id="pf-name" value="${esc(p.name || "")}" ${existing ? "readonly" : ""}></div>
      <div><label>Type</label>
        <select id="pf-type">
          <option value="openai" ${p.type !== "anthropic" ? "selected" : ""}>openai (OpenAI-compatible)</option>
          <option value="anthropic" ${p.type === "anthropic" ? "selected" : ""}>anthropic (Claude API)</option>
        </select></div>
      <div class="full"><label>Base URL</label>
        <input type="text" id="pf-url" class="mono" value="${esc(p.baseUrl || "")}"
          placeholder="https://api.deepseek.com/v1"></div>
      <div><label>API key</label>
        <input type="password" id="pf-key" value="${esc(p.apiKey || "")}"></div>
      <div><label>Upstream model id</label>
        <input type="text" id="pf-model" class="mono" value="${esc(p.upstreamModel || "")}"
          placeholder="deepseek-chat"></div>
    </div>
    <div class="row" style="margin-top:16px">
      <button class="btn primary" id="pf-save">Save</button>
      <button class="btn" id="pf-cancel">Cancel</button>
    </div>`);
  $("#pf-cancel").onclick = closeModal;
  $("#pf-save").onclick = async () => {
    const entry = {
      name: $("#pf-name").value.trim(),
      type: $("#pf-type").value,
      baseUrl: $("#pf-url").value.trim(),
      apiKey: $("#pf-key").value,
      upstreamModel: $("#pf-model").value.trim()
    };
    if (!entry.name || !entry.baseUrl) { toast("name and base URL are required", true); return; }
    const list = (CONFIG.proxies || []).filter(x => x.name !== entry.name);
    list.push(entry);
    CONFIG.proxies = list;
    try { await PUT("/hemera/api/config", CONFIG); closeModal(); toast("Proxy saved"); navigate(); } catch (e) { fail(e); }
  };
}

// ---------------------------------------------------------------- voices

/** True for a model that speaks text (text to speech on audio.cpp). */
function isSpeechModel(m) {
  return isAudiocppEngine(m.engine) && (m.task || "tts") === "tts";
}

async function renderVoices() {
  const el = $("#sec-voices");
  const voices = (await GET("/v1/audio/voices")).data || [];
  const speakers = (CONFIG.models || []).filter(isSpeechModel);
  const when = t => t ? new Date(t * 1000).toLocaleDateString() : "";
  paint(el, `
    <h2>Voice library</h2>
    <div class="card">
      <h3>Voices</h3>
      <div class="tablewrap"><table>
        <tr><th>Name</th><th>Recording</th><th>Whose voice, and consent</th><th>What is said in it</th><th></th></tr>
        ${voices.map(v => `<tr>
          <td class="mono">${esc(v.id)}<div class="small muted">${esc(when(v.created_at))}</div></td>
          <td><audio controls preload="none" src="/v1/audio/voices/${encodeURIComponent(v.id)}/audio"></audio>
              <div class="small muted">${v.duration_sec != null ? esc(v.duration_sec) + " s" : ""}</div></td>
          <td class="small">${v.owner ? "<b>" + esc(v.owner) + "</b><br>" : ""}${esc(v.consent || "")}</td>
          <td class="small">${esc(v.transcript || "")}</td>
          <td><button class="btn danger xs" data-vdel="${esc(v.id)}">Delete</button></td>
        </tr>`).join("") || '<tr><td colspan="5" class="muted">No voices yet.</td></tr>'}
      </table></div>
      <p class="small muted">Every speech model that clones can speak in these voices by name
      (<span class="mono">"voice"</span> in <span class="mono">/v1/audio/speech</span>), and the voice changer can
      turn someone's speech into them.</p>
    </div>
    <div class="card">
      <h3>Add a voice</h3>
      <div class="formgrid">
        <div><label>Name (lowercase letters, digits, - and _)</label>
          <input type="text" id="vf-name" class="mono" placeholder="maria"></div>
        <div><label>Recording (5–20 s of one person speaking naturally)</label>
          <input type="file" id="vf-file" accept="audio/*,video/*"></div>
        <div class="full"><label>Consent — whose voice it is and that they agreed to it being cloned</label>
          <input type="text" id="vf-consent" placeholder="recorded with Maria's permission for the parish announcements"></div>
        <div><label>Owner (optional)</label>
          <input type="text" id="vf-owner" placeholder="Maria"></div>
        <div><label>Language of the recording (optional, e.g. id, en)</label>
          <input type="text" id="vf-lang" class="mono"></div>
        <div class="full"><label>What is said in the recording (optional — written automatically when empty)</label>
          <textarea id="vf-transcript"></textarea></div>
      </div>
      <div class="row" style="margin-top:12px"><button class="btn primary" id="vf-add">Add voice</button></div>
    </div>
    <div class="card">
      <h3>Try a voice</h3>
      ${speakers.length ? `<div class="formgrid">
        <div><label>Speech model</label>
          <select id="vt-model">${speakers.map(m => `<option>${esc(m.name)}</option>`).join("")}</select></div>
        <div><label>Voice</label>
          <select id="vt-voice"><option value="">(the model's default)</option>
            ${voices.map(v => `<option>${esc(v.id)}</option>`).join("")}</select></div>
        <div class="full"><label>Text</label>
          <textarea id="vt-text">Selamat pagi semuanya, terima kasih sudah hadir. Good morning, and welcome.</textarea></div>
      </div>
      <div class="row" style="margin-top:12px">
        <button class="btn" id="vt-say">Speak</button>
        <audio id="vt-audio" controls></audio>
      </div>` : '<p class="muted">No speech model is configured.</p>'}
    </div>`);

  $$("[data-vdel]", el).forEach(b => b.onclick = async () => {
    if (!confirm("Delete the voice '" + b.dataset.vdel + "' and its recording?")) return;
    try { await DEL("/v1/audio/voices/" + encodeURIComponent(b.dataset.vdel)); toast("Voice deleted"); renderVoices(); }
    catch (e) { fail(e); }
  });
  $("#vf-add").onclick = async () => {
    const file = $("#vf-file").files[0];
    if (!file) { toast("choose a recording", true); return; }
    const form = new FormData();
    form.append("name", $("#vf-name").value.trim().toLowerCase());
    form.append("file", file, file.name);
    form.append("consent", $("#vf-consent").value.trim());
    for (const [k, id] of [["owner", "#vf-owner"], ["language", "#vf-lang"], ["transcript", "#vf-transcript"]]) {
      const v = $(id).value.trim();
      if (v) form.append(k, v);
    }
    const btn = $("#vf-add");
    btn.disabled = true; btn.textContent = "Adding…";
    try { const v = await postForm("/v1/audio/voices", form); toast("Voice '" + v.id + "' added"); renderVoices(); }
    catch (e) { fail(e); btn.disabled = false; btn.textContent = "Add voice"; }
  };
  if (speakers.length) $("#vt-say").onclick = async () => {
    const btn = $("#vt-say");
    btn.disabled = true; btn.textContent = "Speaking…";
    try {
      const body = { model: $("#vt-model").value, input: $("#vt-text").value, response_format: "wav" };
      if ($("#vt-voice").value) body.voice = $("#vt-voice").value;
      const resp = await fetch("/v1/audio/speech", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) });
      if (!resp.ok) throw new Error(((await resp.json().catch(() => null)) || {}).error || "speech failed: " + resp.status);
      const audio = $("#vt-audio");
      if (audio.src) URL.revokeObjectURL(audio.src);
      audio.src = URL.createObjectURL(await resp.blob());
      audio.play().catch(() => {});
    } catch (e) { fail(e); }
    btn.disabled = false; btn.textContent = "Speak";
  };
}

// ---------------------------------------------------------------- settings

function renderSettings() {
  const el = $("#sec-settings");
  const engines = CONFIG.engines || {};
  const engineBlocks = Object.entries(engines).map(([name, e]) => `
    <div class="card">
      <h3>${esc(name)}</h3>
      <label>Tracked variants for update checks (comma separated substrings of asset names)</label>
      <input type="text" class="mono" data-set-tracked="${esc(name)}" value="${esc((e.trackedVariants || []).join(", "))}">
      <label>Default arguments (prepended for every model on this engine)</label>
      <input type="text" class="mono" data-set-args="${esc(name)}" value="${esc((e.defaultArgs || []).join(" "))}">
      <label>Extra library directories (comma separated; added to LD_LIBRARY_PATH, highest priority)</label>
      <input type="text" class="mono" data-set-libs="${esc(name)}" value="${esc((e.libraryPaths || []).join(", "))}">
      <label class="row" style="margin-top:10px"><input type="checkbox" style="width:auto"
        data-set-autolib="${esc(name)}" ${e.libraryAutoDetect === false ? "" : "checked"}>
        auto-detect runtime libraries (ROCm / CUDA / oneAPI / OpenVINO)</label>
      ${e.binaryPath !== undefined ? `<label>Manual binary path</label>
        <input type="text" class="mono" data-set-bin="${esc(name)}" value="${esc(e.binaryPath || "")}">` : ""}
    </div>`).join("");

  paint(el, `
    <h2>Settings</h2>
    <div class="card">
      <div class="formgrid">
        <div><label>Port (restart required)</label>
          <input type="number" id="set-port" value="${CONFIG.port || 12434}"></div>
        <div><label>Log level (applies immediately; trace = http bodies + engine output)</label>
          <select id="set-log">
            ${["info", "debug", "trace"].map(l => `<option ${CONFIG.logLevel === l ? "selected" : ""}>${l}</option>`).join("")}
          </select></div>
        <div><label>Default keep-alive seconds</label>
          <input type="number" id="set-keepalive" value="${CONFIG.keepAliveSeconds != null ? CONFIG.keepAliveSeconds : 300}"></div>
        <div><label>Model load timeout seconds</label>
          <input type="number" id="set-timeout" value="${CONFIG.loadTimeoutSeconds != null ? CONFIG.loadTimeoutSeconds : 600}"></div>
        <div class="full"><label>Extra library search roots (comma separated; globs allowed, e.g. /opt/myrocm*/lib)</label>
          <input type="text" id="set-libroots" class="mono" value="${esc((CONFIG.librarySearchRoots || []).join(", "))}">
          <p class="small muted">Searched in addition to the built-in locations for ROCm, CUDA, oneAPI and
          OpenVINO. Only needed when a runtime lives somewhere unusual.</p></div>
      </div>
    </div>
    ${engineBlocks}
    <div class="row">
      <button class="btn primary" id="set-save">Save settings</button>
    </div>`);
  $("#set-log").onchange = async ev => {
    try { await POST("/hemera/api/loglevel", { level: ev.target.value }); toast("Log level: " + ev.target.value); refreshStatusChip(); }
    catch (e) { fail(e); }
  };
  $("#set-save").onclick = async () => {
    try {
      CONFIG.port = parseInt($("#set-port").value, 10) || 12434;
      CONFIG.keepAliveSeconds = parseInt($("#set-keepalive").value, 10);
      CONFIG.loadTimeoutSeconds = parseInt($("#set-timeout").value, 10);
      CONFIG.librarySearchRoots = $("#set-libroots").value.split(",").map(s => s.trim()).filter(Boolean);
      $$("[data-set-tracked]").forEach(i => {
        engines[i.dataset.setTracked].trackedVariants = i.value.split(",").map(s => s.trim()).filter(Boolean);
      });
      $$("[data-set-args]").forEach(i => {
        engines[i.dataset.setArgs].defaultArgs = i.value.trim().split(/\s+/).filter(Boolean);
      });
      $$("[data-set-bin]").forEach(i => {
        engines[i.dataset.setBin].binaryPath = i.value.trim();
      });
      $$("[data-set-libs]").forEach(i => {
        engines[i.dataset.setLibs].libraryPaths = i.value.split(",").map(s => s.trim()).filter(Boolean);
      });
      $$("[data-set-autolib]").forEach(i => {
        engines[i.dataset.setAutolib].libraryAutoDetect = i.checked;
      });
      await PUT("/hemera/api/config", CONFIG);
      toast("Settings saved");
    } catch (e) { fail(e); }
  };
}

// ---------------------------------------------------------------- boot

refreshStatusChip();
setInterval(refreshStatusChip, 10000);
navigate();
