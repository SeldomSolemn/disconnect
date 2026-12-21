"""End-to-end tests of the gateway against the stand-in model server.

    python3 -m unittest discover -s tests -v
"""

import http.client
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PASSWORD = "correct horse battery"


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def wait_port(port, timeout=10):
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            socket.create_connection(("127.0.0.1", port), timeout=0.2).close()
            return
        except OSError:
            time.sleep(0.05)
    raise RuntimeError(f"nothing listening on {port}")


class Client:
    def __init__(self, port):
        self.port = port
        self.cookie = None

    def request(self, method, path, body=None, headers=None, csrf=True):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)
        hdrs = {"Host": f"127.0.0.1:{self.port}"}
        if self.cookie:
            hdrs["Cookie"] = self.cookie
        data = None
        if method != "GET":
            if csrf:
                hdrs["X-QC"] = "1"
            data = json.dumps(body if body is not None else {}).encode()
            hdrs["Content-Type"] = "application/json"
        hdrs.update(headers or {})
        conn.request(method, path, body=data, headers=hdrs)
        resp = conn.getresponse()
        raw = resp.read()
        conn.close()
        set_cookie = resp.getheader("Set-Cookie")
        if set_cookie and resp.status == 200:
            self.cookie = set_cookie.split(";")[0]
        try:
            parsed = json.loads(raw)
        except ValueError:
            parsed = raw.decode("utf-8", "replace")
        return resp, parsed

    def login(self, password=PASSWORD, **kw):
        return self.request("POST", "/api/login", {"password": password}, **kw)

    def events(self, chat_id, after=0, limit=None, timeout=60):
        """Yields events of the reply. Stops after `limit` events or at the end."""
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=timeout)
        conn.request("GET", f"/api/chats/{chat_id}/events?after={after}", headers={"Cookie": self.cookie})
        resp = conn.getresponse()
        assert resp.status == 200, resp.status
        count = 0
        try:
            while True:
                line = resp.readline()
                if not line:
                    return
                line = line.strip()
                if line.startswith(b"data:"):
                    event = json.loads(line[5:])
                    yield event
                    count += 1
                    if event["t"] in ("end", "idle") or (limit and count >= limit):
                        return
        finally:
            conn.close()

    def reply(self, chat_id, **send):
        resp, view = self.request("POST", f"/api/chats/{chat_id}/send", send)
        assert resp.status == 200, (resp.status, view)
        events = list(self.events(chat_id))
        return view, events


class Base:
    """Starts the stand-in model server and the gateway once per test class."""

    N_CTX = 32768
    EXTRA_ENV = {}

    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.fake_port, cls.port = free_port(), free_port()
        cls.env = dict(
            os.environ,
            QWEN_CHAT_CONFIG=str(Path(cls.tmp.name) / "none.json"),
            QWEN_CHAT_DATA_DIR=str(Path(cls.tmp.name) / "data"),
            QWEN_CHAT_LISTEN_PORT=str(cls.port),
            QWEN_CHAT_UPSTREAM=f"http://127.0.0.1:{cls.fake_port}",
            QWEN_CHAT_COOKIE_SECURE="0",
            QWEN_CHAT_MODEL_CONTROL="0",
            **cls.EXTRA_ENV,
        )
        subprocess.run(
            [sys.executable, "-m", "qwenchat", "set-password", "--stdin"],
            input=PASSWORD + "\n", text=True, cwd=ROOT, env=cls.env, check=True, capture_output=True,
        )
        cls.fake = subprocess.Popen([sys.executable, str(ROOT / "tests/fake_llama.py"), str(cls.fake_port),
                                     str(cls.N_CTX)], stdout=subprocess.DEVNULL)
        cls.gateway = subprocess.Popen([sys.executable, "-m", "qwenchat", "serve"], cwd=ROOT, env=cls.env,
                                       stderr=subprocess.DEVNULL)
        wait_port(cls.fake_port)
        wait_port(cls.port)

    @classmethod
    def tearDownClass(cls):
        for proc in (cls.gateway, cls.fake):
            proc.terminate()
            proc.wait(10)
        cls.tmp.cleanup()

    def client(self, signed_in=True):
        client = Client(self.port)
        if signed_in:
            resp, _ = client.login()
            self.assertEqual(resp.status, 200)
        return client

    def new_chat(self, client):
        resp, view = client.request("POST", "/api/chats")
        self.assertEqual(resp.status, 200)
        return view["chat"]["id"]

    def upstream_requests(self):
        conn = http.client.HTTPConnection("127.0.0.1", self.fake_port, timeout=5)
        conn.request("GET", "/_requests")
        data = json.loads(conn.getresponse().read())
        conn.close()
        return data


class GatewayTest(Base, unittest.TestCase):
    # ---- access ----------------------------------------------------------------------------
    def test_nothing_without_sign_in(self):
        c = self.client(signed_in=False)
        # there are no pages at all, signed in or not: only the API
        for path in ("/", "/app.js", "/style.css", "/index.html", "/login.html", "/login.css", "/manifest.webmanifest"):
            self.assertEqual(c.request("GET", path)[0].status, 404, path)
        for path in ("/api/chats", "/api/status", "/api/me", "/api/sessions"):
            self.assertEqual(c.request("GET", path)[0].status, 401, path)
        self.assertEqual(c.request("POST", "/api/chats")[0].status, 401)
        self.assertEqual(c.request("POST", "/api/model/start", {"mode": "short"})[0].status, 401)

    def test_security_headers_and_odd_paths(self):
        c = self.client()
        resp, _ = c.request("GET", "/api/me")
        self.assertIn("default-src 'none'", resp.getheader("Content-Security-Policy"))
        self.assertEqual(resp.getheader("X-Frame-Options"), "DENY")
        self.assertEqual(resp.getheader("X-Content-Type-Options"), "nosniff")
        self.assertEqual(resp.getheader("Cache-Control"), "no-store")
        for path in ("/", "/../qwenchat/app.py", "/%2e%2e/qwenchat/app.py", "/vendor/../../qwen-chat", "//etc/passwd"):
            self.assertIn(c.request("GET", path)[0].status, (400, 404), path)

    def test_wrong_password_and_lockout(self):
        c = self.client(signed_in=False)
        where = {"X-Forwarded-For": "203.0.113.9"}
        for _ in range(5):
            resp, body = c.login("wrong password 1", headers=where)
            self.assertEqual(resp.status, 401 if "Wrong" in body["error"] else 429)
        resp, body = c.login(PASSWORD, headers=where)  # even the right one is refused while locked
        self.assertEqual(resp.status, 429)
        self.assertGreater(body["wait"], 0)
        resp, _ = c.login(PASSWORD, headers={"X-Forwarded-For": "203.0.113.10"})  # another address is not affected
        self.assertEqual(resp.status, 200)

    def test_cookie_and_cross_site_requests(self):
        c = self.client(signed_in=False)
        resp, _ = c.login()
        cookie = resp.getheader("Set-Cookie")
        self.assertIn("HttpOnly", cookie)
        self.assertIn("SameSite=Strict", cookie)
        self.assertEqual(c.request("POST", "/api/chats", csrf=False)[0].status, 403)
        self.assertEqual(c.request("POST", "/api/chats", headers={"Origin": "https://evil.example"})[0].status, 403)
        self.assertEqual(c.request("POST", "/api/chats", headers={"Sec-Fetch-Site": "cross-site"})[0].status, 403)
        self.assertEqual(c.request("POST", "/api/login", {"password": PASSWORD}, csrf=False)[0].status, 403)
        ok = {"Origin": f"http://127.0.0.1:{self.port}", "Sec-Fetch-Site": "same-origin"}
        self.assertEqual(c.request("POST", "/api/chats", headers=ok)[0].status, 200)

    def test_sessions_and_sign_out(self):
        a, b = self.client(), self.client()
        resp, body = a.request("GET", "/api/sessions")
        self.assertGreaterEqual(len(body["sessions"]), 2)
        self.assertEqual(sum(1 for s in body["sessions"] if s["current"]), 1)
        a.request("POST", "/api/sessions/revoke-others")
        self.assertEqual(b.request("GET", "/api/me")[0].status, 401)
        self.assertEqual(a.request("GET", "/api/me")[0].status, 200)
        a.request("POST", "/api/logout")
        self.assertEqual(a.request("GET", "/api/me")[0].status, 401)

    # ---- chatting --------------------------------------------------------------------------
    def test_reply_is_streamed_and_saved(self):
        c = self.client()
        chat = self.new_chat(c)
        view, events = c.reply(chat, content="hello there")
        self.assertEqual(view["live"]["phase"] in ("waiting", "prompt", "thinking", "answering"), True)
        text = "".join(e["d"] for e in events if e["t"] == "c")
        thought = "".join(e["d"] for e in events if e["t"] == "r")
        self.assertIn("You said: hello there", text)
        self.assertIn("Let me think", thought)
        end = events[-1]
        self.assertEqual(end["status"], "done")
        self.assertGreater(end["stats"]["completion_tokens"], 0)
        self.assertGreater(end["stats"]["tok_s"], 0)
        _, saved = c.request("GET", f"/api/chats/{chat}")
        self.assertIsNone(saved["live"])
        self.assertEqual([m["role"] for m in saved["messages"]], ["user", "assistant"])
        self.assertEqual(saved["messages"][1]["content"], text)
        self.assertEqual(saved["messages"][1]["reasoning"], thought)
        self.assertEqual(saved["chat"]["title"], "hello there")
        # the model gets the answer text of earlier turns but not the thinking
        c.reply(chat, content="second")
        sent = self.upstream_requests()[-1]["messages"]
        self.assertEqual([m["role"] for m in sent], ["user", "assistant", "user"])
        self.assertNotIn("Let me think", json.dumps(sent))

    def test_reply_survives_a_dropped_connection(self):
        c = self.client()
        chat = self.new_chat(c)
        resp, _ = c.request("POST", f"/api/chats/{chat}/send", {"content": "SLOW please"})
        self.assertEqual(resp.status, 200)
        first = list(c.events(chat, limit=40))  # then the connection is dropped
        self.assertEqual(len(first), 40)
        time.sleep(1.0)
        _, view = c.request("GET", f"/api/chats/{chat}")
        live = view["live"]
        self.assertIsNotNone(live)
        partial = view["messages"][-1]["content"]
        self.assertTrue(partial.startswith("word"))
        rest = list(c.events(chat, after=live["seq"]))
        self.assertEqual(rest[-1]["status"], "done")
        full = partial + "".join(e["d"] for e in rest if e["t"] == "c")
        self.assertEqual(full, "word " * 400)
        # a second browser that only asks for the end gets the complete text from storage
        _, saved = self.client().request("GET", f"/api/chats/{chat}")
        self.assertEqual(saved["messages"][-1]["content"], "word " * 400)
        self.assertEqual(c.request("POST", f"/api/chats/{chat}/send", {"content": "again"})[0].status, 200)
        list(c.events(chat))

    def test_stop(self):
        c = self.client()
        chat = self.new_chat(c)
        c.request("POST", f"/api/chats/{chat}/send", {"content": "LOOP"})
        seen = list(c.events(chat, limit=60))
        self.assertTrue(any(e["t"] == "c" for e in seen))
        self.assertEqual(c.request("POST", f"/api/chats/{chat}/send", {"content": "x"})[0].status, 409)
        resp, body = c.request("POST", f"/api/chats/{chat}/stop")
        self.assertTrue(body["stopped"])
        tail = list(c.events(chat, after=len(seen)))
        self.assertEqual(tail[-1]["status"], "stopped")
        _, saved = c.request("GET", f"/api/chats/{chat}")
        self.assertEqual(saved["messages"][-1]["status"], "stopped")
        self.assertIn("again", saved["messages"][-1]["content"])
        time.sleep(0.5)
        conn = http.client.HTTPConnection("127.0.0.1", self.fake_port, timeout=5)
        conn.request("GET", "/slots")
        self.assertFalse(json.loads(conn.getresponse().read())[0]["is_processing"])  # the model was told to stop
        conn.close()

    def test_regenerate_and_edit(self):
        c = self.client()
        chat = self.new_chat(c)
        c.reply(chat, content="one")
        c.reply(chat, content="two")
        _, view = c.request("GET", f"/api/chats/{chat}")
        self.assertEqual(len(view["messages"]), 4)
        c.reply(chat, regenerate=True)
        _, view = c.request("GET", f"/api/chats/{chat}")
        self.assertEqual([m["role"] for m in view["messages"]], ["user", "assistant", "user", "assistant"])
        first_user = view["messages"][0]["id"]
        c.reply(chat, content="one, edited", replace_from=first_user)
        _, view = c.request("GET", f"/api/chats/{chat}")
        self.assertEqual(len(view["messages"]), 2)
        self.assertIn("one, edited", view["messages"][1]["content"])

    def test_chat_settings_reach_the_model(self):
        c = self.client()
        chat = self.new_chat(c)
        resp, _ = c.request("PATCH", f"/api/chats/{chat}", {"effort": "low", "system_prompt": "Be brief.",
                                                           "title": "  My   title "})
        self.assertEqual(resp.status, 200)
        c.reply(chat, content="hi")
        sent = self.upstream_requests()[-1]
        self.assertEqual(sent["reasoning_effort"], "low")
        self.assertEqual(sent["messages"][0], {"role": "system", "content": "Be brief."})
        _, listing = c.request("GET", "/api/chats")
        self.assertIn("My title", [row["title"] for row in listing["chats"]])
        self.assertEqual(c.request("PATCH", f"/api/chats/{chat}", {"effort": "DROP TABLE"})[0].status, 400)
        self.assertEqual(c.request("DELETE", f"/api/chats/{chat}")[0].status, 200)
        self.assertEqual(c.request("GET", f"/api/chats/{chat}")[0].status, 404)

    def test_files_go_along_with_a_message(self):
        c = self.client()
        chat = self.new_chat(c)
        files = [{"name": "notes.txt", "text": "alpha\nbeta\n"}, {"name": "has `ticks`.md", "text": "```\ncode\n```"}]
        c.reply(chat, content="What is in these?", attachments=files)
        sent = self.upstream_requests()[-1]["messages"][-1]["content"]
        self.assertTrue(sent.startswith("Attached file: notes.txt\n```\nalpha\nbeta\n```\n\n"), sent)
        self.assertIn("Attached file: has 'ticks'.md\n````\n```\ncode\n```\n````", sent)
        self.assertTrue(sent.endswith("\n\nWhat is in these?"))
        _, view = c.request("GET", f"/api/chats/{chat}")
        first = view["messages"][0]
        self.assertEqual(first["content"], "What is in these?")
        self.assertEqual(first["attachments"], [{"name": "notes.txt", "chars": 11}, {"name": "has 'ticks'.md", "chars": 12}])
        self.assertEqual(view["messages"][1]["attachments"], [])
        # an edit keeps the files unless it says otherwise
        c.reply(chat, content="Shorter question", replace_from=first["id"])
        sent = self.upstream_requests()[-1]["messages"]
        self.assertEqual(len(sent), 1)
        self.assertIn("Attached file: notes.txt", sent[0]["content"])
        _, view = c.request("GET", f"/api/chats/{chat}")
        c.reply(chat, content="No files now", replace_from=view["messages"][0]["id"], attachments=[])
        self.assertEqual(self.upstream_requests()[-1]["messages"][0]["content"], "No files now")
        # a file alone is a message; the chat is named after it
        chat2 = self.new_chat(c)
        view, _ = c.reply(chat2, attachments=[{"name": "only.py", "text": "print(1)"}])
        self.assertEqual(view["chat"]["title"], "only.py")
        # refused: nothing at all, binary content, too many files, wrong shape
        send = f"/api/chats/{self.new_chat(c)}/send"
        self.assertEqual(c.request("POST", send, {"content": " ", "attachments": [{"name": "e", "text": " "}]})[0].status, 400)
        self.assertEqual(c.request("POST", send, {"content": "x", "attachments": [{"name": "b", "text": "a\x00b"}]})[0].status, 400)
        self.assertEqual(c.request("POST", send, {"content": "x", "attachments": [{"name": "n", "text": "t"}] * 21})[0].status, 400)
        self.assertEqual(c.request("POST", send, {"content": "x", "attachments": "notes.txt"})[0].status, 400)
        self.assertEqual(c.request("POST", send, {"content": "x", "attachments": [{"name": 1, "text": "t"}]})[0].status, 400)

    def test_web_search_is_off_unless_the_server_allows_it(self):
        client = self.client()
        _, me = client.request("GET", "/api/me")
        self.assertIs(me["web_search"]["available"], False)
        chat = self.new_chat(client)
        for value in ("ask", "auto", True):
            resp, body = client.request("PATCH", f"/api/chats/{chat}", {"web_search": value})
            self.assertEqual(resp.status, 409, body)
        _, view = client.reply(chat, content="SEARCH something")
        self.assertNotIn("tools", self.upstream_requests()[-1])

    def test_saved_prompts(self):
        c = self.client()
        self.assertEqual(c.request("GET", "/api/me")[1]["settings"]["prompts"], [])
        prompts = [{"name": "review", "text": "Review this code."}, {"name": "brief", "text": "Answer in one line."}]
        resp, body = c.request("PATCH", "/api/settings", {"prompts": prompts})
        self.assertEqual(resp.status, 200)
        self.assertEqual([p["name"] for p in body["prompts"]], ["brief", "review"])
        self.assertEqual(c.request("GET", "/api/me")[1]["settings"]["prompts"][1]["text"], "Review this code.")
        # saving other settings leaves them alone
        c.request("PATCH", "/api/settings", {"max_output_tokens": 4096})
        self.assertEqual(len(c.request("GET", "/api/me")[1]["settings"]["prompts"]), 2)
        for bad in ([{"name": "Has Space", "text": "x"}], [{"name": "a", "text": ""}], [{"name": "a", "text": "x"}] * 2,
                    [{"name": "a"}], "review", [{"name": "a", "text": "x" * 20001}]):
            self.assertEqual(c.request("PATCH", "/api/settings", {"prompts": bad})[0].status, 400, bad)
        self.assertEqual(c.request("PATCH", "/api/settings", {"prompts": []})[0].status, 200)

    def test_status(self):
        c = self.client()
        _, status = c.request("GET", "/api/status")
        self.assertEqual(status["state"], "ready")
        self.assertEqual(status["n_ctx"], self.N_CTX)
        self.assertEqual(status["mode"], "short")
        self.assertIn("xhigh", status["efforts"])
        self.assertFalse(status["control"])
        self.assertEqual(c.request("POST", "/api/model/start", {"mode": "short"})[0].status, 403)


class ContextTest(Base, unittest.TestCase):
    """What the app's context sheet is told."""

    def parts(self, ctx):
        return {p["part"]: p["tokens"] for p in ctx["parts"]}

    def test_an_empty_chat(self):
        c = self.client()
        chat = self.new_chat(c)
        resp, ctx = c.request("GET", f"/api/chats/{chat}/context")
        self.assertEqual(resp.status, 200)
        self.assertEqual((ctx["used"], ctx["parts"], ctx["left_out"]), (0, [], 0))
        self.assertGreater(ctx["n_ctx"], 0)
        self.assertGreater(ctx["reserve"], 0)
        self.assertEqual(c.request("GET", "/api/chats/nosuchchat/context")[0].status, 404)

    def test_parts_add_up_to_what_the_server_counted(self):
        c = self.client()
        chat = self.new_chat(c)
        c.request("PATCH", f"/api/chats/{chat}", {"system_prompt": "Answer briefly. " * 10})
        _, events = c.reply(chat, content="look at this " * 20, attachments=[{"name": "a.txt", "text": "y" * 900}])
        stats = events[-1]["stats"]
        _, ctx = c.request("GET", f"/api/chats/{chat}/context")
        parts = self.parts(ctx)
        self.assertTrue(ctx["exact"])
        self.assertEqual(sum(parts.values()), ctx["used"])
        self.assertGreaterEqual(ctx["used"], stats["prompt_tokens"] + stats["completion_tokens"])
        self.assertEqual(parts["instructions"], len(("Answer briefly. " * 10).strip()) // 3)
        self.assertEqual(parts["user"], len("look at this " * 20) // 3)
        self.assertGreaterEqual(parts["files"], 300)
        self.assertGreater(parts["replies"], 0)
        self.assertNotIn("tool", parts)
        self.assertNotIn("searches", parts)
        # a message that is waiting for its reply is counted, but nothing is called exact then
        c.request("POST", f"/api/chats/{chat}/send", {"content": "SLOW " + "z" * 300})
        _, during = c.request("GET", f"/api/chats/{chat}/context")
        self.assertFalse(during["exact"])
        self.assertGreater(self.parts(during)["user"], parts["user"] + 90)
        self.assertNotIn("thoughts", self.parts(during))
        c.request("POST", f"/api/chats/{chat}/stop")
        list(c.events(chat))


class CompactionTest(Base, unittest.TestCase):
    """A conversation that outgrows the window: the model writes notes on its older part."""

    N_CTX = 3000  # 1262 are kept for the reply, so a prompt may take 1738 tokens of three characters
    HEAD = "Notes on the earlier part of this conversation"

    def wait_compacted(self, c, chat):
        for _ in range(100):
            _, view = c.request("GET", f"/api/chats/{chat}")
            if not view["compact"]["running"]:
                return view
            time.sleep(0.05)
        self.fail("the notes were never finished")

    def test_notes_take_the_place_of_older_messages(self):
        c = self.client()
        self.assertTrue(c.request("GET", "/api/me")[1]["settings"]["compact"])
        chat = self.new_chat(c)
        compactions, phases = [], 0
        for i in range(12):
            _, events = c.reply(chat, content=f"message {i} " + "x" * 600)
            self.assertEqual(events[-1]["status"], "done", events[-1])
            self.assertEqual(events[-1]["stats"]["dropped"], 0)  # nothing is simply left out any more
            compactions += [e["v"] for e in events if e["t"] == "compact"]
            phases += sum(1 for e in events if e["t"] == "phase" and e["v"] == "compacting")
        # it happens, but not with every message: each time frees room for several more
        self.assertGreaterEqual(len(compactions), 2)
        self.assertLess(len(compactions), 6)
        self.assertEqual(phases, len(compactions))
        self.assertLess(compactions[0]["after"], compactions[0]["before"])
        self.assertGreater(compactions[1]["messages"], compactions[0]["messages"])
        _, view = c.request("GET", f"/api/chats/{chat}")
        self.assertEqual(view["chat"]["compaction"]["upto"], compactions[-1]["upto"])
        self.assertEqual(len(view["messages"]), 24)  # every message is still in the chat
        requests = self.upstream_requests()[-(12 + len(compactions)):]  # this test's own
        asked = [i for i, r in enumerate(requests) if r["messages"][-1]["content"].startswith("This conversation is getting")]
        self.assertEqual(len(asked), len(compactions))
        # the request for the notes is the beginning of the conversation exactly as the model was last
        # given it, then the question: the server has that beginning in its cache and reads nothing again
        first, before = requests[asked[0]], requests[asked[0] - 1]
        self.assertGreater(len(first["messages"]), 5)
        self.assertEqual(first["messages"][:-1], before["messages"][:len(first["messages"]) - 1])
        self.assertNotIn("return_progress", first)
        self.assertEqual(first.get("reasoning_effort"), before.get("reasoning_effort"))
        # later notes are written from the earlier ones, which the model is given first
        second = requests[asked[1]]
        self.assertTrue(second["messages"][0]["content"].startswith(self.HEAD))
        self.assertIn("notes from an earlier shortening", second["messages"][-1]["content"])
        self.assertIn("updated", view["chat"]["compaction"]["text"])
        # and the replies are written from the notes and the newest messages, which begin with one of the user's
        last = requests[-1]["messages"]
        self.assertTrue(last[0]["content"].startswith(self.HEAD + ", which was shortened"))
        self.assertEqual((last[1]["role"], last[-1]["role"]), ("user", "user"))
        self.assertIn("message 11", last[-1]["content"])
        self.assertLessEqual(sum(len(m["content"]) for m in last) // 3, 1738)
        _, ctx = c.request("GET", f"/api/chats/{chat}/context")
        parts = {p["part"]: p["tokens"] for p in ctx["parts"]}
        self.assertGreater(parts["notes"], 20)
        self.assertEqual((ctx["notes"], ctx["left_out"], ctx["auto_compact"]), (compactions[-1]["messages"], 0, True))
        self.assertLessEqual(ctx["used"], 3000)

    def test_notes_when_asked_for(self):
        c = self.client()
        chat = self.new_chat(c)
        c.reply(chat, content="one red")
        resp, _ = c.request("POST", f"/api/chats/{chat}/compact", {})
        self.assertEqual(resp.status, 202)
        self.assertEqual(self.wait_compacted(c, chat)["compact"]["error"], "There is nothing to write notes on yet.")
        c.reply(chat, content="two green")
        view, _ = c.reply(chat, content="three blue")
        ids = [m["id"] for m in view["messages"]]
        resp, view = c.request("POST", f"/api/chats/{chat}/compact", {"focus": "the colours"})
        self.assertEqual((resp.status, view["compact"]["running"]), (202, True))
        view = self.wait_compacted(c, chat)
        notes = view["chat"]["compaction"]
        self.assertIsNone(view["compact"]["error"])
        self.assertEqual((notes["upto"], notes["messages"], notes["focus"]), (ids[3], 4, "the colours"))
        self.assertIn("focus: the colours", notes["text"])
        _, ctx = c.request("GET", f"/api/chats/{chat}/context")
        self.assertEqual((ctx["notes"], ctx["can_compact"], ctx["exact"]), (4, False, False))
        c.reply(chat, content="four")
        sent = self.upstream_requests()[-1]["messages"]
        self.assertEqual([m["role"] for m in sent], ["user", "user", "assistant", "user"])
        self.assertTrue(sent[0]["content"].startswith(self.HEAD))
        self.assertEqual((sent[1]["content"], sent[3]["content"]), ("three blue", "four"))
        self.assertTrue(c.request("GET", f"/api/chats/{chat}/context")[1]["exact"])
        # the notes can be dropped again: the messages themselves are all still there
        resp, view = c.request("DELETE", f"/api/chats/{chat}/compact")
        self.assertEqual((resp.status, view["chat"]["compaction"]), (200, None))
        c.reply(chat, content="five")
        self.assertEqual(len(self.upstream_requests()[-1]["messages"]), 9)

    def test_notes_are_dropped_when_what_they_cover_is_edited(self):
        c = self.client()
        chat = self.new_chat(c)
        view = None
        for text in ("one", "two", "three"):
            view, _ = c.reply(chat, content=text)
        c.request("POST", f"/api/chats/{chat}/compact", {})
        self.assertIsNotNone(self.wait_compacted(c, chat)["chat"]["compaction"])
        # an edit after the notes leaves them alone, one before them does not
        c.reply(chat, content="three again", replace_from=view["messages"][4]["id"])
        _, now = c.request("GET", f"/api/chats/{chat}")
        self.assertIsNotNone(now["chat"]["compaction"])
        c.reply(chat, content="one again", replace_from=view["messages"][0]["id"])
        _, now = c.request("GET", f"/api/chats/{chat}")
        self.assertIsNone(now["chat"]["compaction"])
        self.assertEqual([m["content"] for m in self.upstream_requests()[-1]["messages"]], ["one again"])

    def test_a_chat_is_busy_while_its_notes_are_written(self):
        c = self.client()
        chat = self.new_chat(c)
        c.reply(chat, content="one")
        c.request("POST", f"/api/chats/{chat}/send", {"content": "SLOW two"})
        self.assertEqual(c.request("POST", f"/api/chats/{chat}/compact", {})[0].status, 409)
        self.assertEqual(c.request("DELETE", f"/api/chats/{chat}/compact")[0].status, 409)
        c.request("POST", f"/api/chats/{chat}/stop")
        list(c.events(chat))
        self.assertEqual(c.request("POST", f"/api/chats/{chat}/compact", {"focus": 5})[0].status, 400)

    def test_without_usable_notes_the_oldest_messages_are_left_out(self):
        c = self.client()
        chat = self.new_chat(c)
        events = []
        for i in range(5):
            _, events = c.reply(chat, content=f"NONOTES {i} " + "x" * 1500)
            self.assertEqual(events[-1]["status"], "done", events[-1])
        self.assertGreater(events[-1]["stats"]["dropped"], 0)
        self.assertIsNone(c.request("GET", f"/api/chats/{chat}")[1]["chat"]["compaction"])
        # it was tried twice for the last reply: as the conversation stands, then thinking less
        tries = [r for r in self.upstream_requests()[-3:] if r["messages"][-1]["content"].startswith("This conversation")]
        self.assertEqual([r.get("reasoning_effort") for r in tries], [None, "low"])


class SmallContextTest(Base, unittest.TestCase):
    """The same gateway in front of a model with a tiny context: old messages are left out, not an error."""

    N_CTX = 3000

    def test_old_messages_are_left_out(self):
        c = self.client()
        self.assertEqual(c.request("PATCH", "/api/settings", {"compact": False})[0].status, 200)
        self.assertFalse(c.request("GET", "/api/me")[1]["settings"]["compact"])
        chat = self.new_chat(c)
        dropped = 0
        for i in range(6):
            _, events = c.reply(chat, content=f"message {i} " + "x" * 2500)
            end = events[-1]
            self.assertEqual(end["status"], "done", end)
            dropped = end["stats"]["dropped"]
        self.assertGreater(dropped, 0)
        sent = self.upstream_requests()[-1]["messages"]
        self.assertIn("message 5", sent[-1]["content"])
        self.assertEqual(sent[0]["role"], "user")

    def test_context_counts_only_what_is_still_in_the_window(self):
        c = self.client()
        c.request("PATCH", "/api/settings", {"compact": False})
        chat = self.new_chat(c)
        for i in range(6):
            _, events = c.reply(chat, content=f"message {i} " + "x" * 2500)
        self.assertGreater(events[-1]["stats"]["dropped"], 0)
        _, ctx = c.request("GET", f"/api/chats/{chat}/context")
        self.assertEqual(ctx["left_out"], events[-1]["stats"]["dropped"])
        self.assertLessEqual(ctx["used"], 3000)
        self.assertLess(next(p["tokens"] for p in ctx["parts"] if p["part"] == "user"), 6 * 2500 // 3)

    def test_status(self):
        c = self.client()
        _, status = c.request("GET", "/api/status")
        self.assertEqual(status["n_ctx"], 3000)
        self.assertIsNone(status["mode"])


class ApiOnlyTest(Base, unittest.TestCase):
    """Only the API answers: this is what the Android app and the terminal client talk to."""

    def test_no_page_but_the_api_works(self):
        c = Client(self.port)
        for path in ("/", "/login.css", "/login.js", "/manifest.webmanifest", "/icons/icon.svg", "/app.js"):
            self.assertEqual(c.request("GET", path)[0].status, 404, path)
        self.assertEqual(c.request("GET", "/healthz")[0].status, 200)
        self.assertEqual(c.request("GET", "/api/me")[0].status, 401)
        c = self.client()
        self.assertEqual(c.request("GET", "/")[0].status, 404)
        chat = self.new_chat(c)
        _, events = c.reply(chat, content="hello from the app")
        self.assertEqual(events[-1]["status"], "done", events[-1])
        # deleting sends no body at all, the way the app does it
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        conn.request("DELETE", f"/api/chats/{chat}", headers={"Cookie": c.cookie, "X-QC": "1"})
        self.assertEqual(conn.getresponse().status, 200)
        conn.close()
        self.assertEqual(c.request("GET", f"/api/chats/{chat}")[0].status, 404)


class FakeSearch:
    """A stand-in for the search service: answers the way Exa's endpoint does and keeps what it was sent."""

    def __init__(self):
        import threading
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
        self.requests = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)))
                query = body["params"]["arguments"]["query"]
                outer.requests.append({"path": self.path, "headers": dict(self.headers), "body": body})
                if "HANG" in query:
                    time.sleep(8)
                if "FAIL" in query:
                    self.send_response(500)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                text = (f"Title: First  result\nURL: https://example.org/one\nPublished: N/A\nHighlights:\nAll about {query}.\n\n"
                        f"Title: Second result\nURL: https://example.org/two?a=1\nHighlights:\nMore.\n\n"
                        f"Title: Not a web address\nURL: javascript:alert(1)\nHighlights:\nNo.")
                answer = {"jsonrpc": "2.0", "id": body["id"], "result": {"content": [{"type": "text", "text": text}]}}
                data = ("event: message\ndata: " + json.dumps(answer) + "\n\n").encode()
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def queries(self):
        return [r["body"]["params"]["arguments"]["query"] for r in self.requests]

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class WebSearchTest(Base, unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.search = FakeSearch()
        cls.EXTRA_ENV = {"QWEN_CHAT_WEB_SEARCH": "1", "QWEN_CHAT_SEARCH_URL": f"http://127.0.0.1:{cls.search.port}/mcp",
                         "QWEN_CHAT_MAX_TOOL_CALLS": "30"}  # so that a model going in circles is cut off within the test
        super().setUpClass()

    @classmethod
    def tearDownClass(cls):
        super().tearDownClass()
        cls.search.close()

    def chat_with_search(self, client, mode="auto"):
        chat = self.new_chat(client)
        resp, body = client.request("PATCH", f"/api/chats/{chat}", {"web_search": mode})
        self.assertEqual((resp.status, body["chat"]["web_search"]), (200, mode))
        return chat

    def answer(self, client, chat, index, **body):
        return client.request("POST", f"/api/chats/{chat}/search", {"index": index, **body})

    def test_the_model_has_to_ask_and_waits_for_the_answer(self):
        client = self.client()
        chat = self.chat_with_search(client, "ask")
        before = len(self.search.requests)
        resp, _ = client.request("POST", f"/api/chats/{chat}/send", {"content": "SEARCHTWICE owls"})
        self.assertEqual(resp.status, 200)
        events = client.events(chat)
        seen = []
        for event in events:
            seen.append(event)
            if event["t"] == "s" and event["state"] == "ask":
                break
        self.assertEqual((seen[-1]["i"], seen[-1]["q"]), (0, "owls 1"))
        self.assertIn({"t": "phase", "v": "asking"}, seen)
        time.sleep(1.5)
        self.assertEqual(len(self.search.requests), before)  # nothing has left yet
        # someone opening the chat now is shown the question
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertEqual((view["live"]["phase"], view["live"]["asking"]), ("asking", {"i": 0, "q": "owls 1", "state": "ask", "kind": "web", "label": "Web search",
                                     "note": "If you allow it, these words go to 127.0.0.1."}))
        # answers that do not fit the question are refused
        self.assertEqual(self.answer(client, chat, 1, allow=True)[0].status, 409)
        self.assertEqual(self.answer(client, chat, 0, allow="yes")[0].status, 400)
        self.assertEqual(self.answer(client, chat, 0)[0].status, 400)
        self.assertEqual(len(self.search.requests), before)

        resp, _ = self.answer(client, chat, 0, allow=True)
        self.assertEqual(resp.status, 200)
        self.assertEqual(self.answer(client, chat, 0, allow=True)[0].status, 409)  # already answered
        for event in events:
            seen.append(event)
            if event["t"] == "s" and event["state"] == "ask":
                break
        self.assertEqual((seen[-1]["i"], seen[-1]["q"]), (1, "owls 2"))  # the second search asks again
        self.assertEqual(self.search.queries()[before:], ["owls 1"])
        resp, body = self.answer(client, chat, 1, allow=False)
        self.assertEqual((resp.status, body["chat"]["web_search"]), (200, "ask"))
        seen.extend(events)
        self.assertEqual(seen[-1]["status"], "done", seen[-1])
        self.assertLess(seen[-1]["stats"]["think_s"], 1.5)  # the wait for an answer is not thinking time
        self.assertEqual(self.search.queries()[before:], ["owls 1"])  # the refused one never left
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertIsNone(view["live"])
        self.assertEqual([(s["query"], s["error"]) for s in view["messages"][-1]["searches"]],
                         [("owls 1", None), ("owls 2", "not allowed")])
        told = self.upstream_requests()[-1]["messages"][-1]
        self.assertEqual((told["role"], told["content"]), ("tool", "The search was not done: the user did not allow it."))

    def test_allow_always_stops_the_asking_in_that_chat(self):
        client = self.client()
        chat = self.chat_with_search(client, "ask")
        before = len(self.search.requests)
        client.request("POST", f"/api/chats/{chat}/send", {"content": "SEARCHTWICE hawks"})
        asked = []
        for event in client.events(chat):
            if event["t"] == "s" and event["state"] == "ask":
                asked.append(event["q"])
                resp, body = self.answer(client, chat, event["i"], allow=True, always=True)
                self.assertEqual((resp.status, body["chat"]["web_search"]), (200, "auto"))
            last = event
        self.assertEqual((last["status"], asked), ("done", ["hawks 1"]))
        self.assertEqual(self.search.queries()[before:], ["hawks 1", "hawks 2"])
        _, events = client.reply(chat, content="SEARCH more hawks")  # and not in the next reply either
        self.assertFalse([e for e in events if e["t"] == "s" and e["state"] == "ask"])
        other = self.chat_with_search(client, "ask")  # another chat still asks
        client.request("POST", f"/api/chats/{other}/send", {"content": "SEARCH eagles"})
        for event in client.events(other):
            if event["t"] == "s" and event["state"] == "ask":
                self.answer(client, other, event["i"], allow=False)
                asked.append(event["q"])
        self.assertEqual(asked, ["hawks 1", "eagles"])

    def test_a_message_can_carry_the_permission_for_its_own_reply(self):
        client = self.client()
        chat = self.chat_with_search(client, "ask")
        before = len(self.search.requests)
        view, events = client.reply(chat, content="SEARCHTWICE kites", search="allow")
        self.assertEqual(events[-1]["status"], "done")
        self.assertFalse([e for e in events if e["t"] == "s" and e["state"] == "ask"])
        self.assertEqual(self.search.queries()[before:], ["kites 1", "kites 2"])
        self.assertEqual(view["chat"]["web_search"], "ask")  # the chat itself still asks
        client.request("POST", f"/api/chats/{chat}/send", {"content": "SEARCH gulls"})
        asked = []
        for event in client.events(chat):
            if event["t"] == "s" and event["state"] == "ask":
                asked.append(event["q"])
                self.answer(client, chat, event["i"], allow=False)
        self.assertEqual(asked, ["gulls"])
        self.assertEqual(self.search.queries()[before:], ["kites 1", "kites 2"])
        # it does not turn web search on where it is off
        off = self.new_chat(client)
        client.reply(off, content="SEARCH terns", search="allow")
        self.assertNotIn("tools", self.upstream_requests()[-1])
        self.assertEqual(self.search.queries()[before:], ["kites 1", "kites 2"])

    def test_context_shows_the_searches_and_the_tool(self):
        client = self.client()
        chat = self.chat_with_search(client)
        client.reply(chat, content="SEARCH herons")
        _, ctx = client.request("GET", f"/api/chats/{chat}/context")
        parts = {p["part"]: p["tokens"] for p in ctx["parts"]}
        self.assertGreater(parts["searches"], 20)
        self.assertGreater(parts["tool"], 20)
        self.assertEqual(sum(parts.values()), ctx["used"])

    def test_stop_while_the_model_is_asking(self):
        client = self.client()
        chat = self.chat_with_search(client, "ask")
        before = len(self.search.requests)
        client.request("POST", f"/api/chats/{chat}/send", {"content": "SEARCH wrens"})
        started = None
        for event in client.events(chat):
            if event["t"] == "s" and event["state"] == "ask":
                started = time.time()
                client.request("POST", f"/api/chats/{chat}/stop")
            if event["t"] == "end":
                self.assertEqual(event["status"], "stopped")
        self.assertLess(time.time() - started, 3)
        self.assertEqual(len(self.search.requests), before)
        self.assertEqual(self.answer(client, chat, 0, allow=True)[0].status, 409)

    def test_an_older_app_turning_it_on_gets_the_asking_kind(self):
        client = self.client()
        chat = self.new_chat(client)
        _, body = client.request("PATCH", f"/api/chats/{chat}", {"web_search": True})
        self.assertEqual(body["chat"]["web_search"], "ask")
        _, body = client.request("PATCH", f"/api/chats/{chat}", {"web_search": False})
        self.assertEqual(body["chat"]["web_search"], "off")

    def test_nothing_is_searched_until_it_is_turned_on(self):
        client = self.client()
        _, me = client.request("GET", "/api/me")
        self.assertEqual(me["web_search"], {"available": True, "service": "127.0.0.1"})
        chat = self.new_chat(client)
        before = len(self.search.requests)
        view, events = client.reply(chat, content="SEARCH hidden things")
        self.assertEqual(view["chat"]["web_search"], "off")
        self.assertEqual(events[-1]["status"], "done")
        self.assertNotIn("tools", self.upstream_requests()[-1])
        self.assertEqual(len(self.search.requests), before)
        self.assertFalse([e for e in events if e["t"] == "s"])
        resp, _ = client.request("PATCH", f"/api/chats/{chat}", {"web_search": "yes"})
        self.assertEqual(resp.status, 400)

    def test_the_model_searches_and_answers_from_the_result(self):
        client = self.client()
        chat = self.chat_with_search(client)
        before = len(self.search.requests)
        _, events = client.reply(chat, content="SEARCH cats  and dogs")
        self.assertEqual(events[-1]["status"], "done", events[-1])
        self.assertEqual(events[-1]["stats"]["searches"], 1)
        steps = [e for e in events if e["t"] == "s"]
        self.assertEqual([(e["i"], e["q"], e["state"]) for e in steps],
                         [(0, "cats and dogs", "run"), (0, "cats and dogs", "done")])
        self.assertIn({"t": "phase", "v": "searching"}, events)
        sources = [{"title": "First result", "url": "https://example.org/one"},
                   {"title": "Second result", "url": "https://example.org/two?a=1"}]
        self.assertEqual(steps[1]["results"], sources)

        # what went to the search service: the terms, and nothing that says who asked
        sent = self.search.requests[before:]
        self.assertEqual(len(sent), 1)
        self.assertEqual(sent[0]["body"]["params"], {"name": "web_search_exa", "arguments": {"query": "cats and dogs", "numResults": 5}})
        self.assertEqual(sent[0]["path"], "/mcp")
        headers = {k.lower(): v for k, v in sent[0]["headers"].items()}
        self.assertEqual(headers["user-agent"], "qwen-chat")
        self.assertFalse({"cookie", "authorization", "referer", "origin", "x-forwarded-for"} & set(headers))
        self.assertNotIn(chat, json.dumps(sent[0]))

        # what the app sees: terms and sources, not the text the model was given
        _, view = client.request("GET", f"/api/chats/{chat}")
        reply = view["messages"][-1]
        self.assertEqual(reply["searches"], [{"query": "cats and dogs", "results": sources, "error": None,
                                              "kind": "web", "label": "Web search"}])
        self.assertTrue(reply["content"].startswith('From the search: Web search results for "cats and dogs" (retrieved 20'))

        # what the model saw: the tool on offer, its own request, the result
        first, second = self.upstream_requests()[-2:]
        self.assertEqual([t["function"]["name"] for t in first["tools"]], ["web_search"])
        self.assertEqual([m["role"] for m in second["messages"]], ["user", "assistant", "tool"])
        call = second["messages"][1]["tool_calls"][0]
        self.assertEqual(json.loads(call["function"]["arguments"]), {"query": "cats  and dogs"})  # as the model wrote it
        self.assertEqual(second["messages"][2]["tool_call_id"], call["id"])
        self.assertIn("All about cats and dogs.", second["messages"][2]["content"])

        # the next turn carries the search along, so the model can still refer to it
        client.reply(chat, content="and now a plain question")
        last = self.upstream_requests()[-1]
        self.assertEqual([m["role"] for m in last["messages"]], ["user", "assistant", "tool", "assistant", "user"])
        self.assertEqual(last["messages"][1]["tool_calls"][0]["id"], last["messages"][2]["tool_call_id"])
        self.assertTrue(last["messages"][3]["content"].startswith("From the search:"))

        # turned off again: no tool on offer, nothing searched
        client.request("PATCH", f"/api/chats/{chat}", {"web_search": "off"})
        count = len(self.search.requests)
        client.reply(chat, content="SEARCH once more")
        self.assertNotIn("tools", self.upstream_requests()[-1])
        self.assertEqual(len(self.search.requests), count)

    def test_a_line_written_before_a_call_is_taken_back_from_the_answer(self):
        client = self.client()
        chat = self.chat_with_search(client)
        _, events = client.reply(chat, content="NARRATE SEARCH owls")
        self.assertEqual(events[-1]["status"], "done", events[-1])
        answer, thought = "", ""
        for event in events:  # what a client that follows the reply ends up showing
            if event["t"] == "c":
                answer += event["d"]
            elif event["t"] == "answer":
                self.assertEqual(answer, "Looking that up now.")
                answer = event["d"]
            elif event["t"] == "r":
                thought += event["d"]
        _, view = client.request("GET", f"/api/chats/{chat}")
        reply = view["messages"][-1]
        self.assertEqual(answer, reply["content"])
        self.assertTrue(answer.startswith("From the search:"), answer)
        self.assertIn("Looking that up now.", thought)
        self.assertEqual(thought, reply["reasoning"])
        # the model is given the line back with its call, as it wrote it
        step = self.upstream_requests()[-1]["messages"][-2]
        self.assertEqual((step["role"], step["content"]), ("assistant", "Looking that up now."))

    def test_two_searches_in_one_reply(self):
        client = self.client()
        chat = self.chat_with_search(client)
        _, events = client.reply(chat, content="SEARCHTWICE birds")
        self.assertEqual((events[-1]["status"], events[-1]["stats"]["searches"]), ("done", 2))
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertEqual([s["query"] for s in view["messages"][-1]["searches"]], ["birds 1", "birds 2"])
        roles = [m["role"] for m in self.upstream_requests()[-1]["messages"]]
        self.assertEqual(roles, ["user", "assistant", "tool", "assistant", "tool"])

    def test_a_search_that_fails_is_told_to_the_model(self):
        client = self.client()
        chat = self.chat_with_search(client)
        _, events = client.reply(chat, content="SEARCH FAIL please")
        self.assertEqual(events[-1]["status"], "done")
        _, view = client.request("GET", f"/api/chats/{chat}")
        reply = view["messages"][-1]
        self.assertEqual(reply["searches"][0]["error"], "the search service answered with HTTP 500")
        self.assertIn("The search was not done", reply["content"])
        self.assertNotIn("searches", events[-1]["stats"])

    def test_a_model_that_never_stops_searching_is_cut_off(self):
        client = self.client()
        chat = self.chat_with_search(client)
        before = len(self.search.requests)
        _, events = client.reply(chat, content="SEARCHFOREVER loops")
        self.assertEqual(events[-1]["status"], "error")
        self.assertIn("kept using tools", events[-1]["error"])
        self.assertEqual(len(self.search.requests) - before, 6)

    def test_stop_while_searching(self):
        client = self.client()
        chat = self.chat_with_search(client)
        resp, _ = client.request("POST", f"/api/chats/{chat}/send", {"content": "SEARCH HANG"})
        self.assertEqual(resp.status, 200)
        started = time.time()
        for event in client.events(chat):
            if event["t"] == "s" and event["state"] == "run":
                client.request("POST", f"/api/chats/{chat}/stop")
            if event["t"] == "end":
                self.assertEqual(event["status"], "stopped")
        self.assertLess(time.time() - started, 6)


class ToolsTest(Base, unittest.TestCase):
    """Code in the box, skills and MCP servers, through the gateway."""

    @classmethod
    def setUpClass(cls):
        cls.extra = tempfile.TemporaryDirectory()
        base = Path(cls.extra.name)
        skill = base / "skills" / "release-notes"
        (skill / "templates").mkdir(parents=True)
        (skill / "SKILL.md").write_text("---\nname: release-notes\ndescription: How release notes are written here.\n---\n"
                                        "Start with the version. SECRETWORD.\n")
        (skill / "templates" / "note.md").write_text("# Version {v}\n")
        (base / "skills" / "Not A Skill").mkdir()
        (base / "outside.txt").write_text("not part of any skill")
        cls.mcp_log = base / "mcp.log"
        cls.http_port = free_port()
        cls.http_mcp = subprocess.Popen([sys.executable, str(ROOT / "tests/fake_mcp.py"), "--plain", "--http", str(cls.http_port)])
        wait_port(cls.http_port)
        fake = [sys.executable, str(ROOT / "tests/fake_mcp.py")]
        cls.EXTRA_ENV = {
            "QWEN_CHAT_CODE": "1", "QWEN_CHAT_CODE_TIMEOUT": "3", "QWEN_CHAT_SKILLS_DIR": str(base / "skills"),
            "QWEN_CHAT_MCP_SERVERS": json.dumps({
                "plain": {"command": fake + ["--plain"], "env": {"FAKE_MCP_LOG": str(cls.mcp_log)}},
                "strict": {"command": fake, "tools": ["strict"]},
                "far": {"url": f"http://127.0.0.1:{cls.http_port}/mcp", "headers": {"Authorization": "Bearer test-token"}},
                "broken": {"command": ["/nonexistent/program"]},
            }),
        }
        super().setUpClass()

    @classmethod
    def tearDownClass(cls):
        super().tearDownClass()
        cls.http_mcp.terminate()
        cls.http_mcp.wait(10)
        cls.extra.cleanup()

    def chat_with(self, client, **modes):
        chat = self.new_chat(client)
        resp, body = client.request("PATCH", f"/api/chats/{chat}", {"tools": {k.replace("_", ":"): v for k, v in modes.items()}})
        self.assertEqual(resp.status, 200, body)
        return chat

    def calls(self, client, chat):
        return client.request("GET", f"/api/chats/{chat}")[1]["messages"][-1]["searches"]

    def test_the_sources_are_listed(self):
        client = self.client()
        resp, body = client.request("GET", "/api/tools")
        self.assertEqual(resp.status, 200)
        sources = {s["key"]: s for s in body["sources"]}
        self.assertEqual(list(sources), ["code", "skills", "mcp:plain", "mcp:strict", "mcp:far", "mcp:broken"])
        self.assertTrue(sources["code"]["available"])
        self.assertIn("no network", sources["code"]["detail"])
        self.assertEqual(sources["skills"]["items"], [{"name": "release-notes", "description": "How release notes are written here."}])
        self.assertEqual([t["name"] for t in sources["mcp:plain"]["items"]], ["echo", "fail", "slow", "die"])
        self.assertTrue(sources["mcp:plain"]["items"][0]["read_only"])
        self.assertEqual([t["name"] for t in sources["mcp:strict"]["items"]], ["strict"])  # only the one the config names
        self.assertEqual([t["name"] for t in sources["mcp:far"]["items"]], ["echo", "fail", "slow", "die"])
        self.assertIsNone(sources["mcp:far"]["outside"])  # loopback is not "outside"
        self.assertFalse(sources["mcp:broken"]["available"])
        self.assertIn("could not be started", sources["mcp:broken"]["error"])

    def test_nothing_is_offered_until_it_is_turned_on(self):
        client = self.client()
        chat = self.new_chat(client)
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertEqual(view["chat"]["tools"], {})
        client.reply(chat, content="RUNPY print(1)")
        self.assertNotIn("tools", self.upstream_requests()[-1])
        # a source this server does not have cannot be turned on, and a mode has to be one of the three
        self.assertEqual(client.request("PATCH", f"/api/chats/{chat}", {"tools": {"mcp:nope": "ask"}})[0].status, 409)
        self.assertEqual(client.request("PATCH", f"/api/chats/{chat}", {"tools": {"web": "ask"}})[0].status, 409)
        self.assertEqual(client.request("PATCH", f"/api/chats/{chat}", {"tools": {"location": "ask"}})[0].status, 409)
        self.assertEqual(client.request("PATCH", f"/api/chats/{chat}", {"tools": {"code": "yes"}})[0].status, 400)

    def test_code_asks_first_and_runs_in_the_box(self):
        client = self.client()
        chat = self.chat_with(client, code="ask")
        code = ("import os, socket\nprint('home:', os.path.exists('/home'), 'etc:', sorted(os.listdir('/etc')))\n"
                "try:\n    socket.create_connection(('127.0.0.1', %d), timeout=2)\n    print('REACHED')\n"
                "except OSError as exc:\n    print('net:', type(exc).__name__)\n"
                "open('/work/kept.txt', 'w').write('kept')\nprint(open('/work/attached/data.csv').read())" % self.port)
        resp, _ = client.request("POST", f"/api/chats/{chat}/send", {
            "content": "RUNPY " + code, "attachments": [{"name": "data.csv", "text": "a,b\n1,2"}]})
        self.assertEqual(resp.status, 200)
        events = client.events(chat)
        ask = next(e for e in events if e["t"] == "s")
        self.assertEqual((ask["state"], ask["kind"], ask["label"], ask["q"]), ("ask", "code", "Python", "import os, socket"))
        self.assertEqual(ask["detail"], code)  # the user is shown all of the code before saying yes
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertEqual(view["live"]["asking"]["detail"], code)
        self.assertNotIn("perm", view["live"]["asking"])
        resp, body = client.request("POST", f"/api/chats/{chat}/tool", {"index": 0, "allow": True})
        self.assertEqual((resp.status, body["chat"]["tools"]), (200, {"code": "ask"}))
        rest = list(events)
        self.assertIn({"t": "phase", "v": "running"}, rest)
        self.assertEqual((rest[-1]["status"], rest[-1]["stats"]["tools"]), ("done", 1), rest[-1])
        call = self.calls(client, chat)[0]
        self.assertEqual((call["kind"], call["label"], call["error"], call["detail"]), ("code", "Python", None, code))
        self.assertTrue(call["out"].startswith("Exit code 0"), call["out"])
        self.assertIn("home: False etc: ['group', 'ld.so.cache', 'localtime', 'passwd']", call["out"])
        self.assertIn("net: ConnectionRefusedError", call["out"])  # not even this machine's own ports
        self.assertNotIn("REACHED", call["out"])
        self.assertIn("a,b\n1,2", call["out"])
        # what the model was told and given
        first, second = self.upstream_requests()[-2:]
        self.assertEqual([t["function"]["name"] for t in first["tools"]], ["run_code"])
        self.assertIn("/work/attached", first["tools"][0]["function"]["description"])
        self.assertEqual(json.loads(second["messages"][1]["tool_calls"][0]["function"]["arguments"]), {"language": "python", "code": code})
        self.assertTrue(second["messages"][2]["content"].startswith("Exit code 0"))
        # the work folder stays for the chat's next run, and goes with the chat
        work = Path(self.tmp.name) / "data" / "work" / chat
        self.assertEqual((work / "kept.txt").read_text(), "kept")
        client.request("DELETE", f"/api/chats/{chat}")
        self.assertFalse(work.exists())

    def test_code_that_is_refused_is_not_run(self):
        client = self.client()
        chat = self.chat_with(client, code="ask")
        client.request("POST", f"/api/chats/{chat}/send", {"content": "RUNSH touch /work/ran; echo ran"})
        events = client.events(chat)
        next(e for e in events if e["t"] == "s" and e["state"] == "ask")
        client.request("POST", f"/api/chats/{chat}/tool", {"index": 0, "allow": False})
        self.assertEqual(list(events)[-1]["status"], "done")
        self.assertEqual(self.calls(client, chat)[0]["error"], "not allowed")
        self.assertFalse((Path(self.tmp.name) / "data" / "work" / chat / "ran").exists())
        self.assertEqual(self.upstream_requests()[-1]["messages"][-1]["content"], "The call was not made: the user did not allow it.")

    def test_always_stops_the_asking_and_a_long_run_is_cut_off(self):
        client = self.client()
        chat = self.chat_with(client, code="ask")
        client.request("POST", f"/api/chats/{chat}/send", {"content": "RUNSH echo first"})
        events = client.events(chat)
        next(e for e in events if e["t"] == "s" and e["state"] == "ask")
        resp, body = client.request("POST", f"/api/chats/{chat}/search", {"index": 0, "allow": True, "always": True})
        self.assertEqual(body["chat"]["tools"], {"code": "allow"})  # (the older name of the route still works)
        list(events)
        _, events = client.reply(chat, content="RUNSH echo begun; sleep 30; echo NEVER")
        self.assertNotIn("ask", [e.get("state") for e in events if e["t"] == "s"])
        call = self.calls(client, chat)[0]
        self.assertIn("time limit", call["error"])
        self.assertIn("begun", call["out"])
        self.assertNotIn("NEVER", call["out"])

    def test_stop_while_code_runs(self):
        client = self.client()
        chat = self.chat_with(client, code="allow")
        client.request("POST", f"/api/chats/{chat}/send", {"content": "RUNSH sleep 2.5; touch /work/finished"})
        started = time.time()
        for event in client.events(chat):
            if event["t"] == "s" and event["state"] == "run":
                client.request("POST", f"/api/chats/{chat}/stop")
            if event["t"] == "end":
                self.assertEqual(event["status"], "stopped")
        self.assertLess(time.time() - started, 2.5)
        time.sleep(2)
        self.assertFalse((Path(self.tmp.name) / "data" / "work" / chat / "finished").exists())  # it was killed, not left running

    def test_a_skill_is_loaded_without_asking(self):
        client = self.client()
        chat = self.chat_with(client, skills="ask")
        _, events = client.reply(chat, content="USESKILL release-notes")
        self.assertEqual([e["state"] for e in events if e["t"] == "s"], ["run", "done"])
        first, second = self.upstream_requests()[-2:]
        tool = first["tools"][0]["function"]
        self.assertEqual(tool["name"], "load_skill")
        self.assertIn("- release-notes: How release notes are written here.", tool["description"])
        self.assertNotIn("SECRETWORD", json.dumps(first))  # the instructions are not sent until the skill is loaded
        told = second["messages"][-1]["content"]
        self.assertTrue(told.startswith("Start with the version. SECRETWORD."))
        self.assertIn("- templates/note.md", told)
        self.assertEqual((self.calls(client, chat)[0]["kind"], self.calls(client, chat)[0]["query"]), ("skill", "release-notes"))
        # another file of the skill, and nothing outside its folder
        client.reply(chat, content='CALL load_skill {"name": "release-notes", "file": "templates/note.md"}')
        self.assertEqual(self.upstream_requests()[-1]["messages"][-1]["content"], "# Version {v}\n")
        client.reply(chat, content='CALL load_skill {"name": "release-notes", "file": "../../outside.txt"}')
        self.assertIn("has no file", self.upstream_requests()[-1]["messages"][-1]["content"])
        client.reply(chat, content="USESKILL nope")
        self.assertIn("there is no skill", self.calls(client, chat)[0]["error"])

    def test_a_skill_can_go_along_with_a_message(self):
        client = self.client()
        chat = self.new_chat(client)
        _, events = client.reply(chat, content="write them", skill="release-notes")
        self.assertEqual(events[-1]["status"], "done")
        sent = self.upstream_requests()[-1]
        self.assertNotIn("tools", sent)
        self.assertIn("Attached file: skill release-notes", sent["messages"][0]["content"])
        self.assertIn("SECRETWORD", sent["messages"][0]["content"])
        self.assertEqual(client.request("POST", f"/api/chats/{chat}/send", {"content": "x", "skill": "nope"})[0].status, 404)

    def test_a_tool_server_is_asked_per_tool(self):
        client = self.client()
        chat = self.chat_with(client, mcp_plain="ask")
        client.request("POST", f"/api/chats/{chat}/send", {"content": 'CALL plain__echo {"text": "hello there"}'})
        events = client.events(chat)
        ask = next(e for e in events if e["t"] == "s")
        self.assertEqual((ask["state"], ask["kind"], ask["label"], ask["q"]), ("ask", "mcp", "plain · echo", '{"text": "hello there"}'))
        resp, body = client.request("POST", f"/api/chats/{chat}/tool", {"index": 0, "allow": True, "always": True})
        self.assertEqual(body["chat"]["tools"], {"mcp:plain": "ask", "mcp:plain/echo": "allow"})
        self.assertEqual(list(events)[-1]["status"], "done")
        call = self.calls(client, chat)[0]
        self.assertEqual((call["error"], call["out"]), (None, "echo: hello there\n[image left out: only text is passed on]"))
        sent = self.upstream_requests()[-2]
        self.assertEqual([t["function"]["name"] for t in sent["tools"]], ["plain__echo", "plain__fail", "plain__slow", "plain__die"])
        # echo no longer asks in this chat; another tool of the same server still does
        _, events = client.reply(chat, content='CALL plain__echo {"text": "again"}')
        self.assertNotIn("ask", [e.get("state") for e in events if e["t"] == "s"])
        client.request("POST", f"/api/chats/{chat}/send", {"content": "CALL plain__fail {}"})
        events = client.events(chat)
        self.assertEqual(next(e for e in events if e["t"] == "s")["state"], "ask")
        client.request("POST", f"/api/chats/{chat}/tool", {"index": 0, "allow": True})
        list(events)
        call = self.calls(client, chat)[0]
        self.assertEqual((call["error"], call["out"]), ("the tool reported an error", "it broke"))
        self.assertEqual(self.upstream_requests()[-1]["messages"][-1]["content"], "it broke")
        # turning the server off takes its single tools with it
        _, body = client.request("PATCH", f"/api/chats/{chat}", {"tools": {"mcp:plain": "off"}})
        self.assertEqual(body["chat"]["tools"], {})
        # the server saw the calls and nothing about who asked
        seen = [json.loads(line) for line in self.mcp_log.read_text().splitlines()]
        self.assertIn({"name": "echo", "arguments": {"text": "hello there"}}, [{k: v for k, v in c.items() if k != "pid"} for c in seen])

    def test_a_tool_server_that_dies_is_started_again(self):
        client = self.client()
        chat = self.chat_with(client, mcp_plain="allow")
        _, events = client.reply(chat, content="CALL plain__die {}")
        self.assertEqual(events[-1]["status"], "done")
        self.assertIn("is not running", self.calls(client, chat)[0]["error"])
        _, events = client.reply(chat, content='CALL plain__echo {"text": "back"}')
        self.assertIn("echo: back", self.calls(client, chat)[0]["out"])
        # a tool that does not exist, and arguments that are not JSON
        client.reply(chat, content="CALL plain__nope {}")
        self.assertIn("there is no tool called", self.calls(client, chat)[0]["error"])
        client.reply(chat, content="CALL plain__echo {not json")
        self.assertEqual(self.calls(client, chat)[0]["error"], "the arguments were not valid JSON")

    def test_a_tool_server_over_http(self):
        client = self.client()
        chat = self.chat_with(client, mcp_far="allow")
        _, events = client.reply(chat, content='CALL far__echo {"text": "over http"}')
        self.assertEqual(events[-1]["status"], "done", events[-1])
        self.assertIn("echo: over http", self.calls(client, chat)[0]["out"])

    def test_parameters_the_model_server_refuses_are_cut_down(self):
        client = self.client()
        chat = self.chat_with(client, mcp_strict="allow")
        _, events = client.reply(chat, content='CALL strict__strict {"code": "ABC"}')
        self.assertEqual(events[-1]["status"], "done", events[-1])
        self.assertEqual(self.calls(client, chat)[0]["out"], '{"code": "ABC"}')
        refused, taken = self.upstream_requests()[-3:-1]
        self.assertIn("pattern", json.dumps(refused["tools"]))
        self.assertEqual(taken["tools"][0]["function"]["parameters"],
                         {"type": "object", "properties": {"code": {"type": "string"}}, "required": ["code"]})

    def test_a_new_chat_starts_with_the_chosen_tools(self):
        client = self.client()
        resp, _ = client.request("PATCH", "/api/settings", {"tools_default": {"code": "ask", "mcp:plain": "allow", "skills": "off"}})
        self.assertEqual(resp.status, 200)
        try:
            self.assertEqual(client.request("GET", "/api/me")[1]["settings"]["tools_default"], {"code": "ask", "mcp:plain": "allow"})
            _, view = client.request("POST", "/api/chats")
            self.assertEqual(view["chat"]["tools"], {"code": "ask", "mcp:plain": "allow"})
            self.assertEqual(client.request("PATCH", "/api/settings", {"tools_default": {"mcp:nope": "ask"}})[0].status, 409)
        finally:
            client.request("PATCH", "/api/settings", {"tools_default": {"code": "off", "mcp:plain": "off"}})

    def test_context_counts_the_tools(self):
        client = self.client()
        chat = self.chat_with(client, mcp_plain="allow", code="allow")
        client.reply(chat, content='CALL plain__echo {"text": "x"}')
        _, ctx = client.request("GET", f"/api/chats/{chat}/context")
        parts = {p["part"]: p["tokens"] for p in ctx["parts"]}
        self.assertGreater(parts["tool"], 100)  # five definitions
        self.assertGreater(parts["searches"], 0)


class FilesTest(Base, unittest.TestCase):
    """The model's calls on the folder the terminal client was opened in: the client carries them out."""

    EXTRA_ENV = {"QWEN_CHAT_FILES": "1"}

    def chat_with(self, client, **modes):
        chat = self.new_chat(client)
        self.assertEqual(client.request("PATCH", f"/api/chats/{chat}", {"tools": modes})[0].status, 200)
        return chat

    def test_only_the_terminal_client_is_shown_and_offered_them(self):
        client = self.client()
        keys = lambda path: [s["key"] for s in client.request("GET", path)[1]["sources"]]
        self.assertNotIn("files", keys("/api/tools"))
        self.assertEqual(keys("/api/tools?client=terminal")[:2], ["files", "edit"])
        chat = self.chat_with(client, files="allow", edit="ask")
        client.reply(chat, content="hello")  # as the phone sends: nothing of the folder is offered
        self.assertNotIn("tools", self.upstream_requests()[-1])
        client.request("POST", f"/api/chats/{chat}/send", {"content": "hello", "local_files": True})
        list(client.events(chat))
        names = [t["function"]["name"] for t in self.upstream_requests()[-1]["tools"]]
        self.assertEqual(names, ["list_files", "read_file", "search_files", "write_file", "edit_file"])

    def test_a_read_is_handed_to_the_client_and_a_write_is_asked_about(self):
        client = self.client()
        chat = self.chat_with(client, files="allow", edit="ask")
        client.request("POST", f"/api/chats/{chat}/send", {"content": 'CALL read_file {"path": "a.py"}', "local_files": True})
        events = client.events(chat)
        need = next(e for e in events if e["t"] == "s")
        self.assertEqual((need["state"], need["needs"], need["call"]), ("need", "files", {"name": "read_file", "args": {"path": "a.py"}}))
        self.assertEqual(client.request("POST", f"/api/chats/{chat}/tool", {"index": 0, "allow": True, "result": "    1  x = 1"})[0].status, 200)
        self.assertEqual(list(events)[-1]["status"], "done")
        self.assertIn("x = 1", self.upstream_requests()[-1]["messages"][-1]["content"])

        client.request("POST", f"/api/chats/{chat}/send", {
            "content": 'CALL edit_file {"path": "a.py", "old_text": "x = 1", "new_text": "x = 2"}', "local_files": True})
        events = client.events(chat)
        ask = next(e for e in events if e["t"] == "s")
        self.assertEqual((ask["state"], ask["label"], ask["call"]["name"]), ("ask", "Edit", "edit_file"))
        self.assertIn("changes a file", ask["note"])
        client.request("POST", f"/api/chats/{chat}/tool", {"index": 0, "allow": False})
        self.assertEqual(list(events)[-1]["status"], "done")
        self.assertIn("did not allow", self.upstream_requests()[-1]["messages"][-1]["content"])

    def test_a_client_that_cannot_reach_the_folder_and_a_failed_call(self):
        client = self.client()
        chat = self.chat_with(client, files="allow")
        for answer, told in (({"problem": "no folder here"}, "no folder here"), ({"result": "b.py is outside the folder", "failed": True}, "outside the folder")):
            client.request("POST", f"/api/chats/{chat}/send", {"content": 'CALL read_file {"path": "../b.py"}', "local_files": True})
            events = client.events(chat)
            next(e for e in events if e["t"] == "s")
            client.request("POST", f"/api/chats/{chat}/tool", dict(answer, index=0, allow=True))
            done = [e for e in events if e["t"] == "s"][-1]
            self.assertEqual(done["state"], "failed")
            self.assertIn(told, self.upstream_requests()[-1]["messages"][-1]["content"])
        client.request("POST", f"/api/chats/{chat}/send", {"content": "CALL read_file {}", "local_files": True})
        self.assertIn("needs path", self.upstream_requests()[-1]["messages"][-1]["content"] if list(client.events(chat)) else "")


class LocationTest(Base, unittest.TestCase):
    """The model asks where the phone is; the app supplies the position with its answer."""

    EXTRA_ENV = {"QWEN_CHAT_LOCATION": "1", "QWEN_CHAT_WEB_SEARCH": "1", "QWEN_CHAT_SEARCH_URL": "http://127.0.0.1:9/mcp"}
    PLACE = {"lat": 52.5200, "lon": 13.4050, "accuracy": 18.0, "age": 4, "zone": "Europe/Berlin"}

    def chat_with(self, client, **modes):
        chat = self.new_chat(client)
        resp, body = client.request("PATCH", f"/api/chats/{chat}", {"tools": modes})
        self.assertEqual(resp.status, 200, body)
        return chat

    def ask(self, client, chat):
        resp, _ = client.request("POST", f"/api/chats/{chat}/send", {"content": "CALL get_location {}"})
        self.assertEqual(resp.status, 200)
        events = client.events(chat)
        return events, next(e for e in events if e["t"] == "s")

    def test_it_is_listed_and_off_until_turned_on(self):
        client = self.client()
        _, body = client.request("GET", "/api/tools")
        source = {s["key"]: s for s in body["sources"]}["location"]
        self.assertEqual((source["kind"], source["label"], source["available"]), ("location", "Location", True))
        chat = self.new_chat(client)
        client.reply(chat, content="CALL get_location {}")
        self.assertNotIn("tools", self.upstream_requests()[-1])
        self.assertEqual(client.request("GET", "/api/me")[1]["settings"]["location_detail"], "place")

    def test_asked_first_and_the_model_gets_the_place_not_the_coordinates(self):
        client = self.client()
        chat = self.chat_with(client, location="ask")
        events, ask = self.ask(client, chat)
        self.assertEqual((ask["state"], ask["kind"], ask["label"], ask["needs"]), ("ask", "location", "Location", "location"))
        self.assertIn("not the coordinates", ask["note"])
        self.assertNotIn("Web search is on", ask["note"])
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertEqual((view["live"]["asking"]["state"], view["live"]["asking"]["needs"]), ("ask", "location"))
        self.assertEqual(client.request("POST", f"/api/chats/{chat}/tool", {"index": 0, "allow": True, "location": {"lat": 91, "lon": 0}})[0].status, 400)
        resp, _ = client.request("POST", f"/api/chats/{chat}/tool", {"index": 0, "allow": True, "location": self.PLACE})
        self.assertEqual(resp.status, 200)
        self.assertEqual(list(events)[-1]["status"], "done")
        first, second = self.upstream_requests()[-2:]
        self.assertEqual([t["function"]["name"] for t in first["tools"]], ["get_location"])
        told = second["messages"][-1]["content"]
        self.assertTrue(told.startswith("The user is in or near Mitte, State of Berlin, Germany.\nTime zone: Europe/Berlin; local time there now: "), told)
        self.assertNotIn("52.5", told)
        self.assertNotIn("13.4", told)
        _, view = client.request("GET", f"/api/chats/{chat}")
        call = view["messages"][-1]["searches"][0]
        self.assertEqual((call["kind"], call["label"], call["error"], call["out"]), ("location", "Location", None, told))
        self.assertNotIn("52.5", json.dumps(view))  # the coordinates are not kept either

    def test_refused(self):
        client = self.client()
        chat = self.chat_with(client, location="ask")
        events, ask = self.ask(client, chat)
        client.request("POST", f"/api/chats/{chat}/tool", {"index": 0, "allow": False, "location": self.PLACE})
        self.assertEqual(list(events)[-1]["status"], "done")
        told = self.upstream_requests()[-1]["messages"][-1]["content"]
        self.assertEqual(told, "The call was not made: the user did not allow it.")

    def test_allowed_already_the_app_is_only_asked_for_the_position(self):
        client = self.client()
        chat = self.chat_with(client, location="allow", web="ask")
        events, need = self.ask(client, chat)
        self.assertEqual((need["state"], need["needs"]), ("need", "location"))
        self.assertIn("Web search is on in this chat", need["note"])
        # the phone has no position to give
        client.request("POST", f"/api/chats/{chat}/tool", {"index": 0, "allow": True, "problem": "Location is turned off on the phone"})
        self.assertEqual(list(events)[-1]["status"], "done")
        self.assertEqual(self.upstream_requests()[-1]["messages"][-1]["content"], "The call was not made: Location is turned off on the phone.")
        # an app that answers without a position (one from before this existed)
        events, need = self.ask(client, chat)
        client.request("POST", f"/api/chats/{chat}/tool", {"index": 0, "allow": True})
        list(events)
        self.assertIn("the app did not send a position", self.upstream_requests()[-1]["messages"][-1]["content"])

    def test_exact_when_the_user_chose_that(self):
        client = self.client()
        self.assertEqual(client.request("PATCH", "/api/settings", {"location_detail": "street"})[0].status, 400)
        self.assertEqual(client.request("PATCH", "/api/settings", {"location_detail": "exact"})[0].status, 200)
        try:
            chat = self.chat_with(client, location="ask")
            events, ask = self.ask(client, chat)
            self.assertIn("exact coordinates", ask["note"])
            client.request("POST", f"/api/chats/{chat}/tool", {"index": 0, "allow": True, "always": True,
                                                               "location": dict(self.PLACE, age=7200, zone="Not/AZone")})
            list(events)
            told = self.upstream_requests()[-1]["messages"][-1]["content"]
            self.assertIn("Coordinates: 52.52000, 13.40500.", told)
            self.assertIn("The position is 2 hours old; accurate to about 18 m.", told)
            self.assertIn("Time zone: Europe/Berlin", told)  # from the place, the phone's was not a zone
            self.assertEqual(client.request("GET", f"/api/chats/{chat}")[1]["chat"]["tools"], {"location": "allow"})
        finally:
            client.request("PATCH", "/api/settings", {"location_detail": "place"})


class CliTest(Base, unittest.TestCase):
    """cli/qchat, the terminal client, against the gateway."""

    def qchat(self, *args, stdin=""):
        env = dict(os.environ, XDG_CONFIG_HOME=str(Path(self.tmp.name) / "cli"), NO_COLOR="1")
        return subprocess.run([sys.executable, str(ROOT / "cli/qchat"), *args], input=stdin, capture_output=True, text=True, env=env, timeout=60)

    def test_sign_in_ask_and_look(self):
        url = f"http://127.0.0.1:{self.port}"
        self.assertIn("Not signed in", self.qchat("status").stderr)
        wrong = self.qchat("login", url, stdin="not the password\n")
        self.assertEqual((wrong.returncode, wrong.stderr.strip()), (1, "qchat: Wrong password."))
        self.assertEqual(self.qchat("login", url, stdin=PASSWORD + "\n").returncode, 0)
        kept = Path(self.tmp.name) / "cli" / "qchat" / "session.json"
        self.assertEqual(kept.stat().st_mode & 0o777, 0o600)
        once = self.qchat("hello", "there")
        self.assertEqual((once.returncode, once.stdout.strip()), (0, "You said: hello there (messages: 1, effort: None)"))
        # what is piped in goes along as a file, and -c goes on in the same chat
        more = self.qchat("-c", "and this", stdin="a line from a log\n")
        self.assertIn("(messages: 3", more.stdout)
        self.assertIn("a line from a log", json.dumps(self.upstream_requests()[-1]["messages"]))
        self.assertIn("hello there", self.qchat("chats").stdout)
        self.assertIn("The model is running", self.qchat("status").stdout)
        self.assertEqual(self.qchat("logout").stdout.strip(), "Signed out.")
        self.assertIn("Not signed in", self.qchat("chats").stderr)


class QueueTest(Base, unittest.TestCase):
    EXTRA_ENV = {"QWEN_CHAT_CODE": "1"}

    def send(self, client, chat, **body):
        resp, view = client.request("POST", f"/api/chats/{chat}/send", body)
        self.assertEqual(resp.status, 200, view)
        return view

    def test_a_queued_message_is_sent_when_the_reply_is_done(self):
        client = self.client()
        chat = self.new_chat(client)
        self.send(client, chat, content="PAUSE one")
        self.assertEqual(client.request("POST", f"/api/chats/{chat}/send", {"content": "no"})[0].status, 409)
        view = self.send(client, chat, content="two", when="queue", attachments=[{"name": "n.txt", "text": "note"}])
        view = self.send(client, chat, content="three", when="queue")
        self.assertEqual([(q["content"], q["steer"], q["attachments"]) for q in view["queue"]],
                         [("two", False, [{"name": "n.txt", "chars": 4}]), ("three", False, [])])
        self.assertEqual([m["content"] for m in view["messages"] if m["role"] == "user"], ["PAUSE one"])
        ends = []
        for _ in range(3):
            end = list(client.events(chat))[-1]
            ends.append((end["status"], end["next"]))
        self.assertEqual(ends, [("done", True), ("done", True), ("done", False)])
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertEqual(view["queue"], [])
        self.assertEqual([(m["role"], m["content"][:14]) for m in view["messages"]], [
            ("user", "PAUSE one"), ("assistant", "You said: PAUS"), ("user", "two"), ("assistant", "You said: Atta"),
            ("user", "three"), ("assistant", "You said: thre")])
        self.assertIn("Attached file: n.txt", self.upstream_requests()[-1]["messages"][2]["content"])
        # in an idle chat "when" changes nothing
        view = self.send(client, chat, content="four", when="queue")
        self.assertEqual((view["queue"], view["live"] is not None), ([], True))
        list(client.events(chat))

    def test_a_message_can_cut_in(self):
        client = self.client()
        chat = self.new_chat(client)
        self.send(client, chat, content="SLOW start")
        events = client.events(chat)
        for event in events:
            if event["t"] == "c":
                break
        view = self.send(client, chat, content="actually, shorter", when="steer")
        end = list(events)[-1]
        self.assertEqual((end["status"], end["error"], end["stats"]["steered"], end["next"]), ("done", None, True, True))
        end = list(client.events(chat))[-1]
        self.assertEqual((end["status"], end["next"]), ("done", False))
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertEqual([m["role"] for m in view["messages"]], ["user", "assistant", "user", "assistant"])
        cut = view["messages"][1]["content"]
        self.assertTrue(0 < len(cut) < 1900, len(cut))  # the reply that made way keeps what it had
        sent = self.upstream_requests()[-1]["messages"]
        self.assertEqual([m["role"] for m in sent], ["user", "assistant", "user"])
        self.assertEqual((sent[1]["content"], sent[2]["content"]), (cut, "actually, shorter"))

    def test_cutting_in_waits_for_a_running_call(self):
        client = self.client()
        chat = self.new_chat(client)
        client.request("PATCH", f"/api/chats/{chat}", {"tools": {"code": "allow"}})
        self.send(client, chat, content="RUNSH sleep 1.5; echo finished-the-run")
        events = client.events(chat)
        for event in events:
            if event["t"] == "s" and event["state"] == "run":
                break
        self.send(client, chat, content="and now this", when="steer")
        end = list(events)[-1]
        self.assertEqual((end["status"], end["next"]), ("done", True))
        list(client.events(chat))
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertIn("finished-the-run", view["messages"][1]["searches"][0]["out"])  # the call was not thrown away
        sent = self.upstream_requests()[-1]["messages"]
        self.assertEqual([m["role"] for m in sent], ["user", "assistant", "tool", "user"])

    def test_stop_holds_the_queue(self):
        client = self.client()
        chat = self.new_chat(client)
        self.send(client, chat, content="SLOW one")
        first = self.send(client, chat, content="two", when="queue")["queue"][0]["id"]
        second = self.send(client, chat, content="three", when="queue")["queue"][1]["id"]
        events = client.events(chat)
        next(events)
        client.request("POST", f"/api/chats/{chat}/stop")
        end = list(events)[-1]
        self.assertEqual((end["status"], end["next"]), ("stopped", False))
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertEqual((view["live"], [q["content"] for q in view["queue"]]), (None, ["two", "three"]))
        # one is taken back, the other sent now
        resp, body = client.request("DELETE", f"/api/chats/{chat}/queue/{first}")
        self.assertEqual((resp.status, body["content"], [q["content"] for q in body["queue"]]), (200, "two", ["three"]))
        self.assertEqual(client.request("DELETE", f"/api/chats/{chat}/queue/{first}")[0].status, 404)
        resp, view = client.request("POST", f"/api/chats/{chat}/queue/{second}/now")
        self.assertEqual((resp.status, view["queue"], view["live"] is not None), (200, [], True))
        self.assertEqual(list(client.events(chat))[-1]["status"], "done")
        self.assertEqual(client.request("POST", f"/api/chats/{chat}/queue/{second}/now")[0].status, 404)

    def test_a_waiting_message_can_be_made_to_cut_in(self):
        client = self.client()
        chat = self.new_chat(client)
        self.send(client, chat, content="SLOW one")
        self.send(client, chat, content="later", when="queue")
        urgent = self.send(client, chat, content="urgent", when="queue")["queue"][1]["id"]
        resp, view = client.request("POST", f"/api/chats/{chat}/queue/{urgent}/now")
        self.assertEqual(resp.status, 200)
        ends = []
        for _ in range(40):  # between two replies there is a moment with nothing being written ("idle")
            last = list(client.events(chat))[-1]
            if last["t"] == "end":
                ends.append(last)
                if not last["next"]:
                    break
            else:
                time.sleep(0.05)
        # (a short reply can be over before this reads its events, so the count of ends seen is not fixed)
        seen = [(e["status"], e["next"]) for e in ends]
        self.assertEqual((seen[0], seen[-1]), (("done", True), ("done", False)), seen)
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertEqual([m["content"] for m in view["messages"] if m["role"] == "user"], ["SLOW one", "urgent", "later"])
        self.assertEqual([m["status"] for m in view["messages"] if m["role"] == "assistant"], ["done"] * 3)

    def test_pinned_chats_come_first(self):
        client = self.client()
        chats = [self.new_chat(client) for _ in range(3)]
        for chat in chats:
            client.reply(chat, content="hello")
        resp, body = client.request("PATCH", f"/api/chats/{chats[0]}", {"pinned": True})
        self.assertEqual((resp.status, body["chat"]["pinned"]), (200, True))
        client.request("PATCH", f"/api/chats/{chats[1]}", {"pinned": True})
        listed = [(c["id"], c["pinned"]) for c in client.request("GET", "/api/chats")[1]["chats"] if c["id"] in chats]
        self.assertEqual(listed, [(chats[0], True), (chats[1], True), (chats[2], False)])
        client.reply(chats[2], content="newer")  # activity does not move a chat past the pinned ones
        client.request("PATCH", f"/api/chats/{chats[0]}", {"pinned": False})
        listed = [(c["id"], c["pinned"]) for c in client.request("GET", "/api/chats")[1]["chats"] if c["id"] in chats]
        self.assertEqual(listed, [(chats[1], True), (chats[2], False), (chats[0], False)])
        self.assertEqual(client.request("PATCH", f"/api/chats/{chats[0]}", {"pinned": "yes"})[0].status, 400)


class OldDatabaseTest(unittest.TestCase):
    def test_a_database_from_before_attachments_is_upgraded(self):
        import sqlite3
        sys.path.insert(0, str(ROOT))
        from qwenchat.db import Store
        with tempfile.TemporaryDirectory() as tmp:
            db = sqlite3.connect(Path(tmp) / "chat.db")
            db.executescript("""
                CREATE TABLE chats (id TEXT PRIMARY KEY, title TEXT NOT NULL DEFAULT '', system_prompt TEXT, effort TEXT,
                                    created REAL NOT NULL, updated REAL NOT NULL);
                CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, chat_id TEXT NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
                                       role TEXT NOT NULL, content TEXT NOT NULL DEFAULT '', reasoning TEXT NOT NULL DEFAULT '',
                                       status TEXT NOT NULL DEFAULT 'done', error TEXT, stats TEXT, created REAL NOT NULL);
                INSERT INTO chats VALUES ('oldchat01', 'Old', NULL, NULL, 1, 1);
                INSERT INTO messages(chat_id, role, content, created) VALUES ('oldchat01', 'user', 'from before', 1);
            """)
            db.commit()
            db.close()
            for _ in range(2):  # opening it a second time must not try to add the column again
                store = Store(tmp)
                rows = store.list_messages("oldchat01")
                self.assertEqual([(m["content"], m["attachments"], m["searches"]) for m in rows], [("from before", [], [])])
                self.assertEqual(store.get_chat("oldchat01")["web_search"], "off")
                store.db.close()
            store = Store(tmp)
            store.add_message("oldchat01", "user", "new", attachments=[{"name": "a.txt", "text": "A"}])
            self.assertEqual(store.list_messages("oldchat01")[1]["attachments"], [{"name": "a.txt", "text": "A"}])
            store.db.close()


class SleepTest(Base, unittest.TestCase):
    """A llama-server started with --sleep-idle-seconds unloads the model when idle and loads it for the next request."""

    def model(self, method, path, body=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.fake_port, timeout=10)
        conn.request(method, path, body=json.dumps(body).encode() if body is not None else None)
        data = json.loads(conn.getresponse().read())
        conn.close()
        return data

    def sleep(self, wake):
        self.model("POST", "/_sleep", {"wake": wake})
        time.sleep(1.1)  # the gateway keeps what /props said for a second

    def test_looking_does_not_wake_it(self):
        c = self.client()
        chat = self.new_chat(c)
        c.reply(chat, content="hello")
        self.sleep(0)
        for _ in range(3):
            _, status = c.request("GET", "/api/status")
            self.assertEqual((status["state"], status.get("sleeping"), "busy" in status), ("ready", True, False))
            self.assertEqual(status["n_ctx"], self.N_CTX)
        _, ctx = c.request("GET", f"/api/chats/{chat}/context")
        self.assertFalse(ctx["exact"])  # sizes are estimated instead of waking the model to count
        self.assertGreater(ctx["used"], 0)
        _, view = c.request("GET", f"/api/chats/{chat}")
        self.assertEqual(len(view["messages"]), 2)
        self.assertEqual(self.model("GET", "/_woke"), {"sleeping": True, "woke": []})
        # awake again, the status says so and counts as before
        c.reply(chat, content="again")
        time.sleep(1.1)
        _, status = c.request("GET", "/api/status")
        self.assertEqual((status.get("sleeping"), "busy" in status), (None, False))
        # whether it is answering someone is asked only on request: the asking counts as use, which keeps it awake
        _, status = c.request("GET", "/api/status?busy=1")
        self.assertEqual((status.get("sleeping"), status.get("busy")), (None, False))
        self.sleep(0)
        _, status = c.request("GET", "/api/status?busy=1")
        self.assertEqual((status.get("sleeping"), "busy" in status), (True, False))
        self.assertEqual(self.model("GET", "/_woke"), {"sleeping": True, "woke": []})
        self.model("GET", "/slots")  # awake for the tests that follow

    def test_a_message_wakes_it(self):
        c = self.client()
        chat = self.new_chat(c)
        self.sleep(1.5)
        began = time.time()
        _, events = c.reply(chat, content="hello")
        self.assertGreaterEqual(time.time() - began, 1.4)
        self.assertEqual(events[0], {"t": "phase", "v": "waking"})
        self.assertEqual((events[-1]["status"], events[-1]["error"]), ("done", None))
        _, view = c.request("GET", f"/api/chats/{chat}")
        self.assertTrue(view["messages"][-1]["content"].startswith("You said: hello"))
        self.assertEqual(self.model("GET", "/_woke"), {"sleeping": False, "woke": ["/tokenize"]})

    def test_stop_while_it_wakes(self):
        c = self.client()
        chat = self.new_chat(c)
        self.sleep(6)
        resp, _ = c.request("POST", f"/api/chats/{chat}/send", {"content": "hello"})
        self.assertEqual(resp.status, 200)
        stream = c.events(chat)
        self.assertEqual(next(stream), {"t": "phase", "v": "waking"})
        began = time.time()
        self.assertEqual(c.request("POST", f"/api/chats/{chat}/stop")[0].status, 200)
        end = [e for e in stream][-1]
        self.assertEqual((end["t"], end["status"]), ("end", "stopped"))
        self.assertLess(time.time() - began, 3)
        time.sleep(6)  # let the stand-in finish waking before the next test


class ModelDownTest(unittest.TestCase):
    def test_reply_reports_that_the_model_is_not_running(self):
        with tempfile.TemporaryDirectory() as tmp:
            port = free_port()
            env = dict(os.environ, QWEN_CHAT_CONFIG=str(Path(tmp) / "none.json"),
                       QWEN_CHAT_DATA_DIR=str(Path(tmp) / "data"), QWEN_CHAT_LISTEN_PORT=str(port),
                       QWEN_CHAT_UPSTREAM=f"http://127.0.0.1:{free_port()}", QWEN_CHAT_COOKIE_SECURE="0",
                       QWEN_CHAT_MODEL_CONTROL="0")
            subprocess.run([sys.executable, "-m", "qwenchat", "set-password", "--stdin"], input=PASSWORD + "\n",
                           text=True, cwd=ROOT, env=env, check=True, capture_output=True)
            gateway = subprocess.Popen([sys.executable, "-m", "qwenchat", "serve"], cwd=ROOT, env=env,
                                       stderr=subprocess.DEVNULL)
            try:
                wait_port(port)
                c = Client(port)
                self.assertEqual(c.login()[0].status, 200)
                _, status = c.request("GET", "/api/status")
                self.assertEqual(status["state"], "down")
                _, view = c.request("POST", "/api/chats")
                chat = view["chat"]["id"]
                c.reply(chat, content="anyone there?")
                resp, ctx = c.request("GET", f"/api/chats/{chat}/context")
                self.assertEqual((resp.status, ctx["exact"], ctx["n_ctx"]), (200, False, 0))
                self.assertEqual(ctx["parts"], [{"part": "user", "tokens": round(len("anyone there?") / 3)}])
                _, saved = c.request("GET", f"/api/chats/{chat}")
                self.assertIsNone(saved["live"])
                self.assertEqual(saved["messages"][-1]["status"], "error")
                self.assertIn("not running", saved["messages"][-1]["error"])
            finally:
                gateway.terminate()
                gateway.wait(10)


LAUNCHER = """#!/usr/bin/env python3
# stand-in for a model launcher: starts or stops tests/fake_llama.py on QWEN_STACK_PORT
import os, signal, socket, subprocess, sys, time
port = int(os.environ["QWEN_STACK_PORT"])
pidfile = {pidfile!r}
def busy():
    try:
        socket.create_connection(("127.0.0.1", port), timeout=0.2).close()
        return True
    except OSError:
        return False
if sys.argv[1:] == ["--stop"]:
    try:
        os.kill(int(open(pidfile).read()), signal.SIGTERM)
        os.remove(pidfile)
        print("stopped")
    except (OSError, ValueError):
        print("nothing running")
    sys.exit(0)
if {broken!r}:
    print("this model is broken on purpose")
    sys.exit(3)
if busy():
    print("port busy")
    sys.exit(1)
context = {contexts!r}.get(sys.argv[1][2:] if sys.argv[1:] else "", 4096)
proc = subprocess.Popen([sys.executable, {fake!r}, str(port), str(context)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                        env=dict(os.environ, FAKE_MODEL_PATH={path!r}, **{env!r}), start_new_session=True)
open(pidfile, "w").write(str(proc.pid))
for _ in range(100):
    if busy():
        print("ready", sys.argv[1:])
        sys.exit(0)
    time.sleep(0.1)
sys.exit(1)
"""


class ModelSwitchTest(unittest.TestCase):
    """Several models, one at a time on the port: listing, switching, falling back, and replies that wait."""

    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        base = Path(cls.tmp.name)
        cls.fake_port, cls.port = free_port(), free_port()
        models = {}
        # a: its own context size for each mode, and thinking levels without "off" (like Muse Glimmer);
        # b: no modes, and no "medium" (like Qwen4)
        contexts = {"short": 4096, "everyday": 8192}
        for name, path, broken, modes, efforts, rejected in (
                ("a", "/models/alpha.gguf", False, ["short", "everyday"], "low,medium,high,xhigh", "minimal,max"),
                ("b", "/models/beta.gguf", False, [], "low,high,xhigh", "minimal,medium,max"),
                ("broken", "/models/gamma.gguf", True, [], "", "")):
            launcher = base / f"launch-{name}"
            launcher.write_text(LAUNCHER.format(pidfile=str(base / "server.pid"), broken=broken,
                                                fake=str(ROOT / "tests/fake_llama.py"), path=path,
                                                contexts=contexts if modes else {},
                                                env={"FAKE_EFFORTS": efforts, "FAKE_EFFORTS_REJECTED": rejected}))
            launcher.chmod(0o755)
            models[name] = {"label": name.upper(), "launcher": str(launcher), "modes": modes,
                            "match": path.split("/")[-1].split(".")[0]}
        models["a"].update(default_mode="everyday", contexts=contexts, efforts={"none": "low"}, vram={"short": 5000, "nosuch": 1})
        models["b"].update(vram=3000)
        env = dict(os.environ, QWEN_CHAT_CONFIG=str(base / "none.json"), QWEN_CHAT_DATA_DIR=str(base / "data"),
                   QWEN_CHAT_LISTEN_PORT=str(cls.port), QWEN_CHAT_UPSTREAM=f"http://127.0.0.1:{cls.fake_port}",
                   QWEN_CHAT_COOKIE_SECURE="0", QWEN_CHAT_MODEL_CONTROL="1", QWEN_CHAT_MODELS=json.dumps(models))
        env.pop("XDG_RUNTIME_DIR", None)  # no systemd scopes for the stand-in servers
        subprocess.run([sys.executable, "-m", "qwenchat", "set-password", "--stdin"], input=PASSWORD + "\n",
                       text=True, cwd=ROOT, env=env, check=True, capture_output=True)
        cls.gateway = subprocess.Popen([sys.executable, "-m", "qwenchat", "serve"], cwd=ROOT, env=env,
                                       stderr=subprocess.DEVNULL)
        wait_port(cls.port)
        cls.c = Client(cls.port)
        assert cls.c.login()[0].status == 200

    @classmethod
    def tearDownClass(cls):
        subprocess.run([str(Path(cls.tmp.name) / "launch-a"), "--stop"],
                       env=dict(os.environ, QWEN_STACK_PORT=str(cls.fake_port)), capture_output=True)
        cls.gateway.terminate()
        cls.gateway.wait(10)
        cls.tmp.cleanup()

    def settle(self):
        for _ in range(200):
            _, st = self.c.request("GET", "/api/models")
            if not st.get("switching") and not (st.get("job") or {}).get("running"):
                return st
            time.sleep(0.1)
        self.fail(f"the switch did not end: {st}")

    def switch(self, model, **extra):
        resp, st = self.c.request("POST", "/api/model/switch", {"model": model, **extra})
        self.assertEqual(resp.status, 200, st)
        return self.settle()

    def test_1_list_switch_and_fall_back(self):
        c = self.c
        self.assertEqual(Client(self.port).request("GET", "/api/models")[0].status, 401)
        self.assertEqual(Client(self.port).request("POST", "/api/model/switch", {"model": "a"})[0].status, 401)
        _, st = c.request("GET", "/api/models")
        self.assertEqual([m["id"] for m in st["models"]], ["a", "b", "broken"])
        self.assertEqual(st["state"], "down")
        # what each takes of the graphics memory, as the config says it: by mode, "" for a model without modes
        self.assertEqual([m["vram"] for m in st["models"]], [{"short": 5000}, {"": 3000}, {}])
        self.assertEqual(c.request("POST", "/api/model/switch", {"model": "nope"})[0].status, 400)
        self.assertEqual(c.request("POST", "/api/model/switch", {"model": "b", "mode": "short"})[0].status, 400)

        st = self.switch("a")
        self.assertEqual((st["model"], st["state"]), ("a", "ready"))
        self.assertEqual(st["mode"], "everyday")  # told by the context size the model's own mode starts it with
        resp, _ = c.request("POST", "/api/model/switch", {"model": "a", "mode": "short"})
        self.assertEqual(resp.status, 200)
        self.assertEqual(self.settle()["mode"], "short")
        resp, st = c.request("POST", "/api/model/switch", {"model": "a", "mode": "short"})
        self.assertEqual((resp.status, st["mode"], bool(st.get("switching"))), (200, "short", False))  # runs as asked
        st = self.switch("b")
        self.assertEqual((st["model"], st["state"], st["job"]["action"], st["job"]["code"]), ("b", "ready", "switch", 0))
        self.assertIsNone(st["mode"])  # b has no modes even though its context size could be a mode's

        st = self.switch("broken")
        self.assertEqual(st["model"], "b")  # back to the one that ran before
        self.assertEqual(st["job"]["fell_back"], "b")
        self.assertIn("did not start", st["job"]["error"])
        self.assertNotEqual(st["job"]["code"], 0)

        # an older client that names only a mode gets the model that has it
        resp, _ = c.request("POST", "/api/model/start", {"mode": "short", "replace": True})
        self.assertEqual(resp.status, 200)
        st = self.settle()
        self.assertEqual(st["model"], "a")

    def test_2_a_reply_that_names_another_model_switches_first(self):
        c = self.c
        self.switch("b")
        _, view = c.request("POST", "/api/chats")
        chat = view["chat"]["id"]
        resp, _ = c.request("POST", f"/api/chats/{chat}/send", {"content": "hello", "model": "a"})
        self.assertEqual(resp.status, 200)
        events = list(c.events(chat))
        self.assertIn({"t": "phase", "v": "switching"}, events)
        self.assertEqual(events[-1]["status"], "done", events[-1])
        _, st = c.request("GET", "/api/models")
        self.assertEqual(st["model"], "a")
        self.assertEqual(c.request("POST", f"/api/chats/{chat}/send", {"content": "x", "model": "zzz"})[0].status, 400)

    def test_4_a_thinking_level_the_model_lacks_becomes_one_it_has(self):
        c = self.c

        def sent_for(effort):
            _, view = c.request("POST", "/api/chats")
            chat = view["chat"]["id"]
            self.assertEqual(c.request("PATCH", f"/api/chats/{chat}", {"effort": effort})[0].status, 200)
            self.assertEqual(c.request("POST", f"/api/chats/{chat}/send", {"content": "hello"})[0].status, 200)
            end = list(c.events(chat))[-1]
            self.assertEqual((end["status"], end.get("error")), ("done", None))
            conn = http.client.HTTPConnection("127.0.0.1", self.fake_port, timeout=5)
            conn.request("GET", "/_requests")
            requests = json.loads(conn.getresponse().read())
            conn.close()
            return requests[-1].get("reasoning_effort")

        self.switch("a")  # low, medium, high, xhigh; "none" is sent as "low" (its "efforts" in the config)
        self.assertEqual([sent_for(e) for e in ("none", "minimal", "medium", "max")], ["low", "low", "medium", "xhigh"])
        self.switch("b")  # low, high, xhigh: a chat set to medium on the other model still gets an answer
        self.assertEqual([sent_for(e) for e in ("none", "medium", "high", "max")], ["none", "high", "high", "xhigh"])

    def test_3_a_reply_during_a_switch_waits_for_it(self):
        c = self.c
        self.switch("a")
        _, view = c.request("POST", "/api/chats")
        chat = view["chat"]["id"]
        self.assertEqual(c.request("POST", "/api/model/switch", {"model": "b"})[0].status, 200)
        self.assertEqual(c.request("POST", "/api/model/switch", {"model": "a"})[0].status, 409)
        resp, _ = c.request("POST", f"/api/chats/{chat}/send", {"content": "hello"})
        self.assertEqual(resp.status, 200)
        events = list(c.events(chat))
        self.assertIn({"t": "phase", "v": "switching"}, events)
        self.assertEqual(events[-1]["status"], "done", events[-1])
        self.assertEqual(self.settle()["model"], "b")


if __name__ == "__main__":
    unittest.main()
