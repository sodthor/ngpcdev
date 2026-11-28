import java.nio.file.*;
import java.util.*;

/** Retain every bit of the word operand, not merely its low byte. */
public final class AsmOptimizerHighByteWordOrTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String pair) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld " + pair.substring(0, 1) + ", (xsp+4)", "\tld " + pair.substring(1) + ", 0",
            "\tor " + pair + ", (xsp+6)", "\tld (04000h), x" + pair,
            "\tcp " + pair + ", 0", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        for (String pair : List.of("wa", "bc", "de", "hl")) {
            var input = fixture(pair); var output = AsmPatterns.foldHighByteWordOr(input);
            require(output.contains("\tld " + pair + ", (xsp+6)"), "full word load");
            require(output.contains("\tor " + pair.substring(0, 1) + ", (xsp+4)"), "byte OR");
            require(output.size() == input.size() - 1, "one instruction saved");
            require(AsmPatterns.foldHighByteWordOr(output).equals(output), "idempotence");
            for (String hazard : List.of("\tadc wa, 0", "\tsbc wa, 0", "\tscc Z, a", "\tjr Z, .Luse",
                    "\tpush sr", "\tcall _opaque", "\tunknown", "\tret")) {
                var blocked = fixture(pair); blocked.set(5, hazard);
                require(AsmPatterns.foldHighByteWordOr(blocked).equals(blocked), "flags " + hazard);
            }
            for (String memory : List.of("(08100h)", "(_global)", "(xhl)", "(xsp+a)", "(xsp-2)", "rwa1")) {
                for (int at : List.of(2, 4)) {
                    var blocked = fixture(pair);
                    blocked.set(at, at == 2 ? "\tld " + pair.substring(0, 1) + ", " + memory : "\tor " + pair + ", " + memory);
                    require(AsmPatterns.foldHighByteWordOr(blocked).equals(blocked), "unsafe source " + memory);
                }
            }
            var boundary = fixture(pair); boundary.add(3, ".Lentry:");
            require(AsmPatterns.foldHighByteWordOr(boundary).equals(boundary), "entry barrier");
            var nonzero = fixture(pair); nonzero.set(3, "\tld " + pair.substring(1) + ", 1");
            require(AsmPatterns.foldHighByteWordOr(nonzero).equals(nonzero), "low lane not zero");
        }
        var noAbi = fixture("wa"); noAbi.remove(0);
        require(AsmPatterns.foldHighByteWordOr(noAbi).equals(noAbi), "requires ABI");
        var annotated = fixture("wa"); annotated.set(3, annotated.get(3) + " ; clear");
        require(String.join("\n", AsmPatterns.foldHighByteWordOr(annotated)).contains("; clear"), "comments");
        for (String pair : List.of("wa", "bc", "de", "hl")) {
            var overlapping = fixture(pair);
            overlapping.set(2, "\tld " + pair.substring(0, 1) + ", (xsp+6)");
            require(AsmPatterns.foldHighByteWordOr(overlapping).size() == overlapping.size() - 1, "overlapping readonly sources");
        }
        var pipeline = AsmOptimizer.runPasses(fixture("wa"), false);
        require(pipeline.contains("\tor w, (xsp+4)"), "pipeline dispatch");
        var leaf = fixture("wa");
        leaf.remove(6); // no local CP to kill outgoing flags
        leaf.addAll(List.of("_caller:", "\tcall _probe", "\tcp wa, 0", "\tret"));
        require(AsmPatterns.foldHighByteWordOr(leaf).contains("\tor w, (xsp+4)"), "neutral leaf tail with caller flag kill");
        var savedLeaf = new ArrayList<>(leaf);
        savedLeaf.add(2,"\tpush xde"); savedLeaf.add(savedLeaf.indexOf("\tret"),"\tpop xde");
        require(AsmPatterns.foldHighByteWordOr(savedLeaf).contains("\tor w, (xsp+4)"), "callee restore before return");
        for (String hazard : List.of("\tadc wa, 0", "\tscc Z, a", "\tpush sr", "\tcall _opaque", "\tret")) {
            var blocked = new ArrayList<>(leaf); blocked.set(blocked.indexOf("\tcp wa, 0"),hazard);
            if (hazard.equals("\tret")) blocked.remove(blocked.size()-1);
            require(AsmPatterns.foldHighByteWordOr(blocked).equals(blocked), "caller observes flags "+hazard);
        }
        var addressTaken = new ArrayList<>(leaf); addressTaken.add("\tlda xhl, _probe");
        require(AsmPatterns.foldHighByteWordOr(addressTaken).equals(addressTaken), "address taken leaf");
        var partialFlags = new ArrayList<>(leaf); partialFlags.add(5,"\tbit 0, a");
        require(AsmPatterns.foldHighByteWordOr(partialFlags).equals(partialFlags), "partial flag writer before return");
        var noCaller = new ArrayList<>(leaf.subList(0,leaf.indexOf("_caller:")));
        require(AsmPatterns.foldHighByteWordOr(noCaller).equals(noCaller), "no assumed return flags ABI");
        for (int word = 0; word < 65536; word++) for (int high : new int[]{0, 1, 0x80, 0xff})
            require((word | (high << 8)) == ((word & 255) | (((word >>> 8) | high) << 8)), "all word bits");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerHighByteWordOrTest: PASS (" + checks + " checks)");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("high-byte-word-or-"); int executions = 0;
        for (String pair : List.of("wa", "bc", "de", "hl")) for (int word : new int[]{0, 255, 256, 511, 0x8123, 65535}) {
            byte[][] binary = new byte[2][];
            for (int variant = 0; variant < 2; variant++) {
                var input = fixture(pair);
                input.addAll(2, List.of("\tld a, 080h", "\tld (xsp+4), a", "\tld wa, " + word, "\tld (xsp+6), wa"));
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(variant == 0 ? input : AsmPatterns.foldHighByteWordOr(input)); code.add("\tend");
                String name = "or" + executions + variant;
                Files.write(dir.resolve(name + ".asm"), code);
                AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binary[variant] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            for (int seed : new int[]{0, 1, 255}) {
                require(AsmOptimizerFrameCompactionTest.execute(binary[0], seed).equals(AsmOptimizerFrameCompactionTest.execute(binary[1], seed)), "assembled full live state");
                executions += 2;
            }
        }
        System.out.println("High-byte word OR assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}