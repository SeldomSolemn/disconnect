"""Offline checks that the next request of a chat starts with what llama-server has already read.

No model server is needed: the requests are taken where they would be sent. The model (Qwen4, hybrid) can only
reuse its cache up to where a new prompt first differs from the last one, and has to fall back to a saved
checkpoint when that is in the middle, so the next request has to extend the last one exactly.

    python3 -m unittest tests.test_cache_prefix -v
"""

import json
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from qwenchat import db, gen  # noqa: E402
from qwenchat.tools import Plan  # noqa: E402

TOOLS = [{"type": "function", "function": {
    "name": "run_code", "description": "Run a script and get back what it printed.",
    "parameters": {"type": "object", "properties": {"code": {"type": "string"}}, "required": ["code"]}}}]


def render(payload, add_generation_prompt=True):
    """The prompt llama-server makes of a request: a port of the parts of the Qwen4 GGUF chat template used here
    (preserve_thinking on, as the server reports: reasoning of earlier turns is kept)."""
    out = "<|im_start|>system\nReasoning effort is set to " + (payload.get("reasoning_effort") or "xhigh") + "."
    if payload.get("tools"):
        out += "\n\n# Tools\n\n<tools>\n" + "".join(json.dumps(t) + "\n" for t in payload["tools"]) + "</tools>"
    out += "<|im_end|>\n"
    for m in payload["messages"]:
        role = m["role"]
        if role in ("system", "user"):
            out += "<|im_start|>" + role + "\n" + (m.get("content") or "") + "<|im_end|>\n"
        elif role == "assistant":
            out += ("<|im_start|>assistant\n<think>" + (m.get("reasoning_content") or "").strip() + "</think>"
                    + (m.get("content") or "").strip())
            for call in m.get("tool_calls") or ():
                out += "<tool_call>\n<function=" + call["function"]["name"] + ">\n"
                for key, value in json.loads(call["function"]["arguments"] or "{}").items():
                    out += "<parameter=" + key + ">\n" + (value if isinstance(value, str) else json.dumps(value)) + "\n</parameter>\n"
                out += "</function>\n</tool_call>"
            out += "<|im_end|>\n"
        elif role == "tool":
            out += "<|im_start|>tool\n" + (m.get("content") or "") + "\n<|im_end|>\n"
    if add_generation_prompt:
        out += "<|im_start|>assistant\n<think>"
    return out


class FakeUpstream:
    def __init__(self, n_ctx):
        self.n_ctx = n_ctx

    def context_size(self):
        return self.n_ctx

    def prompt_tokens(self, payload, timeout=5.0):
        return None  # sizes are then estimated from the characters, as when the server cannot say

    def sleeping(self):
        return False


class FakeTools:
    def offered(self, modes, chat_id=None, files=(), local=False):
        return json.loads(json.dumps(TOOLS)), {"run_code": ("code",)}

    def plan(self, table, name, arguments, ctx):
        code = json.loads(arguments).get("code", "")
        return Plan(kind="code", label="Run code", query=code, source="code", asks=False,
                    run=lambda: {"text": "output of " + code + "\n" + "x" * 900})


class Manager(gen.Generations):
    def __init__(self, store, n_ctx):
        super().__init__(store, FakeUpstream(n_ctx), {"max_tool_calls": 300, "max_output_tokens": 16384}, FakeTools())
        self.sent = []  # (payload, whether it asked for notes)
        self.script = []

    def finished(self, job, status):
        return False


class Scripted(gen.Generation):
    """A reply whose model answers from the manager's script instead of llama-server."""

    def _stream(self, payload, into=None):
        self.manager.sent.append((json.loads(json.dumps(payload)), into is not None))
        if into is not None:
            into.append("## Goal\n" + "What was said so far, in short. " * 8)
            return {"finish": "stop", "completion_tokens": 50}, []
        step = self.manager.script.pop(0)
        if step.get("reasoning"):
            self.reasoning.append(step["reasoning"])
        if step.get("content"):
            self.content.append(step["content"])
        calls = [{"name": "run_code", "arguments": json.dumps({"code": code})} for code in step.get("calls", ())]
        return {"finish": "tool_calls" if calls else "stop", "completion_tokens": 20}, calls


class Chat:
    def __init__(self, n_ctx=73728, max_out=None):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = db.Store(self.tmp.name)
        if max_out:
            self.store.set_setting("max_output_tokens", max_out)
        self.manager = Manager(self.store, n_ctx)
        self.chat_id = self.store.create_chat("test")["id"]

    def reply(self, text, script):
        """Sends a message; returns the requests of its reply and the reply's stats."""
        self.store.add_message(self.chat_id, "user", text)
        message_id = self.store.add_message(self.chat_id, "assistant", status="generating")
        self.manager.script = list(script)
        start = len(self.manager.sent)
        Scripted(self.manager, self.store.get_chat(self.chat_id), message_id).run()
        row = self.store.get_message(message_id)
        self.last_row = row
        return self.manager.sent[start:], row.get("stats") or {}

    def close(self):
        self.store.db.close()
        self.tmp.cleanup()


TOOL_REPLY = [
    {"reasoning": "I should hash both files.", "content": "Let me check.", "calls": ["sha256sum a b"]},
    {"reasoning": "Now compare them byte by byte.", "calls": ["cmp a b", "ls -l a b"]},
    {"reasoning": "Both agree.", "content": "They match."},
]


def assert_extends(case, before, after):
    """after (the next request) starts with everything before (the last request) was."""
    n = len(before["messages"])
    case.assertEqual(after["messages"][:n], before["messages"], "the messages diverge from the last request")
    case.assertEqual(after.get("tools"), before.get("tools"), "the tools differ from the last request")
    case.assertEqual(after.get("reasoning_effort"), before.get("reasoning_effort"))
    case.assertTrue(render(after).startswith(render(before)), "the rendered prompt diverges from the last one")


class NextMessageAfterTools(unittest.TestCase):
    def setUp(self):
        self.chat = Chat()

    def tearDown(self):
        self.chat.close()

    def test_the_message_after_a_tool_reply_extends_its_last_request(self):
        self.chat.reply("hello", [{"reasoning": "A greeting.", "content": "Hi!"}])
        sent, _ = self.chat.reply("are a and b the same file?", TOOL_REPLY)
        self.assertEqual(len(sent), 3)
        last_loop = sent[-1][0]
        nxt, _ = self.chat.reply("thanks", [{"reasoning": "ok", "content": "Welcome."}])
        assert_extends(self, last_loop, nxt[0][0])

    def test_each_step_of_a_tool_reply_extends_the_one_before(self):
        sent, _ = self.chat.reply("are a and b the same file?", TOOL_REPLY)
        for (before, _), (after, _) in zip(sent, sent[1:]):
            assert_extends(self, before, after)

    def test_two_tool_replies_in_a_row(self):
        self.chat.reply("are a and b the same file?", TOOL_REPLY)
        sent, _ = self.chat.reply("and c?", TOOL_REPLY)
        nxt, _ = self.chat.reply("thanks", [{"reasoning": "ok", "content": "Welcome."}])
        assert_extends(self, sent[-1][0], nxt[0][0])


class Shortening(unittest.TestCase):
    def setUp(self):
        # a small window, so that a short conversation fills it: budget 16384 - (4096 + 512) = 11776 tokens
        self.chat = Chat(n_ctx=16384, max_out=4096)
        for i in range(15):  # about 10K tokens (estimated at 3 characters a token)
            self.chat.store.add_message(self.chat.chat_id, "user", f"question {i} " + "q" * 990)
            mid = self.chat.store.add_message(self.chat.chat_id, "assistant")
            self.chat.store.save_message(mid, f"answer {i} " + "a" * 990, "", "done")

    def tearDown(self):
        self.chat.close()

    def test_notes_come_before_a_tool_reply_once_and_extend_what_was_sent(self):
        sent, stats = self.chat.reply("one more question " + "z" * 200, TOOL_REPLY)
        notes = [payload for payload, is_notes in sent if is_notes]
        self.assertEqual(len(notes), 1, "notes are written once")
        self.assertTrue(sent[0][1], "the notes are written before the reply's first request")
        self.assertTrue(stats.get("compacted"))
        # the request for the notes is the whole conversation as it stands, with the request for notes after it
        asked = notes[0]["messages"]
        self.assertTrue(asked[-2]["content"].startswith("one more question"))
        self.assertEqual(asked[0]["content"], "question 0 " + "q" * 990)
        reply_requests = [payload for payload, is_notes in sent if not is_notes]
        for before, after in zip(reply_requests, reply_requests[1:]):
            assert_extends(self, before, after)
        # the next messages: no more notes, and each request extends the last one
        last = reply_requests[-1]
        for text in ("next", "and the next"):
            sent2, stats2 = self.chat.reply(text, TOOL_REPLY)
            self.assertFalse(any(is_notes for _, is_notes in sent2), "notes are not written again")
            self.assertFalse(stats2.get("compacted"))
            assert_extends(self, last, sent2[0][0])
            last = sent2[-1][0]


class LeavingOutWithoutNotes(unittest.TestCase):
    """Without notes (turned off, or they failed), the oldest messages are left out: seldom, and in one go."""

    @staticmethod
    def conversation(n):
        out = []
        for i in range(n):
            out += [{"role": "user", "content": f"u{i} " + "u" * 300}, {"role": "assistant", "content": f"a{i} " + "a" * 300}]
        return out

    def fronts(self, use_marks):
        budget, mark, fronts = 2000.0, None, []
        for n in range(20, 40):
            messages = self.conversation(n) + [{"role": "user", "content": "latest"}]
            if use_marks:
                kept, dropped = gen.fit_to_context(messages, budget, 3.0, mark, gen.TRIM_TO * budget)
                if dropped:
                    mark = kept[0]
            else:
                kept, dropped = gen.fit_to_context(messages, budget, 3.0)
            self.assertLessEqual(sum(gen._chars(m) / 3.0 + 8 for m in kept), budget)
            self.assertEqual(kept[0]["role"], "user")
            fronts.append(kept[0]["content"][:4])
        return len(set(fronts))

    def test_the_front_moves_seldom(self):
        self.assertGreaterEqual(self.fronts(False), 15)  # one message at a time: a new front at every request
        self.assertLessEqual(self.fronts(True), 5)


if __name__ == "__main__":
    unittest.main()
