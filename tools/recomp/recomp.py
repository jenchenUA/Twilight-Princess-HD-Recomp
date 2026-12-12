#!/usr/bin/env python3
"""Statically recompile a Wii U RPX into C.

usage: recomp.py game/code/Zelda.rpx OUTDIR [--insns-per-file N]

Output:
  OUTDIR/funcs.h         prototypes of every recompiled function and import
  OUTDIR/code_NNN.c      recompiled functions
  OUTDIR/table.c         guest address -> host function table
  OUTDIR/imports.c       weak default implementations of imported functions
  OUTDIR/imports.json    import slot addresses (for the runtime loader)
  OUTDIR/report.txt      statistics and unhandled instructions
"""
import bisect
import collections
import filecmp
import shutil
import json
import os
import re
import sys

sys.path.insert(0, os.path.dirname(__file__))
from analyze import Program, sext
from ppc2c import translate, Unhandled
from rpx import R_PPC_ADDR16_HA, R_PPC_ADDR16_LO, R_PPC_ADDR16_HI


def c_ident(s):
    return re.sub(r"[^A-Za-z0-9_]", "_", s)


def branch_target(addr, w):
    """Static target of a non-linking b/bc, or None."""
    op = w >> 26
    if op == 18 and not (w & 1):
        return (sext(w & 0x03FFFFFC, 26) + (0 if w & 2 else addr)) & 0xFFFFFFFF
    if op == 16 and not (w & 1):
        return (sext(w & 0xFFFC, 16) + (0 if w & 2 else addr)) & 0xFFFFFFFF
    return None


# imported data objects get runtime-owned storage at fixed addresses
DATA_IMPORT_BASE = 0xC1000000
DATA_IMPORT_STRIDE = 0x1000


class Recompiler:
    def __init__(self, path, cemu_patches=None):
        self.cemu = cemu_patches
        self.p = Program(path, cemu_patches)
        self.p.discover()
        self.entries = set(self.p.entries)
        self.imports = {}  # slot address -> (lib, name, kind)
        self.data_import_addr = {}  # slot address -> runtime storage address
        for sym in self.p.rpx.symbols:
            if sym.import_lib and sym.type != 3:  # skip section symbols
                self.imports[sym.value] = (sym.import_lib, sym.name, sym.import_kind)
        for i, slot in enumerate(sorted(s for s, v in self.imports.items() if v[2] == "d")):
            self.data_import_addr[slot] = DATA_IMPORT_BASE + i * DATA_IMPORT_STRIDE
        self._imm_overrides()
        # game functions replaced by runtime hooks (tools/recomp/hooks.txt: one hex address per line)
        # plus optional extra lists (hooks_*.txt, e.g. debug probes)
        import glob
        here = os.path.dirname(os.path.abspath(__file__))
        self.hooks = set()
        # "@ADDR": instruction-level hook; site_ADDR(c) runs just before the instruction at ADDR
        # (also when ADDR is reached by a branch), so it can adjust what that instruction uses
        self.sites = set()
        for hp in [os.path.join(here, "hooks.txt")] + sorted(glob.glob(os.path.join(here, "hooks_*.txt"))):
            if not os.path.exists(hp):
                continue
            for line in open(hp):
                line = line.split("#")[0].strip()
                if line.startswith("@"):
                    self.sites.add(int(line[1:], 16))
                elif line:
                    self.hooks.add(int(line, 16))
        self._fixpoint()
        self._check_patches()

    def _check_patches(self):
        """A Cemu patch in a function the runtime replaces (hooks.txt) only takes effect where the hook
        calls the original code; say so instead of letting it fail silently."""
        if not self.p.patched:
            return
        hooked = sorted({self.func_of(a) for a in self.p.patched} & self.hooks)
        for h in hooked:
            print("warning: a Cemu patch changes f_%08X, which the runtime hooks (tools/recomp/hooks.txt): "
                  "it applies only where hook_%08X calls f_%08X_orig" % (h, h, h))
        for a in sorted(self.p.patched & self.sites):
            print("warning: a Cemu patch changes the instruction at %08X, which has a site hook (@%08X)" % (a, a))

    def _imm_overrides(self):
        """Resolve the immediates of instructions referencing imported symbols."""
        self.imm_override = {}
        for sec, addr, typ, sym, add in self.p.rpx.relocs:
            if not sym.import_lib or sec.name != ".text" or (addr & ~3) in self.p.patched:
                continue
            s = (self.data_import_addr.get(sym.value, sym.value) + add) & 0xFFFFFFFF
            v = {R_PPC_ADDR16_HA: ((s + 0x8000) >> 16) & 0xFFFF,
                 R_PPC_ADDR16_LO: s & 0xFFFF,
                 R_PPC_ADDR16_HI: s >> 16}.get(typ)
            if v is not None:
                self.imm_override[addr & ~3] = v

    def _bounds(self):
        self.sorted_entries = sorted(self.entries)

    def func_of(self, a):
        i = bisect.bisect_right(self.sorted_entries, a) - 1
        return self.sorted_entries[i] if i >= 0 else None

    def func_end(self, start):
        i = bisect.bisect_right(self.sorted_entries, start)
        return self.sorted_entries[i] if i < len(self.sorted_entries) else self.p.text_hi

    def _fixpoint(self):
        """Branch targets that land inside another function become entries."""
        rounds = 0
        while True:
            self._bounds()
            new = set()
            for i, w in enumerate(self.p.words):
                a = self.p.text_lo + 4 * i
                t = branch_target(a, w)
                if t is None or not self.p.in_text(t) or t in self.entries:
                    continue
                if self.func_of(t) != self.func_of(a):
                    new.add(t)
            rounds += 1
            if not new:
                break
            self.entries |= new
        self.fixpoint_rounds = rounds
        self._bounds()

    # --- callbacks used by ppc2c.translate ---
    def branch(self, addr, tgt):
        if addr in self.p.import_calls:  # tail call into an imported function
            lib, name, slot = self.p.import_calls[addr]
            self.used_imports.add(slot)
            return "MUSTTAIL return %s(c);" % self.imp_name(slot)
        if self.cur_start <= tgt < self.cur_end:
            self.labels.add(tgt)
            if tgt <= addr:  # loop back-edge: re-read guest memory (spin waits, see PPC_LOOP in ppc.h)
                return "PPC_LOOP(); goto L_%08X;" % tgt
            return "goto L_%08X;" % tgt
        if tgt in self.entries:
            return "MUSTTAIL return f_%08X(c);" % tgt
        return "c->pc = 0x%08Xu; MUSTTAIL return ppc_dispatch(c);" % tgt

    def call(self, addr, tgt):
        if addr in self.p.import_calls:
            lib, name, slot = self.p.import_calls[addr]
            self.used_imports.add(slot)
            return "%s(c);" % self.imp_name(slot)
        if addr in self.p.undef_calls:
            return "ppc_unimplemented(c, 0x%08Xu, 0); /* call to undefined symbol */" % addr
        if tgt in self.entries:
            return "f_%08X(c);" % tgt
        return "c->pc = 0x%08Xu; ppc_dispatch(c);" % tgt

    def ret(self):
        return "return;"

    def indirect_jump(self, addr):
        jt = self.p.jump_tables.get(addr)
        if jt:
            base, count = jt
            cases = []
            for i in range(count):
                slot = base + 4 * i
                if self.cur_start <= slot < self.cur_end:
                    self.labels.add(slot)
                    cases.append("case 0x%08Xu: goto L_%08X;" % (slot, slot))
            back = any(self.cur_start <= base + 4 * i <= addr for i in range(count))  # may loop: see branch()
            return "%sswitch (c->ctr) { %s } c->pc = c->ctr; MUSTTAIL return ppc_dispatch(c);" % (
                "PPC_LOOP(); " if back else "", " ".join(cases))
        return "c->pc = c->ctr; MUSTTAIL return ppc_dispatch(c);"

    def imp_name(self, slot):
        lib, name, kind = self.imports[slot]
        return "imp_%s_%s" % (c_ident(lib.replace(".rpl", "")), c_ident(name))

    # --- emission ---
    def emit_function(self, start):
        self.cur_start, self.cur_end = start, self.func_end(start)
        self.labels = set()
        body = []
        for a in range(start, self.cur_end, 4):
            w = self.p.word(a)
            try:
                s = translate(a, w, self)
            except Unhandled as e:
                self.unhandled[str(e)] += 1
                s = "ppc_unimplemented(c, 0x%08Xu, 0x%08Xu);" % (a, w)
            body.append((a, w, s))
        # restrict: guest memory never aliases the register file, so the compiler may keep
        # registers in host registers across guest loads/stores
        hooked = start in self.hooks
        fname = "f_%08X_orig" % start if hooked else "f_%08X" % start
        out = []
        if hooked:
            # runtime hook: callers reach hook_X, which may call the original code (f_X_orig)
            out.append("void f_%08X(Cpu* __restrict c) { hook_%08X(c); }\n" % (start, start))
        out += ["void %s(Cpu* __restrict c) {" % fname, "    PPC_ENTER(0x%08Xu);" % start]
        for a, w, s in body:
            if a in self.labels:
                out.append("L_%08X: ;" % a)
            if a in self.sites:
                out.append("    site_%08X(c);" % a)
            out.append("    %s /* %08X: %08X */" % (s, a, w))
        # fall through into the next function
        if self.cur_end < self.p.text_hi:
            # code falling into a hooked function continues with its original code
            nxt = "f_%08X_orig" % self.cur_end if self.cur_end in self.hooks else "f_%08X" % self.cur_end
            out.append("    MUSTTAIL return %s(c);" % nxt)
        else:
            out.append("    ppc_unimplemented(c, 0x%08Xu, 0); /* fell off end of text */" % self.cur_end)
        out.append("}")
        return "\n".join(out), len(body)

    def run(self, outdir, per_file):
        """Writes into a scratch folder first and then only replaces the files whose contents changed,
        so a rebuild after a small change (another Cemu patch preset, a hook) recompiles little."""
        final = outdir
        outdir = final.rstrip("/") + ".new"
        shutil.rmtree(outdir, ignore_errors=True)
        os.makedirs(outdir, exist_ok=True)
        try:
            self._run(outdir, per_file)
            os.makedirs(final, exist_ok=True)
            names = set(os.listdir(outdir))
            for n in names:
                src, dst = os.path.join(outdir, n), os.path.join(final, n)
                if os.path.exists(dst) and filecmp.cmp(src, dst, shallow=False):
                    continue
                shutil.copyfile(src, dst)
            for n in os.listdir(final):  # code files of an earlier run with more functions
                if n not in names and n.startswith("code_") and n.endswith(".c"):
                    os.remove(os.path.join(final, n))
        finally:
            shutil.rmtree(outdir, ignore_errors=True)

    def _run(self, outdir, per_file):
        os.makedirs(outdir, exist_ok=True)
        self.unhandled = collections.Counter()
        self.used_imports = set()
        self.imm_override = self.imm_override
        files, cur, n = [], [], 0
        for start in self.sorted_entries:
            src, count = self.emit_function(start)
            cur.append(src)
            n += count
            if n >= per_file:
                files.append(cur)
                cur, n = [], 0
        if cur:
            files.append(cur)
        for i, funcs in enumerate(files):
            with open(os.path.join(outdir, "code_%03d.c" % i), "w") as f:
                f.write('#include "funcs.h"\n\n')
                f.write("\n\n".join(funcs))
                f.write("\n")
        self.write_headers(outdir)
        self.write_report(outdir, len(files))

    def write_headers(self, outdir):
        func_slots = sorted(s for s, (lib, name, kind) in self.imports.items() if kind == "f")
        with open(os.path.join(outdir, "funcs.h"), "w") as f:
            f.write('#pragma once\n#include "ppc.h"\n\n')
            for e in self.sorted_entries:
                f.write("void f_%08X(Cpu* __restrict c);\n" % e)
            f.write("\n/* hooked functions: hook_X is implemented in the runtime, f_X_orig is the game's code */\n")
            for e in sorted(self.hooks):
                f.write("void f_%08X_orig(Cpu* __restrict c);\nvoid hook_%08X(Cpu* c);\n" % (e, e))
            f.write("\n/* instruction-level hooks (\"@ADDR\" in hooks.txt), run before the instruction at ADDR */\n")
            for e in sorted(self.sites):
                f.write("void site_%08X(Cpu* c);\n" % e)
            f.write("\n/* imported functions */\n")
            for s in func_slots:
                f.write("void %s(Cpu* c);\n" % self.imp_name(s))
        with open(os.path.join(outdir, "table.c"), "w") as f:
            f.write('#include "funcs.h"\n#include "recomp_table.h"\n\n')
            f.write("const RecompEntry g_recomp_funcs[] = {\n")
            for e in self.sorted_entries:
                f.write("    {0x%08Xu, f_%08X},\n" % (e, e))
            f.write("};\nconst unsigned g_recomp_func_count = %d;\n\n" % len(self.sorted_entries))
            f.write("const RecompImport g_recomp_imports[] = {\n")
            for s, (lib, name, kind) in sorted(self.imports.items()):
                fn = self.imp_name(s) if kind == "f" else "0"
                addr = self.data_import_addr.get(s, s)
                f.write('    {0x%08Xu, 0x%08Xu, "%s", "%s", %d, %s},\n' % (s, addr, lib, name, kind == "f", fn))
            f.write("};\nconst unsigned g_recomp_import_count = %d;\n" % len(self.imports))
            f.write("const uint32_t g_recomp_entry_point = 0x%08Xu;\n" % self.p.entry)
            f.write(cemu_patch_table(self.cemu))
        with open(os.path.join(outdir, "imports.c"), "w") as f:
            f.write('#include "funcs.h"\n\nvoid hle_unimplemented(Cpu* c, const char* lib, const char* name);\n\n')
            for s in func_slots:
                lib, name, _ = self.imports[s]
                f.write('__attribute__((weak)) void %s(Cpu* c) { hle_unimplemented(c, "%s", "%s"); }\n' % (
                    self.imp_name(s), lib, name))
        with open(os.path.join(outdir, "imports.json"), "w") as f:
            json.dump([{"slot": s, "lib": l, "name": n, "kind": k} for s, (l, n, k) in sorted(self.imports.items())], f, indent=1)

    def write_report(self, outdir, nfiles):
        with open(os.path.join(outdir, "report.txt"), "w") as f:
            f.write("functions: %d\nfiles: %d\nfixpoint rounds: %d\n" % (len(self.sorted_entries), nfiles, self.fixpoint_rounds))
            f.write("imports used: %d of %d\n" % (len(self.used_imports), len(self.imports)))
            f.write("unhandled instruction kinds:\n")
            for k, v in self.unhandled.most_common():
                f.write("  %6d  %s\n" % (v, k))
        print(open(os.path.join(outdir, "report.txt")).read())


def cemu_patch_table(cemu):
    """C source of g_recomp_cemu_patches (recomp_table.h) for table.c."""
    if not cemu:
        return 'const CemuPatchTable g_recomp_cemu_patches = {0, 0, "", ""};\n'
    out = ["\n/* Cemu graphic pack patches (tools/cemu_patches) */"]
    for i, w in enumerate(cemu["writes"]):
        b = bytes.fromhex(w["data"])
        out.append("static const unsigned char cemu_patch_%d[] = {%s}; /* %s [%s], %s */" % (
            i, ",".join("0x%02X" % x for x in b), c_comment(w["pack"]), c_comment(w["group"]), w["section"]))
    if cemu["writes"]:
        out.append("static const CemuPatchWrite cemu_patch_writes[] = {")
        for i, w in enumerate(cemu["writes"]):
            out.append("    {0x%08Xu, %du, cemu_patch_%d}," % (w["addr"], len(w["data"]) // 2, i))
        out.append("};")
    summary = "; ".join(cemu["applied"])
    out.append('const CemuPatchTable g_recomp_cemu_patches = {%s, %du, %s, "%s"};\n' % (
        "cemu_patch_writes" if cemu["writes"] else "0", len(cemu["writes"]), json.dumps(summary), cemu["code_hash"]))
    return "\n".join(out)


def c_comment(s):
    return s.replace("*/", "* /")


if __name__ == "__main__":
    import argparse
    ap = argparse.ArgumentParser(description="Translates the game's PowerPC code to C.")
    ap.add_argument("rpx")
    ap.add_argument("outdir")
    ap.add_argument("--insns-per-file", type=int, default=30000)
    ap.add_argument("--cemu-patches", metavar="JSON",
                    help="patches from tools/cemu_patches/cemu_patches.py resolve (code patches are translated, "
                         "all patches are copied into guest memory at start)")
    args = ap.parse_args()
    cemu = None
    if args.cemu_patches:
        cemu = json.load(open(args.cemu_patches))
        if cemu.get("format") != 1:
            sys.exit("%s: unknown format; resolve the packs again" % args.cemu_patches)
        print("Cemu patches: %s" % ("; ".join(cemu["applied"]) or "none apply"))
    Recompiler(args.rpx, cemu).run(args.outdir, args.insns_per_file)
