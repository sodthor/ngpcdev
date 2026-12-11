# MODE7 refined group bounds experiment — 2026-11-12

## Result

The refined scratch assembly prototype is **10.94% faster** in the ten-call
driving benchmark and **6.63% faster in aggregate** across 224 identical camera
states. All comparisons passed. Individual camera regressions remain (up to
2.871%), so this is not a universal timing improvement or hardware validation.

Production C, assembly, ROM, map and backend code remain unchanged. This is a
specialized prototype using the existing allocated register roles, not an active
generic compiler pass. Only this report was added to the source tree.

## Refinements

1. Move signed-step safety tests out of the per-group loop into scanline setup.
   Steps outside -18724..18724 select the unmodified checked loop for the entire
   scanline, preserving the previous endpoint/no-wrap proof.
2. Calculate seven-step displacements once per scanline. Preserve the outer
   XWA2/XBC2 values on the stack and borrow those registers to retain displacements.
   Both are restored at the common inner-loop exit before original pops/frame use.
   No stack-relative accesses occur while the additional saves are live.
3. Check the first sample before calculating endpoints. If it is out of bounds,
   enter the original first-pixel out-of-bounds body directly: no duplicate check.
4. If the first sample is valid but an endpoint is invalid, enter the original
   first-pixel in-bounds body directly. Subsequent pixels retain original checks.
5. If both endpoints are valid, execute the unchecked eight-pixel loop. Both
   guarded loop backedges return to the lightweight group guard. Unsafe-step rows
   stay in the original loop and do not revisit that guard.

This avoids the spill-heavy C transformation and reduces rejected-group overhead.
It does not yet classify full contiguous spans or skip entire outside segments.

## Measurements

Ten `_update` calls, same Mode7UpdateBench configuration:

| | Original | Refined |
| --- | ---: | ---: |
| Mean cycles/call | 2,829,483 | 2,519,997 |
| Mean instructions/call | 153,932 | 135,633 |
| ROM bytes | 319,087 | 320,152 |

Cycle reduction: **10.94%**; instruction reduction: **11.89%**; ROM growth:
**1,065 bytes**. Metrics use modeled target cycles, not host wall-clock time.

The 960-frame motion/reference-render script passes **38/38** calls (baseline
34/34). Refined mean is 2,530,914 modeled cycles/call. Camera scheduling changes
with renderer throughput, so motion means are not identical-camera comparisons.

## Differential validation

224 identical camera states: 96 boundary/angle cases plus 128 deterministic random
cases, half with coordinates inside 0..1024 and half spanning -1024..2048. Angles
cover both cardinal/intermediate fixed angles and random values in 0..511.

All **448 renderer executions** pass comparisons of:

- All 8,192 bytes of tile RAM, including sky and untouched data.
- Return address/stack balance.
- Preservation of non-scratch GP registers in every bank and all index registers.

Total cycles: **524,792,280 → 490,000,796** (**6.630% reduction**).
134 of 224 camera cases are faster. Per-camera changes range from **11.733%
faster** to **2.871% slower**. This camera sample is a validation distribution,
not a claim about the frequency of states in real gameplay.

Graphics/reference-tile, ISR preservation and 960-frame motion checks also pass.
Both preopt control and optimized prototype assembled and converted successfully.
The preopt build is the original unmodified baseline control. No shared compiler
changes were made, so other projects and full translator tests were not rerun.

## Artifacts and follow-up

ROM: `/tmp/ngpc-group-bounds-refined-20261112/src/mode7/optimized/MODE7.ngp`.

Assembly/map are alongside the ROM. Logs:
`/tmp/ngpc-group-bounds-refined-20261112`.

Reproduction driver: `/tmp/ngpc_group_bounds_refined.py`.
Differential driver: `/tmp/Mode7GroupCompare.java` (compiled in
`/tmp/ngpc-group-bounds-asm-20261112`). These drivers depend on the preserved
baseline/classes from `/tmp/ngpc-address-shift-final-20261112` and the scratch
validation helpers; they are not standalone supported build targets.

Before production integration, encode and test the required allocator/CFG,
register-liveness and frame invariants instead of relying on game-specific text
matches. Verify interrupt behavior while borrowed bank registers/additional saves
are live and perform emulator/hardware playthroughs. Current ISR tests and normal
motion interrupt injection are reassuring but not exhaustive hardware checks.