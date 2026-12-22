// The model that runs on the phone itself: llama.cpp behind a handful of calls. Nothing here knows about
// Java; llama_jni.cpp is the bridge, and host_test.cpp drives the same calls on a desk machine.
//
// One model is loaded at a time, and one call that uses it runs at a time: load, unload, generate and chat
// take turns. cancel(), resume(), is_loaded() and stats() can be called from any thread at any time.
#pragma once

#include <functional>
#include <string>

namespace disconnect {

enum delta_kind {
    DELTA_CONTENT   = 0, // a piece of the answer
    DELTA_REASONING = 1, // a piece of the model's thinking
};

using token_fn = std::function<void(const std::string & piece)>;
using delta_fn = std::function<void(int kind, const std::string & text)>;

// Once, before anything else. backend_dir: the folder that holds the libggml-cpu-*.so variants (on Android the
// app's native library folder); the best one for this processor is picked. Empty: look beside the executable.
void init(const std::string & backend_dir);

// Loads a GGUF file for the CPU. n_ctx <= 0: 4096, never more than the model was trained with.
// n_threads <= 0: as many as there are fast cores, kept on those (cores.h); a number: that many, on the fastest
// cores. Returns "" when it worked, otherwise why it did not.
std::string load(const std::string & path, int n_ctx, int n_threads);

void unload();
bool is_loaded();

// Whether a load, a reply or a warm() is running right now. From any thread; does not wait. The voice asks, to
// keep off the cores the model computes on (voice.cpp).
bool is_busy();

// {"loaded", "busy", "name", "path", "n_ctx", "n_ctx_train", "size_bytes", "n_params", "rss_bytes", "template",
//  "thinking", "system"} as JSON, and how the model computes, for the app to show:
//    "backend_lib"                    the libggml-cpu-*.so that was picked for this processor ("" when built in)
//    "kleidiai", "openmp"             what that library was built with
//    "thread_pool"                    whether it lent its pool of threads (without one every step starts new threads)
//    "n_threads", "cores"             the threads that write a reply and the cores they are kept on ("4-7"; "" for none)
//    "n_threads_batch", "cores_batch" the same for reading a prompt
//    "pinned"                         whether the threads are kept on particular cores
//    "clusters", "clusters_by"        [{"cores": "0-3", "speed": 1950000}], fastest first, and what speed is
//    "kv_type"                        "q8_0" or "f16": how the attention layers' memory is stored
//    "writing", "live_tokens", "live_tok_s"                               the reply being written
//    "last_tokens", "last_tok_s", "last_read_tokens", "last_read_tok_s"   the reply before
//  Does not wait for a running generation.
std::string stats();

// Continues the text of `prompt` exactly as given: no template is applied and nothing is added to it.
// Every piece is handed to on_token as it is produced. temp < 0 or top_p <= 0: the model file's own value.
// Returns {"text", "finish": "stop" | "length" | "cancelled" | "error", "error", "prompt_tokens",
//          "cached_tokens", "completion_tokens", "prompt_ms", "gen_ms", "tok_s"} as JSON.
std::string generate(const std::string & prompt, float temp, float top_p, int max_tokens, const token_fn & on_token);

// One turn of a conversation, formatted with the chat template that is stored in the model file.
// messages: [{"role", "content", "tool_calls"?, "tool_call_id"?, "reasoning_content"?}] as in the OpenAI chat API.
// What is in that list is all the model is given: no system message is added here.
// tools: [{"type": "function", "function": {...}}] or "" for none. enable_thinking is passed to the template.
// Returns the same as generate() without "text", and with "content", "reasoning" and
// "tool_calls": [{"id", "name", "arguments"}]; "finish" is "tool_calls" when the model asked for a call.
std::string chat(const std::string & messages, const std::string & tools, bool enable_thinking,
                 float temp, float top_p, int max_tokens, const delta_fn & on_delta);

// The prompt chat() would send for these messages, and its length: {"prompt", "tokens"} or {"error"}.
std::string apply_template(const std::string & messages, const std::string & tools, bool enable_thinking);

// Pre-warms the exact system + tools prefix before the first user message and keeps a RAM snapshot of
// sequence 0 right after that prefix so every new chat skips re-reading it. Non-blocking if the engine is
// busy; cancel_warm() aborts an in-flight warm() without affecting normal cancel()/resume() state.
// Returns {"ok", "tokens", "cached", "saved", "state_bytes", "ms"} (or {"ok": false, ...}).
std::string warm(const std::string & system, const std::string & tools, bool enable_thinking);
void cancel_warm();

// Ends the load or generation in progress as soon as it can stop, and holds: a load(), generate() or chat() that
// is called afterwards gives up at once ("Stopped." / "cancelled"), until resume(). That way a stop that arrives
// just before the call it was meant for is not lost. unload() ends with the slate clean.
void cancel();

// Call before a piece of work that cancel() should be able to stop: once per reply, before its load() and its
// first chat(), not before each call.
void resume();

// For host_test: the tokenizer and chat template of a model file without its weights. apply_template() and
// read_reply() work after it, generate() and chat() do not. chat_template: a template to use in place of the
// file's (the files that hold only a tokenizer have none). Returns "" when it worked.
std::string load_vocab(const std::string & path, const std::string & chat_template = "");

// What chat() makes of `raw`, text a model wrote in answer to these messages: {"content", "reasoning",
// "tool_calls"} or {"error"}.
std::string read_reply(const std::string & messages, const std::string & tools, bool enable_thinking, const std::string & raw);

} // namespace disconnect
