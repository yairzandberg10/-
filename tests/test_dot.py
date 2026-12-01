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
        self.assertEqual(route(cfg, "תבדוק לי את המייל").profile, "full")
        self.assertEqual(route(cfg, "חפש באינטרנט מחיר של אייפון").profile, "full")
        self.assertEqual(route(cfg, "/review the repo").profile, "full")
        self.assertEqual(route(cfg, "תכנן לי ארכיטקטורה למערכת הזמנות").tier, "heavy")
        r = route(cfg, "/fast explain recursion in depth")
        self.assertEqual((r.tier, r.prompt), ("triage", "explain recursion in depth"))
        self.assertFalse(route(cfg, "what's the news today").cacheable)


class CmdTest(unittest.TestCase):
    def test_think_profile_is_minimal(self):
        c = Claude(Config()).build_cmd(model="haiku", profile="think", system_file="s")
        for flag in ("--system-prompt-file", "--strict-mcp-config", "--no-session-persistence", "--tools"):
            self.assertIn(flag, c)
        self.assertEqual(c[c.index("--tools") + 1], "")
        self.assertNotIn("--mcp-config", c)

    def test_full_profile_is_whole_harness(self):
        cfg = Config(); cfg.mcp_config = "/x/mcp.json"
        cl = Claude(cfg)
        full = cl.build_cmd(model="sonnet", profile="full", system_file="s", perm_mcp_file="/p.json", resume="abc")
        self.assertNotIn("--tools", full)              # all built-in tools
        self.assertNotIn("--setting-sources", full)    # user skills, plugins, hooks, CLAUDE.md
        self.assertNotIn("--strict-mcp-config", full)  # user's MCP servers too
        self.assertEqual(full[full.index("--permission-prompt-tool") + 1], "mcp__dot__approve")
        self.assertIn("/x/mcp.json", full)
        self.assertEqual(full[full.index("--resume") + 1], "abc")
        think = cl.build_cmd(model="haiku", profile="think", system_file="s")
        self.assertNotIn("--mcp-config", think)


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


class HarnessTest(unittest.TestCase):
    def test_permission_mcp_roundtrip(self):
        import subprocess, sys, threading
        dot = make()
        env = dict(os.environ, DOT_HOME=str(dot.cfg.home), DOT_DB=str(dot.cfg.db_path),
                   DOT_APPROVAL_TIMEOUT="20", PYTHONPATH=os.getcwd())
        p = subprocess.Popen([sys.executable, "-m", "dot.permission_mcp"], stdin=subprocess.PIPE,
                             stdout=subprocess.PIPE, text=True, env=env)
        send = lambda m: (p.stdin.write(json.dumps(m) + "\n"), p.stdin.flush())  # noqa: E731
        send({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-06-18"}})
        self.assertEqual(json.loads(p.stdout.readline())["result"]["serverInfo"]["name"], "dot")
        send({"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "approve", "arguments": {
            "tool_name": "Bash", "input": {"command": "rm notes.md"}}}})

        def approve_soon():
            for _ in range(50):
                r = dot.db.one("SELECT id FROM approvals WHERE status='pending'")
                if r:
                    dot.resolve_approval(r["id"], False); return
                time.sleep(0.1)
        threading.Thread(target=approve_soon).start()
        out = json.loads(p.stdout.readline())
        decision = json.loads(out["result"]["content"][0]["text"])
        self.assertEqual(decision["behavior"], "deny")
        p.kill()

    def test_real_rate_limit_drives_pressure(self):
        dot = make()
        dot.gov.on_rate_limit({"status": "allowed", "unifiedWindows": {
            "five_hour": {"utilization": 0.72, "resetsAt": time.time() + 3600},
            "seven_day": {"utilization": 0.3, "resetsAt": time.time() + 86400}}})
        self.assertAlmostEqual(dot.gov.pressure(), 0.72)
        self.assertEqual(dot.gov.decide("sonnet", background=True).action, "defer")
        dot.gov.on_rate_limit({"status": "rejected", "resetsAt": time.time() + 600})
        self.assertGreater(dot.gov.blocked_until(), time.time())

    def test_streaming_chat_events(self):
        dot = make()
        got = []
        reply = dot.chat("what is a closure in programming languages", on_event=got.append)
        self.assertTrue(any(e["t"] == "delta" for e in got))
        self.assertIn("ok", reply)


class VoiceTest(unittest.TestCase):
    def test_sentence_splitter_streams(self):
        from dot.voice import Sentences
        sp = Sentences()
        out = []
        for chunk in ["היי, אני ", "מצוין. מה ", "שלומך היום? יש ", "לי **רעיון** קטן"]:
            out += sp.feed(chunk)
        out += sp.flush()
        self.assertEqual(out, ["היי, אני מצוין.", "מה שלומך היום?", "יש לי רעיון קטן"])

    def test_voice_turn_streams_sentences(self):
        import urllib.request
        import threading
        from http.server import ThreadingHTTPServer
        from dot.server import State, make_handler
        dot = make()
        st = State(dot)
        st.tts.available = lambda: False      # the phone will speak with its own voice
        srv = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(st))
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        req = urllib.request.Request(f"http://127.0.0.1:{srv.server_address[1]}/api/voice",
                                     data=json.dumps({"text": "tell me something about the weather"}).encode(),
                                     headers={"Content-Type": "application/json"}, method="POST")
        events = [json.loads(l) for l in urllib.request.urlopen(req, timeout=10).read().decode().splitlines() if l]
        says = [e["text"] for e in events if e["t"] == "say"]
        self.assertGreaterEqual(len(says), 2)            # split into sentences
        self.assertEqual(events[-1]["t"], "done")
        srv.shutdown()
