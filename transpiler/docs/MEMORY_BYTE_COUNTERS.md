# Byte memory counter fold

## ADD/SUB and live flags extension

The pass now recognizes byte ADD/SUB immediates 1..255 as well as INC/DEC 1..8.
It preserves the operation family when flags are live: byte register and memory
forms have matching flags. Small ADD/SUB use INC/DEC only when all flags are
proven overwritten; ADD/SUB change carry, INC/DEC preserve it. Thus VBInterrupt's
load/add/store before restores/RETI becomes `addb (_VBCounter),1`, not INCB:
its carry flag must be preserved until hardware SR restoration. The temporary
byte is dead because its saved register is popped before return.

Measured isolated snippets (including identical final LD/RET) in the simulator:
INC/DEC load/update/store 123 cycles / 13 bytes -> memory form 81 / 7;
ADD/SUB 130 / 14 -> memory form 84 / 8. Memory INC/DEC uses one fewer encoding
byte than memory ADD/SUB and has equal modeled base execution cost; the three
cycle difference is cartridge fetch cost. Reversing INC to ADD is not beneficial
here and would change carry. These are model estimates, not hardware timings.

8,192 assembled executions pass, now checking outgoing arithmetic flags directly
for INC/DEC/ADD/SUB counts 1 and 8 over every byte value and two initial flag
states. All byte register/count permutations and large-immediate structural cases
pass. PDROMS3/PDROMS4 rebuild/tests, full 2,703-execution correctness suite, MODE7
validation and MIX validation pass. Historical dead-flag restriction below is
superseded for same-family folds, but still required for ADD/SUB -> INC/DEC.

`foldByteMemoryCounters` replaces adjacent `LD byteReg,(symbol); INC/DEC n,byteReg;
LD (symbol),byteReg` with `INCB/DECB n,(symbol)`, for counts 1..8. The loaded byte
must be overwritten before use, and a local ordinary ALU instruction must overwrite
the changed flags before a consumer. Calls, branches, status access and unknown
instructions block the proof. Memory width stays one byte, symbol case/comments
are preserved. Literal MMIO and register/SP-relative addresses are not admitted.

PDROMS3's VBCounter sequence now becomes `incb 1, (_VBCounter)` in the rebuilt
assembly. The following XWA load kills A and the following ADD kills flags. No
game C changes are needed. The fold retains one read/write of the byte, but the
atomicity of a single RMW instruction differs from three separate instructions;
shared counters with competing interrupt writers require appropriate ownership
or synchronization, not reliance on interleaving between LD and ST.

Validation: all ordinary byte register permutations, INC/DEC counts 1..8,
negative liveness/address/flag cases, and idempotence pass. ASL and simulator
validation executes 4,096 raw/folded cases including wraparound, incoming flags,
stack/register equality and neighboring byte preservation. PDROMS3/PDROMS4
normal rebuild/tests pass. Full correctness suite passes 2,703 executions;
MODE7 and MIX validation targets pass. Logs under `/tmp/memory-counter-*` and
`/tmp/pdroms3-memory-counter-final.log`, `/tmp/pdroms4-memory-counter-final.log`.