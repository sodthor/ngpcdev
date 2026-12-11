package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Runs gear() in two ROMs (e.g. -O0 vs -O1 builds) and compares the tile RAM. */
public final class Pdroms4GearTest {
    private static int sym(Path map, String name) throws Exception {
        for (String line : Files.readAllLines(map)) {
            String[] p = line.strip().split("\\s+");
            if (p.length >= 3 && p[0].equalsIgnoreCase(name) && p[1].equals("Int")) return Integer.parseInt(p[2], 16);
        }
        throw new IllegalStateException(name);
    }
    private static int[] run(Path rom, Path map, int[] a) throws Exception {
        var m = new Memory(NgpLoader.load(rom.toString()).data); var r = new Registers();
        r.setXSP(0x6b00); m.writeDword(0x6b00, 0x20fff0);
        m.writeDword(0x6b04, a[0]); m.writeDword(0x6b08, a[1]);
        for (int i = 2; i < 8; i++) m.writeWord(0x6b0c + 2 * (i - 2), a[i]);
        r.setPC(sym(map, "_gear")); var cpu = new Cpu(m, r);
        int steps = 0, line = sym(map, "_line");
        while (r.getPC() != 0x20fff0 && steps++ < 20000000) {
            if (System.getProperty("trace") != null && r.getPC() == line) {
                int sp = r.getXSP();
                System.out.println("line(" + (short) m.readWord(sp + 4) + "," + (short) m.readWord(sp + 6) + "," + (short) m.readWord(sp + 8) + "," + (short) m.readWord(sp + 10) + ")");
            }
            cpu.step();
        }
        int[] out = new int[0x4000 + 1];
        for (int i = 0; i < 0x4000; i++) out[i] = m.readByte(0x7000 + i);
        out[0x4000] = r.getPC() == 0x20fff0 ? 1 : 0;
        return out;
    }
    public static void main(String[] args) throws Exception {
        int[][] cases = {{36,36,16,20,0,64,3,2},{64,64,16,20,100,64,3,3},{78,118,32,38,37,32,3,2},{64,64,12,16,511,64,3,1}};
        for (int[] a : cases) {
            int[] x = run(Path.of(args[0]), Path.of(args[1]), a), y = run(Path.of(args[2]), Path.of(args[3]), a);
            int diff = 0, setX = 0, setY = 0;
            for (int i = 0; i < 0x4000; i++) { if (x[i] != y[i]) diff++; if (x[i] != 0) setX++; if (y[i] != 0) setY++; }
            System.out.println(Arrays.toString(a) + " returned=" + x[0x4000] + "/" + y[0x4000] + " diffBytes=" + diff + " nonzero=" + setX + "/" + setY);
        }
    }
}
