import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerPointerSpillTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String p, String s, String value) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_pointer_probe:",
            "\tadd xsp, -32", "\tld " + s + ", 04000h", "\tld (xsp+8), " + s,
            "\tld " + value + ", 1234", "\tld " + p + ", (xsp+8)", "\tinc 2, " + p,
            "\tld (xsp+16), " + p, "\tld " + p + ", (xsp+8)",
            "\tcp " + value + ", 0", "\tld (" + p + "+0), " + value,
            "\tld " + value + ", 5678", "\tld " + p + ", (xsp+16)",
            "\tld (" + p + "+0), " + value, "\tld " + p + ", 0", "\tadd xsp, 32", "\tret"));
    }
    private static List<String> optimize(List<String> lines) {
        return AsmPatterns.forwardPrivatePointerSpills(AsmPatterns.foldPrivateDerivedPointers(lines));
    }
    public static void main(String[] args) throws Exception {
        for (String p : List.of("xhl", "xbc", "xix")) {
            var input = fixture(p, "xwa", "de"); var output = optimize(input);
            require(output.contains("\tld " + p + ", xwa"), "forward pointer " + p);
            require(output.contains("\tld (" + p + "+2), de"), "offset store " + p);
            require(output.size() == input.size() - 5, "five instructions removed");
            require(optimize(output).equals(output), "idempotence");
            for (String hazard : List.of("\tld (xsp+20), " + p, "\tld " + p + ", 7",
                    "\tld " + p.substring(1) + ", 7", "\tcall _opaque", "\tunknown", ".Lentry:",
                    "\tld rfp, 1", "\tpush xiz")) {
                var blocked = fixture(p, "xwa", "de"); blocked.add(12, hazard);
                require(AsmPatterns.foldPrivateDerivedPointers(blocked).equals(blocked), "base hazard " + hazard);
            }
            var live = fixture(p, "xwa", "de"); live.add(15, "\tld (xsp+20), " + p);
            require(AsmPatterns.foldPrivateDerivedPointers(live).equals(live), "derived live-out");
            var flags = fixture(p, "xwa", "de"); flags.add(10, "\tadc de, 0");
            require(AsmPatterns.foldPrivateDerivedPointers(flags).equals(flags), "increment carry live");
        }
        for (String access : List.of("\tld a, (xsp+17)", "\tld (xsp+18), wa", "\tld xiz, xsp", "\tlda xiz, xsp+16")) {
            var blocked = fixture("xhl", "xwa", "de"); blocked.add(12, access);
            require(AsmPatterns.foldPrivateDerivedPointers(blocked).equals(blocked), "spill overlap/escape");
        }
        for (String hazard : List.of("\tld hl, 1", "\tld xhl0, 1", "\tld qhl0, 1", "\tld a, (xhl)", "\tcall _opaque", ".Lentry:", "\tld sr, 0")) {
            var blocked = fixture("xhl", "xwa", "de"); blocked.add(5, hazard);
            require(AsmPatterns.forwardPrivatePointerSpills(blocked).equals(blocked), "forward destination hazard");
        }
        var noAbi = fixture("xhl", "xwa", "de"); noAbi.remove(0);
        require(optimize(noAbi).equals(noAbi), "requires ABI");
        var alu = fixture("xhl", "xwa", "de"); alu.add(5, "\tor de, (xsp+40)");
        require(optimize(alu).size() == alu.size() - 5, "unrelated ALU stack read");
        var overlapAlu = fixture("xhl", "xwa", "de"); overlapAlu.add(15, "\tor de, (xsp+17)");
        require(AsmPatterns.foldPrivateDerivedPointers(overlapAlu).equals(overlapAlu), "overlapping ALU read");
        for (String change : List.of("\tpush xiz", "\tcall _opaque", "\tld rfp, 1")) {
            var blocked = fixture("xhl", "xwa", "de"); blocked.add(15, change);
            require(AsmPatterns.foldPrivateDerivedPointers(blocked).equals(blocked), "whole-frame barrier");
        }
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerPointerSpillTest: PASS (" + checks + " checks)");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("pointer-spills-"); int executions = 0;
        for (String p : List.of("xhl", "xbc", "xix")) {
            byte[][] binary = new byte[2][];
            for (int variant = 0; variant < 2; variant++) {
                var input = fixture(p, "xwa", "de");
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                // Spill cells are private/dead, not observable outputs. Clear
                // both in the epilogue so the full-state comparison excludes
                // stale dead-frame contents, but still checks all other bytes.
                var body = new ArrayList<>(variant == 0 ? input : optimize(input));
                int end = body.size() - 2;
                body.addAll(end, List.of("\tld xiz, 0", "\tld (xsp+8), xiz", "\tld (xsp+16), xiz"));
                code.addAll(body); code.add("\tend"); String name = p + variant;
                Files.write(dir.resolve(name + ".asm"), code);
                AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binary[variant] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            for (int seed : new int[]{0, 1, 255, 65535, -1}) for (int flags : new int[]{0, 1, 0xff}) {
                var a = AsmOptimizerAddressSchedulingTest.execute(binary[0], seed, flags);
                var b = AsmOptimizerAddressSchedulingTest.execute(binary[1], seed, flags);
                require(a.state().equals(b.state()), "assembled register/status/memory equivalence");
                require(b.cycles() < a.cycles(), "cycles improve"); executions += 2;
            }
        }
        System.out.println("Pointer spills assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}