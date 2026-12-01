"""Always-on with zero model cost: the triggers run as plain code (Python, HTTP, shell).
The model wakes only when a trigger finds a real change that passes the filters.

Trigger types (in dot.toml, under [[triggers]]):
  schedule - fixed time ("08:00") or interval (every_minutes); sends a prompt to the Dot
  file     - file or folder changed
  url      - a web page changed (optionally only a regex-matched part of it)
  command  - a shell command whose output changed (e.g. an IMAP mail check, an RSS feed, an API)
Common fields: name, priority (0/1/2), include / exclude (regexes that filter noise without the model)
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import time
import urllib.request
from datetime import datetime
from pathlib import Path

from .db import DB


def _h(s: str) -> str:
    return hashlib.sha256(s.encode("utf-8", "ignore")).hexdigest()[:16]


class Triggers:
    def __init__(self, db: DB, specs: list[dict]):
        self.db, self.specs = db, specs

    def emit(self, source: str, payload: dict, priority: int = 1) -> int:
        return self.db.x("INSERT INTO events(ts,source,priority,payload) VALUES(?,?,?,?)",
                         (time.time(), source, priority, json.dumps(payload, ensure_ascii=False))).lastrowid

    def poll(self, now: float | None = None) -> int:
        now = now or time.time()
        n = 0
        for spec in self.specs:
            try:
                n += self._poll_one(spec, now)
            except Exception as e:  # one broken trigger must not take down the daemon
                self.db.kv_set(f"trig_err:{spec.get('name')}", f"{time.ctime(now)} {e}"[:300])
        return n

    def _due(self, key: str, every_s: float, now: float) -> bool:
        last = float(self.db.kv_get(key, "0"))
        if now - last >= every_s:
            self.db.kv_set(key, str(now))
            return True
        return False

    def _changed(self, name: str, content: str) -> bool:
        k = f"fp:{name}"
        new = _h(content)
        old = self.db.kv_get(k)
        self.db.kv_set(k, new)
        return old is not None and old != new  # the first run only records the baseline

    def _passes(self, spec: dict, text: str) -> bool:
        if spec.get("include") and not re.search(spec["include"], text, re.I | re.M):
            return False
        if spec.get("exclude") and re.search(spec["exclude"], text, re.I | re.M):
            return False
        return True

    def _poll_one(self, s: dict, now: float) -> int:
        name, typ, pr = s.get("name", s.get("type")), s.get("type"), int(s.get("priority", 1))
        if typ == "schedule":
            if "at" in s:
                hh, mm = map(int, s["at"].split(":"))
                d = datetime.fromtimestamp(now)
                stamp = d.strftime("%Y-%m-%d")
                days = s.get("days")  # e.g. [0,1,2,3,4] = Monday to Friday
                if (d.hour, d.minute) >= (hh, mm) and self.db.kv_get(f"sched:{name}") != stamp \
                        and (days is None or d.weekday() in days):
                    self.db.kv_set(f"sched:{name}", stamp)
                    self.emit(f"schedule:{name}", {"prompt": s["prompt"], "task": s.get("task", False)}, pr)
                    return 1
            elif self._due(f"every:{name}", float(s.get("every_minutes", 60)) * 60, now):
                self.emit(f"schedule:{name}", {"prompt": s["prompt"], "task": s.get("task", False)}, pr)
                return 1
            return 0

        every = float(s.get("every_minutes", 5)) * 60
        if not self._due(f"poll:{name}", every, now):
            return 0
        if typ == "file":
            p = Path(os.path.expanduser(s["path"]))
            files = sorted(p.rglob("*")) if p.is_dir() else [p] if p.exists() else []
            sig = "\n".join(f"{f}:{f.stat().st_mtime}:{f.stat().st_size}" for f in files if f.is_file())
            content = sig
        elif typ == "url":
            req = urllib.request.Request(s["url"], headers={"User-Agent": "dot-agent/1.0"})
            with urllib.request.urlopen(req, timeout=20) as r:
                content = r.read(2_000_000).decode("utf-8", "ignore")
            if s.get("select"):
                content = "\n".join(re.findall(s["select"], content, re.S | re.I))
            content = re.sub(r"<[^>]+>", " ", content)
            content = re.sub(r"\s+", " ", content)
        elif typ == "command":
            p = subprocess.run(s["cmd"], shell=True, capture_output=True, text=True, timeout=60)
            content = p.stdout
        else:
            return 0
        if not self._changed(name, content) or not self._passes(s, content):
            return 0
        snippet = content[-int(s.get("snippet_chars", 1500)):]
        self.emit(f"{typ}:{name}", {"what": s.get("describe", f"{typ} '{name}' changed"),
                                    "snippet": snippet, "prompt": s.get("prompt"),
                                    "task": s.get("task", False)}, pr)
        return 1
