// SDL host (Windows, Linux, Android): the TV window's display refresh rate for frame interpolation
// (interp::output_fps caps 120/240 fps to it). Polled by the SDL main loop (gfx/vulkan/backend.cpp).
// The AppKit host reports it in gfx/display.mm.
//
// Android: phones with 90/120 Hz screens often run an app at 60 Hz unless it asks for more. While
// frame interpolation draws more than 60 fps, the game asks for a display mode with at least that
// rate (TphdActivity.requestRefreshRate), and leaves the choice to the system again otherwise. The
// rate in use is read from the display itself (SDL's value is only updated with the surface size).
#include "display_rate.h"

#include <SDL3/SDL.h>

#include <algorithm>
#include <cmath>

#include "../interp.h"
#include "../runtime.h"

#ifdef __ANDROID__
#include <android/native_window.h>
#include <jni.h>
#endif

namespace display_rate {
namespace {
#ifdef __ANDROID__
// static float/void methods of TphdActivity (the game's activity class)
jclass activity_class(JNIEnv* env) {
    jobject activity = (jobject)SDL_GetAndroidActivity();
    if (!activity) return nullptr;
    jclass cls = env->GetObjectClass(activity);
    env->DeleteLocalRef(activity);
    return cls;
}
float call_float(const char* name) {
    JNIEnv* env = (JNIEnv*)SDL_GetAndroidJNIEnv();
    if (!env) return 0;
    jclass cls = activity_class(env);
    if (!cls) return 0;
    float v = 0;
    if (jmethodID m = env->GetStaticMethodID(cls, name, "()F")) v = env->CallStaticFloatMethod(cls, m);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        v = 0;
    }
    env->DeleteLocalRef(cls);
    return v;
}
void request(float hz) {
    JNIEnv* env = (JNIEnv*)SDL_GetAndroidJNIEnv();
    if (!env) return;
    jclass cls = activity_class(env);
    if (!cls) return;
    if (jmethodID m = env->GetStaticMethodID(cls, "requestRefreshRate", "(F)V")) env->CallStaticVoidMethod(cls, m, (jfloat)hz);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(cls);
}
#endif
}  // namespace

#ifdef __ANDROID__
// The TV surface's own frame rate (Android 12+): the activity's preferred display mode alone was not enough
// on the AYN Thor, whose display stayed at 60 Hz with 120 fps chosen. As the Wind Waker HD recomp does
// (platform/display_rate.cpp, MPL-2.0): game content at exactly this rate (FIXED_SOURCE), switching modes even
// when the switch is not seamless (CHANGE_FRAME_RATE_ALWAYS); 0 hands the choice back to the system. Sent when
// the rate or the surface changes, and again (at most twice) when the display stays lower for 3 s.
static void request_surface(SDL_Window* tv, int hz, int actualHz) {
    auto* window = tv ? static_cast<ANativeWindow*>(SDL_GetPointerProperty(
        SDL_GetWindowProperties(tv), SDL_PROP_WINDOW_ANDROID_WINDOW_POINTER, nullptr)) : nullptr;
    static ANativeWindow* sentWindow = nullptr;
    static int sentHz = -1, resends = 0;
    static uint64_t sentAt = 0;
    if (!window) { sentWindow = nullptr; return; }
    const uint64_t now = SDL_GetTicks();
    bool again = false;
    if (window == sentWindow && hz == sentHz) {
        if (hz <= 60 || actualHz <= 0 || actualHz >= hz - 1 || resends >= 2 || now - sentAt < 3000) return;
        again = true;
        ++resends;
    } else resends = 0;
    sentWindow = window;
    sentHz = hz;
    sentAt = now;
    const int result = ANativeWindow_setFrameRateWithChangeStrategy(window, float(hz),
        ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, ANATIVEWINDOW_CHANGE_FRAME_RATE_ALWAYS);
    if (result != 0) LOG("[display] surface frame-rate request %d Hz failed (%d)", hz, result);
    else if (hz) LOG("[display] surface frame rate %d Hz requested%s", hz, again ? " again (the display stayed at a lower rate)" : "");
}
#endif

void poll(SDL_Window* tv) {
#ifdef __ANDROID__
    // the rate interpolation wants: the chosen 120/240 fps, capped to what the display offers
    static int requested = -1, maxHz = 0;
    if (!maxHz) maxHz = (int)std::lround(call_float("maxRefreshRate"));
    const int want = interp::mode() == 1 && interp::fps() > 60 && maxHz > 60 ? std::min(interp::fps(), maxHz) : 0;
    if (want != requested) {
        requested = want;
        request((float)want);
        if (want) LOG("[display] %d fps frame interpolation: asking for a %d Hz display mode (the display offers up to %d Hz)", interp::fps(), want, maxHz);
    }
    static int actualHz = 0;
    request_surface(tv, want, actualHz);
    actualHz = (int)std::lround(call_float("displayRefreshRate"));
    interp::set_display_hz(actualHz);
#else
    const SDL_DisplayID id = tv ? SDL_GetDisplayForWindow(tv) : SDL_GetPrimaryDisplay();
    const SDL_DisplayMode* m = id ? SDL_GetCurrentDisplayMode(id) : nullptr;
    interp::set_display_hz(m ? (int)std::lround(m->refresh_rate) : 0);
#endif
}
}  // namespace display_rate
