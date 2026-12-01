"""Voice for a call with Dot. Everything runs on the computer, so the phone needs no Google services.

STT: faster-whisper with the ivrit-ai model (excellent Hebrew), locally and free, with no quota and no API.
TTS: edge-tts, Microsoft's neural voices (he-IL-Hila / Avri), free and natural.
     If unavailable, the phone speaks with its own system voice (Android TextToSpeech).
Latency: the reply is split into sentences while it streams, and each sentence is spoken as soon as it ends.
"""
from __future__ import annotations

import asyncio
import io
import re
import threading

from .config import Config


class STT:
    def __init__(self, cfg: Config):
        self.cfg = cfg
        self._model = None
        self._lock = threading.Lock()

    @staticmethod
    def available() -> bool:
        try:
            import faster_whisper  # noqa: F401
            return True
        except Exception:
            return False

    def _load(self):
        if self._model is None:
            from faster_whisper import WhisperModel
            v = self.cfg.voice
            self._model = WhisperModel(v.get("stt_model", "small"), device=v.get("stt_device", "auto"),
                                       compute_type="int8")
        return self._model

    def warm(self) -> None:
        """Load the model in the background when Dot starts, so the first call doesn't wait."""
        if self.available():
            threading.Thread(target=lambda: self._safe_load(), daemon=True).start()

    def _safe_load(self):
        try:
            with self._lock:
                self._load()
        except Exception:
            pass

    def transcribe(self, wav: bytes) -> str:
        with self._lock:
            m = self._load()
            segs, _ = m.transcribe(io.BytesIO(wav), language=self.cfg.voice.get("language", "he"),
                                   beam_size=1, condition_on_previous_text=False)
            return " ".join(s.text.strip() for s in segs).strip()


class TTS:
    def __init__(self, cfg: Config):
        self.cfg = cfg

    @staticmethod
    def available() -> bool:
        try:
            import edge_tts  # noqa: F401
            return True
        except Exception:
            return False

    def synth(self, text: str) -> bytes | None:
        try:
            import edge_tts
        except Exception:
            return None

        async def go() -> bytes:
            c = edge_tts.Communicate(text, self.cfg.voice.get("tts_voice", "he-IL-HilaNeural"), rate="+6%")
            buf = bytearray()
            async for chunk in c.stream():
                if chunk.get("type") == "audio":
                    buf.extend(chunk["data"])
            return bytes(buf)

        try:
            return asyncio.run(go()) or None
        except Exception:
            return None


_END = re.compile(r"([.!?…:;]+[\"'”׳)]*)(\s+)|\n+")


class Sentences:
    """Splits a stream of text deltas into speakable sentences."""

    def __init__(self, min_len: int = 12):
        self.buf = ""
        self.min_len = min_len

    def feed(self, text: str) -> list[str]:
        self.buf += text
        out: list[str] = []
        start = 0
        for m in _END.finditer(self.buf):
            piece = self.buf[start:m.end()].strip()
            if len(piece) >= self.min_len:
                out.append(_clean(piece))
                start = m.end()
        self.buf = self.buf[start:]
        return [s for s in out if s]

    def flush(self) -> list[str]:
        rest, self.buf = _clean(self.buf.strip()), ""
        return [rest] if rest else []


def _clean(s: str) -> str:
    """Strip markdown that sounds bad when read aloud."""
    s = re.sub(r"```.*?```", " ", s, flags=re.S)
    s = re.sub(r"[*_`#>|]+", "", s)
    s = re.sub(r"^\s*[-•]\s*", "", s, flags=re.M)
    s = re.sub(r"https?://\S+", "a link", s)
    return re.sub(r"\s+", " ", s).strip()
