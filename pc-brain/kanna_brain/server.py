"""Kanna Brain: a small HTTP service on the home PC. Listens on the home network only, protected by a key."""
import datetime as dt
import json
import os
import secrets
import socket
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from zoneinfo import ZoneInfo


def get_tz(name):
    """Windows Python often has no timezone database; fall back to the PC's own clock zone."""
    try:
        return ZoneInfo(name)
    except Exception:
        return dt.datetime.now().astimezone().tzinfo

from .llm import LLM
from .store import Store
from . import thinking

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CONFIG_PATH = os.path.join(HERE, "config.json")
DEFAULTS = {
    "port": 8765,
    "key": "",
    "timezone": "Asia/Kolkata",
    "ollama_url": "http://127.0.0.1:11434",
    "fast_model": "qwen2.5:1.5b",
    "deep_model": "qwen2.5:3b",
    "embed_model": "nomic-embed-text",
    "reflect_time": "23:30",
    "data_file": "kanna_brain.db",
}


def load_config(path=CONFIG_PATH):
    cfg = dict(DEFAULTS)
    if os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            cfg.update(json.load(f))
    if not cfg["key"]:
        cfg["key"] = secrets.token_hex(4).upper()  # 8 characters, easy to type on the phone
        with open(path, "w", encoding="utf-8") as f:
            json.dump(cfg, f, indent=2)
    return cfg


class Brain:
    def __init__(self, cfg, llm=None, clock=lambda: int(time.time() * 1000)):
        self.cfg = cfg
        self.tz = get_tz(cfg["timezone"])
        self.store = Store(os.path.join(HERE, cfg["data_file"]) if not os.path.isabs(cfg["data_file"]) else cfg["data_file"])
        self.llm = llm if llm is not None else LLM(cfg["ollama_url"], cfg["fast_model"], cfg["deep_model"], cfg["embed_model"])
        self.clock = clock
        self.reflect_lock = threading.Lock()

    # ---------- endpoints ----------

    def sync(self, body):
        self.store.replace_snapshot(body.get("projects", []), body.get("entries", []),
                                    body.get("events", []), body.get("teachings", []))
        now = self.clock()
        # If tonight's reflection hasn't happened and it's late, do it now so the morning plan is ready.
        if self._reflect_due(now):
            threading.Thread(target=self.reflect, daemon=True).start()
        return thinking.snapshot_reply(self.store, self.llm, self.tz, now)

    def understand(self, body):
        r = thinking.understand(self.store, self.llm, body.get("text", ""), self.tz, self.clock())
        return {"ok": r is not None, **(r or {})}

    def ask(self, body):
        say = thinking.ask(self.store, self.llm, body.get("kind", "question"), body.get("text", ""), self.tz, self.clock())
        return {"ok": True, "say": say}

    def reflect(self, body=None):
        if not self.reflect_lock.acquire(blocking=False):
            return {"ok": False, "busy": True}
        try:
            plan = thinking.reflect(self.store, self.llm, self.tz, self.clock())
            return {"ok": True, "plan": plan}
        finally:
            self.reflect_lock.release()

    def health(self):
        models = self.llm.available() if hasattr(self.llm, "available") else []
        return {"ok": True, "name": "Kanna Brain", "models": models,
                "fast_model": self.cfg["fast_model"], "deep_model": self.cfg["deep_model"],
                "ollama": models is not None}

    def _reflect_due(self, now):
        local = dt.datetime.fromtimestamp(now / 1000, self.tz)
        today = local.date().isoformat()
        h, m = (int(x) for x in self.cfg["reflect_time"].split(":"))
        if (local.hour, local.minute) >= (h, m):
            return self.store.get("last_reflect_day") != today
        # Morning catch-up: the laptop was asleep or off last night, so today's plan is missing.
        if 5 <= local.hour < 12:
            return (self.store.get("plan") or {}).get("date") != today
        return False

    def scheduler(self):
        while True:
            try:
                if self._reflect_due(self.clock()):
                    print(time.strftime("%H:%M"), "nightly reflection…", flush=True)
                    r = self.reflect()
                    print(time.strftime("%H:%M"), "plan ready" if r.get("ok") else "skipped", flush=True)
            except Exception as e:  # keep running whatever happens
                print("reflection error:", e, flush=True)
            time.sleep(60)


def make_handler(brain):
    class H(BaseHTTPRequestHandler):
        def _send(self, code, obj):
            data = json.dumps(obj).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def _authorised(self):
            return secrets.compare_digest(self.headers.get("X-Kanna-Key", ""), brain.cfg["key"])

        def do_GET(self):
            if self.path == "/health":
                if not self._authorised():
                    return self._send(401, {"ok": False, "error": "wrong key"})
                return self._send(200, brain.health())
            self._send(404, {"ok": False})

        def do_POST(self):
            if not self._authorised():
                return self._send(401, {"ok": False, "error": "wrong key"})
            try:
                n = int(self.headers.get("Content-Length", "0"))
                body = json.loads(self.rfile.read(n).decode("utf-8") or "{}")
                route = {"/sync": brain.sync, "/understand": brain.understand, "/ask": brain.ask,
                         "/reflect": brain.reflect}.get(self.path)
                if route is None:
                    return self._send(404, {"ok": False})
                self._send(200, route(body))
            except Exception as e:
                self._send(500, {"ok": False, "error": str(e)})

        def log_message(self, fmt, *args):
            print(time.strftime("%H:%M:%S"), self.address_string(), fmt % args, flush=True)

    return H


def lan_ips():
    ips = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except Exception:
        pass
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("192.168.0.1", 80))  # no packet is sent; just picks the LAN interface
        ips.add(s.getsockname()[0]); s.close()
    except Exception:
        pass
    return sorted(i for i in ips if not i.startswith("127."))


def main():
    cfg = load_config()
    brain = Brain(cfg)
    models = brain.llm.available()
    print("=" * 56)
    print(" Kanna Brain is running")
    for ip in lan_ips() or ["<this PC's IP>"]:
        print(f"   Phone setting  ->  PC brain address: {ip}:{cfg['port']}")
    print(f"   Phone setting  ->  Brain key:        {cfg['key']}")
    if models is None:
        print("   ! Ollama is not running. Start Ollama, then restart this window.")
    else:
        for m in (cfg["fast_model"], cfg["deep_model"], cfg["embed_model"]):
            ok = any(x == m or x.startswith(m + ":") or x.split(":")[0] == m for x in models)
            print(f"   {'ok ' if ok else '!  '} model {m}{'' if ok else '  -> run: ollama pull ' + m}")
    print(f" Nightly reflection at {cfg['reflect_time']}. Keep this window open (or set it to start with Windows).")
    print("=" * 56, flush=True)
    threading.Thread(target=brain.scheduler, daemon=True).start()
    ThreadingHTTPServer(("0.0.0.0", cfg["port"]), make_handler(brain)).serve_forever()


if __name__ == "__main__":
    sys.exit(main())
