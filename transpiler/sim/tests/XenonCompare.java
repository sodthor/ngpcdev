package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/**
 * Frame-synchronous differential run of two Xenon ROMs (cc900 vs LLVM build).
 *
 * Both machines get the same stubbed I/O, one injected VBlank per frame and the
 * same joypad script. Just before each VBlank the visible output (palettes,
 * sprite RAM, both scroll planes, tile RAM) is hashed; the first frame where the
 * two differ is reported with the first differing addresses. Also tracks the
 * lowest stack pointer reached, which is the real headroom check.
 *
 * Usage: XenonCompare <romA> <romB> <frames> [mapB]
 *        XenonCompare <rom> - <frames> [map]     (single ROM, no comparison)
 */
public final class XenonCompare {
    static final int[] KEYS = {0x00, 0x10, 0x00, 0x10, 0x00};  // A taps
    static final class Run {
        final Memory mem; final Registers reg = new Registers(); final Cpu cpu;
        final long[] instr = {0};
        int joypad;
        int minSp = Integer.MAX_VALUE;
        long nextVbl; int frame;
        boolean inIsr; int isrSp;
        long idleFrames; long isrCycles; HashMap<Integer, Long> profile; long entries;
        int countPcA = -1, countPcB = -1; Run countOwnerA, countOwnerB;
        Run(String rom) throws Exception {
            var r = NgpLoader.load(rom);
            mem = new Memory(r.data);
            cpu = new Cpu(mem, reg);
            mem.setIoDevice(new Memory.IoDevice() {
                public int read(int a) {
                    if (a == 0x6F82) return joypad;
                    if (a == 0x6F85) return 0;
                    if (a == 0x6F91) return 0x10;       // OS_VERSION: colour hardware
                    if (a == 0x6F87) return 1;
                    if (a == 0x00BC) return 0;
                    if (a == 0x70DE) return (int) (instr[0] & 0xFF);
                    if (a == 0x6C58) return 2;          // BIOS card type: 16 Mbit
                    return -1;
                }
                public void write(int a, int v) {}
            });
            cpu.setSwiHandler((n, regs, m) -> true);
            NgpLoader.init(r, mem, reg);
            nextVbl = NgpcTiming.CYCLES_PER_FRAME;
            minSp = reg.getXSP();
        }
        /** Run until the next VBlank is due; then inject it. Returns false at halt. */
        final int[] ring = new int[64]; int ringAt; boolean reported, bankReported;
        void runFrame() {
            long startInstr = instr[0];
            while (cpu.getCycles() < nextVbl) {
                if (inIsr && reg.getXSP() > isrSp) inIsr = false;
                ring[ringAt++ & 63] = reg.getPC();
                if (reg.getPC() >= 0xFF0000) {          // BIOS routine: return at once
                    int sp = reg.getXSP();
                    reg.setPC(mem.readDword(sp) & 0xFFFFFF);
                    reg.setXSP(sp + 4);
                    continue;
                }
                int before = reg.getPC();
                long cyBefore = cpu.getCycles();
                if (profile != null) profile.merge(before, 0L, Long::sum);
                if (before == countPcA && this == countOwnerA || before == countPcB && this == countOwnerB) entries++;
                cpu.step(); instr[0]++;
                if (inIsr) isrCycles += cpu.getCycles() - cyBefore;
                if (profile != null) profile.merge(before, cpu.getCycles() - cyBefore, Long::sum);
                {
                    int now = reg.getPC();
                    if (before >= 0x200000 && now < 0x200000 && now < 0xFF0000 && now != 0)
                        throw new IllegalStateException(String.format("left ROM: %06X -> %06X sp=%06X inIsr=%b recent=%s", before, now, reg.getXSP(), inIsr, recent()));
                }
                if (cpu.isHalted()) throw new IllegalStateException(String.format("CPU halted at PC=%06X; recent PCs: %s", reg.getPC(), recent()));
                if (instr[0] - startInstr > 5_000_000L)
                    throw new IllegalStateException(String.format("no progress: PC=%06X cycles=%d", reg.getPC(), cpu.getCycles()));
                int sp = reg.getXSP();
                if (sp < 0x6000 && sp >= 0 && !reported) {
                    reported = true;
                    System.out.printf("STACK ESCAPE at frame %d sp=%06X pc=%06X recent=%s%n", frame, sp, reg.getPC(), recent());
                    StringBuilder bs = new StringBuilder();
                    int pcB = ring[(ringAt - 1) & 63];
                    for (int q = 0; q < 12; q++) bs.append(String.format("%02X ", mem.readByte(pcB + q) & 0xff));
                    System.out.println("  bytes at last pc " + Integer.toHexString(pcB) + ": " + bs + " regs " + reg);
                }
                if (sp < minSp && sp >= 0x4000) minSp = sp;
            }
        }
        String recent() {
            StringBuilder sb = new StringBuilder();
            for (int i = 64; i >= 1; i--) sb.append(String.format("%06X ", ring[(ringAt - i) & 63]));
            return sb.toString();
        }
        long hashOutput() {
            long h = 1469598103934665603L;
            for (int a = 0x8000; a < 0xC000; a++) {
                if (a >= 0x8000 && a < 0x8100 && (a & ~3) == 0x8008) continue; // raster counter registers
                h = (h ^ (mem.readByte(a) & 0xff)) * 1099511628211L;
            }
            return h;
        }
        void vbl() {
            nextVbl += NgpcTiming.CYCLES_PER_FRAME;
            frame++;
            int h = mem.readDword(0x6FCC) & 0xFFFFFF;
            if (System.getProperty("xc.verbose") != null)
                System.out.printf("VBL %d handler=%06X pc=%06X sp=%06X inIsr=%b%n", frame, h, reg.getPC(), reg.getXSP(), inIsr);
            if (h != 0 && !inIsr) {
                int xsp = reg.getXSP() - 2; mem.writeWord(xsp, reg.getSR());
                xsp -= 4; mem.writeDword(xsp, reg.getPC()); reg.setXSP(xsp); reg.setPC(h); cpu.interruptEntry();
                inIsr = true; isrSp = xsp;
            }
        }
    }

    static int joy(int frame, String script) {
        if (script == null) return 0;
        int phase = (frame / 6) % script.length();
        char c = script.charAt(phase);
        int v = 0;
        if (c == 'A' && frame % 6 < 3) v |= 0x10;
        else if (c == 'B' && frame % 6 < 3) v |= 0x20;
        else if (c == 'U') v |= 0x01; else if (c == 'D') v |= 0x02;
        else if (c == 'L') v |= 0x04; else if (c == 'R') v |= 0x08;
        else if (c == 'F') v |= 0x10;
        else if (c == 'O' && frame % 6 < 3) v |= 0x40;
        return v;
    }

    public static void main(String[] args) throws Exception {
        String a = args[0], b = args[1];
        int frames = Integer.parseInt(args[2]);
        String script = args.length > 3 ? args[3] : null;
        boolean single = b.equals("-");
        Run ra = new Run(a), rb = single ? null : new Run(b);
        String mapA = System.getProperty("xc.mapA"), mapB = System.getProperty("xc.mapB");
        if (mapA != null) ra.profile = new HashMap<>();
        if (mapB != null && rb != null) rb.profile = new HashMap<>();
        String countName = System.getProperty("xc.count");
        if (countName != null && mapA != null && mapB != null && rb != null) {
            for (var e : new MapSymbols(mapA).byAddr.entrySet()) if (e.getValue().equalsIgnoreCase(countName)) { ra.countPcA = e.getKey(); ra.countOwnerA = ra; }
            for (var e : new MapSymbols(mapB).byAddr.entrySet()) if (e.getValue().equalsIgnoreCase(countName)) { rb.countPcB = e.getKey(); rb.countOwnerB = rb; }
        }
        int firstDiff = -1, equalFrames = 0;
        List<Long> hashesA = new ArrayList<>(), hashesB = new ArrayList<>();
        for (int f = 0; f < frames; f++) {
            int j = joy(f, script);
            ra.joypad = j; if (rb != null) rb.joypad = j;
            try { ra.runFrame(); } catch (RuntimeException e) { System.out.println("A failed at frame " + f + ": " + e.getMessage()); return; }
            if (rb != null) try { rb.runFrame(); } catch (RuntimeException e) { System.out.println("B failed at frame " + f + ": " + e.getMessage()); return; }
            if (rb != null) { hashesA.add(ra.hashOutput()); hashesB.add(rb.hashOutput()); }
            if (rb != null && ra.hashOutput() == rb.hashOutput()) equalFrames++;
            if (rb != null && f >= 100 && f % 100 == 0) {
                String wa = System.getProperty("xc.watchA"), wb = System.getProperty("xc.watchB");
                if (wa != null && wb != null)
                    System.out.printf("frame %d: watch A=%02X B=%02X%n", f, ra.mem.readByte(Integer.parseInt(wa, 16)) & 0xff,
                        rb.mem.readByte(Integer.parseInt(wb, 16)) & 0xff);
                int diffBytes = 0;
                for (int ad = 0x8000; ad < 0xC000; ad++) if (ra.mem.readByte(ad) != rb.mem.readByte(ad)) diffBytes++;
                System.out.printf("frame %d: %d differing output bytes%n", f, diffBytes);
                if (f % 500 == 0 || f == 1400) {
                    int[] bounds = {0x8000, 0x8200, 0x8400, 0x8800, 0x8C00, 0x9000, 0x9800, 0xA000, 0xC000};
                    String[] names = {"regs", "palettes", "(gap)", "sprite-pos", "sprite-col", "scroll1", "scroll2", "tiles"};
                    StringBuilder sb = new StringBuilder("   by region:");
                    for (int rg = 0; rg < names.length; rg++) {
                        int cnt = 0, firstAd = -1;
                        for (int ad = bounds[rg]; ad < bounds[rg + 1]; ad++)
                            if (ra.mem.readByte(ad) != rb.mem.readByte(ad)) { cnt++; if (firstAd < 0) firstAd = ad; }
                        if (cnt > 0) sb.append(String.format(" %s=%d(@%04X A=%02X B=%02X)", names[rg], cnt, firstAd,
                            ra.mem.readByte(firstAd) & 0xff, rb.mem.readByte(firstAd) & 0xff));
                    }
                    System.out.println(sb);
                }
            }
            if (rb != null && firstDiff < 0 && ra.hashOutput() != rb.hashOutput()) {
                firstDiff = f;
                int shown = 0;
                for (int ad = 0x8000; ad < 0xC000 && shown < 24; ad++)
                    if (ra.mem.readByte(ad) != rb.mem.readByte(ad)) {
                        System.out.printf("  first diff frame %d addr %04X A=%02X B=%02X%n", f, ad,
                            ra.mem.readByte(ad) & 0xff, rb.mem.readByte(ad) & 0xff);
                        shown++;
                    }
            }
            String dumpAt = System.getProperty("xc.dumprows");
            if (dumpAt != null && rb != null && f == Integer.parseInt(dumpAt)) {
                for (int plane : new int[]{0x9000, 0x9800})
                    for (int row = 3; row <= 9; row++) {
                        StringBuilder sa = new StringBuilder(), sbb = new StringBuilder();
                        for (int c = 0; c < 20; c++) {
                            sa.append(String.format("%04X ", ra.mem.readWord(plane + (row * 32 + c) * 2) & 0xffff));
                            sbb.append(String.format("%04X ", rb.mem.readWord(plane + (row * 32 + c) * 2) & 0xffff));
                        }
                        System.out.printf("plane %04X row %d%s%n  A %s%n  B %s%n", plane, row, sa.toString().equals(sbb.toString()) ? " SAME" : " DIFF", sa, sbb);
                    }
            }
            ra.vbl(); if (rb != null) rb.vbl();
            String shots = System.getProperty("xc.shots");
            if (shots != null && rb != null && Arrays.asList(shots.split(",")).contains(Integer.toString(f))) {
                var ia = K2geImage.render(ra.mem); var ib = K2geImage.render(rb.mem);
                var both = new java.awt.image.BufferedImage(330, 156, java.awt.image.BufferedImage.TYPE_INT_RGB);
                var g = both.createGraphics();
                g.setColor(java.awt.Color.GRAY); g.fillRect(0, 0, 330, 156);
                g.drawImage(ia, 2, 2, null); g.drawImage(ib, 168, 2, null); g.dispose();
                var big = new java.awt.image.BufferedImage(990, 468, java.awt.image.BufferedImage.TYPE_INT_RGB);
                var g2 = big.createGraphics(); g2.drawImage(both, 0, 0, 990, 468, null); g2.dispose();
                javax.imageio.ImageIO.write(big, "png", new java.io.File("/tmp/xshot_" + f + ".png"));
            }
            if (f % 600 == 599)
                System.out.printf("frame %d: A pc=%06X sp=%04X min=%04X%s%n", f + 1, ra.reg.getPC(), ra.reg.getXSP() & 0xffff,
                    ra.minSp & 0xffff, rb == null ? "" : String.format("  B pc=%06X sp=%04X min=%04X", rb.reg.getPC(), rb.reg.getXSP() & 0xffff, rb.minSp & 0xffff));
        }
        System.out.printf("frames=%d firstDiff=%d minSpA=%04X%s%n", frames, firstDiff, ra.minSp & 0xffff,
            rb == null ? "" : String.format(" minSpB=%04X", rb.minSp & 0xffff));
        for (var side : new Object[][]{{ra, mapA, "A"}, {rb, mapB, "B"}}) {
            Run r = (Run) side[0]; String mp = (String) side[1];
            if (r != null && r.profile != null && System.getProperty("xc.pcdump" + side[2]) != null) {
                try (var w = new java.io.PrintWriter(System.getProperty("xc.pcdump" + side[2]))) {
                    for (var e : new TreeMap<>(r.profile).entrySet()) w.printf("%06X\t%d%n", e.getKey(), e.getValue());
                }
            }
            if (r == null || mp == null || r.profile == null) continue;
            MapSymbols syms = new MapSymbols(mp);
            Map<String, Long> by = new HashMap<>(); long tot = 0;
            for (var e : r.profile.entrySet()) { by.merge(syms.at(e.getKey()), e.getValue(), Long::sum); tot += e.getValue(); }
            System.out.println("profile " + side[2] + " (total " + tot + "):");
            final long total = tot;
            by.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue(), x.getValue())).limit(14)
                .forEach(e -> System.out.printf("   %-28s %12d %5.1f%%%n", e.getKey(), e.getValue(), 100.0 * e.getValue() / total));
        }
        if (rb != null) {
            int bestK = 0, bestN = -1;
            for (int k = -80; k <= 80; k++) {
                int n = 0;
                for (int f = 100; f < hashesA.size(); f++)
                    if (f + k >= 0 && f + k < hashesB.size() && hashesA.get(f).equals(hashesB.get(f + k))) n++;
                if (n > bestN) { bestN = n; bestK = k; }
            }
            System.out.printf("best frame offset B=A%+d: %d of %d frames identical%n", bestK, bestN, hashesA.size() - 100);
        }
        if (rb != null && countName != null) System.out.printf("calls to %s: A=%d B=%d%n", countName, ra.entries, rb.entries);
        if (rb != null) System.out.printf("ISR cycles total A=%d B=%d (avg per frame A=%d B=%d)%n", ra.isrCycles, rb.isrCycles,
            ra.isrCycles / frames, rb.isrCycles / frames);
        if (rb != null) System.out.printf("cycles A=%d B=%d, identical-output frames=%d%n", ra.cpu.getCycles(), rb.cpu.getCycles(), equalFrames);
    }
}
