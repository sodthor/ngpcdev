import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerBankCopySourceTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String source, String bank, String dest) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld " + bank + ", " + source, "\tld " + dest + ", " + bank + " ; consume", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        for (String source : List.of("xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz"))
            for (String bank : List.of("xbc1", "xde2", "xhl3"))
                for (String dest : List.of("xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz")) {
                    var input = fixture(source, bank, dest);
                    var output = AsmPatterns.forwardOrdinaryBankCopySources(input);
                    require(output.contains("\tld " + dest + ", " + source + " ; consume"), "ordinary source");
                    require(output.get(2).equals(input.get(2)), "bank save retained");
                    require(AsmPatterns.forwardOrdinaryBankCopySources(output).equals(output), "idempotence");
                    for (String hazard : List.of("\tld " + source + ", 1", "\tinc 1, " + source,
                            "\tld " + source.substring(1) + ", 1", "\tpop " + source,
                            "\tld " + bank + ", 1", "\tld r" + bank.substring(1) + ", 1",
                            ".Lentry:", "\tcall _opaque", "\tunknown", "\tld sr, 0", "\tincf", "\texx")) {
                        var blocked = new ArrayList<>(input); blocked.add(3, hazard);
                        require(AsmPatterns.forwardOrdinaryBankCopySources(blocked).equals(blocked), "barrier " + hazard);
                    }
                }
        var input = fixture("xwa", "xde2", "xde");
        input.add(2, "\tld xwa, xiz");
        require(AsmOptimizer.runPasses(input, false).stream().anyMatch(s -> s.equals("\tld xde, xwa ; consume")), "pipeline");
        var noAbi = new ArrayList<>(input); noAbi.remove(0);
        require(AsmPatterns.forwardOrdinaryBankCopySources(noAbi).equals(noAbi), "ABI required");
        var switched = new ArrayList<>(input); switched.add(2, "\tincf");
        require(AsmPatterns.forwardOrdinaryBankCopySources(switched).equals(switched), "earlier switch");
        var laterSwitch = new ArrayList<>(input); laterSwitch.add("\tldf 2");
        require(AsmPatterns.forwardOrdinaryBankCopySources(laterSwitch).equals(laterSwitch), "function bank stability");
        var partial = fixture("xwa", "xde2", "xde"); partial.add(3, "\tld a, 1");
        require(AsmPatterns.forwardOrdinaryBankCopySources(partial).equals(partial), "byte alias write");
        var auto = fixture("xwa", "xde2", "xde"); auto.add(3, "\tld a, (xwa+)");
        require(AsmPatterns.forwardOrdinaryBankCopySources(auto).equals(auto), "auto-update");
        var unrelated = fixture("xwa", "xde2", "xde"); unrelated.add(3, "\tcp ix, 4");
        unrelated.add(4, "\tld xiy, 123");
        require(AsmPatterns.forwardOrdinaryBankCopySources(unrelated).contains("\tld xde, xwa ; consume"), "unrelated instructions");
        var changed = fixture("xwa", "xde2", "xde"); changed.add(4, "\tld xwa, 1");
        changed.add(5, "\tld xbc, xde2 ; later");
        require(AsmPatterns.forwardOrdinaryBankCopySources(changed).contains("\tld xbc, xde2 ; later"), "bank value survives source write");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerBankCopySourceTest: PASS (" + checks + " checks)");
    }
    private static long cycles(byte[] binary, int seed) {
        var memory = new Memory(binary); var r = new Registers(); r.setSR(0x800 | (seed & 255));
        var random = new Random(seed);
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXSP(0x6b00); r.setPC(0x200000); memory.writeDword(0x6b00, 0x123456);
        var cpu = new Cpu(memory, r);
        for (int steps = 0; steps < 100; steps++) {
            if (r.getPC() == 0x123456) return cpu.getCycles();
            cpu.step();
        }
        throw new AssertionError("return");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("bank-copy-source-"); int executions = 0;
        for (String source : List.of("xwa", "xbc", "xiz")) for (String bank : List.of("xbc1", "xde2", "xhl3")) {
            var input = fixture(source, bank, "xde");
            input.add(2, "\tld " + source + ", 012345678h");
            input.add(5, "\tld " + source + ", 0");
            input.add(6, "\tld xhl, " + bank); // bank copy must remain available
            byte[][] binary = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? input : AsmPatterns.forwardOrdinaryBankCopySources(input)); code.add("\tend");
                String name = source + bank + v; Files.write(dir.resolve(name + ".asm"), code);
                AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[1].length < binary[0].length, "smaller encoding");
            for (int seed = 0; seed < 256; seed++) {
                require(AsmOptimizerFrameCompactionTest.execute(binary[0], seed).equals(
                    AsmOptimizerFrameCompactionTest.execute(binary[1], seed)), "full register/SR/stack state");
                long saved = cycles(binary[0], seed) - cycles(binary[1], seed);
                require(saved > 0, "modeled cycles saved " + source + "/" + bank + ": " + saved);
                executions += 2;
            }
        }
        System.out.println("Bank source forwarding assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}