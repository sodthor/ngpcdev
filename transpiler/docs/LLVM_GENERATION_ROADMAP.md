# Call-heavy LLVM generation: implementation and experiments

## Implemented

* Occupied bank sharing: the existing CFG interference/coloring now seeds
  eligible bank colors with their original SSA occupants. Noninterfering,
  equal-width SSA values can reuse these colors in call-containing functions.
  Original primary ranks and fixed homes are unchanged; PHIs/allocas remain
  reserved. Interrupts retain the old allocation path. The diagnostic fallback
  is `-Dngpc.shareOccupiedBanks=false`.
* Local comparison scheduling: single-use icmp may move across pure scalar
  instructions to its branch/select, exposing existing direct flag consumers.
  Calls, loads, stores, PHIs and control effects are barriers.
* Narrow unsigned/equality byte comparisons use CP A/L rather than CP WA/HL.
  Signed byte comparisons retain sign extension and signed word semantics.
* Exact SSA-use matching: `%x` is not a use in `%xyz`. This fixes a register-only
  residency failure exposed by linked LLVM O3 IR.
* `sim.tests.Pdroms3CodegenBench` accepts both linker map formats and compares
  36 identical interior states / all 1,280 sprite/color bytes. It reports dynamic
  instructions, fetched bytes and stack read/write bytes, not only cycles.

## Measurements

On the separately compiled, isolated O3/inlining ROM:

| Mean metric | Previous backend | New backend |
| --- | ---: | ---: |
| Modeled cycles | 84,434.8 | 77,665.2 |
| Instructions | 3,286.3 | 3,226.3 |
| Stack read bytes | 1,608.3 | 1,438.3 |
| Stack write bytes | 1,585.5 | 1,402.1 |
| Instruction fetch bytes | 10,392.0 | 9,548.7 |

All outputs match: 8.02% fewer modeled cycles, 10.57% fewer stack read bytes,
11.57% fewer stack write bytes. Existing CC900 O3 averages 63,338.7 modeled
cycles: the new backend's residual renderer gap is 22.62% versus 33.31% before.
This is not full-game FPS/hardware timing and excludes clipping-border states.

## Deliberately not enabled wholesale

The existing PHI emitter already sequences parallel copies and breaks cycles.
The previous blanket PHI slot pinning cannot simply be removed: stack lifetime
analysis and emitter caches still need edge-aware interference and alias
invalidation first. This session does not claim full PHI spill coalescing.

Pointer induction/address sinking already exists in the loop allocator. No
unproven general pointer-recurrence rewrite was added; it needs alias, wrap,
range and volatile-access proofs. Rematerializing a load is never acceptable
without proving its memory invariance.

Cross-module inlining is being evaluated in an isolated linked LLVM IR fixture
using llvm-link-22 and opt-22, not enabled in project makefiles. Default Clang
O3 can substantially enlarge call-heavy IR. Do not promote linked output to
production based on code size or the renderer benchmark alone.

The linked experiment is blocked: after fixing exact SSA-name use matching,
the generated assembly reports duplicate symbols and branch-distance errors
(1,478 assembler errors). It is not a valid ROM and has no performance result.
The separately compiled O3 fixture remains the measured, validated candidate.

## Validation/artifacts

From `/home/i51314/ngpc/src/transpiler`:

```sh
javac Ir2Tlcs900.java Ir2Tlcs900OccupiedBankTest.java Ir2Tlcs900ComparisonSchedulingTest.java AsmOptimizerGenericTest.java
java Ir2Tlcs900OccupiedBankTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
javac sim/tests/Pdroms3CodegenBench.java
java sim.tests.Pdroms3CodegenBench /home/i51314/ngpc/src/pdroms3/PDROMS3_CC900.ngp /home/i51314/ngpc/src/pdroms3/PDROMS3_CC900.map /tmp/ngpc-pdroms3-o3-inline-ux7gfxmp/src/pdroms3/PDROMS3.ngp /tmp/ngpc-pdroms3-o3-inline-ux7gfxmp/src/pdroms3/PDROMS3.map
```

Focused sharing passes 2,048 assembled executions over all eight bank homes;
the generic suite includes 7 occupied-bank and 17 scheduling/prefix checks.
Logs: `/tmp/llvm-generation-*.log`; final isolated O3 fixture recorded in
`/tmp/llvm-generation-final-o3-path`. The earlier mixed-width experiment had
better modeled cycles but was rejected: equal-width sharing is required for
the emitter's physical-width cache. No game C, flags or MODE7 fixture edits.

Further work: general edge-aware allocation/PHI slots, cheap-constant/address
rematerialization, full call-site liveness saves, pointer induction and tested
LTO integration. These are not all completed by the bounded implementation.

Continuation: bounded pure-constant/global-byte-address rematerialization is
now implemented and validated; see `CONSTANT_REMATERIALIZATION.md`. It adds
no measured PDROMS3 O3 renderer gain. General edge-aware PHI spill coalescing
remains the next major item, not silently enabled by removing PHI pinning.

Next continuation completed bounded edge-aware PHI spill coalescing; see
`PHI_SPILL_COALESCING.md`. The call-heavy O3 renderer frame is now 58 bytes and
mean cycles 73,097.5 (5.88% better than 77,665.2; 15.41% above CC900 reference).
General register/PHI coalescing, switch-edge lowering and LTO integration remain
separate follow-up work; this extension only shares immutable PHI spill bins.

Switch dispatch now chooses its successor before PHI writes, and CFG liveness
enumerates every case successor; see `SWITCH_PHI_EDGES.md`. Full switch-function
PHI-bin admission remains conservatively disabled. No further PDROMS3 renderer
gain was measured in this continuation (73,097.5 cycles unchanged).

Switch-containing functions are now admitted to the bounded PHI spill-sharing
proof, with duplicate incoming edge assignments emitted once; see
`SWITCH_PHI_SPILLS.md`. This is validated but leaves the measured PDROMS3 renderer
unchanged. Broader register/PHI coalescing and clean LTO integration remain open.

Bounded PHI bank-home sharing is now validated; see `PHI_BANK_COALESCING.md`.
It lends fixed equal-width single-name bank colors to noninterfering immutable
PHI participants. PDROMS3 O3 mean cycles are now 72,024.3 (-1.47% this increment,
13.71% above CC900). General multi-color allocation and clean LTO remain open.

Existing multi-name bank colors are now included in the PHI interference proof;
see `PHI_MULTI_HOME_COALESCING.md`. Mean PDROMS3 O3 renderer cycles are 71,401.7
(-0.86% this continuation, 12.73% above CC900), with unchanged instruction/fetch
counts versus the preceding bank-sharing increment. Clean LTO remains open.

Bounded allocation of remaining PHI participants into unused bank colors is now
implemented; see `PHI_FREE_BANK_ALLOCATION.md`. Equal-width, edge-noninterfering
groups use the ordinary bank-chain score threshold and preserve existing homes.
Validation passes 18,112 focused assembled executions, 2,709 compiler executions,
generic suites and serial project gates including MODE7 interrupts. The PDROMS3
O3 renderer remains 71,401.7 cycles with unchanged stack/instruction/fetch traffic;
there is no measured renderer gain in this continuation. General recoloring and
clean LTO remain open.

The profiled clear-loop spill is now removed by bounded wide PHI residency in
proven noninterfering narrow bank colors; see `LOOP_PHI_BANK_RESIDENCY.md`.
Per-name reload widths and full-width callee saves resolve the earlier mixed-width
cache obstacle without removing general width restrictions. PDROMS3 O3 mean
renderer cycles are 70,252.0 (-1.61%, 10.91% above CC900), stack reads 947.6 bytes,
writes 1,118.2 bytes; instructions/fetch counts are unchanged. Final validation
passes 21,184 focused assembled executions, 2,709 compiler executions and serial
project gates including MODE7 interrupts. General recoloring and clean LTO remain
open; hardware timing and SAMPLE_2/bomberman runtime remain unvalidated.

Remaining renderer stack traffic is now profiled at instruction/cell granularity;
see `PDROMS3_SPILL_PROFILE.md`. The final clear loop's i32 PHI `%632` alone
accounts for 265.0 read + 88.3 write bytes per mean invocation. Its only existing
32-bit bank color conflicts with `%634`; seven nonconflicting bank colors are
narrow and cannot be reused under current cache-width invariants. Prefer a
bounded generic loop-residency/width-safe allocation proof over blind recoloring.

Final verification passes: fresh 2,709 assembled compiler executions after the
SSA-prefix fix, generic suite, 2,048 focused assembled bank executions,
PDROMS3 workspace gameplay and isolated O3, PDROMS4 startup/ISR, MODE7
specialization/group/interrupt and MIX preopt/optimized gameplay. Results are
recorded in `/tmp/llvm-generation-verified.log`. SAMPLE_2/bomberman runtime
and physical hardware timing were not validated in this increment.