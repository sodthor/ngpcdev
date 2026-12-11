# Internal dead register saves

`AsmPatterns.eliminateDeadInternalSaves` runs in generic register/save cleanup.
It removes a matching PUSH/POP pair around a bounded register-only window when
the next instruction independently overwrites every restored byte. This covers
constant scaling that borrows XHL but immediately replaces it with a GEP base:

```asm
push xhl
sla 1, xwa
ld xhl, xwa
sla 2, xwa
add xwa, xhl
pop xhl
lda xhl, _base
```

The arithmetic is retained; only PUSH/POP are removed. Register roles, scale,
base and function names are not fixed. Flags are unchanged, including when
live. No generic assumption that XHL is always scratch is made: the emitter's
conservative saves remain important for nested GEPs with a live base.

The initial rule requires bank-zero generated-code metadata, an ordinary
word/dword register and no more than 16 non-comment instructions/32 lines
between save and restore. Memory operations, SP/status effects, extra saves,
calls, labels, branches and unknown instructions reject the match. The next
instruction must be an independent register-only LD/LDA covering all saved
lanes. A partial word overwrite of a saved dword is insufficient. Comments
on removed instructions survive.

Stack correctness: removing the pair leaves SP unchanged after the window.
No enclosed instruction sees the temporary SP or saved slot. The eliminated
write is below the original SP, outside live locals/caller memory. Differential
tests compare all GP banks, index registers, SP, SR and live memory, not the
discarded below-SP scratch slot. This does not promise identical dead stack
bytes or compatibility with arbitrary inline assembly that observes them.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmPatterns.java AsmOptimizer.java AsmOptimizerInternalSaveTest.java
java AsmOptimizerInternalSaveTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

Baselines: `/tmp/ngpc-internal-save-baseline/`; logs:
`/tmp/internal-save-*.log`. No game C source or optimization flags changed.

The new test passes 230 checks, including 72 differential executions comparing
full live state and additional timing runs. Ordinary dword PUSH/POP elimination
saves 2 bytes / 46 modeled cycles per fixture. Generic tests pass.
PDROMS3 workspace O1 passes startup/ISR, palette, 3,519 border states, shooting,
960 trajectory checks and 1,024 sprite calls. SetSprite remains 18 instructions
/ 482 modeled cycles. The 36-identical-state renderer comparison preserves
all sprite/color memory and improves mean modeled cycles from 97,352.9 to
96,128.1 (1.26%). This is a same-state renderer result, not hardware timing
or a guarantee about full natural gameplay.

All 2,709 assembled compiler executions pass. Isolated O3/no-inline PDROMS3
startup/gameplay/sprite validation passes. PDROMS4 startup and 1,024 sprite
calls pass; PDROMS4 and MODE7 rebuilt workspace ROMs are byte-identical to
the baseline. MODE7 motion verification passes all 37 calls.
MODE7 group differential passes all 224 cameras and interrupt checks.
MIX preopt/optimized gameplay differential passes; its workspace ROM is four
bytes smaller, with two dead internal XHL save pairs removed from generic
level-address scaling. No specialization gate was changed.