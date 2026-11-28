import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerInternalSaveTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String reg) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tpush " + reg, "\tsla 1, xwa", "\tld " + reg + ", xwa",
            "\tsla 2, xwa", "\tadd xwa, " + reg, "\tpop " + reg,
            "\tlda " + reg + ", 04000h", "\tld (" + reg + "), xwa", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        for (String reg : List.of("xbc", "xde", "xhl", "xix", "xiy", "xiz")) {
            var input = fixture(reg); var output = AsmPatterns.eliminateDeadInternalSaves(input);
            require(output.size() == input.size() - 2, "save pair removed " + reg);
            require(AsmPatterns.eliminateDeadInternalSaves(output).equals(output), "idempotence");
            require(AsmOptimizer.runPasses(input, false).stream().noneMatch(s -> s.strip().equals("push " + reg)), "pipeline");
            for (String hazard : List.of("\tld a, (xsp+4)", "\tld a, (xhl)", "\tld (04000h), a",
                    "\tld xde, xsp", "\tlda xde, xsp+4", "\tpush wa", "\tpop wa", "\tcall _opaque",
                    "\tjr .Lexit", ".Lentry:", "\tld sr, 0", "\texx", "\tunknown")) {
                var blocked = fixture(reg); blocked.add(4, hazard);
                require(AsmPatterns.eliminateDeadInternalSaves(blocked).equals(blocked), "window barrier " + hazard);
            }
            for (String overwrite : List.of("\tld " + reg.substring(1) + ", 0", "\tld " + reg + ", " + reg,
                    "\tlda " + reg + ", " + reg + "+4", "\tld " + reg + ", (xsp+4)", ".Lentry:", "\tret")) {
                var blocked = fixture(reg); blocked.set(8, overwrite);
                require(AsmPatterns.eliminateDeadInternalSaves(blocked).equals(blocked), "overwrite barrier " + overwrite);
            }
            var mismatch = fixture(reg); mismatch.set(7, "\tpop xwa");
            require(AsmPatterns.eliminateDeadInternalSaves(mismatch).equals(mismatch), "mismatched restore");
            var comment = fixture(reg); comment.set(2, comment.get(2) + " ; save"); comment.set(7, comment.get(7) + " ; restore");
            String text = String.join("\n", AsmPatterns.eliminateDeadInternalSaves(comment));
            require(text.contains("; save") && text.contains("; restore"), "comments");
            var flags = fixture(reg); flags.set(9, "\tadc wa, 0");
            require(AsmPatterns.eliminateDeadInternalSaves(flags).size() == flags.size() - 2, "live flags preserved");
        }
        var noAbi = fixture("xhl"); noAbi.remove(0);
        require(AsmPatterns.eliminateDeadInternalSaves(noAbi).equals(noAbi), "ABI");
        var bounded = fixture("xhl"); for (int i = 0; i < 17; i++) bounded.add(4, "\tnop");
        require(AsmPatterns.eliminateDeadInternalSaves(bounded).equals(bounded), "bounded window");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerInternalSaveTest: PASS (" + checks + " checks)");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("internal-save-"); int executions = 0; long savedCycles = 0; int savedBytes = 0;
        for (String reg : List.of("xbc", "xde", "xhl", "xix", "xiy", "xiz")) {
            byte[][] binary = new byte[2][];
            for (int variant = 0; variant < 2; variant++) {
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                var input = fixture(reg);
                code.addAll(variant == 0 ? input : AsmPatterns.eliminateDeadInternalSaves(input)); code.add("\tend");
                String name = "save" + executions + variant; Files.write(dir.resolve(name + ".asm"), code);
                AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binary[variant] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[1].length < binary[0].length, "smaller encoding");
            savedBytes += binary[0].length - binary[1].length;
            for (int seed : new int[]{0, 1, 255, 65535, -1, 0x12345678}) {
                require(AsmOptimizerFrameCompactionTest.execute(binary[0], seed).equals(AsmOptimizerFrameCompactionTest.execute(binary[1], seed)), "full registers/status/live memory");
                long before = cycles(binary[0], seed), after = cycles(binary[1], seed);
                require(after < before, "fewer modeled cycles"); savedCycles += before - after;
                executions += 2;
            }
        }
        System.out.println("Internal save assembled: PASS (" + executions + " differential executions; " + savedBytes + " bytes / " + savedCycles + " modeled cycles saved; " + dir + ")");
    }
    private static long cycles(byte[] binary, int seed) {
        var memory = new Memory(binary); var r = new Registers(); var random = new Random(seed);
        r.setSR(0x800 | (seed & 255));
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXSP(0x6b00); r.setPC(0x200000); memory.writeDword(0x6b00, 0x123456);
        var cpu = new Cpu(memory, r);
        for (int i = 0; i < 100; i++) {
            if (r.getPC() == 0x123456) return cpu.getCycles();
            cpu.step();
        }
        throw new AssertionError("did not return");
    }
}