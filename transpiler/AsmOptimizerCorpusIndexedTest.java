import java.util.List;

public final class AsmOptimizerCorpusIndexedTest {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        for (String address : List.of("xiz+0x6000", "xhl+w", "xbc+bc", "xiz-32768",
                "xiz+32767", "xiz", "xiz+iz")) {
            var input = List.of("\tlda xiz, (" + address + ")", "\tld xiz, (xiz)");
            var result = AsmOptimizer.foldCorpusIndexedLoads(input);
            require(result.equals(List.of("\tld xiz, (" + address + ")")), "fold " + address);
            require(AsmOptimizer.foldCorpusIndexedLoads(result).equals(result), "idempotence");
        }
        for (String address : List.of("xiz+32768", "xiz-32769", "xiz+xwa", "xiz-w", "xsp+8")) {
            var input = List.of("\tlda xiz, (" + address + ")", "\tld xiz, (xiz)");
            require(AsmOptimizer.foldCorpusIndexedLoads(input).equals(input), "reject " + address);
        }
        var add = List.of("\tadd xiz, 0x6000", "\tld xiz, (xiz)", "\tcp a, 0");
        require(AsmOptimizer.foldCorpusIndexedLoads(add).equals(
                List.of("\tld xiz, (xiz+24576)", "\tcp a, 0")), "dead flags");
        for (String barrier : List.of("push sr", "push f", "jr z, .Ldone", "call _other", "ret")) {
            var input = List.of(add.get(0), add.get(1), "\t" + barrier);
            require(AsmOptimizer.foldCorpusIndexedLoads(input).equals(input), "live/unknown flags " + barrier);
        }
        for (String load : List.of("ld a, (xiz)", "ld iz, (xiz)", "ld xhl, (xiz)")) {
            var input = List.of("\tlda xiz, (xhl+w)", "\t" + load);
            require(AsmOptimizer.foldCorpusIndexedLoads(input).equals(input), "temporary not overwritten");
        }
        var label = List.of("\tlda xiz, (xhl+w)", ".Lentry:", "\tld xiz, (xiz)");
        require(AsmOptimizer.foldCorpusIndexedLoads(label).equals(label), "label barrier");
        var comments = List.of("\tlda xiz, (xhl+w) ; address", "\tld xiz, (xiz) ; load");
        require(AsmOptimizer.foldCorpusIndexedLoads(comments).equals(
                List.of("\t; address", "\tld xiz, (xhl+w) ; load")), "preserve comments");
        System.out.println("AsmOptimizerCorpusIndexedTest: PASS");
        var swap = List.of("\tld wa, de", "\tld de, hl", "\tld hl, wa", "\tld wa, 0");
        var swapped = AsmOptimizer.foldCorpusRegisterSwaps(swap);
        require(swapped.contains("\tex de, hl"), "word swap");
        require(AsmOptimizer.foldCorpusRegisterSwaps(swapped).equals(swapped), "swap idempotence");
        var liveSwap = List.of(swap.get(0), swap.get(1), swap.get(2), "\tld bc, wa");
        require(AsmOptimizer.foldCorpusRegisterSwaps(liveSwap).equals(liveSwap), "live scratch retained");
    }
}
