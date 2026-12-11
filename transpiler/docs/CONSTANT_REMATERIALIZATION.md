# Constant rematerialization before register allocation

`FuncTranslator.rematerializeConstants()` runs after normalization and before
comparison scheduling, value classification and register/stack allocation.

It folds pure constant i8/i16/i32 add/sub/mul/bitwise/shift definitions with
LLVM-width wrapping, and rewrites constant global byte GEPs into symbolic
constant expressions. Their users consume immediates or fixed addresses rather
than assigning a register or stack home to the original SSA temporary.
SSA-token boundaries and symbol case are preserved; later textual PHI users
are substituted after the full body is scanned.

Loads (including volatile loads), calls, local/escaping addresses, variable
expressions and out-of-range shifts are not rematerialized. Functions with
inline assembly, interrupts and explicitly selected experimental loop allocation
retain the original path. The last restriction preserves that allocator's
instruction-selection admission contracts; its own constant folding remains
responsible for those regions. O3 Clang already folds most arithmetic constants,
so this primarily improves residual IR and constant address definitions, not
the measured PDROMS3 renderer hot path.

Validation from `/home/i51314/ngpc/src/transpiler`:

```sh
javac Ir2Tlcs900.java Ir2Tlcs900RematerializationTest.java Ir2Tlcs900CorrectnessTest.java AsmOptimizerGenericTest.java
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest --rematerialization-only
java Ir2Tlcs900CorrectnessTest
```

The focused suite covers 20 parser/shape checks and 56 assembled executions:
nine arithmetic operations at three widths, signed arithmetic right shifts,
overflow, symbolic global addresses and raw/optimized output. The executable
global-address fixture supplies its RAM label explicitly because the standalone
fixture assembler does not include the project's RAMBUF macro definitions.

PDROMS3 O3/inlining same-output comparison passes all 36 interior states,
with unchanged 77,665.2 mean modeled cycles and unchanged dynamic stack traffic.
No additional renderer gain is claimed. Game C and production flags are unchanged.
Logs: `/tmp/rematerialization-*.log`; isolated O3 fixture:
`/tmp/ngpc-pdroms3-o3-inline-yufs558q/src/pdroms3`.

Next major item remains edge-aware PHI spill/interference coalescing. The old
blanket PHI pinning was inspected but not removed: replacing it requires proper
edge uses, simultaneous destination interference, cycle scratch isolation and
emitter-cache alias invalidation together, not an interval-only shortcut.

Final validation passes the full generic suite, 2,709 compiler executions plus
56 focused assembled executions, PDROMS3 workspace and isolated O3 gameplay,
PDROMS4 startup/ISR, MODE7 specialization/group/interrupt and MIX preopt/optimized
gameplay. Coordinator summary: `/tmp/rematerialization-verified.log`.
SAMPLE_2/bomberman runtime and physical timing remain unverified.