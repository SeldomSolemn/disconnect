// Hearing and speaking on the phone itself, for voice mode: whisper.cpp turns what was said into text, and
// Phonon, run by the llama.cpp the app already has (its libmtmd), reads an answer aloud. Both compute on the
// processor with the same ggml as the chat model, and nothing here touches a network. Like engine.h, nothing
// here knows about Java: voice_jni.cpp is the bridge, and host_test.cpp drives the same calls on a desk machine.
//
// disconnect::init() (engine.h) must have run before any of this: it loads the processor backend.
//
// Hearing and speaking each have their own lock and take turns with themselves only: one can load while the
// other runs. The *_cancel() calls come from any thread.
#pragma once

#include <cstddef>
#include <functional>
#include <string>

namespace disconnect {
namespace voice {

constexpr int STT_SAMPLE_RATE = 16000; // what stt_transcribe() takes

// ---- hearing ---------------------------------------------------------------------------------------------

// Loads a whisper.cpp model file (ggml-*.bin). Returns "" when it worked (or the file is loaded already),
// otherwise why it did not.
std::string stt_load(const std::string & path);
void        stt_unload();
bool        stt_loaded();

// What was said in `samples`: one channel, 16 kHz, each sample between -1 and 1. Up to half a minute is what it is
// made for; longer sound is read in pieces. Returns JSON:
//   {"text", "ms", "audio_ms", "no_speech", "threads", "cores"}   "no_speech": how sure the model is, 0 to 1, that
//                                                                 nobody spoke; text of a marker such as
//                                                                 [BLANK_AUDIO] is left out
//   {"error": why} or {"cancelled": true}
std::string stt_transcribe(const float * samples, size_t n);

// Ends the stt_transcribe() in progress, if there is one.
void stt_cancel();

// ---- speaking --------------------------------------------------------------------------------------------

// Loads the two files of a Phonon model as llama.cpp reads them: the model itself and its "mmproj" file, which
// holds the decoder and the voices. Returns "" when it worked (or both are loaded already).
std::string tts_load(const std::string & model_path, const std::string & voices_path);
void        tts_unload();
bool        tts_loaded();

// {"loaded", "sample_rate", "voices": ["default", "Tilly", ...]} as JSON; the first voice is the model's own.
std::string tts_info();

// Called with each piece of sound as soon as it is made: one channel, at tts_info()'s sample rate, samples
// between -1 and 1. Return false to stop.
using audio_fn = std::function<bool(const float * pcm, size_t n)>;

// Says `text` in `voice` (a name from tts_info(); "" or one the model does not have: its own). The text is
// spoken as written: numbers, signs and markup are for the caller to put into words (Speakable.java does).
// The first piece of sound is handed over early, the rest in pieces of about two thirds of a second.
// Returns JSON: {"finish": "done" | "cancelled" | "error", "error", "samples", "audio_ms", "ms", "first_ms",
//                "voice", "threads", "cores"}; "first_ms": from the call to the first piece of sound.
std::string tts_speak(const std::string & text, const std::string & voice, const audio_fn & on_audio);

// Ends the tts_speak() in progress, if there is one.
void tts_cancel();

} // namespace voice
} // namespace disconnect
