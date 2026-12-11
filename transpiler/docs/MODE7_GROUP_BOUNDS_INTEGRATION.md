# MODE7 group bounds build integration

The MODE7 LLVM makefile now runs `mode7_group_bounds.py` after the generic
assembly optimizer, enabled by default with `MODE7_GROUP_BOUNDS=1`. It leaves
the C source and generic compiler/backend defaults unchanged. Disable for A/B:

```sh
make -C /home/i51314/ngpc/src/mode7 -f makefile.llvm MODE7_GROUP_BOUNDS=0
```

Changes to the switch invalidate the LLVM build flags. The specialization script
and fixture are assembly build prerequisites. Normal builds regenerate the ROM
using the existing jump-shortening/assembler workflow.

## Deliberately restricted safety contract

This is a project-specific, fail-closed specialization, NOT a generic optimizer
based on arbitrary adjacent game instruction windows. It requires exact normalized
identity of the entire `_update` code against the committed validated allocated
fixture. Jump encoding differences and comments are ignored, but all instruction
operands, register roles, constants, labels, frame accesses, saves, pixel CFG and
exit behavior must match. Required current-bank and void-scratch ABI metadata,
allocator end fence, unique function entry, absence of external private-label
references and absence of new-label collisions are checked separately.

The pixel loop must have no stack accesses/calls/bank operations, so additional
XWA2/XBC2 saves do not invalidate any frame displacement. These bank registers
are preserved at the common exit. Signed steps are bounded once per row to reject
modular-wrap hazards; first/last sample bounds then prove all eight samples valid.
Unsupported compiler output is left unchanged with a diagnostic, never partially
rewritten. `--require-match` makes unsupported output an error for validation.

Compiler/allocator changes can intentionally disable this optimization. Do not
refresh the fixture just to make matching succeed: review the semantic invariants
and rerun differential/interrupt tests. Broader IR range/CFG-based implementation
is future work.

## Reproducible validation

```sh
make -C /home/i51314/ngpc/src/mode7 -f makefile.llvm validate-group-bounds
```

This builds current sources and Java classes in a temporary directory, assembles
baseline/specialized ROMs, runs Python fail-closed/proof tests, graphics, ISR,
960-frame motion, ten-call benchmarks and identical-camera differential tests.
It does not overwrite production ROMs/maps/classes and needs clang-22, Java,
Python, Wine and the existing ASL tools. All logs are retained.

Latest integration validation: `/tmp/ngpc-mode7-group-bounds-a1i8bdsd`.

- 4 Python test methods: positive/idempotence, jump encoding, negative safety
  mutations and 100,000 endpoint-proof cases.
- 224 identical camera cases / 448 assembled renderer executions: complete
  8,192-byte tile RAM equivalence and stack/saved-bank/index preservation.
- 8 additional renderer executions: 16 deliberate VBL injections at the guard
  while borrowed bank registers and added stack saves are live.
- Graphics, ISR preservation and motion: PASS (34 baseline, 38 specialized calls).
- Ten-call cycles: 2,829,483 → 2,519,997 (10.94% reduction).
- Camera aggregate cycles: 524,792,280 → 490,000,796 (6.63% reduction), with
  individual regressions up to 2.87%.
- ROM: 319,087 → 320,152 bytes (+1,065); extra stack: 8 bytes.
- Real makefile assembly generation and both enable/disable flag transitions
  tested in `/tmp/ngpc-mode7-build-integration`.

These are simulator timings, not hardware measurements. Physical hardware/audio/
link behavior remains unvalidated. Other projects and the generic optimizer are
untouched. Existing production outputs were not rebuilt during integration; run
the normal make command to consume the enabled specialization.

## Final-cleanup fixture regression (2026-11-13)

The generic final cleanup removed a dead `ld xwa2, xwa` after
`and xwa, 0380h` in the tile-address setup. XWA2 is overwritten by the later
`ld xwa2, xwa` after `and xwa, 7` before any read. The pixel CFG, roles,
stack layout and exit are unchanged. This one deletion caused the exact-identity
gate to reject the renderer and disable group bounds despite the enabled switch.
The fixture now reflects this reviewed deletion; the gate was not relaxed.
A Python regression checks the new window and rejects a nearby live-role change.

Validation artifacts: `/tmp/ngpc-mode7-group-bounds-k2dq34ym`.
All five Python methods, graphics, ISR, motion, ten-call benchmarks, 224-camera
differential and guard-interrupt tests pass. Workspace flags remain
`clang-22 -O1 group-bounds=1`; the rebuilt workspace ROM contains the marker.
Motion cycles/call recover from 2,866,118 to 2,562,294, with 37 verified calls
instead of 34. These motion runs follow different camera paths, so the
same-camera comparison is the performance control: against the prior specialized
ROM in `/tmp/ngpc-mode7-group-bounds-r2bai_j2/mode7/specialized`, all 224
cameras are faster, aggregate cycles 490,000,796 -> 489,740,992 (-0.053%),
with full tile-memory equality and saved-register/stack checks passing.
No game C, compiler flags, generic backend or specialization algorithm changed
in this repair. Hardware timing remains unvalidated.