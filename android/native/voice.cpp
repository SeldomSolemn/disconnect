// See voice.h. Written against whisper.cpp's whisper.h and against the audio generation helper of llama.cpp's
// libmtmd (mtmd-helper.h), which runs Phonon as a model of the pocket-tts kind: the backbone model gives a
// hidden state per frame of sound, the "mmproj" file's flow net and decoder turn it into samples.

#include "voice.h"

#include "cores.h"
#include "engine.h"

#include "json.h"
#include "llama.h"
#include "mtmd-helper.h"
#include "mtmd.h"
#include "whisper.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#ifdef __linux__
#include <sched.h>
#endif

#ifdef __ANDROID__
#include <android/log.h>
#endif

namespace disconnect {
namespace voice {

namespace {

constexpr int STT_THREADS = 4; // whisper's encoder gains little from more
constexpr int TTS_THREADS = 2; // Phonon is small: two fast cores speak several times faster than the voice sounds
constexpr int TTS_THREADS_BESIDE = 4; // on the small cores, while the chat model has the fast ones

// whisper's encoder takes half a minute of sound whatever the length of what was said. For a short utterance it
// is given only as much as was recorded and a margin: its time falls with it (base.en: a sixth for five seconds).
constexpr int    STT_CTX_FULL   = 1500; // the encoder's positions for 30 s
constexpr int    STT_CTX_MIN    = 384;
constexpr int    STT_CTX_MARGIN = 128;
constexpr size_t STT_MIN_SAMPLES = (size_t) STT_SAMPLE_RATE * 11 / 10; // whisper refuses less than a second

// The sound of a sentence comes out of the decoder in windows of eight frames (0.64 s). The very first piece is
// asked for sooner, as soon as what is there will last until the next window is ready: so many frames, at least.
constexpr int    TTS_FIRST_MIN    = 2;
constexpr int    TTS_WINDOW       = 8;
constexpr double TTS_FRAME_S      = 0.08; // a frame of pocket-tts and Phonon: 12.5 a second
constexpr int    TTS_MAX_FRAMES   = 12 * 60 * 2; // two minutes for one call: a stop for a model that never ends

std::mutex        g_stt_lock, g_tts_lock;
std::atomic<bool> g_stt_stop{false}, g_tts_stop{false};

whisper_context * g_stt = nullptr;
std::string       g_stt_path;

llama_model *           g_tts_model = nullptr;
llama_context *         g_tts_ctx   = nullptr;
mtmd_context *          g_tts_mm    = nullptr;
mtmd_helper_gen_audio * g_tts_gen   = nullptr;
std::string             g_tts_paths;
int                     g_tts_rate = 0;

double ms_since(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
}

std::string failed(const std::string & why) {
    common_json j = common_json::object();
    j["finish"] = "error";
    j["error"]  = why;
    return j.dump_safe();
}

// whisper.cpp's and libmtmd's own reports: a file that cannot be read, memory that cannot be had. Never what was
// said or what is spoken.
void on_log(enum ggml_log_level level, const char * text, void * /* user */) {
    if (level != GGML_LOG_LEVEL_ERROR || text == nullptr) {
        return;
    }
#ifdef __ANDROID__
    __android_log_print(ANDROID_LOG_ERROR, "disconnect-voice", "%s", text);
#else
    fputs(text, stderr);
#endif
}

const core_plan & plan() {
    static const core_plan cores = read_cores();
    return cores;
}

// Keeps the calling thread on a set of cores for as long as it lives. ggml starts its helper threads from the
// calling one for each computation, and a new thread may run where the one that started it may: so the whole
// computation stays there. Android may refuse (an app in the background is confined to a few cores): then the
// threads run wherever they are put, which is slower and not wrong.
struct core_scope {
#ifdef __linux__
    cpu_set_t before;
    bool      moved = false;

    explicit core_scope(const std::vector<int> & cores) {
        if (cores.empty() || sched_getaffinity(0, sizeof(before), &before) != 0) {
            return;
        }
        cpu_set_t set;
        CPU_ZERO(&set);
        for (int core : cores) {
            if (core >= 0 && core < CPU_SETSIZE) {
                CPU_SET(core, &set);
            }
        }
        moved = sched_setaffinity(0, sizeof(set), &set) == 0;
    }
    ~core_scope() {
        if (moved) {
            sched_setaffinity(0, sizeof(before), &before);
        }
    }
#else
    explicit core_scope(const std::vector<int> &) {}
#endif
    core_scope(const core_scope &)             = delete;
    core_scope & operator=(const core_scope &) = delete;
};

// "[BLANK_AUDIO]", "(wind blowing)", "*sighs*": what whisper writes for sound that is not speech
bool is_marker(const std::string & text) {
    if (text.size() < 2) {
        return false;
    }
    const char first = text.front(), last = text.back();
    return (first == '[' && last == ']') || (first == '(' && last == ')') || (first == '*' && last == '*');
}

std::string trimmed(const std::string & text) {
    const size_t from = text.find_first_not_of(" \t\r\n");
    if (from == std::string::npos) {
        return "";
    }
    return text.substr(from, text.find_last_not_of(" \t\r\n") - from + 1);
}

void tts_unload_locked() {
    if (g_tts_gen != nullptr) {
        mtmd_helper_gen_audio_free(g_tts_gen);
    }
    if (g_tts_mm != nullptr) {
        mtmd_free(g_tts_mm);
    }
    if (g_tts_ctx != nullptr) {
        llama_free(g_tts_ctx);
    }
    if (g_tts_model != nullptr) {
        llama_model_free(g_tts_model);
    }
    g_tts_gen   = nullptr;
    g_tts_mm    = nullptr;
    g_tts_ctx   = nullptr;
    g_tts_model = nullptr;
    g_tts_paths.clear();
    g_tts_rate = 0;
}

std::vector<std::string> voices_locked() {
    std::vector<std::string> names;
    if (g_tts_mm != nullptr) {
        for (int32_t i = 0; const char * name = mtmd_gen_audio_voice_name(g_tts_mm, i); i++) {
            names.emplace_back(name);
        }
    }
    return names;
}

} // namespace

// ---- hearing ---------------------------------------------------------------------------------------------

std::string stt_load(const std::string & path) {
    std::lock_guard<std::mutex> lock(g_stt_lock);
    if (g_stt != nullptr && g_stt_path == path) {
        return "";
    }
    if (g_stt != nullptr) {
        whisper_free(g_stt);
        g_stt = nullptr;
        g_stt_path.clear();
    }
    whisper_log_set(on_log, nullptr);
    whisper_context_params params = whisper_context_default_params();
    params.use_gpu    = false; // the processor only, as everything on the phone
    params.flash_attn = false;
    g_stt             = whisper_init_from_file_with_params(path.c_str(), params);
    if (g_stt == nullptr) {
        return "The model that hears could not be loaded. Its file may be damaged: remove the voice files and download them again.";
    }
    g_stt_path = path;
    return "";
}

void stt_unload() {
    g_stt_stop = true;
    std::lock_guard<std::mutex> lock(g_stt_lock);
    if (g_stt != nullptr) {
        whisper_free(g_stt);
    }
    g_stt = nullptr;
    g_stt_path.clear();
}

bool stt_loaded() {
    std::lock_guard<std::mutex> lock(g_stt_lock);
    return g_stt != nullptr;
}

std::string stt_transcribe(const float * samples, size_t n) {
    std::lock_guard<std::mutex> lock(g_stt_lock);
    g_stt_stop = false;
    if (g_stt == nullptr) {
        return failed("The model that hears is not loaded.");
    }
    if (samples == nullptr || n == 0) {
        return failed("There is no sound to read.");
    }
    const auto start = std::chrono::steady_clock::now();

    // quiet at the end, and never less than whisper takes
    std::vector<float> sound(samples, samples + n);
    sound.resize(std::max(n + (size_t) STT_SAMPLE_RATE / 5, STT_MIN_SAMPLES), 0.0f);

    const voice_seat seat = seat_voice(plan(), STT_THREADS, false);
    const core_scope kept(seat.cores);

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads        = seat.n_threads;
    params.language         = whisper_is_multilingual(g_stt) ? "auto" : "en";
    params.translate        = false;
    params.no_context       = true; // one utterance has nothing to do with the one before
    params.no_timestamps    = true;
    params.single_segment   = n <= (size_t) STT_SAMPLE_RATE * 28;
    params.suppress_blank   = true;
    params.suppress_nst     = true;
    params.print_progress   = false;
    params.print_realtime   = false;
    params.print_special    = false;
    params.print_timestamps = false;
    params.greedy.best_of   = 1;
    const int positions     = (int) (sound.size() * 50 / STT_SAMPLE_RATE) + STT_CTX_MARGIN;
    params.audio_ctx        = positions >= STT_CTX_FULL ? 0 : std::max(STT_CTX_MIN, positions);
    params.abort_callback   = [](void *) { return g_stt_stop.load(); };

    const int ret = whisper_full(g_stt, params, sound.data(), (int) sound.size());
    if (g_stt_stop.load()) {
        common_json j  = common_json::object();
        j["cancelled"] = true;
        return j.dump_safe();
    }
    if (ret != 0) {
        return failed("What was said could not be read.");
    }
    std::string text;
    float       no_speech = 0.0f;
    const int   segments  = whisper_full_n_segments(g_stt);
    for (int i = 0; i < segments; i++) {
        const char *      piece = whisper_full_get_segment_text(g_stt, i);
        const std::string part  = trimmed(piece != nullptr ? piece : "");
        no_speech               = std::max(no_speech, whisper_full_get_segment_no_speech_prob(g_stt, i));
        if (part.empty() || is_marker(part)) {
            continue;
        }
        text += (text.empty() ? "" : " ") + part;
    }
    common_json j  = common_json::object();
    j["text"]      = text;
    j["ms"]        = ms_since(start);
    j["audio_ms"]  = n * 1000.0 / STT_SAMPLE_RATE;
    j["no_speech"] = no_speech;
    j["threads"]   = seat.n_threads;
    j["cores"]     = core_list(seat.cores);
    return j.dump_safe();
}

void stt_cancel() {
    g_stt_stop = true;
}

// ---- speaking --------------------------------------------------------------------------------------------

std::string tts_load(const std::string & model_path, const std::string & voices_path) {
    std::lock_guard<std::mutex> lock(g_tts_lock);
    const std::string           paths = model_path + "\n" + voices_path;
    if (g_tts_gen != nullptr && g_tts_paths == paths) {
        return "";
    }
    tts_unload_locked();
    const char * damaged = "The model that speaks could not be loaded. Its files may be damaged: remove the voice files and download them again.";

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers       = 0;
    g_tts_model                     = llama_model_load_from_file(model_path.c_str(), model_params);
    if (g_tts_model == nullptr) {
        return damaged;
    }
    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx                = 0;    // the model's own: a sentence and its sound fit many times over
    ctx_params.n_batch              = 512;
    ctx_params.n_ubatch             = 512;
    ctx_params.embeddings           = true; // the hidden state of each frame is what the decoder is given
    ctx_params.n_threads            = TTS_THREADS;
    ctx_params.n_threads_batch      = TTS_THREADS;
    ctx_params.no_perf              = true;
    g_tts_ctx                       = llama_init_from_model(g_tts_model, ctx_params);
    if (g_tts_ctx == nullptr) {
        tts_unload_locked();
        return damaged;
    }
    mtmd_helper_log_set(on_log, nullptr);
    mtmd_context_params mm_params = mtmd_context_params_default();
    mm_params.use_gpu             = false;
    mm_params.print_timings       = false;
    mm_params.n_threads           = TTS_THREADS;
    mm_params.warmup              = false;
    g_tts_mm                      = mtmd_init_from_file(voices_path.c_str(), g_tts_model, mm_params);
    if (g_tts_mm == nullptr) {
        tts_unload_locked();
        return damaged;
    }
    const mtmd_gen_audio_info info = mtmd_gen_audio_get_info(g_tts_mm);
    // the loop in tts_speak() is the one for this kind: no token is sampled, sound comes in windows of frames
    if (info.type != MTMD_GEN_AUDIO_TYPE_POCKETTTS || info.n_channels != 1 || info.sample_rate <= 0) {
        tts_unload_locked();
        return "These voice files are not a Phonon model as llama.cpp converts it.";
    }
    g_tts_gen = mtmd_helper_gen_audio_init(g_tts_ctx, g_tts_mm);
    if (g_tts_gen == nullptr) {
        tts_unload_locked();
        return damaged;
    }
    g_tts_rate  = info.sample_rate;
    g_tts_paths = paths;
    return "";
}

void tts_unload() {
    g_tts_stop = true;
    std::lock_guard<std::mutex> lock(g_tts_lock);
    tts_unload_locked();
}

bool tts_loaded() {
    std::lock_guard<std::mutex> lock(g_tts_lock);
    return g_tts_gen != nullptr;
}

std::string tts_info() {
    std::lock_guard<std::mutex> lock(g_tts_lock);
    common_json j    = common_json::object();
    j["loaded"]      = g_tts_gen != nullptr;
    j["sample_rate"] = g_tts_rate;
    j["voices"]      = common_json::array();
    for (const std::string & name : voices_locked()) {
        j["voices"].push_back(name);
    }
    return j.dump_safe();
}

std::string tts_speak(const std::string & text, const std::string & voice, const audio_fn & on_audio) {
    std::lock_guard<std::mutex> lock(g_tts_lock);
    g_tts_stop = false;
    if (g_tts_gen == nullptr) {
        return failed("The model that speaks is not loaded.");
    }
    if (trimmed(text).empty()) {
        return failed("There is nothing to say.");
    }
    const auto start = std::chrono::steady_clock::now();

    // beside a reply that the phone's own model is writing, speech keeps off its cores (cores.h)
    const bool       beside = disconnect::is_busy();
    const voice_seat seat   = seat_voice(plan(), beside ? TTS_THREADS_BESIDE : TTS_THREADS, beside);
    const core_scope kept(seat.cores);
    llama_set_n_threads(g_tts_ctx, seat.n_threads, seat.n_threads);

    const std::vector<std::string> voices = voices_locked();
    std::string                    name   = voice;
    if (std::find(voices.begin(), voices.end(), name) == voices.end()) {
        name = voices.empty() ? "" : voices.front();
    }
    mtmd_bitmap * speaker = name.empty() ? nullptr : mtmd_gen_audio_get_voice(g_tts_mm, name.c_str());

    common_json j = common_json::object();
    j["voice"]    = name;
    j["threads"]  = seat.n_threads;
    j["cores"]    = core_list(seat.cores);

    size_t      n_samples = 0;
    double      first_ms  = -1.0;
    std::string error;
    bool        stopped = false;

    // hands over what the decoder has made since the last time; false when the caller wants no more
    auto deliver = [&]() -> bool {
        int32_t      rate = 0;
        const char * data = nullptr;
        size_t       len  = 0;
        int64_t      n    = 0;
        if (mtmd_helper_gen_audio_get_output(g_tts_gen, &rate, &data, &len, &n) != 0) {
            error = "The sound could not be made.";
            return false;
        }
        if (n <= 0 || data == nullptr) {
            return true;
        }
        if (first_ms < 0) {
            first_ms = ms_since(start);
        }
        n_samples += (size_t) n;
        if (on_audio && !on_audio(reinterpret_cast<const float *>(data), (size_t) n)) {
            stopped = true;
            return false;
        }
        return true;
    };

    // every call starts from nothing: what the last sentence left in the model's memory is not this one's
    llama_memory_clear(llama_get_memory(g_tts_ctx), true);
    mtmd_helper_gen_audio_reset(g_tts_gen);

    mtmd_helper_gen_audio_inp inp = mtmd_helper_gen_audio_inp_default();
    inp.stream                    = true;
    inp.seq_id                    = 0;
    inp.prompt                    = text.c_str();
    inp.prompt_len                = text.size();
    inp.speaker_ref               = speaker;
    inp.out_type                  = MTMD_HELPER_GEN_AUDIO_OUTTYPE_PCM;

    if (mtmd_helper_gen_audio_set_input(g_tts_gen, &inp) != 0) {
        error = "This text could not be prepared for speaking.";
    }
    while (error.empty() && !g_tts_stop.load()) {
        const int32_t left = mtmd_helper_gen_audio_step_prompt(g_tts_gen, (int32_t) llama_n_batch(g_tts_ctx));
        if (left < 0) {
            error = "The text could not be read by the model that speaks.";
        }
        if (left <= 0) {
            break;
        }
    }

    if (error.empty() && !g_tts_stop.load()) {
        const float * state      = llama_get_embeddings_ith(g_tts_ctx, -1);
        const auto    gen_start  = std::chrono::steady_clock::now();
        bool          first_sent = false;
        bool          stop       = false;
        int           frames     = 0;
        while (!stop && frames < TTS_MAX_FRAMES && state != nullptr) {
            if (g_tts_stop.load()) {
                stopped = true;
                break;
            }
            const float * next = nullptr;
            if (mtmd_helper_gen_audio_step_gen(g_tts_gen, LLAMA_TOKEN_NULL, state, &next, &stop) != 0) {
                error = "The sound could not be made.";
                break;
            }
            if (next == nullptr) {
                break; // the end of what there was to say
            }
            frames++;
            state = next;
            if (!first_sent && frames < TTS_WINDOW) {
                // enough to last until the next window of frames is ready, at the pace measured so far?
                const double per_frame = ms_since(gen_start) / 1000.0 / frames;
                if (frames >= TTS_FIRST_MIN && frames * TTS_FRAME_S >= TTS_WINDOW * per_frame * 1.25) {
                    if (mtmd_helper_gen_audio_flush(g_tts_gen) != 0) {
                        error = "The sound could not be made.";
                        break;
                    }
                    first_sent = true;
                }
            }
            if (!deliver()) {
                break;
            }
            first_sent = first_sent || first_ms >= 0;
        }
        if (error.empty() && !stopped) {
            if (mtmd_helper_gen_audio_flush(g_tts_gen) != 0) {
                error = "The sound could not be made.";
            } else {
                deliver();
            }
        }
    }
    if (speaker != nullptr) {
        mtmd_bitmap_free(speaker);
    }
    stopped = stopped || g_tts_stop.load();

    j["finish"]   = !error.empty() ? "error" : stopped ? "cancelled" : "done";
    j["samples"]  = n_samples;
    j["audio_ms"] = g_tts_rate > 0 ? n_samples * 1000.0 / g_tts_rate : 0.0;
    j["ms"]       = ms_since(start);
    j["first_ms"] = first_ms;
    if (!error.empty()) {
        j["error"] = error;
    }
    return j.dump_safe();
}

void tts_cancel() {
    g_tts_stop = true;
}

} // namespace voice
} // namespace disconnect
