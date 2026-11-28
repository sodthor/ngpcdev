import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerByteExtensionTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String word, String mask) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tand " + word + ", " + mask, "\tld (04000h), x" + word,
            "\tcp wa, 0", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        for (String word : List.of("wa", "bc", "de", "hl", "ix", "iy", "iz")) {
            for (String mask : List.of("255", "0ffh", "0xFF")) {
                var input = fixture(word, mask);
                var output = AsmPatterns.selectFlagDeadByteExtensions(input);
                require(output.contains("\textz " + word), "word byte normalization " + word);
                require(AsmPatterns.selectFlagDeadByteExtensions(output).equals(output), "idempotence");
            }
            for (String hazard : List.of("\tadc wa, 0", "\tsbc wa, 0", "\tscc Z, a", "\tpush sr", "\tpush f",
                    "\tjr NZ, .Lforeign", "\tcall _opaque", "\tunknown", "\tret", "\tld rfp, 0")) {
                var input = fixture(word, "255"); input.set(3, hazard);
                require(AsmPatterns.selectFlagDeadByteExtensions(input).equals(input), "live flags/opaque " + hazard);
            }
            for (String mask : List.of("0", "254", "256", "65535", "-1", "(xsp+4)", "wa")) {
                var input = fixture(word, mask);
                require(AsmPatterns.selectFlagDeadByteExtensions(input).equals(input), "not byte normalization " + mask);
            }
            var comments = fixture(word, "255"); comments.set(2, comments.get(2) + " ; normalize");
            require(AsmPatterns.selectFlagDeadByteExtensions(comments).contains("\textz " + word + " ; normalize"), "comments");
            var cycle = fixture(word, "255"); cycle.set(3, ".Lloop:"); cycle.set(4, "\tjr .Lloop");
            require(AsmPatterns.selectFlagDeadByteExtensions(cycle).equals(cycle), "no flag kill in cycle");
            var local = fixture(word, "255"); local.add(3, "\tjr .Lkill"); local.add(4, ".Lkill:");
            require(AsmPatterns.selectFlagDeadByteExtensions(local).contains("\textz " + word), "local successor kill");
            require(AsmOptimizer.runPasses(fixture(word, "255"), false).contains("\textz " + word), "late pipeline selection");
        }
        for (String unsupported : List.of("xwa", "xbc", "xix", "rwa1", "a", "ixl", "sp")) {
            var input = fixture(unsupported, "255");
            require(AsmPatterns.selectFlagDeadByteExtensions(input).equals(input), "unsupported width " + unsupported);
        }
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerByteExtensionTest: PASS (" + checks + " checks)");
    }
    private record Result(List<Integer> state, long cycles) {}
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
        Path dir = Files.createTempDirectory("byte-extension-"); int executions = 0;
        for (String word : List.of("wa", "bc", "de", "hl", "ix", "iy", "iz")) {
            byte[][] binary = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var input = fixture(word, "255");
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? input : AsmPatterns.selectFlagDeadByteExtensions(input)); code.add("\tend");
                String name = word + v; Files.write(dir.resolve(name + ".asm"), code);
                AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[0].length - binary[1].length == 2, "two encoding bytes saved");
            for (int seed = 0; seed < 256; seed++) {
                Result before = execute(binary[0], seed), after = execute(binary[1], seed);
                require(before.state().equals(after.state()), "full registers/status/live memory " + word + " " + seed);
                require(after.cycles() < before.cycles(), "faster normalization"); executions += 2;
                if (seed == 0) System.out.println(word + ": " + (before.cycles() - after.cycles()) + " modeled cycles / 2 bytes saved");
            }
        }
        System.out.println("Byte extension assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}