// SPDX-License-Identifier: MPL-2.0
// Android heat guard: when the device is close to its thermal limit, 60 fps (frame interpolation) pauses
// and the game keeps a steady 30 fps until it cools down (platform/perf_hint.cpp). The limits depend on
// the kind of device (TphdActivity tells native code through TPHD_HEAT_DEVICE) and on the player's
// Graphics > "Heat guard" setting (saved as "heatGuard"; TPHD_HEAT_GUARD wins). Pure policy here, so
// runtime/tools/heat_guard_test.cpp covers it.
//
// Adapted from the Wind Waker HD recomp (MPL-2.0, github.com/ZeldaWWHDRecomp/ZeldaWWHDRecomp v0.6.2,
// runtime/src/platform/heat_guard.h): its device classes, limits, temperature check and cooling timer.
// Added here: devices whose thermal service gives no headroom forecast at all (the AYN Thor: its thermal
// HAL is not ready, AThermal_getThermalHeadroom returns NaN) go by the temperatures alone.
#pragma once
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>

namespace heat_guard {
enum DeviceClass { kPhone = 0, kFanHandheld = 1 };
// The player's choice (normal | relaxed | off).
enum Setting { kNormal = 0, kRelaxed = 1, kOff = 2 };

struct Limits {
    bool active;   // false: never pauses 60 fps for heat
    float pause;   // headroom at or above which 60 fps pauses
    float resume;  // headroom below which it resumes
};

// Phones and unknown devices: 0.72 / 0.60, tuned on fanless phones (a Galaxy S25 Ultra already halved its
// clocks at 0.76). Actively cooled handhelds: 1.00 / 0.90 (the WWHD port measured AYANEO and KONKR
// handhelds playing well at 0.90-0.96; an Odin 3 here forecast 1.07 right after the start, cold). Relaxed is
// one step above: 0.90 / 0.80 on phones, 1.10 / 1.00 on handhelds.
inline Limits limits(DeviceClass device, Setting setting) {
    if (setting == kOff) return {false, 0.0f, 0.0f};
    if (device == kFanHandheld) return setting == kRelaxed ? Limits{true, 1.10f, 1.00f} : Limits{true, 1.00f, 0.90f};
    if (setting == kRelaxed) return {true, 0.90f, 0.80f};
    return {true, 0.72f, 0.60f};
}

// One step of the headroom hysteresis. A missing reading (NaN) keeps the state; an inactive guard never pauses.
inline bool next_paused(bool paused, float headroom, Limits l) {
    if (!l.active) return false;
    if (std::isnan(headroom)) return paused;
    if (!paused) return headroom >= l.pause;
    return !(headroom < l.resume);
}

// Temperatures for fan-cooled handhelds, whose headroom does not mean heat by itself (an AYANEO Pocket EVO
// forecast 1.09-1.38 at a 30 C battery with its fan far from full speed). A pause needs the battery at 40 C
// or more or the hottest CPU/GPU sensor at 90 C or more (Snapdragon cores sit in the 70s under load and
// throttle near their 95-105 C junction limits); while paused, 60 fps resumes once every readable value is
// clearly cool (battery below 38 C, CPU/GPU below 80 C). Relaxed adds 2 C to the battery and 5 C to the cores.
struct Temperatures {
    float battery = NAN;       // C, NaN when unreadable
    float hottest_core = NAN;  // hottest CPU/GPU thermal zone, C, NaN when unreadable
};
constexpr float kHotBattery = 40.0f, kHotCore = 90.0f;    // confirm a pause
constexpr float kCoolBattery = 38.0f, kCoolCore = 80.0f;  // resume
inline bool known(Temperatures t) { return !std::isnan(t.battery) || !std::isnan(t.hottest_core); }
inline bool hot(Temperatures t, Setting s = kNormal) {
    const float b = s == kRelaxed ? 2.0f : 0.0f, c = s == kRelaxed ? 5.0f : 0.0f;
    return t.battery >= kHotBattery + b || t.hottest_core >= kHotCore + c;
}
inline bool cool(Temperatures t) {
    return known(t) && !(t.battery >= kCoolBattery) && !(t.hottest_core >= kCoolCore);
}
inline bool checks_temperatures(DeviceClass device) { return device == kFanHandheld; }
// the temperatures are needed for this reading: a fan handheld whose headroom would pause or keep 60 fps
// paused, or that has no headroom forecast at all
inline bool needs_temperatures(bool paused, float headroom, Limits l, DeviceClass device) {
    return l.active && checks_temperatures(device) && (std::isnan(headroom) || next_paused(paused, headroom, l));
}

// next_paused with the temperature check. On a fan handheld: with a headroom forecast a pause needs hot() and
// can end once cool(); without one (NaN) the temperatures decide alone. Elsewhere the headroom rule above.
inline bool next_paused(bool paused, float headroom, Limits l, DeviceClass device, Temperatures t,
                        Setting s = kNormal) {
    if (!l.active) return false;
    if (checks_temperatures(device) && std::isnan(headroom)) {
        if (!known(t)) return paused;
        return paused ? !cool(t) : hot(t, s);
    }
    const bool next = next_paused(paused, headroom, l);
    if (!next || !checks_temperatures(device)) return next;
    if (!known(t)) return paused;
    if (!paused) return hot(t, s);
    return !cool(t);
}

// Release only after five seconds of consecutive cool samples (monotonic milliseconds); a missing reading
// or a sampling gap restarts the count. Off is immediate.
constexpr int64_t kClearMillis = 5000;
struct State {
    bool paused = false;
    int64_t cool_since = -1, last_sample = -1;
    bool update(float headroom, Limits l, DeviceClass device, Temperatures t, int64_t now, Setting s = kNormal) {
        if (!l.active) { paused = false; cool_since = -1; last_sample = now; return false; }
        const bool next = next_paused(paused, headroom, l, device, t, s);
        if (!paused) {
            paused = next;
            cool_since = -1;
        } else {
            const bool reading = !std::isnan(headroom) || (checks_temperatures(device) && known(t));
            const bool clear = reading && !next;
            if (!clear || now < last_sample || (last_sample >= 0 && now - last_sample > 2000)) cool_since = -1;
            if (clear) {
                if (cool_since < 0) cool_since = now;
                if (now - cool_since >= kClearMillis) { paused = false; cool_since = -1; }
            }
        }
        last_sample = now;
        return paused;
    }
};

// "normal" / "relaxed" / "off" (also 0 / 1 / 2); anything else is Normal, the safe default.
inline Setting parse(const char* v) {
    if (!v) return kNormal;
    if (!std::strcmp(v, "relaxed") || !std::strcmp(v, "1")) return kRelaxed;
    if (!std::strcmp(v, "off") || !std::strcmp(v, "2")) return kOff;
    return kNormal;
}
inline const char* name(Setting s) { return s == kRelaxed ? "relaxed" : s == kOff ? "off" : "normal"; }
inline const char* device_name(DeviceClass d) { return d == kFanHandheld ? "handheld (fan)" : "phone"; }
// TPHD_HEAT_DEVICE: "fan" for an actively cooled handheld, anything else a phone
inline DeviceClass parse_device(const char* v) { return v && !std::strcmp(v, "fan") ? kFanHandheld : kPhone; }
inline Setting to_setting(int v) { return v == kRelaxed ? kRelaxed : v == kOff ? kOff : kNormal; }

// The player's setting (-1: not read yet; perf_hint.cpp reads the saved one at the first use)
inline std::atomic<int> choice{-1};
inline bool env_override() { return std::getenv("TPHD_HEAT_GUARD") != nullptr; }
}  // namespace heat_guard
