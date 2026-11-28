import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerKnownValueTest {
    private static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private static List<String> fixture() {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tand wa, 255",
            "\tld wa, 0", "\tld a, (xsp+4)", "\tpush wa", "\tld wa, 0", "\tld a, (xsp+6)",
            "\tpush wa", "\tld wa, 1234", "\tpush wa", "\tld wa, 0", "\tld a, 42", "\tpush wa",
            "\tpop bc", "\tld (04000h), bc", "\tpop bc", "\tld (04002h), bc",
            "\tpop bc", "\tld (04004h), bc", "\tpop bc", "\tld (04006h), bc",
            "\tld xwa, 0", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        var input = fixture(); var output = AsmPatterns.eliminateKnownRegisterAssignments(input);
        require(output.size() == input.size() - 2, "known W survives byte loads/pushes; word load invalidates");
        require(AsmPatterns.eliminateKnownRegisterAssignments(output).equals(output), "idempotence");
        for (String hazard : List.of("\tld w, 1", "\tld wa, 1", "\tld xwa, 1", "\tcall _opaque", ".Lentry:", "\tunknown", "\tld sr, 0")) {
            var blocked = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tld wa, 0", hazard,
                "\tld wa, 0 ; observable", "\tpush wa", "\tadd xsp, 2", "\tret"));
            require(AsmPatterns.eliminateKnownRegisterAssignments(blocked).stream().anyMatch(s -> s.contains("; observable") && s.strip().startsWith("ld ")), "retain observable clear " + hazard);
        }
        var repeated = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tld bc, 1234", "\tld bc, 1234", "\tret");
        require(AsmPatterns.eliminateKnownRegisterAssignments(repeated).size() == repeated.size() - 1, "nonzero constants");
        for (String word : List.of("wa", "bc", "de", "hl")) {
            var narrow = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tld x" + word + ", 0",
                "\tld (04000h), x" + word, "\tld " + word + ", 18", "\tand " + word + ", 255",
                "\tld (04004h), " + word, "\tcp wa, 0", "\tret");
            var selected = AsmPatterns.eliminateKnownRegisterAssignments(narrow);
            require(selected.contains("\tld " + word.substring(1) + ", 18"), "known high retained");
            require(!selected.contains("\tand " + word + ", 255"), "invariant mask removed");
            require(AsmPatterns.eliminateKnownRegisterAssignments(selected).equals(selected), "narrow idempotence");
            var flags = new ArrayList<>(narrow); flags.set(6, "\tadc wa, 0");
            require(AsmPatterns.eliminateKnownRegisterAssignments(flags).contains("\tand " + word + ", 255"), "live mask flags");
            var high = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tld " + word + ", 18",
                "\tld (04000h), " + word, "\tld " + word + ", 274", "\tld (04002h), " + word, "\tret");
            require(AsmPatterns.eliminateKnownRegisterAssignments(high).contains("\tld " + word.substring(0, 1) + ", 1"), "known low retained");
            for (String hazard : List.of("\tld w, 1", ".Lentry:", "\tcall _opaque", "\tunknown", "\tld sr, 0")) {
                var blockedMask = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tld wa, 18",
                    hazard, "\tld (04002h), wa", "\tand wa, 255", "\tld (04000h), wa", "\tcp wa, 0", "\tret"));
                require(AsmPatterns.eliminateKnownRegisterAssignments(blockedMask).contains("\tand wa, 255"), "unknown/nonzero mask lane " + hazard);
            }
            if (Arrays.asList(args).contains("--assemble")) {
                compare(narrow, selected);
                compare(high, AsmPatterns.eliminateKnownRegisterAssignments(high));
                compare(flags, AsmPatterns.eliminateKnownRegisterAssignments(flags));
            }
        }
        if (Arrays.asList(args).contains("--assemble")) {
            Path dir = Files.createTempDirectory("known-values-"); byte[][] binary = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? input : output); code.add("\tend"); String name = "known" + v;
                Files.write(dir.resolve(name + ".asm"), code);
                AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[1].length < binary[0].length, "smaller encoding");
            for (int seed : new int[]{0, 1, 255, 65535, -1}) require(AsmOptimizerFrameCompactionTest.execute(binary[0], seed).equals(AsmOptimizerFrameCompactionTest.execute(binary[1], seed)), "assembled live state");
        }
        System.out.println("AsmOptimizerKnownValueTest: PASS");
    }
    private static void compare(List<String> input, List<String> output) throws Exception {
        Path dir = Files.createTempDirectory("known-narrow-"); byte[][] binary = new byte[2][];
        for (int v = 0; v < 2; v++) {
            var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
            code.addAll(v == 0 ? input : output); code.add("\tend"); String name = "narrow" + v;
            Files.write(dir.resolve(name + ".asm"), code);
            AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
            AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
            binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
        }
        require(binary[1].length < binary[0].length, "narrow encoding smaller");
        for (int seed : new int[]{0, 1, 255, 65535, -1}) require(AsmOptimizerFrameCompactionTest.execute(binary[0], seed).equals(AsmOptimizerFrameCompactionTest.execute(binary[1], seed)), "narrow full live state");
    }
}