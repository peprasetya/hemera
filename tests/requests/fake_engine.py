#!/usr/bin/env python3
"""A stand-in llama-server / sd-server for requests_test.py: no models, behaviour set by --mode.

  ok     healthy at once; streams two tokens. A prompt "quiet" answers nothing until its client goes,
         "long" takes 6 s, "broken" stops half way
  slow   healthy only after 6 s
  crash  exits after 1 s
  child  healthy, with a child process of its own that ignores being orphaned
"""
import json, os, select, subprocess, sys, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

def arg(*names):
    for n in names:
        if n in sys.argv:
            return sys.argv[sys.argv.index(n) + 1]

mode, log, port = arg("--mode") or "ok", arg("--log"), int(arg("--port", "--listen-port"))

def note(text):
    with open(log, "a") as f:
        f.write(text + "\n")

note(f"start {mode} {os.getpid()}")
if mode == "crash":
    time.sleep(1)
    sys.exit(3)
if mode == "child":
    note(f"child {subprocess.Popen(['sleep', '600']).pid}")
ready = time.time() + (6 if mode == "slow" else 0)

class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def reply(self, status, body, ctype="application/json"):
        self.send_response(status); self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
    def do_GET(self):
        self.reply(200 if time.time() >= ready else 503, b"{}")
    def do_POST(self):
        raw = self.rfile.read(int(self.headers["Content-Length"]))
        if self.path.startswith("/v1/images"):
            note("draw " + json.loads(raw)["prompt"]); time.sleep(1.2)
            return self.reply(200, b'{"created":1,"data":[{"b64_json":"QQ=="}]}')
        body = json.loads(raw); prompt = json.dumps(body)
        if "too long" in prompt:
            return self.reply(400, b'{"error":{"message":"context too long"}}')
        if "quiet" in prompt:
            for _ in range(200):
                if select.select([self.connection], [], [], 0.1)[0]:
                    note("client gone"); self.close_connection = True; return
            note("never noticed"); return
        if "long" in prompt:
            time.sleep(6)
        if not body.get("stream"):
            return self.reply(200, b'{"choices":[{"message":{"content":"whole"},"finish_reason":"stop"}]}')
        self.send_response(200); self.send_header("Content-Type", "text/event-stream")
        self.send_header("Connection", "close"); self.end_headers(); self.close_connection = True
        def ev(o): self.wfile.write(b"data: " + json.dumps(o).encode() + b"\n\n"); self.wfile.flush()
        ev({"choices": [{"index": 0, "delta": {"content": "half"}, "finish_reason": None}]})
        if "broken" in prompt:
            return
        ev({"choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
            "usage": {"prompt_tokens": 77, "completion_tokens": 1}})
        self.wfile.write(b"data: [DONE]\n\n")

ThreadingHTTPServer.request_queue_size = 128
ThreadingHTTPServer(("127.0.0.1", port), H).serve_forever()
