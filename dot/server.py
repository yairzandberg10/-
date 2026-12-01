"""Local HTTP API for the apps (Android + Windows). Standard library only.

Security:
- Every request from the network needs a token (Authorization: Bearer).
- A token is obtained through pairing: the desktop app shows a 6-digit PIN for 5 minutes, and the phone types it
  (on a T9 keypad that takes a few seconds).
- Requests from the computer itself (127.0.0.1) are allowed without a token, for the desktop window.
- Discovery: the phone sends a UDP broadcast "DOT?" and the server answers with its port. No IP needs to be typed.
"""
from __future__ import annotations

import base64
import hmac
import json
import queue
import mimetypes
import secrets
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

from .agent import Dot

WEB = Path(__file__).parent / "web"
DISCOVERY_PORT = 47474


KNOWN_COMMANDS = {"/help", "/start", "/usage", "/tasks", "/approve", "/reject", "/approvals", "/resume",
                  "/memory", "/forget", "/events"}


class State:
    def __init__(self, dot: Dot):
        from .voice import STT, TTS
        self.dot = dot
        self.stt = STT(dot.cfg)
        self.tts = TTS(dot.cfg)
        self.stt.warm()
        self.busy = 0
        self.lock = threading.Lock()
        self.pin: tuple[str, float] | None = None

    def token(self) -> str:
        t = self.dot.db.kv_get("api_token")
        if not t:
            t = secrets.token_urlsafe(24)
            self.dot.db.kv_set("api_token", t)
        return t

    def new_pin(self) -> str:
        pin = f"{secrets.randbelow(10**6):06d}"
        self.pin = (pin, time.time() + 300)
        return pin

    def mood(self) -> str:
        g = self.dot.gov
        if g.blocked_until() > time.time():
            return "resting"           # quota limit: the Dot is resting
        if self.dot.db.one("SELECT 1 FROM approvals WHERE status='pending' LIMIT 1"):
            return "waiting"           # waiting for your approval
        if self.busy or self.dot.db.one("SELECT 1 FROM tasks WHERE status='running' LIMIT 1"):
            return "thinking"
        return "idle"

    def snapshot(self, since: int = 0) -> dict:
        db = self.dot.db
        r = self.dot.gov.report()
        return {
            "mood": self.mood(),
            "usage": {"spent": r["window_spent"], "budget": r["window_budget"], "pressure": r["pressure"],
                      "week": r["week_spent"], "blocked_until": r["blocked_until"]},
            "approvals": [dict(x) for x in db.all(
                "SELECT id, task_id, action, detail, ts FROM approvals WHERE status='pending' ORDER BY id")],
            "tasks": [dict(x) for x in db.all(
                "SELECT id, goal, status, steps, max_steps, result, updated FROM tasks ORDER BY updated DESC LIMIT 20")],
            "notes": [dict(x) for x in db.all(
                "SELECT id, ts, title, body, priority FROM notes WHERE id>? ORDER BY id DESC LIMIT 30", (since,))],
            "activity": self.dot.activity,
            "real": r.get("real"),
            "voice": {"stt": self.stt.available(), "tts": self.tts.available()},
            "now": time.time(),
        }

    # ------------------------------------------------------------------ streamed conversation
    def run_streamed(self, text: str, write, voice: bool = False, audio: bytes | None = None) -> None:
        """Runs one turn and writes NDJSON events: heard / delta / tool / say / done."""
        from .voice import Sentences
        if audio is not None:
            if not self.stt.available():
                write({"t": "error", "text": "Speech recognition isn't installed on the computer: pip install faster-whisper"})
                return
            text = self.stt.transcribe(audio)
            write({"t": "heard", "text": text})
            if not text.strip():
                write({"t": "done", "reply": "", "mood": self.mood()})
                return
        q: queue.Queue = queue.Queue()
        split = Sentences()
        spoken = {"n": 0, "filler": False}

        def on_event(e: dict) -> None:
            if e["t"] == "delta":
                if voice:
                    for sent in split.feed(e["text"]):
                        q.put(("say", sent))
                else:
                    q.put(("delta", e["text"]))
            elif e["t"] == "tool":
                q.put(("tool", e["text"]))

        def work() -> None:
            with self.lock:
                self.busy += 1
            try:
                from .cli import command
                if text.startswith("/") and text.split()[0].lower() in KNOWN_COMMANDS:
                    reply = command(self.dot, text)
                else:
                    reply = self.dot.chat(text, on_event=on_event, voice=voice)
            except Exception as ex:
                reply = f"Error: {ex}"
            finally:
                with self.lock:
                    self.busy -= 1
            if voice:
                for sent in split.flush():
                    q.put(("say", sent))
            q.put(("end", reply))

        threading.Thread(target=work, daemon=True).start()
        while True:
            kind, val = q.get()
            if kind == "say":
                spoken["n"] += 1
                write(self._say(val, voice))
            elif kind == "delta":
                write({"t": "delta", "text": val})
            elif kind == "tool":
                if voice and not spoken["filler"]:
                    spoken["filler"] = True
                    write(self._say("רגע, אני בודק.", voice))
                write({"t": "tool", "text": val})
            elif kind == "end":
                if voice and spoken["n"] == 0 and val:
                    from .voice import _clean
                    write(self._say(_clean(val)[:600], voice))
                write({"t": "done", "reply": val, "mood": self.mood()})
                return

    def _say(self, sentence: str, voice: bool) -> dict:
        ev = {"t": "say", "text": sentence}
        if voice and self.tts.available():
            audio = self.tts.synth(sentence)
            if audio:
                ev["audio"] = base64.b64encode(audio).decode()
                ev["mime"] = "audio/mpeg"
        return ev


def make_handler(st: State):
    class H(BaseHTTPRequestHandler):
        server_version = "Dot/0.2"

        def log_message(self, *a):  # quiet
            pass

        # ---------- helpers ----------
        def _local(self) -> bool:
            return self.client_address[0] in ("127.0.0.1", "::1")

        def _authed(self) -> bool:
            if self._local():
                return True
            h = self.headers.get("Authorization", "")
            return h.startswith("Bearer ") and hmac.compare_digest(h[7:], st.token())

        def _json(self, code: int, obj) -> None:
            b = json.dumps(obj, ensure_ascii=False).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(b)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(b)

        def _body(self) -> dict:
            n = int(self.headers.get("Content-Length") or 0)
            if n > 200_000:
                return {}
            try:
                return json.loads(self.rfile.read(n) or b"{}")
            except json.JSONDecodeError:
                return {}

        # ---------- GET ----------
        def do_GET(self):
            u = urlparse(self.path)
            if not u.path.startswith("/api/"):
                return self._static(u.path)
            if u.path == "/api/ping":
                return self._json(200, {"ok": True, "name": socket.gethostname()})
            if not self._authed():
                return self._json(401, {"error": "unauthorized"})
            q = parse_qs(u.query)
            if u.path == "/api/state":
                return self._json(200, st.snapshot(int(q.get("since", ["0"])[0] or 0)))
            if u.path == "/api/history":
                rows = st.dot.db.all("SELECT id, ts, role, text FROM turns ORDER BY id DESC LIMIT 60")
                return self._json(200, [dict(r) for r in reversed(rows)])
            if u.path == "/api/memory":
                rows = st.dot.db.all("SELECT id, kind, text FROM memory ORDER BY id DESC LIMIT 100")
                return self._json(200, [dict(r) for r in rows])
            return self._json(404, {"error": "not found"})

        def _static(self, path: str):
            f = (WEB / (path.lstrip("/") or "index.html")).resolve()
            if not str(f).startswith(str(WEB.resolve())) or not f.is_file():
                f = WEB / "index.html"
            b = f.read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", (mimetypes.guess_type(f.name)[0] or "application/octet-stream")
                             + ("; charset=utf-8" if f.suffix in (".html", ".css", ".js") else ""))
            self.send_header("Content-Length", str(len(b)))
            self.end_headers()
            self.wfile.write(b)

        # ---------- POST ----------
        def _stream_start(self):
            self.send_response(200)
            self.send_header("Content-Type", "application/x-ndjson; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Accel-Buffering", "no")
            self.end_headers()

            def write(ev: dict) -> None:
                try:
                    self.wfile.write((json.dumps(ev, ensure_ascii=False) + "\n").encode())
                    self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError):
                    pass
            return write

        def do_POST(self):
            u = urlparse(self.path)
            if u.path == "/api/voice":
                if not self._authed():
                    return self._json(401, {"error": "unauthorized"})
                n = int(self.headers.get("Content-Length") or 0)
                if n <= 0 or n > 8_000_000:
                    return self._json(400, {"error": "bad audio"})
                raw = self.rfile.read(n)
                write = self._stream_start()
                if (self.headers.get("Content-Type") or "").startswith("application/json"):
                    st.run_streamed(str(json.loads(raw or b"{}").get("text", "")), write, voice=True)
                else:
                    st.run_streamed("", write, voice=True, audio=raw)
                return
            d = self._body()
            if u.path == "/api/pair":
                pin = str(d.get("pin", ""))
                ok = st.pin and time.time() < st.pin[1] and hmac.compare_digest(pin, st.pin[0])
                if not ok:
                    time.sleep(1.5)  # slow down guessing
                    return self._json(403, {"error": "bad pin"})
                st.pin = None
                return self._json(200, {"token": st.token(), "name": socket.gethostname()})
            if u.path == "/api/pair/new":
                if not self._local():
                    return self._json(403, {"error": "local only"})
                return self._json(200, {"pin": st.new_pin(), "ips": local_ips(),
                                        "port": self.server.server_address[1]})
            if not self._authed():
                return self._json(401, {"error": "unauthorized"})
            if u.path == "/api/chat":
                text = str(d.get("text", "")).strip()[:8000]
                if not text:
                    return self._json(400, {"error": "empty"})
                if parse_qs(u.query).get("stream") == ["1"]:
                    st.run_streamed(text, self._stream_start())
                    return
                with st.lock:
                    st.busy += 1
                try:
                    from .cli import command
                    reply = command(st.dot, text) if text.startswith("/") else st.dot.chat(text)
                finally:
                    with st.lock:
                        st.busy -= 1
                return self._json(200, {"reply": reply, "mood": st.mood()})
            if u.path == "/api/approve":
                msg = st.dot.resolve_approval(int(d["id"]), bool(d.get("approve")), str(d.get("note", "")))
                return self._json(200, {"message": msg})
            if u.path == "/api/task":
                tid = st.dot.add_task(str(d.get("goal", ""))[:4000])
                return self._json(200, {"id": tid})
            if u.path == "/api/remember":
                return self._json(200, {"id": st.dot.mem.add(str(d.get("text", "")), "preference", 3)})
            return self._json(404, {"error": "not found"})

    return H


def local_ips() -> list[str]:
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        ips.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for i in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(i[4][0])
    except OSError:
        pass
    return sorted(ip for ip in ips if not ip.startswith("127."))


def discovery_responder(port: int, stop: threading.Event) -> None:
    """Answers the phone's LAN broadcast with the port and the computer's name."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        s.bind(("", DISCOVERY_PORT))
    except OSError:
        return
    s.settimeout(1.0)
    reply = json.dumps({"dot": 1, "port": port, "name": socket.gethostname()}).encode()
    while not stop.is_set():
        try:
            data, addr = s.recvfrom(64)
        except socket.timeout:
            continue
        except OSError:
            break
        if data.strip() == b"DOT?":
            s.sendto(reply, addr)


def serve(dot: Dot, host: str = "0.0.0.0", port: int = 4747, stop: threading.Event | None = None):
    st = State(dot)
    httpd = ThreadingHTTPServer((host, port), make_handler(st))
    httpd.daemon_threads = True
    stop = stop or threading.Event()
    threading.Thread(target=discovery_responder, args=(port, stop), daemon=True).start()
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    return httpd, st
