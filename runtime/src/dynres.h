// Dynamic resolution (Settings > Graphics > Dynamic resolution): while the GPU holds the game below
// its frame rate, the renderer draws at a lower resolution (down to the chosen minimum, a fraction of
// the internal resolution); with room again it goes back up. Decision logic: dynres_core.h.
// Off (the default) leaves everything as before: the factor is exactly 1 and no GPU timing is added.
// From the Wind Waker HD recomp (idea: GreenNaugahyde's Android fork); Vulkan only here.
#pragma once
#include <cstdint>
#include <string>

namespace dynres {

// the setting: the lowest factor of the internal resolution, 0 = off (0.75 or 0.5). Any thread.
void set_min(float factor);
float min_factor();
bool on();
bool min_from_env();  // TPHD_DYNRES_MIN chose it for this run (the saved setting is not applied)

// GPU timing (renderer, any thread): one command buffer's GPU interval in ns of the GPU clock.
// Reported only while on() (the renderer adds no timing work while off).
void gpu_interval(double startNs, double endNs);

// render thread, once per frame at the frame boundary (latch_res_scale): decides and returns the
// factor for the next frame. `base` is the internal resolution (for the log and the overlay).
float latch(uint64_t frame, float base);
float factor();  // the factor in effect (any thread)

// the overlay's line ("Dynamic resolution: ...")
std::string status();

}  // namespace dynres
