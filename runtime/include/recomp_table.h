/* Tables emitted by tools/recomp/recomp.py (build/gen/table.c). */
#pragma once
#include "ppc.h"

typedef struct { uint32_t addr; PpcFunc fn; } RecompEntry;
typedef struct { uint32_t slot; uint32_t addr; const char* lib; const char* name; int is_func; PpcFunc fn; } RecompImport;
/* Cemu graphic pack patches (tools/cemu_patches): bytes copied into guest memory once the executable is
   loaded. Code patches are also already part of the translated code. */
typedef struct { uint32_t addr; uint32_t size; const unsigned char* data; } CemuPatchWrite;
typedef struct {
    const CemuPatchWrite* writes;
    unsigned count;
    const char* summary;    /* "Pack [group]; ..." */
    const char* code_hash;  /* "" without patches */
} CemuPatchTable;

#ifdef __cplusplus
extern "C" {
#endif
extern const RecompEntry g_recomp_funcs[];
extern const unsigned g_recomp_func_count;
extern const RecompImport g_recomp_imports[];
extern const unsigned g_recomp_import_count;
extern const uint32_t g_recomp_entry_point;
extern const CemuPatchTable g_recomp_cemu_patches;
#ifdef __cplusplus
}
#endif
