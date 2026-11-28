import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerMaskSelectionTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private record Case(String register, String mask, String selected) {}
    private static List<Case> cases() {
        var cases = new ArrayList<Case>();
        for (String pair : List.of("wa", "bc", "de", "hl", "ix", "iy", "iz")) {
            cases.add(new Case("x" + pair, "0ffff1234h", "and " + pair + ", " + Ir2Tlcs900.fmtImm(0x1234)));
            cases.add(new Case("x" + pair, "0xFFFF0000", "and " + pair + ", " + Ir2Tlcs900.fmtImm(0)));
            cases.add(new Case("x" + pair, "65535", "extz x" + pair));
            cases.add(new Case("x" + pair, "0ffff00ffh", "extz " + pair));
            cases.add(new Case(pair, "0ffh", "extz " + pair));
            if (pair.matches("wa|bc|de|hl")) {
                cases.add(new Case(pair, "0ff3fh", "and " + pair.substring(1) + ", " + Ir2Tlcs900.fmtImm(63)));
                cases.add(new Case("x" + pair, "0xffffff3f", "and " + pair.substring(1) + ", " + Ir2Tlcs900.fmtImm(63)));
                cases.add(new Case(pair, "65280", "and " + pair.substring(1) + ", " + Ir2Tlcs900.fmtImm(0)));
            }
        }
        return cases;
    }
    private static List<String> fixture(Case c) {
        String wide = c.register().startsWith("x") ? c.register() : "x" + c.register();
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tand " + c.register() + ", " + c.mask(), "\tld (04000h), " + wide, "\tcp wa, 0", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        for (Case c : cases()) {
            var input = fixture(c); var out = AsmPatterns.selectFlagDeadMasks(input);
            require(out.get(2).equals("\t" + c.selected()), "selection " + c);
            require(AsmPatterns.selectFlagDeadMasks(out).equals(out), "idempotence " + c);
            for (String hazard : List.of("\tadc wa, 0", "\tsbc wa, 0", "\tscc Z, a", "\tpush sr", "\tpush f",
                    "\tcall _opaque", "\tret", "\tunknown", "\tld rfp, 0", "\tjr NZ, .Lforeign")) {
                var blocked = fixture(c); blocked.set(3, hazard);
                require(AsmPatterns.selectFlagDeadMasks(blocked).equals(blocked), "flags/opaque " + hazard);
            }
            var branch = fixture(c); branch.add(3, "\tjr .Lkill"); branch.add(4, ".Lkill:");
            require(AsmPatterns.selectFlagDeadMasks(branch).get(2).equals("\t" + c.selected()), "CFG flag kill");
            var loop = fixture(c); loop.set(3, ".Lloop:"); loop.set(4, "\tjr .Lloop");
            require(AsmPatterns.selectFlagDeadMasks(loop).equals(loop), "cycle without kill");
            var comments = fixture(c); comments.set(2, comments.get(2) + " ; mask");
            require(AsmPatterns.selectFlagDeadMasks(comments).get(2).equals("\t" + c.selected() + " ; mask"), "comment");
        }
        for (Case c : List.of(new Case("xwa", "255", ""), new Case("xhl", "0xfffe1234", ""),
                new Case("wa", "0xfe3f", ""), new Case("ix", "0xff3f", ""), new Case("rwa1", "255", ""),
                new Case("qwa", "255", ""), new Case("xsp", "65535", ""), new Case("xwa", "-1", ""),
                new Case("wa", "65536", ""), new Case("xwa", "4294967296", ""), new Case("wa", "_DATA", ""),
                new Case("xwa", "0xffffffff", ""))) {
            var input = fixture(c); require(AsmPatterns.selectFlagDeadMasks(input).equals(input), "unchanged " + c);
        }
        require(AsmOptimizer.runPasses(fixture(new Case("xhl", "65535", "")), false).contains("\textz xhl"), "pipeline");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerMaskSelectionTest: PASS (" + checks + " checks)");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("mask-selection-"); int executions = 0, index = 0;
        for (Case c : cases()) {
            var input = fixture(c);
            input.set(2, "\tand " + c.register() + ", " + Ir2Tlcs900.fmtImm(AsmOptimizer.parseAsmImmediate(c.mask()).orElseThrow()));
            byte[][] binary = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? input : AsmPatterns.selectFlagDeadMasks(input)); code.add("\tend");
                String name = "case" + index + "v" + v; Files.write(dir.resolve(name + ".asm"), code);
                AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[1].length < binary[0].length, "smaller encoding " + c);
            for (int seed = 0; seed < 128; seed++) {
                var before = AsmOptimizerQAllocationTest.execute(binary[0], seed);
                var after = AsmOptimizerQAllocationTest.execute(binary[1], seed);
                require(before.state().equals(after.state()), "full registers/SR/memory " + c + " " + seed);
                require(after.cycles() <= before.cycles(), "no modeled slowdown " + c); executions += 2;
            }
            index++;
        }
        System.out.println("Mask selection assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}