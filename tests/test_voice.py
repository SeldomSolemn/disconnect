"""What the gateway does for the app's voice mode. The listening and the speaking happen on the phone; here are
the three things a phone needs from this machine for it:

    the "final" event of a reply, before which nothing may be read aloud
    the note the model reads after a message that was spoken
    the list of the voice files, and the ones that lie in the voice folder

Nothing is downloaded and no sound is made: the model is the stand-in, the voice files are made-up bytes.

    python3 -m unittest tests.test_voice -v
"""

import hashlib
import json
import sys
import tempfile
import time
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "tests"))

from qwenchat import voice  # noqa: E402
from qwenchat.gen import VOICE_NOTE, with_voice_note  # noqa: E402
from test_gateway import Base, FakeSearch  # noqa: E402

HEARS = b"lmgg" + bytes(range(200)) * 9
SPEAKS = b"GGUF" + b"\x02" * 4000
VOICES = b"GGUF" + b"\x03" * 2500


def spoken(events):
    """What a client that reads the reply aloud would have said: the answer as it stood from "final" on.

    Fails the way the app must not: by speaking text that is later taken back.
    """
    answer, final, said = "", False, ""
    for event in events:
        if event["t"] == "c":
            answer += event["d"]
        elif event["t"] == "answer":
            assert not final, "the answer was changed after it was called final"
            answer = event["d"]
        elif event["t"] == "final":
            assert not final, "final came twice"
            final = True
        if final:
            said = answer
    return said, final


class FinalWithoutToolsTest(Base, unittest.TestCase):
    def test_a_reply_without_tools_is_final_from_its_first_word(self):
        client = self.client()
        chat = self.new_chat(client)
        _, events = client.reply(chat, content="hello there")
        kinds = [e["t"] for e in events]
        self.assertEqual(kinds.count("final"), 1)
        self.assertLess(kinds.index("final"), kinds.index("c"))  # so the first sentence can be spoken as it is written
        said, final = spoken(events)
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertTrue(final)
        self.assertEqual(said, view["messages"][-1]["content"])

    def test_a_client_that_joins_late_is_told(self):
        client = self.client()
        chat = self.new_chat(client)
        client.request("POST", f"/api/chats/{chat}/send", {"content": "SLOW please"})
        for event in client.events(chat):
            if event["t"] == "c":
                break
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertIs(view["live"]["final"], True)
        client.request("POST", f"/api/chats/{chat}/stop")

    def test_a_stopped_reply_ends_as_stopped(self):
        client = self.client()
        chat = self.new_chat(client)
        client.request("POST", f"/api/chats/{chat}/send", {"content": "SLOW please"})
        last, asked = None, False
        for event in client.events(chat):
            if event["t"] == "c" and not asked:
                asked = True
                client.request("POST", f"/api/chats/{chat}/stop")
            last = event
        self.assertEqual((last["t"], last["status"]), ("end", "stopped"))  # the app stops speaking on it


class FinalWithToolsTest(Base, unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.search = FakeSearch()
        cls.EXTRA_ENV = {"QWEN_CHAT_WEB_SEARCH": "1", "QWEN_CHAT_SEARCH_URL": f"http://127.0.0.1:{cls.search.port}/mcp"}
        super().setUpClass()

    @classmethod
    def tearDownClass(cls):
        super().tearDownClass()
        cls.search.close()

    def chat_with_search(self, client):
        chat = self.new_chat(client)
        client.request("PATCH", f"/api/chats/{chat}", {"web_search": "auto"})
        return chat

    def test_a_line_before_a_call_is_never_final(self):
        client = self.client()
        chat = self.chat_with_search(client)
        _, events = client.reply(chat, content="NARRATE SEARCH owls")
        self.assertEqual(events[-1]["status"], "done", events[-1])
        kinds = [e["t"] for e in events]
        self.assertEqual(kinds.count("final"), 1)
        # the line the model wrote with its call was shown, taken back, and only then came the answer
        taken_back = kinds.index("answer")
        self.assertLess(kinds.index("c"), taken_back)
        self.assertLess(taken_back, kinds.index("final"))
        self.assertLess(max(i for i, e in enumerate(events) if e["t"] == "s"), kinds.index("final"))
        said, _ = spoken(events)
        self.assertTrue(said.startswith("From the search:"), said)
        self.assertNotIn("Looking that up now.", said)
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertEqual(said, view["messages"][-1]["content"])

    def test_with_tools_on_offer_the_answer_is_final_when_its_round_ends(self):
        client = self.client()
        chat = self.chat_with_search(client)
        _, events = client.reply(chat, content="no search needed here")  # tools offered, none used
        self.assertIn("tools", self.upstream_requests()[-1])
        kinds = [e["t"] for e in events]
        self.assertEqual(kinds.count("final"), 1)
        # until the round is over a call could still follow, so nothing in it is final before its last piece
        self.assertGreater(kinds.index("final"), max(i for i, kind in enumerate(kinds) if kind == "c"))
        self.assertLess(kinds.index("final"), kinds.index("end"))
        self.assertEqual(spoken(events)[0], "".join(e["d"] for e in events if e["t"] == "c"))

    def test_a_live_view_before_the_answer_is_not_final(self):
        client = self.client()
        chat = self.new_chat(client)
        client.request("PATCH", f"/api/chats/{chat}", {"web_search": "ask"})
        client.request("POST", f"/api/chats/{chat}/send", {"content": "SEARCH wrens"})
        for event in client.events(chat):
            if event["t"] == "s" and event["state"] == "ask":
                break
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertIs(view["live"]["final"], False)
        client.request("POST", f"/api/chats/{chat}/stop")


class SpokenMessageTest(Base, unittest.TestCase):
    def last_user(self):
        return [m for m in self.upstream_requests()[-1]["messages"] if m["role"] == "user"]

    def test_the_model_is_told_and_the_message_is_kept_as_it_was_said(self):
        client = self.client()
        chat = self.new_chat(client)
        client.reply(chat, content="what is the weather like", voice=True)
        self.assertEqual(self.last_user()[-1]["content"], "what is the weather like\n\n" + VOICE_NOTE)
        _, view = client.request("GET", f"/api/chats/{chat}")
        self.assertEqual((view["messages"][0]["content"], view["messages"][0]["voice"]), ("what is the weather like", True))
        self.assertEqual(view["chat"]["title"], "what is the weather like")

    def test_the_note_stays_with_its_message_so_the_start_of_the_prompt_does_not_change(self):
        client = self.client()
        chat = self.new_chat(client)
        client.reply(chat, content="first, said aloud", voice=True)
        first = self.upstream_requests()[-1]
        client.reply(chat, content="second, typed")
        second = self.upstream_requests()[-1]
        client.reply(chat, content="third, said aloud", voice=True)
        third = self.upstream_requests()[-1]
        # each request begins with the one before it, message for message: the model's cache stays good
        self.assertEqual(second["messages"][:len(first["messages"])], first["messages"])
        self.assertEqual(third["messages"][:len(second["messages"])][::2], second["messages"][::2])
        users = [m["content"] for m in third["messages"] if m["role"] == "user"]
        self.assertEqual([u.endswith(VOICE_NOTE) for u in users], [True, False, True])
        self.assertEqual([m["role"] for m in third["messages"]][0], "user")  # no system message was made for it

    def test_only_true_counts_and_typed_messages_are_untouched(self):
        client = self.client()
        chat = self.new_chat(client)
        for value in (False, "yes", 1, None):
            client.reply(chat, content="typed", voice=value)
            self.assertEqual(self.last_user()[-1]["content"], "typed")
        self.assertEqual(with_voice_note("a", False), "a")
        self.assertEqual(with_voice_note("a", True), "a\n\n" + VOICE_NOTE)

    def test_a_spoken_message_that_waits_its_turn(self):
        client = self.client()
        chat = self.new_chat(client)
        client.request("POST", f"/api/chats/{chat}/send", {"content": "SLOW first"})
        resp, _ = client.request("POST", f"/api/chats/{chat}/send", {"content": "and this was said", "voice": True, "when": "steer"})
        self.assertEqual(resp.status, 200)
        list(client.events(chat))
        for _ in range(200):
            _, view = client.request("GET", f"/api/chats/{chat}")
            if len(view["messages"]) == 4 and view["messages"][-1]["status"] != "generating":
                break
            time.sleep(0.05)
        self.assertEqual([m.get("voice") for m in view["messages"] if m["role"] == "user"], [False, True])
        self.assertTrue(self.last_user()[-1]["content"].endswith(VOICE_NOTE))

    def test_an_exchange_kept_from_the_phone(self):
        client = self.client()
        chat = self.new_chat(client)
        resp, view = client.request("POST", f"/api/chats/{chat}/append", {"messages": [
            {"role": "user", "content": "said to the phone", "voice": True},
            {"role": "assistant", "content": "Answered on the phone.", "stats": {"model": "tiny"}},
        ]})
        self.assertEqual(resp.status, 200, view)
        self.assertIs(view["messages"][0]["voice"], True)
        client.reply(chat, content="and typed to the desktop")
        self.assertEqual([u["content"].endswith(VOICE_NOTE) for u in self.last_user()], [True, False])


class CatalogTest(unittest.TestCase):
    def test_every_file_is_pinned(self):
        self.assertEqual(tuple(voice.CATALOG), voice.ROLES)
        for role, entry in voice.CATALOG.items():
            self.assertRegex(entry["download_url"], r"^https://huggingface\.co/[\w.-]+/[\w.-]+/resolve/[0-9a-f]{40}/", role)
            self.assertTrue(entry["download_url"].endswith("/" + entry["filename"]), role)
            self.assertRegex(entry["sha256"], r"^[0-9a-f]{64}$", role)
            self.assertGreater(entry["size_bytes"], 1_000_000, role)
            self.assertEqual(voice.role_of(entry["filename"]), role)

    def test_what_a_file_name_says(self):
        for name, role in [("ggml-small.en-q5_1.bin", "stt"), ("GGML-TINY.BIN", "stt"), ("mmproj-phonon-31m-en-tilly-F32.gguf", "tts_voices"),
                           ("MMPROJ-x.gguf", "tts_voices"), ("phonon-31m-en-Q8_0.gguf", "tts"), ("anything.gguf", "tts")]:
            self.assertEqual(voice.role_of(name), role, name)


class VoiceFilesTest(Base, unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.models = tempfile.TemporaryDirectory()
        cls.folder = Path(cls.models.name)
        (cls.folder / "Chat-Model-Q4_K_M.gguf").write_bytes(b"GGUF a chat model")
        cls.EXTRA_ENV = {"DISCONNECT_PHONE_MODELS_DIR": cls.models.name}
        super().setUpClass()

    @classmethod
    def tearDownClass(cls):
        super().tearDownClass()
        cls.models.cleanup()

    def listed(self, client):
        for _ in range(100):
            resp, body = client.request("GET", "/api/voice-files")
            self.assertEqual(resp.status, 200)
            if all(f["sha256"] for f in body["files"]):
                return body
            time.sleep(0.05)
        self.fail("the files were never hashed")

    def test_1_not_without_sign_in(self):
        resp, _ = self.client(signed_in=False).request("GET", "/api/voice-files")
        self.assertEqual(resp.status, 401)

    def test_2_the_public_files_when_the_folder_has_none(self):
        client = self.client()
        body = self.listed(client)
        self.assertEqual([f["role"] for f in body["files"]], list(voice.ROLES))
        for entry in body["files"]:
            self.assertEqual(entry, dict(voice.CATALOG[entry["role"]], role=entry["role"]))
        # and the chat models know nothing of it, nor it of them
        _, models = client.request("GET", "/api/phone-models")
        self.assertEqual([m["filename"] for m in models["models"]], ["Chat-Model-Q4_K_M.gguf"])
        resp, _ = client.request("GET", "/api/voice-files/chat-model-q4_k_m/file")
        self.assertEqual(resp.status, 404)

    def test_3_a_file_in_the_voice_folder_takes_its_place(self):
        folder = self.folder / "voice"
        folder.mkdir()
        (folder / "mmproj-phonon-31m-en-tilly-F32.gguf").write_bytes(VOICES)
        (folder / "ggml-small.en-q5_1.bin").write_bytes(HEARS)
        (folder / "notes.txt").write_text("not a voice file")
        client = self.client()
        files = {f["role"]: f for f in self.listed(client)["files"]}
        self.assertEqual(files["tts"], dict(voice.CATALOG["tts"], role="tts"))  # still the public one
        self.assertEqual(files["stt"], {
            "role": "stt", "id": "ggml-small.en-q5_1.bin", "name": "ggml-small.en-q5_1", "filename": "ggml-small.en-q5_1.bin",
            "size_bytes": len(HEARS), "sha256": hashlib.sha256(HEARS).hexdigest(),
            "download_url": "/api/voice-files/ggml-small.en-q5_1.bin/file"})
        self.assertEqual((files["tts_voices"]["filename"], files["tts_voices"]["sha256"]),
                         ("mmproj-phonon-31m-en-tilly-F32.gguf", hashlib.sha256(VOICES).hexdigest()))
        self.assertNotIn("context_default", files["tts_voices"])

        # handed out whole and in parts, like a phone model
        import http.client
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        conn.request("GET", files["tts_voices"]["download_url"], headers={"Cookie": client.cookie, "Range": "bytes=4-9"})
        resp = conn.getresponse()
        self.assertEqual((resp.status, resp.read(), resp.getheader("Content-Range")),
                         (206, VOICES[4:10], f"bytes 4-9/{len(VOICES)}"))
        conn.request("GET", files["stt"]["download_url"], headers={"Cookie": client.cookie})
        resp = conn.getresponse()
        self.assertEqual((resp.status, resp.read()), (200, HEARS))
        conn.request("GET", files["stt"]["download_url"])
        resp = conn.getresponse()
        self.assertEqual(resp.status, 401)
        resp.read()
        conn.close()
        # the chat models still do not list them
        _, models = client.request("GET", "/api/phone-models")
        self.assertEqual([m["filename"] for m in models["models"]], ["Chat-Model-Q4_K_M.gguf"])

    def test_4_a_manifest_there_can_point_elsewhere(self):
        folder = self.folder / "voice"
        (folder / "manifest.json").write_text(json.dumps({"models": [
            {"filename": "phonon-other-Q8_0.gguf", "name": "Another voice model", "size_bytes": 123456, "sha256": "ab" * 32,
             "download_url": "https://example.org/files/phonon-other-Q8_0.gguf"},
            {"filename": "ggml-small.en-q5_1.bin", "name": "Whisper small.en"},
        ]}))
        files = {f["role"]: f for f in self.listed(self.client())["files"]}
        self.assertEqual((files["tts"]["name"], files["tts"]["download_url"], files["tts"]["size_bytes"]),
                         ("Another voice model", "https://example.org/files/phonon-other-Q8_0.gguf", 123456))
        self.assertEqual(files["stt"]["name"], "Whisper small.en")


if __name__ == "__main__":
    unittest.main()
