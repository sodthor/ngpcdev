import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerOrdinaryAllocationTest {
    private static int checks;
    private static void require(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    private static List<String> fixture(String source, String target) {
        int size = AsmOptimizerQAllocation.lanes(source).size();
        String accumulator = size == 4 ? "xwa" : size == 2 ? "wa" : "a";
        var code = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", "\tpush " + source));
        // Occupy preceding preferred homes so every ordinary role is exercised.
        for (String pair : List.of("bc", "de", "ix", "iy", "iz")) {
            if (target.endsWith(pair) || size == 1 && target.equals(pair.substring(1))) break;
            code.add("\tpush x" + pair);
        }
        int saves = code.size() - 2;
        code.addAll(List.of("\tld " + source + ", " + accumulator, "\tadd " + accumulator + ", " + source,
            "\tinc 1, " + source, "\tld " + accumulator + ", " + source, "\tld (04000h), " + accumulator));
        for (int i = saves + 1; i >= 2; i--) code.add(code.get(i).replace("push ", "pop "));
        code.add("\tret"); return code;
    }
    public static void main(String[] args) throws Exception {
        for (int width : List.of(1, 2, 4)) for (String pair : List.of("bc", "de", "ix", "iy", "iz")) {
            if (width == 1 && pair.startsWith("i")) continue;
            String target = width == 4 ? "x" + pair : width == 2 ? pair : pair.substring(1);
            for (String family : List.of("wa", "bc", "de", "hl")) for (String bank : List.of("1", "2")) {
                String source = width == 4 ? "x" + family + bank : width == 2 ? "r" + family + bank : "r" + family.charAt(1) + bank;
                var input = fixture(source, target); var output = AsmOptimizerQAllocation.allocateOrdinary(input);
                require(output.contains("\tpush " + target), "home " + source + target);
                require(output.stream().noneMatch(s -> s.contains("push " + source)), "bank save replaced");
                require(AsmOptimizerQAllocation.allocateOrdinary(output).equals(output), "idempotence");
                for (String hazard : List.of("\tcall _opaque", "\tunknown", "\tld sr, 0", "\tld x" + pair + ", 0")) {
                    var blocked = fixture(source, target); blocked.add(blocked.size() - 1, hazard);
                    require(!AsmOptimizerQAllocation.allocateOrdinary(blocked).contains("\tpush " + target), "barrier " + hazard);
                }
                var read = fixture(source, target); read.add(2 + (input.size() - 8) / 2, "\tld " + (width == 4 ? "xwa" : width == 2 ? "wa" : "a") + ", " + source);
                require(AsmOptimizerQAllocation.allocateOrdinary(read).equals(read), "read-before-definition");
            }
        }
        var alias = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_aliases:", "\tpush xbc1",
            "\tld xbc1, xwa", "\tld rb1, a", "\tld a, rc1", "\tld wa, rbc1", "\tpop xbc1", "\tret"));
        var mapped = AsmOptimizerQAllocation.allocateOrdinary(alias);
        require(mapped.contains("\tld xbc, xwa") && mapped.contains("\tld b, a") && mapped.contains("\tld a, c")
            && mapped.contains("\tld wa, bc"), "whole family aliases renamed");
        var highByte = fixture("rh2", "c");
        require(AsmOptimizerQAllocation.allocateOrdinary(highByte).contains("\tpush c"), "high byte source");
        var partial = new ArrayList<>(alias); partial.set(3, "\tld rbc1, wa");
        require(!AsmOptimizerQAllocation.allocateOrdinary(partial).equals(partial), "only defined lanes observed");
        partial.add(4, "\tld xwa, xbc1");
        require(AsmOptimizerQAllocation.allocateOrdinary(partial).equals(partial), "undefined upper lanes read");
        var escaped = fixture("rhl1", "bc"); escaped.add(4, ".Lentry:"); escaped.add(1, "\tjp .Lentry");
        require(AsmOptimizerQAllocation.allocateOrdinary(escaped).equals(escaped), "external entry");
        var qConflict = fixture("xbc1", "xbc"); qConflict.add(4, "\tld wa, qbc");
        require(!AsmOptimizerQAllocation.allocateOrdinary(qConflict).contains("\tpush xbc"), "Q lane conflict");
        var noAbi = fixture("xbc1", "xbc"); noAbi.remove(0);
        require(AsmOptimizerQAllocation.allocateOrdinary(noAbi).equals(noAbi), "ABI");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerOrdinaryAllocationTest: PASS (" + checks + " checks)");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("ordinary-allocation-"); int executions = 0;
        for (int width : List.of(1, 2, 4)) for (String pair : List.of("bc", "de", "ix", "iy", "iz")) {
            if (width == 1 && pair.startsWith("i")) continue;
            String target = width == 4 ? "x" + pair : width == 2 ? pair : pair.substring(1);
            for (String bank : List.of("1", "2")) {
                String source = width == 4 ? "xhl" + bank : width == 2 ? "rhl" + bank : "rl" + bank;
                var input = fixture(source, target); byte[][] binary = new byte[2][];
                int at = input.indexOf("\tinc 1, " + source);
                String accumulator = width == 4 ? "xwa" : width == 2 ? "wa" : "a";
                for (String op : List.of("sub", "adc", "sbc", "and", "or", "xor", "cp"))
                    input.add(at++, "\t" + op + " " + accumulator + ", " + source);
                input.add(at++, "\tdec 1, " + source);
                input.add(at, "\tld " + source + ", 123");
                for (int v = 0; v < 2; v++) {
                    var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                    code.addAll(v == 0 ? input : AsmOptimizerQAllocation.allocateOrdinary(input)); code.add("\tend");
                    String name = target + bank + v; Files.write(dir.resolve(name + ".asm"), code);
                    AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                    AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                    binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
                }
                require(binary[1].length < binary[0].length, "encoding improvement");
                for (int seed = 0; seed < 128; seed++) {
                    var before = AsmOptimizerQAllocationTest.execute(binary[0], seed);
                    var after = AsmOptimizerQAllocationTest.execute(binary[1], seed);
                    require(before.state().equals(after.state()), "full registers/status/live memory " + target + seed
                        + " before=" + before.state() + " after=" + after.state());
                    require(after.cycles() < before.cycles(), "modeled cycles improve"); executions += 2;
                }
            }
        }
        System.out.println("Ordinary allocation assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}