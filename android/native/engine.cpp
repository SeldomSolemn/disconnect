// See engine.h. Written against llama.cpp's extended batch API (llama_batch_ext, llama_process) and the
// chat session of its "common" library, which renders the model file's own chat template and reads the
// model's output back into answer, thinking and tool calls.

#include "engine.h"

#include "cores.h"

#include "chat.h"
#include "common.h"
#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "json.h"
#include "llama.h"
#include "log.h"
#include "sampling.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include <unistd.h>

#ifdef __linux__
#include <dlfcn.h>
#include <sched.h>
#endif

#ifdef __ANDROID__
#include <android/log.h>
#endif

namespace disconnect {

namespace {

constexpr int DEFAULT_CTX   = 4096;
constexpr int BATCH         = 512; // tokens of a prompt read in one step, at most
constexpr int CTX_HEADROOM  = 8;   // tokens kept free at the end of the context
constexpr int FEED_EVERY_MS = 40;  // how often the output is read back into answer and thinking while it grows

std::mutex        g_run;  // held by load, unload, generate and chat for as long as they take
std::mutex        g_info; // guards g_facts and g_last_error
std::atomic<bool>     g_cancel{false}; // set by cancel(); load(), generate() and chat() never clear it, resume() does
std::atomic<bool>     g_busy{false};
std::atomic<bool>     g_warming{false};
std::atomic<uint64_t> g_warm_seq{0};
std::atomic<uint64_t> g_warm_at{0};

llama_model *             g_model = nullptr;
llama_context *           g_ctx   = nullptr;
llama_batch_ext *         g_batch = nullptr;
common_chat_templates_ptr g_tmpls;
llama_tokens              g_cached;          // the tokens the context holds, from position 0
bool                      g_partial = false; // the context can forget its end and keep its beginning

// A context that cannot forget its end (a model with a recurrent part, as Qwen3.5 is) would have to read the whole
// conversation again for every message. It is given points to come back to instead, the way llama.cpp's server
// does it: the state of its recurrent part when it held the first `at` tokens. The attention part keeps those
// tokens anyway and can drop what came after them.
//
// Two are kept, since a state is tens of megabytes for a model like Qwen3.5 4B. The template writes the replies
// before the user's last message without their thinking, so the next message's prompt parts from this one
// right after the user's message that is last now: that is the point worth most (`turn`). The other one is the
// end of the latest tool result, for the next step of the same reply; without one, the turn before.
constexpr llama_state_seq_flags KEPT       = LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY;
constexpr size_t                KEPT_MAX   = 2;
constexpr size_t                KEPT_BYTES = 192u << 20; // together; one alone may be larger

struct kept_state {
    size_t               at   = 0;
    bool                 turn = false;
    std::vector<uint8_t> data;
};
std::vector<kept_state> g_kept; // in the order of `at`

// RAM snapshot of the system-prompt + tools prefix (sequence 0, full state) so a brand-new chat restores it
// in milliseconds instead of re-reading ~500 tokens on CPU — especially on hybrid recurrent/conv models
// (LFM2.5, Qwen3.5) whose context cannot truncate mid-sequence.
constexpr size_t PREFIX_MAX_BYTES = 96u << 20; // 96 MiB cap (fits 4B hybrid recurrent state + 12 tools)
constexpr size_t WARM_BATCH       = 128;       // smaller chunks during background pre-warm for quick cancellation

struct prefix_state {
    llama_tokens         tokens;
    std::vector<uint8_t> data;
};
prefix_state g_prefix;

struct facts {
    bool        loaded = false, has_template = false, thinking = false;
    std::string name, path, system, kv;
    bool        extra_bufts = true; // whether the weights were repacked for the processor
    int         n_ctx = 0, n_ctx_train = 0;
    uint64_t    size = 0, n_params = 0;
};

// Where the threads are, for stats(): written by place_threads() under g_info.
struct thread_facts {
    int         n_decode = 0, n_batch = 0;
    bool        pinned = false;
    std::string cores_decode, cores_batch; // "4-7"; empty when the threads are not kept anywhere
};

// The last reply, for stats().
struct speed_facts {
    int    prompt_tokens = 0, read_tokens = 0, written = 0;
    double read_ms = 0, write_ms = 0;
};

facts        g_facts;
thread_facts g_threads;
speed_facts  g_last;
std::string  g_last_error; // the last line llama.cpp logged as an error, for load() to pass on

// A reply while it is written, for stats(): readable from any thread without waiting for the reply.
std::atomic<bool>    g_writing{false};
std::atomic<int>     g_live_tokens{0};
std::atomic<int64_t> g_live_us{0};

struct busy_guard {
    busy_guard() { g_busy = true; }
    ~busy_guard() { g_busy = false; }
};

struct warm_guard {
    warm_guard() { g_warming = true; }
    ~warm_guard() { g_warming = false; }
};

void on_log(enum ggml_log_level level, const char * text, void * /* user */) {
    if (level != GGML_LOG_LEVEL_ERROR && level != GGML_LOG_LEVEL_WARN) {
        return;
    }
    if (level == GGML_LOG_LEVEL_ERROR && text != nullptr) {
        std::lock_guard<std::mutex> lock(g_info);
        g_last_error = text;
        while (!g_last_error.empty() && (g_last_error.back() == '\n' || g_last_error.back() == ' ')) {
            g_last_error.pop_back();
        }
    }
#ifdef __ANDROID__
    // what llama.cpp itself reports (a file it cannot read, memory it cannot get); never text of a conversation
    __android_log_print(level == GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR : ANDROID_LOG_WARN, "disconnect-llama", "%s", text);
#else
    if (level == GGML_LOG_LEVEL_ERROR) {
        fputs(text, stderr);
    }
#endif
}

bool warm_aborted() {
    return g_cancel.load() || g_warm_seq.load() != g_warm_at.load();
}

bool abort_wanted(void * /* user */) {
    return g_cancel.load() || (g_warming.load() && g_warm_seq.load() != g_warm_at.load());
}

double ms_since(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
}

// The number of bytes at the end of `text` that are the beginning of a character whose rest has not come yet.
size_t unfinished_utf8(const std::string & text) {
    const size_t n = text.size();
    for (size_t back = 1; back <= 4 && back <= n; back++) {
        const unsigned char c = (unsigned char) text[n - back];
        if ((c & 0xC0) == 0x80) {
            continue; // a continuation byte: its lead byte is further back
        }
        size_t need = (c & 0x80) == 0x00 ? 1 : (c & 0xE0) == 0xC0 ? 2 : (c & 0xF0) == 0xE0 ? 3 : (c & 0xF8) == 0xF0 ? 4 : 1;
        return need > back ? back : 0;
    }
    return 0;
}

std::string meta(const llama_model * model, const char * key) {
    char buf[512] = {0};
    return llama_model_meta_val_str(model, key, buf, sizeof(buf)) > 0 ? std::string(buf) : std::string();
}

// The sampling settings of one call. A value the caller leaves open is the one stored in the model file, when
// its makers put one there, and llama.cpp's default otherwise.
common_params_sampling sampling(float temp, float top_p) {
    common_params_sampling sp;
    sp.no_perf = true;
    auto number = [](const std::string & text, float fallback) {
        char * end = nullptr;
        const float value = strtof(text.c_str(), &end);
        return end != text.c_str() ? value : fallback;
    };
    sp.temp  = temp >= 0.0f ? temp : number(meta(g_model, llama_model_meta_key_str(LLAMA_MODEL_META_KEY_SAMPLING_TEMP)), sp.temp);
    sp.top_p = top_p > 0.0f ? top_p : number(meta(g_model, llama_model_meta_key_str(LLAMA_MODEL_META_KEY_SAMPLING_TOP_P)), sp.top_p);
    sp.top_k = (int32_t) number(meta(g_model, llama_model_meta_key_str(LLAMA_MODEL_META_KEY_SAMPLING_TOP_K)), (float) sp.top_k);
    sp.min_p = number(meta(g_model, llama_model_meta_key_str(LLAMA_MODEL_META_KEY_SAMPLING_MIN_P)), sp.min_p);
    return sp;
}

void forget_context() {
    if (g_ctx != nullptr) {
        llama_memory_clear(llama_get_memory(g_ctx), true);
    }
    g_cached.clear();
    g_kept.clear();
}

// Keeps the state the context is in now, after `at` tokens, as a point to come back to. turn: this is the end
// of a message of the user's.
void keep_state(size_t at, bool turn) {
    try {
        const size_t size = llama_state_seq_get_size_ext(g_ctx, 0, KEPT);
        if (size == 0) {
            return;
        }
        if (!turn) { // a tool's result takes the place of the one before it
            g_kept.erase(std::remove_if(g_kept.begin(), g_kept.end(), [](const kept_state & k) { return !k.turn; }), g_kept.end());
        }
        auto held = [] {
            size_t sum = 0;
            for (const auto & k : g_kept) {
                sum += k.data.size();
            }
            return sum;
        };
        while (!g_kept.empty() && (g_kept.size() >= KEPT_MAX || held() + size > KEPT_BYTES)) {
            g_kept.erase(g_kept.begin());
        }
        kept_state now;
        now.at   = at;
        now.turn = turn;
        now.data.resize(size);
        if (llama_state_seq_get_data_ext(g_ctx, now.data.data(), size, 0, KEPT) == size) {
            g_kept.push_back(std::move(now));
        }
    } catch (const std::exception &) {
        // not enough memory for it, or the context cannot say: the next message reads more again
    }
}

// Brings the context back to the latest state that was kept at or before `limit` tokens, and forgets the states
// kept after it. Returns how many tokens the context holds then; 0 when there was none or it did not work, and
// then the context is in no known state and has to be cleared.
size_t back_to_kept(size_t limit) {
    while (!g_kept.empty() && g_kept.back().at > limit) {
        g_kept.pop_back();
    }
    if (g_kept.empty()) {
        return 0;
    }
    const kept_state & k = g_kept.back();
    try {
        if (llama_state_seq_set_data_ext(g_ctx, k.data.data(), k.data.size(), 0, KEPT) != k.data.size()) {
            return 0;
        }
    } catch (const std::exception &) {
        return 0;
    }
    return llama_memory_seq_rm(llama_get_memory(g_ctx), 0, (llama_pos) k.at, -1) ? k.at : 0;
}

// Saves a full sequence-0 snapshot right after evaluating the system + tools prefix tokens.
bool save_prefix(const llama_tokens & tokens) {
    if (tokens.empty() || g_ctx == nullptr) {
        return false;
    }
    try {
        const size_t size = llama_state_seq_get_size(g_ctx, 0);
        if (size == 0 || size > PREFIX_MAX_BYTES) {
            return false;
        }
        std::vector<uint8_t> buf(size);
        if (llama_state_seq_get_data(g_ctx, buf.data(), size, 0) != size) {
            return false;
        }
        g_prefix.tokens = tokens;
        g_prefix.data   = std::move(buf);
        return true;
    } catch (const std::exception &) {
        return false;
    }
}

// Restores g_prefix into sequence 0 when prompt begins with it and g_prefix beats keep.
size_t restore_prefix(const llama_tokens & prompt, size_t keep) {
    if (g_prefix.data.empty() || g_prefix.tokens.size() <= keep || g_prefix.tokens.size() >= prompt.size()) {
        return keep;
    }
    if (!std::equal(g_prefix.tokens.begin(), g_prefix.tokens.end(), prompt.begin())) {
        return keep;
    }
    forget_context();
    size_t got = 0;
    try {
        got = llama_state_seq_set_data(g_ctx, g_prefix.data.data(), g_prefix.data.size(), 0);
    } catch (const std::exception &) {
        got = 0;
    }
    if (got > 0) {
        g_cached = g_prefix.tokens;
        return g_prefix.tokens.size();
    }
    forget_context();
    return 0;
}

// After a step that failed. llama.cpp takes the step back out of the memory when it was only refused (1) or
// aborted (2), which a context that can forget its end allows: g_cached is still what it holds. A context that
// cannot goes back to a state that was kept. After any other failure what was read of the step may or may not
// be there, so everything goes.
void after_failed_step(int32_t ret) {
    const bool mild = ret == 1 || ret == 2;
    if (mild && g_partial) {
        return;
    }
    const size_t at = mild ? back_to_kept(g_cached.size()) : 0;
    if (at == 0) {
        forget_context();
    } else {
        g_cached.resize(at);
    }
}

// Whether `text` ends with the beginning of one of the stops: what follows decides if it is one.
bool stop_may_follow(const std::string & text, const std::vector<std::string> & stops) {
    for (const auto & stop : stops) {
        for (size_t n = std::min(text.size(), stop.empty() ? 0 : stop.size() - 1); n > 0; n--) {
            if (text.compare(text.size() - n, n, stop, 0, n) == 0) {
                return true;
            }
        }
    }
    return false;
}

// ---- threads ---------------------------------------------------------------------------------------------
//
// ggml computes with a pool of threads of its own (it is built without OpenMP, whose threads Android lets wander
// onto the small cores). The pool is told which cores its threads may run on, see cores.h.
//
// Android takes that away again whenever it moves the app between its groups of cores, to the background and
// back, say: every thread of the app may then run wherever the group allows. So before each reply the cores are
// looked at again, and before every step of one the calling thread is: when it is no longer where it was put,
// the pool is made anew.

decltype(ggml_threadpool_new) *  g_pool_new  = nullptr;
decltype(ggml_threadpool_free) * g_pool_free = nullptr;

ggml_threadpool_t g_pool = nullptr, g_pool_batch = nullptr; // g_pool_batch: null when one pool does both
// Pools that were replaced. The context's processor backend still holds the one it used last, to pause it when
// the next computation comes with another, so they are freed only after that computation.
std::vector<ggml_threadpool_t> g_retired;
core_plan                      g_plan;
int                            g_wanted_threads = 0; // what load() was asked for; 0: as many as there are fast cores

placement g_placed;
bool      g_threads_placed = false; // place_threads() has run for this context

#ifdef __linux__
cpu_set_t g_expect_decode, g_expect_batch; // the calling thread's cores while it is where it was put

cpu_set_t cores_now() {
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity(0, sizeof(set), &set) != 0) {
        CPU_ZERO(&set);
    }
    return set;
}

cpu_set_t set_of(const std::vector<int> & cores) {
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int core : cores) {
        if (core >= 0 && core < CPU_SETSIZE) {
            CPU_SET(core, &set);
        }
    }
    return set;
}

bool same(const cpu_set_t & a, const cpu_set_t & b) {
    return CPU_EQUAL(&a, &b) != 0;
}

// The cores this app may use right now: asks for all of them and looks at what it was given.
cpu_set_t cores_allowed() {
    cpu_set_t  all;
    const long n = sysconf(_SC_NPROCESSORS_CONF);
    CPU_ZERO(&all);
    for (long i = 0; i < n && i < CPU_SETSIZE; i++) {
        CPU_SET((int) i, &all);
    }
    sched_setaffinity(0, sizeof(all), &all);
    const cpu_set_t given = cores_now();
    return CPU_COUNT(&given) > 0 ? given : all;
}
#endif

void free_retired() {
    for (ggml_threadpool_t pool : g_retired) {
        g_pool_free(pool);
    }
    g_retired.clear();
}

// Puts the threads on the cores they belong on, if they are not there. The calling thread computes along with
// the pool's, so it is placed too.
void place_threads() {
    if (g_ctx == nullptr) {
        return;
    }
    const long        n_cores = std::max(1L, sysconf(_SC_NPROCESSORS_CONF));
    std::vector<bool> allowed((size_t) n_cores, true);
#ifdef __linux__
    const cpu_set_t before = cores_now();
    const cpu_set_t given  = cores_allowed();
    for (long i = 0; i < n_cores; i++) {
        allowed[(size_t) i] = i < CPU_SETSIZE && CPU_ISSET((int) i, &given);
    }
#endif
    const placement want = decide(g_plan, allowed, g_wanted_threads);
    bool            kept = g_placed == want && (g_pool != nullptr || g_pool_new == nullptr) && g_threads_placed;
#ifdef __linux__
    kept = kept && (same(before, g_expect_decode) || same(before, g_expect_batch));
    if (kept) {
        sched_setaffinity(0, sizeof(before), &before); // all is where it was put
    }
#endif
    if (kept) {
        return;
    }

    if (g_pool != nullptr) {
        g_retired.push_back(g_pool);
    }
    if (g_pool_batch != nullptr) {
        g_retired.push_back(g_pool_batch);
    }
    g_pool = g_pool_batch = nullptr;
    llama_detach_threadpool(g_ctx);
    if (g_pool_new != nullptr && g_pool_free != nullptr) {
        auto params = [](int n, const std::vector<int> & cores) {
            ggml_threadpool_params tpp = ggml_threadpool_params_default(n);
            for (int core : cores) {
                if (core >= 0 && core < GGML_MAX_N_THREADS) {
                    tpp.cpumask[core] = true; // every thread of the pool may use every core of it
                }
            }
            return tpp;
        };
        ggml_threadpool_params tpp = params(want.n_decode, want.decode);
        if (want.batch != want.decode || want.n_batch != want.n_decode) {
            ggml_threadpool_params tpb = params(want.n_batch, want.batch);
            g_pool_batch               = g_pool_new(&tpb);
            tpp.paused                 = g_pool_batch != nullptr; // the one that reads the prompt is used first
        }
        g_pool = g_pool_new(&tpp);
        if (g_pool == nullptr && g_pool_batch != nullptr) {
            g_pool_free(g_pool_batch); // never used, so nothing holds it
            g_pool_batch = nullptr;
        }
        if (g_pool != nullptr) {
            llama_attach_threadpool(g_ctx, g_pool, g_pool_batch);
        }
    }
    llama_set_n_threads(g_ctx, want.n_decode, want.n_batch);
    g_placed         = want;
    g_threads_placed = true;
#ifdef __linux__
    // ggml has put the calling thread where the pool it made last (and did not pause) is: the prompt's when
    // there are two. Without a pool the threads are made for each step and start where this one is.
    g_expect_decode = want.decode.empty() ? given : set_of(want.decode);
    g_expect_batch  = want.batch.empty() ? given : set_of(want.batch);
    if (g_pool == nullptr && !want.batch.empty()) {
        sched_setaffinity(0, sizeof(g_expect_batch), &g_expect_batch);
        g_expect_decode = g_expect_batch;
    }
#endif
    std::lock_guard<std::mutex> info(g_info);
    g_threads.n_decode     = want.n_decode;
    g_threads.n_batch      = want.n_batch;
    g_threads.pinned       = !want.decode.empty();
    g_threads.cores_decode = core_list(want.decode);
    g_threads.cores_batch  = core_list(want.batch);
}

// Whether the calling thread is still on the cores it was put on. Android answers this in well under a
// microsecond, so it can be asked before every token.
bool threads_in_place() {
#ifdef __linux__
    const cpu_set_t now = cores_now();
    return CPU_COUNT(&now) == 0 || same(now, g_expect_decode) || same(now, g_expect_batch);
#else
    return true;
#endif
}

// Reads `n` tokens into the context at positions pos0.., asking for what follows the last one when `want_next`.
int32_t read_tokens(const llama_token * tokens, int32_t n, llama_pos pos0, bool want_next) {
    if (!threads_in_place()) {
        place_threads();
    }
    llama_batch_ext_clear(g_batch);
    for (int32_t i = 0; i < n; i++) {
        const int32_t idx = llama_batch_ext_add_token(g_batch, 0, tokens[i]);
        if (idx < 0) {
            return -100 + idx;
        }
        const llama_pos pos = pos0 + i;
        llama_batch_ext_set_pos(g_batch, idx, &pos);
    }
    if (want_next) {
        llama_batch_ext_set_output_logits(g_batch, n - 1, true);
    }
    const int32_t ret = llama_process(g_ctx, LLAMA_PROCESS_TYPE_DECODE, g_batch);
    if (ret == 0 && !g_retired.empty()) {
        free_retired(); // the backend has taken up the pool that replaced them
    }
    return ret;
}

struct outcome {
    std::string text; // everything the model wrote, as text
    std::string finish = "stop", error;
    bool        too_long = false; // the prompt did not fit: the caller can leave something out and try again
    int         prompt_tokens = 0, cached_tokens = 0, completion_tokens = 0;
    double      prompt_ms = 0, gen_ms = 0;
};

// Gets the context to hold exactly `prompt`, reading only what it does not hold already. `mark`: how many of its
// tokens the next prompt of the same conversation will begin with for certain (the messages, without what the
// template puts in front of the reply), or 0 when that is not known. It is where the state is kept; `turn`: the
// last of those messages is the user's.
bool read_prompt(const llama_tokens & prompt, size_t mark, bool turn, size_t prefix_mark, outcome & out) {
    const int n_ctx = (int) llama_n_ctx(g_ctx);
    out.prompt_tokens = (int) prompt.size();
    if (prompt.empty()) {
        out.finish = "error";
        out.error  = "There is nothing to answer.";
        return false;
    }
    if ((int) prompt.size() + CTX_HEADROOM >= n_ctx) {
        out.finish   = "error";
        out.too_long = true;
        out.error    = "The conversation is longer than the model's context (" + std::to_string(prompt.size()) + " of " +
                       std::to_string(n_ctx) + " tokens).";
        return false;
    }
    size_t keep = 0;
    while (keep < g_cached.size() && keep < prompt.size() && g_cached[keep] == prompt[keep]) {
        keep++;
    }
    if (keep == prompt.size()) {
        keep--; // the last token is read again: what follows it has to be worked out
    }
    while (!g_kept.empty() && g_kept.back().at > keep) {
        g_kept.pop_back(); // kept for a conversation that has gone another way since
    }
    if (keep < g_cached.size()) {
        if (keep > 0 && g_partial && llama_memory_seq_rm(llama_get_memory(g_ctx), 0, (llama_pos) keep, -1)) {
            // the end is forgotten, the beginning stays
        } else {
            keep = g_partial ? 0 : back_to_kept(keep); // the context is as it was after that many tokens
            if (keep == 0) {
                forget_context();
            }
        }
    }
    g_cached.resize(keep);
    keep = restore_prefix(prompt, keep);
    out.cached_tokens = (int) keep;
    const bool   saving_prefix = prefix_mark > keep && prefix_mark < prompt.size();
    const bool   keeping       = !g_partial && mark > keep && mark < prompt.size();
    const size_t step          = std::max<size_t>(1, llama_n_batch(g_ctx));
    const auto   started       = std::chrono::steady_clock::now();
    for (size_t at = keep; at < prompt.size();) {
        size_t n = std::min(step, prompt.size() - at);
        if (saving_prefix && at < prefix_mark && at + n > prefix_mark) {
            n = prefix_mark - at; // this step ends at the system+tools prefix boundary
        }
        if (keeping && at < mark && at + n > mark) {
            n = mark - at; // this step ends at the mark, where the state is kept
        }
        const bool    last = at + n == prompt.size();
        const int32_t ret  = read_tokens(prompt.data() + at, (int32_t) n, (llama_pos) at, last);
        if (ret != 0) {
            after_failed_step(ret);
            out.finish = g_cancel ? "cancelled" : "error";
            if (!g_cancel) {
                out.error = ret == 1 ? "The conversation does not fit in the model's context."
                                     : "The model could not read the conversation (llama.cpp error " + std::to_string(ret) + ").";
            }
            return false;
        }
        g_cached.insert(g_cached.end(), prompt.begin() + at, prompt.begin() + at + n);
        at += n;
        if (saving_prefix && at == prefix_mark) {
            save_prefix(llama_tokens(prompt.begin(), prompt.begin() + prefix_mark));
        }
        if (keeping && at == mark) {
            keep_state(at, turn);
        }
    }
    out.prompt_ms = ms_since(started);
    return true;
}

// Reads the prompt, then writes up to max_tokens tokens. `special` says which tokens that are not text are
// passed on as text all the same (the tags a chat template's reader looks for). on_chunk gets what was written,
// in pieces that end on whole characters.
outcome run(const llama_tokens & prompt, size_t mark, bool turn, size_t prefix_mark, common_params_sampling & sp, int max_tokens,
            const std::vector<std::string> & stops,
            const std::function<void(const common_chat_input & chunk)> & on_chunk) {
    outcome out;
    if (g_cancel) {
        out.finish = "cancelled";
        return out;
    }
    place_threads(); // the app may have been in the background since the last reply
    // for stats(): the reply as it is written, and what remains of it afterwards
    struct speed_note {
        outcome & out;
        explicit speed_note(outcome & o) : out(o) {
            g_live_tokens = 0;
            g_live_us     = 0;
        }
        ~speed_note() {
            g_writing = false;
            std::lock_guard<std::mutex> info(g_info);
            g_last.prompt_tokens = out.prompt_tokens;
            g_last.read_tokens   = out.prompt_tokens - out.cached_tokens;
            g_last.read_ms       = out.prompt_ms;
            g_last.written       = out.completion_tokens;
            g_last.write_ms      = out.gen_ms;
        }
    } note(out);
    if (!read_prompt(prompt, mark, turn, prefix_mark, out)) {
        return out;
    }
    // freed on every way out, an exception from on_chunk included
    const std::unique_ptr<common_sampler, void (*)(common_sampler *)> owned(common_sampler_init(g_model, sp), common_sampler_free);
    common_sampler * sampler = owned.get();
    if (sampler == nullptr) {
        out.finish = "error";
        out.error  = "The sampler could not be set up.";
        return out;
    }
    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    const int           n_ctx = (int) llama_n_ctx(g_ctx);
    common_chat_input   pending; // written, not handed on yet: the end of it may be half a character
    const auto          started = std::chrono::steady_clock::now();
    auto                fed     = started;
    if (max_tokens <= 0) {
        max_tokens = n_ctx;
    }
    g_writing = true;
    while (true) {
        g_live_tokens = out.completion_tokens;
        g_live_us     = (int64_t) (ms_since(started) * 1000.0);
        if (g_cancel) {
            out.finish = "cancelled";
            break;
        }
        if (out.completion_tokens >= max_tokens || (int) g_cached.size() + CTX_HEADROOM >= n_ctx) {
            out.finish = "length";
            break;
        }
        llama_token token = common_sampler_sample(sampler, g_ctx, -1);
        common_sampler_accept(sampler, token, true);
        if (llama_vocab_is_eog(vocab, token)) {
            out.finish = "stop";
            break;
        }
        const std::string piece = common_token_to_piece(vocab, token, sp.preserved_tokens.count(token) > 0);
        const size_t      before = out.text.size();
        out.text += piece;
        pending.append(piece, token);
        out.completion_tokens++;

        bool stopped = false;
        for (const auto & stop : stops) {
            if (stop.empty()) {
                continue;
            }
            const size_t from = before > stop.size() ? before - stop.size() : 0;
            const size_t at   = out.text.find(stop, from);
            if (at != std::string::npos) {
                const size_t extra = out.text.size() - at; // the stop and whatever came after it are not output
                out.text.erase(at);
                pending.truncate(pending.size() > extra ? pending.size() - extra : 0);
                stopped = true;
                break;
            }
        }
        if (stopped) {
            out.finish = "stop";
            break;
        }
        const int32_t ret = read_tokens(&token, 1, (llama_pos) g_cached.size(), true);
        if (ret != 0) {
            after_failed_step(ret);
            out.finish = g_cancel ? "cancelled" : ret == 1 ? "length" : "error";
            if (out.finish == "error") {
                out.error = "The model stopped with llama.cpp error " + std::to_string(ret) + ".";
            }
            break;
        }
        g_cached.push_back(token);
        // handed on when it ends on a whole character and cannot be the beginning of a stop
        if (unfinished_utf8(pending.text) == 0 && ms_since(fed) >= FEED_EVERY_MS && !stop_may_follow(out.text, stops)) {
            on_chunk(pending);
            pending = common_chat_input();
            fed     = std::chrono::steady_clock::now();
        }
    }
    const size_t half = unfinished_utf8(pending.text);
    if (half > 0) {
        pending.truncate(pending.size() - half);
        out.text.erase(out.text.size() - std::min(half, out.text.size()));
    }
    if (!pending.empty()) {
        on_chunk(pending);
    }
    out.gen_ms = ms_since(started);
    return out;
}

common_json describe(const outcome & out) {
    common_json j = common_json::object();
    j["finish"]            = out.finish;
    j["prompt_tokens"]     = out.prompt_tokens;
    j["cached_tokens"]     = out.cached_tokens;
    j["completion_tokens"] = out.completion_tokens;
    j["prompt_ms"]         = out.prompt_ms;
    j["gen_ms"]            = out.gen_ms;
    j["tok_s"]             = out.gen_ms > 0 ? out.completion_tokens * 1000.0 / out.gen_ms : 0.0;
    j["n_ctx"]             = g_ctx != nullptr ? (int) llama_n_ctx(g_ctx) : 0;
    if (!out.error.empty()) {
        j["error"] = out.error;
    }
    if (out.too_long) {
        j["too_long"] = true;
    }
    return j;
}

// A metadata value of any length (meta() above stops at 511 characters, and a chat template is longer).
std::string meta_long(const llama_model * model, const char * key) {
    const int32_t n = llama_model_meta_val_str(model, key, nullptr, 0);
    if (n <= 0) {
        return "";
    }
    std::string out((size_t) n, '\0');
    llama_model_meta_val_str(model, key, out.data(), out.size() + 1);
    return out;
}

// Liquid AI's fixed LFM2.5 chat template (Hugging Face LiquidAI/LFM2.5-1.2B-Instruct, commit df58c17, without
// the {% generation %} markers), with two changes: a tool given in the OpenAI shape
// {"type": "function", "function": {...}} is written as the {...} inside it, the shape LFM2.5 was trained on,
// and a tool call whose arguments arrive as a JSON string is written as it is instead of raising an error.
// It adds no system text of its own: without a system message and without tools, no system turn is written.
constexpr const char * LFM25_FIXED_TEMPLATE = R"LFM25({{- bos_token -}}
{%- set preserve_thinking = preserve_thinking | default(keep_past_thinking | default(false)) -%}

{%- macro format_arg_value(arg_value) -%}
    {%- if arg_value is string -%}
        {{- "'" + (arg_value | replace("\\", "\\\\") | replace("'", "\\'") | replace("\n", "\\n") | replace("\r", "\\r")) + "'" -}}
    {%- elif arg_value is mapping or arg_value is iterable -%}
        {{- arg_value | tojson -}}
    {%- else -%}
        {{- arg_value | string -}}
    {%- endif -%}
{%- endmacro -%}

{%- macro parse_content(content) -%}
    {%- if content is string -%}
        {{- content -}}
    {%- elif content is mapping -%}
        {{- content | tojson -}}
    {%- elif content is iterable -%}
        {%- set _ns = namespace(result="") -%}
        {%- for item in content -%}
            {%- if item is string -%}
                {%- set _ns.result = _ns.result + item -%}
            {%- elif item is mapping and item.get("type") == "image" -%}
                {%- set _ns.result = _ns.result + "<image>" -%}
            {%- elif item is mapping and item.get("type") == "text" -%}
                {%- set _ns.result = _ns.result + ((item.get("text") or "") | string) -%}
            {%- else -%}
                {%- set _ns.result = _ns.result + (item | tojson) -%}
            {%- endif -%}
        {%- endfor -%}
        {{- _ns.result -}}
    {%- endif -%}
{%- endmacro -%}

{%- macro render_tool_calls(tool_calls) -%}
    {%- set tool_calls_ns = namespace(tool_calls=[]) -%}
    {%- for tool_call in tool_calls -%}
        {%- set func = tool_call["function"] if "function" in tool_call else tool_call -%}
        {%- set func_name = func["name"] -%}
        {%- set func_args = func.get("arguments") -%}
        {%- set args_ns = namespace(arg_strings=[]) -%}
        {%- if func_args is mapping -%}
            {%- for arg_name, arg_value in func_args.items() -%}
                {%- set args_ns.arg_strings = args_ns.arg_strings + [arg_name + "=" + format_arg_value(arg_value)] -%}
            {%- endfor -%}
        {%- elif func_args is string and (func_args | trim) not in ["", "{}", "null"] -%}
            {#- a JSON-encoded argument string that was not parsed for us: written as it is -#}
            {%- set args_ns.arg_strings = args_ns.arg_strings + [func_args | trim] -%}
        {%- endif -%}
        {%- set tool_calls_ns.tool_calls = tool_calls_ns.tool_calls + [func_name + "(" + (args_ns.arg_strings | join(", ")) + ")"] -%}
    {%- endfor -%}
    {{- "<|tool_call_start|>[" + (tool_calls_ns.tool_calls | join(", ")) + "]<|tool_call_end|>" -}}
{%- endmacro -%}

{%- set ns = namespace(system_prompt="", last_assistant_index=-1) -%}
{%- if messages and messages[0]["role"] == "system" -%}
    {%- if messages[0].get("content") -%}
        {%- set ns.system_prompt = parse_content(messages[0]["content"]) -%}
    {%- endif -%}
    {%- set messages = messages[1:] -%}
{%- endif -%}
{%- if tools -%}
    {%- set ns.system_prompt = ns.system_prompt + ("\n" if ns.system_prompt else "") + "List of tools: [" -%}
    {%- for tool in tools -%}
        {%- if tool is mapping and "function" in tool and tool["function"] is mapping and "name" not in tool -%}
            {%- set tool = tool["function"] -%}
        {%- endif -%}
        {%- if tool is not string -%}
            {%- set tool = tool | tojson -%}
        {%- endif -%}
        {%- set ns.system_prompt = ns.system_prompt + tool -%}
        {%- if not loop.last -%}
            {%- set ns.system_prompt = ns.system_prompt + ", " -%}
        {%- endif -%}
    {%- endfor -%}
    {%- set ns.system_prompt = ns.system_prompt + "]" -%}
{%- endif -%}
{%- if ns.system_prompt -%}
    {{- "<|im_start|>system\n" + ns.system_prompt + "<|im_end|>\n" -}}
{%- endif -%}
{%- for message in messages -%}
    {%- if message["role"] == "assistant" -%}
        {%- set ns.last_assistant_index = loop.index0 -%}
    {%- endif -%}
{%- endfor -%}
{%- for message in messages -%}
    {{- "<|im_start|>" + message.role + "\n" -}}
    {%- if message.role == "assistant" -%}
        
        {%- set keep_thinking = preserve_thinking or loop.index0 == ns.last_assistant_index -%}
        {%- set thinking = message.thinking or message.reasoning or message.reasoning_content -%}
        {%- set thinking = thinking if thinking is string else "" -%}
        {%- if thinking and keep_thinking -%}
            {{- "<think>" + thinking + "</think>" -}}
        {%- endif -%}
        {%- set _cfm_tag = "CONTINUE_FINAL_MESSAGE_TAG " -%}
        {%- set _has_cfm = false -%}
        {%- set content = "" -%}
        {%- if message.get("content") -%}
            {%- set content = parse_content(message.content) -%}
        {%- endif -%}
        {%- if not keep_thinking and "</think>" in content -%}
            {%- set content = content.split("</think>")[-1] | trim -%}
        {%- endif -%}
        {%- if content.endswith(_cfm_tag) -%}
            {%- set _has_cfm = true -%}
            {%- set _trunc_len = (content | length) - (_cfm_tag | length) -%}
            {%- set content = content[:_trunc_len] -%}
        {%- endif -%}
        {{- content -}}
        {%- if message.tool_calls -%}
            {{- render_tool_calls(message.tool_calls) -}}
        {%- endif -%}
        {%- if _has_cfm -%}
            {{- _cfm_tag -}}
        {%- endif -%}
        {{- "<|im_end|>\n" -}}
        
    {%- else %}
        {%- if message.get("content") -%}
            {{- parse_content(message["content"]) -}}
        {%- endif -%}
        {{- "<|im_end|>\n" -}}
    {%- endif %}
{%- endfor -%}
{%- if add_generation_prompt -%}
    {{- "<|im_start|>assistant\n" -}}
{%- endif -%}
)LFM25";

// The chat template to use in place of the one stored in the model file, or "" to use the stored one as it is.
// Only the old LFM2.5 template that the LFM2.5 1.2B GGUF files carry is replaced: it writes "List of tools: "
// without LFM2's <|tool_list_start|> markers (the marker strings are tokens of the vocabulary, not text of
// the template), and it never reads assistant tool_calls, so the model's own earlier
// calls are missing from the conversation it reads back. A template that already writes tool_calls (LFM2.5
// 8B-A1B, VL, a fixed 1.2B file), LFM2, LFM3, Qwen, Ling and every other template are left untouched.
std::string lfm25_template_fix(const std::string & tmpl) {
    const auto has = [&](const char * part) { return tmpl.find(part) != std::string::npos; };
    const bool lfm25 = has("List of tools: ") && !has("<|tool_list_start|>") &&
                       !has("<additional_tools>");
    const bool drops_calls = !has("tool_calls");
    if (lfm25 && drops_calls) {
        return LFM25_FIXED_TEMPLATE;
    }
    return "";
}

std::string failed(const std::string & why) {
    common_json j = common_json::object();
    j["finish"] = "error";
    j["error"]  = why;
    return j.dump_safe();
}

common_chat_templates_inputs chat_inputs(const std::string & messages, const std::string & tools, bool enable_thinking) {
    common_chat_templates_inputs inputs;
    inputs.messages = common_chat_msgs_parse_oaicompat(common_json::parse(messages));
    if (!tools.empty()) {
        inputs.tools = common_chat_tools_parse_oaicompat(common_json::parse(tools));
    }
    inputs.use_jinja             = true;
    inputs.add_generation_prompt = true;
    inputs.enable_thinking       = enable_thinking && g_facts.thinking;
    inputs.reasoning_format      = COMMON_REASONING_FORMAT_DEEPSEEK; // thinking comes back apart from the answer
    return inputs;
}

// The rendered template as tokens. What came from a message is tokenized as plain text, so that words in it
// that look like the template's own markers stay words.
llama_tokens prompt_tokens(const common_chat_prompt & prompt) {
    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    llama_tokens        tokens;
    if (llama_vocab_get_add_bos(vocab)) {
        tokens.push_back(llama_vocab_bos(vocab));
    }
    for (const auto & part : prompt.parts) {
        const auto more = common_tokenize(vocab, part.text, /* add_special */ false, /* parse_special */ !part.is_input());
        tokens.insert(tokens.end(), more.begin(), more.end());
    }
    return tokens;
}

// Exact token prefix before the first user message's content (BOS + system prompt + tools + user header),
// computed via two sentinel user messages through the exact same template and tokenization path as chat().
llama_tokens prefix_tokens(const std::string & system, const std::string & tools, bool enable_thinking) {
    common_chat_templates_inputs a;
    if (!system.empty()) {
        common_chat_msg sys;
        sys.role    = "system";
        sys.content = system;
        a.messages.push_back(std::move(sys));
    }
    common_chat_msg user;
    user.role    = "user";
    user.content = "A";
    a.messages.push_back(std::move(user));
    if (!tools.empty()) {
        a.tools = common_chat_tools_parse_oaicompat(common_json::parse(tools));
    }
    a.use_jinja             = true;
    a.add_generation_prompt = true;
    a.enable_thinking       = enable_thinking && g_facts.thinking;
    a.reasoning_format      = COMMON_REASONING_FORMAT_DEEPSEEK;

    common_chat_templates_inputs b = a;
    b.messages.back().content      = "Z";

    const llama_tokens ta = prompt_tokens(common_chat_templates_apply(g_tmpls.get(), a).prompt);
    const llama_tokens tb = prompt_tokens(common_chat_templates_apply(g_tmpls.get(), b).prompt);
    size_t             n  = 0;
    while (n < ta.size() && n < tb.size() && ta[n] == tb[n]) {
        n++;
    }
    return llama_tokens(ta.begin(), ta.begin() + n);
}

void unload_locked() {
    g_tmpls.reset();
    if (g_batch != nullptr) {
        llama_batch_ext_free(g_batch);
        g_batch = nullptr;
    }
    if (g_ctx != nullptr) {
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
    // after the context, whose backend held one of them
    if (g_pool_free != nullptr) {
        g_pool_free(g_pool);
        g_pool_free(g_pool_batch);
        free_retired();
    }
    g_pool = g_pool_batch = nullptr;
    g_retired.clear();
    g_placed         = placement();
    g_threads_placed = false;
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
    g_cached.clear();
    g_kept.clear();
    g_kept.shrink_to_fit();
    g_prefix.tokens.clear();
    g_prefix.tokens.shrink_to_fit();
    g_prefix.data.clear();
    g_prefix.data.shrink_to_fit();
    std::lock_guard<std::mutex> lock(g_info);
    g_facts   = facts();
    g_threads = thread_facts();
    g_last    = speed_facts();
}

// The file the processor code in use was loaded from: on a phone one of libggml-cpu-android_*.so, picked by
// what the processor can do. "" where the code is part of the program itself.
std::string backend_file() {
#ifdef __linux__
    Dl_info where;
    if (g_pool_new != nullptr && dladdr((void *) g_pool_new, &where) != 0 && where.dli_fname != nullptr) {
        const std::string path = where.dli_fname;
        const std::string name = path.substr(path.find_last_of('/') == std::string::npos ? 0 : path.find_last_of('/') + 1);
        if (name.find("ggml-cpu") != std::string::npos) {
            return name;
        }
    }
#endif
    return "";
}

} // namespace

void init(const std::string & backend_dir) {
    static std::once_flag once;
    std::call_once(once, [&backend_dir] {
        llama_log_set(on_log, nullptr);
        common_log_set_verbosity_thold(-1); // the common library's own log would go to a terminal that is not there
        if (backend_dir.empty()) {
            ggml_backend_load_all();
        } else {
            ggml_backend_load_all_from_path(backend_dir.c_str());
        }
        llama_backend_init();
        // the pool of threads is the processor backend's, which on a phone is a library picked at run time
        if (ggml_backend_dev_t cpu = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU)) {
            ggml_backend_reg_t reg = ggml_backend_dev_backend_reg(cpu);
            g_pool_new  = (decltype(g_pool_new)) ggml_backend_reg_get_proc_address(reg, "ggml_threadpool_new");
            g_pool_free = (decltype(g_pool_free)) ggml_backend_reg_get_proc_address(reg, "ggml_threadpool_free");
            if (g_pool_new == nullptr || g_pool_free == nullptr) {
                g_pool_new  = nullptr;
                g_pool_free = nullptr;
            }
        }
        g_plan = read_cores();
    });
}

std::string load(const std::string & path, int n_ctx, int n_threads) {
    std::lock_guard<std::mutex> lock(g_run);
    busy_guard                  busy;
    unload_locked();
    if (g_cancel) {
        return "Stopped."; // asked to stop before it began, see cancel()
    }
    {
        std::lock_guard<std::mutex> info(g_info);
        g_last_error.clear();
    }
    auto why = [](const std::string & what) {
        std::lock_guard<std::mutex> info(g_info);
        return g_last_error.empty() ? what : what + " (" + g_last_error + ")";
    };

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers       = 0;
    // Mapped: what is used from the file as it is stays the file's own pages, which Android can drop and read
    // again. That is not all of it: llama.cpp repacks the 4-bit matrices of a Q4_K file into memory of its own
    // for the processor's faster kernels (i8mm, dot product), KleidiAI does the same with others (6-bit ones
    // become 8-bit), and those pages are the app's, like the context.
    mp.load_mode         = LLAMA_LOAD_MODE_MMAP;
    mp.progress_callback = [](float /* progress */, void * /* user */) { return !g_cancel.load(); };
    g_model              = llama_model_load_from_file(path.c_str(), mp);
    if (g_model == nullptr) {
        return g_cancel ? "Stopped." : why("The model file could not be loaded.");
    }

    const int trained = llama_model_n_ctx_train(g_model);
    if (n_ctx <= 0) {
        n_ctx = DEFAULT_CTX;
    }
    if (trained > 0 && n_ctx > trained) {
        n_ctx = trained;
    }
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx                = (uint32_t) n_ctx;
    cp.n_batch              = (uint32_t) std::min(n_ctx, BATCH);
    cp.n_ubatch             = cp.n_batch;
    cp.n_seq_max            = 1;
    cp.n_threads            = 1; // place_threads() says how many, below
    cp.n_threads_batch      = 1;
    cp.no_perf              = true;
    cp.abort_callback       = abort_wanted;
    // What the attention layers remember of the conversation is kept in 8 bits a number instead of 16: half the
    // memory, and half as much to read for every token. llama.cpp needs its "flash attention" path for that and
    // turns it on. A model whose attention does not divide into blocks of 32 cannot have it: 16 bits then.
    cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
    cp.type_k          = GGML_TYPE_Q8_0;
    cp.type_v          = GGML_TYPE_Q8_0;
    std::string kv     = "q8_0";
    g_ctx              = llama_init_from_model(g_model, cp);
    if (g_ctx == nullptr && !g_cancel) {
        {
            std::lock_guard<std::mutex> info(g_info);
            g_last_error.clear();
        }
        cp.type_k = GGML_TYPE_F16;
        cp.type_v = GGML_TYPE_F16;
        kv        = "f16";
        g_ctx     = llama_init_from_model(g_model, cp);
    }
    if (g_ctx == nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
        return why("There is not enough memory for a context of " + std::to_string(n_ctx) + " tokens.");
    }
    g_wanted_threads = n_threads > 0 ? n_threads : 0;
    place_threads();
    g_batch   = llama_batch_ext_init(g_ctx);
    g_partial = common_context_can_seq_rm(g_ctx) == COMMON_CONTEXT_SEQ_RM_TYPE_PART; // tried by reading two tokens
    if (g_cancel) {
        unload_locked(); // stopped while that was tried: its answer cannot be trusted
        return "Stopped.";
    }

    facts now;
    try {
        g_tmpls          = common_chat_templates_init(g_model, lfm25_template_fix(meta_long(g_model, "tokenizer.chat_template")));
        now.has_template = common_chat_templates_was_explicit(g_tmpls.get());
        now.thinking     = common_chat_templates_support_enable_thinking(g_tmpls.get());
    } catch (const std::exception & e) {
        const std::string what = e.what();
        unload_locked();
        return "The chat template in the model file could not be read: " + what;
    }
    now.loaded      = true;
    now.path        = path;
    now.name        = meta(g_model, "general.name");
    now.n_ctx       = (int) llama_n_ctx(g_ctx);
    now.n_ctx_train = trained;
    now.kv          = kv;
    now.extra_bufts = mp.use_extra_bufts;
    now.size        = llama_model_size(g_model);
    now.n_params    = llama_model_n_params(g_model);
    now.system      = llama_print_system_info(); // taken here, under the lock: it writes into one shared buffer
    if (now.name.empty()) {
        char desc[256] = {0};
        llama_model_desc(g_model, desc, sizeof(desc));
        now.name = desc;
    }
    std::lock_guard<std::mutex> info(g_info);
    g_facts = now;
    return "";
}

void unload() {
    g_cancel = true; // whatever is running makes way first
    std::lock_guard<std::mutex> lock(g_run);
    unload_locked();
    g_cancel = false;
}

bool is_loaded() {
    std::lock_guard<std::mutex> info(g_info);
    return g_facts.loaded;
}

bool is_busy() {
    return g_busy.load() || g_warming.load();
}

std::string stats() {
    facts        now;
    thread_facts threads;
    speed_facts  last;
    {
        std::lock_guard<std::mutex> info(g_info);
        now     = g_facts;
        threads = g_threads;
        last    = g_last;
    }
    long pages = 0, resident = 0;
    if (FILE * f = fopen("/proc/self/statm", "r")) {
        if (fscanf(f, "%ld %ld", &pages, &resident) != 2) {
            resident = 0;
        }
        fclose(f);
    }
    common_json j = common_json::object();
    j["loaded"]      = now.loaded;
    j["busy"]        = g_busy.load();
    j["name"]        = now.name;
    j["path"]        = now.path;
    j["n_ctx"]       = now.n_ctx;
    j["n_ctx_train"] = now.n_ctx_train;
    j["n_threads"]   = threads.n_decode;
    j["size_bytes"]  = (int64_t) now.size;
    j["n_params"]    = (int64_t) now.n_params;
    j["rss_bytes"]   = (int64_t) resident * (int64_t) sysconf(_SC_PAGESIZE);
    j["template"]    = now.has_template;
    j["thinking"]    = now.thinking;
    j["system"]      = now.system;

    // how it computes: nothing of this leaves the phone, it is for the app's own "On this phone" section
    j["backend_lib"]     = now.loaded ? backend_file() : "";
    j["thread_pool"]     = g_pool_new != nullptr; // false: ggml makes its threads anew for every step, which is slow
    j["kleidiai"]        = now.system.find("KLEIDIAI = 1") != std::string::npos;
    j["openmp"]          = now.system.find("OPENMP = 1") != std::string::npos;
    j["n_threads_batch"] = threads.n_batch;
    j["pinned"]          = threads.pinned;
    j["cores"]           = threads.cores_decode;
    j["cores_batch"]     = threads.cores_batch;
    j["kv_type"]         = now.kv;
    j["extra_bufts"]     = now.extra_bufts;
    common_json clusters = common_json::array(); // the cores by their top speed: [{"cores": "0-3", "speed": 1950000}]
    for (size_t i = 0; i < g_plan.order.size();) {
        std::vector<int> group;
        const long       speed = g_plan.speed[(size_t) g_plan.order[i]];
        for (; i < g_plan.order.size() && g_plan.speed[(size_t) g_plan.order[i]] == speed; i++) {
            group.push_back(g_plan.order[i]);
        }
        clusters.push_back({{"cores", core_list(group)}, {"speed", (int64_t) speed}});
    }
    j["clusters"]    = clusters;
    j["clusters_by"] = g_plan.by;

    const bool    writing = g_writing.load();
    const int     tokens  = g_live_tokens.load();
    const int64_t us      = g_live_us.load();
    j["writing"]          = writing;
    j["live_tokens"]      = writing ? tokens : 0;
    j["live_tok_s"]       = writing && us > 0 ? tokens * 1e6 / (double) us : 0.0;
    j["last_tokens"]      = last.written;
    j["last_tok_s"]       = last.write_ms > 0 ? last.written * 1000.0 / last.write_ms : 0.0;
    j["last_read_tokens"] = last.read_tokens;
    j["last_read_tok_s"]  = last.read_ms > 0 ? last.read_tokens * 1000.0 / last.read_ms : 0.0;
    return j.dump_safe();
}

std::string generate(const std::string & prompt, float temp, float top_p, int max_tokens, const token_fn & on_token) {
    std::lock_guard<std::mutex> lock(g_run);
    if (g_ctx == nullptr) {
        return failed("No model is loaded.");
    }
    busy_guard busy;
    try {
        const llama_vocab *    vocab  = llama_model_get_vocab(g_model);
        const llama_tokens     tokens = common_tokenize(vocab, prompt, /* add_special */ true, /* parse_special */ true);
        common_params_sampling sp     = sampling(temp, top_p);
        const outcome          out    = run(tokens, 0, false, 0, sp, max_tokens, {}, [&](const common_chat_input & chunk) {
            if (on_token) {
                on_token(chunk.text);
            }
        });
        common_json j = describe(out);
        j["text"]     = out.text;
        return j.dump_safe();
    } catch (const std::exception & e) {
        forget_context();
        return failed(e.what());
    }
}

std::string chat(const std::string & messages, const std::string & tools, bool enable_thinking,
                 float temp, float top_p, int max_tokens, const delta_fn & on_delta) {
    std::lock_guard<std::mutex> lock(g_run);
    if (g_ctx == nullptr) {
        return failed("No model is loaded.");
    }
    busy_guard busy;
    try {
        const llama_vocab *    vocab  = llama_model_get_vocab(g_model);
        const auto             inputs = chat_inputs(messages, tools, enable_thinking);
        const bool             turn   = !inputs.messages.empty() && inputs.messages.back().role == "user";
        common_chat_session    session(g_tmpls.get(), vocab, inputs);
        common_params_sampling sp = sampling(temp, top_p);
        session.apply_sampling(sp);
        // As llama.cpp's server sets it up: the sampler follows where the thinking begins and ends, so that the
        // grammar of a tool call cannot take hold in the middle of a thought. No limit is put on the thinking.
        if (!session.thinking_end_tags().empty()) {
            sp.reasoning_budget_start = common_tokenize(vocab, session.thinking_start_tag(), false, true);
            sp.reasoning_budget_end.clear();
            for (const auto & tag : session.thinking_end_tags()) {
                if (!tag.empty()) {
                    sp.reasoning_budget_end.push_back(common_tokenize(vocab, tag, false, true));
                }
            }
            if (!sp.reasoning_budget_end.empty()) {
                sp.reasoning_budget_forced = sp.reasoning_budget_end.front();
            }
        }

        // What the caller has been told so far. Thinking and answer only ever grow; anything else (a reading of
        // the output that changed its mind) is not passed on as a piece, and the result carries the final text.
        common_chat_msg shown;
        shown.role = "assistant";
        auto tell  = [&](const common_chat_msg & now) {
            auto grown = [&](int kind, const std::string & was, const std::string & is) {
                if (on_delta && is.size() > was.size() && is.compare(0, was.size(), was) == 0) {
                    on_delta(kind, is.substr(was.size()));
                }
            };
            grown(DELTA_REASONING, shown.reasoning_content, now.reasoning_content);
            grown(DELTA_CONTENT, shown.content, now.content);
            shown = now;
        };
        // output that cannot be read yet as the template's format (half a tool call, say) is no reason to stop
        // writing: the pieces that can be read later bring the caller up to date
        auto feed = [&](const common_chat_input & chunk) {
            try {
                tell(session.feed(chunk));
            } catch (const std::exception &) {
            }
        };
        // the conversation's messages end where the template's opening of the reply begins
        const llama_tokens prompt  = prompt_tokens(session.prompt());
        const size_t       opening = common_tokenize(vocab, session.generation_prompt(), false, true).size();
        const size_t       mark    = opening < prompt.size() ? prompt.size() - opening : 0;

        // If no RAM prefix checkpoint matches this prompt yet (e.g., first message arrived before warm() ran
        // or tools/instructions changed), snapshot at the exact system+tools prefix boundary during prefill.
        size_t prefix_mark = 0;
        const bool have_prefix = !g_prefix.data.empty() && g_prefix.tokens.size() < prompt.size() &&
                                 std::equal(g_prefix.tokens.begin(), g_prefix.tokens.end(), prompt.begin());
        if (!have_prefix && !inputs.messages.empty()) {
            const std::string  sys  = inputs.messages.front().role == "system" ? inputs.messages.front().content : "";
            const llama_tokens pref = prefix_tokens(sys, tools, enable_thinking);
            if (!pref.empty() && pref.size() < prompt.size() && std::equal(pref.begin(), pref.end(), prompt.begin())) {
                prefix_mark = pref.size();
            }
        }

        common_chat_input last; // the final piece is given to finish(), which reads the output as a whole
        bool              have_last = false;
        const outcome     out = run(prompt, mark, turn, prefix_mark, sp, max_tokens, session.additional_stops(),
                                    [&](const common_chat_input & chunk) {
                                        if (have_last) {
                                            feed(last);
                                        }
                                        last      = chunk;
                                        have_last = true;
                                    });
        if (have_last) {
            feed(last);
        }
        common_chat_msg msg = shown;
        if (out.finish == "stop") {
            try {
                msg = session.finish(common_chat_input());
            } catch (const std::exception &) {
                // the output does not end the way the template's format says (a tool call cut short, say):
                // what could be read of it stands
                msg = shown;
            }
        } else {
            msg.tool_calls.clear(); // a call that was not written to its end is no call
        }
        tell(msg);

        common_json j  = describe(out);
        j["content"]   = msg.content;
        j["reasoning"] = msg.reasoning_content;
        common_json calls = common_json::array();
        for (const auto & call : msg.tool_calls) {
            calls.push_back({{"id", call.id}, {"name", call.name}, {"arguments", call.arguments}});
        }
        if (calls.size() > 0 && out.finish == "stop") {
            j["finish"] = "tool_calls";
        }
        j["tool_calls"] = calls;
        return j.dump_safe();
    } catch (const std::exception & e) {
        forget_context();
        return failed(e.what());
    }
}

std::string apply_template(const std::string & messages, const std::string & tools, bool enable_thinking) {
    std::lock_guard<std::mutex> lock(g_run);
    if (g_model == nullptr || !g_tmpls) {
        return failed("No model is loaded.");
    }
    try {
        const common_chat_params applied = common_chat_templates_apply(g_tmpls.get(), chat_inputs(messages, tools, enable_thinking));
        common_json j = common_json::object();
        j["prompt"]   = applied.prompt.str();
        j["tokens"]   = (int) prompt_tokens(applied.prompt).size();
        return j.dump_safe();
    } catch (const std::exception & e) {
        return failed(e.what());
    }
}

std::string warm(const std::string & system, const std::string & tools, bool enable_thinking) {
    std::unique_lock<std::mutex> lock(g_run, std::try_to_lock);
    if (!lock.owns_lock()) {
        common_json j = common_json::object();
        j["ok"]       = false;
        j["busy"]     = true;
        return j.dump_safe();
    }
    if (g_ctx == nullptr || !g_tmpls) {
        return failed("No model is loaded.");
    }
    g_warm_at.store(g_warm_seq.load());
    warm_guard warming;
    if (warm_aborted()) {
        common_json j = common_json::object();
        j["ok"]        = false;
        j["cancelled"] = true;
        return j.dump_safe();
    }
    try {
        const auto         started = std::chrono::steady_clock::now();
        const llama_tokens prefix  = prefix_tokens(system, tools, enable_thinking);
        const int          n_ctx   = (int) llama_n_ctx(g_ctx);
        if (prefix.empty()) {
            common_json j    = common_json::object();
            j["ok"]          = true;
            j["tokens"]      = 0;
            j["cached"]      = 0;
            j["saved"]       = false;
            j["state_bytes"] = 0;
            j["ms"]          = ms_since(started);
            return j.dump_safe();
        }
        if ((int) prefix.size() + CTX_HEADROOM >= n_ctx) {
            common_json j = common_json::object();
            j["ok"]       = false;
            j["too_long"] = true;
            return j.dump_safe();
        }
        if (g_prefix.tokens == prefix && !g_prefix.data.empty()) {
            common_json j    = common_json::object();
            j["ok"]          = true;
            j["tokens"]      = (int) prefix.size();
            j["cached"]      = (int) prefix.size();
            j["saved"]       = true;
            j["state_bytes"] = (int64_t) g_prefix.data.size();
            j["ms"]          = ms_since(started);
            return j.dump_safe();
        }

        size_t keep = 0;
        while (keep < g_cached.size() && keep < prefix.size() && g_cached[keep] == prefix[keep]) {
            keep++;
        }
        while (!g_kept.empty() && g_kept.back().at > keep) {
            g_kept.pop_back();
        }
        if (keep < g_cached.size()) {
            if (keep > 0 && g_partial && llama_memory_seq_rm(llama_get_memory(g_ctx), 0, (llama_pos) keep, -1)) {
                // kept
            } else {
                keep = g_partial ? 0 : back_to_kept(keep);
                if (keep == 0) {
                    forget_context();
                }
            }
        }
        g_cached.resize(keep);

        const size_t step = std::max<size_t>(1, std::min<size_t>(llama_n_batch(g_ctx), WARM_BATCH));
        for (size_t at = keep; at < prefix.size();) {
            if (warm_aborted()) {
                common_json j  = common_json::object();
                j["ok"]        = false;
                j["cancelled"] = true;
                return j.dump_safe();
            }
            const size_t  n   = std::min(step, prefix.size() - at);
            const int32_t ret = read_tokens(prefix.data() + at, (int32_t) n, (llama_pos) at, false);
            if (ret != 0) {
                after_failed_step(ret);
                common_json j  = common_json::object();
                j["ok"]        = false;
                j["cancelled"] = warm_aborted();
                return j.dump_safe();
            }
            g_cached.insert(g_cached.end(), prefix.begin() + at, prefix.begin() + at + n);
            at += n;
        }
        if (warm_aborted()) {
            common_json j  = common_json::object();
            j["ok"]        = false;
            j["cancelled"] = true;
            return j.dump_safe();
        }
        const bool saved = save_prefix(prefix);
        common_json j    = common_json::object();
        j["ok"]          = true;
        j["tokens"]      = (int) prefix.size();
        j["cached"]      = (int) keep;
        j["saved"]       = saved;
        j["state_bytes"] = saved ? (int64_t) g_prefix.data.size() : (int64_t) 0;
        j["ms"]          = ms_since(started);
        return j.dump_safe();
    } catch (const std::exception & e) {
        forget_context();
        return failed(e.what());
    }
}

void cancel_warm() {
    g_warm_seq.fetch_add(1);
}

void cancel() {
    g_cancel = true;
}

void resume() {
    g_cancel = false;
}

std::string load_vocab(const std::string & path, const std::string & chat_template) {
    std::lock_guard<std::mutex> lock(g_run);
    unload_locked();
    llama_model_params mp = llama_model_default_params();
    mp.vocab_only         = true;
    g_model               = llama_model_load_from_file(path.c_str(), mp);
    if (g_model == nullptr) {
        return "The model file could not be loaded.";
    }
    try {
        // a template given by the caller is used as it is; the file's own gets the LFM2.5 fix as in load()
        g_tmpls = common_chat_templates_init(
            g_model, chat_template.empty() ? lfm25_template_fix(meta_long(g_model, "tokenizer.chat_template")) : chat_template);
    } catch (const std::exception & e) {
        const std::string what = e.what();
        unload_locked();
        return what;
    }
    std::lock_guard<std::mutex> info(g_info);
    g_facts.has_template = common_chat_templates_was_explicit(g_tmpls.get());
    g_facts.thinking     = common_chat_templates_support_enable_thinking(g_tmpls.get());
    return "";
}

std::string read_reply(const std::string & messages, const std::string & tools, bool enable_thinking, const std::string & raw) {
    std::lock_guard<std::mutex> lock(g_run);
    if (g_model == nullptr || !g_tmpls) {
        return failed("No model is loaded.");
    }
    try {
        const llama_vocab * vocab = llama_model_get_vocab(g_model);
        common_chat_session session(g_tmpls.get(), vocab, chat_inputs(messages, tools, enable_thinking));
        const common_chat_msg msg = session.finish(common_chat_input_tokenize(vocab, raw));
        common_json j  = common_json::object();
        j["content"]   = msg.content;
        j["reasoning"] = msg.reasoning_content;
        common_json calls = common_json::array();
        for (const auto & call : msg.tool_calls) {
            calls.push_back({{"id", call.id}, {"name", call.name}, {"arguments", call.arguments}});
        }
        j["tool_calls"] = calls;
        return j.dump_safe();
    } catch (const std::exception & e) {
        return failed(e.what());
    }
}

} // namespace disconnect
