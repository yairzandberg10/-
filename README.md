# Dot: an always-on personal agent on a Claude subscription, without an API key

The same capabilities as ChatGPT Dots (an always-on agent that keeps working in the background, acts before you ask,
remembers, has its own "computer", connects to apps and asks for approval before sensitive actions),
built on the Claude Code CLI and **your Claude subscription login** (Pro/Max) instead of a paid API key.

## Feature comparison

| ChatGPT Dots | Dot |
|---|---|
| Always-on, keeps working in the background | `dot daemon`: a cheap loop of code that runs with no model at all |
| Proactive, acts before you ask | Triggers: schedule / file / web page / shell command → triage → notification or action |
| Its own cloud computer | `~/.dot/workspace`: Claude Code with files, terminal and web, under a permission list |
| Connected to apps (4,000+) | MCP connectors (Gmail, Calendar, Drive, Slack...) through `mcp_config` |
| Message it or call it | CLI + Telegram bot (phone) |
| Long-running tasks | Step-by-step tasks with a resumable `session_id`, a step cap and pausing |
| Safety controls | Approval queue (`/approve N`) for any irreversible action + a list of blocked commands |
| Memory | Local SQLite + FTS5, with automatic compaction of conversations into facts |
| Notifications | ntfy (push to your phone), Telegram, desktop, log |

## Architecture: why this doesn't burn through the quota

```
 ┌──────────── Layer 0: zero-cost (Python, no model) ────────────┐
 │  Triggers: schedule│file│url│command  →  fingerprint (hash)   │
 │  include/exclude filters  →  only a real change becomes event  │
 │  Router (regex) → profile + model    Cache → repeat Q = free   │
 └───────────────────────────────┬────────────────────────────────┘
                                 ▼
 ┌──────────── Quota governor (budget.py) ───────────────────────┐
 │  rolling 5-hour window + weekly · background ≤ 60%             │
 │  pressure → opus↓sonnet↓haiku · on 429: block+backoff+learn    │
 └───────────────────────────────┬────────────────────────────────┘
                                 ▼
 ┌──────────── Layer 1: Haiku (cheap) ───────────────────────────┐
 │  Batch triage: N events → 1 call, every 10 minutes             │
 │  Memory compaction · short replies                             │
 └───────────────────────────────┬────────────────────────────────┘
                                 ▼ only what is worth it
 ┌──────────── Layer 2: Sonnet / Opus (expensive) ───────────────┐
 │  think: no tools (~1.4K tokens)                                │
 │  work:  files/terminal/web     connect: + MCP                  │
 │  long tasks: one step per tick                                 │
 └────────────────────────────────────────────────────────────────┘
```

### The savings principles (measured)

1. **Minimal context: about 33 times less.** A plain `claude -p "hi"` loads about **47,000 tokens** (built-in system prompt,
   tool definitions, CLAUDE.md, MCP). In `think` mode Dot runs
   `--system-prompt … --tools "" --strict-mcp-config --setting-sources "" --no-session-persistence`
   and the same request uses about **1,400 tokens**. Tools and MCP load only when the router decides they are needed.
2. **"Always-on" costs nothing.** The daemon polls the triggers every 30 seconds with plain code. The model wakes only when
   something actually changed, and passed the regex filters.
3. **Batching.** Non-urgent events are collected and sorted in **one** Haiku call every 10 minutes,
   not one call per event. Only urgent events (priority 2) are handled immediately.
4. **Model ladder.** Haiku by default for short questions and triage, Sonnet for normal work, Opus only for `/deep`
   or a complex planning request. When the window fills up, everything automatically drops a rung.
5. **The user comes first.** Background work stops at 60% of the window, so there is always quota left for you.
6. **No retry storm.** On a usage-limit error the daemon stops, backs off exponentially, and **learns the real ceiling**
   of your plan (auto-calibration).
7. **Small memory.** Instead of resending the whole history: 8 recent turns + the 6 most relevant memories (FTS5, capped
   at 1,800 characters). Old conversations are compacted into facts by Haiku.
8. **Cache.** A question that doesn't depend on time or conversation is answered from the cache for free (24 hours).
9. **Slow tasks.** One step per tick, at most 8 steps before pausing, and `--max-budget-usd` caps each call.

## Installation

Requirements: Python 3.11+ and Claude Code installed and logged in with your subscription (`claude` → `/login`).
No `ANTHROPIC_API_KEY` is needed. If one is set in the environment, unset it, otherwise Claude Code bills the API.

```bash
git clone <repo> && cd <repo>
python3 -m dot init          # creates ~/.dot/dot.toml with examples
python3 -m dot chat          # conversation
python3 -m dot daemon        # always-on mode (keep it running with systemd/tmux/launchd)
```

Useful commands:
```
dot ask "..."            one question         dot task "..."     background task
dot usage                quota usage           dot tasks          task status
dot approve N / reject N approvals            dot memory [q]     memory
/fast /sonnet /deep ...  force a model         remember: ...  /  task: ...
```

Telegram: create a bot with @BotFather, put the `token` in `[telegram]`, send it a message and it replies with
your `chat_id`. Put that in the config too, and from then on only you can talk to it.

Connectors: create an MCP file (`~/.dot/mcp.json`) in the standard Claude Code format and point to it with `mcp_config`.
It loads only for requests the router recognises as mail, calendar or similar.

## Settings worth knowing

- `budget.window_budget`: how much of the window the Dot may use. Start low; the governor learns the real ceiling.
- `budget.background_share`: the share of the window available to background work (default 0.6).
- `daemon.batch_window`: how often non-urgent events are batched (default 600s).
- `daemon.quiet_hours`: hours with no non-urgent notifications.

## Important limitations

- **Personal use only.** Using a subscription through Claude Code is meant for you yourself. Don't expose the Dot as a
  service to other users. For that, the API is the right path.
- The computer has to be on for the daemon to run (a home server, a cheap VPS, or a Raspberry Pi all work).
- The "cost" in `dot usage` is a list-price equivalent reported by Claude Code. It is a proxy for quota usage, not a charge.

## Tests

```bash
python3 -m unittest discover tests     # runs with a fake backend, without using quota
```
