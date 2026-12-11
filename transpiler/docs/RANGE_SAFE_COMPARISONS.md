# Range-safe word comparisons: validated opt-in

`-Dngpc.narrowRangeComparisons=true` admits CP WA,HL / CP WA,immediate for
proven i32 comparisons without changing the values' arithmetic or storage
widths. Default remains off. This is numeric interval analysis, not the
existing C-compatibility truncation set.

`comparisonInterval` handles signed-i32 immediates, i8/i16 zero/sign extension,
unions of select arms and add/sub intervals. Arithmetic intervals must fit
signed i32 without wrapping. Unknown definitions, ambiguous SSA names, cycles,
PHIs and unsupported operations remain unproven. Signed comparisons require
both intervals within -32768..32767; unsigned/equality comparisons require
nonnegative intervals within 0..65535. Negative lower bounds are not treated
as unsigned bytes. Full arithmetic and cached SSA widths remain unchanged.

## Validation

`Ir2Tlcs900RangeCompareTest`: 727 checks / 360 assembled differential executions.
Tests include volatile coordinate inputs, both collision radii, signed and
unsigned comparison predicates, true/false paths, device outputs and live
state. Unknowns, unsigned negative intervals, high-bit values, overflow and
cycles reject admission. Generic suite passes. Compiler correctness with both
range narrowing and comparison conjunctions enabled passes 2,835 executions.

Logs: `/tmp/range-compare-{focused,generic,compiler}.log`.

## Same-input high-load measurement

Artifacts: `/tmp/range-comparison-load-ab-xl9k8ovb`. Identical LLVM input files
and O3/SET_SPRITE_INLINE/inlining flags, trusted BIOS wrappers. Conjunction
fusion is enabled on both sides; only range comparison admission differs.
Both startup/ISR checks, all 36 renderer states and 60 load-stage states pass.

No measured performance gain: mean renderer stays 56,168.9 cycles. At five
enemies / twelve shots per bank, shootsMove remains 120,949, enemiesMove 14,895,
and showSprites 101,566 cycles. ROM size decreases eight bytes; assembly shows
word comparisons and narrower forwarding copies in collision and rendering
code, but producer arithmetic and most spills remain full-width.

This result is important: changing comparison width alone does not solve the
40% enemy movement gap or the remaining high-shot rendering deficit. Next
requires proven narrowing of the producer expression/allocation, or pointer
residency; do not claim a cycle speedup from the smaller operand width.

Production ROM, flags and game source are unchanged. Full-frame deadlines and
hardware timing remain unmeasured. The remaining approved plan includes
shot/sprite pointer recurrences, true pre-spill packing and full-frame profiling.