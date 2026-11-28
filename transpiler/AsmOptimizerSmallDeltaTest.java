import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerSmallDeltaTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String reg, String op, String immediate) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\t" + op + " " + reg + ", " + immediate + " ; small delta", "\tcp wa, 0", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        for (String reg : List.of("a", "w", "b", "c", "d", "e", "h", "l", "wa", "bc", "de", "hl",
                "ix", "iy", "iz", "xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz", "xsp")) {
            int bits = reg.equals("xsp") ? 32 : AsmPatterns.width(reg); long modulus = 1L << bits;
            for (String op : List.of("add", "sub")) for (int n = 1; n <= 8; n++) {
                for (int sign : new int[]{1, -1}) for (String literal : List.of(Integer.toString(sign * n),
                        "0" + Long.toHexString(sign > 0 ? n : modulus - n) + "h",
                        "0x" + Long.toHexString(sign > 0 ? n : modulus - n))) {
                    var input = fixture(reg, op, literal); var output = AsmOptimizer.foldAddSubToIncDec(input);
                    String selected = (sign * (op.equals("add") ? 1 : -1) > 0 ? "inc" : "dec") + " " + n + ", " + reg;
                    require(output.get(2).strip().equals(selected + " ; small delta"), "selection " + reg + " " + op + " " + literal);
                    require(AsmOptimizer.foldAddSubToIncDec(output).equals(output), "idempotence");
                }
            }
            for (String hazard : List.of("\tadc wa, 0", "\tsbc wa, 0", "\tscc Z, a", "\tpush sr", "\tjr NZ, .Lother",
                    "\tcall _opaque", "\tunknown", "\tret", "\tbit 0, a", ".Lentry:")) {
                var blocked = fixture(reg, "add", "-1"); blocked.add(3, hazard);
                require(AsmOptimizer.foldAddSubToIncDec(blocked).equals(blocked), "flags/barrier " + hazard);
            }
            for (String literal : List.of("0", "9", "-9", "(xsp+4)", "wa", Long.toString(modulus + 1))) {
                var blocked = fixture(reg, "add", literal);
                require(AsmOptimizer.foldAddSubToIncDec(blocked).equals(blocked), "not encodable small delta " + literal);
            }
        }
        for (String reg : List.of("rwa1", "ixl", "sr", "_name", "(xhl)")) {
            var input = fixture(reg, "add", "1");
            require(AsmOptimizer.foldAddSubToIncDec(input).equals(input), "unsupported destination");
        }
        require(AsmOptimizer.runPasses(fixture("wa", "add", "0ffffh"), false).get(2).contains("dec 1, wa"), "pipeline");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerSmallDeltaTest: PASS (" + checks + " checks)");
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
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("small-delta-"); int executions = 0;
        for (String reg : List.of("a", "wa", "ix", "xwa")) for (int sign : new int[]{-1, 1}) {
            var input = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:"));
            long modulus = 1L << AsmPatterns.width(reg);
            for (int n = 1; n <= 8; n++) {
                input.add("\tadd " + reg + ", 0" + Long.toHexString(sign > 0 ? n : modulus - n) + "h");
                input.add("\tcp wa, 0");
            }
            input.add("\tret"); var output = AsmOptimizer.foldAddSubToIncDec(input);
            byte[][] binary = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? input : output); code.add("\tend"); String name = reg + sign + v;
                Files.write(dir.resolve(name + ".asm"), code);
                AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[1].length < binary[0].length, "smaller encoding");
            for (int seed = 0; seed < 256; seed++) {
                require(AsmOptimizerFrameCompactionTest.execute(binary[0], seed).equals(AsmOptimizerFrameCompactionTest.execute(binary[1], seed)), "full live state");
                require(cycles(binary[1], seed) < cycles(binary[0], seed), "faster modeled cycles"); executions += 2;
            }
        }
        System.out.println("Small delta assembled: PASS (" + executions + " differential executions; " + dir + ")");
    }
}