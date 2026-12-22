"""Voice files for phones: what the Android app downloads to listen and to speak on the phone itself.

Voice mode runs wholly on the phone, in a chat with the model here as much as in a chat with the phone's own
model. The phone turns what was said into text (whisper.cpp), the text goes the way a typed message goes, and
the phone reads the final answer aloud (Phonon, run by the llama.cpp the app already has). No sound comes to
this machine, and nothing here listens or speaks: no process, no thread, no memory. What the gateway does for
it is small: the "final" event of a reply and the note on a spoken message (gen.py), and this list of the three
files the phone needs (GET /api/voice-files):

    {"files": [{"role": "stt", ...},           the whisper.cpp model that hears
               {"role": "tts", ...},           the Phonon model that speaks
               {"role": "tts_voices", ...}]}   its decoder and its voices (what llama.cpp calls an mmproj file)

Each is in the shape of a phone model (phone.py): {"id", "name", "filename", "size_bytes", "sha256",
"download_url"}, so the app's downloader takes them as they are.

With nothing set up they are the public files of CATALOG: the phone downloads them from Hugging Face, each one
at a fixed revision and checked against its SHA-256. A file in

    <phone_models_dir>/voice/

takes the place of the catalog's file of its role, and the gateway hands it out the way it hands out a phone
model (GET /api/voice-files/<id>/file, in parts when asked):

    *.bin              "stt"         a whisper.cpp model, e.g. ggml-small.en-q5_1.bin to hear better, slower
    mmproj-*.gguf      "tts_voices"  e.g. one converted with more voices in it (android/README.md)
    any other .gguf    "tts"

Of several files with one role the first by name is used. manifest.json in that folder works as it does in the
folder above (phone.py): a better name, a pinned sha256, or a download_url for a file that is hosted elsewhere.
"""

from pathlib import Path

from .phone import PhoneModels

ROLES = ("stt", "tts", "tts_voices")
_HF = "https://huggingface.co"
_WHISPER = f"{_HF}/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1"
_PHONON = f"{_HF}/gradium/phonon-31m-en-llamacpp/resolve/87f0398c28c8bb4222b05ff3d441ce7fddf1b252"

# What a phone gets when the folder has no file of a role. English only; all three are free to pass on
# (whisper.cpp's models: MIT; Phonon 31M: Apache 2.0).
CATALOG = {
    "stt": {
        "id": "ggml-base.en-q5_1",
        "name": "Whisper base.en",
        "filename": "ggml-base.en-q5_1.bin",
        "size_bytes": 59721011,
        "sha256": "4baf70dd0d7c4247ba2b81fafd9c01005ac77c2f9ef064e00dcf195d0e2fdd2f",
        "download_url": f"{_WHISPER}/ggml-base.en-q5_1.bin",
    },
    "tts": {
        "id": "phonon-31m-en-q8_0",
        "name": "Phonon 31M",
        "filename": "phonon-31m-en-Q8_0.gguf",
        "size_bytes": 22376288,
        "sha256": "a2953a66f02e13e25cb4430e7b146f62d429999c10b370977776be5b5512d928",
        "download_url": f"{_PHONON}/phonon-31m-en-Q8_0.gguf",
    },
    "tts_voices": {
        "id": "mmproj-phonon-31m-en-f32",
        "name": "Phonon 31M voices",
        "filename": "mmproj-phonon-31m-en-F32.gguf",
        "size_bytes": 71564224,
        "sha256": "d36be92bad02d12f3e6c698642549a64ac2dfe717b47f05a7861ad55450ac803",
        "download_url": f"{_PHONON}/mmproj-phonon-31m-en-F32.gguf",
    },
}


def role_of(filename):
    """What a file of the voice folder is for, told by its name."""
    name = filename.lower()
    if name.endswith(".bin"):
        return "stt"
    return "tts_voices" if name.startswith("mmproj-") else "tts"


class VoiceFiles(PhoneModels):
    SUFFIXES = (".gguf", ".bin")
    ROUTE = "/api/voice-files"
    CACHE = "voice-files.json"

    @staticmethod
    def _folder(cfg):
        return Path(cfg["phone_models_dir"]).expanduser() / "voice"

    def list(self):
        """{"files": [...]}: one entry for each of ROLES, in that order."""
        entries, problem = self._entries()
        own = {}
        for entry, _, _ in entries:
            own.setdefault(role_of(entry["filename"]), entry)
        files = []
        for role in ROLES:
            entry = dict(own.get(role) or CATALOG[role], role=role)
            entry.pop("context_default", None)  # that is for a chat model
            files.append(entry)
        out = {"files": files}
        if problem:
            out["error"] = problem
        return out
