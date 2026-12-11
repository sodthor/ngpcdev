package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Runs the PDROMS4 line() ROM function against a Java Bresenham/setPixel oracle. */
public final class Pdroms4LineTest {
    private static int[] ram(Memory m) {
        int[] out = new int[0x4000];
        for (int i = 0; i < out.length; i++) out[i] = m.readByte(0x7000 + i);
        return out;
    }
    private static void setPixel(int[] ram, int x, int y, int c, int[][] masks, int[] umasks) {
        if (x < 0 || y < 0 || x > 127 || y > 127) return;
        int x0 = 7 - (x & 7);
        int at = 2 * (((x & 0xfff8) + ((y & 0xfff8) << 4)) + (y & 7));
        int tile = ram[at] | (ram[at + 1] << 8);
        tile = (tile & umasks[x0]) | masks[x0][c];
        ram[at] = tile & 255; ram[at + 1] = (tile >> 8) & 255;
    }
    private static void line(int[] ram, int x1, int y1, int x2, int y2, int c, int[][] masks, int[] umasks) {
        if ((x1 < 0 || y1 < 0 || x1 > 127 || y1 > 127) && (x2 < 0 || y2 < 0 || x2 > 127 || y2 > 127)) {
            int mx = (x1 + x2) >> 1, my = (y1 + y2) >> 1;
            if (mx < 0 || my < 0 || mx > 127 || my > 127) return;
        }
        int dx = x2 - x1, dy = y2 - y1, inx = dx > 0 ? 1 : -1, iny = dy > 0 ? 1 : -1, e;
        dx = Math.abs(dx); dy = Math.abs(dy);
        if (dx >= dy) {
            dy <<= 1; e = dy - dx; dx <<= 1;
            while (x1 != x2) { setPixel(ram, x1, y1, c, masks, umasks); if (e >= 0) { y1 += iny; e -= dx; } e += dy; x1 += inx; }
        } else {
            dx <<= 1; e = dx - dy; dy <<= 1;
            while (y1 != y2) { setPixel(ram, x1, y1, c, masks, umasks); if (e >= 0) { x1 += inx; e -= dy; } e += dx; y1 += iny; }
        }
        setPixel(ram, x1, y1, c, masks, umasks);
    }
    public static void main(String[] args) throws Exception {
        Path rom = Path.of(args[0]), map = Path.of(args[1]);
        var symbols = new HashMap<String, Integer>();
        for (String line : Files.readAllLines(map)) {
            String[] p = line.strip().split("\\s+");
            if (p.length >= 3 && p[0].startsWith("_") && p[1].equals("Int")) symbols.put(p[0].toUpperCase(Locale.ROOT), Integer.parseInt(p[2],16));
        }
        var image = NgpLoader.load(rom.toString()).data;
        var probe = new Memory(image);
        int[][] masks = new int[8][4]; int[] umasks = new int[8];
        for (int i = 0; i < 8; i++) {
            umasks[i] = probe.readWord(symbols.get("_UMASKS") + 2 * i);
            for (int c = 0; c < 4; c++) masks[i][c] = probe.readWord(symbols.get("_MASKS") + 8 * i + 2 * c);
        }
        var random = new Random(7);
        int bad = 0, cases = 0;
        int[][] fixed = {{10,10,100,50,1},{100,50,10,10,2},{10,10,50,100,3},{50,100,10,10,1},{64,64,64,64,2},{-20,20,90,100,1},{20,-20,100,90,3},{64,64,300,300,1},{0,0,127,127,1},{127,0,0,127,2}};
        for (int n = 0; n < 400; n++) {
            int[] a = n < fixed.length ? fixed[n] : new int[]{random.nextInt(160) - 16, random.nextInt(160) - 16, random.nextInt(160) - 16, random.nextInt(160) - 16, random.nextInt(4)};
            var m = new Memory(image); var r = new Registers();
            r.setXSP(0x6b00); m.writeDword(0x6b00, 0x20fff0);
            for (int i = 0; i < 5; i++) m.writeWord(0x6b04 + 2 * i, a[i] & 0xffff);
            r.setPC(symbols.get("_LINE")); var cpu = new Cpu(m, r);
            int steps = 0; while (r.getPC() != 0x20fff0 && steps++ < 2000000) cpu.step();
            int[] expected = new int[0x4000]; line(expected, a[0], a[1], a[2], a[3], a[4], masks, umasks);
            int[] actual = ram(m); cases++;
            if (r.getPC() != 0x20fff0 || r.getXSP() != 0x6b04 || !Arrays.equals(expected, actual)) {
                if (bad++ < 8) System.out.println("MISMATCH " + Arrays.toString(a) + " pc=" + Integer.toHexString(r.getPC()) + " sp=" + Integer.toHexString(r.getXSP()));
            }
        }
        System.out.println("Pdroms4LineTest: " + (bad == 0 ? "PASS" : "FAIL") + " (" + cases + " cases, " + bad + " bad)");
        if (bad != 0) System.exit(1);
    }
}
