package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Pixel-overlap oracle, independent of the C clipping predicates. */
public final class Pdroms3EnemyBorderTest {
    private static boolean visible(int x, int y) {
        for (int dy = 0; dy < 8; dy++) for (int dx = 0; dx < 8; dx++)
            if (x + dx >= 0 && x + dx < 160 && y + dy >= 0 && y + dy < 152) return true;
        return false;
    }
    public static void main(String[] args) throws Exception {
        boolean cc900 = Arrays.asList(args).contains("--cc900");
        boolean report = Arrays.asList(args).contains("--report");
        Pdroms3ShootTest.symbols.clear();
        for (String line : Files.readAllLines(Path.of(args[1]))) {
            String[] p = line.trim().split("\\s+");
            if (p.length >= 3 && p[0].startsWith("_") && p[1].equals("Int"))
                Pdroms3ShootTest.symbols.put(p[0], Integer.parseInt(p[2], 16));
            else if (cc900 && p.length >= 3 && p[0].startsWith("_") && p[1].matches("[0-9A-Fa-f]+"))
                Pdroms3ShootTest.symbols.put(p[0].toUpperCase(Locale.ROOT), Integer.parseInt(p[1], 16));
        }
        Memory memory = new Memory(NgpLoader.load(args[0]).data);
        Registers registers = new Registers(); registers.setSR(0x0800);
        Cpu cpu = new Cpu(memory, registers);
        Pdroms3ShootTest.memory = memory; Pdroms3ShootTest.registers = registers; Pdroms3ShootTest.cpu = cpu;
        Pdroms3ShootTest.call("loadGfx", 0);
        Pdroms3ShootTest.call("loadCommon");
        int enemy = Pdroms3ShootTest.address("enmy"), player = Pdroms3ShootTest.address("player");
        memory.writeByte(player + 1, 100); memory.writeByte(player + 5, 0);
        memory.writeByte(Pdroms3ShootTest.address("nbe"), 1);
        int checks = 0, failures = 0;
        long cycles = 0;
        String firstFailure = null;
        for (int type = 0; type < 3; type++) {
            memory.writeByte(Pdroms3ShootTest.address("curEnmy"), type);
            int image = Pdroms3ShootTest.address("eImg") + type * (cc900 ? 34 : 40);
            int width = memory.readWord(image); // LLVM's padded SOD_IMG layout
            if (width != 3 || memory.readWord(image + 2) != 2)
                throw new AssertionError("enemy image dimensions/layout " + width);
            int tile = memory.readWord(Pdroms3ShootTest.address("t_enmy"));
            for (int scroll : new int[]{0, 48, 96}) {
                memory.writeByte(Pdroms3ShootTest.address("scr1_x"), scroll);
                memory.writeByte(player, scroll + 80);
                for (int x : new int[]{0, 1, 7, 8, 9, 47, 48, 49, 95, 96, 97, 152, 159, 160, 167, 208, 255})
                    for (int y : new int[]{248, 249, 250, 251, 252, 253, 254, 255, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 144, 151, 152, 159, 160}) {
                        memory.writeByte(enemy, x); memory.writeByte(enemy + 1, y);
                        List<int[]> expected = new ArrayList<>();
                        int centerY = y >= 248 ? y - 256 : y;
                        for (int col = 0; col < 2; col++) for (int row = 0; row < 2; row++) {
                            int sx = x - 8 + col * 8 - scroll, sy = centerY - 8 + row * 8;
                            if (visible(sx, sy)) expected.add(new int[]{tile + col + row * width, sx & 255, sy & 255});
                        }
                        long start = cpu.getCycles();
                        Pdroms3ShootTest.call("showSprites");
                        cycles += cpu.getCycles() - start;
                        List<int[]> actual = new ArrayList<>();
                        for (int slot = 18; slot < 64; slot++) {
                            int at = 0x8800 + slot * 4, entry = memory.readWord(at);
                            int id = entry & 511;
                            if ((entry & 0x1800) != 0 && (id == tile || id == tile + 1 || id == tile + width || id == tile + width + 1))
                                actual.add(new int[]{id, memory.readByte(at + 2), memory.readByte(at + 3)});
                        }
                        String want = Arrays.deepToString(expected.toArray()), got = Arrays.deepToString(actual.toArray());
                        if (report && type == 0 && scroll == 0 && x == 48 && (y >= 249 || y <= 9))
                            System.out.println("center=48," + y + " pixel-overlap=" + want + " emitted=" + got);
                        if (!want.equals(got)) {
                            failures++;
                            if (firstFailure == null) firstFailure = "type=" + type + " scroll=" + scroll + " center=" + x + "," + y + " expected=" + want + " actual=" + got;
                        }
                        if (memory.readByte(enemy) != x || memory.readByte(enemy + 1) != y)
                            throw new AssertionError("render changed enemy world coordinates");
                        checks++;
                    }
            }
        }
        if (failures != 0 && !report) throw new AssertionError(failures + "/" + checks + " border states failed; first: " + firstFailure);
        if (failures != 0) {
            System.out.println("Border diagnostic (" + (cc900 ? "CC900" : "LLVM") + "): " + failures + "/" + checks + " differ from pixel-overlap oracle; first: " + firstFailure);
            System.out.printf("Diagnostic renderer mean: %.1f modeled cycles (identical %d seeded border states)%n", (double)cycles/checks, checks);
            return;
        }
        System.out.printf("Pdroms3EnemyBorderTest: PASS (%d border states, all 3 images, 3 scrolls; mean %.1f modeled renderer cycles)%n", checks, (double)cycles/checks);
    }
}