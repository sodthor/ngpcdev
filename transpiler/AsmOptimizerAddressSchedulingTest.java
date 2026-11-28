import java.nio.file.*;
import java.util.*;
import sim.*;

/** Address scheduling is independent of register roles, constants and games. */
public final class AsmOptimizerAddressSchedulingTest {
    private static int checks;
    private static void require(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }
    private static List<String> fixture(String r, String t, String d) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_independent_addresses:",
            "\tadd xsp, -32", "\tld " + t + ", " + r,
            "\tsla 2, " + r, "\tadd " + r + ", 012340h", "\tld (xsp+4), " + r,
            "\tld " + r + ", " + t, "\tld " + d + ", 045670h", "\tadd " + d + ", " + r,
            "\tld (xsp+12), " + d, "\tld " + r + ", 0", "\tld " + t + ", 0",
            "\tcp " + d + ", 0", "\tadd xsp, 32", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        List<String> regs = List.of("xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz");
        for (String r : regs) for (String t : regs) for (String d : regs) {
            if (r.equals(t) || r.equals(d) || t.equals(d)) continue;
            var input = fixture(r, t, d);
            var output = AsmPatterns.scheduleIndependentAddressComputations(input);
            require(output.size() == input.size() - 2, "permutation " + r + t + d);
            require(output.indexOf("\tadd " + d + ", " + r) < output.indexOf("\tsla 2, " + r), "non-destructive first");
            require(AsmPatterns.scheduleIndependentAddressComputations(output).equals(output), "idempotence");
            for (String use : List.of("\tld (xsp+20), " + r, "\tld (xsp+20), " + t,
                    "\tadc " + d + ", 0", "\tscc C, a", "\tjr Z, .Luse", "\tpush sr", "\tunknown")) {
                var blocked = fixture(r, t, d); blocked.add(11, use);
                require(AsmPatterns.scheduleIndependentAddressComputations(blocked).equals(blocked), "live-out " + use);
            }
        }
        for (int at = 3; at <= 10; at++) for (String barrier : List.of(".Lentry:", "\tcall _opaque", "\tld rfp, 1")) {
            var blocked = fixture("xwa", "xbc", "xhl"); blocked.set(at, barrier);
            require(AsmPatterns.scheduleIndependentAddressComputations(blocked).equals(blocked), "window barrier");
        }
        for (String cell : List.of("(xsp+4)", "(xsp+5)", "(xsp+7)", "(xsp+30)", "(xsp+36)", "(xhl)", "(08800h)")) {
            var blocked = fixture("xwa", "xbc", "xhl"); blocked.set(10, "\tld " + cell + ", xhl");
            require(AsmPatterns.scheduleIndependentAddressComputations(blocked).equals(blocked), "alias/nonprivate " + cell);
        }
        for (String escape : List.of("\tld xiz, xsp", "\tlda xiz, xsp+4")) {
            var blocked = fixture("xwa", "xbc", "xhl"); blocked.add(13, escape);
            require(AsmPatterns.scheduleIndependentAddressComputations(blocked).equals(blocked), "frame escape");
        }
        for (String shift : List.of("sla", "sll", "srl", "sra")) for (int count : new int[]{1, 8, 16}) {
            var input = fixture("xwa", "xbc", "xhl"); input.set(4, "\t" + shift + " " + count + ", xwa");
            input.set(5, "\tadd xwa, 0x1234"); input.set(8, "\tld xhl, 5678");
            require(AsmPatterns.scheduleIndependentAddressComputations(input).size() == input.size() - 2, "shift/base variations");
        }
        for (String change : List.of("\tsla 0, xwa", "\tsla 17, xwa", "\tsla bc, xwa", "\trl 2, xwa")) {
            var blocked = fixture("xwa", "xbc", "xhl"); blocked.set(4, change);
            require(AsmPatterns.scheduleIndependentAddressComputations(blocked).equals(blocked), "unsupported shift");
        }
        for (String change : List.of("\tadd xwa, xhl", "\tadd xwa, (xsp+20)", "\tadc xwa, 1")) {
            var blocked = fixture("xwa", "xbc", "xhl"); blocked.set(5, change);
            require(AsmPatterns.scheduleIndependentAddressComputations(blocked).equals(blocked), "dependent/memory/flag ALU");
        }
        var dependent = fixture("xwa", "xbc", "xhl"); dependent.set(8, "\tld xhl, xbc");
        require(AsmPatterns.scheduleIndependentAddressComputations(dependent).equals(dependent), "dependent base");
        var partial = fixture("xwa", "xbc", "xhl"); partial.set(11, "\tld wa, 0"); partial.add(12, "\tld (xsp+20), xwa");
        require(AsmPatterns.scheduleIndependentAddressComputations(partial).equals(partial), "partial overwrite leaves upper bytes live");
        var nested = fixture("xwa", "xbc", "xhl"); nested.add(3, "\tpush xiz");
        require(AsmPatterns.scheduleIndependentAddressComputations(nested).equals(nested), "changed frame depth");
        var noAbi = fixture("xwa", "xbc", "xhl"); noAbi.remove(0);
        require(AsmPatterns.scheduleIndependentAddressComputations(noAbi).equals(noAbi), "bank ABI required");
        for (String t : List.of("xwa", "wa", "a", "xsp", "xwa1")) {
            var blocked = fixture("xwa", t, "xhl");
            require(AsmPatterns.scheduleIndependentAddressComputations(blocked).equals(blocked), "overlap/width/bank");
        }
        var comments = fixture("xwa", "xbc", "xhl"); comments.set(3, comments.get(3) + " ; save");
        comments.set(7, comments.get(7) + " ; restore");
        String text = String.join("\n", AsmPatterns.scheduleIndependentAddressComputations(comments));
        require(text.contains("; save") && text.contains("; restore"), "comments survive");
        require(AsmOptimizer.runPasses(fixture("xwa", "xbc", "xhl"), false).stream()
            .noneMatch(s -> s.strip().equals("ld xbc, xwa")), "pipeline dispatch");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerAddressSchedulingTest: PASS (" + checks + " checks)");
    }
    static void command(Path dir, String tool, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("wine", Path.of("../../as/bin", tool).toAbsolutePath().normalize().toString()));
        command.addAll(List.of(args));
        Path log = dir.resolve("command.log");
        ProcessBuilder builder = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("WINEDEBUG", "-all");
        if (builder.start().waitFor() != 0) throw new AssertionError(Files.readString(log));
    }
    record Result(List<Integer> state, long cycles) {}
    static Result execute(byte[] binary, int value, int flags) {
        Memory memory = new Memory(binary);
        Registers r = new Registers(); r.setSR(0x800 | flags);
        Random random = new Random(value);
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXIX(value); r.setXIY(value); r.setXIZ(value);
        r.setBankGP32(0, 0, value); r.setBankGP32(0, 1, value);
        r.setBankGP32(0, 2, value); r.setBankGP32(0, 3, value);
        r.setXSP(0x6b00); memory.writeDword(0x6b00, 0x123456); r.setPC(0x200000);
        Cpu cpu = new Cpu(memory, r);
        for (int step = 0; step < 100; step++) {
            if (r.getPC() == 0x123456) {
                List<Integer> state = new ArrayList<>();
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(r.getBankGP32(bank, pair));
                state.addAll(List.of(r.getXIX(), r.getXIY(), r.getXIZ(), r.getXSP(), r.getSR()));
                for (int address = 0x6ae0; address < 0x6b08; address++) state.add(memory.readByte(address));
                for (int address = 0x4000; address < 0x4020; address++) state.add(memory.readByte(address));
                return new Result(state, cpu.getCycles());
            }
            cpu.step();
        }
        throw new AssertionError("did not return");
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("address-scheduling-");
        int executions = 0;
        for (String[] roles : List.of(new String[]{"xwa", "xbc", "xhl"}, new String[]{"xde", "xhl", "xwa"},
                new String[]{"xix", "xiy", "xiz"})) {
            byte[][] binaries = new byte[2][];
            for (int variant = 0; variant < 2; variant++) {
                var body = fixture(roles[0], roles[1], roles[2]);
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(variant == 0 ? body : AsmPatterns.scheduleIndependentAddressComputations(body)); code.add("\tend");
                String name = roles[0] + variant;
                Files.write(dir.resolve(name + ".asm"), code);
                command(dir, "asl.exe", name + ".asm");
                command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                binaries[variant] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            for (int value : new int[]{0, 1, 63, 255, 256, 65535, 0x7fffffff, -1, Integer.MIN_VALUE})
                for (int flags : new int[]{0, 1, 0xff}) {
                    Result before = execute(binaries[0], value, flags), after = execute(binaries[1], value, flags);
                    require(before.state.equals(after.state), "assembled full state");
                    require(after.cycles < before.cycles, "cycles improve"); executions += 2;
                }
        }
        System.out.println("Address scheduling assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}