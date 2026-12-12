"""Expressions as Cemu's graphic pack patches evaluate them (src/Cemu/ExpressionParser).

Numbers (decimal, 0x hex, floats), identifiers ($preset variables, patch variables and labels,
import.<lib>.<function>), parentheses, the binary operators + - * / % ^ (power) == != < > <= >=,
unary + and -, the functions ha/ha16, hi/hi16, lo/lo16 and reloc, and a relocation suffix
(@ha, @h/@hi, @l/@lo). As in Cemu 2.7 and GNU as, the suffix applies to the whole expression:
"sym@ha + 0x20" means ha(sym + 0x20).

Everything is computed in double precision, like Cemu's TExpressionParser<double>; callers convert
the result to the size they emit.
"""
import math
import re


class ExprError(Exception):
    pass


class Unresolved(ExprError):
    """An identifier has no value (yet): the resolver tries again in a later pass."""
    def __init__(self, name):
        super().__init__("unknown symbol '%s'" % name)
        self.name = name


def ha(v):
    a = int(v) & 0xFFFFFFFF
    return float(((a >> 16) + (1 if a & 0x8000 else 0)) & 0xFFFF)


def hi(v):
    return float((int(v) & 0xFFFFFFFF) >> 16)


def lo(v):
    return float(int(v) & 0xFFFF)


_SUFFIX = {"ha": ha, "h": hi, "hi": hi, "l": lo, "lo": lo}
_FUNCS = {"ha": ha, "ha16": ha, "hi": hi, "hi16": hi, "lo": lo, "lo16": lo}

# operator: (precedence, right associative)
_BINARY = {
    "==": (1, False), "!=": (1, False), "<": (1, False), ">": (1, False), "<=": (1, False), ">=": (1, False),
    "+": (2, False), "-": (2, False),
    "*": (3, False), "/": (3, False), "%": (3, False),
    "^": (4, True),
}

_TOKEN = re.compile(r"""
    \s*(?:
      (?P<num>0[xX][0-9a-fA-F]+|(?:\d+\.\d*|\.\d+|\d+)(?:[eE][+-]?\d+)?)
     |(?P<id>[A-Za-z_$.][A-Za-z0-9_$.]*)
     |(?P<op>==|!=|<=|>=|[-+*/%^<>(),])
    )""", re.VERBOSE)


def split_suffix(text):
    """'sym+4@ha' -> ('sym+4', ha). Only an @ outside quotes at the end counts."""
    at = text.rfind("@")
    if at < 0:
        return text, None
    suffix = text[at + 1:].strip().lower()
    if suffix not in _SUFFIX:
        raise ExprError("unknown relocation modifier '@%s' (only @ha, @h, @hi, @l, @lo)" % suffix)
    return text[:at], _SUFFIX[suffix]


def tokenize(text):
    pos, out = 0, []
    text = text.rstrip()
    while pos < len(text):
        m = _TOKEN.match(text, pos)
        if not m or m.end() == pos:
            raise ExprError("unexpected character in expression: %r" % text[pos:])
        pos = m.end()
        if m.group("num") is not None:
            s = m.group("num")
            out.append(("num", float(int(s, 16)) if s[:2].lower() == "0x" else float(s)))
        elif m.group("id") is not None:
            out.append(("id", m.group("id")))
        else:
            out.append(("op", m.group("op")))
    return out


def evaluate(text, resolve, func=None):
    """Evaluates text. resolve(name) returns a float or raises Unresolved; func(name, value) handles
    functions other than ha/hi/lo (reloc), returning None when it doesn't know one."""
    body, suffix = split_suffix(text)
    tokens = tokenize(body)
    if not tokens:
        raise ExprError("empty expression")
    pos = 0

    def peek():
        return tokens[pos] if pos < len(tokens) else (None, None)

    def take():
        nonlocal pos
        t = peek()
        pos += 1
        return t

    def primary():
        kind, val = take()
        if kind == "num":
            return val
        if kind == "op" and val in "+-":
            v = primary()
            return -v if val == "-" else v
        if kind == "op" and val == "(":
            v = binary(0)
            if take() != ("op", ")"):
                raise ExprError("missing ')' in %r" % text)
            return v
        if kind == "id":
            if peek() == ("op", "("):
                take()
                arg = binary(0)
                if take() != ("op", ")"):
                    raise ExprError("missing ')' after %s( in %r" % (val, text))
                name = val.lower()
                if name in _FUNCS:
                    return _FUNCS[name](arg)
                r = func(name, arg) if func else None
                if r is None:
                    raise ExprError("unknown function %s()" % val)
                return r
            return float(resolve(val))
        raise ExprError("unexpected %r in expression %r" % (val, text))

    def binary(min_prec):
        lhs = primary()
        while True:
            kind, op = peek()
            if kind != "op" or op not in _BINARY:
                return lhs
            prec, right = _BINARY[op]
            if prec < min_prec:
                return lhs
            take()
            rhs = binary(prec if right else prec + 1)
            lhs = _apply(op, lhs, rhs)

    value = binary(0)
    if pos != len(tokens):
        raise ExprError("unexpected %r in expression %r" % (tokens[pos][1], text))
    return suffix(value) if suffix else value


def _apply(op, a, b):
    if op == "+": return a + b
    if op == "-": return a - b
    if op == "*": return a * b
    if op == "/":
        if b == 0:
            raise ExprError("division by zero")
        return a / b
    if op == "%":
        if b == 0:
            raise ExprError("modulo by zero")
        return math.fmod(a, b)
    if op == "^": return a ** b
    if op == "==": return float(a == b)
    if op == "!=": return float(a != b)
    if op == "<": return float(a < b)
    if op == ">": return float(a > b)
    if op == "<=": return float(a <= b)
    if op == ">=": return float(a >= b)
    raise ExprError("unknown operator " + op)


def to_u32(v):
    """Cemu converts a double to uint32 with a C cast; negative values wrap like an int conversion."""
    if math.isnan(v) or math.isinf(v):
        raise ExprError("value is not finite")
    return int(v) & 0xFFFFFFFF
