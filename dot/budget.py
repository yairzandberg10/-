"""Quota governor: decides before every call whether to run it, downgrade the model, or defer it.

Principles:
1. The user comes first: background work never uses more than background_share of the window.
2. As usage rises, downgrade: opus -> sonnet -> haiku.
3. When the limit is hit (429 / usage limit), stop and wait, with no retry storm,
   and learn the real ceiling automatically (auto-calibration).
"""
from __future__ import annotations

import json
import time
from dataclasses import dataclass

from .config import Config
from .db import DB
from .llm import Result

LADDER = ["opus", "sonnet", "haiku"]


@dataclass
class Decision:
    action: str          # run | defer
    model: str
    reason: str = ""


class Governor:
    def __init__(self, cfg: Config, db: DB):
        self.cfg, self.db = cfg, db

    # --- measurement ---
    def spent(self, hours: float | None = None) -> float:
        since = time.time() - 3600 * (hours or self.cfg.budget.window_hours)
        r = self.db.one("SELECT COALESCE(SUM(cost_usd),0) s FROM ledger WHERE ts>=?", (since,))
        return float(r["s"])

    def window_budget(self) -> float:
        learned = self.db.kv_get("learned_window_ceiling")
        b = self.cfg.budget.window_budget
        return min(b, float(learned)) if learned else b

    def real(self) -> dict | None:
        """The subscription's real usage as reported by Claude Code (rate_limit_event). None if stale."""
        raw = self.db.kv_get("rate_limit")
        if not raw:
            return None
        try:
            d = json.loads(raw)
        except json.JSONDecodeError:
            return None
        now = time.time()
        w5 = (d.get("unifiedWindows") or {}).get("five_hour") or {}
        w7 = (d.get("unifiedWindows") or {}).get("seven_day") or {}
        out = {}
        if w5 and float(w5.get("resetsAt") or 0) > now:
            out["five_hour"] = float(w5.get("utilization") or 0)
            out["five_hour_reset"] = float(w5.get("resetsAt"))
        if w7 and float(w7.get("resetsAt") or 0) > now:
            out["seven_day"] = float(w7.get("utilization") or 0)
            out["seven_day_reset"] = float(w7.get("resetsAt"))
        return out or None

    def pressure(self) -> float:
        """0..1+ : how much of the window is used up. Uses the subscription's real numbers when available
        (which also include your usage in claude.ai / Claude Code, so Dot backs off when you're busy)."""
        r = self.real()
        if r:
            return max(r.get("five_hour", 0), r.get("seven_day", 0))
        wb = self.window_budget()
        return max(self.spent() / wb if wb else 1.0, self.spent(24 * 7) / self.cfg.budget.weekly_budget)

    def on_rate_limit(self, info: dict | None) -> None:
        if not info:
            return
        info = dict(info, _ts=time.time())
        self.db.kv_set("rate_limit", json.dumps(info))
        if info.get("status") not in (None, "allowed", "allowed_warning") and info.get("resetsAt"):
            self.db.kv_set("quota_block_until", str(float(info["resetsAt"])))

    def blocked_until(self) -> float:
        return float(self.db.kv_get("quota_block_until", "0"))

    # --- decision ---
    def decide(self, want_model: str, *, background: bool) -> Decision:
        now = time.time()
        if self.blocked_until() > now:
            mins = int((self.blocked_until() - now) / 60) + 1
            return Decision("defer", want_model, f"quota limit reached, waiting about {mins} min")
        p = self.pressure()
        if background:
            if p >= self.cfg.budget.background_share:
                return Decision("defer", want_model, f"background is paused: {p:.0%} of the window is used")
            # downgrade gradually as the window fills up
            if p >= self.cfg.budget.background_share * 0.5:
                return Decision("run", self._down(want_model, 1), "medium pressure: downgraded the model")
            return Decision("run", want_model)
        # user request: never blocked, only downgraded
        if p >= 0.9:
            return Decision("run", self.cfg.models.triage, "window almost used up: answering with the light model")
        if p >= 0.6:
            return Decision("run", self._down(want_model, 1), "pressure: downgraded the model")
        return Decision("run", want_model)

    def _down(self, model: str, steps: int) -> str:
        m = model.split("-")[0] if model.startswith(("opus", "sonnet", "haiku")) else model
        if m not in LADDER:
            return model
        return LADDER[min(LADDER.index(m) + steps, len(LADDER) - 1)]

    # --- recording ---
    def record(self, r: Result, purpose: str) -> None:
        self.db.x("INSERT INTO ledger(ts,model,purpose,input_tokens,output_tokens,cache_read,cache_write,cost_usd)"
                  " VALUES(?,?,?,?,?,?,?,?)",
                  (time.time(), r.model, purpose, r.input_tokens, r.output_tokens, r.cache_read,
                   r.cache_write, r.cost_usd))

    def on_quota_hit(self, backoff_minutes: int = 30) -> None:
        """Hit the real limit: block until the reported reset (or back off) and learn the ceiling."""
        if self.blocked_until() > time.time():
            return  # the CLI already told us exactly when it resets
        spent = self.spent()
        if spent > 0:
            self.db.kv_set("learned_window_ceiling", f"{spent * 0.9:.4f}")
        prev = float(self.db.kv_get("quota_backoff", "0") or 0)
        mins = min(max(backoff_minutes, prev * 2), 300) if prev else backoff_minutes
        self.db.kv_set("quota_backoff", str(mins))
        self.db.kv_set("quota_block_until", str(time.time() + mins * 60))

    def on_success(self) -> None:
        if self.db.kv_get("quota_backoff"):
            self.db.kv_set("quota_backoff", "0")

    def report(self) -> dict:
        rows = self.db.all("SELECT model, purpose, COUNT(*) n, SUM(cost_usd) c FROM ledger WHERE ts>=? "
                           "GROUP BY model, purpose ORDER BY c DESC",
                           (time.time() - 3600 * self.cfg.budget.window_hours,))
        return {"real": self.real(),
                "window_spent": round(self.spent(), 4), "window_budget": round(self.window_budget(), 4),
                "week_spent": round(self.spent(24 * 7), 4), "pressure": round(self.pressure(), 3),
                "blocked_until": self.blocked_until(),
                "breakdown": [dict(r) for r in rows]}
