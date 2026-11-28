import java.nio.file.*;
import java.util.*;

/** Reused private cells need per-definition, byte-level successor kills. */
public final class AsmOptimizerPointerLifetimeTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String pointer, String value, List<String> tail) {
        var code = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tadd xsp, -32", "\tld xwa, 04000h", "\tld (xsp+8), xwa",
            // A previous independent lifetime of the same cell.
            "\tld (xsp+16), xwa", "\tld xiz, (xsp+16)",
            "\tld " + value + ", 1234", "\tld " + pointer + ", (xsp+8)",
            "\tinc 2, " + pointer, "\tld (xsp+16), " + pointer,
            "\tld " + pointer + ", (xsp+8)", "\tcp " + value + ", 0",
            "\tld (" + pointer + "), " + value, "\tld " + value + ", 5678",
            "\tld " + pointer + ", (xsp+16)", "\tld (" + pointer + "), " + value,
            "\tld " + pointer + ", 0"));
        code.addAll(tail);
        code.addAll(List.of("\tld xiz, 0", "\tld (xsp+8), xiz", "\tld (xsp+16), xiz",
            "\tadd xsp, 32", "\tret"));
        return code;
    }
    private static List<List<String>> safeTails() {
        return List.of(
            List.of("\tld (xsp+16), xwa", "\tld xiz, (xsp+16)"),
            List.of("\tld (xsp+16), wa", "\tld (xsp+18), wa", "\tld xiz, (xsp+16)"),
            List.of("\tcp wa, 0", "\tjr Z, .Lother", "\tld (xsp+16), xwa", "\tjr .Ljoin",
                ".Lother:", "\tld (xsp+16), xwa", ".Ljoin:", "\tld xiz, (xsp+16)"),
            List.of("\tjr .Lkill", ".Lunused:", "\tld xiz, (xsp+16)", ".Lkill:", "\tld (xsp+16), xwa"),
            List.of("\tld (xsp+16), xwa", ".Lloop:", "\tld xiz, (xsp+16)", "\tcp wa, 0", "\tjr NZ, .Lloop"));
    }
    public static void main(String[] args) throws Exception {
        for (String pointer : List.of("xhl", "xbc", "xix")) for (String value : List.of("de", "wa")) {
            for (var tail : safeTails()) {
                var input = fixture(pointer, value, tail);
                var output = AsmPatterns.foldPrivateDerivedPointers(input);
                require(output.contains("\tld (" + pointer + "+2), " + value), "lifetime fold");
                require(output.size() == input.size() - 4, "only derived traffic removed");
                require(AsmPatterns.foldPrivateDerivedPointers(output).equals(output), "idempotence");
            }
            for (var tail : List.of(
                    List.of("\tld a, (xsp+17)"),
                    List.of("\tld (xsp+16), wa", "\tld xiz, (xsp+16)"),
                    List.of("\tld (xsp+18), wa", "\tor wa, (xsp+16)"),
                    List.of("\tcp wa, 0", "\tjr Z, .Lread", "\tld (xsp+16), xwa", ".Lread:", "\tld xiz, (xsp+16)"),
                    List.of(".Lcycle:", "\tcp wa, 0", "\tjr NZ, .Lcycle"),
                    List.of("\tjr .Lmissing"), List.of("\tunknown"), List.of("\tcall _opaque"),
                    List.of("\tld xiz, xsp"), List.of("\tld sr, 0"))) {
                var input = fixture(pointer, value, tail);
                require(AsmPatterns.foldPrivateDerivedPointers(input).equals(input), "read/barrier " + tail);
            }
            for (String hazard : List.of("\tld (xsp+18), wa", "\tld a, (xsp+17)",
                    ".Lentry:", "\tadc de, 0", "\tld " + pointer.substring(1) + ", 1")) {
                var input = fixture(pointer, value, safeTails().get(0)); input.add(12, hazard);
                require(AsmPatterns.foldPrivateDerivedPointers(input).equals(input), "gap hazard " + hazard);
            }
        }
        var input = fixture("xhl", "de", safeTails().get(0));
        require(AsmOptimizer.runPasses(input, false).stream().anyMatch(s -> s.contains("(xhl+2)")), "pipeline");
        var noAbi = new ArrayList<>(input); noAbi.remove(0);
        require(AsmPatterns.foldPrivateDerivedPointers(noAbi).equals(noAbi), "ABI gate");
        for (int offset : new int[]{5, 8, 11}) {
            var overlap = new ArrayList<>(input);
            overlap.replaceAll(s -> s.replace("(xsp+16)", "(xsp+" + offset + ")"));
            require(AsmPatterns.foldPrivateDerivedPointers(overlap).equals(overlap), "overlapping base/reset");
        }
        var commented = new ArrayList<>(input);
        commented.set(9, commented.get(9) + " ; derived update");
        require(AsmPatterns.foldPrivateDerivedPointers(commented).stream().anyMatch(s -> s.strip().equals("; derived update")), "removed comment preserved");
        System.setProperty("ngpc.derivedPointerLifetimes", "false");
        try {
            require(AsmPatterns.foldPrivateDerivedPointers(input).equals(input), "diagnostic toggle");
        } finally {
            System.clearProperty("ngpc.derivedPointerLifetimes");
        }
        var saved = new ArrayList<>(input);
        saved.addAll(19, List.of("\tpush xbc", "\tld xbc, 100", "\tld hl, 10", "\tdiv xbc, hl", "\tpop xbc"));
        require(AsmPatterns.foldPrivateDerivedPointers(saved).size() == saved.size() - 4, "unrelated balanced save after cell kill");
        var shiftedAccess = new ArrayList<>(input);
        shiftedAccess.addAll(18, List.of("\tpush xbc", "\tld xiz, (xsp+20)", "\tpop xbc"));
        require(AsmPatterns.foldPrivateDerivedPointers(shiftedAccess).equals(shiftedAccess), "shifted stack access");
        livePointerChecks();
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerPointerLifetimeTest: PASS (" + checks + " checks)");
    }
    private static void livePointerChecks() {
        String old = System.getProperty("ngpc.liveDerivedPointers");
        System.setProperty("ngpc.liveDerivedPointers", "true");
        try {
            for (String pointer : List.of("xhl", "xbc", "xix")) {
                var input = fixture(pointer, "de", safeTails().get(0));
                input.add(17, "\tld (xsp+24), " + pointer);
                var output = AsmPatterns.foldPrivateDerivedPointers(input);
                require(output.size() == input.size() - 3, "three live-pointer instructions removed");
                require(output.contains("\tld (" + pointer + "+2), de"), "displaced device store");
                require(output.contains("\tinc 2, " + pointer), "preserve derived live-out");
            }
        } finally {
            if (old == null) System.clearProperty("ngpc.liveDerivedPointers");
            else System.setProperty("ngpc.liveDerivedPointers", old);
        }
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("pointer-lifetimes-"); int executions = 0;
        for (String pointer : List.of("xhl", "xbc", "xix")) for (String value : List.of("de", "wa"))
                for (int shape = 0; shape < 4; shape++) {
            var tail = safeTails().get(shape);
            byte[][] binary = new byte[2][];
            for (int variant = 0; variant < 2; variant++) {
                var input = fixture(pointer, value, tail);
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(variant == 0 ? input : AsmPatterns.foldPrivateDerivedPointers(input)); code.add("\tend");
                String name = pointer + value + shape + variant;
                Files.write(dir.resolve(name + ".asm"), code);
                AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binary[variant] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[1].length < binary[0].length, "smaller encoding");
            for (int seed = 0; seed < 64; seed++) for (int flags : new int[]{0, 1, 0xff}) {
                var a = AsmOptimizerAddressSchedulingTest.execute(binary[0], seed, flags);
                var b = AsmOptimizerAddressSchedulingTest.execute(binary[1], seed, flags);
                require(a.state().equals(b.state()), "assembled register/status/memory equivalence");
                require(b.cycles() < a.cycles(), "cycles improve"); executions += 2;
            }
            // Same rewrite with actual device addresses: compare bus-level
            // write widths, values and ordering as well as final memory.
            var device = fixture(pointer, value, tail);
            device.replaceAll(s -> s.replace("04000h", "08800h"));
            byte[] raw = AsmOptimizerOldIndexTest.assemble(dir, "deviceRaw" + pointer + value + shape, device);
            byte[] optimized = AsmOptimizerOldIndexTest.assemble(dir, "deviceOpt" + pointer + value + shape,
                AsmPatterns.foldPrivateDerivedPointers(device));
            for (int seed = 0; seed < 32; seed++) {
                var x = AsmOptimizerOldIndexTest.execute(raw, seed);
                var y = AsmOptimizerOldIndexTest.execute(optimized, seed);
                require(x.state().equals(y.state()), "device full-state equivalence");
                require(x.writes().equals(y.writes()), "device write width/value/order");
                require(x.writes().size() == 2, "both device writes observed");
                executions += 2;
            }
            String old = System.getProperty("ngpc.liveDerivedPointers");
            System.setProperty("ngpc.liveDerivedPointers", "true");
            try {
                var live = new ArrayList<>(device);live.add(17,"\tld (xsp+24), " + pointer);
                byte[] liveRaw = AsmOptimizerOldIndexTest.assemble(dir,"liveRaw"+pointer+value+shape,live);
                byte[] liveOpt = AsmOptimizerOldIndexTest.assemble(dir,"liveOpt"+pointer+value+shape,
                    AsmPatterns.foldPrivateDerivedPointers(live));
                for(int seed=0;seed<32;seed++) {
                    var x=AsmOptimizerOldIndexTest.execute(liveRaw,seed);
                    var y=AsmOptimizerOldIndexTest.execute(liveOpt,seed);
                    require(x.state().equals(y.state()),"live pointer full state");
                    require(x.writes().equals(y.writes()),"live pointer device trace");
                    executions+=2;
                }
            } finally {
                if(old==null)System.clearProperty("ngpc.liveDerivedPointers");
                else System.setProperty("ngpc.liveDerivedPointers",old);
            }
        }
        System.out.println("Pointer lifetimes assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}