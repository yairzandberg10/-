"""dot init: creates ~/.dot/dot.toml with examples."""
from __future__ import annotations

from .config import HOME

EXAMPLE = '''# Dot configuration. Budget unit = list-price USD equivalent as reported by claude -p (a proxy for quota usage)
persona = "You are Dot, a proactive personal assistant. Be concise. Reply in the user's language (Hebrew if they write Hebrew)."
# mcp_config = "~/.dot/mcp.json"   # connectors (Gmail/Calendar/...) - loaded only when needed

[budget]
window_hours = 5
window_budget = 3.0      # Pro: start at about 1.5-3; Max: about 10-30. It auto-calibrates when the limit is hit
weekly_budget = 40.0
background_share = 0.6   # background work uses at most 60% of the window
per_call_cap = 0.5

[models]
triage = "haiku"
default = "sonnet"
heavy = "opus"

[daemon]
tick_seconds = 30
batch_window = 600
quiet_hours = [23, 7]

[notify]
# ntfy_topic = "my-secret-dot-topic-123"   # phone push through the free ntfy app
desktop = true

[telegram]
# token = "123:ABC"     # from @BotFather
# chat_id = ""          # send the bot a message and it will reply with your chat_id

# ---------- Triggers: run without the model, wake it only on a real change ----------
[[triggers]]
name = "morning-brief"
type = "schedule"
at = "07:45"
prompt = "Write me a short morning briefing: what's open in my tasks, what's important today, and one suggestion."

[[triggers]]
name = "inbox-folder"
type = "file"
path = "~/Downloads"
every_minutes = 10
priority = 0
describe = "New files in Downloads"

# [[triggers]]
# name = "price-watch"
# type = "url"
# url = "https://example.com/product"
# select = 'class="price">([^<]+)<'
# every_minutes = 60
# priority = 2
# describe = "The product price changed"

# [[triggers]]
# name = "mail"
# type = "command"
# cmd = "python3 ~/.dot/scripts/imap_unseen.py"   # prints unread message subjects
# every_minutes = 5
# exclude = "newsletter|unsubscribe|promo"
'''


def init() -> str:
    HOME.mkdir(parents=True, exist_ok=True)
    p = HOME / "dot.toml"
    if p.exists():
        return f"Already exists: {p}"
    p.write_text(EXAMPLE, encoding="utf-8")
    return f"Created {p}. Edit it, then run: python -m dot daemon"
