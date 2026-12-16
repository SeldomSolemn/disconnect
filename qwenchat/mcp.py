"""Tool servers that speak MCP (Model Context Protocol), listed under "mcp_servers" in the config.

    "mcp_servers": {
        "files":  {"command": ["some-mcp-server", "--root", "/srv/notes"]},
        "wiki":   {"url": "http://127.0.0.1:9000/mcp"}
    }

A server is either a program started here and spoken to over its standard input and output, or an
address that takes MCP over HTTP. Further keys, all optional:

    "env": {"NAME": "value"}      added to the program's environment
    "cwd": "/path"                where the program is started
    "headers": {"Name": "value"}  sent with every HTTP request (a token, for instance)
    "tools": ["a", "b"]           offer the model only these of the server's tools
    "timeout": 120                seconds one call may take
    "remote": true                needed for an address that is not on this machine or a private
                                  network: what the model passes to such a server leaves your machines

Servers can only be added in the config file, never through the API: a program named here runs
with the gateway's own rights. Nothing is started until a chat uses the server or the app asks
which tools there are. A server gets what the model puts in a call and nothing else.

What is spoken: initialize, tools/list and tools/call, as JSON-RPC 2.0. No prompts, resources,
sampling or sign-in flows.
"""

import http.client
import ipaddress
import json
import os
import re
import shlex
import subprocess
import threading
import time
from urllib.parse import urlsplit

PROTOCOL = "2025-06-18"
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,31}")
START_TIMEOUT = 30
MAX_LINE = 16 * 1024 * 1024
MAX_TOOLS = 100
MAX_DESCRIPTION = 2000
KEYS = {"command", "url", "env", "cwd", "headers", "tools", "timeout", "remote"}


class McpError(Exception):
    pass


class Stopped(McpError):
    """The user stopped the reply while a call was running."""


class Refused(McpError):
    """The server answered, with an error: it is still there."""


class NotDelivered(McpError):
    """The request never reached a running server, so sending it again cannot do anything twice."""


def make(name, spec):
    """A server from its entry in the config. Raises SystemExit with what is wrong with the entry."""
    def bad(why):
        raise SystemExit(f"mcp_servers: {name!r}: {why}")

    if not isinstance(name, str) or not NAME.fullmatch(name):
        raise SystemExit(f"mcp_servers: {name!r} is not a usable name (letters, digits, - and _, at most 32)")
    if not isinstance(spec, dict):
        bad("must be an object")
    unknown = sorted(set(spec) - KEYS)
    if unknown:
        bad(f"unknown key(s): {', '.join(unknown)}")
    if ("command" in spec) == ("url" in spec):
        bad('needs either "command" or "url"')
    only = spec.get("tools")
    if only is not None and (not isinstance(only, list) or not all(isinstance(t, str) for t in only)):
        bad('"tools" must be a list of tool names')
    timeout = spec.get("timeout", 120)
    if not isinstance(timeout, int) or isinstance(timeout, bool) or not 1 <= timeout <= 3600:
        bad('"timeout" must be a number of seconds')
    for key in ("env", "headers"):
        value = spec.get(key, {})
        if not isinstance(value, dict) or not all(isinstance(k, str) and isinstance(v, str) for k, v in value.items()):
            bad(f'"{key}" must be an object of texts')
    if "command" in spec:
        command = spec["command"]
        if isinstance(command, str):
            command = shlex.split(command)
        if not isinstance(command, list) or not command or not all(isinstance(part, str) for part in command):
            bad('"command" must be a program and its arguments')
        return Stdio(name, command, spec.get("env", {}), spec.get("cwd"), only, timeout)
    parts = urlsplit(spec["url"]) if isinstance(spec["url"], str) else None
    if not parts or parts.scheme not in ("http", "https") or not parts.hostname:
        bad('"url" must be an http(s) address')
    if not _near(parts.hostname) and spec.get("remote") is not True:
        bad(f'{parts.hostname} is not on this machine or a private network. What the model passes to it would leave '
            'your machines; add "remote": true to the entry if that is what you want')
    return Http(name, parts, spec.get("headers", {}), only, timeout, None if _near(parts.hostname) else parts.hostname)


def _near(host):
    """Whether an address is this machine or a private network, judged without looking anything up."""
    if host == "localhost" or host.endswith(".localhost"):
        return True
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        return False
    return address.is_loopback or address.is_private or address.is_link_local


def result_text(result):
    """What a tool returned, as text for the model. Returns (text, whether the tool reported an error)."""
    parts = []
    for item in result.get("content") or []:
        if not isinstance(item, dict):
            continue
        kind = item.get("type")
        if kind == "text" and isinstance(item.get("text"), str):
            parts.append(item["text"])
        elif kind == "resource" and isinstance(item.get("resource"), dict):
            text = item["resource"].get("text")
            parts.append(text if isinstance(text, str) else f"[{item['resource'].get('uri', 'a resource')}: not text, left out]")
        elif kind == "resource_link":
            parts.append(f"[link: {item.get('uri', '')} {item.get('name', '')}]".replace("  ", " "))
        elif kind in ("image", "audio"):
            parts.append(f"[{kind} left out: only text is passed on]")
    text = "\n".join(part for part in parts if part).strip()
    if not text and result.get("structuredContent") is not None:
        text = json.dumps(result["structuredContent"], ensure_ascii=False)
    return text or "(no output)", bool(result.get("isError"))


class Server:
    outside = None  # the host a call's content goes to, when that is not one of your machines

    def __init__(self, name, only, timeout):
        self.name = name
        self.only = set(only) if only is not None else None
        self.timeout = timeout
        self.lock = threading.RLock()  # starting, and the list of tools
        self.started = False
        self.version = None
        self.error = None  # why the last start failed
        self.failed_at = 0.0
        self._tools = None
        self._ids = 0

    # ---- what the rest of the gateway uses --------------------------------------------------
    def tools(self):
        """[{"name", "description", "schema", "read_only"}]; starts the server when needed. Raises McpError."""
        with self.lock:
            self._ensure()
            if self._tools is None:
                self._tools = self._list()
            return self._tools

    def call(self, tool, arguments, cancel=None, hold=None):
        """Returns (text, is_error). Raises McpError when the call could not be made, Stopped when cancelled."""
        for attempt in (0, 1):
            with self.lock:
                self._ensure()
            try:
                result = self._request("tools/call", {"name": tool, "arguments": arguments}, self.timeout, cancel, hold)
                return result_text(result)
            except (Stopped, Refused):
                raise
            except McpError as exc:
                with self.lock:  # whatever went wrong, the next call starts it afresh
                    self._shut()
                    self.started = False
                if attempt or not isinstance(exc, NotDelivered):
                    raise

    def close(self):
        with self.lock:
            self._shut()
            self.started = False
            self._tools = None

    # ---- start ------------------------------------------------------------------------------
    def _ensure(self):
        if self.started and self._alive():
            return
        if self.error and time.monotonic() - self.failed_at < 15:
            raise McpError(self.error)  # do not start a broken server again for every request
        self._shut()
        self.started, self._tools, self.version = False, None, None
        try:
            self._open()
            answer = self._request("initialize", {
                "protocolVersion": PROTOCOL, "capabilities": {}, "clientInfo": {"name": "qwen-chat", "version": "1"},
            }, START_TIMEOUT)
            self.version = answer.get("protocolVersion") if isinstance(answer.get("protocolVersion"), str) else PROTOCOL
            self._notify("notifications/initialized")
        except McpError as exc:
            self._shut()
            self.error, self.failed_at = str(exc), time.monotonic()
            raise
        self.started, self.error = True, None

    def _list(self):
        found, cursor = [], None
        for _ in range(20):
            answer = self._request("tools/list", {"cursor": cursor} if cursor else {}, START_TIMEOUT)
            for tool in answer.get("tools") or []:
                if not isinstance(tool, dict) or not isinstance(tool.get("name"), str) or not tool["name"]:
                    continue
                if self.only is not None and tool["name"] not in self.only:
                    continue
                schema = tool.get("inputSchema")
                notes = tool.get("annotations") if isinstance(tool.get("annotations"), dict) else {}
                found.append({
                    "name": tool["name"],
                    "description": (tool.get("description") if isinstance(tool.get("description"), str) else "")[:MAX_DESCRIPTION],
                    "schema": schema if isinstance(schema, dict) else {"type": "object", "properties": {}},
                    "read_only": notes.get("readOnlyHint") is True,
                })
            cursor = answer.get("nextCursor")
            if not cursor or len(found) >= MAX_TOOLS:
                break
        return found[:MAX_TOOLS]

    def _next_id(self):
        with self.lock:
            self._ids += 1
            return self._ids

    def _from_server(self, message):
        """A request or a note the server sent on its own. Returns the answer to send, if it wants one."""
        method = message.get("method")
        if method == "notifications/tools/list_changed":
            self._tools = None
        if "id" not in message:
            return None
        if method == "ping":
            return {"jsonrpc": "2.0", "id": message["id"], "result": {}}
        return {"jsonrpc": "2.0", "id": message["id"], "error": {"code": -32601, "message": "not supported"}}

    @staticmethod
    def _unwrap(message):
        if "error" in message:
            error = message["error"]
            text = error.get("message") if isinstance(error, dict) else error
            raise Refused(" ".join(str(text).split())[:300] or "the server reported an error")
        result = message.get("result")
        return result if isinstance(result, dict) else {}


class Stdio(Server):
    """A program started here; one JSON message per line on its standard input and output."""

    def __init__(self, name, command, env, cwd, only, timeout):
        super().__init__(name, only, timeout)
        self.command, self.env, self.cwd = command, env, cwd
        self.proc = None
        self.waiting = {}  # request id -> [event, answer]
        self.write_lock = threading.Lock()
        self.said = []  # the last lines of its standard error, for when it does not start

    def _alive(self):
        return self.proc is not None and self.proc.poll() is None

    def _open(self):
        self.said = []
        try:
            self.proc = subprocess.Popen(self.command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                         stderr=subprocess.PIPE, env={**os.environ, **self.env}, cwd=self.cwd,
                                         start_new_session=True)
        except OSError as exc:
            self.proc = None
            raise McpError(f"{self.command[0]} could not be started ({exc.strerror or type(exc).__name__})") from None
        threading.Thread(target=self._read, args=(self.proc,), name=f"mcp-{self.name}", daemon=True).start()
        threading.Thread(target=self._read_errors, args=(self.proc,), daemon=True).start()

    def _shut(self):
        proc, self.proc = self.proc, None
        if proc is None:
            return
        for stream in (proc.stdin,):
            try:
                stream.close()
            except OSError:
                pass
        try:
            proc.wait(1)
        except subprocess.TimeoutExpired:
            proc.terminate()
            try:
                proc.wait(3)
            except subprocess.TimeoutExpired:
                proc.kill()

    def _read(self, proc):
        try:
            while True:
                line = proc.stdout.readline(MAX_LINE)
                if not line:
                    break
                try:
                    message = json.loads(line)
                except ValueError:
                    continue  # some servers print other things on standard output
                if not isinstance(message, dict):
                    continue
                if "method" in message:
                    answer = self._from_server(message)
                    if answer:
                        self._write(answer, proc)
                elif "id" in message:
                    waiter = self.waiting.get(message["id"])
                    if waiter:
                        waiter[1] = message
                        waiter[0].set()
        except (OSError, ValueError):
            pass
        for waiter in list(self.waiting.values()):  # it went away: nobody waits for nothing
            waiter[0].set()

    def _read_errors(self, proc):
        try:
            for line in proc.stderr:
                self.said = (self.said + [line.decode("utf-8", "replace").strip()])[-5:]
        except (OSError, ValueError):
            pass

    def _write(self, message, proc=None):
        proc = proc or self.proc
        if proc is None or proc.poll() is not None:
            raise NotDelivered(self._gone())
        try:
            with self.write_lock:
                proc.stdin.write(json.dumps(message, ensure_ascii=False).encode() + b"\n")
                proc.stdin.flush()
        except (OSError, ValueError):
            raise McpError(self._gone()) from None

    def _gone(self):
        last = next((line for line in reversed(self.said) if line), "")
        return f"the server {self.name!r} is not running" + (f" ({last[:200]})" if last else "")

    def _notify(self, method, params=None):
        self._write({"jsonrpc": "2.0", "method": method, **({"params": params} if params else {})})

    def _request(self, method, params, timeout, cancel=None, hold=None):
        request_id = self._next_id()
        waiter = [threading.Event(), None]
        self.waiting[request_id] = waiter
        try:
            self._write({"jsonrpc": "2.0", "id": request_id, "method": method, "params": params})
            deadline = time.monotonic() + timeout
            while not waiter[0].wait(0.2):
                if cancel is not None and cancel.is_set():
                    try:
                        self._notify("notifications/cancelled", {"requestId": request_id, "reason": "stopped by the user"})
                    except McpError:
                        pass
                    raise Stopped("stopped")
                if time.monotonic() > deadline:
                    raise McpError(f"the server {self.name!r} did not answer within {timeout} seconds")
            if waiter[1] is None:
                raise McpError(self._gone())
            return self._unwrap(waiter[1])
        finally:
            self.waiting.pop(request_id, None)


class Http(Server):
    """An address that takes MCP over HTTP: every message is a POST, the answer is JSON or an event stream."""

    def __init__(self, name, parts, headers, only, timeout, outside):
        super().__init__(name, only, timeout)
        self.scheme, self.host, self.port = parts.scheme, parts.hostname, parts.port
        self.path = (parts.path or "/") + ("?" + parts.query if parts.query else "")
        self.headers = headers
        self.outside = outside
        self.session = None

    def _alive(self):
        return True

    def _open(self):
        self.session = None

    def _shut(self):
        self.session = None

    def _notify(self, method, params=None):
        self._post({"jsonrpc": "2.0", "method": method, **({"params": params} if params else {})}, START_TIMEOUT)

    def _request(self, method, params, timeout, cancel=None, hold=None):
        request_id = self._next_id()
        answer = self._post({"jsonrpc": "2.0", "id": request_id, "method": method, "params": params}, timeout, cancel,
                            hold, request_id)
        if answer is None:
            raise McpError(f"the server {self.name!r} sent no answer")
        return self._unwrap(answer)

    def _post(self, message, timeout, cancel=None, hold=None, want=None):
        maker = http.client.HTTPSConnection if self.scheme == "https" else http.client.HTTPConnection
        conn = maker(self.host, self.port, timeout=timeout)
        headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream",
                   "User-Agent": "qwen-chat", **self.headers}
        if self.session:
            headers["Mcp-Session-Id"] = self.session
        if self.version:
            headers["MCP-Protocol-Version"] = self.version
        if hold:
            hold(conn)
        try:
            conn.request("POST", self.path, body=json.dumps(message, ensure_ascii=False).encode(), headers=headers)
            resp = conn.getresponse()
            session = resp.getheader("Mcp-Session-Id")
            if session and len(session) <= 512:
                self.session = session
            if resp.status == 202 or (want is None and resp.status in (200, 204)):
                return None
            if resp.status == 404 and "Mcp-Session-Id" in headers:
                raise NotDelivered(f"the server {self.name!r} no longer knows this session")
            if resp.status != 200:
                raise McpError(f"the server {self.name!r} answered with HTTP {resp.status}")
            if (resp.getheader("Content-Type") or "").split(";")[0].strip().lower() == "text/event-stream":
                return self._from_stream(resp, want)
            return self._pick([resp.read(MAX_LINE)], want)
        except McpError:
            raise
        except (OSError, http.client.HTTPException) as exc:
            if cancel is not None and cancel.is_set():
                raise Stopped("stopped") from None
            if isinstance(exc, TimeoutError):
                raise McpError(f"the server {self.name!r} did not answer within {timeout} seconds") from None
            raise McpError(f"the server {self.name!r} could not be reached ({type(exc).__name__})") from None
        finally:
            if hold:
                hold(None)
            try:
                conn.close()
            except OSError:
                pass

    def _from_stream(self, resp, want):
        data, read = [], 0
        while True:
            line = resp.readline(MAX_LINE)
            read += len(line)
            if not line or read > 4 * MAX_LINE:
                return self._pick(["\n".join(data).encode()] if data else [], want)
            line = line.decode("utf-8", "replace").rstrip("\r\n")
            if line.startswith("data:"):
                data.append(line[5:].lstrip())
            elif not line and data:
                found = self._pick(["\n".join(data).encode()], want)
                data = []
                if found is not None:
                    return found

    def _pick(self, bodies, want):
        """The answer to request `want` among what was received; anything else the server said is dealt with."""
        for raw in bodies:
            try:
                value = json.loads(raw)
            except ValueError:
                continue
            for message in value if isinstance(value, list) else [value]:
                if not isinstance(message, dict):
                    continue
                if "method" in message:
                    self._from_server(message)  # requests on this stream are not answered: none are supported
                elif message.get("id") == want and ("result" in message or "error" in message):
                    return message
        return None
