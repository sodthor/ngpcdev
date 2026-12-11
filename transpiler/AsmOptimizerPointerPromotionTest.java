import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerPointerPromotionTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture() {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\tpushw 4", "\tcall _leaf",
            "\tcp wa, 0", "\tinc 2, xsp", "\tret", "_leaf:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tadd xsp, -4", "\tld xwa, 0", "\tld a, (xsp+8)", "\tld xhl, 04000h",
            "\tadd xhl, xwa", "\tld (xsp+0), xhl", "\tld xhl, 04008h", "\tld (xhl), a",
            "\tld xhl, (xsp+0)", "\tld a, (xsp+8)", "\tld (xhl), a", "\tld xhl, 0", "\tadd xsp, 4", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        var input = fixture(); var output = AsmPatterns.promotePrivateLeafPointerFrame(input);
        require(output.contains("\tld xde, 04000h") && output.contains("\tadd xde, xwa"), "direct definition");
        require(output.contains("\tld (xde+0), a"), "direct consumer");
        require(output.size() == input.size() - 2 && output.stream().noneMatch(s -> s.contains("(xsp+0)")), "spill removed");
        require(output.stream().anyMatch(s -> s.startsWith("\tpush xde")) && output.stream().anyMatch(s -> s.startsWith("\tpop xde")), "callee preserved");
        require(output.contains("\tld a, (xsp+8)"), "equal stack footprint");
        require(AsmPatterns.promotePrivateLeafPointerFrame(output).equals(output), "idempotence");
        var busy = fixture(); busy.add(16, "\tld de, 0");
        require(AsmPatterns.promotePrivateLeafPointerFrame(busy).contains("\tld xbc, 04000h"), "choose another unused register");
        for (String hazard : List.of("\tld a, (xsp+1)", "\tld (xsp+0), wa", "\tcall _opaque",
                "\tld rfp, 1", "\tpush xiz", ".Lentry:", "\tld xiz, xsp")) {
            var blocked = fixture(); blocked.add(16, hazard);
            require(AsmPatterns.promotePrivateLeafPointerFrame(blocked).equals(blocked), "hazard " + hazard);
        }
        var liveDefinition = fixture(); liveDefinition.add(15, "\tld (04008h), xhl");
        require(AsmPatterns.promotePrivateLeafPointerFrame(liveDefinition).equals(liveDefinition), "definition live-out");
        var liveUse = fixture(); liveUse.add(20, "\tld (04008h), xhl");
        require(AsmPatterns.promotePrivateLeafPointerFrame(liveUse).equals(liveUse), "consumer live-out");
        var flags = fixture(); flags.set(4, "\tadc wa, 0");
        require(AsmPatterns.promotePrivateLeafPointerFrame(flags).equals(flags), "return flags live");
        var alias = fixture(); alias.add(16, "\tld xde0, 0");
        require(AsmPatterns.promotePrivateLeafPointerFrame(alias).contains("\tld xbc, 04000h"), "bank-zero alias busy");
        var allBusy = fixture(); allBusy.addAll(16,List.of("\tld de, 0", "\tld bc, 0", "\tld ix, 0", "\tld iy, 0", "\tld iz, 0"));
        require(AsmPatterns.promotePrivateLeafPointerFrame(allBusy).equals(allBusy), "no free register");
        var noAbi = fixture(); noAbi.remove(0);
        require(AsmPatterns.promotePrivateLeafPointerFrame(noAbi).equals(noAbi), "requires ABI");
        var fence = fixture(); fence.add(7, AsmOptimizer.PROTECTED_BEGIN + "leaf");
        require(AsmPatterns.promotePrivateLeafPointerFrame(fence).equals(fence), "allocator ownership");
        var comments = fixture(); comments.set(14, comments.get(14) + " ; spill comment");
        comments.set(17, comments.get(17) + " ; reload comment");
        String annotated = String.join("\n", AsmPatterns.promotePrivateLeafPointerFrame(comments));
        require(annotated.contains("; spill comment") && annotated.contains("; reload comment"), "comments retained");
        rematerializationChecks(Arrays.asList(args).contains("--assemble"));
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerPointerPromotionTest: PASS (" + checks + " checks)");
    }
    private static List<String> rematerializationFixture(String accumulator, String pointer, String page) {
        String low = accumulator.equals("xwa") ? "a" : "l";
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_arbitrary:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tpush " + pointer, "\tld " + accumulator + ", 0", "\tld " + low + ", (xsp+8)",
            "\tld " + pointer + ", " + page, "\tadd " + pointer + ", " + accumulator,
            "\tadd " + accumulator + ", 17", "\tld wa, 01234h", "\tld (08800h), wa",
            "\tld a, (xsp+8)", "\tld (" + pointer + "+0), a",
            "\tld xwa, 0", "\tld xhl, 0", "\tpop " + pointer, "\tret"));
    }

    private static void rematerializationChecks(boolean assemble) throws Exception {
        for (String accumulator : List.of("xwa", "xhl")) for (String pointer : List.of("xde", "xbc", "xix")) {
            var input = rematerializationFixture(accumulator, pointer, "08c00h");
            var output = AsmPatterns.rematerializeByteIndexedPointers(input);
            require(output.stream().noneMatch(s -> s.strip().matches("(?:push|pop) " + pointer)), "remove pointer saves " + pointer);
            require(output.contains("\tld xhl, 08c00h") && output.contains("\tld l, (xsp+4)"),
                "rebuild full-width page+byte address " + accumulator + "/" + pointer);
            require(output.contains("\tld (xhl+0), a"), "scratch pointer consumer");
            require(AsmPatterns.rematerializeByteIndexedPointers(output).equals(output), "rematerialization fixed point");
        }
        var input = rematerializationFixture("xwa", "xde", "08c00h");
        for (String hazard : List.of("\tld (xsp+8), a", "\tld (xsp+6), xwa",
                "\tldb (xsp+8), 0", "\tldw (xsp+7), 0", "\taddb (xsp+8), 1",
                "\tldb (08c80h), 0",
                "\tld xhl, xsp", "\tcall _opaque", "\tpush xbc", "\tadd xsp, 2",
                "\tld sr, 0", "\tldf 1", ".Lalternate:", "\tcp xde, 0")) {
            var blocked = new ArrayList<>(input);
            blocked.add(10, hazard);
            require(AsmPatterns.rematerializeByteIndexedPointers(blocked).equals(blocked), "rematerialization barrier " + hazard);
        }
        var liveFlags = new ArrayList<>(input);
        liveFlags.add(8, "\tadc wa, 0");
        require(AsmPatterns.rematerializeByteIndexedPointers(liveFlags).equals(liveFlags), "pointer ADD flags remain live");
        for (String hazard : List.of("\tld (08804h), xde", "\tld (08804h), xhl",
                "\tld hl, 0\n\tld (08804h), xhl")) {
            var live = new ArrayList<>(input);
            live.addAll(13, Arrays.asList(hazard.split("\n")));
            require(AsmPatterns.rematerializeByteIndexedPointers(live).equals(live), "live pointer/scratch lanes " + hazard);
        }
        for (String page : List.of("08c01h", "-256", "01000000h", "_Address")) {
            var blocked = rematerializationFixture("xwa", "xde", page);
            require(AsmPatterns.rematerializeByteIndexedPointers(blocked).equals(blocked), "unsupported page " + page);
        }
        var local = new ArrayList<>(input);
        local.set(5, "\tld a, (xsp+0)");
        require(AsmPatterns.rematerializeByteIndexedPointers(local).equals(local), "only incoming argument bytes may be reread");
        var noAbi = new ArrayList<>(input);
        noAbi.remove(0);
        require(AsmPatterns.rematerializeByteIndexedPointers(noAbi).equals(noAbi), "rematerialization requires ABI");
        var protectedInput = new ArrayList<>(input);
        protectedInput.add(1, AsmOptimizer.PROTECTED_BEGIN + "arbitrary");
        protectedInput.add(AsmOptimizer.PROTECTED_END);
        require(AsmPatterns.rematerializeByteIndexedPointers(protectedInput).equals(protectedInput), "protected rematerialization");
        var partial = new ArrayList<>(input);
        partial.set(4, "\tld wa, 0");
        require(AsmPatterns.rematerializeByteIndexedPointers(partial).equals(partial), "must zero all index lanes");
        var noSave = new ArrayList<>(input);
        noSave.remove("\tpush xde"); noSave.remove("\tpop xde");
        require(AsmPatterns.rematerializeByteIndexedPointers(noSave).equals(noSave), "require a removable save to offset rematerialization cost");
        var priorUse = new ArrayList<>(input);
        priorUse.add(4, "\tld (08804h), xde");
        require(AsmPatterns.rematerializeByteIndexedPointers(priorUse).equals(priorUse), "unrelated pointer lifetime prevents save removal");
        var module = new ArrayList<>(input);
        var untouched = List.of("_untouched:", "\tpush xbc", "\tld wa, 0", "\tpop xbc", "\tret");
        module.addAll(untouched);
        var moduleOutput = AsmPatterns.rematerializeByteIndexedPointers(module);
        require(moduleOutput.subList(moduleOutput.indexOf("_untouched:"), moduleOutput.size()).equals(untouched),
            "save cleanup is scoped to transformed functions");
        if (assemble) {
            Path dir = Files.createTempDirectory("byte-pointer-rematerialization-");
            int fixture = 0, executions = 0;
            for (String accumulator : List.of("xwa", "xhl")) for (String pointer : List.of("xde", "xbc", "xix")) {
                var before = rematerializationFixture(accumulator, pointer, fixture % 2 == 0 ? "08c00h" : "09000h");
                var after = AsmPatterns.rematerializeByteIndexedPointers(before);
                byte[] a = AsmOptimizerOldIndexTest.assemble(dir, "before" + fixture, before);
                byte[] b = AsmOptimizerOldIndexTest.assemble(dir, "after" + fixture, after);
                require(b.length < a.length, "rematerialization reduces code bytes");
                for (int seed = 0; seed < 256; seed++) {
                    var x = AsmOptimizerBytePackingTest.execute(a, seed);
                    var y = AsmOptimizerBytePackingTest.execute(b, seed);
                    require(x.state().equals(y.state()), "rematerialization caller state and full byte index " + seed);
                    require(x.writes().equals(y.writes()), "rematerialization device access width/value/order " + seed);
                    require(y.cycles() < x.cycles(), "rematerialization reduces modeled cycles");
                    executions += 2;
                }
                fixture++;
            }
            System.out.println("Byte-indexed pointer rematerialization: PASS (" + executions + " assembled executions; " + dir + ")");
        }
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("pointer-promotion-"); int executions = 0;
        for (String busy : List.of("", "\tld de, 0", "\tld de, 0\n\tld bc, 0")) {
            var input = fixture(); if (!busy.isEmpty()) input.addAll(16,List.of(busy.split("\n")));
            byte[][] binary = new byte[2][];
            for (int variant = 0; variant < 2; variant++) {
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(variant == 0 ? input : AsmPatterns.promotePrivateLeafPointerFrame(input)); code.add("\tend");
                String name = "promotion" + executions + variant; Files.write(dir.resolve(name + ".asm"), code);
                Tlcs900Assembler.assembleBin(dir, name);
                binary[variant] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            for (int seed : new int[]{0, 1, 255, 65535, -1}) {
                require(AsmOptimizerFrameCompactionTest.execute(binary[0],seed).equals(AsmOptimizerFrameCompactionTest.execute(binary[1],seed)), "assembled full live state");
                executions += 2;
            }
        }
        System.out.println("Pointer promotion assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}