import java.util.*;

public final class AsmOptimizerNarrowSaveTest {
    public static void main(String[] args) throws Exception {
        var input = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tpush xbc",
            "\tld bc, 8", "\tldirw (xde+), (xhl+)", "\tpop xbc", "\tret");
        var output = AsmPatterns.narrowLocalRegisterSaves(input);
        if (!output.contains("\tpush bc") || !output.contains("\tpop bc")) throw new AssertionError(output);
        if (!AsmPatterns.narrowLocalRegisterSaves(output).equals(output)) throw new AssertionError("idempotence");
        for (String hazard : List.of("\tld xbc, 8", "\tld bc, (xsp+4)", "\tcall _other", "\tpush wa",
                "\tld xix, xsp", "\tld sr, 0", ".Lentry:", "\tjr .Lexit", "\tmul xbc, wa")) {
            var blocked = new ArrayList<>(input); blocked.set(3, hazard);
            if (!AsmPatterns.narrowLocalRegisterSaves(blocked).equals(blocked)) throw new AssertionError(hazard);
        }
        for (String full : List.of("xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz")) {
            String word = full.substring(1);
            var simple = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tpush " + full,
                "\tld " + word + ", 123", "\tpop " + full, "\tret");
            if (!AsmPatterns.narrowLocalRegisterSaves(simple).contains("\tpush " + word)) throw new AssertionError(full);
            if (Arrays.asList(args).contains("--assemble")) {
                var before = new ArrayList<>(simple);
                // Normalize unused save slots so full-state comparison ignores dead stack bytes.
                before.addAll(5, List.of("\tldw (xsp-4), 0", "\tldw (xsp-2), 0"));
                var dir = java.nio.file.Files.createTempDirectory("narrow-save-");
                byte[] a = AsmOptimizerOldIndexTest.assemble(dir, "before", before);
                byte[] b = AsmOptimizerOldIndexTest.assemble(dir, "after", AsmPatterns.narrowLocalRegisterSaves(before));
                for (int value : new int[]{0, 1, 127, 255}) for (int flags = 0; flags < 32; flags++) {
                    var oldState = AsmOptimizerAddressSchedulingTest.execute(a, value, flags);
                    var newState = AsmOptimizerAddressSchedulingTest.execute(b, value, flags);
                    if (!oldState.state().equals(newState.state()) || newState.cycles() >= oldState.cycles())
                        throw new AssertionError("state/cycles " + full);
                }
            }
        }
        if (Arrays.asList(args).contains("--assemble")) {
            var block = new ArrayList<>(input);
            block.addAll(6, List.of("\tldw (xsp-4), 0", "\tldw (xsp-2), 0"));
            block.addAll(2, List.of("\tld xde, 04000h", "\tld xhl, 04100h", "\tldw (04100h), 01234h"));
            var dir = java.nio.file.Files.createTempDirectory("narrow-block-save-");
            byte[] a = AsmOptimizerOldIndexTest.assemble(dir, "before", block);
            byte[] b = AsmOptimizerOldIndexTest.assemble(dir, "after", AsmPatterns.narrowLocalRegisterSaves(block));
            for (int value : new int[]{0, 1, 127, 255}) for (int flags = 0; flags < 32; flags++) {
                var before = AsmOptimizerAddressSchedulingTest.execute(a, value, flags);
                var after = AsmOptimizerAddressSchedulingTest.execute(b, value, flags);
                if (!before.state().equals(after.state()) || after.cycles() >= before.cycles())
                    throw new AssertionError("block state/cycles");
            }
        }
        System.out.println("AsmOptimizerNarrowSaveTest: PASS");
    }
}
