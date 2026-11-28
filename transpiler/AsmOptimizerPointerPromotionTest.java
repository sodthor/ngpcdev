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
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerPointerPromotionTest: PASS (" + checks + " checks)");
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
                AsmOptimizerAddressSchedulingTest.command(dir,"asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir,"p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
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