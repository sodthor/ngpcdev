import java.nio.file.*;
import java.util.*;
import sim.*;

/** Assembled full-register/flag comparisons; removed private bytes are not observable. */
public final class AsmOptimizerMovementCleanupExecutionTest {
    static List<Integer> execute(byte[] binary, int value, int flags) {
        Memory m = new Memory(binary); Registers r = new Registers(); r.setSR(0x800 | flags);
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++)
            r.setBankGP32(bank, pair, 0x12345678 + bank * 17 + pair);
        r.setXIZ(value); r.setXSP(0x6b00); r.setPC(0x200000);
        m.writeByte(0x4000, value); m.writeDword(0x6b00, 0x20fff0);
        m.writeDword(0x6ae0, 0x4000); m.writeByte(0x4002, value);
        Cpu cpu = new Cpu(m, r);
        for (int i = 0; i < 200; i++) {
            if (r.getPC() == 0x20fff0) {
                var state = new ArrayList<Integer>();
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(r.getBankGP32(bank, pair));
                state.addAll(List.of(r.getXIX(), r.getXIY(), r.getXIZ(), r.getXSP(), r.getSR(), m.readByte(0x4000), m.readByte(0x4002)));
                return state;
            }
            cpu.step();
        }
        throw new AssertionError("return");
    }
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("movement-cleanup-");
        List<List<String>> fixtures = List.of(
            List.of(AsmPatterns.BANK_ZERO_ABI, "_test:", "push xbc", "add xsp, -32",
                "ld (xsp+20), a", "pushw 2", "call _callee", "inc 2, xsp",
                "add xsp, 32", "pop xbc", "ret", "_callee:", "ld wa, (xsp+4)", "ret"),
            List.of(AsmPatterns.BANK_ZERO_ABI, "_test:", "ld xwa, xiz", "cp xwa, xhl",
                "jr C, .Lkill", "ld xwa, 0", "ret", ".Lkill:", "ld xwa, 0", "ret"),
            AsmOptimizerRegisterBoundCounterTest.fixture(),
            AsmOptimizerBranchDerivedPointerTest.fixture("inc 1, a"));
        int executions = 0;
        for (int f = 0; f < fixtures.size(); f++) {
            var original = fixtures.get(f);
            var optimized = f == 0 ? AsmPatterns.eliminateUnreadCallFrameStores(original)
                : f == 1 ? AsmPatterns.foldCompareRegisterCopies(original)
                : f == 2 ? AsmPatterns.foldRegisterBoundCounterCopies(original) : AsmOptimizerPointerRegions.foldBranchDerivedReloads(original);
            if (original.equals(optimized)) throw new AssertionError("must match");
            byte[][] binaries = new byte[2][];
            for (int variant = 0; variant < 2; variant++) {
                String name = "fixture" + f + "_" + variant;
                var asm = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "_bound equ 04000h", "\torg 0200000h"));
                for (String line : variant == 0 ? original : optimized)
                    asm.add(line.startsWith(";") || line.endsWith(":") ? line : "\t" + line);
                asm.add("\tend"); Files.write(dir.resolve(name + ".asm"), asm);
                for (String tool : List.of("asl.exe", "p2bin.exe")) {
                    var command = new ArrayList<>(List.of("wine", Path.of("../../as/bin", tool).toAbsolutePath().normalize().toString()));
                    command.addAll(tool.equals("asl.exe") ? List.of(name + ".asm") : List.of("-r", "$-$", name + ".p", name + ".bin"));
                    Path log = dir.resolve("command.log");
                    var process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
                    if (process.waitFor() != 0) throw new AssertionError(Files.readString(log));
                }
                binaries[variant] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            for (int value : new int[]{0, 1, 15, 127, 254, 255, 256, 65535, -1}) for (int flags : new int[]{0, 1, 0xff}) {
                if (!execute(binaries[0], value, flags).equals(execute(binaries[1], value, flags))) throw new AssertionError("state " + f + "/" + value);
                executions += 2;
            }
        }
        System.out.println("AsmOptimizerMovementCleanupExecutionTest: PASS (" + executions + " assembled executions; " + dir + ")");
    }
}