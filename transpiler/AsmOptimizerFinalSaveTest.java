import java.nio.file.*;
import java.util.*;
import sim.*;

/** Late INC/DEC frames must not hide physically unused callee saves. */
public final class AsmOptimizerFinalSaveTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String reg, boolean framed, boolean nested) {
        int bytes = AsmPatterns.registerBytes(reg).size();
        var out = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:",
            "\tpushw 1234", "\tcall _leaf", "\tcp wa, 0", "\tinc 2, xsp", "\tret",
            "_leaf:", "\tpush " + reg + " ; unused save"));
        if (framed) out.add("\tdec 8, xsp");
        if (nested) out.addAll(List.of("\tdec 2, xsp", "\tpushw 5678"));
        out.addAll(List.of("\tjr Z, .Lskip", "\tld wa, (xsp+" + (bytes + 4 + (framed ? 8 : 0) + (nested ? 4 : 0)) + ")",
            "\tld (04000h), wa", ".Lskip:"));
        if (nested) out.addAll(List.of("\tinc 4, xsp"));
        if (framed) out.addAll(List.of("\tld (xsp+0), wa", "\tinc 8, xsp"));
        out.addAll(List.of("\tpop " + reg + " ; unused restore", "\tret")); return out;
    }
    public static void main(String[] args) throws Exception {
        for (String reg : List.of("xbc", "xde", "xix", "xiy", "xiz", "bc", "de", "ix", "xhl1", "rbc2")) {
            for (boolean framed : List.of(false, true)) for (boolean nested : List.of(false, true)) {
                if (!framed && nested) continue; // ambiguous unmatched outer-frame shape
                var input = fixture(reg, framed, nested); var output = AsmPatterns.removeUnusedRegisterSaves(input);
                require(!output.equals(input), "removed " + reg + framed + nested);
                require(output.stream().noneMatch(s -> s.strip().startsWith("push " + reg + " ")), "no save");
                require(output.stream().noneMatch(s -> s.strip().startsWith("pop " + reg + " ")), "no restore");
                require(output.contains("\tld wa, (xsp+" + (4 + (framed ? 8 : 0) + (nested ? 4 : 0)) + ")"), "incoming rebase");
                require(output.stream().anyMatch(s -> s.contains("; unused save")), "comments kept");
                require(AsmPatterns.removeUnusedRegisterSaves(output).equals(output), "idempotence");
            }
            for (String hazard : List.of("\tld (04004h), " + reg, "\tcall _opaque", "\tunknown", "\tld sr, 0",
                    "\tincf", "\tld xhl, xsp", "\tlda xhl, xsp+0", "\tld wa, (xsp+8)",
                    "\tld wa, (xsp+7)", "\tjr .Lforeign")) {
                var input = fixture(reg, true, false); input.add(input.indexOf("\tinc 8, xsp"), hazard);
                require(AsmPatterns.removeUnusedRegisterSaves(input).equals(input), "barrier " + reg + hazard);
            }
        }
        for (String alias : List.of("c", "bc", "xbc", "rbc0", "qbc")) {
            var input = fixture("xbc", true, false); input.add(input.indexOf("\tinc 8, xsp"), "\tld (04004h), " + alias);
            require(AsmPatterns.removeUnusedRegisterSaves(input).stream().anyMatch(s -> s.contains("push ")), "live alias " + alias);
            // A low-only use can narrow a save, but cannot remove the low lanes.
            require(AsmPatterns.removeUnusedRegisterSaves(input).stream().anyMatch(s -> s.strip().startsWith("push bc") || s.strip().startsWith("push xbc")), "retain used lanes");
        }
        var external = fixture("xix", true, false); external.add(1, "\tjp .Lskip");
        require(AsmPatterns.removeUnusedRegisterSaves(external).equals(external), "external entry");
        var noAbi = fixture("xix", true, false); noAbi.remove(0);
        require(AsmPatterns.removeUnusedRegisterSaves(noAbi).equals(noAbi), "bank ABI");
        var mismatch = fixture("xix", true, false); mismatch.set(mismatch.size() - 2, "\tpop xiy");
        require(AsmPatterns.removeUnusedRegisterSaves(mismatch).equals(mismatch), "mismatched restore");
        var liveFlags = fixture("xix", true, false); liveFlags.set(4, "\tadc wa, 0");
        require(!AsmPatterns.removeUnusedRegisterSaves(liveFlags).equals(liveFlags), "INC/DEC return flags unchanged");
        var finalInput = fixture("xix", true, false);
        require(AsmOptimizer.runPasses(finalInput, false).stream().noneMatch(s -> s.strip().startsWith("push xix")), "pipeline wiring");
        callFlags();
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerFinalSaveTest: PASS (" + checks + " checks)");
    }
    private record Result(List<Integer> state, long cycles) {}
    private static List<String> callFixture(String... callee) {
        var out = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:",
            "\tpushw 1234", "\tcall _leaf", "\tcall _kills", "\tinc 2, xsp", "\tret",
            "_leaf:", "\tpush xde2", "\tdec 8, xsp", "\tld wa, (xsp+16)",
            "\tld (04000h), wa", "\tadd xsp, 8", "\tpop xde2", "\tret", "_kills:"));
        out.addAll(List.of(callee)); return out;
    }
    private static void callFlags() {
        for (var body : List.of(List.of("\tpush xbc", "\tld xbc, 0", "\tcp wa, 0", "\tpop xbc", "\tret"),
                List.of("\tcall _nested", "\tret", "_nested:", "\txor w, w", "\tret"),
                List.of("\tjr .Lkill", ".Lkill:", "\tadd xsp, -8", "\tadd xsp, 8", "\tret"))) {
            var input = callFixture(body.toArray(String[]::new));
            var output = AsmPatterns.removeUnusedRegisterSaves(input);
            require(!output.contains("\tpush xde2"), "known callee kills incoming flags");
            require(output.contains("\tld wa, (xsp+12)"), "rebase after flag proof");
        }
        for (String hazard : List.of("\tadc wa, 0", "\tsbc wa, 0", "\tjr Z, .Lkill", "\tpush sr", "\tld sr, 0",
                "\tsrl 1, xwa", "\tbit 0, wa", "\tscc Z, a", "\tunknown", "\tcall _opaque", "\tcall _kills", "\tincf")) {
            var input = callFixture(hazard, ".Lkill:", "\tcp wa, 0", "\tret");
            require(AsmPatterns.removeUnusedRegisterSaves(input).contains("\tpush xde2"), "flag-summary barrier " + hazard);
        }
        var noKill = callFixture("\tld wa, 0", "\tret");
        require(AsmPatterns.removeUnusedRegisterSaves(noKill).contains("\tpush xde2"), "flag-neutral callee not a kill");
        var duplicate = callFixture("\tcp wa, 0", "\tret", "_kills:", "\tcp wa, 0", "\tret");
        require(AsmPatterns.removeUnusedRegisterSaves(duplicate).contains("\tpush xde2"), "ambiguous target");
    }
    private static Result execute(byte[] binary, int seed) {
        var memory = new Memory(binary); var r = new Registers(); var random = new Random(seed);
        r.setSR(0x800 | (seed & 255));
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXIX(random.nextInt()); r.setXIY(random.nextInt()); r.setXIZ(random.nextInt());
        r.setXSP(0x6b00); r.setPC(0x200000); memory.writeDword(0x6b00, 0x123456);
        var cpu = new Cpu(memory, r);
        for (int i = 0; i < 100; i++) {
            if (r.getPC() == 0x123456) {
                var state = new ArrayList<Integer>();
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(r.getBankGP32(bank, pair));
                state.addAll(List.of(r.getXIX(), r.getXIY(), r.getXIZ(), r.getXSP(), r.getSR()));
                for (int at = 0x4000; at < 0x4010; at++) state.add(memory.readByte(at));
                for (int at = 0x6b00; at < 0x6b10; at++) state.add(memory.readByte(at));
                return new Result(state, cpu.getCycles());
            }
            cpu.step();
        }
        throw new AssertionError("did not return");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("final-save-"); int executions = 0;
        for (String reg : List.of("xbc", "xde", "xix", "xiy", "xiz", "bc", "de", "ix", "xhl1", "rbc2"))
            for (boolean nested : List.of(false, true)) {
                byte[][] binary = new byte[2][];
                for (int v = 0; v < 2; v++) {
                    var input = fixture(reg, true, nested);
                    var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                    code.addAll(v == 0 ? input : AsmPatterns.removeUnusedRegisterSaves(input)); code.add("\tend");
                    String name = reg + nested + v; Files.write(dir.resolve(name + ".asm"), code);
                    AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                    AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                    binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
                }
                require(binary[1].length < binary[0].length, "smaller encoding");
                for (int seed = 0; seed < 256; seed++) {
                    Result before = execute(binary[0], seed), after = execute(binary[1], seed);
                    require(before.state().equals(after.state()), "full caller-live registers/status/memory");
                    require(after.cycles() < before.cycles(), "faster modeled execution"); executions += 2;
                }
            }
        System.out.println("Final save assembled: PASS (" + executions + " executions; " + dir + ")");
        for (boolean nested : List.of(false, true)) {
            var input = nested ? callFixture("\tcall _nested", "\tret", "_nested:", "\tcp wa, 0", "\tret")
                : callFixture("\tpush xbc", "\tld xbc, 0", "\tcp wa, 0", "\tpop xbc", "\tret");
            byte[][] binaries = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? input : AsmPatterns.removeUnusedRegisterSaves(input)); code.add("\tend");
                String name = "call" + nested + v; Files.write(dir.resolve(name + ".asm"), code);
                AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binaries[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binaries[1].length < binaries[0].length, "call-aware encoding");
            for (int seed = 0; seed < 256; seed++) {
                Result before = execute(binaries[0], seed), after = execute(binaries[1], seed);
                require(before.state().equals(after.state()), "call-aware full state");
                require(after.cycles() < before.cycles(), "call-aware cycles");
            }
        }
        System.out.println("Call-aware save assembled: PASS (1024 executions)");
    }
}