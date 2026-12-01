"""Notifications to you: log file always, plus optionally ntfy.sh (phone push), Telegram, or a desktop notification."""
from __future__ import annotations

import json
import shutil
import subprocess
import time
import urllib.parse
import urllib.request
from datetime import datetime

from .config import Config


class Notifier:
    def __init__(self, cfg: Config, db=None):
        self.cfg = cfg
        self.db = db
        self.log = cfg.home / "notifications.log"
        self.outbox: list[str] = []  # for tests and the CLI

    def quiet(self) -> bool:
        a, b = self.cfg.daemon.quiet_hours
        h = datetime.now().hour
        return (a <= h or h < b) if a > b else (a <= h < b)

    def send(self, title: str, body: str, priority: int = 1) -> None:
        msg = f"{title}\n{body}".strip()
        self.outbox.append(msg)
        if self.db is not None:
            self.db.x("INSERT INTO notes(ts,title,body,priority) VALUES(?,?,?,?)",
                      (time.time(), title, body, priority))
        with open(self.log, "a", encoding="utf-8") as f:
            f.write(f"[{time.ctime()}] {msg}\n\n")
        if priority < 2 and self.quiet():
            return  # stays in the log; shows up in the morning briefing
        n = self.cfg.notify
        try:
            if n.get("ntfy_topic"):
                url = n.get("ntfy_server", "https://ntfy.sh") + "/" + n["ntfy_topic"]
                req = urllib.request.Request(url, data=body.encode()[:4000],
                                             headers={"Title": title.encode("ascii", "ignore").decode() or "Dot",
                                                      "Priority": "high" if priority >= 2 else "default"})
                urllib.request.urlopen(req, timeout=10)
            tg = self.cfg.telegram
            if tg.get("token") and tg.get("chat_id"):
                data = urllib.parse.urlencode({"chat_id": tg["chat_id"], "text": msg[:4000]}).encode()
                urllib.request.urlopen(f"https://api.telegram.org/bot{tg['token']}/sendMessage", data, timeout=10)
            if n.get("desktop") and shutil.which("notify-send"):
                subprocess.run(["notify-send", title, body[:500]], timeout=5)
        except Exception as e:  # a notification failure must not take down the agent
            with open(self.log, "a", encoding="utf-8") as f:
                f.write(f"[notify-error] {json.dumps(str(e))}\n")
