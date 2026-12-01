"""Command line: dot chat | ask | daemon | task | approve | usage | memory | events"""
from __future__ import annotations

import argparse
import json
import signal
import sys
import threading
import time

from . import config
from .agent import Dot

HELP = """Commands (in chat or Telegram):
/usage            - quota usage in the current window
/tasks            - background tasks
/approve N  /reject N
/resume N         - continue a paused task
/memory [text]    - search memory | /forget N
/fast /sonnet /deep <text> - force a model
remember: ...     - save a preference to memory
task: ...         - open a long-running background task"""


def command(dot: Dot, line: str) -> str:
    parts = line.strip().split(maxsplit=1)
    cmd, arg = parts[0].lower(), (parts[1] if len(parts) > 1 else "")
    if cmd in ("/help", "/start"):
        return HELP
    if cmd == "/usage":
        r = dot.gov.report()
        lines = [f"Window: {r['window_spent']:.3f} / {r['window_budget']:.3f}  (pressure {r['pressure']:.0%})",
                 f"Week: {r['week_spent']:.3f}"]
        if r["blocked_until"] > time.time():
            lines.append(f"Waiting for quota until {time.ctime(r['blocked_until'])}")
        lines += [f"  {b['model']:<22} {b['purpose']:<18} x{b['n']:<4} {b['c']:.4f}" for b in r["breakdown"]]
        return "\n".join(lines)
    if cmd == "/tasks":
        rows = dot.db.all("SELECT id,status,steps,max_steps,goal,result FROM tasks ORDER BY id DESC LIMIT 15")
        return "\n".join(f"#{r['id']} [{r['status']}] {r['steps']}/{r['max_steps']} {r['goal'][:60]}"
                         + (f"\n    -> {str(r['result'])[:150]}" if r["result"] else "") for r in rows) or "No tasks."
    if cmd in ("/approve", "/reject"):
        n = arg.split(maxsplit=1)
        return dot.resolve_approval(int(n[0]), cmd == "/approve", n[1] if len(n) > 1 else "")
    if cmd == "/approvals":
        rows = dot.db.all("SELECT * FROM approvals WHERE status='pending'")
        return "\n".join(f"#{r['id']} (task {r['task_id']}): {r['action']}\n   {r['detail'][:200]}"
                         for r in rows) or "No pending approvals."
    if cmd == "/resume":
        dot.db.x("UPDATE tasks SET status='running', max_steps=max_steps+? WHERE id=?",
                 (dot.cfg.daemon.max_task_steps, int(arg)))
        return f"Task {arg} continues."
    if cmd == "/memory":
        if arg:
            return "\n".join(dot.mem.recall(arg, k=10)) or "Nothing found."
        rows = dot.db.all("SELECT id,kind,text FROM memory ORDER BY id DESC LIMIT 30")
        return "\n".join(f"#{r['id']} [{r['kind']}] {r['text']}" for r in rows) or "Memory is empty."
    if cmd == "/forget":
        dot.mem.forget(int(arg)); return "Deleted."
    if cmd == "/events":
        rows = dot.db.all("SELECT id,source,status,priority FROM events ORDER BY id DESC LIMIT 20")
        return "\n".join(f"#{r['id']} {r['source']} [{r['status']}] p{r['priority']}" for r in rows) or "None."
    return dot.chat(line)  # /fast /deep /sonnet go through the router


def run_daemon(dot: Dot, serve_api: bool = False, stop: threading.Event | None = None,
               quiet: bool = False) -> None:
    stop = stop or threading.Event()
    if threading.current_thread() is threading.main_thread():
        signal.signal(signal.SIGTERM, lambda *_: stop.set())
    if serve_api:
        from .server import serve
        port = int(dot.cfg.server.get("port", 4747))
        serve(dot, dot.cfg.server.get("host", "0.0.0.0"), port, stop)
        if not quiet:
            print(f"API: http://127.0.0.1:{port}  (pair the phone from the desktop app or: dot pair)")
    if dot.cfg.telegram.get("token"):
        from .channels.telegram import TelegramChannel
        threading.Thread(target=TelegramChannel(dot).loop, args=(stop,), daemon=True).start()
        if not quiet:
            print("Telegram: on")
    if not quiet:
        print(f"Dot daemon running. Tick every {dot.cfg.daemon.tick_seconds}s. Ctrl+C to stop.")
    try:
        while not stop.is_set():
            s = dot.tick()
            if any(v for v in s.values()) and not quiet:
                print(time.strftime("%H:%M:%S"), json.dumps(s))
            stop.wait(dot.cfg.daemon.tick_seconds)
    except KeyboardInterrupt:
        pass


def main(argv: list[str] | None = None) -> None:
    ap = argparse.ArgumentParser(prog="dot", description="An always-on personal agent on a Claude subscription")
    ap.add_argument("--config")
    sub = ap.add_subparsers(dest="cmd")
    sub.add_parser("chat")
    a = sub.add_parser("ask"); a.add_argument("text", nargs="+")
    sub.add_parser("daemon")
    sub.add_parser("serve")
    sub.add_parser("pair")
    sub.add_parser("tick")
    t = sub.add_parser("task"); t.add_argument("goal", nargs="+")
    for c in ("approve", "reject", "resume"):
        p = sub.add_parser(c); p.add_argument("id")
    sub.add_parser("usage"); sub.add_parser("tasks"); sub.add_parser("approvals")
    m = sub.add_parser("memory"); m.add_argument("q", nargs="*")
    sub.add_parser("init")
    args = ap.parse_args(argv)

    if args.cmd == "init":
        from .setup import init
        print(init()); return
    dot = Dot(config.load(args.config))
    if args.cmd == "ask":
        print(dot.chat(" ".join(args.text)))
    elif args.cmd == "daemon":
        run_daemon(dot)
    elif args.cmd == "serve":
        run_daemon(dot, serve_api=True)
    elif args.cmd == "pair":
        import urllib.request
        port = int(dot.cfg.server.get("port", 4747))
        req = urllib.request.Request(f"http://127.0.0.1:{port}/api/pair/new", data=b"{}", method="POST")
        d = json.loads(urllib.request.urlopen(req, timeout=5).read())
        print(f"Pairing code: {d['pin']}  (valid for 5 minutes)\nAddresses: {', '.join(d['ips'])}  port {d['port']}")
    elif args.cmd == "tick":
        print(json.dumps(dot.tick()))
    elif args.cmd == "task":
        print(f"Task #{dot.add_task(' '.join(args.goal))} opened.")
    elif args.cmd in ("approve", "reject", "resume"):
        print(command(dot, f"/{args.cmd} {args.id}"))
    elif args.cmd in ("usage", "tasks", "approvals"):
        print(command(dot, f"/{args.cmd}"))
    elif args.cmd == "memory":
        print(command(dot, "/memory " + " ".join(args.q)))
    else:
        print("Dot - type /help for commands, Ctrl+D to exit")
        while True:
            try:
                line = input("› ").strip()
            except (EOFError, KeyboardInterrupt):
                print(); break
            if line:
                print(command(dot, line) if line.startswith("/") else dot.chat(line))
                print()
    sys.stdout.flush()
