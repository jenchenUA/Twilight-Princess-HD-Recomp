"""A PowerPC (Espresso) assembler for the syntax of Cemu's patches.txt.

One line is one instruction or data directive. Operands are expressions (expr.py), so labels,
$preset variables, import.<lib>.<func> and @ha/@h/@l work anywhere a number does. Covers the
integer, floating point, paired single, branch, compare, rotate, SPR and condition register
instructions, the usual simplified mnemonics (li, lis, mr, nop, slwi, srwi, beq, bnelr, ...) and
the data directives .int/.uint/.ptr/.u32/.long, .short/.word/.u16, .byte/.string/.u8/.char,
.float, .double and .align. tests/test_asm.py checks it against Cemu's own assembler tests.
"""
import re
import struct

from expr import ExprError, evaluate, to_u32, tokenize


class AsmError(Exception):
    pass


# ------------------------------------------------------------------ operand parsing
_GPR_ALIASES = {"sp": 1, "rtoc": 2}
_SPR_NAMES = {"xer": 1, "lr": 8, "ctr": 9, "dsisr": 18, "dar": 19, "dec": 22, "srr0": 26, "srr1": 27,
              "sprg0": 272, "sprg1": 273, "sprg2": 274, "sprg3": 275, "pvr": 287,
              **{"gqr%d" % i: 912 + i for i in range(8)}, "hid2": 920, "ummcr0": 936, "upmc1": 937,
              "upmc2": 938, "usia": 939, "ummcr1": 940, "upmc3": 941, "upmc4": 942, "hid0": 1008,
              "hid1": 1009, "l2cr": 1017, "tbl": 268, "tbu": 269}
_CR_BITS = {"lt": 0, "gt": 1, "eq": 2, "so": 3, "un": 3}


def _reg(text, prefix, what):
    t = text.strip().lower()
    if prefix == "r" and t in _GPR_ALIASES:
        return _GPR_ALIASES[t]
    m = re.fullmatch(r"%?" + prefix + r"(\d+)", t)
    if not m or int(m.group(1)) > 31:
        raise AsmError("expected %s register, got '%s'" % (what, text.strip()))
    return int(m.group(1))


def gpr(t): return _reg(t, "r", "a general purpose")
def fpr(t): return _reg(t, "f", "a floating point")
def gpr0(t): return 0 if t.strip() == "0" else gpr(t)  # rA operand where 0 means "no register"


def crf(t):
    s = t.strip().lower()
    m = re.fullmatch(r"cr([0-7])", s) or re.fullmatch(r"([0-7])", s)
    if not m:
        raise AsmError("expected a condition register field (cr0-cr7), got '%s'" % t.strip())
    return int(m.group(1))


def split_operands(text):
    """Splits at commas outside quotes and parentheses."""
    out, cur, depth, quote, esc = [], "", 0, False, False
    for ch in text:
        if quote:
            cur += ch
            if esc:
                esc = False
            elif ch == "\\":
                esc = True
            elif ch == '"':
                quote = False
            continue
        if ch == '"':
            quote = True
        elif ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
        elif ch == "," and depth == 0:
            out.append(cur.strip())
            cur = ""
            continue
        cur += ch
    if cur.strip() or out:
        out.append(cur.strip())
    return out


class Ctx:
    """What an operand needs: the instruction's own address and a symbol resolver."""
    def __init__(self, addr, resolve, func=None):
        self.addr, self.resolve, self.func = addr, resolve, func

    def _resolve(self, name):
        if name == ".":
            return float(self.addr)  # '.' is the address of this instruction
        return self.resolve(name)

    def value(self, text):
        try:
            return evaluate(text, self._resolve, self.func)
        except ExprError as e:
            if type(e).__name__ == "Unresolved":
                raise
            raise AsmError(str(e))

    def int(self, text):
        return int(self.value(text))

    @staticmethod
    def is_constant(text):
        """Cemu range-checks constant expressions only; one naming a symbol (sym@l, $var) is masked."""
        try:
            return not any(k == "id" for k, _ in tokenize(text.split("@")[0]))
        except ExprError:
            return False

    def imm16(self, text, kind):
        """kind 's': -0x8000..0x7FFF, 'u': 0..0xFFFF, 'su' (li/lis): either."""
        v = self.int(text)
        if self.is_constant(text):
            lo, hi = {"s": (-0x8000, 0x7FFF), "u": (0, 0xFFFF), "su": (-0x8000, 0xFFFF)}[kind]
            if not lo <= v <= hi:
                raise AsmError("immediate %s out of range (%d to %d)" % (text.strip(), lo, hi))
        return v & 0xFFFF

    def mem(self, text, bits=16):
        """'d(rA)' -> (d, rA). d may be an expression; '(rA)' alone means d = 0."""
        m = re.fullmatch(r"(.*)\(\s*([^()]+?)\s*\)\s*", text.strip())
        if not m:
            raise AsmError("expected d(rA), got '%s'" % text.strip())
        d = self.int(m.group(1)) if m.group(1).strip() else 0
        limit = 1 << (bits - 1)
        if self.is_constant(m.group(1)) and not -limit <= d < limit:
            raise AsmError("offset %s out of range (%d to %d)" % (m.group(1).strip(), -limit, limit - 1))
        return d & ((1 << bits) - 1), gpr(m.group(2))

    def crbit(self, text):
        """A CR bit: a number, or an expression with cr0..cr7 and lt/gt/eq/so (4*cr1+eq)."""
        names = {**{"cr%d" % i: i for i in range(8)}, **_CR_BITS}
        outer = self.resolve
        v = evaluate(text, lambda n: names[n.lower()] if n.lower() in names else self._resolve(n), self.func)
        if not 0 <= v <= 31:
            raise AsmError("condition register bit %s out of range" % text.strip())
        return int(v)

    def target(self, text, bits, absolute):
        t = to_u32(self.value(text))
        off = t if absolute else (t - self.addr) & 0xFFFFFFFF
        signed = off - (1 << 32) if off & 0x80000000 else off
        if signed % 4:
            raise AsmError("branch target %08X is not 4-byte aligned" % t)
        if not -(1 << (bits - 1)) <= signed < (1 << (bits - 1)):
            raise AsmError("branch target %08X out of range from %08X" % (t, self.addr))
        return signed & ((1 << bits) - 1)


# ------------------------------------------------------------------ encoders
def D(op, a, b, imm): return (op << 26) | (a << 21) | (b << 16) | (imm & 0xFFFF)
def X(xo, a, b, c, rc=0, op=31): return (op << 26) | (a << 21) | (b << 16) | (c << 11) | (xo << 1) | rc
def XO(xo, d, a, b, oe, rc): return (31 << 26) | (d << 21) | (a << 16) | (b << 11) | (oe << 10) | (xo << 1) | rc
def M(op, s, a, sh, mb, me, rc): return (op << 26) | (s << 21) | (a << 16) | (sh << 11) | (mb << 6) | (me << 1) | rc
def A(op, xo, d, a, b, c, rc): return (op << 26) | (d << 21) | (a << 16) | (b << 11) | (c << 6) | (xo << 1) | rc
def XL(xo, bo, bi, bb=0, lk=0): return (19 << 26) | (bo << 21) | (bi << 16) | (bb << 11) | (xo << 1) | lk
def spr_field(n): return ((n & 0x1F) << 5) | ((n >> 5) & 0x1F)


def need(ops, n, name):
    if len(ops) != n:
        raise AsmError("%s takes %d operand%s, got %d" % (name, n, "" if n == 1 else "s", len(ops)))


# D-form loads/stores: rD/frD, d(rA)
_LOADSTORE = {"lwz": 32, "lwzu": 33, "lbz": 34, "lbzu": 35, "stw": 36, "stwu": 37, "stb": 38, "stbu": 39,
              "lhz": 40, "lhzu": 41, "lha": 42, "lhau": 43, "sth": 44, "sthu": 45, "lmw": 46, "stmw": 47}
_FLOADSTORE = {"lfs": 48, "lfsu": 49, "lfd": 50, "lfdu": 51, "stfs": 52, "stfsu": 53, "stfd": 54, "stfdu": 55}
# X-form indexed loads/stores: rD, rA, rB
_INDEXED = {"lwzx": 23, "lwzux": 55, "lbzx": 87, "lbzux": 119, "stwx": 151, "stwux": 183, "stbx": 215,
            "stbux": 247, "lhzx": 279, "lhzux": 311, "lhax": 343, "lhaux": 375, "sthx": 407, "sthux": 439,
            "lwbrx": 534, "stwbrx": 662, "lhbrx": 790, "sthbrx": 918, "lwarx": 20, "lswx": 533, "stswx": 661}
_FINDEXED = {"lfsx": 535, "lfsux": 567, "lfdx": 599, "lfdux": 631, "stfsx": 663, "stfsux": 695,
             "stfdx": 727, "stfdux": 759, "stfiwx": 983}
# XO-form arithmetic: rD, rA, rB (or rD, rA)
_XO3 = {"add": 266, "addc": 10, "adde": 138, "subf": 40, "subfc": 8, "subfe": 136, "mullw": 235,
        "mulhw": 75, "mulhwu": 11, "divw": 491, "divwu": 459}
_XO2 = {"addze": 202, "addme": 234, "subfze": 200, "subfme": 232, "neg": 104}
# X-form logical: rA, rS, rB
_LOGIC = {"and": 28, "andc": 60, "or": 444, "orc": 412, "nor": 124, "nand": 476, "xor": 316, "eqv": 284,
          "slw": 24, "srw": 536, "sraw": 792}
_UNARY = {"cntlzw": 26, "extsb": 954, "extsh": 922}  # rA, rS
_DIMM = {"addi": (14, True), "addis": (15, True), "addic": (12, True), "addic.": (13, True),
         "subfic": (8, True), "mulli": (7, True)}  # (opcode, signed)  # rD, rA, SIMM
_LIMM = {"ori": 24, "oris": 25, "xori": 26, "xoris": 27, "andi.": 28, "andis.": 29}  # rA, rS, UIMM
_FA3 = {"fadd": (63, 21), "fsub": (63, 20), "fdiv": (63, 18), "fadds": (59, 21), "fsubs": (59, 20),
        "fdivs": (59, 18), "ps_add": (4, 21), "ps_sub": (4, 20), "ps_div": (4, 18)}  # frD, frA, frB
_FMUL = {"fmul": (63, 25), "fmuls": (59, 25), "ps_mul": (4, 25), "ps_muls0": (4, 12), "ps_muls1": (4, 13)}  # frD, frA, frC
_FMA = {"fmadd": (63, 29), "fmsub": (63, 28), "fnmadd": (63, 31), "fnmsub": (63, 30), "fsel": (63, 23),
        "fmadds": (59, 29), "fmsubs": (59, 28), "fnmadds": (59, 31), "fnmsubs": (59, 30),
        "ps_madd": (4, 29), "ps_msub": (4, 28), "ps_nmadd": (4, 31), "ps_nmsub": (4, 30), "ps_sel": (4, 23),
        "ps_sum0": (4, 10), "ps_sum1": (4, 11), "ps_madds0": (4, 14), "ps_madds1": (4, 15)}  # frD, frA, frC, frB
_FA1 = {"fres": (59, 24), "frsqrte": (63, 26), "ps_res": (4, 24), "ps_rsqrte": (4, 26)}  # frD, frB (A-form)
_FX2 = {"fmr": (63, 72), "fneg": (63, 40), "fabs": (63, 264), "fnabs": (63, 136), "frsp": (63, 12),
        "fctiw": (63, 14), "fctiwz": (63, 15), "ps_mr": (4, 72), "ps_neg": (4, 40), "ps_abs": (4, 264),
        "ps_nabs": (4, 136)}  # frD, frB (X-form)
_PSMERGE = {"ps_merge00": 528, "ps_merge01": 560, "ps_merge10": 592, "ps_merge11": 624}
_FCMP = {"fcmpu": (63, 0), "fcmpo": (63, 32), "ps_cmpu0": (4, 0), "ps_cmpo0": (4, 32), "ps_cmpu1": (4, 64),
         "ps_cmpo1": (4, 96)}
_CRLOGIC = {"crand": 257, "crandc": 129, "creqv": 289, "crnand": 225, "crnor": 33, "cror": 449,
            "crorc": 417, "crxor": 193}
_NOOPS = {"sync": X(598, 0, 0, 0), "isync": XL(150, 0, 0), "eieio": X(854, 0, 0, 0), "rfi": XL(50, 0, 0),
          "sc": 0x44000002, "trap": X(4, 31, 0, 0), "blr": XL(16, 20, 0), "blrl": XL(16, 20, 0, 0, 1),
          "bctr": XL(528, 20, 0), "bctrl": XL(528, 20, 0, 0, 1), "nop": D(24, 0, 0, 0), "tlbsync": X(566, 0, 0, 0)}
_CACHE = {"dcbf": 86, "dcbi": 470, "dcbst": 54, "dcbt": 278, "dcbtst": 246, "dcbz": 1014, "icbi": 982,
          "dcbz_l": 1014}  # rA, rB

# simplified conditional branches: name -> (BO, CR bit within the field)
_CONDS = {"lt": (12, 0), "gt": (12, 1), "eq": (12, 2), "so": (12, 3), "un": (12, 3),
          "ge": (4, 0), "nl": (4, 0), "le": (4, 1), "ng": (4, 1), "ne": (4, 2), "ns": (4, 3), "nu": (4, 3)}
_DECR = {"dnz": 16, "dz": 18}
_DECR_COND = {"dnzt": 8, "dnzf": 0, "dzt": 10, "dzf": 2, "t": 12, "f": 4}


def _branch_suffix(rest):
    """'', 'l', 'a', 'la', 'lr', 'lrl', 'ctr', 'ctrl' -> (kind, lk, aa)"""
    table = {"": ("rel", 0, 0), "l": ("rel", 1, 0), "a": ("rel", 0, 1), "la": ("rel", 1, 1),
             "lr": ("lr", 0, 0), "lrl": ("lr", 1, 0), "ctr": ("ctr", 0, 0), "ctrl": ("ctr", 1, 0)}
    return table.get(rest)


def _encode_branch(name, ops, c):
    """Every b... mnemonic. Returns None when name isn't one."""
    if not name.startswith("b"):
        return None
    if name in ("b", "bl", "ba", "bla"):
        need(ops, 1, name)
        aa, lk = int("a" in name[1:]), int("l" in name[1:])  # bla: absolute and link
        if aa:
            # Cemu keeps code caves below 32 MB (0x01800000), where ba/bla reach them; here they follow .text,
            # so an absolute branch out of reach becomes the relative one to the same address (same effect)
            try:
                return (18 << 26) | c.target(ops[0], 26, 1) | 2 | lk
            except AsmError:
                aa = 0
        return (18 << 26) | c.target(ops[0], 26, aa) | (aa << 1) | lk
    if name in ("bc", "bcl", "bca", "bcla"):
        need(ops, 3, name)
        aa, lk = int("a" in name[2:]), int("l" in name[2:])  # bcla: absolute and link
        return (16 << 26) | (c.int(ops[0]) << 21) | (c.crbit(ops[1]) << 16) | c.target(ops[2], 16, aa) | (aa << 1) | lk
    if name in ("bclr", "bclrl", "bcctr", "bcctrl"):
        need(ops, 2, name)
        xo = 16 if name.startswith("bclr") else 528
        return XL(xo, c.int(ops[0]), c.crbit(ops[1]), 0, int(name.endswith("l") and not name.endswith("ctr")
                                                            or name in ("bclrl", "bcctrl")))
    body = name[1:]
    # bdnz, bdz (+ suffixes), no CR operand
    for key, bo in _DECR.items():
        if body.startswith(key):
            sfx = _branch_suffix(body[len(key):])
            if sfx:
                kind, lk, aa = sfx
                if kind == "ctr":
                    raise AsmError("%s is not a valid instruction" % name)
                if kind == "lr":
                    need(ops, 0, name)
                    return XL(16, bo, 0, 0, lk)
                need(ops, 1, name)
                return (16 << 26) | (bo << 21) | c.target(ops[0], 16, aa) | (aa << 1) | lk
    # bdnzt/bdnzf/bdzt/bdzf/bt/bf BI, target
    for key, bo in sorted(_DECR_COND.items(), key=lambda kv: -len(kv[0])):
        if body.startswith(key):
            sfx = _branch_suffix(body[len(key):])
            if sfx and not (key in ("t", "f") and body[len(key):] not in ("", "l", "a", "la", "lr", "lrl", "ctr", "ctrl")):
                kind, lk, aa = sfx
                if kind in ("lr", "ctr"):
                    need(ops, 1, name)
                    return XL(16 if kind == "lr" else 528, bo, c.crbit(ops[0]), 0, lk)
                need(ops, 2, name)
                return (16 << 26) | (bo << 21) | (c.crbit(ops[0]) << 16) | c.target(ops[1], 16, aa) | (aa << 1) | lk
    # b<cond>[l][a] [crN,] target ; b<cond>lr[l] [crN] ; b<cond>ctr[l] [crN]
    for key, (bo, bit) in _CONDS.items():
        if body.startswith(key):
            sfx = _branch_suffix(body[len(key):])
            if not sfx:
                continue
            kind, lk, aa = sfx
            if kind in ("lr", "ctr"):
                if len(ops) > 1:
                    raise AsmError("%s takes at most a CR field operand" % name)
                field = crf(ops[0]) if ops else 0
                return XL(16 if kind == "lr" else 528, bo, field * 4 + bit, 0, lk)
            if len(ops) == 2:
                field, tgt = crf(ops[0]), ops[1]
            elif len(ops) == 1:
                field, tgt = 0, ops[0]
            else:
                raise AsmError("%s takes [crN,] target" % name)
            return (16 << 26) | (bo << 21) | ((field * 4 + bit) << 16) | c.target(tgt, 16, aa) | (aa << 1) | lk
    return None


def _encode_insn(name, ops, c):
    rc = 0
    base = name
    if base in ("andi.", "andis.", "addic.", "stwcx."):
        pass
    elif base.endswith("."):
        rc, base = 1, base[:-1]

    if base in _NOOPS and not rc:
        need(ops, 0, name)
        return _NOOPS[base]
    br = _encode_branch(base, ops, c) if not rc else None
    if br is not None:
        return br

    # loads / stores
    if base in _LOADSTORE:
        need(ops, 2, name); d, a = c.mem(ops[1]); return D(_LOADSTORE[base], gpr(ops[0]), a, d)
    if base in _FLOADSTORE:
        need(ops, 2, name); d, a = c.mem(ops[1]); return D(_FLOADSTORE[base], fpr(ops[0]), a, d)
    if base in _INDEXED:
        need(ops, 3, name); return X(_INDEXED[base], gpr(ops[0]), gpr0(ops[1]), gpr(ops[2]))
    if base == "stwcx.":
        need(ops, 3, name); return X(150, gpr(ops[0]), gpr0(ops[1]), gpr(ops[2]), 1)
    if base in _FINDEXED:
        need(ops, 3, name); return X(_FINDEXED[base], fpr(ops[0]), 0 if ops[1].strip() == "0" else gpr(ops[1]), gpr(ops[2]))
    if base in ("lswi", "stswi"):
        need(ops, 3, name); return X(597 if base == "lswi" else 725, gpr(ops[0]), gpr(ops[1]), c.int(ops[2]) & 31)
    if base in _CACHE:
        need(ops, 2, name)
        return X(_CACHE[base], 0, 0 if ops[0].strip() == "0" else gpr(ops[0]), gpr(ops[1]), op=4 if base == "dcbz_l" else 31)

    # paired single loads/stores: psq_l frD, d(rA), W, I
    if base in ("psq_l", "psq_lu", "psq_st", "psq_stu"):
        need(ops, 4, name)
        d, a = c.mem(ops[1], 12)
        op = {"psq_l": 56, "psq_lu": 57, "psq_st": 60, "psq_stu": 61}[base]
        return (op << 26) | (fpr(ops[0]) << 21) | (a << 16) | ((c.int(ops[2]) & 1) << 15) | ((c.int(ops[3]) & 7) << 12) | d
    if base in ("psq_lx", "psq_lux", "psq_stx", "psq_stux"):
        need(ops, 5, name)
        xo = {"psq_lx": 6, "psq_stx": 7, "psq_lux": 38, "psq_stux": 39}[base]
        return (4 << 26) | (fpr(ops[0]) << 21) | (gpr(ops[1]) << 16) | (gpr(ops[2]) << 11) | \
               ((c.int(ops[3]) & 1) << 10) | ((c.int(ops[4]) & 7) << 7) | (xo << 1)

    # integer arithmetic
    oe = 0
    xo_base = base
    if xo_base.endswith("o") and (xo_base[:-1] in _XO3 or xo_base[:-1] in _XO2 or xo_base[:-1] in ("sub", "subc")):
        oe, xo_base = 1, xo_base[:-1]
    if xo_base in _XO3:
        need(ops, 3, name); return XO(_XO3[xo_base], gpr(ops[0]), gpr(ops[1]), gpr(ops[2]), oe, rc)
    if xo_base in ("sub", "subc"):  # sub rD, rA, rB = subf rD, rB, rA
        need(ops, 3, name)
        return XO(40 if xo_base == "sub" else 8, gpr(ops[0]), gpr(ops[2]), gpr(ops[1]), oe, rc)
    if xo_base in _XO2:
        need(ops, 2, name); return XO(_XO2[xo_base], gpr(ops[0]), gpr(ops[1]), 0, oe, rc)
    if base in _DIMM and not rc:
        need(ops, 3, name)
        op, signed = _DIMM[base]
        return D(op, gpr(ops[0]), gpr(ops[1]), c.imm16(ops[2], "s"))
    if base in ("subi", "subis", "subic", "subic."[:-1]) and not (base == "subic" and rc and False):
        need(ops, 3, name)
        op = {"subi": 14, "subis": 15, "subic": 13 if rc else 12}[base]
        return D(op, gpr(ops[0]), gpr(ops[1]), c.imm16("-(%s)" % ops[2], "s"))
    if base == "li" and not rc:
        need(ops, 2, name); return D(14, gpr(ops[0]), 0, c.imm16(ops[1], "su"))
    if base == "lis" and not rc:
        need(ops, 2, name); return D(15, gpr(ops[0]), 0, c.imm16(ops[1], "su"))
    if base == "la" and not rc:
        need(ops, 2, name); d, a = c.mem(ops[1]); return D(14, gpr(ops[0]), a, d)
    if base in _LIMM and not rc:
        need(ops, 3, name); return D(_LIMM[base], gpr(ops[1]), gpr(ops[0]), c.imm16(ops[2], "u"))
    if base in _LOGIC:
        need(ops, 3, name); return X(_LOGIC[base], gpr(ops[1]), gpr(ops[0]), gpr(ops[2]), rc)
    if base in _UNARY:
        need(ops, 2, name); return X(_UNARY[base], gpr(ops[1]), gpr(ops[0]), 0, rc)
    if base == "srawi":
        need(ops, 3, name); return X(824, gpr(ops[1]), gpr(ops[0]), c.int(ops[2]) & 31, rc)
    if base == "mr":
        need(ops, 2, name); s = gpr(ops[1]); return X(444, s, gpr(ops[0]), s, rc)
    if base == "not":
        need(ops, 2, name); s = gpr(ops[1]); return X(124, s, gpr(ops[0]), s, rc)

    # rotates and their simplified forms
    if base in ("rlwinm", "rlwimi"):
        need(ops, 5, name)
        return M(21 if base == "rlwinm" else 20, gpr(ops[1]), gpr(ops[0]), c.int(ops[2]) & 31,
                 c.int(ops[3]) & 31, c.int(ops[4]) & 31, rc)
    if base == "rlwnm":
        need(ops, 5, name)
        return M(23, gpr(ops[1]), gpr(ops[0]), gpr(ops[2]), c.int(ops[3]) & 31, c.int(ops[4]) & 31, rc)
    if base == "rotlw":
        need(ops, 3, name); return M(23, gpr(ops[1]), gpr(ops[0]), gpr(ops[2]), 0, 31, rc)
    simple = {"slwi": lambda n: (n, 0, 31 - n), "srwi": lambda n: ((32 - n) & 31, n, 31),
              "clrlwi": lambda n: (0, n, 31), "clrrwi": lambda n: (0, 0, 31 - n),
              "rotlwi": lambda n: (n, 0, 31), "rotrwi": lambda n: ((32 - n) & 31, 0, 31)}
    if base in simple:
        need(ops, 3, name)
        sh, mb, me = simple[base](c.int(ops[2]))
        return M(21, gpr(ops[1]), gpr(ops[0]), sh, mb, me, rc)
    if base in ("extlwi", "extrwi", "inslwi", "insrwi", "clrlslwi"):
        need(ops, 4, name)
        n, b = c.int(ops[2]), c.int(ops[3])
        if base == "extlwi": op, sh, mb, me = 21, b, 0, n - 1
        elif base == "extrwi": op, sh, mb, me = 21, (b + n) & 31, 32 - n, 31
        elif base == "inslwi": op, sh, mb, me = 20, (32 - b) & 31, b, b + n - 1
        elif base == "insrwi": op, sh, mb, me = 20, (32 - (b + n)) & 31, b, b + n - 1
        else: op, sh, mb, me = 21, n, b - n, 31 - n  # clrlslwi rA, rS, b, n
        return M(op, gpr(ops[1]), gpr(ops[0]), sh & 31, mb & 31, me & 31, rc)

    # compares
    if base in ("cmpw", "cmplw", "cmpwi", "cmplwi") and not rc:
        if len(ops) == 2:
            field, a, b = 0, ops[0], ops[1]
        elif len(ops) == 3:
            field, a, b = crf(ops[0]), ops[1], ops[2]
        else:
            raise AsmError("%s takes [crN,] rA, %s" % (name, "rB" if base in ("cmpw", "cmplw") else "value"))
        if base == "cmpw": return X(0, field << 2, gpr(a), gpr(b))
        if base == "cmplw": return X(32, field << 2, gpr(a), gpr(b))
        if base == "cmpwi": return D(11, field << 2, gpr(a), c.imm16(b, "s"))
        return D(10, field << 2, gpr(a), c.imm16(b, "u"))
    if base in ("cmp", "cmpl", "cmpi", "cmpli") and not rc:
        need(ops, 4, name)
        bf = (crf(ops[0]) << 2) | (c.int(ops[1]) & 1)
        if base == "cmp": return X(0, bf, gpr(ops[2]), gpr(ops[3]))
        if base == "cmpl": return X(32, bf, gpr(ops[2]), gpr(ops[3]))
        return D(11 if base == "cmpi" else 10, bf, gpr(ops[2]), c.imm16(ops[3], "s" if base == "cmpi" else "u"))
    if base in _FCMP and not rc:
        if len(ops) == 2:  # cr0 implied, as Cemu's assembler allows (fcmpu f1, f2)
            ops = ["cr0"] + list(ops)
        need(ops, 3, name)
        op, xo = _FCMP[base]
        return X(xo, crf(ops[0]) << 2, fpr(ops[1]), fpr(ops[2]), op=op)

    # floating point and paired singles
    if base in _FA3:
        need(ops, 3, name); op, xo = _FA3[base]; return A(op, xo, fpr(ops[0]), fpr(ops[1]), fpr(ops[2]), 0, rc)
    if base in _FMUL:
        need(ops, 3, name); op, xo = _FMUL[base]; return A(op, xo, fpr(ops[0]), fpr(ops[1]), 0, fpr(ops[2]), rc)
    if base in _FMA:
        need(ops, 4, name); op, xo = _FMA[base]
        return A(op, xo, fpr(ops[0]), fpr(ops[1]), fpr(ops[3]), fpr(ops[2]), rc)
    if base in _FA1:
        need(ops, 2, name); op, xo = _FA1[base]; return A(op, xo, fpr(ops[0]), 0, fpr(ops[1]), 0, rc)
    if base in _FX2:
        need(ops, 2, name); op, xo = _FX2[base]; return X(xo, fpr(ops[0]), 0, fpr(ops[1]), rc, op=op)
    if base in _PSMERGE:
        need(ops, 3, name); return X(_PSMERGE[base], fpr(ops[0]), fpr(ops[1]), fpr(ops[2]), rc, op=4)
    if base == "mffs":
        need(ops, 1, name); return X(583, fpr(ops[0]), 0, 0, rc, op=63)
    if base == "mtfsf":
        need(ops, 2, name); return (63 << 26) | ((c.int(ops[0]) & 0xFF) << 17) | (fpr(ops[1]) << 11) | (711 << 1) | rc
    if base in ("mtfsb0", "mtfsb1"):
        need(ops, 1, name); return X(70 if base == "mtfsb0" else 38, c.crbit(ops[0]), 0, 0, rc, op=63)

    if rc:
        raise AsmError("unknown instruction '%s'" % name)

    # special purpose and condition registers
    if base == "mfspr":
        need(ops, 2, name); return X(339, gpr(ops[0]), 0, 0) | (spr_field(_spr(ops[1], c)) << 11)
    if base == "mtspr":
        need(ops, 2, name); return X(467, gpr(ops[1]), 0, 0) | (spr_field(_spr(ops[0], c)) << 11)
    if base == "mftb":
        need(ops, 1 if len(ops) == 1 else 2, name)
        return X(371, gpr(ops[0]), 0, 0) | (spr_field(c.int(ops[1]) if len(ops) == 2 else 268) << 11)
    for reg, n in _SPR_NAMES.items():
        if base == "mf" + reg:
            need(ops, 1, name); return X(339, gpr(ops[0]), 0, 0) | (spr_field(n) << 11)
        if base == "mt" + reg:
            need(ops, 1, name); return X(467, gpr(ops[0]), 0, 0) | (spr_field(n) << 11)
    if base == "mfcr":
        need(ops, 1, name); return X(19, gpr(ops[0]), 0, 0)
    if base == "mtcrf":
        need(ops, 2, name); return (31 << 26) | (gpr(ops[1]) << 21) | ((c.int(ops[0]) & 0xFF) << 12) | (144 << 1)
    if base == "mtcr":
        need(ops, 1, name); return (31 << 26) | (gpr(ops[0]) << 21) | (0xFF << 12) | (144 << 1)
    if base == "mfmsr":
        need(ops, 1, name); return X(83, gpr(ops[0]), 0, 0)
    if base == "mtmsr":
        need(ops, 1, name); return X(146, gpr(ops[0]), 0, 0)
    if base == "mcrf":
        need(ops, 2, name); return XL(0, crf(ops[0]) << 2, crf(ops[1]) << 2)
    if base == "mcrxr":
        need(ops, 1, name); return X(512, crf(ops[0]) << 2, 0, 0)
    if base in _CRLOGIC:
        need(ops, 3, name); return XL(_CRLOGIC[base], c.crbit(ops[0]), c.crbit(ops[1]), c.crbit(ops[2]))
    if base in ("crset", "crclr", "crmove", "crnot"):
        if base in ("crset", "crclr"):
            need(ops, 1, name); b = c.crbit(ops[0])
            return XL(289 if base == "crset" else 193, b, b, b)
        need(ops, 2, name); d, s = c.crbit(ops[0]), c.crbit(ops[1])
        return XL(449 if base == "crmove" else 33, d, s, s)
    if base in ("tw", "twi"):
        need(ops, 3, name)
        if base == "tw": return X(4, c.int(ops[0]) & 31, gpr(ops[1]), gpr(ops[2]))
        return D(3, c.int(ops[0]) & 31, gpr(ops[1]), c.imm16(ops[2], "s"))
    raise AsmError("unknown instruction '%s'" % name)


def _spr(text, c):
    t = text.strip().lower()
    if t in _SPR_NAMES:
        return _SPR_NAMES[t]
    m = re.fullmatch(r"spr(\d+)", t)
    return int(m.group(1)) if m else c.int(text)


# ------------------------------------------------------------------ data directives
_DATA = {".int": (4, ">I"), ".uint": (4, ">I"), ".ptr": (4, ">I"), ".u32": (4, ">I"), ".long": (4, ">I"),
         ".short": (2, ">H"), ".word": (2, ">H"), ".u16": (2, ">H"),
         ".byte": (1, ">B"), ".string": (1, ">B"), ".u8": (1, ">B"), ".char": (1, ">B"),
         ".float": (4, ">f"), ".double": (8, ">d")}


def _string_bytes(op):
    """'"abc"' -> b'abc\\0' with \\" and \\\\ escapes."""
    body = op.strip()[1:-1]
    out, i = bytearray(), 0
    while i < len(body):
        ch = body[i]
        if ch == "\\" and i + 1 < len(body):
            nxt = body[i + 1]
            out += {"n": b"\n", "t": b"\t", "0": b"\0"}.get(nxt, nxt.encode("latin-1"))
            i += 2
            continue
        out += ch.encode("utf-8")
        i += 1
    return bytes(out) + b"\0"


def parse_line(text):
    """'mnemonic operands' -> (mnemonic lower-case, [operands])."""
    text = text.strip()
    m = re.match(r"(\S+)\s*(.*)$", text)
    if not m:
        raise AsmError("empty instruction")
    name = m.group(1).lower()
    # branch prediction hints: Cemu sets the BO "y" bit for either beq+ or beq- (ppcAssembler.cpp)
    hint = name.startswith("b") and name[-1] in "+-"
    if hint:
        name = name[:-1]
    # Cemu's assembler turns bnl into bgt and bng into ble (_ppcAssembler_translateAlias); packs were
    # tested with that, so it is kept for compatibility although it isn't the architectural meaning
    name = {"bnl": "bgt", "bng": "ble"}.get(name, name)
    return name, (split_operands(m.group(2)) if m.group(2).strip() else []), hint


def layout(text):
    """(size in bytes, alignment) of a line, without evaluating its operands."""
    name, ops, _ = parse_line(text)
    if name == ".align":
        if len(ops) != 1:
            raise AsmError(".align directive must have exactly one operand")
        return 0, None  # handled by the caller (needs the value)
    if name in _DATA:
        size, _ = _DATA[name]
        if size == 1:
            total = sum(len(_string_bytes(o)) if o.strip().startswith('"') else 1 for o in ops)
        else:
            if any(o.strip().startswith('"') for o in ops):
                raise AsmError("string constants are only allowed in .byte or .string")
            total = size * len(ops)
        if not ops:
            raise AsmError("value expected after data directive %s" % name)
        return total, size
    return 4, 4


def assemble(text, addr, resolve, func=None):
    """Encodes one line at guest address addr; returns its bytes (no alignment padding)."""
    name, ops, hint = parse_line(text)
    c = Ctx(addr, resolve, func)
    if name in _DATA:
        size, fmt = _DATA[name]
        out = bytearray()
        for o in ops:
            if size == 1 and o.strip().startswith('"'):
                out += _string_bytes(o)
                continue
            v = c.value(o)
            if fmt in (">f", ">d"):
                out += struct.pack(fmt, v)
            else:
                out += struct.pack(fmt, to_u32(v) & ((1 << (8 * size)) - 1))
        return bytes(out)
    word = _encode_insn(name, ops, c) & 0xFFFFFFFF
    if hint and (word >> 26 == 16 or (word >> 26 == 19 and ((word >> 1) & 0x3FF) in (16, 528))):
        word |= 1 << 21
    return struct.pack(">I", word)
