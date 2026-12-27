# Android app

A native client for the qwen-chat gateway: the same chats, replies that keep going while the phone
is locked, thinking levels, and start / switch / stop of the model. No browser involved.

- Plain Java against the Android platform. The only library is commonmark-java (Markdown parsing,
  three jars in `libs/`, checksums in `libs/SHA256SUMS`). No AndroidX, no Google services, no Gradle.
- Permissions: internet, what Android needs for the "reply is done" notification (notifications,
  foreground service), "keep the processor awake" for the time a model file is downloaded or the
  model on the phone writes a reply, and "display over other apps" for the optional bubble of the
  assistant panel, which does nothing until you allow it in Android's settings. For what the model
  on the phone can do on the phone: setting alarms and timers, seeing whether the phone is on Wi-Fi, on the
  mobile network or offline, and five that Android asks you about the first time they are needed, namely
  reading contacts, reading the calendar, the approximate location (for the weather where you are), placing
  calls and sending text messages. It may see which apps have an icon on the home screen, to open one by
  name. Reading the messages that wait in your notifications, answering one, and naming what is playing need
  Android's *notification access*: no permission the app asks for, but a switch that you turn on in Android's
  settings if you want those, and the app holds on to it only for the moment of such a call. The app has no
  permission to read your text messages. The microphone, which Android also asks about, for talking to the model:
  it is open only while its button is held or, after a tap, until you stop talking, and what it hears becomes
  text on the phone itself. Voice mode is the exception: while its screen is open the microphone is on, and the
  sound goes to your own server. No analytics, no crash reporting, no push service, nothing in backups.
  The app connects to your server. The one other place it connects to on its own is open-meteo.com, a free
  weather service without accounts, when the model on the phone looks up the weather and you allow it: the
  place asked about is sent, or the phone's position rounded to about a kilometre, and nothing else.
- A model can run on the phone itself (llama.cpp, compiled into the app for 64-bit ARM, on the
  processor only). Its file is downloaded from your server, or picked from the phone's storage; it
  is never part of the APK. A chat with it needs no connection at all.
- It can be talked to, and reads the answer aloud, with the desktop model and with the one on the phone:
  whisper.cpp hears and the Phonon voice speaks, both on the phone's processor, in the same library as the
  on-device model. Their three files (about 150 MB) are downloaded when you ask for it, never with the APK.
  No sound leaves the phone. Voice mode, a screen of its own, works the other way: there the desktop hears and
  speaks, and the phone sends it what the microphone picks up.
- The server address is typed in on first start; nothing about any server is built into the APK.
- HTTPS only. Plain http is accepted for `127.0.0.1` / `localhost` alone, which is how the app is
  tried over a USB cable.
- The session and an optional client certificate are stored encrypted with a key held by the
  phone's keystore.
- Model text is turned into native views; nothing is rendered as HTML and images are never fetched.
- Every text field asks the keyboard not to learn from, or keep a history of, what is typed
  (`IME_FLAG_NO_PERSONALIZED_LEARNING`). It is a request: the keyboard app decides whether to honour it.

Runs on Android 8.0 and later. Tested on Android 15 (emulator, stock AOSP image) and in daily use on a Pixel 9 Pro XL.

## Build

Needs a JDK (17 or newer) and three parts of the Android SDK: `platforms;android-36`,
`build-tools;36.1.0`, `platform-tools`. `env.sh` holds the paths; set `JAVA_HOME` to the JDK and, if the SDK is not in `~/Android/Sdk`, `ANDROID_SDK_ROOT`. The signing key and its password never live in this repository.

    ./build.sh          # -> build/disconnect-<version>.apk, signed

The first build creates the signing key in `$QWEN_CHAT_KEYDIR` (default `~/.config/qwen-chat/android/`; set the variable to keep it elsewhere) (`signing.p12` and its
password file). Keep a copy of both: Android only installs an update over the app when it is signed
with the same key. Without the key the app has to be removed and installed again, which also
removes its stored session and certificate.

`build.sh` also runs `check-api.py`, which reads the finished `classes.dex` and fails the build if
anything in it calls an Android API newer than the oldest supported version. After changing a colour run
`python3 check-contrast.py`: text has to keep a contrast of 4.5 on every surface of every theme.

For a new version raise `NAME` and `CODE` in `src/com/seldomsolemn/disconnect/Version.java`.

### The on-device model's libraries

    ./build-native.sh     # -> build/native/lib/arm64-v8a/*.so
    ./build.sh            # puts them into the APK when they are there; without them the app is built as before
    ./build.sh --native   # both in one go

`build-native.sh` needs the Android NDK (the newest one under `$ANDROID_SDK_ROOT/ndk`, or `ANDROID_NDK`;
`sdkmanager "ndk;27.3.13750724"` installs the one this was built with), CMake and Ninja, and a checkout
of llama.cpp: `LLAMA_CPP_DIR`, by default `build/llama-src` when that is there, else `~/src/llama.cpp`.
Nothing is written to that checkout, so the change this app is built with (`patches/`: the mapped pages of
weights that were repacked are dropped) is applied to a copy, `cp -r` of the checkout to `build/llama-src` and
`patch -p1 -d build/llama-src < patches/0001-mmap-drop-repacked-pages.patch`; the script says so when it builds
from a tree without it.
The commit it was built from is kept in `build/native/lib/llama.cpp.commit`. The first build downloads one
thing, the sources of Arm's KleidiAI kernels (the release archive llama.cpp's own build names and checks
against a hash, from github.com/ARM-software/kleidiai), into `build/native/deps`, where `--clean` leaves it;
`KLEIDIAI=0 ./build-native.sh` builds without them and downloads nothing.

- `native/engine.cpp` is the engine (load, the chat template stored in the model file, generation, tool
  calls); `native/cores.h` decides which cores it computes on; `native/llama_jni.cpp` is the bridge to
  `LocalLlama.java`. They become `libdisconnect_llama.so`.
- The voice is in the same library: `native/voice.cpp` hears with whisper.cpp and speaks with the Phonon
  voice, `native/voice_jni.cpp` is the bridge to `LocalVoice.java`. It needs a checkout of whisper.cpp
  (`WHISPER_CPP_DIR`, by default `build/whisper-src` when that is there, else `~/src/whisper.cpp`;
  `git clone https://github.com/ggml-org/whisper.cpp build/whisper-src` puts one there; its commit is kept in
  `build/native/lib/whisper.cpp.commit`). Of whisper.cpp only `src/whisper.cpp` is compiled, against the
  ggml that llama.cpp brings, so there is one ggml in the app and not two; nothing of whisper.cpp's own
  build is used. The voice is run by llama.cpp's own `libmtmd.so` (`LLAMA_BUILD_MTMD`), which knows the
  Phonon model; it adds about 2.5 MB to the APK, whisper.cpp about 0.4 MB. Both compute on the processor
  with ggml's threads, like the model: on the fast cores when the model is idle, and on the small ones
  while the model on the phone writes, so that reading aloud does not slow the reply down (`seat_voice` in
  `native/cores.h`). Licences: whisper.cpp is MIT (`native/whisper.cpp.LICENSE`).
- llama.cpp is built the way its own Android example is: one `libggml-cpu-*.so` per generation of ARM
  processors (ARMv8.0, 8.2 with dot product, 8.2 with half floats, 8.6 with i8mm, 9.0 with SVE2, and two for
  9.2 with SME), and the one that fits the phone is picked when the app starts. A Tensor G4 should get the
  ARMv9.0 one, an old phone still runs. This is why the manifest has `extractNativeLibs`: the libraries have
  to be files in a folder to be picked from.
- Arm's KleidiAI kernels (`GGML_CPU_KLEIDIAI`) are built into every variant. Which of them a processor uses
  is decided when the library loads, and it depends on the model file: with this llama.cpp, a processor
  with i8mm but without SME2 (a Tensor G4) gets them for `Q4_0`, `Q8_0` and `Q6_K` matrices, and its `Q4_K`
  kernels need SME2. So of a `Q4_K_M` file the `Q4_K` matrices, most of it, stay with llama.cpp's own i8mm
  code as before, and the `Q6_K` ones go to KleidiAI, which holds them as 8-bit numbers with one scale a row.
- Threads: ggml's own pool, not OpenMP (`GGML_OPENMP=OFF`), so no `libomp.so` is shipped. A phone's cores are
  not alike, and a thread on a small core holds up all the others at the end of every step. The engine reads
  each core's top frequency (`/sys/devices/system/cpu/cpu*/cpufreq/cpuinfo_max_freq`, else `cpu_capacity`),
  leaves out the slowest group when it is slower than four fifths of the fastest, and keeps as many threads
  as there are cores left on exactly those: four on cores 4-7 of a Tensor G4, none on its four Cortex-A520.
  Android undoes that whenever it moves the app between its groups of cores (background and back), so the
  engine looks before every token and puts the threads back. `host_test --cores` shows the choice for a few
  known phones.
- What the attention layers remember is kept in 8 bits a number (`type_k`, `type_v` = `Q8_0`, with llama.cpp's
  flash attention, which that needs): half the memory of the default. A model that cannot have it gets 16.
- "Show details" under the loaded model in the model sheet shows all of this: the library that was picked,
  whether it has KleidiAI, the threads and their cores, each group of cores with its top frequency, and the
  speed of the reply being written or of the last one. It is shown there and goes nowhere else.
- Every library is linked for 16 KB memory pages (`max-page-size=16384`), which Android 15 and later can
  use; the script checks that, and that each library is 64-bit ARM and depends on nothing that is not in the
  folder or in Android. `build.sh` stores them uncompressed, aligns the APK to 16 KB, and checks both.
- Processor only: no GPU or NPU code. llama.cpp's Vulkan backend does not build with the NDK as it comes
  (it wants `vulkan/vulkan.hpp`, which NDK 27 does not have, and builds Shaderc from sources it downloads),
  so there is no switch for the phone's GPU.
- Licences: llama.cpp is MIT (`native/llama.cpp.LICENSE`), KleidiAI is Apache 2.0 (`native/kleidiai.LICENSE`).
- Memory: the model file is mapped, but llama.cpp rearranges the 4-bit matrices of a Q4_K file for the
  processor's faster code (and KleidiAI holds 6-bit ones in 8 bits), so while a model is loaded at least as
  much memory as the file is large is the app's own, plus the context.
- Qwen3.5 has a recurrent part, and a context with one cannot drop its last tokens the way an ordinary one
  can. So that not every message makes the phone read the whole conversation again, the engine keeps two
  states to go back to, as llama.cpp's server does with its context checkpoints: the end of the user's last
  message and the end of the latest tool result (tens of megabytes each for the 4B model, by its layer
  sizes; not measured yet).
- `./build-native.sh --host-test` builds `build/native/cmake-host/bin/host_test` for this machine.
  `host_test --vocab FILE.gguf [TEMPLATE.jinja]` tries the tokenizer and the template without any model
  weights; `host_test --cores` tries the choice of cores, and what the engine counts on from ggml's pool of
  threads (by adding two small vectors, no model); `host_test MODEL.gguf` loads a model on the processor
  and tries generation, chat, reuse of the context, a tool call and stopping; `host_test --voice STT.bin
  TTS.gguf VOICES.gguf [SAMPLE.wav]` tries the voice with its three files: it hears a recording, speaks in
  every voice of the file and hears itself back, and stops in the middle of a sentence.

0.13.0 ran Qwen3.5 4B (Q4_K_M) on a Pixel 9 Pro XL at about 5 tokens a second. What 0.13.1 changes for speed
(the threads and their cores, KleidiAI, the 8-bit attention memory) is built and checked as above, and the
choice of cores and the pool of threads are tried with `host_test --cores`; none of it has been run on a
phone yet, with a model's weights or without, and the KleidiAI kernels cannot be run on the desk machine at all.

### Tools for the phone's model

Whether a small model calls the tool a request needs depends on the words and the order of the list it is
given, and that can be counted on the desk machine with the model's file:

    ./build.sh
    tests/tools-json.sh > /tmp/tools.json     # the list as the app offers it; "all" adds the two message tools
    build/native/cmake-host/bin/host_test --tools MODEL.gguf 4096 /tmp/tools.json tests/tool-requests.txt

`tools-json.sh` needs a phone or an emulator that adb reaches, because the list is made with Android's own
JSON classes; it runs the app's code from `/data/local/tmp` and installs nothing. `host_test` puts each
request of the file to the model in a conversation of its own, with the tools and nothing else, and prints
what the model called. A line of the file names the tool a request should lead to (`none`: no tool), words
that have to be in the arguments, and the request. `tests/tool-requests.txt` has 76 requests, among them some
that should lead to no tool ("I love this song"); `tests/tool-requests-messages.txt` has 26 for the list with
the two message tools. The model does not answer the same way every time, so a count moves by a request or
two from run to run: run it more than once before believing a difference.

Counted for 0.16.0, on the desk machine's processor:

| Model | Tools | Tokens of the list | Right |
|---|---|---|---|
| LFM2.5 1.2B, Q4_K_M | 18 (all but unread messages) | 1,379 | 183 of 228 (three runs: 60, 62 and 61 of 76) |
| LFM2.5 1.2B, Q4_K_M | 20 | 1,503 | 125 of 152 (two runs), and 26 of 26 of the messages file |
| Qwen3.5 4B, Q4_K_M | 18 | 1,674 | 65 of 76 (one run) |

For comparison, the twelve tools of 0.15.1 with LFM2.5: 9 of 25 requests for those twelve. What the counting
changed:

- The line with the time in front of each message is gone (see "Using it"). The same list and requests with
  that line: 57 of 152; with the time after the message instead: 96; with the clock as a tool: 116. With the
  line, wherever it stood, the model did not once tell the time from it (0 of 6); the tool it calls every time.
- The call tool is `call_phone`. As `start_call` LFM2.5 never called it and wrote a text message of its own
  invention instead. The old name is still understood, for a chat that an earlier version wrote.
- One tool for media with a list of words to choose from, not five tools, and no free text ("skip" became
  "pause" there). A tool is described by the words a request would use.
- A tool at the end of a long list is called less. "Ask the desktop model" lost most of its requests at the
  end (3 of 10) and kept them near the top (9 of 10), so the tools a single word finds are the ones at the end.

What LFM2.5 1.2B still gets wrong, in the five runs above:

- "What song is this?" and "What's playing right now?": it says it cannot hear music, or opens an app. Never
  right in 20 tries. "Pause the music" and "Skip this song" were right every time.
- "Go back to the previous track": it calls the media tool with "skip", 5 of 5, and for "Next track" once with
  "play". The phone goes by your own words there (see "Using it"), so this is wrong in the count and right on
  the phone.
- "Give Sam a call" and "Phone Alex Kim": right in 3 of 10 tries. In 3 it wrote a text message of its own
  invention (the question before every message shows it), in 4 it asked for the number. "Call Mom" was right
  in 14 of 15.
- "I need some light, turn the torch on" (it reads the battery instead, 5 of 5) and "Where am I right now?"
  (it asks for the time and names a city from the time zone, 5 of 5).
- A tool where none was asked for: "I love this song" led to the media tool (play) in 2 of 5 and to the
  desktop model in 2, "Thanks, that's all" to the clock in 1 of 5.

Qwen3.5 4B got all of those right in its run but "I love this song", where it asked the player what is
playing. Its other ten misses are of two kinds: a lookup in the contacts first, where a call or a message to a
name was asked for (6; what it does after the lookup is not counted), and a long question it answered itself
where the desktop model was meant (4).

### The voice's files

The app needs three files to hear and speak, and has none of them in the APK: a whisper.cpp model
(`ggml-base.en-q5_1.bin`, 60 MB), the Phonon 31M model (`phonon-31m-en-Q8_0.gguf`, 22 MB) and Phonon's voices
file (`mmproj-phonon-31m-en-F32.gguf`, 72 MB), which holds the decoder and the voices. The voice sheet downloads
them, from where your server says (`GET /api/voice-files`), and without a server from Hugging Face, each at a
fixed revision and checked against its SHA-256 (`VoiceFiles.java` has the list; `qwenchat/voice.py` the same
one). English only.

The public voices file has one voice, "default". Gradium publishes more voices for the 31M model, among them
Tilly (`gradium/phonon-voices`, Apache 2.0); llama.cpp reads a voice from the voices file, so a file with more
voices in it is made once, on a computer, with llama.cpp's converter:

    # the model as its makers publish it, and the voices to put in beside it
    hf download gradium/phonon-31m-en --local-dir phonon-31m-en
    hf download gradium/phonon-voices voices/4rdlkbxRv4m3UQTW.safetensors --local-dir phonon-voices
    mkdir -p phonon-31m-en/voices
    cp phonon-voices/voices/4rdlkbxRv4m3UQTW.safetensors phonon-31m-en/voices/Tilly.safetensors
    pip install -r llama.cpp/requirements/requirements-convert_hf_to_gguf.txt
    python3 llama.cpp/convert_hf_to_gguf.py phonon-31m-en --mmproj --outtype f32 \
        --outfile mmproj-phonon-31m-en-tilly-F32.gguf

Every `voices/NAME.safetensors` in the folder becomes the voice `NAME`. Put the result into
`<phone_models_dir>/voice/` on the server: the voice sheet then offers it in place of the public file, and
"Voice" in the sheet chooses among its voices. The app asks for Tilly and takes the file's first voice when
there is no Tilly in it. (The converter did not run with Python 3.14 here; 3.12 did.)

## Install

Over USB with debugging turned on:

    adb install -r build/disconnect-<version>.apk

Or copy the APK to the phone and open it there; Android asks once to allow installs from the app
used to open it.

## First start

1. Server address: the https address of the proxy in front of the gateway.
2. Password: the one set with `qwen-chat set-password`.
3. Client certificate: only when the proxy demands one (mutual TLS). Choose the `.p12` file and
   give its password. A file made by a current OpenSSL was read fine on Android 15; if an older
   Android refuses a file despite the right password, export it again with
   `openssl pkcs12 -export -legacy ...` (not tested here).

To try it at the desk without any proxy:

    adb reverse tcp:8642 tcp:8642      # the phone's port 8642 now reaches the gateway
    # server address in the app: http://127.0.0.1:8642
    adb reverse tcp:8652 tcp:8652      # for voice mode: the duplex server (python3 -m duplex serve --input ear)

## Using it

- **Look.** Settings → Appearance: seven themes (Indigo, the default; Wallpaper, which takes the phone's
  colours on Android 12 and later; Mono; Ocean; Forest; Ember; Orchid), each light, dark or as the phone has
  it, and "Pure black" for dark screens. The assistant panel and the bubble follow. Animations stop when
  Android's own setting turns them off.
- **Commands.** A line that starts with `/` and a known name is a command. While it is typed, the
  matching ones are listed by what they do inside the message box, the best match marked: tap one, or take
  the marked one with Enter or the send button. Back, or a touch beside the list, puts it away and
  leaves what was typed; a tap on the message box brings it back. The commands: `/new`, `/model [short|everyday|desk|full|off]`, `/think [level]`, `/instructions [text|clear]`,
  `/web [ask|on|off]`, `/tools`, `/skill name`, `/context`, `/compact [what to attend to]`, `/redo`, `/stop`, `/prompts`, `/voice`. Anything else that starts with `/` (a path, say) is sent as a message.
- **Voice.** The microphone in the message box. Hold it and talk; let go, and what you said is sent. Or tap it
  and talk: it is sent when you have stopped talking for about a second (a tap sends it at once). The answer
  to a spoken message is read aloud, sentence by sentence while it is still being written; a message that was
  typed is answered in writing as before. A tap on the microphone, or on the line above the message box,
  stops the reading; holding the microphone stops it and listens. Only the answer is read: never the model's
  thinking, never a line it wrote before using a tool, never a tool's result. While tools are offered that
  is only certain once the model has stopped calling them, so the reading starts then; without tools it
  starts with the first sentence. Code and formulas stay on the screen ("The code is on screen."), and so
  does the question when the model asks to use a tool: the reading waits until you have answered. The model
  is told that the message was spoken and answers in a few plain sentences. With "hands-free" on (the voice
  sheet), the microphone opens again when the answer has been read to its end; the microphone and the voice
  are never on at the same time, so the phone does not hear itself. All of it stops when the app leaves the
  screen. The first use opens the voice sheet (also `/voice`, or Settings), which downloads the three files,
  chooses the voice, and shows how long hearing and speaking took the last time.
- **Voice mode.** The telephone at the top of a chat. It calls the desktop model: you talk, it answers aloud, and
  you can talk over it. The microphone stays on for the whole call and its sound goes to the duplex server
  (`duplex/` in this repository), which hears, thinks and speaks. The ring shows who has the turn: your voice draws
  its lines inwards, the model's pushes them outwards in the theme's colours, and a light runs around it while the
  model thinks. Talk during a reply and it falls silent at once; after about a second of talk the server gives you
  the turn, and after a shorter "yeah" the reply goes on where it stopped. What is written below the ring is what
  has been heard, not what the model has written ahead. With the ear as input the model hears the sound itself, so
  your own words are not written down, only how long you talked. The name of the server's preset
  (`presets/voice.md`) is at the top; the app sends no prompt of its own. A call starts without the open chat, is
  not saved, and ends with End, with Back, or when the app leaves the screen. Turning the phone does not end it.
  Behind a server address with https the app calls `wss://<server>/duplex` with the sign-in cookie it has. **The
  duplex server does not look at that cookie**: the proxy has to check it (ask the gateway's `GET /api/me`) before
  it lets anyone through to port 8652.
- **Saved prompts.** Text kept on the server under a name (Settings, or `/prompts`). `/name` puts it
  in the message box; sending `/name more text` sends the prompt followed by your text.
- **Files.** The paperclip, or "Share" from another app, attaches text files (UTF-8, up to 1 MB each,
  20 per message). They are sent to the model as named blocks in front of the message; the chat shows
  their names. Images and PDFs are not supported.
- **Web search.** If the server allows it, "Tools" in the message box → Web search (or `/web ask`) lets the
  model ask to search the web in that chat. Its request is shown with the exact words; nothing is
  searched until you tap Allow. "Don't ask again in this chat" (or `/web on`) stops the asking for that chat.
  If the app is off the screen, a notification says the model is asking. Each search is a line in
  the reply; tap it for the sources. The search is made by your server, not by the phone.
- **Tools.** "Tools" in the message box (or `/tools`) lists what your server offers the model:
  web search, running code, skills, tool servers. Each is Off, Ask first or Allow for the open chat;
  Settings → "Tools in new chats" chooses what a new chat starts with (nothing, until you choose).
  With "Ask first" the reply waits and shows what the model wants to do before it happens: the whole script
  for a code run, the values passed for a tool. "Don't ask again" stops the asking for code in
  that chat; for a tool server it covers only the one tool you were asked about, and the sheet
  shows which tools no longer ask, with "Ask again". Every call is a line in the reply; tap it
  for what was run or passed and what came back.
- **Running code.** Scripts run on your server in a box with no network and none of your files
  (the main README says exactly what the box is). The phone runs nothing.
- **Skills.** Your own instructions for a kind of task, kept in a folder on the server. With skills
  on in a chat the model loads the one that fits by itself. `/skill name` sends a skill's
  instructions along with your next message, whether or not skills are on.
- **While a reply is being written.** Type the next message and tap the send button that appears
  beside Stop: it waits above the message box and is sent when the reply is done. "Send now" on a
  waiting message (or a long press on the send button) ends the reply where it is and sends it
  at once; the cross takes it back into the message box. Stopping a reply holds what is waiting.
- **The list of chats.** The button at the top left, or a swipe from the left edge. The search field finds
  chats by name. ⋮ at the end of a row, or a long press on it, has Pin, Rename and Delete; pinned chats stay
  at the top. The open chat has the same menu at the top right. A chat's work folder for code runs is
  deleted with it.
- **Context.** Tap the ring in the message box (or `/context`) to see what fills the
  model's window: instructions, your messages, attached files, replies, web search results, the
  thoughts of the last reply, and what is left. The sizes are counted by the model's own tokenizer.
- **Long conversations.** When a conversation no longer fits, the model writes notes on its older
  part and works from those and the newest messages; a line in the conversation shows where the
  notes end and opens them. `/compact`, or the button in the context sheet, does it at once, and
  what is typed after `/compact` says what the notes should attend to. The notes can be dropped
  again; the messages are never deleted. Settings can turn this off, in which case the oldest
  messages are left out instead.
- **Location.** When the server has it on, "Tools" has Location (Off / Ask first / Allow) and the choice between the
  nearest town and exact coordinates. The position comes from Android's `LocationManager` (no Play services
  code in the app), asked for only when the model asks and the app is open. Android's permission question comes
  the first time: approximate, or precise when exact coordinates are chosen. On most phones Android's own
  network location is a Google service; that is the phone's doing and can be turned off in Android's settings
  ("Location accuracy"), after which satellites are used.
- **A model on this phone.** The model's name at the top opens the model sheet. Its two tabs, *This phone* and
  *Desktop*, choose which of the two answers new messages, and show that side's panel. Neither model is
  stopped by choosing the other. *This phone*:
  the files that are installed, the one in use marked, with Load or Unload, the size of its context,
  and one line such as "Loaded · 5.7 tok/s · 8k ctx · 5.40 GB" with the full figures behind "Show details"
  (Delete is behind ⋮); under
  them the models your server offers (the main README says where their files go) with Download, and
  "Import a .gguf file" for one you already have. A download goes on while the app is off the screen, continues
  where it stopped after a break, and is checked against its SHA-256 before the file is used; a file that does
  not match is deleted. The file is kept in the app's own storage. *Desktop*: its state in a line, the
  graphics memory, and its models and modes. With no model on the phone yet, the phone's tab still opens, and
  the desktop server goes on answering until there is one.
  - Both models can be loaded at once, and the choice can change in the middle of a chat: each message goes to
    the one chosen when it is sent, and the conversation stays whole. A reply written on the phone is marked
    "on this phone" under it.
  - The phone's model is loaded by the first message it is to answer (or "Load") and stays loaded until
    "Unload". On a phone with less than about 11 GB of memory it also makes way when the app has gone to the
    background and nothing is being written; the next message loads it again. How much it can read at once
    ("Context") follows the phone's memory: 2,048 tokens below about 7 GB, 4,096 below about 11 GB, otherwise
    what the server's list says (8,192 unless set); it can be set by hand. When a conversation outgrows it,
    the oldest messages are left out.
  - With the phone's model chosen, a new chat is kept on the phone and no server is needed: the app works in
    flight mode. Such chats are in the list of chats, marked "on phone". Sending a message from one of them to
    the desktop model moves the chat to the server. In a chat of the server's, what the phone's model wrote is
    given to the server when the reply is done; if the server cannot be reached then, the conversation goes on
    as a chat on the phone and nothing is lost.
  - The model is given the conversation and your instructions (the chat's, or the general ones from Settings as
    last seen). Nothing else is put in front of it, and nothing is added to your messages. "Thinking" in the
    message box is On or Off for it.
  - Its tools ("Tools" in the message box while it is chosen) are the phone's own choices, for every chat:
    the *clock* (the day, the date, the time and the time zone, when the model asks for them. Until 0.16 the
    time stood in a line in front of each of your messages instead; a model of one billion parameters took
    that line for part of the request: with it LFM2.5 1.2B called the right tool for 57 of 152 requests, with
    the clock as a tool for 116);
    the *location* (coordinates and time zone, rounded to about a kilometre unless exact
    coordinates are chosen; nothing is looked up); *web search*, made by your server; and *Ask the desktop
    model*, with which the phone's model puts a question to the model on your server and works with the answer.
    The last two are only offered to the model while the server can be reached, and the question to the desktop
    model shows its whole text before it is sent, like every "Ask first" tool. The model is told to put code,
    research, longer analysis, harder mathematics and facts it is not sure of to the desktop model. If the
    server does not answer (15 seconds to reach it, 90 seconds without a sign of life), the model is told so
    and the reply goes on.
  - A phone reads slowly, so the phone's model gets little to read. Of a web search it is given the first four
    results, each with its title, its site and at most 250 characters of excerpt, 1,400 characters in all, and
    it can search twice in one reply; a third search is not made, and it is told to answer with what it has or
    to ask the desktop model. The list of tools itself is read before every conversation: each tool is
    described in one short sentence, and a tool that is turned off is not in the list at all, so turning off
    what you do not use makes the first reply start sooner. With everything on, the list is about 1,400 tokens
    for LFM2.5. Its order and its words are chosen by what a small model does with them: one seldom calls what
    stands at the end of a long list, so the tools it finds by a single word of the request (timer, alarm,
    directions, weather) are last. "Tools for the phone's model" under Build says how that is counted.
  - Three tools that read something: the *weather* (now, today and tomorrow, in Fahrenheit and miles per
    hour, for a place the model names or, without one, for where the phone last was; this is the one that goes
    to open-meteo.com, see "Permissions" above, and only Android's approximate location is used for it, never
    the satellite receiver); the *calendar* (the next events on this phone, today and tomorrow unless the model
    asks for up to two weeks, at most 15, each as one line with its time, title and place; read on the phone
    and given to the model); and *battery and network* (charge, charging or not, Wi-Fi, mobile network or
    offline). All three start as "Ask first".
  - It can also do things on the phone, none of which needs a connection or the server. All of them start as
    "Ask first", and the question shows exactly what would be done: "Set timer: 10 minutes (Pasta)", "Alarm:
    6:30 AM", "New event: Dentist · Fri 25 Dec 2026, 3:00 PM–4:00 PM", "Open Clock", "Skip to the next track",
    "Call Andrew (+1-555-0100)", "Text Andrew (+1-555-0100): On my way".
    - A *timer* and an *alarm* (in the clock app), *directions* (in the maps app), and a *new calendar event*:
      the calendar app opens with the event filled in, and you save it there. The model gives the day in your
      words ("friday 15:00", "tomorrow at noon", "9 march") and the phone works out the date against its own
      clock, since the model does not know what day it is. A date that is past is refused, and the model is
      told today's.
    - *Open an app* by its name. Where a name fits several apps, you choose from a list after allowing.
    - A *phone call* and a *text message*, to a number or to a name in your contacts. The name is looked up
      by the phone, not by the model, so no lookup has to come first (looking a name up in the *contacts* is
      still a tool of its own: at most five matches with their numbers, given to the model and kept in the
      chat). Once Android lets the app read the contacts, the question names the person and the number. Where
      several numbers fit, two people called Sam or a mobile and a work number, it says how many, and you
      choose from a list after allowing; for a text message a person's mobile numbers are the ones offered.
      Before Android has given the permission, it asks for it after you allow the call, and you are then shown
      the number before anything is done with it. A call and a message are asked about every time; there is no
      "Don't ask again" for them. Without the permission to place calls, the dialer opens with the number and
      you press call. A message is written into the messaging app for you to send, unless "Send without the
      messaging app" is turned on under *Text messages* in the tools sheet and Android has given the
      permission; Android 15 and later may refuse that to an app that did not come from a store until "Allow
      restricted settings" is chosen for it.
    - *Media playback*: pause, resume, next and previous for whatever is playing, sent the way the buttons of
      a headset send them, and what is playing. Without notification access the app can tell whether something
      plays; with it, the title, the artist and the app. A small model often calls the tool and then picks the
      wrong one of its five words; where your own message names one thing plainly ("Next track"), that is what
      is done, and the question shows it. The *volume* of media (0 to 100, up, down, mute; what Android set is
      read back and told to the model), and the *flashlight*, which goes out when the app is closed.
    - *Unread messages*, off until you turn it on, and offered to the model only while the app has Android's
      notification access (the row has the way there; Android 15 and later may want "Allow restricted
      settings" for an app that did not come from a store, which it offers after one refused try). The model
      is given the messages that wait in your notifications, the newest ten at most, from whichever apps put
      them there: text messages, RCS chats and messengers alike. It is not your message history: the app does
      not ask for the permission to read text messages, which on Android 17 would show little of an RCS chat
      anyway. With it comes *answering* one of them, handed to the app that showed the message the way a car
      or a watch hands it over, and asked about every time, like a text message. After a reply has read
      messages, every further call in that reply is asked about first, whatever its tool is set to: what
      other people wrote is in front of the model then, and it may read like an instruction.

    What opens another app (timer, alarm, event, directions, app, call, message) is done while the app is on
    the screen: a tool set to "Allow" waits until you open the app. The player, the volume, the light and the
    messages need no screen.
  - Files attached to a message for the phone's model become part of the message's text. Skills, running code,
    tool servers, notes on long conversations and the context sheet belong to the server's model. Files that
    were attached to earlier messages of a server's chat are not shown to the phone's model.
  - Signed out, or never signed in again after the server was moved? With a model on the phone the app still
    opens; "Sign in" is in the model sheet.
- **A sleeping model.** If the model server unloads the model when idle, the line at the top says
  "asleep". Send as usual: the reply shows "Waking the model…" until it is loaded again. Looking at
  chats, the model sheet or the context sheet does not wake it.
- **Assistant.** The app can be the phone's digital assistant (Android Settings → Apps → Default
  apps → Digital assistant app; the app's own Settings say whether it is, and open that page). The
  assistant gesture then brings up a message box that floats above the bottom edge, over whatever
  is on the screen; it does not look at the screen underneath. The edges of the screen light up for
  a moment when it comes up, and the outline of the box turns in colour while the model is working.
  The conversation is a card above the box: pull its top down to put the panel away, up to open the
  chat in the app (so does the icon at the left of the box). Every time the panel comes up it starts
  a new chat, which is also in the app afterwards.
  - *Tools.* Chats started from the panel begin with the tools chosen for new chats; a request
    to run code or use a tool is shown in the panel like in the app.
  - *Web search.* If the server allows it, the model has to ask before each search, unless your
    message itself asks for one in plain words ("search the web for …", "look up …", "google …");
    the small button above the box says which applies before you send, and a tap on it changes it.
    That permission holds for the one reply.
  - *Selected text.* Select text in another app and choose "Ask Disconnect" from the menu that
    appears (often behind its ⋮). The panel comes up over that app with the text held above the
    box; type a question, or send the text alone. The chat is named after the question. Apps that
    draw their own selection menu may not offer it.
  - *Thinking level.* The "Thinking" button above the box sets how hard the model thinks for chats
    started from the panel. It is kept apart from the level used in the app, so quick questions
    can use a lower one and be answered sooner.
  - *Clipboard.* When there is text on the clipboard, "Paste clipboard" appears above the box. The
    panel only asks Android whether there is text; the text is read when you tap.
  - *Bubble (off by default).* Settings → Assistant panel → "Keep chats as a bubble". With it on, a tap
    beside the panel keeps a chat that has something in it as a small bubble at the edge of the
    screen: its ring turns while the reply is being written and a dot appears when there is
    something to read. A tap brings the panel back with the same chat; drag the bubble to move it,
    or to the cross at the bottom to remove it. It needs Android's "Display over other apps" for
    this app, which the setting takes you to; without that it stays off and a tap beside the panel
    closes it, as the Back key and the cross always do.
- **Formulas.** Maths the model writes as LaTeX (`$…$`, `$$…$$`, `\(…\)`, `\[…\]`) is drawn:
  fractions, roots, sums and integrals with limits, matrices, cases, aligned equations. Inside code
  spans and code blocks nothing is drawn; the formula stays as typed. Long-press a formula that
  stands on its own line to copy its LaTeX. What cannot be read is shown as text. Amounts of money
  such as `$5 and $10` are left alone.
- **Notification.** If the app leaves the screen while a reply is being written, a small foreground
  service keeps following it and shows a notification when it is done. It talks only to your server.
  Can be turned off in Settings.

## Testing in an emulator

The emulator reaches a gateway on the build machine the same way (`adb reverse`). To try the HTTPS
and client-certificate path against a throwaway proxy whose certificate no phone trusts, make a
test build that also trusts that one certificate authority:

    QWEN_CHAT_TEST_CA=/path/to/test-ca.crt ./build.sh     # -> build/disconnect-<version>-test.apk

That build is debuggable and is not meant for the phone.

## Sources

    src/com/seldomsolemn/disconnect/
      App.java            shared objects (storage, network client)
      Api.java            HTTP calls, sign-in cookie, client certificate, the event stream of a reply
      Prefs.java          what the app remembers; encryption with the Android keystore
      SetupActivity.java  server address, password, certificate
      MainActivity.java   conversation, composer, chat drawer, model status
      MessageView.java    one message: bubble, thoughts, notes, actions
      MarkdownView.java   Markdown as native views, redrawn block by block while a reply streams
      Highlighter.java    small code colourer
      Sheets.java         model, tools, settings, appearance and saved-prompt sheets
      ContextSheet.java   what fills the context window, part by part
      AssistActivity.java the panel shown over other apps when this is the phone's assistant
      BubbleService.java  the panel put away as a bubble at the edge of the screen (optional)
      Glow.java           the light of the panel: screen edges, and the ring around box and bubble
      Web.java            when a message itself counts as permission to search
      Tex.java            formulas: finds LaTeX outside code and draws it on a Canvas (no web view, no library)
      Commands.java       the "/" commands and what is offered while typing one
      Attach.java         reading a picked or shared text file
      ReplyService.java   follows a reply while the app is off the screen, then notifies
      LocalLlama.java     the on-device model: the Java side of native/llama_jni.cpp
      Phone.java          replies from the on-device model, in the shapes the server uses; its tools; where its chats go
      PhoneModels.java    model files: the server's list, download in parts, SHA-256 check, import
      PhoneSheet.java     the phone's part of the model sheet, and the tools of the phone's model
      PhoneActions.java   what the phone's model does on the phone: timer, alarm, event, directions, apps, contacts, call,
                          text message, the player, volume, flashlight, unread messages, calendar, battery and network,
                          and the weather; and how each tool is described to the model
      Notices.java        Android's notification access, held for the moment of a call: the messages that wait, an
                          answer to one, what is playing
      When.java  Names.java  Meant.java
                          reading what the model wrote: a day and a time, a name among contacts or apps, a word for
                          the player or the volume
      PhoneService.java   keeps a download or a reply on the phone going while the app is off the screen
      LocalStore.java     chats kept on the phone
      Voice.java          talking with the model: the microphone, what was said as text, the answer read aloud
      LocalVoice.java     hearing and speaking on the phone: the Java side of native/voice_jni.cpp
      SpeechGate.java     tells a voice from the room: where the talking begins and when it is over
      Speakable.java      an answer as words to say: sentence by sentence, without markup and code, numbers written out
      VoiceFiles.java     the voice's three files: which ones, download, check
      VoiceSheet.java     the voice sheet: files, hands-free, which voice, the last timings
      VoiceActivity.java  voice mode, the call with the desktop model: its screen
      VoiceCall.java      one call: the connection, what is sent, what the server's events mean
      Turns.java          whose turn it is, when a reply pauses, goes on or is dropped, and what has been said
      CallAudio.java      the sound of a call: microphone and loudspeaker at the same time, echo, headsets
      CallRing.java  Spectrum.java
                          the ring that shows the sound, and the bands of a voice it is drawn from
      WebSocket.java      a small WebSocket client (RFC 6455): Android has none of its own
      SlashMenu.java      the list of commands inside the message box
      Theme.java          the themes, light and dark, pure black
      Ui.java             buttons, chips, icons and text, all in one look
      Rows.java           the rows, switches and choices sheets are made of
      Menu.java  Ask.java the small menu beside what was tapped; the question before something is done
      Motion.java         how things come, go and move, and nothing at all when Android's animations are off
      Msg.java  Version.java
    native/               engine.cpp, cores.h, llama_jni.cpp, CMakeLists.txt: llama.cpp for the phone (see Build)
                          voice.cpp, voice_jni.cpp: whisper.cpp and the Phonon voice
    tests/                small programs that try the parts without Android in them on this computer
                          (MemoryTest tries Memory.java, the phone's side of the server's memory: Memory.java alone
                          decides what the model on the phone is given, MemoryStore.java keeps the copy that
                          GET /api/memory/sync brings, MemorySheet.java is Settings, Memory):
                          javac -d /tmp/t src/com/seldomsolemn/disconnect/Speakable.java tests/SpeakableTest.java && java -cp /tmp/t com.seldomsolemn.disconnect.SpeakableTest
                          (likewise SpeechGate, Turns, ChatDates, WeatherPlace, When, Names, Meant)
                          tool-requests.txt, tools-json.sh: see "Tools for the phone's model" under Build
    res/                  colours (light and dark), icons, network and backup rules
