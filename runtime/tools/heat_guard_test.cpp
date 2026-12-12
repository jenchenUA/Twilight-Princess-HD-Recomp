// The heat guard's rules (runtime/src/platform/heat_guard.h): limits, hysteresis, the temperature check of
// fan-cooled handhelds, devices without a headroom forecast (AYN Thor) and the five-second cooling timer.
#include <cassert>
#include <cmath>
#include <cstdio>

#include "platform/heat_guard.h"

using namespace heat_guard;

static Temperatures temps(float battery, float core) {
    Temperatures t;
    t.battery = battery;
    t.hottest_core = core;
    return t;
}

int main() {
    // limits
    assert(limits(kPhone, kNormal).pause == 0.72f && limits(kPhone, kNormal).resume == 0.60f);
    assert(limits(kFanHandheld, kNormal).pause == 1.00f && limits(kFanHandheld, kRelaxed).pause == 1.10f);
    assert(!limits(kFanHandheld, kOff).active && !limits(kPhone, kOff).active);
    assert(parse("relaxed") == kRelaxed && parse("2") == kOff && parse("x") == kNormal && parse(nullptr) == kNormal);
    assert(parse_device("fan") == kFanHandheld && parse_device("phone") == kPhone && parse_device(nullptr) == kPhone);

    // phones: headroom alone, with hysteresis; NaN keeps the state
    const Limits phone = limits(kPhone, kNormal);
    assert(!next_paused(false, 0.71f, phone) && next_paused(false, 0.72f, phone));
    assert(next_paused(true, 0.65f, phone) && !next_paused(true, 0.59f, phone));
    assert(!next_paused(false, NAN, phone) && next_paused(true, NAN, phone));
    // phones never need temperatures: 0.9 pauses whatever they read
    assert(next_paused(false, 0.9f, phone, kPhone, Temperatures{}) && next_paused(false, 0.9f, phone, kPhone, temps(25, 40)));

    // fan handhelds with a forecast: a high headroom needs a real temperature (Odin 3: 1.07 at the start, cold)
    const Limits fan = limits(kFanHandheld, kNormal);
    assert(!next_paused(false, 1.07f, fan, kFanHandheld, temps(30, 60)));
    assert(next_paused(false, 1.07f, fan, kFanHandheld, temps(41, 60)));
    assert(next_paused(false, 1.07f, fan, kFanHandheld, temps(30, 91)));
    assert(!next_paused(false, 1.07f, fan, kFanHandheld, Temperatures{}));  // unknown temperatures: no new pause
    assert(next_paused(true, 1.07f, fan, kFanHandheld, temps(39, 70)));     // not clearly cool yet
    assert(!next_paused(true, 1.07f, fan, kFanHandheld, temps(37, 70)));    // cool: may resume
    assert(!next_paused(false, 0.95f, fan, kFanHandheld, temps(45, 95)));   // headroom below the limit

    // fan handhelds without a forecast (AYN Thor): the temperatures alone
    assert(!next_paused(false, NAN, fan, kFanHandheld, temps(31, 69)));
    assert(next_paused(false, NAN, fan, kFanHandheld, temps(40, 69)));
    assert(next_paused(false, NAN, fan, kFanHandheld, temps(NAN, 90)));
    assert(next_paused(true, NAN, fan, kFanHandheld, temps(37, 85)));
    assert(!next_paused(true, NAN, fan, kFanHandheld, temps(37, 79)));
    assert(next_paused(true, NAN, fan, kFanHandheld, Temperatures{}) && !next_paused(false, NAN, fan, kFanHandheld, Temperatures{}));
    // relaxed: 42 C battery, 95 C cores
    const Limits fanRelaxed = limits(kFanHandheld, kRelaxed);
    assert(!next_paused(false, NAN, fanRelaxed, kFanHandheld, temps(41, 92), kRelaxed));
    assert(next_paused(false, NAN, fanRelaxed, kFanHandheld, temps(42, 70), kRelaxed));
    // off never pauses
    assert(!next_paused(true, NAN, limits(kFanHandheld, kOff), kFanHandheld, temps(50, 100)));

    // needs_temperatures: only on fan handhelds, and only when they decide
    assert(needs_temperatures(false, NAN, fan, kFanHandheld));
    assert(needs_temperatures(false, 1.2f, fan, kFanHandheld) && !needs_temperatures(false, 0.5f, fan, kFanHandheld));
    assert(!needs_temperatures(false, NAN, phone, kPhone) && !needs_temperatures(false, NAN, limits(kFanHandheld, kOff), kFanHandheld));

    // the state: a pause holds until five seconds of cool samples in a row (Thor, no forecast)
    State s;
    assert(!s.update(NAN, fan, kFanHandheld, temps(31, 70), 0));
    assert(s.update(NAN, fan, kFanHandheld, temps(41, 70), 1000));
    assert(s.update(NAN, fan, kFanHandheld, temps(37, 75), 2000));   // cool from here
    assert(s.update(NAN, fan, kFanHandheld, temps(37, 75), 3000));
    assert(s.update(NAN, fan, kFanHandheld, Temperatures{}, 4000));  // no reading: the count starts again
    for (int t = 5000; t < 10000; t += 1000) assert(s.update(NAN, fan, kFanHandheld, temps(37, 75), t));
    assert(!s.update(NAN, fan, kFanHandheld, temps(37, 75), 10000));
    // a sampling gap restarts the count
    State g;
    assert(g.update(NAN, fan, kFanHandheld, temps(41, 70), 0));
    assert(g.update(NAN, fan, kFanHandheld, temps(37, 70), 1000));
    assert(g.update(NAN, fan, kFanHandheld, temps(37, 70), 6000));  // 5 s gap
    assert(g.update(NAN, fan, kFanHandheld, temps(37, 70), 7000));
    // turning the guard off releases at once
    assert(!g.update(NAN, limits(kFanHandheld, kOff), kFanHandheld, temps(41, 70), 8000));

    std::puts("heat_guard_test: ok");
    return 0;
}
