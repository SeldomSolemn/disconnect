# Model files of the duplex voice loop

- `silero-vad-309K-v6.2-F32.gguf`: the voice detector. In the repository.
- `turn-1-mini-v2.safetensors`: the turn model. Not in the repository (21 MB); `python3 -m duplex turn fetch` gets it.

## silero-vad-309K-v6.2-F32.gguf

The voice detector of the ear input (`duplex/vad.py`): Silero VAD v6.2, the 16 kHz model, 309K parameters in
float32, 1.2 MB.

| | |
|---|---|
| SHA-256 | `2fc312514e5fc4fa4ffd02b25c76a4853fa4130e8fb9777d01502183b01238cb` |
| Size | 1,238,624 bytes |
| Model | [snakers4/silero-vad](https://github.com/snakers4/silero-vad), the weights of v6.2 (commit `5cd7945676eb32225748052e2e6a0580e4686a08`, as the file's own metadata says) |
| File | the GGUF conversion that speech.cpp reads (`sakasegawa/silero-vad-GGUF` on Hugging Face), copied here unchanged |
| License | MIT, by the Silero Team (below) |

`duplex/vad.py` checks the SHA-256 before it uses the file and refuses another one. Nothing is downloaded when the
server runs, and the detector sends nothing anywhere: it is a few matrix products in NumPy inside the server process.

To check the port against speech.cpp on a set of 16 kHz clips (regions equal sample for sample at five thresholds on
36 clips when this was added):

    speech vad duplex/models/silero-vad-309K-v6.2-F32.gguf --format json --threshold 0.5 \
        --min-speech-duration-ms 0 --min-silence-duration-ms 0 --speech-pad-ms 0 clip.wav
    python3 -m duplex vad clip.wav          # the same detector with the ear input's rule for stops

### License of the model

    MIT License

    Copyright (c) 2020-present Silero Team

    Permission is hereby granted, free of charge, to any person obtaining a copy
    of this software and associated documentation files (the "Software"), to deal
    in the Software without restriction, including without limitation the rights
    to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
    copies of the Software, and to permit persons to whom the Software is
    furnished to do so, subject to the following conditions:

    The above copyright notice and this permission notice shall be included in all
    copies or substantial portions of the Software.

    THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
    IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
    FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
    AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
    LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
    OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
    SOFTWARE.

## turn-1-mini-v2.safetensors

The turn model of the ear input (`duplex/turn_model.py`, used by `duplex/turn.py`): turn-1-mini v2 by p99lab. It
hears the caller's sound only, no transcript, and says for every 20 ms how likely the caller's turn is over and how
likely a new sound takes the floor rather than being a listening sound ("mm-hm", "yeah").

| | |
|---|---|
| SHA-256 | `020f1d22f5199a007064c269acfbbe6e4707399735b02216915b496a67c6cc03` |
| Size | 21,485,844 bytes; 5,369,033 parameters in float32 |
| Model | [p99lab/turn-1-mini](https://huggingface.co/p99lab/turn-1-mini), revision `d548240397d5449901559eb09f87cdfcad70420e`, the file unchanged |
| License | Apache-2.0, by p99lab (notice below) |
| Where it runs | on the CPU, in the server process, with NumPy. No PyTorch, no ONNX runtime, no graphics memory |

The file is not in the repository. Get it once:

    python3 -m duplex turn fetch

That command is the only thing here that uses the network: it downloads the one file from Hugging Face at the fixed
revision, checks the SHA-256, and keeps nothing else. The server never downloads anything. `duplex/turn_model.py`
checks the SHA-256 again before it uses the file. Without the file (or with `--turn-model off`, or `"turn": false` in
a call's start message) the ear input works with Silero VAD and its own pause rule, as it did before; `/healthz` and
the `ready` message of a call say which it is (`turn`).

### What it changes

- **A pause for thought does not end the turn.** The pause rule stops an utterance after 160 ms of silence (a reply is
  begun there, and dropped if the caller goes on within 800 ms; after that the rest is a new turn). With the model, an
  utterance of a second or more stops after 160 ms only if the end-of-turn score is at the threshold (`eot`, 0.36);
  the lower the score, the longer the wait, up to `wait_ms` (1600) at a score of zero.
- **An interruption can stop the reply before the barge-in time.** Speech during a reply interrupts when it has gone
  on for 1100 ms. With the model, an interruption score at the threshold (`int`, 0.70) in the first second of speech
  heard while the reply plays interrupts at once (the `interrupted` message then says `"by": "turn_model"`).
- **Listening sounds.** A single one is shorter than the barge-in time and never interrupted, before or now; the
  model's score does not interrupt on them either. A run of them that lasts longer than 1100 ms ("mm-hm. yeah.
  uh-huh.") still interrupts by its length, unless `int_low` is set (below).

### Settings

| Server option | Start message | Default | |
|---|---|---|---|
| `--turn-model auto\|off\|FILE` | `"turn": false` | `auto` | use the file if it is there; never; or that file |
| `--turn-eot` | `turn_eot` | 0.36 | end-of-turn score at which a silence ends the turn at once (the model card's value for one channel) |
| `--turn-wait-ms` | `turn_wait_ms` | 1600 | the longest silence waited for a caller the model hears as not finished |
| `--turn-int` | `turn_int` | 0.70 | interruption score that stops a reply at once (the card's value with the other side's activity given) |
| `--turn-int-low` | `turn_int_low` | 0 (off) | speech whose interruption score stays under this is taken for listening sounds until `barge_ms` |
| `--turn-barge-ms` | `turn_barge_ms` | 2200 | with `int_low`: such speech interrupts after this long |
| | `turn_floor_ms` | 1000 | only an utterance at least this long is asked about its end (the card's rule) |
| | `turn_int_window_ms` | 1000 | how much of the beginning of speech is judged as an interruption (the card's rule) |

The model's own card says to tune the thresholds on your own sound. Of the model's two end-of-turn scores the one
from the caller's sound alone is used: the other one, which is given the reply's playback as "the other side", is
made for two people and waits for the other one to begin; with a reply that itself waits for the end of the turn it
stayed under its threshold (0.82) on every clip tried.

### What was measured (25 December 2026)

On a Ryzen 7 5800X, one stream, NumPy 2.5 with the plain reference BLAS (`python3 -m duplex turn bench`, 60 s of sound,
nothing else busy on the machine):

| | median | p95 | p99 | max |
|---|---:|---:|---:|---:|
| turn model, one 160 ms step (8 scores) | 6.43 ms | 7.01 ms | 7.18 ms | 7.34 ms |
| turn model, the score in mid-step (asked every 60 ms in a pause) | 6.41 ms | 6.97 ms | 7.25 ms | 7.72 ms |
| Silero VAD, one 32 ms frame | 0.39 ms | 0.43 ms | 0.50 ms | 0.65 ms |

That is 4.1% of one core while a call runs, and about 11% more during the pauses of a caller. With three other
jobs loading the machine (load average 10) a step took 7.1 ms in the median and 18.7 ms at the 99th percentile.
The model card gives 2.65 ms a step for PyTorch on one thread; with a tuned BLAS behind NumPy the products here go
through `@` instead of `einsum` (whichever is faster is picked when the model is loaded).

The NumPy code against the model's own (p99turn 2.0.0 with PyTorch 2.16 on the CPU), on 7.2 s of speech: the largest
difference of any score is under 2e-4 (`tests/fixtures/turn/reference.json` holds the PyTorch scores, and
`tests/test_duplex_turn.py` compares).

How it behaves was tried on synthetic speech only (Phonon, six voices; `tests/fixtures/turn/`), with no echo of the
reply in the caller's sound. Real voices and a real room will differ:

| Tried | Pause rule alone | With the model |
|---|---|---|
| 5 beginnings that trail off ("... maybe we could, um,"), a pause, the rest; pause of 500 ms | 5 of 5: a reply begun in the pause and dropped | 4 of 5 no stop at all in the pause; 1 as before ("So what I wanted to ask you is,", which the model hears as finished) |
| the same, pause of 1000 ms | 5 of 5 split into two turns | 4 of 5 one turn; 1 split (the same one) |
| the same, pause of 1400 ms | 5 of 5 split | 2 of 5 one turn (one of them with a reply begun and dropped), 3 split |
| 6 whole sentences: the stop after the end of speech | 180 to 205 ms | the same for 2, 64 to 128 ms later for 3, 700 ms later for 1 (a list that the model does not hear as finished; the pause rule had stopped it three times at its commas) |
| 3 short answers ("yeah", "okay", "wait, stop") | | unchanged |
| 11 listening sounds during a reply, 5 of them runs of several (a twelfth, "mm-hmm", Silero VAD does not hear at all) | 5 of 5 runs interrupt by their length | none interrupts by its score (highest 0.68; single ones at most 0.48); the 5 runs interrupt by their length as before |
| 10 interruptions during a reply | all but "wait, stop" (too short) interrupt after 1024 to 1216 ms | 5 of 10 by their score, 4 of those 96 to 256 ms earlier than the barge-in time; the rest as before |
| `--turn-int-low 0.45` | | 2 of the 5 runs are held off to `barge_ms`, but so is "stop, stop, that's enough" (score 0.33), which then does not interrupt at all. That is why it is off by default |

To see what the model hears in your own recordings (16 kHz mono 16-bit WAVE), without a server:

    python3 -m duplex turn show clip.wav                 # as a turn of the caller
    python3 -m duplex turn show --playing clip.wav       # as speech during a reply

### Credit and notice

turn-1-mini by p99lab, https://huggingface.co/p99lab/turn-1-mini. `duplex/turn_model.py` is a NumPy rewrite of the
inference code of that repository (`p99turn/mini.py`, `mini2.py`, `audio.py`, Apache-2.0): the same arithmetic,
without PyTorch and SciPy; the rules that turn scores into decisions (`duplex/turn.py`) are this project's own. The
model's NOTICE file:

    p99lab turn-1-mini, an end-of-turn detection model
    Copyright 2026 p99lab (https://p99lab.com)

    This product includes turn-1-mini, an end-of-turn detection model developed by p99lab
    (https://huggingface.co/p99lab/turn-1-mini). Redistributed copies, and models or products that include or are
    derived from it, must retain this notice, as section 4(d) of the Apache License, Version 2.0 requires.
    The names "p99lab" and "turn-1-mini" may not be used to name or endorse derived models or products without
    permission (section 6).

    The code in this repository and the model weights are released under the Apache License, Version 2.0 (see LICENSE).
    turn-1-mini uses no third-party model at run time.

    Third-party data credits
    The datasets below are licensed under CC BY 4.0 (https://creativecommons.org/licenses/by/4.0/), which asks for credit.
    The model was trained in part on them. Their audio was processed for training and is not redistributed here.
    Their authors do not endorse p99lab or this model.

    HarperValleyBank. C. Wu, M. Nafziger, A. Scodary, A. Maas, "HarperValleyBank: A Domain-Specific Spoken Dialog
      Corpus", arXiv:2010.13929. https://github.com/cricketclub/gridspace-stanford-harper-valley
    LibriSpeech. V. Panayotov, G. Chen, D. Povey, S. Khudanpur, "LibriSpeech: an ASR corpus based on public domain
      audio books", ICASSP 2015. https://www.openslr.org/12
    AMI Meeting Corpus. J. Carletta et al., "The AMI Meeting Corpus: A Pre-announcement", MLMI 2005.
      https://groups.inf.ed.ac.uk/ami/corpus/
    ICSI Meeting Corpus. A. Janin et al., "The ICSI Meeting Corpus", ICASSP 2003. https://groups.inf.ed.ac.uk/ami/icsi/

    otoSpeech full-duplex (processed 141 h; task-oriented 20 h), otoearth. CC BY 4.0.
      https://huggingface.co/otoearth

    Evaluation (never trained or tuned on)
    eot-bench (code), LiveKit. Apache-2.0. https://github.com/livekit/eot-bench
    livekit/eot-bench-data, LiveKit. CC BY 4.0 per its dataset card. https://huggingface.co/datasets/livekit/eot-bench-data

The Apache License, Version 2.0: https://www.apache.org/licenses/LICENSE-2.0
