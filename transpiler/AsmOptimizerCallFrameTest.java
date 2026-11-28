import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerCallFrameTest {
    private static int checks;
    private static void require(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    private static List<String> fixture() {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\tpushw 1234", "\tcall _probe", "\tcp wa, 0", "\tinc 2, xsp", "\tret",
            "_probe:", "\tpush rbc2", "\tadd xsp, -4", "\tcp wa, 0", ".Lloop:",
            "\tld wa, (xsp+10)", "\tld (xsp+0), wa", "\tld rbc2, wa", "\tpush wa", "\tcall _leaf", "\tadd xsp, 2",
            "\tcp wa, 0", "\tjr Z, .Ldone", "\tld wa, 0", "\tjr .Lloop", ".Ldone:", "\tadd xsp, 4", "\tpop rbc2", "\tret",
            "_leaf:", "\tpush xde", "\tld wa, (xsp+8)", "\tor w, (xsp+9)", "\tld xde, 04000h", "\tld (xde), wa", "\tld wa, 0", "\tpop xde", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        var input = fixture(); var output = AsmPatterns.eliminateCallPrivateStores(input);
        require(!output.contains("\tld (xsp+0), wa"), "unread store removed");
        require(!output.contains("\tadd xsp, -4") && !output.contains("\tadd xsp, 4"), "frame removed");
        require(output.contains("\tld wa, (xsp+6)"), "incoming argument rebased");
        var cleaned = AsmPatterns.cleanupRegisterValuesAndSaves(output);
        require(!cleaned.contains("\tld rbc2, wa"), "dead bank definition removed across leaf call");
        require(!cleaned.contains("\tpush rbc2") && !cleaned.contains("\tpop rbc2"), "dead bank save removed");
        require(AsmPatterns.eliminateCallPrivateStores(output).equals(output), "idempotence");
        for (String hazard : List.of("\tld a, (xsp+1)", "\tlda xhl, xsp+0", "\tld xhl, xsp", "\tcall _opaque", "\tunknown", "\tld sr, 0",
                "\tld wa, (xsp+3)", "\tld wa, (xsp+4)", "\tjr .Lforeign")) {
            var blocked = fixture(); blocked.add(blocked.indexOf("\tpush wa"), hazard);
            require(AsmPatterns.eliminateCallPrivateStores(blocked).equals(blocked), "barrier " + hazard);
        }
        for (String hazard : List.of("\tld wa, (xsp+10)", "\tlda xhl, xsp+8", "\tcall _opaque", "\tld sr, 0")) {
            var blocked = fixture(); blocked.add(blocked.indexOf("\tld wa, (xsp+8)"), hazard);
            require(AsmPatterns.eliminateCallPrivateStores(blocked).equals(blocked), "callee boundary " + hazard);
        }
        var flags = fixture(); flags.set(flags.indexOf("\tcp wa, 0"), "\tadc wa, 0");
        require(AsmPatterns.eliminateCallPrivateStores(flags).equals(flags), "caller return flags live");
        var entry = fixture(); entry.add(1, "\tjp .Lloop");
        require(AsmPatterns.eliminateCallPrivateStores(entry).equals(entry), "external entry");
        var noAbi = fixture(); noAbi.remove(0);
        require(AsmPatterns.eliminateCallPrivateStores(noAbi).equals(noAbi), "ABI");
        var stackFlags = fixture(); int at = stackFlags.indexOf("\tld wa, (xsp+8)");
        stackFlags.addAll(at, List.of("\tadd xsp, -4", "\tadc wa, 0", "\tadd xsp, 4"));
        require(AsmPatterns.eliminateCallPrivateStores(stackFlags).equals(stackFlags), "callee SP flags consumed");
        var symbols = fixture(); symbols.add(symbols.indexOf(".Lloop:"), "\tlda xhl, _DATA ; keep case");
        require(AsmPatterns.eliminateCallPrivateStores(symbols).contains("\tlda xhl, _DATA ; keep case"), "case-sensitive symbols preserved");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerCallFrameTest: PASS (" + checks + " checks)");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("call-frame-");
        byte[][] binary = new byte[3][];
        for (int v = 0; v < 3; v++) {
            var input = fixture();
            var body = v == 0 ? input : AsmPatterns.eliminateCallPrivateStores(input);
            if (v == 2) body = AsmPatterns.cleanupRegisterValuesAndSaves(body);
            var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h")); code.addAll(body); code.add("\tend");
            String name = "p" + v; Files.write(dir.resolve(name + ".asm"), code);
            AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
            AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
            binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
        }
        require(binary[1].length < binary[0].length && binary[2].length < binary[1].length, "encoding reductions");
        for (int seed = 0; seed < 256; seed++) {
            var before = AsmOptimizerQAllocationTest.execute(binary[0], seed);
            var after = AsmOptimizerQAllocationTest.execute(binary[1], seed);
            var cleaned = AsmOptimizerQAllocationTest.execute(binary[2], seed);
            require(before.state().equals(after.state()) && after.state().equals(cleaned.state()), "full caller-live registers/status/memory");
            require(before.cycles() > after.cycles() && after.cycles() > cleaned.cycles(), "modeled cycles");
        }
        System.out.println("Call frame assembled: PASS (768 executions; " + dir + ")");
    }
}