"""The /api/memory routes: everything the user's memory holds can be read, changed and deleted through them.

    GET    /api/memory                  the switches, the core block as the model reads it, counts, the worker's state
    PATCH  /api/memory                  {"core", "recall", "extract", "extract_wake": bool, "recall_tokens": n}
    GET    /api/memory/core             {"text", "rev", "at", "section": the exact text added to the instructions}
    PATCH  /api/memory/core             {"text": "...", "base_rev": n?}; 409 when it changed since base_rev
    GET    /api/memory/core/history     its earlier versions
    GET    /api/memory/facts            ?state=current|past|replaced|all &chat=id &limit &offset
    POST   /api/memory/facts            {"text", "kind"?, "valid_from"?, "valid_to"?}: a fact written by hand
    GET    /api/memory/facts/N          the fact and the wordings it replaced
    PATCH  /api/memory/facts/N          {"text"?, "kind"?, "valid_from"?, "valid_to"?}; null clears a date
    DELETE /api/memory/facts/N          gone for good, earlier wordings included
    POST   /api/memory/search           {"q": "..."}: full-text search of the facts
    POST   /api/memory/recall           {"text": "..."}: what would be attached to that message, and why
    GET    /api/memory/pending          what the model proposed and waits for a decision
    POST   /api/memory/pending/N        {"action": "approve", "text"?, "to": "facts" | "core", "valid_from"?, "valid_to"?}
                                        or {"action": "reject"}
    POST   /api/memory/pending          {"action": "approve" | "reject", "ids": [...]}: several at once
    POST   /api/memory/extract          {"chat": id}: look at that conversation now
    GET    /api/memory/sync             ?since=rev: the core block and the facts in use, for a phone's own model
    GET    /api/memory/export           all of it as one JSON document
    POST   /api/memory/wipe             {"confirm": "wipe"}: delete all of it

Texts to search for are sent in the body of a POST, never in the address: a proxy in front may log addresses.
Times are seconds since 1970, or "2026", "2026-05", "2026-05-17" when sent.
"""

from urllib.parse import parse_qs

from . import memory as memory_mod
from . import memory_worker
from .app import HttpError, route
from .memory import MemoryError_

FACT = r"/api/memory/facts/([0-9]{1,12})"


def _do(action):
    try:
        return action()
    except MemoryError_ as exc:
        raise HttpError(exc.status, str(exc)) from None


def _when(body, key):
    try:
        return memory_mod.parse_when(body[key])
    except (ValueError, TypeError, OverflowError):
        raise HttpError(400, f"{key} is not a date. Use 2026, 2026-05 or 2026-05-17.") from None


def _dates(body):
    """The dates a request sets, as the arguments of the store's methods; a date that is not named is left alone."""
    return {key: _when(body, key) for key in ("valid_from", "valid_to") if key in body}


def _fact(handler, fact):
    """A fact for the app: with the title of the conversation it came from, while that still exists."""
    if fact and fact.get("source_chat"):
        chat = handler.app.store.get_chat(fact["source_chat"])
        fact = dict(fact, source_title=chat["title"] if chat else None, source_exists=bool(chat))
    return fact


def _core(handler):
    core = handler.app.memory.store.core()
    section = memory_mod.core_section(core["text"])
    return {**core, "section": section, "max_chars": memory_mod.MAX_CORE_CHARS,
            "tokens": handler.app.upstream.count_tokens(section) if section and not handler.app.upstream.sleeping() else None}


def attached(value):
    """The facts a phone says it attached to a message it wrote there (/append), checked. None without any."""
    facts = value.get("facts") if isinstance(value, dict) else value
    out = []
    for item in facts if isinstance(facts, list) else ():
        text = memory_mod.clean_line(item.get("text"), 600) if isinstance(item, dict) else None
        if text and isinstance(item.get("id"), int) and not isinstance(item["id"], bool):
            out.append({"id": item["id"], "text": text})
    return {"facts": out[:memory_mod.MAX_RECALLED]} if out else None


@route("GET", "/api/memory")
def overview(self):
    app = self.app
    memory, worker = app.memory, app.memory_worker
    self._json(200, {
        "settings": memory.store.settings(),
        "core": _core(self),
        "counts": memory.store.counts(),
        "rev": memory.store.rev(),
        # what the idle model is asked, word for word, and what the worker is doing
        "extract_prompt": (app.cfg.get("memory_extract_prompt") or "").strip() or memory_worker.PROMPT,
        "extraction": {**worker.state(), "quiet_seconds": worker.quiet},
        "recall_head": memory_mod.RECALL_HEAD,
        "embeddings": {"on": memory.embedder is not None, "model": memory.embedder.model if memory.embedder else None},
        "file": str(memory.store.path),
    })


@route("PATCH", "/api/memory")
def settings(self):
    body = self._body()
    self._json(200, {"settings": _do(lambda: self.app.memory.store.set_settings(body))})


@route("GET", "/api/memory/core")
def core_get(self):
    self._json(200, _core(self))


@route("PATCH", "/api/memory/core")
def core_set(self):
    body = self._body()
    base = body.get("base_rev")
    if base is not None and (not isinstance(base, int) or isinstance(base, bool)):
        raise HttpError(400, "Bad request.")
    try:
        self.app.memory.store.set_core(body.get("text"), base_rev=base)
    except MemoryError_ as exc:
        extra = {"core": _core(self)} if exc.status == 409 else {}  # the version that is there now, to merge by hand
        raise HttpError(exc.status, str(exc), **extra) from None
    self._json(200, _core(self))


@route("GET", "/api/memory/core/history")
def core_history(self):
    self._json(200, {"versions": self.app.memory.store.core_history()})


@route("GET", "/api/memory/facts")
def facts(self):
    query = parse_qs(self.url.query)
    try:
        limit = min(1000, max(1, int(query.get("limit", ["200"])[0])))
        offset = max(0, int(query.get("offset", ["0"])[0]))
    except ValueError:
        raise HttpError(400, "Bad request.") from None
    store = self.app.memory.store
    rows = _do(lambda: store.facts(query.get("state", ["current"])[0], query.get("chat", [None])[0], limit, offset))
    self._json(200, {"facts": [_fact(self, row) for row in rows], "counts": store.counts(), "rev": store.rev()})


@route("POST", "/api/memory/facts")
def fact_add(self):
    body = self._body()
    fact = _do(lambda: self.app.memory.store.add_fact(body.get("text"), body.get("kind") or "", **_dates(body)))
    self.app.memory_worker.nudge.set()
    self._json(200, {"fact": fact})


@route("GET", FACT)
def fact_get(self, fact_id):
    rows = self.app.memory.store.history(int(fact_id))
    if not rows:
        raise HttpError(404, "That fact does not exist any more.")
    self._json(200, {"fact": _fact(self, rows[0]), "history": rows[1:]})


@route("PATCH", FACT)
def fact_edit(self, fact_id):
    body = self._body()
    changes = {key: body[key] for key in ("text", "kind") if key in body}
    changes.update(_dates(body))
    fact = _do(lambda: self.app.memory.store.edit_fact(int(fact_id), **changes))
    self.app.memory_worker.nudge.set()
    self._json(200, {"fact": _fact(self, fact)})


@route("DELETE", FACT)
def fact_delete(self, fact_id):
    _do(lambda: self.app.memory.store.delete_fact(int(fact_id)))
    self._json(200, {"ok": True})


@route("POST", "/api/memory/search")
def search(self):
    q = self._body().get("q")
    if not isinstance(q, str):
        raise HttpError(400, "Search for something.")
    self._json(200, {"facts": [_fact(self, row) for row in self.app.memory.store.find(q)]})


@route("POST", "/api/memory/recall")
def recall(self):
    text = self._body().get("text")
    if not isinstance(text, str):
        raise HttpError(400, "Bad request.")
    found = self.app.memory.recall(text)
    self._json(200, {"facts": found, "note": memory_mod.recall_note({"facts": found})})


@route("GET", "/api/memory/pending")
def pending(self):
    store = self.app.memory.store
    rows = store.pending()
    for row in rows:
        chat = self.app.store.get_chat(row["source_chat"]) if row["source_chat"] else None
        row["source_title"] = chat["title"] if chat else None
    self._json(200, {"pending": rows, "counts": store.counts()})


def _decide(self, pending_id, body):
    store = self.app.memory.store
    action = body.get("action")
    if action == "reject":
        _do(lambda: store.reject(pending_id))
        return {}
    if action != "approve":
        raise HttpError(400, "A proposal is approved or rejected.")
    text = body.get("text")
    if text is not None and not isinstance(text, str):
        raise HttpError(400, "Bad request.")
    out = _do(lambda: store.approve(pending_id, text, body.get("to", "facts"), **_dates(body)))
    return dict(out, fact=_fact(self, out["fact"]))


@route("POST", "/api/memory/pending/([0-9]{1,12})")
def pending_decide(self, pending_id):
    out = _decide(self, int(pending_id), self._body())
    self.app.memory_worker.nudge.set()
    self._json(200, {**out, "counts": self.app.memory.store.counts()})


@route("POST", "/api/memory/pending")
def pending_decide_many(self):
    body = self._body()
    ids = body.get("ids")
    if (not isinstance(ids, list) or len(ids) > 500
            or not all(isinstance(i, int) and not isinstance(i, bool) for i in ids)):
        raise HttpError(400, "Bad request.")
    done, failed = [], []
    for pending_id in ids:
        try:
            _decide(self, pending_id, {"action": body.get("action")})
            done.append(pending_id)
        except HttpError as exc:
            if exc.status == 400:
                raise
            failed.append({"id": pending_id, "error": exc.message})
    self.app.memory_worker.nudge.set()
    self._json(200, {"done": done, "failed": failed, "counts": self.app.memory.store.counts()})


@route("POST", "/api/memory/extract")
def extract(self):
    chat = self._chat(self._body().get("chat") or "")
    if not self.app.memory.on_in(chat):
        raise HttpError(409, "This chat is kept out of memory.")
    self.app.memory_worker.ask(chat["id"])
    self._json(202, {"extraction": self.app.memory_worker.state()})


@route("GET", "/api/memory/sync")
def sync(self):
    since = parse_qs(self.url.query).get("since", [None])[0]
    try:
        since = int(since) if since is not None else None
    except ValueError:
        raise HttpError(400, "Bad request.") from None
    out = self.app.memory.store.snapshot(since)
    if "core" in out:
        out["core"]["section"] = memory_mod.core_section(out["core"]["text"])
        out["recall_head"] = memory_mod.RECALL_HEAD
    self._json(200, out)


@route("GET", "/api/memory/export")
def export(self):
    self._json(200, self.app.memory.store.export())


@route("POST", "/api/memory/wipe")
def wipe(self):
    if self._body().get("confirm") != "wipe":
        raise HttpError(400, "To delete all of memory, send {\"confirm\": \"wipe\"}.")
    self.app.memory.store.wipe()
    self._json(200, {"ok": True, "counts": self.app.memory.store.counts()})
