# Branch-only comparison conjunctions (validated opt-in)

`FuncTranslator.emitComparisonConjunction` handles two adjacent integer ICMPs
followed by AND i1 or SELECT i1 first, i1 second, i1 false and a conditional
branch. Each predicate and the joined Boolean must have exactly one use.
The two comparisons retain their original widths, predicates and order.
The first failed comparison skips the second; there are no intervening loads,
stores or calls in the admitted four-instruction IR window. Successor PHI
copies are emitted once per edge, with residency caches invalidated at the
early-exit join. No general arithmetic narrowing or unsafe byte wrapping is
introduced. Unsupported shapes are unchanged.

Defaults off; enable with `-Dngpc.comparisonConjunctions=true` on translation.
This is separate from the opt-in old-index recurrence; the measurements below
keep recurrence off on both sides.

## High-load profiling first increment

Exact ROM/map evidence: `/tmp/conjunction-load-ab-1e29r6zn`. Identical LLVM input
files on both sides, O3/SET_SPRITE_INLINE/inlining, trusted BIOS wrappers.
Five-enemy/12-shots-per-bank profiles are in `profiles`; executed PCs are decoded
and ranked by exclusive cycles in `high-load-ranked.txt`.

Baseline hot shot-render instructions include 12 executions each of sprite and
palette base immediate loads (468 cycles per instruction site), Boolean stack
ANDs, pointer stores, coordinate packing ORs (396 cycles per site), and device
writes. Enemy movement shows repeated pointer spill/reloads and the collision
Boolean stack read. This confirms pointer residency and predicate narrowing
as remaining targets; ranking individual sites is not a full removable-cost
estimate and device writes must not be eliminated.

## Measured result

All 36 renderer states and all 60 high-load stage-state comparisons match.
Both startup/ISR checks pass. Mean renderer cycles: 57,808.9 -> 56,168.9
(-2.84%), instructions 2,675.4 -> 2,578.4 (-3.63%), fetch bytes
7,479.3 -> 7,239.9 (-3.20%). Stack traffic is unchanged.

Five enemies / 12 shots per bank:

| Stage | Disabled cycles | Enabled cycles |
| --- | ---: | ---: |
| shootsMove | 120,949 | 120,949 |
| enemiesMove | 14,895 | 14,895 |
| showSprites | 103,603 | 101,566 |

High-load rendering improves 1.97% but is still above the correct preserved
CC900 O3/no-sprite-inlining baseline's 98,889 cycles. The collision sequence in
enemiesMove is not adjacent in this form, so this increment leaves its 40% gap
unchanged. Do not claim the slowdown resolved.

## Validation

`Ir2Tlcs900ConjunctionTest` passes 870 checks / 768 assembled executions:
constant and volatile-input predicates, signed/unsigned bounds, true/false
branches, successor PHIs, full live state and logical device-write traces.
Live predicate uses reject fusion. Generic suite passes. Full compiler suite
with admission enabled passes 2,835 assembled executions.

Logs: `/tmp/conjunction-Ir2Tlcs900ConjunctionTest.log`,
`/tmp/conjunction-AsmOptimizerGenericTest.log`, and the first successful compiler
log `/tmp/conjunction-load-ab-z3crb9vn/compiler-enabled.log`.
The first ROM-build attempt failed because absolute Unix include names were
passed to Wine ASL; the successful run emits relative includes from the fixture
directory and directly assembles each candidate, never Make-regenerating it.

Production game source, flags and ROM are unchanged. Hardware timing and full
frame deadlines remain unmeasured. Next: range-safe collision lowering,
shot/sprite pointer recurrences, pre-spill byte packing and full-frame profiling.