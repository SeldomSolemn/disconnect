"""Talking to llama-server.

A reply is produced by a worker thread here, not by the browser's request: the phone can lock, lose
signal or reload and the reply keeps being written and saved. Browsers follow along through
/events?after=N and can pick up from any point.
"""

import http.client
import json
import re
import socket
import sqlite3
import threading
import time
from urllib.parse import urlsplit

from . import compact as compact_mod
from .memory import with_recall
from .tools import MAX_OUT_CHARS, MAX_RESULT_CHARS, loosened

SAVE_EVERY = 3.0  # seconds between saves of a reply that is still being written
FIRST_BYTE_TIMEOUT = 3600  # a request can sit behind another one in the single slot for a long time
DEFAULT_CHARS_PER_TOKEN = 3.0
MAX_SEARCHES = 6  # web searches in one reply
SQUEEZED_CHARS = 400  # what is kept of an older tool result when a reply's own calls no longer fit
WRAP_UP = ("[From the app: there is no room left for more tool calls in this reply. "
           "Write your final answer now, from what you found above.]")
# Goes after a message that was spoken (voice mode), where the model reads it. It is stored with the message
# (messages.voice), so the same text is sent every time and the model's cache of the conversation stays valid;
# the system prompt is never changed for it.
VOICE_NOTE = ("[From the app: this message was spoken, and your reply is read aloud. Answer in a few short, plain "
              "sentences, as you would say them. No lists, tables, headings or code unless asked for.]")
THINK_TAGS = re.compile(r"</?think(?:ing)?>")  # tags the model sometimes writes into its answer
# When a reply with tools begins, this share of the window is kept free for its calls and their results: a
# conversation closer to the limit gets its notes before the reply starts rather than in the middle of it.
REPLY_ROOM = 0.125
# When messages have to be left out without notes, they go down to this share of the room, so that the next
# requests fit as they are and the model's cache of the conversation stays valid (see fit_to_context).
TRIM_TO = 0.75
# Tool calls of any kind in one reply, and the times the model is asked to go on, are held to the config's
# max_tool_calls: a stop for a model going in circles, set high enough for real work on a folder of files.


class UpstreamError(Exception):
    def __init__(self, message, kind="", data=None):
        super().__init__(message)
        self.kind = kind
        self.data = data or {}


class Stopped(Exception):
    pass


class Upstream:
    """Small client for the llama-server HTTP API."""

    def __init__(self, base_url):
        parts = urlsplit(base_url)
        if parts.scheme != "http" or not parts.hostname:
            raise SystemExit(f"upstream must look like http://127.0.0.1:8081, got {base_url!r}")
        self.host = parts.hostname
        self.port = parts.port or 80
        self._props = (0.0, None)
        self._lock = threading.Lock()

    def connect(self, timeout):
        return http.client.HTTPConnection(self.host, self.port, timeout=timeout)

    def get_json(self, path, timeout=2.0):
        """Returns (status, parsed body or None). Raises OSError when the server is not reachable."""
        conn = self.connect(timeout)
        try:
            conn.request("GET", path, headers={"Accept": "application/json"})
            resp = conn.getresponse()
            body = resp.read(4 * 1024 * 1024)
            try:
                return resp.status, json.loads(body)
            except ValueError:
                return resp.status, None
        finally:
            conn.close()

    def props(self, max_age=5.0):
        with self._lock:
            stamp, value = self._props
            if value is not None and time.monotonic() - stamp < max_age:
                return value
        try:
            status, body = self.get_json("/props")
        except (OSError, http.client.HTTPException):
            return None
        if status != 200 or not isinstance(body, dict):
            return None
        with self._lock:
            self._props = (time.monotonic(), body)
        return body

    def count_tokens(self, text, timeout=5.0):
        """How many tokens the model makes of a text. None when the server cannot say."""
        if not text:
            return 0
        conn = self.connect(timeout)
        try:
            conn.request("POST", "/tokenize", body=json.dumps({"content": text}).encode(),
                         headers={"Content-Type": "application/json"})
            resp = conn.getresponse()
            raw = resp.read(64 * 1024 * 1024)
            tokens = json.loads(raw).get("tokens") if resp.status == 200 else None
            return len(tokens) if isinstance(tokens, list) else None
        except (OSError, http.client.HTTPException, ValueError, AttributeError):
            return None
        finally:
            conn.close()

    def prompt_tokens(self, payload, timeout=5.0):
        """The exact size of a request's prompt: the server's own template, then its tokenizer.

        None when the server cannot say.
        """
        body = {key: payload[key] for key in ("messages", "tools", "reasoning_effort") if key in payload}
        conn = self.connect(timeout)
        try:
            conn.request("POST", "/apply-template", body=json.dumps(body).encode(),
                         headers={"Content-Type": "application/json"})
            resp = conn.getresponse()
            raw = resp.read(64 * 1024 * 1024)
            prompt = json.loads(raw).get("prompt") if resp.status == 200 else None
        except (OSError, http.client.HTTPException, ValueError, AttributeError):
            return None
        finally:
            conn.close()
        return self.count_tokens(prompt, timeout) if isinstance(prompt, str) and prompt else None

    def sleeping(self):
        """Whether llama-server has unloaded the model after being idle (--sleep-idle-seconds).

        /health and /props are answered without waking it; every other request loads the model again.
        """
        props = self.props(max_age=1.0)
        return bool(props and props.get("is_sleeping"))

    def wake(self, cancel=None, limit=600.0):
        """Has a sleeping llama-server load the model again; returns once it answers, or False."""
        deadline = time.monotonic() + limit
        try:
            while time.monotonic() < deadline and not (cancel is not None and cancel.is_set()):
                if self.count_tokens("wake", timeout=1.5) is not None:  # the first try starts the loading
                    return True
            return False
        finally:
            self.forget_props()

    def forget_props(self):
        with self._lock:
            self._props = (0.0, None)

    def context_size(self):
        props = self.props()
        try:
            return int(props["default_generation_settings"]["n_ctx"])
        except (TypeError, KeyError, ValueError):
            return None


def with_attachments(content, attachments):
    """The text the model reads for a message: each attached file as a named block, then the message."""
    parts = []
    for item in attachments or ():
        text = item.get("text", "").rstrip("\n")
        fence = "```"
        while fence in text:
            fence += "`"
        parts.append(f"Attached file: {item.get('name', 'file')}\n{fence}\n{text}\n{fence}")
    if content.strip():
        parts.append(content)
    return "\n\n".join(parts)


def fit_to_context(messages, budget_tokens, chars_per_token, start=None, target=None):
    """Drop the oldest messages until the estimate fits.

    The latest user message and all that follows it (the reply's own tool calls and their results) are
    never dropped: a tool loop that loses its question starts over at every step. A tool-call turn that is
    dropped takes its results with it, and the history never starts with the model's half of an exchange.

    start: the first message kept the last time messages were left out. When it is still there, everything
    before it goes first, so the front of what is sent stays the same from one request to the next (llama-server
    reads a prompt again from where it first differs). target: when more has to go, drop down to this many
    tokens instead of to just under the budget, so this happens seldom rather than at every request.

    Returns (kept, number_dropped).
    """
    def cost(message):
        return _chars(message) / chars_per_token + 8

    last_user = max((i for i, m in enumerate(messages) if m.get("role") == "user"), default=len(messages) - 1)
    head, tail = list(messages[:max(0, last_user)]), list(messages[max(0, last_user):])
    total = sum(cost(m) for m in head) + sum(cost(m) for m in tail)
    dropped = 0
    cut = next((i for i, m in enumerate(head) if m == start), 0) if start is not None else 0
    if cut and head[cut].get("role") not in ("assistant", "tool"):
        total -= sum(cost(m) for m in head[:cut])
        dropped, head = cut, head[cut:]
    if total > budget_tokens and target is not None:
        budget_tokens = min(budget_tokens, target)
    while head and total > budget_tokens:
        total -= cost(head.pop(0))
        dropped += 1
        # do not start the history with the model's half of an exchange
        while head and head[0]["role"] in ("assistant", "tool"):
            total -= cost(head.pop(0))
            dropped += 1
    return head + tail, dropped


def _chars(message):
    calls = message.get("tool_calls")
    return (len(message.get("content") or "") + len(message.get("reasoning_content") or "")
            + (len(json.dumps(calls)) if calls else 0))


def _call_message(said, calls, thought=""):
    """The model's turn in which it called tools. calls: the stored calls of one round."""
    # (a call stored before there were other tools than web search has only its query)
    message = {"role": "assistant", "content": said, "tool_calls": [
        {"id": call["id"], "type": "function", "function": {
            "name": call.get("fn") or "web_search",
            "arguments": call.get("args") or json.dumps({"query": call.get("query") or ""}, ensure_ascii=False)}}
        for call in calls
    ]}
    if thought:  # this reply's own thinking: the template keeps it within the turn, so the plan carries over
        message["reasoning_content"] = thought
    return message


def clean_answer(text):
    return THINK_TAGS.sub("", text)


def with_voice_note(content, spoken):
    """A user's message as the model reads it: one that was spoken ends with VOICE_NOTE."""
    return f"{content}\n\n{VOICE_NOTE}" if spoken else content


def _squeeze(extras):
    """A reply's own calls cut down to make room: their thinking goes, their results keep only the start."""
    out = []
    for message in extras:
        message = dict(message)
        message.pop("reasoning_content", None)
        text = message.get("content") or ""
        if message.get("role") == "tool" and len(text) > SQUEEZED_CHARS:
            message["content"] = text[:SQUEEZED_CHARS].rstrip() + "\n[cut to save room]"
        out.append(message)
    return out


def with_searches(content, searches):
    """An earlier reply as the model wrote it: each round of tool calls with its results, then the rest."""
    out, at, index = [], 0, 0
    # (calls the model on the phone made while it wrote the reply there are shown, not given to this model)
    searches = [s for s in searches or () if not s.get("local")]
    while index < len(searches):
        group = [s for s in searches[index:] if s.get("round") == searches[index].get("round")]
        index += len(group)
        upto = max(at, min(len(content), int(group[0].get("at") or 0)))
        if "said" in group[0] or "thought" in group[0]:
            # stored with the step (_search_each): what the model was given of it while the reply was written,
            # so the next request starts with exactly what llama-server has already read
            out.append(_call_message(group[0].get("said") or "", group, group[0].get("thought") or ""))
        else:  # a reply stored before steps were kept
            out.append(_call_message(content[at:upto], group))
        out.extend({"role": "tool", "tool_call_id": s["id"], "content": s.get("text") or ""} for s in group)
        at = upto
    if content[at:].strip():
        out.append({"role": "assistant", "content": content[at:]})
    return out


def calls_view(calls):
    """What the app is shown of a reply's tool calls.

    Of a web search the terms and the sources, not the text the model read; of other calls the
    request ("detail": the code, the arguments) and the start of what came back ("out").
    """
    # (a call that was not allowed is listed too, with "not allowed" as its error)
    out = []
    for call in calls or ():
        view = {"query": call.get("query") or "", "results": call.get("results") or [], "error": call.get("error"),
                "kind": call.get("kind") or "web", "label": call.get("label") or "Web search"}
        for key in ("detail", "out"):
            if call.get(key):
                view[key] = call[key]
        out.append(view)
    return out


def _cut(text, limit):
    return text if len(text) <= limit else text[:limit].rstrip() + "\n[cut here]"


class Generation:
    def __init__(self, manager, chat, message_id, local=False, model=None):
        self.manager = manager
        self.want_model = model  # the model this reply asked for, or None for the one that runs
        self.local = local  # asked for from the terminal client: it can carry out calls on the user's own files
        self.chat_id = chat["id"]
        self.chat = chat
        self.message_id = message_id
        self.cond = threading.Condition()
        self.events = []
        self.content = []
        self.reasoning = []
        self.phase = "waiting"
        self.finished = False
        self.cancel = threading.Event()
        self.conn = None
        self.started = time.time()
        self.think_start = None
        self.think_end = None
        self.searches = []  # the tool calls of this reply, web searches among them
        self.asking = None  # the call the model wants to make and the user has not answered yet
        self.given = None  # what the app supplied with its answer
        self.answer = None
        self.table = {}  # the tools this reply may use: function name -> what it stands for
        self.files = []  # the text files attached in the chat, for code that is run
        self.loose = False  # the model server did not take the tools' parameters as given
        self.in_tool = False  # a call is being carried out right now
        self.steered = False  # a message is to cut in: end the reply at the next point where that loses nothing
        self.halted = False  # the user pressed stop
        # what stands in the answer, and all that is still added to it, stays the answer: no tool call can
        # move it to the thinking any more (the "final" event; a client that reads replies aloud waits for it)
        self.final = False
        self.waited = 0.0  # seconds spent waiting for answers and searches, which is not thinking time
        self.compaction = chat.get("compaction")  # notes in place of the older messages (compact.py)
        self.compacted = False  # in this reply
        self.no_compact = False  # it failed once in this reply: do not try again
        self.memory_used = None  # what this reply is given of the user's memory (_recall)

    # ---- what browsers see -----------------------------------------------------------------
    def emit(self, event):
        with self.cond:
            self.events.append(event)
            self.cond.notify_all()

    def snapshot(self):
        with self.cond:
            return {
                "seq": len(self.events),
                "content": clean_answer("".join(self.content)),
                "reasoning": "".join(self.reasoning),
                "phase": self.phase,
                "started": self.started,
                "searches": calls_view(self.searches),
                "asking": self._asking_view(),
                "final": self.final,
            }

    def events_after(self, seq, timeout):
        """Blocks until there is something after seq, the reply is finished, or the timeout passes."""
        with self.cond:
            if len(self.events) <= seq and not self.finished:
                self.cond.wait(timeout)
            return self.events[seq:], self.finished

    def wait_finished(self, timeout):
        deadline = time.monotonic() + timeout
        with self.cond:
            while not self.finished:
                left = deadline - time.monotonic()
                if left <= 0:
                    return False
                self.cond.wait(left)
            return True

    def _asking_view(self):
        return {key: value for key, value in self.asking.items() if key != "perm"} if self.asking else None

    def decide(self, index, allow, always=False, given=None):
        """The user's answer to the call the model asked for. None when nothing is waiting for it.

        Otherwise the permission that "always" set in this chat (to store with the chat), or "".
        `given` is what the app supplies for a call that needs something from the device (its position).
        """
        with self.cond:
            if self.asking is None or self.asking["i"] != index or self.answer is not None:
                return None
            self.answer, self.given = bool(allow), given
            perm = self.asking["perm"] if allow and always else ""
            if perm:
                tools = dict(self.chat.get("tools") or {}, **{perm: "allow"})
                self.chat = dict(self.chat, tools=tools)
            self.cond.notify_all()
            return perm

    def _mode(self, plan):
        modes = self.chat.get("tools") or {}
        return modes.get(plan.perm) or modes.get(plan.source) or "off"

    def _allowed(self, index, plan, shown, state="ask"):
        """Asks the user whether this call may be made and waits for the answer, however long it takes.

        With state "need" nothing is asked: the call is allowed already, and the reply waits for the app
        to supply what the call needs from the device. Returns (allowed, what the app supplied).
        """
        with self.cond:
            if plan.note:
                shown = dict(shown, note=plan.note)
            self.asking, self.answer, self.given = {"i": index, "q": plan.query, "perm": plan.perm, "state": state, **shown}, None, None
            self.phase = "asking"
            self.events.append({"t": "phase", "v": "asking"})
            self.events.append({"t": "s", "i": index, "q": plan.query, "state": state, **shown})
            self.cond.notify_all()
            while self.answer is None and not self.cancel.is_set():
                self.cond.wait(0.5)
            answer, given, self.asking = self.answer, self.given, None
        if self.cancel.is_set():
            raise Stopped()
        return bool(answer), given

    def steer(self):
        """A message is to cut in. The reply ends where it is, and counts as done; a call that is being
        carried out is finished first, so that what it did is not lost."""
        with self.cond:
            self.steered = True
            if self.in_tool:
                return
        self._interrupt()

    def stop(self):
        self.halted = True
        self._interrupt()

    def _interrupt(self):
        self.cancel.set()
        with self.cond:
            self.cond.notify_all()
        conn = self.conn
        if conn is not None and conn.sock is not None:
            try:
                conn.sock.shutdown(socket.SHUT_RDWR)  # wakes the worker out of a blocked read
            except OSError:
                pass

    # ---- worker ----------------------------------------------------------------------------
    def run(self):
        store = self.manager.store
        status, error, stats = "done", None, {}
        try:
            stats = self._generate()
            if stats.get("finish") == "length":
                error = "Stopped at the length limit. Send \"continue\" to carry on."
        except Stopped:
            status = "done" if self.steered and not self.halted else "stopped"
        except UpstreamError as exc:
            status, error = "error", str(exc)
        except Exception as exc:  # noqa: BLE001 - a worker must always close its message
            status, error = "error", f"Unexpected error: {type(exc).__name__}: {exc}"
        finally:
            content, reasoning = clean_answer("".join(self.content)), "".join(self.reasoning)
            stats = dict(stats or {})
            stats.setdefault("total_s", round(time.time() - self.started, 1))
            if self.think_start is not None:
                stats["think_s"] = round(max(0.0, (self.think_end or time.time()) - self.think_start - self.waited), 1)
            if self.steered and status == "done":
                stats["steered"] = True  # cut short by the message that follows it
            follows = False
            try:
                store.save_message(self.message_id, content, reasoning, status, error, stats)
                store.touch_chat(self.chat_id)
            finally:
                try:
                    # "next": a queued message was sent and its reply has begun
                    follows = self.manager.finished(self, status)
                finally:
                    with self.cond:
                        self.phase = status
                        self.events.append({"t": "end", "status": status, "error": error, "stats": stats, "next": follows})
                        self.finished = True
                        self.cond.notify_all()

    def _history(self):
        store, cfg = self.manager.store, self.manager.cfg
        rows = [m for m in store.list_messages(self.chat_id) if m["id"] != self.message_id]
        upto = (self.compaction or {}).get("upto", 0)
        groups = []  # (message id, role, the messages the model is given for it)
        self.files = [a for m in rows if m["role"] == "user" for a in m.get("attachments") or ()]
        for m in rows:
            if m["id"] <= upto:
                continue  # the notes stand in for it
            if m["role"] == "assistant" and m.get("searches"):
                groups.append((m["id"], "assistant", with_searches(m["content"], m["searches"])))
            elif m["role"] in ("user", "assistant") and (m["content"].strip() or m.get("attachments")):
                text = with_attachments(m["content"], m.get("attachments"))
                if m["role"] == "user":
                    text = with_voice_note(with_recall(text, m.get("memory")), m.get("voice"))
                groups.append((m["id"], m["role"], [{"role": m["role"], "content": text}]))
        # calibrate the size estimate with what the server counted last time
        ratio = DEFAULT_CHARS_PER_TOKEN
        for row in reversed(rows):
            st = row.get("stats") or {}
            if st.get("prompt_tokens", 0) >= 400 and st.get("prompt_chars"):
                ratio = min(5.0, max(2.0, 0.9 * st["prompt_chars"] / st["prompt_tokens"]))
                break
        system = self.chat.get("system_prompt")
        if system is None:
            system = store.get_setting("system_prompt", "")
        system = (system or "").strip()
        memory = getattr(self.manager, "memory", None)
        if memory is not None:
            system = memory.with_core(system, self.chat)  # the user's core block, after the instructions
        return groups, system, ratio, int(store.get_setting("max_output_tokens", cfg["max_output_tokens"]))

    def _messages(self, groups):
        head = [compact_mod.notes_message(self.compaction)] if self.compaction else []
        return head + [message for _, _, part in groups for message in part]

    def _tools(self):
        """The definitions of the tools that are on in this chat; None when there are none."""
        definitions, self.table = self.manager.tools.offered(self.chat.get("tools"), self.chat_id, self.files, self.local)
        return definitions or None

    def _request(self, messages, system, tools, max_tokens):
        payload = {
            "messages": ([{"role": "system", "content": system}] if system else []) + messages,
            "stream": True,
            "stream_options": {"include_usage": True},
            "max_tokens": max_tokens,
        }
        if tools:
            payload["tools"] = tools
        effort = self.chat.get("effort")
        fit = getattr(self.manager, "model_effort", None)
        if effort and fit is not None:
            effort = fit(effort)  # a level the running model does not have becomes one it has (model.py)
        if effort:
            payload["reasoning_effort"] = effort
        return payload

    def _size(self, messages, system, tools, ratio):
        """Tokens the prompt of a request takes: counted by the server, or estimated when it cannot."""
        exact = self.manager.upstream.prompt_tokens(self._request(messages, system, tools, 0))
        if exact is not None:
            return exact
        return int(len(system) / ratio + sum(_chars(m) / ratio + 8 for m in messages))

    @staticmethod
    def _budget(n_ctx, max_out):
        """The most a prompt may take: the window less the room kept for the reply."""
        return n_ctx - (min(max_out, n_ctx // 4) + 512)

    def _recall(self):
        """Memory's part in this reply (memory.py): the facts that go with the message being answered are chosen
        once and stored with it, and the clients are told what the reply is given."""
        memory = getattr(self.manager, "memory", None)
        if memory is None:
            return
        try:
            self.memory_used = memory.recall_for(self.manager.store, self.chat, self.message_id,
                                                 (self.compaction or {}).get("upto", 0))
        except sqlite3.Error:
            return  # a memory file that cannot be read: the reply is written without it
        if self.memory_used["core"] or self.memory_used["facts"]:
            self.emit({"t": "memory", **self.memory_used})

    def _generate(self):
        self._recall()
        groups, system, ratio, max_out = self._history()
        if not groups:
            raise UpstreamError("There is no message to answer.")
        tools = self._tools()
        self._wake()
        written = 0
        extras = []  # this reply's own searches and their results
        final = False  # no room for more calls: the model is asked for its answer, with tools off
        for round_no in range(max(1, int(self.manager.cfg.get("max_tool_calls") or 300))):
            groups, fits = self._make_room(groups, extras, system, tools, ratio, max_out, ahead=round_no == 0 and bool(tools))
            if extras and not fits:
                extras, fits, final = self._room_for_calls(groups, extras, system, tools, ratio, max_out)
            said_from = sum(len(piece) for piece in self.content)
            thought_from = sum(len(piece) for piece in self.reasoning)
            if final or not tools:
                self._final()  # no call can follow this round: what it writes is the answer from its first word
            stats, calls = self._round(self._messages(groups) + extras, system, ratio, max_out, tools, fits, final)
            written += stats.get("completion_tokens") or 0
            if final or not tools or not calls or stats.get("finish") == "length":
                self._final()  # the round ended without a call (or at the length limit): its text is the answer
                break
            said = self._set_aside(said_from)
            thought = "".join(self.reasoning)[thought_from:].strip()
            extras = extras + self._search(calls, round_no, said, thought)
            if self.steered:
                raise Stopped()
        else:
            raise UpstreamError("The model kept using tools without writing an answer.")
        if written:
            stats["completion_tokens"] = written
        stats["notes_upto"] = (self.compaction or {}).get("upto", 0)  # which notes these numbers were counted with
        if self.compacted:
            stats["compacted"] = True
        if self.memory_used and (self.memory_used["core"] or self.memory_used["facts"]):
            # which memories this reply was given: the core block's version, and the ids of the facts
            stats["memory"] = {"core": self.memory_used["core"], "facts": [f["id"] for f in self.memory_used["facts"]]}
        done = sum(1 for s in self.searches if not s.get("error") and s.get("kind", "web") == "web")
        if done:
            stats["searches"] = done
        done = sum(1 for s in self.searches if not s.get("error") and s.get("kind", "web") != "web")
        if done:
            stats["tools"] = done
        return stats

    def _final(self):
        """Tells the clients, once, that the answer as it stands and whatever is added to it is the final one.

        While tools are offered a round's text is provisional: if the round ends in calls, _set_aside() moves
        it to the thinking. So the event comes at the start of a round that has no tools, and otherwise at
        the end of the round that made no call. The app's voice mode speaks nothing before it.
        """
        with self.cond:
            if not self.final:
                self.final = True
                self.events.append({"t": "final"})
                self.cond.notify_all()

    def _set_aside(self, said_from):
        """What the model wrote along with its tool calls is a step, not the answer: it moves to the thinking
        (and stays in what the model is given of this reply). Returns it.

        A client that follows the reply has shown that text as part of the answer; the "answer" event gives
        it the answer as it now stands, in place of what it has shown.
        """
        with self.cond:
            text = "".join(self.content)
            said = clean_answer(text[said_from:]).strip()
            self.content = [text[:said_from]] if said_from else []
            if len(text) > said_from:
                self.events.append({"t": "answer", "d": text[:said_from]})
                self.cond.notify_all()
            if said:
                piece = ("\n\n" if self.reasoning and not self.reasoning[-1].endswith("\n\n") else "") + said + "\n\n"
                self.reasoning.append(piece)
                self.events.append({"t": "r", "d": piece})
                self.cond.notify_all()
        return said

    def _room_for_calls(self, groups, extras, system, tools, ratio, max_out):
        """Before a request, when this reply's own calls may have outgrown the window. Notes on older
        messages cannot make room for them, and dropping messages from the front loses the question, so
        the older results are cut down and the model is asked for its answer now.

        Returns (the reply's calls as they are to be sent, whether they are known to fit, final).
        """
        n_ctx = self.manager.upstream.context_size()
        if not n_ctx:
            return extras, False, False
        budget = self._budget(n_ctx, max_out)
        if self._size(self._messages(groups) + extras, system, tools, ratio) <= budget:
            return extras, True, False
        squeezed = _squeeze(extras)
        if squeezed and squeezed[-1].get("role") == "tool":
            squeezed[-1]["content"] = (squeezed[-1].get("content") or "") + "\n\n" + WRAP_UP
        fits = self._size(self._messages(groups) + squeezed, system, tools, ratio) <= budget
        return squeezed, fits, True

    def _search(self, calls, round_no, said, thought=""):
        """Carries out the tool calls the model made. Returns its request and the results as messages."""
        at = sum(len(piece) for piece in self.content)
        done = []
        began, thinking = time.time(), self.think_start is not None and self.think_end is None
        try:
            return self._search_each(calls, round_no, said, at, done, thought)
        finally:
            if thinking:
                self.waited += time.time() - began

    def _search_each(self, calls, round_no, said, at, done, thought=""):
        store, tools = self.manager.store, self.manager.tools
        ctx = {"chat_id": self.chat_id, "files": self.files, "cancel": self.cancel, "hold": self._hold,
               "location_detail": store.get_setting("location_detail", "place")}
        for call in calls:
            index = len(self.searches)
            plan = tools.plan(self.table, call["name"], call["arguments"], ctx)
            try:
                parsed = json.loads(call["arguments"] or "{}")
                args = json.dumps(parsed, ensure_ascii=False) if isinstance(parsed, dict) else "{}"
            except ValueError:
                args = "{}"
            entry = {"id": f"call_{index + 1}", "round": round_no, "at": at, "fn": str(call["name"])[:64], "args": args,
                     "kind": plan.kind, "label": plan.label, "query": plan.query, "detail": plan.detail, "results": []}
            if not done:  # the first call of a round keeps the step as the model is given it (with_searches)
                entry["said"], entry["thought"] = said, thought
            shown = {"kind": plan.kind, "label": plan.label}
            if plan.detail:
                shown["detail"] = plan.detail
            web = plan.kind == "web"
            not_done = "The search was not done" if web else "The call was not made"
            if plan.error:
                entry["error"] = plan.error
            elif web and sum(1 for s in self.searches if not s.get("error") and s.get("kind", "web") == "web") >= MAX_SEARCHES:
                entry["error"] = f"no more than {MAX_SEARCHES} searches in one reply"
            elif len(self.searches) >= max(1, int(self.manager.cfg.get("max_tool_calls") or 300)):
                entry["error"] = f"no more than {self.manager.cfg.get('max_tool_calls') or 300} tool calls in one reply"
            else:
                allowed, given = True, None
                if plan.device:  # the app has to supply something, asked or not
                    needs = dict(shown, needs=plan.device, exact=plan.exact, **({"call": plan.call} if plan.call else {}))
                    allowed, given = self._allowed(index, plan, needs,
                                                   "need" if self._mode(plan) == "allow" else "ask")
                elif plan.asks and self._mode(plan) != "allow":
                    allowed, given = self._allowed(index, plan, shown)
                if not allowed:
                    entry["error"] = "not allowed"
                    entry["text"] = f"{not_done}: the user did not allow it."
            if "error" not in entry:
                with self.cond:
                    if self.steered:
                        raise Stopped()
                    self.in_tool = True
                try:
                    self._set_phase("searching" if web else "running")
                    self.emit({"t": "s", "i": index, "q": plan.query, "state": "run", **shown})
                    result = plan.run(given) if plan.device else plan.run()
                finally:
                    with self.cond:
                        self.in_tool = False
                if result.get("stopped") or self.cancel.is_set():
                    raise Stopped()
                if result.get("error"):
                    entry["error"] = result["error"]
                if result.get("text"):
                    entry["text"] = _cut(result["text"], MAX_RESULT_CHARS)
                if result.get("out"):
                    entry["out"] = _cut(result["out"], MAX_OUT_CHARS)
                entry["results"] = result.get("results") or []
            if self.cancel.is_set():
                raise Stopped()
            if "text" not in entry:
                entry["text"] = f"{not_done}: {entry['error']}." if entry.get("error") else "(no output)"
            with self.cond:
                self.searches.append(entry)
                event = {"t": "s", "i": index, "q": plan.query, "state": "failed" if entry.get("error") else "done",
                         "results": entry["results"], "error": entry.get("error"), **shown}
                if entry.get("out"):
                    event["out"] = entry["out"]
                self.events.append(event)
                self.cond.notify_all()
            store.save_searches(self.message_id, self.searches)
            done.append(entry)
            if self.steered:
                break  # the message that cuts in comes before whatever else the model asked for
        # thinking after the calls starts on a new paragraph
        if self.reasoning and not self.reasoning[-1].endswith("\n\n"):
            with self.cond:
                self.reasoning.append("\n\n")
                self.events.append({"t": "r", "d": "\n\n"})
                self.cond.notify_all()
        return [_call_message(said, done, thought)] + [{"role": "tool", "tool_call_id": e["id"], "content": e["text"]} for e in done]

    # ---- compaction (compact.py says what and why) -------------------------------------------
    def _make_room(self, groups, extras, system, tools, ratio, max_out, ahead=False):
        """Before a request: if the conversation has outgrown the window, notes take the place of its older part.

        ahead: a reply with tools is about to begin; REPLY_ROOM of the window is to stay free for its calls, so
        that the notes are written now and not halfway through the reply.

        Returns the messages to send and whether they are known to fit as they are.
        """
        manager = self.manager
        n_ctx = manager.upstream.context_size()
        if self.no_compact or not n_ctx or not manager.auto_compact():
            return groups, False
        budget = self._budget(n_ctx, max_out)
        size = self._size(self._messages(groups) + extras, system, tools, ratio)
        if size <= budget - (int(n_ctx * REPLY_ROOM) if ahead else 0):
            return groups, True
        try:
            groups = self._compact(groups, extras, system, tools, ratio, n_ctx, budget, size)
            return groups, self.compaction["after"] <= budget
        except UpstreamError:
            self.no_compact = True  # the request then leaves out the oldest messages, as without compaction
            return groups, size <= budget

    def _compact(self, groups, extras, system, tools, ratio, n_ctx, budget, size, focus=None, force=False):
        """Has the model write notes on the older messages and stores them. Returns the messages that stay."""
        messages = self._messages(groups) + extras
        per_char = size / max(1, len(system) + sum(_chars(m) for m in messages))
        sizes = [sum(_chars(m) for m in part) * per_char for _, _, part in groups]
        extra = sum(_chars(m) for m in extras) * per_char
        split = compact_mod.split_point([role for _, role, _ in groups], sizes, extra, compact_mod.KEEP * budget, force)
        if split == 0:
            raise UpstreamError("There is nothing to write notes on yet.", "nothing")
        self._set_phase("compacting")
        began = time.time()
        old = self._messages(groups[:split])
        room = min(compact_mod.MAX_TOKENS, max(1024, n_ctx // 4))
        # the notes themselves: half of that room at most (the rest is for thinking), and an eighth of a prompt
        words = max(150, int(min(room // 2, budget // 8) * 0.6) // 50 * 50)
        ask = {"role": "user", "content": compact_mod.request_text(self.manager.cfg, bool(self.compaction), focus, words)}
        if size + len(ask["content"]) / 2 + 64 + room <= n_ctx:
            # the whole conversation as it was last sent, with the request added: llama-server has all of it
            # already and only writes (asking for notes on the older part alone made it read that part again)
            old = messages
        need = self._size(old + [ask], system, tools, ratio)
        if need + room > n_ctx:
            # the request for the notes has to fit as well: the oldest messages go, but never earlier notes
            fixed, rest = (old[:1], old[1:]) if self.compaction else ([], old)
            rest_tokens = sum(_chars(m) * per_char + 8 for m in rest)
            rest, _ = fit_to_context(rest, rest_tokens - 1.1 * (need + room - n_ctx), 1 / per_char)
            old = fixed + rest
        text = ""
        # the first request is the conversation as the model already has it, so nothing is read again;
        # should its thinking leave no room for the notes, a second one thinks less
        for effort in (None, "low"):
            payload = self._request(old + [ask], system, tools, room)
            if tools:
                payload["tool_choice"] = "none"
            if effort:
                payload["reasoning_effort"] = effort
            parts = []
            stats, _ = self._stream(payload, into=parts)
            text = "".join(parts).strip()
            if len(text) >= compact_mod.MIN_CHARS and stats.get("finish") != "length":
                break
        if len(text) < compact_mod.MIN_CHARS:
            raise UpstreamError("The model did not write usable notes.", "notes")
        if self.think_start is not None and self.think_end is None:
            self.waited += time.time() - began
        kept = groups[split:]
        self.compaction = {
            "upto": groups[split - 1][0],
            "text": text,
            "at": time.time(),
            "messages": (self.compaction or {}).get("messages", 0) + split,
            "before": size,
            "focus": focus or None,
            # how long the notes took, and how much of the request the model already had in its cache
            "took": round(time.time() - began, 1),
            "read": stats.get("prompt_tokens"),
            "cached": stats.get("cached_tokens"),
        }
        self.compaction["after"] = self._size(self._messages(kept) + extras, system, tools, ratio)
        self.compacted = True
        self.manager.store.set_compaction(self.chat_id, self.compaction)
        self.emit({"t": "compact", "v": compact_mod.view(self.compaction)})
        return kept

    def run_compact(self, focus):
        """The worker of a compaction the user asked for: there is no reply to write."""
        error = None
        try:
            groups, system, ratio, max_out = self._history()
            n_ctx = self.manager.upstream.context_size()
            if not n_ctx:
                raise UpstreamError("The model is not running.", "down")
            tools = self._tools()
            self._wake()
            size = self._size(self._messages(groups), system, tools, ratio)
            self._compact(groups, [], system, tools, ratio, n_ctx, self._budget(n_ctx, max_out), size, focus, force=True)
        except Stopped:
            error = "Stopped."
        except UpstreamError as exc:
            error = str(exc)
        except Exception as exc:  # noqa: BLE001 - the chat must not stay marked as busy
            error = f"Unexpected error: {type(exc).__name__}: {exc}"
        finally:
            with self.cond:
                self.finished = True
                self.cond.notify_all()
            self.manager.compact_finished(self, error)

    def _hold(self, conn):
        """Keeps the connection of a running search or call where stop() can reach it."""
        self.conn = conn

    def _round(self, messages, system, ratio, max_out, tools, fits=False, final=False):
        """One request to the model. Returns (stats, the tool calls it made).

        fits: the messages were measured and fit; otherwise an estimate decides what has to stay out.
        """
        upstream = self.manager.upstream
        n_ctx = upstream.context_size()
        shrink = 1.0
        before = (len(self.content), len(self.reasoning))
        for attempt in range(4):
            if tools and self.loose:
                tools = loosened(tools)
            kept, dropped = messages, 0
            if n_ctx and not (fits and attempt == 0):
                reserve = min(max_out, n_ctx // 4) + 512
                budget = (n_ctx - reserve) * shrink - len(system) / ratio
                marks = self.manager.trim_marks
                kept, dropped = fit_to_context(messages, budget, ratio, marks.get(self.chat_id), TRIM_TO * budget)
                if dropped and kept:
                    marks[self.chat_id] = kept[0]
            payload = self._request(kept, system, tools, max_out)
            payload["return_progress"] = True
            if final and tools:
                payload["tool_choice"] = "none"  # the last round of a reply out of room: the answer, no more calls
            payload_messages = payload["messages"]
            try:
                stats, calls = self._stream(payload)
            except UpstreamError as exc:
                text = str(exc).lower()
                too_long = exc.kind == "exceed_context_size_error" or ("context" in text and "exceed" in text)
                fresh = before == (len(self.content), len(self.reasoning))
                if too_long and attempt < 2 and len(kept) > 1 and fresh:
                    shrink *= 0.7
                    if not n_ctx:
                        n_ctx = int(exc.data.get("n_ctx") or 0) or None
                    continue
                if (tools and not self.loose and not too_long and fresh
                        and exc.kind not in ("down", "connection", "unavailable", "unavailable_error")):
                    # most likely the parameters of some tool, in a form the model server cannot work with:
                    # once more with every tool's parameters cut down to the basics
                    self.loose = True
                    continue
                raise
            stats["dropped"] = dropped
            stats["prompt_chars"] = sum(_chars(m) for m in payload_messages)
            if n_ctx:
                stats["n_ctx"] = n_ctx
            return stats, calls
        raise UpstreamError("The conversation does not fit in the model's context.")

    def _stream(self, payload, into=None):
        """into: a list that takes the text in place of the reply (for notes); nothing is shown or saved then."""
        if self.cancel.is_set():
            raise Stopped()
        conn = self.manager.upstream.connect(timeout=FIRST_BYTE_TIMEOUT)
        self.conn = conn
        try:
            return self._read_stream(conn, payload, into)
        except Stopped:
            raise
        except UpstreamError:
            if self.cancel.is_set():
                raise Stopped() from None
            raise
        except ConnectionRefusedError:
            raise UpstreamError("The model is not running.", "down") from None
        except (OSError, http.client.HTTPException) as exc:
            if self.cancel.is_set():
                raise Stopped() from None
            raise UpstreamError(f"Lost the connection to the model ({type(exc).__name__}).", "connection") from None
        finally:
            self.conn = None
            try:
                conn.close()
            except OSError:
                pass

    def _read_stream(self, conn, payload, into=None):
        store = self.manager.store
        body = json.dumps(payload).encode()
        conn.request(
            "POST",
            "/v1/chat/completions",
            body=body,
            headers={"Content-Type": "application/json", "Accept": "text/event-stream"},
        )
        resp = conn.getresponse()
        if resp.status != 200:
            raw = resp.read(256 * 1024)
            raise _error_from(raw, resp.status)

        stats = {}
        calls = {}
        wrote = False  # in this request; earlier rounds of the same reply do not count
        last_save = last_progress = time.monotonic()
        finish = None
        while True:
            if self.cancel.is_set():
                raise Stopped()
            line = resp.readline(4 * 1024 * 1024)
            if not line:
                if self.cancel.is_set():
                    raise Stopped()
                if finish is None:
                    raise UpstreamError("The model closed the connection before it finished.", "connection")
                break
            line = line.strip()
            if not line or line.startswith(b":"):
                continue
            if line.startswith(b"error:"):
                raise _error_from(line[6:].strip(), 500)
            if not line.startswith(b"data:"):
                continue
            data = line[5:].strip()
            if data == b"[DONE]":
                break
            try:
                chunk = json.loads(data)
            except ValueError:
                continue
            if "error" in chunk:
                raise _error_from(data, 500)

            now = time.monotonic()
            progress = chunk.get("prompt_progress")
            if progress and not wrote and into is None and now - last_progress > 0.25:
                last_progress = now
                self._set_phase("prompt")
                self.emit({"t": "p", "done": progress.get("processed"), "total": progress.get("total"),
                           "cache": progress.get("cache")})
            if chunk.get("timings"):
                t = chunk["timings"]
                if t.get("predicted_per_second"):
                    stats["tok_s"] = round(t["predicted_per_second"], 1)
                if t.get("prompt_per_second") and t.get("prompt_n", 0) >= 16:
                    stats["prompt_tok_s"] = round(t["prompt_per_second"])
            if chunk.get("usage"):
                u = chunk["usage"]
                stats["prompt_tokens"] = u.get("prompt_tokens")
                stats["completion_tokens"] = u.get("completion_tokens")
                cached = (u.get("prompt_tokens_details") or {}).get("cached_tokens")
                if cached is not None:
                    stats["cached_tokens"] = cached

            for choice in chunk.get("choices") or []:
                delta = choice.get("delta") or {}
                thought = delta.get("reasoning_content")
                text = delta.get("content")
                for part in delta.get("tool_calls") or []:
                    wrote = True
                    call = calls.setdefault(part.get("index", 0), {"name": "", "arguments": ""})
                    function = part.get("function") or {}
                    call["name"] += function.get("name") or ""
                    call["arguments"] += function.get("arguments") or ""
                if text and into is None and "<" in text:
                    text = THINK_TAGS.sub("", text) or None
                if thought or text:
                    wrote = True
                if into is not None:
                    if text:
                        into.append(text)
                    thought = text = None
                if thought:
                    if self.think_start is None:
                        self.think_start = time.time()
                        self._set_phase("thinking")
                    with self.cond:
                        self.reasoning.append(thought)
                        self.events.append({"t": "r", "d": thought})
                        self.cond.notify_all()
                if text:
                    if self.think_start is not None and self.think_end is None:
                        self.think_end = time.time()
                    self._set_phase("answering")
                    with self.cond:
                        self.content.append(text)
                        self.events.append({"t": "c", "d": text})
                        self.cond.notify_all()
                if choice.get("finish_reason"):
                    finish = choice["finish_reason"]

            if into is None and now - last_save > SAVE_EVERY:
                last_save = now
                store.save_message(self.message_id, "".join(self.content), "".join(self.reasoning), "generating")

        if finish:
            stats["finish"] = finish
        return stats, [calls[index] for index in sorted(calls)]

    def _wake(self):
        """A model that went to sleep is loaded again before anything is measured or asked of it.

        Before that: while the model is being switched, the reply waits for the switch (model.py), and a
        reply that asked for a model that is not running has the switch made first.
        """
        gate = getattr(self.manager, "model_gate", None)
        if gate is not None:
            error = gate(self.want_model, self.cancel, lambda: self._set_phase("switching"))
            if self.cancel.is_set():
                raise Stopped()
            if error:
                raise UpstreamError(error, "switching")
        upstream = self.manager.upstream
        if not upstream.sleeping():
            return
        self._set_phase("waking")
        upstream.wake(self.cancel)
        if self.cancel.is_set():
            raise Stopped()

    def _set_phase(self, phase):
        if self.phase != phase:
            with self.cond:
                self.phase = phase
                self.events.append({"t": "phase", "v": phase})
                self.cond.notify_all()


def _error_from(raw, status):
    message, kind, data = "", "", {}
    try:
        body = json.loads(raw)
        err = body.get("error", body) if isinstance(body, dict) else {}
        if isinstance(err, dict):
            message = str(err.get("message") or "")
            kind = str(err.get("type") or "")
            data = err
        else:
            message = str(err)
    except ValueError:
        message = raw.decode("utf-8", "replace")[:300] if isinstance(raw, bytes) else str(raw)[:300]
    if status == 503 and not kind:
        kind = "unavailable"
    if kind == "unavailable_error" or status == 503:
        message = "The model is still loading. Try again in a moment."
    return UpstreamError(message or f"The model answered with HTTP {status}.", kind, data)


class Generations:
    def __init__(self, store, upstream, cfg, tools):
        self.store = store
        self.upstream = upstream
        self.cfg = cfg
        self.tools = tools
        self.lock = threading.RLock()
        self.active = {}
        self.compacting = {}  # chat id -> the worker writing notes because the user asked for them
        self.compact_errors = {}  # chat id -> why the last such request did not work
        self.model_gate = None  # Model.gate, set by the app: replies wait for a switch of the model
        self.model_effort = None  # Model.effort, set by the app: the chat's thinking level as the running model takes it
        self.trim_marks = {}  # chat id -> the first message kept when messages last had to be left out
        self.memory = None  # memory.Memory, set by the app: the core block and the facts that go with a message
        self.on_start = None  # called when a reply begins: work done in idle time makes way (memory_worker.py)
        self.activity = time.time()  # when a reply last began or ended

    def auto_compact(self):
        return bool(self.store.get_setting("compact", True))

    def compact(self, chat, focus=None):
        """Starts writing notes on the older part of a chat. None when the chat is busy."""
        with self.lock:
            if chat["id"] in self.active or chat["id"] in self.compacting:
                return None
            job = Generation(self, chat, None)
            self.compacting[chat["id"]] = job
            self.compact_errors.pop(chat["id"], None)
        threading.Thread(target=job.run_compact, args=(focus,), name=f"compact-{chat['id']}", daemon=True).start()
        return job

    def compact_finished(self, job, error):
        with self.lock:
            if self.compacting.get(job.chat_id) is job:
                del self.compacting[job.chat_id]
            if error:
                self.compact_errors[job.chat_id] = error
        if not error:
            self.advance(job.chat_id)

    def compact_state(self, chat_id):
        with self.lock:
            return {"running": chat_id in self.compacting, "error": self.compact_errors.get(chat_id)}

    def get(self, chat_id):
        with self.lock:
            return self.active.get(chat_id)

    def start(self, chat, allow_search=False, local=False, model=None):
        """allow_search: the searches of this one reply need no asking (only in a chat set to "ask")."""
        if allow_search and chat.get("web_search") == "ask":
            chat = dict(chat, web_search="auto", tools=dict(chat.get("tools") or {}, web="allow"))
        with self.lock:
            if chat["id"] in self.active or chat["id"] in self.compacting:
                return None
            self.compact_errors.pop(chat["id"], None)
            message_id = self.store.add_message(chat["id"], "assistant", "", status="generating")
            gen = Generation(self, chat, message_id, local, model)
            self.active[chat["id"]] = gen
            self.activity = time.time()
        if self.on_start is not None:
            self.on_start()
        threading.Thread(target=gen.run, name=f"gen-{chat['id']}", daemon=True).start()
        return gen

    def finished(self, gen, status):
        """A reply ended. True when a queued message was sent after it and its reply has begun."""
        with self.lock:
            self.activity = time.time()
            if self.active.get(gen.chat_id) is gen:
                del self.active[gen.chat_id]
            if status != "done":
                # stopped or failed: what was queued waits until the user says to go on, and nothing cuts in any more
                self.store.set_steer(gen.chat_id, None, False)
                return False
            return self.advance(gen.chat_id)

    def advance(self, chat_id, queue_id=None):
        """Sends the next queued message of a chat (or the given one) if the chat is idle. True when it was."""
        with self.lock:
            if chat_id in self.active or chat_id in self.compacting:
                return False
            chat = self.store.get_chat(chat_id)
            item = self.store.take_queued(chat_id, queue_id) if chat else None
            if not item:
                return False
            self.store.add_message(chat_id, "user", item["content"], attachments=item["attachments"],
                                   voice=item.get("voice"))
            return bool(self.start(chat, allow_search=item["search"] == "allow"))

    def steer(self, chat_id):
        """Has the reply in progress make way for the message that cuts in. False when no reply is being written."""
        with self.lock:
            gen = self.active.get(chat_id)
        if gen:
            gen.steer()
        return bool(gen)

    def stop(self, chat_id):
        with self.lock:
            gen, job = self.active.get(chat_id), self.compacting.get(chat_id)
        for worker in (gen, job):
            if worker:
                worker.stop()
        return bool(gen or job)

    def stop_all(self, wait=5.0):
        with self.lock:
            gens = list(self.active.values()) + list(self.compacting.values())
        for gen in gens:
            gen.stop()
        deadline = time.monotonic() + wait
        for gen in gens:
            gen.wait_finished(max(0.0, deadline - time.monotonic()))

    def busy(self):
        with self.lock:
            return len(self.active) + len(self.compacting)
