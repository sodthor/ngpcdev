# Index-register byte lanes

The generic register model recognizes IXL/IXH, IYL/IYH and IZL/IZH as
8-bit lanes 0/1 of the corresponding shared index register. They overlap with
IX/IY/IZ and XIX/XIY/XIZ, but sibling bytes do not overlap. A low-byte write
cannot prove the high byte dead. Context-size and byte/word classification
helpers agree with this model.

`foldIndexByteExtraction`, in the generic cleanup fixed point, selects:

```asm
ld wa, ix
srl 8, wa
; consume A; W must be dead, and outgoing flags must be dead
```

as `ld a, ixh`. Likewise `ld wa, ix; and wa, 255` becomes `ld a, ixl`
under the same dead-W/dead-flags conditions. All three index registers and
all four ordinary word temporaries are supported. Live upper dword lanes
and the index register are unchanged. No memory reads are removed/reordered.
Labels between the two matched instructions, live flags, opaque control flow
and live normalization bytes block the transformation.

The assembler accepts byte transfers between index lanes and ordinary byte
registers, but rejects index-byte-to-index-byte and direct index-byte memory
loads/stores. Memory-routing passes explicitly retain the ordinary-register
bridge. A bare `ld wa, ix` is *not* narrowed to `ld a, ixl`: assembly probes
show the latter is larger. Allocation is not expanded to independent byte
homes in this increment; that needs separate ABI and profitability work.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmPatterns.java AsmOptimizer.java AsmOptimizerIndexByteTest.java
java AsmOptimizerIndexByteTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

The new test passes 595 checks, including 288 assembled executions with random
initial GP banks, index registers and flags; full register/status/live-memory
states agree. Each transformed fixture has no larger encoding and no worse
modeled cycles: high-byte extraction saves 2 bytes / 14 modeled cycles;
low-byte extraction saves 3 bytes / 21 modeled cycles. These are fixture
savings, not a claim of a measured gameplay speedup or hardware timing.

Same-flags workspace baselines: `/tmp/ngpc-index-byte-baseline/`.
Validation logs: `/tmp/index-byte-*.log`.

Pass ordering matters: dead-mask elimination precedes byte extraction. When
the only reason for the mask is clearing a dead high byte, removing the mask
and keeping the compact word load is better than using an extended byte LD.
An initial earlier placement regressed the 36-state PDROMS3 renderer by 0.04%;
that placement was rejected, not accepted as an optimization.
The final placement matches the baseline's 97,352.9 mean modeled renderer
cycles on all 36 identical states and produces identical PDROMS3 assembly.
The generic suite and all 2,709 assembled compiler executions pass.

Final validation also passes PDROMS3 workspace O1 and isolated O3/no-inline
startup/ISR, enemy palette, 3,519 border cases, shooting, 960 trajectory checks
and 1,024 sprite calls. PDROMS4 startup/ISR and 1,024 sprite calls pass.
SetSprite remains 18 instructions / 482 modeled cycles. MIX preopt/optimized
gameplay differential passes; MIX and MODE7 workspace ROMs remain byte-identical
to their saved baselines. MODE7 motion, 224-camera group differential,
specialization and interrupt checks pass. No C source or optimization flags
were changed, and no gameplay speedup from this increment is claimed.