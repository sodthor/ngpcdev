# Remaining O3 renderer stack traffic

`sim.tests.Pdroms3CodegenBench` now accepts optional `--profile output-prefix`.
It writes baseline/candidate instruction TSVs (PC, dynamic instructions, exclusive
modeled cycles, stack read/write bytes, fetched bytes) and stack-cell TSVs
(PC, byte address relative to renderer entry XSP, read/write bytes). Profile
totals must reconcile with all five existing benchmark metrics and cell totals.
These are stack accesses, not automatically SSA spills: saves, arguments and
return addresses are included. No simulator/backend/game behavior was changed.

## Measurement

ROM: `/tmp/ngpc-pdroms3-o3-inline-4v71h3ne/src/pdroms3`.
Evidence: `/tmp/pdroms3-spill-profile-_b2ge3ne` (profiles, copied ROM/map/assembly,
assembler listing, `annotated.tsv`, `analysis.txt`, `allocation.txt`, test logs).
The source assembly was assembled with a listing in a separate directory; every
executed PC resolves to an instruction in that listing. The production fixture
and previous baseline were not rebuilt or modified.

Same 36 interior states, all 1,280 sprite/color bytes match CC900:

| Mean metric | CC900 | LLVM O3 |
|---|---:|---:|
| Modeled cycles | 63,338.7 | 71,401.7 |
| Instructions | 2,930.7 | 3,188.3 |
| Stack read bytes | 584.2 | 1,210.6 |
| Stack write bytes | 701.3 | 1,204.5 |
| Fetch bytes | 7,963.3 | 8,647.0 |

LLVM exclusive attribution (mean per renderer invocation):

| Function/access category | Cycles | Stack read B | Stack write B |
|---|---:|---:|---:|
| showSprites explicit XSP memory operands | 8,978.7 | 544.2 | 332.5 |
| showSprites push/pop/call/ret traffic | 8,353.8 | 37.7 | 704.3 |
| SetSprite explicit XSP operands (arguments) | 7,461.2 | 293.4 | 0.0 |
| SetSprite push/pop/ret traffic | 3,227.6 | 335.3 | 167.7 |

Encoded XSP offsets are not immutable SSA slots: temporary argument pushes change
XSP and compacted slots can contain multiple SSA values. Do not equate an offset
histogram with a value-lifetime proof.

## Highest-confidence allocation target

The final sprite-clearing loop's `%632` i32 PHI is repeatedly spilled at XSP+4:
assembly lines 8144--8161, PC 0x35A82E for its first loop reload. Its three
reloads and edge store account for **265.0 read bytes + 88.3 write bytes** and
**2,650.0 attributed modeled instruction cycles** per mean invocation (including
the entry PHI store). That is about 40% of showSprites explicit-frame byte
traffic. Those cycles are not all removable: replacement register operations
still cost cycles/fetch bytes.

Allocation inspection of the normalized standalone showSprites IR reproduces
the 56-byte frame and reports:

* `%632`: six weighted accesses, 32 bits, stack slot `[4,4]`.
* All eight banks are occupied; seven colors are 8-bit, one is 32-bit.
* The one 32-bit bank already contains `%634 = add i32 %632, 2`; `%632` and
  `%634` interfere because the original `%632` is subsequently compared.
* `%632` has no liveness blockers in the seven narrow colors, but the current
  equal-width/cache invariant correctly forbids placing it there.

This explains why adding free-bank admission did not help this renderer.

## Next implementation recommendation

Start with a **generic bounded single-block PHI residency/address-loop strategy**
for a call-free loop like this one, or a fully proven physical-width promotion
strategy for an existing narrow color. Preserve the old PHI value through the
post-increment comparison. Do not merely remove the equal-width constraint:
previous mixed-width allocation was rejected for emitter-cache safety.

An alternative is profitable recoloring of the update value plus complete-width
alias groups; however moving `%634` alone cannot place a 32-bit value in an
8-bit fixed color. A full recoloring proposal must specify width/cache handling,
callee save widths, and interference for every original alias.

Call/argument traffic is another large category, but should remain a separate
generic call-lowering task; the profiler does not justify game-specific ABI
changes, C edits, production flag changes, or an LTO performance claim.

## Validation

From `/home/i51314/ngpc/src/transpiler`:

```sh
javac sim/tests/Pdroms3CodegenBench.java sim/tests/Pdroms3CodegenProfileTest.java
java sim.tests.Pdroms3CodegenProfileTest
```

Unit accounting, negative aggregate/cell controls and TSV serialization pass.
Actual ROM runs with and without profiling produce identical existing metric
output; identical-ROM instruction profiles are byte-identical. CC900/LLVM
profiling passes output equivalence and all profile accounting assertions.
No code-generation changes were made, so project rebuild gates were not rerun.
Hardware timing remains unverified.