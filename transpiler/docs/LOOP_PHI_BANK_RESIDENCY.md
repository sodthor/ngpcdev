# Bounded wide PHI residency in narrow bank colors

`allocateLoopPhiBanks()` runs after ordinary/PHI bank allocation, before stack
slots, compaction and parameter offsets. It admits only i32 PHI results with at
least six weighted accesses in a single-block self-successor loop without calls,
inline assembly or memory pseudo-operations. Existing function-wide ISR/raw/
experimental/inline-assembly and call-containing-function restrictions remain.

A hot spilled PHI can reuse an occupied narrow bank only if its complete fixed
alias group consists of defined immutable 8/16-bit values and every member is
edge-noninterfering. No eviction, lane packing or game-specific rewrite occurs.
Each admitted PHI remains distinct from an overlapping incremented SSA value;
its original value therefore survives post-increment comparisons unchanged.

The previous mixed-width cache obstacle is handled explicitly:

* `loopBankValueBits` snapshots per-name reload widths for every original member
  and every admitted PHI. Textual narrow stores cannot narrow another edge's i32
  reload. WA loads, branch/select condition loads and direct-binop RHS eligibility
  use `bankValueBits()`. XHL loads already use the declared operand width.
* `bankSaveBits` widens to 32 before prologue/argument offset construction. The
  upper caller lanes are restored even if the old color only needed a word save.
* Dedicated PHI-cycle scratch is reserved and existing edge cache invalidation
  applies. New same-color PHIs still require pairwise interference exclusion.

Fallback: `-Dngpc.loopPhiBanks=false`. Existing occupied-bank sharing gate still
applies. This is deliberately not unrestricted mixed-width register allocation.

## Focused verification

From `/home/i51314/ngpc/src/transpiler`:

```sh
javac Ir2Tlcs900.java Ir2Tlcs900PhiBankTest.java Ir2Tlcs900LoopPhiBankTest.java AsmOptimizerGenericTest.java
java Ir2Tlcs900LoopPhiBankTest --assemble
java Ir2Tlcs900PhiBankTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

Loop test passes 2,288 checks / 3,072 assembled baseline/raw/optimized executions
over every bank, original byte/word widths, nonzero i32 upper halves, old-value
post-increment comparison, late narrow stores, randomized full caller registers,
SR/stack and real argument offsets. Its translator fixture controls primary
allocation to expose exactly the narrow alias group being tested. Negative cases
include live aliases, simultaneous PHIs, mutable/unresolved members, low score,
loop calls, inline assembly and fallback. Previous PHI tests pass 18,112 assembled
executions; generic suite includes the new shape tests.

## Initial O3 measurement

Against retained `/tmp/ngpc-pdroms3-o3-inline-4v71h3ne/src/pdroms3`, the initial
candidate `/tmp/ngpc-pdroms3-o3-inline-vhnafem8/src/pdroms3` matches all 1,280
sprite/color bytes across the same 36 interior states:

| Mean metric | Baseline | Candidate |
|---|---:|---:|
| Modeled cycles | 71,401.7 | 70,252.0 |
| Stack read bytes | 1,210.6 | 947.6 |
| Stack write bytes | 1,204.5 | 1,118.2 |
| Instructions | 3,188.3 | 3,188.3 |
| Fetch bytes | 8,647.0 | 8,647.0 |

The clear loop's `%632` now has a bank home rather than a stack slot; frame size
remains 56 bytes. Extra callee save traffic accounts for the two-byte difference
from the raw profiled spill-byte opportunity. Modeled cycles decrease 1.61%, stack
reads 21.73%, writes 7.17%; the CC900 modeled gap is 10.91%. Hardware timing and
full-game FPS are not established.

Evidence: `/tmp/phi-loop-width-*.log`; pre-change source copies:
`/tmp/phi-loop-width-baseline`. No game C or production optimization flags changed.
SAMPLE_2/bomberman runtime and clean LTO remain separate work.

## Final validation

The final-source isolated O3 fixture is
`/tmp/ngpc-pdroms3-o3-inline-guaxgba2/src/pdroms3`; its comparison confirms all
five metrics above. Summary: `/tmp/phi-loop-width-verified.log`.
Final compiler sources pass 2,709 assembled executions (also recorded in
`/tmp/phi-loop-width-final-compiler.log`), 21,184 combined focused assembled
executions, generic suites, PDROMS3 workspace/isolated sprite validation, PDROMS4
startup/ISR, MIX preopt/optimized gameplay, and MODE7 specialization/group/
interrupt checks. Project build coordinators and final O3 builds ran serially.