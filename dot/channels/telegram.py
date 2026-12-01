"""Talk to the Dot from your phone through a Telegram bot. Long polling is free (no model involved).
Only the configured chat_id is allowed in. Every other message is ignored before it reaches the model."""
from __future__ import annotations

import json
import threading
import time
import urllib.parse
import urllib.request

from ..agent import Dot
from ..cli import command


class TelegramChannel:
    def __init__(self, dot: Dot):
        self.dot = dot
        self.token = dot.cfg.telegram["token"]
        self.allowed = str(dot.cfg.telegram.get("chat_id", ""))
        self.offset = int(dot.db.kv_get("tg_offset", "0"))

    def _api(self, method: str, **params) -> dict:
        data = urllib.parse.urlencode(params).encode()
        with urllib.request.urlopen(f"https://api.telegram.org/bot{self.token}/{method}", data,
                                    timeout=int(params.get("timeout", 0)) + 15) as r:
            return json.loads(r.read())

    def send(self, chat_id: str, text: str) -> None:
        for i in range(0, max(len(text), 1), 4000):
            self._api("sendMessage", chat_id=chat_id, text=text[i:i + 4000] or "…")

    def loop(self, stop: threading.Event) -> None:
        while not stop.is_set():
            try:
                res = self._api("getUpdates", offset=self.offset, timeout=50)
            except Exception:
                time.sleep(5); continue
            for u in res.get("result", []):
                self.offset = u["update_id"] + 1
                self.dot.db.kv_set("tg_offset", str(self.offset))
                m = u.get("message") or {}
                chat, text = str(m.get("chat", {}).get("id", "")), m.get("text") or ""
                if not text or (self.allowed and chat != self.allowed):
                    continue
                if not self.allowed:  # first contact: tell the user their chat_id, don't spend quota
                    self.send(chat, f"Your chat_id: {chat}\nAdd it to dot.toml under [telegram] chat_id")
                    continue
                try:
                    self._api("sendChatAction", chat_id=chat, action="typing")
                    reply = command(self.dot, text) if text.startswith("/") else self.dot.chat(text)
                except Exception as e:
                    reply = f"Error: {e}"
                self.send(chat, reply)
