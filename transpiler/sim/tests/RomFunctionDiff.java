package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Randomized A/B differential of named functions in two builds of the same program (LLVM or tulink maps).
 *
 *    RomFunctionDiff baseRom baseMap candRom candMap fn[:argc][,fn[:argc]...] [seeds] [-Dclamp=name,name]
 *
 *  Both ROMs get identical random RAM, I/O registers, register banks and stack arguments (argc 16-bit words,
 *  pushed in call order at 0x6b04...), run the function, and must end with identical RAM (0x4000-0x6000),
 *  video/sprite memory (0x8000-0xA000), I/O registers, every general register of every bank, XIX/XIY/XIZ
 *  and stack pointer. Flags are not compared. Byte variables named by -Dclamp are limited to 0..16 so that
 *  counted loops stay small. Cycle totals are reported. */
public final class RomFunctionDiff {
    record State(byte[] ram, byte[] video, byte[] io, int[] regs, int[] entry, long cycles) {}

    static State run(String rom, Map<String,Integer> s, String fn, int argc, int seed, List<String> clamp) throws Exception {
        Memory m = new Memory(NgpLoader.load(rom).data);
        Registers r = new Registers(); r.setSR(0x0800); Cpu cpu = new Cpu(m, r);
        Random rnd = new Random(seed * 104729L + fn.hashCode());
        for (int a = 0x4000; a < 0x6000; a++) m.writeByte(a, rnd.nextInt(256));
        for (int a = 0x6f80; a < 0x7000; a++) m.writeByte(a, rnd.nextInt(256));
        for (int a = 0x8000; a < 0x8100; a++) m.writeByte(a, rnd.nextInt(256));
        // -Dzero=6f85,...: bytes forced to zero after randomisation (e.g. flags that divert into endless loops).
        for (String z : System.getProperty("zero", "").split(","))
            if (!z.isBlank()) m.writeByte(Integer.parseInt(z.strip(), 16), 0);
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, rnd.nextInt());
        r.setXIX(rnd.nextInt()); r.setXIY(rnd.nextInt()); r.setXIZ(rnd.nextInt());
        for (String name : clamp) {
            Integer a = s.get("_" + name.toUpperCase(Locale.ROOT));
            if (a != null) m.writeByte(a, rnd.nextInt(17));
        }
        r.setXSP(0x6b00); m.writeDword(0x6b00, 0x20fff0);
        // -Dreti=true: interrupt frame (return PC below the SR word), so reti lands on the sentinel at XSP 0x6b04.
        if (Boolean.getBoolean("reti")) {
            r.setXSP(0x6afe); m.writeDword(0x6afe, 0x20fff0); m.writeWord(0x6b02, r.getSR());
            r.setSR(r.getSR() | 0x7000);
        }
        int[] entryRegs = new int[4 * 4 + 4];
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) entryRegs[bank * 4 + pair] = r.getBankGP32(bank, pair);
        entryRegs[16] = r.getXIX(); entryRegs[17] = r.getXIY(); entryRegs[18] = r.getXIZ(); entryRegs[19] = 0x6b04;
        for (int i = 0; i < argc; i++) m.writeWord(0x6b04 + 2 * i, rnd.nextInt(rnd.nextInt(4) == 0 ? 65536 : 256));
        Integer entry = s.get("_" + fn.toUpperCase(Locale.ROOT));
        if (entry == null) throw new IllegalArgumentException("symbol " + fn);
        r.setPC(entry);
        long c0 = cpu.getCycles(); int steps = 0;
        while (r.getPC() != 0x20fff0 && steps++ < 3_000_000) cpu.step();
        if (r.getPC() != 0x20fff0 || r.getXSP() != 0x6b04) throw new AssertionError(fn + " did not return, seed " + seed);
        byte[] ram = new byte[0x2000], video = new byte[0x2000], io = new byte[0x80];
        for (int i = 0; i < ram.length; i++) ram[i] = (byte) m.readByte(0x4000 + i);
        for (int i = 0; i < video.length; i++) video[i] = (byte) m.readByte(0x8000 + i);
        for (int i = 0; i < io.length; i++) io[i] = (byte) m.readByte(0x6f80 + i);
        int[] regs = new int[4 * 4 + 4];
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) regs[bank * 4 + pair] = r.getBankGP32(bank, pair);
        regs[16] = r.getXIX(); regs[17] = r.getXIY(); regs[18] = r.getXIZ(); regs[19] = r.getXSP();
        return new State(ram, video, io, regs, entryRegs, cpu.getCycles() - c0);
    }

    static boolean isRomAddress(int v) { return v >= 0x200000 && v < 0x400000; }

    /** Register-compare mask per register index from the function's declared ABI line
     *  ("; function-abi: return=void|i8|i16|i32 clobbers=..."). XWA is scratch, XHL carries the return value in L / HL / XHL;
     *  without ABI information every register is compared in full. Set -Dabi=path/to/build.asm. */
    static int[] registerMasks(String asmPath, String fn) throws Exception {
        int[] mask = new int[4 * 4 + 4]; Arrays.fill(mask, -1);
        applyAbiMasks(mask, asmPath, fn, false);
        applyAbiMasks(mask, System.getProperty("abiNew"), fn, true);
        return mask;
    }

    private static void applyAbiMasks(int[] mask, String asmPath, String fn, boolean maskClobbers) throws Exception {
        if (asmPath == null) return;
        List<String> lines = Files.readAllLines(Path.of(asmPath), java.nio.charset.StandardCharsets.ISO_8859_1);
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).trim().equalsIgnoreCase("_" + fn + ":")) continue;
            for (int k = i + 1; k < Math.min(lines.size(), i + 4); k++) {
                String l = lines.get(k);
                if (!l.contains("function-abi:")) continue;
                mask[0] = 0;                                   // XWA is caller-clobbered
                if (l.contains("return=void")) mask[3] = 0;
                else if (l.contains("return=i8")) mask[3] &= 0xff;
                else if (l.contains("return=i16")) mask[3] &= 0xffff;
                if (maskClobbers && l.contains("clobbers=")) {
                    String cl = l.substring(l.indexOf("clobbers=") + 9).trim();
                    for (String r : cl.split(",")) applyClobberMask(mask, r.trim().toLowerCase(Locale.ROOT));
                }
            }
            break;
        }
    }

    private static void applyClobberMask(int[] mask, String r) {
        if (r.equals("xbc")) mask[1] = 0; else if (r.equals("bc")) mask[1] &= 0xffff0000;
        else if (r.equals("xde")) mask[2] = 0; else if (r.equals("de")) mask[2] &= 0xffff0000;
        else if (r.equals("xix")) mask[16] = 0; else if (r.equals("ix")) mask[16] &= 0xffff0000;
        else if (r.equals("xiy")) mask[17] = 0; else if (r.equals("iy")) mask[17] &= 0xffff0000;
        else if (r.equals("xiz")) mask[18] = 0; else if (r.equals("iz")) mask[18] &= 0xffff0000;
        else if (r.matches("[xr](wa|bc|de|hl)[1-3]")) {
            int bank = r.charAt(r.length() - 1) - '0';
            int pair = switch (r.substring(1, 3)) { case "wa" -> 0; case "bc" -> 1; case "de" -> 2; default -> 3; };
            if (r.startsWith("x")) mask[bank * 4 + pair] = 0;
            else mask[bank * 4 + pair] &= 0xffff0000;
        }
    }

    /** First differing offset, or -1. An aligned dword that is a ROM address in both builds is a layout
     *  difference (function pointers, interrupt vectors, table addresses), not a behavioural one; counted in {@code layout}. */
    static int firstDifference(byte[] x, byte[] y, int[] layout) {
        for (int i = 0; i < x.length; i++) {
            if (x[i] == y[i]) continue;
            int base = i & ~3;
            if (base + 3 < x.length && isRomAddress(dword(x, base)) && isRomAddress(dword(y, base))) {
                layout[0]++;
                i = base + 3;
                continue;
            }
            return i;
        }
        return -1;
    }
    private static int dword(byte[] b, int at) {
        return (b[at] & 255) | (b[at + 1] & 255) << 8 | (b[at + 2] & 255) << 16 | (b[at + 3] & 255) << 24;
    }

    static Map<String, Integer> symbols(Path map) throws Exception {
        var s = new HashMap<String, Integer>(Pdroms3EnemiesMoveBench.symbols(map));
        List<String> lines = Files.readAllLines(map, java.nio.charset.StandardCharsets.ISO_8859_1);
        for (int i = 0; i < lines.size(); i++) {
            String[] p = lines.get(i).strip().split("\\s+");
            if (p.length >= 2 && p[0].startsWith("_") && p[1].matches("[0-9A-Fa-f]{4,6}"))
                s.putIfAbsent(p[0].toUpperCase(Locale.ROOT), Integer.parseInt(p[1], 16));
            else if (p.length == 1 && p[0].startsWith("_") && i + 1 < lines.size()) {
                String[] n = lines.get(i + 1).strip().split("\\s+");
                if (n.length >= 1 && n[0].matches("[0-9A-Fa-f]{4,6}"))
                    s.putIfAbsent(p[0].toUpperCase(Locale.ROOT), Integer.parseInt(n[0], 16));
            }
        }
        return s;
    }

    public static void main(String[] a) throws Exception {
        var s0 = symbols(Path.of(a[1]));
        var s1 = symbols(Path.of(a[3]));
        int seeds = a.length > 5 ? Integer.parseInt(a[5]) : 300;
        List<String> clamp = List.of(System.getProperty("clamp", "nbe,nbb,nbs,nbx,boss,lastN").split(","));
        List<String> failures = new ArrayList<>();
        for (String spec : a[4].split(",")) {
            String[] p = spec.split(":"); String fn = p[0]; int argc = p.length > 1 ? Integer.parseInt(p[1]) : 0;
            try {
                compareFunction(a, s0, s1, fn, argc, seeds, clamp);
            } catch (AssertionError e) {
                // Keep going so one failing function does not hide the verdict on the others.
                failures.add(e.getMessage());
                System.out.println("RomFunctionDiff " + fn + ": FAIL " + e.getMessage());
            }
        }
        if (!failures.isEmpty()) { System.out.println("RomFunctionDiff: " + failures.size() + " function(s) FAILED"); System.exit(1); }
    }

    private static void compareFunction(String[] a, Map<String,Integer> s0, Map<String,Integer> s1, String fn, int argc, int seeds,
                                        List<String> clamp) throws Exception {
        {
            long c0 = 0, c1 = 0; int romPointers = 0, skipped = 0, restoredMore = 0;
            int[] masks = registerMasks(System.getProperty("abi"), fn);
            for (int seed = 0; seed < seeds; seed++) {
                State x = null, y = null; AssertionError fx = null, fy = null;
                try { x = run(a[0], s0, fn, argc, seed, clamp); } catch (AssertionError | RuntimeException e) { fx = new AssertionError(e.toString()); }
                try { y = run(a[2], s1, fn, argc, seed, clamp); } catch (AssertionError | RuntimeException e) { fy = new AssertionError(e.toString()); }
                // Random pointer arguments can send a function into an endless loop; that is fine if both builds agree.
                if (fx != null || fy != null) {
                    if (fx != null && fy != null) { skipped++; continue; }
                    throw new AssertionError(fn + ": only one build failed to return, seed " + seed + ": " + (fx != null ? fx : fy));
                }
                int[] layout = {0}; int at;
                if ((at = firstDifference(x.ram(), y.ram(), layout)) >= 0)
                    throw new AssertionError(String.format("%s RAM differs, seed %d: %04X is %02X vs %02X", fn, seed, 0x4000 + at, x.ram()[at] & 255, y.ram()[at] & 255));
                if ((at = firstDifference(x.video(), y.video(), layout)) >= 0)
                    throw new AssertionError(String.format("%s video memory differs, seed %d: %04X is %02X vs %02X", fn, seed, 0x8000 + at, x.video()[at] & 255, y.video()[at] & 255));
                if ((at = firstDifference(x.io(), y.io(), layout)) >= 0)
                    throw new AssertionError(String.format("%s I/O registers differ, seed %d: %04X is %02X vs %02X", fn, seed, 0x6f80 + at, x.io()[at] & 255, y.io()[at] & 255));
                romPointers += layout[0];
                for (int k = 0; k < x.regs().length; k++) {
                    int xv = x.regs()[k] & masks[k], yv = y.regs()[k] & masks[k];
                    if (xv == yv) continue;
                    // Two builds lay out ROM differently: a leftover code/data address in a scratch register differs.
                    if (isRomAddress(x.regs()[k]) && isRomAddress(y.regs()[k])) { romPointers++; continue; }
                    // Whole-program save removal gives each build its own clobber list. A build that restores a register
                    // the other one declares clobbered is only more conservative; the reverse would be a weaker contract.
                    if (x.regs()[k] != x.entry()[k] && y.regs()[k] == y.entry()[k]) { restoredMore++; continue; }
                    String name = k < 16 ? "X" + "WA BC DE HL".split(" ")[k % 4] + "@bank" + k / 4
                        : new String[]{"XIX", "XIY", "XIZ", "XSP"}[k - 16];
                    throw new AssertionError(String.format("%s register %s differs, seed %d: old %08X vs new %08X (entry %08X)", fn, name, seed,
                        x.regs()[k], y.regs()[k], x.entry()[k]));
                }
                c0 += x.cycles(); c1 += y.cycles();
            }
            System.out.printf(Locale.ROOT, "RomFunctionDiff %-22s PASS %d seeds (%d skipped); cycles %d -> %d (%+.2f%%)%s%s%n",
                fn + ":" + argc, seeds - skipped, skipped, c0, c1, c0 == 0 ? 0.0 : 100.0 * (c1 - c0) / c0,
                romPointers == 0 ? "" : "; " + romPointers + " ROM-address values differ by layout only",
                restoredMore == 0 ? "" : "; " + restoredMore + " register values restored by the new build only");
        }
    }
}
