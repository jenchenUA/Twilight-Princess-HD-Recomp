// Dynamic resolution: setting, GPU timing intake, frame-boundary decisions, log and status (dynres.h).
// From the Wind Waker HD recomp's dynres.cpp, without its memory guard (MemoryGuard in dynres_core.h,
// for 3 GB devices) and without keeping the render targets of the neighbouring levels: a change here
// rescales each render target once, when it is next drawn (surfaces.cpp rescale).
//
// Test switches (headless runs):
//   TPHD_DYNRES_MIN=0.5             the setting for this run (0 = off; the saved choice is not applied)
//   TPHD_DYNRES_TEST_BUDGET=f:ms,.. from render frame f on, judge against a GPU budget of ms per frame
//                                   instead of the frame rate (forces the scale down on a fast GPU);
//                                   ms 0 ends the test budget
//   TPHD_DYNRES_TEST_AT=f:factor,.. from render frame f on, force that level (nearest of the levels);
//                                   factor 0 hands back to the controller
#include "dynres.h"
#include "dynres_core.h"
#include "interp.h"
#include "runtime.h"
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <mutex>
#include <vector>

namespace dynres {
namespace {
using clk = std::chrono::steady_clock;

float clamp_min(float m) {
    if (!(m > 0.0f) || m >= 1.0f) return 0.0f;
    return kLevels[lowest_level(m)];
}
const char* env_min() { return getenv("TPHD_DYNRES_MIN"); }
// -1: not read yet. TPHD_DYNRES_MIN is read at the first use, not at load: Android's env.txt is applied
// after the libraries are loaded
std::atomic<float> g_min{-1.0f};
std::atomic<float> g_factor{1.0f};
std::atomic<float> g_base{1.0f};
std::atomic<float> g_share{-1.0f};
std::atomic<uint64_t> g_changes{0};

std::mutex g_busy_mutex;
BusyUnion g_busy;  // under g_busy_mutex

Controller g_ctl;
bool g_started = false;
clk::time_point g_window{};
int g_frames = 0;
bool g_no_timing_logged = false;

struct Entry { uint64_t frame; float value; };
std::vector<Entry> schedule(const char* name) {
    std::vector<Entry> v;
    if (const char* e = getenv(name))
        for (char* p = (char*)e; *p;) {
            uint64_t f = strtoull(p, &p, 10);
            if (*p++ != ':') break;
            v.push_back({f, (float)strtod(p, &p)});
            while (*p == ',') p++;
        }
    return v;
}
float scheduled(const std::vector<Entry>& s, uint64_t frame) {
    float v = -1;
    for (auto& e : s)
        if (frame >= e.frame) v = e.value;
    return v;
}
int nearest_level(float factor) {
    int best = 0;
    for (int i = 1; i < kLevelCount; i++)
        if (std::fabs(kLevels[i] - factor) < std::fabs(kLevels[best] - factor)) best = i;
    return best;
}
double target_fps() {
    if (interp::mode() == 0) return 30;
    return interp::output_fps() > 0 ? interp::output_fps() : 60;
}
// TP HD's 3D view at 1x: 1920x1080
void log_change(float from, float to, float base, const Decision* d, double hold, const char* why, double budgetMs = 0) {
    char detail[160] = "";
    if (d && d->share >= 0 && budgetMs > 0)
        snprintf(detail, sizeof detail, ": GPU %.2f ms per frame against a %.2f ms budget; next step up after at least %.0f s",
                 d->share * budgetMs, budgetMs, hold);
    else if (d && d->share >= 0)
        snprintf(detail, sizeof detail, ": GPU busy %.0f%%, %.1f of %.0f fps; next step up after at least %.0f s", d->share * 100,
                 d->fps, target_fps(), hold);
    LOG("[dynres] %gx -> %gx of the %gx internal resolution (3D view %.0fx%.0f)%s%s", from, to, base, 1920 * base * to,
        1080 * base * to, why, detail);
}
}  // namespace

float min_factor() {
    float v = g_min.load(std::memory_order_relaxed);
    if (v < 0) {
        float unread = -1.0f;
        g_min.compare_exchange_strong(unread, env_min() ? clamp_min((float)atof(env_min())) : 0.0f);
        v = g_min.load(std::memory_order_relaxed);
    }
    return v;
}
void set_min(float m) {
    float v = clamp_min(m);
    if (std::fabs(min_factor() - v) <= 1e-6f) return;
    g_min.store(v);
    LOG("[dynres] dynamic resolution %s", v > 0 ? (v < 0.6f ? "on, down to 0.5x" : "on, down to 0.75x") : "off");
}
bool on() { return min_factor() > 0; }
bool min_from_env() { return env_min() != nullptr; }

void gpu_interval(double startNs, double endNs) {
    std::lock_guard<std::mutex> lock(g_busy_mutex);
    g_busy.add(startNs, endNs);
}

float latch(uint64_t frame, float base) {
    g_base.store(base, std::memory_order_relaxed);
    const float before = g_ctl.factor();
    if (!on()) {
        if (g_started) {
            g_started = false;
            g_ctl.reset(0);
            g_share = -1;
            std::lock_guard<std::mutex> lock(g_busy_mutex);
            g_busy = {};
            if (before != 1.0f) log_change(before, 1.0f, base, nullptr, 0, " (dynamic resolution off)");
        }
        g_factor.store(1.0f, std::memory_order_relaxed);
        return 1.0f;
    }
    const clk::time_point now = clk::now();
    if (!g_started) {
        g_started = true;
        g_ctl.reset(lowest_level(min_factor()));
        g_window = now;
        g_frames = 0;
        std::lock_guard<std::mutex> lock(g_busy_mutex);
        g_busy = {};
    }
    g_ctl.set_lowest(lowest_level(min_factor()));
    static const auto forcedAt = schedule("TPHD_DYNRES_TEST_AT");
    static const auto budgetAt = schedule("TPHD_DYNRES_TEST_BUDGET");
    const float forced = scheduled(forcedAt, frame);
    g_frames++;
    const double el = std::chrono::duration<double>(now - g_window).count();
    if (forced > 0) {
        g_ctl.force(nearest_level(forced));
    } else if (el >= 0.5) {
        double busyNs;
        {
            std::lock_guard<std::mutex> lock(g_busy_mutex);
            busyNs = g_busy.take();
        }
        Window w;
        w.seconds = el;
        w.busyMs = busyNs / 1e6;
        w.frames = g_frames;
        w.targetFps = target_fps();
        w.budgetMs = std::max(0.0f, scheduled(budgetAt, frame));
        g_window = now;
        g_frames = 0;
        const Decision d = g_ctl.decide(w);
        if (w.busyMs > 0 && w.seconds > 0) g_share = (float)(w.busyMs / (w.seconds * 1000.0));
        if (w.busyMs <= 0 && !g_no_timing_logged && el < 2.0) {
            g_no_timing_logged = true;
            LOG("[dynres] no GPU timing from this device yet: the resolution stays until there is");
        }
        if (d.changed) log_change(before, g_ctl.factor(), base, &d, g_ctl.hold, w.budgetMs > 0 ? " (test budget)" : "", w.budgetMs);
    }
    const float after = g_ctl.factor();
    if (after != before) {
        g_changes++;
        if (forced > 0) log_change(before, after, base, nullptr, 0, " (test schedule)");
    }
    g_factor.store(after, std::memory_order_relaxed);
    return after;
}

float factor() { return g_factor.load(std::memory_order_relaxed); }

std::string status() {
    char b[200];
    if (!on()) return "Dynamic resolution: off";
    const float f = factor(), base = g_base.load(std::memory_order_relaxed), share = g_share.load(std::memory_order_relaxed);
    char busy[48] = "";
    if (share >= 0) snprintf(busy, sizeof busy, ", GPU busy %.0f%%", share * 100);
    snprintf(b, sizeof b, "Dynamic resolution: %gx of %gx (3D view %.0fx%.0f), down to %gx%s, %llu changes", f, base,
             1920 * base * f, 1080 * base * f, min_factor(), busy, (unsigned long long)g_changes.load());
    return b;
}

}  // namespace dynres
