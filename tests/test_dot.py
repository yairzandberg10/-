import json
import os
import tempfile
import time
import unittest
from pathlib import Path

os.environ["DOT_FAKE_LLM"] = "1"

from dot.agent import Dot  # noqa: E402
from dot.config import Config  # noqa: E402
from dot.llm import Claude, QuotaExhausted  # noqa: E402
from dot.router import route  # noqa: E402
from dot.triggers import Triggers  # noqa: E402


def make(**over):
    d = Path(tempfile.mkdtemp())
    cfg = Config(home=d, workdir=d / "ws")
    cfg.workdir.mkdir()
    for k, v in over.items():
        setattr(cfg, k, v)
    return Dot(cfg)


class RouterTest(unittest.TestCase):
    def test_routes(self):
        cfg = Config()
        self.assertEqual(route(cfg, "היי").tier, "triage")
        self.assertEqual(route(cfg, "תבדוק לי את המייל").profile, "connect")
        self.assertEqual(route(cfg, "חפש באינטרנט מחיר של אייפון").profile, "work")
        self.assertEqual(route(cfg, "תכנן לי ארכיטקטורה למערכת הזמנות").tier, "heavy")
        r = route(cfg, "/fast explain recursion in depth")
        self.assertEqual((r.tier, r.prompt), ("triage", "explain recursion in depth"))
        self.assertFalse(route(cfg, "what's the news today").cacheable)


class CmdTest(unittest.TestCase):
    def test_think_profile_is_minimal(self):
        c = Claude(Config()).build_cmd("hi", model="haiku", profile="think", system="s")
        for flag in ("--system-prompt-file", "--strict-mcp-config", "--no-session-persistence", "--tools"):
            self.assertIn(flag, c)
        self.assertEqual(c[c.index("--tools") + 1], "")
        self.assertNotIn("--mcp-config", c)

    def test_connect_loads_mcp_only_there(self):
        cfg = Config(); cfg.mcp_config = "/x/mcp.json"
        cl = Claude(cfg)
        self.assertIn("--mcp-config", cl.build_cmd("x", model="sonnet", profile="connect", system=""))
        self.assertNotIn("--mcp-config", cl.build_cmd("x", model="sonnet", profile="work", system=""))


class ChatTest(unittest.TestCase):
    def test_chat_records_and_caches(self):
        dot = make()
        self.assertIn("ok", dot.chat("What is a monad?"))
        self.assertEqual(dot.db.one("SELECT COUNT(*) c FROM ledger")["c"], 1)

    def test_remember(self):
        dot = make()
        dot.chat("זכור: אני מעדיף תשובות קצרות")
        self.assertIn("אני מעדיף תשובות קצרות", dot.mem.recall("תשובות"))

    def test_cache_hit_costs_nothing(self):
        dot = make()
        dot.db.x("DELETE FROM turns")
        a = dot.chat("define entropy")
        dot.db.x("DELETE FROM turns")
        b = dot.chat("define entropy")
        self.assertEqual(a, b)
        self.assertEqual(dot.db.one("SELECT COUNT(*) c FROM ledger")["c"], 1)


class GovernorTest(unittest.TestCase):
    def test_background_deferred_under_pressure(self):
        dot = make()
        dot.cfg.budget.window_budget = 0.01
        dot.db.x("INSERT INTO ledger(ts,model,purpose,cost_usd) VALUES(?,?,?,?)", (time.time(), "x", "x", 0.009))
        self.assertEqual(dot.gov.decide("sonnet", background=True).action, "defer")
        d = dot.gov.decide("opus", background=False)
        self.assertEqual((d.action, d.model), ("run", "sonnet"))

    def test_quota_hit_blocks_and_learns(self):
        dot = make()
        dot.db.x("INSERT INTO ledger(ts,model,purpose,cost_usd) VALUES(?,?,?,?)", (time.time(), "x", "x", 1.0))
        dot.gov.on_quota_hit()
        self.assertAlmostEqual(dot.gov.window_budget(), 0.9)
        self.assertEqual(dot.gov.decide("haiku", background=True).action, "defer")
        self.assertIn("quota", dot.chat("hello there friend"))

    def test_llm_quota_error_propagates(self):
        dot = make()

        def boom(*a, **k):
            raise QuotaExhausted("usage limit")
        dot.llm.run = boom
        self.assertIn("⏳", dot.chat("anything"))
        self.assertGreater(dot.gov.blocked_until(), time.time())


class ProactiveTest(unittest.TestCase):
    def test_file_trigger_baseline_then_change(self):
        dot = make()
        f = dot.cfg.home / "watched.txt"; f.write_text("a")
        tr = Triggers(dot.db, [{"name": "w", "type": "file", "path": str(f), "every_minutes": 0}])
        self.assertEqual(tr.poll(), 0)          # baseline only
        self.assertEqual(tr.poll(), 0)          # no change -> nothing, no model
        f.write_text("bbb")
        self.assertEqual(tr.poll(), 1)

    def test_exclude_filter_drops_noise_without_llm(self):
        dot = make()
        tr = Triggers(dot.db, [{"name": "c", "type": "command", "cmd": "date +%N", "every_minutes": 0,
                                "exclude": r"\d"}])
        tr.poll(); tr.poll()
        self.assertEqual(dot.db.one("SELECT COUNT(*) c FROM events")["c"], 0)

    def test_batched_triage_single_call(self):
        dot = make()
        tr = Triggers(dot.db, [])
        for i in range(5):
            tr.emit("file:x", {"what": f"meeting change {i}"}, 1)
        self.assertEqual(dot.process_events(force=True), 5)
        triage_calls = dot.db.one("SELECT COUNT(*) c FROM ledger WHERE purpose='triage'")["c"]
        self.assertEqual(triage_calls, 1)       # 5 events -> one call
        self.assertTrue(dot.notify.outbox)

    def test_nonurgent_waits_for_batch_window(self):
        dot = make()
        dot.db.kv_set("last_batch", str(time.time()))
        Triggers(dot.db, []).emit("file:x", {"what": "meeting"}, 1)
        self.assertEqual(dot.process_events(), 0)
        self.assertEqual(dot.db.one("SELECT COUNT(*) c FROM ledger")["c"], 0)

    def test_schedule_trigger(self):
        dot = make()
        tr = Triggers(dot.db, [{"name": "brief", "type": "schedule", "at": "00:00", "prompt": "morning brief"}])
        self.assertEqual(tr.poll(), 1)
        self.assertEqual(tr.poll(), 0)          # once a day
        dot.process_events()
        self.assertTrue(any("brief" in m for m in dot.notify.outbox))


class TaskTest(unittest.TestCase):
    def test_task_completes(self):
        dot = make()
        tid = dot.add_task("research best laptops")
        dot.step_tasks()
        self.assertEqual(dot.db.one("SELECT status FROM tasks WHERE id=?", (tid,))["status"], "done")

    def test_approval_flow(self):
        dot = make()
        dot.llm.run = lambda *a, **k: __import__("dot.llm", fromlist=["Result"]).Result(
            'work...\n{"status":"needs_approval","result":"draft ready",'
            '"approval":{"action":"send email","detail":"to bob"}}', "sonnet", "s1", 0.001, 1, 1, 0, 0, {})
        tid = dot.add_task("email bob")
        dot.step_tasks()
        self.assertEqual(dot.db.one("SELECT status FROM tasks WHERE id=?", (tid,))["status"], "waiting_approval")
        aid = dot.db.one("SELECT id FROM approvals")["id"]
        dot.resolve_approval(aid, True)
        t = dot.db.one("SELECT status, notes FROM tasks WHERE id=?", (tid,))
        self.assertEqual(t["status"], "running")
        self.assertIn("APPROVED", t["notes"])


class MemoryTest(unittest.TestCase):
    def test_compaction(self):
        dot = make()
        dot.cfg.memory.compact_after = 4
        for i in range(12):
            dot.mem.add_turn("user", f"msg {i}")
        self.assertEqual(dot.compact_memory(), 1)
        self.assertEqual(dot.db.one("SELECT COUNT(*) c FROM turns")["c"], dot.cfg.memory.recent_turns)

    def test_recall_budget(self):
        dot = make()
        for i in range(50):
            dot.mem.add(f"python fact number {i} " + "x" * 100)
        out = dot.mem.recall("python")
        self.assertLessEqual(sum(map(len, out)), dot.cfg.memory.recall_chars)


if __name__ == "__main__":
    unittest.main()


class ServerTest(unittest.TestCase):
    def test_pair_and_auth(self):
        import urllib.request
        import urllib.error
        from dot.server import State, make_handler
        from http.server import ThreadingHTTPServer
        import threading
        dot = make()
        st = State(dot)
        srv = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(st))
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        base = f"http://127.0.0.1:{srv.server_address[1]}/api/"

        def post(path, body, token=None):
            req = urllib.request.Request(base + path, data=json.dumps(body).encode(), method="POST",
                                         headers={"Authorization": f"Bearer {token}"} if token else {})
            return json.loads(urllib.request.urlopen(req, timeout=5).read())

        pin = post("pair/new", {})["pin"]
        self.assertEqual(len(pin), 6)
        with self.assertRaises(urllib.error.HTTPError):
            post("pair", {"pin": "000000" if pin != "000000" else "111111"})
        tok = post("pair", {"pin": pin})["token"]
        self.assertEqual(tok, st.token())
        with self.assertRaises(urllib.error.HTTPError):   # PIN is single-use
            post("pair", {"pin": pin})
        self.assertIn("ok", post("chat", {"text": "hello"})["reply"])
        s = json.loads(urllib.request.urlopen(base + "state", timeout=5).read())
        self.assertIn(s["mood"], ("idle", "thinking"))
        srv.shutdown()
