# Android (AYN Thor, Odin 3)

The Android app is the same runtime as the Linux build (Vulkan renderer, SDL3 host) in an `SDLActivity`
(`android/`). It was brought back from the Wind Waker HD port the project started from and tuned for
the AYN Thor (Snapdragon 8 Gen 2, Adreno 740, a second 3.92" screen below the main one).

There are two ways to build it:

- **The setup app** (no game code in the APK): you choose your dump in the app and the device builds the
  game itself, once.
- **A build from your computer**: the APK contains the game's translated code, so it is built from your
  own game and must not be shared.

## The setup app

The app opens on a setup screen until the game is prepared; after that the app icon starts the game directly.
The setup screen comes back when there is something to do (a new app version, a crash report to offer), from the
drawer in the game, and from the icon's **Settings** shortcut (hold the icon), for when the game does not start.
**Choose dump file** opens Android's file picker, so the dump can be in any
folder (Download, an SD card, a USB drive):

- a Cemu archive (`.wua`, the USA game, title `000500001019e500`), or
- a disc image (`.wud` / `.wux`): the app then asks for a keys file (Cemu's `keys.txt`) and finds the disc key
  and the common key in it.

The app then prepares the game on the device: it copies the dump into its own storage (Android lets other
programs open the chosen file only through the app) and extracts it to `files/game/`, translates
`code/Zelda.rpx` to C (`tools/recomp/recomp.py`, run by the APK's Python), compiles the C files with the APK's
clang (`-O3 -ffp-contract=off`, as on the computer) and links them with the runtime package into
a library in `no_backup/ondevice/libs/`. **Play** turns on when that is done. On the AYN Thor this took
about 6 minutes (translation under a minute, compiling about 5 with 5 compilers at a time, linking a few seconds). A progress notification stays while it runs, so you can leave the app; **Cancel** stops it, and
**Prepare the game** continues where it stopped (compiled files are kept). Compiled files are named by their
contents (`OnDeviceGame`), so a later change compiles only the sources that differ: another preset of a code
pack took 18 seconds on the Thor (2 of 110 sources). The last 4 game libraries are kept as well (1 when less
than 3 GB are free): packs and presets that were built before are ready at once. An app update with a new
runtime only links the game again. When the game files are already in `files/game/` (copied over USB), **Prepare
the game** builds from them without a dump.

Build the setup app:

```sh
python3 tools/recomp/stubgen.py build/gen-stub
NO_GAME=1 GEN_DIR=$PWD/build/gen-stub OUT=$PWD/android/build/sdk CPU=cortex-a78 bash android/build_native.sh
python3 tools/android/package_ondevice.py --build android/build/sdk/game \
    --compiler-apk WindWakerHD-v0.6.2-android-arm64.apk --ndk ~/Library/Android/sdk/ndk/30.0.16248370
(cd android && ./gradlew assembleRelease)
```

`package_ondevice.py` packages the runtime's objects and its exact link line (`runtime-sdk.zip`; the placeholder
game code becomes the device's objects), the recompiler (`python-src.zip`), and takes the Android-hosted
clang/lld (LLVM 20.1.8), the NDK sysroot and CPython 3.14 from the Wind Waker HD recomp's Android release APK
(`WindWakerHD-v0.6.2-android-arm64.apk` from github.com/ZeldaWWHDRecomp/ZeldaWWHDRecomp, checked by its SHA-256;
its licenses go to the APK's `assets/licenses`). Android runs programs only from the APK's library folder, so
the compiler, the linker, Python and the extractor are `lib*-driver.so` files there. They run through
`libtphd-notag-driver.so` (`tools/android/notag.c`), which turns tagged heap pointers off first: lld aborts
with "Pointer tag ... was truncated" otherwise.

**Cemu packs** adds packs from a folder chosen with Android's picker: one pack (a folder with `rules.txt`) or a
folder of packs. Android does not let apps pick `Android/data`, so copy Cemu's `graphicPacks` (or the packs you
want) to Download first. Packs with code (`patches.txt` or `*.asm`) are built into the game when it is
prepared (`cemu_patches.py resolve`, then `recomp.py --cemu-patches`); **Presets** picks theirs, and the screen
asks to prepare the game again after a change, unless that set was built before. Packs that only replace game files (translations, textures) go to
the mod manager's `Import` folder and are installed and enabled at the game's next start (Settings > Mods).

**Vulkan driver** adds an Adreno driver package (the ZIPs Cemu and other emulators use, such as Mesa Turnip:
`meta.json` names the library) or goes back to the system driver. The game loads the chosen one with
libadrenotools (`TPHD_VK_DRIVER`, set by the app), as the Wind Waker HD recomp does.

In the game, **Back** opens a drawer: **Continue**, **Settings** and **Quit the game**. Settings has the game's
and the app's language, Cemu packs with their presets, the Vulkan driver, the problem report and the setup
screen (for another dump). Changed packs or drivers show **Apply**, which restarts the game and builds new code
patches first when they need it. The D-pad moves in it, A presses, B or Back goes back a page or closes it.

## Build from your computer

```sh
python3 tools/recomp/recomp.py game/code/Zelda.rpx build/gen     # optionally --cemu-patches (cemu-patches.md)
CPU=cortex-a78 bash android/build_native.sh                      # libmain.so, libSDL3.so, libc++_shared.so
(cd android && ./gradlew assembleRelease)                        # android/app/build/outputs/apk/release
adb install -r android/app/build/outputs/apk/release/app-release.apk
```

Needs the Android SDK with NDK 30.0.16248370, platform 36 and build-tools 35.0.0, and JDK 17 or newer.
`CPU=cortex-a78` tunes the code for the Snapdragon 8 Gen 2's cores and still runs on any ARMv8.2 phone;
don't use `cortex-x3`, whose SVE instructions the Thor's kernel does not enable (SIGILL).

## GitHub builds

`.github/workflows/android.yml` builds the setup app on every push and pull request (the APK is kept as a build
artifact for 14 days) and, for a tag `v*`, publishes it as a GitHub release with its SHA-256. It runs the steps
above with placeholder game code, downloads the Wind Waker HD recomp's APK for the compiler and Python, and
fails if `tools/release/guard.py` finds anything from the game in the APK.

To sign it with your own key, so that each build installs over the previous one, add the repository secrets
`TPHD_KEYSTORE_BASE64` (`base64 -i release.jks`), `TPHD_KEYSTORE_PASSWORD`, `TPHD_KEY_ALIAS` and, if it differs
from the store's, `TPHD_KEY_PASSWORD`. The same variables (`TPHD_KEYSTORE` as a path) sign a local
`./gradlew assembleRelease`. Without them the APK has a debug key and can't update an app signed otherwise.

The app's own language (English or Ukrainian; Android's per-app language) is chosen with **App language** on
the setup screen or in the drawer; **Game language** chooses the game's text.

## Game files

Copy the extracted game (`code/`, `content/`, `meta/` of `game/`) to
`Android/data/org.tphdrecomp.tphd/files/game/` over USB (the app creates the folder at its first start).
Saves are in `files/save/user/` (`ZTP00.dat` to `ZTP02.dat`, `COMMON.dat`), the same files as Cemu's
`mlc01/usr/save/00050000/1019e500/user/80000001/`, so a Cemu save can be copied there. Settings and
caches are in `files/config/`; `files/env.txt` can set `TPHD_*` variables.

## One screen (AYN Odin 3, phones)

Without a second display the game plays with the Pro Controller (`TphdActivity.singleScreen` sets
`TPHD_PRO_CONTROLLER`): the game's start-up prompt takes the controller as the Pro Controller, and TP HD then
shows the map, the items and the rest of the GamePad's screen on the TV picture, so everything is on the one
screen; the view button (GamePad-only view) is hidden. A device with a second display (the Thor) keeps the GamePad
picture there.

## AYN Thor

- **Second screen.** The lower screen shows the GamePad picture, as the Wii U GamePad, and touching it
  is the GamePad's touch screen (`GamePadDisplay.java`, "Android second display" in
  `runtime/src/gfx/vulkan/backend.cpp`). The view button in the main screen's corner still cycles
  through GamePad screen / picture-in-picture / GamePad only / TV only; without a second display the
  GamePad screen entry is skipped.
- **Controller.** The built-in controller (2020:0111) prints A/B/X/Y in Nintendo positions; its mapping
  is corrected so the buttons do what they say (`runtime/src/platform/android_controller.h`).
- **Frame rate.** 60 fps (frame interpolation) is on by default; a long press on the view button turns
  it off. `platform/perf_hint.cpp` pauses it while the phone can't keep up.
