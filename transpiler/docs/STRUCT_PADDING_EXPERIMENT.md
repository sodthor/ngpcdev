# PDROMS3 isolated struct-padding experiment

## On-demand build switch

```sh
make -C /home/i51314/ngpc/src/pdroms3 -f makefile.llvm \
  STRUCT_PADDING=true STRUCT_PADDING_MAX_SIZE=16 STRUCT_PADDING_MAX_BYTES=7
```

`STRUCT_PADDING` defaults to `false`. `STRUCT_PADDING_MAX_SIZE` defaults to 16
and caps the **resulting record size**, not the number of bytes added.
`STRUCT_PADDING_MAX_BYTES` defaults to 7 and caps **additional trailing bytes
per record**. Eligible records round upward to 2, 4, 8 or 16 bytes. A record
exceeding either limit stays unchanged. Maximum size accepts 1–16; maximum
additional bytes accepts 0–15. For example, max-size 8 or max-bytes 2 pads only
SHOOT; max-bytes 0 pads neither. Disable with `STRUCT_PADDING=false`.

This opt-in source policy applies only to the private SHOOT and ENEMY structs
in PDROMS3. It does not automatically pad ENTITY, shared interfaces, asset
structures or other games. The original CC900 makefile remains unchanged.
Direct compilation can use `-DNGPC_STRUCT_PADDING=1` with
`-DNGPC_STRUCT_PADDING_MAX_SIZE=16 -DNGPC_STRUCT_PADDING_MAX_BYTES=7`.

The Clang flag stamp records enabled padding options, so toggling padding or
changing active limits rebuilds IR, assembly and the ROM. The LLVM build inserts
explicit stride metadata before assembler END; tests automatically seed and
read the correct layout. Compile-time assertions preserve existing field
offsets. Disabled builds retain original record layouts.

Validation of the real Make switch: `/tmp/padding-switch-z4gtag1o` (enabled,
disabled and no-inline gameplay builds, layout-normalized comparisons and a
same-workspace toggle back to disabled). Boundary configurations are compiled
against the actual main.c by `python3 -m unittest test_struct_padding_config`.
The production rebuild `/tmp/padding-word-production.log` leaves padding off
and passes startup/ISR and backward-scroll checks with zero assembler errors
or warnings. See SMALL_BLOCK_COPIES.md for the additional word-copy change.

Runner: `../validate_pdroms3_padding.py`. It copies the project into a temporary
workspace and explicitly adds two trailing bytes to SHOOT and/or six trailing
bytes to ENEMY in that copy only. ENTITY, BONUS, EXPL and field offsets remain
unchanged. Compile-time assertions verify SHOOT/ENEMY sizes and ENEMY idx/wait
offsets. This is a source-layout experiment, not backend ABI rewriting.

Four layouts were compiled using current production O3/SetSprite-inline options
and small block copies. Baseline and candidates were freshly translated and
directly assembled with jump shortening. No Make regeneration was used during
comparison. A second four-layout run used `-fno-inline` to retain gameplay APIs.

Evidence:

* `/tmp/pdroms3-padding-ozvaubjg` — production-option A/B measurements.
* `/tmp/pdroms3-padding-zgezeisc` — no-inline gameplay and differential gates.

## Modeled performance

Five enemies, twelve shots per bank (24 shots total):

| Metric | Baseline 6/10 | SHOOT 8 only | ENEMY 16 only | Both 8/16 |
| --- | ---: | ---: | ---: | ---: |
| shootsMove cycles | 117,377 | 110,347 | 114,677 | 107,647 |
| enemiesMove cycles | 14,514 | 14,514 | 14,064 | 14,064 |
| showSprites cycles | 97,053 | 95,983 | 96,838 | 95,808 |
| Three-stage sum | 228,944 | 220,844 | 225,579 | 217,519 |
| Sum change | — | -3.54% | -1.47% | **-4.99%** |
| Full work including player/bonus/scroll/VBL | 238,111 | 230,021 | 234,756 | 226,666 |

Both padded: projectile movement -8.29%, enemy movement -3.10%, renderer -1.28%.
At four enemies/twelve shots: 216,767 → 205,947 three-stage cycles (-4.99%).

The full-frame probe still takes three VBL intervals at five enemies/twelve
shots. Lower work cost increases waiting time; it does **not** demonstrate an
FPS improvement for that workload. The probe models periodic VBL dispatch and
a NOP wait, not the exact game's polling instruction stream or hardware.

At eight enemies/sixteen shots per bank, however, both padded layouts cross a
modeled threshold: work 310,494 → 292,311 cycles and total including wait
411,403 → 308,916 cycles (four VBL intervals → three). This is a promising
specific stress-case result, not a hardware FPS claim.

| Metric | Baseline | SHOOT 8 | ENEMY 16 | Both |
| --- | ---: | ---: | ---: | ---: |
| 36-state mean renderer cycles | 54,468.5 | 54,288.5 | 54,323.1 | 54,142.3 |
| Mean renderer change | — | -0.33% | -0.27% | -0.60% |
| Compaction-case total cycles | 3,533,312 | 3,533,312 | 3,545,600 | 3,545,600 |
| Compaction change | — | 0% | +0.35% | +0.35% |
| ROM bytes | 1,430,046 | 1,429,698 | 1,429,992 | 1,429,644 |
| Additional array RAM | — | 64 | 96 | 160 |

SHOOT sh[2][16]: 192 → 256 bytes. ENEMY enmy[16]: 160 → 256 bytes.
Code savings outweigh the RAM increase in ROM size, but RAM is a separate cost.
ENEMY compaction transfers six extra padding bytes per record. Padding is not
universally faster and does not fix the remaining CC900 enemy-movement gap.

## Validation and layout-aware test changes

Each candidate passes 36 renderer states/all 1,280 sprite/color bytes, 60 load
stage comparisons, 120 full-frame stage comparisons, and 352 compaction oracle
cases. All four no-inline layouts pass startup/ISR, palette, border, shooting,
trajectory, sprite-emission and all 64 backward-scroll oracle cases.

Test-only map symbols `_TEST_SHOOT_STRIDE` and `_TEST_ENEMY_STRIDE` carry explicit
fixture strides. Unannotated maps retain 6/10 defaults; invalid sizes are rejected
by Pdroms3TestLayoutTest. Memory snapshots compare the original six/ten semantic
bytes of each record, not padding or relocated absolute global addresses.
Cross-layout compaction mode is explicit (`-Dngpc.compareStructLayouts=true`):
it retains independent record/count and caller register/SR/stack checks, but
compares normalized records/counters and sprite output rather than full absolute
non-stack RAM. Same-layout tests retain the stronger full-RAM differential.

During the original experiment, production source, compiler flags and ROM were left unchanged. These validated
candidate ROMs are available in the evidence directories for separate evaluation;
no padding was silently enabled. The later build switch remains off by default.
Hardware timing/exhaustive gameplay remain open.

```sh
python3 /home/i51314/ngpc/src/transpiler/validate_pdroms3_padding.py
python3 /home/i51314/ngpc/src/transpiler/validate_pdroms3_padding.py --no-inline
```