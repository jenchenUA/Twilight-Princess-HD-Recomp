#!/usr/bin/env python3
"""Cemu graphic pack patches (patches.txt) for the recompiled game.

    # what a pack offers and whether it fits this executable
    python3 tools/cemu_patches/cemu_patches.py list game/code/Zelda.rpx PACK_DIR...

    # resolve the chosen packs into build/cemu_patches.json, then recompile with it
    python3 tools/cemu_patches/cemu_patches.py resolve game/code/Zelda.rpx -o build/cemu_patches.json \\
        PACK_DIR "PACK_DIR::Category=Preset name" ...
    python3 tools/recomp/recomp.py game/code/Zelda.rpx build/gen --cemu-patches build/cemu_patches.json

A pack argument is a folder with rules.txt (and patches.txt); "::" after it chooses presets:
"DIR::Name" for a pack without categories, "DIR::Category=Name,Other=Name" otherwise. A text file
(--packs-file FILE) can list the same arguments, one per line ('#' comments).

How the result is used:
  - writes into .text and every code cave are applied to the code before it is translated to C, so
    code patches cost nothing at run time; changing them means running recomp.py again;
  - every write (code and data) is also stored in build/gen/table.c and copied into guest
    memory right after the executable is loaded, so data patches (.float, .int, preset values in
    .rodata/.data) behave exactly as in Cemu.
Graphic rules and shader replacements of a pack are handled by the runtime's mod manager
(runtime/src/mods/cemu_pack.cpp); this tool only does patches.txt.
"""
import argparse
import hashlib
import json
import os
import sys

here = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, here)
sys.path.insert(0, os.path.dirname(here))

import packs as P  # noqa: E402
from rpx import Rpx  # noqa: E402

# code caves go right after .text, inside the runtime's direct dispatch window (0x02000000-0x03000000,
# runtime/src/core.cpp dispatch::kTextSize), so calls into them are as fast as calls into game code
DISPATCH_END = 0x03000000


def default_title(rpx_path):
    app = os.path.join(os.path.dirname(rpx_path), "app.xml")
    if os.path.exists(app):
        import re
        m = re.search(r"<title_id[^>]*>([0-9A-Fa-f]{16})<", open(app, encoding="utf-8", errors="replace").read())
        if m:
            tid = m.group(1).lower()
            # an update (0005000e...) runs the base title's code; packs list the base title id
            return tid[:7] + "0" + tid[8:] if tid.startswith("0005000e") else tid
    return "000500001019e500"


def parse_spec(spec):
    folder, _, presets = spec.partition("::")
    choices = {}
    if presets:
        for part in presets.split(","):
            if "=" in part:
                cat, name = part.split("=", 1)
                choices[cat.strip()] = name.strip()
            else:
                choices[""] = part.strip()
    return folder, choices


def read_specs(args):
    specs = list(args.packs)
    if args.packs_file:
        for line in open(args.packs_file, encoding="utf-8"):
            line = line.split("#", 1)[0].strip()
            if line:
                specs.append(line)
    return specs


def cmd_list(args):
    crc = P.module_crc(args.rpx)
    title = args.title or default_title(args.rpx)
    print("executable %s: module checksum %08X, title %s" % (args.rpx, crc, title))
    for folder in read_specs(args):
        folder = parse_spec(folder)[0]
        try:
            pack = P.Pack(folder)
        except P.PackError as e:
            print("\n%s: %s" % (folder, e))
            continue
        print("\n%s (%s)" % (pack.name, folder))
        print("  title: %s" % ("yes" if pack.targets(title) else "NO, the pack is for other titles"))
        if not pack.groups:
            print("  patches.txt: none (graphics rules and shaders only, see the in-game Mods menu)")
        for g in pack.groups:
            ok = crc in g.module_matches or g.rpx_only
            print("  [%s] %s%s" % (g.name, "applies" if ok else "skipped (moduleMatches %s)" %
                                   ", ".join("%08X" % m for m in g.module_matches),
                                   ", code cave %d bytes" % g.cave_size if g.cave_size else ""))
        for cat in pack.categories():
            names = [p.name + (" (default)" if p.default else "") for p in pack.presets if p.category == cat]
            print("  presets%s: %s" % (" '%s'" % cat if cat else "", "; ".join(names)))
    return 0


def cmd_resolve(args):
    rpx = Rpx(args.rpx)
    module = P.Module(rpx)
    crc = P.module_crc(args.rpx)
    title = args.title or default_title(args.rpx)
    selected = []
    for spec in read_specs(args):
        folder, choices = parse_spec(spec)
        pack = P.Pack(folder)
        if not pack.targets(title):
            raise P.PackError("%s is not made for title %s (titleIds: %s)" % (
                pack.name, title, ", ".join("%016X" % t for t in sorted(pack.title_ids))))
        selected.append((pack, choices))
    text_lo, text_hi = module.text
    cave_base = (text_hi + 255) & ~255
    res = P.resolve_packs(selected, module, crc, cave_base, DISPATCH_END)

    # entries: code cave labels that start code (not data), so data pointers into caves can be called
    entries = set()
    for pack, _ in selected:
        for g in pack.groups:
            base = next((b for b, _s, pn, gn in res.caves if pn == pack.name and gn == g.name), None)
            if base is None:
                continue
            ents = g.entries
            for i, e in enumerate(ents):
                if e.kind == "label" and e.addr is not None and e.addr < P.CODECAVE_MAX_OFFSET:
                    nxt = next((x for x in ents[i + 1:] if x.kind == "insn"), None)
                    if nxt is not None and not nxt.text.lstrip().startswith(".") and nxt.addr == e.addr:
                        entries.add(base + e.addr)
    entries |= res.entries
    # overlapping writes are almost always two packs fighting over one address
    seen = {}
    for addr, data, pn, gn in res.writes:
        for a in range(addr, addr + len(data)):
            if a in seen and seen[a] != (pn, gn):
                print("warning: %s [%s] and %s [%s] both write %08X; the later one wins" % (seen[a] + (pn, gn, a)))
                break
            seen[a] = (pn, gn)

    code = [(a, d.hex()) for a, d, _p, _g in res.writes if text_lo <= a < DISPATCH_END]
    out = {
        "format": 1,
        "executable": os.path.basename(args.rpx),
        "module_crc": "%08X" % crc,
        "title": title,
        "packs": [{"folder": os.path.abspath(p.folder), "name": p.name, "presets": c,
                   "variables": p.variables(c)} for p, c in selected],
        "applied": ["%s [%s]" % x for x in res.applied],
        "skipped": ["%s [%s]: %s" % x for x in res.skipped],
        "caves": [{"base": b, "size": s, "pack": pn, "group": gn} for b, s, pn, gn in res.caves] +
                 ([{"base": min(res.thunks.values()), "size": len(res.thunks) * P.Thunks.SIZE,
                    "pack": "import thunks", "group": ""}] if res.thunks else []),
        "writes": [{"addr": a, "data": d.hex(), "pack": pn, "group": gn,
                    "section": module.section_of(a) or ("import thunk" if pn == "import thunk" else "code cave")}
                   for a, d, pn, gn in res.writes],
        "entries": sorted(entries),
        # identifies what the translated code depends on: recomp.py stores it, the runtime compares
        "code_hash": hashlib.sha256(json.dumps([sorted(code), sorted(entries)]).encode()).hexdigest()[:16],
    }
    os.makedirs(os.path.dirname(os.path.abspath(args.output)), exist_ok=True)
    with open(args.output, "w") as f:
        json.dump(out, f, indent=1)
    print("module checksum %08X: %d group(s) applied, %d skipped, %d writes (%d in code), %d code cave bytes -> %s" % (
        crc, len(res.applied), len(res.skipped), len(res.writes), len(code),
        sum(s for _b, s, _p, _g in res.caves), args.output))
    for s in out["skipped"]:
        print("  skipped " + s)
    return 0


def main():
    if len(sys.argv) < 2 or sys.argv[1] not in ("list", "resolve"):
        print(__doc__)
        return 2
    cmd = sys.argv[1]
    ap = argparse.ArgumentParser(prog="cemu_patches.py " + cmd)
    ap.add_argument("rpx")
    ap.add_argument("packs", nargs="*")
    ap.add_argument("--packs-file")
    ap.add_argument("--title", help="title id the packs must list (default: from code/app.xml)")
    if cmd == "resolve":
        ap.add_argument("-o", "--output", default="build/cemu_patches.json")
    args = ap.parse_intermixed_args(sys.argv[2:])
    try:
        return cmd_list(args) if cmd == "list" else cmd_resolve(args)
    except P.PackError as e:
        print("error: %s" % e, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
