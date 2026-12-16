"""Web search for the model, through Exa's hosted search endpoint.

Nothing here runs unless "web_search" is set in the config, and then only for chats in which it was
turned on. What leaves the machine is the search terms the model writes and nothing else: no chat,
no cookie, no account, no identifier of this installation. With "search_api_key" set, that key goes
along. The endpoint speaks MCP over HTTP: one JSON-RPC request, one answer.
"""

import http.client
import json
import re
import time
from urllib.parse import quote, urlsplit

TIMEOUT = 30
MAX_ANSWER_BYTES = 1024 * 1024
MAX_RESULT_CHARS = 16_000  # what the model is given from one search
MAX_QUERY_CHARS = 400
MAX_SOURCES = 12

_RESULT = re.compile(r"^Title:[ \t]*(.*)\nURL:[ \t]*(\S+)", re.MULTILINE)


class SearchError(Exception):
    pass


class Search:
    def __init__(self, cfg):
        self.enabled = bool(cfg.get("web_search"))
        self.count = max(1, min(10, int(cfg.get("search_results") or 5)))
        self.key = (cfg.get("search_api_key") or "").strip()
        parts = urlsplit(cfg.get("search_url") or "")
        if self.enabled and (parts.scheme not in ("http", "https") or not parts.hostname):
            raise SystemExit(f"search_url must be an http(s) address, got {cfg.get('search_url')!r}")
        self.scheme, self.host, self.port = parts.scheme, parts.hostname, parts.port
        self.path = parts.path or "/"
        if parts.query:
            self.path += "?" + parts.query

    @property
    def available(self):
        return self.enabled

    @property
    def service(self):
        """The name shown to the user for where the search terms go."""
        host = self.host or ""
        return host[4:] if host.startswith("mcp.") else host

    def run(self, query, on_connection=None):
        """Returns {"text": what the model reads, "results": [{"title", "url"}]}. Raises SearchError."""
        query = " ".join(str(query).split())[:MAX_QUERY_CHARS]
        if not query:
            raise SearchError("the query was empty")
        path = self.path
        if self.key:
            path += ("&" if "?" in path else "?") + "exaApiKey=" + quote(self.key, safe="")
        body = json.dumps({
            "jsonrpc": "2.0", "id": 1, "method": "tools/call",
            "params": {"name": "web_search_exa", "arguments": {"query": query, "numResults": self.count}},
        }).encode()
        maker = http.client.HTTPSConnection if self.scheme == "https" else http.client.HTTPConnection
        conn = maker(self.host, self.port, timeout=TIMEOUT)
        if on_connection:
            on_connection(conn)
        try:
            conn.request("POST", path, body=body, headers={
                "Content-Type": "application/json",
                "Accept": "application/json, text/event-stream",
                "User-Agent": "qwen-chat",
            })
            resp = conn.getresponse()
            raw = resp.read(MAX_ANSWER_BYTES)
        except (OSError, http.client.HTTPException) as exc:
            raise SearchError(f"the search service could not be reached ({type(exc).__name__})") from None
        finally:
            if on_connection:
                on_connection(None)
            try:
                conn.close()
            except OSError:
                pass
        if resp.status == 429:
            raise SearchError("the search service says too many requests; try again later")
        if resp.status != 200:
            raise SearchError(f"the search service answered with HTTP {resp.status}")
        answer = _answer(raw)
        if answer is None:
            raise SearchError("the search service sent an answer that could not be read")
        if "error" in answer:
            error = answer["error"]
            message = error.get("message") if isinstance(error, dict) else error
            raise SearchError(str(message)[:200] or "the search service reported an error")
        result = answer.get("result")
        if not isinstance(result, dict):
            raise SearchError("the search service sent an answer that could not be read")
        text = "\n".join(
            part.get("text", "") for part in result.get("content") or []
            if isinstance(part, dict) and part.get("type") == "text" and isinstance(part.get("text"), str)
        ).strip()
        if result.get("isError"):
            raise SearchError(" ".join(text.split())[:200] or "the search service reported an error")
        results = []
        for title, url in _RESULT.findall(text):
            if url.startswith(("http://", "https://")) and len(results) < MAX_SOURCES:
                results.append({"title": " ".join(title.split())[:200] or url, "url": url[:2000]})
        if len(text) > MAX_RESULT_CHARS:
            text = text[:MAX_RESULT_CHARS].rstrip() + "\n[cut here]"
        if not text:
            text = "No results."
        header = f'Web search results for "{query}" (retrieved {time.strftime("%Y-%m-%d")}):'
        return {"text": header + "\n\n" + text, "results": results}


def _answer(raw):
    """The JSON-RPC answer, whether it came as plain JSON or as a server-sent event."""
    text = raw.decode("utf-8", "replace").strip()
    candidates = [text] + [line[5:].strip() for line in text.splitlines() if line.startswith("data:")]
    for candidate in reversed(candidates):
        try:
            value = json.loads(candidate)
        except ValueError:
            continue
        if isinstance(value, dict) and ("result" in value or "error" in value):
            return value
    return None
