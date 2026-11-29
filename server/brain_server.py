#!/usr/bin/env python3
"""Nana Brain server: a tiny always-on store and task queue for the Nana app.

Python 3.8+, standard library only. Run:  BRAIN_TOKEN=some-long-secret python3 brain_server.py
Env: BRAIN_TOKEN (required), PORT (default 8080), HOST (default 0.0.0.0), DATA_FILE (default brain.json)
Agent (optional, see server/README.md): LLM_API_KEY + LLM_MODEL turn Nana's brain on; TELEGRAM_BOT_TOKEN, COMPOSIO_API_KEY add Telegram and apps.

Every request needs the header  Authorization: Bearer <BRAIN_TOKEN>.
  GET    /v1/ping
  GET    /v1/kv?prefix=            list keys
  GET    /v1/kv/<key>              read   -> {"key","value","updated"}
  PUT    /v1/kv/<key>              write  body {"value": "..."}
  DELETE /v1/kv/<key>
  GET    /v1/tasks                 all scheduled tasks
  POST   /v1/tasks                 add    body {"prompt","at"(epoch ms)|"minutes","repeat":"|daily|weekly","deliver":"telegram|notify|none"}
  DELETE /v1/tasks/<id>
  GET    /v1/tasks/due             tasks that are due now (leased for 10 min so two phones do not run the same one)
  POST   /v1/tasks/<id>/done       body {"result": "..."}  repeating tasks move to their next time
"""
import hmac
import json
import os
import sys
import tempfile
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, unquote, urlparse

TOKEN = os.environ.get("BRAIN_TOKEN", "")
DATA_FILE = os.environ.get("DATA_FILE", "brain.json")
LEASE_MS = 10 * 60 * 1000
MAX_VALUE = 100_000
MAX_KEY = 200
DAY = 86_400_000

lock = threading.Lock()
db = {"kv": {}, "tasks": {}, "history": [], "meta": {}}
AGENT = None


def now_ms():
    return int(time.time() * 1000)


def load():
    global db
    try:
        with open(DATA_FILE, "r", encoding="utf-8") as f:
            d = json.load(f)
        db = {"kv": d.get("kv", {}), "tasks": d.get("tasks", {}), "history": d.get("history", []), "meta": d.get("meta", {})}
    except FileNotFoundError:
        pass
    except Exception as e:
        print("could not read", DATA_FILE, e, file=sys.stderr)


def save():
    d = os.path.dirname(os.path.abspath(DATA_FILE))
    fd, tmp = tempfile.mkstemp(dir=d, prefix=".brain-", suffix=".tmp")
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(db, f)
    os.replace(tmp, DATA_FILE)


def step_for(repeat):
    return {"daily": DAY, "weekly": 7 * DAY}.get(repeat, 0)


class H(BaseHTTPRequestHandler):
    server_version = "NanaBrain/1"

    def log_message(self, fmt, *args):
        sys.stderr.write("%s %s\n" % (self.command, self.path))

    def send(self, code, obj):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def authed(self):
        got = self.headers.get("Authorization", "")
        want = "Bearer " + TOKEN
        if TOKEN and hmac.compare_digest(got.encode(), want.encode()):
            return True
        self.send(401, {"error": "unauthorized"})
        return False

    def body(self):
        try:
            n = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            n = 0
        if n > MAX_VALUE + 2000:
            return None
        raw = self.rfile.read(n) if n > 0 else b""
        try:
            d = json.loads(raw.decode("utf-8")) if raw else {}
            return d if isinstance(d, dict) else None
        except Exception:
            return None

    def route(self):
        u = urlparse(self.path)
        return [unquote(p) for p in u.path.strip("/").split("/")], parse_qs(u.query), u.path

    def do_GET(self):
        if not self.authed():
            return
        parts, q, path = self.route()
        if parts == ["v1", "ping"]:
            return self.send(200, {"ok": True, "name": "nana-brain", "time": now_ms(), "agent": AGENT is not None, "telegram": bool(AGENT and AGENT.telegram_on)})
        if parts == ["v1", "kv"]:
            prefix = (q.get("prefix") or [""])[0]
            with lock:
                items = [{"key": k, "value": v["value"][:200], "updated": v["updated"]} for k, v in sorted(db["kv"].items()) if k.startswith(prefix)]
            return self.send(200, {"items": items[:200]})
        if len(parts) >= 3 and parts[:2] == ["v1", "kv"]:
            key = "/".join(parts[2:])
            with lock:
                v = db["kv"].get(key)
            if v is None:
                return self.send(404, {"error": "no such key"})
            return self.send(200, {"key": key, "value": v["value"], "updated": v["updated"]})
        if parts == ["v1", "tasks"]:
            with lock:
                return self.send(200, {"items": sorted(db["tasks"].values(), key=lambda t: t["at"])})
        if parts == ["v1", "tasks", "due"]:
            if AGENT is not None:
                return self.send(200, {"items": []})
            t0 = now_ms()
            out = []
            with lock:
                for t in db["tasks"].values():
                    if t["at"] <= t0 and t.get("lease", 0) <= t0:
                        t["lease"] = t0 + LEASE_MS
                        out.append(t)
                if out:
                    save()
            return self.send(200, {"items": out})
        self.send(404, {"error": "not found"})

    def do_PUT(self):
        if not self.authed():
            return
        parts, q, path = self.route()
        if len(parts) >= 3 and parts[:2] == ["v1", "kv"]:
            key = "/".join(parts[2:])
            if not key or len(key) > MAX_KEY:
                return self.send(400, {"error": "bad key"})
            d = self.body()
            if d is None or not isinstance(d.get("value"), str) or len(d["value"]) > MAX_VALUE:
                return self.send(400, {"error": "body must be {\"value\": \"text\"} up to %d characters" % MAX_VALUE})
            with lock:
                db["kv"][key] = {"value": d["value"], "updated": now_ms()}
                save()
            return self.send(200, {"ok": True})
        self.send(404, {"error": "not found"})

    def do_DELETE(self):
        if not self.authed():
            return
        parts, q, path = self.route()
        if len(parts) >= 3 and parts[:2] == ["v1", "kv"]:
            with lock:
                found = db["kv"].pop("/".join(parts[2:]), None) is not None
                save()
            return self.send(200, {"ok": found})
        if len(parts) == 3 and parts[:2] == ["v1", "tasks"]:
            with lock:
                found = db["tasks"].pop(parts[2], None) is not None
                save()
            return self.send(200, {"ok": found})
        self.send(404, {"error": "not found"})

    def do_POST(self):
        if not self.authed():
            return
        parts, q, path = self.route()
        d = self.body()
        if d is None:
            return self.send(400, {"error": "bad json"})
        if parts == ["v1", "tasks"]:
            prompt = str(d.get("prompt", "")).strip()
            if not prompt or len(prompt) > 2000:
                return self.send(400, {"error": "prompt required (max 2000 characters)"})
            repeat = d.get("repeat", "") if d.get("repeat", "") in ("", "daily", "weekly") else ""
            deliver = d.get("deliver", "notify") if d.get("deliver", "notify") in ("telegram", "notify", "none") else "notify"
            try:
                at = int(d["at"]) if "at" in d else now_ms() + int(float(d.get("minutes", 1)) * 60000)
            except (TypeError, ValueError):
                return self.send(400, {"error": "at must be epoch milliseconds, or give minutes"})
            tid = uuid.uuid4().hex[:8]
            with lock:
                if len(db["tasks"]) >= 200:
                    return self.send(400, {"error": "too many tasks"})
                db["tasks"][tid] = {"id": tid, "prompt": prompt, "at": at, "repeat": repeat, "deliver": deliver, "lease": 0, "created": now_ms()}
                save()
            return self.send(200, {"ok": True, "id": tid, "at": at})
        if len(parts) == 4 and parts[:2] == ["v1", "tasks"] and parts[3] == "done":
            tid = parts[2]
            with lock:
                t = db["tasks"].get(tid)
                if t is None:
                    return self.send(404, {"error": "no such task"})
                db["history"].append({"id": tid, "prompt": t["prompt"], "result": str(d.get("result", ""))[:2000], "done": now_ms()})
                db["history"] = db["history"][-50:]
                st = step_for(t["repeat"])
                if st:
                    nxt = t["at"]
                    while nxt <= now_ms():
                        nxt += st
                    t["at"] = nxt
                    t["lease"] = 0
                else:
                    db["tasks"].pop(tid, None)
                save()
            return self.send(200, {"ok": True})
        self.send(404, {"error": "not found"})


def main():
    global AGENT
    if not TOKEN or len(TOKEN) < 12:
        print("Set BRAIN_TOKEN to a long secret (at least 12 characters).", file=sys.stderr)
        sys.exit(1)
    load()
    try:
        import nana_agent
        AGENT = nana_agent.start(sys.modules[__name__])
    except Exception as e:
        print("agent failed to start:", e, file=sys.stderr)
    port = int(os.environ.get("PORT", "8080"))
    srv = ThreadingHTTPServer((os.environ.get("HOST", "0.0.0.0"), port), H)
    print("Nana brain listening on port", port, file=sys.stderr)
    srv.serve_forever()


if __name__ == "__main__":
    main()
