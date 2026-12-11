# Separated stack-byte copies unblock leaf pointer cleanup

The out-of-line PDROMS3 sprite helper retained `LD H,(XSP+24); LD A,(XSP+22);
LD W,H`. Its H use kept XHL live across the earlier derived pointer store.
Consequently the existing `(XHL+2)` folding proof declined; its extra frame
cells also prevented the existing exclusive four-byte leaf-pointer promotion
into XDE. Repeating the optimizer alone did not restore these patterns.

`foldSeparatedStackByteCopies` now runs inside the register-value cleanup fixed
point, before derived-pointer folding. It retargets the original stack read to
the final byte register when the original temporary dies after the copy and
the destination is untouched throughout the gap. Only straight-line ordinary
register LDs, constants and fixed stack reads may occur in the bounded gap.
Writes, control flow, stack changes, opaque instructions and alias uses remain
barriers. The memory read stays at its original position, preserving access
order, width and flags. This is generic and does not match function names or
sprite addresses; no additional option was added.

The restored helper has no private stack slots: it saves/restores XDE, computes
the palette pointer directly in XDE, uses `(XHL+0)` and `(XHL+2)` for sprite
words, and reads Y directly into W. Incoming offsets reflect the removed frame
and retained four-byte callee save. Existing liveness/frame/ABI proofs still
control both downstream optimizations.

Evidence: `/tmp/ngpc-pdroms3-sprites-umw5h72b` (isolated O3/no-inline fixture,
current project option and padding selections). All startup/ISR, enemy palette,
3519 border states, shot, trajectory, 64 backward-scroll and 1024 sprite API
checks passed. The existing workspace ROM also passes the same 1024 API calls
at **716 modeled cycles / 26 instructions**. The restored isolated helper uses
**496 modeled cycles / 19 instructions**: 220 fewer cycles (-30.73%). Production
ROM/map and externally selected build options were not replaced.
Focused assembled test: **512 executions**, comparing caller
registers/status/stack/memory and device write order/width/value. Negative cases
cover source/destination aliasing, live temporaries, control flow, memory writes
and stack changes. Hardware timing/gameplay confirmation remains separate.

## Follow-up: preserve high-byte OR folding after frame removal

The existing `foldHighByteWordOr` rewrite already converts
`LD W,(stack-high); LD A,0; OR WA,(stack-word)` into
`LD WA,(stack-word); OR W,(stack-high)`. After pointer promotion removed the
frame, the final `ADD XSP` flag kill also disappeared. The local flag proof then
stopped at RET, so the rewrite no longer fired in that final shape.

The rewrite now additionally accepts a strictly flag-neutral LD/POP/NOP tail
ending at RET when every explicit direct caller kills the returned flags.
Address-taking, missing callers, flag consumers and partial flag writers remain
barriers. No void-return flag convention is assumed. This matters because byte
and word OR differ in zero-result flags even though the final word value agrees.

Validated output uses `LD WA,(XSP+10); OR W,(XSP+18)`. The isolated ROM at
`/tmp/ngpc-pdroms3-sprites-t7sc8l4v` passes the complete available PDROMS3 checks,
including 1024 sprite API calls: **482 modeled cycles / 18 instructions**, down
from 496/19. High-byte OR tests pass 144 assembled executions and the complete
helper pipeline passes 512. Generic/compiler checks pass (2987 assembled
compiler executions); MIX preopt/optimized gameplay tests also pass at
`/tmp/ngpc-mix-validation-uwira54z`. Production artifacts were not replaced.