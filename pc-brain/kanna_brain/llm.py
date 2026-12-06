"""Talks to Ollama running on this PC. Nothing leaves the machine."""
import json
import urllib.request
import urllib.error


class LLM:
    def __init__(self, base_url="http://127.0.0.1:11434", fast_model="qwen2.5:3b",
                 deep_model="qwen2.5:7b", embed_model="nomic-embed-text"):
        self.base = base_url.rstrip("/")
        self.fast_model = fast_model
        self.deep_model = deep_model
        self.embed_model = embed_model

    def _post(self, path, body, timeout):
        req = urllib.request.Request(self.base + path, data=json.dumps(body).encode("utf-8"),
                                     headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.loads(r.read().decode("utf-8"))

    def available(self):
        try:
            with urllib.request.urlopen(self.base + "/api/tags", timeout=3) as r:
                names = [m.get("name", "") for m in json.loads(r.read().decode("utf-8")).get("models", [])]
            return names
        except Exception:
            return None

    def chat_json(self, system, user, deep=False, timeout=120):
        """Returns a dict parsed from the model's JSON answer, or None."""
        body = {
            "model": self.deep_model if deep else self.fast_model,
            "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
            "format": "json",
            "stream": False,
            "options": {"temperature": 0.2},
            # 8 GB laptops: keep the small model ready, let the big one leave memory right after the nightly run
            "keep_alive": "2m" if deep else "30m",
        }
        try:
            out = self._post("/api/chat", body, timeout)
            text = out.get("message", {}).get("content", "")
            return json.loads(text)
        except Exception:
            return None

    def embed(self, texts, timeout=60):
        """Returns a list of vectors, or None if embeddings are unavailable."""
        if not texts:
            return []
        try:
            out = self._post("/api/embed", {"model": self.embed_model, "input": texts}, timeout)
            vecs = out.get("embeddings")
            if vecs and len(vecs) == len(texts):
                return vecs
        except Exception:
            pass
        try:  # older Ollama versions
            vecs = []
            for t in texts:
                out = self._post("/api/embeddings", {"model": self.embed_model, "prompt": t}, timeout)
                vecs.append(out["embedding"])
            return vecs
        except Exception:
            return None
