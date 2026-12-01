"""Long-term memory without embeddings and without an API: local FTS5 search.

Each request gets only a few relevant memories (capped at recall_chars) plus a short window of recent turns,
not the whole history. That keeps the context, and the quota, small even after months of use.
"""
from __future__ import annotations

import json
import re
import time

from .config import Config
from .db import DB

WORD = re.compile(r"[\w֐-׿]{2,}", re.UNICODE)


class Memory:
    def __init__(self, cfg: Config, db: DB):
        self.cfg, self.db = cfg, db

    def add(self, text: str, kind: str = "fact", importance: int = 1) -> int:
        text = text.strip()
        dup = self.db.one("SELECT id FROM memory WHERE text=?", (text,))
        if dup:
            return dup["id"]
        return self.db.x("INSERT INTO memory(ts,kind,text,importance) VALUES(?,?,?,?)",
                         (time.time(), kind, text, importance)).lastrowid

    def forget(self, mem_id: int) -> None:
        self.db.x("DELETE FROM memory WHERE id=?", (mem_id,))

    def recall(self, query: str, k: int | None = None) -> list[str]:
        k = k or self.cfg.memory.recall_k
        words = list(dict.fromkeys(w.lower() for w in WORD.findall(query)))[:24]
        rows = []
        if words:
            q = " OR ".join(f'"{w}"' for w in words)
            rows = self.db.all(
                "SELECT m.id, m.text, m.importance FROM memory_fts f JOIN memory m ON m.id=f.rowid "
                "WHERE memory_fts MATCH ? ORDER BY bm25(memory_fts) - m.importance LIMIT ?", (q, k))
        # always include the important preferences
        prefs = self.db.all("SELECT id, text FROM memory WHERE kind='preference' ORDER BY importance DESC LIMIT 3")
        out, seen, total = [], set(), 0
        for r in list(prefs) + list(rows):
            if r["id"] in seen:
                continue
            if total + len(r["text"]) > self.cfg.memory.recall_chars:
                break
            seen.add(r["id"]); out.append(r["text"]); total += len(r["text"])
        if seen:
            self.db.x(f"UPDATE memory SET last_used=? WHERE id IN ({','.join('?' * len(seen))})",
                      (time.time(), *seen))
        return out

    # --- recent conversation ---
    def add_turn(self, role: str, text: str) -> None:
        self.db.x("INSERT INTO turns(ts,role,text) VALUES(?,?,?)", (time.time(), role, text))

    def recent(self, n: int | None = None) -> list[tuple[str, str]]:
        n = n or self.cfg.memory.recent_turns
        rows = self.db.all("SELECT role, text FROM turns ORDER BY id DESC LIMIT ?", (n,))
        return [(r["role"], r["text"][:1500]) for r in reversed(rows)]

    def needs_compaction(self) -> bool:
        return self.db.one("SELECT COUNT(*) c FROM turns")["c"] > self.cfg.memory.compact_after

    def take_old_turns(self) -> list[tuple[int, str, str]]:
        keep = self.cfg.memory.recent_turns
        rows = self.db.all("SELECT id, role, text FROM turns ORDER BY id DESC LIMIT -1 OFFSET ?", (keep,))
        return [(r["id"], r["role"], r["text"]) for r in reversed(rows)]

    def apply_compaction(self, upto_id: int, facts_json: str, episode: str | None = None) -> int:
        try:
            facts = json.loads(_extract_json(facts_json))
        except (json.JSONDecodeError, ValueError):
            facts = []
        n = 0
        for f in facts if isinstance(facts, list) else []:
            if isinstance(f, str) and 3 < len(f) < 400:
                self.add(f, "fact"); n += 1
        if episode:
            self.add(episode, "episode")
        self.db.x("DELETE FROM turns WHERE id<=?", (upto_id,))
        return n


def _extract_json(s: str) -> str:
    """Pull the first JSON value out of a model reply (which sometimes wraps it in ```json)."""
    s = s.strip()
    m = re.search(r"```(?:json)?\s*(.*?)```", s, re.S)
    if m:
        s = m.group(1).strip()
    starts = [i for i in (s.find("{"), s.find("[")) if i >= 0]
    if not starts:
        raise ValueError("no json")
    i = min(starts)
    close = "}" if s[i] == "{" else "]"
    j = s.rfind(close)
    return s[i:j + 1]
