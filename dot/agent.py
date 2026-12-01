"""The Dot's brain: conversation, proactive event handling, long-running tasks, approvals, memory compaction."""
from __future__ import annotations

import hashlib
import json
import time
from datetime import datetime

from .budget import Governor
from .config import Config
from .db import DB
from .llm import Claude, LLMError, QuotaExhausted, Result
from .memory import Memory, _extract_json
from .notify import Notifier
from .router import route

VOICE_STYLE = """
You are on a live voice call. Answer the way people talk: 1-3 short sentences, no markdown, no lists,
no emoji, no code blocks. Say numbers and times naturally. If a task will take a while, say so briefly
("one moment, I'm checking") and then do it."""
TRIAGE_SYS = "You are a strict triage filter. Output only JSON. Most events do NOT deserve action."
TASK_PROTOCOL = """
You are working on a long-running background task in steps. Do a meaningful chunk of work now using your tools.
Never perform irreversible or external actions (sending messages/emails, purchases, deleting data, posting, payments)
yourself - request approval instead.
End your reply with ONE line of JSON (the next step status):
{"status": "continue" | "done" | "needs_approval", "result": "<short summary for the user>",
 "approval": {"action": "<what you want to do>", "detail": "<exact content/command>"} | null}
"""


class Dot:
    def __init__(self, cfg: Config, db: DB | None = None, llm: Claude | None = None,
                 notifier: Notifier | None = None):
        self.cfg = cfg
        self.db = db or DB(cfg.db_path)
        self.llm = llm or Claude(cfg)
        self.gov = Governor(cfg, self.db)
        self.mem = Memory(cfg, self.db)
        self.notify = notifier or Notifier(cfg, self.db)
        self.activity = ""  # what Claude Code is doing right now (for the apps)

    # ------------------------------------------------------------------ core call
    def _call(self, prompt: str, *, model: str, profile: str, purpose: str, background: bool,
              system: str | None = None, resume: str | None = None, on_event=None,
              task_id: int | None = None, approval_timeout: int = 600) -> Result | None:
        d = self.gov.decide(model, background=background)
        if d.action == "defer":
            if not background:
                raise QuotaExhausted(d.reason)
            return None

        def ev(e: dict) -> None:
            if e.get("t") == "rate":
                self.gov.on_rate_limit(e.get("info"))
            elif e.get("t") == "tool":
                self.activity = e.get("text", "")
            if on_event:
                on_event(e)

        try:
            r = self.llm.run(prompt, model=d.model, profile=profile, system=system or self.cfg.persona,
                             resume=resume, on_event=ev, task_id=task_id, approval_timeout=approval_timeout)
        except QuotaExhausted:
            self.gov.on_quota_hit()
            raise
        finally:
            self.activity = ""
        self.gov.record(r, purpose)
        self.gov.on_success()
        return r

    def _session(self, key: str) -> str | None:
        """A full-harness conversation continues the same Claude Code session while it's active
        (the prior context costs about 10% thanks to prompt caching), and starts fresh after a long pause."""
        raw = self.db.kv_get(f"session:{key}")
        if not raw:
            return None
        sid, ts = raw.split("|")
        idle = float(self.cfg.harness.get("session_idle_hours", 2)) * 3600
        return sid if time.time() - float(ts) < idle else None

    def _save_session(self, key: str, sid: str | None) -> None:
        if sid:
            self.db.kv_set(f"session:{key}", f"{sid}|{time.time()}")

    def _context(self, text: str) -> str:
        mems = self.mem.recall(text)
        recent = self.mem.recent()
        parts = [f"Now: {datetime.now():%A %Y-%m-%d %H:%M}"]
        if mems:
            parts.append("What you know about the user:\n" + "\n".join(f"- {m}" for m in mems))
        if recent:
            parts.append("Recent conversation:\n" + "\n".join(f"{r}: {t}" for r, t in recent))
        return "\n\n".join(parts)

    # ------------------------------------------------------------------ chat
    def chat(self, text: str, on_event=None, voice: bool = False) -> str:
        if text.lower().startswith(("remember:", "זכור:", "תזכור:")):
            fact = text.split(":", 1)[1].strip()
            self.mem.add(fact, "preference", importance=3)
            self.mem.add_turn("user", text)
            return "Saved to memory."
        if text.lower().startswith(("task:", "משימה:")):
            tid = self.add_task(text.split(":", 1)[1].strip())
            return f"Opened background task #{tid}. I'll update you when it's done."

        rt = route(self.cfg, text)
        system = self.cfg.persona + (VOICE_STYLE if voice else "")
        model = rt.model
        if voice and rt.tier != "heavy":
            model = self.cfg.voice.get("model", model)
        resume = None
        if rt.profile == "full":
            resume = self._session("chat")
            # within a continuing session Claude Code already holds the context, so only fresh memories are sent
            prompt = rt.prompt if rt.prompt.startswith("/") else (
                f"[Dot context]\n{self._context(rt.prompt) if not resume else 'Now: ' + datetime.now().strftime('%A %Y-%m-%d %H:%M')}"
                f"\n\nuser: {rt.prompt}")
        else:
            prompt = f"{self._context(rt.prompt)}\n\nuser: {rt.prompt}"
        key = None
        if rt.cacheable and not voice:
            key = hashlib.sha256(f"{rt.model}|{rt.prompt.strip().lower()}".encode()).hexdigest()
            hit = self.db.one("SELECT value FROM cache WHERE key=? AND ts>?", (key, time.time() - 86400))
            if hit and not self.mem.recent(2):  # cache only out of conversational context
                return hit["value"]
        try:
            r = self._call(prompt, model=model, profile=rt.profile, purpose=f"{'voice' if voice else 'chat'}:{rt.tier}",
                           background=False, system=system, resume=resume, on_event=on_event)
            if rt.profile == "full":
                self._save_session("chat", r.session_id)
        except QuotaExhausted as e:
            return f"⏳ The subscription quota is used up right now ({e}). I'll pick up where I left off when it frees up."
        except LLMError as e:
            return f"Error: {e}"
        reply = r.text.strip()
        self.mem.add_turn("user", rt.prompt)
        self.mem.add_turn("assistant", reply)
        if key:
            self.db.x("INSERT OR REPLACE INTO cache(key,ts,value) VALUES(?,?,?)", (key, time.time(), reply))
        return reply

    # ------------------------------------------------------------------ proactivity
    def process_events(self, force: bool = False) -> int:
        """Urgent events are handled right away. The rest are collected into a single triage call per batch window."""
        new = self.db.all("SELECT * FROM events WHERE status='new' ORDER BY id")
        if not new:
            return 0
        last = float(self.db.kv_get("last_batch", "0"))
        # scheduled jobs: the user asked for these explicitly, so no triage is needed
        direct = [e for e in new if e["source"].startswith("schedule:")]
        urgent = [e for e in new if e["priority"] >= 2 and not e["source"].startswith("schedule:")]
        rest = [e for e in new if e["priority"] < 2 and not e["source"].startswith("schedule:")]
        handled = 0
        for e in direct:
            handled += self._run_event(e, json.loads(e["payload"]))
        take_rest = bool(rest) and (force or time.time() - last >= self.cfg.daemon.batch_window)
        batch = urgent + (rest if take_rest else [])
        if not batch:
            return handled
        if take_rest:
            self.db.kv_set("last_batch", str(time.time()))
        listing = "\n".join(
            f"[{e['id']}] ({e['source']}) {json.dumps(json.loads(e['payload']), ensure_ascii=False)[:700]}"
            for e in batch)
        mems = "\n".join(self.mem.recall(listing, k=4))
        prompt = (f"User context:\n{mems}\n\nEvents:\n{listing}\n\n"
                  'Classify each event. Return JSON: {"items":[{"id":N,"act":bool,"urgency":0-2,'
                  '"summary":"one line in the user\'s language","needs":"think|work|connect"}]}. '
                  "act=true only if the user would genuinely want to be told or have something done.")
        r = self._call(prompt, model=self.cfg.models.triage, profile="think", purpose="triage",
                       background=True, system=TRIAGE_SYS)
        if r is None:
            return handled  # deferred because of the quota; the events stay 'new'
        try:
            data = json.loads(_extract_json(r.text))
            items = data["items"] if isinstance(data, dict) else data
            verdict = {int(i["id"]): i for i in items}
        except Exception:
            # single-event fallback (the fake backend / a simple reply)
            try:
                one = json.loads(_extract_json(r.text))
                verdict = {e["id"]: one for e in batch}
            except Exception:
                verdict = {}
        digest = []
        for e in batch:
            v = verdict.get(e["id"], {"act": False})
            payload = json.loads(e["payload"])
            if not v.get("act"):
                self.db.x("UPDATE events SET status='dropped' WHERE id=?", (e["id"],))
                continue
            if payload.get("task") or payload.get("prompt"):
                handled += self._run_event(e, payload)
            else:
                digest.append((int(v.get("urgency", 1)), v.get("summary") or payload.get("what", "")))
                self.db.x("UPDATE events SET status='handled' WHERE id=?", (e["id"],))
                handled += 1
        if digest:
            pr = max(u for u, _ in digest)
            self.notify.send("🔵 Dot", "\n".join(f"• {s}" for _, s in digest), priority=pr)
        return handled

    def _run_event(self, e, payload: dict) -> int:
        prompt = payload.get("prompt") or payload.get("what", "")
        if payload.get("snippet"):
            prompt += f"\n\nWhat changed:\n{payload['snippet']}"
        if payload.get("task"):
            self.add_task(prompt)
            self.db.x("UPDATE events SET status='handled' WHERE id=?", (e["id"],))
            return 1
        rt = route(self.cfg, prompt)
        r = self._call(f"{self._context(prompt)}\n\nScheduled job / trigger:\n{prompt}", model=rt.model,
                       profile=rt.profile, purpose=f"event:{e['source']}", background=True)
        if r is None:
            return 0
        self.db.x("UPDATE events SET status='handled' WHERE id=?", (e["id"],))
        self.notify.send(f"🔵 {e['source'].split(':', 1)[-1]}", r.text.strip(), priority=e["priority"])
        self.mem.add_turn("assistant", f"[{e['source']}] {r.text.strip()[:600]}")
        return 1

    # ------------------------------------------------------------------ long-running tasks
    def add_task(self, goal: str, max_steps: int | None = None) -> int:
        now = time.time()
        return self.db.x("INSERT INTO tasks(created,updated,goal,max_steps) VALUES(?,?,?,?)",
                         (now, now, goal, max_steps or self.cfg.daemon.max_task_steps)).lastrowid

    def step_tasks(self, limit: int = 1) -> int:
        """Advance one task by one step per tick. Slow and steady keeps the quota spread out."""
        rows = self.db.all("SELECT * FROM tasks WHERE status IN ('pending','running') ORDER BY updated LIMIT ?",
                           (limit,))
        n = 0
        for t in rows:
            n += self._step(t)
        return n

    def _step(self, t) -> int:
        rt = route(self.cfg, t["goal"])
        profile = "full"
        first = t["steps"] == 0
        prompt = (f"{self._context(t['goal'])}\n\nTASK #{t['id']}: {t['goal']}\n" if first else
                  f"Continue task #{t['id']}. Notes: {t['notes'][-1500:]}\n")
        prompt += TASK_PROTOCOL
        model = t["model"] or rt.model
        try:
            r = self._call(prompt, model=model, profile=profile, purpose=f"task:{t['id']}", background=True,
                           resume=t["session_id"], task_id=t["id"], approval_timeout=1800)
        except (QuotaExhausted, LLMError) as e:
            self.db.x("UPDATE tasks SET notes=notes||?, updated=? WHERE id=?",
                      (f"\n[error] {e}", time.time(), t["id"]))
            return 0
        if r is None:
            return 0
        try:
            st = json.loads(_extract_json(r.text.strip().splitlines()[-1]))
        except Exception:
            try:
                st = json.loads(_extract_json(r.text))
            except Exception:
                st = {"status": "continue", "result": r.text[-300:]}
        steps = t["steps"] + 1
        status = st.get("status", "continue")
        if status == "continue" and steps >= t["max_steps"]:
            status = "paused"
        db_status = {"continue": "running", "done": "done", "needs_approval": "waiting_approval",
                     "paused": "paused"}.get(status, "running")
        self.db.x("UPDATE tasks SET status=?, steps=?, session_id=?, model=?, updated=?, notes=notes||?, result=? "
                  "WHERE id=?", (db_status, steps, r.session_id, model, time.time(),
                                 f"\n[step {steps}] {st.get('result', '')}", st.get("result"), t["id"]))
        if db_status == "waiting_approval":
            ap = st.get("approval") or {}
            aid = self.db.x("INSERT INTO approvals(ts,task_id,action,detail) VALUES(?,?,?,?)",
                            (time.time(), t["id"], ap.get("action", "?"), ap.get("detail", ""))).lastrowid
            self.notify.send(f"✋ Approval required #{aid} (task {t['id']})",
                             f"{ap.get('action')}\n{ap.get('detail', '')[:800]}\n\nApprove: dot approve {aid}", 2)
        elif db_status == "done":
            self.notify.send(f"✅ Task #{t['id']} done", st.get("result", ""), 1)
            self.mem.add(f"Completed task: {t['goal'][:150]} -> {str(st.get('result', ''))[:200]}", "episode")
        elif db_status == "paused":
            self.notify.send(f"⏸ Task #{t['id']} paused after {steps} steps",
                             "To continue: dot task resume " + str(t["id"]), 1)
        return 1

    def resolve_approval(self, aid: int, approve: bool, note: str = "") -> str:
        a = self.db.one("SELECT * FROM approvals WHERE id=?", (aid,))
        if not a or a["status"] != "pending":
            return "No such pending approval."
        self.db.x("UPDATE approvals SET status=? WHERE id=?", ("approved" if approve else "rejected", aid))
        word = "granted" if approve else "rejected"
        t = self.db.one("SELECT status FROM tasks WHERE id=?", (a["task_id"],)) if a["task_id"] else None
        if not t or t["status"] != "waiting_approval":
            # live approval: Claude Code is waiting on it right now (permission_mcp) and continues on its own
            return f"Approval #{aid} {word}."
        verdict = ("APPROVED by user - you may now perform exactly this action: " if approve
                   else "REJECTED by user - do not do this; find another way or finish: ")
        self.db.x("UPDATE tasks SET status='running', updated=?, notes=notes||? WHERE id=?",
                  (time.time(), f"\n[approval #{aid}] {verdict}{a['action']} {note}", a["task_id"]))
        return f"Approval #{aid} {'granted' if approve else 'rejected'}; task {a['task_id']} continues."

    # ------------------------------------------------------------------ memory maintenance
    def compact_memory(self) -> int:
        if not self.mem.needs_compaction():
            return 0
        old = self.mem.take_old_turns()
        if not old:
            return 0
        convo = "\n".join(f"{r}: {t[:500]}" for _, r, t in old)[-12000:]
        r = self._call(f"Conversation:\n{convo}\n\nExtract durable facts about the user (preferences, people, "
                       "projects, commitments, deadlines). Return a JSON array of short strings. [] if none.",
                       model=self.cfg.models.triage, profile="think", purpose="compact", background=True,
                       system="Output only a JSON array.")
        if r is None:
            return 0
        return self.mem.apply_compaction(old[-1][0], r.text)

    # ------------------------------------------------------------------ daemon tick
    def tick(self) -> dict:
        from .triggers import Triggers
        stats = {"events": Triggers(self.db, self.cfg.triggers).poll()}
        try:
            stats["handled"] = self.process_events()
            stats["task_steps"] = self.step_tasks()
            stats["compacted"] = self.compact_memory()
        except QuotaExhausted:
            stats["quota"] = "blocked"
        return stats
