# Packed expressions and frame-work profiling

## Generic packed-byte expression selection

Opt-in `-Dngpc.packedByteExpressions=true` handles adjacent i8-to-i16 zext,
shift-left eight, another i8-to-i16 zext, and OR. Single-use intermediates
are not emitted or spilled. The high byte is held in H while loading the low
byte into A, then W receives H. Low operands need stable non-XHL homes so
loading them cannot destroy H; unsupported shapes retain original lowering.
This is pre-spill instruction selection, not a game-specific window.

Focused tests pass 382 checks / 320 assembled executions, including volatile
byte sources, high-bit values, full live state/device traces and negative live
intermediate/unstable source controls. Full compiler correctness with packing,
integer narrowing and conjunction fusion passes 2,835 executions.

Evidence `/tmp/packed-expression-load-ab-walc7gtt`: identical LLVM inputs,
O3/SET_SPRITE_INLINE/inlining; conjunctions, closed integer narrowing and pointer
reload availability enabled on both sides, only packing differs. Both startup
checks, 36 renderer states and 60 high-load stages pass.

Mean renderer: **54,924.0 -> 54,526.5 cycles (-0.72%)**. Five enemies / twelve
shots per bank: **99,801 -> 97,401 (-2.40%)**, below the corresponding preserved
correct CC900 O3/no-sprite-inlining cost of 98,889. Enemy movement remains
14,515 versus CC900 10,664; the whole-game slowdown is not claimed solved.

## Complete six-stage work/deadline diagnostic

`sim.tests.Pdroms3LoadDiagnostic` is now a checked-in reusable diagnostic.
Run with baseline ROM/map and candidate ROM/map; add `-Dngpc.fullFrame=true`
for shootsMove, playerMove, enemiesMove, bonusMove, scrollLevel, showSprites.
It initializes the actual level, seeds enemy/shot state, dispatches the actual
VBL handler at instruction boundaries on a periodic modeled deadline, resets
VBCounter after work, and models the wait to the next VBL using a private NOP.
Per-stage state equality is mandatory. Normal mode has three stages.

Evidence: `/tmp/full-frame-diagnostic/stages.csv` and `frames.log`; all 120
six-stage state comparisons pass. At four enemies/twelve shots per bank:

| Metric | Preserved CC900 O3 | Packed LLVM candidate |
| --- | ---: | ---: |
| Work including VBL handler cycles | 225,904 | 227,912 |
| VBL handler cycles within work | 2,352 | 2,894 |
| Modeled wait | 82,741 | 81,010 |
| Total including wait | 308,645 | 308,922 |
| VBLs including final wait | 3 | 3 |

Five enemies/twelve shots: work 243,704 -> 240,086; total 308,647 -> 308,919,
again three VBLs. This illustrates deadline quantization but does not reproduce
the reported hardware slowdown: both consume the same modeled VBL count here.
Entry overhead from the game's actual loop and exact polling instructions,
timer/audio behavior, firing/explosion-heavy gameplay and arbitrary starting
phase are not modeled by this seeded diagnostic. It is not an FPS guarantee.

## Concrete blocker: full loop pointer residency

An address-induction prototype introduces a pointer recurrence for canonical
two-edge zero-start index loops and leaves original index/exit tests intact.
It defaults off; the initial invalid prototype was temporarily undispatched.

Executable feedback found two issues after parsed-block invalidation made the
prototype actually execute: constant inttoptr-to-integer initialization can
emit TODO, and new inttoptr SSA values can be classified as promoted homes not
handled correctly by pointer stores. The live-state/device-trace test then
fails. Earlier apparent passing tests were stale parsed-block false positives.
The ROM experiment also increased work/copy pressure; it is not retained as
a production optimization. Do not cite those earlier prototype passes as proof.

Completion of full pointer residency needs explicit pointer-home handling in
the emitter plus interference/cost-aware recurrence allocation. This blocker is
demonstrated, not a lack of capability, but the approved full plan is not yet
complete. Production ROM/source/flags remain unchanged.

### Follow-up: correctness blockers fixed, profitability still unresolved

Constant-address initialization now emits supported integer ADD rather than
unhandled nested ptrtoint. Ordinary promoted SSA pointer stores now dereference
the address, matching the existing promoted-pointer load path; scalar alloca
stores retain their old behavior. Parsed blocks are invalidated after IR
rewrites, and metadata-stripped keys are used for inserted edge instructions.
The earlier stale-cache false-positive tests are superseded by genuine executed
recurrence tests: 288 differential executions pass, including device traces.
The full compiler suite with all expression/recurrence admissions enabled passes
2,835 executions in `/tmp/addressrec-genuine-compiler.log`.

The updated recurrence ROM A/B run `/tmp/addressrec-load-ab-_zdraiu3` was
launched but completion was not confirmed when shell integration stalled again.
Earlier genuine recurrence ROMs increased renderer cost and allocation pressure;
no default admission or speedup claim is justified. Full cost-aware loop pointer
residency remains incomplete, despite the implemented generic recurrence
transformation. `/tmp/plan-combined-final-compiler.log` likewise needs inspection
before claiming the later retry completed.

### Final validation retry: complete, recurrence not profitable

The final retry completed against current compiled code. Evidence:
`/tmp/retry-final-{focused,packed,generic,compiler}.log` and
`/tmp/addressrec-final-ab-08e59oq6`.

* Genuine recurrence focused tests: 288 assembled executions / 310 checks.
* Packed-expression focused tests: 320 executions / 382 checks.
* Generic suite passes; full compiler suite with recurrence, packing, integer
  narrowing, conjunction fusion and pointer reload availability enabled passes
  2,835 executions.
* Both directly assembled O3/SET_SPRITE_INLINE ROMs pass startup/ISR checks,
  all 36 renderer output states and all 60 high-load stage-state comparisons.
  LLVM input files are byte-identical; only recurrence admission differs.

| Mean renderer metric | Recurrence disabled | Recurrence enabled |
| --- | ---: | ---: |
| Modeled cycles | 54,526.5 | 55,171.3 (+1.18%) |
| Instructions | 2,527.2 | 2,607.6 (+3.18%) |
| Stack read bytes | 633.5 | 638.5 (+0.79%) |
| Stack write bytes | 628.1 | 557.4 (-11.25%) |
| Fetch bytes | 7,127.3 | 7,299.3 (+2.41%) |

Five enemies/twelve shots per bank: rendering 97,401 -> 99,581 (+2.24%),
enemy movement 14,515 -> 14,607 (+0.63%), projectile movement unchanged at
118,972. ROM size 1,430,508 -> 1,431,052 bytes (+544).

Thus correctness blockers are resolved for tested fixtures, but unconditional
recurrence introduction is not profitable. Less stack writing does not offset
the added instructions, fetched bytes and extra address-induction state. The
pass remains opt-in/off by default. This retry closes validation, not the full
cost-aware pointer-residency task; promotion needs a profitability/allocation
strategy that rejects these regressions. No production ROM/flags changed.