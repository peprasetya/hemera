#!/usr/bin/env python3
"""How hemera treats requests that go wrong, loads that overlap and engines that die: a real hemera
(argv[1] = classes) against fake_engine.py and a fake provider. One line per check; exits non-zero
if any failed. Run with tests/requests/run.sh."""
import http.client, json, os, shutil, signal, socket, subprocess, sys, tempfile, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
work = tempfile.mkdtemp(prefix="hemera-requests-")
elog, failures, checks = work + "/engine.log", 0, 0

def check(name, ok, detail=""):
    global failures, checks
    checks += 1; failures += not ok
    print(("ok    " if ok else "FAIL  ") + name + ("" if ok else f"  [{str(detail)[:300]}]"), flush=True)

def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0)); return s.getsockname()[1]

def lines(word):
    try: return [l.split() for l in open(elog) if l.startswith(word)]
    except FileNotFoundError: return []

def alive(pid):
    try: return open(f"/proc/{pid}/stat").read().split(") ")[1][0] != "Z"
    except OSError: return False

# ---- a provider that remembers what it was asked
seen = {}
class Provider(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        seen["body"], seen["headers"], seen["path"] = body, dict(self.headers), self.path
        m, out, status, extra = body["model"], b"{}", 200, {}
        if m == "refuse": status, out = 429, b'{"error":"slow down"}'
        elif m == "late": time.sleep(12); status, out = 429, b'{"error":"slow down"}'
        elif m == "redirect": status, extra = 307, {"Location": f"http://127.0.0.1:{pport}/elsewhere"}
        elif m == "error": out = b'data: {"error":{"message":"boom"}}\n\n'
        elif body.get("stream"):
            out = b'data: {"choices":[{"index":0,"delta":{"content":"x"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n'
        self.send_response(status)
        for k, v in extra.items(): self.send_header(k, v)
        self.send_header("Content-Length", str(len(out))); self.end_headers(); self.wfile.write(out)
pport = free_port()
threading.Thread(target=ThreadingHTTPServer(("127.0.0.1", pport), Provider).serve_forever, daemon=True).start()

# ---- hemera
port = free_port()
os.makedirs(work + "/models/locked"); open(work + "/models/a.gguf", "w").close()
def sparse(name, gb):
    with open(f"{work}/{name}", "wb") as f: f.truncate(int(gb * 2**30))
    return f"{work}/{name}"
mem = next(int(l.split()[1]) for l in open("/proc/meminfo") if l.startswith("MemAvailable")) / 2**20
split = sparse("split-00001-of-00002.gguf", 700); sparse("split-00002-of-00002.gguf", 300)
model = lambda name, mode, **kw: {"name": name, "engine": "fake", "file": work + "/models/a.gguf",
                                  "args": ["--mode", mode, "--log", elog], **kw}
proxy = lambda m, t="openai": {"name": ("a-" if t == "anthropic" else "p-") + m, "type": t, "apiKey": "k",
                               "baseUrl": f"http://127.0.0.1:{pport}", "upstreamModel": m}
json.dump({"port": port, "logLevel": "info", "modelDirs": [work + "/models"], "maxRequestMB": 2,
    "engines": {"fake": {"binaryPath": HERE + "/fake_engine.py", "argStyle": "llama"},
                "fakesd": {"binaryPath": HERE + "/fake_engine.py", "argStyle": "sd"}},
    "models": [model("ok", "ok"), model("busy", "ok"), model("slow", "slow"), model("crash", "crash"),
               model("child", "child"), model("split", "crash", file=split),
               model("big", "slow", memoryMB=int((mem - 6) * 1024)), model("small", "ok", memoryMB=5 * 1024),
               model("draw", "ok", engine="fakesd")],
    "proxies": [proxy("refuse"), proxy("late"), proxy("error"), proxy("redirect"), proxy("fine"),
                {**proxy("x"), "name": "p-noname", "upstreamModel": ""}, proxy("claude", "anthropic")],
}, open(work + "/hemera.json", "w"))
hlog = open(work + "/hemera.log", "w")
hemera = subprocess.Popen(["java", "--add-opens", "jdk.httpserver/sun.net.httpserver=ALL-UNNAMED", "-cp", sys.argv[1],
    "ing.aether.hemera.Hemera", "--home", work, "--port", str(port)], stdout=hlog, stderr=hlog)

def ask(path, body=None, headers={}, method=None, timeout=60):
    c = http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)
    try:
        data = body if isinstance(body, (bytes, type(None))) else json.dumps(body).encode()
        c.request(method or ("POST" if data is not None else "GET"), path, data, headers)
        r = c.getresponse(); return r.status, r.read().decode()
    except (OSError, http.client.HTTPException) as e:
        return 0, repr(e)
    finally: c.close()

def later(*a, **kw):
    out = []; t = threading.Thread(target=lambda: out.append((ask(*a, **kw), time.time()))); t.start()
    return lambda: (t.join(), out[0])[1]

def say(text, **kw): return {"messages": [{"role": "user", "content": text}], **kw}
def chat(m, text="hi", **kw): return ("/v1/chat/completions", say(text, model=m, **kw))
def status(name):
    return next((i for i in json.loads(ask("/hemera/api/status")[1])["instances"] if i["name"] == name), None)
def hemera_log(): return open(work + "/hemera.log").read()
def until(f, s):
    end = time.time() + s
    while time.time() < end:
        if f(): return True
        time.sleep(0.2)
    return False

try:
    until(lambda: ask("/")[0] == 200, 20)

    # refusals and broken streams
    s, b = ask(*chat("p-refuse", stream=True)); check("a streamed request keeps the provider's 429", s == 429 and "slow down" in b, (s, b))
    s, b = ask(*chat("ok", "too long", stream=True)); check("and the engine's 400", s == 400 and "context too long" in b, (s, b))
    s, b = ask("/api/chat", say("too long", model="ok")); check("and over the ollama API", s == 400, (s, b))
    s, b = ask("/v1/messages", say("too long", model="ok", stream=True)); check("and over the Anthropic API", s == 400, (s, b))
    s, b = ask(*chat("p-late", stream=True)); check("a refusal after 12 s is an error in the stream", s == 200 and "slow down" in b and "[DONE]" not in b, (s, b))
    s, b = ask(*chat("ok", "broken", stream=True)); check("a broken-off OpenAI stream ends in an error", "half" in b and '"error"' in b and "[DONE]" not in b, b)
    s, b = ask("/api/chat", say("broken", model="ok")); check("a broken-off ollama stream ends in an error", '"error"' in b and '"done":true' not in b, b)
    s, b = ask("/v1/messages", say("broken", model="ok", stream=True)); check("a broken-off Anthropic stream ends in an error", "event: error" in b and "message_stop" not in b, b)
    s, b = ask("/api/chat", say("x", model="p-error")); check("an error event of the provider reaches the client", "boom" in b and '"done":true' not in b, b)
    s, b = ask(*chat("ok", stream=True)); check("a whole stream ends as before", b.rstrip().endswith("[DONE]") and "error" not in b, b)
    s, b = ask("/api/chat", say("x", model="ok")); check("a whole ollama stream ends as before", '"done":true' in b and '"prompt_eval_count":77' in b, b)
    s, b = ask("/v1/messages", say("x", model="ok", stream=True)); check("an Anthropic stream reports its input tokens", '"input_tokens":77' in b and "message_stop" in b, b)

    # a client that leaves
    for stream in (True, False):
        n = len(lines("client gone")); p, body = chat("ok", "quiet", stream=stream)
        ask(p, body, timeout=2)
        check(f"a client that leaves stops the engine (stream={stream})", until(lambda: len(lines("client gone")) > n, 4))

    # translation
    ask("/api/chat", {"model": "p-fine", "stream": False, "messages": [{"role": "user", "content": "x"},
        {"role": "assistant", "content": "", "tool_calls": [{"function": {"name": n, "arguments": {}}} for n in ("a", "b")]},
        {"role": "tool", "tool_name": "b", "content": "B"}, {"role": "tool", "tool_name": "a", "content": "A"}],
        "format": {"type": "object"}})
    m = seen["body"]["messages"]; ids = {c["function"]["name"]: c["id"] for c in m[1]["tool_calls"]}
    check("ollama tool results carry their call's id", ids["a"] != ids["b"] and [m[2]["tool_call_id"], m[3]["tool_call_id"]] == [ids["b"], ids["a"]], m)
    check("an ollama JSON schema is passed on", seen["body"].get("response_format", {}).get("json_schema", {}).get("schema") == {"type": "object"}, seen["body"])
    ask("/v1/chat/completions", {"model": "a-claude", "tool_choice": "required", "tools": [{"type": "function", "function": {"name": "f"}}],
        "messages": [{"role": "user", "content": [{"type": "image_url", "image_url": {"url": "https://x/y.png"}}]}]})
    check("tool_choice reaches Anthropic", seen["body"].get("tool_choice") == {"type": "any"}, seen["body"])
    check("a picture's address reaches Anthropic", seen["body"]["messages"][0]["content"] == [{"type": "image", "source": {"type": "url", "url": "https://x/y.png"}}], seen["body"])
    pic = {"type": "image", "source": {"type": "base64", "media_type": "image/png", "data": "QQ=="}}
    ask("/v1/messages", {"model": "p-fine", "messages": [{"role": "user", "content": [{"type": "tool_result", "tool_use_id": "t", "content": [pic]}]}]})
    m = seen["body"]["messages"]; check("a picture in a tool result is kept", m[0]["role"] == "tool" and "QQ==" in json.dumps(m[1:]), m)
    ask("/v1/messages", say("x", model="a-claude"), {"anthropic-beta": "b1"}); check("anthropic-beta is passed on", {k.lower(): v for k, v in seen["headers"].items()}.get("anthropic-beta") == "b1")
    s, b = ask(*chat("p-redirect")); check("a key does not follow a redirect", s == 502 and seen["path"] != "/elsewhere", (s, b, seen["path"]))
    ask(*chat("p-noname")); check("an empty upstream model means the name asked for", seen["body"]["model"] == "p-noname", seen["body"])

    # requests that make no sense
    s, b = ask("/api/chat", b"[" * 100000); check("deeply nested JSON is a 400", s == 400, (s, b))
    s, b = ask("/api/chat", b'{"a":"\\u12'); check("cut JSON is a 400", s == 400, (s, b))
    s, b = ask("/api/chat", b" " * (3 << 20)); check("a request over maxRequestMB is a 413", s in (413, 0) and s != 400, (s, b))
    form = lambda data, q='"': (f"--B\r\nContent-Disposition: form-data; name={q}model{q}\r\n\r\nnone\r\n--B\r\nContent-Disposition: form-data; "
        f"filename={q}a.wav{q}; name={q}file{q}\r\n\r\n").encode() + data + b"\r\n--B--\r\n"
    mp = {"Content-Type": "multipart/form-data; boundary=B"}
    s, b = ask("/v1/audio/transcriptions", form(b"#EXTM3U\n#EXTINF:1,\n/etc/x.mp3\n"), mp); check("a playlist is not a recording", s == 400 and "not a recording" in b, (s, b))
    s, b = ask("/v1/audio/transcriptions", form(b"RIFF\0\0\0\0WAVE", ""), mp); check("unquoted form names are read", s == 404 and "none" in b, (s, b))

    # keep-alive
    ask("/api/generate", {"model": "busy", "keep_alive": "1h30m"}); check("keep_alive takes 1h30m", (status("busy") or {}).get("keepAliveSeconds") == 5400, status("busy"))
    r = later(*chat("busy", "long")); time.sleep(1); ask("/api/generate", {"model": "busy", "keep_alive": 0})
    (s, b), _ = r(); check("keep_alive 0 lets another client's answer finish", s == 200 and "whole" in b, (s, b))
    check("and unloads the model after it", until(lambda: status("busy") is None, 20))

    # loads
    rs = [later(*chat("crash")) for _ in range(4)]; got = [r()[0][0] for r in rs]
    check("four requests for a broken model load it once", got == [500] * 4 and len([l for l in lines("start") if l[1] == "crash"]) == 1, (got, lines("start")))
    s, b = ask(*chat("crash")); check("the next request tries again", len([l for l in lines("start") if l[1] == "crash"]) == 2)
    rs = [later(*chat("slow")) for _ in range(2)]; time.sleep(2); ask("/hemera/api/models/stop", {"name": "slow"}); got = [r()[0][0] for r in rs]
    check("stopping a load stops it for everyone waiting", 200 not in got and status("slow") is None and len([l for l in lines("start") if l[1] == "slow"]) == 1, (got, lines("start")))
    t0 = time.time(); rs = [later(*chat("slow", str(i))) for i in range(60)]; time.sleep(1); s, _ = ask("/hemera/api/status"); took = time.time() - t0
    check("60 requests for a loading model leave hemera answering", s == 200 and took < 3, took)
    check("and are all answered", all(r()[0][0] == 200 for r in rs)); ask("/hemera/api/models/stop", {"name": "slow"})
    ask(*chat("child")); kid = lines("child")[-1][1]; ask("/hemera/api/models/stop", {"name": "child"}); check("an engine's children go with it", not alive(kid))
    ask(*chat("split")); check("a split model is counted whole", "'split' needs about 1002 GB" in hemera_log())
    r = later(*chat("big")); time.sleep(2); ask(*chat("small")); r(); check("a model still loading has its memory spoken for", "'small' needs about 5 GB" in hemera_log())

    # order and scan
    rs = []
    for i in range(6):
        rs.append(later("/v1/images/generations", {"model": "draw", "prompt": f"n{i}"})); time.sleep(0.15)
    [r() for r in rs]; got = [l[1] for l in lines("draw")]; check("pictures are drawn in the order asked for", got == [f"n{i}" for i in range(6)], got)
    os.chmod(work + "/models/locked", 0); s, b = ask("/hemera/api/scan"); os.chmod(work + "/models/locked", 0o755)
    check("an unreadable folder does not end the scan", s == 200 and "a.gguf" in b, (s, b))

    r = later(*chat("slow")); time.sleep(2); hemera.send_signal(signal.SIGTERM); hemera.wait(30); r()
    left = [l[2] for l in lines("start") if alive(l[2])]; check("stopping hemera during a load leaves no engine", not left, left)
finally:
    if hemera.poll() is None: hemera.terminate(); hemera.wait()
    for l in lines("start") + [["", "", l[1]] for l in lines("child")]:
        if alive(l[2]): os.kill(int(l[2]), signal.SIGKILL)
    if failures: print(hemera_log()[-1500:])
    shutil.rmtree(work)
print(f"{checks} checks, {failures} failed"); sys.exit(1 if failures else 0)
