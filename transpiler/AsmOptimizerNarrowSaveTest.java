import java.util.*;

public final class AsmOptimizerNarrowSaveTest {
    public static void main(String[] args) throws Exception {
        var input = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tpush xbc",
            "\tld bc, 8", "\tldirw (xde+), (xhl+)", "\tpop xbc", "\tret");
        var output = AsmPatterns.narrowLocalRegisterSaves(input);
        if (!output.contains("\tpush bc") || !output.contains("\tpop bc")) throw new AssertionError(output);
        if (!AsmPatterns.narrowLocalRegisterSaves(output).equals(output)) throw new AssertionError("idempotence");
        var runtime = List.of("helper:", "\tpush xbc", "\tld bc, 8", "\tpop xbc", "\tret");
        if (!AsmPatterns.narrowRuntimeRegisterSaves(runtime).contains("\tpush bc"))
            throw new AssertionError("runtime narrowing without bank-zero assumption");
        // Byte-only users still save the containing word, not the whole dword.
        for (String[] lanes : List.of(new String[]{"xwa", "wa", "a", "w"},
                new String[]{"xbc", "bc", "c", "b"}, new String[]{"xde", "de", "e", "d"},
                new String[]{"xhl", "hl", "l", "h"})) {
            for (int lane = 2; lane < lanes.length; lane++) {
                var bytes = List.of(AsmPatterns.BANK_ZERO_ABI, "_byte_probe:", "\tpush " + lanes[0],
                        "\tld " + lanes[lane] + ", 8", "\tpop " + lanes[0], "\tret");
                for (var narrowed : List.of(AsmPatterns.narrowLocalRegisterSaves(bytes),
                        AsmPatterns.narrowRuntimeRegisterSaves(bytes.subList(1, bytes.size())))) {
                    if (!narrowed.contains("\tpush " + lanes[1]) || !narrowed.contains("\tpop " + lanes[1]))
                        throw new AssertionError("byte-only save " + lanes[lane] + ": " + narrowed);
                }
            }
        }
        for (String hazard : List.of("ld qbc, 1", "ld qbc1, 1", "ld xbc1, 1", "ld rbc1, 1",
                "ldf 1", "call other", "ld bc, (xsp+4)", "push wa", "jr next")) {
            var blocked = new ArrayList<>(runtime); blocked.set(2,"\t"+hazard);
            if (!AsmPatterns.narrowRuntimeRegisterSaves(blocked).equals(blocked))
                throw new AssertionError("runtime hazard: "+hazard);
        }
        var cc900 = List.of("\tmodule test", "f_code section code large align=1,1", "\tpublic _probe",
                "_probe:", "\tpush\txbc", "\tld\tbc,8", "\tpop\txbc", "\tret");
        var ccOut = AsmOptimizerCc900.transform(cc900, Set.of("narrowLocalRegisterSaves[final]"), false).lines();
        if (ccOut.stream().noneMatch(s -> s.equals("\tpush\tBC"))
                || ccOut.stream().noneMatch(s -> s.equals("\tpop\tBC"))
                || !AsmOptimizerCc900.DEFAULT_PASSES.contains("narrowLocalRegisterSaves[final]"))
            throw new AssertionError("cc900 save narrowing: " + ccOut);
        var ccByte = new ArrayList<>(cc900); ccByte.set(5, "\tld\tc,8");
        var ccByteOut = AsmOptimizerCc900.transform(ccByte, Set.of("narrowLocalRegisterSaves[final]"), false).lines();
        if (!ccByteOut.contains("\tpush\tBC") || !ccByteOut.contains("\tpop\tBC"))
            throw new AssertionError("cc900 byte-only save: " + ccByteOut);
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
