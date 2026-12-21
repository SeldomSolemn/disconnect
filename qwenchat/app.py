"""The HTTP side: static files, login, the JSON API and the event stream of a reply."""

import http.cookies
import json
import re
import signal
import sys
import threading
import time
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

from . import auth as auth_mod
from .auth import Auth
from .db import TOOL_MODES, WEB_MODES, Store
from . import context as context_mod
from .gen import Generations, Upstream, calls_view
from .model import Model
from .search import Search
from .tools import Tools

MAX_BODY = 4 * 1024 * 1024
MAX_MESSAGE_CHARS = 2_000_000  # a message together with its attached files
MAX_ATTACHMENTS = 20
MAX_PROMPTS = 100
MAX_PROMPT_CHARS = 20_000
MAX_QUEUED = 20  # messages that can wait in one chat for the reply in progress
PROMPT_NAME = re.compile(r"[a-z0-9][a-z0-9_-]{0,31}")
HEARTBEAT = 15.0

SECURITY_HEADERS = {
    "Content-Security-Policy": (
        "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; "
        "manifest-src 'self'; font-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'"
    ),
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "X-Frame-Options": "DENY",
    "X-Robots-Tag": "noindex, nofollow, noarchive",
    "Cross-Origin-Opener-Policy": "same-origin",
    "Cross-Origin-Resource-Policy": "same-origin",
    "Permissions-Policy": "camera=(), microphone=(), geolocation=()",
}

class HttpError(Exception):
    def __init__(self, status, message, **extra):
        super().__init__(message)
        self.status = status
        self.message = message
        self.extra = extra


class App:
    def __init__(self, cfg):
        self.cfg = cfg
        self.store = Store(cfg["data_dir"])
        self.auth = Auth(self.store, cfg)
        self.upstream = Upstream(cfg["upstream"])
        self.search = Search(cfg)
        self.tools = Tools(cfg, self.search)
        self.gens = Generations(self.store, self.upstream, cfg, self.tools)
        self.model = Model(cfg, self.upstream)
        self.gens.model_gate = self.model.gate
        self.gens.model_effort = self.model.effort

    def close(self):
        self.gens.stop_all()
        self.tools.close()


ROUTES = []


def route(method, pattern, public=False):
    def register(func):
        ROUTES.append((method, re.compile("^" + pattern + "$"), func, public))
        return func
    return register


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    timeout = 75  # seconds a connection may sit idle, or a write may block
    app = None

    # ---- plumbing --------------------------------------------------------------------------
    def version_string(self):
        return "chat"

    def log_message(self, fmt, *args):  # the access line is written by _log instead
        pass

    def _log(self, status):
        if self.url.path == "/healthz":
            return
        took = (time.monotonic() - self.t0) * 1000
        sys.stderr.write(f"{self.client_ip} {self.command} {self.url.path} {status} {took:.0f}ms\n")

    def do_GET(self):
        self._handle()

    def do_POST(self):
        self._handle()

    def do_PATCH(self):
        self._handle()

    def do_DELETE(self):
        self._handle()

    def do_HEAD(self):
        self.t0 = time.monotonic()
        self.url = urlsplit(self.path)
        self.client_ip = self.client_address[0]
        self._plain(405, "method not allowed")

    def _handle(self):
        self.t0 = time.monotonic()
        self.url = urlsplit(self.path)
        self.client_ip = self._client_ip()
        self.session = None
        self.status_sent = None
        try:
            self._dispatch()
        except HttpError as exc:
            self._json(exc.status, {"error": exc.message, **exc.extra})
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            self.close_connection = True
        except Exception:  # noqa: BLE001
            traceback.print_exc()
            self.close_connection = True
            if self.status_sent is None:
                try:
                    self._json(500, {"error": "Something went wrong in the gateway."})
                except OSError:
                    pass

    def _client_ip(self):
        peer = self.client_address[0]
        if self.app.cfg["trust_forwarded_for"] and peer in ("127.0.0.1", "::1"):
            forwarded = self.headers.get("X-Forwarded-For")
            if forwarded:
                last = forwarded.split(",")[-1].strip()
                if last and len(last) <= 64:
                    return last
        return peer

    def _dispatch(self):
        path = self.url.path
        if len(self.path) > 2048 or "\x00" in path or ".." in path:
            raise HttpError(400, "Bad request.")
        self.session = self._session()
        method = self.command

        if path.startswith("/api/") or path == "/healthz":
            for route_method, pattern, func, public in ROUTES:
                match = pattern.match(path)
                if not match:
                    continue
                if route_method != method:
                    continue
                if method != "GET":
                    self._check_same_origin()
                if not public and not self.session:
                    raise HttpError(401, "Sign in first.")
                func(self, *match.groups())
                return
            raise HttpError(404, "Not found.")

        # there are no pages: only the API, for the Android app and the terminal client
        self._plain(404, "not found")

    def _session(self):
        raw = self.headers.get("Cookie")
        if not raw:
            return None
        try:
            jar = http.cookies.SimpleCookie(raw)
        except http.cookies.CookieError:
            return None
        morsel = jar.get(self.app.auth.cookie_name)
        if morsel is None:
            return None
        return self.app.auth.session_for(morsel.value, self.client_ip)

    def _check_same_origin(self):
        """Requests that change something must come from this app's own page."""
        if self.headers.get("X-QC") != "1":
            raise HttpError(403, "Forbidden.")
        origin = self.headers.get("Origin")
        if origin and urlsplit(origin).netloc != (self.headers.get("Host") or ""):
            raise HttpError(403, "Forbidden.")
        site = self.headers.get("Sec-Fetch-Site")
        if site and site != "same-origin":
            raise HttpError(403, "Forbidden.")

    def _body(self):
        if self.headers.get("Transfer-Encoding"):
            raise HttpError(411, "Send a Content-Length.")
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            raise HttpError(400, "Bad request.") from None
        if length < 0 or length > MAX_BODY:
            self.close_connection = True
            raise HttpError(413, "That is too large to send.")
        if length == 0:
            return {}
        if (self.headers.get("Content-Type") or "").split(";")[0].strip().lower() != "application/json":
            raise HttpError(415, "Send JSON.")
        raw = self.rfile.read(length)
        try:
            data = json.loads(raw)
        except ValueError:
            raise HttpError(400, "Bad request.") from None
        if not isinstance(data, dict):
            raise HttpError(400, "Bad request.")
        return data

    def _start(self, status, headers):
        self.status_sent = status
        self.send_response(status)
        for key, value in SECURITY_HEADERS.items():
            self.send_header(key, value)
        for key, value in headers:
            self.send_header(key, value)
        self.end_headers()
        self._log(status)

    def _json(self, status, obj, headers=()):
        data = json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode()
        self._start(status, [("Content-Type", "application/json; charset=utf-8"), ("Content-Length", str(len(data))),
                             ("Cache-Control", "no-store"), *headers])
        self.wfile.write(data)

    def _plain(self, status, text):
        data = text.encode()
        self._start(status, [("Content-Type", "text/plain; charset=utf-8"), ("Content-Length", str(len(data))),
                             ("Cache-Control", "no-store")])
        self.wfile.write(data)

    # ---- helpers ---------------------------------------------------------------------------
    def _chat(self, chat_id):
        chat = self.app.store.get_chat(chat_id)
        if not chat:
            raise HttpError(404, "That chat does not exist any more.")
        return chat

    def _chat_view(self, chat):
        store, gens = self.app.store, self.app.gens
        messages = store.list_messages(chat["id"])
        gen = gens.get(chat["id"])
        live = None
        if gen:
            snap = gen.snapshot()
            live = {"message_id": gen.message_id, "seq": snap["seq"], "phase": snap["phase"], "started": snap["started"],
                    "asking": snap["asking"]}
            for message in messages:
                if message["id"] == gen.message_id:
                    message["content"], message["reasoning"] = snap["content"], snap["reasoning"]
                    message["status"] = "generating"
        for message in messages:
            # the app shows which files went along; their text stays on the server
            message["attachments"] = [{"name": a["name"], "chars": len(a["text"])} for a in message["attachments"]]
            # and of a web search the terms and the sources, not the text the model was given
            # (and of other tool calls the request and the start of what came back)
            message["searches"] = calls_view(message["searches"])
        # "compact": whether notes are being written at the user's request, or why that last failed
        # "queue": the messages waiting for the reply in progress to end, in the order they will be sent
        return {"chat": chat, "messages": messages, "live": live, "compact": gens.compact_state(chat["id"]),
                "queue": [self._queued_view(item) for item in store.list_queue(chat["id"])]}

    @staticmethod
    def _queued_view(item):
        return {"id": item["id"], "content": item["content"], "steer": item["steer"],
                "attachments": [{"name": a["name"], "chars": len(a["text"])} for a in item["attachments"]]}

    def _tool_modes(self, value, known_only=True):
        """Checks {source: mode} as sent by the app. With known_only, every source must exist on this server."""
        if not isinstance(value, dict) or len(value) > 200:
            raise HttpError(400, "Bad request.")
        tools = self.app.tools
        for key, mode in value.items():
            if mode not in TOOL_MODES or not isinstance(key, str) or len(key) > 240:
                raise HttpError(400, "A tool is off, ask or allow.")
            if mode != "off" and known_only and not tools.valid_key(key):
                raise HttpError(409, f"There is no {key!r} on this server.")
        return value

    @staticmethod
    def _attachments(value):
        """Checks the files sent along with a message: [{"name": ..., "text": ...}]."""
        if value is None:
            return []
        if not isinstance(value, list) or len(value) > MAX_ATTACHMENTS:
            raise HttpError(400, f"At most {MAX_ATTACHMENTS} files can go with one message.")
        out = []
        for item in value:
            name, text = (item.get("name"), item.get("text")) if isinstance(item, dict) else (None, None)
            if not isinstance(name, str) or not isinstance(text, str) or "\x00" in text:
                raise HttpError(400, "Only text files can be attached.")
            name = " ".join(name.replace("`", "'").split())[:200] or "file"
            if text.strip():
                out.append({"name": name, "text": text})
        return out

    @staticmethod
    def _prompts(value):
        """Checks the saved prompts: [{"name": ..., "text": ...}], names unique."""
        if not isinstance(value, list) or len(value) > MAX_PROMPTS:
            raise HttpError(400, f"At most {MAX_PROMPTS} prompts can be saved.")
        out, seen = [], set()
        for item in value:
            name, text = (item.get("name"), item.get("text")) if isinstance(item, dict) else (None, None)
            if not isinstance(name, str) or not PROMPT_NAME.fullmatch(name):
                raise HttpError(400, "A prompt's name is 1 to 32 lower-case letters, digits, - or _.")
            if not isinstance(text, str) or not text.strip() or len(text) > MAX_PROMPT_CHARS:
                raise HttpError(400, f"The prompt \"{name}\" is empty or too long.")
            if name in seen:
                raise HttpError(400, f"There are two prompts called \"{name}\".")
            seen.add(name)
            out.append({"name": name, "text": text})
        return sorted(out, key=lambda item: item["name"])

    # ---- routes: session -------------------------------------------------------------------
    @route("GET", "/healthz", public=True)
    def healthz(self):
        self._plain(200, "ok")

    @route("POST", "/api/login", public=True)
    def login(self):
        body = self._body()
        app = self.app
        if not app.auth.has_password():
            raise HttpError(503, "No password has been set on the server yet.")
        token, wait = app.auth.login(body.get("password"), self.client_ip, self.headers.get("User-Agent") or "")
        if not token:
            if wait:
                raise HttpError(429, f"Too many wrong tries. Wait {_duration(wait)}.", wait=wait)
            raise HttpError(401, "Wrong password.")
        self._json(200, {"ok": True}, headers=[("Set-Cookie", app.auth.cookie_header(token))])

    @route("POST", "/api/logout")
    def logout(self):
        self._body()
        self.app.store.delete_session(self.session["id"])
        self._json(200, {"ok": True}, headers=[("Set-Cookie", self.app.auth.clear_cookie_header())])

    @route("GET", "/api/me")
    def me(self):
        store, cfg = self.app.store, self.app.cfg
        self._json(200, {
            "app_name": cfg["app_name"],
            "session": self.session["id"],
            "settings": {
                "system_prompt": store.get_setting("system_prompt", ""),
                "max_output_tokens": store.get_setting("max_output_tokens", cfg["max_output_tokens"]),
                "prompts": store.get_setting("prompts", []),
                # when a conversation outgrows the window: notes on its older part (true), or leave the oldest out
                "compact": self.app.gens.auto_compact(),
                # the tools a new chat starts with: {source: "ask" | "allow"}; GET /api/tools lists the sources
                "tools_default": self._tools_default(),
                # what the model is told of the phone's position: "place" (nearest town, time zone) or "exact"
                "location_detail": store.get_setting("location_detail", "place"),
            },
            # whether chats can be given web search, and the service the search terms would go to
            "web_search": {"available": self.app.search.available, "service": self.app.search.service},
        })

    @staticmethod
    def _position(value):
        """A position as the app sends it, checked."""
        def number(key, low, high):
            v = value.get(key)
            return v if isinstance(v, (int, float)) and not isinstance(v, bool) and low <= v <= high else None

        if not isinstance(value, dict) or number("lat", -90, 90) is None or number("lon", -180, 180) is None:
            raise HttpError(400, "That position is not usable.")
        fix = {"lat": float(value["lat"]), "lon": float(value["lon"])}
        for key, high in (("accuracy", 1e7), ("age", 1e9)):
            if number(key, 0, high) is not None:
                fix[key] = float(value[key])
        if isinstance(value.get("zone"), str) and re.fullmatch(r"[A-Za-z0-9_+\-/]{1,64}", value["zone"]):
            fix["zone"] = value["zone"]
        return fix

    def _tools_default(self):
        """The stored choice, less what this server does not have (any more)."""
        stored, tools = self.app.store.get_setting("tools_default", {}), self.app.tools
        return {key: mode for key, mode in stored.items() if mode in ("ask", "allow") and tools.valid_key(key)}

    @route("GET", "/api/tools")
    def tools_list(self):
        """The sources of tools this server has, each with what it offers; the app's tool switches come from here.

        Asking starts the MCP servers that are not running yet, so this can take a moment the first time.
        ?client=terminal adds the sources only the terminal client can carry out (the files of its folder).
        """
        terminal = parse_qs(self.url.query).get("client") == ["terminal"]
        self._json(200, {"sources": self.app.tools.sources(terminal), "default": self._tools_default(),
                         "location_detail": self.app.store.get_setting("location_detail", "place")})

    @route("PATCH", "/api/settings")
    def settings(self):
        body, store = self._body(), self.app.store
        if "system_prompt" in body:
            value = body["system_prompt"]
            if not isinstance(value, str) or len(value) > 100_000:
                raise HttpError(400, "That system prompt is not usable.")
            store.set_setting("system_prompt", value)
        if "max_output_tokens" in body:
            value = body["max_output_tokens"]
            if not isinstance(value, int) or isinstance(value, bool) or not 256 <= value <= 131072:
                raise HttpError(400, "The reply limit must be between 256 and 131072 tokens.")
            store.set_setting("max_output_tokens", value)
        if "prompts" in body:
            store.set_setting("prompts", self._prompts(body["prompts"]))
        if "compact" in body:
            if not isinstance(body["compact"], bool):
                raise HttpError(400, "Bad request.")
            store.set_setting("compact", body["compact"])
        if "location_detail" in body:
            if body["location_detail"] not in ("place", "exact"):
                raise HttpError(400, "Bad request.")
            store.set_setting("location_detail", body["location_detail"])
        if "tools_default" in body:
            modes = self._tool_modes(body["tools_default"])
            store.set_setting("tools_default", {key: mode for key, mode in modes.items() if mode != "off"})
        self._json(200, {"ok": True, "prompts": store.get_setting("prompts", [])})

    @route("POST", "/api/password")
    def password(self):
        body, auth = self._body(), self.app.auth
        wait = auth.throttle.wait_time(self.client_ip)
        if wait:
            raise HttpError(429, f"Too many wrong tries. Wait {_duration(wait)}.", wait=wait)
        if not auth.check_password(body.get("current")):
            auth.throttle.fail(self.client_ip)
            raise HttpError(403, "The current password is wrong.")
        new = body.get("new")
        if not isinstance(new, str) or len(new) > 1024:
            raise HttpError(400, "That password is not usable.")
        try:
            auth.set_password(new)
        except ValueError as exc:
            raise HttpError(400, str(exc)) from None
        self.app.store.delete_other_sessions(self.session["id"])
        self._json(200, {"ok": True})

    @route("GET", "/api/sessions")
    def sessions(self):
        rows = self.app.store.list_sessions()
        for row in rows:
            row["current"] = row["id"] == self.session["id"]
        self._json(200, {"sessions": rows})

    @route("POST", "/api/sessions/revoke-others")
    def revoke_others(self):
        self._body()
        self.app.store.delete_other_sessions(self.session["id"])
        self._json(200, {"ok": True})

    # ---- routes: chats ---------------------------------------------------------------------
    @route("GET", "/api/chats")
    def chats(self):
        store, gens = self.app.store, self.app.gens
        rows = store.list_chats()
        for row in rows:
            row["live"] = gens.get(row["id"]) is not None
        self._json(200, {"chats": rows})

    @route("POST", "/api/chats")
    def chat_create(self):
        self._body()
        self._json(200, self._chat_view(self.app.store.create_chat(tools=self._tools_default())))

    @route("GET", "/api/chats/([A-Za-z0-9_-]{6,32})")
    def chat_get(self, chat_id):
        self._json(200, self._chat_view(self._chat(chat_id)))

    @route("PATCH", "/api/chats/([A-Za-z0-9_-]{6,32})")
    def chat_patch(self, chat_id):
        self._chat(chat_id)
        body, fields = self._body(), {}
        if "title" in body:
            if not isinstance(body["title"], str):
                raise HttpError(400, "Bad title.")
            fields["title"] = " ".join(body["title"].split())[:120]
        if "system_prompt" in body:
            value = body["system_prompt"]
            if value is not None and (not isinstance(value, str) or len(value) > 100_000):
                raise HttpError(400, "That system prompt is not usable.")
            fields["system_prompt"] = value
        if "effort" in body:
            value = body["effort"]
            if value is not None and (not isinstance(value, str) or not re.fullmatch(r"[a-z]{2,12}", value)):
                raise HttpError(400, "Unknown thinking level.")
            fields["effort"] = value
        if "web_search" in body:
            value = body["web_search"]
            if isinstance(value, bool):  # an older app: its "on" becomes the careful kind
                value = "ask" if value else "off"
            if value not in WEB_MODES:
                raise HttpError(400, "Web search is off, ask or auto.")
            if value != "off" and not self.app.search.available:
                raise HttpError(409, "Web search is turned off on this server.")
            fields["web_search"] = WEB_MODES.index(value)
        self.app.store.update_chat(chat_id, **fields)
        if "tools" in body:  # {source: "off" | "ask" | "allow"}; sources not named stay as they are
            self.app.store.set_tools(chat_id, self._tool_modes(body["tools"]))
        if "pinned" in body:
            if not isinstance(body["pinned"], bool):
                raise HttpError(400, "Bad request.")
            self.app.store.set_pinned(chat_id, body["pinned"])
        self._json(200, {"chat": self.app.store.get_chat(chat_id)})

    @route("DELETE", "/api/chats/([A-Za-z0-9_-]{6,32})")
    def chat_delete(self, chat_id):
        self._chat(chat_id)
        gen = self.app.gens.get(chat_id)
        self.app.gens.stop(chat_id)
        if gen:
            gen.wait_finished(5)  # give the worker a moment to close its message
        self.app.store.delete_chat(chat_id)
        self.app.tools.sandbox.forget(chat_id)
        self._json(200, {"ok": True})

    @route("POST", "/api/chats/([A-Za-z0-9_-]{6,32})/send")
    def chat_send(self, chat_id):
        """Add a message and start the reply.

        {"content": "..."}                      a new message at the end
        {"content": "...", "attachments": [{"name": "a.py", "text": "..."}]}   with text files
        {"content": "...", "replace_from": id}  edit: drop that message and all after it, then send;
                                                its files are kept unless "attachments" is given
        {"regenerate": true}                    drop the last reply and write it again
        "search": "allow" with any of these     in a chat whose web search is "ask": do not ask during
                                                this one reply (the user's message asked for the search)
        "skill": "name" with a new message      the instructions of that skill go along, as an attached file
        "when": "queue" with a new message      while a reply is being written: send this when it is done
        "when": "steer"                         while a reply is being written: end that reply where it is
                                                and answer this now (see Generation.steer)
        With "when", a chat that is idle takes the message as usual.
        """
        chat = self._chat(chat_id)
        body = self._body()
        store, gens = self.app.store, self.app.gens
        want_model = body.get("model")  # a model that is not running is switched to before the reply
        if want_model is not None and want_model not in self.app.model.by_id:
            raise HttpError(400, "There is no such model.")
        when = body.get("when")
        if when not in (None, "queue", "steer"):
            raise HttpError(400, "Bad request.")
        busy = bool(gens.get(chat_id)) or gens.compact_state(chat_id)["running"]
        if busy and when and not body.get("regenerate") and body.get("replace_from") is None:
            content, attachments = self._message(body)
            if len(store.list_queue(chat_id)) >= MAX_QUEUED:
                raise HttpError(409, f"{MAX_QUEUED} messages are already waiting in this chat.")
            store.add_queued(chat_id, content, attachments, "allow" if body.get("search") == "allow" else None,
                             steer=when == "steer")
            if when == "steer":
                gens.steer(chat_id)
            gens.advance(chat_id)  # the reply may have ended in the meantime
            self._json(200, self._chat_view(store.get_chat(chat_id)))
            return
        if gens.get(chat_id):
            raise HttpError(409, "A reply is still being written in this chat.")
        if gens.compact_state(chat_id)["running"]:
            raise HttpError(409, "The earlier messages are being summarised. Try again in a moment.")
        messages = store.list_messages(chat_id)

        if body.get("regenerate"):
            while messages and messages[-1]["role"] == "assistant":
                store.delete_messages_from(chat_id, messages.pop()["id"])
            if not messages:
                raise HttpError(400, "There is nothing to answer.")
        else:
            replace_from = body.get("replace_from")
            replaced = None
            if replace_from is not None:
                replaced = next((m for m in messages if m["id"] == replace_from and m["role"] == "user"), None)
                if replaced is None:
                    raise HttpError(404, "That message does not exist any more.")
            content, attachments = self._message(body, replaced["attachments"] if replaced else None)
            if replaced is not None:
                store.delete_messages_from(chat_id, replace_from)
                messages = [m for m in messages if m["id"] < replace_from]
                if chat["compaction"] and replace_from <= chat["compaction"]["upto"]:
                    # the notes cover messages that are gone now: back to the messages themselves
                    store.set_compaction(chat_id, None)
                    chat = store.get_chat(chat_id)
            store.add_message(chat_id, "user", content, attachments=attachments)
            if not chat["title"] and not messages:
                first_line = " ".join(content.split()) or ", ".join(a["name"] for a in attachments)
                store.update_chat(chat_id, title=first_line[:60] + ("…" if len(first_line) > 60 else ""))
                chat = store.get_chat(chat_id)

        if not gens.start(chat, allow_search=body.get("search") == "allow", local=body.get("local_files") is True,
                          model=want_model):
            raise HttpError(409, "A reply is still being written in this chat.")
        self._json(200, self._chat_view(store.get_chat(chat_id)))

    def _message(self, body, kept_files=None):
        """The text and the files of a message being sent. kept_files: those of the message it replaces."""
        content = body.get("content", "")
        if not isinstance(content, str):
            raise HttpError(400, "The message is empty.")
        attachments = self._attachments(body.get("attachments"))
        if kept_files is not None and "attachments" not in body:
            attachments = kept_files
        skill = body.get("skill")
        if skill is not None:
            text = self.app.tools.skills.body(skill)
            if text is None:
                raise HttpError(404, "There is no such skill.")
            attachments = [{"name": f"skill {skill}", "text": text}] + [a for a in attachments if a["name"] != f"skill {skill}"]
        if not content.strip() and not attachments:
            raise HttpError(400, "The message is empty.")
        if len(content) + sum(len(a["text"]) for a in attachments) > MAX_MESSAGE_CHARS:
            raise HttpError(413, "That message is too long.")
        return content, attachments

    @route("DELETE", "/api/chats/([A-Za-z0-9_-]{6,32})/queue/([0-9]{1,12})")
    def queue_remove(self, chat_id, queue_id):
        """Take a waiting message out of the queue. Its text comes back, for the app to put in the box again."""
        chat = self._chat(chat_id)
        item = self.app.store.take_queued(chat_id, int(queue_id))
        if not item:
            raise HttpError(404, "That message is not waiting any more.")
        self._json(200, {"content": item["content"], **self._chat_view(chat)})

    @route("POST", "/api/chats/([A-Za-z0-9_-]{6,32})/queue/([0-9]{1,12})/now")
    def queue_now(self, chat_id, queue_id):
        """Send a waiting message now: at once in an idle chat, cutting in on the reply in progress otherwise."""
        chat = self._chat(chat_id)
        self._body()
        store, gens = self.app.store, self.app.gens
        if not store.set_steer(chat_id, int(queue_id), True):
            raise HttpError(404, "That message is not waiting any more.")
        gens.steer(chat_id)
        gens.advance(chat_id, int(queue_id))
        self._json(200, self._chat_view(chat))

    @route("POST", "/api/chats/([A-Za-z0-9_-]{6,32})/(?:tool|search)")
    def chat_search(self, chat_id):
        """Answer the model's request to use a tool (/search is the older name, from when there was only web search).

        {"index": n, "allow": true}                  make this call
        {"index": n, "allow": true, "always": true}  and stop asking about this tool in this chat
        {"index": n, "allow": false}                 do not; the model is told and goes on without it

        A call that needs something from the device (the event says "needs": "location") gets it with the
        answer: "location": {"lat", "lon", "accuracy" (metres), "age" (seconds), "zone"}, or "problem": why
        the phone has no position to give. With "needs": "files" the event carries "call": {"name", "args"}; the
        terminal client carries it out in the folder it was opened in and answers with "result": the text for
        the model ("failed": true when it did not work). Such calls are only offered in a reply that was asked
        for with "local_files": true in the send.
        """
        self._chat(chat_id)
        body = self._body()
        index, allow = body.get("index"), body.get("allow")
        if not isinstance(index, int) or isinstance(index, bool) or not isinstance(allow, bool):
            raise HttpError(400, "Bad request.")
        always = allow and body.get("always") is True
        given = None
        if allow and "location" in body:
            given = {"location": self._position(body["location"])}
        elif allow and isinstance(body.get("result"), str):  # of a call on the user's files, carried out by the terminal client
            if len(body["result"]) > 400_000:
                raise HttpError(400, "That is too much text.")
            given = {"result": body["result"], "failed": body.get("failed") is True}
        elif allow and isinstance(body.get("problem"), str):
            given = {"problem": " ".join(body["problem"].split())[:200]}
        gen = self.app.gens.get(chat_id)
        perm = gen.decide(index, allow, always, given) if gen else None
        if perm is None:
            raise HttpError(409, "No call is waiting for an answer.")
        if perm:
            self.app.store.set_tools(chat_id, {perm: "allow"})
        self._json(200, {"chat": self.app.store.get_chat(chat_id)})

    @route("POST", "/api/chats/([A-Za-z0-9_-]{6,32})/compact")
    def chat_compact(self, chat_id):
        """Have the model write notes on the older part of the chat now; it is given those from then on.

        {}                  everything but the last exchange (more stays if that is little)
        {"focus": "..."}    what the notes should pay particular attention to
        Answers at once; "compact" in the chat's view says when it is done or why it failed.
        """
        chat = self._chat(chat_id)
        focus = self._body().get("focus")
        if focus is not None and (not isinstance(focus, str) or len(focus) > 2000):
            raise HttpError(400, "Bad request.")
        if not self.app.gens.compact(chat, (focus or "").strip() or None):
            raise HttpError(409, "This chat is busy. Try again when the reply is finished.")
        self._json(202, self._chat_view(chat))

    @route("DELETE", "/api/chats/([A-Za-z0-9_-]{6,32})/compact")
    def chat_uncompact(self, chat_id):
        """Drop the notes: the model is given the messages themselves again, as far as they fit."""
        self._chat(chat_id)
        gens = self.app.gens
        if gens.get(chat_id) or gens.compact_state(chat_id)["running"]:
            raise HttpError(409, "This chat is busy. Try again when the reply is finished.")
        self.app.store.set_compaction(chat_id, None)
        self._json(200, self._chat_view(self.app.store.get_chat(chat_id)))

    @route("GET", "/api/chats/([A-Za-z0-9_-]{6,32})/context")
    def chat_context(self, chat_id):
        """What takes up the model's context window in this chat, part by part."""
        chat = self._chat(chat_id)
        app = self.app
        writing = app.gens.get(chat_id) is not None
        out = context_mod.breakdown(app.store, app.upstream, app.cfg, chat, app.tools, writing)
        out["auto_compact"] = app.gens.auto_compact()
        self._json(200, out)

    @route("POST", "/api/chats/([A-Za-z0-9_-]{6,32})/stop")
    def chat_stop(self, chat_id):
        self._body()
        self._json(200, {"stopped": self.app.gens.stop(chat_id)})

    @route("GET", "/api/chats/([A-Za-z0-9_-]{6,32})/events")
    def chat_events(self, chat_id):
        """Server-sent events of the reply being written; ?after=N resumes after event N."""
        try:
            seq = max(0, int(parse_qs(self.url.query).get("after", ["0"])[0]))
        except ValueError:
            raise HttpError(400, "Bad request.") from None
        gen = self.app.gens.get(chat_id)
        self.close_connection = True
        self._start(200, [("Content-Type", "text/event-stream; charset=utf-8"), ("Cache-Control", "no-store"),
                          ("X-Accel-Buffering", "no"), ("Connection", "close")])
        if gen is None:
            self.wfile.write(b'data: {"t":"idle"}\n\n')
            self.wfile.flush()
            return
        while True:
            events, finished = gen.events_after(seq, HEARTBEAT)
            if events:
                out = []
                for event in events:
                    seq += 1
                    out.append(f"id: {seq}\ndata: {json.dumps(event, ensure_ascii=False, separators=(',', ':'))}\n\n")
                self.wfile.write("".join(out).encode())
            else:
                self.wfile.write(b": keep-alive\n\n")
            self.wfile.flush()
            if finished and not gen.events_after(seq, 0)[0]:
                return

    # ---- routes: model ---------------------------------------------------------------------
    @route("GET", "/api/status")
    def status(self):
        out = self.app.model.status(slots=parse_qs(self.url.query).get("busy") == ["1"])
        out["replies"] = self.app.gens.busy()
        self._json(200, out)

    @route("GET", "/api/models")
    def models(self):
        """The models to choose from, the one that runs, and the switch under way, if any."""
        st = self.app.model.status()
        self._json(200, {key: st.get(key) for key in
                         ("models", "model", "model_label", "mode", "state", "switching", "job", "servers", "vram",
                          "control")})

    @route("POST", "/api/model/start")
    def model_start(self):
        """{"mode": "everyday"} (older clients), {"model": "id"} or both. Whatever runs is stopped first."""
        body = self._body()
        self._model_action(lambda: self.app.model.start(body.get("mode"), replace=bool(body.get("replace")),
                                                        model=body.get("model")))

    @route("POST", "/api/model/switch")
    def model_switch(self):
        """{"model": "id"} and optionally "mode": stop what runs, start that, go back to it if that fails."""
        body = self._body()
        if not isinstance(body.get("model"), str):
            raise HttpError(400, "Name a model.")
        self._model_action(lambda: self.app.model.start(body.get("mode"), model=body["model"]))

    @route("POST", "/api/model/stop")
    def model_stop(self):
        self._body()
        self._model_action(self.app.model.stop)

    def _model_action(self, action):
        try:
            action()
        except PermissionError as exc:
            raise HttpError(403, str(exc)) from None
        except (ValueError, FileNotFoundError) as exc:
            raise HttpError(400, str(exc)) from None
        except RuntimeError as exc:
            raise HttpError(409, str(exc)) from None
        self._json(200, self.app.model.status())


def _duration(seconds):
    if seconds < 90:
        return f"{seconds} seconds"
    return f"{round(seconds / 60)} minutes"


class Server(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    request_queue_size = 64


def serve(cfg):
    app = App(cfg)
    if not app.auth.has_password():
        sys.stderr.write("No password is set yet, so nobody can sign in. Set one with: qwen-chat set-password\n")
    Handler.app = app
    server = Server((cfg["listen_host"], cfg["listen_port"]), Handler)

    def shutdown(*_):
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, shutdown)
    signal.signal(signal.SIGINT, shutdown)
    sys.stderr.write(f"listening on http://{cfg['listen_host']}:{cfg['listen_port']}  model: {cfg['upstream']}\n")
    try:
        server.serve_forever()
    finally:
        app.close()
        server.server_close()


__all__ = ["serve", "App", "auth_mod"]
