"""LLM client for the Nana server brain. Standard library only.

Env: LLM_TYPE (openai | anthropic | gemini, default openai), LLM_API_KEY, LLM_MODEL,
     LLM_BASE_URL (optional, for example https://api.groq.com/openai/v1), LLM_MAX_TOKENS (default 1024).
"""
import json
import os
import time
import urllib.error
import urllib.request


class LLMError(Exception):
    pass


def http_json(method, url, headers, body, timeout=60):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    h = {"Content-Type": "application/json", "User-Agent": "nana-brain/1"}
    h.update(headers or {})
    req = urllib.request.Request(url, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:
        return 0, str(e)


def merge(msgs):
    """Providers want alternating roles that start with the user."""
    out = []
    for role, text in msgs:
        role = "assistant" if role == "assistant" else "user"
        if out and out[-1][0] == role:
            out[-1][1] += "\n\n" + text
        else:
            out.append([role, text])
    while out and out[0][0] != "user":
        out.pop(0)
    return out


class LLM:
    def __init__(self):
        self.type = os.environ.get("LLM_TYPE", "openai").strip().lower()
        self.key = os.environ.get("LLM_API_KEY", "").strip()
        self.model = os.environ.get("LLM_MODEL", "").strip()
        base = os.environ.get("LLM_BASE_URL", "").strip().rstrip("/")
        defaults = {"openai": "https://api.openai.com/v1", "anthropic": "https://api.anthropic.com", "gemini": "https://generativelanguage.googleapis.com"}
        self.base = base or defaults.get(self.type, defaults["openai"])
        self.max_tokens = int(os.environ.get("LLM_MAX_TOKENS", "1024"))

    @property
    def ready(self):
        return bool(self.key and self.model and self.type in ("openai", "anthropic", "gemini"))

    def chat(self, system, msgs):
        """msgs: list of (role, text). Returns the reply text."""
        last = None
        for attempt in range(2):
            code, body = self._call(system, merge(msgs))
            if code == 200:
                try:
                    return self._parse(json.loads(body)).strip()
                except Exception as e:
                    last = "bad reply: %s" % e
                    break
            last = "HTTP %s: %s" % (code, body[:200])
            if code not in (0, 429, 500, 502, 503, 529):
                break
            time.sleep(2)
        raise LLMError(last or "unknown error")

    def _call(self, system, m):
        if self.type == "anthropic":
            return http_json("POST", self.base + "/v1/messages", {"x-api-key": self.key, "anthropic-version": "2023-06-01"},
                             {"model": self.model, "max_tokens": self.max_tokens, "system": system, "messages": [{"role": r, "content": t} for r, t in m]})
        if self.type == "gemini":
            return http_json("POST", "%s/v1beta/models/%s:generateContent" % (self.base, self.model), {"x-goog-api-key": self.key},
                             {"systemInstruction": {"parts": [{"text": system}]},
                              "contents": [{"role": "model" if r == "assistant" else "user", "parts": [{"text": t}]} for r, t in m],
                              "generationConfig": {"maxOutputTokens": self.max_tokens}})
        return http_json("POST", self.base + "/chat/completions", {"Authorization": "Bearer " + self.key},
                         {"model": self.model, "max_tokens": self.max_tokens, "temperature": 0.7,
                          "messages": [{"role": "system", "content": system}] + [{"role": r, "content": t} for r, t in m]})

    def _parse(self, j):
        if self.type == "anthropic":
            return "".join(b.get("text", "") for b in j.get("content", []) if b.get("type") == "text")
        if self.type == "gemini":
            return "".join(p.get("text", "") for p in j["candidates"][0]["content"]["parts"])
        c = j["choices"][0]["message"]["content"]
        return c if isinstance(c, str) else "".join(p.get("text", "") for p in c)
