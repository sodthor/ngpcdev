# Register-resident guarded address experiment

`AsmOptimizerAddressReuse.guardedRegisterReuse` is an experimental generated-ASM
extension enabled only by `-Dngpc.registerGuardedAddressReuse=true`. It is off by
default; project makefile selections are unchanged.

It uses two disposable register homes instead of adding private stack cells:
a word key initialized to 256 and a dword cached address. Initialization must
dominate both expressions, including paths bypassing the first computation.
The second retains the original global byte load; matching normalized keys
permit a register address copy, otherwise the original computation executes.
No memory-stability assumption is made. No added saves or frame growth.

Alias-aware lane deadness and untouched-region proofs select homes. Calls,
unknown effects, bank changes, alternate expression entries and transfers into
the initialized region from outside reject the candidate. Supported block
transfer handling is limited to the explicit XDE/XHL LDIRW form, whose register
operands must be disjoint from cache homes. Protected functions are skipped.

## Outcome

The focused fixture matches and passes 192 assembled executions comparing full
state and device writes for hit, changed-key miss and bypassed seed. Negative
tests cover calls, bank changes, ABI absence, live flags and live scaled scratch.
The generic suite passes with this test registered.

**The production-shape enemiesMove candidate does not match:** no pair of
disposable register homes passes the required liveness/region proofs in the
current allocation. The opt-in output at `/tmp/register-guard-production` has
zero register caches, so no further speedup is claimed. Borrowing preserved
homes would require new save/restore proofs and cost measurements; it is not
enabled by weakening deadness checks.

Compiler validation at `/tmp/register-guard-final` passed all 2987 assembled
executions. Full six-ROM opt-in coverage has not been
performed. The previous profitable default output and production ROM/map remain
unchanged. A useful next investigation is callee-save-aware regional borrowing
or path-specialized reuse, not enabling this unmatched experiment.

## Borrowed-home retry

The retry implements optional mirrored saves/restores with
`-Dngpc.borrowGuardedAddressHomes=true` together with the register-guard option.
Both remain default-off. Two borrowed homes add six bytes of callee saves before
the allocation; incoming arguments are rebased by six, private cells are not.
Existing frame/return-flag proofs are required. A synthetic restore is used only
in the lane-liveness proof: any earlier read still rejects borrowing.

The focused test passes 192 borrowed-home executions plus 192 disposable-home
executions, with full state and device-write comparisons. Generic tests pass.
The compiler rerun is recorded under `/tmp/borrow-guard-final`.

**Borrowing still does not match production enemiesMove.** Inspection found
that initialization dominance and recognition of flag-neutral register effects
through direct-symbol counters/block transfers were additional blockers. Those
bounded proofs were extended, but only the key home becomes available; no dword
cache home passes the complete successor liveness proof. Calls are not treated
as unread merely because they preserve a register: preserving a value does not
prove that a callee never observes it. No additional performance claim is made.
The production-shape output is `/tmp/borrow-guard-production/PDROMS3.asm` and
contains zero register caches in enemiesMove. Production files/options remain
unchanged; full opt-in gameplay validation remains outstanding.

## Nonobserving callee proof

The borrowed-home liveness proof now summarizes known direct callees only when
their bodies and nested callees do not touch the requested lanes. Mirrored
prologue/epilogue saves are accepted, but reading the saved stack bytes is not.
Register aliases (including Q halves), bank effects, unknown calls, recursion,
unbalanced stacks and unresolved transfers reject the summary. A preserving
callee which reads the incoming value is deliberately not summarized as NOP.

The focused suite passes 384 assembled executions after this extension, and
negative tests explicitly cover direct/Q-half reads and reads of saved stack
bytes. Known nested nonobserving calls have a positive regression. The generic
suite passes; compiler progress is recorded at `/tmp/unobserved-cache-final`.

The isolated production-shape attempt at `/tmp/unobserved-cache-production`
still contains zero register caches in enemiesMove. This proof extension has
not demonstrated further performance gains. All guarded/borrowed experiments
remain off by default. Further work should diagnose the remaining particular
successor-liveness blockers before adding another optimization mechanism.