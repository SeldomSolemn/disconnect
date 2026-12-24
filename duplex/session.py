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


def speakable(text):
    """Drop markdown marks that should not be read aloud."""
    text = re.sub(r"[*_#`]+", "", text)
    text = re.sub(r"\[([^\]]*)\]\([^)]*\)", r"\1", text)
    text = re.sub(r"^\s*(?:[-+]|\d+[.)])\s+", "", text, flags=re.M)  # list bullets
    text = re.sub(r"\s*\n+\s*", " ", text)
    return text.strip()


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
        self.system = None
        self.turn = 0
        self.reply_task = None
        self.reply_active = False
        self.playing_until = 0.0
        self.sent_audio_s = 0.0
        self.play_started = None
        self.candidate = None
        self.pending_user = []
        self.marks = {}
        self.loop = asyncio.get_running_loop()
        self.input = input_factory(self.on_input)
        self.out_lock = asyncio.Lock()
        self.closed = False
        self.events = asyncio.Queue()
        self.event_worker = None

    # ---- lifecycle -------------------------------------------------------------------------------------

    async def start(self):
        self.event_worker = asyncio.create_task(self._event_loop())
        await self.input.start()
        await self.send_json({"type": "ready", "input": self.input.name, "input_rate": self.input.rate,
                              "tts": self.tts.name, "output_rate": self.tts.rate, "format": "pcm_s16le",
                              "voice": getattr(self.tts, "voice", None), "fillers": self.fillers_on})

    async def close(self):
        self.closed = True
        await self.cancel_reply("closed")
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
            self.history.clear()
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
            self.candidate = {"item": ev["item"], "during_reply": self.busy(), "start_ms": ev.get("audio_ms"),
                              "text": "", "decided": False, "stopped_ms": None}
            await self.send_json({"type": "speech_started", "during_reply": self.candidate["during_reply"]})
        elif kind == "partial":
            if self.candidate is not None:
                self.candidate["text"] = ev["text"]
            await self.send_json({"type": "transcript", "text": ev["text"], "final": False})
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
        elif kind == "final":
            await self.on_final(ev)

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

    async def on_final(self, ev):
        text = ev["text"]
        c = self.candidate
        self.candidate = None
        marks = dict(self.marks)
        marks["final_at"] = self.loop.time()
        timing = self._input_timing(marks, ev)
        await self.send_json({"type": "transcript", "text": text, "final": True, **timing})

        if c and c["during_reply"]:
            if c["decided"]:
                # already interrupted on the partial; this is the new request if it says more
                if text and not is_backchannel(text, ev.get("speech_ms", 0)):
                    await self.user_turn(text, marks=marks)
                return
            if is_backchannel(text, ev.get("speech_ms", 0)):
                await self.send_json({"type": "backchannel", "text": text, "speech_ms": ev.get("speech_ms", 0)})
                return
            if not text:
                return
            await self.barge_in(text, "final")
            await self.user_turn(text, marks=marks)
            return

        if not text:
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

    async def user_turn(self, text, source="voice", marks=None):
        if self.reply_task and not self.reply_task.done():
            await self.cancel_reply("new_turn")
        self.turn += 1
        self.history.append({"role": "user", "content": text})
        self.reply_task = asyncio.create_task(self.reply(self.turn, marks or {}))

    def messages(self):
        msgs = []
        if self.system:
            msgs.append({"role": "system", "content": self.system})
        return msgs + self.history[-20:]

    async def reply(self, turn, marks):
        self.reply_active = True
        self.sent_audio_s = 0.0
        self.play_started = None
        spoken = []
        sentences = asyncio.Queue()
        t0 = self.loop.time()
        timing = {}

        def on_first():
            timing["llm_first_token_ms"] = round((self.loop.time() - t0) * 1000)
            if "final_at" in marks:
                timing["final_to_first_token_ms"] = round((self.loop.time() - marks["final_at"]) * 1000)

        synth_task = asyncio.create_task(self.speak_queue(sentences, turn, t0, marks, timing))
        filler_task = None
        if self.fillers_on and self.fillers:
            filler_task = asyncio.create_task(self.maybe_filler(turn, timing))
        full = ""
        try:
            buf = ""
            first = True
            async for piece in self.llm.stream(self.messages(), on_first):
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

    async def maybe_filler(self, turn, timing):
        delay = float(self.opts.get("filler_after_ms", 600)) / 1000.0
        await asyncio.sleep(delay)
        if "first_audio" in timing or not self.reply_active:
            return
        names = sorted(self.fillers)
        pcm = self.fillers[names[turn % len(names)]]
        async with self.out_lock:
            if "first_audio" in timing:
                return
            await self.send_audio_chunk(pcm, turn, -1, "", "filler", self.loop.time(), {}, {})
