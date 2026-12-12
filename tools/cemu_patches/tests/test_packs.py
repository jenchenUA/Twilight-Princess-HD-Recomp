"""rules.txt / patches.txt parsing and resolution, without the game (a made-up executable layout).

    python3 tools/cemu_patches/tests/test_packs.py
"""
import os
import struct
import sys
import tempfile

here = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(here))
import packs as P  # noqa: E402

CRC = 0x12345678


class FakeModule(P.Module):
    def __init__(self):  # noqa: super not called: no RPX
        self.sections = [(".text", 0x02000000, 0x100000), (".rodata", 0x10000000, 0x1000), (".data", 0x10001000, 0x1000)]
        self.imports = {("coreinit", "OSReport"): 0xC0001000}
        self.text = (0x02000000, 0x02100000)


def make_pack(root, rules, patches):
    os.makedirs(root, exist_ok=True)
    open(os.path.join(root, "rules.txt"), "w").write(rules)
    if patches is not None:
        open(os.path.join(root, "patches.txt"), "w").write(patches)
    return P.Pack(root)


RULES = """[Definition]
titleIds = 000500001019E500,000500001019C800
name = Test pack
version = 6

[Default]
$fps = 30
$extra = 0

[Preset]
category = Frame rate
name = 30 FPS
$fps = 30

[Preset]
category = Frame rate
name = 60 FPS
default = 1
$fps = 60

[Preset]
category = Extra
name = Off

[Preset]
category = Extra
name = On
$extra = 1

[Preset]
category = Only at 60
name = Shown
condition = $fps == 60
$shown = 1
"""

PATCHES = """[Group A]
moduleMatches = 0x12345678, 0xDEADBEEF
.origin = codecave
_value:
.float $fps * 2
_count:
.int 3, 0x10
_text:
.byte "ab", 0
.align 4
_func:
lis r3, _value@ha
lfs f1, _value@l(r3)
bl import.coreinit.OSReport
b _otherGroupFunc

0x02000100 = b _func
0x02000104 = li r3, $extra
0x10000010 = .float $fps
_limit = 0x10000020
0x02000108 = lis r4, _limit@h  ; @h, not @ha
0x0200010C = lfs f2, _limit@l(r4)

[Group B]
moduleMatches = 0x12345678
.origin = codecave
_otherGroupFunc:
blr

[Not this executable]
moduleMatches = 0xCAFEBABE
0x02000200 = nop
"""


def word(res, addr):
    for a, d, _p, _g in res.writes:
        if a <= addr < a + len(d):
            return struct.unpack(">I", d[addr - a:addr - a + 4])[0]
    raise AssertionError("no write at %08X" % addr)


def data(res, addr, n):
    for a, d, _p, _g in res.writes:
        if a <= addr and addr + n <= a + len(d):
            return d[addr - a:addr - a + n]
    raise AssertionError("no write at %08X" % addr)


def main():
    tmp = tempfile.mkdtemp()
    pack = make_pack(os.path.join(tmp, "pack"), RULES, PATCHES)
    assert pack.targets("000500001019e500") and not pack.targets("0005000010143500")
    assert pack.categories() == ["Frame rate", "Extra", "Only at 60"]
    v = pack.variables()
    assert v["$fps"] == 60 and v["$extra"] == 0 and v["$shown"] == 1, v  # default = 1 wins; condition true
    v = pack.variables({"Frame rate": "30 FPS", "Extra": "On"})
    assert v["$fps"] == 30 and v["$extra"] == 1 and "$shown" not in v, v  # condition false: preset hidden
    try:
        pack.variables({"Frame rate": "120 FPS"})
        raise AssertionError("unknown preset accepted")
    except P.PackError:
        pass

    res = P.resolve_packs([(pack, {"Extra": "On"})], FakeModule(), CRC, 0x02100000, 0x03000000)
    assert [g for _p, g in res.applied] == ["Group A", "Group B"], res.applied
    assert [g for _p, g, _r in res.skipped] == ["Not this executable"]
    caves = {g: b for b, _s, _p, g in res.caves}
    a, b = caves["Group A"], caves["Group B"]
    assert a == 0x02100000 and b % 256 == 0 and b > a
    # cave layout: .float, two .int, "ab\0" + 0 (4 bytes), aligned code
    assert data(res, a, 4) == struct.pack(">f", 120.0)
    assert data(res, a + 4, 8) == bytes.fromhex("0000000300000010")
    assert data(res, a + 12, 4) == b"ab\0\0"
    func = a + 16
    assert word(res, func) == 0x3C600000 | (((a + 0x8000) >> 16) & 0xFFFF)        # lis r3, _value@ha
    assert word(res, func + 4) == 0xC0230000 | (a & 0xFFFF)                     # lfs f1, _value@l(r3)
    bl = word(res, func + 8)                                                     # bl import.coreinit.OSReport:
    thunk = res.thunks[0xC0001000]                                               # through a thunk in reach
    assert bl >> 26 == 18 and bl & 1 and ((bl & 0x03FFFFFC) + func + 8) & 0x03FFFFFF == thunk & 0x03FFFFFF
    assert thunk > b and thunk in res.entries
    assert [word(res, thunk + 4 * i) for i in range(4)] == [0x3D80C000, 0x398C1000, 0x7D8903A6, 0x4E800420]
    br = word(res, func + 12)
    assert ((br & 0x03FFFFFC) + func + 12) & 0x03FFFFFF == b & 0x03FFFFFF       # b into Group B's cave
    assert word(res, 0x02000100) == 0x48000000 | ((func - 0x02000100) & 0x03FFFFFC)
    assert word(res, 0x02000104) == 0x38600001                                   # li r3, $extra (On)
    assert data(res, 0x10000010, 4) == struct.pack(">f", 60.0)
    assert word(res, 0x02000108) == 0x3C801000 and word(res, 0x0200010C) == 0xC0440020
    assert word(res, b) == 0x4E800020

    # errors are reported with file and line
    bad = make_pack(os.path.join(tmp, "bad"), RULES, "[G]\nmoduleMatches = 0x12345678\n0x02000000 = addi r3, r3, 0x8000\n")
    try:
        P.resolve_packs([(bad, {})], FakeModule(), CRC, 0x02100000, 0x03000000)
        raise AssertionError("out of range immediate accepted")
    except P.PackError as e:
        assert ":3:" in str(e), e
    missing = make_pack(os.path.join(tmp, "missing"), RULES, "[G]\nmoduleMatches = 0x12345678\n0x02000000 = bl import.gx2.GX2Nope\n")
    try:
        P.resolve_packs([(missing, {})], FakeModule(), CRC, 0x02100000, 0x03000000)
        raise AssertionError("missing import accepted")
    except P.PackError as e:
        assert "not imported" in str(e), e

    # ba / bla to a cave beyond their 32 MB absolute reach: the relative branch to it, the link bit kept
    far = make_pack(os.path.join(tmp, "far"), RULES, "[G]\nmoduleMatches = 0x12345678\n.origin = codecave\n"
                    "target:\nblr\n0x02000200 = bla target\n0x02000204 = ba target\n0x02000208 = bcla 20, 0, 0x100\n")
    res = P.resolve_packs([(far, {})], FakeModule(), CRC, 0x02100000, 0x03000000)
    cave = res.caves[0][0]
    assert word(res, 0x02000200) == 0x48000001 | ((cave - 0x02000200) & 0x03FFFFFC)  # bl target
    assert word(res, 0x02000204) == 0x48000000 | ((cave - 0x02000204) & 0x03FFFFFC)  # b target
    assert word(res, 0x02000208) == 0x42800103                                      # bcla: AA and LK
    print("ok")


if __name__ == "__main__":
    main()
