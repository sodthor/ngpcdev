# Dead stack reloads and function-local flag proofs

The reported portable-C SetSprite tail contained:

```asm
xor w, w
ld a, (xsp+34)
ld xhl, (xsp+4)
ld a, (xsp+34)
ld (xhl+0), a
add xsp, 18
pop xbc
ret
```

It now reduces to:

```asm
ld xhl, (xsp+4)
ld a, (xsp+34)
ld (xhl+0), a
add xsp, 18
pop xbc
ret
```

## Generic optimizer changes

- Extend existing dead-register-copy elimination to ordinary `LD R,(XSP+N)`
  reads under the compiler's bank/stack ABI. Every loaded byte must be dead
  before use on every successor. Drop the first load, not the second: no
  assumption that intervening memory writes cannot alias the stack is needed.
  Keep arbitrary pointer, global and absolute device reads, unknown instructions,
  bank changes, and loads with any live upper bytes.
- Bound `flagsDeadAlongSuccessors` label resolution to the containing function.
  Previously `.Lsel_f_6` and `.Lsel_d_6` reused in unrelated functions caused
  the entire module's flag proofs to fail. Ambiguous labels in the same function
  still block optimization, and jumps cannot resolve into another function.
- Reuse register-value/save cleanup at the end of the optimizer pipeline.
  Late allocation, address and mask passes may expose new dead values; cleanup
  already runs its component passes to a fixed point.

The XOR is removed only when both its written register lanes and flags are
dead. In this example the byte store does not read W, and the epilogue ADD
overwrites flags before observation. No return-flags assumption is required.

## Validation

```sh
cd /home/i51314/ngpc/src/transpiler
javac AsmOptimizerStackReloadTest.java AsmOptimizerGenericTest.java Ir2Tlcs900CorrectnessTest.java
java AsmOptimizerStackReloadTest
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
make -C /home/i51314/ngpc/src/pdroms3 -f makefile.llvm validate-sprite-emission
```

- 209 focused optimizer checks, including width/register permutations, live
  flags/high bytes, one-live-successor cases, observable reads and label scope.
- Generic optimizer suite and 2,709 assembled compiler executions pass.
- Isolated `-O3 -fno-inline` gameplay suite passes palettes, projectiles,
  collisions, trajectories, startup/ISR and 1,024 sprite API calls.
- Generated portable-C SetSprite: 996 -> 953 modeled cycles, 39 -> 37 instructions.

The rebuilt workspace ROM also passed startup/ISR and sprite API checks, plus
36-state sprite-memory A/B comparison against `/tmp/ngpc-stack-reload-baseline`.
Its flags were observed as `-O1` during final verification (changed externally
from the earlier `-O3` setting), so its renderer timings are not described as
production-O3 measurements. No game C source or optimization settings were
edited for these fixes. Complete natural gameplay/hardware timing is not
certified by these simulator tests.

## Consecutive shift follow-up

The portable writer's `sla 7, wa; sla 1, wa` also now merges to `sla 8, wa`.
The existing merge pass was blocked because its flag scan did not recognize
`extz wa` as flag-neutral between the final shift and the later `or wa,...`.
Recognize EXTZ for ordinary word/wide registers without treating it as a flag
overwrite. Carry/status consumers, calls and unknown instructions still block
the merge. Also stop collecting separated shifts across intervening flag writers
or unknown effects, so a merged shift cannot change the last observable flags.

Validation: 381 additional shift checks; 5,120 assembled A/B executions in the
shift/mask suite, including the exact EXTZ-separated flag-kill pattern; all
2,709 compiler executions and isolated O3 gameplay checks pass. Portable-C
SetSprite now uses 36 instructions and 920 modeled cycles. The workspace O1
ROM's 36-state sprite/color memory comparison also passes unchanged.