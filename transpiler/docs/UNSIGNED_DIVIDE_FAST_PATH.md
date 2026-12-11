# Unsigned i32 division by a proven u16 divisor

`emitDiv` now uses `div xwa, hl` for unsigned i32 division when the complete
divisor fits u16. The native instruction returns a u16 quotient, so V is checked
immediately and overflow retains the original software-helper fallback. The full
dividend is saved or reloaded using the existing signed-division mechanism.
Successful quotients are zero-extended to i32, not sign-extended.

The divisor proof is separate from truncation-oriented bounds: it recognizes
integer widths, zero extensions (including `nneg`), noncyclic PHIs whose incoming
values all fit, and bounded additions. Unknown definitions and PHI cycles fail
closed. No game constants or GetRandom range assumptions are used. O3's
`phi i32` of byte zero extensions followed by `add 1` is proven <=256; it is
not narrowed to u8. Unknown/wide divisors still use the original helper.

Division by zero is LLVM undefined behavior and is not a runtime equivalence
oracle. Nonzero overflow cases through UINT32_MAX are explicitly tested.
Unsigned remainder selection is not changed.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac Ir2Tlcs900.java Ir2Tlcs900CorrectnessTest.java
java Ir2Tlcs900CorrectnessTest --unsigned-div-only
java Ir2Tlcs900CorrectnessTest
```

126 focused and 2,835 full assembled executions pass, including immediate and
runtime divisors 1/2/256/32768/65535, divisor 65536 rejection, quotient overflow,
byte+1, acyclic PHI and cyclic-PHI rejection. Generic and PDROMS3 O3 tests pass.

`Pdroms3AddEnemiesTest` compares pre/post ROMs over 64 deterministic random seeds
(18 rush, 46 curve). It checks an independent rush-coordinate oracle, all created
enemy fields, random state, tile/palette RAM and callee-preserved register/stack
state. Mean modeled complete creation cost: 50,199 -> 38,936 cycles (-22.44%).
This includes unchanged curve cases and tile loading; it is not a renderer or
hardware timing measurement. The helper remains in the overflow-only branch.

Evidence: `/tmp/unsigned-div-focused.log`, `/tmp/unsigned-div-final-full.log`,
`/tmp/unsigned-div-final-pdroms3.log`, `/tmp/unsigned-div-enemies.log`.
Preserved pre-change ROM/map/assembly: `/tmp/unsigned-div-baseline`.