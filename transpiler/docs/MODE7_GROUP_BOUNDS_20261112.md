# MODE7 eight-pixel bounds fast path — 2026-11-12

## Result: promising for driving, not enabled globally

The scratch assembly prototype improves the ten-call driving benchmark by 3.29%,
but regresses a broader identical-camera sample. Production C, assembly, ROM,
map and backend code remain unchanged. This report is the only source-tree edit.

## Safety proof

Before removing eight per-pixel checks, test the first and seventh-step endpoint
of both coordinates. Endpoints must be within `0..0x1ffff`. Also restrict signed
coordinate steps to `-18724..18724`, so seven steps cannot exceed 131068 units.
This rejects modular-wrap paths where endpoints appear valid but intermediate
samples are out of range. Endpoint arithmetic uses unsigned wrapping in the C
prototype; the step restriction and initial bounds make accepted paths ordinary
nonwrapping linear interpolation. Original slow-path checks handle rejected groups.
Pixel eight still advances the coordinates, matching the original renderer.

100,000 independent randomized endpoint-proof checks passed (8,340 accepted
groups), mixing valid small steps with full-width adversarial steps/coordinates.

## Source-level prototype

Added scratch-only unchecked PIXEL macros and a conditional per eight-pixel group.
Step safety and seven-step displacements are computed per scanline. The compiler
merged the branches and no longer applied the original inner-loop register
allocation. Generated assembly has extensive spills and conditional-select work.

Ten-call mean: **7,851,577 cycles**, versus **2,829,483** baseline. ROM: 321,028
bytes versus 319,087. Graphics/ISR checks passed, and the 960-frame reference-render
verification passed all 12 completed calls. This source transformation is rejected.

## Assembly-level prototype

Retained the existing allocated pixel register roles and duplicated the inner
loop into checked and unchecked paths. A per-group guard checks signed step
range and first/last endpoints. The unchecked copy removes all eight bounds
checks and out-of-range branches, retaining the original sampling, colors,
coordinate increments, tile writes, counter and saved-register behavior.

This is a specialized scratch experiment, not a generic optimizer pass: it relies
on verified current `_update` register roles and CFG. The slow loop exits skip the
appended fast copy; both loop backedges return to the guard. XIX/XIZ/XWA are
scratch inside the allocated loop and are saved/restored by the original function.

| Ten-call driving benchmark | Original | Assembly fast path |
| --- | ---: | ---: |
| Mean cycles/call | 2,829,483 | 2,736,419 |
| Mean instructions/call | 153,932 | 146,233 |

This is **3.29% fewer modeled cycles** and about **5.00% fewer instructions**.
The 960-frame motion/reference-render check passes 35/35 calls (34/34 baseline).
Camera schedules differ as rendering throughput changes; this motion result is
not an identical-camera comparison.

## Broader differential validation

A separate scratch Java driver executes original and modified ROMs at the same
96 camera states: coordinates around 0, 512, 1024, just outside bounds, startup,
and eight angles. No interrupts are injected during the renderer comparison.
All 192 executions pass:

- Exact comparison of all 8,192 bytes of tile RAM, including sky/untouched bytes.
- Return/stack balance and preservation of all non-scratch bank/index registers.

However, total cycles across these cameras increase from **230,443,624** to
**241,747,353** (**4.905% slower**). Individual changes range from **4.365% faster**
to **26.471% slower**. Groups that cannot take the fast path pay the extra guard
cost before executing the original checks. Therefore this is not a universal win.

Potential follow-up: compute step safety once per row and classify contiguous
in-bounds pixel spans, avoiding a full endpoint guard for each rejected group.
This needs careful CFG/register-allocation support to avoid the source prototype's
spill explosion. Hardware timing has not been measured.

## Artifacts

- Source prototype: `/tmp/ngpc-group-bounds-20261112`;
  driver `/tmp/ngpc_group_bounds.py`.
- Assembly prototype: `/tmp/ngpc-group-bounds-asm-20261112`;
  driver `/tmp/ngpc_group_bounds_asm.py`.
- Differential driver: `/tmp/Mode7GroupCompare.java`.
- Baseline: `/tmp/ngpc-address-shift-final-20261112/src/mode7/optimized`.

No shared backend changes were made, so unrelated projects/full translator tests
were not rerun. Both scratch prototypes assembled; graphics, ISR and motion
verification passed. Preopt in the assembly experiment is the unmodified control.