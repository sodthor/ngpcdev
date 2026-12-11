# Edge-aware PHI spill coalescing

`PhiSpillCoalescer` runs after ordinary stack compaction. Instead of unpinning
all PHIs and applying textual intervals, it builds an edge-aware interference
graph for the remaining immutable PHI-participant spill slots. Noninterfering
equal-width participants share a bin; ordinary compacted slots, mutable allocas
and escaped addresses remain separate. Original register allocation is unchanged.

PHI inputs are uses on their selected predecessor edge, not in the successor
block. Loop liveness is solved to a fixed point. Simultaneously emitted PHI
destinations interfere even when dead; simultaneous sources also interfere.
Live-through values prevent unsafe source/destination coalescing. Existing
parallel-copy lowering resolves swaps/cycles, using a dedicated four-byte
scratch slot reserved before incoming arguments are emitted. It never shares
the GEP/store emitter's scratch bin. Accumulator/address residency is invalidated
at coalesced edge copies so a cached old SSA name cannot bypass its slot read.

Admission is bounded to call-containing, non-interrupt, non-raw functions
outside the experimental loop allocator. Inline assembly, switch terminators,
unknown successors and nonprofitable layouts retain the old path. Switch
lowering still emits predecessor-wide copies, so edge-sharing is not safe there.
Diagnostic fallback: `-Dngpc.coalescePhiSpills=false`.

## PDROMS3 O3/inlining measurement

36 identical interior states, all 1,280 sprite/color bytes compared:

| Mean metric | Before | After |
| --- | ---: | ---: |
| Modeled renderer cycles | 77,665.2 | 73,097.5 |
| Instructions | 3,226.3 | 3,164.1 |
| Stack read bytes | 1,438.3 | 1,393.3 |
| Stack write bytes | 1,402.1 | 1,349.3 |
| Instruction fetch bytes | 9,548.7 | 8,457.8 |

The renderer frame falls from 250 to 58 bytes. Modeled cycles decrease 5.88%,
with shorter frame offsets and fewer edge copies. CC900 O3's existing reference
averages 63,338.7 cycles; the residual same-output gap is about 15.41%.
This is not a full-game FPS/hardware timing claim. Game source and production
flags are unchanged; no MODE7 specialization fixture was edited.

## Validation

From `/home/i51314/ngpc/src/transpiler`:

```sh
javac Ir2Tlcs900.java PhiSpillCoalescer.java PhiSpillCoalescerTest.java AsmOptimizerGenericTest.java
java PhiSpillCoalescerTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

Focused validation passes 272 checks / 512 assembled executions including
repeated swap cycles, two disjoint loop stages, all registers/flags/output and
caller stack bytes. Negative shapes include live-through values, mutable slots,
unequal widths, unknown edges, diagnostic fallback and experimental allocation.
Project makefiles depend on the new helper source so edits refresh the backend.

Logs: `/tmp/phi-spill-*.log`; measured isolated O3 fixture:
`/tmp/ngpc-pdroms3-o3-inline-acdzaack/src/pdroms3`.
Broader runtime validation is coordinated serially; SAMPLE_2/bomberman hardware
or gameplay timing is outside this increment.

Final verification passes 2,709 fresh assembled compiler executions, 512 focused
PHI executions, generic suite, PDROMS3 workspace/isolated O3, PDROMS4 startup/ISR,
MODE7 specialization/group/interrupt and MIX preopt/optimized gameplay.
Summary: `/tmp/phi-spill-verified.log`.