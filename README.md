# Disconnect

A self-hosted chat gateway for a local [llama.cpp](https://github.com/ggml-org/llama.cpp) llama-server (written for
Qwen4-35B-A3B, but it only needs llama-server's OpenAI-style API), with a native Android app and a terminal client.
One user, one password, no accounts. There is no web page: the server answers its API and nothing else.

- `qwenchat/` is the gateway (Python, standard library only: nothing to install).
- `duplex/` is the local full-duplex voice server (streaming speech input, Silero VAD, Kokoro TTS, barge-in, and wake-on-call).
- `android/` is the Android app (plain Java, no Gradle, no AndroidX, no Google services; runs both against your home server and natively on-device; see `android/README.md`).
- `cli/qchat` is the client for a Linux terminal.
- `deploy/` has a systemd user unit and an example Caddy site.

A reply is written by the server, not by the client. Lock the phone, lose signal or close the terminal: the
reply keeps going, is saved, and the client picks it up where it was. Chats are stored on the machine that runs the
gateway, in SQLite.

Companion project: the llama.cpp build and patches this was developed against (SolemnLlama) are at
https://github.com/SeldomSolemn/SolemnLlama
Project page: https://seldomsolemn.com/products/disconnect

## Quickstart

### Android app

1. Download the APK from [GitHub Releases](https://github.com/SeldomSolemn/disconnect/releases/latest) and open it on the phone. Android asks once to allow installs from the app used to open it. Needs Android 8.0 or later on a 64-bit ARM phone.
2. The first start asks for a server address and password. The app has no way past that screen until a model is on the phone, so sign in to your gateway once (see "Quick start" below for the gateway).
3. To run a model on the phone itself: tap the model's name at the top, open the *This phone* tab, and download one of the models your server offers, or use "Import a .gguf file" for one already on the phone. Choose *This phone*. Chats with that model are kept on the phone and work with no connection, in flight mode as well.

### Desktop server (optional)

Point the app at your gateway, which sits in front of your llama-server. The gateway listens on loopback; reach it through your own reverse proxy with TLS, and do not expose the plain port to the internet. Voice mode also needs the duplex server (`duplex/`). Setup of the gateway, the proxy and the phone models is described below and in [android/README.md](android/README.md).

## Mission

Every person has a right to knowledge. Disconnect works toward open, accessible, privacy-focused AI
for everyone, especially disadvantaged and vulnerable people, across an accessibility ladder: models
running on the phone itself, then budget GPUs, then mid-range GPUs, all local, all private, with zero
telemetry, ending in a one-click setup. What works today and what is planned are set out in
[ROADMAP.md](ROADMAP.md).

## Privacy model

- **Zero telemetry.** No analytics, no crash reporting, no update checks and no calls to anyone else, in the
  server or in either client. Text written by the model cannot make a client call out either (remote images are
  shown as links, never loaded). The optional outbound calls are web search, which is off by default and, when
  turned on, goes to the search service named in `search_url` (see "Web search"), and the weather tool of the
  model on the phone, which you allow call by call or turn off and which asks open-meteo.com
  (see [android/README.md](android/README.md)).
- **Self-hosted.** The gateway listens on loopback. You decide how, and whether, to reach it from elsewhere. The
  suggested way is your own reverse proxy with TLS (`deploy/Caddyfile.example`). Do not expose the plain port to
  the internet.
- **Login.** One password (scrypt hash), a rate limit per address, and revocable sessions held in a
  `Secure`, `HttpOnly`, `SameSite=Strict` cookie.
- **Your own app build.** The Android app has no server address built in, and you sign it with a key you create
  on your own machine. For a stricter setup, make the proxy demand a client certificate (mutual TLS) and import
  that certificate into the app: only a phone holding it can reach the login at all.
- **No message text in logs.** The access log has method, path and status only.
- **Memory you can read.** What the gateway remembers about you is one file on your machine, shown word for
  word as the model is given it, and nothing gets into it unless you write or approve it (see "Memory").

## Quick start

    ./qwen-chat set-password      # once; at least 12 characters
    ./qwen-chat serve             # http://127.0.0.1:8642

This expects a llama-server at `http://127.0.0.1:8081` (change `upstream` below).

As a service: copy `deploy/qwen-chat.service` to `~/.config/systemd/user/`, fix the `ExecStart` path to where you
checked this repository out, then run `systemctl --user enable --now qwen-chat`.

Other commands: `./qwen-chat sessions`, `./qwen-chat sign-out-all`, `./qwen-chat config`.

### Reaching it from a phone

1. Point a DNS name you control (written here as `chat.example.com`) at the machine that runs the proxy.
2. Put the proxy in front of the gateway: edit `deploy/Caddyfile.example`, replace `chat.example.com`, and load
   it into Caddy, which gets the TLS certificate for you. If the proxy is on another machine, the gateway still
   listens on loopback; forward to it over a private network, not the open internet.
3. Optional but recommended: require a client certificate at the proxy (the commented block in the Caddyfile).
   Create a private CA and a client certificate with OpenSSL or your tool of choice, keep the CA key offline,
   and put the client `.p12` on the phone.
4. Build and install the app (below), open it, and type `https://chat.example.com`, the password, and the
   client certificate if you use one.

### Building the Android app

    cd android
    export JAVA_HOME=/path/to/a/jdk-17-or-newer
    export ANDROID_SDK_ROOT=/path/to/Android/Sdk      # platforms;android-36, build-tools;36.1.0, platform-tools
    ./build.sh                                        # -> build/qwen-chat-<version>.apk

The first build creates a signing key and its random password in `$QWEN_CHAT_KEYDIR` (default
`~/.config/qwen-chat/android/`, outside this repository and never committed). Keep a backup: Android only installs
an update over the app when it is signed with the same key. See `android/README.md` for details.

## Settings

Defaults are in `qwenchat/config.py`. Override them in `~/.config/qwen-chat/config.json` (a JSON object, for example `{"upstream": "http://127.0.0.1:8081"}`) or with
`QWEN_CHAT_<NAME>` environment variables.

| Setting | Default | Meaning |
|---|---|---|
| `listen_host`, `listen_port` | `127.0.0.1`, `8642` | where the gateway listens; keep it on loopback |
| `upstream` | `http://127.0.0.1:8081` | the llama-server |
| `data_dir` | `~/.local/share/qwen-chat` | chats, sessions, password hash (`chat.db`, mode 600) |
| `model_control` | `true` | allow start / switch / stop of the model from the clients |
| `launcher` | `~/.local/bin/qwen-stack` | optional script you provide that starts the model: run as `launcher --<mode>` and `launcher --stop` with `QWEN_STACK_NO_UI=1`. Without one, set `model_control` to `false` |
| `models` | `{}` | several models to choose from, one running at a time on the upstream port: `{"id": {"label": "...", "launcher": "...", "modes": [...], "default_mode": "...", "match": "part of the model file's path"}}`. Two more keys for a model that needs them: `"contexts": {"mode": context size}` when its modes start it with other context sizes than `qwen-stack`'s (the running mode is told by the context size), and `"efforts": {"none": "low"}` to send it another thinking level in place of one (here: a model that cannot think less than `low`), and `"vram": 6000` or `"vram": {"mode": MiB}` for the graphics memory it takes, shown where a model is chosen until the gateway has measured it (below). A level the running model's template refuses is sent as the nearest one it has, so a chat keeps working when the model is switched. The clients then show a model picker. `GET /api/models` lists them and the running one; `POST /api/model/switch {"model": "id"}` stops what runs, starts that one, waits for it, and goes back to the model that ran before if it does not start. Replies sent during a switch wait for it, and a message sent with `"model": "id"` switches first. Empty: the one `launcher` |
| `modes` | `short, everyday, desk, full` | the modes offered |
| `max_tool_calls` | `300` | tool calls in one reply before it is stopped as going in circles |
| `cookie_secure` | `true` | session cookie is `Secure` |
| `trust_forwarded_for` | `true` | client address from `X-Forwarded-For`, only when the peer is loopback |
| `web_search` | `false` | let the model search the web in chats where it is turned on (see below) |
| `search_url` | `https://mcp.exa.ai/mcp` | the search service; it must speak the same protocol as Exa's endpoint |
| `search_api_key` | empty | an Exa key, if you have one; the endpoint also answers without |
| `search_results` | `5` | results asked for in one search (1 to 10) |
| `code` | `false` | let the model run scripts in a sandbox, in chats where it is turned on (see below) |
| `code_timeout`, `code_memory_mb`, `code_disk_mb` | `60`, `2048`, `256` | what one run may take: seconds, memory, and what a chat's work folder may hold |
| `skills_dir` | `~/.config/qwen-chat/skills` | folders of your own instructions the model can load (see below) |
| `mcp_servers` | `{}` | tool servers (MCP) the model may use (see below) |
| `phone_models_dir` | `~/.local/share/qwen-chat/phone` | the folder of model files the Android app can download to run on the phone itself (see below). The environment variable `DISCONNECT_PHONE_MODELS_DIR` sets it as well |
| `session_days` | `30` | a client stays signed in this long after its last use |
| `max_output_tokens` | `16384` | default cap for one reply; changeable in the app's settings |
| `compact_prompt` | empty | the message that asks the model for notes when a conversation is shortened; empty uses the one in `compact.py` |
| `memory_quiet_seconds` | `180` | how long nothing may have been asked of the model, and a conversation must have been quiet, before the idle model is asked what in it is worth remembering (see "Memory") |
| `memory_poll_seconds` | `30` | how often that is checked |
| `memory_extract_prompt` | empty | the message that asks for it; empty uses the one in `memory_worker.py` |
| `memory_embed_url`, `memory_embed_model` | empty | an embedding server on this machine, so that facts are also found by meaning; an address that is not loopback is refused |

## Putting it on the internet

The gateway is meant to sit behind a reverse proxy that does TLS. `deploy/Caddyfile.example` is a
minimal Caddy site. The event stream of a reply (`/api/chats/<id>/events`) must not be buffered or
compressed by the proxy.

## What protects it

- Without a session only the sign-in call and a health check answer. There are no pages to serve.
- Password: scrypt hash. Five wrong tries from one address lock that address out for a minute,
  doubling up to an hour.
- Session: random 256-bit token in an `HttpOnly`, `SameSite=Strict`, `Secure`, `__Host-` cookie;
  only its SHA-256 is stored. Sessions can be listed and revoked from the app or the command line.
- Every request that changes something must carry a custom header and, when a browser sends
  them, a matching `Origin` and `Sec-Fetch-Site: same-origin`, so a site open in a
  browser cannot act here. (The app and the terminal client send only the custom header.)
- Starting and stopping the model accepts a mode name from a fixed list and nothing else.
- The access log has method, path and status. It never has message text.

## How a reply flows

`POST /api/chats/<id>/send` stores the message and starts a worker thread that streams
`/v1/chat/completions` from llama-server. The worker appends every piece to an in-memory event list
and saves the text every few seconds. Clients read `GET /api/chats/<id>/events?after=N`
(server-sent events) and can reconnect at any event number. `GET /api/chats/<id>` returns the text
so far plus the current event number, which is what a client uses when it comes back.
Text the model writes right before a tool call is a step, not part of the answer: it has gone out as
`c` events by then, so an `{"t": "answer", "d": "..."}` event follows with the answer as it now stands
(usually empty), in place of what the client has shown, and the line goes to the thinking as an `r` event.
A reply says once, with `{"t": "final"}`, that this cannot happen any more: no tool call can follow, so what the
answer holds now stays and everything after it is added to it. A reply that is offered no tools says so before
its first word; one with tools says so when a round has ended without a call. A client that reads the answer
aloud starts there (the chat's `live` object carries `"final"` as well, for a client that joins later).

A message can carry text files (`"attachments": [{"name": ..., "text": ...}]` in the send request).
They are stored with the message and put in front of it, each as a named block, when the
conversation is sent to the model. Saved prompts are a list of `{name, text}` in the settings
(`PATCH /api/settings`), used by the app's `/name` commands; the gateway does not interpret them.

Earlier thinking is not sent back to the model, only earlier answers. When a chat outgrows the
model's context, the oldest messages are left out and the reply says so.

## What a model takes of the graphics memory

`GET /api/status` gives each model in `"models"` a `"vram"`: `{"mode": MiB}` (the key is `""` for a
model without modes), the estimate the app shows beside each choice in its model sheet. An option
that needs more than will be free once the running model is stopped says by how much.

- While a model runs, the gateway reads what its server process holds from the kernel
  (`/proc/PID/fdinfo`, the `drm-resident-vram` of each graphics client) and gives it as
  `"vram": {"used", "total", "model"}`. Nothing is asked of llama-server for this.
- The most a run held is kept in `vram.json` in the data folder, together with the most the run
  before it held; the larger of the two is the estimate. So a model that was just started and has
  not filled its context does not lower it, and a launcher that starts the model smaller shows after
  two runs.
- Until a model and mode has run, `"vram"` in the model's config is used (see `models` above).
  Without either there is no figure.
- Drivers that do not give per-process numbers (NVIDIA's own) leave only the config.

## A model that sleeps

llama-server can unload the model after a time without requests (`--sleep-idle-seconds`) and load
it again for the next one. The gateway works with that:

- `GET /api/status` asks llama-server only `/health` and `/props`, which it answers without waking
  the model and without counting them as use. A sleeping model is reported as `"state": "ready"`
  with `"sleeping": true`. Whether the model is answering a request right now (`"busy"`) comes from
  `/slots`, which does count as use, so it is asked only for `GET /api/status?busy=1` (the app's
  model sheet) and never while the model sleeps.
- A message to a sleeping model wakes it first: the events start with `{"t": "phase", "v":
  "waking"}`, and the reply goes on when the model is loaded. Stop works meanwhile.
- The context figures of a chat are estimated while the model sleeps (`"exact": false`) instead of
  waking it to count.

The first reply after a sleep is slower twice over: the load itself, and the conversation has to be
read again because the cache went with the model.

## Long conversations (compaction)

When the prompt for a reply would no longer fit (the window less the room kept for the reply), the
model first writes notes on the older messages and is from then on given the notes in place of
them. Nothing is deleted: every message stays in the chat, and `DELETE /api/chats/<id>/compact`
goes back to the messages themselves. `compact.py` holds the rules and the wording; `gen.py` does it.

- **Measured, not guessed.** The prompt is sized with llama-server's own template and tokenizer
  (`/apply-template`, `/tokenize`), so the window is used up to the limit before anything happens.
- **Nothing is read twice.** The request for the notes is the conversation exactly as the model was
  last given it (same instructions, tools and thinking level) with one message added, so the
  server's cache covers it and only the notes have to be written.
- **Rarely.** The newest messages stay word for word, up to 30% of the room for a prompt, starting
  at one of the user's messages. The rest is free again, and the cache stays valid until the next time.
- **Notes build on notes.** The next time, the earlier notes are brought up to date, not written afresh.
- **On request.** `POST /api/chats/<id>/compact` (optionally `{"focus": "..."}`) does it now; it
  answers at once and `"compact"` in the chat's view says when it is done.
- **If it fails**, or with `{"compact": false}` in `PATCH /api/settings`, the oldest messages are
  left out of the request, as before.
- Editing a message the notes cover drops the notes.

The message that asks for the notes is `PROMPT` in `compact.py`; `"compact_prompt"` in the config
replaces it. It is sent only for this purpose and never added to a conversation.

## Memory

The gateway can remember things about you from one conversation to the next. All of it is kept in one
file on your own machine, `memory.db` next to `chat.db`, and all of it can be read, changed and deleted:
in the app (Settings, Memory), over the API below, with `qwen-chat memory` in a terminal, or with
`sqlite3`. `memory.py` holds the store and the wording, `memory_worker.py` the part that runs while the
model is idle, `memory_api.py` the routes.

There are two layers.

- **The core block** is a short text that you write and edit yourself, at most 4000 characters: who you
  are, what every conversation should know. It is added to the end of the instructions (the system
  message), so llama-server reads it once and keeps it in its cache of the conversation; it costs no
  reading from one message to the next. Voice calls get the same block after the voice preset
  (`duplex/memory.py` reads it from the same file, read-only; the voice server's `/preset` shows the whole
  text, `--no-memory` leaves it out), and it is part of what the voice server preloads before a call. `GET /api/memory/core`
  answers with the text and with `"section"`: the block exactly as the model is given it, heading
  included. Every earlier version is kept (`/api/memory/core/history`). Changing the block changes the
  front of every conversation, so the next message of a chat is read from the start once.
- **Facts** are single sentences ("User has a dog named Biscuit."), each with two pairs of times: when it
  held in the world (`valid_from`, `valid_to`) and when memory held it (`created`, `expired`), and the
  conversation and message it came from. A fact that stops being true is given an end date and stays on
  record as past; a new wording closes the old row and points back at it; only deleting removes
  something, and then for good (deleted text is overwritten in the file, and the write-ahead log is
  emptied). When you send a message, the facts that bear on it, six at most and within 256 tokens
  (`recall_tokens`), are put after it for the model to read. They are stored with the message, so the
  same text is sent every time after that and the model's cache stays valid, and so that you can see
  them: the chat's view has `"memory": [{"id", "text"}]` on your message, the reply's `stats.memory`
  names the core block's version and the facts' ids, and the event stream carries
  `{"t": "memory", "core": version, "facts": [...]}` when a reply begins. A fact a chat was already
  given is not given to it again.

**Which facts bear on a message.** They are found with SQLite's full-text search (FTS5, word forms
matched by its stemmer). A fact counts when it shares with the message a word that few facts have, or
three words of any kind; one common word is not a reason to bring a fact up, and most messages get
nothing. `POST /api/memory/recall {"text": "..."}` says what a message would be given, and why. Matching
by words misses a fact that is related in meaning only ("what should I cook" and "is vegetarian"). Two
answers to that: such things belong in the core block, which every conversation has; and with
`memory_embed_url` set to an embedding server on the same machine (a llama-server started with
`--embeddings` and a small embedding model) facts are also found by meaning, the two lists merged by
rank. That is off by default: it is one more model to run, and the gateway stays standard library
only (vectors are compared in plain Python, which is fast enough for the few thousand facts a person
has). An address that is not loopback is refused at start.

**Nothing is remembered by itself.** A fact is something you wrote (`POST /api/memory/facts`) or
something you approved. With "Propose facts" on (`{"extract": true}` in `PATCH /api/memory`; it is off
until you turn it on), the model is asked, after a conversation has been quiet for `memory_quiet_seconds`
and while nobody is using it, what the user said about themselves that is worth keeping. Only
conversations that go on after you turned it on are gone through; an older one only when you ask for it
(`POST /api/memory/extract`). What it lists
goes into a queue (`GET /api/memory/pending`), each item with the words of yours it rests on, and
whether those words were really found in your messages. You approve an item, as it is or in your own
words, send it to the core block instead, or reject it; a rejected proposal is deleted and only a hash
of it stays, so that it is not proposed again. Until you approve it, an item is given to no model.

The request is the conversation exactly as the model last read it with one message added, so
llama-server only has to write (the way notes are asked for, see above). It is dropped the moment a
reply begins anywhere, a model that sleeps is left asleep unless you allow waking it
(`"extract_wake"`), and the model is never started for it. The message that asks is `PROMPT` in
`memory_worker.py` (`GET /api/memory` shows the one in use; `"memory_extract_prompt"` in the config
replaces it). It is never added to a conversation.

A chat can be kept out of all this: `PATCH /api/chats/<id>` with `{"memory": false}` (in the app: the
chat's instructions sheet). It is then given no core block and no facts, and nothing is proposed from
it. Deleting a chat deletes what was proposed from it; facts you approved stay, and say that their
conversation is gone.

| Route | |
|---|---|
| `GET /api/memory` | the switches, the core block, counts, the request in use, what the worker is doing |
| `PATCH /api/memory` | `{"core", "recall", "extract", "extract_wake": true/false, "recall_tokens": n}` |
| `GET`, `PATCH /api/memory/core` | the block; `{"text", "base_rev"}` to change it (409 when another device changed it since) |
| `GET`, `POST /api/memory/facts` | `?state=current\|past\|replaced\|all`; `{"text", "valid_from"?, "valid_to"?}` adds one |
| `GET`, `PATCH`, `DELETE /api/memory/facts/N` | one fact with its earlier wordings; change it; delete it for good |
| `POST /api/memory/search`, `/recall` | `{"q"}`: search the facts; `{"text"}`: what that message would be given |
| `GET /api/memory/pending`, `POST /api/memory/pending/N` | the queue; `{"action": "approve" \| "reject", "text"?, "to": "facts" \| "core"}` |
| `POST /api/memory/extract` | `{"chat": id}`: go through that conversation now |
| `GET /api/memory/sync?since=rev` | the core block and the facts in use, for the model on the phone; nothing when unchanged |
| `GET /api/memory/export`, `POST /api/memory/wipe` | all of it as JSON; `{"confirm": "wipe"}` deletes all of it |

Texts to search for go in the body of a POST, never in the address, since a proxy may log addresses.
The phone keeps a copy for its own model (see [android/README.md](android/README.md)). What memory
cannot do yet: facts are not attached to the turns of a voice call (a call has the core block only),
and conversations that stay on the phone are not gone through.

## Context

`GET /api/chats/<id>/context` says what fills the model's context window in a chat: tokens per part
(instructions, what memory adds, the definitions of the tools that are on, your messages, attached files, replies,
tool calls and their results, the thoughts of the last reply), counted with llama-server's `/tokenize`, plus whatever the server counted beyond
those texts (the chat template's markers). When the model is not running the sizes are estimated from
the length of the text and `"exact"` is false.

## Web search

The one thing on the server that talks to a host that is not yours, so it is off twice over: `web_search`
must be set in the config, and then it must be turned on in a chat (`PATCH /api/chats/<id>` with
`{"web_search": "ask"}` or `"auto"`; the app has a switch and `/web`). A chat starts with `"off"`.

With `"ask"` the model has to ask first: when it wants to search, the reply stops, the events carry
the query (`{"t": "s", "state": "ask", "i": n, "q": "..."}`) and nothing is sent anywhere until
`POST /api/chats/<id>/search` answers with `{"index": n, "allow": true}`, `false`, or `true` with
`"always": true` (which sets the chat to `"auto"`). The reply waits as long as it takes; a refusal
is told to the model, which then answers without the search. With `"auto"` it searches unasked.
A message sent with `"search": "allow"` (`POST /api/chats/<id>/send`) lifts the asking for the reply
to that message only; the app's assistant panel sends it when the message itself asks for a search.

In such a chat the request to llama-server carries one tool, `web_search(query)` (`gen.py`,
`WEB_SEARCH_TOOL`); the model's own chat template turns that into its tool instructions. Nothing
else is added to the prompt. When the model calls the tool, the gateway sends the query to the
search service (`search.py`), gives the model the results, and lets it go on; at most six searches
in one reply. The searches and what they returned are stored with the reply and sent along in later
turns, so the model can still refer to them.

What leaves the machine: the search terms the model writes (in an `"ask"` chat only those you
allowed), and the API key if one is set. No chat
text other than those terms, no cookie, no identifier. The terms are the model's choice, so they can
contain words from the conversation. The app shows every search under the reply, with its sources.
The gateway itself never fetches the pages; the excerpts come from the search service.


## Tools

Web search is one of four things the model can be given to use. All of them work the same way:

| Source (key) | What it is | In the config |
|---|---|---|
| `web` | web search, above | `web_search` |
| `code` | running scripts in a sandbox | `code` |
| `skills` | reading your own instructions for a kind of task | a `skills_dir` with something in it |
| `mcp:<name>` | the tools of one MCP server | `mcp_servers` |

Nothing is offered to the model unless the server's config has it **and** the chat has it turned on.
`GET /api/tools` lists what the server has; a chat's own choices are its `tools` map, changed with
`PATCH /api/chats/<id>` and `{"tools": {"code": "ask", "mcp:files": "off"}}`. A mode is `"off"`,
`"ask"` or `"allow"`. `PATCH /api/settings` with `{"tools_default": {...}}` sets what a new chat
starts with (nothing, until you choose).

With `"ask"` the reply stops before every call. The events carry what the model wants to do
(`{"t": "s", "state": "ask", "i": n, "kind": "code", "label": "Python", "detail": "<the whole
script>", "note": "..."}`) and nothing happens until `POST /api/chats/<id>/tool` answers with
`{"index": n, "allow": true}`, `false`, or `true` with `"always": true`. "Always" sets the source to
`"allow"` for this chat; for an MCP server it sets only the one tool that was asked about
(`"mcp:files/read": "allow"`), so the server's other tools keep asking. Skills are only read, so
they never ask.

Each chat that has a tool on carries that tool's definition in the request to llama-server, and
nothing else is added to the prompt. The definitions are in `tools.py` (`web_search`, `run_code`,
`load_skill`); an MCP server's tools come with the names and descriptions the server gives them. If
llama-server refuses a request because of a tool's parameter schema, the request is sent once more
with the schemas reduced to their plain parts. One reply may make at most 40 calls in 30 rounds.
Calls and what they returned are stored with the reply and sent along in later turns.

### Running code

Off unless `"code": true`. It needs [bubblewrap](https://github.com/containers/bubblewrap) (`bwrap`),
and for the memory and process limits the user's systemd. The model gets `run_code(language, code)`
with the interpreters found under `/usr/bin` (python3, bash, node). A run is a script inside a box:

- **No network.** The box has a network namespace of its own with nothing in it. It cannot reach
  the internet, your network, or this machine's own loopback (the gateway, the model server).
- **None of your files.** It sees `/usr` read-only (the installed programs), a work folder of its
  own chat at `/work` (`<data_dir>/work/<chat id>`, deleted with the chat), the skills folder
  read-only, and an empty `/tmp`. There is no home folder in it, no `/etc` beyond a made-up
  `passwd` and `group`, the linker cache and the time zone, no other chat's folder, none of the gateway's environment, no other process of yours.
- **No privileges.** All capabilities dropped, a user namespace it cannot nest, nothing writable
  outside `/work` and `/tmp`.
- **Limits.** Time (`code_timeout`), memory without swap and 128 processes (a systemd scope),
  file size, and the size of the work folder (`code_disk_mb`; a run that goes over is stopped and
  the folder emptied). Over a limit the run is killed with everything it started.

Text files attached in the chat are put in `/work/attached/` for it. With the chat on `"ask"`, the
app shows the whole script before anything runs.

What it is not: a virtual machine. The script talks to this machine's kernel like any program, so a
kernel bug that lets an unprivileged program break out of namespaces would also let it out of the
box. It can also use the processor fully for as long as a run lasts. `tests/test_sandbox.py` checks
each of the claims above against the real box.

### Skills

A skill is a folder in `skills_dir` with a `SKILL.md` in it:

    ~/.config/qwen-chat/skills/release-notes/SKILL.md

    ---
    name: release-notes
    description: How release notes are written for our apps.
    ---
    Start with the version number as a heading. ...

In a chat where skills are on, the model is told the names and descriptions and loads a skill's
text with `load_skill(name)` when a task fits; other files in the folder can be read the same way
(`load_skill(name, file)`), and code in the box finds the folder at `/skills`. A message can also
bring a skill along whether or not skills are on: `"skill": "release-notes"` in the body of
`send` attaches the instructions to that message like a file (the app: `/skill release-notes`).
Nothing is written to the folder by the gateway.

### MCP servers

Tool servers are named in the config and nowhere else; no request to the API can add one.

    "mcp_servers": {
      "files":  {"command": ["npx", "-y", "@modelcontextprotocol/server-filesystem", "/srv/notes"]},
      "wiki":   {"url": "http://127.0.0.1:9000/mcp", "headers": {"Authorization": "Bearer ..."}},
      "search": {"url": "https://mcp.example.com/mcp", "remote": true, "tools": ["search"]}
    }

`command` starts a program and talks to it over its standard input and output (`env`, `cwd`
optional); `url` is a server that speaks streamable HTTP. `tools` limits what is offered to the
names listed; `timeout` is seconds per call (default 120). A `url` on another machine than this one
or your own network is refused unless it says `"remote": true`, and the app then shows which host
the call goes to. A server is started when it is first needed and restarted if it has died.

Two things to know. A program started with `command` runs as you, **outside** the sandbox, with
whatever it can do; the gateway only decides which of its tools the model may call and asks you
first in `"ask"` chats. And what the model passes to a tool goes to that server: for a remote one
that is another outside host besides the search service. Servers are told the client is called
`qwen-chat`, nothing else.

### Location

Off unless `"location": true` is in the config. A chat with Location on offers the model one tool, `get_location`.
The position is the phone's: the Android app gets it from Android's own location service when the model asks
(and, with "Ask first", after you said yes), and sends it with its answer to the call. Nothing is tracked or stored on
the phone, and the app only asks for it while it is open.

- **What the model is told** is one setting for all chats (`location_detail`, in the tools sheet): the *nearest
  town* (with region, country, time zone and local time; the default) or the *exact coordinates*. With the
  first, the app only asks Android for the approximate position, which Android blurs itself.
- **Naming the place uses no network.** `qwenchat/geo.py` picks the nearest of about 34,000 places from
  `qwenchat/data/cities.tsv` (GeoNames, CC BY 4.0; `data/make_cities.py` rebuilds it). The coordinates are not
  written to the database: the stored call holds what the model was told.
- With **web search on in the same chat**, the model can put the place into a search; the question says so.
- "Allow" skips the question, not the phone: the reply waits until the open app has sent the position.
- Only the Android app can supply a position; the terminal client answers that it has none.

## A model on the phone

The Android app can run a small model on the phone's own processor (llama.cpp, built into the app; see
`android/README.md`). The gateway does not run that model. It does three things for it: it hands out the model
file, it answers a question the phone's model puts to the model that runs here, and it keeps what was said.

**The files.** Every `.gguf` in `phone_models_dir` is offered. Nothing is ever put into the app itself.

    ./qwen-chat phone-models        # the folder, what is in it, and how to put the first model there

The first model the app was built for is Qwen3.5 4B at Q4_K_M, the file `Qwen3.5-4B-Q4_K_M.gguf` (about
2.55 GiB) from the Hugging Face repository `unsloth/Qwen3.5-4B-GGUF`:

    mkdir -p ~/.local/share/qwen-chat/phone
    curl -L --fail -C - -o ~/.local/share/qwen-chat/phone/Qwen3.5-4B-Q4_K_M.gguf \
      https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf

Compare its SHA-256 (`sha256sum FILE`) with the one on the file's page there. The gateway needs no restart.
An optional `manifest.json` in the folder gives a file a better name or other values, and can pin its hash:

    {"models": [{"filename": "Qwen3.5-4B-Q4_K_M.gguf", "id": "qwen3.5-4b-q4_k_m", "name": "Qwen3.5 4B",
                 "context_default": 8192, "sha256": "..."}]}

- `GET /api/phone-models` lists them: `{"models": [{"id", "name", "filename", "size_bytes", "sha256",
  "context_default", "download_url"}]}`. The gateway hashes a file in the background the first time it sees it
  (and again when its size or date changes); until then `sha256` is `null` and the app waits. A file that does
  not match a hash pinned in `manifest.json` is listed with an `error` and not handed out.
- `GET /api/phone-models/<id>/file` sends the file. A `Range` header gets that part (`206`, or `416` when it lies
  outside the file), so a download that broke off goes on where it stopped; `If-Range` with the `ETag` of the
  earlier answer gets the whole file instead when the file has changed since. Both need the session, like
  everything else here.
- The app checks the SHA-256 of what it downloaded against the list before it uses the file. `download_url` may
  also be an absolute `https://` address: a list that points at files hosted elsewhere, each pinned by its
  hash, needs nothing new in the app. The app can also take a `.gguf` that is already on the phone.

**The two models together.** The phone's model and the one that runs here can both be loaded. In the app,
each message goes to the one that is chosen at that moment, in the same chat.

- `POST /api/ask {"prompt": "..."}` is the phone's model asking the model here (its tool `ask_desktop`, which
  the app only offers while the gateway is reachable and a model runs, and which waits for your yes unless you
  allowed it). The model is given that prompt and nothing else; nothing is stored. The answer comes as
  server-sent events ending with `{"t": "end", "status", "content", "error", "model", "stats"}`. Closing the
  connection stops the answer.
- `POST /api/search {"query": "..."}` makes one web search for the phone's model, with the search service set
  above. `409` when `web_search` is off.
- `POST /api/chats/<id>/append` adds an exchange that was written on the phone to a chat, so the chat stays
  whole here: `{"messages": [{"role": "user", ...}, {"role": "assistant", "content", "reasoning", "status",
  "error", "stats", "calls"}]}`, with `"replace_from": id` or `"regenerate": true` when the exchange replaces
  an earlier one. No reply is started. Such a reply is marked `stats.by = "phone"`. The tool calls the phone's
  model made are kept to be shown; the model here is given the reply's text only.

A chat that was begun with the phone's model while no server was involved is kept on the phone. It comes here,
as a new chat, when a message in it is sent to the model that runs here.

## Voice

The Android app can be talked to, and reads the answer aloud. Both happen on the phone, in a chat with the
model here as much as in a chat with the phone's own model: the phone turns speech into text (whisper.cpp),
the text is sent the way a typed message is, and the phone speaks the final answer (the Phonon voice, run by
the llama.cpp the app already has). No sound reaches this machine, and nothing here listens or speaks: no
process, no thread, no memory, on the processor or the graphics card. (The app's *voice mode* is something else:
a call with the desktop model, in which the sound does come here, to the duplex server in `duplex/`. The gateway has
no part in it; `android/README.md` says how it works and what the proxy has to check.) What the gateway does for it:

- **The final answer.** The `final` event above: the app reads nothing aloud before it, so neither the model's
  thinking nor a line it wrote before a tool call nor a tool's result is ever spoken.
- **A spoken message.** `"voice": true` in the send request marks the message as spoken. It is stored with the
  message (and with a waiting one), and the model reads a note at the end of that message: its reply is read
  aloud, so a few short, plain sentences, no lists, tables, headings or code unless asked for. The note is
  part of the message, not of the instructions, so what the model has already read of the conversation stays
  as it was. Messages that were typed are not changed.
- **The voice's files.** `GET /api/voice-files` lists the three files the phone needs, in the shape of a phone
  model: `{"files": [{"role": "stt" | "tts" | "tts_voices", "id", "name", "filename", "size_bytes", "sha256",
  "download_url"}]}`. With nothing set up they are public files on Hugging Face (whisper.cpp's `base.en`, and
  Phonon 31M with its voices file; about 150 MB together), each at a fixed revision and with its SHA-256: the
  phone downloads them when you ask for it in the app's voice sheet, checks them, and fetches nothing after
  that. A file in `<phone_models_dir>/voice/` takes the place of the public file of its role and is handed out
  by the gateway like a phone model (`GET /api/voice-files/<id>/file`): `*.bin` is the model that hears,
  `mmproj-*.gguf` the voices file, any other `.gguf` the model that speaks. That is how a voices file with
  more voices in it gets to the phone (`android/README.md` says how one is made).

## Queue, steering, pins

While a reply is being written, `POST /api/chats/<id>/send` with `"when": "queue"` keeps the message
(up to 20 per chat) and sends it when the reply is done; `"when": "steer"` ends the reply where it
is (a tool call that is running is finished first; the reply is kept and marked `stats.steered`)
and sends the message right away. `DELETE /api/chats/<id>/queue/<n>` takes a waiting message back,
`POST /api/chats/<id>/queue/<n>/now` steers with it. Stopping a reply, or a reply that fails, holds
the queue until one of the waiting messages is sent by hand. The `end` event says `"next": true`
when a waiting message was started; the events of that reply are numbered from 0 again.

`PATCH /api/chats/<id>` with `{"pinned": true}` keeps a chat at the top of the list.

## In a terminal

`cli/qchat` is a client for Linux, one file, standard library only. It talks to this server like the phone app does
and to nothing else.

    qchat login http://127.0.0.1:8642      asks for the password; the session is kept in ~/.config/qchat (mode 600)
    qchat                                  talk, full screen: formatted replies, coloured code, a box to type in.
                                           /help lists the commands; Ctrl-C stops a reply, or leaves when
                                           none is being written (cli/qchat_tui.py; QCHAT_PLAIN=1: line by line)
    qchat -c                               go on with the last chat
    qchat "question"                       ask once and print the answer (thinking is not printed when piped)
    git diff | qchat "review this"         what is piped in goes along as a file;  -f FILE attaches more
    qchat chats | status | model desk | model off

Thinking, tool calls and long messages of yours are folded to a line each. Ctrl-O opens or folds all of them; Tab
picks one block (Enter opens or folds just that one, Esc goes back to typing).

### The folder it is opened in

With `"files": true` in the server's config, the model can work with the folder `qchat` was started in: list it, read
and search its text files, and create or change files. `qchat` itself carries these calls out, so the gateway never
touches the files, and every path is held inside that folder (links that lead out of it are refused). A new chat made
in `qchat` starts with reading allowed and writing asked about: each write shows what would change and waits for
y, a (always in this chat) or n. `/tools files off|ask|allow` and `/tools edit off|ask|allow` change that; Shift-Tab
never switches writing to "without asking". Other clients are neither shown nor offered these tools.

While a reply runs, a line under the conversation says what is going on (reading, thinking, writing, running a tool),
for how long and how many tokens so far; each finished step keeps its time and tokens. The bottom line shows how the
tools of the chat are set (Shift-Tab cycles off, ask first, without asking) and how full the context is. Text marked
with the mouse is copied to the clipboard; the wheel scrolls the conversation.

The full-screen look can follow a theme file: `~/.config/qchat/theme.json` gives colours (`#rrggbb` for accent,
accent2, code, string, keyword, number, warn, user, text, dim, bar_fg, bar_bg) and words (app, you, prompt, tool,
empty, thinking, thought). Without that file it uses the terminal's own colours. A change to the file shows in an open qchat within two
seconds.

A call the model wants to make is asked about in the terminal (yes / always in this chat / no); without a terminal
it is refused. It cannot give a position: a call for the location is answered with that.

## Tests

    python3 -m unittest discover -s tests

`tests/fake_llama.py` is a stand-in model server; the tests run the real gateway against it. Web
search is tested against a stand-in search service inside the tests and MCP against
`tests/fake_mcp.py`; no test goes to the internet. `tests/test_phone.py` tries the list of phone models and the
download in parts with a small made-up file, and the question from the phone's model against the stand-in.
`tests/test_voice.py` tries the `final` event with and without tools (nothing that is taken back comes after
it), the note on a spoken message, and the list of voice files. `tests/test_sandbox.py` tries the box for running
code directly (skipped where bubblewrap is missing). `tests/test_duplex_turn.py` tries the turn model of
the voice mode's ear input: its rules with made-up scores, and, where the model's weights file is there (`python3 -m
duplex turn fetch`; skipped without it), the NumPy model against scores of the model's own code and the rules on the
speech clips in `tests/fixtures/turn/`.

## Layout

    qwenchat/   config.py  db.py  auth.py  gen.py (reply worker)  search.py (web search)  context.py (what fills the window)
                tools.py (what the model may use, skills)  sandbox.py (the box for running code)  mcp.py (tool servers)
                compact.py (notes in place of older messages)
                memory.py (what is remembered about you)  memory_worker.py (proposals while the model is idle)
                memory_api.py (the /api/memory routes)
                model.py (start/stop)
                phone.py (model files for the phone)  ask.py (a question from the phone's model)
                voice.py (the voice's files for the phone)
                app.py (HTTP)
    cli/        qchat, the terminal client
    android/    the Android app (plain Java, built by a script; see android/README.md)
    deploy/     systemd user unit, example proxy site
    local/      machine-specific files; ignored by git

## Licence and credits

MIT, see `LICENSE`. The place list in `qwenchat/data/cities.tsv` is derived from GeoNames (https://www.geonames.org/),
licensed CC BY 4.0. The Android app bundles commonmark-java (BSD 2-Clause, `android/libs/commonmark.LICENSE`).
The voice mode's server (`duplex/`) uses Silero VAD (MIT) and, when its weights file has been fetched, turn-1-mini by
p99lab (Apache-2.0, https://huggingface.co/p99lab/turn-1-mini); `duplex/models/README.md` has the files, the licences,
the notice and what was measured.
