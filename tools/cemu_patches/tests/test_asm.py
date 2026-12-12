"""Checks asm.py against the test cases of Cemu's own PPC assembler.

Reads them from a Cemu checkout (src/Cemu/PPCAssembler/ppcAssembler.cpp), by default ref/cemu:
    python3 tools/cemu_patches/tests/test_asm.py [path/to/cemu]
Skipped when no checkout is there (the cases are Cemu's, MPL-2.0, and are not copied here).
"""
import os
import re
import sys

here = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(here))
from asm import AsmError, assemble  # noqa: E402

root = os.path.abspath(os.path.join(here, "..", "..", ".."))
cemu = sys.argv[1] if len(sys.argv) > 1 else os.path.join(root, "ref", "cemu")
src = os.path.join(cemu, "src", "Cemu", "PPCAssembler", "ppcAssembler.cpp")
if not os.path.exists(src):
    print("skipped: no Cemu checkout at", cemu)
    sys.exit(0)

text = open(src, encoding="utf-8").read()
cases = [(int(v, 16).to_bytes(4, "big"), s) for v, s in re.findall(r'_testAsm\(0x([0-9A-Fa-f]+),\s*"([^"]*)"\)', text)]
for arr, s in re.findall(r'_testAsmArray\(\{([^}]*)\},\s*(R"\(.*?\)"|"(?:[^"\\]|\\.)*")\)', text):
    data = bytes(int(x, 16) for x in arr.replace(" ", "").split(",") if x)
    s = s[3:-2] if s.startswith('R"(') else bytes(s[1:-1], "utf-8").decode("unicode_escape")
    cases.append((data, s))
# Cemu only checks the opcode before relocation there; a real patch at 0 can't reach 0x10000018
cases = [c for c in cases if c[1] != "b 0x10000018"]
fails = re.findall(r'_testAsmFail\("([^"]*)"\)', text)

def resolve(name):
    raise AsmError("no symbols in tests: " + name)

bad = 0
for want, line in cases:
    try:
        got = assemble(line, 0, resolve)
    except Exception as e:  # noqa: BLE001
        got = "error: %s" % e
    # .byte tests in Cemu include the alignment padding of the following data; compare our prefix
    if got != want and not (isinstance(got, bytes) and want.startswith(got) and set(want[len(got):]) <= {0}):
        bad += 1
        print("FAIL %-36s want %s got %s" % (line, want.hex(), got.hex() if isinstance(got, bytes) else got))
for line in fails:
    try:
        assemble(line, 0, resolve)
        bad += 1
        print("FAIL %-36s should be rejected" % line)
    except Exception:  # noqa: BLE001
        pass
print("%d cases, %d expected failures, %d mismatches" % (len(cases), len(fails), bad))
sys.exit(1 if bad else 0)
