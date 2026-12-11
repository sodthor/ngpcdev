# Live derived-pointer forwarding: bounded opt-in

`-Dngpc.liveDerivedPointers=true` extends the existing generic derived-pointer
fold to consumers whose pointer remains live afterward. Default is off.

When the original spill/reset/reload sequence passes the existing private-cell
lifetime, register alias and increment-flag proofs, a live pointer consumer can
use `LD (P+K),V; INC K,P` instead of `LD P,(derived slot); LD (P),V`.
The earlier INC/spill/reset disappear. The final INC restores precisely the
original outgoing pointer; wide INC is flag-neutral. Device write width, value
and order remain unchanged. Dead pointer consumers retain the earlier fold.
Register roles, offsets and cells are matched generically, never game names.

This is local pointer availability, NOT a general loop pointer-recurrence
allocator. All existing overlap/escape/CFG/status barriers remain in force.

## Validation

Pointer lifetime suite passes 13,278 checks / 12,288 assembled executions,
including live pointer values observed after writes, full state and logical
device-write trace equality. Generic suite passes. Full compiler correctness
with live derived pointers, integer narrowing and conjunctions enabled passes
2,835 assembled executions.

Logs: `/tmp/live-pointer-{focused,generic,compiler}.log`.

## Measurement

Exact identical-input O3/SET_SPRITE_INLINE A/B artifacts:
`/tmp/live-pointer-load-ab-a2n35tub`. Both translation stages enable integer
narrowing and conjunction fusion; only the standalone live-pointer admission
differs. Both startup checks, all 36 renderer states and 60 load-stage states
pass. No additional sequences matched in this ROM: final assembly/ROM sizes
and timing metrics are unchanged.

Mean renderer remains 55,211.8 cycles. Five enemies / twelve shots per bank
remain 118,972 shootsMove, 14,515 enemiesMove and 100,236 showSprites cycles.
No performance gain is claimed. Real loop pointer residency/recurrent-address
allocation, pre-spill packing and full-frame deadline profiling remain open.
Production ROM, game source and compiler flags were not changed.