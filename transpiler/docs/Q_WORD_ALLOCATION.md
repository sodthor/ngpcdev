# Late upper-word allocation and paired saves

`allocateFreeQWords` runs after the final unused-save pass. It reassigns
eligible whole-function bank-1/2 16-bit homes to unused upper halves of
ordinary/index registers: QWA/QBC/QDE/QHL/QIX/QIY/QIZ. It considers every
RWA/RBC/RDE/RHL home in banks 1 and 2, not a specific register pairing.

No runtime move copies the old bank contents. The original value must be
defined on every path before any read. Its definitions and uses are renamed
to Q directly; the banked word remains unchanged throughout execution.

This increment implements the profitable equal-stack-footprint case:

```asm
push bc             ; preserve low half
push rhl2           ; old word home
ld rhl2, wa
add wa, rhl2
pop rhl2
pop bc
```

becomes:

```asm
push xbc            ; preserve low and upper halves together
ld qbc, wa
add wa, qbc
pop xbc
```

The save footprint is still four bytes; frame and argument offsets and
flag-producing SP adjustments are unchanged. For GP pairs the save/restore
code shrinks from eight bytes to two, and modeled cycles from 96 to 46.
Q accesses themselves are not cheaper than banked word accesses. The win
comes from combining saves/restores. Without an existing low-word save, a
standalone Q save is not cheaper, so this pass deliberately does not apply.

## Safety scope

- Mirrored prologue/epilogue and optional fixed ADD/DEC/INC frame required.
- Leaf functions only: calls, traps, bank/status changes, unknown operations
  and nested stack contexts block reassignment.
- Every upper physical lane must be untouched throughout the body, including
  implicit multiply/divide wide destinations. Full-width ordinary writes or
  Q aliases block use of that upper half.
- A banked candidate may have only legal word register/immediate LD,
  ordinary-word ALU-source, and word INC/DEC uses. Byte aliases, address uses,
  memory-to-Q forms, two-R operand forms and unsupported destinations block it.
- CFG definition-before-read is mandatory. External local-label entry,
  saved-slot/return-address access and overlapping frame accesses block it.
- Multiple disjoint Q homes can be selected in one function. Generic Q
  analyses remain barriers; the isolated alias map does not enable unrelated
  optimizer rules or change initial LLVM register allocation.

## Validation

From `/home/i51314/ngpc/src/transpiler`:

```sh
javac AsmOptimizer.java AsmOptimizerQAllocation.java AsmOptimizerQAllocationTest.java
java AsmOptimizerQAllocationTest --assemble
java AsmOptimizerGenericTest
java Ir2Tlcs900CorrectnessTest
```

8,016 checks include 7,168 assembled executions over all seven Q destinations
and eight banked source homes. All allowed instruction families are assembled
and executed. Comparisons include every register bank, index/SP/status and
live memory, exact six-byte encoding savings and 50 modeled cycles for the
tested GP/index paired-save forms. Negative tests cover byte aliases, full
register conflicts, calls/status, incoming old-bank contents and definition
bypass. Case-insensitive renaming, unchanged frame offsets and multiple Q
homes are also tested.

Applying only the pass to saved project assembly finds one combined pair in
PDROMS3 `_loadCommon`, four across PDROMS4 `_level3D`, `_matrix3D` and
`_rotateLeft`, and one in MIX `_dynamate_print`. MODE7 has no eligible match.
Baselines: `/tmp/ngpc-q-allocation-baseline/`; logs `/tmp/q-allocation-*.log`.
Compiler flags and game C are unchanged. Hardware timing is unverified.

PDROMS3 `_loadCommon` reassigns RDE1 to QIX, combining PUSH IX and PUSH RDE1
into PUSH XIX (and the matching POP). Direct same-input ROM comparisons pass
for 128 randomized initial register states (256 executions), all saved lanes,
indices/SP and live RAM with caller scratch/status normalized. Mean modeled
cycles: 43,257 -> 43,207 (50 cycles saved per call). Workspace and isolated O3
gameplay/sprite suites pass; SetSprite remains 18 instructions / 482 cycles.
All 2,709 assembled compiler executions pass. MODE7 motion/group/interrupt
checks pass with the specialization intact.
PDROMS4 startup/ISR and MIX preopt/optimized gameplay checks pass. Same-state
PDROMS3 renderer is unchanged at 93,434.1 modeled cycles. ROM savings against
saved inputs: PDROMS3 6 bytes, PDROMS4 24 bytes, MIX 6 bytes; MODE7 ROM is
byte-identical. SAMPLE_2/bomberman build dependencies were updated, but those
projects were not included in this increment's runtime validation.
## Byte lanes and stack-slot promotion (`allocateFreeQLanes`)

`AsmPatterns.registerBytes` models all 7 Q-words (`qwa qbc qde qhl qix qiy qiz`) and all 14 Q-byte lanes:
the 8 GP byte lanes (`qw qa qb qc qd qe qh ql`) and the 6 index byte lanes (`qixh qixl qiyh qiyl qizh qizl`,
TLCS-900 register-file addresses `0xF2..0xFB`). Every lane-tracking pass, `dataflowInstruction`,
`foldLoadIntoImmediateCompare`, `foldPushRegistersAndStack` (`push q<pair>`), and `AsmOptimizerCalleeSummaries`
sees all of them consistently.

`allocateFreeQLanes` runs late (after `promoteShortByteTempToW` and the other scratch-register promotions,
followed by `foldLoadIntoImmediateCompare[q-lanes]`, `removeUnusedRegisterSaves[late]`, and
`compactPrivateLeafFrames[final]`). It handles both leaf and non-leaf functions (using callee-preservation
summaries for callee-saved hosts `qbc..qiz`, and leaf-only zero-cost caller-saved hosts `qwa`/`qhl` when
`; function-abi: ... clobbers=xwa,xhl` permits) in two phases:

1. **Private stack spill slot promotion (`(xsp+N)` → Q):** moves hot, unescaped, write-before-read private
   stack slots into free Q hosts — packing pairs of 1-byte slots into high/low Q bytes and mapping 2-byte /
   mixed 16+8-bit slots onto Q-word + low/high Q-byte. Measured simulator cost: `(xsp+N)` is 29–39 cycles vs
   17–27 cycles for a Q register (−12 to −16 cycles on every access), against +8 cycles once for growing
   `push pair` → `push xpair` (or 0 cycles for `CALLER_FREE` / `ALREADY_X`). `incw/decw (xsp+N)` is kept on
   the stack because 16-bit memory inc/dec sets flags whereas 16-bit register inc/dec does not.
2. **Banked home reassignment (`rwa1..rhl2` + byte aliases → Q):** absorbs remaining banked word/byte homes
   (including `cp home, imm`, `alu home, imm`, index Q-byte hosts, and word-defined/byte-read homes via
   per-lane CFG definition proof) to eliminate `push/pop rwa1` (−6 bytes, −50 to −58 cycles per call).

### Results (all 5 LLVM projects rebuilt from `.ll`)

- **PDROMS3:** ROM −88 B (`1,423,725 → 1,423,637`), Q-insns `5 → 272` (`171` Q-byte); `showSprites` −3.60%
  (`Pdroms3SpriteBench`, 36 states; −6.98% over 40 random seeds), `enemiesMove` −1.88% (`3000` random cases) /
  −1.49% (`18` scenarios), `playerMove` −2.87%, `bonusMove` −2.42%, `shootsMove` −1.73%; `PdromsBuildTest` PASS.
- **Xenon:** ROM −911 B (`388,391 → 387,480`), Q-insns `47 → 1,950` (`1,153` Q-byte, `53` `push q*`);
  `XenonBench` (600 matched gameplay frames, 0 VRAM/pixel/DMA diffs): −1.80% total active cycles (−1.85M cy),
  −2.00% p95, `ship_probe_cells` −8.06%, `enemies_update` −6.56%, `SetSpriteEx` −4.91%, `mapobj_rates_update`
  −1.59%; 60 Hz real-time (30 s): +0.90% achieved FPS (`25.90 → 26.13 fps`).
- **Bomberman:** ROM −112 B, Q-insns `28 → 342` (`240` Q-byte); `loadGfx` −5.13%, `setMainSprite` −4.87%,
  `setSprite` −4.21%, `isFree` −3.38%, `moveChar` −2.56%.
- **MIX:** ROM −158 B, Q-insns `9 → 200` (`136` Q-byte); `dm_step` −10.95%, `gems_showBoard` −6.02%, `tele`
  −3.50%, `dynamate_update` −2.42%.
- **MODE7:** 0 remaining candidates (unchanged).
