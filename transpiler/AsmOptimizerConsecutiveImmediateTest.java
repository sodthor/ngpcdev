import java.nio.file.*;
import java.util.*;

/** Immediate algebra, with conservative flag and adjacency barriers. */
public final class AsmOptimizerConsecutiveImmediateTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String reg, String op1, String a, String op2, String b, String... suffix) {
        var out = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\t" + op1 + " " + reg + ", " + a + " ; first",
            "\t" + op2 + " " + reg + ", " + b + " ; second"));
        out.addAll(List.of(suffix)); return out;
    }
    public static void main(String[] args) throws Exception {
        for (String reg : List.of("a", "w", "b", "c", "d", "e", "h", "l", "wa", "bc", "de", "hl",
                "ix", "iy", "iz", "xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz", "xsp")) {
            for (String[] pair : List.of(new String[]{"add", "add", "add", "26"},
                    new String[]{"sub", "sub", "sub", "26"}, new String[]{"add", "sub", "add", "-2"},
                    new String[]{"sub", "add", "add", "2"}, new String[]{"and", "and", "and", "12"},
                    new String[]{"or", "or", "or", "14"}, new String[]{"xor", "xor", "xor", "2"})) {
                var input = fixture(reg, pair[0], "12", pair[1], "14", "\tcp wa, 0", "\tret");
                var output = AsmOptimizer.mergeConsecutiveImmediateOps(input);
                require(output.size() == input.size() - 1, "merged " + reg + "/" + pair[0] + "/" + pair[1]);
                require(output.get(2).startsWith("\t" + pair[2] + " " + reg + ", " + pair[3] + " ;"), "algebra");
                require(output.get(2).contains("first") && output.get(2).contains("second"), "comments");
                require(AsmOptimizer.mergeConsecutiveImmediateOps(output).equals(output), "idempotence");
                for (String hazard : List.of("\tadc wa, 0", "\tsbc wa, 0", "\tpush sr", "\tld a, f",
                        "\tscc Z, a", "\tjr NZ, .Lother", "\tcall _opaque", "\tunknown", "\tbit 0, a")) {
                    var blocked = fixture(reg, pair[0], "12", pair[1], "14", hazard, "\tadc wa, 0", "\tret");
                    require(AsmOptimizer.mergeConsecutiveImmediateOps(blocked).equals(blocked), "live flags/barrier " + hazard);
                }
                for (String barrier : List.of(".Lentry:", "\tld wa, 1", "; comment", "")) {
                    var blocked = new ArrayList<>(input); blocked.add(3, barrier);
                    require(AsmOptimizer.mergeConsecutiveImmediateOps(blocked).equals(blocked), "adjacency");
                }
            }
        }
        for (String[] pair : List.of(new String[]{"and", "or"}, new String[]{"or", "xor"},
                new String[]{"adc", "adc"}, new String[]{"sbc", "sbc"}, new String[]{"sla", "sla"},
                new String[]{"add", "and"})) {
            var input = fixture("wa", pair[0], "12", pair[1], "14", "\tcp wa, 0", "\tret");
            require(AsmOptimizer.mergeConsecutiveImmediateOps(input).equals(input), "unsupported pair");
        }
        for (String operand : List.of("wa", "(xsp+4)", "_symbol", "256", "-129")) {
            var input = fixture("a", "sub", operand, "sub", "14", "\tcp wa, 0", "\tret");
            require(AsmOptimizer.mergeConsecutiveImmediateOps(input).equals(input), "invalid/non-immediate");
        }
        var alias = fixture("xwa", "sub", "12", "sub", "14", "\tcp wa, 0", "\tret");
        alias.set(3, "\tsub wa, 14");
        require(AsmOptimizer.mergeConsecutiveImmediateOps(alias).equals(alias), "different widths");
        for (String op : List.of("sub", "and", "or", "xor")) {
            var input = fixture("a", op, "0ffh", op, "0x2", "\tcp wa, 0", "\tret");
            require(AsmOptimizer.mergeConsecutiveImmediateOps(input).size() == input.size() - 1, "hex/wrap");
            var liveReturn = fixture("wa", op, "12", op, "14", "\tret");
            require(AsmOptimizer.mergeConsecutiveImmediateOps(liveReturn).equals(liveReturn), "ordinary return flags");
        }
        var chain = fixture("wa", "sub", "12", "sub", "14", "\tsub wa, 16", "\tcp wa, 0", "\tret");
        require(AsmOptimizer.mergeConsecutiveImmediateOps(chain).get(2).startsWith("\tsub wa, 42 ;"), "chain");
        var pipeline = fixture("wa", "sub", "12", "sub", "14", "\tcp wa, 0", "\tret");
        require(AsmOptimizer.runPasses(pipeline, false).stream().anyMatch(s -> s.startsWith("\tsub wa, 26")), "pipeline");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerConsecutiveImmediateTest: PASS (" + checks + " checks)");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("consecutive-immediate-"); int executions = 0;
        int fixture = 0;
        for (String reg : List.of("a", "wa", "xwa", "xbc", "xix", "xsp")) {
            for (String[] pair : List.of(new String[]{"sub", "sub"}, new String[]{"add", "sub"},
                    new String[]{"sub", "add"}, new String[]{"and", "and"},
                    new String[]{"or", "or"}, new String[]{"xor", "xor"})) {
                // Logical SP changes are legal algebra but cannot return through
                // an arbitrary masked pointer; keep these as static cases above.
                if (reg.equals("xsp") && !pair[0].matches("add|sub")) continue;
                for (boolean wrapping : List.of(false, true)) {
                    var input = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:"));
                    if (reg.equals("xsp")) input.add("\tld xhl, xsp");
                    else input.add("\tld " + reg + ", " + (wrapping ? "0" + Long.toHexString((1L << AsmPatterns.width(reg)) - 1) + "h" : "123"));
                    input.addAll(List.of("\t" + pair[0] + " " + reg + ", " + (wrapping ? "-12" : "12"),
                        "\t" + pair[1] + " " + reg + ", 14", "\tcp wa, 0"));
                    if (reg.equals("xsp")) input.add("\tld xsp, xhl");
                    input.add("\tret");
                    var output = AsmOptimizer.mergeConsecutiveImmediateOps(input);
                    require(output.size() == input.size() - 1, "assembled fold selected");
                    byte[][] binaries = new byte[2][];
                    for (int v = 0; v < 2; v++) {
                        var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                        code.addAll(v == 0 ? input : output); code.add("\tend");
                        String name = "pair" + fixture + "v" + v;
                        Files.write(dir.resolve(name + ".asm"), code);
                        AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                        AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                        binaries[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
                    }
                    require(binaries[1].length < binaries[0].length, "smaller encoding");
                    for (int seed = 0; seed < 64; seed++) {
                        require(AsmOptimizerFrameCompactionTest.execute(binaries[0], seed).equals(
                            AsmOptimizerFrameCompactionTest.execute(binaries[1], seed)), "full live state " + reg + "/" + pair[0]);
                        executions += 2;
                    }
                    fixture++;
                }
            }
        }
        System.out.println("Consecutive immediate assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}