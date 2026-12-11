# Stack-base derived-pointer forwarding

`AsmOptimizerPointerRegions.foldStackBaseDerivedReloads` extends the late
derived-temporary cleanup for generated assembly only. No C changes or
function-specific symbol matches are used.

The recognized definition is a private stack base load, flag-neutral INC by
1..8, and a private derived-pointer spill. Later immediate LD memory consumers
of derived reloads use the original base slot plus the constant displacement.
The spill is removed only when all remaining accesses are rewritten and the
existing successor proof establishes that the cell is killed before reuse.
Memory consumers stay in place; memory-access order is unchanged. Once the
derived spill is removed, an initial immediate LD consumer may also use the
base plus displacement, removing the original INC. This extra fold requires
disjoint load/store operand lanes and a complete pointer-lane kill afterward.
Live pointers and H/L alias loads retain the original INC.

Requirements include the bank-zero ABI marker, a recognized unescaped private
frame, disjoint four-byte slots, constant stack depth, and dead pointer lanes
after each rewritten access. Calls, alternate entries, unsupported operations,
partial derived-cell accesses and base-cell overwrites stop forwarding. Aliased
load/store operands are rejected. Experimental protected functions are skipped.

Validation completed: `AsmOptimizerStackDerivedPointerTest --assemble` passes
512 executions with complete machine-state and device-write comparisons. The
expanded generic suite passes, including pointer permutations, relative loads,
overlap, frame-escape, alternate-entry and comment regressions.
The isolated build at `/tmp/ngpc-pdroms3-sprites-yg_kxxy9` passes trajectory,
shooting, backward scrolling and sprite-emission tests (482 cycles/18 instructions
for SetSprite). The compiler rerun after bounding the successor proof passes
2987 assembled executions. MIX preopt/optimized tests pass at
`/tmp/ngpc-mix-validation-bh05uy0i`.

## Production-shape measurement

Applying only this pass to the existing production assembly and assembling in
`/tmp/stack-pointer-production` finds five definitions, two in enemiesMove.
The eight-enemy scenarios give these modeled cycle counts:

| Scenario | Before | After |
| --- | ---: | ---: |
| Straight, no firing | 21280 | 21040 |
| Curve, no firing | 28256 | 28016 |
| Curve, X overlaps but Y misses | 31488 | 31248 |
| Curve, eight enemies fire sixteen shots | 63192 | 62952 |
| First enemy dies, seven straight survivors | 24741 | 24531 |

The rewrite saves one executed instruction and 30 cycles per moving enemy in
these fixtures. It does not eliminate the duplicate curve-base calculation.
The compaction differential passes 352 cases with complete non-stack RAM and
caller-state checks; waiting-enemy compaction timing is unchanged, as expected.

Successor traversal now has a shared 2000-node budget and is performed only at
region boundaries rather than at every instruction suffix. Exhaustion rejects
the optimization rather than weakening the proof.

## Follow-up: initial memory consumer

The initial-consumer fold matches two places in production-shape enemiesMove.
An isolated assembly-only build at `/tmp/initial-pointer-production`, including
the earlier boolean and derived-pointer folds, measures:

| Eight-enemy scenario | Original | Earlier folds | With initial consumer fold |
| --- | ---: | ---: | ---: |
| Straight, no firing | 21280 | 20296 | 20208 |
| Curve, no firing | 28256 | 27272 | 27184 |
| Curve, X overlaps but Y misses | 31488 | 30168 | 30080 |
| Curve, all eight fire | 63192 | 62208 | 62120 |
| First enemy removed | 24741 | 23880 | 23803 |

This adds one saved instruction / 11 modeled cycles per moving enemy in these
fixtures. It does not solve duplicated curve-base computation.

The focused assembled test passes 512 executions, including full state and
device-write comparisons. New regressions cover initial pointer liveness,
initial alias loads, initial stores and increment comments. Generic tests and
352 compaction differential cases pass. PDROMS3 full isolated checks pass at
`/tmp/ngpc-pdroms3-sprites-zmdgyl1i`; MIX checks pass with summary at
`/tmp/initial-pointer-mix.log`. Compiler validation passes all
2987 assembled executions. The earlier six-ROM validation predates this
small follow-up; it has not been repeated for this change.

Production ROM/map and selected options were not replaced. Guarded curve-base
reuse and compaction address setup remain separate follow-up work.