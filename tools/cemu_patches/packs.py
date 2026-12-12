"""Cemu graphic packs: rules.txt (definition, presets) and patches.txt (code and data patches).

Follows Cemu's behaviour (src/Cafe/GraphicPack/GraphicPack2*.cpp):
  - a pack applies to a title listed in [Definition] titleIds;
  - presets are grouped by category; per category one is active (the chosen one, else the one with
    default = 1, else the first); [Default] supplies variables no active preset sets; presets with a
    condition are only visible while it evaluates to non-zero;
  - patches.txt has [groups]; a group applies only when one of its moduleMatches checksums is the
    executable's (Cemuhook CRC, see module_crc) or it says moduleMatches = rpx;
  - "0xADDR = insn" patches a fixed address, ".origin = codecave" / ".origin = 0xADDR" start a block,
    "label:" names an address, "name = expression" defines a variable. Addresses up to 8 MiB are code
    cave offsets: each group gets its own cave, 256-byte aligned;
  - symbols are shared by the groups of a pack and resolved over several passes (forward references).
"""
import os
import re
import struct
import zlib

import asm
from expr import ExprError, Unresolved, evaluate, to_u32

CODECAVE_MAX_OFFSET = 8 * 1024 * 1024


class PackError(Exception):
    pass


# ------------------------------------------------------------------ ini (rules.txt)
def read_ini(path):
    """[(section name, [(key, value)])], keys keep their case, '#' and ';' start comments."""
    sections = []
    with open(path, encoding="utf-8-sig", errors="replace") as f:
        for raw in f:
            line = _strip_comment(raw).strip()
            if not line:
                continue
            if line.startswith("[") and line.endswith("]"):
                sections.append((line[1:-1].strip(), []))
            elif "=" in line and sections:
                k, v = line.split("=", 1)
                sections[-1][1].append((k.strip(), v.strip().strip('"')))
    return sections


def _strip_comment(line):
    quote = False
    for i, ch in enumerate(line):
        if ch == '"':
            quote = not quote
        elif ch in "#;" and not quote:
            return line[:i]
    return line


class Preset:
    def __init__(self, name, category, condition, variables, default):
        self.name, self.category, self.condition = name, category, condition
        self.variables, self.default = variables, default


class Pack:
    def __init__(self, folder):
        self.folder = folder
        rules = os.path.join(folder, "rules.txt")
        if not os.path.exists(rules):
            raise PackError("%s has no rules.txt" % folder)
        sections = read_ini(rules)
        definition = dict(next((kv for name, kv in sections if name.lower() == "definition"), []))
        if not definition:
            raise PackError("%s: rules.txt has no [Definition]" % folder)
        self.name = definition.get("name", os.path.basename(folder.rstrip("/")))
        self.path = definition.get("path", self.name)
        self.description = definition.get("description", "")
        self.version = int(definition.get("version", "0") or 0)
        self.title_ids = {int(t.strip(), 16) for t in definition.get("titleIds", "").split(",") if t.strip()}
        self.defaults = {}
        self.presets = []
        for name, kv in sections:
            low = name.lower()
            if low == "default":
                self.defaults = _preset_vars(kv)
            elif low == "preset":
                d = dict(kv)
                if "name" not in d:
                    continue
                self.presets.append(Preset(d["name"], d.get("category", ""), d.get("condition"),
                                           _preset_vars(kv), d.get("default", "0").strip() not in ("", "0")))
        # Cemu reads patches.txt and, in newer packs, every *.asm file of the pack (patch_cheats.asm, ...)
        files = [f for f in sorted(os.listdir(folder)) if f.lower() == "patches.txt" or f.lower().endswith(".asm")]
        self.patches_path = os.path.join(folder, files[0] if len(files) == 1 else "patches.txt")
        self.groups = []
        for f in files:
            self.groups += parse_patches(os.path.join(folder, f))

    def targets(self, title_id):
        return int(title_id, 16) in self.title_ids if isinstance(title_id, str) else title_id in self.title_ids

    def categories(self):
        out = []
        for p in self.presets:
            if p.category not in out:
                out.append(p.category)
        return out

    def variables(self, choices=None):
        """$name -> value for the chosen presets ({category: preset name}, '' for presets without one)."""
        choices = choices or {}
        known = {p.category: {q.name for q in self.presets if q.category == p.category} for p in self.presets}
        for cat, name in choices.items():
            if cat not in known:
                raise PackError("%s has no preset category '%s' (has: %s)" % (self.name, cat, ", ".join(known) or "none"))
            if name not in known[cat]:
                raise PackError("%s: category '%s' has no preset '%s' (has: %s)" % (self.name, cat, name, ", ".join(sorted(known[cat]))))
        values = dict(self.defaults)

        def pick(visible_only, current):
            active = []
            for cat in self.categories():
                candidates = [p for p in self.presets if p.category == cat]
                if visible_only:
                    candidates = [p for p in candidates if not p.condition or _cond(p.condition, current)]
                if not candidates:
                    continue
                chosen = next((p for p in candidates if p.name == choices.get(cat)), None) \
                    or next((p for p in candidates if p.default), None) or candidates[0]
                active.append(chosen)
            return active

        # first pass without conditions (they may name variables of other categories), then with them
        first = pick(False, values)
        current = dict(values)
        for p in first:
            current.update(p.variables)
        for p in pick(True, current):
            values.update(p.variables)
        return values


def _cond(text, values):
    try:
        return evaluate(text, lambda n: values[n] if n in values else _raise_unresolved(n)) != 0
    except ExprError:
        return False


def _raise_unresolved(name):
    raise Unresolved(name)


def _preset_vars(kv):
    out = {}
    for k, v in kv:
        if not k.startswith("$"):
            continue
        name = k.split(":", 1)[0].strip()
        try:
            out[name] = evaluate(v, lambda n: out[n] if n in out else _raise_unresolved(n))
        except ExprError as e:
            raise PackError("preset variable %s = %s: %s" % (name, v, e))
    return out


# ------------------------------------------------------------------ patches.txt
class Entry:
    def __init__(self, kind, line, **kw):
        self.kind, self.line = kind, line
        self.__dict__.update(kw)


class Group:
    def __init__(self, name):
        self.name = name
        self.module_matches = []
        self.rpx_only = False
        self.entries = []
        self.cave_size = 0


def parse_patches(path):
    groups, group = [], None
    current = cave_origin = None
    scheduled = []  # labels waiting for the next instruction's aligned address

    def error(n, msg):
        raise PackError("%s:%d: %s" % (path, n, msg))

    def flush(addr):
        for lab in scheduled:
            lab.addr = addr
            group.entries.append(lab)
        scheduled.clear()

    def finish():
        if group is None:
            return
        flush(current)
        if not group.module_matches and not group.rpx_only:
            error(0, "group [%s] has no moduleMatches" % group.name)
        cave = [e.addr + e.size for e in group.entries if e.kind == "insn" and e.addr < CODECAVE_MAX_OFFSET]
        group.cave_size = max(cave, default=0)
        groups.append(group)

    with open(path, encoding="utf-8-sig", errors="replace") as f:
        lines = f.read().splitlines()
    for n, raw in enumerate(lines, 1):
        line = _strip_comment(raw).strip()
        if not line:
            continue
        if line.startswith("["):
            if not line.endswith("]"):
                error(n, "expected ']'")
            finish()
            group = Group(line[1:-1])
            current, cave_origin = None, 0
            continue
        m = re.match(r"(?i)modulematches\s*=\s*(.*)$", line)
        if m:
            if group is None:
                error(n, "moduleMatches outside of a group")
            for part in m.group(1).split(","):
                part = part.strip()
                if part.lower() == "rpx":
                    group.rpx_only = True
                    break
                try:
                    group.module_matches.append(int(part, 0))
                except ValueError:
                    error(n, "invalid moduleMatches value '%s'" % part)
            continue
        if group is None:
            error(n, "patch outside of a [group]")
        fixed = None
        m = re.match(r"(0[xX][0-9a-fA-F]+)\s*=\s*(.*)$", line)
        if m:
            fixed, line = int(m.group(1), 16), m.group(2).strip()
        m = re.match(r"(?i)\.origin\s*=\s*(.*)$", line)
        if m:
            if fixed is not None:
                error(n, ".origin must appear alone without an <address> = prefix")
            arg = m.group(1).strip()
            if arg.lower() == "codecave":
                current = cave_origin
            else:
                try:
                    current = int(arg, 0)
                except ValueError:
                    error(n, ".origin must be followed by codecave or an address")
            continue
        m = re.match(r"(?i)\.callback\s+entry\s+(\S+)$", line)
        if m:
            group.entries.append(Entry("callback", n, symbol=m.group(1)))
            continue
        m = re.match(r"([A-Za-z_.$][A-Za-z0-9_.$]*)\s*:$", line)
        if m:
            if fixed is not None:
                group.entries.append(Entry("label", n, name=m.group(1), addr=fixed))
            elif current is None:
                error(n, "label has no address (no .origin)")
            else:
                scheduled.append(Entry("label", n, name=m.group(1), addr=None))
            continue
        m = re.match(r"([A-Za-z_.$][A-Za-z0-9_.$]*)\s*=\s*(.+)$", line)
        if m and not m.group(1).startswith("."):
            group.entries.append(Entry("var", n, name=m.group(1), expr=m.group(2).strip()))
            continue
        # an instruction or data directive
        addr = fixed if fixed is not None else current
        if addr is None:
            error(n, "no address for this line (declare .origin or prefix it with <address> =)")
        try:
            name = asm.parse_line(line)[0]
            if name == ".align":
                align = int(evaluate(asm.parse_line(line)[1][0], _raise_unresolved))
                if align & (align - 1):
                    error(n, ".align must be a power of two")
                size = 0
            else:
                size, align = asm.layout(line)
        except (asm.AsmError, ExprError) as e:
            error(n, str(e))
        if fixed is None and align:
            pad = (-addr) % align
            addr += pad
        flush(addr)
        if fixed is None:
            current = addr + size
            if current <= 32 * 1024 * 1024:
                cave_origin = max(cave_origin, current)
        if size:
            group.entries.append(Entry("insn", n, text=line, addr=addr, size=size))
    finish()
    return groups


# ------------------------------------------------------------------ module checksum
def module_crc(rpx_path):
    """The Cemuhook-style checksum Cemu matches against moduleMatches (rpl.cpp, RPLLoader_BeginCemuhookCRC).
    Integers enter the CRC in little-endian byte order, as Cemu hashes them from host memory."""
    d = open(rpx_path, "rb").read()
    shoff, = struct.unpack_from(">I", d, 0x20)
    shentsize, shnum, shstrndx = struct.unpack_from(">HHH", d, 0x2E)
    secs = [struct.unpack_from(">10I", d, shoff + i * shentsize) for i in range(shnum)]
    sym = strtab = -1
    for i, s in enumerate(secs):
        if s[1] == 2:
            sym = i
        if s[1] == 3 and i != shstrndx and strtab == -1:
            strtab = i
    c = zlib.crc32(b"\x7fRPX")
    for v in (shnum, sym, strtab, shstrndx):
        c = zlib.crc32(struct.pack("<i", v), c)
    for name, typ, flags, addr, off, size, _link, _info, align, _ent in secs:
        if typ == 8:
            raw, raw_size = None, size
        elif flags & 0x08000000:
            raw_size, = struct.unpack_from(">I", d, off)
            raw = zlib.decompress(d[off + 4:off + size])
        else:
            raw_size, raw = size, d[off:off + size]
        for v in (name, typ, flags, addr, raw_size, align):
            c = zlib.crc32(struct.pack("<I", v), c)
        if raw and raw_size:
            c = zlib.crc32(raw, c)
    return c & 0xFFFFFFFF


# ------------------------------------------------------------------ resolving
class Module:
    """What patches resolve against: the executable's allocated sections and its imports."""
    def __init__(self, rpx):
        self.sections = [(s.name, s.addr, s.size) for s in rpx.sections
                         if s.addr and s.addr < 0xC0000000 and (s.flags & 2)]
        self.imports = {}  # (lib, name) -> import slot address
        for sym in rpx.symbols:
            if sym.import_lib:
                self.imports[(sym.import_lib.lower().replace(".rpl", ""), sym.name)] = sym.value
        text = rpx.by_name[".text"]
        self.text = (text.addr, text.addr + text.size)

    def section_of(self, addr):
        for name, lo, size in self.sections:
            if lo <= addr < lo + size:
                return name
        return None


class Resolved:
    def __init__(self):
        self.writes = []   # (addr, bytes, pack name, group name)
        self.caves = []    # (base, size, pack name, group name)
        self.applied = []  # (pack name, group name)
        self.skipped = []  # (pack name, group name, reason)
        self.thunks = {}   # import slot -> thunk address
        self.entries = set()  # code addresses the recompiler must treat as function entries


class Thunks:
    """import.<lib>.<func> as Cemu packs use it: a callable address within branch range of the code.

    The port's import slots are at 0xC000xxxx, out of reach of bl (+-32 MiB) from the code, so every
    import a pack names gets a 16-byte thunk after the code caves: lis r12 / addi r12 / mtctr r12 / bctr
    (r12 and CTR are volatile across calls). The recompiler turns the bctr into a dispatch to the import."""
    SIZE = 16

    def __init__(self, out, base, limit):
        self.out, self.base, self.limit = out, base, limit
        self.next = base

    def address(self, slot, label):
        if slot not in self.out.thunks:
            if self.next + self.SIZE > self.limit:
                raise PackError("no room for the import thunk of %s" % label)
            self.out.thunks[slot] = self.next
            self.out.entries.add(self.next)
            hi, lo = ((slot + 0x8000) >> 16) & 0xFFFF, slot & 0xFFFF
            code = struct.pack(">4I", 0x3D800000 | hi, 0x398C0000 | lo, 0x7D8903A6, 0x4E800420)
            self.out.writes.append((self.next, code, "import thunk", label))
            self.next += self.SIZE
        return self.out.thunks[slot]


def resolve_packs(selected, module, crc, cave_base, cave_limit, out=None):
    """selected: [(Pack, {category: preset})]. Places every matching group's code cave from cave_base
    up (256-byte aligned) and returns a Resolved with all bytes to write."""
    out = out or Resolved()
    # caves first (their sizes are known from parsing), import thunks after all of them
    plan = []
    cave_next = cave_base
    for pack, choices in selected:
        presets = pack.variables(choices)
        groups = []
        for g in pack.groups:
            if crc in g.module_matches or g.rpx_only:
                groups.append(g)
            else:
                out.skipped.append((pack.name, g.name, "moduleMatches %s, executable is %08X" %
                                    (", ".join("%08X" % m for m in g.module_matches), crc)))
        bases = {}
        for g in groups:
            if g.cave_size:
                cave_next = (cave_next + 255) & ~255
                if cave_next + g.cave_size > cave_limit:
                    raise PackError("%s [%s]: not enough code cave space (%d bytes)" % (pack.name, g.name, g.cave_size))
                bases[id(g)] = cave_next
                out.caves.append((cave_next, g.cave_size, pack.name, g.name))
                cave_next += g.cave_size
        plan.append((pack, groups, bases, presets))
    thunks = Thunks(out, (cave_next + 15) & ~15, cave_limit)
    for pack, groups, bases, presets in plan:
        _resolve_groups(pack, groups, bases, presets, module, out, thunks)
    return out


def _relocate(addr, base, module):
    if addr <= CODECAVE_MAX_OFFSET:
        if base is None:
            return None
        return base + addr
    return addr if module.section_of(addr) else None


def _resolve_groups(pack, groups, bases, presets, module, out, thunks):
    symbols = {}
    pending = [(g, e) for g in groups for e in g.entries if e.kind in ("label", "var")]

    def lookup(name):
        if name.startswith("$"):
            if name in presets:
                return presets[name]
            raise PackError("%s: unknown preset variable %s" % (pack.name, name))
        if name.lower().startswith("import."):
            parts = name.split(".")
            if len(parts) != 3:
                raise PackError("%s: invalid import syntax %s" % (pack.name, name))
            key = (parts[1].lower().replace(".rpl", ""), parts[2])
            if key not in module.imports:
                raise PackError("%s: %s.%s is not imported by the executable, so this port can't call it"
                                % (pack.name, parts[1], parts[2]))
            return float(thunks.address(module.imports[key], "%s.%s" % key))
        if name in symbols:
            return symbols[name]
        raise Unresolved(name)

    def func(group):
        def f(name, value):
            if name == "reloc":
                r = _relocate(to_u32(value), bases.get(id(group)), module)
                if r is None:
                    raise PackError("%s [%s]: reloc(%08X) points to no known memory region" % (pack.name, group.name, to_u32(value)))
                return float(r)
            return None
        return f

    for _ in range(30):
        progress, left = False, []
        for g, e in pending:
            try:
                if e.kind == "label":
                    r = _relocate(e.addr, bases.get(id(g)), module)
                    if r is None:
                        raise PackError("%s:%d: label %s at %08X is in no section or code cave" % (pack.patches_path, e.line, e.name, e.addr))
                    value = float(r)
                else:
                    value = float(to_u32(evaluate(e.expr, lookup, func(g))))
            except Unresolved:
                left.append((g, e))
                continue
            except ExprError as ex:
                raise PackError("%s:%d: %s" % (pack.patches_path, e.line, ex))
            if e.name in symbols:
                raise PackError("%s:%d: symbol %s is already defined" % (pack.patches_path, e.line, e.name))
            symbols[e.name] = value
            progress = True
        pending = left
        if not pending or not progress:
            break
    if pending:
        g, e = pending[0]
        raise PackError("%s:%d: cannot resolve %s" % (pack.patches_path, e.line, getattr(e, "expr", e.name)))

    for g in groups:
        for e in g.entries:
            if e.kind == "callback":
                raise PackError("%s:%d: .callback entry is not supported by this port" % (pack.patches_path, e.line))
            if e.kind != "insn":
                continue
            addr = _relocate(e.addr, bases.get(id(g)), module)
            if addr is None:
                raise PackError("%s:%d: address %08X is in no section of the executable" % (pack.patches_path, e.line, e.addr))
            try:
                data = asm.assemble(e.text, addr, lookup, func(g))
            except Unresolved as u:
                raise PackError("%s:%d: unknown symbol %s" % (pack.patches_path, e.line, u.name))
            except (asm.AsmError, ExprError) as ex:
                raise PackError("%s:%d: %s: %s" % (pack.patches_path, e.line, e.text, ex))
            if len(data) != e.size:
                raise PackError("%s:%d: size changed between layout and assembly" % (pack.patches_path, e.line))
            out.writes.append((addr, data, pack.name, g.name))
        out.applied.append((pack.name, g.name))
