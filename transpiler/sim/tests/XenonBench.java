package sim.tests;

import sim.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * In-game performance benchmark comparing two Xenon ROMs (e.g. CC900 vs LLVM,
 * or two LLVM builds) on identical gameplay frames plus a 60 Hz real-time pass.
 *
 * Pass 1 (matched-iteration in-game work):
 *   Runs both builds in lockstep to each call of _Sounds_Update with idle-fired
 *   VBlanks (identical game state on every frame). Once gameplay starts
 *   (MicroDMA split active), measures `gameplayFrames` consecutive gameplay
 *   frames: active work cycles (mean/p50/p95/max, excluding VBCounter spin),
 *   instructions, VBlank ISR cost, 30/20 fps frame-budget fit, per-function
 *   active-cycle profile, and strict VRAM/sprite/pixel/DMA equivalence.
 *
 * Pass 2 (60 Hz real-time gameplay):
 *   Boots each ROM at real-time cadence for `-Dxb.realtimeWarmup` VBlanks (default 700: title, intro
 *   and GET READY, excluded), then
 *   injects one VBlank every NgpcTiming.CYCLES_PER_FRAME cycles for
 *   `-Dxb.realtimeFrames` VBlanks (default 1800 = 30 s; 0 to skip) while a scripted pad
 *   (`-Dxb.realtimeScript`: U/D/L/R move, lower-case u/d/l/r move + tap fire, A tap fire, F hold fire)
 *   moves and fires; the default avoids Down, which scrolls the level backwards. Use a longer
 *   `-Dxb.realtimeFrames` (about 7200 = 2 min; `make -f makefile.llvm bench-long`) to reach the later
 *   enemy waves, mid-level boss and wall worms; `-Dxb.realtimeSegment` (default 600) prints per-segment
 *   frame counts with the candidate's scroll row and g_state. Reports achieved game frames, effective FPS, avg ISR cycles, async-ISR min SP.
 *
 * Usage:
 *   XenonBench <baseRom> <baseMap> <candRom> <candMap> [gameplayFrames] [script]
 */
public final class XenonBench {
    static final String DEFAULT_SCRIPT = "....AA....AA....AA....AA....RRRRLLLLUUUUDDDDAARRRRLLLL";
    static final int DEFAULT_GAMEPLAY_FRAMES = 1000;
    static final long VBLANK_WINDOW = NgpcTiming.CYCLES_PER_FRAME - NgpcTiming.VISIBLE_CYCLES;

    static int findSymbol(String mapPath, String name) throws Exception {
        List<String> lines = Files.readAllLines(Path.of(mapPath), StandardCharsets.ISO_8859_1);
        for (int i = 0; i < lines.size(); i++) {
            String[] s = lines.get(i).trim().split("\\s+");
            if (s.length >= 2 && s[0].equalsIgnoreCase(name)) {
                if (s.length >= 3 && s[1].matches("Int|Ext")) return Integer.parseInt(s[2], 16);
                if (s[1].matches("[0-9A-Fa-f]{4,6}")) return Integer.parseInt(s[1], 16);
            }
            if (s.length == 1 && s[0].equalsIgnoreCase(name) && i + 1 < lines.size()) {
                String[] n = lines.get(i + 1).trim().split("\\s+");
                if (n[0].matches("[0-9A-Fa-f]{4,6}")) return Integer.parseInt(n[0], 16);
            }
        }
        return -1;
    }

    static int requireSymbol(String mapPath, String name) throws Exception {
        int a = findSymbol(mapPath, name);
        if (a < 0) throw new IllegalArgumentException("symbol not found in " + mapPath + ": " + name);
        return a;
    }

    static int joyForSync(long n, String script) {
        if (script == null || script.isEmpty()) return 0;
        int phase = (int) ((n / 8) % script.length());
        char c = script.charAt(phase);
        boolean tap = (n % 8) < 3;
        return switch (c) {
            case 'A' -> tap ? 0x10 : 0;
            case 'B' -> tap ? 0x20 : 0;
            case 'O' -> tap ? 0x40 : 0;
            case 'U' -> 1;
            case 'D' -> 2;
            case 'L' -> 4;
            case 'R' -> 8;
            case 'F' -> 0x10;
            case 'S' -> 0x08 | 0x10;
            default -> 0;
        };
    }

    /** Upper-case: direction/tap only. Lower-case u/d/l/r: direction while tapping fire. */
    static int joyForRealtime(int vbl, String script) {
        if (script == null || script.isEmpty()) return 0;
        int phase = (vbl / 6) % script.length();
        char c = script.charAt(phase);
        boolean tap = (vbl % 6) < 3;
        if ("udlr".indexOf(c) >= 0) {
            int dir = switch (c) { case 'u' -> 1; case 'd' -> 2; case 'l' -> 4; default -> 8; };
            return dir | (tap ? 0x10 : 0);
        }
        return switch (c) {
            case 'A' -> tap ? 0x10 : 0;
            case 'B' -> tap ? 0x20 : 0;
            case 'O' -> tap ? 0x40 : 0;
            case 'U' -> 1;
            case 'D' -> 2;
            case 'L' -> 4;
            case 'R' -> 8;
            case 'F' -> 0x10;
            case 'S' -> 0x08 | 0x10;
            default -> 0;
        };
    }

    static final class SyncMachine {
        final String label;
        final Path romPath;
        final MapSymbols syms;
        final Memory mem;
        final Registers reg = new Registers();
        final Cpu cpu;
        final int vbcAddr, syncPc, ch0Pc, ch1Pc, gameStartPc, dmaTblSym, scrollYSym, stateSym;

        int joypad;
        boolean inIsr;
        int isrSp;
        long isrStartCycles;
        long instr, entries;
        int vbcReads;
        long lastVbcRead;
        long nextVbl = NgpcTiming.CYCLES_PER_FRAME;
        int minSp = 0x6C00;

        boolean measuring;
        long totalWorkCycles, totalWaitCycles, totalIsrCycles, totalWorkInstr;
        long isrCalls, maxIsrCycles;
        final Map<Integer, Long> pcCycles = new HashMap<>();
        final Map<Integer, Long> pcInstr = new HashMap<>();

        int ch0Calls, ch1Calls, gameStartCalls;
        int lastSrc0, lastDst0, lastCnt0, lastSrc1, lastDst1, lastCnt1;

        SyncMachine(String label, String rom, String map) throws Exception {
            this.label = label;
            this.romPath = Path.of(rom);
            this.syms = new MapSymbols(map);
            this.vbcAddr = requireSymbol(map, "_VBCounter");
            this.syncPc = requireSymbol(map, "_Sounds_Update");
            this.ch0Pc = requireSymbol(map, "_dma_prog_ch0_u16");
            this.ch1Pc = requireSymbol(map, "_dma_prog_ch1_u16");
            this.gameStartPc = findSymbol(map, "_game_start");
            this.dmaTblSym = findSymbol(map, "_g_dma_table");
            this.scrollYSym = findSymbol(map, "_g_scroll_y");
            this.stateSym = findSymbol(map, "_g_state");

            var r = NgpLoader.load(rom);
            mem = new Memory(r.data) {
                @Override public int readByte(int addr) {
                    int v = super.readByte(addr);
                    if ((addr & 0xFFFFFF) == vbcAddr) {
                        if (instr - lastVbcRead > 40) vbcReads = 0;
                        lastVbcRead = instr;
                        vbcReads++;
                    }
                    return v;
                }
            };
            cpu = new Cpu(mem, reg);
            mem.setIoDevice(new Memory.IoDevice() {
                public int read(int a) {
                    if (a == 0x6F82) return joypad;
                    if (a == 0x6F85) return 0;
                    if (a == 0x6F91) return 0x10;
                    if (a == 0x6F87) return 1;
                    if (a == 0x00BC) return 0;
                    if (a == 0x70DE) return (int) (instr & 0xFF);
                    if (a == 0x6C58) return 2;
                    return -1;
                }
                public void write(int a, int v) {}
            });
            cpu.setSwiHandler((n, regs, m) -> true);
            NgpLoader.init(r, mem, reg);
        }

        void resetStats() {
            measuring = true;
            totalWorkCycles = totalWaitCycles = totalIsrCycles = totalWorkInstr = 0;
            isrCalls = maxIsrCycles = 0;
            pcCycles.clear();
            pcInstr.clear();
        }

        long stepIteration(Map<Integer, Long> iterPcCycles, Map<Integer, Long> iterPcInstr, long[] iterOut) {
            long target = entries + 1;
            long startInstr = instr;
            long iterWork = 0, iterWorkInstr = 0, iterIsr = 0, iterIsrCalls = 0, iterIsrMax = 0;
            iterPcCycles.clear();
            iterPcInstr.clear();
            while (entries < target) {
                boolean due = vbcReads >= 12
                    || cpu.getCycles() >= nextVbl + 100_000L * NgpcTiming.CYCLES_PER_FRAME;
                if (due) {
                    nextVbl = cpu.getCycles() + NgpcTiming.CYCLES_PER_FRAME;
                    vbcReads = 0;
                    int h = mem.readDword(0x6FCC) & 0xFFFFFF;
                    if (h != 0 && !inIsr) {
                        int xsp = reg.getXSP() - 2; mem.writeWord(xsp, reg.getSR());
                        xsp -= 4; mem.writeDword(xsp, reg.getPC());
                        reg.setXSP(xsp); reg.setPC(h); cpu.interruptEntry();
                        inIsr = true;
                        isrSp = xsp;
                        isrStartCycles = cpu.getCycles();
                    }
                }
                if (inIsr && reg.getXSP() > isrSp) {
                    inIsr = false;
                    if (measuring) {
                        long dur = cpu.getCycles() - isrStartCycles;
                        iterIsr += dur;
                        iterIsrCalls++;
                        if (dur > iterIsrMax) iterIsrMax = dur;
                    }
                }
                int pc = reg.getPC();
                if (pc >= 0xFF0000) {
                    int sp = reg.getXSP();
                    reg.setPC(mem.readDword(sp) & 0xFFFFFF);
                    reg.setXSP(sp + 4);
                    continue;
                }
                if (pc == syncPc) entries++;
                if (pc == gameStartPc) gameStartCalls++;
                if (pc == ch0Pc) {
                    int sp = reg.getXSP();
                    lastSrc0 = mem.readDword(sp + 4);
                    lastDst0 = mem.readDword(sp + 8);
                    lastCnt0 = mem.readDword(sp + 12);
                    ch0Calls++;
                }
                if (pc == ch1Pc) {
                    int sp = reg.getXSP();
                    lastSrc1 = mem.readDword(sp + 4);
                    lastDst1 = mem.readDword(sp + 8);
                    lastCnt1 = mem.readDword(sp + 12);
                    ch1Calls++;
                }

                boolean spinningWait = !inIsr && vbcReads >= 2 && (instr - lastVbcRead) <= 40;
                long cyBefore = cpu.getCycles();
                cpu.step();
                long dcy = cpu.getCycles() - cyBefore;
                instr++;

                if (measuring && !spinningWait) {
                    iterWork += dcy;
                    iterWorkInstr++;
                    iterPcCycles.merge(pc, dcy, Long::sum);
                    iterPcInstr.merge(pc, 1L, Long::sum);
                }
                int sp = reg.getXSP();
                if (sp < minSp && sp >= 0x4000) minSp = sp;
                if (cpu.isHalted() || instr - startInstr > 50_000_000L) {
                    throw new IllegalStateException(String.format(
                        "%s stuck/halted at PC=%06X sp=%06X entries=%d", label, pc, sp, entries));
                }
            }
            if (iterOut != null) {
                iterOut[0] = iterWork; iterOut[1] = iterWorkInstr;
                iterOut[2] = iterIsr;  iterOut[3] = iterIsrCalls; iterOut[4] = iterIsrMax;
            }
            return iterWork;
        }

        void commitIteration(Map<Integer, Long> iterPcCycles, Map<Integer, Long> iterPcInstr, long[] iterOut) {
            totalWorkCycles += iterOut[0];
            totalWorkInstr += iterOut[1];
            totalIsrCycles += iterOut[2];
            isrCalls += iterOut[3];
            if (iterOut[4] > maxIsrCycles) maxIsrCycles = iterOut[4];
            for (var e : iterPcCycles.entrySet()) pcCycles.merge(e.getKey(), e.getValue(), Long::sum);
            for (var e : iterPcInstr.entrySet()) pcInstr.merge(e.getKey(), e.getValue(), Long::sum);
        }

        long stepIteration() {
            return stepIteration(new HashMap<>(), new HashMap<>(), null);
        }

        long vramHash() {
            long h = 1469598103934665603L;
            for (int a = 0x8200; a < 0xC000; a++) {
                h = (h ^ (mem.readByte(a) & 0xff)) * 1099511628211L;
            }
            return h;
        }

        Map<String, long[]> functionProfile() {
            Map<String, long[]> byFn = new HashMap<>();
            for (var e : pcCycles.entrySet()) {
                String fn = syms.at(e.getKey());
                long[] acc = byFn.computeIfAbsent(fn, k -> new long[2]);
                acc[0] += e.getValue();
                acc[1] += pcInstr.getOrDefault(e.getKey(), 0L);
            }
            return byFn;
        }
    }

    record RealtimeResult(long gameFrames, long isrCycles, int minSp, long[] segFrames, int[] segRow, int[] segState) {}
    static final int REALTIME_SEGMENT = Integer.getInteger("xb.realtimeSegment", 600);

    static final String DEFAULT_REALTIME_SCRIPT =
        "rrrrllllrrrrFFFFllllrrrrllllrrrrAAAAllllrrrrFFFFrrrrllll";
    static final int DEFAULT_REALTIME_WARMUP = 700;

    /** Boots with `warmupScript` for `warmup` VBlanks (title, intro and GET READY; the slowest build
     *  reaches gameplay by about VBlank 500), then measures `vblanks` VBlanks of `script` (moves and
     *  fire) at 60 Hz. Both ROMs use the same window so the measured gameplay is aligned. */
    static RealtimeResult runRealtime(String rom, String map, int vblanks, int warmup,
            String warmupScript, String script) throws Exception {
        int syncPc = requireSymbol(map, "_Sounds_Update");
        var r = NgpLoader.load(rom);
        Memory mem = new Memory(r.data);
        Registers reg = new Registers();
        Cpu cpu = new Cpu(mem, reg);
        final long[] instr = {0};
        final int[] joy = {0};
        mem.setIoDevice(new Memory.IoDevice() {
            public int read(int a) {
                if (a == 0x6F82) return joy[0];
                if (a == 0x6F85) return 0;
                if (a == 0x6F91) return 0x10;
                if (a == 0x6F87) return 1;
                if (a == 0x00BC) return 0;
                if (a == 0x70DE) return (int) (instr[0] & 0xFF);
                if (a == 0x6C58) return 2;
                return -1;
            }
            public void write(int a, int v) {}
        });
        cpu.setSwiHandler((n, regs, m) -> true);
        NgpLoader.init(r, mem, reg);

        boolean inIsr = false;
        int isrSp = 0;
        int minSp = 0x6C00;
        long gameFrames = 0, isrCycles = 0;
        long nextVbl = NgpcTiming.CYCLES_PER_FRAME;
        int scrollYSym = findSymbol(map, "_g_scroll_y");
        List<Long> segFrames = new ArrayList<>();
        List<Integer> segRow = new ArrayList<>();
        List<Integer> segState = new ArrayList<>();
        int stateSym = findSymbol(map, "_g_state");
        long segStartFrames = 0;

        for (int f = 0; f < warmup + vblanks; f++) {
            boolean started = f >= warmup;
            joy[0] = started ? joyForRealtime(f - warmup, script) : joyForRealtime(f, warmupScript);
            long frameStartInstr = instr[0];
            while (cpu.getCycles() < nextVbl) {
                if (inIsr && reg.getXSP() > isrSp) inIsr = false;
                int pc = reg.getPC();
                if (pc >= 0xFF0000) {
                    int sp = reg.getXSP();
                    reg.setPC(mem.readDword(sp) & 0xFFFFFF);
                    reg.setXSP(sp + 4);
                    continue;
                }
                if (started && pc == syncPc) gameFrames++;
                long cyBefore = cpu.getCycles();
                cpu.step();
                instr[0]++;
                if (started && inIsr) isrCycles += cpu.getCycles() - cyBefore;
                int sp = reg.getXSP();
                if (started && sp < minSp && sp >= 0x4000) minSp = sp;
                if (cpu.isHalted() || instr[0] - frameStartInstr > 5_000_000L)
                    throw new IllegalStateException("realtime stuck at PC=" + Integer.toHexString(reg.getPC()));
            }
            nextVbl += NgpcTiming.CYCLES_PER_FRAME;
            if (started && ((f - warmup + 1) % REALTIME_SEGMENT == 0 || f == warmup + vblanks - 1)) {
                segFrames.add(gameFrames - segStartFrames);
                segStartFrames = gameFrames;
                segRow.add(scrollYSym >= 0 ? (mem.readWord(scrollYSym) & 0xFFFF) >> 3 : -1);
                segState.add(stateSym >= 0 ? mem.readByte(stateSym) & 0xFF : -1);
            }
            int h = mem.readDword(0x6FCC) & 0xFFFFFF;
            if (h != 0 && !inIsr) {
                int xsp = reg.getXSP() - 2; mem.writeWord(xsp, reg.getSR());
                xsp -= 4; mem.writeDword(xsp, reg.getPC());
                reg.setXSP(xsp); reg.setPC(h); cpu.interruptEntry();
                inIsr = true; isrSp = xsp;
            }
        }
        return new RealtimeResult(gameFrames, isrCycles, minSp,
            segFrames.stream().mapToLong(Long::longValue).toArray(),
            segRow.stream().mapToInt(Integer::intValue).toArray(),
            segState.stream().mapToInt(Integer::intValue).toArray());
    }

    static double pct(double base, double cand) {
        return base == 0 ? 0.0 : 100.0 * (cand - base) / base;
    }

    static long percentile(long[] sorted, double p) {
        int idx = (int) Math.min(sorted.length - 1, Math.max(0, Math.floor(p * (sorted.length - 1))));
        return sorted[idx];
    }

    static String budgetSummary(long[] frameCycles) {
        int n = frameCycles.length;
        int le1 = 0, le2 = 0, le3 = 0, gt3 = 0;
        long totalVblNeeded = 0;
        long cpf = NgpcTiming.CYCLES_PER_FRAME;
        for (long c : frameCycles) {
            long v = Math.max(2L, (c + cpf - 1) / cpf); // Xenon's 30 fps frame pacer = min 2 VBlanks
            totalVblNeeded += v;
            if (c <= cpf) le1++;
            else if (c <= 2 * cpf) le2++;
            else if (c <= 3 * cpf) le3++;
            else gt3++;
        }
        double cappedFps = 60.0 * n / totalVblNeeded;
        return String.format(Locale.ROOT,
            "<=1VBL:%5.1f%%  <=2VBL(30fps):%5.1f%%  <=3VBL(20fps):%5.1f%%  >3VBL:%5.1f%%  modeled=%.2f fps",
            100.0 * le1 / n, 100.0 * (le1 + le2) / n, 100.0 * (le1 + le2 + le3) / n, 100.0 * gt3 / n, cappedFps);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("Usage: XenonBench <baseRom> <baseMap> <candRom> <candMap> [gameplayFrames] [script]");
            System.exit(2);
        }
        String baseRom = args[0], baseMap = args[1], candRom = args[2], candMap = args[3];
        int gameplayFrames = args.length > 4 ? Integer.parseInt(args[4]) : DEFAULT_GAMEPLAY_FRAMES;
        String script = args.length > 5 ? args[5] : DEFAULT_SCRIPT;
        int topN = Integer.getInteger("xb.top", 15);
        int realtimeFrames = Integer.getInteger("xb.realtimeFrames", 1800);

        SyncMachine base = new SyncMachine("BASE", baseRom, baseMap);
        SyncMachine cand = new SyncMachine("CAND", candRom, candMap);

        // Warm up past boot/intro/title/game_start() until active STATE_PLAY scrolling begins.
        SyncMachine probe = cand.gameStartPc >= 0 ? cand : (base.gameStartPc >= 0 ? base : null);
        long iter = 0;
        int initialScroll = -1;
        boolean gameplayStarted = false;
        while (!gameplayStarted && iter < 4000) {
            int j = joyForSync(iter, script);
            base.joypad = j; cand.joypad = j;
            base.stepIteration();
            cand.stepIteration();
            iter++;
            if (probe != null) {
                if (probe.gameStartCalls > 0) {
                    int sy = probe.scrollYSym >= 0 ? (probe.mem.readWord(probe.scrollYSym) & 0xFFFF) : 0;
                    if (initialScroll < 0) initialScroll = sy;
                    else if (probe.scrollYSym < 0 || sy != initialScroll) gameplayStarted = true;
                }
            } else if (base.ch0Calls > 0 && cand.ch0Calls > 0 && iter >= 400) {
                gameplayStarted = true;
            }
        }
        if (!gameplayStarted) {
            throw new IllegalStateException("Did not reach active STATE_PLAY within " + iter + " iterations");
        }

        base.resetStats();
        cand.resetStats();
        long[] baseFrameCyc = new long[gameplayFrames];
        long[] candFrameCyc = new long[gameplayFrames];
        int vramDiffs = 0, pixelDiffs = 0, dmaDiffs = 0, scrollChanges = 0;
        int prevScroll = -1;
        long warmupIters = iter;

        int measured = 0;
        Map<Integer, Long> tmpBaseC = new HashMap<>(), tmpBaseI = new HashMap<>();
        Map<Integer, Long> tmpCandC = new HashMap<>(), tmpCandI = new HashMap<>();
        long[] outBase = new long[5], outCand = new long[5];
        while (measured < gameplayFrames) {
            int j = joyForSync(iter, script);
            base.joypad = j; cand.joypad = j;
            // Measure only pure STATE_PLAY frames (skip game-over / respawn upload spikes if any).
            boolean inPlay = probe == null || probe.stateSym < 0 || (probe.mem.readByte(probe.stateSym) & 0xFF) == 0;
            int gsBefore = probe != null ? probe.gameStartCalls : 0;
            base.measuring = inPlay;
            cand.measuring = inPlay;
            long bc = base.stepIteration(tmpBaseC, tmpBaseI, outBase);
            long cc = cand.stepIteration(tmpCandC, tmpCandI, outCand);
            iter++;
            boolean didGameStart = probe != null && probe.gameStartCalls != gsBefore;
            boolean stillInPlay = probe == null || probe.stateSym < 0 || (probe.mem.readByte(probe.stateSym) & 0xFF) == 0;
            if (!inPlay || !stillInPlay || didGameStart) {
                if (iter - warmupIters > gameplayFrames * 4L + 2000) {
                    throw new IllegalStateException("Could not collect " + gameplayFrames + " STATE_PLAY frames");
                }
                continue;
            }
            base.commitIteration(tmpBaseC, tmpBaseI, outBase);
            cand.commitIteration(tmpCandC, tmpCandI, outCand);
            baseFrameCyc[measured] = bc;
            candFrameCyc[measured] = cc;
            measured++;

            if (cand.scrollYSym >= 0) {
                int sy = cand.mem.readWord(cand.scrollYSym) & 0xFFFF;
                if (prevScroll >= 0 && sy != prevScroll) scrollChanges++;
                prevScroll = sy;
            }
            if (base.vramHash() != cand.vramHash()) {
                vramDiffs++;
                int[] pa = K2geImage.render(base.mem).getRGB(0, 0, 160, 152, null, 0, 160);
                int[] pb = K2geImage.render(cand.mem).getRGB(0, 0, 160, 152, null, 0, 160);
                if (!Arrays.equals(pa, pb)) pixelDiffs++;
            }
            // Verify MicroDMA programming & split table contents on every measured frame.
            boolean dmaOk = base.lastDst0 == 0x8032 && base.lastCnt0 == 152
                && base.lastDst1 == 0x8034 && base.lastCnt1 == 152
                && cand.lastDst0 == 0x8032 && cand.lastCnt0 == 152
                && cand.lastDst1 == 0x8034 && cand.lastCnt1 == 152
                && base.lastSrc0 == base.lastSrc1 && cand.lastSrc0 == cand.lastSrc1
                && (cand.dmaTblSym < 0 || cand.lastSrc0 == cand.dmaTblSym);
            if (dmaOk) {
                for (int i = 0; i < 152; i++) {
                    if (base.mem.readWord(base.lastSrc0 + i * 2) != cand.mem.readWord(cand.lastSrc0 + i * 2)) {
                        dmaOk = false;
                        break;
                    }
                }
            }
            if (!dmaOk) dmaDiffs++;
        }

        long baseSize = Files.size(base.romPath);
        long candSize = Files.size(cand.romPath);
        long[] baseSorted = baseFrameCyc.clone(); Arrays.sort(baseSorted);
        long[] candSorted = candFrameCyc.clone(); Arrays.sort(candSorted);
        double baseMean = (double) base.totalWorkCycles / gameplayFrames;
        double candMean = (double) cand.totalWorkCycles / gameplayFrames;
        double baseInstrMean = (double) base.totalWorkInstr / gameplayFrames;
        double candInstrMean = (double) cand.totalWorkInstr / gameplayFrames;
        double baseIsrMean = base.isrCalls > 0 ? (double) base.totalIsrCycles / base.isrCalls : 0;
        double candIsrMean = cand.isrCalls > 0 ? (double) cand.totalIsrCycles / cand.isrCalls : 0;

        System.out.println("=== XenonBench: Matched In-Game Performance ===");
        System.out.printf(Locale.ROOT, "Baseline : %s (%,d bytes)%n", baseRom, baseSize);
        System.out.printf(Locale.ROOT, "Candidate: %s (%,d bytes, %+.2f%%)%n", candRom, candSize, pct(baseSize, candSize));
        System.out.printf(Locale.ROOT, "Window   : %d matched STATE_PLAY frames (warmup %d iters, %d scroll updates)%n",
            gameplayFrames, warmupIters, scrollChanges);
        System.out.printf(Locale.ROOT, "Verify   : vramDiffs=%d pixelDiffs=%d dmaDiffs=%d -> %s%n%n",
            vramDiffs, pixelDiffs, dmaDiffs, (vramDiffs == 0 && pixelDiffs == 0 && dmaDiffs == 0) ? "PASS" : "FAIL");

        System.out.printf(Locale.ROOT, "%-26s %14s %14s %10s%n", "Metric", "Baseline", "Candidate", "Delta");
        System.out.println("--------------------------------------------------------------------");
        System.out.printf(Locale.ROOT, "%-26s %,14d %,14d %+9.2f%%%n", "Total active cycles",
            base.totalWorkCycles, cand.totalWorkCycles, pct(base.totalWorkCycles, cand.totalWorkCycles));
        System.out.printf(Locale.ROOT, "%-26s %,14.1f %,14.1f %+9.2f%%%n", "Active cycles / frame mean",
            baseMean, candMean, pct(baseMean, candMean));
        System.out.printf(Locale.ROOT, "%-26s %,14d %,14d %+9.2f%%%n", "Active cycles / frame p50",
            percentile(baseSorted, 0.50), percentile(candSorted, 0.50),
            pct(percentile(baseSorted, 0.50), percentile(candSorted, 0.50)));
        System.out.printf(Locale.ROOT, "%-26s %,14d %,14d %+9.2f%%%n", "Active cycles / frame p95",
            percentile(baseSorted, 0.95), percentile(candSorted, 0.95),
            pct(percentile(baseSorted, 0.95), percentile(candSorted, 0.95)));
        System.out.printf(Locale.ROOT, "%-26s %,14d %,14d %+9.2f%%%n", "Active cycles / frame max",
            baseSorted[gameplayFrames - 1], candSorted[gameplayFrames - 1],
            pct(baseSorted[gameplayFrames - 1], candSorted[gameplayFrames - 1]));
        System.out.printf(Locale.ROOT, "%-26s %,14.1f %,14.1f %+9.2f%%%n", "Instructions / frame mean",
            baseInstrMean, candInstrMean, pct(baseInstrMean, candInstrMean));
        System.out.printf(Locale.ROOT, "%-26s %,14.1f %,14.1f %+9.2f%%%n", "VBlank ISR cycles mean",
            baseIsrMean, candIsrMean, pct(baseIsrMean, candIsrMean));
        System.out.printf(Locale.ROOT, "%-26s %,14d %,14d %+9.2f%% (window %,d)%n", "VBlank ISR cycles max",
            base.maxIsrCycles, cand.maxIsrCycles, pct(base.maxIsrCycles, cand.maxIsrCycles), VBLANK_WINDOW);
        System.out.printf(Locale.ROOT, "%-26s %14s %14s%n", "Min SP (sync)",
            String.format("0x%04X", base.minSp), String.format("0x%04X", cand.minSp));
        System.out.println();
        System.out.println("Frame budget (1 VBL = " + NgpcTiming.CYCLES_PER_FRAME + " cyc):");
        System.out.println("  Baseline : " + budgetSummary(baseFrameCyc));
        System.out.println("  Candidate: " + budgetSummary(candFrameCyc));

        // Per-function active cycle breakdown (side-by-side when baseline also exports static symbols).
        var baseProf = base.functionProfile();
        var candProf = cand.functionProfile();
        double baseUnknownShare = baseProf.getOrDefault("?", new long[2])[0] / Math.max(1.0, base.totalWorkCycles);
        boolean sideBySide = baseUnknownShare < 0.25;

        System.out.println();
        if (sideBySide) {
            System.out.println("Top " + topN + " functions by candidate active cycles (side-by-side):");
            System.out.printf(Locale.ROOT, "%-30s %12s %12s %12s %8s %6s%n",
                "Function", "Base cyc", "Cand cyc", "Delta cyc", "Delta%", "Share");
            System.out.println("--------------------------------------------------------------------------------------");
            candProf.entrySet().stream()
                .sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0]))
                .limit(topN)
                .forEach(e -> {
                    long c = e.getValue()[0];
                    long b = baseProf.getOrDefault(e.getKey(), new long[2])[0];
                    System.out.printf(Locale.ROOT, "%-30s %,12d %,12d %+,12d %+7.2f%% %5.1f%%%n",
                        e.getKey(), b, c, c - b, pct(b, c), 100.0 * c / cand.totalWorkCycles);
                });
        } else {
            System.out.println("Top " + topN + " candidate functions by active cycles (baseline map omits static symbols):");
            System.out.printf(Locale.ROOT, "%-30s %12s %10s %10s %7s%n",
                "Function", "Cycles", "Cyc/frame", "Instr", "Share");
            System.out.println("-------------------------------------------------------------------------");
            candProf.entrySet().stream()
                .sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0]))
                .limit(topN)
                .forEach(e -> {
                    long c = e.getValue()[0], ins = e.getValue()[1];
                    System.out.printf(Locale.ROOT, "%-30s %,12d %,10.1f %,10d %6.1f%%%n",
                        e.getKey(), c, (double) c / gameplayFrames, ins, 100.0 * c / cand.totalWorkCycles);
                });
        }

        if (realtimeFrames > 0) {
            String rtScript = System.getProperty("xb.realtimeScript", DEFAULT_REALTIME_SCRIPT);
            int rtWarmup = Integer.getInteger("xb.realtimeWarmup", DEFAULT_REALTIME_WARMUP);
            RealtimeResult rtBase = runRealtime(baseRom, baseMap, realtimeFrames, rtWarmup, script, rtScript);
            RealtimeResult rtCand = runRealtime(candRom, candMap, realtimeFrames, rtWarmup, script, rtScript);
            double baseFps = 60.0 * rtBase.gameFrames() / realtimeFrames;
            double candFps = 60.0 * rtCand.gameFrames() / realtimeFrames;
            System.out.println();
            System.out.printf(Locale.ROOT, "=== 60 Hz Real-Time Gameplay (%d VBlanks = %.1f s after %d warm-up VBlanks, moves + fire) ===%n",
                realtimeFrames, realtimeFrames / 60.0, rtWarmup);
            System.out.printf(Locale.ROOT, "%-26s %14s %14s %10s%n", "Metric", "Baseline", "Candidate", "Delta");
            System.out.println("--------------------------------------------------------------------");
            System.out.printf(Locale.ROOT, "%-26s %,14d %,14d %+9.2f%%%n", "Completed game frames",
                rtBase.gameFrames(), rtCand.gameFrames(), pct(rtBase.gameFrames(), rtCand.gameFrames()));
            System.out.printf(Locale.ROOT, "%-26s %14.2f %14.2f %+9.2f%%%n", "Achieved FPS",
                baseFps, candFps, pct(baseFps, candFps));
            System.out.printf(Locale.ROOT, "%-26s %,14d %,14d %+9.2f%%%n", "Avg ISR cycles / VBlank",
                rtBase.isrCycles() / realtimeFrames, rtCand.isrCycles() / realtimeFrames,
                pct(rtBase.isrCycles(), rtCand.isrCycles()));
            System.out.printf(Locale.ROOT, "%-26s %14s %14s%n", "Min SP (async ISR)",
                String.format("0x%04X", rtBase.minSp()), String.format("0x%04X", rtCand.minSp()));
            if (rtCand.segFrames().length > 1) {
                System.out.println();
                System.out.printf(Locale.ROOT, "Per %d-VBlank segment (game frames; candidate scroll row = g_scroll_y>>3)%n",
                    REALTIME_SEGMENT);
                System.out.printf(Locale.ROOT, "%-8s %10s %10s %9s %12s%n", "Segment", "Baseline", "Candidate", "Delta", "Cand row/state");
                for (int i = 0; i < rtCand.segFrames().length; i++) {
                    long b = i < rtBase.segFrames().length ? rtBase.segFrames()[i] : 0, c = rtCand.segFrames()[i];
                    System.out.printf(Locale.ROOT, "%-8d %10d %10d %+8.2f%% %12s%n", i + 1, b, c, pct(b, c),
                        rtCand.segRow()[i] >= 0 ? rtCand.segRow()[i] + "/" + rtCand.segState()[i] : "n/a");
                }
            }
        }

        if (vramDiffs != 0 || pixelDiffs != 0 || dmaDiffs != 0) {
            System.exit(1);
        }
    }
}
