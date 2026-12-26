"""The user's memory: the store on its own, what it does to the requests the model is sent, the API, and the
worker that proposes facts while the model is idle. Everything runs against the stand-in model server.

    python3 -m unittest tests.test_memory -v
"""

import http.client
import json
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "tests"))

from qwenchat import memory as mem  # noqa: E402
from qwenchat import memory_worker  # noqa: E402
from test_cache_prefix import Chat, assert_extends, render  # noqa: E402
from test_gateway import Base, free_port, wait_port  # noqa: E402

DAY = 86400.0


class StoreCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = mem.MemoryStore(self.tmp.name)

    def tearDown(self):
        self.store.db.close()
        self.tmp.cleanup()

    def on_disk(self):
        """Every byte of the database and its write-ahead log."""
        wal = Path(str(self.store.path) + "-wal")
        return self.store.path.read_bytes() + (wal.read_bytes() if wal.exists() else b"")


class CoreBlock(StoreCase):
    def test_it_is_empty_until_the_user_writes_it(self):
        self.assertEqual(self.store.core()["text"], "")
        self.assertEqual(mem.core_section(""), "")

    def test_every_version_is_kept_and_the_latest_is_the_block(self):
        first = self.store.set_core("Prefers short answers.")
        second = self.store.set_core("Prefers short answers.\nHas a dog, Biscuit.")
        self.assertEqual(second["rev"], first["rev"] + 1)
        self.assertEqual(self.store.set_core(second["text"])["rev"], second["rev"], "saving the same text makes no version")
        self.assertEqual([v["text"] for v in self.store.core_history()], [second["text"], first["text"]])
        self.assertTrue(mem.core_section(second["text"]).startswith(mem.CORE_HEAD))
        self.assertTrue(mem.core_section(second["text"]).endswith("Has a dog, Biscuit."))

    def test_a_writer_with_an_old_version_does_not_overwrite(self):
        first = self.store.set_core("one")
        self.store.set_core("two", base_rev=first["rev"])
        with self.assertRaises(mem.MemoryError_) as raised:
            self.store.set_core("three", base_rev=first["rev"])
        self.assertEqual(raised.exception.status, 409)
        self.assertEqual(self.store.core()["text"], "two")

    def test_it_stays_short(self):
        with self.assertRaises(mem.MemoryError_) as raised:
            self.store.set_core("x" * (mem.MAX_CORE_CHARS + 1))
        self.assertEqual(raised.exception.status, 413)

    def test_another_program_can_read_it_without_writing(self):
        self.store.set_core("Speaks Portuguese.")
        found = mem.read_core(self.store.path)
        self.assertEqual((found["text"], found["on"]), ("Speaks Portuguese.", True))
        self.store.set_settings({"core": False})
        self.assertFalse(mem.read_core(self.store.path)["on"])
        self.assertIsNone(mem.read_core(Path(self.tmp.name) / "none.db"))


class Facts(StoreCase):
    def test_a_fact_has_its_time_in_the_world_and_its_time_in_memory(self):
        start = mem.parse_when("2024-03")
        fact = self.store.add_fact("User lives in Berlin.", valid_from=start, source_chat="chat1", source_message=7)
        self.assertEqual((fact["state"], fact["valid_from"], fact["valid_to"], fact["expired"]), ("current", start, None, None))
        self.assertEqual((fact["source_chat"], fact["source_message"]), ("chat1", 7))
        self.assertAlmostEqual(fact["created"], time.time(), delta=5)

    def test_a_new_wording_replaces_the_old_row_and_keeps_it(self):
        old = self.store.add_fact("User has a dog named Biscit.")
        new = self.store.edit_fact(old["id"], text="User has a dog named Biscuit.")
        self.assertNotEqual(new["id"], old["id"])
        self.assertEqual(new["supersedes"], old["id"])
        self.assertEqual(self.store.fact(old["id"])["state"], "replaced")
        self.assertEqual([f["id"] for f in self.store.facts("current")], [new["id"]])
        self.assertEqual([f["id"] for f in self.store.history(new["id"])], [new["id"], old["id"]])
        self.assertEqual([f["id"] for f in self.store.find("biscuit")], [new["id"]], "the old wording is not found any more")
        with self.assertRaises(mem.MemoryError_):
            self.store.edit_fact(old["id"], text="again")

    def test_a_fact_that_ended_is_past_not_gone(self):
        fact = self.store.add_fact("User works at a bakery.", valid_from=mem.parse_when("2020"))
        ended = self.store.edit_fact(fact["id"], valid_to=mem.parse_when("2025-06-30"))
        self.assertEqual((ended["id"], ended["state"]), (fact["id"], "past"))
        self.assertEqual(self.store.facts("current"), [])
        self.assertEqual(len(self.store.facts("past")), 1)
        self.assertEqual(mem.fact_line(ended), "User works at a bakery. (from 2020-01-01 until 2025-06-30; no longer true)")
        with self.assertRaises(mem.MemoryError_):
            self.store.edit_fact(fact["id"], valid_to=mem.parse_when("2019"))

    def test_deleting_takes_the_earlier_wordings_along(self):
        old = self.store.add_fact("User is allergic to nuts.")
        new = self.store.edit_fact(old["id"], text="User is allergic to peanuts.")
        self.store.delete_fact(new["id"])
        self.assertEqual(self.store.facts("all"), [])
        self.assertEqual(self.store.find("allergic"), [])
        self.assertNotIn(b"peanuts", self.on_disk(), "the deleted text is not left in the files")
        self.assertNotIn(b"allergic", self.on_disk())

    def test_dates(self):
        self.assertEqual(mem.day(mem.parse_when("2026")), "2026-01-01")
        self.assertEqual(mem.day(mem.parse_when("2026-05")), "2026-05-01")
        self.assertEqual(mem.day(mem.parse_when("2026-05-17T10:00:00Z")), "2026-05-17")
        self.assertIsNone(mem.parse_when(None))
        for bad in ("soon", "2026-13", True, -5):
            with self.assertRaises((ValueError, TypeError)):
                mem.parse_when(bad)

    def test_every_change_moves_the_version_a_phone_compares(self):
        rev = self.store.rev()
        fact = self.store.add_fact("User plays the cello.")
        self.assertGreater(self.store.rev(), rev)
        snapshot = self.store.snapshot()
        self.assertEqual([f["text"] for f in snapshot["facts"]], ["User plays the cello."])
        self.assertEqual(self.store.snapshot(snapshot["rev"]), {"rev": snapshot["rev"], "unchanged": True})
        self.store.edit_fact(fact["id"], text="User plays the viola.")
        again = self.store.snapshot(snapshot["rev"])
        self.assertEqual([f["text"] for f in again["facts"]], ["User plays the viola."], "replaced wordings are not sent")

    def test_wipe_leaves_nothing(self):
        self.store.set_core("Something private.")
        self.store.add_fact("User keeps bees.")
        self.store.add_pending("add", "User has two sisters.", source_chat="c")
        self.store.wipe()
        out = self.store.export()
        self.assertEqual((out["core"]["text"], out["core_history"], out["facts"], out["pending"]), ("", [], [], []))
        self.assertEqual(self.store.find("bees"), [])
        self.assertNotIn(b"bees", self.on_disk())
        self.assertNotIn(b"private", self.on_disk())
        self.assertNotIn(b"sisters", self.on_disk())


class Recall(StoreCase):
    def setUp(self):
        super().setUp()
        self.memory = mem.Memory({"data_dir": self.tmp.name})
        self.memory.store.db.close()
        self.memory.store = self.store
        for text in ("User has a dog named Biscuit.", "User works as a nurse on night shifts.",
                     "User lives in Lisbon.", "User works on a novel about lighthouses.",
                     "User is learning to play the cello.", "User's sister Ines works in Porto.",
                     "User prefers metric units.", "User drives an old Volvo."):
            self.store.add_fact(text)

    def texts(self, message, **kw):
        return [f["text"] for f in self.memory.recall(message, **kw)]

    def test_a_telling_word_brings_the_fact(self):
        self.assertEqual(self.texts("What should I feed my dog?"), ["User has a dog named Biscuit."])
        found = self.memory.recall("What should I feed my dog?")
        self.assertEqual(found[0]["why"]["terms"], ["dog"])

    def test_word_forms_match(self):
        self.assertEqual(self.texts("ideas for lighthouse scenes"), ["User works on a novel about lighthouses."])
        self.assertEqual(self.texts("I was driving yesterday"), ["User drives an old Volvo."])

    def test_a_message_with_nothing_telling_gets_nothing(self):
        self.assertEqual(self.texts("What is the capital of Australia?"), [])
        self.assertEqual(self.texts("thanks, that was what I wanted to know"), [])
        self.assertEqual(self.texts(""), [])

    def test_a_common_word_alone_is_not_a_reason(self):
        # three of eight facts say "works": that word alone brings none of them
        self.assertEqual(self.texts("how does this work?"), [])
        self.assertEqual(self.texts("my night shifts at work are tiring"), ["User works as a nurse on night shifts."])

    def test_it_stays_within_the_budget_and_skips_what_the_chat_has(self):
        message = "my dog, my cello, my Volvo, my novel, Lisbon and Porto"
        everything = self.memory.recall(message)
        self.assertEqual(len(everything), mem.MAX_RECALLED)
        few = self.memory.recall(message, budget=mem.tokens_of(mem.RECALL_HEAD) + 30)
        self.assertTrue(0 < len(few) < len(everything))
        self.assertLessEqual(sum(mem.tokens_of(f["text"]) for f in few), 30)
        skipped = self.memory.recall(message, skip={everything[0]["id"]})
        self.assertNotIn(everything[0]["id"], [f["id"] for f in skipped])

    def test_a_past_fact_says_that_it_is_over(self):
        fact = self.store.find("Lisbon")[0]
        self.store.edit_fact(fact["id"], valid_from=mem.parse_when("2021"), valid_to=mem.parse_when("2025-02-01"))
        self.assertEqual(self.texts("do I know anyone in Lisbon?"),
                         ["User lives in Lisbon. (from 2021-01-01 until 2025-02-01; no longer true)"])

    def test_the_note_is_one_bracketed_block(self):
        note = mem.recall_note({"facts": [{"id": 1, "text": "User has a dog named Biscuit."}]})
        self.assertEqual(note, mem.RECALL_HEAD + "\n- User has a dog named Biscuit.]")
        self.assertEqual(mem.with_recall("hello", None), "hello")
        self.assertEqual(mem.with_recall("hello", {"facts": []}), "hello")

    def test_an_embedding_server_must_be_on_this_machine(self):
        for url in ("http://203.0.113.5:8080", "https://127.0.0.1:8080", "http://embeddings.example"):
            with self.assertRaises(SystemExit):
                mem.Embedder(url)
        mem.Embedder("http://127.0.0.1:8080")


class ApprovalQueue(StoreCase):
    def test_nothing_is_a_fact_before_it_is_approved(self):
        pid = self.store.add_pending("add", "User has a dog named Biscuit.", source_chat="c1", source_message=3,
                                     quote="my dog Biscuit", quote_found=True, observed=1000.0)
        self.assertEqual(self.store.facts("all"), [])
        self.assertEqual(self.store.matches("dog"), [])
        out = self.store.approve(pid)
        fact = out["fact"]
        self.assertEqual((fact["text"], fact["origin"], fact["source_chat"], fact["source_message"], fact["quote"], fact["observed"]),
                         ("User has a dog named Biscuit.", "extracted", "c1", 3, "my dog Biscuit", 1000.0))
        self.assertEqual(self.store.pending(), [])

    def test_the_user_can_approve_it_in_their_own_words(self):
        pid = self.store.add_pending("add", "User has a dog.")
        fact = self.store.approve(pid, text="User has a beagle named Biscuit.", valid_from=mem.parse_when("2022"))["fact"]
        self.assertEqual((fact["text"], mem.day(fact["valid_from"])), ("User has a beagle named Biscuit.", "2022-01-01"))

    def test_what_is_known_already_is_not_proposed(self):
        self.store.set_core("Lives in Lisbon.\nUser is vegetarian.")
        self.store.add_fact("User has a dog named Biscuit.")
        self.assertIsNone(self.store.add_pending("add", "user has a dog named biscuit"), "a fact in use")
        self.assertIsNone(self.store.add_pending("add", "User is vegetarian."), "a line of the core block")
        self.assertIsNotNone(self.store.add_pending("add", "User has two cats."))
        self.assertIsNone(self.store.add_pending("add", "User has two cats!"), "already waiting")

    def test_a_rejected_proposal_leaves_a_hash_and_does_not_come_back(self):
        pid = self.store.add_pending("add", "User owes a friend money.")
        self.store.reject(pid)
        self.assertEqual(self.store.pending(), [])
        self.assertIsNone(self.store.add_pending("add", "User owes a friend money."))
        self.assertNotIn(b"owes a friend", self.on_disk(), "its text is gone from the files")
        self.assertEqual(len(self.store._all("SELECT * FROM rejected")), 1)

    def test_an_update_ends_the_old_fact_and_points_back_at_it(self):
        old = self.store.add_fact("User lives in Berlin.", valid_from=mem.parse_when("2019"))
        moved = mem.parse_when("2026-05")
        pid = self.store.add_pending("update", "User lives in Lisbon.", valid_from=moved, target=old["id"])
        self.assertEqual(self.store.pending()[0]["target_fact"]["text"], "User lives in Berlin.")
        new = self.store.approve(pid)["fact"]
        was = self.store.fact(old["id"])
        self.assertEqual((was["state"], was["valid_to"], was["expired"]), ("past", moved, None))
        self.assertEqual((new["supersedes"], new["valid_from"], new["state"]), (old["id"], moved, "current"))

    def test_an_end_gives_the_fact_its_end_date(self):
        fact = self.store.add_fact("User has a dog named Biscuit.")
        pid = self.store.add_pending("end", target=fact["id"], observed=time.time() - DAY)
        self.assertIsNone(self.store.add_pending("end", target=fact["id"]), "one proposal to end it is enough")
        ended = self.store.approve(pid)["fact"]
        self.assertEqual((ended["id"], ended["state"]), (fact["id"], "past"))

    def test_a_proposal_can_go_to_the_core_block_instead(self):
        self.store.set_core("Prefers short answers.")
        pid = self.store.add_pending("add", "User is vegetarian.")
        out = self.store.approve(pid, to="core")
        self.assertIsNone(out["fact"])
        self.assertEqual(out["core"]["text"], "Prefers short answers.\nUser is vegetarian.")
        self.assertEqual(out["core"]["origin"], "approved")
        self.assertEqual(self.store.facts("all"), [])

    def test_a_deleted_chat_takes_its_proposals_but_not_the_approved_facts(self):
        self.store.approve(self.store.add_pending("add", "User keeps bees.", source_chat="c1"))
        self.store.add_pending("add", "User has a brother.", source_chat="c1")
        self.store.set_extraction("c1", 9, 2)
        self.store.forget_chat("c1")
        self.assertEqual(self.store.pending(), [])
        self.assertEqual(self.store.extraction("c1")["upto"], 0)
        self.assertEqual([f["source_chat"] for f in self.store.facts()], ["c1"])


class ModelAnswers(unittest.TestCase):
    """What the model writes when asked for facts is read with care: it is a small model's free text."""

    def test_a_plain_list(self):
        items = memory_worker.parse('[{"op": "add", "text": "User has a dog.", "quote": "my dog", "valid_from": "2024-03"}]')
        self.assertEqual((items[0]["op"], items[0]["text"], items[0]["quote"], mem.day(items[0]["valid_from"])),
                         ("add", "User has a dog.", "my dog", "2024-03-01"))

    def test_a_list_with_words_and_a_fence_around_it(self):
        text = 'Sure, here it is:\n```json\n[{"text": "User has a dog."}, {"op": "end", "id": 4}]\n```\nThat is all.'
        self.assertEqual([(i["op"], i["id"]) for i in memory_worker.parse(text)], [("add", None), ("end", 4)])
        self.assertEqual(memory_worker.parse("Nothing to add: [] is my answer."), [])

    def test_what_is_not_an_item_is_left_out(self):
        text = json.dumps([{"op": "add", "text": ""}, {"op": "drop", "text": "x"}, "words", {"op": "add", "text": "User sails.",
                           "valid_from": "last spring", "id": "seven"}])
        items = memory_worker.parse(text)
        self.assertEqual([(i["text"], i["valid_from"], i["id"]) for i in items], [("User sails.", None, None)])

    def test_no_list_at_all(self):
        self.assertIsNone(memory_worker.parse("I could not find anything."))
        self.assertIsNone(memory_worker.parse(""))

    def test_no_more_than_a_dozen(self):
        many = json.dumps([{"op": "add", "text": f"User likes number {i}."} for i in range(40)])
        self.assertEqual(len(memory_worker.parse(many)), memory_worker.MAX_PROPOSALS)

    def test_the_request_shows_what_is_known_and_where_to_start(self):
        text = memory_worker.request_text({}, "2026-03-01", [{"id": 4, "text": "User lives in Berlin.", "valid_from": None,
                                                              "valid_to": None}], "I moved last month")
        self.assertTrue(text.startswith(memory_worker.MARK))
        self.assertIn("Today is 2026-03-01.", text)
        self.assertIn("[4] User lives in Berlin.", text)
        self.assertIn('"I moved last month"', text)
        self.assertTrue(memory_worker.request_text({"memory_extract_prompt": "List facts."}, "2026-03-01", []).startswith("List facts."))


class CachePrefix(unittest.TestCase):
    """Memory must not make the model read a conversation again: each request starts with the last one."""

    def setUp(self):
        self.chat = Chat()
        self.memory = mem.Memory({"data_dir": self.chat.tmp.name})
        self.chat.manager.memory = self.memory
        self.memory.store.set_core("Prefers short answers.\nIs vegetarian.")
        self.memory.store.add_fact("User has a dog named Biscuit.")
        self.chat.store.set_setting("system_prompt", "Answer in English.")

    def tearDown(self):
        self.memory.store.db.close()
        self.chat.close()

    def test_the_core_block_ends_the_instructions_and_requests_extend_each_other(self):
        first, stats = self.chat.reply("hello", [{"reasoning": "A greeting.", "content": "Hi!"}])
        system = first[0][0]["messages"][0]
        self.assertEqual(system["role"], "system")
        self.assertEqual(system["content"], "Answer in English.\n\n" + mem.core_section("Prefers short answers.\nIs vegetarian."))
        self.assertEqual(stats["memory"], {"core": self.memory.store.core()["rev"], "facts": []})
        second, _ = self.chat.reply("and now?", [{"reasoning": "ok", "content": "Still here."}])
        assert_extends(self, first[0][0], second[0][0])
        self.assertTrue(render(second[0][0]).startswith("<|im_start|>system\n"))

    def test_facts_attached_to_a_message_stay_as_they_were_sent(self):
        first, stats = self.chat.reply("what should I feed my dog?", [{"reasoning": "hm", "content": "Dog food."}])
        asked = first[0][0]["messages"][-1]["content"]
        self.assertEqual(asked, "what should I feed my dog?\n\n" + mem.RECALL_HEAD + "\n- User has a dog named Biscuit.]")
        self.assertEqual(len(stats["memory"]["facts"]), 1)
        # the fact changes and another is added: the message that was sent keeps the text it was sent with
        fact = self.memory.store.facts()[0]
        self.memory.store.edit_fact(fact["id"], text="User has a dog named Biscuit and a cat.")
        second, stats2 = self.chat.reply("and how often should the dog eat?", [{"reasoning": "ok", "content": "Twice a day."}])
        assert_extends(self, first[0][0], second[0][0])
        self.assertIn("Biscuit and a cat", second[0][0]["messages"][-1]["content"], "the new wording is a new fact")
        third, stats3 = self.chat.reply("does my dog need a coat?", [{"reasoning": "ok", "content": "No."}])
        assert_extends(self, second[0][0], third[0][0])
        self.assertEqual(stats3.get("memory", {}).get("facts"), [], "what the chat already has is not attached again")
        self.assertEqual(third[0][0]["messages"][-1]["content"], "does my dog need a coat?")

    def test_a_chat_kept_out_of_memory_gets_none_of_it(self):
        self.chat.store.update_chat(self.chat.chat_id, memory=0)
        sent, stats = self.chat.reply("what should I feed my dog?", [{"reasoning": "hm", "content": "Dog food."}])
        self.assertEqual([m["content"] for m in sent[0][0]["messages"]], ["Answer in English.", "what should I feed my dog?"])
        self.assertNotIn("memory", stats)

    def test_the_switches_turn_each_layer_off(self):
        self.memory.store.set_settings({"core": False, "recall": False})
        sent, stats = self.chat.reply("what should I feed my dog?", [{"reasoning": "hm", "content": "Dog food."}])
        self.assertEqual([m["content"] for m in sent[0][0]["messages"]], ["Answer in English.", "what should I feed my dog?"])
        self.assertNotIn("memory", stats)


# ---- against a running gateway ---------------------------------------------------------------------
def wait_until(check, timeout=15.0, every=0.05):
    deadline = time.time() + timeout
    while time.time() < deadline:
        value = check()
        if value:
            return value
        time.sleep(every)
    return check()


class Live(Base):
    """Every test starts with an empty memory, the default switches and no chats."""

    SWITCHES = dict(mem.SETTINGS)

    def setUp(self):
        self.c = self.client()
        self.ok("PATCH", "/api/memory", dict(self.SWITCHES, extract=False))  # nothing is proposed while the rest is cleared
        for chat in self.ok("GET", "/api/chats")["chats"]:
            self.ok("DELETE", f"/api/chats/{chat['id']}")
        wait_until(lambda: self.ok("GET", "/api/memory")["extraction"]["running"] is None)
        self.ok("POST", "/api/memory/wipe", {"confirm": "wipe"})
        self.ok("PATCH", "/api/settings", {"system_prompt": ""})
        self.ok("PATCH", "/api/memory", self.SWITCHES)

    def ok(self, method, path, body=None, status=200):
        resp, data = self.c.request(method, path, body)
        self.assertEqual(resp.status, status, data)
        return data

    def say(self, chat_id, text, **more):
        view, events = self.c.reply(chat_id, content=text, **more)
        self.assertEqual(events[-1]["status"], "done", events[-1])
        return events

    def model_requests(self):
        return [r for r in self.upstream_requests() if r.get("stream")]

    def asked_for_facts(self):
        return [r for r in self.upstream_requests() if r["messages"][-1]["content"].startswith(memory_worker.MARK)]


class MemoryApi(Live, unittest.TestCase):
    def test_nothing_without_sign_in(self):
        c = self.client(signed_in=False)
        for path in ("/api/memory", "/api/memory/core", "/api/memory/facts", "/api/memory/pending", "/api/memory/sync",
                     "/api/memory/export", "/api/memory/facts/1"):
            self.assertEqual(c.request("GET", path)[0].status, 401, path)
        self.assertEqual(c.request("POST", "/api/memory/wipe", {"confirm": "wipe"})[0].status, 401)
        self.assertEqual(c.request("PATCH", "/api/memory/core", {"text": "x"})[0].status, 401)

    def test_proposing_is_off_until_the_user_turns_it_on(self):
        view = self.ok("GET", "/api/memory")
        self.assertEqual(view["settings"], {"core": True, "recall": True, "extract": False, "extract_wake": False,
                                            "recall_tokens": 256})
        self.assertEqual(view["counts"], {"current": 0, "past": 0, "replaced": 0, "pending": 0})
        self.assertTrue(view["extract_prompt"].startswith(memory_worker.MARK), "the request to the model can be read")
        self.assertEqual(self.ok("GET", "/api/me")["settings"]["memory"]["extract"], False)
        self.ok("PATCH", "/api/memory", {"recall_tokens": 5}, status=400)
        self.ok("PATCH", "/api/memory", {"telemetry": True}, status=400)

    def test_the_core_block_is_what_the_model_reads_and_nothing_else(self):
        self.ok("PATCH", "/api/settings", {"system_prompt": "Answer in English."})
        core = self.ok("PATCH", "/api/memory/core", {"text": "Is vegetarian.\nHas a dog, Biscuit.", "base_rev": 0})
        self.assertEqual(core["section"], mem.CORE_HEAD + "Is vegetarian.\nHas a dog, Biscuit.")
        chat = self.new_chat(self.c)
        events = self.say(chat, "hello")
        self.assertIn({"t": "memory", "core": core["rev"], "facts": []}, events)
        sent = self.model_requests()[-1]["messages"]
        self.assertEqual(sent[0], {"role": "system", "content": "Answer in English.\n\n" + core["section"]})
        view = self.ok("GET", f"/api/chats/{chat}")
        self.assertEqual(view["messages"][-1]["stats"]["memory"], {"core": core["rev"], "facts": []})
        parts = {p["part"]: p["tokens"] for p in self.ok("GET", f"/api/chats/{chat}/context")["parts"]}
        self.assertGreater(parts["memory"], 10)
        # a chat that is kept out of memory
        other = self.new_chat(self.c)
        self.assertTrue(self.ok("PATCH", f"/api/chats/{other}", {"memory": False})["chat"]["memory"] is False)
        self.say(other, "hello")
        self.assertEqual(self.model_requests()[-1]["messages"][0]["content"], "Answer in English.")
        self.assertNotIn("memory", self.ok("GET", f"/api/chats/{other}")["messages"][-1]["stats"])

    def test_the_core_block_keeps_its_versions_and_refuses_a_stale_write(self):
        first = self.ok("PATCH", "/api/memory/core", {"text": "one"})
        self.ok("PATCH", "/api/memory/core", {"text": "two", "base_rev": first["rev"]})
        stale = self.ok("PATCH", "/api/memory/core", {"text": "three", "base_rev": first["rev"]}, status=409)
        self.assertEqual(stale["core"]["text"], "two", "the answer carries what is there now")
        self.ok("PATCH", "/api/memory/core", {"text": "x" * 5000}, status=413)
        self.ok("PATCH", "/api/memory/core", {"text": 5}, status=400)
        self.assertEqual([v["text"] for v in self.ok("GET", "/api/memory/core/history")["versions"]], ["two", "one"])

    def test_facts_can_be_written_changed_ended_and_deleted(self):
        fact = self.ok("POST", "/api/memory/facts", {"text": "User lives in Berlin.", "valid_from": "2019"})["fact"]
        self.assertEqual((fact["origin"], fact["state"]), ("user", "current"))
        new = self.ok("PATCH", f"/api/memory/facts/{fact['id']}", {"text": "User lives in Berlin, in Kreuzberg."})["fact"]
        detail = self.ok("GET", f"/api/memory/facts/{new['id']}")
        self.assertEqual([f["text"] for f in detail["history"]], ["User lives in Berlin."])
        ended = self.ok("PATCH", f"/api/memory/facts/{new['id']}", {"valid_to": "2026-05-01"})["fact"]
        self.assertEqual(ended["state"], "past")
        self.assertEqual(self.ok("GET", "/api/memory/facts")["facts"], [])
        self.assertEqual(len(self.ok("GET", "/api/memory/facts?state=past")["facts"]), 1)
        self.assertEqual(len(self.ok("GET", "/api/memory/facts?state=all")["facts"]), 2)
        self.ok("PATCH", f"/api/memory/facts/{new['id']}", {"valid_to": "someday"}, status=400)
        self.ok("POST", "/api/memory/facts", {"text": "  "}, status=400)
        self.ok("GET", "/api/memory/facts?state=secret", status=400)
        self.ok("DELETE", f"/api/memory/facts/{new['id']}")
        self.ok("GET", f"/api/memory/facts/{new['id']}", status=404)
        self.assertEqual(self.ok("GET", "/api/memory/facts?state=all")["facts"], [])

    def test_a_reply_says_which_memories_it_was_given(self):
        dog = self.ok("POST", "/api/memory/facts", {"text": "User has a dog named Biscuit."})["fact"]
        self.ok("POST", "/api/memory/facts", {"text": "User lives in Lisbon."})
        chat = self.new_chat(self.c)
        events = self.say(chat, "What should I feed my dog?")
        attached = [{"id": dog["id"], "text": "User has a dog named Biscuit."}]
        self.assertIn({"t": "memory", "core": 0, "facts": attached}, events)
        note = "\n\n" + mem.RECALL_HEAD + "\n- User has a dog named Biscuit.]"
        self.assertEqual(self.model_requests()[-1]["messages"][-1]["content"], "What should I feed my dog?" + note)
        view = self.ok("GET", f"/api/chats/{chat}")
        self.assertEqual(view["messages"][0]["content"], "What should I feed my dog?", "the chat shows what the user wrote")
        self.assertEqual(view["messages"][0]["memory"], attached)
        self.assertEqual(view["messages"][1]["stats"]["memory"], {"core": 0, "facts": [dog["id"]]})
        self.assertEqual(self.ok("GET", f"/api/memory/facts/{dog['id']}")["fact"]["used"], 1)
        # written again: the message keeps what it had; the next message about the dog does not get it twice
        self.c.reply(chat, regenerate=True)
        self.assertEqual(self.model_requests()[-1]["messages"][-1]["content"], "What should I feed my dog?" + note)
        self.say(chat, "And how often does my dog need a walk?")
        sent = self.model_requests()[-1]["messages"]
        self.assertEqual(sent[-1]["content"], "And how often does my dog need a walk?")
        self.assertEqual(sent[0]["content"], "What should I feed my dog?" + note)
        # nothing telling in the message: nothing attached
        self.say(chat, "What is the capital of Australia?")
        self.assertEqual(self.ok("GET", f"/api/chats/{chat}")["messages"][-2]["memory"], [])

    def test_what_would_be_attached_can_be_asked_and_searched(self):
        self.ok("POST", "/api/memory/facts", {"text": "User has a dog named Biscuit."})
        self.ok("POST", "/api/memory/facts", {"text": "User lives in Lisbon."})
        out = self.ok("POST", "/api/memory/recall", {"text": "a walk with the dog"})
        self.assertEqual([(f["text"], f["why"]["terms"]) for f in out["facts"]], [("User has a dog named Biscuit.", ["dog"])])
        self.assertTrue(out["note"].startswith(mem.RECALL_HEAD))
        self.assertEqual(self.ok("POST", "/api/memory/recall", {"text": "hello there"}), {"facts": [], "note": ""})
        self.assertEqual([f["text"] for f in self.ok("POST", "/api/memory/search", {"q": "lisbon"})["facts"]], ["User lives in Lisbon."])
        self.assertEqual(self.c.request("GET", "/api/memory/search?q=lisbon")[0].status, 404, "no text in an address")
        self.ok("PATCH", "/api/memory", {"recall": False})
        chat = self.new_chat(self.c)
        self.say(chat, "a walk with the dog")
        self.assertEqual(self.model_requests()[-1]["messages"][-1]["content"], "a walk with the dog")

    def test_a_phone_gets_a_copy_and_only_what_changed(self):
        self.ok("PATCH", "/api/memory/core", {"text": "Is vegetarian."})
        self.ok("POST", "/api/memory/facts", {"text": "User has a dog named Biscuit."})
        gone = self.ok("POST", "/api/memory/facts", {"text": "User lives in Berlin."})["fact"]
        self.ok("PATCH", f"/api/memory/facts/{gone['id']}", {"text": "User lives in Lisbon."})
        copy = self.ok("GET", "/api/memory/sync")
        self.assertEqual((copy["core"]["text"], copy["core"]["on"], copy["core"]["section"]),
                         ("Is vegetarian.", True, mem.CORE_HEAD + "Is vegetarian."))
        self.assertEqual(sorted(f["text"] for f in copy["facts"]), ["User has a dog named Biscuit.", "User lives in Lisbon."])
        self.assertEqual(self.ok("GET", f"/api/memory/sync?since={copy['rev']}"), {"rev": copy["rev"], "unchanged": True})
        self.ok("PATCH", "/api/memory", {"core": False})
        self.assertFalse(self.ok("GET", f"/api/memory/sync?since={copy['rev']}")["core"]["on"])

    def test_messages_written_on_the_phone_keep_what_the_phone_attached(self):
        chat = self.new_chat(self.c)
        self.ok("POST", f"/api/chats/{chat}/append", {"messages": [
            {"role": "user", "content": "feed the dog?", "memory": [{"id": 4, "text": "User has a dog named Biscuit."}, {"id": "x"}]},
            {"role": "assistant", "content": "Twice a day."}]})
        view = self.ok("GET", f"/api/chats/{chat}")
        self.assertEqual(view["messages"][0]["memory"], [{"id": 4, "text": "User has a dog named Biscuit."}])
        self.say(chat, "thanks")
        self.assertIn("- User has a dog named Biscuit.]", self.model_requests()[-1]["messages"][0]["content"])

    def test_everything_can_be_exported_and_wiped(self):
        self.ok("PATCH", "/api/memory/core", {"text": "Is vegetarian."})
        self.ok("POST", "/api/memory/facts", {"text": "User has a dog named Biscuit."})
        out = self.ok("GET", "/api/memory/export")
        self.assertEqual((out["core"]["text"], [f["text"] for f in out["facts"]]), ("Is vegetarian.", ["User has a dog named Biscuit."]))
        self.ok("POST", "/api/memory/wipe", {}, status=400)
        self.ok("POST", "/api/memory/wipe", {"confirm": "wipe"})
        out = self.ok("GET", "/api/memory/export")
        self.assertEqual((out["core"]["text"], out["facts"], out["core_history"]), ("", [], []))
        data = Path(self.tmp.name) / "data" / "memory.db"
        self.assertEqual(data.stat().st_mode & 0o777, 0o600)

    def test_the_command_line_shows_it(self):
        self.ok("PATCH", "/api/memory/core", {"text": "Is vegetarian."})
        self.ok("POST", "/api/memory/facts", {"text": "User has a dog named Biscuit."})
        out = subprocess.run([sys.executable, "-m", "qwenchat", "memory"], cwd=ROOT, env=self.env, capture_output=True, text=True, check=True).stdout
        self.assertIn(mem.CORE_HEAD + "Is vegetarian.", out)
        self.assertIn("User has a dog named Biscuit.", out)
        dump = subprocess.run([sys.executable, "-m", "qwenchat", "memory", "--json"], cwd=ROOT, env=self.env, capture_output=True, text=True, check=True).stdout
        self.assertEqual(json.loads(dump)["core"]["text"], "Is vegetarian.")


class Proposals(Live, unittest.TestCase):
    """The idle model proposes; the user decides. A conversation counts as over after half a second here."""

    EXTRA_ENV = {"QWEN_CHAT_MEMORY_QUIET_SECONDS": "0.5", "QWEN_CHAT_MEMORY_POLL_SECONDS": "0.1"}

    def pending(self):
        return self.ok("GET", "/api/memory/pending")["pending"]

    def looked_at(self, chat, timeout=15.0):
        """Waits until the worker has gone through a chat, and returns what it said about that."""
        def done():
            last = self.ok("GET", "/api/memory")["extraction"]["last"]
            return last if last and last["chat"] == chat and (last["at"] or 0) >= self.since else None
        last = wait_until(done, timeout)
        self.assertIsNotNone(last, "the worker did not look at the chat")
        return last

    def setUp(self):
        super().setUp()
        self.since = time.time()

    def test_off_means_the_model_is_never_asked(self):
        chat = self.new_chat(self.c)
        before = len(self.asked_for_facts())
        self.say(chat, "MEMFACT User has a dog named Biscuit.")
        time.sleep(1.5)
        self.assertEqual(len(self.asked_for_facts()), before)
        self.assertEqual(self.pending(), [])

    def test_a_proposal_waits_for_approval_and_only_then_is_remembered(self):
        self.ok("PATCH", "/api/memory", {"extract": True})
        chat = self.new_chat(self.c)
        self.say(chat, "Some news.\nMEMFACT@2024-03 User has a dog named Biscuit.")
        reply_request = self.model_requests()[-1]
        self.assertEqual(self.looked_at(chat)["found"], 1)
        item = self.pending()[0]
        self.assertEqual((item["op"], item["text"], item["source_chat"], item["quote_found"], mem.day(item["valid_from"])),
                         ("add", "User has a dog named Biscuit.", chat, True, "2024-03-01"))
        view = self.ok("GET", f"/api/chats/{chat}")
        self.assertEqual(item["source_message"], view["messages"][0]["id"])
        self.assertEqual(len(view["messages"]), 2, "the request for facts is not part of the chat")
        # the request: the conversation as the model had it, with the reply and one message after it
        asked = self.asked_for_facts()[-1]
        n = len(reply_request["messages"])
        self.assertEqual(asked["messages"][:n], reply_request["messages"])
        self.assertEqual([m["role"] for m in asked["messages"][n:]], ["assistant", "user"])
        self.assertEqual(asked.get("reasoning_effort"), reply_request.get("reasoning_effort"))
        # not memory yet
        self.assertEqual(self.ok("GET", "/api/memory/facts?state=all")["facts"], [])
        self.assertEqual(self.ok("POST", "/api/memory/recall", {"text": "my dog"})["facts"], [])
        other = self.new_chat(self.c)
        self.say(other, "What should I feed my dog?")
        self.assertEqual(self.model_requests()[-1]["messages"][-1]["content"], "What should I feed my dog?")
        # approved: now it is
        fact = self.ok("POST", f"/api/memory/pending/{item['id']}", {"action": "approve"})["fact"]
        self.assertEqual((fact["origin"], fact["source_chat"], fact["source_title"], fact["quote"]),
                         ("extracted", chat, "Some news. MEMFACT@2024-03 User has a dog named Biscuit.",
                          "MEMFACT@2024-03 User has a dog named Biscuit."))
        self.assertEqual(self.pending(), [])
        third = self.new_chat(self.c)
        self.say(third, "What should I feed my dog?")
        self.assertIn("- User has a dog named Biscuit. (since 2024-03-01)]", self.model_requests()[-1]["messages"][-1]["content"])

    def test_only_the_new_part_of_a_chat_is_gone_through_again(self):
        self.ok("PATCH", "/api/memory", {"extract": True})
        chat = self.new_chat(self.c)
        self.say(chat, "MEMFACT User has a dog named Biscuit.")
        self.looked_at(chat)
        first = self.pending()
        self.ok("POST", f"/api/memory/pending/{first[0]['id']}", {"action": "reject"})
        self.since = time.time()
        self.say(chat, "MEMFACT User plays the cello.")
        self.assertEqual(self.looked_at(chat)["found"], 1)
        self.assertEqual([p["text"] for p in self.pending()], ["User plays the cello."])
        self.assertIn('"MEMFACT User has a dog named Biscuit."', self.asked_for_facts()[-1]["messages"][-1]["content"])
        # nothing new: the model is not asked again
        asked = len(self.asked_for_facts())
        time.sleep(1.2)
        self.assertEqual(len(self.asked_for_facts()), asked)

    def test_what_the_user_rejected_is_not_proposed_again(self):
        self.ok("PATCH", "/api/memory", {"extract": True})
        chat = self.new_chat(self.c)
        self.say(chat, "MEMFACT User owes a friend money.")
        self.looked_at(chat)
        self.ok("POST", "/api/memory/pending", {"action": "reject", "ids": [p["id"] for p in self.pending()]})
        self.since = time.time()
        other = self.new_chat(self.c)
        self.say(other, "MEMFACT User owes a friend money.\nMEMFACT User keeps bees.")
        self.assertEqual(self.looked_at(other)["found"], 1)
        self.assertEqual([p["text"] for p in self.pending()], ["User keeps bees."])

    def test_an_update_and_an_end_refer_to_facts_the_model_was_shown(self):
        self.ok("PATCH", "/api/memory", {"extract": True})
        berlin = self.ok("POST", "/api/memory/facts", {"text": "User lives in Berlin.", "valid_from": "2019"})["fact"]
        dog = self.ok("POST", "/api/memory/facts", {"text": "User has a dog named Biscuit."})["fact"]
        chat = self.new_chat(self.c)
        self.say(chat, f"MEMUPDATE {berlin['id']} User lives in Lisbon.\nMEMEND {dog['id']} my dog\nMEMEND 9999 nothing")
        self.assertEqual(self.looked_at(chat)["found"], 2)
        asked = self.asked_for_facts()[-1]["messages"][-1]["content"]
        self.assertIn(f"[{berlin['id']}] User lives in Berlin. (since 2019-01-01)", asked)
        update, end = self.pending()
        self.assertEqual((update["op"], update["target_fact"]["id"], end["op"], end["target_fact"]["id"]),
                         ("update", berlin["id"], "end", dog["id"]))
        new = self.ok("POST", f"/api/memory/pending/{update['id']}", {"action": "approve", "valid_from": "2026-05"})["fact"]
        self.assertEqual(new["supersedes"], berlin["id"])
        was = self.ok("GET", f"/api/memory/facts/{berlin['id']}")["fact"]
        self.assertEqual((was["state"], mem.day(was["valid_to"])), ("past", "2026-05-01"))
        self.assertEqual(self.ok("POST", f"/api/memory/pending/{end['id']}", {"action": "approve"})["fact"]["state"], "past")
        self.assertEqual([f["text"] for f in self.ok("GET", "/api/memory/facts")["facts"]], ["User lives in Lisbon."])

    def test_a_quote_the_user_never_wrote_is_marked_and_no_list_is_an_error(self):
        self.ok("PATCH", "/api/memory", {"extract": True})
        chat = self.new_chat(self.c)
        self.say(chat, "MEMINVENT User is a spy.")
        self.looked_at(chat)
        item = self.pending()[0]
        self.assertEqual((item["quote_found"], item["source_message"]), (False, None))
        self.ok("POST", f"/api/memory/pending/{item['id']}", {"action": "approve", "to": "core"})
        self.assertEqual(self.ok("GET", "/api/memory/core")["text"], "User is a spy.")
        self.since = time.time()
        other = self.new_chat(self.c)
        self.say(other, "MEMGARBAGE and more words to go through")
        self.assertEqual(self.looked_at(other)["error"], "The model's answer held no list.")
        self.assertEqual(self.pending(), [])

    def test_chats_from_before_it_was_turned_on_are_left_alone(self):
        old = self.new_chat(self.c)
        self.say(old, "MEMFACT User has a dog named Biscuit.")
        time.sleep(0.2)
        self.ok("PATCH", "/api/memory", {"extract": True})
        new = self.new_chat(self.c)
        self.say(new, "MEMFACT User plays the cello.")
        self.looked_at(new)
        time.sleep(1.0)
        self.assertEqual([p["text"] for p in self.pending()], ["User plays the cello."])
        self.ok("POST", "/api/memory/extract", {"chat": old}, status=202)   # unless the user asks for one
        self.assertEqual(self.looked_at(old)["found"], 1)

    def test_a_chat_kept_out_of_memory_is_not_gone_through(self):
        self.ok("PATCH", "/api/memory", {"extract": True})
        chat = self.new_chat(self.c)
        self.ok("PATCH", f"/api/chats/{chat}", {"memory": False})
        before = len(self.asked_for_facts())
        self.say(chat, "MEMFACT User has a dog named Biscuit.")
        time.sleep(1.5)
        self.assertEqual(len(self.asked_for_facts()), before)
        self.ok("POST", "/api/memory/extract", {"chat": chat}, status=409)

    def test_the_user_can_have_one_chat_gone_through_now(self):
        chat = self.new_chat(self.c)
        self.say(chat, "MEMFACT User has a dog named Biscuit.")
        self.ok("POST", "/api/memory/extract", {"chat": chat}, status=202)
        self.assertEqual(self.looked_at(chat)["found"], 1)
        self.ok("POST", "/api/memory/extract", {"chat": "nosuchchat"}, status=404)

    def test_a_sleeping_model_is_left_asleep_unless_waking_is_allowed(self):
        self.ok("PATCH", "/api/memory", {"extract": True})
        chat = self.new_chat(self.c)
        self.say(chat, "MEMFACT User has a dog named Biscuit.")
        self.fake_post("/_sleep", {"wake": 0.1})
        time.sleep(1.5)
        self.assertEqual(self.fake_get("/_woke"), {"sleeping": True, "woke": []})
        self.assertEqual(self.pending(), [])
        self.ok("PATCH", "/api/memory", {"extract_wake": True})
        self.assertEqual(self.looked_at(chat)["found"], 1)
        self.assertFalse(self.fake_get("/_woke")["sleeping"])

    def test_it_makes_way_the_moment_a_reply_begins(self):
        self.ok("PATCH", "/api/memory", {"extract": True})
        slow = self.new_chat(self.c)
        self.say(slow, "MEMSLOW\nMEMFACT User has a dog named Biscuit.")
        self.assertTrue(wait_until(lambda: self.ok("GET", "/api/memory")["extraction"]["running"] == slow))
        self.assertTrue(self.ok("GET", "/api/status")["memory_extracting"])
        other = self.new_chat(self.c)
        self.ok("PATCH", f"/api/chats/{other}", {"memory": False})
        started = time.time()
        self.say(other, "hello")
        last = self.looked_at(slow, timeout=5)
        self.assertEqual(last["error"], "Made way for a reply; it will be looked at again.")
        self.assertLess(last["at"] - started, 2.0)
        self.assertEqual(self.pending(), [])
        self.ok("PATCH", "/api/memory", {"extract": False})  # (it would be looked at again; that takes this test too long)

    def fake_post(self, path, body):
        conn = http.client.HTTPConnection("127.0.0.1", self.fake_port, timeout=5)
        conn.request("POST", path, body=json.dumps(body).encode(), headers={"Content-Type": "application/json"})
        conn.getresponse().read()
        conn.close()

    def fake_get(self, path):
        conn = http.client.HTTPConnection("127.0.0.1", self.fake_port, timeout=5)
        conn.request("GET", path)
        data = json.loads(conn.getresponse().read())
        conn.close()
        return data


class ByMeaning(Live, unittest.TestCase):
    """With an embedding server on this machine, facts are also found when no word is shared."""

    @classmethod
    def setUpClass(cls):
        cls.embed_port = free_port()
        cls.embedder = subprocess.Popen([sys.executable, str(ROOT / "tests/fake_llama.py"), str(cls.embed_port)],
                                        stdout=subprocess.DEVNULL)
        wait_port(cls.embed_port)
        cls.EXTRA_ENV = {"QWEN_CHAT_MEMORY_EMBED_URL": f"http://127.0.0.1:{cls.embed_port}",
                         "QWEN_CHAT_MEMORY_EMBED_MODEL": "stand-in", "QWEN_CHAT_MEMORY_POLL_SECONDS": "0.1"}
        super().setUpClass()

    @classmethod
    def tearDownClass(cls):
        super().tearDownClass()
        cls.embedder.terminate()
        cls.embedder.wait(10)

    def test_a_fact_is_found_by_what_it_means(self):
        self.ok("POST", "/api/memory/facts", {"text": "User is vegetarian."})
        self.ok("POST", "/api/memory/facts", {"text": "User plays the cello."})
        self.assertEqual(self.ok("GET", "/api/memory")["embeddings"], {"on": True, "model": "stand-in"})

        def found():
            return self.ok("POST", "/api/memory/recall", {"text": "What should I cook for dinner tonight?"})["facts"]
        facts = wait_until(found)  # the worker gives new facts their vectors within a moment
        self.assertEqual([f["text"] for f in facts], ["User is vegetarian."])
        self.assertGreater(facts[0]["why"]["similarity"], mem.MIN_SIMILARITY)
        self.assertNotIn("terms", facts[0]["why"])
        self.assertEqual(self.ok("POST", "/api/memory/recall", {"text": "What is the capital of Australia?"})["facts"], [])

    def test_a_gateway_with_an_embedding_server_elsewhere_does_not_start(self):
        env = dict(self.env, QWEN_CHAT_MEMORY_EMBED_URL="http://203.0.113.5:8080", QWEN_CHAT_LISTEN_PORT=str(free_port()))
        run = subprocess.run([sys.executable, "-m", "qwenchat", "serve"], cwd=ROOT, env=env, capture_output=True, text=True, timeout=30)
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("must be an http address on this machine", run.stderr)


class VoiceCalls(unittest.TestCase):
    """The voice server puts the core block after its preset, from the same file, read-only."""

    def setUp(self):
        from duplex import memory as voice_memory
        self.voice = voice_memory
        self.tmp = tempfile.TemporaryDirectory()
        self.store = mem.MemoryStore(self.tmp.name)
        self.cfg = {"preset_text": "Speak briefly.", "memory_db": str(self.store.path)}

    def tearDown(self):
        self.store.db.close()
        self.tmp.cleanup()

    def test_the_block_follows_the_preset(self):
        self.assertEqual(self.voice.system_text(self.cfg), ("Speak briefly.", {"core": False, "rev": 0}))
        core = self.store.set_core("Is vegetarian.")
        self.assertEqual(self.voice.system_text(self.cfg),
                         ("Speak briefly.\n\n" + mem.CORE_HEAD + "Is vegetarian.", {"core": True, "rev": core["rev"]}))
        own = self.voice.system_text(self.cfg, {"system": "Be a pirate."})[0]
        self.assertEqual(own, "Be a pirate.\n\n" + mem.CORE_HEAD + "Is vegetarian.")

    def test_it_can_be_left_out(self):
        self.store.set_core("Is vegetarian.")
        self.assertEqual(self.voice.system_text(self.cfg, {"memory": False})[0], "Speak briefly.")
        self.assertEqual(self.voice.system_text({"preset_text": "Speak briefly."})[0], "Speak briefly.", "--no-memory")
        self.store.set_settings({"core": False})
        self.assertEqual(self.voice.system_text(self.cfg)[0], "Speak briefly.", "switched off in the app")
        self.assertEqual(self.voice.system_text({"memory_db": str(self.store.path)}), (None, {"core": False, "rev": 0}))


if __name__ == "__main__":
    unittest.main()
