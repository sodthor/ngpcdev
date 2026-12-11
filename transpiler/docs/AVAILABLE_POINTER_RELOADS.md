# Available private-pointer reload elimination

## Backward-scroll regression safety update

The user reported corrupted scroll-plane tiles when moving backward with this
option enabled, and correct behavior with it disabled. PDROMS3 at that time defaulted
`ngpc.availablePointerReloads=false` (now `true` after the corrected barrier fix); historical measurements below must not be
treated as a correctness guarantee for backward scrolling.

Inspection found that SLA/SRA/SRL and SCC write their second operand, while
the pass inspected the first. A shifted pointer (including a word alias) could
therefore remain falsely available and have a necessary reload removed. These
instructions now invalidate availability using the destination operand.
New positive/negative shape and assembled full-state/device-trace controls
exercise those barriers. This is a confirmed generic proof defect, not yet a
confirmed reproduction of the user's exact gameplay path.

Validation retry logs are under `/tmp/pointer-regression-validation`. Focused
tests pass 2,157 checks, including 1,728 assembled differential executions;
the generic suite passes. Full compiler/build and actual backward-scroll ROM
checks still need completion/inspection before claiming the issue resolved.

`sim.tests.Pdroms3BackwardScrollTest` was added to exercise the actual
scrollLevel backward row-fill path with independently calculated expected
tiles for both complete scroll planes. It selects empty collision cells from
the real level data and asserts that the backward fill path executes. This
test initially lacked confirmed execution after terminal integration stalled.
The completed retry below supersedes that pending status. It supports a ROM/map
with a retained scrollLevel entry point, optionally followed by a second pair
for enabled/disabled differential checking.

### Validation retry completed

Evidence: `/tmp/pointer-regression-validation`,
`/tmp/backward-pointer-fixed-ab-pji1p6gj` and `/tmp/backward-complete-2zuc6euv`.

* Compilation, focused pointer tests (2,157 checks / 1,728 assembled executions),
  generic suite and 2,835 compiler executions with the pass enabled all pass.
* Production rebuilt with the pass **disabled**; startup/ISR and all 64 backward
  row-refill cases pass the independent full-scroll-plane tile oracle.
* Isolated corrected-enabled inline ROM matches disabled production across the
  64 backward cases and 36 renderer states; startup/ISR checks pass.
* Separate O3/no-inline enabled/disabled builds pass 64 backward cases and 96
  fillLine differential cases with tile oracles, complete tile RAM and live
  caller register/status/stack checks. fillLine is unchanged at 30,972 cycles.
* Corrected-enabled no-inline gameplay passes palettes, 3,519 border states,
  shooting, 960 trajectories, 64 backward cases and 1,024 sprite API calls.

The initial direct fillLine attempt on the inline ROM failed because Clang
inlined away the standalone entry point; the no-inline fixture resolves this
test-harness limitation without changing production flags.

`makefile.llvm test` now includes the backward-scroll oracle. The corrected pass
remains **disabled by default pending physical hardware revalidation**; these
seeded simulator cases do not prove every gameplay path or reproduce the exact
reported hardware sequence. Current safe-disabled renderer mean is 54,808.4
cycles versus 54,526.5 for the corrected-enabled isolated ROM (-0.51%).

Opt-in: `-Dngpc.availablePointerReloads=true` on the standalone optimizer.
Default is off. This generic bounded pass removes repeated loads of an
unchanged ordinary dword register from an unchanged private four-byte cell.
Availability starts at either LD P,(cell) or LD (cell),P. The cell is retained
for other users/lifetimes. Pointer reads and stores through it preserve its
availability; register-byte alias writes and overlapping cell writes stop it.

Requires bank-zero compiler ABI, fixed nonescaping frame and ordinary dword
registers. Labels, branches, calls, stack changes, unknown/status effects,
auto-update addressing and implicit MUL/DIV effects are conservative barriers.
The bounded scan is at most 48 lines; comments on eliminated loads survive.
No device read/write is removed or reordered. No game name, hardware address,
sprite count or record stride is bound in the optimization.

## Validation

`AsmOptimizerPointerReloadTest` passes 1,182 checks, including 768 assembled
executions across GP/index roles, complete live-state equality, logical device
write width/value/order equality and cheaper modeled cycles. Generic suite
passes. Full compiler correctness with pointer reload availability, expression
narrowing and conjunctions enabled passes 2,835 executions.
Logs: `/tmp/pointer-reload-{focused,generic,compiler}.log`.

The executable test exposed an overly conservative register-effect check:
a store through P was treated as a write to P. LD memory destinations now
correctly leave the register unchanged; auto-update forms remain rejected.

## Identical-input ROM measurement

Artifacts: `/tmp/pointer-reload-load-ab-_4hhyofk`. Identical LLVM inputs and
O3/SET_SPRITE_INLINE flags; integer narrowing and conjunction fusion enabled
on both sides. Only pointer reload admission differs. Both startup/ISR checks,
36 renderer states and 60 load-stage states match.

| Mean renderer metric | Disabled | Enabled |
| --- | ---: | ---: |
| Modeled cycles | 55,211.8 | 54,924.0 (-0.52%) |
| Instructions | 2,562.9 | 2,553.2 (-0.38%) |
| Stack read bytes | 672.5 | 633.5 (-5.80%) |
| Stack write bytes | 628.1 | 628.1 |
| Fetch bytes | 7,220.6 | 7,191.3 (-0.41%) |

Five enemies / twelve shots per bank: showSprites 100,236 -> 99,801 cycles
(-0.43%). shootsMove remains 118,972 and enemiesMove 14,515. ROM decreases
129 bytes. This incremental gain does not resolve the remaining enemy movement
gap or high-shot rendering deficit. It is local pointer availability, not yet
full loop pointer recurrence/residency allocation.

Production source, ROM and flags were unchanged. A separate no-inline gameplay
run was attempted but terminal execution completion was not confirmed; do not
claim that additional gate until `/tmp/pointer-reload-gameplay.log` is verified.
Full-frame deadlines, hardware timing, pre-spill packing and general pointer
recurrences remain outstanding.