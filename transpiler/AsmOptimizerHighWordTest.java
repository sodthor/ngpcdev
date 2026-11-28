import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerHighWordTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String temp, String source) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld " + temp + ", " + source, "\tsrl 16, " + temp,
            "\tld (04000h), " + temp.substring(1), "\tld " + temp + ", 0", "\tcp wa, 0", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        for (String source : List.of("xwa", "xbc", "xde", "xhl"))
            for (String temp : List.of("xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz")) {
                if (source.equals(temp)) continue;
                var input = fixture(temp, source); var output = AsmPatterns.selectHighWordCopies(input);
                require(output.contains("\tld " + temp.substring(1) + ", q" + source.substring(1)), "direct upper word");
                require(output.size() == input.size() - 1, "one instruction saved");
                require(AsmPatterns.selectHighWordCopies(output).equals(output), "idempotence");
                for (String hazard : List.of("\tpush sr", "\tadc wa, 0", "\tsbc wa, 0", "\tjr Z, .Lforeign", "\tcall _opaque", "\tunknown")) {
                    var blocked = fixture(temp, source); blocked.add(4, hazard);
                    require(AsmPatterns.selectHighWordCopies(blocked).equals(blocked), "flag/barrier " + hazard);
                }
                var live = fixture(temp, source); live.set(4, "\tld (04000h), " + temp);
                require(AsmPatterns.selectHighWordCopies(live).equals(live), "upper word observable");
                var partial = fixture(temp, source); partial.set(5, "\tld " + temp.substring(1) + ", 0");
                require(AsmPatterns.selectHighWordCopies(partial).equals(partial), "upper word live at return");
                var entry = fixture(temp, source); entry.add(3, ".Lentry:");
                require(AsmPatterns.selectHighWordCopies(entry).equals(entry), "alternate entry");
                var wrongShift = fixture(temp, source); wrongShift.set(3, "\tsra 16, " + temp);
                require(AsmPatterns.selectHighWordCopies(wrongShift).equals(wrongShift), "signed extraction");
                var noAbi = fixture(temp, source); noAbi.remove(0);
                require(AsmPatterns.selectHighWordCopies(noAbi).equals(noAbi), "bank ABI");
                var comment = fixture(temp, source); comment.set(3, comment.get(3) + " ; extraction");
                require(String.join("\n", AsmPatterns.selectHighWordCopies(comment)).contains("; extraction"), "comments");
            }
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerHighWordTest: PASS (" + checks + " checks)");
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
        Path dir = Files.createTempDirectory("high-word-"); int executions = 0;
        for (String source : List.of("xwa", "xbc", "xde", "xhl"))
            for (String temp : List.of("xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz")) {
                if (source.equals(temp)) continue;
                byte[][] binary = new byte[2][];
                for (int v = 0; v < 2; v++) {
                    var input = fixture(temp, source);
                    var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                    code.addAll(v == 0 ? input : AsmPatterns.selectHighWordCopies(input)); code.add("\tend");
                    String name = temp + source + v; Files.write(dir.resolve(name + ".asm"), code);
                    AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                    AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                    binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
                }
                require(binary[1].length < binary[0].length, "smaller encoding");
                for (int seed = 0; seed < 256; seed++) {
                    Result before = execute(binary[0], seed), after = execute(binary[1], seed);
                    require(before.state().equals(after.state()), "full registers/status/live memory " + temp + source + seed);
                    require(after.cycles() < before.cycles(), "faster modeled extraction"); executions += 2;
                }
            }
        System.out.println("High word assembled: PASS (" + executions + " differential executions; " + dir + ")");
    }
}