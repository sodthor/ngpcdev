import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerImmediateBankCopyTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String bank, String source) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tld wa, 012h",
            "\tld " + bank + ", " + source, "\tld a, (xsp+4)", "\tand wa, 1", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        for (String bank : List.of("rc1", "re2", "rw3", "rbc1")) {
            String source = bank.equals("rbc1") ? "wa" : bank.equals("rw3") ? "w" : "a";
            var input = fixture(bank, source); var output = AsmPatterns.foldImmediateBankCopies(input);
            require(output.contains("\tld " + bank + ", " + (source.equals("w") ? "00h" : "012h")), "direct immediate");
            require(output.size() == input.size() - 1, "copy removed");
            require(AsmPatterns.foldImmediateBankCopies(output).equals(output), "idempotence");
            for (String hazard : List.of("\tpush wa", "\tld b, w", "\tcall _opaque", "\tunknown", "\tld sr, 0")) {
                var blocked = new ArrayList<>(input); blocked.add(4, hazard);
                require(AsmPatterns.foldImmediateBankCopies(blocked).equals(blocked), "live full producer/barrier");
            }
            var high = new ArrayList<>(input); high.set(5, "\tand a, 1");
            require(AsmPatterns.foldImmediateBankCopies(high).equals(high), "W remains live at return");
            var entry = new ArrayList<>(input); entry.add(3, ".Lentry:");
            require(AsmPatterns.foldImmediateBankCopies(entry).equals(entry), "entry barrier");
        }
        var reported = fixture("rc1", "a");
        require(AsmOptimizer.runPasses(reported, false).contains("\tld rc1, 012h"), "pipeline");
        var noAbi = new ArrayList<>(reported); noAbi.remove(0);
        require(AsmPatterns.foldImmediateBankCopies(noAbi).equals(noAbi), "bank ABI required");
        if (Arrays.asList(args).contains("--assemble")) {
            Path dir = Files.createTempDirectory("immediate-bank-"); int executions = 0;
            for (String bank : List.of("rc1", "re2", "rw3", "rbc1")) {
                String source = bank.equals("rbc1") ? "wa" : bank.equals("rw3") ? "w" : "a";
                var input = fixture(bank, source); byte[][] binary = new byte[2][];
                for (int v = 0; v < 2; v++) {
                    var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                    code.addAll(v == 0 ? input : AsmPatterns.foldImmediateBankCopies(input)); code.add("\tend");
                    String name = bank + v; Files.write(dir.resolve(name + ".asm"), code);
                    AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                    AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                    binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
                }
                require(binary[1].length < binary[0].length, "smaller encoding");
                for (int seed = 0; seed < 256; seed++) {
                    require(AsmOptimizerFrameCompactionTest.execute(binary[0], seed).equals(
                        AsmOptimizerFrameCompactionTest.execute(binary[1], seed)), "full live state"); executions += 2;
                }
            }
            System.out.println("Immediate bank copies assembled: PASS (" + executions + " executions; " + dir + ")");
        }
        System.out.println("AsmOptimizerImmediateBankCopyTest: PASS (" + checks + " checks)");
    }
}