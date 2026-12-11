# Generic byte-lane instruction selection

`foldByteLoadsToHighLanes` selects ordinary byte-register loads for the contiguous
expression `LD low,S; EXTZ word; SLA 8,word`:

```asm
ld high, S
ld low, 0
```

The pass applies to WA/BC/DE/HL, independently of function names, constant game
addresses or source programs. It runs after shift merging/narrowing and before
the existing final register-value cleanup. It is the first incremental step,
not a replacement register allocator or full packed-expression selector.

## Safety boundary

- Sources are fixed nonnegative stack displacements, byte immediates 0..255,
  or ordinary byte registers disjoint from the destination pair.
- Pointer/global/absolute memory sources, banked registers, overlapping source
  registers, variable stack addresses, other widths/counts and CFG boundaries
  do not qualify.
- The source read remains at the same instruction position, with the same
  address and byte width. No load/store is deleted, duplicated or widened.
- Both destination word bytes match; the upper dword remains unchanged.
- LD does not reproduce SLA flags. A conservative straight-line flag scan must
  prove a later overwrite before any observation. Returns, conditional branches,
  ADC/SBC, status accesses, calls and unknown effects block the rewrite.
- The later full-word OR remains intact. In particular, this does not assume
  that a word operand has a zero high byte or that its bits are disjoint.
- Comments are retained. No ABI change, source rewrite or compiler flag change.

## Validation

Run from `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmOptimizer.java AsmPatterns.java AsmOptimizerByteLaneTest.java
java AsmOptimizerByteLaneTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

The focused suite has 646 structural/safety checks and 30,720 assembled A/B
executions covering all four register pairs, stack/register/immediate sources,
every input byte, five initial bank/status combinations, randomized upper lanes
and a full random OR operand. It compares all four register banks, indices,
stack, final SR and surrounding stack memory. Every accepted assembled fixture
is smaller and has fewer modeled cycles. The generic suite and 2,709 assembled
compiler executions also pass.

Integration results (unchanged workspace O1 settings):

- PDROMS3 portable SetSprite: 36 -> 34 instructions; 920 -> 886 modeled cycles.
  Startup/ISR and 1,024 API calls pass. The 36 identical sprite-render states have
  identical memory, mean cycles 115,875.3 -> 114,447.6 (-1.23%).
- PDROMS3 isolated O3/no-inline gameplay validation passes, including enemy
  palettes, shooting, trajectories and 1,024 sprite calls.
- MODE7 ROM is byte-identical to the immediately preceding specialized O1 ROM;
  960-frame motion, graphics, ISR, 224-camera differential and guard interrupts
  pass. No fixture refresh or specialization relaxation was needed.
- PDROMS4 startup/ISR and 1,024 sprite API calls pass. On identical preopt input,
  the only optimizer differences are the two byte-lane selections in SetSprite.
  The older workspace ROM was stale relative to prior backend fixes, so its
  larger overall size reduction is not attributed to this patch.
- MIX isolated preopt/optimized gameplay validation passes. On identical
  production preopt input, the old and new optimizers produce identical code
  after jump-encoding normalization.

Baselines: `/tmp/ngpc-byte-lane-baseline`.
Focused executions: `/tmp/byte-lane-execution-6707685656527505518`.
Isolated fixtures: `/tmp/ngpc-pdroms3-sprites-2r11g08d`,
`/tmp/ngpc-mode7-group-bounds-yes1laxw`, `/tmp/ngpc-mix-validation-rkxm9qrg`.
Logs: `/tmp/byte-lane-{focused,generic,correctness}.log` and corresponding
project build/validation logs. These are simulator results; physical timing and
uncovered natural gameplay remain unvalidated.

## Next increments

Select whole packed-byte expressions while retaining memory ordering and live
flags; fold constant address offsets into consuming memory operands; then add
cost-aware straight-line leaf allocation/rematerialization and late frame layout.
Each should retain separate rejection tests and same-input cross-project gates.

## Packed-byte private-stack follow-up

`foldPackedByteStackOr` now handles the contiguous generic sequence:

```asm
ld high, S
ld low, 0
ld (private-slot), word
ld low, T
extz word
or word, (private-slot)
```

It removes only the last EXTZ/OR: the high lane already holds the saved byte,
and the low-byte load supplies the other lane. The spill store stays intact,
including its value for any other readers. Both upper dword lanes are unchanged.
Only ordinary WA/BC/DE/HL pairs qualify, with the compiler bank ABI, a
non-escaping fixed frame cell wholly inside the allocated frame, no intervening
stack-depth change, and a later flag overwrite. Arbitrary memory sources for
the low byte, overlapping register sources, CFG entries, status/unknown effects,
and non-private/overhanging spill cells are rejected. No memory write is moved,
deleted or widened; only a proven private redundant read disappears.

The follow-up adds 120 structural/safety checks and 524,288 assembled A/B
executions (all 65,536 byte pairs across each of four register pairs), comparing
all banks, indices, SR, stack and surrounding/private memory. Every accepted
fixture is smaller and faster in the simulator. The earlier 30,720 assembled
lane executions, generic suite and 2,709 compiler executions also pass.

Results against `/tmp/ngpc-packed-byte-baseline`, using unchanged flags:

- Portable SetSprite: 34 -> 32 instructions; 886 -> 839 modeled cycles.
- PDROMS3 36-state sprite memory comparison: PASS, mean renderer cycles
  114,447.6 -> 112,485.8 (-1.71%). Workspace startup/API and isolated
  O3/no-inline palette/shoot/trajectory/API tests pass.
- PDROMS4 startup/ISR and 1,024 sprite API calls pass. Both PDROMS assembly
  diffs contain only the two removed SetSprite instructions.
- MODE7 ROM is byte-identical; specialization remains active and all motion,
  graphics, ISR, differential and guard-injection tests pass without fixture edits.
- MIX ROM is byte-identical; isolated preopt/optimized gameplay checks pass.

Artifacts: `/tmp/packed-byte-execution-13580398988327669725`,
`/tmp/ngpc-pdroms3-sprites-czy2dw4v`,
`/tmp/ngpc-mode7-group-bounds-xbu689lh`, `/tmp/ngpc-mix-validation-b15rvtwz`.
Logs: `/tmp/packed-byte-*.log`. These remain modeled timings, not a hardware
or universal no-regression guarantee. Pointer-offset folding and register/frame
allocation remain future increments; this follow-up does not implement them.