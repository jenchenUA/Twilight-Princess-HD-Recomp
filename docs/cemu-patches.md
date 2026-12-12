# Cemu patches and cheats

Cemu graphic packs change a game in three ways: graphic rules (resolution, render target sizes),
replacement shaders, and `patches.txt`, which writes PowerPC instructions and data into the game's
executable once it is loaded. The mod manager (`runtime/src/mods/cemu_pack.cpp`) takes the first two.
`patches.txt` cannot work the same way here: the game's code is translated to C ahead of time, so an
instruction written into guest memory at run time is never executed. `tools/cemu_patches/` applies
patches before the translation instead.

## Use

```sh
# what a pack offers and whether it fits your executable
python3 tools/cemu_patches/cemu_patches.py list game/code/Zelda.rpx ~/cemu/graphicPacks/Mods/*

# choose packs and presets; writes build/cemu_patches.json
python3 tools/cemu_patches/cemu_patches.py resolve game/code/Zelda.rpx -o build/cemu_patches.json \
    ~/cemu/graphicPacks/Mods/TwilightPrincessHD_DisableMirror \
    "~/cemu/graphicPacks/Mods/TwilightPrincessHD_RemoveHaze::No distant fog"

# translate the code with them, then build as usual (macOS, Linux, Windows or android/build_native.sh)
python3 tools/recomp/recomp.py game/code/Zelda.rpx build/gen --cemu-patches build/cemu_patches.json
```

A pack argument is a folder with `rules.txt` and `patches.txt` and/or `*.asm` files (read in name order, as
Cemu does). Cemu keeps code caves below 32 MB, where `ba`/`bla` reach them; here they follow `.text`, so such a
branch becomes the relative one to the same address. `::` after it picks presets: `DIR::Name`
for a pack whose presets have no category, `DIR::Category=Name,Other=Name` otherwise; without it a pack
gets its default presets. `--packs-file FILE` reads the same arguments from a file, one per line. To
drop the patches, run `recomp.py` again without `--cemu-patches`. `recomp.py` only rewrites the files
whose contents changed, so a preset change that only touches data rebuilds one file.

## What happens

1. `packs.py` reads `rules.txt` (presets, categories, conditions, `[Default]` values) and `patches.txt`
   (groups, `moduleMatches`, `.origin`, labels, variables, instructions and data directives) the way
   Cemu does (`Cemu/src/Cafe/GraphicPack/`).
2. A group applies when its `moduleMatches` lists the executable's Cemu checksum (`0x1A03E108` for the
   USA v81 `Zelda.rpx`). Each group's code cave is placed after `.text` (from 0x02C50900, 256-byte
   aligned), inside the runtime's direct dispatch window. Symbols resolve over several passes, across a
   pack's groups, as in Cemu.
3. `asm.py` assembles each line with Cemu's syntax and quirks (simplified mnemonics, paired singles,
   `@ha/@h/@l`, branch hints, `bnl`/`bng`). It matches every test case of Cemu's own assembler
   (`tools/cemu_patches/tests/test_asm.py`, run against a Cemu checkout in `ref/cemu`).
4. `recomp.py --cemu-patches` writes the patched instructions and the caves into the code before
   analysis: cave labels that start code become functions, branches into and out of caves become
   calls and tail calls like any other, and relocations of a replaced instruction are dropped.
   The tool warns when a patch lands in a function the runtime hooks (`hooks.txt`): there it applies only
   where the hook calls the original function.
5. Every write, code and data, is also stored in `build/gen/table.c` and copied into guest memory right
   after the executable loads, so `.float`/`.int` patches in `.rodata`/`.data` and data in code caves work
   as in Cemu. The log shows `[cemu] N patch writes applied (code HASH): Pack [group]; ...`.

`import.<lib>.<function>` gets a small thunk after the caves (`lis r12 / addi r12 / mtctr r12 / bctr`),
because the port's import slots (0xC000xxxx) are out of reach of a branch from the code.

## Limits

- Changing a code patch or a preset means translating the code again and rebuilding; the presets can't
  be switched in the game.
- `.callback` (native code Cemu calls) and patches into other modules than `Zelda.rpx` are not supported.
- Patches that only change what the runtime already does differently have no effect. The resolution
  pack's aspect patch is one: the runtime sets the 3D aspect itself (Aspect ratio setting, `aspect.cpp`).
- Cheats that are a value poked every frame (Cemu's memory search) are not patches and don't apply;
  cheat packs that patch code (infinite health, rupees and the like) do.
