import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerSymbolOffsetsTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }
    private static List<String> fn(String pointer, String... body) {
        var lines = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:"));
        lines.addAll(List.of(body));
        lines.addAll(List.of("\tld " + pointer + ", 0", "\tret"));
        return lines;
    }
    private static List<String> fold(List<String> lines) {
        return AsmPatterns.foldSingleUseSymbolOffsets(lines);
    }
    public static void main(String[] args) throws Exception {
        for (String pointer : List.of("xhl", "xbc", "xde", "xix", "xiy", "xiz", "xwa")) {
            String data = pointer.equals("xwa") ? "c" : "a";
            var input = fn(pointer, "\tlda " + pointer + ", _myBuffer", "\tld " + data + ", (" + pointer + "+3)");
            var output = fold(input);
            require(output.contains("\tld " + data + ", (_myBuffer+3)"), "load and symbol case: " + pointer);
            require(fold(output).equals(output), "idempotence");
            require(fold(fn(pointer, "\tlda " + pointer + ", _myBuffer", "\tld (" + pointer + "+5), " + data))
                .contains("\tld (_myBuffer+5), " + data), "store: " + pointer);
            for (String use : List.of("\tld b, (" + pointer + ")", "\tpush " + pointer,
                    "\tld (04000h), " + pointer)) {
                var live = fn(pointer, "\tlda " + pointer + ", _myBuffer", "\tld " + data + ", (" + pointer + "+3)", use);
                require(fold(live).equals(live), "live pointer: " + use);
            }
        }
        var zero = fn("xhl", "\tlda xhl, _player", "\tld a, (xhl)");
        require(fold(zero).contains("\tld a, (_player)"), "zero displacement");
        var offset = fn("xhl", "\tlda xhl, _myBuffer+128", "\tld wa, (xhl+4)");
        require(fold(offset).contains("\tld wa, (_myBuffer+132)"), "existing offset and word width");
        var add = fn("xhl", "\tlda xhl, _myBuffer", "\tadd xhl, 128", "\tadd xhl, xwa");
        require(fold(add).contains("\tlda xhl, _myBuffer+128"), "address addition");
        for (String flags : List.of("\tjr z, .Lexit", "\tscc C, a", "\tadc wa, 0", "\tpush sr")) {
            var live = fn("xhl", "\tlda xhl, _p", "\tadd xhl, 4", flags, ".Lexit:");
            require(fold(live).equals(live), "live flags: " + flags);
        }
        for (String barrier : List.of(".Lentry:", "\tcall _opaque", "\tld rfp, 1", "\tunknown")) {
            var blocked = fn("xhl", "\tlda xhl, _p", barrier, "\tld a, (xhl+3)");
            require(fold(blocked).equals(blocked), "barrier: " + barrier);
        }
        for (String use : List.of("\tld xhl, (xhl+4)", "\tld (xhl+4), hl")) {
            var alias = fn("xhl", "\tlda xhl, _p", use);
            require(fold(alias).equals(alias), "pointer aliases");
        }
        var partial = fn("xhl", "\tlda xhl, _p", "\tld a, (xhl+3)", "\tld a, h");
        require(fold(partial).equals(partial), "pointer subregister live");
        var branchLive = fn("xhl", "\tlda xhl, _p", "\tld a, (xhl+3)",
            "\tjr Z, .Lexit", "\tld xhl, 0", ".Lexit:", "\tpush xhl");
        require(fold(branchLive).equals(branchLive), "pointer live on one successor");
        for (String op : List.of("addb", "subb", "addw", "subw")) {
            var counter = fn("xhl", "\tlda xhl, _p", "\tld (xhl+5), a",
                "\tjr Z, .Lcounter", "\tld xhl, 0", "\tjr .Ldone",
                ".Lcounter:", "\t" + op + " (_counter), 1", ".Ldone:");
            require(fold(counter).contains("\tld (_p+5), a"), "memory counter on successor: " + op);
            var addressUse = fn("xhl", "\tlda xhl, _p", "\tld (xhl+5), a", "\t" + op + " (xhl+4), 1");
            require(fold(addressUse).equals(addressUse), "memory counter reads pointer: " + op);
        }
        var noAbi = new ArrayList<>(zero); noAbi.remove(0);
        require(fold(noAbi).equals(noAbi), "ABI required");
        var protectedCode = new ArrayList<>(zero);
        protectedCode.add(1, AsmOptimizer.PROTECTED_BEGIN + "probe");
        protectedCode.add(AsmOptimizer.PROTECTED_END + "probe");
        require(fold(protectedCode).equals(protectedCode), "protected function");
        require(AsmOptimizer.runPasses(zero, false).stream().noneMatch(s -> s.strip().equals("lda xhl, _player")),
            "pipeline dispatch");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerSymbolOffsetsTest: PASS (" + checks + " checks)");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("symbol-offsets-");
        int variant = 0, executions = 0;
        for (String[] body : List.of(
                new String[]{"\tlda xhl, _myBuffer", "\tld a, (xhl+3)", "\tld (04000h), a"},
                new String[]{"\tlda xhl, _myBuffer", "\tld (xhl+5), a"},
                new String[]{"\tlda xhl, _myBuffer", "\tld wa, (xhl+4)", "\tld (04000h), wa"},
                new String[]{"\tlda xhl, _myBuffer", "\tld (xhl+4), xbc"},
                new String[]{"\tlda xhl, _myBuffer", "\tadd xhl, 128", "\tld (04000h), xhl", "\tcp wa, 0"},
                new String[]{"\tlda xhl, _myBuffer", "\tld (xhl+5), a", "\tjr Z, .Lcounter",
                    "\tld xhl, 0", "\tjr .Ldone", ".Lcounter:", "\taddb (_myBuffer+8), 0ffh", ".Ldone:"})) {
            var input = fn("xhl", body);
            input.add(0, "_myBuffer equ 04000h");
            var output = fold(input);
            require(!output.equals(input), "assembled fixture optimized");
            byte[] before = AsmOptimizerOldIndexTest.assemble(dir, "before" + variant, input);
            byte[] after = AsmOptimizerOldIndexTest.assemble(dir, "after" + variant++, output);
            for (int value : new int[]{0, 1, 255, 65535, -1}) for (int flags : new int[]{0, 1, 0xff}) {
                var a = AsmOptimizerAddressSchedulingTest.execute(before, value, flags);
                var b = AsmOptimizerAddressSchedulingTest.execute(after, value, flags);
                require(a.state().equals(b.state()), "assembled registers, flags and memory");
                require(b.cycles() < a.cycles(), "assembled cycles improve");
                executions += 2;
            }
        }
        System.out.println("Symbol offsets assembled: PASS (" + executions + " executions)");
    }
}
