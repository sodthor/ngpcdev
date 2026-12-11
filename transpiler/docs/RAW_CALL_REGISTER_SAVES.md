# Raw assembly register preservation

## Explicit BIOS-wrapper trust override

PDROMS3/PDROMS4 now opt into the user's requested assumption that recognized
BIOS wrappers preserve caller registers, via the JVM property `ngpc.trustBiosWrappers`, which defaults to `true`. This removes caller-side
saves around SysShutdown, SysSetSystemFont, CpuSpeed and flash only when their
raw assembly also contains the expected BIOS dispatch signature. Unrelated raw
or indirect calls retain their normal conservative summaries/fallbacks. The
shared backend defaults to false; other projects are unaffected.

This is a TRUST CONTRACT, not a verified hardware guarantee. The wrapper code
itself modifies registers (including bank selection), and is not rewritten to
restore them. Assuming the BIOS service is functionally correct is weaker than
assuming that the whole wrapper preserves caller registers. This override adopts
the latter, as requested. Simulator tests do not certify that assumption: BIOS
execution is stubbed/skipped in the existing smoke tests.

Restore conservative behavior with:

```sh
make -C /home/i51314/ngpc/src/pdroms3 -f makefile.llvm BACKEND_JAVA_FLAGS=-Dngpc.trustBiosWrappers=false
make -C /home/i51314/ngpc/src/pdroms4 -f makefile.llvm BACKEND_JAVA_FLAGS=-Dngpc.trustBiosWrappers=false
```

Flag changes invalidate build settings. Both ROMs were rebuilt and their tests
passed with trust enabled. Regression tests exercise true/false contracts, reject
name-only recognition and verify that unrelated raw calls still receive saves.
The SysShutdown fallback blocks discussed in the historical text below are now
removed under the override. Normal empty-image/movie VBL paths were already
optimized and are not sped up further by this shutdown-path change.

The translator now computes conservative register-effect summaries for raw
assembly functions before generating callers. Known opcode effects, explicit
register-byte aliases, high-word aliases and implicit block-copy registers are
included. Reads also count as clobbers, so these are safe over-approximations,
not minimal write-only sets. Unknown opcodes, opaque calls, nonlocal/indirect
branches, bank/status changes, bank-3 use and unknown embedded opcode bytes retain
the old full-save fallback. Only the existing exact movie raster-wait byte
sequences are recognized. Summary generation restores the static equate cache,
so it cannot consume real assembly symbol definitions.

Normal callers save only the summarized ABI callee-saved register families.
Arguments remain after saves and their frame-relative loads are rebased by the
actual saved byte count. XWA/XHL remain caller-scratch/return registers.

Generated ISR callers add the union of known raw-callee effects to their entry
save set and restore it on every RETI path. Existing six-register ISR saves are
retained conservatively for ordinary/transitive C calls. Known raw calls no longer
repeat saves already covered by the ISR prologue. Unknown raw calls still use
local full saves; no attempted proof is made across opaque BIOS effects.

In PDROMS3 `_myVBLInterrupt`, the hicolor/movie routines touch only registers
already covered by the six-register ISR prologue. Thus both normal-path 13-register
per-call save blocks disappear. The unknown shutdown BIOS path retains its full
fallback block. Only one hardware/emulator branch executes per interrupt.

Normal empty-image/movie interrupt executes 58 instructions / 1,519 modeled
cycles, with balanced hardware interrupt stack. The removed normal-path blocks
account for 52 PUSH/POP instructions per interrupt. This is not a measured
hardware frame-rate guarantee; raster work and gameplay rendering can still
dominate performance.

Validation:

- RawAsmClobberTest: summary aliases, LDIR implicit registers, unknown/call/bank/
  branch barriers, normal-call rebase and ISR union hoisting pass.
- Assembled synthetic ISR writes bank-2 XWA and XIZ twice; one entry save pair
  preserves every bank, XIZ, SR and stack across RETI.
- Full correctness: 2,703 assembled executions pass.
- Generic optimizer suites pass.
- PDROMS3 startup/ISR, enemy colors, projectile simulation/render and 960 trajectory
  tests pass. PDROMS4 startup/ISR and sample-timer paths pass after rebuilding.
- MIX full gameplay validation and MODE7 baseline/specialized validation pass.

Rebuilt ROMs are `/home/i51314/ngpc/src/pdroms3/PDROMS3.ngp` and
`/home/i51314/ngpc/src/pdroms4/PDROMS401.ngp`. No gameplay C changes were needed.

Logs: `/tmp/raw-clobbers-correctness.log`, `/tmp/pdroms3-raw-saves-final.log`,
`/tmp/pdroms4-raw-saves-final.log`, `/tmp/ngpc-mix-validation-eya_bt8q`,
`/tmp/ngpc-mode7-group-bounds-ykprqfpy`.