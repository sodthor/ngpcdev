# Generic closed-expression integer narrowing (validated opt-in)

Enable with `-Dngpc.narrowIntegerExpressions=true` during translation; default
is off. `narrowClosedIntegerExpressions` runs after normalization and constant
rematerialization, before value classification, allocation and stack layout.

Unlike narrow CP selection, this rewrites a whole closed i32 expression group
to i16 atomically: i8 zero/sign extensions, add/sub, select arms, compatible
comparisons and truncation to i1/i8. Numeric intervals must fit signed i16;
all i32 operands must participate in the group, and constants must fit too.
Unsupported external consumers (stores, calls, GEP indexes, PHIs, wider uses)
reject the affected group through a fixed-point dependency/use closure.
Unsigned comparisons with potentially negative operands reject narrowing.
Raw assembly, interrupt and experimental-register-allocation functions retain
their original path. No function names, sprite constants or game symbols are
used in the optimization.

This changes arithmetic/temporary widths before register allocation, reducing
spills and save widths while preserving the interval-proven integer results.
It is independent of CP-only range selection; the A/B experiment below keeps
CP-only selection and old-index recurrence off, conjunction fusion on both sides.

## Validation

Focused tests: eight closure/shape checks plus the reused range-comparison
execution harness: 727 checks / 360 assembled executions using volatile byte
inputs, signed/unsigned bounds, both radii, live registers/memory and device
write traces. Unsupported consumer, unsigned negative and cycle/overflow
controls are covered by the shape/range suites. Generic suite passes.
Compiler correctness with expression narrowing and conjunctions enabled passes
2,835 assembled executions. The first focused attempt hit a Wine connection
reset; the retry passes and is the recorded evidence.

Logs: `/tmp/integer-narrow-{focused,generic,compiler}.log`.

## Same-input measured result

Exact artifacts: `/tmp/integer-narrow-load-ab-ab215tqp`. Identical LLVM inputs
and O3/SET_SPRITE_INLINE/inlining flags; direct assembly avoids Make regeneration.
All 36 renderer states and all 60 high-load stage-state comparisons match;
both startup/ISR checks pass. This is not a whole-frame/hardware benchmark.

| Mean renderer metric | Previous conjunction candidate | Narrowed expressions |
| --- | ---: | ---: |
| Modeled cycles | 56,168.9 | 55,211.8 (-1.70%) |
| Instructions | 2,578.4 | 2,562.9 (-0.60%) |
| Stack read bytes | 727.8 | 672.5 (-7.60%) |
| Stack write bytes | 643.1 | 628.1 (-2.33%) |
| Fetch bytes | 7,239.9 | 7,220.6 (-0.27%) |

Five enemies / twelve shots per bank:

| Stage | Before cycles | After cycles |
| --- | ---: | ---: |
| shootsMove | 120,949 | 118,972 (-1.63%) |
| enemiesMove | 14,895 | 14,515 (-2.55%) |
| showSprites | 101,566 | 100,236 (-1.31%) |

ROM size: 1,430,750 -> 1,430,729 bytes, 21 bytes saved. The correct preserved
CC900 O3/no-sprite-inlining renderer mean is 63,338.7, so the new candidate is
12.83% lower on that mean, with matching output. At the heavy five-enemy case,
CC900 rendering is still 98,889 and enemy movement 10,664: slowdown is not solved.

Production source, flags and ROM were not modified. Outstanding work remains
pointer recurrences/residency, true pre-spill packed-byte selection, full-frame
deadline profiling, and wider project/hardware runtime validation.