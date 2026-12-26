"""One duplex voice session: input events in, reply audio and events out."""

import asyncio
import logging
import re
import time

log = logging.getLogger("duplex")

SENTENCE_END = re.compile(r"([.!?]+[\"')\]]*)(\s+|$)")
CLAUSE_END = re.compile(r"([,;:][\"')\]]*)\s+")
FIRST_CHUNK_MIN = 20     # the first piece of a reply may break at a clause once it is this long
NEWLINE = re.compile(r"\n+")
MAX_CHUNK = 240          # ... or at a space once it is this long

# What people say to show they are listening, not to take the turn.
BACKCHANNELS = {
    "mm", "mmm", "mmhm", "mhm", "mhmm", "mmhmm", "hmm", "hm", "uh huh", "uhhuh", "uh", "um", "ah", "oh", "aha",
    "yeah", "yea", "yep", "yes", "yup", "ok", "okay", "right", "sure", "i see", "got it", "cool", "nice",
    "wow", "true", "exactly", "totally", "go on", "alright", "all right",
}
# Words that ask for the turn even when the utterance is short.
INTERRUPTERS = {"wait", "stop", "no", "hold", "pause", "actually", "but", "hey", "sorry", "excuse"}


def normalize(text):
    text = text.lower().replace("-", " ")
    text = re.sub(r"[^a-z' ]+", " ", text)
    return " ".join(text.split())


def is_backchannel(text, speech_ms, max_speech_ms=2200):
    """A short utterance made only of listening sounds. An empty transcript counts only if it was short."""
    words = normalize(text)
    if not words:
        return 0 < speech_ms <= 1200
    if speech_ms > max_speech_ms:
        return False
    parts = words.split()
    if any(w in INTERRUPTERS for w in parts):
        return False
    # every word belongs to the list, allowing two-word entries such as "uh huh"
    i = 0
    while i < len(parts):
        if i + 1 < len(parts) and f"{parts[i]} {parts[i + 1]}" in BACKCHANNELS:
            i += 2
        elif parts[i] in BACKCHANNELS:
            i += 1
        else:
            return False
    return len(parts) <= 4


def split_ready(buf, first):
    """Take the next piece to speak off the front of buf, if one is complete. Returns (piece or None, rest)."""
    m = SENTENCE_END.search(buf)
    nl = NEWLINE.search(buf)
    if nl and nl.start() > 0 and (m is None or nl.start() < m.start()):
        # a line break ends a spoken piece: paragraph breaks and markdown list items
        return buf[:nl.start()].strip(), buf[nl.end():]
    if m and (m.end(2) < len(buf) or m.group(2)):
        return buf[:m.end(1)].strip(), buf[m.end():]
    if first:
        c = CLAUSE_END.search(buf)
        if c and c.end() >= FIRST_CHUNK_MIN:
            return buf[:c.end(1)].strip(), buf[c.end():]
    if len(buf) > MAX_CHUNK:
        cut = buf.rfind(" ", 0, MAX_CHUNK)
        if cut > 0:
            return buf[:cut].strip(), buf[cut + 1:]
    return None, buf


EMOJI = re.compile(
    "[\U0001F000-\U0001FAFF\U00002600-\U000027BF\U0001F1E6-\U0001F1FF\U00002B00-\U00002BFF\uFE0F\u200D]")


def speakable(text):
    """Drop markdown and emoji that should not be read aloud. A safety net: the voice preset asks for none."""
    text = re.sub(r"!\[[^\]]*\]\([^)]*\)", "", text)                    # images
    text = re.sub(r"\[([^\]]*)\]\([^)]*\)", r"\1", text)                # links: keep the text
    text = re.sub(r"^\s*(?:```|~~~).*$", "", text, flags=re.M)         # code fences
    text = re.sub(r"^\s{0,3}#{1,6}\s+", "", text, flags=re.M)           # headings
    text = re.sub(r"^\s*>\s?", "", text, flags=re.M)                    # quotes
    text = re.sub(r"^\s*(?:[-*+]|\d+[.)])\s+", "", text, flags=re.M)    # list bullets
    text = re.sub(r"^\s*(?:[-*_]\s*){3,}$", "", text, flags=re.M)       # horizontal rules
    text = re.sub(r"^\s*\|?[\s:|-]*-{2,}[\s:|-]*\|?\s*$", "", text, flags=re.M)  # table separator rows
    text = text.replace("|", ", ")                                      # table cells
    text = re.sub(r"[*_#`~]+", "", text)
    text = EMOJI.sub("", text)
    text = re.sub(r"\s*\n+\s*", " ", text)
    text = re.sub(r"\s{2,}", " ", text)
    text = re.sub(r"\s+,", ",", text)
    return text.strip(" ,")

class Generation:
    """One request to the reply model. Pieces are kept in order, so a request started on a partial transcript
    can be picked up later by the reply, or dropped without anything having been spoken."""

    def __init__(self, llm, messages, text):
        self.llm = llm
        self.messages = messages
        self.text = text            # the user text this request was sent with
        self.pieces = []
        self.changed = asyncio.Condition()
        self.done = False
        self.error = None
        self.first_answer_at = None
        self.first_reason_at = None
        self.stats = {}
        self.started_at = None
        self.task = None

    def start(self):
        self.started_at = asyncio.get_running_loop().time()
        self.task = asyncio.create_task(self._run())
        return self

    def on_first(self):
        self.first_answer_at = asyncio.get_running_loop().time()

    def on_reason(self):
        if self.first_reason_at is None:
            self.first_reason_at = asyncio.get_running_loop().time()

    async def _run(self):
        try:
            async for piece in self.llm.stream(self.messages, self.on_first, self.on_reason, self.stats):
                self.pieces.append(piece)
                async with self.changed:
                    self.changed.notify_all()
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            self.error = exc
        finally:
            self.done = True
            async with self.changed:
                self.changed.notify_all()

    async def cancel(self):
        """Stop the request. Closing the HTTP stream makes llama-server stop the slot."""
        if self.task and not self.task.done():
            self.task.cancel()
            try:
                await self.task
            except (asyncio.CancelledError, Exception):
                pass

    async def stream(self):
        i = 0
        while True:
            async with self.changed:
                await self.changed.wait_for(lambda: len(self.pieces) > i or self.done)
            while i < len(self.pieces):
                yield self.pieces[i]
                i += 1
            if self.done:
                if self.error:
                    raise self.error
                return


def words(text):
    return normalize(text).split()


def spec_compatible(spec_text, final):
    """True if the final transcript has the same words as spec_text, or the same words except that the
    final completes the last word of spec_text (a trailing fragment of at least 3 letters)."""
    a = words(spec_text)
    b = words(final)
    if len(a) < 2 or len(a) != len(b):
        return False
    if a == b:
        return True
    return a[:-1] == b[:-1] and len(a[-1]) >= 3 and b[-1].startswith(a[-1])


class Session:
    def __init__(self, send_json, send_audio, input_factory, tts, llm, fillers=None, opts=None):
        self.send_json = send_json
        self.send_audio = send_audio
        self.tts = tts
        self.llm = llm
        self.fillers = fillers or {}
        self.opts = opts or {}
        self.fillers_on = bool(self.opts.get("fillers", False))
        self.history = []
        self.active_streams = []
        self.system = None
        self.spec_on = bool(self.opts.get("speculate", True))
        self.spec_stable_s = float(self.opts.get("spec_stable_ms", 300)) / 1000.0
        self.spec = None            # Generation started on the transcript at the stop event, not yet claimed
        self.retired = []           # speculative requests cancelled but maybe still holding the server slot
        self.spec_timer = None
        self.utt_specs = 0
        self.spec_stats = {"started": 0, "kept": 0, "restarted": 0, "dropped": 0}
        self.turn = 0
        self.reply_task = None
        self.reply_active = False
        self.playing_until = 0.0
        self.sent_audio_s = 0.0
        self.play_started = None
        self.candidate = None
        self.held = None            # ear: speech during a reply that stopped while its stream is still open
        self.voice_turn = None      # ear: the item of the last voice turn and where its message sits in the history
        self.resumed = None         # ear: (item, stop) of the last speech that went on after a stop
        self.pending_user = []
        self.marks = {}
        self.loop = asyncio.get_running_loop()
        self.input = input_factory(self.on_input)
        if hasattr(self.input, "playing"):
            # the turn model of the ear input is told when the reply is being played
            self.input.playing = lambda: self.loop.time() < self.playing_until
        self.out_lock = asyncio.Lock()
        self.closed = False
        self.events = asyncio.Queue()
        self.event_worker = None

    # ---- lifecycle -------------------------------------------------------------------------------------

    async def start(self):
        self.event_worker = asyncio.create_task(self._event_loop())
        await self.input.start()
        describe = getattr(self.input, "describe", None)
        await self.send_json({"type": "ready", "input": self.input.name, "input_rate": self.input.rate,
                              **({"detector": describe()} if describe else {}),
                              "tts": self.tts.name, "output_rate": self.tts.rate, "format": "pcm_s16le",
                              "voice": getattr(self.tts, "voice", None), "fillers": self.fillers_on,
                              "speculate": self.spec_on, "preset": self.opts.get("preset_name")})

    async def close(self):
        self.closed = True
        await self.cancel_reply("closed")
        await self.drop_spec("closed")
        await self._clear_streams()
        if self.event_worker:
            self.event_worker.cancel()
        await self.input.close()

    async def feed(self, pcm):
        await self.input.feed(pcm)

    async def control(self, msg):
        kind = msg.get("type")
        if kind == "config":
            if "fillers" in msg:
                self.fillers_on = bool(msg["fillers"])
            if "voice" in msg and hasattr(self.tts, "voice"):
                self.tts.voice = str(msg["voice"])
            await self.send_json({"type": "config", "fillers": self.fillers_on, "voice": getattr(self.tts, "voice", None)})
        elif kind == "text":
            text = str(msg.get("text", "")).strip()
            if text:
                await self.user_turn(text, source="text")
        elif kind == "cancel":
            await self.cancel_reply("client")
        elif kind == "reset":
            await self.cancel_reply("reset")
            await self.drop_spec("reset")
            await self._clear_streams()
            self.history.clear()
            self.held = self.voice_turn = self.resumed = None
            await self.send_json({"type": "reset"})

    # ---- state -----------------------------------------------------------------------------------------

    def busy(self):
        """The assistant is thinking or still has audio to play."""
        return self.reply_active or self.loop.time() < self.playing_until

    # ---- input events ----------------------------------------------------------------------------------

    def on_input(self, ev):
        # queued, so events are handled one at a time in the order they arrived
        self.events.put_nowait(ev)

    async def _event_loop(self):
        while True:
            ev = await self.events.get()
            try:
                await self._on_input(ev)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                log.exception("input event failed")
                await self.send_json({"type": "error", "message": f"input event failed: {exc}"})

    async def _on_input(self, ev):
        if self.closed:
            return
        kind = ev["type"]
        if kind == "speech_started":
            await self._settle_held()
            self.utt_specs = 0
            self.candidate = {"item": ev["item"], "during_reply": self.busy(), "start_ms": ev.get("audio_ms"),
                              "text": "", "decided": False, "stopped_ms": None}
            await self.send_json({"type": "speech_started", "during_reply": self.candidate["during_reply"]})
        elif kind == "partial":
            if self.candidate is not None:
                self.candidate["text"] = ev["text"]
            await self.send_json({"type": "transcript", "text": ev["text"], "final": False})
            await self.consider_spec(ev["text"])
            # a real interruption is cut off as soon as the words show it is not a backchannel
            c = self.candidate
            if c and c["during_reply"] and not c["decided"] and normalize(ev["text"]):
                if not self._could_be_backchannel(ev["text"]):
                    c["decided"] = True
                    await self.barge_in(ev["text"], "partial")
        elif kind == "speech_stopped":
            t = self.loop.time()
            if self.candidate is not None:
                self.candidate["stopped_ms"] = ev.get("audio_ms")
                self.candidate["stopped_at"] = t
            await self.send_json({"type": "speech_stopped"})
            self.marks = {"speech_stopped_at": t, "audio_ms": ev.get("audio_ms"), "fed_ms": self.input.fed_ms}
            # the user has stopped talking: start the model on the transcript so far, before the final arrives
            if self.input.name != "ear":
                await self.spec_on_stop()
        elif kind == "speech_long":
            c = self.candidate
            if c and c["during_reply"] and not c["decided"]:
                c["decided"] = True
                await self.barge_in("(speech)", "duration")
        elif kind == "speech_interrupt":
            # the turn model hears this speech take the floor: no need to wait for the barge-in time
            c = self.candidate
            if c and c["during_reply"] and not c["decided"]:
                c["decided"] = True
                await self.barge_in("(speech)", "turn_model")
        elif kind == "speech_resumed":
            await self.on_resumed(ev)
        elif kind == "sealed":
            if self.held is not None and self.held["item"] == ev["item"]:
                await self._settle_held()
        elif kind == "final":
            await self.on_final(ev)

    # ---- ear: an utterance that pauses and goes on -----------------------------------------------------------
    #
    # The ear input reports a stop after a short silence and keeps the stream open a little longer. If the caller
    # goes on in that time, the sound goes into the same stream and the item gets another final later.

    async def on_resumed(self, ev):
        item = ev["item"]
        self.resumed = (item, ev.get("stop", 0))
        await self.send_json({"type": "speech_resumed"})
        if self.held is not None and self.held["item"] == item:
            # speech during a reply that paused: still the same candidate, and the barge-in time keeps counting
            self.candidate = self.held
            self.held = None
            return
        turn = self.voice_turn
        if turn is not None and turn["item"] == item:
            # the caller had not finished: drop the reply to the first part, the next final brings the whole sound
            await self.cancel_reply("continued")
            del self.history[turn["history_len"]:]
            self.voice_turn = None
            self.candidate = {"item": item, "during_reply": False, "start_ms": ev.get("audio_ms"), "text": "",
                              "decided": False, "stopped_ms": None, "continued": True}
        # otherwise the final of the stop before has not come yet; on_final() drops it when it does

    async def _settle_held(self):
        """Speech during a reply that stopped and did not go on: it was a listening sound."""
        held = self.held
        if held is None:
            return
        self.held = None
        await self.send_json({"type": "backchannel", "text": "", "speech_ms": held.get("speech_ms", 0)})
        await self._delete_stream(held.get("stream"))

    @staticmethod
    def _could_be_backchannel(text):
        words = normalize(text).split()
        if not words:
            return True
        if any(w in INTERRUPTERS for w in words):
            return False
        allowed = set()
        for b in BACKCHANNELS:
            allowed.update(b.split())
        return len(words) <= 4 and all(w in allowed for w in words)

    async def _delete_stream(self, stream_id):
        fn = getattr(self.input, "delete_stream", None)
        if fn and stream_id:
            await fn(stream_id)

    async def _retire_stream(self, stream_id):
        """Forget an old stream, and with it the part of the talk up to the message that holds it: the server
        refuses a request that names a stream it no longer has."""
        for i in range(len(self.history) - 1, -1, -1):
            content = self.history[i].get("content")
            if isinstance(content, list) and any((p.get("audio_stream") or {}).get("id") == stream_id for p in content):
                cut = i + 1
                while cut < len(self.history) and self.history[cut].get("role") != "user":
                    cut += 1   # never leave the talk starting with the model's reply to a turn that is gone
                del self.history[:cut]
                if self.voice_turn is not None:
                    self.voice_turn["history_len"] = max(0, self.voice_turn["history_len"] - cut)
                break
        await self._delete_stream(stream_id)

    async def _clear_streams(self):
        streams = list(self.active_streams)
        self.active_streams.clear()
        for sid in streams:
            await self._delete_stream(sid)

    async def on_final(self, ev):
        text = ev["text"]
        stream_id = ev.get("audio_stream")
        if self.resumed and self.resumed[0] == ev.get("item") and ev.get("stop", 0) <= self.resumed[1]:
            return   # the caller went on before this final came: a later one brings the whole sound
        c = self.candidate
        self.candidate = None
        self.cancel_spec_timer()
        marks = dict(self.marks)
        marks["final_at"] = self.loop.time()
        timing = self._input_timing(marks, ev)
        extra = {}
        if stream_id:
            extra["audio_stream"] = stream_id
        if "ear_end_ms" in ev:
            extra["ear_end_ms"] = ev["ear_end_ms"]
        await self.send_json({"type": "transcript", "text": text, "final": True, **timing, **extra})

        if stream_id:
            if c and c["during_reply"]:
                if c["decided"]:
                    await self.user_turn("", marks=marks, audio_stream=stream_id, item=ev.get("item"))
                    return
                if ev.get("open"):
                    # the caller may go on: wait until the stream is sealed before calling it a listening sound
                    self.held = dict(c, stream=stream_id, speech_ms=ev.get("speech_ms", 0))
                    return
                await self.send_json({"type": "backchannel", "text": "", "speech_ms": ev.get("speech_ms", 0)})
                await self._delete_stream(stream_id)
                return
            if self.reply_active:
                await self.cancel_reply("new_turn")
            await self.user_turn("", marks=marks, audio_stream=stream_id, item=ev.get("item"))
            return

        if c and c.get("continued"):
            # the ear did not take the rest of an utterance whose first part was already dropped from the history
            await self.send_json({"type": "error", "message": "the ear did not take the sound; please say it again"})
            return

        if c and c["during_reply"]:
            if c["decided"]:
                # already interrupted on the partial; this is the new request if it says more
                if text and not is_backchannel(text, ev.get("speech_ms", 0)):
                    await self.user_turn(text, marks=marks)
                else:
                    await self.drop_spec("backchannel")
                return
            if is_backchannel(text, ev.get("speech_ms", 0)):
                await self.send_json({"type": "backchannel", "text": text, "speech_ms": ev.get("speech_ms", 0)})
                await self.drop_spec("backchannel")
                return
            if not text:
                await self.drop_spec("empty_final")
                return
            await self.barge_in(text, "final")
            await self.user_turn(text, marks=marks)
            return

        if not text:
            await self.drop_spec("empty_final")
            return
        if self.reply_active:
            await self.cancel_reply("new_turn")
        await self.user_turn(text, marks=marks)

    def _input_timing(self, marks, ev):
        """How long after the end of speech the stop event and the final transcript came, by the audio clock."""
        out = {}
        end_ms = ev_end = marks.get("audio_ms")
        if end_ms is None:
            return out
        fed_at_stop = marks.get("fed_ms")
        if fed_at_stop is not None:
            out["stop_event_after_end_ms"] = round(fed_at_stop - end_ms)
        out["final_after_end_ms"] = round(self.input.fed_ms - end_ms)
        return out

    async def barge_in(self, text, how):
        await self.cancel_reply("barge_in")
        await self.send_json({"type": "interrupted", "by": how, "text": text})

    # ---- speculation: start the model on the transcript so far once the user stops talking -----------------
    #
    # Streaming partials arrive in chunks that end mid-word and can sit unchanged for a few hundred ms while
    # the user is still talking, so a stable partial is not a reliable end of turn. The VAD stop event is:
    # it comes about 250 ms after the acoustic end, 120-160 ms before the final transcript. Speculation
    # starts there, on the latest partial, and never while the user is still speaking, so it does not
    # start and cancel requests mid-sentence.

    def cancel_spec_timer(self):
        if self.spec_timer and not self.spec_timer.done():
            self.spec_timer.cancel()
        self.spec_timer = None

    async def drop_spec(self, why):
        spec = self.spec
        self.spec = None
        if spec is not None:
            await self.release(spec)
            self.spec_stats["dropped"] += 1
            await self.send_json({"type": "speculate", "state": "dropped", "why": why, "text": spec.text})

    async def release(self, gen):
        """Cancel a request that will not be used, without waiting for it here: the event loop keeps
        handling input, and the next real request waits for the cancelled one in settle_retired()."""
        if gen.task is not None and not gen.task.done():
            gen.task.cancel()
        self.retired.append(gen)

    async def consider_spec(self, partial):
        """Called on every partial. Before the stop event nothing is started. After it, a partial that
        extends a running speculation without changing its words leaves it alone; one that changes the
        words (a revision) means the speculation is stale, so it is cancelled now, before the final."""
        if not self.spec_on or self.closed:
            return
        c = self.candidate
        if c is None or c.get("stopped_at") is None:
            return
        if c.get("spec_waiting") and len(words(partial)) >= 2 and not c["during_reply"] and not self.busy():
            c["spec_waiting"] = False
            await self.start_spec(partial.strip())
            return
        if self.spec is not None and not spec_compatible(self.spec.text, partial) and words(partial)[:len(words(self.spec.text))] != words(self.spec.text):
            await self.drop_spec("partial_revised")

    async def spec_on_stop(self):
        if not self.spec_on or self.closed or self.spec is not None:
            return
        c = self.candidate
        if c is None or c["during_reply"] or self.busy():
            return
        text = c["text"].strip()
        if len(words(text)) < 2:
            c["spec_waiting"] = True     # no usable partial yet: start on the first one after the stop
            return
        await self.start_spec(text)

    async def start_spec(self, text):
        if self.utt_specs >= 2:
            return
        self.utt_specs += 1
        self.spec_stats["started"] += 1
        msgs = self.messages() + [{"role": "user", "content": text}]
        self.spec = Generation(self.llm, msgs, text).start()
        await self.send_json({"type": "speculate", "state": "started", "text": text, "trigger": "after_speech_stopped"})

    def spec_matches(self, final):
        """Keep the speculative work if the final says the same words as the speculation (after
        normalization), or only completes its trailing fragment, as in "lighthouse" -> "lighthousekeeper"."""
        if self.spec is None:
            return False
        return spec_compatible(self.spec.text, final)

    # ---- replies ---------------------------------------------------------------------------------------

    async def cancel_reply(self, why):
        task = self.reply_task
        if task and not task.done():
            task.cancel()
            self.tts.cancel()
            try:
                await task
            except (asyncio.CancelledError, Exception):
                pass
        # the reply task ends when its audio has been sent, which is before the client has played it
        was_busy = self.reply_active or self.loop.time() < self.playing_until
        self.reply_active = False
        if was_busy:
            self.playing_until = 0.0
            if why != "closed":
                await self.send_json({"type": "audio_clear", "why": why})
        self.reply_task = None

    async def user_turn(self, text, source="voice", marks=None, audio_stream=None, item=None):
        if self.reply_task and not self.reply_task.done():
            await self.cancel_reply("new_turn")
        gen = None
        spec_info = {"spec": "none"}
        if self.spec is not None:
            if source == "voice" and self.spec_matches(text):
                gen = self.spec
                self.spec = None
                self.spec_stats["kept"] += 1
                spec_info = {"spec": "kept", "spec_text": gen.text}
            else:
                self.spec_stats["restarted"] += 1
                spec_info = {"spec": "restarted", "spec_text": self.spec.text}
                await self.drop_spec("final_differs")
                self.spec_stats["dropped"] -= 1   # counted as restarted, not dropped
        marks = dict(marks or {})
        marks["spec"] = spec_info
        self.turn += 1
        self.voice_turn = None
        if audio_stream:
            content = [{"type": "audio_stream", "audio_stream": {"id": audio_stream}}]
            if audio_stream not in self.active_streams:
                self.active_streams.append(audio_stream)
            while len(self.active_streams) > 10:
                await self._retire_stream(self.active_streams.pop(0))
            self.voice_turn = {"item": item, "history_len": len(self.history)}
        else:
            content = text
        self.history.append({"role": "user", "content": content})
        self.reply_task = asyncio.create_task(self.reply(self.turn, marks, gen))

    def messages(self):
        msgs = []
        if self.system:
            msgs.append({"role": "system", "content": self.system})
        recent = self.history[-20:]
        while recent and recent[0].get("role") != "user":
            recent = recent[1:]
        return msgs + recent

    async def settle_retired(self):
        """With one server slot, a new request sent while a cancelled one is still being torn down would
        wait behind it. Give cancelled requests a short moment to finish releasing the slot."""
        pending = [g for g in self.retired if g.task is not None and not g.task.done()]
        self.retired = []
        for g in pending:
            try:
                await asyncio.wait_for(asyncio.shield(g.task), 0.5)
            except (asyncio.TimeoutError, asyncio.CancelledError, Exception):
                pass

    async def reply(self, turn, marks, gen=None):
        self.reply_active = True
        self.sent_audio_s = 0.0
        self.play_started = None
        spoken = []
        sentences = asyncio.Queue()
        t0 = self.loop.time()
        timing = dict(marks.get("spec") or {})
        final_at = marks.get("final_at", t0)
        if gen is None:
            await self.settle_retired()
            gen = Generation(self.llm, self.messages(), self.history[-1]["content"] if self.history else "").start()
        self.gen = gen
        if gen.started_at is not None:
            timing["request_started_before_final_ms"] = round((final_at - gen.started_at) * 1000)

        synth_task = asyncio.create_task(self.speak_queue(sentences, turn, t0, marks, timing))
        filler_task = None
        if self.fillers_on and self.fillers:
            filler_task = asyncio.create_task(self.maybe_filler(turn, timing, gen, final_at))
        full = ""
        try:
            buf = ""
            first = True
            async for piece in gen.stream():
                full += piece
                buf += piece
                await self.send_json({"type": "reply_delta", "text": piece, "turn": turn})
                while True:
                    part, rest = split_ready(buf, first)
                    if part is None:
                        break
                    buf = rest
                    first = False
                    sentences.put_nowait(part)
            tail = buf.strip()
            if tail:
                sentences.put_nowait(tail)
            sentences.put_nowait(None)
            await synth_task
            if gen.first_answer_at is not None:
                timing["llm_first_token_ms"] = round((gen.first_answer_at - t0) * 1000)
                timing["final_to_first_token_ms"] = round((gen.first_answer_at - final_at) * 1000)
            if gen.first_reason_at is not None:
                timing["final_to_first_reasoning_ms"] = round((gen.first_reason_at - final_at) * 1000)
            if gen.stats.get("finish_reason"):
                timing["finish_reason"] = gen.stats["finish_reason"]
            usage = gen.stats.get("usage") or {}
            if usage:
                timing["completion_tokens"] = usage.get("completion_tokens")
            self.history.append({"role": "assistant", "content": full.strip()})
            await self.send_json({"type": "reply_done", "turn": turn, "text": full.strip(), "timing": timing})
        except asyncio.CancelledError:
            # keep what was said so far, so the next turn knows where the reply was cut
            said = full.strip()
            if said:
                self.history.append({"role": "assistant", "content": said + " [interrupted]"})
            raise
        except Exception as exc:
            log.exception("reply failed")
            await self.send_json({"type": "error", "message": f"reply failed: {exc}"})
        finally:
            await gen.cancel()
            for t in (synth_task, filler_task):
                if t and not t.done():
                    t.cancel()
            self.reply_active = False

    async def speak_queue(self, sentences, turn, t0, marks, timing):
        index = 0
        while True:
            sentence = await sentences.get()
            if sentence is None:
                async with self.out_lock:
                    await self.send_json({"type": "audio_end", "turn": turn})
                return
            text = speakable(sentence)
            if not text or not re.search(r"[A-Za-z0-9]", text):
                continue  # nothing sayable, e.g. a markdown rule "---"
            pcm = await self.tts.synth(text)
            if not pcm:
                continue
            async with self.out_lock:
                await self.send_audio_chunk(pcm, turn, index, text, "speech", t0, marks, timing)
            index += 1

    async def send_audio_chunk(self, pcm, turn, index, text, kind, t0, marks, timing):
        now = self.loop.time()
        seconds = len(pcm) / (self.tts.rate * 2)
        if self.play_started is None or now >= self.playing_until:
            self.play_started = now
            self.playing_until = now + seconds
        else:
            self.playing_until += seconds
        if "first_audio" not in timing and kind == "speech":
            timing["first_audio"] = True
            timing["turn_to_first_audio_ms"] = round((now - t0) * 1000)
            if "final_at" in marks:
                timing["final_to_first_audio_ms"] = round((now - marks["final_at"]) * 1000)
            if marks.get("audio_ms") is not None:
                # the audio clock keeps running in real time while the client streams, so the gap between the
                # end of speech and now is the audio fed since then plus the time since the last feed
                timing["end_of_speech_to_first_audio_ms"] = round(self.input.fed_ms - marks["audio_ms"])
        await self.send_json({"type": "audio_begin", "turn": turn, "index": index, "kind": kind, "text": text,
                              "bytes": len(pcm), "rate": self.tts.rate,
                              **({"timing": {k: v for k, v in timing.items() if k != "first_audio"}}
                                 if index == 0 and kind == "speech" else {})})
        step = self.tts.rate * 2 // 10  # 100 ms frames
        for i in range(0, len(pcm), step):
            await self.send_audio(pcm[i:i + step])

    async def maybe_filler(self, turn, timing, gen, final_at):
        """Play a filler only if the model has not produced an answer token filler_after_ms after the final transcript."""
        delay = float(self.opts.get("filler_after_ms", 1000)) / 1000.0
        wait = final_at + delay - self.loop.time()
        if wait > 0:
            await asyncio.sleep(wait)
        if gen.first_answer_at is not None or "first_audio" in timing or not self.reply_active or gen.done:
            return
        timing["filler"] = True
        names = sorted(self.fillers)
        pcm = self.fillers[names[turn % len(names)]]
        async with self.out_lock:
            if "first_audio" in timing:
                return
            await self.send_audio_chunk(pcm, turn, -1, "", "filler", self.loop.time(), {}, {})
