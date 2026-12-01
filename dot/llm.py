"""Calls Claude through the Claude Code CLI (`claude -p`), using your subscription login rather than an API key.

Two profiles:
  think - minimal context (~1.4K tokens instead of ~47K): no tools, no MCP, no settings. Cheap conversation.
  full  - **all of Claude Code**: every built-in tool (Bash, Read/Write/Edit, Web, subagents, TodoWrite,
          Notebook, Skills), your user settings (skills, plugins, hooks, CLAUDE.md), your MCP servers,
          and a session that continues (resume). Every action that isn't pre-approved goes to an approval
          on your phone through permission_mcp (--permission-prompt-tool).

Everything runs over stream-json, so we get:
  - text deltas as they arrive (the voice call starts speaking from the first sentence),
  - live progress for the apps ("searching the web…", "running a command…"),
  - rate_limit_event: the subscription's **real** usage (5-hour and weekly windows), not an estimate.
"""
from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import tempfile
import threading
from dataclasses import dataclass, field
from typing import Callable

from .config import Config

THINK_TOOLS = ""
# Pre-approved without asking: read-only or low-risk. Everything else -> approval on the phone.
SAFE_ALLOW = [
    "Read", "Glob", "Grep", "LS", "WebSearch", "WebFetch", "TodoWrite", "Task", "Agent", "Skill",
    "NotebookRead", "Bash(ls:*)", "Bash(pwd)", "Bash(cat:*)", "Bash(head:*)", "Bash(tail:*)", "Bash(wc:*)",
    "Bash(git status:*)", "Bash(git diff:*)", "Bash(git log:*)", "Bash(date)",
]
ALWAYS_DENY = ["Bash(rm -rf /:*)", "Bash(sudo:*)", "Bash(mkfs:*)", "Bash(dd if=:*)", "Bash(shutdown:*)"]

Event = dict
OnEvent = Callable[[Event], None]


class QuotaExhausted(RuntimeError):
    """The subscription's window limit was reached. The daemon waits instead of hammering it."""


class LLMError(RuntimeError):
    pass


@dataclass
class Result:
    text: str
    model: str
    session_id: str | None
    cost_usd: float
    input_tokens: int
    output_tokens: int
    cache_read: int
    cache_write: int
    raw: dict
    rate_limit: dict | None = None
    tools_used: list[str] = field(default_factory=list)


TOOL_WORDS = {
    "Bash": "מריץ פקודה", "Read": "קורא קובץ", "Write": "כותב קובץ", "Edit": "עורך קובץ",
    "MultiEdit": "עורך קובץ", "Glob": "מחפש קבצים", "Grep": "מחפש בתוך קבצים", "LS": "מסתכל בתיקייה",
    "WebSearch": "מחפש באינטרנט", "WebFetch": "קורא דף אינטרנט", "Task": "שולח סוכן-משנה",
    "Agent": "שולח סוכן-משנה", "TodoWrite": "מתכנן שלבים", "Skill": "משתמש במיומנות",
    "NotebookEdit": "עורך מחברת", "ToolSearch": "מכין כלים",
}
QUIET_HINT = {"ToolSearch", "TodoWrite"}


def tool_phrase(name: str, inp: dict) -> str:
    base = TOOL_WORDS.get(name)
    if name.startswith("mcp__"):
        parts = name.split("__")
        base = f"עובד עם {parts[1] if len(parts) > 1 else 'מחבר'}"
    if name in QUIET_HINT:
        return base or name
    hint = inp.get("description") or inp.get("query") or inp.get("url") or inp.get("file_path") \
        or inp.get("pattern") or inp.get("command") or ""
    return f"{base or name}" + (f": {str(hint)[:70]}" if hint else "")


class Claude:
    def __init__(self, cfg: Config):
        self.cfg = cfg
        self.bin = os.environ.get("DOT_CLAUDE_BIN") or self._find_bin()
        self.fake = os.environ.get("DOT_FAKE_LLM") == "1"

    @staticmethod
    def _find_bin() -> str:
        if os.name == "nt":  # Windows: prefer the native exe over claude.cmd (cmd.exe mangles arguments)
            for c in (os.path.expanduser(r"~\.local\bin\claude.exe"), shutil.which("claude.exe")):
                if c and os.path.exists(c):
                    return c
        return shutil.which("claude") or "claude"

    # ------------------------------------------------------------------ command
    def build_cmd(self, *, model: str, profile: str, system_file: str, resume: str | None = None,
                  perm_mcp_file: str | None = None) -> list[str]:
        c = [self.bin, "-p", "--output-format", "stream-json", "--verbose", "--include-partial-messages",
             "--model", model]
        fb = self.cfg.models.fallback if model != self.cfg.models.fallback else self.cfg.models.default
        c += ["--fallback-model", fb]
        if profile == "think":
            c += ["--system-prompt-file", system_file, "--tools", THINK_TOOLS, "--strict-mcp-config",
                  "--setting-sources", "", "--no-session-persistence",
                  "--max-budget-usd", str(self.cfg.budget.per_call_cap)]
            return c
        # full: the whole Claude Code harness (default tools, user settings, skills, plugins, hooks, MCP)
        h = self.cfg.harness
        c += ["--append-system-prompt-file", system_file,
              "--permission-mode", h.get("permission_mode", "acceptEdits"),
              "--allowedTools", ",".join(SAFE_ALLOW + list(h.get("allow", []))),
              "--disallowedTools", *ALWAYS_DENY,
              "--max-budget-usd", str(h.get("per_call_cap", 2.0))]
        mcp_files = [f for f in (perm_mcp_file, self.cfg.mcp_config) if f]
        if mcp_files:
            c += ["--mcp-config", *mcp_files]
        if perm_mcp_file:
            c += ["--permission-prompt-tool", "mcp__dot__approve"]
        for d in h.get("add_dirs", []):
            c += ["--add-dir", os.path.expanduser(d)]
        if resume:
            c += ["--resume", resume]
        return c

    def _perm_mcp(self, task_id: int | None, timeout: int) -> str:
        from .permission_mcp import command
        cmd = command()
        env = {"DOT_HOME": str(self.cfg.home), "DOT_DB": str(self.cfg.db_path),
               "DOT_APPROVAL_TIMEOUT": str(timeout), "PYTHONIOENCODING": "utf-8"}
        if not getattr(sys, "frozen", False):
            env["PYTHONPATH"] = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        if task_id:
            env["DOT_TASK_ID"] = str(task_id)
        f = tempfile.NamedTemporaryFile("w", suffix=".json", delete=False, encoding="utf-8", dir=self.cfg.home)
        json.dump({"mcpServers": {"dot": {"command": cmd[0], "args": cmd[1:], "env": env}}}, f)
        f.close()
        return f.name

    # ------------------------------------------------------------------ run
    def run(self, prompt: str, *, model: str, profile: str = "think", system: str = "",
            resume: str | None = None, timeout: int = 900, on_event: OnEvent | None = None,
            task_id: int | None = None, approval_timeout: int = 600) -> Result:
        profile = "think" if profile == "think" else "full"
        if self.fake:
            return self._fake(prompt, model, on_event)
        tmp: list[str] = []
        with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False, encoding="utf-8",
                                         dir=self.cfg.home) as f:
            f.write(system or self.cfg.persona)
            tmp.append(f.name)
        perm = None
        if profile == "full" and self.cfg.harness.get("phone_approvals", True):
            perm = self._perm_mcp(task_id, approval_timeout)
            tmp.append(perm)
        cmd = self.build_cmd(model=model, profile=profile, system_file=tmp[0], resume=resume, perm_mcp_file=perm)
        cwd = str(self.cfg.workdir) if profile == "full" else str(self.cfg.home)
        try:
            return self._stream(cmd, prompt, cwd, timeout, on_event, model)
        finally:
            for p in tmp:
                try:
                    os.unlink(p)
                except OSError:
                    pass

    def _stream(self, cmd, prompt, cwd, timeout, on_event, model) -> Result:
        flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)  # Windows: no black console window flashes up
        p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                             text=True, encoding="utf-8", errors="replace", cwd=cwd, creationflags=flags)
        err_buf: list[str] = []
        threading.Thread(target=lambda: err_buf.append(p.stderr.read()), daemon=True).start()
        timer = threading.Timer(timeout, p.kill)
        timer.start()
        try:
            p.stdin.write(prompt)
            p.stdin.close()
        except OSError:
            pass
        final: dict = {}
        rate: dict | None = None
        tools: list[str] = []
        emit = on_event or (lambda e: None)
        try:
            for line in p.stdout:
                line = line.strip()
                if not line.startswith("{"):
                    continue
                try:
                    d = json.loads(line)
                except json.JSONDecodeError:
                    continue
                t = d.get("type")
                if t == "stream_event":
                    ev = d.get("event") or {}
                    delta = ev.get("delta") or {}
                    if ev.get("type") == "content_block_delta" and delta.get("type") == "text_delta":
                        emit({"t": "delta", "text": delta.get("text", "")})
                elif t == "assistant":
                    for b in (d.get("message") or {}).get("content") or []:
                        if b.get("type") == "tool_use":
                            tools.append(b.get("name", "?"))
                            emit({"t": "tool", "name": b.get("name"),
                                  "text": tool_phrase(b.get("name", ""), b.get("input") or {})})
                elif t == "rate_limit_event":
                    rate = d.get("rate_limit_info")
                    emit({"t": "rate", "info": rate})
                elif t == "result":
                    final = d
        finally:
            p.wait()
            timer.cancel()
        if not final and p.returncode and p.returncode < 0:
            raise LLMError(f"timeout after {timeout}s")
        text = final.get("result") or ""
        blob = (text + " " + "".join(err_buf)).lower()
        limited = bool(rate) and rate.get("status") not in (None, "allowed", "allowed_warning")
        if final.get("is_error") or p.returncode != 0 or limited:
            if limited or any(s in blob for s in ("usage limit", "rate limit", "limit reached", "429",
                                                  "overloaded_error")):
                raise QuotaExhausted(text or "".join(err_buf)[-300:])
            if not text:
                raise LLMError(("".join(err_buf) or json.dumps(final))[-500:])
        u = final.get("usage") or {}
        used_model = next(iter(final.get("modelUsage") or {}), model)
        return Result(text=text, model=used_model, session_id=final.get("session_id"),
                      cost_usd=float(final.get("total_cost_usd") or 0),
                      input_tokens=int(u.get("input_tokens") or 0), output_tokens=int(u.get("output_tokens") or 0),
                      cache_read=int(u.get("cache_read_input_tokens") or 0),
                      cache_write=int(u.get("cache_creation_input_tokens") or 0),
                      raw=final, rate_limit=rate, tools_used=tools)

    # --- offline backend for tests (DOT_FAKE_LLM=1) ---
    def _fake(self, prompt: str, model: str, on_event: OnEvent | None = None) -> Result:
        low = prompt.lower()
        if "classify" in low and "json" in low:
            urgent = "urgent" in low or "דחוף" in prompt
            text = json.dumps({"act": urgent or "meeting" in low, "urgency": 2 if urgent else 1,
                               "summary": "fake triage", "needs": "think"})
        elif "extract durable facts" in low:
            text = json.dumps(["user likes short answers"])
        elif "next step" in low and "json" in low:
            text = json.dumps({"status": "done", "result": "fake task result", "needs_approval": None})
        else:
            text = f"[{model}] ok. Second sentence here."
            if on_event:
                for w in text.split(" "):
                    on_event({"t": "delta", "text": w + " "})
        cost = {"haiku": 0.0003, "sonnet": 0.002, "opus": 0.01}.get(model, 0.002)
        return Result(text, model, "fake-session", cost, 100, 20, 0, 0, {})
