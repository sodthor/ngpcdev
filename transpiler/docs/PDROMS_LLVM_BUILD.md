# PDROMS3 / PDROMS4 LLVM builds

## Optional PDROMS3 record padding

`STRUCT_PADDING=false` is the default. Enable the private SHOOT/ENEMY
power-of-two layout policy with two independent caps (defaults shown):

```sh
make -C /home/i51314/ngpc/src/pdroms3 -f makefile.llvm \
  STRUCT_PADDING=true STRUCT_PADDING_MAX_SIZE=16 STRUCT_PADDING_MAX_BYTES=7
```

The first limit caps final record size; the second caps extra trailing bytes.
Other struct layouts and original CC900 makefiles remain untouched. Layout
changes are recorded in Clang flags and force regeneration. Python 3 inserts
test stride metadata in LLVM assembly before END. See
[STRUCT_PADDING_EXPERIMENT.md](STRUCT_PADDING_EXPERIMENT.md) for examples,
measurements and validation. Small even-length nonvolatile memcpy operations
now use LDIRW with a word count; odd lengths retain LDIRB.

## PDROMS3 measured defaults (current)

**Safety update:** `AVAILABLE_POINTER_RELOADS` now defaults to `false` following
a user report of wrong scroll-plane tiles when moving backward. The default
description and measurements below record the earlier enabled configuration.
The pass's shift/SCC destination barrier has been corrected, but backward-scroll
hardware validation is required before promoting it again. The completed
simulator retry passes 64 backward-scroll cases, 96 fillLine differentials,
startup/ISR and gameplay tests with corrected-enabled and safe-disabled builds;
see `AVAILABLE_POINTER_RELOADS.md` for exact evidence and limitations.

`BYTE_HOME_PACKING ?= false` is a separate experimental allocation option.
It packs byte-only homes and caches repeated private pointers in the released
ordinary register. Correctness gates pass; full-register saves now occur only
inside qualifying cache regions, eliminating the previous non-compaction save
overhead. See `BYTE_HOME_PACKING.md` before opting in.

`POINTER_REGIONS ?= false` optionally allocates local pointer caches independently
of byte-home packing, preferring proven-dead registers before borrowing live
ones with balanced local saves. It also performs conservative depth-aware
private-frame compaction. See `POINTER_REGIONS.md` for matched measurements,
combined-option correctness gates and limitations.

PDROMS3 now defaults to `-O3 -DSET_SPRITE_INLINE`, with generic comparison
conjunction fusion, closed integer-expression narrowing, packed-byte expression
selection and available private-pointer reload elimination enabled by default in
the Java backend (see BACKEND_OPTIONS.md). `ngpc.comparisonConjunctions`,
`ngpc.narrowIntegerExpressions`, `ngpc.packedByteExpressions` and
`ngpc.availablePointerReloads` can each be overridden with `false` through
`BACKEND_JAVA_FLAGS` for differential builds. `ngpc.loopAddressRecurrences` and
`ngpc.oldIndexBackedges` default false; the current best combined
candidate was measured without them. PDROMS4 defaults are unchanged.

The `.llvm-flags` stamp records `BACKEND_JAVA_FLAGS` as well as Clang/BIOS settings,
so changing a backend option invalidates the generated assembly. Ordinary
Clang inlining remains enabled in production; isolated direct-call validation
uses `OPT=-O3 EXTRA_CFLAGS=-fno-inline` to retain API entry points.

Measured 2026-12-10 with the default backend options against the rebuilt
`PDROMS3_CC900.ngp`/`.map` (CC900 O3, no sprite inlining, ENEMY=10/SHOOT=6; LLVM
uses `-O3 -DSET_SPRITE_INLINE` with ENEMY=16/SHOOT=8 padding). The ROM passes
startup/ISR (`PdromsBuildTest`), 36 renderer output states with all 1,280
sprite/color bytes, and per-stage state equality for the high-load stages.

- ROM size: 1,496,153 -> 1,426,483 bytes (-4.66%).
- Mean renderer cycles: **58,410.2 -> 50,970.7 (-12.74%)**; instructions
  -13.09%, stack reads -41.02%, stack writes +7.39%.
- Five enemies/twelve shots per bank: showSprites 97,833 -> 90,192 (-7.81%),
  shootsMove 130,391 -> 89,331 (-31.49%), enemiesMove 10,664 -> 11,090 (+3.99%).
- `enemiesMove`, 18 scenarios of 1/4/8 enemies: 289,325 -> 283,429 (-2.04%). The
  earlier +36% gap is closed; LLVM is still slower with one enemy and in the
  compaction path.
- Full frame, twelve shots per bank: work 222,466 -> 188,677 (-15.19%) at four
  enemies and 287,558 -> 213,964 (-25.59%) at eight; at four and five enemies the
  frame needs 2 VBLs instead of 3.
- `playerMove`, `bonusMove` and `scrollLevel` are slower in relative terms
  (`playerMove` 576 -> 1,815 cycles) but small in absolute cost; not investigated.

The no-inline gameplay validation (palette, border, shooting, trajectory and
sprite API checks) was not rerun for these figures. These are modeled costs, not
hardware FPS. The historical defaults below describe earlier versions and still
apply to PDROMS4 where unchanged.

Build in WSL/Linux with clang-22, Java (including the Java assembler `Tlcs900Assembler`,
which replaces Wine/ASL; `ASSEMBLER=asl` is a fallback) and GNU make (4.3+):

```sh
make -C /home/i51314/ngpc/src/pdroms3 -f makefile.llvm
make -C /home/i51314/ngpc/src/pdroms4 -f makefile.llvm
make -C /home/i51314/ngpc/src/pdroms3 -f makefile.llvm test
make -C /home/i51314/ngpc/src/pdroms4 -f makefile.llvm test
```

Outputs: `/home/i51314/ngpc/src/pdroms3/PDROMS3.ngp` (size varies with backend updates) and
`/home/i51314/ngpc/src/pdroms4/PDROMS401.ngp` (1,690,458 bytes), with assembly,
pre-optimization assembly, separate ROM-data include and maps.

Defaults: `clang-22 -O1`, automatic register allocation and standalone assembly
optimization. `-DCLANG` activates compatibility macros; do not define CLANG
unconditionally in source headers. `-ffreestanding` avoids hosted built-in name
conflicts (`expl`); `-fno-inline` preserves assembly routines' fixed labels and
stack-argument ABI. Header/data changes and compiler/optimization flag changes
invalidate compilation. Original CC900 makefiles are preserved.

Compatibility changes:

- CLR interrupt keyword/assembly macro compatibility and ISR aliases containing
  `Interrupt` (required by the current backend's ISR detection).
- PDROMS4 `clearScreen` alias avoids a case-insensitive ASL collision with
  library `ClearScreen`.
- ASL-compatible assembly numeric literals and explicit byte memory operations;
  hardware equates are supplied by shared assembler includes, not redefined.
- Shutdown prototype, sprite pointer cast and unsigned wrapping multiply fallback.
- Volatile watchdog/shutdown/raster/CPU-control accesses.
- Signed `LINE_END` sentinel preserves PDROMS4 comparisons under 32-bit C integer
  promotion (the legacy 0xf000 sentinel was never equal to a signed short in LLVM).

Shared backend fixes exposed during the port:

- Packed initializer boundary parsing ignores quoted/escaped string bytes such
  as `}`, `[` and `{`; PDROMS3 curve globals previously generated invalid assembly.
- `llvm.abs.i8/i16/i32` lowers to inline signed absolute value, including wrapping
  signed minimum for `poison=false`; i32 uses complement/add because NEG has no
  32-bit TLCS form. Added 42 raw/optimized assembled regression executions.

Validation:

- Both normal LLVM make builds: PASS, final ASL 0 errors / 0 warnings.
- Both `PdromsBuildTest` smoke checks: PASS. Runs startup to presentation with
  known BIOS/Z80 routines stubbed, VBL detection dispatched, all four register
  banks/index/SR/stack preservation for installed handlers, and PDROMS4 sample
  timer busy/normal/end paths. Does not claim full gameplay/audio verification.
- Packed initializer regression: PASS.
- Full correctness suite: 2,697 assembled executions PASS.
- Generic optimizer suite: PASS (fresh Java compilation).
- MODE7, SAMPLE_2, MIX and Bomberman rebuilt/assembled in isolation. MODE7,
  SAMPLE_2 and Bomberman preopt/optimized simulation checks passed. MIX's normal
  build lacks symbols needed by some direct-call tests; the dedicated
  `validate-optimizer` target passed all preopt/optimized tests as intended.

Logs: `/tmp/pdroms3-llvm-build.log`, `/tmp/pdroms4-llvm-build.log`,
`/tmp/pdroms-llvm-correctness.log`, `/tmp/ngpc-pdroms-shared-backend/`, and
`/tmp/ngpc-mix-validation-tafqsqbe/`.

Existing source warnings (curve byte truncation, unused locals, etc.) are not
suppressed. Hardware raster synchronization, sound and complete playthroughs
remain unverified. The MODE7-specific group-bounds pass is not used here.

## Enemy-color regression follow-up

The new `Pdroms3EnemyColorTest` reproduced wrong enemy sprite palettes (expected
palette 13, actual 34). Palette RAM uploads themselves were correct. The backend
kept the address of a pointer cell in XHL instead of loading its pointer value
before an immediate dereference. Palette-index reads therefore read the bytes of
the pointer address rather than `ENEMY*_PALIDX1`. The pointer-load fast path now
dereferences the cell and materializes pending indexed addresses first.

Investigation also exposed nested struct sizing: `%struct.ENEMY` contains a
six-byte ENTITY, but was sized as eight bytes instead of ten. Struct layouts now
resolve nested named types independently of declaration order, using aggregate
alignment rather than total byte size (arrays inherit element alignment).

PDROMS3 was rebuilt with both fixes. All 30 seeded enemy scenarios passed actual
palette RAM uploads and four visible sprite tile/palette checks, covering all
three enemy types. `make ... -f makefile.llvm test` runs this regression alongside
the startup/ISR test. PDROMS4 smoke tests also passed after rebuilding.

Full correctness now passes 2,701 assembled executions, including new immediate
pointer-load/store and nested-layout regression checks. Generic optimizer suites,
packed initializer regression, full MIX validation and MODE7 group-bounds
validation passed. Logs: `/tmp/pdroms3-enemy-correctness.log`,
`/tmp/pdroms3-enemy-regression.log`, `/tmp/pdroms4-enemy-regression.log`,
`/tmp/ngpc-mix-validation-zclq974f`, `/tmp/ngpc-mode7-group-bounds-uke94ulw`.

## Enemy-projectile regression follow-up

Projectile creation wrote enemy shots 64 bytes into `sh`, overlapping the player
bank, rather than at the correct 96-byte boundary. Aggregate GEP lowering used
the default four-byte size for named structs inside arrays instead of consulting
the resolved layout table. `SHOOT` is six bytes; `[16 x SHOOT]` is 96 bytes.
Both variable and constant aggregate GEP stride calculations now use layouts.

Added `Pdroms3ShootTest` to the PDROMS3 `test` target. It reproduced the bad enemy
bank (first shot X=0 instead of 80) and now passes all powers 0..3, speeds 1/2,
creation, five movement frames, removal/compaction, rush/curve firing and cooldown,
and enemy-shot player damage/explosion behavior. Original gameplay C is unchanged.

Full correctness: 2,703 assembled executions PASS, including a nested array-of-
struct stride fixture. PDROMS3 startup, enemy-color and projectile tests and
PDROMS4 smoke tests pass after rebuild. MIX and MODE7 complete validation targets
also pass. Logs: `/tmp/pdroms3-shoot-correctness.log`,
`/tmp/pdroms3-shoot-regression.log`, `/tmp/pdroms4-shoot-regression.log`,
`/tmp/ngpc-mix-validation-yxysuifg`, `/tmp/ngpc-mode7-group-bounds-mgklgs3e`.

## Scrolling/projectile-render follow-up

Earlier projectile tests covered simulation state but missed rendering. Expanded
tests reproduced an enemy projectile drawn at screen X=152 instead of 116. Five
GEPs in showSprites were emitted as `gep unhandled`: struct elements based on an
inline constant-expression GEP (enemy shots and explosion banks). Their stale
pointer slots could read unrelated state, explaining incorrect visual dependence
on scrolling. The constant-GEP-base lowering now handles named struct element
types using the resolved layout stride. No gameplay C coordinates were changed.

After rebuild: 32 scrolling projectile-render checks pass; 960 enemy trajectory/
render checks across all ten curves and four horizontal scroll positions pass,
with varying vertical scroll registers. Enemy coordinates advance exactly two
curve bytes per simulation call and are unchanged by rendering; screen X subtracts
camera scroll. Added these tests to the normal PDROMS3 `test` target.

Slow motion is a separate performance issue: a representative simulator gameplay
step took about 116,000 cycles (over the ~102,485 frame budget), of which
showSprites accounted for about 101,000. This excludes the VBL handler and final
wait. The main loop also resets VBCounter after its work, then waits for another
VBL, so missed frames slow trajectories in wall-clock time. This timing behavior
has NOT been changed or claimed fixed; target hardware timing needs profiling.
Tests establish per-call trajectories, not a full natural-gameplay playthrough.

Full correctness remains green at 2,703 executions; PDROMS3 complete tests,
PDROMS4 smoke tests and MIX validation pass. Logs:
`/tmp/pdroms3-trajectory-correctness.log`, `/tmp/pdroms3-trajectory-regression.log`,
`/tmp/pdroms4-trajectory-regression.log`, `/tmp/ngpc-mix-validation-ut7znl22`.