# High-byte / full-word OR folding

`AsmPatterns.foldHighByteWordOr` is dispatched after high-byte lane selection
and in register/save cleanup. For any ordinary WA/BC/DE/HL pair:

```asm
ld high, (xsp+BYTE)
ld low, 0
or pair, (xsp+WORD)
```

becomes:

```asm
ld pair, (xsp+WORD)
or high, (xsp+BYTE)
```

The low byte comes from WORD; the high byte is WORD.high OR BYTE. No high bits
of the word source are lost. Wider register lanes stay unchanged. The word and
byte reads retain their widths but swap order; only direct stack sources are
admitted, never MMIO or register-dependent addresses. There are no intervening
writes. Even overlapping readonly sources are safe. Bank-zero compiler ABI and
dead outgoing flags are required because byte and word OR set different flags.
Calls, unknown instructions and flag consumers prevent the flag-deadness proof.
Removed instruction comments survive. Unsupported shapes remain unchanged.

Regression commands in `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmPatterns.java AsmOptimizer.java AsmOptimizerHighByteWordOrTest.java
java AsmOptimizerHighByteWordOrTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

Tests cover all four register pairs, all 65,536 word values with representative
high-byte inputs, source restrictions, live flags, labels, overlapping sources,
comments, idempotence and pipeline dispatch. Assembled full-live-state comparisons
include nonzero word high bytes, tile values 256/511/65535 and random initial
register banks/flags.

The workspace assembly already contained this two-instruction form before this
change; the new pass makes the transformation reproducible from generated
pre-optimizer code. No additional improvement over that existing ROM is claimed.
SetSprite's expected result is 18 instructions / 482 modeled cycles, versus
19 / 496 for the earlier three-instruction form.

Baseline: `/tmp/ngpc-high-or-baseline/`; logs: `/tmp/high-or-*.log`.

The new regression passes 262,327 checks including 144 assembled executions.
The generic suite and all 2,709 compiler assembled executions pass.
Rebuilt PDROMS3 at workspace O1 and isolated
O3/no-inline passes all six startup/ISR/gameplay/sprite suites, including
3,519 border states, 960 trajectory checks and 1,024 exact sprite API calls.
SetSprite is 18 instructions / 482 modeled cycles. The existing two-instruction
baseline and rebuilt ROM have identical output and 97,352.9 mean renderer cycles
on the 36-state comparison, as expected. MIX and MODE7 workspace ROMs remain
byte-identical; MODE7 motion/group/specialization/interrupt checks pass.
No game source or compiler flags were changed.

PDROMS4 startup and 1,024 sprite calls pass at 18 instructions / 482 cycles.
MIX preopt/optimized gameplay differential validation passes. Logs include
`/tmp/high-or-tests.log`, `/tmp/high-or-generic.log`, `/tmp/high-or-bench.log`,
`/tmp/high-or-pdroms3.log`, `/tmp/high-or-o3.log`, `/tmp/high-or-pdroms4.log`,
`/tmp/high-or-mode7-bounds.log`, `/tmp/high-or-mix-validation.log` and
`/tmp/high-or-compiler.log`.