import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerConsecutiveAddTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String reg, String a, String b, String... suffix) {
        var lines = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tadd " + reg + ", " + a, "\tadd " + reg + ", " + b + " ; free frame"));
        lines.addAll(List.of(suffix)); return lines;
    }
    public static void main(String[] args) throws Exception {
        for (String reg : List.of("a", "wa", "xwa", "xbc", "xix", "xsp")) {
            var input = fixture(reg, "12", "14", "\tcp wa, 0", "\tret");
            var output = AsmOptimizer.mergeConsecutiveAdds(input);
            require(output.contains("\tadd " + reg + ", 26 ; free frame"), "merged " + reg);
            require(AsmOptimizer.mergeConsecutiveAdds(output).equals(output), "idempotence");
            for (String hazard : List.of("\tadc wa, 0", "\tsbc wa, 0", "\tpush sr", "\tscc Z, a",
                    "\tjr NZ, .Lother", "\tcall _opaque", "\tunknown")) {
                var blocked = fixture(reg, "12", "14", hazard, "\tret");
                require(AsmOptimizer.mergeConsecutiveAdds(blocked).equals(blocked), "flags " + hazard);
            }
            for (String barrier : List.of(".Lentry:", "\tld wa, 1", "; comment", "")) {
                var blocked = new ArrayList<>(input); blocked.add(3, barrier);
                require(AsmOptimizer.mergeConsecutiveAdds(blocked).equals(blocked), "adjacency barrier");
            }
        }
        var epilogue = fixture("xsp", "12", "14", "\tpop xbc", "\tret");
        require(AsmOptimizer.mergeConsecutiveAdds(epilogue).contains("\tadd xsp, 26 ; free frame"), "reported epilogue");
        require(AsmOptimizer.runPasses(epilogue, false).stream().anyMatch(s -> s.startsWith("\tadd xsp, 26")), "pipeline");
        var ordinary = fixture("wa", "12", "14", "\tret");
        require(AsmOptimizer.mergeConsecutiveAdds(ordinary).equals(ordinary), "ordinary return flags retained");
        var wrap = fixture("a", "0ffh", "2", "\tcp wa, 0", "\tret");
        require(AsmOptimizer.mergeConsecutiveAdds(wrap).contains("\tadd a, 1 ; free frame"), "modular sum");
        var invalid = fixture("a", "256", "2", "\tcp wa, 0", "\tret");
        require(AsmOptimizer.mergeConsecutiveAdds(invalid).equals(invalid), "invalid literal");
        var chain = fixture("xsp", "12", "14", "\tadd xsp, 4", "\tret");
        require(AsmOptimizer.mergeConsecutiveAdds(chain).stream().anyMatch(s -> s.startsWith("\tadd xsp, 30")), "chain");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerConsecutiveAddTest: PASS (" + checks + " checks)");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("consecutive-add-"); int executions = 0;
        for (String reg : List.of("a", "wa", "xwa", "xbc", "xix", "xsp")) {
            var input = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
                "\tpush xbc", "\tadd xsp, -26"));
            if (!reg.equals("xsp")) input.addAll(List.of("\tadd " + reg + ", 12", "\tadd " + reg + ", 14", "\tcp wa, 0"));
            input.addAll(List.of("\tadd xsp, 12", "\tadd xsp, 14 ; free frame", "\tpop xbc", "\tret"));
            byte[][] binary = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? input : AsmOptimizer.mergeConsecutiveAdds(input)); code.add("\tend");
                String name = reg + v; Files.write(dir.resolve(name + ".asm"), code);
                AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[1].length < binary[0].length, "smaller encoding");
            for (int seed = 0; seed < 256; seed++) {
                require(AsmOptimizerFrameCompactionTest.execute(binary[0], seed).equals(
                    AsmOptimizerFrameCompactionTest.execute(binary[1], seed)), "full live state " + reg + "/" + seed);
                executions += 2;
            }
        }
        System.out.println("Consecutive ADD assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}