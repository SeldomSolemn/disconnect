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
//
// Exit code 0 when every step did what it should.

#include "engine.h"

#include "cores.h"

#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "ggml.h"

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

// host_test --tools FILE.gguf N_CTX TOOLS.json: the phone model's 12 tools, as PhoneActions offers them, and six
// requests. Prints what the model calls and says for each; "What's the weather?" is taken one step further when
// the model asks where the phone is. Sampling is the model file's own, as on the phone.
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

int tools_eval(const char * model, int n_ctx, const char * tools_file) {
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

int main(int argc, char ** argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: %s [--vocab] FILE.gguf [N_CTX]\n       %s --tools FILE.gguf N_CTX TOOLS.json\n", argv[0], argv[0]);
        return 2;
    }
    disconnect::init("");
    if (strcmp(argv[1], "--tools") == 0 && argc >= 5) {
        return tools_eval(argv[2], atoi(argv[3]), argv[4]);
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
