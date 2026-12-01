"""MCP server (stdio) that receives Claude Code's permission requests (--permission-prompt-tool).

Whenever Claude Code wants to do something that isn't pre-approved (a terminal command, sending mail through
a connector, a file outside the folder...), this tool gets called. It:
  1. Records an approval in Dot's DB and sends you a notification (phone / Windows / Telegram).
  2. Waits for your answer (approve / reject) from any app.
  3. Returns allow/deny to Claude Code. If nobody answers in time: deny, with an explanation.
This is the same experience as Claude Code's interactive permission prompt, except it reaches your phone.
"""
from __future__ import annotations

import json
import os
import sys
import time

TOOL = "approve"


def _decide(tool_name: str, tool_input: dict) -> dict:
    from .config import load
    from .db import DB
    from .notify import Notifier

    cfg = load(os.environ.get("DOT_CONFIG") or None)
    db = DB(os.environ.get("DOT_DB") or cfg.db_path)
    task_id = os.environ.get("DOT_TASK_ID") or None
    timeout = float(os.environ.get("DOT_APPROVAL_TIMEOUT", "600"))

    detail = _pretty(tool_name, tool_input)
    aid = db.x("INSERT INTO approvals(ts,task_id,action,detail) VALUES(?,?,?,?)",
               (time.time(), int(task_id) if task_id else None, _title(tool_name, tool_input), detail)).lastrowid
    Notifier(cfg, db).send(f"✋ Dot is asking: {_title(tool_name, tool_input)}", detail[:600], priority=2)

    end = time.time() + timeout
    while time.time() < end:
        r = db.one("SELECT status FROM approvals WHERE id=?", (aid,))
        if r and r["status"] != "pending":
            if r["status"] == "approved":
                return {"behavior": "allow", "updatedInput": tool_input}
            return {"behavior": "deny", "message": "The user rejected this action. Do not retry it; "
                                                   "find another way or explain what you need."}
        time.sleep(1.0)
    db.x("UPDATE approvals SET status='expired' WHERE id=? AND status='pending'", (aid,))
    return {"behavior": "deny", "message": "The user did not answer in time. Stop, and report that this "
                                           "action is waiting for approval."}


def _title(name: str, inp: dict) -> str:
    if name == "Bash":
        return "Run a command: " + str(inp.get("description") or inp.get("command", ""))[:80]
    if name in ("Write", "Edit", "MultiEdit", "NotebookEdit"):
        return f"Change a file: {inp.get('file_path') or inp.get('notebook_path', '')}"
    if name.startswith("mcp__"):
        parts = name.split("__")
        return f"Action in {parts[1] if len(parts) > 1 else name}: {parts[-1]}"
    return f"Use the tool {name}"


def _pretty(name: str, inp: dict) -> str:
    if name == "Bash":
        return str(inp.get("command", ""))
    if name == "Write":
        return f"{inp.get('file_path')}\n\n{str(inp.get('content', ''))[:1500]}"
    if name == "Edit":
        return f"{inp.get('file_path')}\n- {str(inp.get('old_string', ''))[:600]}\n+ {str(inp.get('new_string', ''))[:600]}"
    return json.dumps(inp, ensure_ascii=False, indent=1)[:2000]


_OUT = None


def _send(obj: dict) -> None:
    _OUT.write(json.dumps(obj, ensure_ascii=False) + "\n")
    _OUT.flush()


def _std_streams():
    """stdin/stdout as UTF-8. In a windowed exe (Dot.exe) Python has no sys.stdin, so the pipe handles
    Claude Code passed in are opened directly."""
    if sys.stdin is not None and sys.stdout is not None:
        for s in (sys.stdin, sys.stdout):
            try:
                s.reconfigure(encoding="utf-8")
            except Exception:
                pass
        return sys.stdin, sys.stdout
    import ctypes
    import msvcrt
    k = ctypes.windll.kernel32
    fin = os.fdopen(msvcrt.open_osfhandle(k.GetStdHandle(-10), os.O_RDONLY), "r", encoding="utf-8")
    fout = os.fdopen(msvcrt.open_osfhandle(k.GetStdHandle(-11), 0), "w", encoding="utf-8")
    return fin, fout


def serve() -> None:
    global _OUT
    fin, _OUT = _std_streams()
    for line in fin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError:
            continue
        mid, method = msg.get("id"), msg.get("method", "")
        if mid is None:  # notification
            continue
        p = msg.get("params") or {}
        if method == "initialize":
            res = {"protocolVersion": p.get("protocolVersion", "2024-11-05"),
                   "capabilities": {"tools": {}}, "serverInfo": {"name": "dot", "version": "0.3"}}
        elif method == "tools/list":
            res = {"tools": [{
                "name": TOOL,
                "description": "Ask the user (via Dot) to approve a tool call.",
                "inputSchema": {"type": "object", "properties": {
                    "tool_name": {"type": "string"}, "input": {"type": "object"},
                    "tool_use_id": {"type": "string"}}, "required": ["tool_name", "input"]},
            }]}
        elif method == "tools/call":
            a = p.get("arguments") or {}
            try:
                decision = _decide(str(a.get("tool_name", "")), a.get("input") or {})
            except Exception as e:  # fail closed
                decision = {"behavior": "deny", "message": f"approval system error: {e}"}
            res = {"content": [{"type": "text", "text": json.dumps(decision, ensure_ascii=False)}]}
        elif method == "ping":
            res = {}
        else:
            _send({"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": "method not found"}})
            continue
        _send({"jsonrpc": "2.0", "id": mid, "result": res})


def command() -> list[str]:
    """How Claude Code launches this server, both from source and inside Dot.exe."""
    if getattr(sys, "frozen", False):
        return [sys.executable, "--mcp-permission"]
    return [sys.executable, "-m", "dot.permission_mcp"]


if __name__ == "__main__":
    serve()
