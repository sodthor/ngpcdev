package sim.tests;

import java.nio.file.*;
import java.util.*;
import sim.*;

/** Same-input real-ROM comparison of text emission and caller-live state. */
public final class Pdroms3PrintHCTest {
    private record Result(List<Integer> state, long cycles) {}
    private static Result execute(String rom, String map, String text, int seed) throws Exception {
        var symbols = new HashMap<String, Integer>();
        for (String line : Files.readAllLines(Path.of(map))) {
            String[] p = line.strip().split("\\s+");
            if (p.length >= 3 && p[0].startsWith("_") && p[1].equals("Int")) symbols.put(p[0].toUpperCase(Locale.ROOT), Integer.parseInt(p[2], 16));
        }
        var memory = new Memory(NgpLoader.load(rom).data); var r = new Registers(); var random = new Random(seed);
        r.setSR(0x800 | (seed & 255));
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXIX(random.nextInt()); r.setXIY(random.nextInt()); r.setXIZ(random.nextInt());
        for (int i = 0; i < text.length(); i++) memory.writeByte(0x6800 + i, text.charAt(i));
        memory.writeByte(0x6800 + text.length(), 0);
        r.setXSP(0x6b00); memory.writeDword(0x6b00, 0x20fff0); memory.writeDword(0x6b04, 0x6800);
        memory.writeWord(0x6b08, seed % 120); memory.writeWord(0x6b0a, seed % 140); memory.writeWord(0x6b0c, seed % 20);
        r.setPC(symbols.get("_PRINTHC")); var cpu = new Cpu(memory, r);
        for (int i = 0; i < 100000; i++) {
            if (r.getPC() == 0x20fff0) {
                var state = new ArrayList<Integer>(); state.add(r.getXHL() & 255);
                // XWA/XHL and returned arithmetic status are caller scratch;
                // retain the declared byte result and every other physical lane.
                r.setXWA(0); r.setXHL(0); r.setSR(0x800);
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(r.getBankGP32(bank, pair));
                state.addAll(List.of(r.getXIX(), r.getXIY(), r.getXIZ(), r.getXSP(), r.getSR()));
                for (int at = 0x4000; at < 0xc000; at++) if (at < 0x6900 || at >= 0x6b00) state.add(memory.readByte(at));
                return new Result(state, cpu.getCycles());
            }
            cpu.step();
        }
        throw new AssertionError("printHC did not return");
    }
    public static void main(String[] args) throws Exception {
        long before = 0, after = 0; int cases = 0;
        for (String text : List.of("", " ", ".", "A", "A B.C", "YOU LOSE", "TRY AGAIN", "WWW.PDROMS.COM COMPO", "ENJOY THE PICTURES"))
            for (int seed = 0; seed < 32; seed++) {
                Result a = execute(args[0], args[1], text, seed), b = execute(args[2], args[3], text, seed);
                if (!a.state().equals(b.state())) throw new AssertionError("printHC live state/result/RAM " + text + seed);
                before += a.cycles(); after += b.cycles(); cases++;
            }
        System.out.printf("Pdroms3PrintHCTest: PASS (%d same-input ROM executions; return byte/all saved registers/live RAM); mean cycles %.1f -> %.1f%n",
            cases * 2, before / (double)cases, after / (double)cases);
    }
}