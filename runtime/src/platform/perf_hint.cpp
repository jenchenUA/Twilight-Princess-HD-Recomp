#include "perf_hint.h"

#ifdef __ANDROID__
#include <android/performance_hint.h>
#include <android/thermal.h>
#include <sched.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <mutex>
#include <string>
#include <vector>

#include "../runtime.h"
#include "../overlay/hostui.h"
#include "heat_guard.h"

#include "../interp.h"

namespace perf_hint {
namespace {
std::mutex g_mu;
std::vector<int32_t> g_tids;
bool g_changed = false;
APerformanceHintSession* g_session = nullptr;
int64_t g_target = 0;
// the 60 fps choice, and the mode adapt_60 last set (-1: none yet); another mode than that one was
// chosen by the player (settings overlay, start-up options)
std::atomic<bool> g_chosen{true};
std::atomic<int> g_set{-1};
void sync_choice() {
    const int mode = interp::mode();
    if (mode != g_set.load()) {
        g_chosen = mode == 1;
        g_set = mode;
    }
}
// interpolation paused or resumed here, not by the player
void set_mode_auto(int mode) {
    g_set = mode;
    interp::set_mode(mode);
}

bool enabled() {
    static const bool on = [] { const char* e = getenv("TPHD_PERF_HINT"); return !e || atoi(e) != 0; }();
    return on;
}

int64_t thread_cpu_ns() {
    timespec t{};
    clock_gettime(CLOCK_THREAD_CPUTIME_ID, &t);
    return int64_t(t.tv_sec) * 1'000'000'000 + t.tv_nsec;
}

// ---- heat guard (heat_guard.h) ----
heat_guard::DeviceClass heat_device() {
    static const heat_guard::DeviceClass d = heat_guard::parse_device(getenv("TPHD_HEAT_DEVICE"));
    return d;
}
heat_guard::Setting heat_setting() {
    int v = heat_guard::choice.load();
    if (v < 0) {
        if (const char* e = getenv("TPHD_HEAT_GUARD")) v = heat_guard::parse(e);
        else {
            std::string saved;
            v = hostui::get("heatGuard", saved) ? heat_guard::parse(saved.c_str()) : heat_guard::kNormal;
        }
        int expected = -1;
        heat_guard::choice.compare_exchange_strong(expected, v);
        v = heat_guard::choice.load();
    }
    return heat_guard::to_setting(v);
}
bool read_number(const char* path, double& value) {
    FILE* f = fopen(path, "r");
    if (!f) return false;
    const bool ok = fscanf(f, "%lf", &value) == 1 && std::isfinite(value);
    fclose(f);
    return ok;
}
// the battery (power_supply, tenths of a degree) and the hottest CPU/GPU thermal zone (millidegrees); NaN
// where Android does not let the app read them
heat_guard::Temperatures read_temperatures() {
    heat_guard::Temperatures t;
    double v = 0;
    if (read_number("/sys/class/power_supply/battery/temp", v) && v > -400 && v < 1000) t.battery = float(v / 10);
    if (DIR* d = opendir("/sys/class/thermal")) {
        while (dirent* e = readdir(d)) {
            if (strncmp(e->d_name, "thermal_zone", 12)) continue;
            const std::string zone = std::string("/sys/class/thermal/") + e->d_name;
            char type[80] = {};
            if (FILE* f = fopen((zone + "/type").c_str(), "r")) {
                const bool ok = fscanf(f, "%79s", type) == 1;
                fclose(f);
                if (!ok) continue;
            } else continue;
            if (!strstr(type, "cpu") && !strstr(type, "gpu")) continue;
            if (read_number((zone + "/temp").c_str(), v) && v > -40000 && v < 200000 && !(t.hottest_core >= v / 1000))
                t.hottest_core = float(v / 1000);
        }
        closedir(d);
    }
    return t;
}
std::mutex g_heat_mu;
std::string g_heat_status;
// once a second: whether 60 fps is paused for heat now
bool heat_step(int64_t now) {
    static heat_guard::State state;
    static AThermalManager* thermal = AThermal_acquireManager();
    const auto device = heat_device();
    const auto setting = heat_setting();
    const auto limits = heat_guard::limits(device, setting);
    static int logged = -1;
    if (logged != int(device) * 3 + int(setting)) {
        logged = int(device) * 3 + int(setting);
        if (limits.active) LOG("[perf] heat guard: %s%s %.2f/%.2f", heat_guard::device_name(device),
                               setting == heat_guard::kRelaxed ? ", relaxed" : "", limits.pause, limits.resume);
        else LOG("[perf] heat guard: off (%s)", heat_guard::device_name(device));
    }
    const float headroom = thermal ? AThermal_getThermalHeadroom(thermal, 10) : NAN;
    const bool was = state.paused;
    heat_guard::Temperatures temps;
    if (heat_guard::needs_temperatures(was, headroom, limits, device)) temps = read_temperatures();
    const bool paused = state.update(headroom, limits, device, temps, now / 1'000'000, setting);
    static int tick = 0;
    if (++tick % 15 == 0)
        LOG("[perf] thermal headroom %.2f, battery %.1f C, CPU/GPU %.1f C%s", headroom, temps.battery,
            temps.hottest_core, paused ? " (60 fps paused)" : "");
    static bool warned = false;
    if (!warned && std::isnan(headroom) && heat_guard::checks_temperatures(device) && limits.active &&
        !heat_guard::known(temps)) {
        warned = true;
        LOG("[perf] heat guard: no thermal headroom and no readable temperatures, it cannot see the heat here");
    }
    if (paused && !was) LOG("[perf] 60 fps paused: thermal headroom %.2f, battery %.1f C, CPU/GPU %.1f C", headroom,
                            temps.battery, temps.hottest_core);
    else if (!paused && was) LOG("[perf] 60 fps resumed: thermal headroom %.2f, battery %.1f C, CPU/GPU %.1f C",
                                 headroom, temps.battery, temps.hottest_core);
    char line[200];
    if (!limits.active) snprintf(line, sizeof line, "Off (%s)", heat_guard::device_name(device));
    else {
        int n = snprintf(line, sizeof line, "%s: ", heat_guard::device_name(device));
        if (!std::isnan(headroom)) n += snprintf(line + n, sizeof line - n, "headroom %.2f", headroom);
        else n += snprintf(line + n, sizeof line - n, "no headroom forecast");
        if (heat_guard::known(temps))
            n += snprintf(line + n, sizeof line - n, ", battery %.0f C, CPU/GPU %.0f C", temps.battery, temps.hottest_core);
        snprintf(line + n, sizeof line - n, "%s", paused ? " - 60 fps paused" : "");
    }
    std::lock_guard lk(g_heat_mu);
    g_heat_status = line;
    return paused;
}

// Automatic 60 fps. Frame interpolation runs the game logic on every other pass, so where the phone
// draws fewer than 60 frames a second the whole game slows down (measured: 13.6 logic steps per
// second at 2,100 draws a frame). With 60 fps chosen (long press on the view button), interpolation
// is switched off while fewer than 50 frames a second are drawn, and back on once a 30 fps frame
// costs the render thread less than 14 ms (room for two). A switch back that fails again soon
// doubles the wait before the next try (5 s up to 2 min).
void adapt_60(int64_t now) {
    static int64_t windowStart = 0, windowCpu = 0, lastSwitch = 0, cooldown = 5'000'000'000;
    static int frames = 0, slow = 0, roomy = 0;
    if (!windowStart) { windowStart = now; windowCpu = thread_cpu_ns(); return; }
    ++frames;
    if (now - windowStart < 1'000'000'000) return;
    const double seconds = (now - windowStart) / 1e9, rate = frames / seconds;
    const int64_t cpu = thread_cpu_ns();
    const double msPerFrame = (cpu - windowCpu) / 1e6 / frames;
    windowStart = now; windowCpu = cpu; frames = 0;
    const int mode = interp::mode();
    sync_choice();
    if (mode == 2) return;
    if (!g_chosen) {  // 60 fps not chosen
        slow = roomy = 0;
        return;
    }
    // Heat: a phone near its thermal limit lowers every core's maximum clock (measured: 4.47 -> 1.96
    // GHz on the fast cores, the render thread then needed twice the time per frame). The in-between
    // frames double the drawing work, so 60 fps pauses near the thermal limit (headroom forecast 10 s
    // ahead, and on fan-cooled handhelds real temperatures, heat_guard.h) and resumes once the device is
    // well below it: the game keeps its 30 fps instead of dropping below them.
    const bool hot = heat_step(now);
    if (hot) {
        if (mode == 1) set_mode_auto(0);
        slow = roomy = 0;
        return;
    }
    if (interp::paced_interpolation()) {  // interp.cpp keeps the game's speed itself (dropped frames)
        if (mode == 0) { set_mode_auto(1); LOG("[perf] 60 fps on (paced)"); }
        return;
    }
    if (mode == 1) {
        slow = rate < 50 ? slow + 1 : 0;
        if (slow >= 2) {
            // a switch that does not hold for 30 s makes the next try wait longer
            cooldown = now - lastSwitch < 30'000'000'000 ? std::min<int64_t>(cooldown * 2, 120'000'000'000)
                                                       : 5'000'000'000;
            set_mode_auto(0);
            lastSwitch = now; slow = roomy = 0;
            LOG("[perf] 60 fps paused: %.1f frames/s would slow the game down (retry in %.0f s)", rate, cooldown / 1e9);
        }
    } else if (mode == 0) {
        roomy = rate >= 28 && msPerFrame < 14.0 && now - lastSwitch >= cooldown ? roomy + 1 : 0;
        if (roomy >= 2) {
            set_mode_auto(1);
            lastSwitch = now; slow = roomy = 0;
            LOG("[perf] 60 fps resumed (render thread %.1f ms per frame)", msPerFrame);
        }
    }
}
}  // namespace

bool fps60_chosen() {
    sync_choice();  // a mode the settings overlay just set is the new choice
    return g_chosen;
}
int heat_guard_setting() { return int(heat_setting()); }
void set_heat_guard_setting(int setting) {
    const auto v = heat_guard::to_setting(setting);
    heat_guard::choice = int(v);
    hostui::set("heatGuard", heat_guard::name(v));
}
std::string heat_guard_status() {
    std::lock_guard lk(g_heat_mu);
    return g_heat_status;
}
void set_fps60_chosen(bool on) {
    g_chosen = on;
    set_mode_auto(on ? 1 : 0);
    LOG("[perf] 60 fps %s", on ? "chosen" : "off");
}

// The cores with the highest maximum clock (a Snapdragon 8 Elite has two at 4.47 GHz next to six at
// 3.53 GHz). The scheduler kept the render thread and the game thread on the slower cores while the
// fast ones idled at 1 GHz; the render thread's CPU time limits the frame rate in the open world.
// At least two cores: a Snapdragon 8 Gen 3 has one 3.3 GHz core, and with every game thread on it
// the agl boot crash happened on every start (the render thread ran GX2CopySurface late; fixed in
// GX2CopySurface, gx2/gx2_core.cpp); the next clock steps are
// added until there are two or more.
static cpu_set_t fastest_cores(int& count) {
    cpu_set_t set;
    CPU_ZERO(&set);
    count = 0;
    long best = 0;
    std::vector<long> freq;
    for (int cpu = 0; cpu < CPU_SETSIZE && cpu < 64; cpu++) {
        char path[96];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
        FILE* f = fopen(path, "r");
        if (!f) break;
        long v = 0;
        if (fscanf(f, "%ld", &v) != 1) v = 0;
        fclose(f);
        freq.push_back(v);
        best = std::max(best, v);
    }
    long floor = best;
    for (;;) {
        int n = 0;
        long next = 0;
        for (long v : freq) {
            if (v >= floor) n++;
            else next = std::max(next, v);
        }
        if (n >= 2 || next <= 0) break;
        floor = next;
    }
    for (size_t cpu = 0; cpu < freq.size(); cpu++)
        if (best > 0 && freq[cpu] >= floor) { CPU_SET(cpu, &set); count++; }
    return set;
}

void add_current_thread() {
    static const bool pin = [] { const char* e = getenv("TPHD_FAST_CORES"); return !e || atoi(e) != 0; }();
    if (pin) {
        int n = 0;
        cpu_set_t set = fastest_cores(n);
        // only on CPUs with distinct fast cores (all cores at one clock: nothing to choose)
        if (n > 0 && n < (int)sysconf(_SC_NPROCESSORS_CONF)) {
            const bool ok = sched_setaffinity(0, sizeof set, &set) == 0;
            LOG("[perf] thread %d on the %d fastest cores: %s", gettid(), n, ok ? "yes" : "refused");
        }
    }
    if (!enabled()) return;
    std::lock_guard<std::mutex> lk(g_mu);
    g_tids.push_back((int32_t)gettid());
    g_changed = true;
}

void frame_done() {
    using clock = std::chrono::steady_clock;
    static clock::time_point last{};
    const auto now = clock::now();
    const int64_t interval = last == clock::time_point{} ? 0 : (now - last).count();
    last = now;
    adapt_60(now.time_since_epoch().count());
    if (!enabled()) return;
    std::lock_guard<std::mutex> lk(g_mu);
    // the budget of one presented frame: 33 ms at 30 fps, 17 ms at 60 fps, 8 / 4 ms at 120 / 240 fps
    const int frames = interp::frames_per_step();
    const int64_t target = !interp::mode() ? 33'333'333 : frames <= 2 ? 16'666'667 : 33'333'333 / frames;
    if (g_changed) {
        // (re)create the session for the current set of threads
        g_changed = false;
        if (g_session) APerformanceHint_closeSession(g_session);
        g_session = nullptr;
        if (APerformanceHintManager* m = APerformanceHint_getManager())
            g_session = APerformanceHint_createSession(m, g_tids.data(), g_tids.size(), target);
        g_target = target;
        LOG("[perf] performance hint session for %zu threads: %s", g_tids.size(), g_session ? "on" : "unavailable");
    }
    if (g_session && target != g_target) {
        APerformanceHint_updateTargetWorkDuration(g_session, target);
        g_target = target;
    }
    // the frame interval: on budget it equals the target; longer frames ask for higher clocks
    if (g_session && interval > 0 && interval < 1'000'000'000)
        APerformanceHint_reportActualWorkDuration(g_session, interval);
}
}  // namespace perf_hint

#else
namespace perf_hint {
void add_current_thread() {}
void frame_done() {}
bool fps60_chosen() { return false; }
void set_fps60_chosen(bool) {}
int heat_guard_setting() { return 0; }
void set_heat_guard_setting(int) {}
std::string heat_guard_status() { return {}; }
}  // namespace perf_hint
#endif
