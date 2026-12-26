# Duplex voice: notes for the Android app

Prototype of a full-duplex voice loop for Disconnect, on the desktop gateway. It lives in `duplex/` on the
local branch `duplex-voice`. It is a separate process on 127.0.0.1:8652 and does not change the gateway on
8642 or the app. Nothing here adds a system prompt: a system prompt is used only when the client sends one.

## Run

    cd ~/code/disconnect-duplex
    python3 -m duplex serve [--fillers] [--filler-after-ms 600] [--voice Harper] [--tts phonon|silent]
                            [--input speechcpp|ear] [--llm http://127.0.0.1:8081] [--reasoning-effort low]

    # latency harness: clips are 16 kHz mono 16-bit WAV, streamed in real time
    python3 -m duplex latency --clips clip1.wav clip2.wav --repeat 5 [--fillers] [--json out.json]

    # barge-in and backchannel checks
    python3 -m duplex barge --question q3.wav --backchannel bc2.wav bc3.wav --interrupt int1.wav int2.wav

`GET /healthz` reports the stages in use. The server refuses to listen off loopback. It has no sign-in of
its own, so reaching it from a phone has to go through the gateway's auth (see "Left for the app" below).

## Phonon on the desktop

The distribution `/usr/bin/llama-tts` (llama.cpp-vulkan-git b13190, built 11 Dec 2026) is older than the
Phonon support that knows Phonon's tuned settings. It logs
`no tuned settings for pocket-tts variant "phonon"` and stops after 7-8 frames (about 0.6 s), which sounds
garbled and cut off. The voices files were not the cause: the public mmproj (sha256 d36be92b...), the
phone's custom voices file (22e37e6c..., adds Alfie, Easton, Harper, Tilly, Zoey) and the backup Tilly file
all fail the same way with b13190 and all work with the pinned build.

Working binary, built for CPU from the phone engine's llama.cpp commit:

    ~/src/duplex-work/llama-pin/build-cpu/bin/llama-tts      (commit 6a72ead81, reports build 13559)
    source: ~/src/duplex-work/llama-pin/src                  (clone of ~/src/glimmer-speed/llama.cpp, unmodified)

    llama-tts -m /mnt/ssd/llm/speech-models/phonon-check/phonon-31m-en-Q8_0.gguf \
              -mm /mnt/ssd/llm/phone/voice/mmproj-phonon-31m-en-voices-F32.gguf \
              --tts-voice Harper -p "Text to speak." -o out.wav -t 8

With it, "What is the tallest mountain in the world?" gives 2.56 s of audio that Nemotron ASR and
Qwen3-ASR both transcribe exactly. One sentence takes about 0.16-0.5 s on the CPU, process start included.
Output is 24 kHz mono.

That binary is in a scratch folder. Before this prototype becomes a service, build or copy it somewhere
permanent. Do not replace `/usr/bin/llama-tts` without deciding that separately. The phone is not affected:
it runs Phonon through libmtmd from the same pinned commit.

## Protocol

WebSocket `ws://127.0.0.1:8652/duplex`. Text frames are JSON objects with a `type`. Binary frames are raw
PCM, 16-bit little-endian mono.

### Client to server

| Frame | Meaning |
|---|---|
| first text frame, optional | `{"type":"start","input":"speechcpp","tts":"phonon","voice":"Harper","fillers":false,"system":"..."}`. All fields optional. `system` is used only if sent. |
| binary | microphone audio, 16 kHz. Any chunk size; 20 ms frames were used in tests. Keep sending during silence and while the reply plays, so barge-in can be heard. |
| `{"type":"config","fillers":true,"voice":"Tilly"}` | change settings mid-session |
| `{"type":"text","text":"..."}` | typed turn, answered by voice |
| `{"type":"cancel"}` | stop the current reply |
| `{"type":"reset"}` | stop the reply and clear the conversation |

If the first frame is binary audio, it is treated as audio and defaults are used.

### Server to client

| Message | Meaning |
|---|---|
| `ready` | `input`, `input_rate` 16000, `tts`, `output_rate` 24000, `format` "pcm_s16le", `voice`, `fillers` |
| `speech_started` | `during_reply`: true if the assistant was thinking or still had audio to play |
| `speech_stopped` | VAD decided the speech ended |
| `transcript` | `text`, `final`. A final one adds `stop_event_after_end_ms` and `final_after_end_ms`, measured on the audio clock from the VAD end of speech |
| `backchannel` | speech during a reply that was only a listening sound; the reply continues |
| `interrupted` | `by`: "partial" or "final". The reply was cut |
| `audio_clear` | `why`: "barge_in", "client", "new_turn", "reset", or "continued" (ear input: the caller went on speaking after a pause, the reply to the first part is void). Drop all queued reply audio now |
| `reply_delta` | `turn`, `text`: reply text as the model writes it |
| `audio_begin` | `turn`, `index`, `kind` "speech" or "filler", `text` (what is spoken), `bytes`, `rate` 24000. The binary frames that follow, until the next `audio_begin`, `audio_end` or `audio_clear`, are this chunk. The first speech chunk of a turn carries `timing` |
| `audio_end` | `turn`: all audio of the reply has been sent |
| `reply_done` | `turn`, `text`, `timing` |
| `config`, `reset` | acknowledgement |
| `memory` | after `ready`, when the call's system prompt ends with the user's core memory block: `core` true, `rev` (the block's version). Not sent when there is no block. A start message with `"memory": false` leaves the block out of that call |
| `error` | `message` |

Audio is sent faster than real time, one chunk per sentence. The client queues it and plays it in order.

### Turn taking

- A final transcript that is not empty starts a reply, unless it was a backchannel during a reply.
- While the assistant is thinking or its audio is still playing, speech from the caller is a candidate:
  - As soon as a partial transcript has a word that is not a backchannel word, the reply is cut
    (`interrupted` by "partial", then `audio_clear`).
  - Otherwise the final transcript decides. A backchannel is a short utterance (up to 2.2 s of speech) made
    only of words like mm-hm, uh-huh, yeah, okay, right, sure. An empty transcript counts as a backchannel
    only if the speech was at most 1.2 s. Words like wait, stop, no, actually, but always interrupt.
  - A real interruption becomes the next user turn once its final transcript arrives.
- An interrupted reply is kept in the history with " [interrupted]" appended.
- Fillers: if enabled and no reply audio is ready `filler_after_ms` after the turn starts, one canned clip
  from `duplex/fillers/` is sent as `kind` "filler".
- Replies are split for speech at sentence ends, line breaks and markdown list items. The first piece may
  also break at a comma once it is 20 characters long. Markdown marks, bullets and horizontal rules are
  removed before speaking.

## Left for the app

Built in 0.17.0 as the app's voice mode (`android/README.md`, "Voice mode"). It sends no `system`, so the server's
preset is used. The proxy routes `/duplex` to 8652 only for a signed-in session (Caddy `forward_auth` to the
gateway's `/api/me`). The list as it was:

- Capture microphone audio as 16 kHz mono 16-bit PCM and stream it continuously over the WebSocket while
  voice mode is open, including while the reply plays (echo cancellation is needed so the reply is not
  heard as the caller speaking).
- Play 24 kHz mono 16-bit PCM chunks in order, and drop the queue at once on `audio_clear`.
- Show `transcript`, `reply_delta`, `backchannel` and `interrupted` as wanted.
- Today the phone listens with whisper.cpp and speaks with Phonon on the phone itself. Decide whether the
  phone keeps doing voice locally, or sends audio to this desktop loop. If it sends audio, the route has to
  go through the gateway's sign-in and TLS, not straight to 8652.
- Spoken style (short answers, no markdown) can only come from a prompt the client sends in `start.system`.
  Without one, Glimmer often answers with markdown lists and long stories.
- Optional: send `config` to turn fillers on or off, and pick a voice.

## Input stage interface (for the Qwen4 streaming ear)

`duplex/inputs.py`. An input stage is a class:

    stage = Stage(on_event, ...)   # on_event(dict) is called on the event loop for each event
    stage.name                     # shown in "ready"
    stage.rate                     # PCM sample rate it accepts, 16000 for the stand-in
    await stage.start()
    await stage.feed(pcm_bytes)    # 16-bit little-endian mono
    stage.fed_ms                   # audio fed so far, ms (used for the timing fields)
    await stage.close()

Events, in order, handled one at a time:

    {"type": "speech_started", "audio_ms": int, "item": str}
    {"type": "speech_stopped", "audio_ms": int, "item": str}
    {"type": "partial", "text": str, "item": str}        # optional, text so far
    {"type": "final", "text": str, "item": str, "speech_ms": float}

`audio_ms` is on the stage's own audio clock: ms of audio fed since the session started. The stand-in is
`SpeechCppInput` (speech.cpp, Nemotron 3.5 ASR streaming 0.6B, Silero VAD). To swap in the Qwen4 ear, add a
class with this shape and register it in `INPUTS`. The turn taking, barge-in and backchannel rules only use
these events.

TTS stages are in `duplex/tts.py`: `rate`, `await synth(text) -> pcm`, `cancel()`, registered in `TTS`.

## The ear input and its voice detector

`--input ear` sends the caller's speech to llama-server's streaming ear (`--llm` must be a server started with
`--ear`). There is no transcript, so the turn taking uses only where speech starts and stops.

    python3 -m duplex serve --input ear --llm http://127.0.0.1:8097
                            [--ear-vad silero|rms] [--ear-min-silence-ms N] [--ear-hold-ms N] [--ear-barge-ms N]
    python3 -m duplex vad [--vad silero|rms] [--min-silence-ms N] [--hold-ms N] clip.wav ...   # offline, no server

The `start` frame may carry `vad`, `min_silence_ms`, `hold_ms`, `min_speech_ms` and `barge_interrupt_ms` for its
session. `ready` has `detector`, the settings in use. The harness commands take `--vad`, `--min-silence-ms` and
`--hold-ms`.

- `silero` (default): Silero VAD v6.2 from `duplex/models/silero-vad-309K-v6.2-F32.gguf` (pinned by SHA-256, see
  `duplex/models/README.md`), run in NumPy on the CPU inside the server, about 0.4 ms for a frame of 32 ms. No
  download, no other process. It needs NumPy.
- `rms`: the detector the ear input had before, by volume (20 ms frames, threshold 350, 250 ms of silence, no hold).

How an utterance ends with `silero`:

- Speech starts at the first frame with a probability of 0.5 or more, once 96 ms of it stayed above 0.35.
- Speech stops after `min_silence_ms` below 0.35: `speech_stopped`, and a `final` with `"open": true`. The reply
  starts now. The sound stream to the ear stays open for `hold_ms`.
- If the caller speaks again within `hold_ms`, it is the same utterance: `speech_resumed` (same `item`), a reply
  that was started for it is dropped (`audio_clear` with `why` "continued") and its turn is taken out of the
  history. The next stop gives a new `final` for the whole utterance.
- After `hold_ms` without speech the stream ends: `sealed`. Speech after that is a new utterance.

Events of the stage, besides the ones above:

    {"type": "speech_resumed", "audio_ms": int, "item": str, "stop": int}   # the stop with this number is void
    {"type": "final", ..., "open": bool, "stop": int}                       # open: a later final may replace it
    {"type": "sealed", "item": str}                                         # the utterance can no longer go on
    {"type": "speech_long", "audio_ms": int, "item": str}                   # see below

While a reply is thought of or played:

- An utterance interrupts once it has lasted `barge_interrupt_ms` (1,100 ms) from its start and the caller is
  speaking at that moment (`speech_long`, `interrupted` by "duration"). A pause inside it does not start the count
  again: "Wait, stop. Tell me about rivers instead." is one utterance and interrupts when its second part begins.
- A shorter one is a listening sound. It is called so (`backchannel`) only when it is sealed, or when the next
  utterance starts, since the caller may still go on.
- A hummed "mm-hm" is often not speech for Silero at all: no event, and the reply goes on.

Measured with the harness against one llama-server with the ear (Q4_K-encQ8, experts of the ear in RAM), the old
code of the ear input against the new one. Clips are sent in real time. Times in ms.

| | `rms` (before) | `silero`, 256 ms of silence | `silero`, 160 ms (default) |
|---|---|---|---|
| End of speech to the final, three questions, p50 (min to max) | 254 (220 to 533), 9 turns | 349 (326 to 386), 9 turns | 258 (246 to 276), 6 turns |
| End of speech to first reply audio, p50 | 1,444 | 1,706 | 1,892 |
| A speaker of four sentences with pauses of up to 0.4 s (7.7 s) | answered after the first sentence, 4.65 s before the end | one turn, the whole sound heard, final 450 after the end | one turn, the whole sound heard, final 304 after the end |
| Stops inside that sound that a reply was started for and dropped | none (the turn was cut) | 2 | 3 |
| "Wait, stop. Tell me about rivers instead." during a reply: cut after | 2,461 | 1,462 | 1,442 |
| "Actually, what about the longest river?" during a reply: cut after | 1,941 | 1,262 | 1,262 |
| Nine listening sounds during a reply ("yeah", "okay", "uh huh, yeah", ...) | none interrupts | none interrupts | none interrupts |

- The time to the first reply audio is mostly the model and the speech output. It differs from run to run by more
  than the detectors do (the model thinks for 0.3 to 1.9 s at "low" effort).
- Both interruptions are cut by duration, at the first speech after 1,100 ms from the start of the utterance.
  "Wait, stop." is 0.74 s of speech and 0.54 s of silence, and "Uh huh, yeah." is 0.96 s of speech, so a rule
  that sees no words cannot cut before the second part starts, about 1.4 s into the clip. The transcript path
  (`--input speechcpp`) cuts at about 1.1 s because it reads the word "wait".
- Silero's probability stays high for about 100 ms after the speech ends. The stop comes at that time plus
  `min_silence_ms`.

## Known limits

- Glimmer sleeps after 300 s idle (`--sleep-idle-seconds 300`) and takes about 100 s to reload when the next
  request wakes it. A first turn after idle can get no answer for that long. This is not in the duplex code.
- Glimmer has one slot. Other clients' requests delay a voice turn.
- At "low" reasoning effort Glimmer still thinks before answering: final transcript to first token was
  about 1.5 s p50 in the harness.
- Silero VAD waits 500 ms of silence before end of speech, and often misses a hummed "mm-hm".
- Ear input: a reply to the first part of an utterance is started and dropped when the caller goes on within
  `hold_ms` (800). After that time, or after the model has begun to think, more speech is a new utterance and the
  duration rule decides, so a short afterthought ("... in French") during a reply counts as a listening sound.
- Ear input: llama-server keeps the sound streams of the conversation. Past ten of them the oldest is deleted
  together with the turns up to it, since the server answers 400 for a message that names a deleted stream.
- Ear input: with other speakers or music in the room Silero hears speech where the volume rule heard only noise
  above its threshold, and the other way round. Neither was measured with noise.
