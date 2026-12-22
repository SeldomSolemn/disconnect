// Which of a phone's processor cores the model computes on.
//
// A phone's cores are not alike: a Tensor G4 has one Cortex-X4, three Cortex-A720 and four small Cortex-A520.
// The threads of one computation wait for each other after every step, so a thread that lands on a small core
// holds all the others back. The threads are therefore kept on the fast cores, and there are as many threads
// as there are fast cores.
//
// Nothing here touches a thread: plan_cores() only decides, from numbers that engine.cpp reads on the phone and
// host_test.cpp makes up.
#pragma once

#include <algorithm>
#include <cstdio>
#include <string>
#include <vector>

#include <unistd.h>

namespace disconnect {

constexpr int MAX_DECODE_THREADS = 6; // writing a reply is limited by memory long before this many cores
constexpr int MAX_BATCH_THREADS  = 8; // reading a prompt is plain arithmetic and uses what there is

struct core_plan {
    std::vector<int>  order;      // the cores whose speed is known, fastest first
    std::vector<long> speed;      // per core number: what it was ranked by, 0 when that could not be read
    int               n_fast   = 0;     // the first so many of `order` write a reply
    int               n_strong = 0;     // the first so many of `order` read a prompt; never fewer than n_fast
    bool              alike    = true;  // all cores are the same (or nothing is known): no thread is kept anywhere
    std::string       by;               // where the speeds came from: "cpuinfo_max_freq", "cpu_capacity" or ""
};

// speed[i]: the top speed of core i in any unit, 0 when unknown.
//
// The slowest group of cores is left out when it is an efficiency cluster: slower than four fifths of the
// fastest core. What remains reads prompts. Of that, the cores within a fifth of the fastest write replies;
// when that is a single core, all of what remains does.
inline core_plan plan_cores(const std::vector<long> & speed, const std::string & by = "") {
    core_plan plan;
    plan.speed = speed;
    plan.by    = by;
    for (int i = 0; i < (int) speed.size(); i++) {
        if (speed[i] > 0) {
            plan.order.push_back(i);
        }
    }
    if (plan.order.empty()) {
        plan.by.clear();
        return plan;
    }
    std::stable_sort(plan.order.begin(), plan.order.end(), [&](int a, int b) { return speed[a] > speed[b]; });
    const long top = speed[plan.order.front()], low = speed[plan.order.back()];
    plan.alike = top == low;
    if (plan.alike) {
        plan.n_fast = plan.n_strong = (int) plan.order.size();
        return plan;
    }
    const bool efficiency = low * 5 < top * 4;
    for (int core : plan.order) {
        if (speed[core] * 5 >= top * 4) {
            plan.n_fast++;
        }
        if (!efficiency || speed[core] > low) {
            plan.n_strong++;
        }
    }
    if (plan.n_fast < 2) {
        plan.n_fast = plan.n_strong;
    }
    plan.n_fast   = std::min(plan.n_fast, MAX_DECODE_THREADS);
    plan.n_strong = std::max(plan.n_fast, std::min(plan.n_strong, MAX_BATCH_THREADS));
    return plan;
}

// The cores of this machine, by the top frequency each can reach, or by the capacity the kernel gives it where
// the frequencies cannot be read. Neither readable: a plan that knows nothing.
inline core_plan read_cores() {
    const long n = std::max(1L, sysconf(_SC_NPROCESSORS_CONF));
    for (const char * file : {"cpufreq/cpuinfo_max_freq", "cpu_capacity"}) {
        std::vector<long> speed((size_t) n, 0);
        bool              any = false;
        for (long i = 0; i < n; i++) {
            char path[96];
            snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%ld/%s", i, file);
            if (FILE * f = fopen(path, "r")) {
                long value = 0;
                if (fscanf(f, "%ld", &value) == 1 && value > 0) {
                    speed[(size_t) i] = value;
                    any               = true;
                }
                fclose(f);
            }
        }
        if (any) {
            const std::string name = file;
            return plan_cores(speed, name.substr(name.find('/') == std::string::npos ? 0 : name.find('/') + 1));
        }
    }
    return plan_cores(std::vector<long>((size_t) n, 0));
}

// Where hearing and speaking compute (voice.cpp): how many threads, and the cores they may run on (empty: any).
struct voice_seat {
    std::vector<int> cores;
    int              n_threads = 1;
};

// wanted: the most threads that are of use. beside_model: the chat model is writing on the fast cores right now.
//
// Alone, the voice takes the fast cores, since a person is waiting for it. Beside the model it takes the small
// ones, which the model leaves idle: on the fast ones each would slow the other down, and speech needs to be no
// faster than it is spoken. A phone without small cores gets one thread there, wherever there is room.
inline voice_seat seat_voice(const core_plan & plan, int wanted, bool beside_model) {
    voice_seat seat;
    wanted = std::max(1, wanted);
    if (plan.alike || plan.order.empty()) {
        const int n = std::max(1, (int) plan.speed.size());
        seat.n_threads = beside_model ? 1 : std::min(wanted, std::max(1, n / 2));
        return seat;
    }
    const int n_strong = std::min((int) plan.order.size(), std::max(plan.n_strong, plan.n_fast));
    if (!beside_model) {
        seat.cores.assign(plan.order.begin(), plan.order.begin() + n_strong);
    } else {
        seat.cores.assign(plan.order.begin() + n_strong, plan.order.end());
        if (seat.cores.empty()) {
            return seat; // n_threads 1, kept nowhere
        }
    }
    seat.n_threads = std::min(wanted, (int) seat.cores.size());
    return seat;
}

// "4-7" for {4, 5, 6, 7}, "0-3,7" for {0, 1, 2, 3, 7}.
inline std::string core_list(std::vector<int> cores) {
    std::sort(cores.begin(), cores.end());
    std::string out;
    for (size_t i = 0; i < cores.size();) {
        size_t j = i;
        while (j + 1 < cores.size() && cores[j + 1] == cores[j] + 1) {
            j++;
        }
        if (!out.empty()) {
            out += ",";
        }
        out += std::to_string(cores[i]);
        if (j > i) {
            out += "-" + std::to_string(cores[j]);
        }
        i = j + 1;
    }
    return out;
}

// Where the threads go at one moment: the plan, cut down to the cores Android lets the app use just then.
struct placement {
    std::vector<int> decode, batch; // the cores for writing and for reading; empty: wherever the system puts the threads
    int              n_decode = 1, n_batch = 1;

    bool operator==(const placement & o) const {
        return decode == o.decode && batch == o.batch && n_decode == o.n_decode && n_batch == o.n_batch;
    }
};

// allowed[i]: core i may be used by this app right now. wanted: a number of threads that was asked for, or 0.
inline placement decide(const core_plan & plan, const std::vector<bool> & allowed, int wanted) {
    placement        p;
    std::vector<int> usable; // fastest first
    for (int core : plan.order) {
        if (core < (int) allowed.size() && allowed[(size_t) core]) {
            usable.push_back(core);
        }
    }
    const int n_allowed = std::max(1, (int) std::count(allowed.begin(), allowed.end(), true));
    // without knowing which cores are fast: some of them, and room for the rest of the phone
    const int modest = n_allowed <= 2 ? n_allowed : std::min(4, n_allowed - (n_allowed > 4 ? 2 : 1));
    if (wanted > 0) {
        p.n_decode = p.n_batch = std::min(wanted, n_allowed);
        if (!plan.alike && p.n_decode < (int) usable.size()) {
            p.decode.assign(usable.begin(), usable.begin() + p.n_decode);
            p.batch = p.decode;
        }
        return p;
    }
    if (plan.alike || usable.empty()) {
        p.n_decode = p.n_batch = modest;
        return p;
    }
    for (int core : usable) {
        const auto at = std::find(plan.order.begin(), plan.order.end(), core) - plan.order.begin();
        if (at < plan.n_fast) {
            p.decode.push_back(core);
        }
        if (at < plan.n_strong) {
            p.batch.push_back(core);
        }
    }
    if (p.decode.empty()) {
        p.decode = p.batch; // the fastest cores are not this app's at the moment
    }
    if (p.decode.empty()) {
        p.n_decode = p.n_batch = modest; // only the small ones are
        return p;
    }
    p.n_decode = (int) p.decode.size();
    p.n_batch  = (int) p.batch.size();
    return p;
}

} // namespace disconnect
