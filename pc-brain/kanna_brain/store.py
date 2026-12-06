"""Brain-side copy of Kanna's data. The phone is the master; each sync replaces projects and entries."""
import json
import math
import sqlite3
import threading
import time


class Store:
    def __init__(self, path):
        self.db = sqlite3.connect(path, check_same_thread=False)
        self.db.row_factory = sqlite3.Row
        self.lock = threading.RLock()
        with self.lock:
            self.db.executescript("""
            CREATE TABLE IF NOT EXISTS projects(id INTEGER PRIMARY KEY, name TEXT, stream TEXT, priority TEXT,
                status TEXT, parked INTEGER, created INTEGER);
            CREATE TABLE IF NOT EXISTS entries(id INTEGER PRIMARY KEY, project_id INTEGER, kind TEXT, text TEXT,
                priority TEXT, due_at INTEGER, has_time INTEGER, open INTEGER, created INTEGER, done_at INTEGER,
                missed_count INTEGER);
            CREATE TABLE IF NOT EXISTS events(id INTEGER PRIMARY KEY, type TEXT, entry_id INTEGER, project_id INTEGER,
                at INTEGER, info TEXT);
            CREATE TABLE IF NOT EXISTS embeddings(entry_id INTEGER PRIMARY KEY, text TEXT, vec TEXT);
            CREATE TABLE IF NOT EXISTS teachings(id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT, at INTEGER);
            CREATE TABLE IF NOT EXISTS kv(key TEXT PRIMARY KEY, value TEXT);
            """)
            self.db.commit()

    # ---------- sync ----------

    def replace_snapshot(self, projects, entries, events, teachings):
        with self.lock:
            c = self.db
            c.execute("DELETE FROM projects")
            c.executemany("INSERT INTO projects VALUES(?,?,?,?,?,?,?)", [
                (p["id"], p["name"], p.get("stream", "General"), p.get("priority", "MEDIUM"),
                 p.get("status", "ON_TRACK"), 1 if p.get("parked") else 0, p.get("created", 0)) for p in projects])
            c.execute("DELETE FROM entries")
            c.executemany("INSERT INTO entries VALUES(?,?,?,?,?,?,?,?,?,?,?)", [
                (e["id"], e.get("projectId"), e["kind"], e["text"], e.get("priority", "MEDIUM"), e.get("dueAt"),
                 1 if e.get("hasTime") else 0, 1 if e.get("open", True) else 0, e.get("created", 0),
                 e.get("doneAt"), e.get("missedCount", 0)) for e in entries])
            c.executemany("INSERT OR REPLACE INTO events VALUES(?,?,?,?,?,?)", [
                (v["id"], v["type"], v.get("entryId"), v.get("projectId"), v["at"], v.get("info", "")) for v in events])
            for t in teachings:
                if t.get("text"):
                    c.execute("INSERT INTO teachings(text, at) VALUES(?,?)", (t["text"], t.get("at", int(time.time() * 1000))))
            c.commit()

    def add_teaching(self, text, at):
        with self.lock:
            self.db.execute("INSERT INTO teachings(text, at) VALUES(?,?)", (text, at))
            self.db.commit()

    # ---------- reads ----------

    def projects(self):
        with self.lock:
            return [dict(r) for r in self.db.execute("SELECT * FROM projects")]

    def entries(self, open_only=False):
        with self.lock:
            q = "SELECT * FROM entries" + (" WHERE open=1" if open_only else "") + " ORDER BY created"
            return [dict(r) for r in self.db.execute(q)]

    def events(self, since=0):
        with self.lock:
            return [dict(r) for r in self.db.execute("SELECT * FROM events WHERE at>=? ORDER BY at", (since,))]

    def teachings(self):
        with self.lock:
            return [dict(r) for r in self.db.execute("SELECT * FROM teachings ORDER BY at")]

    def get(self, key, default=None):
        with self.lock:
            r = self.db.execute("SELECT value FROM kv WHERE key=?", (key,)).fetchone()
        return json.loads(r["value"]) if r else default

    def put(self, key, value):
        with self.lock:
            self.db.execute("INSERT OR REPLACE INTO kv VALUES(?,?)", (key, json.dumps(value)))
            self.db.commit()

    # ---------- embeddings / linking ----------

    def missing_embeddings(self):
        with self.lock:
            rows = self.db.execute(
                "SELECT e.id, e.text FROM entries e LEFT JOIN embeddings m ON m.entry_id=e.id "
                "WHERE m.entry_id IS NULL OR m.text != e.text").fetchall()
        return [(r["id"], r["text"]) for r in rows]

    def save_embeddings(self, pairs):
        with self.lock:
            self.db.executemany("INSERT OR REPLACE INTO embeddings VALUES(?,?,?)",
                                [(i, t, json.dumps(v)) for i, t, v in pairs])
            self.db.commit()

    def vectors(self):
        with self.lock:
            rows = self.db.execute("SELECT m.entry_id, m.vec FROM embeddings m JOIN entries e ON e.id=m.entry_id").fetchall()
        return {r["entry_id"]: json.loads(r["vec"]) for r in rows}


def cosine(a, b):
    dot = sum(x * y for x, y in zip(a, b))
    na = math.sqrt(sum(x * x for x in a))
    nb = math.sqrt(sum(y * y for y in b))
    return dot / (na * nb) if na and nb else 0.0
