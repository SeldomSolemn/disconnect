"""The reply model: an OpenAI-compatible streaming chat endpoint (Glimmer's llama-server by default)."""

import json

import aiohttp


class LLM:
    def __init__(self, url="http://127.0.0.1:8081", reasoning_effort="low", max_tokens=1500, temperature=None):
        self.url = url.rstrip("/")
        self.reasoning_effort = reasoning_effort
        self.max_tokens = max_tokens
        self.temperature = temperature
        self.http = None

    async def start(self):
        self.http = aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=None, sock_read=120))

    async def close(self):
        if self.http:
            await self.http.close()

    async def warm(self, system):
        """Read the system prompt once at startup, so the server has it in its prompt cache before the first turn.

        Model-agnostic: a plain chat completion with max_tokens 1 and cache_prompt on. Returns a short report.
        """
        body = {"messages": [{"role": "system", "content": system}, {"role": "user", "content": "Hello."}],
                "max_tokens": 1, "cache_prompt": True, "stream": False}
        if self.reasoning_effort:
            body["reasoning_effort"] = self.reasoning_effort
        try:
            async with self.http.post(f"{self.url}/v1/chat/completions", json=body,
                                      timeout=aiohttp.ClientTimeout(total=600, sock_read=600)) as r:
                text = await r.text()
                if r.status != 200:
                    return {"ok": False, "status": r.status, "error": text[:200]}
                usage = json.loads(text).get("usage") or {}
                return {"ok": True, "prompt_tokens": usage.get("prompt_tokens")}
        except Exception as exc:  # the LLM may not be up yet; the first turn then pays for the prompt
            return {"ok": False, "error": str(exc)[:200]}

    async def stream(self, messages, on_first=None, on_reason=None, stats=None):
        """Yield text pieces of the reply. Reasoning text is not yielded; on_reason() is called for each piece of it."""
        body = {"messages": messages, "stream": True, "max_tokens": self.max_tokens, "cache_prompt": True}
        if self.reasoning_effort:
            body["reasoning_effort"] = self.reasoning_effort
        if self.temperature is not None:
            body["temperature"] = self.temperature
        first = True
        async with self.http.post(f"{self.url}/v1/chat/completions", json=body) as r:
            if r.status != 200:
                raise RuntimeError(f"LLM answered HTTP {r.status}: {(await r.text())[:200]}")
            async for raw in r.content:
                line = raw.strip()
                if not line.startswith(b"data:"):
                    continue
                data = line[5:].strip()
                if data == b"[DONE]":
                    break
                try:
                    obj = json.loads(data)
                except ValueError:
                    continue
                if stats is not None and obj.get("usage"):
                    stats["usage"] = obj["usage"]
                if stats is not None and obj.get("timings"):
                    stats["timings"] = obj["timings"]
                for choice in obj.get("choices", []):
                    if stats is not None and choice.get("finish_reason"):
                        stats["finish_reason"] = choice["finish_reason"]
                    delta = choice.get("delta") or {}
                    if delta.get("reasoning_content") and on_reason:
                        on_reason()
                    piece = delta.get("content")
                    if piece:
                        if first and on_first:
                            on_first()
                        first = False
                        yield piece
