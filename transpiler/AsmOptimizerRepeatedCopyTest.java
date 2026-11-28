import java.nio.file.*;
import java.util.*;

/** Copy availability across conditional fallthrough, not across join entries. */
public final class AsmOptimizerRepeatedCopyTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String source, String dest, boolean inverse) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld " + dest + ", " + source, "\tcp wa, 123", "\tjr NC, .Ldone",
            "\t; phi copies", "\tld " + (inverse ? source + ", " + dest : dest + ", " + source) + " ; redundant",
            "\tld (04000h), xwa", ".Ldone:", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        for (String source : List.of("xde1", "xbc2", "xhl3", "xiz"))
            for (String dest : List.of("xwa", "xbc", "xhl")) for (boolean inverse : List.of(false, true)) {
                var input = fixture(source, dest, inverse);
                var output = AsmPatterns.eliminateAvailableRegisterCopies(input);
                require(output.get(6).strip().equals("; redundant"), "repeated/inverse fallthrough");
                require(AsmPatterns.eliminateAvailableRegisterCopies(output).equals(output), "idempotence");
                for (String barrier : List.of(".Lentry:", "\tjr .Ldone", "\tcall _opaque", "\tunknown",
                        "\tld " + source + ", 1", "\tld " + dest + ", 1", "\tld " + dest.substring(1) + ", 1",
                        "\tpop " + dest, "\tld sr, 0", "\tincf", "\tld a, (xwa+)")) {
                    var blocked = new ArrayList<>(input); blocked.add(6, barrier);
                    require(AsmPatterns.eliminateAvailableRegisterCopies(blocked).equals(blocked), "barrier " + barrier);
                }
            }
        var input = fixture("xde1", "xwa", false);
        require(AsmOptimizer.runPasses(input, false).stream().noneMatch(s -> s.contains("ld ") && s.contains("; redundant")), "pipeline");
        var noAbi = new ArrayList<>(input); noAbi.remove(0);
        require(AsmPatterns.eliminateAvailableRegisterCopies(noAbi).equals(noAbi), "ABI gate");
        if (Arrays.asList(args).contains("--assemble")) {
            Path dir = Files.createTempDirectory("repeated-copy-"); int executions = 0;
            for (String bank : List.of("xde1", "xbc2", "xhl3")) for (boolean inverse : List.of(false, true))
                    for (int value : new int[]{100, 200}) {
                var code = fixture(bank, "xwa", inverse);
                code.add(2, "\tld " + bank + ", " + value);
                byte[][] binaries = new byte[2][];
                for (int v = 0; v < 2; v++) {
                    var assembly = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                    assembly.addAll(v == 0 ? code : AsmPatterns.eliminateAvailableRegisterCopies(code)); assembly.add("\tend");
                    String name = bank + inverse + value + v; Files.write(dir.resolve(name + ".asm"), assembly);
                    AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                    AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                    binaries[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
                }
                require(binaries[1].length < binaries[0].length, "smaller encoding");
                for (int seed = 0; seed < 256; seed++) {
                    require(AsmOptimizerFrameCompactionTest.execute(binaries[0], seed).equals(
                        AsmOptimizerFrameCompactionTest.execute(binaries[1], seed)), "branch/register/SR/stack equivalence"); executions += 2;
                }
            }
            System.out.println("Repeated copies assembled: PASS (" + executions + " executions; " + dir + ")");
        }
        System.out.println("AsmOptimizerRepeatedCopyTest: PASS (" + checks + " checks)");
    }
}