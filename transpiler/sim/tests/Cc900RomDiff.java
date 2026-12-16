package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Randomized differential check of two cc900-built PDROMS3 ROMs (tulink maps).
 *
 *    Cc900RomDiff baseRom baseMap candRom candMap [seeds]
 *
 *  Both ROMs get the same random game state, run showSprites and showScore, and must end with
 *  identical RAM (stack excluded), video/sprite memory, general registers and return value.
 *  Flags are not compared: the optimizer may replace flag-setting shifts when the flags are dead.
 *  Cycle totals are reported. */
public final class Cc900RomDiff {
    record State(byte[] ram, byte[] video, int[] regs, long cycles, boolean videoTouched) {}

    static int addr(Map<String,Integer> s, String name) {
        Integer v = s.get("_" + name.toUpperCase(Locale.ROOT));
        if (v == null) throw new IllegalArgumentException("symbol " + name);
        return v;
    }

    static State run(String rom, Map<String,Integer> s, int seed, String fn) throws Exception {
        Memory m = new Memory(NgpLoader.load(rom).data);
        Registers r = new Registers(); r.setSR(0x0800); Cpu cpu = new Cpu(m, r);
        Random rnd = new Random(seed * 7919L + fn.hashCode());
        for (int a = 0x4000; a < 0x6000; a++) m.writeByte(a, rnd.nextInt(256));
        for (int a = 0x8000; a < 0x8040; a++) m.writeByte(a, rnd.nextInt(256));
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, rnd.nextInt());
        r.setXIX(rnd.nextInt()); r.setXIY(rnd.nextInt()); r.setXIZ(rnd.nextInt());
        byte[] before = new byte[0x2000];
        for (int i = 0; i < before.length; i++) before[i] = (byte) m.readByte(0x8000 + i);

        m.writeByte(addr(s, "nbe"), rnd.nextInt(17));
        m.writeByte(addr(s, "boss"), rnd.nextInt(4) == 0 ? 1 : 0);
        m.writeByte(addr(s, "nbs"), rnd.nextInt(17));
        m.writeByte(addr(s, "nbs") + 1, rnd.nextInt(17));
        for (int i = 0; i < 3; i++) m.writeByte(addr(s, "nbx") + i, rnd.nextInt(17));
        m.writeByte(addr(s, "nbb"), rnd.nextInt(5));
        m.writeByte(addr(s, "curEnmy"), rnd.nextInt(3));
        m.writeByte(addr(s, "player") + 5, rnd.nextInt(40));
        int[] args = {rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(80)};

        r.setXSP(0x6b00); m.writeDword(0x6b00, 0x20fff0);
        if (fn.equals("showScore")) for (int i = 0; i < args.length; i++) m.writeWord(0x6b04 + 2 * i, args[i]);
        r.setPC(addr(s, fn));
        long c0 = cpu.getCycles(); int steps = 0;
        while (r.getPC() != 0x20fff0 && steps++ < 3_000_000) cpu.step();
        if (r.getPC() != 0x20fff0 || r.getXSP() != 0x6b04) throw new AssertionError(fn + " did not return, seed " + seed);

        byte[] ram = new byte[0x2000], video = new byte[0x2000];
        for (int i = 0; i < ram.length; i++) ram[i] = (byte) m.readByte(0x4000 + i);
        boolean touched = false;
        for (int i = 0; i < video.length; i++) { video[i] = (byte) m.readByte(0x8000 + i); touched |= video[i] != before[i]; }
        int[] regs = new int[4 * 4 + 3];
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) regs[bank * 4 + pair] = r.getBankGP32(bank, pair);
        regs[16] = r.getXIX(); regs[17] = r.getXIY(); regs[18] = r.getXIZ();
        return new State(ram, video, regs, cpu.getCycles() - c0, touched);
    }

    public static void main(String[] a) throws Exception {
        var s0 = Pdroms3EnemiesMoveBench.symbols(Path.of(a[1]));
        var s1 = Pdroms3EnemiesMoveBench.symbols(Path.of(a[3]));
        int seeds = a.length > 4 ? Integer.parseInt(a[4]) : 500;
        for (String fn : new String[]{"showSprites", "showScore"}) {
            long c0 = 0, c1 = 0; int touched = 0;
            for (int seed = 0; seed < seeds; seed++) {
                State x = run(a[0], s0, seed, fn), y = run(a[2], s1, seed, fn);
                if (!Arrays.equals(x.ram(), y.ram())) throw new AssertionError(fn + " RAM differs, seed " + seed);
                if (!Arrays.equals(x.video(), y.video())) throw new AssertionError(fn + " video/sprite memory differs, seed " + seed);
                if (!Arrays.equals(x.regs(), y.regs())) throw new AssertionError(fn + " registers differ, seed " + seed
                    + " " + Arrays.toString(x.regs()) + " vs " + Arrays.toString(y.regs()));
                c0 += x.cycles(); c1 += y.cycles(); if (x.videoTouched()) touched++;
            }
            System.out.printf(Locale.ROOT, "Cc900RomDiff %-11s PASS %d seeds (%d wrote video memory); cycles %d -> %d (%+.2f%%)%n",
                fn, seeds, touched, c0, c1, 100.0 * (c1 - c0) / c0);
        }
    }
}
