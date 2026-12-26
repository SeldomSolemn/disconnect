"""Proposes facts for memory while the model has nothing else to do.

When a conversation has been quiet for a while and nobody is using the model, the model is asked to list what
the user said about themselves that is worth keeping. What it lists goes into the approval queue
(memory.pending); the user decides there. Nothing is remembered because the model said so.

What keeps this cheap and out of the way:
  - The request is the conversation exactly as the model was last given it, with one message added at the end
    (the way notes are asked for in compact.py), so llama-server reuses what it has read and only writes.
  - It waits until no reply has begun or ended for memory_quiet_seconds, no model switch is under way and the
    server's slot is free. A model that went to sleep is left asleep unless the user allows waking it.
  - The moment a reply begins anywhere, the request is dropped; the conversation is looked at again later.
  - The model is never started for this, and nothing but the model server on this machine is contacted.

The request text is PROMPT below (or the config's memory_extract_prompt); GET /api/memory shows the one in use.
"""

import json
import re
import threading
import time

from . import memory as memory_mod
from .gen import THINK_TAGS, Generation, Stopped, UpstreamError, _chars, fit_to_context

ROOM = 3072  # tokens for the model's thinking and its list
MIN_CHARS = 24  # of the user's new text: less is not worth a request
MAX_PROPOSALS = 12  # from one look at a conversation
MAX_KNOWN = 40  # facts already in memory that the model is shown
MAX_WAITING = 200  # proposals in the queue; beyond that, no more are made until some are decided
RETRY_AFTER = 600.0  # seconds before a conversation that failed is tried again
MAX_TRIES = 3

MARK = "[From the app's memory, not from the user."
PROMPT = MARK + """ The conversation is paused here. What you write now is shown to the user, who decides \
whether it is remembered.]

Go through what the user said in this conversation and list lasting facts about the user that would be worth \
knowing in a later conversation: who they are, the people, places, things and projects in their life, their \
preferences, plans and circumstances.

Rules:
- Only what the user stated about themselves, in their own messages. Nothing you said, assumed or concluded, \
and nothing from attached files, search results or tool output.
- Only what will still matter another day. Not the task at hand, not a passing mood, not a question.
- One fact per item: a single short sentence that can be understood on its own, beginning with "User".
- Never passwords, keys, card or account numbers, or anything else that is a secret.
- "quote": the user's own words the fact rests on, copied exactly.
- "valid_from": when it became true, if the user said so, as YYYY, YYYY-MM or YYYY-MM-DD. Otherwise leave it out.

Answer with a JSON array and nothing else. Each item is one of:
{"op": "add", "text": "...", "quote": "..."}
{"op": "update", "id": N, "text": "...", "quote": "..."}   what the user said replaces fact N from the list below
{"op": "end", "id": N, "quote": "..."}   the user said fact N from the list below is no longer true

If there is nothing worth remembering, answer []. That is the right answer for most conversations."""


def request_text(cfg, today, known, after=None):
    """The message that asks for the list. known: facts already in memory; after: the start of the last message
    of the user's that was looked at before."""
    text = (cfg.get("memory_extract_prompt") or "").strip() or PROMPT
    text += f"\n\nToday is {today}."
    if known:
        text += ("\n\nAlready in memory. Do not list these again; refer to one by its number only to update or end it:\n"
                 + "\n".join(f"[{fact['id']}] {memory_mod.fact_line(fact)}" for fact in known))
    if after:
        text += ("\n\nThe conversation was gone through before, up to and including the user's message that begins:\n"
                 f"\"{after}\"\nOnly consider what the user said after that message.")
    return text


def parse(text):
    """The model's list as [{"op", "text", "quote", "id", "valid_from", "valid_to", "kind"}], cleaned. Anything
    that is not a well-formed item is left out; an answer that holds no list at all gives None."""
    text = THINK_TAGS.sub("", text or "").strip()
    items = None
    for candidate in (text, *re.findall(r"```(?:json)?\s*(.*?)```", text, re.S)):
        try:
            items = json.loads(candidate)
            break
        except ValueError:
            continue
    if items is None:
        start, end = text.find("["), text.rfind("]")
        if start < 0 or end <= start:
            return None
        try:
            items = json.loads(text[start:end + 1])
        except ValueError:
            return None
    if isinstance(items, dict):
        items = items.get("facts") if isinstance(items.get("facts"), list) else [items]
    if not isinstance(items, list):
        return None
    out = []
    for item in items:
        if not isinstance(item, dict) or item.get("op", "add") not in ("add", "update", "end"):
            continue
        entry = {"op": item.get("op", "add"), "text": memory_mod.clean_line(item.get("text"), memory_mod.MAX_FACT_CHARS) or "",
                 "quote": memory_mod.clean_line(item.get("quote"), memory_mod.MAX_QUOTE_CHARS),
                 "kind": memory_mod.clean_line(item.get("kind"), 32) or "", "id": None}
        if isinstance(item.get("id"), int) and not isinstance(item["id"], bool):
            entry["id"] = item["id"]
        for key in ("valid_from", "valid_to"):
            try:
                entry[key] = memory_mod.parse_when(item.get(key))
            except (ValueError, TypeError, OverflowError):
                entry[key] = None
        if entry["op"] != "end" and not entry["text"]:
            continue
        out.append(entry)
        if len(out) >= MAX_PROPOSALS:
            break
    return out


class Extractor(threading.Thread):
    def __init__(self, app):
        super().__init__(name="memory", daemon=True)
        self.app = app
        self.memory = app.memory
        self.quiet = float(app.cfg.get("memory_quiet_seconds") or 0)
        self.poll = max(0.05, float(app.cfg.get("memory_poll_seconds") or 30))
        self.closing = threading.Event()
        self.nudge = threading.Event()
        self.lock = threading.Lock()
        self.asked = []  # chats the user asked to have looked at now
        self.job = None  # the request in progress
        self.current = None  # the chat it is about
        self.last = None  # {"chat", "at", "found", "error"} of the last look

    # ---- from other threads ----------------------------------------------------------------
    def close(self):
        self.closing.set()
        self.nudge.set()
        self.interrupt()

    def interrupt(self):
        """A reply begins: the request in progress, if any, makes way at once."""
        job = self.job
        if job is not None:
            job.stop()

    def ask(self, chat_id):
        """The user wants this conversation looked at now, quiet or not."""
        with self.lock:
            if chat_id not in self.asked:
                self.asked.append(chat_id)
        self.nudge.set()

    def state(self):
        with self.lock:
            return {"running": self.current, "asked": list(self.asked), "last": self.last}

    # ---- the loop --------------------------------------------------------------------------
    def run(self):
        while not self.closing.is_set():
            self.nudge.wait(self.poll)
            self.nudge.clear()
            if self.closing.is_set():
                return
            try:
                self.memory.index()
                self.tick()
            except Exception as exc:  # noqa: BLE001 - this thread must outlive any one conversation
                with self.lock:
                    self.last = {"chat": self.current, "at": time.time(), "found": 0,
                                 "error": f"Unexpected error: {type(exc).__name__}"}
                    self.current = None

    def tick(self):
        """Looks at one conversation, if one is due and the model is free."""
        with self.lock:
            asked = self.asked[0] if self.asked else None
        settings = self.memory.store.settings()
        if asked is None and not settings["extract"]:
            return
        chat_id = asked or self._due()
        if chat_id is None:
            return
        gens = self.app.gens
        if gens.get(chat_id) or gens.compact_state(chat_id)["running"]:
            return
        if not self._free(wake=bool(asked) or settings["extract_wake"], manual=bool(asked)):
            return
        chat = self.app.store.get_chat(chat_id)
        with self.lock:
            if asked and self.asked and self.asked[0] == asked:
                self.asked.pop(0)
            self.current = chat_id if chat else None
        if not chat:
            return
        found, error = 0, None
        try:
            found = self.look(chat)
        except Stopped:
            error = "Made way for a reply; it will be looked at again."
            if asked:
                self.ask(asked)
        except UpstreamError as exc:
            error = str(exc)
            self.memory.store.set_extraction(chat_id, self.memory.store.extraction(chat_id)["upto"], 0, error)
        finally:
            self.job = None
            with self.lock:
                self.current = None
                self.last = {"chat": chat_id, "at": time.time(), "found": found, "error": error}

    def _due(self):
        """The conversation that has waited longest among those with something new in them, or None."""
        store, now = self.memory.store, time.time()
        if now - self.app.gens.activity < self.quiet:
            return None  # somebody is using the model: a request now would push their conversation out of its cache
        if store.counts()["pending"] >= MAX_WAITING:
            return None
        seen, since = store.extractions(), store.extract_since()
        due = []
        for chat in self.app.store.list_chats():
            state = seen.get(chat["id"])
            if now - chat["updated"] < self.quiet or chat["updated"] < since:
                continue  # still going on, or from before proposing was turned on
            if state is not None:
                if state["error"] and state["tries"] < MAX_TRIES and chat["updated"] <= (state["at"] or 0):
                    if now - (state["at"] or 0) < RETRY_AFTER:
                        continue
                elif chat["updated"] <= (state["at"] or 0):
                    continue
            due.append((chat["updated"], chat["id"]))
        for _, chat_id in sorted(due):
            chat = self.app.store.get_chat(chat_id)
            if chat and self.memory.on_in(chat):
                return chat_id
            if chat:  # kept out of memory: nothing to do until it changes again
                store.set_extraction(chat_id, seen.get(chat_id, {}).get("upto", 0))
        return None

    def _free(self, wake, manual):
        """Whether the model can be asked now without being in anybody's way."""
        app = self.app
        if app.gens.busy() or app.model.is_switching():
            return False
        props = app.upstream.props(max_age=1.0)
        if props is None:
            return False  # the model is not running, and is not started for this
        if props.get("is_sleeping"):
            return wake  # asking would load it again
        try:
            status, slots = app.upstream.get_json("/slots")
        except OSError:
            return False
        if status == 200 and isinstance(slots, list) and any(slot.get("is_processing") for slot in slots if isinstance(slot, dict)):
            return False  # something else is being answered: a voice call, another program
        return True

    # ---- one conversation ------------------------------------------------------------------
    def look(self, chat):
        """Asks the model what in the new part of a conversation is worth remembering. Returns how many proposals
        were put in the queue."""
        app, store = self.app, self.memory.store
        chat_id = chat["id"]
        rows = app.store.list_messages(chat_id)
        state = store.extraction(chat_id)
        said = [m for m in rows if m["role"] == "user" and m["content"].strip()]
        new = [m for m in said if m["id"] > state["upto"]]
        last_id = rows[-1]["id"] if rows else state["upto"]
        if sum(len(m["content"].strip()) for m in new) < MIN_CHARS:
            store.set_extraction(chat_id, last_id)
            return 0

        job = Generation(app.gens, chat, None)
        self.job = job
        if self.closing.is_set() or app.gens.busy():
            raise Stopped()
        job._wake()
        groups, system, ratio, _ = job._history()
        tools = job._tools()
        messages = job._messages(groups)
        known = [row for row, _ in store.matches("\n".join(m["content"] for m in new))][:MAX_KNOWN]
        before = [m for m in said if m["id"] <= state["upto"]]
        after = " ".join(before[-1]["content"].split())[:80] if before else None
        ask = {"role": "user", "content": request_text(app.cfg, memory_mod.day(time.time()), known, after)}
        n_ctx = app.upstream.context_size()
        if n_ctx and job._size(messages + [ask], system, tools, ratio) + ROOM > n_ctx:
            # too long to ask about as it is: the oldest messages are left out
            fixed = (len(system) + _chars(ask) + len(json.dumps(tools or []))) / ratio
            messages, _ = fit_to_context(messages, n_ctx - ROOM - 256 - fixed, ratio)
        payload = job._request(messages + [ask], system, tools, ROOM)
        if tools:
            payload["tool_choice"] = "none"
        parts = []
        stats, _ = job._stream(payload, into=parts)
        items = parse("".join(parts))
        if items is None:
            raise UpstreamError("The model's answer held no list." if stats.get("finish") != "length"
                                else "The model ran out of room before it wrote its list.", "memory")

        shown = {fact["id"] for fact in known}
        texts = [(m, memory_mod.normal(m["content"])) for m in said]
        found = 0
        for item in items:
            if item["op"] != "add" and item["id"] not in shown:
                if item["op"] == "end":
                    continue  # refers to a fact it was not shown
                item["op"], item["id"] = "add", None
            quote = memory_mod.normal(item["quote"] or "")
            source = next((m for m, text in reversed(texts) if quote and quote in text), None)
            observed = (source or new[-1])["created"]
            if store.add_pending(item["op"], item["text"], item["kind"], item["valid_from"], item["valid_to"], item["id"],
                                 observed, chat_id, source["id"] if source else None, item["quote"], source is not None):
                found += 1
        store.set_extraction(chat_id, last_id, found)
        return found
