import java.nio.file.*;
import java.util.*;
import sim.*;

/** Compare generic helper ABIs and exact modulo-2^32 products. */
public final class Ir2Tlcs900Mul32Test {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> oldHelper() {
        return List.of("_C9H_mul32:", "\tpush xbc", "\tpush xde", "\tld xde, 0",
            "\tld xwa, (xsp+16)", "\tld xbc, (xsp+12)", "\tld xhl, 32",
            "._mul32_loop:", "\tsrl 1, xbc", "\tjr NC, ._mul32_skip", "\tadd xde, xwa",
            "._mul32_skip:", "\tsla 1, xwa", "\tsub xhl, 1", "\tjr NZ, ._mul32_loop",
            "\tld xhl, xde", "\tpop xde", "\tpop xbc", "\tret");
    }
    private record Result(List<Integer> state, long cycles, int instructions) {}
    private static Result execute(byte[] binary, int lhs, int rhs, int seed) {
        var memory = new Memory(binary); var r = new Registers(); var random = new Random(seed);
        r.setSR(0x800 | (seed & 255));
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXIX(random.nextInt()); r.setXIY(random.nextInt()); r.setXIZ(random.nextInt());
        r.setXSP(0x6b00); r.setPC(0x200000); memory.writeDword(0x6b00, 0x123456);
        memory.writeDword(0x6b04, rhs); memory.writeDword(0x6b08, lhs);
        var cpu = new Cpu(memory, r);
        for (int i = 0; i < 1000; i++) {
            if (r.getPC() == 0x123456) {
                require(r.getXHL() == (int)((long)lhs * rhs), "exact low-32 product " + lhs + " * " + rhs);
                var state = new ArrayList<Integer>();
                // XWA and flags are caller-clobbered. Normalize/observe them in
                // the caller below; XHL is the return value, every other lane live.
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(r.getBankGP32(bank, pair));
                state.addAll(List.of(r.getXIX(), r.getXIY(), r.getXIZ(), r.getXSP(), r.getSR()));
                for (int at = 0x4000; at < 0x4010; at++) state.add(memory.readByte(at));
                for (int at = 0x6b00; at < 0x6b10; at++) state.add(memory.readByte(at));
                return new Result(state, cpu.getCycles(), i);
            }
            cpu.step();
        }
        throw new AssertionError("did not return");
    }
    public static void main(String[] args) throws Exception {
        var helper = Ir2Tlcs900.mul32HelperAssembly();
        require(helper.stream().filter(s -> s.strip().startsWith("mul ")).count() == 3, "three hardware products");
        require(helper.contains("\tld xwa, (xsp+16)") && helper.contains("\tld xbc, (xsp+12)"), "saved-register argument offsets");
        for (int a : new int[]{0, 1, -1, 65535, 65536, Integer.MIN_VALUE, Integer.MAX_VALUE})
            for (int b : new int[]{0, 1, -1, 65535, 65536, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
                long partial = (a & 65535L) * (b & 65535L)
                    + (((a >>> 16) * (b & 65535L) + (b >>> 16) * (a & 65535L)) << 16);
                require((int)partial == (int)((long)a * b), "partial product identity");
            }
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("Ir2Tlcs900Mul32Test: PASS (" + checks + " checks)");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("mul32-"); byte[][] binary = new byte[3][];
        for (int v = 0; v < 3; v++) {
            var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
            // Simulate a caller with its original far return address and arguments.
            code.addAll(List.of("\tld xwa, (xsp+8)", "\tpush xwa", "\tld xwa, (xsp+8)",
                "\tpush xwa", "\tcall _C9H_mul32", "\tadd xsp, 8", "\tld xwa, 0", "\tcp xhl, 0", "\tret"));
            var body = v == 0 ? oldHelper() : Ir2Tlcs900.mul32HelperAssembly();
            code.addAll(v == 2 ? AsmOptimizer.runPasses(withAbi(body), false) : body); code.add("\tend");
            String name = "mul" + v; Files.write(dir.resolve(name + ".asm"), code);
            AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
            AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
            binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
        }
        long beforeCycles = 0, afterCycles = 0; int executions = 0;
        int[] edges = {0, 1, 2, 255, 256, 65535, 65536, 65537, -1, -2, Integer.MIN_VALUE, Integer.MAX_VALUE, 0x12345678, 0x87654321};
        var random = new Random(900);
        for (int i = 0; i < edges.length * edges.length + 1024; i++) {
            int a = i < edges.length * edges.length ? edges[i / edges.length] : random.nextInt();
            int b = i < edges.length * edges.length ? edges[i % edges.length] : random.nextInt();
            Result before = execute(binary[0], a, b, i), after = execute(binary[1], a, b, i), optimized = execute(binary[2], a, b, i);
            require(before.state().equals(after.state()) && after.state().equals(optimized.state()), "full caller-live state and saved registers");
            require(after.cycles() < before.cycles(), "faster helper");
            beforeCycles += before.cycles(); afterCycles += after.cycles(); executions += 3;
        }
        System.out.println("Mul32 assembled: PASS (" + executions + " executions; code bytes " + binary[0].length + " -> " + binary[1].length
            + "; mean caller+helper cycles " + beforeCycles / 1220.0 + " -> " + afterCycles / 1220.0 + "; " + dir + ")");
    }
    private static List<String> withAbi(List<String> body) {
        var out = new ArrayList<String>(); out.add(AsmPatterns.BANK_ZERO_ABI); out.addAll(body); return out;
    }
}