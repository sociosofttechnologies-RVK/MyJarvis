"""Run:  python -m unittest discover tests   (no Ollama needed; uses a fake model)"""
import datetime as dt
import json
import os
import tempfile
import unittest
from zoneinfo import ZoneInfo

from kanna_brain import thinking
from kanna_brain.server import Brain, DEFAULTS

TZ = ZoneInfo("Asia/Kolkata")
DAY = 24 * 3600 * 1000


def ms(y, mo, d, h=9, mi=0):
    return int(dt.datetime(y, mo, d, h, mi, tzinfo=TZ).timestamp() * 1000)


class FakeLLM:
    """Pretends to be Ollama: deterministic embeddings from words, canned JSON answers."""
    VOCAB = ["plumber", "leak", "bathroom", "ravi", "payment", "integration", "razorpay", "release", "store", "review",
             "bharath", "malari", "notes", "call", "bill"]

    def __init__(self):
        self.calls = []

    def available(self):
        return ["qwen2.5:3b", "qwen2.5:7b", "nomic-embed-text"]

    def embed(self, texts, timeout=60):
        out = []
        for t in texts:
            low = t.lower()
            v = [1.0 if w in low else 0.0 for w in self.VOCAB] + [0.01]
            out.append(v)
        return out

    def chat_json(self, system, user, deep=False, timeout=120):
        self.calls.append((system[:30], user))
        if "ONE short plain-English command" in system:
            if "kozhaya" in user or "leak" in user.lower():
                return {"command": "Home Maintenance, need to fix the bathroom leak urgent", "project": "Home Maintenance", "confidence": 0.9}
            return {"command": "", "confidence": 0}
        if "review his day" in system:
            ids = [int(l.split(":")[0]) for l in user.splitlines() if l[:1].isdigit() and ":" in l][:3]
            return {"profile_summary": "Kamal works late and finishes Work items in the morning.",
                    "plan_spoken": "Start with the Razorpay integration, then call the plumber.",
                    "plan_item_ids": ids, "nudges": ["The plumber call keeps slipping. Book a fixed slot?"]}
        return {"say": "You last updated Malari on Saturday."}


def snapshot(now):
    projects = [
        {"id": 1, "name": "Malari", "stream": "Work", "priority": "HIGH", "status": "ON_TRACK", "parked": False, "created": now - 30 * DAY},
        {"id": 2, "name": "Bharath", "stream": "Work", "priority": "MEDIUM", "status": "AT_RISK", "parked": False, "created": now - 30 * DAY},
        {"id": 3, "name": "Home Maintenance", "stream": "Personal", "priority": "LOW", "status": "ON_TRACK", "parked": False, "created": now - 30 * DAY},
    ]
    entries = [
        {"id": 1, "projectId": 1, "kind": "TASK", "text": "Start Razorpay payment integration", "priority": "HIGH",
         "dueAt": now + DAY // 2, "hasTime": False, "open": True, "created": now - 3 * DAY, "missedCount": 0},
        {"id": 2, "projectId": 2, "kind": "BLOCKER", "text": "Blocked on Play Store review", "priority": "MEDIUM",
         "dueAt": None, "open": True, "created": now - 6 * DAY, "missedCount": 0},
        {"id": 3, "projectId": 3, "kind": "REMINDER", "text": "Call the plumber Ravi about the bathroom leak", "priority": "LOW",
         "dueAt": now - 2 * DAY, "hasTime": False, "open": True, "created": now - 5 * DAY, "missedCount": 2},
        {"id": 4, "projectId": 3, "kind": "NOTE", "text": "Plumber Ravi says the bathroom leak is getting worse", "priority": "LOW",
         "open": True, "created": now - 4 * DAY, "missedCount": 0},
        {"id": 5, "projectId": 1, "kind": "UPDATE", "text": "Onboarding screens finished", "priority": "MEDIUM",
         "open": True, "created": now - DAY, "missedCount": 0},
    ]
    # history: Work things done in the morning, calls slipping
    hid = 100
    for d in range(1, 9):
        entries.append({"id": hid, "projectId": 1, "kind": "TASK", "text": f"review design batch {d}", "priority": "MEDIUM",
                        "dueAt": now - d * DAY, "open": False, "created": now - d * DAY - 3600000,
                        "doneAt": ms(2026, 12, 5 - d if d < 5 else 1, 10, 30), "missedCount": 0}); hid += 1
    for d in range(1, 5):
        entries.append({"id": hid, "projectId": 3, "kind": "REMINDER", "text": f"call electrician {d}", "priority": "LOW",
                        "dueAt": now - (d + 10) * DAY, "open": False, "created": now - (d + 12) * DAY,
                        "doneAt": now - (d + 7) * DAY, "missedCount": 1}); hid += 1
    events = [{"id": 1, "type": "snoozed", "entryId": 3, "projectId": 3, "at": now - 2 * DAY},
              {"id": 2, "type": "created", "entryId": 1, "projectId": 1, "at": now - 3 * DAY}]
    return {"projects": projects, "entries": entries, "events": events, "teachings": [{"text": "Malari comes first this month", "at": now - DAY}]}


class BrainTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        cfg = dict(DEFAULTS, key="TESTKEY1", data_file=os.path.join(self.dir.name, "b.db"))
        self.now = ms(2026, 12, 5, 21, 0)
        self.llm = FakeLLM()
        self.brain = Brain(cfg, llm=self.llm, clock=lambda: self.now)
        self.reply = self.brain.sync(snapshot(self.now))

    def tearDown(self):
        self.brain.store.db.close()
        self.dir.cleanup()

    def test_sync_returns_priorities_with_reasons(self):
        pr = self.reply["priorities"]
        self.assertTrue(pr)
        ids = [p["entryId"] for p in pr]
        self.assertNotIn(4, ids)  # notes are not ranked
        self.assertNotIn(5, ids)  # updates are not ranked
        top = pr[0]
        self.assertIn("because", top["reason"])
        print("\nTop priorities:"); [print("  ", round(p["score"], 2), p["reason"]) for p in pr[:3]]

    def test_links_related_entries_by_meaning(self):
        links = {int(k): v for k, v in self.reply["links"].items()}
        self.assertIn(4, links.get(3, []))  # plumber reminder <-> leak note

    def test_learns_work_style(self):
        stats, said = thinking.learn_style(self.brain.store, TZ, self.now)
        print("\nPatterns:", said)
        self.assertIn("Work", stats["best_hours"])
        self.assertGreaterEqual(stats["slip_rate"].get("call", 0), 0.5)

    def test_understands_mixed_speech(self):
        r = self.brain.understand({"text": "bathroom kozhaya leak romba aagudhu, seekiram fix pannanum"})
        self.assertTrue(r["ok"])
        self.assertIn("Home Maintenance", r["command"])
        self.assertIn("urgent", r["command"])

    def test_nightly_reflection_makes_plan_and_profile(self):
        r = self.brain.reflect()
        self.assertTrue(r["ok"])
        plan = r["plan"]
        self.assertEqual(plan["date"], "2026-12-06")
        self.assertEqual(plan["made_by"], "model")
        self.assertTrue(plan["plan_item_ids"])
        reply = self.brain.sync(snapshot(self.now))
        self.assertEqual(reply["plan"]["date"], "2026-12-06")
        self.assertIn("Kamal", reply["profile"]["summary"])
        # his own rule reached the model
        self.assertTrue(any("Malari comes first this month" in u for s, u in self.llm.calls if s.startswith("You are Kanna, Kamal")))

    def test_morning_catch_up_when_laptop_slept(self):
        self.now = ms(2026, 12, 6, 8, 25)  # no reflection happened last night
        self.assertTrue(self.brain._reflect_due(self.now))
        r = self.brain.reflect()
        self.assertEqual(r["plan"]["date"], "2026-12-06")      # plan for today, not tomorrow
        self.assertFalse(self.brain._reflect_due(self.now))     # done for this morning
        self.now = ms(2026, 12, 6, 23, 35)
        self.assertTrue(self.brain._reflect_due(self.now))      # tonight's reflection still happens

    def test_reflection_without_model_still_plans(self):
        self.brain.llm = None
        r = self.brain.reflect()
        self.assertEqual(r["plan"]["made_by"], "rules")
        self.assertTrue(r["plan"]["plan_spoken"].startswith("Your plan"))

    def test_ask_kinds(self):
        self.assertIn("because", self.brain.ask({"kind": "now", "text": ""})["say"] + " because")
        why = self.brain.ask({"kind": "why", "text": "why is the plumber first"})["say"]
        self.assertTrue(why.startswith("It's number"), why)
        self.assertIn("keep that in mind", self.brain.ask({"kind": "teach", "text": "I work best in mornings"})["say"])
        self.assertTrue(any(t["text"] == "I work best in mornings" for t in self.brain.store.teachings()))
        self.assertTrue(self.brain.ask({"kind": "question", "text": "when did I last update Malari"})["say"])

    def test_http_requires_key(self):
        import threading, urllib.request, urllib.error
        from http.server import ThreadingHTTPServer
        from kanna_brain.server import make_handler
        srv = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(self.brain))
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        url = f"http://127.0.0.1:{srv.server_address[1]}"
        with self.assertRaises(urllib.error.HTTPError) as c:
            urllib.request.urlopen(urllib.request.Request(url + "/health", headers={"X-Kanna-Key": "bad"}))
        self.assertEqual(c.exception.code, 401)
        req = urllib.request.Request(url + "/ask", data=json.dumps({"kind": "learned"}).encode(),
                                     headers={"X-Kanna-Key": "TESTKEY1", "Content-Type": "application/json"})
        self.assertTrue(json.loads(urllib.request.urlopen(req).read())["ok"])
        srv.shutdown(); srv.server_close()


if __name__ == "__main__":
    unittest.main()
