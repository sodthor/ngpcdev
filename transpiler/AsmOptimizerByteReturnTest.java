import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerByteReturnTest {
    private static int checks;
    private static void require(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    private static List<String> fixture(String source, String temp, String dest, String zero) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\tcall _leaf",
            "\tld (04000h), " + dest, "\tld " + temp + ", 0", "\tld " + zero + ", 0", "\tcp " + dest + ", 0", "\tret",
            "_leaf:", "\tpush xix", "\txor " + zero + ", " + zero,
            "\tld " + temp + ", " + source, "\tld " + dest + ", " + temp, "\tpop xix", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        for (String[] roles : List.of(new String[]{"b", "a", "l", "w"}, new String[]{"c", "e", "h", "d"},
                new String[]{"d", "l", "a", "h"})) {
            var input = fixture(roles[0], roles[1], roles[2], roles[3]); var output = AsmPatterns.foldByteReturnCopies(input);
            require(output.contains("\tld " + roles[2] + ", " + roles[0]), "direct byte copy");
            require(output.size() == input.size() - 2, "copy and zero removed");
            require(AsmPatterns.foldByteReturnCopies(output).equals(output), "idempotence");
            for (String hazard : List.of("\tld (04004h), " + roles[1], "\tadc wa, 0", "\tpush sr", "\tcall _opaque")) {
                var blocked = new ArrayList<>(input); blocked.add(3, hazard);
                var changed = AsmPatterns.foldByteReturnCopies(blocked);
                if (hazard.contains(roles[1]) && hazard.startsWith("\tld")) require(changed.contains("\tld " + roles[1] + ", " + roles[0]), "live intermediate");
                else require(changed.contains("\txor " + roles[3] + ", " + roles[3]), "live/opaque flags");
            }
            var liveZero = new ArrayList<>(input); liveZero.add(3, "\tld (04004h), " + roles[3]);
            require(AsmPatterns.foldByteReturnCopies(liveZero).contains("\txor " + roles[3] + ", " + roles[3]), "live zero lane");
            var escape = new ArrayList<>(input); escape.add("\tdd _leaf");
            require(AsmPatterns.foldByteReturnCopies(escape).equals(escape), "address taken");
            var entry = new ArrayList<>(input); entry.add(12, ".Lentry:");
            require(!AsmPatterns.foldByteReturnCopies(entry).contains("\tld " + roles[2] + ", " + roles[0]), "alternate entry between copies");
        }
        var noCaller = new ArrayList<>(fixture("b", "a", "l", "w").subList(8, 15)); noCaller.add(0, AsmPatterns.BANK_ZERO_ABI);
        require(AsmPatterns.foldByteReturnCopies(noCaller).equals(noCaller), "no caller ABI guessed");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerByteReturnTest: PASS (" + checks + " checks)");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("byte-return-"); int executions = 0;
        for (String[] roles : List.of(new String[]{"b", "a", "l", "w"}, new String[]{"c", "e", "h", "d"}, new String[]{"d", "l", "a", "h"})) {
            byte[][] binary = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var body = fixture(roles[0], roles[1], roles[2], roles[3]);
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? body : AsmPatterns.foldByteReturnCopies(body)); code.add("\tend");
                String name = roles[0] + v; Files.write(dir.resolve(name + ".asm"), code);
                AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[1].length < binary[0].length, "smaller encoding");
            for (int seed = 0; seed < 256; seed++) {
                var before = AsmOptimizerQAllocationTest.execute(binary[0], seed); var after = AsmOptimizerQAllocationTest.execute(binary[1], seed);
                require(before.state().equals(after.state()), "full caller-live state including flags");
                require(after.cycles() < before.cycles(), "faster modeled execution"); executions += 2;
            }
        }
        System.out.println("Byte return assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}