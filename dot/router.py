"""Model and profile routing with no model call: plain regex rules, zero cost.

profile: think (no tools, minimal context) | full (all of Claude Code: tools, MCP, skills, subagents)
tier:    triage (haiku) | default (sonnet) | heavy (opus)
"""
from __future__ import annotations

import re
from dataclasses import dataclass

from .config import Config

R = lambda *ws: re.compile("|".join(ws), re.I)  # noqa: E731

CONNECT = R(r"\bmail\b", r"e-?mail", r"gmail", r"calendar", r"\bmeeting", r"drive\b", r"slack",
            "מייל", "אימייל", "יומן", "פגישה", "דרייב", "סלאק", "תזכורת ביומן")
WORK = R(r"https?://", r"\bfile", r"\bfolder", r"\brun\b", r"script", r"\bcode\b", r"search the web", r"browse",
         r"download", r"\bcsv\b", r"\bpdf\b", r"latest", r"news", r"price",
         "קובץ", "תיקייה", "תריץ", "הרץ", "סקריפט", "קוד", "חפש", "תחפש", "אינטרנט", "הורד", "חדשות", "מחיר",
         "עדכני", "היום")
HEAVY = R(r"architect", r"in depth", r"deep dive", r"thorough", r"strategy", r"prove", r"\bplan\b",
          "ארכיטקטורה", "לעומק", "יסודי", "אסטרטגיה", "תכנן", "תוכנית", "מורכב", "נתח")
TRIVIAL = R(r"^(hi|hey|hello|thanks|thank you|ok|cool|yes|no)\b", "^(היי|שלום|תודה|אוקיי|סבבה|כן|לא)")
VOLATILE = R(r"now", r"today", r"latest", r"current", "עכשיו", "היום", "עדכני", "כרגע")


@dataclass
class Route:
    profile: str
    tier: str
    model: str
    cacheable: bool
    prompt: str


def route(cfg: Config, text: str) -> Route:
    t = text.strip()
    tier = None
    # explicit user overrides
    for prefix, tr in (("/deep", "heavy"), ("/opus", "heavy"), ("/fast", "triage"), ("/sonnet", "default")):
        if t.lower().startswith(prefix):
            tier, t = tr, t[len(prefix):].strip()
    # an unknown slash command (/review, /some-skill...) goes straight through to Claude Code
    passthrough = t.startswith("/")
    profile = "full" if passthrough or CONNECT.search(t) or WORK.search(t) else "think"
    if tier is None:
        if TRIVIAL.search(t) and len(t) < 40:
            tier = "triage"
        elif HEAVY.search(t) or len(t) > 1500:
            tier = "heavy" if len(t) > 400 or HEAVY.search(t) and profile == "think" else "default"
        elif profile == "think" and len(t) < 160:
            tier = "triage"
        else:
            tier = "default"
    model = {"triage": cfg.models.triage, "default": cfg.models.default, "heavy": cfg.models.heavy}[tier]
    cacheable = profile == "think" and not VOLATILE.search(t)
    return Route(profile, tier, model, cacheable, t)
