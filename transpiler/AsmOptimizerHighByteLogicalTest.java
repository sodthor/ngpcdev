import java.util.List;

public final class AsmOptimizerHighByteLogicalTest {
    public static void main(String[] args) {
        for (String op : List.of("or", "xor")) {
            var input = List.of("\t" + op + " wa, 01800h", "\tcp a, 0");
            var out = AsmOptimizer.narrowHighByteLogicalImmediate(input);
            if (!out.get(0).equals("\t" + op + " w, 24")) throw new AssertionError(out);
            if (!AsmOptimizer.narrowHighByteLogicalImmediate(out).equals(out)) throw new AssertionError("idempotence");
            for (String use : List.of("ret", "push f", "push sr", "jr z, .Lend", "unknown")) {
                var live = List.of(input.get(0), "\t" + use);
                if (!AsmOptimizer.narrowHighByteLogicalImmediate(live).equals(live)) throw new AssertionError(use);
            }
        }
        for (String mask : List.of("01801h", "0", "010000h", "-256")) {
            var input = List.of("\tor wa, " + mask, "\tcp a, 0");
            if (!AsmOptimizer.narrowHighByteLogicalImmediate(input).equals(input)) throw new AssertionError(mask);
        }
        for (int wa = 0; wa < 65536; wa++)
            if ((wa | 0x1800) != ((wa & 255) | (((wa >>> 8) | 24) << 8))) throw new AssertionError("value");
        for (String[] example : List.of(
                new String[]{"and wa, 018ffh", "and w, 24"},
                new String[]{"and wa, 0ff18h", "and a, 24"},
                new String[]{"xor bc, 01800h", "xor b, 24"},
                new String[]{"xor de, 018h", "xor e, 24"},
                new String[]{"or hl, 018h", "or l, 24"})) {
            var input = List.of("\t" + example[0], "\tcp a, 0");
            var out = AsmOptimizer.narrowHighByteLogicalImmediate(input);
            if (!out.get(0).equals("\t" + example[1])) throw new AssertionError(out);
            var live = List.of(input.get(0), "\tpush f");
            if (!AsmOptimizer.narrowHighByteLogicalImmediate(live).equals(live)) throw new AssertionError("flags");
        }
        var index = List.of("\tand iz, 0x1fff", "\tor iz, 0x4000", "\tpop sr");
        if (!AsmOptimizer.narrowHighByteLogicalImmediate(index).equals(
                List.of("\tand izh, 31", "\tor izh, 64", "\tpop sr"))) throw new AssertionError("index byte masks");
        var block = List.of("\tor iz, 0x4000", "\textz xiz", "\tld xde, xiz",
                "\tldir (xde+), (xhl+)", "\tpop xde", "\tpop xhl", "\tadd hl, wa");
        if (!AsmOptimizer.narrowHighByteLogicalImmediate(block).get(0).equals("\tor izh, 64"))
            throw new AssertionError("block move does not read flags");
        var blockLive = new java.util.ArrayList<>(block); blockLive.set(6,"\tjr z, .Lend");
        if (!AsmOptimizer.narrowHighByteLogicalImmediate(blockLive).equals(blockLive))
            throw new AssertionError("block move is not a full flag kill");
        for (int wa = 0; wa < 65536; wa++) {
            if ((wa & 0x18ff) != ((wa & 255) | (((wa >>> 8) & 24) << 8))
                    || (wa & 0xff18) != ((wa & 0xff00) | ((wa & 255) & 24))
                    || (wa ^ 0x1800) != ((wa & 255) | (((wa >>> 8) ^ 24) << 8))
                    || (wa ^ 24) != ((wa & 0xff00) | ((wa & 255) ^ 24))) throw new AssertionError("logical value");
        }
        // Canonical zero-extension masks must reach tier-2 selection before
        // encoding narrowing, otherwise later EXTZ cleanup loses its input.
        var zeroMask = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
                "\tld a, 1", "\tand wa, 0ffh", "\tcp a, 0", "\tret");
        var selected = AsmOptimizer.runPasses(zeroMask, false,
                java.util.Set.of("selectTier2Instructions", "narrowHighByteLogicalImmediate"));
        if (selected.stream().noneMatch(s -> AsmPatterns.stripComment(s).equals("extz wa"))
                || selected.stream().anyMatch(s -> AsmPatterns.stripComment(s).equals("and w, 0")))
            throw new AssertionError("zero-extension selection order: " + selected);
        System.out.println("AsmOptimizerHighByteLogicalTest: PASS");
    }
}
