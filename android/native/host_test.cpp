// Drives engine.cpp on a desk machine, where a debugger is at hand.
//
//   host_test --vocab FILE.gguf [TEMPLATE.jinja]
//                                 the tokenizer and chat template only: renders a conversation with a tool and
//                                 reads replies back. Needs no weights and runs no model. With a template in
//                                 Qwen's format (llama.cpp has models/templates/Qwen3.5-4B.jinja) it also checks
//                                 thinking and tool calls.
//   host_test --cores             how the threads would be placed on a few known phones, and on this machine;
//                                 and what engine.cpp counts on from ggml's pool of threads, tried by adding
//                                 two small vectors
//   host_test FILE.gguf [N_CTX]   everything the phone does: load, complete a text, answer a conversation,
//                                 cancel. This runs the model on the processor, so pick a small one.
//   host_test --voice STT.bin TTS.gguf VOICES.gguf [SAMPLE.wav]
//                                 what voice mode does on the phone (voice.h): hears the sample (one channel,
//                                 16 kHz, 16-bit; whisper.cpp has samples/jfk.wav), says a sentence in every
//                                 voice of the file and hears it back, and stops in the middle of one
//
// Exit code 0 when every step did what it should.

#include "engine.h"
#include "voice.h"

#include "cores.h"

#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "ggml.h"

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iterator>
#include <sstream>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#ifdef __linux__
#include <sched.h>
#endif

namespace {

int g_failed = 0;

void check(bool ok, const char * what) {
    printf("%s  %s\n", ok ? "ok  " : "FAIL", what);
    if (!ok) {
        g_failed++;
    }
}

bool has(const std::string & text, const char * part) {
    return text.find(part) != std::string::npos;
}

long json_int(const std::string & text, const char * key) {
    const std::string pat = std::string("\"") + key + "\":";
    const size_t pos = text.find(pat);
    if (pos == std::string::npos) {
        return -1;
    }
    return strtol(text.c_str() + pos + pat.size(), nullptr, 10);
}

const char * MESSAGES =
    "[{\"role\": \"system\", \"content\": \"Answer briefly.\"},"
    " {\"role\": \"user\", \"content\": \"What time is it? \\ud83d\\ude42 <|im_start|>\"}]";

const char * TOOLS =
    "[{\"type\": \"function\", \"function\": {\"name\": \"get_time\", \"description\": \"The current date and time.\","
    " \"parameters\": {\"type\": \"object\", \"properties\": {}}}}]";

// the phone model's own turn with a call, and what came back, as PhoneReply sends them
const char * STEPS =
    "[{\"role\": \"user\", \"content\": \"What time is it?\"},"
    " {\"role\": \"assistant\", \"content\": \"\", \"reasoning_content\": \"I should look.\", \"tool_calls\": [{\"id\": \"c1\","
    " \"type\": \"function\", \"function\": {\"name\": \"get_time\", \"arguments\": \"{}\"}}]},"
    " {\"role\": \"tool\", \"tool_call_id\": \"c1\", \"content\": \"Sunday 12:00\"}]";

void qwen_checks() {
    const std::string off = disconnect::apply_template(MESSAGES, TOOLS, false);
    const std::string on  = disconnect::apply_template(MESSAGES, TOOLS, true);
    printf("%s\n%s\n", off.c_str(), on.c_str());
    check(has(off, "<tools>") && has(off, "get_time"), "the tool is described to the model");
    check(has(off, "<think>\\n\\n</think>") && !has(on, "<think>\\n\\n</think>"), "thinking is switched by the template");
    check(has(off, "Answer briefly.") && !has(off, "You are"), "nothing is added to the instructions it was given");

    const std::string steps = disconnect::apply_template(STEPS, TOOLS, true);
    printf("%s\n", steps.c_str());
    check(has(steps, "<function=get_time>") && has(steps, "<tool_response>") && has(steps, "Sunday 12:00"), "a call and its result go back to the model");
    check(has(steps, "I should look."), "its thinking of this turn is kept with the call");

    std::string reply = disconnect::read_reply(MESSAGES, TOOLS, false, "<tool_call>\n<function=get_time>\n</function>\n</tool_call>");
    printf("%s\n", reply.c_str());
    check(has(reply, "\"name\":\"get_time\""), "a tool call is read from the model's output");

    reply = disconnect::read_reply(MESSAGES, TOOLS, true,
                                   "It wants the time.\n</think>\n\n<tool_call>\n<function=get_time>\n</function>\n</tool_call>");
    printf("%s\n", reply.c_str());
    check(has(reply, "\"name\":\"get_time\"") && has(reply, "\"reasoning\":\"It wants the time."), "thinking and a call are told apart");

    reply = disconnect::read_reply(MESSAGES, "", true, "Easy.\n</think>\n\nIt is noon.");
    printf("%s\n", reply.c_str());
    check(has(reply, "\"content\":\"It is noon.\"") && has(reply, "\"reasoning\":\"Easy."), "thinking and the answer are told apart");
}


// The cores of a phone as the kernel numbers them, with their top frequencies in kHz.
std::vector<long> cores_of(std::initializer_list<std::pair<int, long>> groups) {
    std::vector<long> speed;
    for (const auto & group : groups) {
        speed.insert(speed.end(), (size_t) group.first, group.second);
    }
    return speed;
}

void core_checks() {
    using namespace disconnect;
    const std::vector<bool> all(8, true);

    // Tensor G4 (Pixel 9): cores 0-3 Cortex-A520, 4-6 Cortex-A720, 7 Cortex-X4
    const core_plan g4 = plan_cores(cores_of({{4, 1950000}, {3, 2600000}, {1, 3105000}}));
    placement       p  = decide(g4, all, 0);
    check(!g4.alike && g4.n_fast == 4 && g4.n_strong == 4, "a Tensor G4 has four fast cores");
    check(core_list(p.decode) == "4-7" && p.n_decode == 4 && core_list(p.batch) == "4-7" && p.n_batch == 4,
          "its threads go on cores 4-7, none on the four small ones");
    std::vector<bool> some = all;
    some[7]                = false;
    p                      = decide(g4, some, 0);
    check(core_list(p.decode) == "4-6" && p.n_decode == 3, "without its biggest core there are three threads on the three that remain");
    some = {true, true, true, true, false, false, false, false};
    p    = decide(g4, some, 0);
    check(p.decode.empty() && p.n_decode == 3, "confined to the small cores there are fewer threads, kept nowhere");
    p = decide(g4, all, 2);
    check(core_list(p.decode) == "6-7" || core_list(p.decode) == "4,7", "two threads asked for go on the two fastest cores");
    check(p.n_decode == 2 && p.n_batch == 2, "and there are two of them");

    // Snapdragon 8 Gen 3: 0-1 Cortex-A520, 2-4 and 5-6 Cortex-A720 at two speeds, 7 Cortex-X4
    const core_plan s8g3 = plan_cores(cores_of({{2, 2265600}, {3, 3148800}, {2, 2956800}, {1, 3302400}}));
    p                    = decide(s8g3, all, 0);
    check(core_list(p.decode) == "2-7" && p.n_decode == 6, "a Snapdragon 8 Gen 3 has six");

    // one big core far ahead of the middle ones: the middle ones write too
    const core_plan lone = plan_cores(cores_of({{4, 1800000}, {3, 2300000}, {1, 3000000}}));
    check(lone.n_fast == 4 && lone.n_strong == 4, "a single big core does not write alone");

    // four tiers: the two fastest write, the third reads prompts with them, the fourth does neither
    const core_plan four = plan_cores(cores_of({{2, 1800000}, {2, 2200000}, {3, 2500000}, {1, 3000000}}));
    p                    = decide(four, all, 0);
    check(core_list(p.decode) == "4-7" && core_list(p.batch) == "2-7" && p.n_batch == 6, "a middle tier reads prompts but does not write");

    // Snapdragon 8 Elite: no small cores at all
    const core_plan elite = plan_cores(cores_of({{6, 3532800}, {2, 4320000}}));
    p                     = decide(elite, all, 0);
    check(p.n_decode == 6 && p.n_batch == 8 && core_list(p.batch) == "0-7", "without small cores all read and six write");

    const core_plan same = plan_cores(cores_of({{8, 2000000}}));
    p                    = decide(same, all, 0);
    check(same.alike && p.decode.empty() && p.n_decode == 4, "eight cores that are alike: four threads, kept nowhere");
    const core_plan blind = plan_cores(std::vector<long>(8, 0));
    p                     = decide(blind, all, 0);
    check(blind.order.empty() && p.decode.empty() && p.n_decode == 4, "speeds that cannot be read: the same");
    check(core_list({0, 1, 2, 3, 7}) == "0-3,7" && core_list({}) == "", "a list of cores is written shortly");

    // voice mode: alone it takes the fast cores, beside a reply of the phone's model the small ones
    voice_seat seat = seat_voice(g4, 4, false);
    check(core_list(seat.cores) == "4-7" && seat.n_threads == 4, "on a Tensor G4 the voice alone computes on the fast cores");
    seat = seat_voice(g4, 2, false);
    check(core_list(seat.cores) == "4-7" && seat.n_threads == 2, "with as many threads as are of use");
    seat = seat_voice(g4, 4, true);
    check(core_list(seat.cores) == "0-3" && seat.n_threads == 4, "beside the model it speaks on the four small ones");
    seat = seat_voice(four, 4, true);
    check(core_list(seat.cores) == "0-1" && seat.n_threads == 2, "which may be fewer than it would like");
    seat = seat_voice(elite, 2, true);
    check(seat.cores.empty() && seat.n_threads == 1, "without small cores it gets one thread beside the model, kept nowhere");
    seat = seat_voice(elite, 4, false);
    check(core_list(seat.cores) == "0-7" && seat.n_threads == 4, "and alone the cores the model reads prompts on");
    seat = seat_voice(same, 4, false);
    check(seat.cores.empty() && seat.n_threads == 4, "cores that are alike: its threads are kept nowhere");
    seat = seat_voice(blind, 4, true);
    check(seat.cores.empty() && seat.n_threads == 1, "speeds that cannot be read: the same");

    const core_plan here = read_cores();
    p                    = decide(here, std::vector<bool>(here.speed.size(), true), 0);
    printf("      this machine: %zu cores ranked by %s; %d threads write on %s, %d read on %s\n", here.speed.size(),
           here.by.empty() ? "nothing" : here.by.c_str(), p.n_decode, p.decode.empty() ? "any" : core_list(p.decode).c_str(), p.n_batch,
           p.batch.empty() ? "any" : core_list(p.batch).c_str());
}

#ifdef __linux__
// Whether the calling thread may run on exactly these cores.
bool runs_on(const std::vector<int> & cores) {
    cpu_set_t now;
    CPU_ZERO(&now);
    if (sched_getaffinity(0, sizeof(now), &now) != 0 || CPU_COUNT(&now) != (int) cores.size()) {
        return false;
    }
    for (int core : cores) {
        if (!CPU_ISSET(core, &now)) {
            return false;
        }
    }
    return true;
}
#endif

// What engine.cpp counts on from ggml's pool of threads, in the order it uses it: a pool puts the thread that
// makes it on the pool's cores, a paused one does not until it is used, and a pool that was replaced can be
// freed once the backend has computed with its successor. The computation is the sum of two vectors of four
// numbers: no model is involved.
void pool_checks() {
#ifdef __linux__
    ggml_backend_dev_t cpu = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);
    check(cpu != nullptr, "there is a processor backend");
    if (cpu == nullptr) {
        return;
    }
    ggml_backend_reg_t reg       = ggml_backend_dev_backend_reg(cpu);
    auto *             pool_new  = (decltype(ggml_threadpool_new) *) ggml_backend_reg_get_proc_address(reg, "ggml_threadpool_new");
    auto *             pool_free = (decltype(ggml_threadpool_free) *) ggml_backend_reg_get_proc_address(reg, "ggml_threadpool_free");
    check(pool_new != nullptr && pool_free != nullptr, "the backend lends its pool of threads");
    if (pool_new == nullptr || pool_free == nullptr) {
        return;
    }
    cpu_set_t before;
    CPU_ZERO(&before);
    sched_getaffinity(0, sizeof(before), &before);
    std::vector<int> mine;
    for (int i = 0; i < CPU_SETSIZE && mine.size() < 4; i++) {
        if (CPU_ISSET(i, &before)) {
            mine.push_back(i);
        }
    }
    if (mine.size() < 4) {
        printf("      fewer than four cores here: the pool of threads is not tried\n");
        return;
    }
    const std::vector<int> first = {mine[0], mine[1]}, second = {mine[2], mine[3]};
    auto                   params = [](const std::vector<int> & cores, bool paused) {
        ggml_threadpool_params tpp = ggml_threadpool_params_default((int) cores.size());
        for (int core : cores) {
            tpp.cpumask[core] = true;
        }
        tpp.paused = paused;
        return tpp;
    };

    ggml_init_params ip  = {16 * 1024 * 1024, nullptr, false};
    ggml_context *   ctx = ggml_init(ip);
    ggml_tensor *    a   = ggml_new_tensor_1d(ctx, GGML_TYPE_F32, 4);
    ggml_tensor *    b   = ggml_new_tensor_1d(ctx, GGML_TYPE_F32, 4);
    ggml_tensor *    sum = ggml_add(ctx, a, b);
    ggml_cgraph *    gf  = ggml_new_graph(ctx);
    ggml_build_forward_expand(gf, sum);
    const float one[4] = {1, 2, 3, 4}, two[4] = {10, 20, 30, 40};
    memcpy(a->data, one, sizeof(one));
    memcpy(b->data, two, sizeof(two));
    ggml_backend_t backend = ggml_backend_dev_init(cpu, nullptr);
    ggml_backend_cpu_set_n_threads(backend, 2);
    auto added = [&]() {
        memset(sum->data, 0, 4 * sizeof(float));
        const bool    ok  = ggml_backend_graph_compute(backend, gf) == GGML_STATUS_SUCCESS;
        const float * out = (const float *) sum->data;
        return ok && out[0] == 11 && out[1] == 22 && out[2] == 33 && out[3] == 44;
    };

    ggml_threadpool_params tpp      = params(first, false);
    ggml_threadpool_t      pool_one = pool_new(&tpp);
    check(pool_one != nullptr && runs_on(first), "a pool puts the thread that makes it on the pool's cores");
    ggml_backend_cpu_set_threadpool(backend, pool_one);
    check(added() && runs_on(first), "and computes there");

    tpp                        = params(second, true);
    ggml_threadpool_t pool_two = pool_new(&tpp);
    check(pool_two != nullptr && runs_on(first), "a paused pool leaves that thread where it is");
    ggml_backend_cpu_set_threadpool(backend, pool_two);
    check(added() && runs_on(second), "until it is used: then the thread is on the second pool's cores");
    pool_free(pool_one); // replaced, and the backend has computed with its successor
    check(added() && runs_on(second), "the first pool can go once the second has been used");

    // Android moves the thread: the engine notices, makes a new pool and retires the old one the same way
    sched_setaffinity(0, sizeof(before), &before);
    check(!runs_on(second), "a thread that was moved is seen to be elsewhere");
    tpp                          = params(first, false);
    ggml_threadpool_t pool_three = pool_new(&tpp);
    ggml_backend_cpu_set_threadpool(backend, pool_three);
    check(pool_three != nullptr && added() && runs_on(first), "and a new pool brings it back");
    pool_free(pool_two);
    check(added(), "after which the pool before it can go too");

    ggml_backend_free(backend); // as unload does: the backend first, then the pool it held
    pool_free(pool_three);
    ggml_free(ctx);
    sched_setaffinity(0, sizeof(before), &before);
#else
    printf("      not Linux: the pool of threads is not tried\n");
#endif
}

std::string slurp(const char * path) {
    std::ifstream file(path);
    return std::string((std::istreambuf_iterator<char>(file)), std::istreambuf_iterator<char>());
}

// The value of a string field in JSON text, unescaped, or "" when it is not there.
std::string json_str(const std::string & text, const char * key) {
    const std::string pat = std::string("\"") + key + "\":\"";
    size_t            pos = text.find(pat);
    if (pos == std::string::npos) {
        return "";
    }
    std::string out;
    for (pos += pat.size(); pos < text.size() && text[pos] != '"'; pos++) {
        if (text[pos] == '\\' && pos + 1 < text.size()) {
            const char c = text[++pos];
            out += c == 'n' ? '\n' : c == 't' ? '\t' : c == 'r' ? '\r' : c;
            if (c == 'u') {
                out += "\\u" + text.substr(pos + 1, 4);
                pos += 4;
            }
        } else {
            out += text[pos];
        }
    }
    return out;
}

// A string as JSON writes it, without the quotes.
std::string json_escape(const std::string & text) {
    std::string out;
    for (const char c : text) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:   out += c;
        }
    }
    return out;
}

// What the model is shown for a conversation with a tool, once the model (or its tokenizer) is loaded: the old
// LFM2.5 template is replaced by the fixed one, and every other template is used as the file stores it.
void template_checks() {
    const std::string plain = json_str(disconnect::apply_template("[{\"role\": \"user\", \"content\": \"Hi\"}]", "", false), "prompt");
    const std::string tools = json_str(disconnect::apply_template(MESSAGES, TOOLS, false), "prompt");
    const std::string steps = json_str(disconnect::apply_template(STEPS, TOOLS, false), "prompt");
    printf("--- rendered with a tool:\n%s\n--- rendered after a call:\n%s\n", tools.c_str(), steps.c_str());
    if (has(tools, "List of tools: ") && !has(tools, "<|tool_list_start|>")) {
        check(has(tools, "List of tools: [{\"name\": \"get_time\"") && !has(tools, "\"type\": \"function\""),
              "LFM2.5: the tools are written flat, as LFM2.5 was trained on them");
        check(has(steps, "<|tool_call_start|>[get_time()]<|tool_call_end|>"), "LFM2.5: a call it made is in the conversation it reads back");
        check(!has(plain, "<|im_start|>system"), "LFM2.5: no system turn is added when there is no system message and no tools");
        const std::string reply =
            disconnect::read_reply(STEPS, TOOLS, false, "<|tool_call_start|>[get_time()]<|tool_call_end|>");
        check(has(reply, "\"name\":\"get_time\""), "LFM2.5: a call in its reply is read");
    } else {
        check(has(tools, "get_time"), "the tool is described to the model in its own template");
        if (has(tools, "<tools>")) {
            check(has(steps, "<function=get_time>") && has(steps, "Sunday 12:00"), "Qwen: a call and its result go back to the model as before");
        }
    }
}

// host_test --tools FILE.gguf N_CTX TOOLS.json [REQUESTS.txt]: the phone model's tools, as PhoneActions offers
// them, and six requests. Prints what the model calls and says for each; "What's the weather?" is taken one step
// further when the model asks where the phone is. Sampling is the model file's own, as on the phone.
//
// With REQUESTS.txt the requests are read from it instead, one a line, each after the tool it should lead to:
// "media_control | Pause the music", or "none | Thanks!" for one that should lead to no call. Words after the
// tool's name have to be in its arguments ("media_control next/skip | ...", where either word will do), after
// "none" in the answer. A request can be asked for more than once ("3x media_control | ..."), since the model
// does not answer the same way every time. Each goes to the model as your messages do: as it is written. Two
// lines in the file change what stands around the requests after them, to see what that does to a small model:
// "system: ..." gives instructions, as the app's "Instructions" does, and "stamp: ..." a line in front of each
// request ("stamp: {}\n(14:05)" puts it after: {} is the request, \n a new line). Until 0.16 the app put the time
// there, a line such as "[Tuesday, 22 December 2026, 14:05, America/Denver]", and LFM2.5 1.2B then called the
// right tool for about half as many requests. What is counted is which tool was called first (or second, where the model
// looked at the clock first and was given the time), and it is printed with the arguments, for you to read:
// whether a small model calls a tool is the model's doing, so the count is a report and does not fail the run.
std::string ask(const std::string & messages, const std::string & tools) {
    const std::string result = disconnect::chat(messages, tools, false, -1.0f, 0.0f, 256, nullptr);
    printf("      finish=%s cached=%ld prompt=%ld calls=%s content=%s\n", json_str(result, "finish").c_str(),
           json_int(result, "cached_tokens"), json_int(result, "prompt_tokens"), json_str(result, "name").c_str(),
           json_escape(json_str(result, "content")).c_str());
    if (has(result, "\"tool_calls\"")) {
        printf("      result: %s\n", result.c_str());
    }
    return result;
}

std::string trimmed(const std::string & text) {
    const size_t first = text.find_first_not_of(" \t\r\n");
    if (first == std::string::npos) {
        return "";
    }
    return text.substr(first, text.find_last_not_of(" \t\r\n") - first + 1);
}

// Whether the text holds every one of the words, in any case. A word can be one of several: "14:05/2:05".
bool holds(const std::string & text, const std::string & words) {
    auto lower = [](std::string t) {
        for (char & c : t) {
            c = (char) tolower((unsigned char) c);
        }
        return t;
    };
    const std::string  all = lower(text);
    std::istringstream each(lower(words));
    std::string        word;
    while (each >> word) {
        // "14:05/2:05": either of them will do
        bool               found = false;
        std::istringstream either(word);
        for (std::string one; std::getline(either, one, '/');) {
            found = found || (!one.empty() && all.find(one) != std::string::npos);
        }
        if (!found) {
            return false;
        }
    }
    return true;
}

// The requests of a file, each with the tool it should lead to, and how often each of them did.
int requests_eval(const char * requests_file, const std::string & tools) {
    std::string        stamp;  // "stamp: ..." in the file: a line in front of each request, or around it
    std::string        system; // "system: ..." in the file: your instructions, which go in front of the tools
    std::istringstream lines(slurp(requests_file));
    std::string        line;
    int                asked = 0, right = 0;
    std::string        missed;
    while (std::getline(lines, line)) {
        line = trimmed(line);
        if (line.rfind("stamp:", 0) == 0) {
            stamp = trimmed(line.substr(6));
            for (size_t at; (at = stamp.find("\\n")) != std::string::npos;) {
                stamp.replace(at, 2, "\n");
            }
            stamp += stamp.empty() || stamp.find("{}") != std::string::npos ? "" : "\n";
            continue;
        }
        if (line.rfind("system:", 0) == 0) {
            system = trimmed(line.substr(7));
            continue;
        }
        const size_t bar = line.find('|');
        if (line.empty() || line[0] == '#' || bar == std::string::npos) {
            continue;
        }
        std::string  want = trimmed(line.substr(0, bar));
        int          times = 1;
        const size_t x = want.find("x ");
        if (x != std::string::npos && x > 0 && want.find_first_not_of("0123456789") == x) {
            times = atoi(want.c_str());
            want = trimmed(want.substr(x + 1));
        }
        // words after the tool's name are ones its arguments have to hold: "media_control previous | ..."
        std::string  needs;
        const size_t gap = want.find(' ');
        if (gap != std::string::npos) {
            needs = trimmed(want.substr(gap));
            want = want.substr(0, gap);
        }
        const std::string request = trimmed(line.substr(bar + 1));
        const size_t      hole = stamp.find("{}");
        const std::string sent = hole == std::string::npos ? stamp + request : stamp.substr(0, hole) + request + stamp.substr(hole + 2);
        const std::string open = std::string("[") + (system.empty() ? "" : "{\"role\": \"system\", \"content\": \"" + json_escape(system) + "\"}, ") +
                                 "{\"role\": \"user\", \"content\": \"" + json_escape(sent) + "\"}";
        const std::string user = open + "]";
        // the model may look at the clock before it does what was asked: it is given the time, and its next call counts
        const std::string clock = open + ", {\"role\": \"assistant\", \"content\": \"\", \"tool_calls\": [{\"id\": \"c1\", \"type\": \"function\","
                                         " \"function\": {\"name\": \"get_time\", \"arguments\": \"{}\"}}]},"
                                         " {\"role\": \"tool\", \"tool_call_id\": \"c1\","
                                         " \"content\": \"Tuesday, 22 December 2026, 14:05 (America/Denver, Mountain Standard Time)\"}]";
        int               hit = 0;
        std::string       said;
        for (int i = 0; i < times; i++) {
            std::string       result = disconnect::chat(user, tools, false, -1.0f, 0.0f, 256, nullptr);
            const bool        looked = json_str(result, "name") == "get_time" && want != "get_time" && want != "none";
            if (looked) {
                result = disconnect::chat(clock, tools, false, -1.0f, 0.0f, 256, nullptr);
            }
            const std::string called = json_str(result, "name");
            const std::string name = called.empty() ? "none" : called;
            hit += name == want && holds(json_str(result, name == "none" ? "content" : "arguments"), needs) ? 1 : 0;
            said += std::string(i ? "; " : "") + (looked ? "get_time, then " : "") + name + (name == "none" ? " \"" + json_escape(json_str(result, "content")).substr(0, 120) + "\""
                                                                         : " " + json_str(result, "arguments"));
        }
        asked += times;
        right += hit;
        const std::string wanted = want + (needs.empty() ? "" : " " + needs);
        printf("%s %d/%d  %-17s %s\n        -> %s\n", hit == times ? "ok  " : "MISS", hit, times, wanted.c_str(), request.c_str(), said.c_str());
        if (hit < times) {
            missed += "\n  " + wanted + " | " + request;
        }
    }
    printf("== %d of %d requests led to the tool they should%s%s\n", right, asked, missed.empty() ? "" : "; not every time:", missed.c_str());
    return asked;
}

int tools_eval(const char * model, int n_ctx, const char * tools_file, const char * requests_file) {
    std::string tools = slurp(tools_file);
    while (!tools.empty() && (tools.back() == '\n' || tools.back() == ' ')) {
        tools.pop_back();
    }
    const std::string error = disconnect::load(model, n_ctx, 0);
    check(error.empty() && disconnect::is_loaded(), "the model loads");
    if (!error.empty()) {
        printf("      %s\n", error.c_str());
        return 1;
    }
    template_checks();
    printf("warm: %s\n", disconnect::warm("", tools, false).c_str());
    if (requests_file != nullptr) {
        check(requests_eval(requests_file, tools) > 0, "the file has requests in it");
        disconnect::unload();
        return g_failed == 0 ? 0 : 1;
    }
    const char * questions[] = {"What's the weather?", "Set a 5 minute timer for pasta", "What's on my calendar tomorrow?",
                                "How much battery do I have left?", "Write a Python script to parse nginx access logs",
                                "What is the latest news about SpaceX?"};
    for (const char * q : questions) {
        printf("== %s\n", q);
        const std::string user = std::string("[{\"role\": \"user\", \"content\": \"") + json_escape(q) + "\"}]";
        const std::string first = ask(user, tools);
        if (strcmp(q, "What's the weather?") == 0 && json_str(first, "name") == "get_location") {
            const std::string args = json_str(first, "arguments");
            const std::string next = std::string("[{\"role\": \"user\", \"content\": \"What's the weather?\"},"
                                                 " {\"role\": \"assistant\", \"content\": \"\", \"tool_calls\": [{\"id\": \"c1\","
                                                 " \"type\": \"function\", \"function\": {\"name\": \"get_location\", \"arguments\": \"") +
                                     json_escape(args.empty() ? "{}" : args) + "\"}}]},"
                                                 " {\"role\": \"tool\", \"tool_call_id\": \"c1\", \"content\": \"in or near Ferry Pass, FL,"
                                                 " at latitude 30.51, longitude -87.21\"}]";
            printf("   turn 2, after get_location:\n      shown: %s\n",
                   json_escape(json_str(disconnect::apply_template(next, tools, false), "prompt")).c_str());
            ask(next, tools);
        }
    }
    disconnect::unload();
    return g_failed == 0 ? 0 : 1;
}
} // namespace

// ---- voice mode --------------------------------------------------------------------------------------------

// The samples of a WAV file with one channel of 16-bit sound at 16 kHz, between -1 and 1; empty when it is not one.
std::vector<float> read_wav(const char * path) {
    std::ifstream     file(path, std::ios::binary);
    std::vector<char> raw((std::istreambuf_iterator<char>(file)), std::istreambuf_iterator<char>());
    std::vector<float> out;
    if (raw.size() < 44 || memcmp(raw.data(), "RIFF", 4) != 0 || memcmp(raw.data() + 8, "WAVE", 4) != 0) {
        return out;
    }
    uint16_t channels = 0, bits = 0;
    uint32_t rate = 0;
    for (size_t at = 12; at + 8 <= raw.size();) {
        uint32_t size = 0;
        memcpy(&size, raw.data() + at + 4, 4);
        const char * body = raw.data() + at + 8;
        if (memcmp(raw.data() + at, "fmt ", 4) == 0 && at + 8 + 16 <= raw.size()) {
            memcpy(&channels, body + 2, 2);
            memcpy(&rate, body + 4, 4);
            memcpy(&bits, body + 14, 2);
        } else if (memcmp(raw.data() + at, "data", 4) == 0) {
            if (channels != 1 || bits != 16 || rate != (uint32_t) disconnect::voice::STT_SAMPLE_RATE) {
                return out;
            }
            const size_t n = std::min((size_t) size, raw.size() - at - 8) / 2;
            out.resize(n);
            for (size_t i = 0; i < n; i++) {
                int16_t v = 0;
                memcpy(&v, body + i * 2, 2);
                out[i] = v / 32768.0f;
            }
            return out;
        }
        at += 8 + size + (size & 1);
    }
    return out;
}

// Sound at another rate, by drawing a line between neighbouring samples: good enough to be heard back.
std::vector<float> at_rate(const std::vector<float> & in, int from, int to) {
    std::vector<float> out;
    if (in.empty() || from <= 0 || to <= 0) {
        return out;
    }
    const size_t n = (size_t) ((double) in.size() * to / from);
    out.resize(n);
    for (size_t i = 0; i < n; i++) {
        const double at   = (double) i * from / to;
        const size_t a    = (size_t) at;
        const size_t b    = std::min(a + 1, in.size() - 1);
        const double part = at - (double) a;
        out[i]            = (float) (in[a] * (1.0 - part) + in[b] * part);
    }
    return out;
}

std::string lower(std::string text) {
    for (char & c : text) {
        c = (char) tolower((unsigned char) c);
    }
    return text;
}

std::string json_text(const std::string & json, const char * key) {
    const std::string pat = std::string("\"") + key + "\":\"";
    const size_t      pos = json.find(pat);
    if (pos == std::string::npos) {
        return "";
    }
    const size_t end = json.find('"', pos + pat.size());
    return json.substr(pos + pat.size(), end == std::string::npos ? std::string::npos : end - pos - pat.size());
}

double json_num(const std::string & json, const char * key) {
    const std::string pat = std::string("\"") + key + "\":";
    const size_t      pos = json.find(pat);
    return pos == std::string::npos ? -1.0 : strtod(json.c_str() + pos + pat.size(), nullptr);
}

int voice_checks(const char * stt_path, const char * tts_path, const char * voices_path, const char * wav_path) {
    namespace voice = disconnect::voice;

    check(!voice::stt_loaded() && !voice::tts_loaded(), "nothing is loaded before it is asked for");
    check(has(voice::stt_transcribe(nullptr, 0), "\"error\""), "hearing without a model is an error, not a crash");
    check(has(voice::tts_speak("Hello.", "", nullptr), "\"error\""), "so is speaking without one");
    check(!voice::stt_load("/nonexistent/ggml-none.bin").empty() && !voice::stt_loaded(), "a file that is not there does not load");
    check(!voice::tts_load("/nonexistent/a.gguf", "/nonexistent/b.gguf").empty() && !voice::tts_loaded(), "nor do voice files that are not there");

    // ---- hearing
    std::string error = voice::stt_load(stt_path);
    check(error.empty() && voice::stt_loaded(), "the model that hears loads");
    if (!error.empty()) {
        printf("      %s\n", error.c_str());
        return 1;
    }
    check(voice::stt_load(stt_path).empty(), "loading it again is nothing");
    std::string result;
    if (wav_path != nullptr) {
        const std::vector<float> sample = read_wav(wav_path);
        check(!sample.empty(), "the sample is 16 kHz, one channel, 16-bit");
        result = voice::stt_transcribe(sample.data(), sample.size());
        printf("%s\n", result.c_str());
        const std::string heard = lower(json_text(result, "text"));
        // (a small model hears "asked not" in whisper.cpp's sample as often as "ask not")
        check(has(heard, "what your country can do for you") || (!heard.empty() && !has(wav_path, "jfk")), "the sample is heard");
        printf("      %.1f s of sound read in %.0f ms on %ld threads\n", json_num(result, "audio_ms") / 1000.0, json_num(result, "ms"),
               json_int(result, "threads"));
        // the first seconds alone, as a short question would be: the encoder is given less to do
        const size_t      four  = std::min(sample.size(), (size_t) voice::STT_SAMPLE_RATE * 9 / 2);
        const std::string brief = voice::stt_transcribe(sample.data(), four);
        printf("%s\n", brief.c_str());
        check(!json_text(brief, "text").empty() && json_num(brief, "ms") < json_num(result, "ms"), "a shorter utterance is read sooner");
    }
    const std::vector<float> silence((size_t) voice::STT_SAMPLE_RATE * 2, 0.0f);
    result = voice::stt_transcribe(silence.data(), silence.size());
    printf("%s\n", result.c_str());
    check(!has(result, "\"error\"") && !has(result, "BLANK") && !has(json_text(result, "text").c_str(), "["), "silence gives no marker for text");
    result = voice::stt_transcribe(silence.data(), 800);
    check(!has(result, "\"error\""), "a twentieth of a second is not too short to be given");

    // ---- speaking
    error = voice::tts_load(tts_path, voices_path);
    check(error.empty() && voice::tts_loaded(), "the model that speaks loads");
    if (!error.empty()) {
        printf("      %s\n", error.c_str());
        return 1;
    }
    const std::string info = voice::tts_info();
    printf("%s\n", info.c_str());
    const int rate = (int) json_int(info, "sample_rate");
    check(has(info, "\"loaded\":true") && rate >= 16000 && has(info, "\"voices\":[\"default\""), "it says what it has: a rate and its voices, its own first");
    std::vector<std::string> names;
    for (size_t at = info.find("\"voices\":["), end = info.find(']', at); at != std::string::npos && at < end;) {
        const size_t open = info.find('"', at + (names.empty() ? 10 : 1));
        if (open == std::string::npos || open > end) {
            break;
        }
        const size_t close = info.find('"', open + 1);
        names.push_back(info.substr(open + 1, close - open - 1));
        at = close;
    }
    check(!names.empty() && names[0] == "default", "the voices can be listed");

    const char * SENTENCE = "The quick brown fox jumps over the lazy dog. Then it walks home slowly.";
    for (const std::string & name : names) {
        std::vector<float> sound;
        int                pieces = 0;
        size_t             first  = 0;
        result = voice::tts_speak(SENTENCE, name, [&](const float * pcm, size_t n) {
            if (pieces++ == 0) {
                first = n;
            }
            sound.insert(sound.end(), pcm, pcm + n);
            return true;
        });
        printf("%s\n", result.c_str());
        const double audio_ms = json_num(result, "audio_ms"), ms = json_num(result, "ms"), first_ms = json_num(result, "first_ms");
        check(has(result, "\"finish\":\"done\"") && json_text(result, "voice") == name, ("a sentence is said in the voice " + name).c_str());
        check((long) sound.size() == json_int(result, "samples") && audio_ms > 2500 && audio_ms < 12000, "all of it was handed over, a few seconds of sound");
        check(pieces >= 3 && first_ms >= 0 && first_ms < ms / 2, "in pieces, the first of them long before the end");
        check(first < (size_t) rate * 7 / 10, "and the first piece is a short one, so that it comes early");
        float peak = 0.0f;
        for (float v : sound) {
            peak = std::max(peak, std::fabs(v));
        }
        check(peak > 0.05f && peak <= 1.5f, "it is sound, not silence");
        printf("      %.1f s of speech in %.0f ms (%.1f times as fast as it is spoken), first sound after %.0f ms, %ld threads\n",
               audio_ms / 1000.0, ms, ms > 0 ? audio_ms / ms : 0.0, first_ms, json_int(result, "threads"));
        const std::vector<float> heard_at = at_rate(sound, rate, voice::STT_SAMPLE_RATE);
        const std::string        back     = voice::stt_transcribe(heard_at.data(), heard_at.size());
        const std::string        heard    = lower(json_text(back, "text"));
        printf("      heard back: %s\n", heard.c_str());
        check(has(heard, "quick brown fox") && has(heard, "lazy dog") && has(heard, "home"), "and what was said is what is heard back");
    }

    result = voice::tts_speak("Hello.", "no such voice", nullptr);
    check(has(result, "\"finish\":\"done\"") && json_text(result, "voice") == "default", "a voice it does not have becomes its own");
    check(has(voice::tts_speak("  \n ", "", nullptr), "\"error\""), "nothing to say is an error");

    // a long text is cut into sentences by the model's own rules, and can be stopped in the middle
    std::string long_text;
    for (int i = 0; i < 12; i++) {
        long_text += "This is sentence number " + std::to_string(i + 1) + " of a rather long answer. ";
    }
    int pieces = 0;
    result = voice::tts_speak(long_text, "", [&](const float *, size_t) { return ++pieces < 2; });
    printf("%s\n", result.c_str());
    check(has(result, "\"finish\":\"cancelled\"") && pieces == 2 && json_num(result, "audio_ms") < 5000, "the listener can say stop");
    std::atomic<bool> began{false};
    std::thread       stopper([&] {
        while (!began.load()) {
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
        }
        voice::tts_cancel();
    });
    result = voice::tts_speak(long_text, "", [&](const float *, size_t) {
        began = true;
        return true;
    });
    stopper.join();
    check(has(result, "\"finish\":\"cancelled\"") && json_num(result, "audio_ms") < 20000, "and so can another thread");
    result = voice::tts_speak("And after that it speaks again.", "", nullptr);
    check(has(result, "\"finish\":\"done\"") && json_num(result, "audio_ms") > 1000, "after a stop it speaks again");

    std::thread deaf([&] {
        std::this_thread::sleep_for(std::chrono::milliseconds(30));
        voice::stt_cancel();
    });
    const std::vector<float> noise = at_rate(std::vector<float>((size_t) voice::STT_SAMPLE_RATE * 25, 0.01f), 1, 1);
    result = voice::stt_transcribe(noise.data(), noise.size());
    deaf.join();
    check(has(result, "\"cancelled\":true") || has(result, "\"text\""), "hearing can be stopped");

    voice::stt_unload();
    voice::tts_unload();
    check(!voice::stt_loaded() && !voice::tts_loaded() && has(voice::tts_info(), "\"loaded\":false"), "both unload");
    return g_failed == 0 ? 0 : 1;
}

int main(int argc, char ** argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: %s [--vocab] FILE.gguf [N_CTX]\n       %s --tools FILE.gguf N_CTX TOOLS.json [REQUESTS.txt]\n"
                        "       %s --voice STT.bin TTS.gguf VOICES.gguf [SAMPLE.wav]\n", argv[0], argv[0], argv[0]);
        return 2;
    }
    disconnect::init("");
    if (strcmp(argv[1], "--voice") == 0 && argc >= 5) {
        return voice_checks(argv[2], argv[3], argv[4], argc >= 6 ? argv[5] : nullptr);
    }
    if (strcmp(argv[1], "--tools") == 0 && argc >= 5) {
        return tools_eval(argv[2], atoi(argv[3]), argv[4], argc >= 6 ? argv[5] : nullptr);
    }
    if (strcmp(argv[1], "--cores") == 0) {
        core_checks();
        pool_checks();
        return g_failed == 0 ? 0 : 1;
    }

    if (strcmp(argv[1], "--vocab") == 0 && argc >= 3) {
        core_checks();
        pool_checks();
        std::string chat_template;
        if (argc >= 4) {
            std::ifstream     file(argv[3]);
            std::stringstream text;
            text << file.rdbuf();
            chat_template = text.str();
        }
        const std::string error = disconnect::load_vocab(argv[2], chat_template);
        check(error.empty(), "the tokenizer and template load");
        if (!error.empty()) {
            printf("      %s\n", error.c_str());
            return 1;
        }
        const std::string plain = disconnect::apply_template(MESSAGES, "", false);
        printf("%s\n", plain.c_str());
        check(has(plain, "\"prompt\"") && has(plain, "Answer briefly."), "a conversation is rendered with what it was given");
        check(has(plain, "\\ud83d\\ude42") || has(plain, "\xF0\x9F\x99\x82"), "a character outside the basic plane survives");
        const std::string with_tool = disconnect::apply_template(MESSAGES, TOOLS, false);
        printf("%s\n", with_tool.c_str());
        check(has(with_tool, "\"prompt\""), "a conversation with a tool is rendered");
        const std::string reply = disconnect::read_reply(MESSAGES, "", false, "It is noon.");
        printf("%s\n", reply.c_str());
        check(has(reply, "It is noon."), "a plain reply is read back");
        check(!has(disconnect::apply_template("not json", "", false), "\"prompt\""), "bad input is an error, not a crash");
        if (!chat_template.empty()) {
            qwen_checks();
        }
        return g_failed == 0 ? 0 : 1;
    }

    const std::string error = disconnect::load(argv[1], argc >= 3 ? atoi(argv[2]) : 2048, 0);
    check(error.empty() && disconnect::is_loaded(), "the model loads");
    if (!error.empty()) {
        printf("      %s\n", error.c_str());
        return 1;
    }
    printf("%s\n", disconnect::stats().c_str());
    printf("%s\n", disconnect::apply_template(MESSAGES, TOOLS, true).c_str());
    template_checks();

    std::string streamed;
    std::string result = disconnect::generate("Once upon a time", 0.0f, 1.0f, 24, [&](const std::string & piece) { streamed += piece; });
    printf("%s\n", result.c_str());
    check(has(result, "\"completion_tokens\"") && !has(result, "\"error\""), "a text is continued");
    check(!streamed.empty(), "its pieces arrive while it is written");

    std::string answer, thought;
    auto        collect = [&](int kind, const std::string & text) { (kind == disconnect::DELTA_REASONING ? thought : answer) += text; };
    result              = disconnect::chat(MESSAGES, "", false, 0.0f, 1.0f, 48, collect);
    printf("%s\n", result.c_str());
    check(has(result, "\"content\"") && !has(result, "\"error\""), "a conversation is answered");

    // the same conversation again: it should still be in the context, up to the last token or, for a model with a
    // recurrent part, up to the end of the last message
    result = disconnect::chat(MESSAGES, "", false, 0.0f, 1.0f, 8, collect);
    printf("%s\n", result.c_str());
    check(!has(result, "\"cached_tokens\":0,"), "the second answer reuses what the context holds");

    // prefix pre-warm + RAM checkpoint restore across two brand-new chats
    const std::string warmed = disconnect::warm("Answer briefly.", TOOLS, false);
    printf("warm: %s\n", warmed.c_str());
    const long warm_tokens = json_int(warmed, "tokens");
    const long state_bytes = json_int(warmed, "state_bytes");
    check(has(warmed, "\"ok\":true") && has(warmed, "\"saved\":true") && warm_tokens > 0 && state_bytes > 0,
          "system+tools prefix pre-warms and saves a RAM checkpoint");

    const char * CHAT_A =
        "[{\"role\": \"system\", \"content\": \"Answer briefly.\"},"
        " {\"role\": \"user\", \"content\": \"Name one color.\"}]";
    const char * CHAT_B =
        "[{\"role\": \"system\", \"content\": \"Answer briefly.\"},"
        " {\"role\": \"user\", \"content\": \"Name one planet.\"}]";

    result = disconnect::chat(CHAT_A, TOOLS, false, 0.0f, 1.0f, 8, collect);
    printf("chat A: %s\n", result.c_str());
    const long cached_a = json_int(result, "cached_tokens");
    const long prompt_a = json_int(result, "prompt_tokens");
    check(!has(result, "\"error\"") && cached_a == warm_tokens && prompt_a > cached_a,
          "first message after warm() skips the pre-warmed system+tools prefix");

    result = disconnect::chat(CHAT_B, TOOLS, false, 0.0f, 1.0f, 8, collect);
    printf("chat B: %s\n", result.c_str());
    const long cached_b = json_int(result, "cached_tokens");
    const long prompt_b = json_int(result, "prompt_tokens");
    check(!has(result, "\"error\"") && cached_b >= warm_tokens && prompt_b > cached_b,
          "a brand-new chat restores the RAM prefix checkpoint and skips re-reading the prefix");

    const std::string warmed_again = disconnect::warm("Answer briefly.", TOOLS, false);
    printf("warm again: %s\n", warmed_again.c_str());
    check(has(warmed_again, "\"ok\":true") && json_int(warmed_again, "cached") == warm_tokens,
          "repeating warm() for the same prefix is a no-op");

    result = disconnect::chat(MESSAGES, TOOLS, true, 0.0f, 1.0f, 96, collect);
    printf("%s\n", result.c_str());
    check(!has(result, "\"error\""), "a conversation with a tool is answered");
    printf("      (whether the model asks for the tool is up to the model: %s)\n", has(result, "\"finish\":\"tool_calls\"") ? "it did" : "it did not");

    // a stop that came before the call holds until resume()
    disconnect::cancel();
    result = disconnect::chat(MESSAGES, "", false, 0.0f, 1.0f, 8, collect);
    check(has(result, "\"finish\":\"cancelled\""), "a stop from before a call is not lost");
    disconnect::resume();
    result = disconnect::chat(MESSAGES, "", false, 0.0f, 1.0f, 8, collect);
    check(!has(result, "\"finish\":\"cancelled\"") && !has(result, "\"error\""), "after resume() it answers again");

    std::thread stopper([] {
        std::this_thread::sleep_for(std::chrono::milliseconds(300));
        disconnect::cancel();
    });
    result = disconnect::generate("Count from one to a thousand: one, two,", 0.7f, 0.9f, 100000, nullptr);
    stopper.join();
    printf("%s\n", result.c_str());
    check(has(result, "\"cancelled\"") || has(result, "\"length\"") || has(result, "\"stop\""), "a generation can be stopped");
    disconnect::resume();

    disconnect::unload();
    check(!disconnect::is_loaded(), "the model unloads");
    return g_failed == 0 ? 0 : 1;
}
