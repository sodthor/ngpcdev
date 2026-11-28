import java.util.*;
import java.nio.file.*;
import sim.*;

public final class AsmOptimizerFrameCompactionTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String... body) {
        var out = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\tcall _leaf", "\tcp wa, 0", "\tret",
            "_leaf:", "\tadd xsp, -18 ; frame: 18 bytes", "\tcp wa, 0"));
        out.addAll(List.of(body)); out.addAll(List.of("\tadd xsp, 18 ; free frame", "\tret")); return out;
    }
    public static void main(String[] args) throws Exception {
        var input = fixture("\tld (xsp+4), xhl", "\tld a, (xsp+22)", "\tld xhl, (xsp+4)", "\tld (xhl), a");
        var output = AsmPatterns.compactPrivateLeafFrames(input);
        require(output.contains("\tadd xsp, -4\t; frame: 4 bytes"), "18 to 4");
        require(output.contains("\tld (xsp+0), xhl") && output.contains("\tld xhl, (xsp+0)"), "local relocation");
        require(output.contains("\tld a, (xsp+8)"), "argument relocation");
        require(AsmPatterns.compactPrivateLeafFrames(output).equals(output), "idempotence");
        var empty = AsmPatterns.compactPrivateLeafFrames(fixture("\tld a, (xsp+22)"));
        require(empty.contains("\tld a, (xsp+4)") && empty.stream().noneMatch(s -> s.contains("add xsp")), "empty frame removed");
        for (String hazard : List.of("\tlda xix, xsp+4", "\tld xix, xsp", "\tcall _opaque", "\tpush xiz",
                "\tld a, (xsp+18)", "\tld wa, (xsp+17)", "\tld sr, 0", "\tunknown")) {
            var blocked = fixture("\tld (xsp+4), xhl", hazard);
            require(AsmPatterns.compactPrivateLeafFrames(blocked).equals(blocked), "barrier " + hazard);
        }
        var flags = fixture("\tld (xsp+4), xhl"); flags.set(3, "\tadc wa, 0");
        require(AsmPatterns.compactPrivateLeafFrames(flags).equals(flags), "returned flags live");
        var escaped = fixture("\tld (xsp+4), xhl"); escaped.add("\tdd _leaf");
        require(AsmPatterns.compactPrivateLeafFrames(escaped).equals(escaped), "address taken");
        var overlap = AsmPatterns.compactPrivateLeafFrames(fixture("\tld (xsp+4), xhl", "\tld wa, (xsp+6)"));
        require(overlap.contains("\tld wa, (xsp+2)"), "overlapping ranges preserved");
        var gaps = AsmPatterns.compactPrivateLeafFrames(fixture("\tld (xsp+0), wa", "\tld (xsp+12), xhl"));
        require(gaps.contains("\tld (xsp+4), xhl"), "holes packed with alignment");
        var entryFlags = fixture("\tld (xsp+4), xhl"); entryFlags.set(7, "\tadc wa, 0");
        require(AsmPatterns.compactPrivateLeafFrames(entryFlags).equals(entryFlags), "allocation flags live");
        var noCaller = new ArrayList<>(input.subList(5, input.size())); noCaller.add(0, AsmPatterns.BANK_ZERO_ABI);
        require(AsmPatterns.compactPrivateLeafFrames(noCaller).equals(noCaller), "unknown return flag consumers");
        var branch = fixture("\tjr Z, .Lskip", "\tld (xsp+4), xhl", ".Lskip:", "\tld a, (xsp+22)");
        require(AsmPatterns.compactPrivateLeafFrames(branch).contains("\tld (xsp+0), xhl"), "balanced CFG");
        var badBranch = fixture("\tjr Z, .Lforeign", "\tld (xsp+4), xhl");
        require(AsmPatterns.compactPrivateLeafFrames(badBranch).equals(badBranch), "foreign CFG");
        var bank = fixture("\tld (xsp+4), xhl"); bank.remove(0);
        require(AsmPatterns.compactPrivateLeafFrames(bank).equals(bank), "requires ABI");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerFrameCompactionTest: PASS (" + checks + " checks)");
    }
    static List<Integer> execute(byte[] binary, int seed) {
        var memory = new Memory(binary); var r = new Registers(); r.setSR(0x800 | (seed & 255));
        var random = new Random(seed);
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXSP(0x6b00); r.setPC(0x200000); memory.writeDword(0x6b00, 0x123456);
        var cpu = new Cpu(memory, r);
        for (int i = 0; i < 100; i++) {
            if (r.getPC() == 0x123456) {
                var state = new ArrayList<Integer>();
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(r.getBankGP32(bank, pair));
                state.addAll(List.of(r.getXIX(), r.getXIY(), r.getXIZ(), r.getXSP(), r.getSR()));
                for (int at = 0x4000; at < 0x4010; at++) state.add(memory.readByte(at));
                for (int at = 0x6b00; at < 0x6b08; at++) state.add(memory.readByte(at));
                return state;
            }
            cpu.step();
        }
        throw new AssertionError("did not return");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("frame-compaction-"); int executions = 0;
        for (boolean empty : List.of(false, true)) for (boolean saved : List.of(false, true)) {
            var input = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\tpushw 1234", "\tcall _leaf",
                "\tcp wa, 0", "\tinc 2, xsp", "\tret", "_leaf:"));
            if (saved) input.add("\tpush xbc");
            input.addAll(List.of("\tadd xsp, -18 ; frame: 18 bytes", "\tcp wa, 0"));
            int argument = saved ? 26 : 22;
            if (!empty) input.addAll(List.of("\tld xhl, 04000h", "\tld (xsp+4), xhl", "\tld wa, (xsp+" + argument + ")",
                "\tld xhl, (xsp+4)", "\tld (xhl), wa"));
            else input.addAll(List.of("\tld wa, (xsp+" + argument + ")", "\tld (04000h), wa"));
            input.add("\tadd xsp, 18 ; free frame"); if (saved) input.add("\tpop xbc"); input.add("\tret");
            byte[][] binaries = new byte[2][];
            for (int variant = 0; variant < 2; variant++) {
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                var body = variant == 0 ? input : AsmPatterns.compactPrivateLeafFrames(input);
                if (variant == 1) require(!body.equals(input), "assembled compaction applied");
                code.addAll(body); code.add("\tend"); String name = "frame" + executions + variant;
                Files.write(dir.resolve(name + ".asm"), code);
                AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binaries[variant] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            for (int seed : new int[]{0, 1, 255, 65535, -1}) {
                require(execute(binaries[0], seed).equals(execute(binaries[1], seed)), "assembled register/live memory/stack equivalence");
                executions += 2;
            }
        }
        System.out.println("Frame compaction assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}