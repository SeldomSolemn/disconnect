# Model files of the duplex voice loop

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
