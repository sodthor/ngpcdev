# Bounded PHI allocation into unused bank homes

`coalescePhiBankHomes()` first lends eligible fixed bank colors as before, then
colors unplaced immutable PHI participants into genuinely unused bank registers.
No existing home is evicted or recolored. Every member of a new color has the
same physical width (8, 16 or 32 bits) and passes edge-aware interference against
every other member. New groups are ranked by aggregate access count and require
the ordinary bank-chain threshold of three weighted accesses.

The new homes initialize both allocation and callee-save widths through
`assignBank()`. Dedicated PHI-cycle scratch is allocated before slots/parameter
offsets and activates existing edge-cache invalidation. Existing call-containing
function, ISR/raw/inline-assembly and experimental-allocator restrictions remain.
Unresolved, mutable, register-only and unsupported-width values are excluded.

Fallback: `-Dngpc.allocatePhiBanks=false` disables only new free-bank allocation;
`-Dngpc.coalescePhiBanks=false` disables the entire PHI bank pass. The occupied
bank sharing gate still applies. This is not general register recoloring.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac Ir2Tlcs900.java Ir2Tlcs900PhiBankTest.java AsmOptimizerGenericTest.java
java Ir2Tlcs900PhiBankTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

Focused tests pass 13,146 checks / 18,112 assembled executions:
4,096 previous fixed/alias home executions, 12,288 new one/two-bank cycle/call
executions over every bank and physical width, and 1,728 translated raw/optimized
switch/cycle/call/partial-width/argument executions with randomized caller state.
The translated fixture controls the free-bank pool by overriding the ordinary
chain pass; otherwise the existing primary rank allocator homes these small
fixture PHIs itself. Generated prologues/epilogues and argument offsets are real.
Negative shapes cover overlap, insufficient score, mutability, unsupported widths,
inline assembly and the fallback property. Compiler suite: 2,709 executions;
generic suite: 23,781 checks plus its constituent suites.

Evidence: `/tmp/phi-free-*.log`. Baseline source copies:
`/tmp/phi-free-baseline`. Retained preceding O3 ROM:
`/tmp/ngpc-pdroms3-o3-inline-n7_9bdn5/src/pdroms3`.
No game C or production flags changed. Hardware timing, SAMPLE_2/bomberman
runtime and clean LTO remain outside this increment.

Final project gates pass: PDROMS3 workspace and isolated sprite validation,
PDROMS4 startup/ISR, MODE7 specialization/group/interrupt checks, and MIX
preopt/optimized gameplay. Summary: `/tmp/phi-free-verified.log`.

The latest isolated O3 fixture is
`/tmp/ngpc-pdroms3-o3-inline-4v71h3ne/src/pdroms3`. Against the retained preceding
O3 ROM, all 36 identical interior states match all 1,280 sprite/color bytes.
Mean modeled renderer cycles remain 71,401.7; instructions 3,188.3; stack reads
1,210.6 bytes; stack writes 1,204.5 bytes; fetched bytes 8,647.0. All five measured
metrics are unchanged. The residual CC900 renderer gap remains 12.73%.
This increment expands tested allocation coverage, not measured renderer speed.