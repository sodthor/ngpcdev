# Logical-shift optimizations — 2026-11-12

Two generic, adjacent-instruction passes were added to the end of the standalone
optimizer pipeline, including fenced functions. Existing masks/dataflow patterns
provided the starting point. No project-specific labels or data offsets are used.

## Mask propagation through logical shifts

```
and wa, 0ffh
srl 4, wa
and wa, 0ffh
```

becomes:

```
srl 4, wa
and wa, 0fh
```

For width-limited masks A and B and shift count n, the replacement mask is
`(A >>> n) & B`. Both result and the final logical instruction's flags are
identical, so subsequent flag consumers are allowed. SRL does not consume
incoming carry. Only adjacent, same-width, same-register immediate masks qualify.
Arithmetic shifts, rotates, zero/invalid counts, labels and intervening code do
not qualify. Byte, word and dword ordinary GP registers are supported. Comments
are preserved, including comments on deleted instructions.

## Narrow proven zero-extended byte shifts

```
xor w, w
ld a, c
srl 3, wa
and wa, 0ffh
cp wa, 7
```

becomes:

```
xor w, w
ld a, c
srl 3, a
cp wa, 7
```

The clear and load remain unchanged, including address dependencies. The word's
high byte is zero, so a byte logical shift computes exactly the same register
value. Removing the mask is allowed only when its flags are subsequently
overwritten before a consumer. Calls, status reads/writes, conditional branches
and unknown operations remain barriers. GP argument pushes/pops are flag-neutral.
No default-build size benefit is claimed for this pass: its safety gate rejected
the observed candidates. It remains covered by positive and negative tests.

## Measured default ROM sizes

Baseline is the immediately preceding correctness-fix snapshot, not the original
pre-optimizer ROM. Fresh clang-22 `-O1` / automatic-register-allocation builds:

| Project | Before | After | Additional bytes saved |
| --- | ---: | ---: | ---: |
| MODE7 | 319,087 | 319,087 | 0 |
| SAMPLE_2 | 9,794 | 9,794 | 0 |
| MIX | 899,590 | 899,574 | 16 |
| Bomberman | 1,937,031 | 1,937,023 | 8 |

Four mask/shift triples collapsed in MIX and two in Bomberman. This removes six
executed AND instructions whenever those sites are reached. No frame-rate or
cycle improvement is claimed without a representative timing measurement.

## Validation

- `AsmOptimizerShiftMaskTest`: 76,360 checks with exhaustive byte inputs,
  randomized word/dword inputs, register permutations, idempotence, comments,
  flag-consumer barriers and invalid/control-flow cases.
- Its `--assemble` mode: 3,072 real assembled simulator executions comparing
  register results, stack state and stored SR across original/optimized forms.
- Full correctness suite: 2,655 assembled executions, all assertions enabled.
- Complete generic optimizer suite passes, including prior liveness/mask tests.
- All four projects assembled and converted in scratch copies. MODE7 graphics,
  ISR and 960-frame motion verification, SAMPLE_2 movement/animation and
  Bomberman 30-million-instruction runs are rerun for both variants.
- MIX's dedicated `validate-optimizer` make target passes all three gameplay
  suites in preopt and optimized forms; production inlining is unchanged.

Logs and scratch builds: `/tmp/ngpc-new-optimizations-20261112`.
MIX direct-call artifacts: `/tmp/ngpc-mix-validation-w5v9xa5p`.
Production ROMs/maps/classes were not overwritten. Rebuild normally to use the
new passes. Simulator validation does not replace physical-hardware testing.