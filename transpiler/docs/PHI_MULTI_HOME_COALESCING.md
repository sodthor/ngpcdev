# PHI sharing of existing multi-name bank homes

`coalescePhiBankHomes()` now admits an existing bank color with multiple SSA
aliases only after collecting every original member into the edge-aware
interference proof. A new immutable PHI participant must not interfere with
any member, not merely the bank's first occupant. Original homes/aliases are
retained. Undefined, mutable and mixed-width members reserve the whole color.

This extends the bounded fixed-color allocator; it does not evict/recolor
values or assume textual live intervals. Existing ISR/raw/inline-assembly and
experimental allocator restrictions, equal physical width, isolated cycle
scratch and edge cache invalidation remain unchanged.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac Ir2Tlcs900.java Ir2Tlcs900PhiBankTest.java AsmOptimizerGenericTest.java
java Ir2Tlcs900PhiBankTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

Focused coverage passes 2,136 checks / 4,096 assembled executions across all
eight banks, single/multiple occupant shapes, mixed register/stack swap cycles,
call-live state and randomized registers/status. Negative shapes include an
alias live through the loop while the original occupant is dead, unresolved
aliases, mutable/mixed-width colors and overlapping PHIs.

PDROMS3 O3/inlining's 36 interior same-output states pass all 1,280 sprite/color
bytes: mean modeled cycles 72,024.3 -> 71,401.7 (-0.86%), stack read bytes
1,295.5 -> 1,210.6 (-6.55%), stack write bytes 1,293.8 -> 1,204.5 (-6.90%).
Instructions and fetched bytes are unchanged. This is reduced modeled RAM
traffic, not a hardware-timing or full-game FPS guarantee.

Logs: `/tmp/phi-multi-*.log`; isolated O3 fixture:
`/tmp/ngpc-pdroms3-o3-inline-n7_9bdn5/src/pdroms3`.
Game C, production flags and MODE7 fixtures are unchanged. Clean cross-module
inlining remains separate work; SAMPLE_2/bomberman runtime is not included here.

Final verification passes 4,096 focused assembled executions, 2,709 compiler
executions, generic suite, PDROMS3 workspace/isolated O3, PDROMS4 startup/ISR,
MODE7 specialization/group/interrupt and MIX preopt/optimized gameplay.
Summary: `/tmp/phi-multi-verified.log`. The existing CC900 O3 reference remains
63,338.7 mean modeled cycles, leaving a 12.73% same-output renderer gap.