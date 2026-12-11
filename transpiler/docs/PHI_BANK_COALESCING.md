# PHI values sharing fixed bank homes

`FuncTranslator.coalescePhiBankHomes()` extends existing bank colors with
noninterfering, equal-width immutable PHI participants. It runs after ordinary
bank-chain coalescing and before stack slots are allocated. The edge-aware
interference graph is shared with PHI spill coalescing; simultaneous PHI
destinations, swap sources and live-through occupants cannot share a color.

The original occupant is never evicted or recolored. Banks already holding
multiple aliases, mutable allocas, primary BC/DE/index homes, interrupts, raw
assembly and experimental loop allocation retain the old path. Only call-heavy
functions participate. Equal width is mandatory for the emitter's bank-width
cache. Diagnostic fallback: `-Dngpc.coalescePhiBanks=false`.

Mixed register/stack parallel-copy cycles have a dedicated four-byte scratch
slot reserved before parameter offsets are emitted and pinned during frame
compaction. Edge-copy accumulator/address residency is invalidated in these
functions so a cached old SSA name cannot defeat physical-location sequencing.
This is a bounded extension, not a new unrestricted whole-function allocator.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac Ir2Tlcs900.java Ir2Tlcs900PhiBankTest.java AsmOptimizerGenericTest.java
java Ir2Tlcs900PhiBankTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

Focused validation passes 1,080 checks / 2,048 assembled executions across all
eight bank homes, mixed register/stack swaps, five repeated cycles and a call
that overwrites the accumulator. Registers/status, visible output and caller
stack match the uncoalesced fixture. Negative shapes include live occupants,
unequal widths, mutable occupants and existing multi-name colors.

Logs: `/tmp/phi-banks-*.log`. Game C, production flags and MODE7 specialization
fixtures are unchanged. Hardware timing and SAMPLE_2/bomberman runtime remain
outside this increment.

Final validation passes 2,709 fresh compiler executions, 2,048 focused assembled
PHI-bank executions, generic suite, PDROMS3 workspace/isolated O3, PDROMS4
startup/ISR, MODE7 specialization/group/interrupt and MIX preopt/optimized gameplay.
Summary: `/tmp/phi-banks-verified.log`; isolated O3:
`/tmp/ngpc-pdroms3-o3-inline-g2tt6y3q/src/pdroms3`.

PDROMS3 O3/inlining's 36 identical states retain all 1,280 output bytes:
mean modeled cycles 73,097.5 -> 72,024.3 (-1.47%); stack read bytes 1,393.3 ->
1,295.5 (-7.02%); stack write bytes 1,349.3 -> 1,293.8 (-4.11%). The renderer
frame is 56 bytes (previously 58). Instructions and fetch bytes rise 0.76% and
2.24%, respectively: the modeled gain comes from reduced RAM stack traffic,
not fewer instructions. Existing CC900 O3 averages 63,338.7 cycles, leaving
a 13.71% residual same-output gap. Physical BIU/prefetch timing is unverified.