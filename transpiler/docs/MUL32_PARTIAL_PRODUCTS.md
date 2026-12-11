# Generic 32-bit multiplication using hardware partial products

The CC900 branch of library.c's Multiply32bit uses three unsigned 16x16
products instead of 32 shift/add iterations. For A=a0+2^16*a1 and
B=b0+2^16*b1:

```text
low32(A*B) = a0*b0 + ((a1*b0 + a0*b1) << 16) modulo 2^32
```

The high*high term contributes only above bit 31. Signed and unsigned LLVM
multiplication agree on these low bits; signed overflow/poison cases need no
additional runtime handling beyond the existing backend contract.

`Ir2Tlcs900.mul32HelperAssembly` now emits this algorithm for `_C9H_mul32`.
Generated calls retain their existing far-cdecl contract and limited-width
hardware fast paths. This is a shared helper implementation, not game-specific
assembly selection or unconditional inlining into every caller.

The library's raw sequence must not be copied verbatim: the generic helper
preserves callee-saved XBC and XDE. Their pushes shift arguments by eight bytes:
RHS at (XSP+12), LHS at (XSP+16). QWA/QBC extract the high halves and QHL
constructs the high half of the cross product. Result is XHL, SP and all saved
registers are restored. XWA and flags remain caller-clobbered. No game C or
compiler optimization settings were changed.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac Ir2Tlcs900.java Ir2Tlcs900Mul32Test.java
java Ir2Tlcs900Mul32Test --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

The new test passes 6,151 checks / 3,660 assembled executions, comparing the
old helper, new helper and assembly-optimized new helper against exact Java
low-32 multiplication. It covers 196 boundary pairs and 1,024 random pairs,
random initial flags/register banks/index registers, argument/live-memory
preservation, restored XBC/XDE and caller-normalized XWA/status.

Tested caller+helper mean modeled cycles: 4,040.6 -> 629.0 (84.4% reduction);
assembled caller+helper encoding: 65 -> 59 bytes. These measurements do not
establish hardware timing or a full-gameplay speedup. Baselines:
`/tmp/ngpc-mul32-baseline/`; logs: `/tmp/mul32-*.log`.

PDROMS3 workspace O1 and isolated O3/no-inline all six startup/gameplay/sprite
suites pass, including the enemy-colour test which failed with the old helper
in the immediately preceding workspace. The rebuilt new-helper output passes
that path without a game-source change; the prior failure's precise cause is
not established by this comparison alone. The same-state renderer itself
is unchanged at 93,434.1 modeled cycles (it does not exercise this helper).
PDROMS4 startup/ISR and MODE7 motion checks pass; MODE7 timing is unchanged.
All 2,709 assembled compiler executions and generic suites pass. PDROMS4
sprite API, MODE7 specialization/group/interrupt checks and MIX gameplay
preopt/optimized differential pass. MODE7's workspace ROM is byte-identical.