import java.nio.file.*;
import java.util.*;
import sim.*;

/** foldPushMemory, foldSingleBitMemory and foldCountedLoops: structure, hazards and assembled equivalence. */
public final class AsmOptimizerMemoryFormsTest {
    private static int checks;
    private static void require(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }

    private static List<String> fn(String... body) {
        var l = new ArrayList<String>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", AsmPatterns.VOID_SCRATCH_ABI));
        l.addAll(List.of(body));
        return l;
    }
    private static boolean unchanged(java.util.function.UnaryOperator<List<String>> pass, List<String> in) {
        return pass.apply(in).equals(in);
    }

    // ------------------------------------------------------------------ foldPushMemory
    private static void pushStructure() {
        for (String reg : List.of("wa", "bc", "de", "hl", "ix", "iy", "iz"))
            for (String mem : List.of("(04000h)", "(_var)", "(_var+2)", "(xix+2)", "(xbc)".replace("(xbc)", "(xbc+0)"))) {
                var in = fn("\tld " + reg + ", " + mem, "\tpush " + reg, "\tld " + reg + ", 0", "\tret");
                var out = AsmPatterns.foldPushMemory(in);
                require(out.contains("\tpushw " + mem) && out.size() == in.size() - 1, "push folds " + reg + mem);
                require(AsmPatterns.foldPushMemory(out).equals(out), "push idempotence");
            }
        String live = "\tld hl, wa";
        require(unchanged(AsmPatterns::foldPushMemory, fn("\tld wa, (04000h)", "\tpush wa", live, "\tret")), "register still read");
        require(unchanged(AsmPatterns::foldPushMemory, fn("\tld a, (04000h)", "\tpush a", "\tret")), "byte push");
        require(unchanged(AsmPatterns::foldPushMemory, fn("\tld wa, (xsp+4)", "\tpush wa", "\tld wa, 0", "\tret")), "SP-relative source");
        require(unchanged(AsmPatterns::foldPushMemory, fn("\tld xwa, (04000h)", "\tpush xwa", "\tld xwa, 0", "\tret")), "32-bit value");
        require(unchanged(AsmPatterns::foldPushMemory, fn("\tld wa, (04000h)", "\tpush bc", "\tld wa, 0", "\tret")), "different register pushed");
        require(unchanged(AsmPatterns::foldPushMemory, fn("\tld wa, (xhl+)", "\tpush wa", "\tld wa, 0", "\tret")), "auto-increment source");
        require(unchanged(AsmPatterns::foldPushMemory, fn("\tld wa, (04000h)", ".Lbb_x:", "\tpush wa", "\tld wa, 0", "\tret")), "label between");
        var noAbi = fn("\tld wa, (04000h)", "\tpush wa", "\tld wa, 0", "\tret"); noAbi.remove(0);
        require(unchanged(AsmPatterns::foldPushMemory, noAbi), "needs the bank-zero ABI");
    }

    // ------------------------------------------------------------- foldSingleBitMemory
    private static void bitStructure() {
        for (String mem : List.of("(06f86h)", "(04000h)", "(_var)", "(xix+2)", "(xsp+4)"))
            for (int bit = 0; bit < 8; bit++) {
                int mask = 1 << bit;
                var set = fn("\tld a, " + mem, "\tor a, " + mask, "\tld " + mem + ", a", "\tld a, 0", "\tcp a, 5", "\tret");
                var out = AsmPatterns.foldSingleBitMemory(set);
                require(out.contains("\tset " + bit + ", " + mem) && out.size() == set.size() - 2, "set " + bit + mem);
                var res = fn("\tld l, " + mem, "\tand l, " + (255 - mask), "\tld " + mem + ", l", "\tld l, 0", "\tcp a, 5", "\tret");
                out = AsmPatterns.foldSingleBitMemory(res);
                require(out.contains("\tres " + bit + ", " + mem) && out.size() == res.size() - 2, "res " + bit + mem);
                require(AsmPatterns.foldSingleBitMemory(out).equals(out), "bit idempotence");
            }
        var hex = fn("\tld a, (06f86h)", "\tor a, 040h", "\tld (06f86h), a", "\tld a, 0", "\tcp a, 5", "\tret");
        require(AsmPatterns.foldSingleBitMemory(hex).contains("\tset 6, (06f86h)"), "hex mask");
        var negative = fn("\tld a, (04000h)", "\tand a, -9", "\tld (04000h), a", "\tld a, 0", "\tcp a, 5", "\tret");
        require(AsmPatterns.foldSingleBitMemory(negative).contains("\tres 3, (04000h)"), "negative mask");
        String tail = "\tcp a, 5";
        require(unchanged(AsmPatterns::foldSingleBitMemory, fn("\tld a, (04000h)", "\tor a, 3", "\tld (04000h), a", "\tld a, 0", tail, "\tret")), "two bits set");
        require(unchanged(AsmPatterns::foldSingleBitMemory, fn("\tld a, (04000h)", "\tand a, 0f3h", "\tld (04000h), a", "\tld a, 0", tail, "\tret")), "two bits cleared");
        require(unchanged(AsmPatterns::foldSingleBitMemory, fn("\tld a, (04000h)", "\tor a, 0", "\tld (04000h), a", "\tld a, 0", tail, "\tret")), "empty mask");
        require(unchanged(AsmPatterns::foldSingleBitMemory, fn("\tld a, (04000h)", "\tor a, 4", "\tld (04000h), a", "\tld (04001h), a", "\tret")), "register still read");
        require(unchanged(AsmPatterns::foldSingleBitMemory, fn("\tld a, (04000h)", "\tor a, 4", "\tld (04000h), a", "\tld a, 0", "\tjr Z, .Lbb_y", ".Lbb_y:", "\tret")), "flags still read");
        require(unchanged(AsmPatterns::foldSingleBitMemory, fn("\tld wa, (04000h)", "\tor wa, 4", "\tld (04000h), wa", "\tld wa, 0", tail, "\tret")), "word register");
        require(unchanged(AsmPatterns::foldSingleBitMemory, fn("\tld a, (04000h)", "\tor a, 4", "\tld (04002h), a", "\tld a, 0", tail, "\tret")), "different address");
        require(unchanged(AsmPatterns::foldSingleBitMemory, fn("\tld a, (04000h)", "\tor a, e", "\tld (04000h), a", "\tld a, 0", tail, "\tret")), "register mask");
        require(unchanged(AsmPatterns::foldSingleBitMemory, fn("\tld a, (04000h)", "\txor a, 4", "\tld (04000h), a", "\tld a, 0", tail, "\tret")), "xor is not handled");
        require(unchanged(AsmPatterns::foldSingleBitMemory, fn("\tld a, (xwa+1)", "\tor a, 4", "\tld (xwa+1), a", "\tld a, 0", tail, "\tret")), "address uses the temporary");
    }

    // --------------------------------------------------------------- foldCountedLoops
    private static List<String> loop(String reg, int count, String... body) {
        var l = fn("\tld " + reg + ", " + count, ".Lbb_loop:");
        l.addAll(List.of(body));
        l.addAll(List.of("\tsub " + reg + ", 1", "\tjr NZ, .Lbb_loop", "\tcp a, 5", "\tret"));
        return l;
    }
    private static void loopStructure() {
        for (String reg : List.of("b", "c", "d", "e", "h", "l", "bc", "de", "hl")) {
            var in = loop(reg, 7, "\tadd a, 3");
            var out = AsmPatterns.foldCountedLoops(in);
            require(out.contains("\tdjnz " + reg + ", .Lbb_loop") && out.size() == in.size() - 1
                && !out.contains("\tsub " + reg + ", 1"), "djnz " + reg);
            require(AsmPatterns.foldCountedLoops(out).equals(out), "djnz idempotence");
        }
        require(unchanged(AsmPatterns::foldCountedLoops, loop("ix", 7, "\tadd a, 3")), "index register");
        require(unchanged(AsmPatterns::foldCountedLoops, loop("xbc", 7, "\tadd a, 3")), "long register");
        var step = loop("bc", 7, "\tadd a, 3"); step.set(step.indexOf("\tsub bc, 1"), "\tsub bc, 2");
        require(unchanged(AsmPatterns::foldCountedLoops, step), "step other than one");
        var cond = loop("bc", 7, "\tadd a, 3"); cond.set(cond.indexOf("\tjr NZ, .Lbb_loop"), "\tjr Z, .Lbb_loop");
        require(unchanged(AsmPatterns::foldCountedLoops, cond), "other condition");
        // The first instruction at the target reads the flags: they must not be replaced by DJNZ's pass-through.
        require(unchanged(AsmPatterns::foldCountedLoops, loop("bc", 7, "\tjr Z, .Lbb_skip", ".Lbb_skip:", "\tadd a, 3")), "flags read at the target");
        var live = loop("bc", 7, "\tadd a, 3"); live.set(live.indexOf("\tcp a, 5"), "\tjr Z, .Lbb_end");
        live.add(live.size() - 1, ".Lbb_end:");
        require(unchanged(AsmPatterns::foldCountedLoops, live), "flags read after the loop");
        var forward = fn("\tld bc, 7", "\tadd a, 3", "\tsub bc, 1", "\tjr NZ, .Lbb_later", "\tadd a, 1", ".Lbb_later:", "\tcp a, 5", "\tret");
        require(unchanged(AsmPatterns::foldCountedLoops, forward), "forward target");
        var unknown = loop("bc", 7, "\tadd a, 3", "\tmystery 5");
        require(unchanged(AsmPatterns::foldCountedLoops, unknown), "instruction of unknown size");
        var far = new ArrayList<String>(); for (int i = 0; i < 24; i++) far.add("\tld xwa, (06f00h)");
        far.add("\tadd a, 3");
        require(unchanged(AsmPatterns::foldCountedLoops, loop("bc", 7, far.toArray(new String[0]))), "target beyond the displacement");
        var near = new ArrayList<String>(); for (int i = 0; i < 10; i++) near.add("\tld xwa, (06f00h)");
        near.add("\tadd a, 3");
        require(AsmPatterns.foldCountedLoops(loop("bc", 7, near.toArray(new String[0]))).contains("\tdjnz bc, .Lbb_loop"), "target within the bound");
        var otherFn = fn("\tld bc, 7", "\tret", "_other:", AsmPatterns.VOID_SCRATCH_ABI, "\tadd a, 3", "\tsub bc, 1", "\tjr NZ, .Lbb_loop", "\tcp a, 5", "\tret");
        otherFn.add(3, ".Lbb_loop:");
        require(unchanged(AsmPatterns::foldCountedLoops, otherFn), "label of another function");
    }

    // ------------------------------------------------------------------------- assembled
    record Result(List<Integer> state, long cycles) {}
    static Result execute(byte[] binary, int seed) {
        var memory = new Memory(binary); var r = new Registers(); var random = new Random(seed);
        r.setSR(0x800 | (seed & 255));
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) r.setBankGP32(bank, pair, random.nextInt());
        r.setXIX(random.nextInt()); r.setXIY(random.nextInt()); r.setXIZ(random.nextInt());
        r.setXSP(0x6b00); r.setPC(0x200000); memory.writeDword(0x6b00, 0x123456);
        var cpu = new Cpu(memory, r);
        for (int i = 0; i < 20000; i++) {
            if (r.getPC() == 0x123456) {
                var state = new ArrayList<Integer>();
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) state.add(r.getBankGP32(bank, pair));
                state.addAll(List.of(r.getXIX(), r.getXIY(), r.getXIZ(), r.getXSP(), r.getSR()));
                for (int at = 0x4000; at < 0x4020; at++) state.add(memory.readByte(at));
                for (int at = 0x6f80; at < 0x6fa0; at++) state.add(memory.readByte(at));
                for (int at = 0x6ae0; at < 0x6b10; at++) state.add(memory.readByte(at));
                return new Result(state, cpu.getCycles());
            }
            cpu.step();
        }
        throw new AssertionError("did not return");
    }
    private static byte[] assemble(Path dir, String name, List<String> body) throws Exception {
        var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
        for (String l : body) if (!l.startsWith(";")) code.add(l);
        code.add("\tend");
        Files.write(dir.resolve(name + ".asm"), code);
        Tlcs900Assembler.assembleBin(dir, name);
        return Files.readAllBytes(dir.resolve(name + ".bin"));
    }
    /** Runs input and pass(input) for many register/flag seeds; returns {bytesSaved, cyclesSaved (constant)}. */
    private static long[] compare(Path dir, String name, List<String> input, java.util.function.UnaryOperator<List<String>> pass,
                                  int seeds, boolean constantSaving) throws Exception {
        var output = pass.apply(input);
        require(!output.equals(input), name + ": pass must change the fixture");
        byte[] before = assemble(dir, name + "a", input), after = assemble(dir, name + "b", output);
        long cycles = Long.MIN_VALUE;
        for (int seed = 0; seed < seeds; seed++) {
            var x = execute(before, seed); var y = execute(after, seed);
            require(x.state().equals(y.state()), name + ": full state, seed " + seed);
            long saved = x.cycles() - y.cycles();
            require(saved > 0, name + ": cycles must improve");
            if (constantSaving) { if (cycles == Long.MIN_VALUE) cycles = saved; require(saved == cycles, name + ": constant saving"); }
        }
        return new long[]{before.length - after.length, cycles};
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("memory-forms-"); int runs = 0;
        List<String> prelude = List.of("\tld xix, 04000h", "\tld (04000h), xde", "\tld (04004h), xbc", "\tld (06f86h), xhl", "\tld (04008h), xwa");
        for (String reg : List.of("wa", "bc", "de", "hl", "ix", "iy", "iz"))
            for (String mem : List.of("(04000h)", "(04004h)", "(06f86h)", "(xix+8)")) {
                String sink = reg.equals("hl") ? "bc" : "hl";
                var body = new ArrayList<String>(); body.addAll(prelude);
                body.add("\tld " + reg + ", " + mem); body.add("\tpush " + reg); body.add("\tld " + reg + ", 0");
                body.add("\tpop " + sink); body.add("\tret");
                var in = fn(body.toArray(new String[0]));
                long[] saved = compare(dir, "push" + reg + Math.abs(mem.hashCode()), in, AsmPatterns::foldPushMemory, 16, true);
                require(saved[0] == 1 && saved[1] == 15, "pushw saves 1 byte and 15 cycles, got " + Arrays.toString(saved)); runs += 32;
            }
        for (String base : List.of("xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz"))
            for (String disp : List.of("+0", "+1", "+8", "+127", "+128", "+200", "+1000"))
                for (String reg : List.of("wa", "bc", "de", "hl", "ix", "iy", "iz")) {
                    String mem = "(" + base + disp + ")";
                    String sink = reg.equals("hl") ? "bc" : "hl";
                    var body = new ArrayList<String>(prelude);
                    body.add("\tld " + base + ", 04000h"); body.add("\tld (04008h), xde"); body.add("\tld (040c8h), xbc"); body.add("\tld (04400h), xhl");
                    body.add("\tld " + reg + ", " + mem); body.add("\tpush " + reg); body.add("\tld " + reg + ", 0");
                    body.add("\tpop " + sink); body.add("\tret");
                    long[] saved = compare(dir, "pushbase" + base + disp.hashCode() + reg, fn(body.toArray(new String[0])),
                        AsmPatterns::foldPushMemory, 6, true);
                    require(saved[0] == 1 && saved[1] == 15, "pushw " + mem + " saves 1 byte and 15 cycles: " + Arrays.toString(saved)); runs += 12;
                }
        for (String mem : List.of("(04000h)", "(04004h)", "(06f86h)", "(xix+8)", "(xsp+4)"))
            for (int bit = 0; bit < 8; bit++) for (String op : List.of("or", "and")) for (String tmp : List.of("a", "w", "l", "h")) {
                int mask = op.equals("or") ? 1 << bit : 255 - (1 << bit);
                var body = new ArrayList<String>(prelude);
                body.add("\tld " + tmp + ", " + mem); body.add("\t" + op + " " + tmp + ", " + mask); body.add("\tld " + mem + ", " + tmp);
                body.add("\tld " + tmp + ", 0"); body.add("\tcp a, 5"); body.add("\tret");
                long[] saved = compare(dir, "bit" + op + bit + tmp + Math.abs(mem.hashCode()), fn(body.toArray(new String[0])),
                    AsmPatterns::foldSingleBitMemory, 4, true);
                require(saved[0] > 0, "set/res shrinks the code"); runs += 8;
            }
        for (String reg : List.of("b", "c", "d", "e", "h", "l", "bc", "de", "hl"))
            for (int count : new int[]{1, 2, 3, 7, 40}) {
                var in = loop(reg, count, "\tadd a, 3", "\tld (04000h), a");
                long[] saved = compare(dir, "loop" + reg + count, in, AsmPatterns::foldCountedLoops, 8, false);
                require(saved[0] == (reg.length() == 1 ? 2 : 3), "djnz saves 2 bytes (byte register) or 3 (word register): " + saved[0]); runs += 16;
            }
        System.out.println("Memory forms assembled: PASS (" + runs + " executions; " + dir + ")");
    }

    public static void main(String[] args) throws Exception {
        pushStructure(); bitStructure(); loopStructure();
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerMemoryFormsTest: PASS (" + checks + " checks)");
    }
}
