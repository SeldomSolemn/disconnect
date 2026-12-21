"""What the gateway does for a model that runs on the phone: the files it hands out, in parts when asked, and
the three requests the phone makes of this machine (ask the model here, search the web, keep an exchange).

The model files of these tests are a few kilobytes of made-up bytes: nothing is downloaded and no model runs.

    python3 -m unittest tests.test_phone -v
"""

import hashlib
import http.client
import json
import os
import sys
import tempfile
import time
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "tests"))

from qwenchat import config, phone  # noqa: E402
from test_gateway import Base, FakeSearch  # noqa: E402

DUMMY = bytes(range(256)) * 20 + b"the end"  # 5127 bytes, and every part of it tells where it is from
PINNED = b"GGUF" + b"\x07" * 3000


class RangeHeaderTest(unittest.TestCase):
    def test_what_a_range_header_asks_for(self):
        for header, want in [
            (None, None), ("", None), ("bytes=0-", (0, 99)), ("bytes=10-19", (10, 19)), ("bytes=90-500", (90, 99)),
            ("bytes=-10", (90, 99)), ("bytes=-500", (0, 99)), ("bytes = 5 - 5", (5, 5)), ("bytes=99-", (99, 99)),
            # what is not one plain range is answered with the whole file
            ("bytes=0-1,5-6", None), ("items=0-5", None), ("bytes=-", None), ("bytes=abc", None), ("bytes=20-10", None),
        ]:
            self.assertEqual(phone.byte_range(header, 100), want, header)
        for header in ("bytes=100-", "bytes=500-600", "bytes=-0"):
            with self.assertRaises(phone.RangeError, msg=header):
                phone.byte_range(header, 100)

    def test_ids_are_safe_in_a_url(self):
        self.assertEqual(phone.model_id("Qwen3.5-4B-Q4_K_M.gguf"), "qwen3.5-4b-q4_k_m")
        self.assertEqual(phone.model_id("My Model (v2).GGUF"), "my-model-v2")
        self.assertEqual(phone.model_id("..gguf"), "model")
        for name in ("Qwen3.5-4B-Q4_K_M.gguf", "My Model (v2).GGUF", "ünï.gguf", "a" * 300 + ".gguf"):
            self.assertTrue(phone.ID.fullmatch(phone.model_id(name)), name)


class FolderSettingTest(unittest.TestCase):
    def load(self, **env):
        keep = dict(os.environ)
        try:
            for key in ("QWEN_CHAT_PHONE_MODELS_DIR", "DISCONNECT_PHONE_MODELS_DIR"):
                os.environ.pop(key, None)
            os.environ["QWEN_CHAT_CONFIG"] = "/nonexistent/config.json"
            os.environ.update(env)
            return config.load()["phone_models_dir"]
        finally:
            os.environ.clear()
            os.environ.update(keep)

    def test_default_and_both_environment_names(self):
        self.assertEqual(self.load(), str(Path("~/.local/share/qwen-chat/phone").expanduser()))
        self.assertEqual(self.load(DISCONNECT_PHONE_MODELS_DIR="/tmp/a"), "/tmp/a")
        self.assertEqual(self.load(QWEN_CHAT_PHONE_MODELS_DIR="/tmp/b"), "/tmp/b")
        self.assertEqual(self.load(QWEN_CHAT_PHONE_MODELS_DIR="/tmp/b", DISCONNECT_PHONE_MODELS_DIR="/tmp/a"), "/tmp/b")


class PhoneModelsTest(Base, unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.models = tempfile.TemporaryDirectory()
        folder = Path(cls.models.name)
        (folder / "Tiny-Test-Q4_K_M.gguf").write_bytes(DUMMY)
        (folder / "pinned.gguf").write_bytes(PINNED)
        (folder / "wrong.gguf").write_bytes(b"GGUF not what the manifest says")
        (folder / "notes.txt").write_text("not a model")
        (folder / ".hidden.gguf").write_bytes(b"GGUF")
        outside = Path(cls.models.name + "-outside.gguf")
        outside.write_bytes(b"GGUF outside the folder")
        cls.outside = outside
        os.symlink(outside, folder / "link.gguf")
        (folder / "manifest.json").write_text(json.dumps({"models": [
            {"filename": "pinned.gguf", "id": "pinned-model", "name": "Pinned model", "context_default": 4096,
             "sha256": hashlib.sha256(PINNED).hexdigest().upper()},
            {"filename": "wrong.gguf", "sha256": "0" * 64},
            {"filename": "gone.gguf", "name": "Listed but not there"},
        ]}))
        cls.EXTRA_ENV = {"DISCONNECT_PHONE_MODELS_DIR": cls.models.name}
        super().setUpClass()

    @classmethod
    def tearDownClass(cls):
        super().tearDownClass()
        cls.outside.unlink()
        cls.models.cleanup()

    def listed(self, client):
        """The list once the gateway has read every file (it hashes them in the background)."""
        for _ in range(100):
            resp, body = client.request("GET", "/api/phone-models")
            self.assertEqual(resp.status, 200)
            if all(m["sha256"] for m in body["models"]):
                return {m["id"]: m for m in body["models"]}
            time.sleep(0.05)
        self.fail("the files were never hashed")

    def fetch(self, client, path, headers=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)
        conn.request("GET", path, headers={"Cookie": client.cookie or "", **(headers or {})})
        resp = conn.getresponse()
        data = resp.read()
        conn.close()
        return resp, data

    def test_only_for_those_signed_in(self):
        c = self.client(signed_in=False)
        self.assertEqual(c.request("GET", "/api/phone-models")[0].status, 401)
        self.assertEqual(self.fetch(c, "/api/phone-models/tiny-test-q4_k_m/file")[0].status, 401)
        self.assertEqual(c.request("POST", "/api/ask", {"prompt": "hello"})[0].status, 401)
        self.assertEqual(c.request("POST", "/api/search", {"query": "hello"})[0].status, 401)

    def test_the_list_is_the_manifest_the_app_downloads_from(self):
        models = self.listed(self.client())
        self.assertEqual(sorted(models), ["pinned-model", "tiny-test-q4_k_m", "wrong"])  # no text file, hidden file or link
        tiny = models["tiny-test-q4_k_m"]
        self.assertEqual(tiny, {
            "id": "tiny-test-q4_k_m", "name": "Tiny-Test-Q4_K_M", "filename": "Tiny-Test-Q4_K_M.gguf",
            "size_bytes": len(DUMMY), "sha256": hashlib.sha256(DUMMY).hexdigest(), "context_default": 8192,
            "download_url": "/api/phone-models/tiny-test-q4_k_m/file",
        })
        pinned = models["pinned-model"]
        self.assertEqual((pinned["name"], pinned["context_default"], pinned["filename"]), ("Pinned model", 4096, "pinned.gguf"))
        self.assertEqual(pinned["sha256"], hashlib.sha256(PINNED).hexdigest())
        self.assertNotIn("error", pinned)
        self.assertIn("does not match", models["wrong"]["error"])

    def test_the_whole_file(self):
        c = self.client()
        self.listed(c)
        resp, data = self.fetch(c, "/api/phone-models/tiny-test-q4_k_m/file")
        self.assertEqual(resp.status, 200)
        self.assertEqual(data, DUMMY)
        self.assertEqual(resp.getheader("Content-Length"), str(len(DUMMY)))
        self.assertEqual(resp.getheader("Accept-Ranges"), "bytes")
        self.assertEqual(resp.getheader("Content-Type"), "application/octet-stream")
        self.assertEqual(resp.getheader("ETag"), f'"{hashlib.sha256(DUMMY).hexdigest()}"')
        self.assertIsNone(resp.getheader("Content-Range"))
        self.assertEqual(resp.getheader("X-Content-Type-Options"), "nosniff")

    def test_parts_of_the_file(self):
        c = self.client()
        self.listed(c)
        size = len(DUMMY)
        for header, first, last in [("bytes=0-0", 0, 0), ("bytes=100-199", 100, 199), ("bytes=5000-", 5000, size - 1),
                                    ("bytes=-7", size - 7, size - 1), ("bytes=4000-999999", 4000, size - 1)]:
            resp, data = self.fetch(c, "/api/phone-models/tiny-test-q4_k_m/file", {"Range": header})
            self.assertEqual(resp.status, 206, header)
            self.assertEqual(data, DUMMY[first:last + 1], header)
            self.assertEqual(resp.getheader("Content-Range"), f"bytes {first}-{last}/{size}", header)
            self.assertEqual(resp.getheader("Content-Length"), str(last - first + 1), header)

    def test_a_download_that_broke_off_goes_on_where_it_stopped(self):
        c = self.client()
        self.listed(c)
        path = "/api/phone-models/tiny-test-q4_k_m/file"
        resp, first = self.fetch(c, path, {"Range": "bytes=0-1999"})
        etag = resp.getheader("ETag")
        resp, rest = self.fetch(c, path, {"Range": "bytes=2000-", "If-Range": etag})
        self.assertEqual(resp.status, 206)
        self.assertEqual(hashlib.sha256(first + rest).hexdigest(), hashlib.sha256(DUMMY).hexdigest())
        # the file is another one than the part the client has: it gets all of it, not a part that does not fit
        resp, whole = self.fetch(c, path, {"Range": "bytes=2000-", "If-Range": '"some-older-file"'})
        self.assertEqual((resp.status, whole), (200, DUMMY))

    def test_a_part_the_file_does_not_have(self):
        c = self.client()
        self.listed(c)
        resp, data = self.fetch(c, "/api/phone-models/tiny-test-q4_k_m/file", {"Range": f"bytes={len(DUMMY)}-"})
        self.assertEqual((resp.status, data), (416, b""))
        self.assertEqual(resp.getheader("Content-Range"), f"bytes */{len(DUMMY)}")

    def test_what_is_not_handed_out(self):
        c = self.client()
        self.listed(c)
        resp, data = self.fetch(c, "/api/phone-models/wrong/file")
        self.assertEqual(resp.status, 409)  # it is not the file its manifest entry pins
        self.assertNotIn(b"GGUF", data)
        for path in ("/api/phone-models/nothing/file", "/api/phone-models/link/file", "/api/phone-models/notes.txt/file",
                     "/api/phone-models/manifest.json/file", "/api/phone-models/.hidden/file"):
            self.assertEqual(self.fetch(c, path)[0].status, 404, path)
        for path in ("/api/phone-models/../config/file", "/api/phone-models/%2e%2e/file", "/api/phone-models/A/file"):
            self.assertIn(self.fetch(c, path)[0].status, (400, 404), path)

    def test_a_file_added_later_is_listed_and_a_changed_one_is_read_again(self):
        c = self.client()
        self.listed(c)
        path = Path(self.models.name) / "later.gguf"
        path.write_bytes(b"GGUF first")
        try:
            self.assertEqual(self.listed(c)["later"]["sha256"], hashlib.sha256(b"GGUF first").hexdigest())
            path.write_bytes(b"GGUF second, and longer")
            later = self.listed(c)["later"]
            self.assertEqual((later["sha256"], later["size_bytes"]), (hashlib.sha256(b"GGUF second, and longer").hexdigest(), 23))
        finally:
            path.unlink()
        self.assertNotIn("later", self.listed(c))


class ManifestDownloadUrlTest(unittest.TestCase):
    """manifest.json can send the app to an https address elsewhere for a model, pinned by its SHA-256."""

    ELSEWHERE = "https://example.invalid/models/resolve/main/Tiny-Test-Q4_K_M.gguf"
    REMOTE_SHA = "ab" * 32

    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.data = tempfile.TemporaryDirectory()
        self.dir = Path(self.folder.name)
        (self.dir / "Tiny-Test-Q4_K_M.gguf").write_bytes(DUMMY)

    def tearDown(self):
        self.folder.cleanup()
        self.data.cleanup()

    def manifest(self, rows):
        (self.dir / "manifest.json").write_text(json.dumps({"models": rows}))

    def listed(self):
        models = phone.PhoneModels({"phone_models_dir": str(self.dir), "data_dir": self.data.name})
        for _ in range(200):
            out = models.list()
            if all(m["sha256"] or m.get("error") for m in out["models"]):
                return models, {m["id"]: m for m in out["models"]}
            time.sleep(0.02)
        self.fail("the files were never hashed")

    def test_a_local_file_can_be_downloaded_from_an_https_address(self):
        self.manifest([{"filename": "Tiny-Test-Q4_K_M.gguf", "name": "Tiny test", "download_url": self.ELSEWHERE}])
        models, listed = self.listed()
        tiny = listed["tiny-test-q4_k_m"]
        self.assertEqual(tiny["download_url"], self.ELSEWHERE)
        self.assertEqual(tiny["sha256"], hashlib.sha256(DUMMY).hexdigest())  # no pin: the gateway's own hash
        self.assertEqual((tiny["name"], tiny["size_bytes"]), ("Tiny test", len(DUMMY)))
        self.assertNotIn("error", tiny)
        self.assertIsNotNone(models.find("tiny-test-q4_k_m"))  # still handed out from here as well
        pinned = hashlib.sha256(DUMMY).hexdigest().upper()
        self.manifest([{"filename": "Tiny-Test-Q4_K_M.gguf", "download_url": self.ELSEWHERE, "sha256": pinned}])
        tiny = self.listed()[1]["tiny-test-q4_k_m"]
        self.assertEqual((tiny["download_url"], tiny["sha256"]), (self.ELSEWHERE, pinned.lower()))

    def test_a_model_hosted_elsewhere_needs_no_file_here(self):
        self.manifest([{"filename": "Elsewhere-Q4_K_M.gguf", "id": "elsewhere", "name": "Elsewhere", "download_url": self.ELSEWHERE,
                        "size_bytes": 123456, "sha256": self.REMOTE_SHA, "context_default": 4096},
                       {"id": "by-id-only", "download_url": self.ELSEWHERE, "size_bytes": 10, "sha256": self.REMOTE_SHA}])
        models, listed = self.listed()
        self.assertEqual(sorted(listed), ["by-id-only", "elsewhere", "tiny-test-q4_k_m"])
        self.assertEqual(listed["elsewhere"], {
            "id": "elsewhere", "name": "Elsewhere", "filename": "Elsewhere-Q4_K_M.gguf", "size_bytes": 123456,
            "sha256": self.REMOTE_SHA, "context_default": 4096, "download_url": self.ELSEWHERE})
        self.assertEqual(listed["by-id-only"]["filename"], "by-id-only.gguf")
        self.assertNotIn("error", listed["by-id-only"])
        self.assertEqual(listed["tiny-test-q4_k_m"]["download_url"], "/api/phone-models/tiny-test-q4_k_m/file")
        self.assertIsNone(models.find("elsewhere"))  # nothing to hand out from here

    def test_only_https_addresses_are_passed_on(self):
        for bad in ("http://example.invalid/model.gguf", "ftp://example.invalid/model.gguf", "//example.invalid/m.gguf",
                    "/api/phone-models/x/file", "https://", 5):
            self.manifest([{"filename": "Tiny-Test-Q4_K_M.gguf", "download_url": bad},
                           {"filename": "Remote.gguf", "download_url": bad, "size_bytes": 10, "sha256": self.REMOTE_SHA}])
            listed = self.listed()[1]
            tiny = listed["tiny-test-q4_k_m"]
            self.assertEqual(tiny["download_url"], "/api/phone-models/tiny-test-q4_k_m/file", bad)
            self.assertIn("https://", tiny["error"], bad)
            remote = listed["remote"]
            self.assertEqual(remote["download_url"], "", bad)
            self.assertIn("https://", remote["error"], bad)

    def test_a_model_hosted_elsewhere_needs_its_size_and_sha256(self):
        self.manifest([{"filename": "No-Size.gguf", "download_url": self.ELSEWHERE, "sha256": self.REMOTE_SHA},
                       {"filename": "No-Hash.gguf", "download_url": self.ELSEWHERE, "size_bytes": 10},
                       {"filename": "Bad-Hash.gguf", "download_url": self.ELSEWHERE, "size_bytes": 10, "sha256": "xyz"}])
        listed = self.listed()[1]
        self.assertIn("size_bytes", listed["no-size"]["error"])
        self.assertIn("sha256", listed["no-hash"]["error"])
        self.assertIn("sha256", listed["bad-hash"]["error"])

    def test_without_a_download_url_nothing_changes(self):
        self.manifest([{"filename": "Gone.gguf", "name": "Listed but not there"}])
        listed = self.listed()[1]
        self.assertEqual(sorted(listed), ["tiny-test-q4_k_m"])  # an entry without a file and without a download_url is not offered
        self.assertEqual(listed["tiny-test-q4_k_m"]["download_url"], "/api/phone-models/tiny-test-q4_k_m/file")


class NoFolderTest(Base, unittest.TestCase):
    EXTRA_ENV = {"DISCONNECT_PHONE_MODELS_DIR": "/nonexistent/phone-models"}

    def test_an_empty_list(self):
        resp, body = self.client().request("GET", "/api/phone-models")
        self.assertEqual((resp.status, body), (200, {"models": []}))


class AskDesktopTest(Base, unittest.TestCase):
    def ask(self, client, body, limit=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)
        conn.request("POST", "/api/ask", body=json.dumps(body).encode(),
                     headers={"Cookie": client.cookie, "X-QC": "1", "Content-Type": "application/json"})
        resp = conn.getresponse()
        events = []
        if resp.status == 200:
            while True:
                line = resp.readline()
                if not line:
                    break
                if line.startswith(b"data:"):
                    events.append(json.loads(line[5:]))
                    if events[-1]["t"] == "end" or (limit and len(events) >= limit):
                        break
        resp.close()  # the connection is the response's by now ("Connection: close"): this is what hangs up
        conn.close()
        return resp, events

    def test_the_model_here_answers_and_is_given_the_question_only(self):
        c = self.client()
        c.request("PATCH", "/api/settings", {"system_prompt": "Always answer in French."})
        before = len(self.upstream_requests())
        resp, events = self.ask(c, {"prompt": "  What is the capital of Peru?  "})
        self.assertEqual(resp.status, 200)
        end = events[-1]
        self.assertEqual((end["t"], end["status"], end["error"]), ("end", "done", None))
        self.assertIn("You said: What is the capital of Peru?", end["content"])
        self.assertEqual("".join(e["d"] for e in events if e["t"] == "c").strip(), end["content"])
        self.assertIn({"t": "phase", "v": "thinking"}, events)
        self.assertNotIn("Let me think", end["content"])  # the answer, not the thinking
        sent = self.upstream_requests()[before:]
        self.assertEqual(len(sent), 1)
        self.assertEqual(sent[0]["messages"], [{"role": "user", "content": "What is the capital of Peru?"}])
        self.assertNotIn("tools", sent[0])
        # and it is no chat: nothing is kept
        self.assertEqual(c.request("GET", "/api/chats")[1]["chats"], [])

    def test_the_thinking_level_goes_along(self):
        c = self.client()
        resp, events = self.ask(c, {"prompt": "Quick one", "effort": "none"})
        self.assertIn("effort: none", events[-1]["content"])
        self.assertNotIn({"t": "phase", "v": "thinking"}, events)

    def test_what_is_refused(self):
        c = self.client()
        for body in ({}, {"prompt": ""}, {"prompt": "   "}, {"prompt": 5}, {"prompt": "x", "effort": "LOUD!"}):
            self.assertEqual(self.ask(c, body)[0].status, 400, body)
        self.assertEqual(self.ask(c, {"prompt": "x" * 200_001})[0].status, 413)
        resp, _ = c.request("POST", "/api/ask", {"prompt": "x"}, csrf=False)
        self.assertEqual(resp.status, 403)

    def test_the_answer_stops_when_the_phone_goes_away(self):
        c = self.client()
        resp, events = self.ask(c, {"prompt": "LOOP"}, limit=6)  # the stand-in never ends this one by itself
        self.assertEqual(resp.status, 200)
        deadline = time.time() + 30
        while time.time() < deadline:
            conn = http.client.HTTPConnection("127.0.0.1", self.fake_port, timeout=5)
            conn.request("GET", "/slots")
            busy = json.loads(conn.getresponse().read())
            conn.close()
            if not any(slot.get("is_processing") for slot in busy):
                return
            time.sleep(0.25)
        self.fail("the model was still answering 30 s after the one who asked had gone")


class AskWithoutModelTest(Base, unittest.TestCase):
    def test_an_error_when_no_model_runs(self):
        self.fake.terminate()
        self.fake.wait(10)
        c = self.client()
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)
        conn.request("POST", "/api/ask", body=b'{"prompt": "anyone there?"}',
                     headers={"Cookie": c.cookie, "X-QC": "1", "Content-Type": "application/json"})
        resp = conn.getresponse()
        events = [json.loads(line[5:]) for line in resp.read().splitlines() if line.startswith(b"data:")]
        conn.close()
        self.assertEqual((events[-1]["status"], events[-1]["error"], events[-1]["content"]), ("error", "The model is not running.", ""))


class PhoneSearchTest(Base, unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.search = FakeSearch()
        cls.EXTRA_ENV = {"QWEN_CHAT_WEB_SEARCH": "1", "QWEN_CHAT_SEARCH_URL": f"http://127.0.0.1:{cls.search.port}/mcp"}
        super().setUpClass()

    @classmethod
    def tearDownClass(cls):
        super().tearDownClass()
        cls.search.close()

    def test_a_search_for_the_phone(self):
        c = self.client()
        resp, body = c.request("POST", "/api/search", {"query": "tide tables"})
        self.assertEqual(resp.status, 200)
        self.assertIn("All about tide tables.", body["text"])
        self.assertEqual([r["url"] for r in body["results"]], ["https://example.org/one", "https://example.org/two?a=1"])
        self.assertEqual(self.search.queries()[-1], "tide tables")
        self.assertEqual(c.request("POST", "/api/search", {"query": " "})[0].status, 400)
        resp, body = c.request("POST", "/api/search", {"query": "FAIL please"})
        self.assertEqual(resp.status, 502)
        self.assertIn("HTTP 500", body["error"])


class SearchOffTest(Base, unittest.TestCase):
    def test_refused_when_the_server_has_no_web_search(self):
        resp, body = self.client().request("POST", "/api/search", {"query": "tide tables"})
        self.assertEqual(resp.status, 409)


class AppendTest(Base, unittest.TestCase):
    EXCHANGE = [
        {"role": "user", "content": "What time is it on the phone?"},
        {"role": "assistant", "content": "It is noon.", "reasoning": "I looked at the clock.", "status": "done",
         "stats": {"tok_s": 11.5, "completion_tokens": 6, "prompt_tokens": 40, "total_s": 2.1, "model": "Tiny", "secret": "x"},
         "calls": [{"kind": "time", "label": "Clock", "out": "Sunday 12:00"},
                   {"kind": "desktop", "label": "Desktop model", "query": "Is noon midday?", "out": "Yes.",
                    "results": [{"title": "x", "url": "javascript:alert(1)"}, {"title": "Fine", "url": "https://example.org/"}]}]},
    ]

    def test_an_exchange_with_the_phone_model_is_kept_in_the_chat(self):
        c = self.client()
        chat = self.new_chat(c)
        resp, view = c.request("POST", f"/api/chats/{chat}/append", {"messages": self.EXCHANGE})
        self.assertEqual(resp.status, 200)
        self.assertIsNone(view["live"])  # no reply was started
        self.assertEqual(view["chat"]["title"], "What time is it on the phone?")
        user, reply = view["messages"]
        self.assertEqual((user["role"], user["content"]), ("user", "What time is it on the phone?"))
        self.assertEqual((reply["role"], reply["content"], reply["reasoning"], reply["status"]),
                         ("assistant", "It is noon.", "I looked at the clock.", "done"))
        self.assertEqual(reply["stats"], {"tok_s": 11.5, "completion_tokens": 6, "prompt_tokens": 40, "total_s": 2.1,
                                          "model": "Tiny", "by": "phone"})
        self.assertEqual([(s["kind"], s["label"], s.get("out")) for s in reply["searches"]],
                         [("time", "Clock", "Sunday 12:00"), ("desktop", "Desktop model", "Yes.")])
        self.assertEqual(reply["searches"][1]["results"], [{"title": "Fine", "url": "https://example.org/"}])

    def test_the_model_here_then_reads_it_as_plain_messages(self):
        c = self.client()
        chat = self.new_chat(c)
        c.request("POST", f"/api/chats/{chat}/append", {"messages": self.EXCHANGE})
        before = len(self.upstream_requests())
        view, events = c.reply(chat, content="And now on the desktop?")
        self.assertEqual(events[-1]["status"], "done")
        sent = self.upstream_requests()[before:][-1]["messages"]
        self.assertEqual([(m["role"], m["content"]) for m in sent if m["role"] != "system"], [
            ("user", "What time is it on the phone?"), ("assistant", "It is noon."), ("user", "And now on the desktop?")])
        self.assertFalse(any(m.get("tool_calls") for m in sent))  # the phone's own tool calls are not replayed here
        # and the window's breakdown counts it the same way
        resp, context = c.request("GET", f"/api/chats/{chat}/context")
        self.assertEqual(resp.status, 200)

    def test_a_reply_written_again_on_the_phone_and_an_edit(self):
        c = self.client()
        chat = self.new_chat(c)
        _, view = c.request("POST", f"/api/chats/{chat}/append", {"messages": self.EXCHANGE})
        again = {"role": "assistant", "content": "It is 12:00.", "status": "stopped"}
        resp, view = c.request("POST", f"/api/chats/{chat}/append", {"messages": [again], "regenerate": True})
        self.assertEqual([(m["role"], m["content"], m["status"]) for m in view["messages"]],
                         [("user", "What time is it on the phone?", "done"), ("assistant", "It is 12:00.", "stopped")])
        first = view["messages"][0]["id"]
        resp, view = c.request("POST", f"/api/chats/{chat}/append", {
            "messages": [{"role": "user", "content": "Edited"}, {"role": "assistant", "content": "Answer to the edit"}],
            "replace_from": first})
        self.assertEqual([m["content"] for m in view["messages"]], ["Edited", "Answer to the edit"])
        resp, _ = c.request("POST", f"/api/chats/{chat}/append", {"messages": [again], "replace_from": 999999})
        self.assertEqual(resp.status, 404)

    def test_what_is_refused(self):
        c = self.client()
        chat = self.new_chat(c)
        for body in ({}, {"messages": "x"}, {"messages": [{"role": "system", "content": "x"}]}, {"messages": [{"role": "user", "content": " "}]},
                     {"messages": [{"role": "assistant", "content": 5}]}, {"messages": [{"role": "assistant", "content": "x", "status": "generating"}]},
                     {"messages": [{"role": "user", "content": "x"}] * 401}):
            self.assertEqual(c.request("POST", f"/api/chats/{chat}/append", body)[0].status, 400, str(body)[:80])
        self.assertEqual(c.request("POST", "/api/chats/nosuchchat/append", {"messages": []})[0].status, 404)
        self.assertEqual(c.request("GET", f"/api/chats/{chat}")[1]["messages"], [])  # a refused request adds nothing

    def test_not_while_a_reply_is_being_written(self):
        c = self.client()
        chat = self.new_chat(c)
        c.request("POST", f"/api/chats/{chat}/send", {"content": "SLOW"})
        resp, _ = c.request("POST", f"/api/chats/{chat}/append", {"messages": self.EXCHANGE})
        self.assertEqual(resp.status, 409)
        c.request("POST", f"/api/chats/{chat}/stop")


if __name__ == "__main__":
    unittest.main()
