"""Configuration: dot.toml next to the data folder, with safe defaults."""
from __future__ import annotations

import os
import tomllib
from dataclasses import dataclass, field
from pathlib import Path

HOME = Path(os.environ.get("DOT_HOME", Path.home() / ".dot"))


@dataclass
class BudgetCfg:
    # Unit: list-price USD equivalent, as reported by `claude -p` itself.
    # It is not a payment (the subscription is flat-rate); it is a good proxy for how much of the quota a call used.
    window_hours: float = 5.0            # the subscription's rolling limit window
    window_budget: float = 3.0           # how much the Dot may use per window (raise or lower it to suit your plan)
    weekly_budget: float = 40.0
    background_share: float = 0.6        # background work never uses more than 60% of the budget, the rest stays for you
    per_call_cap: float = 0.5            # hard cap per call (--max-budget-usd)


@dataclass
class ModelsCfg:
    triage: str = "haiku"     # classification, filtering, summaries: cheapest
    default: str = "sonnet"   # normal conversation and tasks
    heavy: str = "opus"       # only on escalation or explicit request
    fallback: str = "haiku"


@dataclass
class MemoryCfg:
    recent_turns: int = 8          # how many recent turns go into the context
    recall_k: int = 6              # how many memories are retrieved per request
    recall_chars: int = 1800       # cap on the size of memory text injected
    compact_after: int = 30        # past how many turns to compact into memory


@dataclass
class DaemonCfg:
    tick_seconds: int = 30         # how often the cheap triggers are checked (no model)
    batch_window: int = 600        # non-urgent events are batched into a digest every 10 minutes
    quiet_hours: tuple[int, int] = (23, 7)  # no non-urgent notifications at these hours
    max_task_steps: int = 8


@dataclass
class Config:
    home: Path = HOME
    workdir: Path = HOME / "workspace"     # the Dot's "computer": a folder where it may work
    persona: str = "You are Dot, a proactive personal assistant. Be concise. Reply in the user's language."
    budget: BudgetCfg = field(default_factory=BudgetCfg)
    models: ModelsCfg = field(default_factory=ModelsCfg)
    memory: MemoryCfg = field(default_factory=MemoryCfg)
    daemon: DaemonCfg = field(default_factory=DaemonCfg)
    mcp_config: str | None = None          # MCP connectors (Gmail, Calendar...) - loaded only for tasks that need them
    triggers: list[dict] = field(default_factory=list)
    notify: dict = field(default_factory=dict)
    telegram: dict = field(default_factory=dict)
    server: dict = field(default_factory=lambda: {"host": "0.0.0.0", "port": 4747})

    @property
    def db_path(self) -> Path:
        return self.home / "dot.db"


def _merge(dc, data: dict):
    for k, v in data.items():
        if hasattr(dc, k):
            cur = getattr(dc, k)
            if hasattr(cur, "__dataclass_fields__") and isinstance(v, dict):
                _merge(cur, v)
            elif isinstance(cur, tuple) and isinstance(v, list):
                setattr(dc, k, tuple(v))
            elif isinstance(cur, Path):
                setattr(dc, k, Path(os.path.expanduser(v)))
            else:
                setattr(dc, k, v)


def load(path: str | Path | None = None) -> Config:
    cfg = Config()
    p = Path(path) if path else cfg.home / "dot.toml"
    if p.exists():
        with open(p, "rb") as f:
            _merge(cfg, tomllib.load(f))
    cfg.home.mkdir(parents=True, exist_ok=True)
    cfg.workdir.mkdir(parents=True, exist_ok=True)
    return cfg
