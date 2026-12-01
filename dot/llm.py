"""Calls Claude through the Claude Code CLI (`claude -p`), using your subscription login rather than an API key.

The biggest saving is here. A plain `claude -p` call loads about 47K tokens of context
(the built-in system prompt, tool definitions, CLAUDE.md, MCP servers).
In "think" mode we strip all of that and send about 1.4K tokens, so a simple reply costs roughly 33 times less.
Tools and connectors load only in the profiles that need them.
"""
from __future__ import annotations

import json
import os
import shutil
import subprocess
import tempfile
from dataclasses import dataclass

from .config import Config

THINK_TOOLS = ""  # no tools: text in, text out
WORK_TOOLS = "Read,Write,Edit,Glob,Grep,Bash,WebSearch,WebFetch"
# Actions the Dot must never run without approval, even in work mode
ALWAYS_DENY = [
    "Bash(rm -rf:*)", "Bash(sudo:*)", "Bash(git push:*)", "Bash(curl -X POST:*)",
    "Bash(ssh:*)", "Bash(scp:*)",
]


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

    def build_cmd(self, prompt: str, *, model: str, profile: str, system: str,
                  resume: str | None = None, system_file: str | None = None) -> list[str]:
        # The prompt goes in through stdin and the system prompt through a file, so Windows
        # cmd.exe never mangles Hebrew, newlines or special characters such as & | < >
        sysf = system_file or system
        c = [self.bin, "-p", "--output-format", "json", "--model", model,
             "--fallback-model", self.cfg.models.fallback if model != self.cfg.models.fallback else self.cfg.models.default,
             "--max-budget-usd", str(self.cfg.budget.per_call_cap)]
        if profile == "think":
            # Minimal context: replace the system prompt, no tools, no MCP, no settings, no saved session
            c += ["--system-prompt-file", sysf, "--tools", THINK_TOOLS, "--strict-mcp-config",
                  "--setting-sources", "", "--no-session-persistence"]
        else:
            c += ["--append-system-prompt-file", sysf, "--tools", WORK_TOOLS,
                  "--allowedTools", WORK_TOOLS, "--disallowedTools", *ALWAYS_DENY,
                  "--permission-mode", "acceptEdits", "--setting-sources", ""]
            if profile == "connect" and self.cfg.mcp_config:
                c += ["--mcp-config", self.cfg.mcp_config]
            else:
                c += ["--strict-mcp-config"]
            if resume:
                c += ["--resume", resume]
        return c

    def run(self, prompt: str, *, model: str, profile: str = "think", system: str = "",
            resume: str | None = None, timeout: int = 600) -> Result:
        if self.fake:
            return self._fake(prompt, model)
        with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False, encoding="utf-8",
                                         dir=self.cfg.home) as f:
            f.write(system or self.cfg.persona)
            sysfile = f.name
        cmd = self.build_cmd(prompt, model=model, profile=profile, system="", resume=resume,
                             system_file=sysfile)
        cwd = str(self.cfg.workdir) if profile != "think" else str(self.cfg.home)
        flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)  # Windows: no black console window flashes up
        try:
            p = subprocess.run(cmd, input=prompt, capture_output=True, text=True, encoding="utf-8",
                               errors="replace", timeout=timeout, cwd=cwd, creationflags=flags)
        except subprocess.TimeoutExpired as e:
            raise LLMError(f"timeout after {timeout}s") from e
        finally:
            try:
                os.unlink(sysfile)
            except OSError:
                pass
        out = p.stdout.strip()
        try:
            d = json.loads(out.splitlines()[-1]) if out else {}
        except json.JSONDecodeError:
            d = {}
        text = d.get("result") or ""
        blob = (text + " " + p.stderr).lower()
        if d.get("is_error") or p.returncode != 0:
            if any(s in blob for s in ("usage limit", "rate limit", "limit reached", "429", "overloaded_error")):
                raise QuotaExhausted(text or p.stderr[-300:])
            if not text:
                raise LLMError((p.stderr or out)[-500:])
        u = d.get("usage") or {}
        used_model = next(iter(d.get("modelUsage") or {}), model)
        return Result(text=text, model=used_model, session_id=d.get("session_id"),
                      cost_usd=float(d.get("total_cost_usd") or 0),
                      input_tokens=int(u.get("input_tokens") or 0),
                      output_tokens=int(u.get("output_tokens") or 0),
                      cache_read=int(u.get("cache_read_input_tokens") or 0),
                      cache_write=int(u.get("cache_creation_input_tokens") or 0), raw=d)

    # --- offline backend for tests (DOT_FAKE_LLM=1) ---
    def _fake(self, prompt: str, model: str) -> Result:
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
            text = f"[{model}] ok"
        cost = {"haiku": 0.0003, "sonnet": 0.002, "opus": 0.01}.get(model, 0.002)
        return Result(text, model, "fake-session", cost, 100, 20, 0, 0, {})
