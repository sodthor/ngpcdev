# PDROMS3 pointer-rebase trial

The proposed `_shootsMove` rewrite was applied **only to scratch assembly**:

```asm
lda XBC,_sh+1
exts XDE
add XBC,XDE
cpb (XBC),155
j ugt,L235
decb 1,(XBC+1)
j z,L235
```

The later `L237` reads `(XDE+5)` and `(XDE)` were changed to `(XBC+4)`
and `(XBC-1)`. The original project assembly, objects and ROMs were not changed.
The two variants use the same existing optimized objects except for scratch main.

Measured ROM size: **1,495,865 -> 1,495,861 bytes (4 bytes saved)**.
The baseline comes from reassembling current optimized main and linking current
objects; it is not claimed to match older measurements or an existing ROM.

Both ROMs pass `Pdroms3ShootTest` (power/speed, firing, cooldown, damage and scrolling
shot-render checks). A paired probe covers **112 fixtures**, with six movement calls
each, both shot types, four powers, two speeds and seven vertical boundary values.
Game RAM `0x4000..0x67ff`, XSP and saved XIZ match in every fixture. Caller-saved
registers, flags and scratch stack contents are intentionally not compared: the
proposed rewrite changes those values. This is a bounded C-level behavior check,
not a full machine-state equivalence proof.

The six-call totals are **1,693,600 -> 1,683,576 modeled clocks (-0.59%)**.
These are simulator timings, not hardware measurements.

The generic opt-in `foldCc900SiblingAddresses` implements a smaller, provable
subset: replace a temporary sibling LDA plus memory access with an available
sibling pointer and displacement. It allows conditional fallthrough exits but
rejects alternate-entry labels, pointer clobbers, unknown ops and auto-updates.
The temporary must be dead on every successor. It passes **2,048 assembled
executions**, saving **2 bytes and 8 modeled clocks** per tested replacement.
It currently finds no qualifying sites in PDROMS3 main or Xenon main because its
temporary-register liveness proof is more conservative than the C-level trial.
It is not enabled by default. Both experimental address passes are explicitly
allowed through the foreign-safe cc900 bridge, but retain their own barriers.

The full cross-branch rebase is **not yet a generic optimizer pass**. It needs a
proof that all surviving original-pointer uses are rewritten, that the rebased
pointer remains available along those paths, and that changed caller-saved values
cannot be observed by calls or returns.

Evidence: `C:\Users\I051314\AppData\Local\Temp\opencode\pdroms3-rebase-trial\`,
`pdroms3_rebase_trial.py`, and `Pdroms3RebaseBench.java`.
