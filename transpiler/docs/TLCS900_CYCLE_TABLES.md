# TLCS-900/H instruction and addressing cycle tables

> **Superseded (2026-12-17).** The additive model described below (3 clocks per fetched
> cartridge byte, 4 per data access, 10 per display write, flat states) was replaced by
> the ngpcraft C++ core's event-driven bus model. See `SIMULATOR_TIMING.md`. This file is
> kept for its Toshiba/inventory background only; its charge-site appendix is obsolete.

## Scope and reliability

Target: TLCS-900/H, NGPC TMP93C141, maximum mode. These values do **not** apply
automatically to TLCS-900/H1, H2 or other family members.

Two timing domains are kept separate:

1. **Official hardware:** Toshiba execution-state counts, bus timing, instruction
   queue/prefetch and configured waits. **Not verified here:** the available local
   scanned instruction-detail PDFs do not supply an independently verified complete
   timing matrix. `NV` below means not verified, not zero or unsupported.
2. **Current Java simulator:** exact implemented timing charges in `sim/Cpu.java`,
   `sim/Memory.java` and `sim/NgpcTiming.java`. These are modeled costs, not measured
   hardware timings. Some instruction implementations are incomplete or approximate.

This document deliberately does not invent official values from emulator constants.
It provides a complete inventory of the simulator's timing-charge sites in the
appendix, including fallback and legacy paths. Family tables are a readable summary,
not a promise that every combination of operands is implemented or encodable.

Sources (absolute WSL paths):

- `ngpc/docs/e_900h_chap3_cpu_3.pdf`
- `ngpc/docs/e_900h_chap3_cpu_4.pdf`
- `ngpc/docs/e_900h_chap3_cpu_5.pdf`
- `ngpc/src/transpiler/sim/Cpu.java`
- `ngpc/src/transpiler/sim/Memory.java`
- `ngpc/src/transpiler/sim/NgpcTiming.java`

**Do not use** `ngpc/docs/tlcs900h_cpu_reference.md` sections 10–11
as an official timing oracle. They contain “typical” values and state/clock claims
that disagree with the current simulator. No existing documentation was changed.

## 1. Units and total simulator cost

`S` = internal charge units accumulated by the decoder (called states in the code).
`Cbase = 2 × S` = simulator CPU clocks before memory charges.
`B` = bytes actually fetched by the executed decoder, not a guessed mnemonic length.
The configured clock is 6,144,000 Hz; one modeled clock is approximately 162.760 ns.

For an ordinary instruction executed from cartridge:

```text
Ctotal = 2*S + 3*B + 4*D + 10*V
```

- `D`: charged RAM/cartridge data-access API calls, including stack accesses.
- `V`: charged display writes during active display; zero during VBlank.
- A word/dword read or write is usually one charged data-access API call, not one
  charge per byte. Do not infer D from the byte width alone.
- Prefetch overlap, bus alignment and real hardware wait-state configuration are
  not represented by this additive formula.
- Block transfers suppress their internal data/display charges; use section 5.
- CPU halted: subsequent `step()` calls return without advancing cycles.

### Memory-region charges

| Access | Current simulator added clocks | Official hardware |
| --- | ---: | --- |
| Cartridge instruction fetch | 3 per fetched byte | NV; bus/prefetch dependent |
| BIOS instruction fetch | 0 | NV |
| RAM instruction fetch | 0 | NV |
| RAM data access, executing from cartridge | 4 per charged API access | NV |
| Cartridge data access, executing from cartridge | 4; extra CART_DATA_WAIT = 0 | NV |
| BIOS data access | 0 | NV |
| I/O / unmapped / display read | 0 additional ordinary data wait | NV |
| Display write, 0x8000–0xBFFF, active display | 10 per charged write | NV |
| Display write during VBlank | 0 display wait | NV |
| Ordinary RAM/cart data access, not executing from cartridge | 0 | NV |

Display waits can apply even outside cartridge execution. Word/dword display writes
must follow the actual Memory implementation's suppression rules, not byte-count
multiplication. Timing samples VBlank at instruction start.

## 2. Addressing modes

The current `ea()` decoder adds **no explicit execution-state penalty** for an
addressing mode. Its cost difference is primarily extra fetched address bytes.
These byte counts describe the memory-prefix path, excluding immediates and any
special instruction-specific additional bytes.

| Address form | Address bytes after prefix | Prefix + address + subopcode bytes | Added cart fetch clocks | Official mode timing |
| --- | ---: | ---: | ---: | --- |
| `(Xr)` ordinary indirect | 0 | 2 | 6 | NV |
| `(Xr + signed d8)` | 1 | 3 | 9 | NV |
| Absolute `(n8)` | 1 | 3 | 9 | NV |
| Absolute `(n16)` | 2 | 4 | 12 | NV |
| Absolute `(n24)` | 3 | 5 | 15 | NV |
| Extended `(Xr + signed d16)` | selector + 2 = 3 | 5 | 15 | NV |
| `(Xbase + byte index)` | selector + base code + index code = 3 | 5 | 15 | NV |
| `(Xbase + word index)` | selector + base code + index code = 3 | 5 | 15 | NV |
| Predecrement `(-Xr)` | 1 register/stride selector | 3 | 9 | NV |
| Postincrement `(Xr+)` | 1 register/stride selector | 3 | 9 | NV |
| Ordinary register-prefix operand | no register-file address byte | usually 2 before immediates | usually 6 | NV |
| Explicit register-file operand, including absolute banks/Q/index lanes | 1 register-file address byte | usually 3 before immediates | usually 9 | NV |
| PC-relative d8 | one displacement byte | JR = 2 | 6 | NV |
| PC-relative d16 | two displacement bytes | JRL/CALR = 3; LDAR = 4 | 9 / 12 | NV |

`Xr` may be XWA/XBC/XDE/XHL/XIX/XIY/XIZ/XSP where the encoding supports it.
Index values are zero-extended in the simulator. Pre/post stride comes from the
selector (1, 2, 4), not automatically from the operation's memory width.
Unknown extended selectors fall back to XHL with stream rewind; this is a decoder
fallback, **not a valid addressing type to use in generated assembly**.

## 3. Data transfer and ordinary arithmetic

All hardware columns remain NV. S/Cbase exclude instruction-fetch and data waits.
`r` is an ordinary register; `Rfile` denotes the explicit register-file prefix.

| Instruction/form | Simulator S | Cbase | Width / implementation notes | Official states |
| --- | ---: | ---: | --- | --- |
| LD r8, immediate | 6 | 12 | Standalone, B=2 | NV |
| LD r16, immediate | 8 | 16 | Standalone, B=3 | NV |
| LD r32, immediate | 12 | 24 | Standalone, B=5 | NV |
| LD r, quick immediate 0–7 | 4 | 8 | Register prefix, B=2 | NV |
| LD ordinary register, register | 4 | 8 | B=2 | NV |
| LD Rfile ↔ ordinary register | 4 | 8 | B=3; supported forms depend on prefix branch | NV |
| LD Rfile, immediate | 4 | 8 | B=3+operand width on implemented Rfile path | NV |
| LD r32, immediate, legacy register subopcode 03 | 8 | 16 | B=6; distinguish from standalone LD | NV |
| LD r, (mem) | 8 | 16 | Source-memory group; widths 8/16/32 | NV |
| LD (mem), r8/r16 | 8 | 16 | Destination-memory group | NV |
| LD (mem), r32 | 10 | 20 | Destination-memory group | NV |
| LD (mem), immediate8 | 8 | 16 | Add one immediate fetch byte | NV |
| LDW (mem), immediate16 | 10 | 20 | Add two immediate fetch bytes | NV |
| LDA r16/r32, address | 8 | 16 | Address computation only; no data load | NV |
| LDAR r32, PC+d16 | 8 | 16 | NORMAL prefix; B=4 | NV |
| ADD/ADC/SUB/SBC/AND/XOR/OR/CP r,r | 4 | 8 | Flat across implemented operand sizes | NV |
| Same ALU family r, immediate | 6 | 12 | Ordinary/Rfile branches differ in valid encodings | NV |
| CP r, quick immediate 0–7 | 4 | 8 | No immediate byte follows | NV |
| Same ALU family r,(mem) | 10 | 20 | One data read | NV |
| Same ALU family (mem),r | 10 | 20 | Read+write, except CP read only | NV |
| Same ALU family (mem),immediate | 8 | 16 | Width-sized immediate; CP does not write | NV |
| INC/DEC 1–8,r | 4 | 8 | Byte sets flags except C; word/long flag-neutral | NV |
| INC/DEC 1–8,(mem) | 8 | 16 | Read+write | NV |
| NEG/CPL r | 4 | 8 | Implemented register forms | NV |
| EXTZ/EXTS r | 4 | 8 | Flag-neutral; NORMAL special forms are no-op placeholders | NV |
| DAA A | 4 | 8 | Ordinary or NORMAL path | NV |
| SWAP, legacy register form | 6 | 12 | Width-dependent byte/nibble/half exchange | NV |
| EX (mem),r | 8 | 16 | Memory read+write | NV |
| MUL/MULS register source | 14 | 28 | Double-width result; operand-dependent hardware cost not modeled | NV |
| MUL/MULS immediate source | 14 | 28 | Prefix operand width determines immediate width | NV |
| DIV/DIVS register/immediate source | 18 | 36 | Divide-by-zero/overflow still flat model | NV |

Register-file-direct support is not equivalent to ordinary-register support:
consult the appendix for the separate index/SP and GP-bank branches. An assembler
may reject an arithmetic operand even when a similarly named LD form is valid.

### Worked current-model totals (cartridge code, RAM operand)

| Example | S | Fetch B | Data D | Total modeled clocks |
| --- | ---: | ---: | ---: | ---: |
| LD ordinary r,r (2-byte encoding) | 4 | 2 | 0 | 14 |
| LD ordinary r,Rfile (3-byte encoding) | 4 | 3 | 0 | 17 |
| LD r32, immediate32 standalone | 12 | 5 | 0 | 39 |
| LD r32,(XHL) | 8 | 2 | 1 | 26 |
| LD r32,(XSP+d8) | 8 | 3 | 1 | 29 |
| LD r32,(absolute n24) | 8 | 5 | 1 | 35 |
| LD (XHL),r32 | 10 | 2 | 1 | 30 |
| ADD r16,(XHL) | 10 | 2 | 1 | 30 |
| ADD (XHL),r16 | 10 | 2 | 2 | 34 |
| CP (XHL),r16 | 10 | 2 | 1 | 30 |

These explain the 29-clock private-pointer reload saving in movement benchmarks.
An immediate/displacement can select a shorter encoding, so use actual bytes.

## 4. Shifts, rotates, bit and carry operations

| Family/form | Simulator S | Cbase | Notes | Official states |
| --- | ---: | ---: | --- | --- |
| RLC/RRC/RL/RR/SLA/SRA/SLL/SRL immediate count,r | 4 | 8 | Flat for all counts; count nibble 0 means 16 | NV |
| Same family A-count,r | 4 | 8 | No immediate-count byte; flat count estimate | NV |
| Same family (mem), count 1 | 8 | 16 | Read+write | NV |
| RLD/RRD A,(mem) | 12 | 24 | Byte read+write | NV |
| RES/SET/CHG/BIT immediate bit,r | 4 | 8 | Bit-number byte follows register prefix | NV |
| TSET / extended register bit paths | 4 | 8 | Several extended bit opcodes approximate BIT; see appendix | NV |
| RES/SET/CHG/TSET bit,(mem) | 8 | 16 | Read+write | NV |
| BIT bit,(mem) | 8 | 16 | Read only | NV |
| ANDCF/ORCF/XORCF/LDCF bit-or-A,(mem) | 6 | 12 | Read only | NV |
| STCF bit-or-A,(mem) | 6 | 12 | Read+write | NV |
| SCC cc,r | 6 | 12 | Writes Boolean 0/1; Rfile cases vary, see appendix | NV |
| RCF/SCF/CCF/ZCF | 4 | 8 | Standalone B=1 | NV |

Do not use the flat simulator shift cost as evidence that hardware shifts by 1
and 16 take equal time. Nor do legacy decoder cases prove opcode validity:
earlier arithmetic cases can shadow later legacy bit/shift cases.

## 5. Stack, control flow and block operations

| Instruction/form | Simulator S | Cbase | Notes | Official states |
| --- | ---: | ---: | --- | --- |
| PUSH/POP ordinary word register | 6 | 12 | Compact B=1; one stack API access | NV |
| PUSH/POP ordinary long register | 8 | 16 | Compact B=1; one stack API access | NV |
| PUSH/POP byte register | 8 | 16 | Register prefix 04/05; simulator rounds stack access to a word | NV |
| PUSH immediate8 | 6 | 12 | B=2; simulator pushes a zero-extended word | NV |
| PUSHW immediate16 | 8 | 16 | B=3; word stack access | NV |
| PUSH/POP SR | 8 | 16 | B=1 | NV |
| PUSH A/AF standalone 16h | 6 | 12 | Word push; distinguish ordinary byte PUSH | NV |
| POP F standalone 19h | 6 | 12 | Byte pop | NV |
| PUSH (mem) | 8 | 16 | Memory read plus stack write; byte stack operation rounds to word | NV |
| POP/POPW (mem) destination group | 8 | 16 | Implemented as word pop/write | NV |
| Legacy register-prefix PUSH/POP 1A/1B | 6 | 12 | Uses 32-bit stack helper regardless of prefix width | NV |
| JP immediate16/24 | 8 | 16 | B=3/4 | NV |
| JP (XSP) standalone | 6 | 12 | B=1 | NV |
| JP cc,address memory-prefix path | 8 | 16 | Same base for taken/not taken; no target-data dereference | NV |
| JP via legacy register path | 6 | 12 | Register branch | NV |
| JR cc,d8 | taken 8 / not 4 | 16 / 8 | B=2; total 22/14 cart clocks | NV |
| JRL cc,d16 | taken 10 / not 6 | 20 / 12 | B=3; total 29/21 cart clocks | NV |
| DJNZ r,d8 | taken 11 / not 7 | 22 / 14 | B=3 ordinary prefix; total 31/23 | NV |
| CALL immediate16/24 | 14 | 28 | B=3/4 plus four-byte return-address stack write | NV |
| CALR d16 | 14 | 28 | B=3 plus return stack write | NV |
| CALL cc,address memory-prefix path | 12 | 24 | Same base taken/not; stack write only when taken | NV |
| CALL legacy register path | 12 | 24 | Check decoder reachability; 1C overlaps DJNZ earlier | NV |
| RET unconditional | 12 | 24 | B=1 plus return-address stack read | NV |
| RET cc, B0-prefix form | 10 | 20 | Same base taken/not; stack read only when taken | NV |
| RETD d16 | 12 | 24 | B=3; return pop plus SP adjustment | NV |
| RETI | 12 | 24 | PC pop plus SR word pop | NV |
| LDI/LDD byte/word, one transfer | 10 | 20 | Internal data/display costs suppressed | NV |
| LDIR/LDDR byte/word, N transfers | 10 + 14*N | 20 + 28*N | Add fetched bytes only; word count is words | NV |
| SWI n | 16 | 32 | Handler callbacks can add separately modeled accesses | NV |
| NOP / HALT / MIN | 4 | 8 | HALT stops subsequent steps; MIN ignored | NV |
| EI n / DI | 8 | 16 | B=2; interrupt-mask semantics are limited | NV |
| LDF immediate | 4 | 8 | B=2; sets register bank in this simulator | NV |
| INCF/DECF | 4 | 8 | B=1; switches current bank | NV |
| EX F,F' standalone | 4 | 8 | No-op placeholder; no shadow flags | NV |

Block N is the number actually transferred. Repeated form with initial BC=0
executes until 16-bit count wraps back to zero (65,536 transfers), not zero work.
The code's 10+14*N charge is **not an official hardware transfer formula**.
Example ordinary two-byte LDIRW: `26 + 28*N` cart clocks in this model.

## 6. Hardware instruction inventory and simulator gaps

The following complete mnemonic-family inventory includes forms not fully
implemented in Java. B/W/L are width suffixes where supported by the ISA, not
independent timings. A hardware `NV` entry must never be interpreted as a measured
simulator value or permission to emit an invalid size/address combination.

| Families | Current simulator coverage | Official timing |
| --- | --- | --- |
| LD/LDB/LDW/LDL, LDA, LDAR | Main forms summarized above | NV |
| LDC, LDX | No verified complete implementation/timing in this audit | NV |
| PUSH, POP | Main forms above; special/legacy caveats apply | NV |
| EX | Memory/register form implemented; EX F,F' placeholder; other forms incomplete | NV |
| MIRR | No verified complete implementation/timing | NV |
| LDI, LDIR, LDD, LDDR (byte/word suffixes) | Transfer loop implemented | NV |
| CPI, CPIR, CPD, CPDR | Not implemented by the inspected memory dispatch | NV |
| ADD, ADC, SUB, SBC, CP | Main register/memory forms | NV |
| INC, DEC, NEG, CPL | Main forms above | NV |
| MUL, MULS, DIV, DIVS | Flat estimates; operand validity depends on decoder | NV |
| MULA | No verified complete implementation/timing | NV |
| MINC1/2/4, MDEC1/2/4 | No verified complete implementation/timing | NV |
| EXTZ, EXTS, DAA | Main forms; special NORMAL extension placeholders | NV |
| PAA | No verified complete implementation/timing | NV |
| AND, OR, XOR | Main register/memory forms | NV |
| BIT, RES, SET, CHG, TSET | Main forms; register extended-bit approximations | NV |
| BS1F, BS1B | No verified complete implementation/timing | NV |
| STCF, LDCF, ANDCF, ORCF, XORCF | Memory forms; register extended forms incomplete | NV |
| RCF, SCF, CCF, ZCF | Standalone implemented | NV |
| RLC, RRC, RL, RR, SLA, SRA, SLL, SRL | Flat register count model / one-bit memory model | NV |
| RLD, RRD | Byte memory implementation | NV |
| JP, JR, JRL, CALL, CALR, DJNZ | Main forms above | NV |
| RET, RETD, RETI | Main forms above | NV |
| NOP, HALT, DI, EI, SWI | Limited system/interrupt modeling | NV |
| LDF, INCF, DECF | Bank operations implemented | NV |
| LINK, UNLK | No verified complete implementation/timing | NV |
| MAX / NORMAL / MIN mode controls | Simulator assumes MAX; NORMAL is a decoder prefix; MIN ignored | NV |

Unknown ordinary opcodes usually raise CpuException. Unknown NORMAL subopcodes
can act as a 4-S no-op. These fallback behaviors do not constitute instruction
support. Decoder execution order is authoritative when cases overlap.

## 7. Official hardware timing completion requirements

To fill NV entries responsibly, obtain Toshiba's **instruction execution-state
list and addressing-mode timing notes** for the exact TLCS-900/H core. Verify:

- byte/word/long and ordinary/extended-register variants;
- each legal source/destination addressing combination;
- taken/not-taken branch paths and call/return mode;
- variable shift counts, multiply/divide cases and block final-iteration costs;
- instruction prefetch/bus width, aligned/unaligned access, RAM/ROM waits;
- TMP93C141 system-clock definition and conversion to CPU clocks.

An emulator timing array or the local “typical states” summary is secondary
evidence, not an official replacement. This report's official portion remains
explicitly incomplete until those values are verified.

## 8. Source timing-charge audit

The automatically extracted table below includes every explicit `cycles +=`
charge in the current Cpu.java. It is an audit of **code**, not a list of valid
hardware instructions. Context may include shadowed, legacy and fallback cases.
Use the source line, enclosing method and execution order to disambiguate.
| Cpu.java line | Method | Added S expression | Source context |
| --- | --- | --- | --- |
| 363 | execRegOp | (v!=0)?11:7 | cycles += (v!=0)?11:7; |
| 368 | execRegOp | 4 | if(op2>=0xA8&&op2<=0xAF){ writeReg(r,op2-0xA8,sz); cycles+=4; return; } |
| 371 | execRegOp | 4 | if(op2>=0x88&&op2<=0x8F){ writeReg(op2-0x88, readReg(r,sz), sz); cycles+=4; return; } |
| 378 | execRegOp | 4 | if(op2>=0xD8&&op2<=0xDF){ int v=readReg(r,sz); int n=op2-0xD8; subFlags(v, n, (v-n)&mask(sz), sz); cycles+=4; return; } |
| 387 | execRegOp | 6 | cycles += 6; return; |
| 418 | execRegOp | 4 | cycles += 4; return; |
| 426 | execRegOp | 6 | cycles+=6; return; |
| 438 | execRegOp | 4 | if(sz==1){ boolean c=reg.flagC(); addFlags(v,n,res,sz); reg.setFlagC(c); } cycles+=4; return; } |
| 441 | execRegOp | 4 | if(sz==1){ boolean c=reg.flagC(); subFlags(v,n,res,sz); reg.setFlagC(c); } cycles+=4; return; } |
| 448 | execRegOp | 4 | writeReg(r, res, sz); cycles+=4; return; |
| 450 | execRegOp | 4 | if(op2>=0xC0&&op2<=0xC7){ int n=(fetch8()&0x0F); if(n==0)n=16; writeReg(r, doShift(op2-0xC0, readReg(r,sz), n, sz), sz); cycles+=4; return; } |
| 461 | execRegOp | 4 | cycles+=4; return; |
| 466 | execRegOp | 4 | if(op2==0x3F){ cycles+=4; return; } |
| 470 | execRegOp | 4 | cycles+=4; return; |
| 482 | execRegOp | 4 | cycles+=4; return; |
| 486 | execRegOp | 6 | if(op2>=0x70&&op2<=0x7F){ writeReg(r,cc(op2-0x70)?1:0,sz); cycles+=6; return; } |
| 501 | execRegOp | 14 | writeReg(r,(int)(res&mask(rsz)),rsz); cycles+=14; return; |
| 506 | execRegOp | 18 | execDiv(r, b, sz, signed); cycles+=18; return; |
| 511 | execRegOp | 8 | if(op2==0x03){ writeReg(r, fetch32(), 4); cycles+=8; return; } |
| 522 | execRegOp | 4 | if(op2==0x12){ int hsz=sz/2; int v=readReg(r,sz)&mask(hsz); writeReg(r,v,sz); cycles+=4; return; } // EXTZ |
| 524 | execRegOp | 4 | if(op2==0x13){ int hsz=sz/2; int v=readReg(r,sz)&mask(hsz); int sv=(v<<((32-hsz*8)))>>(32-hsz*8); writeReg(r,sv&mask(sz),sz); cycles+=4; return; } // EXTS |
| 525 | execRegOp | 4 | if(op2==0x07){ int v=readReg(r,sz); int res=(-v)&mask(sz); writeReg(r,res,sz); subFlags(0,v,res,sz); cycles+=4; return; } // NEG |
| 526 | execRegOp | 4 | if(op2==0x06){ writeReg(r,(~readReg(r,sz))&mask(sz),sz); reg.setFlagH(true); reg.setFlagN(true); cycles+=4; return; } // CPL |
| 529 | execRegOp | 6 | if(op2==0x1A){ push32(readReg(r,sz)); cycles+=6; return; } |
| 530 | execRegOp | 6 | if(op2==0x1B){ writeReg(r,pop32(),sz); cycles+=6; return; } |
| 533 | execRegOp | 6 | if(op2==0x18){ reg.setPC(readReg(r,sz)&0xFFFFFF); cycles+=6; return; } |
| 534 | execRegOp | 12 | if(op2==0x1C){ pushPC(); reg.setPC(readReg(r,sz)&0xFFFFFF); cycles+=12; return; } |
| 537 | execRegOp | 8 | if(op2==0x16){ int pfx2=fetch8(); writeReg(r,ea(pfx2),sz); cycles+=8; return; } |
| 543 | execRegOp | 6 | writeReg(r,res,sz); cycles+=6; return; |
| 567 | execRegOp | 14 | writeReg(d,(int)(res&mask(rsz)),rsz); cycles+=14; return; |
| 576 | execRegOp | 18 | execDiv(d, readReg(s,sz)&mask(sz), sz, signed); cycles+=18; return; |
| 601 | execRegOp | 14 | writeReg(r,(int)(res&mask(rsz)),rsz); cycles+=14; return; |
| 606 | execRegOp | 8 | if (sz == 1 && op2 == 0x04) { pushSized(readReg(r, sz), sz); cycles += 8; return; } |
| 607 | execRegOp | 8 | if (sz == 1 && op2 == 0x05) { writeReg(r, popSized(sz), sz); cycles += 8; return; } |
| 674 | execRegFileDirectOp | 4 | if (op2 >= 0x88 && op2 <= 0x8F) { writeReg(op2 - 0x88, readR.getAsInt(), sz); cycles += 4; return; } |
| 676 | execRegFileDirectOp | 4 | if (op2 >= 0x98 && op2 <= 0x9F) { writeR.accept(readReg(op2 - 0x98, sz)); cycles += 4; return; } |
| 686 | execRegFileDirectOp | 4 | cycles += 4; return; |
| 698 | execRegFileDirectOp | 4 | cycles += 4; return; |
| 705 | execRegFileDirectOp | 6 | cycles += 6; return; |
| 710 | execRegFileDirectOp | 4 | subFlags(v, n, (v - n) & mask(sz), sz); cycles += 4; return; |
| 713 | execRegFileDirectOp | 4 | if (op2 >= 0xA8 && op2 <= 0xAF) { writeR.accept(op2 - 0xA8); cycles += 4; return; } |
| 720 | execRegFileDirectOp | 4 | cycles += 4; return; |
| 722 | execRegFileDirectOp | 4 | if (op2 == 0x07) { int v = readR.getAsInt(); int res = (-v) & mask(sz); writeR.accept(res); subFlags(0, v, res, sz); cycles += 4; return; } // NEG |
| 723 | execRegFileDirectOp | 4 | if (op2 == 0x06) { writeR.accept((~readR.getAsInt()) & mask(sz)); reg.setFlagH(true); reg.setFlagN(true); cycles += 4; return; }             // CPL |
| 724 | execRegFileDirectOp | 4 | if (op2 == 0x12) { int hsz = sz / 2; writeR.accept(readR.getAsInt() & mask(hsz)); cycles += 4; return; }                                     // EXTZ |
| 725 | execRegFileDirectOp | 4 | if (op2 == 0x13) { int hsz = sz / 2; int v = readR.getAsInt() & mask(hsz); int sv = (v << (32 - hsz * 8)) >> (32 - hsz * 8); writeR.accept(sv & mask(sz)); cycles += 4; return; } // EXTS |
| 726 | execRegFileDirectOp | 8 | if (op2 == 0x04) { pushSized(readR.getAsInt(), sz); cycles += 8; return; } // PUSH r |
| 727 | execRegFileDirectOp | 8 | if (op2 == 0x05) { writeR.accept(popSized(sz)); cycles += 8; return; }      // POP r |
| 730 | execRegFileDirectOp | 4 | writeR.accept(doShift(shiftOperation(op2), readR.getAsInt(), n, sz)); cycles+=4; return; |
| 735 | execRegFileDirectOp | 4 | writeR.accept(imm); cycles += 4; return; |
| 755 | execRegFileDirectOp | 8 | if (op2 == 0x04) { pushSized(readR.getAsInt(), sz); cycles += 8; return; } |
| 756 | execRegFileDirectOp | 8 | if (op2 == 0x05) { writeR.accept(popSized(sz)); cycles += 8; return; } |
| 767 | execRegFileDirectOp | 4 | cycles += 4; return; |
| 771 | execRegFileDirectOp | 4 | if (op2 >= 0x88 && op2 <= 0x8F) { writeReg(op2 - 0x88, readR.getAsInt(), sz); cycles += 4; return; } |
| 774 | execRegFileDirectOp | 4 | if (op2 >= 0x98 && op2 <= 0x9F) { writeR.accept(readReg(op2 - 0x98, sz)); cycles += 4; return; } |
| 791 | execRegFileDirectOp | 4 | cycles += 4; return; |
| 800 | execRegFileDirectOp | 6 | cycles += 6; return; |
| 805 | execRegFileDirectOp | 4 | subFlags(v, n, (v - n) & mask(sz), sz); cycles += 4; return; |
| 808 | execRegFileDirectOp | 4 | if (op2 >= 0xA8 && op2 <= 0xAF) { writeR.accept(op2 - 0xA8); cycles += 4; return; } |
| 815 | execRegFileDirectOp | 4 | cycles += 4; return; |
| 818 | execRegFileDirectOp | 4 | if (op2 == 0x07) { int v = readR.getAsInt(); int res = (-v) & mask(sz); writeR.accept(res); subFlags(0, v, res, sz); cycles += 4; return; } |
| 819 | execRegFileDirectOp | 4 | if (op2 == 0x06) { writeR.accept((~readR.getAsInt()) & mask(sz)); reg.setFlagH(true); reg.setFlagN(true); cycles += 4; return; } |
| 820 | execRegFileDirectOp | 4 | if (op2 == 0x12) { int hsz = sz / 2; writeR.accept(readR.getAsInt() & mask(hsz)); cycles += 4; return; }              // EXTZ |
| 821 | execRegFileDirectOp | 4 | if (op2 == 0x13) { int hsz = sz / 2; int v = readR.getAsInt() & mask(hsz); int sv = (v << (32 - hsz * 8)) >> (32 - hsz * 8); writeR.accept(sv & mask(sz)); cycles += 4; return; } // EXTS |
| 825 | execRegFileDirectOp | 4 | writeR.accept(doShift(shiftOperation(op2), readR.getAsInt(), n, sz)); cycles+=4; return; |
| 830 | execRegFileDirectOp | 4 | writeR.accept(imm); cycles += 4; return; |
| 879 | execMemOp | repeat ? 10 + 14L * transfers : 10 | cycles += repeat ? 10 + 14L * transfers : 10; |
| 884 | execMemOp | 8 | if(op2==0x04){ pushSized(readMem(addr,msz), msz); cycles+=8; return; } |
| 888 | execMemOp | 12 | setSZ(reg.getA()&0xFF,1); reg.setFlagH(false); reg.setFlagN(false); cycles+=12; return; }   // RLD |
| 891 | execMemOp | 12 | setSZ(reg.getA()&0xFF,1); reg.setFlagH(false); reg.setFlagN(false); cycles+=12; return; }   // RRD |
| 894 | execMemOp | 8 | if(op2>=0x20&&op2<=0x27){ writeReg(op2-0x20, readMem(addr,msz), msz); cycles+=8; return; } |
| 896 | execMemOp | 8 | if(op2>=0x30&&op2<=0x37){ int r2=op2&7; int mv=readMem(addr,msz); writeMem(addr, readReg(r2,msz), msz); writeReg(r2, mv, msz); cycles+=8; return; } |
| 909 | execMemOp | 8 | cycles+=8; return; |
| 920 | execMemOp | 8 | cycles+=8; return; |
| 926 | execMemOp | 8 | writeMem(addr, doShift(map[op2-0x78], readMem(addr,msz), 1, msz), msz); cycles+=8; return; |
| 937 | execMemOp | 10 | cycles+=10; return; |
| 945 | execMemOp | 10 | cycles+=10; return; |
| 965 | execMemOpZ3 | 10 | cycles+=10; return; |
| 968 | execMemOpZ3 | 8 | if(op2==0x00){ mem.writeByte(addr, fetch8()&0xFF); cycles+=8; return; }       // LD (mem),#imm8 |
| 969 | execMemOpZ3 | 10 | if(op2==0x02){ mem.writeWord(addr, fetch16()&0xFFFF); cycles+=10; return; }    // LDW (mem),#imm16 |
| 970 | execMemOpZ3 | 8 | if(op2==0x04){ mem.writeWord(addr, pop16()); cycles+=8; return; }             // POP (mem) |
| 971 | execMemOpZ3 | 8 | if(op2==0x06){ mem.writeWord(addr, pop16()); cycles+=8; return; }             // POPW (mem) |
| 974 | execMemOpZ3 | 8 | if(op2>=0x20&&op2<=0x27){ reg.setWord16(op2-0x20, addr&0xFFFF); cycles+=8; return; }   // LDA R16 |
| 975 | execMemOpZ3 | 8 | if(op2>=0x30&&op2<=0x37){ reg.setDword32(op2-0x30, addr); cycles+=8; return; }         // LDA R32 |
| 978 | execMemOpZ3 | 6 | if(op2>=0x28&&op2<=0x2C){ carryOp(op2-0x28, addr, reg.getA()&7, memSize(pfx)); cycles+=6; return; } |
| 979 | execMemOpZ3 | 6 | if(op2>=0x80&&op2<=0xA7){ carryOp((op2>>3)-0x10, addr, op2&7, memSize(pfx)); cycles+=6; return; } |
| 982 | execMemOpZ3 | 8 | if(op2>=0x40&&op2<=0x47){ mem.writeByte(addr, readReg(op2-0x40,1)); cycles+=8; return; }        // LD (mem),R8 |
| 983 | execMemOpZ3 | 8 | if(op2>=0x50&&op2<=0x57){ mem.writeWord(addr, readReg(op2-0x50,2)); cycles+=8; return; }        // LDW (mem),R16 |
| 984 | execMemOpZ3 | 10 | if(op2>=0x60&&op2<=0x67){ mem.writeDword(addr, readReg(op2-0x60,4)); cycles+=10; return; }      // LD (mem),R32 |
| 990 | execMemOpZ3 | 8 | writeMem(addr, v&#124;(1<<b), msz); cycles+=8; return; } |
| 992 | execMemOpZ3 | 8 | if(op2>=0xB0&&op2<=0xB7){ int b=op2&7; writeMem(addr, readMem(addr,msz)&~(1<<b), msz); cycles+=8; return; } // RES |
| 993 | execMemOpZ3 | 8 | if(op2>=0xB8&&op2<=0xBF){ int b=op2&7; writeMem(addr, readMem(addr,msz)&#124; (1<<b), msz); cycles+=8; return; } // SET |
| 994 | execMemOpZ3 | 8 | if(op2>=0xC0&&op2<=0xC7){ int b=op2&7; writeMem(addr, readMem(addr,msz)^ (1<<b), msz); cycles+=8; return; } // CHG |
| 996 | execMemOpZ3 | 8 | reg.setFlagZ(((v>>b)&1)==0); reg.setFlagH(true); reg.setFlagN(false); cycles+=8; return; } |
| 999 | execMemOpZ3 | 8 | if(op2>=0xD0&&op2<=0xDF){ int cci=op2&0xF; if(cci==8&#124;&#124;cc(cci)) reg.setPC(addr&0xFFFFFF); cycles+=8; return; } |
| 1001 | execMemOpZ3 | 12 | if(op2>=0xE0&&op2<=0xEF){ int cci=op2&0xF; if(cci==8&#124;&#124;cc(cci)){ pushPC(); reg.setPC(addr&0xFFFFFF); } cycles+=12; return; } |
| 1029 | execDAA | 4 | cycles+=4; |
| 1036 | execNormal | 8 | if(op2<=0x07){ int d=se16(fetch16()); reg.setDword32(op2,(reg.getPC()+d)&0xFFFFFF); cycles+=8; return; } |
| 1041 | execNormal | 4 | cycles+=4; return; |
| 1046 | execNormal | 4 | cycles+=4; |
| 1052 | execSWI | 16 | cycles+=16; |
| 1089 | step | 4 | case 0x00 -> cycles+=4;                                               // NOP |
| 1091 | step | 8 | case 0x02 -> { push16(reg.getSR()); cycles+=8; }                      // PUSH SR |
| 1092 | step | 8 | case 0x03 -> { reg.setSR(pop16()); cycles+=8; }                       // POP SR |
| 1093 | step | 4 | case 0x04 -> cycles+=4;                                               // MIN (ignored, we run in MAX mode) |
| 1094 | step | 4 | case 0x05 -> { halted=true; cycles+=4; }                              // HALT |
| 1095 | step | 8 | case 0x06 -> { fetch8(); cycles+=8; }                                 // EI n / DI |
| 1096 | step | 12 | case 0x07 -> { reg.setPC(popPC()); reg.setSR(pop16()); cycles+=12; }  // RETI |
| 1102 | step | 8 | case 0x08 -> { int a=fetch8()&0xFF; int v=fetch8(); mem.writeByte(a,v); cycles+=8; } // LDB (n8), i8 |
| 1103 | step | 6 | case 0x09 -> { int v=fetch8()&0xFF; push16(v); cycles+=6; }           // PUSH #imm8: WORD push (XSP-=2), imm zero-extended. cc900's stack discipline (bomberman) requires SP-=2; 09/0B differ only in immediate width, both push a word. |
| 1104 | step | 10 | case 0x0A -> { int a=fetch8()&0xFF; int v=fetch16()&0xFFFF; mem.writeWord(a,v); cycles+=10; } // LDW (n8), i16 |
| 1105 | step | 8 | case 0x0B -> { int v=fetch16()&0xFFFF; push16(v); cycles+=8; }        // PUSHW #imm16 |
| 1106 | step | 4 | case 0x0C -> { reg.setBank((reg.bank()+1)&3); cycles+=4; }            // INCF: RFP+1 (RFP2 fixed 0) |
| 1107 | step | 4 | case 0x0D -> { reg.setBank((reg.bank()-1)&3); cycles+=4; }            // DECF: RFP-1 |
| 1108 | step | 12 | case 0x0E -> { reg.setPC(popPC()); cycles+=12; }                      // RET |
| 1109 | step | 12 | case 0x0F -> { int d=se16(fetch16()); int ret=popPC(); reg.setXSP(reg.getXSP()+d); reg.setPC(ret); cycles+=12; } // RETD d16 |
| 1111 | step | 4 | case 0x10 -> cycles+=4;                                               // NOP alt / reserved |
| 1112 | step | 4 | case 0x11 -> cycles+=4;                                               // NOP alt / reserved |
| 1113 | step | 4 | case 0x12 -> { reg.setFlagC(false); cycles+=4; }                     // RCF |
| 1114 | step | 4 | case 0x13 -> { reg.setFlagC(true);  cycles+=4; }                     // SCF |
| 1115 | step | 4 | case 0x14 -> { reg.setFlagC(!reg.flagC()); cycles+=4; }              // CCF |
| 1116 | step | 4 | case 0x15 -> { reg.setFlagC(reg.flagZ());  cycles+=4; }              // ZCF |
| 1117 | step | 6 | case 0x16 -> { push16(reg.getA() &#124; (reg.getF() << 8)); cycles+=6; } // PUSH A (or PUSH AF) |
| 1118 | step | 4 | case 0x17 -> { reg.setBank(fetch8()&3); cycles+=4; }                  // LDF n |
| 1119 | step | 4 | case 0x18 -> cycles+=4;                                               // EX F,F' (no shadow regs — NOP) |
| 1120 | step | 6 | case 0x19 -> { reg.setF(pop8()); cycles+=6; }                         // POP F (or alternate) |
| 1121 | step | 8 | case 0x1A -> { reg.setPC(fetch16()&0xFFFF); cycles+=8; }              // JP #16 |
| 1122 | step | 8 | case 0x1B -> { reg.setPC(fetch24()); cycles+=8; }                     // JP #24 |
| 1123 | step | 14 | case 0x1C -> { int a=fetch16()&0xFFFF; pushPC(); reg.setPC(a); cycles+=14; } // CALL #16 |
| 1124 | step | 14 | case 0x1D -> { int a=fetch24(); pushPC(); reg.setPC(a); cycles+=14; }  // CALL #24 |
| 1125 | step | 14 | case 0x1E -> { int d=se16(fetch16()); pushPC(); reg.addPC(d); cycles+=14; } // CALR d16 |
| 1126 | step | 6 | case 0x1F -> { reg.setPC(reg.getXSP()&0xFFFFFF); cycles+=6; }        // JP (XSP) |
| 1129 | step | 6 | if(op>=0x20&&op<=0x27){ reg.setByteReg(op-0x20, fetch8()); cycles+=6; return; } |
| 1131 | step | 6 | if(op>=0x28&&op<=0x2F){ push16(reg.getWord16(op-0x28)); cycles+=6; return; } |
| 1133 | step | 8 | if(op>=0x30&&op<=0x37){ reg.setWord16(op-0x30, fetch16()); cycles+=8; return; } |
| 1135 | step | 8 | if(op>=0x38&&op<=0x3F){ push32(reg.getDword32(op-0x38)); cycles+=8; return; } |
| 1137 | step | 12 | if(op>=0x40&&op<=0x47){ reg.setDword32(op-0x40, fetch32()); cycles+=12; return; } |
| 1139 | step | 6 | if(op>=0x48&&op<=0x4F){ reg.setWord16(op-0x48, pop16()); cycles+=6; return; } |
| 1143 | step | 8 | if(op>=0x58&&op<=0x5F){ reg.setDword32(op-0x58, pop32()); cycles+=8; return; } |
| 1147 | step | 8 | if(cc(op-0x60)){ reg.addPC(d); cycles+=8; } else cycles+=4; |
| 1147 | step | 4 | if(cc(op-0x60)){ reg.addPC(d); cycles+=8; } else cycles+=4; |
| 1153 | step | 10 | if(cc(op-0x70)){ reg.addPC(d); cycles+=10; } else cycles+=6; |
| 1153 | step | 6 | if(cc(op-0x70)){ reg.addPC(d); cycles+=10; } else cycles+=6; |

Audit count: 143 explicit charge sites. Source SHA256:

- sim/Cpu.java: 1672295bdc3f55be40688018ccbbd74899e56766f311260b19f119829447e64e
- sim/Memory.java: c6581094d8fba0cf85d765a707b3e1c12738fa79c332ddd2b3cebfee39dbcc86
- sim/NgpcTiming.java: fd91be65bed99660571066721688765dfa86d455b51240188b961c2aa6ae81c0
