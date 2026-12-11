# PDROMS3 compact sprite emission

## Current status

The handwritten writer below is historical: the user disabled it (`CLANG_`)
and restored the portable C implementation. Compiler efficiency, rather than
game-specific source rewrites, is the goal. Production remains `-O3` with inlining.

The O3 palette-upload caveat is fixed in the backend. A pointer held in XBC
was treated as a promoted scalar alloca: `load i16, ptr %p` emitted `ld wa, bc`
(the pointer's low word), instead of `ld xhl, xbc; ld wa, (xhl+0)`.
Ordinary XBC/XDE/XIX/XIY/XIZ homes now distinguish SSA pointers from scalar
allocas, matching the existing bank-register dereference behavior. No game
source change is needed.

Regression coverage includes all five homes at byte/word/dword/pointer widths,
scalar-alloca controls, and executable reused-pointer loads. The compiler suite
passes 2,709 assembled executions; generic optimizer checks also pass.
The isolated **-O3 -fno-inline** fixture now passes startup/ISR, 30 seeded enemy
palette checks, projectile/collision/render checks, 960 trajectory checks and
1,024 portable-C SetSprite calls (996 modeled cycles, 39 instructions/call).
This is a correctness fix, not a claim that C SetSprite is now as efficient as
the handwritten routine, or that natural production gameplay is fully certified.

## Historical implementation and measurements

PDROMS3's CLANG SetSprite implementation is a noinline, raw entry-stack-ABI
routine. It uses only XWA/XHL, so existing raw-call summaries do not add extra
callee-register saves. Arguments still occupy six two-byte slots. It writes the
two sprite words and palette byte directly, with no frame or temporary spills.
The original C implementation is retained for CC900. All input bits are preserved:
the first word is TileNo OR (Ctrl << 8), not a masked tile/color approximation.

Only this ordinary API writer is intentionally noinline. Existing production
`OPT=-O3` and enabled C inlining are preserved. EXTRA_CFLAGS is now tracked in
the build settings; it can be used for explicit no-inline diagnostic builds.

## Measured improvements

1,024 API calls across all 64 sprite numbers and randomized tile/control/X/Y/
palette values, including tile 0/65535:

| | Original generated SetSprite | Compact writer |
| --- | ---: | ---: |
| Mean modeled cycles/call | 996 | 470 |
| Instructions/call | 39 | 18 |

The writer is **52.81% cheaper in modeled cycles**. Tests verify all neighboring
sprite/palette memory and callee-saved registers in every bank/index register.

An identical-state renderer comparison on the current -O3 production settings
tests 36 states: 0/1/4/8 enemies, 0/2/4 bullets in each bank, scroll 0/48/96:

- All 1,280 bytes of sprite/color memory match baseline.
- Mean showSprites cycles: **110,592.2 -> 88,511.5**, a **19.97% reduction**.
- This does not include player/enemy movement, VBL raster work, final frame wait,
  explosions or actual hardware prefetch. It is not a full-game FPS guarantee.

The baseline -O3 ROM was preserved at `/tmp/ngpc-sprite-emission-baseline` before
the edit. API and renderer checks use the same simulator for both ROMs.

## Reproducible tests

```sh
make -C /home/i51314/ngpc/src/pdroms3 -f makefile.llvm
make -C /home/i51314/ngpc/src/pdroms3 -f makefile.llvm validate-sprite-emission
```

The validation target copies the game to a temporary directory and runs the
complete direct-call regression suite at -O3 -fno-inline, retaining the standalone
entry points those tests require. The backend and assembler paths use symlinks
to the existing toolchain. Production ROM, source and compiler settings are not
replaced by this validation target (normal backend classes may be refreshed).

An optional lower-optimization diagnostic fixture can be run using
`python3 /home/i51314/ngpc/src/transpiler/validate_pdroms3_sprites.py --opt=-O1`.

## Limitations discovered

The earlier generic inlining suggestion was too broad: Clang compiles separate
translation units, so removing -fno-inline does **not** inline library.c's
SetSprite into main.c without cross-module optimization. It instead inlines
several main.c functions and can increase register pressure/assembly size.

Some standalone test symbols disappear under -O3 inlining (loadCommon).
The additional -O3 -fno-inline fixture now passes after the backend pointer-load
fix described above. Production inlined gameplay still needs separate coverage;
the production -O3 settings were not silently downgraded.

Normal production build and portable-C API checks pass; some direct-call
`make ... test` checks require the isolated target because of inlining. Hardware
sound/raster timing and complete natural gameplay remain to be investigated.

Logs: `/tmp/pdroms3-sprite-emission-build.log`,
`/tmp/sprite-emission-regression-o1.log`, and `/tmp/sprite-emission-regression.log`
(the failed -O3 no-inline fixture). Test drivers are committed as
sim.tests.Pdroms3SpriteEmissionTest and sim.tests.Pdroms3SpriteBench.