# Flag-dead mask selection

The late `selectFlagDeadMasks` selector replaces full-width ANDs with
smaller encodable operations while preserving every physical data byte:

```asm
and xwa, 0ffff1234h   ; -> and wa, 01234h
and wa, 0ff3fh       ; -> and a, 03fh
and xhl, 0ffffff3fh  ; -> and l, 03fh
and xwa, 0ffffh      ; -> extz xwa
and hl, 0ffh         ; -> extz hl
and xhl, 0ffff00ffh  ; -> extz hl (upper dword word unchanged)
```

The existing CFG flag-death proof is mandatory: narrower ANDs have different
status semantics, and EXTZ preserves flags instead of setting them. Live
status, missing flag kills, unknown effects/calls and unresolved branches
block selection. No caller or return-width assumptions are introduced.

Ordinary WA/BC/DE/HL/IX/IY/IZ and their X aliases are supported. Byte narrowing
is limited to A/C/E/L; index-byte, banked, Q and SP names are deliberately not
selected. Negative and out-of-width immediate literals are rejected. Symbol
operands are not rewritten. An all-ones no-op mask is left for other cleanup.
`AND Xrr,00ffh` is not replaced by one EXTZ: it clears 24 bits.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmOptimizer.java AsmPatterns.java AsmOptimizerMaskSelectionTest.java AsmOptimizerGenericTest.java
java AsmOptimizerMaskSelectionTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

Focused validation passes 12,797 checks / 12,032 assembled executions across
47 selection cases, with smaller encodings and no modeled cycle regressions.
All register banks, index registers, status, stack and live memory are compared
after a complete flag kill. Parser regressions also cover decimal, hexadecimal
suffix and C-style hexadecimal literals; assembled fixtures use ASL spelling.

Baselines are under `/tmp/ngpc-mask-selection-baseline/`, validation logs under
`/tmp/mask-selection-*.log`. Game C, compiler flags and MODE7 specialization
fixtures are unchanged. Hardware timing is unverified.

Final validation passes the generic suites, 2,709 assembled compiler
executions, PDROMS3 O1 and isolated O3 gameplay, PDROMS4 startup/ISR,
MODE7 specialization/group/interrupt checks and MIX preopt/optimized gameplay.
ROM sizes decrease by 8 bytes (PDROMS3), 18 bytes (PDROMS4) and 12 bytes
(MIX); MODE7 is byte-identical. Same-input printHC (576 executions) and
sprite rendering (36 states) remain correct with unchanged modeled cycles.
SAMPLE_2/bomberman runtime checks were not run. The workspace has no Git
repository metadata, so Git status/diff could not be obtained; assembly
changes were reviewed against the saved baseline instead.