import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerImmediateMemoryStoreTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }
    private static List<String> fn(String... body) {
        var lines = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:"));
        lines.addAll(List.of(body));
        lines.add("\tret");
        return lines;
    }
    private static List<String> fold(List<String> lines) {
        return AsmPatterns.foldImmediateMemoryStores(lines);
    }
    public static void main(String[] args) throws Exception {
        var byteStore = fn("\tld a, 64", "\tld (xhl+2), a", "\tld a, 0");
        require(fold(byteStore).contains("\tldb (xhl+2), 64"), "byte immediate");
        var wordLoad = fn("\tld wa, 040h", "\tld (xhl+2), a", "\tld wa, iz");
        require(fold(wordLoad).contains("\tldb (xhl+2), 040h"), "word load, byte store, W dead");
        for (String live : List.of("\tld b, a", "\tld b, w", "\tpush wa", "\tpush xwa")) {
            var blocked = fn("\tld wa, 040h", "\tld (xhl+2), a", live, "\tld wa, 0");
            require(fold(blocked).equals(blocked), "all loaded lanes must be dead: " + live);
        }
        var partial = fn("\tld wa, 040h", "\tld (xhl+2), a", "\tld a, 0", "\tld b, w", "\tld wa, 0");
        require(fold(partial).equals(partial), "overwriting A does not kill W");
        var onlyA = fn("\tld a, 64", "\tld (xhl+2), a", "\tld b, w", "\tld a, 0");
        require(fold(onlyA).contains("\tldb (xhl+2), 64"), "byte load does not define W");
        var highByte = fn("\tld wa, 01234h", "\tld (xhl+2), w", "\tld wa, 0");
        require(fold(highByte).contains("\tldb (xhl+2), 18"), "high byte selected");
        var wordStore = fn("\tld bc, 01234h", "\tld (xhl+2), bc", "\tld bc, 0");
        require(fold(wordStore).contains("\tldw (xhl+2), 01234h"), "word store width");
        var wideLoad = fn("\tld xwa, 012345678h", "\tld (xhl+2), wa", "\tld xwa, 0");
        require(fold(wideLoad).contains("\tldw (xhl+2), 22136"), "wide load narrowed to word");
        var negative = fn("\tld wa, -1", "\tld (xhl+2), a", "\tld wa, 0");
        require(fold(negative).contains("\tldb (xhl+2), 255"), "signed immediate truncated");
        var addressAlias = fn("\tld wa, 040h", "\tld (xwa+2), a", "\tld wa, 0");
        require(fold(addressAlias).equals(addressAlias), "loaded lanes used by address");
        var mixedCase = fn("\tld a, 64", "\tld (_myBuffer+2), a", "\tld a, 0");
        require(fold(mixedCase).contains("\tldb (_myBuffer+2), 64"), "symbol case");
        var branchLive = fn("\tld wa, 64", "\tld (xhl+2), a", "\tjr Z, .Luse",
            "\tld wa, 0", "\tret", ".Luse:", "\tld b, w", "\tld wa, 0");
        require(fold(branchLive).equals(branchLive), "W live on one successor");
        for (String barrier : List.of(".Lentry:", "\tcall _opaque", "\tldf 1", "\tunknown")) {
            var blocked = fn("\tld a, 64", barrier, "\tld (xhl+2), a", "\tld a, 0");
            require(fold(blocked).equals(blocked), "barrier: " + barrier);
        }
        var sideEffect = fn("\tld a, 64", "\tld (xhl+), a", "\tld a, 0");
        require(fold(sideEffect).equals(sideEffect), "auto-update addressing");
        var comments = fn("\tld a, 64 ; constant", "; between", "\tld (xhl+2), a ; write", "\tld a, 0");
        String text = String.join("\n", fold(comments));
        require(text.contains("; constant") && text.contains("; between") && text.contains("; write"), "comments");
        var noAbi = new ArrayList<>(wordLoad); noAbi.remove(0);
        require(fold(noAbi).equals(noAbi), "ABI required");
        var protectedCode = new ArrayList<>(wordLoad);
        protectedCode.add(1, AsmOptimizer.PROTECTED_BEGIN + "probe");
        protectedCode.add(AsmOptimizer.PROTECTED_END + "probe");
        require(fold(protectedCode).equals(protectedCode), "protected function");
        require(fold(fold(wordLoad)).equals(fold(wordLoad)), "idempotence");
        require(AsmOptimizer.runPasses(wordLoad, false).contains("\tldb (xhl+2), 040h"), "pipeline dispatch");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerImmediateMemoryStoreTest: PASS (" + checks + " checks)");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("immediate-memory-store-");
        int variant = 0, executions = 0;
        for (String[] body : List.of(
                new String[]{"\tld a, 64", "\tld (xhl+2), a", "\tld wa, 0"},
                new String[]{"\tld wa, 040h", "\tld (xhl+2), a", "\tld wa, 0"},
                new String[]{"\tld wa, 01234h", "\tld (xhl+2), w", "\tld wa, 0"},
                new String[]{"\tld bc, 01234h", "\tld (xhl+2), bc", "\tld bc, 0"},
                new String[]{"\tld xwa, 012345678h", "\tld (xhl+2), wa", "\tld xwa, 0"},
                new String[]{"\tld wa, -1", "\tld (xhl+2), a", "\tld wa, 0"},
                new String[]{"\tld a, 64", "\tld (_myBuffer+2), a", "\tld wa, 0"},
                new String[]{"\tld bc, 1", "\tld (xhl+2), c", "\tldb (_myBuffer+4), 2", "\tld bc, 0"})) {
            var input = fn(body);
            input.add(0, "_myBuffer equ 04008h");
            input.add(3, "\tld xhl, 04008h");
            var output = fold(input);
            require(!output.equals(input), "fixture optimized");
            byte[] before = AsmOptimizerOldIndexTest.assemble(dir, "before" + variant, input);
            byte[] after = AsmOptimizerOldIndexTest.assemble(dir, "after" + variant++, output);
            for (int value : new int[]{0, 1, 255, 65535, -1}) for (int flags : new int[]{0, 1, 0xff}) {
                var a = AsmOptimizerAddressSchedulingTest.execute(before, value, flags);
                var b = AsmOptimizerAddressSchedulingTest.execute(after, value, flags);
                require(a.state().equals(b.state()), "assembled registers, flags and memory");
                require(b.cycles() < a.cycles(), "cycles improve");
                executions += 2;
            }
        }
        System.out.println("Immediate memory stores assembled: PASS (" + executions + " executions)");
    }
}
