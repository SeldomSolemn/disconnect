"""The reply model: an OpenAI-compatible streaming chat endpoint (Glimmer's llama-server by default)."""

import json

import aiohttp


class LLM:
    def __init__(self, url="http://127.0.0.1:8081", reasoning_effort="low", max_tokens=400, temperature=None):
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

    async def stream(self, messages, on_first=None):
        """Yield text pieces of the reply. Reasoning text is dropped."""
        body = {"messages": messages, "stream": True, "max_tokens": self.max_tokens}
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
                for choice in obj.get("choices", []):
                    piece = (choice.get("delta") or {}).get("content")
                    if piece:
                        if first and on_first:
                            on_first()
                        first = False
                        yield piece
