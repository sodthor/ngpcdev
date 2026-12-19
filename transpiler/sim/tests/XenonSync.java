package sim.tests;

import sim.*;
import java.util.*;

/**
 * Iteration-synchronous differential run of the cc900 and LLVM builds of Xenon.
 *
 * Wall-clock frames cannot be compared (the builds need different time per game
 * loop), so both machines are advanced to their N-th call of a function that the
 * main loop calls exactly once per iteration (default Sounds_Update) and the
 * visible output is compared there. The joypad is a function of N, so both
 * builds see identical input at identical game states.
 *
 * Usage: XenonSync romA mapA romB mapB iterations script [syncFunction]
 */
public final class XenonSync {
    static final class M {
        final Memory mem; final Registers reg = new Registers(); final Cpu cpu;
        final long[] instr = {0};
        long nextVbl = NgpcTiming.CYCLES_PER_FRAME;
        String label = "?"; int vbcAddr = -1, vbcReads; long lastVbcRead; int tracePc0 = Integer.getInteger("xs.trace0", -1), tracePc1 = Integer.getInteger("xs.trace1", -1); int rdLo = Integer.getInteger("xs.rdLo", -1), rdHi = Integer.getInteger("xs.rdHi", -1); int watchLo = Integer.getInteger("xs.watchLo", -1), watchHi = Integer.getInteger("xs.watchHi", -1);
        long watchFrom = Long.getLong("xs.watchFrom", 0), watchTo = Long.getLong("xs.watchTo", 0); MapSymbols watchSyms;
        boolean inIsr; int isrSp; byte[] prevRam; int syncPc; long entries; int minSp = 0x6C00; int joypad;
        Map<Integer, String> logPcs; final List<String> log = new ArrayList<>(); Map<String, Integer> logArgs = new HashMap<>();
        MapSymbols callers; final List<String> callerLog = new ArrayList<>();
        // Idle-triggered VBlank: the VBlank fires when the CPU has been spinning in a
        // small address window for many instructions (a wait loop), so the frame
        // sequence the game sees does not depend on how fast the build is.
        static final boolean IDLE = Boolean.parseBoolean(System.getProperty("xs.idle", "true"));
        int lo = Integer.MAX_VALUE, hi = 0, tight; long sinceVbl;
        void trackIdle(int pc) {
            sinceVbl++;
            if (pc < lo) lo = pc;
            if (pc > hi) hi = pc;
            if (hi - lo > 48) { lo = pc; hi = pc; tight = 0; }
            else tight++;
        }
        boolean idleDue() {
            // spinning in a wait loop, or a safety net if one frame of work runs very long
            if (vbcAddr >= 0)   // VBlank only while the program polls VBCounter, so unrelated tight loops never trigger one
                return vbcReads >= 12 || cpu.getCycles() >= nextVbl + Integer.getInteger("xs.safety", 4) * NgpcTiming.CYCLES_PER_FRAME;
            return (tight > 120 && sinceVbl > 150) || cpu.getCycles() >= nextVbl + Integer.getInteger("xs.safety", 4) * NgpcTiming.CYCLES_PER_FRAME;
        }
        M(String rom, int syncPc) throws Exception {
            this.syncPc = syncPc;
            var r = NgpLoader.load(rom);
            mem = new Memory(r.data) {
                @Override public int readByte(int addr) {
                    int v = super.readByte(addr);
                    if ((addr & 0xFFFFFF) == vbcAddr) {
                        if (instr[0] - lastVbcRead > 40) vbcReads = 0;
                        lastVbcRead = instr[0]; vbcReads++;
                    }
                    if (rdLo >= 0 && (addr & 0xFFFFFF) >= rdLo && (addr & 0xFFFFFF) <= rdHi && entries >= watchFrom && entries <= watchTo)
                        System.out.printf("R %s it=%d @%06X -> %02X pc=%06X%n", label, entries, addr, v, reg.getPC());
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
                    if (a == 0x70DE) return (int) (instr[0] & 0xFF);
                    if (a == 0x6C58) return 2;
                    return -1;
                }
                public void write(int a, int v) {
                    if (watchLo >= 0 && a >= watchLo && a <= watchHi && entries >= watchFrom && entries <= watchTo) {
                        StringBuilder st = new StringBuilder();
                        int sp = reg.getXSP();
                        for (int k = 0; k < 60 && st.length() < 200; k++) {
                            int w = mem.readDword(sp + 4 * k) & 0xFFFFFF;
                            if (w >= 0x200000 && w < 0x300000) st.append(watchSyms.at(w)).append('<');
                        }
                        System.out.printf("W %s it=%d @%04X=%02X pc=%06X %s %s%n", label, entries, a, v, reg.getPC(), watchSyms.at(reg.getPC()), st);
                    }
                }
            });
            cpu.setSwiHandler((n, regs, m) -> true);
            NgpLoader.init(r, mem, reg);
        }
        void runToEntry(long target, long maxInstr) {
            long start = instr[0];
            while (entries < target) {
                boolean due = IDLE ? idleDue() : cpu.getCycles() >= nextVbl;
                if (due) {
                    if (System.getProperty("xs.vblLog") != null && entries >= watchFrom && entries <= watchTo)
                        System.out.printf("V %s it=%d pc=%06X %s%n", label, entries, reg.getPC(), watchSyms.at(reg.getPC()));
                    nextVbl = cpu.getCycles() + NgpcTiming.CYCLES_PER_FRAME;
                    sinceVbl = 0; vbcReads = 0; lo = Integer.MAX_VALUE; hi = 0; tight = 0;
                    int h = mem.readDword(0x6FCC) & 0xFFFFFF;
                    if (h != 0 && !inIsr) {
                        int xsp = reg.getXSP() - 2; mem.writeWord(xsp, reg.getSR());
                        xsp -= 4; mem.writeDword(xsp, reg.getPC()); reg.setXSP(xsp); reg.setPC(h); cpu.interruptEntry();
                        inIsr = true; isrSp = xsp;
                    }
                }
                if (inIsr && reg.getXSP() > isrSp) inIsr = false;
                int pc = reg.getPC();
                if (pc >= 0xFF0000) { int sp = reg.getXSP(); reg.setPC(mem.readDword(sp) & 0xFFFFFF); reg.setXSP(sp + 4); continue; }
                if (pc == syncPc) {
                    entries++;
                    if (callers != null) callerLog.add(callers.at(mem.readDword(reg.getXSP()) & 0xFFFFFF));
                }
                if (logPcs != null) {
                    String nm = logPcs.get(pc);
                    if (nm != null) {
                        StringBuilder sb = new StringBuilder(nm).append('(');
                        int sp0 = reg.getXSP();
                        int cnt = logArgs.getOrDefault(nm, 6);
                        for (int k = 0; k < cnt; k++) sb.append(String.format("%04X ", mem.readWord(sp0 + 4 + 2 * k) & 0xffff));
                        log.add("it" + (entries) + " " + sb.append(')'));
                    }
                }
                if (tracePc0 >= 0 && pc >= tracePc0 && pc <= tracePc1 && entries >= watchFrom && entries <= watchTo)
                    System.out.printf("T %s it=%d pc=%06X XWA=%08X XBC=%08X XDE=%08X XHL=%08X SR=%04X%n", label, entries, pc, reg.getXWA(), reg.getXBC(), reg.getXDE(), reg.getXHL(), reg.getSR());
                if (IDLE) trackIdle(pc);
                cpu.step(); instr[0]++;
                int sp = reg.getXSP();
                if (sp < minSp && sp >= 0x4000) minSp = sp;
                if (cpu.isHalted() || instr[0] - start > maxInstr)
                    throw new IllegalStateException(String.format("stuck/halted at PC=%06X sp=%06X entries=%d", reg.getPC(), reg.getXSP(), entries));
            }
        }
        long hash(boolean sprites) {
            long h = 1469598103934665603L;
            for (int a = 0x8200; a < 0xC000; a++) {
                if (!sprites && a >= 0x8800 && a < 0x8E00) continue;
                h = (h ^ (mem.readByte(a) & 0xff)) * 1099511628211L;
            }
            return h;
        }
    }
    static int[] pixels(M m) {
        var img = K2geImage.render(m.mem);
        return img.getRGB(0, 0, 160, 152, null, 0, 160);
    }
    static void shot(M a, M b, String path) throws Exception {
        var ia = K2geImage.render(a.mem); var ib = K2geImage.render(b.mem);
        var both = new java.awt.image.BufferedImage(330, 156, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var g = both.createGraphics();
        g.setColor(java.awt.Color.GRAY); g.fillRect(0, 0, 330, 156);
        g.drawImage(ia, 2, 2, null); g.drawImage(ib, 168, 2, null); g.dispose();
        var big = new java.awt.image.BufferedImage(990, 468, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var g2 = big.createGraphics(); g2.drawImage(both, 0, 0, 990, 468, null); g2.dispose();
        javax.imageio.ImageIO.write(big, "png", new java.io.File(path));
    }
    static int joyFor(long n, String script) {
        if (script == null || script.isEmpty()) return 0;
        int phase = (int) ((n / 8) % script.length());
        char c = script.charAt(phase);
        boolean tap = (n % 8) < 3;
        return switch (c) {
            case 'A' -> tap ? 0x10 : 0; case 'B' -> tap ? 0x20 : 0; case 'O' -> tap ? 0x40 : 0;
            case 'U' -> 1; case 'D' -> 2; case 'L' -> 4; case 'R' -> 8;
            case 'F' -> 0x10 | (c == 'F' ? 0 : 0);
            case 'S' -> 0x08 | 0x10;
            default -> 0;
        };
    }
    static int find(MapSymbols s, String name) {
        for (var e : s.byAddr.entrySet()) if (e.getValue().equalsIgnoreCase(name)) return e.getKey();
        throw new IllegalArgumentException("symbol not found: " + name);
    }
    static int dataAddr(String map, String name) throws Exception {
        List<String> lines = java.nio.file.Files.readAllLines(java.nio.file.Path.of(map), java.nio.charset.StandardCharsets.ISO_8859_1);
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
        throw new IllegalArgumentException("data symbol not found: " + name);
    }
    public static void main(String[] args) throws Exception {
        String fn = args.length > 6 ? args[6] : "_Sounds_Update";
        int iterations = Integer.parseInt(args[4]);
        String script = args[5];
        M a = new M(args[0], find(new MapSymbols(args[1]), fn));
        M b = new M(args[2], find(new MapSymbols(args[3]), fn));
        a.label = "A"; b.label = "B"; a.watchSyms = new MapSymbols(args[1]); b.watchSyms = new MapSymbols(args[3]);
        int vbA = dataAddr(args[1], "_VBCounter"), vbB = dataAddr(args[3], "_VBCounter");
        if (Boolean.parseBoolean(System.getProperty("xs.vbcIdle", "true"))) { a.vbcAddr = vbA; b.vbcAddr = vbB; }
        String logNames = System.getProperty("xs.log");
        if (System.getProperty("xs.callers") != null) { a.callers = new MapSymbols(args[1]); b.callers = new MapSymbols(args[3]); }
        if (logNames != null) {
            a.logPcs = new HashMap<>(); b.logPcs = new HashMap<>();
            MapSymbols sa = new MapSymbols(args[1]), sb = new MapSymbols(args[3]);
            for (String spec : logNames.split(",")) {
                String nm = spec.contains(":") ? spec.substring(0, spec.indexOf(':')) : spec;
                if (spec.contains(":")) { int n = Integer.parseInt(spec.substring(spec.indexOf(':') + 1)); a.logArgs.put(nm, n); b.logArgs.put(nm, n); }
                a.logPcs.put(find(sa, nm), nm); b.logPcs.put(find(sb, nm), nm);
            }
        }
        int firstDiff = -1, equal = 0, equalNoSprites = 0, sprDiff = -1, equalPixels = 0, pixDiff = -1;
        for (long n = 1; n <= iterations; n++) {
            a.joypad = b.joypad = joyFor(n, script);
            try { a.runToEntry(n, 20_000_000L); } catch (RuntimeException e) { System.out.println("A failed at iteration " + n + ": " + e.getMessage()); break; }
            try { b.runToEntry(n, 20_000_000L); } catch (RuntimeException e) { System.out.println("B failed at iteration " + n + ": " + e.getMessage()); break; }
            if (n == 1 && Boolean.parseBoolean(System.getProperty("xs.alignVb", "true")))
                b.mem.writeByte(vbB, a.mem.readByte(vbA));
            boolean same = a.hash(true) == b.hash(true), sameNo = a.hash(false) == b.hash(false);
            boolean samePix = java.util.Arrays.equals(pixels(a), pixels(b));
            if (samePix) equalPixels++;
            if (!samePix && pixDiff < 0) {
                pixDiff = (int) n;
                var pa = pixels(a); var pb = pixels(b); int cnt = 0, firstAt = -1;
                for (int i = 0; i < pa.length; i++) if (pa[i] != pb[i]) { cnt++; if (firstAt < 0) firstAt = i; }
                System.out.printf("  first rendered difference at iteration %d: %d pixels differ (first at x=%d y=%d)%n", n, cnt, firstAt % 160, firstAt / 160);
                if (System.getProperty("xs.pixshot") != null) shot(a, b, System.getProperty("xs.pixshot"));
            }
            if (same) equal++;
            if (sameNo) equalNoSprites++;
            if (!same && sameNo && sprDiff < 0) {
                sprDiff = (int) n;
                int shown = 0;
                for (int ad = 0x8800; ad < 0x8E00 && shown < 14; ad++)
                    if (a.mem.readByte(ad) != b.mem.readByte(ad)) {
                        System.out.printf("  iteration %d sprite diff @%04X A=%02X B=%02X%n", n, ad, a.mem.readByte(ad) & 0xff, b.mem.readByte(ad) & 0xff);
                        shown++;
                    }
            }
            if (!sameNo && firstDiff < 0) {
                firstDiff = (int) n;
                int shown = 0;
                for (int ad = 0x8200; ad < 0xC000 && shown < 30; ad++)
                    if ((ad < 0x8800 || ad >= 0x8E00) && a.mem.readByte(ad) != b.mem.readByte(ad)) {
                        System.out.printf("  iteration %d diff @%04X A=%02X B=%02X%n", n, ad, a.mem.readByte(ad) & 0xff, b.mem.readByte(ad) & 0xff);
                        shown++;
                    }
            }
            if (System.getProperty("xs.dumpAt") != null && n == Long.getLong("xs.dumpAt")) {
                byte[] ra = new byte[0x2C00], rb = new byte[0x2C00];
                for (int ad = 0; ad < 0x2C00; ad++) { ra[ad] = (byte) a.mem.readByte(0x4000 + ad); rb[ad] = (byte) b.mem.readByte(0x4000 + ad); }
                java.nio.file.Files.write(java.nio.file.Path.of("/tmp/ramA.bin"), ra);
                java.nio.file.Files.write(java.nio.file.Path.of("/tmp/ramB.bin"), rb);
            }
            if (System.getProperty("xs.ramdiff") != null && n >= Integer.getInteger("xs.regsFrom", 0) && n <= Integer.getInteger("xs.regsTo", 0)) {
                StringBuilder sa = new StringBuilder(), sb = new StringBuilder();
                for (int ad = 0x4000; ad < 0x6C00; ad++) {
                    int va = a.mem.readByte(ad) & 0xff, vb = b.mem.readByte(ad) & 0xff;
                    if (a.prevRam != null && a.prevRam[ad - 0x4000] != (byte) va) sa.append(String.format(" %04X:%02X", ad, va));
                    if (b.prevRam != null && b.prevRam[ad - 0x4000] != (byte) vb) sb.append(String.format(" %04X:%02X", ad, vb));
                }
                System.out.printf("ramdiff it %d%n  A:%s%n  B:%s%n", n, sa, sb);
            }
            for (M mm : new M[]{a, b}) { mm.prevRam = new byte[0x2C00]; for (int ad = 0; ad < 0x2C00; ad++) mm.prevRam[ad] = (byte) mm.mem.readByte(0x4000 + ad); }
            if (n % 100 == 0) System.out.printf("iteration %d: identical so far %d/%d (without sprites %d), A cyc=%d B cyc=%d%n", n, equal, n, equalNoSprites, a.cpu.getCycles(), b.cpu.getCycles());
            if (System.getProperty("xs.regs") != null && n >= Integer.getInteger("xs.regsFrom", 0) && n <= Integer.getInteger("xs.regsTo", 0))
                System.out.printf("it %d joyA=%02X joyB=%02X  B: g_pad=%02X  A spr0 %02X %02X %02X %02X  B spr0 %02X %02X %02X %02X%n", n, a.joypad, b.joypad, b.mem.readByte(0x4009) & 0xff,
                    a.mem.readByte(0x8800) & 0xff, a.mem.readByte(0x8801) & 0xff, a.mem.readByte(0x8802) & 0xff, a.mem.readByte(0x8803) & 0xff,
                    b.mem.readByte(0x8800) & 0xff, b.mem.readByte(0x8801) & 0xff, b.mem.readByte(0x8802) & 0xff, b.mem.readByte(0x8803) & 0xff);
        }
        System.out.printf("done: identical output at %d iterations, ignoring sprite RAM %d, first diff %d; rendered-identical frames %d (first rendered diff %d); min SP A=%04X B=%04X%n",
            equal, equalNoSprites, firstDiff, equalPixels, pixDiff, a.minSp & 0xffff, b.minSp & 0xffff);
        if (System.getProperty("xs.callers") != null) {
            int from = Integer.getInteger("xs.regsFrom", 0), to = Integer.getInteger("xs.regsTo", 0);
            String last = "";
            for (int i = 0; i < Math.min(a.callerLog.size(), b.callerLog.size()); i++) {
                String line = String.format("%s | %s", a.callerLog.get(i), b.callerLog.get(i));
                if (!line.equals(last) ) System.out.printf("it %d: A caller=%s  B caller=%s%n", i + 1, a.callerLog.get(i), b.callerLog.get(i));
                last = line;
            }
        }
        if (logNames != null) {
            String dir = System.getProperty("xs.logdir");
            if (dir != null) {
                java.nio.file.Files.write(java.nio.file.Path.of(dir, "logA.txt"), a.log);
                java.nio.file.Files.write(java.nio.file.Path.of(dir, "logB.txt"), b.log);
            }
            int k = 0;
            while (k < a.log.size() && k < b.log.size() && a.log.get(k).equals(b.log.get(k))) k++;
            System.out.printf("call log: %d calls in A, %d in B, first mismatch at call #%d%n", a.log.size(), b.log.size(), k);
            for (int q = Math.max(0, k - 3); q < k + 6; q++)
                System.out.printf("  #%d  A: %-60s  B: %s%n", q, q < a.log.size() ? a.log.get(q) : "-", q < b.log.size() ? b.log.get(q) : "-");
        }
        if (System.getProperty("xs.shot") != null) {
            var ia = K2geImage.render(a.mem); var ib = K2geImage.render(b.mem);
            var both = new java.awt.image.BufferedImage(330, 156, java.awt.image.BufferedImage.TYPE_INT_RGB);
            var g = both.createGraphics();
            g.setColor(java.awt.Color.GRAY); g.fillRect(0, 0, 330, 156);
            g.drawImage(ia, 2, 2, null); g.drawImage(ib, 168, 2, null); g.dispose();
            var big = new java.awt.image.BufferedImage(990, 468, java.awt.image.BufferedImage.TYPE_INT_RGB);
            var g2 = big.createGraphics(); g2.drawImage(both, 0, 0, 990, 468, null); g2.dispose();
            javax.imageio.ImageIO.write(big, "png", new java.io.File(System.getProperty("xs.shot")));
        }
    }
}
