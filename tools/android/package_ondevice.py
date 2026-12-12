#!/usr/bin/env python3
"""Package what the Android setup app needs to build the game on the device, with no game code in the APK.

Inputs:
  --build     a game-free Android build (android/build_native.sh with NO_GAME=1, GEN_DIR=build/gen-stub): its
              runtime objects and libraries, and the exact libmain.so link line, are packaged; libgamecode.a (the
              placeholder game code) becomes {gamecode}, the objects the device compiles from the user's own game.
  --compiler-apk  the Wind Waker HD recomp's Android release APK (github.com/ZeldaWWHDRecomp/ZeldaWWHDRecomp,
              MPL-2.0): its Android-hosted clang / ld.lld (LLVM 20.1.8, Apache-2.0 with LLVM exception), the NDK
              sysroot and the CPython 3.14 build from python.org (PSF license). Checked by its SHA-256.

Outputs (git-ignored):
  android/app/libs/arm64-v8a/libtphd-{clang,ld.lld,python}-driver.so and libpython3.14.so with its helpers: Android
      runs programs only from the APK's library folder
  android/app/ondevice-assets/: runtime-sdk.zip (objects, headers, link line, compile flags), python-src.zip (the
      recompiler), toolchain-data.zip (sysroot, clang headers), python-home.zip (the standard library), licenses
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]
# WindWakerHD-v0.6.2-android-arm64.apk (its release's SHA256SUMS.txt)
COMPILER_APK_SHA256 = "9b3edcf6fff02407b905b464852068bd2ecb991141f284fc3bc91fe0f2a08bce"
# APK library -> our name; lld picks its ELF flavour from the "-ld.lld-" part of the name
EXECUTABLES = {"libwwhd-clang-driver.so": "libtphd-clang-driver.so",
               "libwwhd-ld.lld-driver.so": "libtphd-ld.lld-driver.so",
               "libwwhd-python-driver.so": "libtphd-python-driver.so"}
LIBRARIES = ("libpython3.14.so", "libcrypto_python.so", "libssl_python.so", "libsqlite3_python.so")
ASSETS = ("toolchain-data.zip", "python-home.zip")
PYTHON_SOURCES = ["tools/rpx.py", "tools/recomp/recomp.py", "tools/recomp/analyze.py", "tools/recomp/ppc2c.py",
                  "tools/cemu_patches/cemu_patches.py", "tools/cemu_patches/packs.py", "tools/cemu_patches/asm.py",
                  "tools/cemu_patches/expr.py"]


def digest(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def ninja_commands(build, target):
    out = subprocess.check_output(["ninja", "-C", str(build), "-t", "commands", target], text=True)
    return [part.strip() for line in out.splitlines() for part in line.split(" && ")]


def expand(build, args):
    result = []
    for a in args:
        if a.startswith("@"):
            result.extend(shlex.split((build / a[1:]).read_text()))
        else:
            result.append(a)
    return result


def link_recipe(build, sdk, strip):
    """the libmain.so link line: objects and libraries copied into sdk/ (order kept), host options dropped"""
    lines = [c for c in ninja_commands(build, "tphd") if re.search(r"(^|\s)-o\s+libmain\.so(\s|$)", c)]
    if len(lines) != 1:
        raise SystemExit("cannot find the libmain.so link command")
    args = iter(expand(build, shlex.split(lines[0]))[1:])
    recipe, copied, gamecode = [], {}, 0
    for a in args:
        if a == "-o":
            next(args)
            recipe += ["-o", "{out}"]
        elif a.startswith(("--target=", "--sysroot=", "--gcc-toolchain=", "-Wl,-rpath,")) or a == "-g":
            continue
        elif a == "-Xlinker":
            v = next(args)
            if not v.startswith("--dependency-file="):
                recipe += [a, v]
        elif a.startswith("-Wl,-soname,"):
            recipe.append("-Wl,-soname,libtphdgame.so")
        elif a.startswith("-"):
            recipe.append(a)
        else:
            src = (build / a).resolve()
            if src.name == "libgamecode.a":
                gamecode += 1
                recipe.append("{gamecode}")
                continue
            if src.suffix not in (".o", ".a", ".so") or not src.is_file():
                raise SystemExit("unexpected link input: " + a)
            if src not in copied:
                # a shared library keeps its name: its SONAME is what the game loads from the APK
                rel = Path("lib") / src.name if src.suffix == ".so" else \
                    Path("obj" if src.suffix == ".o" else "lib") / ("%d-%s" % (len(copied), src.name))
                (sdk / rel).parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(src, sdk / rel)
                subprocess.run([str(strip), "--strip-debug", str(sdk / rel)], check=True)
                copied[src] = "{sdk}/" + rel.as_posix()
            recipe.append(copied[src])
    if gamecode != 1 or "-shared" not in recipe:
        raise SystemExit("incomplete link line")
    return recipe + ["-Wl,-z,max-page-size=16384"]


def gamecode_flags(build):
    """the flags the build compiles a generated source with, include folders as {sdk}/include and {gen}"""
    lines = [c for c in ninja_commands(build, "gamecode") if re.search(r"code_000\.c(\s|$)", c)]
    if not lines:
        raise SystemExit("cannot find the game code compile command")
    args = iter(shlex.split(lines[0])[1:])
    flags = []
    for a in args:
        if a in ("-o", "-c", "-MF", "-MT"):
            next(args)
        elif a in ("-MD", "-MMD", "-g") or a.startswith(("--target=", "--sysroot=", "--gcc-toolchain=")):
            continue
        elif a.startswith("-I"):
            path = Path(a[2:]).resolve()
            if path == (ROOT / "runtime/include").resolve():
                flags.append("-I{sdk}/include")
            elif path.name.startswith("gen"):
                flags.append("-I{gen}")
            else:
                raise SystemExit("unexpected include folder: " + a)
        elif a.startswith("-"):
            flags.append(a)
    return flags


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--build", type=Path, default=ROOT / "android/build/sdk/game")
    p.add_argument("--compiler-apk", type=Path, required=True)
    p.add_argument("--ndk", type=Path, required=True)
    a = p.parse_args()
    build = a.build.resolve()
    strip = next(a.ndk.glob("toolchains/llvm/prebuilt/*/bin/llvm-strip"))
    assets = ROOT / "android/app/ondevice-assets"
    libs = ROOT / "android/app/libs/arm64-v8a"
    if digest(a.compiler_apk) != COMPILER_APK_SHA256:
        raise SystemExit("%s is not WindWakerHD-v0.6.2-android-arm64.apk (SHA-256 differs)" % a.compiler_apk)
    shutil.rmtree(assets, ignore_errors=True)
    assets.mkdir(parents=True)
    libs.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory() as tmp:
        sdk = Path(tmp) / "sdk"
        manifest = {"schema": 1, "link": link_recipe(build, sdk, strip), "cflags": gamecode_flags(build)}
        shutil.copytree(ROOT / "runtime/include", sdk / "include")
        (sdk / "manifest.json").write_text(json.dumps(manifest, indent=1))
        write_zip(assets / "runtime-sdk.zip", sdk)
        src = Path(tmp) / "python"
        for rel in PYTHON_SOURCES + [str(h.relative_to(ROOT)) for h in sorted((ROOT / "tools/recomp").glob("hooks*.txt"))]:
            (src / rel).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / rel, src / rel)
        write_zip(assets / "python-src.zip", src)

    with zipfile.ZipFile(a.compiler_apk) as apk:
        for name, ours in EXECUTABLES.items():
            (libs / ours).write_bytes(apk.read("lib/arm64-v8a/" + name))
        for name in LIBRARIES:
            (libs / name).write_bytes(apk.read("lib/arm64-v8a/" + name))
        for name in ASSETS:
            (assets / name).write_bytes(apk.read("assets/" + name))
        lic = assets / "licenses"
        lic.mkdir()
        for info in apk.infolist():
            if info.filename.startswith(("assets/licenses/", "assets/extractor-licenses/")) and not info.is_dir():
                (lic / Path(info.filename).name).write_bytes(apk.read(info))
    # each asset's SHA-256: the app re-extracts a folder when its archive changed
    stamps = {f.name: digest(f) for f in sorted(assets.glob("*.zip"))}
    (assets / "ondevice.json").write_text(json.dumps(stamps, indent=1))
    print("packaged:", ", ".join("%s %.1f MB" % (f.name, f.stat().st_size / 1e6) for f in sorted(assets.glob("*.zip"))))


def write_zip(path, folder):
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
        for f in sorted(folder.rglob("*")):
            if f.is_file():
                z.write(f, f.relative_to(folder).as_posix())


if __name__ == "__main__":
    main()
