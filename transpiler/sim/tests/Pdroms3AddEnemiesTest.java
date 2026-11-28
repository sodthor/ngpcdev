package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Before/after actual enemy creation, including rush division and random state. */
public final class Pdroms3AddEnemiesTest {
    private record Result(List<Integer> output, long cycles, int type) {}
    private static Result run(String rom, String map, int seed) throws Exception {
        Pdroms3ShootTest.symbols.clear();
        for (String line : Files.readAllLines(Path.of(map))) {
            String[] p = line.strip().split("\\s+");
            if (p.length >= 3 && p[0].startsWith("_") && p[1].equals("Int"))
                Pdroms3ShootTest.symbols.put(p[0], Integer.parseInt(p[2], 16));
        }
        var m = new Memory(NgpLoader.load(rom).data); var r = new Registers();
        Pdroms3ShootTest.memory = m; Pdroms3ShootTest.registers = r;
        r.setSR(0x800); Pdroms3ShootTest.cpu = new Cpu(m, r);
        var random = new Random(seed);
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXIX(random.nextInt()); r.setXIY(random.nextInt()); r.setXIZ(random.nextInt());
        m.writeDword(Pdroms3ShootTest.address("RAND_RandomData"), seed);
        m.writeWord(Pdroms3ShootTest.address("t_enmy"), 32);
        m.writeWord(Pdroms3ShootTest.address("p_enmy"), 1);
        long start = Pdroms3ShootTest.cpu.getCycles();
        Pdroms3ShootTest.call("addEnnemies");
        long cycles = Pdroms3ShootTest.cpu.getCycles() - start;
        var out = new ArrayList<Integer>();
        int count = m.readByte(Pdroms3ShootTest.address("nbe"));
        if (count < 3 || count > 5) throw new AssertionError("enemy count");
        out.add(count);
        int enemy = Pdroms3ShootTest.address("enmy"), type = m.readByte(enemy + 8);
        for (int i = 0; i < count; i++) {
            if (m.readByte(enemy + i * 10) != (type == 0 ? ((i + 1) * 256 / (count + 1)) : 224))
                throw new AssertionError("enemy x oracle");
            if (m.readByte(enemy + i * 10 + 1) != (type == 0 ? 248 : 224)) throw new AssertionError("enemy y oracle");
            for (int j = 0; j < 10; j++) out.add(m.readByte(enemy + i * 10 + j));
        }
        for (String name : List.of("lastN", "curEnmy")) out.add(m.readByte(Pdroms3ShootTest.address(name)));
        out.add(m.readDword(Pdroms3ShootTest.address("RAND_RandomData")));
        for (int at = 0x8200; at < 0x8300; at++) out.add(m.readByte(at));
        for (int at = 0xa000; at < 0xc000; at++) out.add(m.readByte(at));
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++)
            if (bank != 0 || pair != 0 && pair != 3) out.add(r.getBankGP32(bank, pair));
        out.addAll(List.of(r.getXIX(), r.getXIY(), r.getXIZ(), r.getXSP()));
        return new Result(out, cycles, type);
    }
    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("baseline ROM/map candidate ROM/map");
        long beforeCycles = 0, afterCycles = 0; int rush = 0, curve = 0;
        for (int seed = 0; seed < 64; seed++) {
            var before = run(args[0], args[1], seed * 1234567);
            var after = run(args[2], args[3], seed * 1234567);
            if (!before.output.equals(after.output)) throw new AssertionError("enemy creation differential seed=" + seed);
            if (after.type == 0) rush++; else curve++;
            beforeCycles += before.cycles; afterCycles += after.cycles;
        }
        if (rush == 0 || curve == 0) throw new AssertionError("both paths exercised");
        System.out.printf("Pdroms3AddEnemiesTest: PASS (64 seeds; %d rush, %d curve; enemy oracle, random/tile/palette/caller state); mean modeled cycles %.1f -> %.1f (%+.2f%%)%n",
            rush, curve, beforeCycles / 64.0, afterCycles / 64.0, 100.0 * (afterCycles - beforeCycles) / beforeCycles);
    }
}