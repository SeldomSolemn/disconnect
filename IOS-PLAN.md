# Plan: Disconnect for iOS

**Status: a plan. Nothing in it is built.** Researched on 22 December 2026 against iOS 27.3.1, the current
release. The first test phone is an iPhone 13 Pro Max (A15, 6 GB of memory), which runs it.

Already decided: a thin SwiftUI app that runs llama.cpp on the phone's GPU (Metal) and uses the existing gateway
and the existing list of phone models. "Thin" means what it means on Android: compaction, code runs, skills and
tool servers stay on the server.

A fact that could not be confirmed from a primary source is marked *(unconfirmed)*.
[Section 7](#7-to-confirm-on-the-phone) lists what gets measured or checked on the phone. Where the plan says
that iOS has no API for something, none was found in Apple's documentation; Apple rarely says so itself.

## The short version

- **The gateway needs no change.** Nothing in it is specific to Android. An iOS client signs in, follows replies
  and answers tool questions with the calls the Android app uses.
- **Chat with the desktop model carries over almost completely.** It is also the smallest useful version: no
  model on the phone, no extension, and it can be signed with a free Apple ID.
- **Six of the eight current phone models fit.** The two 4B files (2.5 GiB) fit with little room to spare. The
  4.5 and 4.8 GiB files do not. Others have measured about 9 tokens a second for Qwen3.5 4B on this model of
  phone, and about 18 for the 2B.
- **Most assistant actions carry over, each with a tap.** Alarms and timers work through AlarmKit. A text or a
  call always needs your tap on iOS's own sheet.
- **Not possible on iOS:** being the default assistant, floating over other apps, reading your messages,
  setting the volume, and controlling playback outside Apple's Music app.
- **Background work is the big difference.** Desktop replies are unaffected, because the server writes them. A
  reply from the on-device model has to pause when the app leaves the screen. There is no dependable "reply is
  done" notification without Apple's push service.
- **A Mac is needed in practice.** Recommended: a used Apple silicon Mac mini, driven over SSH from the Linux
  machine, with a free Apple ID to start.
- **The native engine is shared with Android.** The interface and the platform code, about 18,500 lines of Java
  on Android, are written again in Swift.

## 1. What carries over

"Same" means the feature works the same way with iOS's own API. "Different" means it needs another approach.
"No" means iOS does not allow it.

### 1.1 Chat with the desktop model

| Android feature | iOS | Notes |
|---|---|---|
| Sign-in, sessions, client certificate | Same | [Section 3](#3-connecting-to-the-desktop-model) |
| Chat list: search, pin, rename, delete | Same | |
| Streamed replies, thinking, tool lines, sources, stop, redo | Same | |
| Queue and steer, thinking level | Same | |
| Model sheet: start, switch, stop, modes, graphics memory, asleep | Same | |
| Tools sheet and "ask first" questions | Same | Web search, code, skills, tool servers |
| Context sheet, compaction, saved prompts, `/` commands | Same | |
| Location for the desktop model | Same | "Nearest town" maps to iOS's approximate location |
| Text file attachments | Same | The system file picker |
| "Share" from another app into a new chat | Different | Needs a share extension, a second small target |
| Markdown as native views | Different | A new SwiftUI renderer; a CommonMark parser replaces commonmark-java |
| Formulas | Different | `Tex.java` draws them by hand (1,360 lines). Port late; show LaTeX as text at first |
| Themes | Different | Six of the seven. "Wallpaper" takes Android's wallpaper colours, which iOS does not offer |
| Keyboard asked not to learn | Different | iOS has no such flag. The app can refuse third-party keyboards instead |
| Nothing in backups, secrets under a device key | Same | Keychain "this device only"; files excluded from backup |
| "Reply is done" notification | Limited | [Section 1.5](#15-background-work) |

### 1.2 The model on the phone

| Android feature | iOS | Notes |
|---|---|---|
| Model download, resumed after a break, checked by SHA-256 | Same | The system downloads while the app is suspended. A force-quit cancels it |
| Import a `.gguf` | Same | File picker; copied into the app's storage |
| Chats kept on the phone, handed to the server when the desktop is asked | Same | |
| Both models loaded, chosen per message | Same | |
| Kept states and the warmed-up prefix | Same | Part of the shared engine |
| Reply goes on with the app off the screen | No | [Section 1.5](#15-background-work) |
| Unload when memory is short | Different | iOS's memory warning. iOS may also end a suspended app that holds gigabytes; reload on return |
| "Show details" | Different | Shows Metal, threads, heat state and Low Power Mode instead of cores and libraries |
| Voice mode | Same | [Section 2.4](#24-voice) |

### 1.3 Phone assistant actions

| Tool | Android today | iOS | How on iOS |
|---|---|---|---|
| `set_timer` | Clock app | Different | AlarmKit countdown. The timer belongs to Disconnect, not to Clock. Needs a widget extension |
| `set_alarm` | Clock app | Different | AlarmKit: once or weekly, with a label. Sounds through silent mode and Focus. It belongs to Disconnect too |
| `open_directions` | Maps app | Same | Apple Maps link with travel mode; Google Maps link as a choice |
| `lookup_contact` | Reads contacts | Same | Since iOS 18 you can share only some contacts; then only those are found |
| `start_call` | Places the call, or opens the dialer | Different | A `tel:` link. iOS always asks before it dials |
| `send_sms` | Messaging app, or direct send | Different | The message sheet, filled in; you tap Send. Direct send is not allowed |
| `read_calendar` | Reads events | Same | EventKit. Reading needs "full access" |
| `get_weather` | open-meteo.com | Same | |
| `get_device_status` | Battery, network | Same | |
| `get_location` | Location service | Same | Approximate unless exact coordinates are chosen |
| `web_search`, `ask_desktop` | Through the gateway | Same | |

Being added to the Android app as this is written (0.16.0):

| Tool | Android | iOS | How on iOS |
|---|---|---|---|
| `media_control` | Whatever is playing; names it with notification access | Limited | Only Apple's Music app can be controlled and asked what it plays. No API reaches other apps' playback |
| `set_volume` | Sets the media volume | No | The volume is the user's to set. The app can show the system's volume slider |
| `set_flashlight` | On and off | Same | The torch API. It may go out when the app leaves the screen *(unconfirmed)* |
| `open_app` | Finds an installed app by name | Limited | No list of installed apps. Only apps whose link is built into Disconnect can be opened |
| `read_messages`, `reply_message` | Notification access | No | No app can read another app's notifications or messages |
| `create_event` | The calendar app's form, filled in | Same | The system's event form, filled in. Needs no permission |
| A call or a text to a name | Contacts lookup first | Same | |

- All of it happens while the app is on the screen, as on Android.
- Calls and texts are still "asked about every time". On iOS the system's own sheet is that question, so the
  app's question may be dropped for these two.
- A possible later route for texts without a tap: a Shortcut you make yourself (Send Message with "Show When
  Run" off), started by the app through a `shortcuts://` link. Whether it still sends silently when an app
  starts it is *(unconfirmed)* on iOS 27, and it switches to the Shortcuts app and back.

### 1.4 Being the phone's assistant

| Android feature | iOS |
|---|---|
| Default digital assistant | No. Siri cannot be replaced. Since iOS 26.2 the side button can open another voice assistant, but only with an Apple Account set to Japan, in Japan |
| Panel over the current app, bubble at the edge | No. No API draws over other apps |
| "Ask Disconnect" in the text selection menu | Different. Share sheet, then a share extension: two taps |
| "Paste clipboard" button | Same. The system paste button reads on a tap, without a prompt |

What iOS offers instead. Each of these opens the app; none floats over another app.

- **A Siri phrase and Spotlight**, through App Shortcuts ("Ask Disconnect ..."). No entitlement needed.
- **A Control Center or Lock Screen control** (iOS 18 and later): one tap opens a new chat, listening if you
  like. It lives in the widget extension.
- **Back Tap** (Settings, Accessibility, Touch) running that shortcut: a double tap on the back of the phone.
  The 13 Pro Max has no Action button.
- Siri's AI preview in iOS 27.3 lets Siri use an app's actions, but only on Apple Intelligence phones. The A15
  is not one.

### 1.5 Background work

| What | Android | iOS |
|---|---|---|
| Desktop reply goes on | The server writes it | Same. The app picks it up at the event it stopped at |
| Following a reply off screen, then notifying | Foreground service | About 30 seconds, then the app is suspended |
| On-device reply off screen | Foreground service, wake lock | Not on the GPU. iOS refuses GPU work from an app in the background |
| Model download off screen | Foreground service | Same. The system does it |
| Voice off screen | Stops | Stops |

**The on-device reply.** iOS 26 added a long-running task that the user starts, with an entitlement for GPU use,
but an Apple engineer said in November 2025 that this is not available on iPhone.

- First version: pause between tokens when the app leaves the screen, save what is written, and go on when the
  app is back.
- Later: go on with the processor in the background under that long-running task, which shows its progress on
  the Lock Screen. On an A15 the processor writes about two thirds as fast as the GPU (13.8 against 20.7 tokens
  a second for a 1.7B model on an iPhone 13 Pro).

**The "reply is done" notification.** In order of effort:

1. First version: none once the app is suspended. Nothing is lost, since the reply is on the server.
2. Worth an experiment: a background download used as a long poll. The gateway gets one small call that answers
   when the reply ends; iOS starts the app again when that download finishes, and the app shows a local
   notification. Apple's engineers say background downloads are not meant for this. iOS throttles them and a
   force-quit ends them.
3. Apple's push service is the dependable way. It needs the paid membership, and the gateway would call Apple's
   servers for every notification, which the project does not do today. Opt-in only, if ever.

## 2. On-device inference

### 2.1 How it would run

- **The engine is the Android one.** `android/native/engine.cpp`, `voice.cpp` and `cores.h` (about 2,300 lines)
  are plain C++ behind `engine.h` and `voice.h`, with the Android and Linux parts already fenced off.
- **llama.cpp's ready-made iOS framework is not enough.** It is built without `common`, which the engine uses
  for chat templates, tool calls and sampling. The app builds its own static library from the same llama.cpp
  commit and patch as Android, with Metal on, and packs it with the engine into one framework.
- **Shaders need no build step.** llama.cpp carries the Metal shader source inside the library and compiles it
  when the app starts.
- **A small bridge replaces JNI.** One Objective-C++ file gives Swift the calls of `engine.h` and `voice.h`
  (text in, JSON out, a callback per piece), as `llama_jni.cpp` and `voice_jni.cpp` do for Java (231 lines).

Changes to the shared engine:

| Where | Now | For iOS |
|---|---|---|
| GPU layers | `n_gpu_layers = 0`, fixed | A parameter: all layers on Metal, 0 on Android |
| Backends | One CPU library picked from a folder at start | Linked in: one CPU backend and Metal |
| Threads | Reads core speeds from `/sys`, pins threads | No pinning on Apple. Use the count of performance cores (2 on an A15) |
| Attention memory | 8-bit, falls back to 16-bit | Metal accepts 8-bit in the source *(unconfirmed on the phone)* |
| Leaving the screen | Not needed | `pause()` and `resume()` between tokens |
| KleidiAI | Built in | Left out at first: the GPU does the work |

`host_test` already builds for a desk machine. Built on a Mac it runs the engine with Metal before any phone is
involved.

### 2.2 Memory on the iPhone 13 Pro Max

| Measure | Value | Where it comes from |
|---|---|---|
| Memory one app may use | 3,072 MiB | Measured on an iPhone 13 Pro, iOS 26.3 |
| With the "increased memory limit" entitlement | About 4,096 MiB | Measured on the same phone; Pro Max *(unconfirmed)* |
| Metal's working set | About 4 GiB | Two thirds of memory on two other devices; *(unconfirmed)* here |

The starting estimate of 3.5 to 4 GB for one app holds only with the entitlement.

How llama.cpp's memory is counted:

- **On Metal the weights are not copied.** llama.cpp hands the mapped file to Metal as it is. On an iPhone 13
  Pro a 1.7B model put 1,827 MB into Metal while the app's counted memory rose to only 426 MB.
- **Those pages are pinned, though:** held in memory, where iOS cannot move them out. The ceiling is then the
  phone's memory as a whole. One report has an app on a 13 Pro Max ended at about 4.8 GB pinned, with a 2.5 GB
  model and Whisper models loaded together.
- **On the processor the weights count in full** where llama.cpp rearranges them, as it does for a Q4_K file
  on Android *(unconfirmed for the A15)*.
- **Context and working buffers count either way**, and they are small: 50 MB for 4,096 tokens and about 160 MB
  of working memory for a 1.2B model.

### 2.3 Which of the current models fit

Speeds are tokens a second, writing / reading, from single runs that owners of an iPhone 13 Pro Max sent to a
public leaderboard. Their settings are not known.

| Model | File | Fits | Speed others saw, or why not |
|---|---|---|---|
| LFM2.5 1.2B Instruct Abliterated, Q4_K_M | 0.68 GiB | Yes | 31 / 438, for another LFM2.5 1.2B file |
| LFM2.5 1.2B Instruct Abliterated, Q6_K | 0.90 GiB | Yes | No data |
| LFM3 1.7B Abliterated, Q4_K_M | 1.02 GiB | Yes | 17.5 / 371, for a Q6_K file of the same model |
| Qwen3.5 2B Abliterated, Q4_K_M | 1.18 GiB | Yes | 19 / 272, this file |
| Qwen3.5 4B Abliterated, Q4_K_M | 2.52 GiB | Yes, tight | As the next row |
| Qwen3.5 4B, Q4_K_M | 2.55 GiB | Yes, tight | 9 / 129, this file |
| Ling 3.0 Tiny Uncensored, Q4_K_M | 4.49 GiB | No | Larger than Metal's working set and than the app's limit |
| LFM2.5 8B-A1B Abliterated, Q4_K_M | 4.80 GiB | No | The same |

Rules proposed for the app, to be tuned with measurements:

- Ask for the memory entitlement.
- Offer a model only when its file is at most about 70% of Metal's working set as the phone reports it (about
  2.8 GiB here). A larger one is listed with the reason.
- Start with a context of 4,096 tokens. Android's rule (2,048 below 7 GB) exists because the processor path
  holds a copy of the weights; Metal does not.
- A 4B model together with the voice's models is the case to measure. If it is too tight, the voice's models are
  unloaded between uses, or Apple's own speech is used with that model.
- Watch the heat state and Low Power Mode, and show both in the details. A study saw a newer iPhone lose nearly
  half its speed within two runs; there are no A15 figures.

### 2.4 Voice

- **Carries over:** `voice.cpp` (whisper.cpp to hear, the Phonon voice to speak), the three files from
  `/api/voice-files`, the same voices.
- **Written again in Swift:** microphone and playback (AVAudioEngine), `SpeechGate.java` (where talking starts
  and ends) and `Speakable.java` (an answer as words to say).
- **Cost:** whisper.cpp's `base` model takes about 390 MB in memory in its full form; the quantized file the
  app uses should take less *(unconfirmed)*. On an iPhone 13, an 11 second clip took 0.4 seconds with Metal and
  1.5 on the processor.
- **The alternative** is Apple's own on-device speech (SpeechAnalyzer to hear, AVSpeechSynthesizer to speak).
  It needs no files and none of the app's memory, but the voice differs from Android's, and whether
  SpeechAnalyzer runs on an A15 is *(unconfirmed)*.
- **Recommendation:** the shared engine first, Apple's speech as the fallback when memory is short.

## 3. Connecting to the desktop model

The same access controls, each with its iOS counterpart:

| Android (`Api.java`, `Prefs.java`) | iOS |
|---|---|
| Server address typed on first start; nothing built in | Same |
| `POST /api/login`, then the `__Host-qc_session` cookie on every call | Same. The cookie value is kept in the Keychain, not in the system's cookie store |
| `X-QC: 1` on every call that changes something | Same |
| `User-Agent: qwen-chat-android/<version>` | `qwen-chat-ios/<version>`, so the session list tells the phones apart |
| Client certificate (`.p12`) under an Android keystore key | `.p12` imported into the Keychain, "this device only" |
| Certificate and cookie go to the gateway only, never to a model host | Same rule, checked by host |
| HTTPS only; plain http for `127.0.0.1` alone | Same. App Transport Security enforces it; the exception is for debug builds |
| A 401 signs the app out | Same |
| Event stream, reconnect at `?after=N` with a growing pause | Same, with `URLSession`'s byte stream |

Things to know:

- **The `.p12` format.** Reports conflict on whether current iOS reads a file made by OpenSSL 3 with its
  defaults. Test the existing certificate first. The fallback is the one the Android README names:
  `openssl pkcs12 -export -legacy`.
- **Local network prompt.** iOS asks once when the app connects to an address on the same Wi-Fi. A public DNS
  name that leads to the proxy from outside does not trigger it.
- **Trying it at the desk.** There is no `adb reverse`. The simulator shares the Mac's network, so an SSH
  tunnel from the Mac to the gateway does the same job. On the phone, use the real proxy.
- **Model files.** The manifest's `download_url` values are plain https addresses, so the phone downloads from
  there in the background and checks the SHA-256, as Android does.

## 4. Shared and written separately

**Shared as it is**

- The gateway and its whole API (`qwenchat/`), with its tests.
- The phone-model list (`manifest.json`, `GET /api/phone-models`) and the voice files (`GET /api/voice-files`).
- The model files, and the chat templates stored inside them.
- The engine: `engine.cpp`, `voice.cpp`, `cores.h`, the llama.cpp commit, the patch, `host_test`.
- The tools the server runs (web search, code, skills, tool servers): they never were in the app.
- The place list (`cities.tsv`).

**Shared after a small move** (proposed)

- **Tool definitions of the phone's model.** They are Java code today (`PhoneActions.offered()`). Move them
  into one JSON file that both apps read: name, one-line description, parameters, starting mode. The wording
  was tuned for small models and should be tuned in one place.
- **Fixed text the model reads:** the note on a spoken message, the search limit message, the clock line, and
  the numbers that trim a web search.
- **Test cases** for `Speakable`, `SpeechGate`, `ChatDates` and `WeatherPlace`, as data files that the Java
  and the Swift tests both run.
- **The engine's folder.** Reference `android/native/` from the iOS build at first; move it to a top-level
  `native/` once iOS works.

**Written for iOS**

| Part | Android counterpart | Size there (0.15.1) |
|---|---|---|
| Interface in SwiftUI | `MainActivity`, `Sheets`, `MessageView`, `MarkdownView`, `Tex`, `Ui`, `Theme` and others | 9,900 lines |
| Gateway client, Keychain | `Api`, `Prefs` | 600 |
| Reply loop of the phone's model, local chats | `Phone`, `LocalStore` | 2,000 |
| Phone actions | `PhoneActions` | 1,060 |
| Model and voice file downloads | `PhoneModels`, `VoiceFiles` | 700 |
| Voice | `Voice`, `Speakable`, `SpeechGate` | 1,570 |
| Engine bridge | `llama_jni.cpp`, `voice_jni.cpp` | 230 |
| Siri phrase, control, share extension | Nothing on Android | Small |
| Not ported | `AssistActivity`, `BubbleService`, `Glow` | 1,580 |

Proposed layout:

    ios/
      Disconnect.xcodeproj     small, checked in
      Local.xcconfig.example   team and bundle ID: copied to Local.xcconfig, which git ignores
      App/                     SwiftUI sources
      Engine/                  the bridge to engine.h and voice.h
      Widgets/                 timer on the Lock Screen, Control Center control
      Share/                   share extension
      build-native.sh          llama.cpp and the engine as one framework
      build.sh                 xcodebuild; unsigned unless Local.xcconfig is there

`.gitignore` gains `Local.xcconfig`, `*.mobileprovision`, `*.ipa`, `xcuserdata/` and `DerivedData/`.

Minimum iOS 26: AlarmKit, SpeechAnalyzer and the long-running background task all start there.

## 5. Building, signing, installing

**Does it need a Mac?** In practice, yes. Xcode runs only on macOS, Xcode 27 only on Apple silicon, and
llama.cpp's iOS build needs Xcode's tools. The routes:

| Route | Cost | Verdict |
|---|---|---|
| Own Apple silicon Mac, free Apple ID | A used M1 Mac mini is about $350 to $465 | **Recommended start.** Everything works: signing in one step, the simulator, memory and Metal tools |
| Own Mac, paid membership | Plus $99 a year | When the 7-day reinstall or the missing push gets in the way |
| No Mac: macOS CI builds, paid membership, sign and install from Linux | $99 a year | Each piece exists; the chain is untested. No memory or Metal tools, and every try is a CI run |
| A rented Mac | Scaleway €0.22 an hour (24 hours at least); MacinCloud $1 an hour (25 hours prepaid) | For an occasional build. The phone is not attached to it |
| xtool on Linux | Free | No. Apple's licence allows its SDK on Apple computers only, it cannot build Siri phrases or controls, and its sign-in breaks from time to time |
| macOS in a virtual machine on the AMD machine | Free | No. The licence forbids it, and Xcode 27 runs on Apple silicon only |

The Mac can sit in a corner: `ssh mac ios/build.sh` from the Linux machine keeps the work where it is today.

**A free Apple ID** (Apple calls it a Personal Team):

- An install lasts 7 days. After that it is installed again from Xcode; the app's data stays.
- Three apps per phone and ten app identifiers per 7 days. The app, the widget extension and the share extension
  use three.
- Available: background modes, app groups, and the increased memory limit (reported by people who use it, not
  in Apple's table).
- Not available: push notifications.
- AlarmKit needs no capability, only a line in `Info.plist`. Its use with a free Apple ID is *(unconfirmed)*.
- The phone needs Developer Mode switched on.

**The paid membership** ($99 a year) adds one-year signing, TestFlight and push notifications. It also lets a
certificate and profile be made in a browser, which is what the no-Mac route depends on.

**A signed build names its signer.** The certificate of a free Apple ID names that account, and the profile
inside the app lists the team and the phone. With a paid individual membership, Apple shows the legal name on
anything published, and a project name cannot take its place. So, as with the Android key:

- The team ID, bundle ID and profiles stay in `Local.xcconfig`, outside the repository.
- Signing never happens in the public repository's CI. Its logs would print the certificate's name.
- A signed build is never published. Each person builds and signs their own.

**CI.** GitHub's standard macOS runners are free for public repositories and have Xcode 27. On every push:
build the engine and the app unsigned, and run the Swift tests in the simulator. No secrets are involved.

**Releasing to others** is out of scope here. The App Store and TestFlight need the paid membership, and from
April 2027 a build with the iOS 27 SDK. Installing from outside the App Store exists in the EU, Japan and
Brazil, not in the United States.

## 6. Order of work

| Step | What | Done when |
|---|---|---|
| 0 | Checks, no code | The Mac question is settled and an empty app runs on the phone |
| 1 | Chat with the desktop model | The desktop model is used from the iPhone every day |
| 2 | The engine on the phone | The measurements of section 7 are written into this file |
| 3 | Chat with the on-device model | A chat works in flight mode and survives leaving the app |
| 4 | Tools and phone actions | Each action in section 1.3 works with its question |
| 5 | Voice | A spoken question is answered aloud with both models |
| 6 | Getting to it quickly | Siri phrase, control and share extension work |
| 7 | The rest | Parity with the Android app where iOS allows it |

**Step 0: checks before any code**

- Install an existing open-source llama.cpp app from the App Store on the 13 Pro Max and load the same GGUF
  files. This shows speed and whether the 4B model loads, at no cost, before a Mac is bought.
- Settle the Mac question. Install Xcode 27, turn on Developer Mode, put an empty SwiftUI app on the phone.

**Step 1: chat with the desktop model** (the smallest useful version)

- First start: server address, password, optional `.p12`.
- Chat list, a chat, send, the streamed reply (thinking folded, Markdown with code blocks and tables), stop.
- Answering a tool or search question, so that a reply never hangs in a chat that has tools on.
- The model's state, with start, switch and stop.
- Coming back to a reply that went on while the app was away.

**Step 2: the engine on the phone** (can run beside step 1)

- The CMake branch for Apple, the framework, the bridge.
- A bare test screen that does what `host_test` does: load, write, call a tool, stop.
- The measurements of section 7.

**Step 3: chat with the on-device model**

- "This phone" in the model sheet: the server's list, download, import, load and unload, context size, details.
- The reply loop in Swift, chats kept on the phone, the hand-over to the server.
- Pause on leaving the screen, resume on return. Refuse models that are too large, unload on a memory warning.

**Step 4: tools and phone actions**

- The shared tool file, and the tools sheet with Off, Ask first and Allow.
- First the tools that only read: clock, weather, battery and network, location, calendar, contacts, web search,
  `ask_desktop`.
- Then the actions: directions, call, text, calendar event, flashlight, and alarm and timer with the widget
  extension.

**Step 5: voice.** The microphone button, hands-free, the voice sheet and its three files.

**Step 6: getting to it quickly.** The Siri phrase, the Control Center control, the share extension for selected
text and files.

**Step 7: the rest.** Thinking level, attachments, queue and steer, context sheet, compaction, saved prompts,
`/` commands, sessions, themes, formulas. Pull any of these forward when daily use misses it.

**Later, perhaps:** the on-device reply going on in the background on the processor; the "reply is done"
experiment with its one new gateway call; a media tool for Apple's Music app; opening apps from a built-in
list; texts through a Shortcut.

## 7. To confirm on the phone

Measured in step 2 on the iPhone 13 Pro Max, and written into this file:

- [ ] Memory the app may use, with and without the entitlement (`os_proc_available_memory()` at start).
- [ ] Metal's working set and largest buffer as the phone reports them.
- [ ] Tokens a second, reading and writing, on Metal and on the processor, for the 1.2B, 2B and 4B files.
- [ ] Counted and pinned memory with each model loaded, on Metal and on the processor.
- [ ] Whether every part of Qwen3.5 runs on Metal, or some falls back to the processor.
- [ ] Whether the 8-bit attention memory works on Metal.
- [ ] Memory the voice's models take, and the 4B model with them loaded at the same time.
- [ ] Speed over a five-minute reply, and in Low Power Mode.
- [ ] What happens when the app leaves the screen in the middle of a reply.

Checked along the way:

- [ ] The existing `.p12` imports as it is (step 1).
- [ ] The entitlement and AlarmKit work with a free Apple ID (steps 2 and 4).
- [ ] Whether the flashlight stays on when the app leaves the screen (step 4).
- [ ] SpeechAnalyzer is available on the A15 (step 5).
- [ ] A Shortcut started by the app still sends a message without a tap (later).
- [ ] Background GPU access is still refused on iPhone under the iOS of the day (later).

## 8. Decisions still open

| Decision | Recommendation |
|---|---|
| Buy a Mac, or go without | Buy a used Apple silicon Mac mini. The hard part of this app is memory and Metal on the phone, and the tools for that run only on a Mac |
| Free Apple ID or paid membership | Start free. Pay when the weekly reinstall becomes a nuisance |
| "Reply is done" notifications | Do without at first; try the long poll before considering Apple's push service |
| Voice: shared engine or Apple's speech | Shared engine, for the same voice on both phones |
| Calls and texts: keep the app's own question | Drop it, since iOS asks every time |

## Sources

Checked on 22 December 2026.

**What iOS allows**

- [iOS 27 releases](https://support.apple.com/en-us/100100) and
  [phones that run iOS 27](https://support.apple.com/guide/iphone/iphone-models-compatible-with-ios-27-iphe3fa5df43/ios)
- [AlarmKit: scheduling an alarm](https://developer.apple.com/documentation/alarmkit/scheduling-an-alarm-with-alarmkit)
- [MFMessageComposeViewController](https://developer.apple.com/documentation/messageui/mfmessagecomposeviewcontroller)
- [Phone links](https://developer.apple.com/library/archive/featuredarticles/iPhoneURLScheme_Reference/PhoneLinks/PhoneLinks.html)
- [Running a shortcut from a URL](https://support.apple.com/guide/shortcuts/run-a-shortcut-from-a-url-apd624386f42/ios)
- [MPMusicPlayerController](https://developer.apple.com/documentation/mediaplayer/mpmusicplayercontroller) and
  [system volume](https://developer.apple.com/documentation/avfaudio/avaudiosession/outputvolume)
- [Accessing the contact store](https://developer.apple.com/documentation/contacts/accessing-the-contact-store) and
  [the calendar](https://developer.apple.com/documentation/eventkit/accessing-calendar-using-eventkit-and-eventkitui)
- [Unified map links](https://developer.apple.com/documentation/mapkit/unified-map-urls)
- [The side button in Japan](https://developer.apple.com/documentation/appintents/launching-your-voice-based-conversational-app-from-the-side-button-of-iphone)
- [App Shortcuts](https://developer.apple.com/documentation/appintents/app-shortcuts) and
  [controls](https://developer.apple.com/documentation/widgetkit/creating-controls-to-perform-actions-across-the-system)
- [Siri AI developer preview](https://developer.apple.com/documentation/appintents/siri-ai-developer-preview)
- [Long-running tasks](https://developer.apple.com/documentation/backgroundtasks/performing-long-running-tasks-on-ios-and-ipados)
  and [an Apple engineer on background GPU](https://developer.apple.com/forums/thread/807957)
- [Metal in the background](https://developer.apple.com/documentation/metal/preparing-your-metal-app-to-run-in-the-background)
- [Downloading files in the background](https://developer.apple.com/documentation/foundation/downloading-files-in-the-background)
- [Local network privacy](https://developer.apple.com/documentation/technotes/tn3179-understanding-local-network-privacy)
  and [App Transport Security](https://developer.apple.com/documentation/security/preventing-insecure-network-connections)

**Inference and memory**

- [llama.cpp's iOS build script](https://github.com/ggml-org/llama.cpp/blob/master/build-xcframework.sh) and
  [Metal backend](https://github.com/ggml-org/llama.cpp/blob/master/ggml/src/ggml-metal/ggml-metal-device.m)
- [Increased memory limit entitlement](https://developer.apple.com/documentation/bundleresources/entitlements/com.apple.developer.kernel.increased-memory-limit)
- [Memory measured on an iPhone 13 Pro](https://github.com/a-ghorbani/pocketpal-ai/blob/main/e2e/baselines/memory/iphone-13-pro-qwen3-1.7b.json),
  [with the entitlement](https://github.com/a-ghorbani/pocketpal-ai/pull/651), and
  [processor against Metal](https://github.com/a-ghorbani/pocketpal-ai/pull/1084)
- [A 13 Pro Max ended at 4.8 GB pinned](https://github.com/horken7/MeetingNotes/pull/23)
- [Speeds on the iPhone 13 Pro Max](https://pocketpal.dev/leaderboard/device/iPhone%2013%20Pro%20Max) and
  [llama.cpp on A-series chips](https://github.com/ggml-org/llama.cpp/discussions/4508)
- [Heat and speed on phones](https://arxiv.org/abs/2603.23640)
- [whisper.cpp](https://github.com/ggml-org/whisper.cpp) and
  [its speed on an iPhone 13](https://github.com/xybrid-ai/xybrid/pull/650)
- [SpeechTranscriber](https://developer.apple.com/documentation/speech/speechtranscriber)

**Building and signing**

- [Xcode 27 release notes](https://developer.apple.com/documentation/xcode-release-notes/xcode-27-release-notes)
- [Free and paid accounts compared](https://developer.apple.com/support/compare-memberships/) and
  [capabilities by account](https://developer.apple.com/help/account/reference/supported-capabilities-ios)
- [Developer name on a paid account](https://developer.apple.com/help/app-store-connect/create-an-app-record/set-your-developer-name/)
- [Inside a provisioning profile](https://developer.apple.com/documentation/technotes/tn3125-inside-code-signing-provisioning-profiles)
- [Developer Mode](https://developer.apple.com/documentation/xcode/enabling-developer-mode-on-a-device)
- [Xcode licence](https://www.apple.com/legal/sla/docs/xcode.pdf) and [xtool](https://github.com/xtool-org/xtool)
- [GitHub's hosted runners](https://docs.github.com/en/actions/reference/runners/github-hosted-runners)
- [Used Mac mini prices](https://usefulhq.com/used-mac-mini-prices/),
  [Scaleway](https://www.scaleway.com/en/pricing/apple-silicon/) and
  [MacinCloud](https://www.macincloud.com/pages/payg.html)
- [zsign](https://github.com/zhlynn/zsign) and [pymobiledevice3](https://github.com/doronz88/pymobiledevice3)
- [Upcoming App Store requirements](https://developer.apple.com/news/upcoming-requirements/)
