# PHI spill sharing in switch-containing functions

The switch admission barrier in `PhiSpillCoalescer` is removed now that switch
dispatch chooses the successor before executing PHI edge assignments. The same
edge-aware interference proof covers every default and case successor. Inline
assembly, interrupts, raw functions, experimental loop allocation, mutable
allocas, unresolved edges and unprofitable sharing retain their restrictions.

`scanPhis()` also deduplicates identical predecessor/successor assignments.
LLVM repeats identical PHI incoming values for multiple switch edges from one
predecessor; these are one simultaneous assignment. Repeating a copy after a
coalesced swap could overwrite an already updated value, so the duplicate must
not be emitted twice. Distinct assignments and symbol case are preserved.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac Ir2Tlcs900.java PhiSpillCoalescer.java PhiSpillCoalescerTest.java Ir2Tlcs900SwitchEdgeTest.java AsmOptimizerGenericTest.java
java PhiSpillCoalescerTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

Focused coverage passes 662 checks / 1,280 assembled executions: 512 repeated
parallel-swap executions and 768 switch-dispatch executions over disjoint PHI
stages, case/default selectors and randomized initial registers/status. All
live registers, flags, output bytes and caller stack compare equal. Additional
shape checks prove default-edge live values prevent unsafe sharing and repeated
incoming values produce only one PHI assignment.

Logs: `/tmp/switch-spills-*.log`. Game C, production flags and MODE7 fixtures
are unchanged. Hardware timing and SAMPLE_2/bomberman runtime remain unverified.

Final verification passes generic suites, 2,709 compiler executions, the 1,280
focused PHI/switch executions, PDROMS3 workspace/isolated O3, PDROMS4 startup/ISR,
MODE7 specialization/group/interrupt and MIX preopt/optimized gameplay.
PDROMS3 O3's 36-state renderer remains at 73,097.5 modeled cycles with identical
output and dynamic traffic. No additional renderer speedup is claimed.
Summary: `/tmp/switch-spills-verified.log`; isolated O3 fixture:
`/tmp/ngpc-pdroms3-o3-inline-vb0099bp/src/pdroms3`.