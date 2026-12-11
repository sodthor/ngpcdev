# Combined generic options: MODE7 and ROM regression sweep

Evidence: `/tmp/all-current-roms-pnyk4u2z`. Isolated builds used current project
IR/Clang optimization choices (O1 for MODE7/SAMPLE2/Bomberman/PDROMS4) and the
current backend. MIX was compiled with retained direct-call symbols for its
established test harness. Assemblies were directly assembled with jump
shortening. Production ROM files and per-project flag selections were not
replaced. MODE7 group-bounds specialization remained enabled in both variants.

Explicit combined options: comparisonConjunctions, narrowIntegerExpressions,
packedByteExpressions, availablePointerReloads, byteHomePacking, pointerRegions,
symbolBaseStores, smallBlockCopies and wordBlockCopies. Demonstrated losing
loopAddressRecurrences/oldIndexBackedges remained off. PDROMS3's private struct
padding does not apply to these projects. Baseline means current backend with
MODE7's existing default options, not a historical compiler or CC900 ROM.

## MODE7

| Metric | Current defaults | Combined options |
| --- | ---: | ---: |
| Motion mean update cycles | 2,534,245 | 2,534,242 |
| Motion mean update instructions | 138,219 | 138,219 |
| Ten-call update mean cycles | 2,495,492 | 2,495,489 |
| Ten-call mean instructions | 135,506 | 135,506 |
| ROM bytes | 319,971 | 319,941 |

No meaningful speed improvement or regression. Motion script covers 960 VBL
input frames, 38 update calls, all verified. Identical-camera differential
passes 224 cameras/448 renderer executions, all 8192 tile bytes and saved
register/stack state. Aggregate cycles: 484,345,420 → 484,345,190 (-0.000%).
Group-guard interrupt cases pass eight executions/16 VBL injections. Graphics
and ISR-preservation tests pass both variants. Absolute modeled cost is about
24.35 VBL periods per update in the ten-call probe; it is not hardware FPS.

## Other ROMs

* SAMPLE_2: preoptimizer and optimized ROMs pass 12 animation iterations,
  graphics/palettes/420 initial map entries and all four movement/tile oracles.
* Bomberman: both forms execute 30,000,000 instructions with VBL injection,
  reach single-player game and movement checkpoints and remain in ROM. This is
  not multiplayer or an exhaustive playthrough test.
* MIX: both forms pass 112 string renderer executions; cursor, selection,
  gravity/removal, 538 level boards, 30 Dynamate boards, saves and Gems
  gauge/clearing/progression/level-up oracles.
* PDROMS4: optimized ROM passes startup to presentation, ISR bank/index/SR/stack
  preservation and timer paths. Full puzzle gameplay was not tested.
* PDROMS3: latest word-copy and padding-switch validation is recorded separately
  in SMALL_BLOCK_COPIES.md and STRUCT_PADDING_EXPERIMENT.md.

All final assemblies complete with zero errors/warnings after shortening.
Generic suite and 2,987 assembled compiler executions pass after the fix below.

## Case-sensitive symbol regression found and fixed

The first optimized MIX assembly failed on `_mixit_palidx1`: byte-home packing
rewrote all instruction text through a lowercased analysis representation,
changing the original `_MIXIT_PALIDX1` reference. Register relocation now matches
register tokens case-insensitively on the original instruction text, preserving
symbol spelling and comments. A mixed-case symbol fixture ensures home packing
still occurs without renaming unrelated symbols. Focused packing validation
passes 1,536 assembled executions; MIX was rebuilt and its full available
preopt/optimized suite rerun successfully. Hardware validation remains open.