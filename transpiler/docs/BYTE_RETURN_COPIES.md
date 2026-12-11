# Direct byte return copies

`foldByteReturnCopies` runs after late frame/register cleanup. It changes
`LD temp,source; LD destination,temp` to `LD destination,source` only when
the changed temporary byte is dead locally or at every direct caller.
It then removes a preceding byte `XOR R,R` only when both its result byte
and arithmetic flags are proven dead. No implicit byte-return/scratch ABI
is assumed. Address-taking, missing callers, recursive proofs, live scratch
lanes, flag reads and opaque effects block the relevant deletion.

PDROMS3 `_printHC` now ends with `LD L,B` instead of:

```asm
xor w,w
ld a,b
ld l,a
```

The returned L byte and all other live lanes remain unchanged. The W/A
scratch changes and XOR status are justified by the complete direct caller
set. The two removed instructions are not justified merely by the C return
type. The direct copy stays before BC is restored by the epilogue.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmOptimizer.java AsmPatterns.java AsmOptimizerByteReturnTest.java
java AsmOptimizerByteReturnTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

The focused test passes 1,570 checks including 1,536 assembled executions
over three register-role permutations and random initial flags/all register
banks. Full caller-live registers/status and memory compare equal, with
smaller encodings and fewer modeled cycles. Negative tests cover live
intermediate/zero lanes, live status, unknown calls, alternate copy entry,
address-taking and missing caller proofs.

Baselines: `/tmp/ngpc-byte-return-baseline/`; logs:
`/tmp/byte-return-*.log`. Game C and compiler flags are unchanged. Hardware
timing is unverified.

Final validation passes: generic suites, 2,709 assembled compiler executions,
PDROMS3 workspace and isolated O3 gameplay, PDROMS4 startup/ISR, MODE7
specialization/group/interrupt and MIX preopt/optimized gameplay.
The real-ROM printHC comparison passes 576 executions with identical returned
sprite counts/saved lanes/live RAM. Mean modeled cycles: 10,393.7 -> 10,365.7
(28 cycles saved per call). PDROMS3 ROM shrinks 6 bytes, PDROMS4 14 bytes,
MIX 28 bytes; MODE7 remains byte-identical. Same-state sprite renderer stays
at 93,390.9 modeled cycles. SAMPLE_2/bomberman runtime checks were not run.