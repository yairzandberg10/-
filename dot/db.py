"""SQLite storage: one local file holds all of the Dot's state. No server and no extra cost."""
from __future__ import annotations

import sqlite3
import threading
from pathlib import Path

SCHEMA = """
PRAGMA journal_mode=WAL;

-- every model call, used for the quota calculation
CREATE TABLE IF NOT EXISTS ledger (
    id INTEGER PRIMARY KEY,
    ts REAL NOT NULL,
    model TEXT NOT NULL,
    purpose TEXT NOT NULL,
    input_tokens INTEGER DEFAULT 0,
    output_tokens INTEGER DEFAULT 0,
    cache_read INTEGER DEFAULT 0,
    cache_write INTEGER DEFAULT 0,
    cost_usd REAL DEFAULT 0,
    weighted REAL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS ledger_ts ON ledger(ts);

-- long-term memory (facts + episode summaries), with a local FTS5 search index
CREATE TABLE IF NOT EXISTS memory (
    id INTEGER PRIMARY KEY,
    ts REAL NOT NULL,
    kind TEXT NOT NULL,          -- fact | episode | preference
    text TEXT NOT NULL,
    importance INTEGER DEFAULT 1,
    last_used REAL
);
CREATE VIRTUAL TABLE IF NOT EXISTS memory_fts USING fts5(text, content='memory', content_rowid='id');
CREATE TRIGGER IF NOT EXISTS memory_ai AFTER INSERT ON memory BEGIN
  INSERT INTO memory_fts(rowid, text) VALUES (new.id, new.text);
END;
CREATE TRIGGER IF NOT EXISTS memory_ad AFTER DELETE ON memory BEGIN
  INSERT INTO memory_fts(memory_fts, rowid, text) VALUES ('delete', old.id, old.text);
END;

-- recent conversation (a short window; older turns are compacted into memory)
CREATE TABLE IF NOT EXISTS turns (
    id INTEGER PRIMARY KEY,
    ts REAL NOT NULL,
    role TEXT NOT NULL,
    text TEXT NOT NULL
);

-- events from the triggers (detected without the model)
CREATE TABLE IF NOT EXISTS events (
    id INTEGER PRIMARY KEY,
    ts REAL NOT NULL,
    source TEXT NOT NULL,
    priority INTEGER DEFAULT 1,  -- 0=low 1=normal 2=urgent
    payload TEXT NOT NULL,
    status TEXT DEFAULT 'new'    -- new | handled | dropped
);

-- long-running background tasks
CREATE TABLE IF NOT EXISTS tasks (
    id INTEGER PRIMARY KEY,
    created REAL NOT NULL,
    updated REAL NOT NULL,
    goal TEXT NOT NULL,
    status TEXT DEFAULT 'pending', -- pending | running | waiting_approval | done | failed | paused
    model TEXT,
    session_id TEXT,
    steps INTEGER DEFAULT 0,
    max_steps INTEGER DEFAULT 8,
    notes TEXT DEFAULT '',
    result TEXT
);

-- actions that need the user's approval
CREATE TABLE IF NOT EXISTS approvals (
    id INTEGER PRIMARY KEY,
    ts REAL NOT NULL,
    task_id INTEGER,
    action TEXT NOT NULL,
    detail TEXT NOT NULL,
    status TEXT DEFAULT 'pending'   -- pending | approved | rejected
);

-- answer cache: the same question costs nothing the second time
CREATE TABLE IF NOT EXISTS cache (
    key TEXT PRIMARY KEY,
    ts REAL NOT NULL,
    value TEXT NOT NULL
);

-- notification feed (the apps read it by polling, with no Google push service needed)
CREATE TABLE IF NOT EXISTS notes (
    id INTEGER PRIMARY KEY,
    ts REAL NOT NULL,
    title TEXT NOT NULL,
    body TEXT NOT NULL,
    priority INTEGER DEFAULT 1,
    seen INTEGER DEFAULT 0
);

-- general state (trigger fingerprints, last run times)
CREATE TABLE IF NOT EXISTS kv (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
"""


class DB:
    def __init__(self, path: str | Path):
        self.path = str(path)
        Path(self.path).parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self.conn = sqlite3.connect(self.path, check_same_thread=False, isolation_level=None)
        self.conn.row_factory = sqlite3.Row
        self.conn.executescript(SCHEMA)

    def x(self, sql: str, params: tuple = ()) -> sqlite3.Cursor:
        with self._lock:
            return self.conn.execute(sql, params)

    def all(self, sql: str, params: tuple = ()) -> list[sqlite3.Row]:
        return self.x(sql, params).fetchall()

    def one(self, sql: str, params: tuple = ()):
        return self.x(sql, params).fetchone()

    def kv_get(self, key: str, default: str | None = None) -> str | None:
        r = self.one("SELECT value FROM kv WHERE key=?", (key,))
        return r["value"] if r else default

    def kv_set(self, key: str, value: str) -> None:
        self.x("INSERT INTO kv(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
               (key, value))
