# Roadmap

This file sets out what Disconnect is for, what works today, and what is planned. Anything listed
under "Planned" does not exist yet. Progress is recorded in commits and, where there is one, in a
tracking issue, so every claim here can be checked against the repository.

## Mission

Every person has a right to knowledge. Today's most capable AI is built on what humanity has written
and shared, then closed behind a company login. Those companies see what people ask and use that
context to decide what people can access, which makes a few firms the arbiters of knowledge.

Disconnect's goal is open, accessible, privacy-focused AI for everyone, especially disadvantaged and
vulnerable people: journalists, activists, people under surveillance, and people who cannot afford a
subscription or expensive hardware. The end goal is a one-click setup: a person with no technical
background gets a capable AI model running on hardware they own, with no account, no cloud, and no
telemetry.

## The accessibility ladder

Private local AI should not depend on owning a home server or a high-end GPU. Disconnect aims to
cover three levels of hardware, so that people can start with whatever they already have:

| Tier | Hardware | Where the model runs | Status |
|---|---|---|---|
| 1. Phone | Popular Android phones, including mid-range ones | On the phone itself, no server needed | Planned |
| 2. Budget GPU | Low-cost AMD cards, such as 16 GB cards | On the user's own computer, reached from the phone | Engine work is in [SolemnLlama](https://github.com/SeldomSolemn/SolemnLlama); not yet tested on budget cards |
| 3. Mid-range GPU | Affordable mid-range cards such as the Radeon RX 9070 XT 16 GB | On the user's own computer, reached from the phone | Works today on one RX 9070 XT |

Every tier follows the same rules: all local, all private, zero telemetry.

## Works today

- **Gateway.** A Python standard-library server that sits in front of a local llama.cpp
  `llama-server`, listens on loopback only, and stores chats in SQLite on the user's own machine.
- **Android app.** Plain Java, no Gradle, no AndroidX, no Google services. No server address is
  built in; the user builds and signs the app with their own key. Supports Android 8.0 and later;
  tested on an Android 15 emulator and in daily use on a Pixel 9 Pro XL.
- **Terminal client** for Linux.
- **Access control.** One password (scrypt hash), per-address rate limiting, revocable sessions.
  The recommended setup puts the user's own TLS reverse proxy in front and optionally requires a
  client certificate (mutual TLS), so only a phone holding that certificate reaches the login.
- **Zero telemetry.** No analytics, crash reporting, or update checks. Model output cannot make a
  client call out. Logs hold method, path, and status, never message text. Web search is the only
  optional outbound call and is off by default.
- **Features.** Replies keep generating and are saved if the phone locks or loses signal; long
  conversations are compacted; choosing, starting, and stopping the model from the clients; optional
  tools (web search, sandboxed code, skills, MCP servers).
- **Tests.** `python3 -m unittest discover -s tests` runs the gateway against stand-in servers and
  never touches the internet.

Tiers 2 and 3 today assume a computer running llama-server and Disconnect, set up by someone
comfortable with a terminal and a reverse proxy. That is the gap the planned work closes.

## Planned

Nothing in this section is built yet.

### Tier 1: an on-device mode on Android phones

For people whose phone is their only computer, and for anyone with no home server. Nothing in this
section is built yet.

**Design.** A planned, model-agnostic on-device mode inside the existing Android app:

- **Bundled llama.cpp.** The app ships llama.cpp as a native library, called from Java through JNI,
  and runs GGUF models on the phone. Any GGUF that the bundled llama.cpp supports can be used, so
  the mode is not tied to one model or one model maker.
- **A "remote server / on this phone" toggle.** The user chooses between the self-hosted server
  Disconnect uses today and a model running on the phone.
- **On-device chat storage.** Chats in on-device mode are stored on the phone, not on any server.
- **Hash-verified model downloader.** Models are downloaded from a short list of starter models and
  checked against a published hash before use. The downloader contacts only the model host, and only
  when the user asks for a download. There are no other network calls: no analytics, no crash
  reporting, no update checks.
- **Bring your own GGUF.** The user can import a GGUF file already on the phone instead of
  downloading one.

**Candidate starter models.** These are candidates under evaluation, not a final choice:

- Qwen3.5-4B
- Gemma 4 E2B
- Qwen3.5-2B, for phones with less RAM

Candidates are judged on answer quality, file size, speed, memory use, licence, and whether they run
on the bundled llama.cpp. Listed models are checked to have no injected hidden system prompt in
their chat template.

**Small specialized models.** Fine-tune and train small open models for specific everyday jobs so
they run natively on popular Android phones, and publish the weights, training recipes, and
evaluation results in GGUF, so they work in the on-device mode like any other model.

**Test on real phones.** Measure quality, speed, memory, and battery on popular mid-range Android
phones, not only flagships, and publish what fails as well as what works.

### Tiers 2 and 3: easier setup for a self-hosted model

- **One-click installer.** Detect the GPU and available memory through Vulkan, pick a model and
  settings that fit, download verified weights, listen on loopback only by default, and optionally
  set up the client certificate and pair the Android app. No account, no telemetry, signed releases.
- **Plain-language setup guides**, including a guide for at-risk users, with translations.
- **Android releases** through channels that do not require a Google account (such as F-Droid), in
  addition to direct downloads.
- **Outside security review** of the installer, the gateway, and the app before the first one-click
  release.

### Speed on the hardware underneath

The speed work for tiers 2 and 3, and the AMD hardware testing, is tracked in
[SolemnLlama](https://github.com/SeldomSolemn/SolemnLlama) and its
[roadmap](https://github.com/SeldomSolemn/SolemnLlama/blob/main/ROADMAP.md).

## How progress is verified

- Each planned item moves to "Works today" only when its code is in this repository and it has been
  tested on the hardware named for it.
- On-device mode: the code is in this repository, the downloader is shown to contact only the model
  host and to reject a file whose hash does not match, and evaluation results are published
  (quality on fixed tasks, tokens per second, memory, model size) for each starter model on each
  phone tested.
- One-click installer: installs and runs on each tested AMD machine, and non-technical testers can
  set it up using only the guide.
- Privacy: no new outbound connections. The existing tests, and a review of network traffic, are the
  check.
- Adoption is measured only through public signals such as downloads, stars, forks, and outside
  issues, because the software has no telemetry.
