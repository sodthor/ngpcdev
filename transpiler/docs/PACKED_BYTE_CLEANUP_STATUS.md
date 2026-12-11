# Packed-byte cleanup continuation

The packed-byte stack-OR selector now participates in register/save cleanup's
fixed point and uses the existing function-local successor flag-deadness proof.
This exposes shapes produced late by high-byte lane selection and permits a
label after the packed expression when flags are killed before observation.
Labels inside the expression still prevent matching. Private spill stores are
retained; only EXTZ and redundant OR are removed by this selector.

Diagnostic property `-Dngpc.packedByteCleanup=false` retains the prior local
flag proof and excludes this selector from the cleanup fixed point, while
retaining the original standalone dispatch.

Focused validation passes 30,720 byte-lane and 524,288 packed-byte assembled
executions (555,794 checks total). Generic tests pass, including positive
post-expression label/full-flag-kill and negative live-flags-across-label cases.
Evidence: `/tmp/packed-cleanup-ab-dsz5b3ou/focused.log` and `generic.log`.

Full compiler validation is now confirmed: 2,835 assembled executions pass.
The initial ROM comparison in `/tmp/packed-cleanup-ab-dsz5b3ou` is NOT a valid
enabled/disabled experiment: Make regenerated both candidates with the default
enabled property, making their final assembly identical. Its passing output
equivalence and startup checks do not establish the incremental optimization's
performance. The optimization logs themselves show six extra lines removed.

The script `/tmp/validate-packed-cleanup.py` was corrected to assemble preserved
preoptimizer candidates directly through Wine/build.bat with warning-driven
jump shortening, bypassing Make regeneration. The corrected run is
`/tmp/packed-cleanup-ab-mf5pns52`. Its directly inspected bench log passes all
36 identical states and reports unchanged 57,808.9 cycles, 2,675.4 instructions,
727.8 stack read bytes, 643.1 stack write bytes and 7,479.3 fetch bytes. Both
startup checks pass. There is no measured interior-renderer speedup.

## Discarded CC900 inlining experiment

The temporary workspace CC900 makefile recorded `-O3 -DSET_SPRITE_INLINE`.
That experimental ROM/map were measured against the previously validated LLVM candidate
from `/tmp/pointer-lifetime-ab-3h7dxpb4/enabled/src/pdroms3`.

| Mean diagnostic metric | Updated CC900 | LLVM candidate |
| --- | ---: | ---: |
| Modeled cycles | 56,504.7 | 57,808.9 |
| Instructions | 2,503.3 | 2,675.4 |
| Stack read bytes | 1,016.8 | 727.8 |
| Stack write bytes | 477.5 | 643.1 |
| Fetch bytes | 7,026.8 | 7,479.3 |

**All 36 states differ. These are not same-output performance results.** The
first state lacks high bytes in priority/control and packed Y coordinates:
0x8801 is 00 vs 18, 0x8803 is 00 vs 58, similarly for subsequent player sprites.
Generated workspace `main.asm` contains `sll 0x8,C` followed by byte OR and
zero-extension before a word coordinate store, consistent with loss of Y's
high byte. The priority differences also require diagnosis; hardware behavior
and the distinction between compiler emission and simulator decoding have not
been established. No CC900 ROM, user game source or makefile was modified.

Evidence: `/tmp/updated-cc900-inline-bench.log` (equivalence failure) and
`/tmp/updated-cc900-inline-diagnostic.log` (all-state diagnostic measurement).
The temporary reflection-based diagnostic deliberately does not weaken the
production benchmark's mandatory output equivalence assertion.

## Return to CC900 O3 without SetSprite inlining

The user discarded that experiment; the workspace makefile now records only
`FLAGS = -O3`. No further work on CC900 inlining is planned.

The current non-inline CC900 ROM (1,494,873 bytes) still fails all 36 output
states, with the same missing high-byte pattern. Its generated `library.asm`
contains byte `sll 0x8,A` before both packed-word expressions. Its diagnostic
mean is 65,243.8 cycles; this is NOT a validated same-output comparison.
Evidence: `/tmp/cc900-no-inline-diagnostic.log` and
`/tmp/packed-cleanup-cc900-workspace.log`.

Use the preserved, output-equivalent non-inline CC900 O3 baseline at
`/tmp/pdroms3-current-inline-1evcsx95/src/pdroms3/PDROMS3_CC900.{ngp,map}`
for optimization comparisons pending correction of the current baseline.
It measures 63,338.7 cycles against 57,808.9 for the validated LLVM candidate,
with all 36 states matching. Evidence: `/tmp/packed-cleanup-cc900-preserved.log`.
Neither the current CC900 ROM nor user source was replaced by the preserved
baseline. CC900 compiler/linker are not on the WSL PATH.