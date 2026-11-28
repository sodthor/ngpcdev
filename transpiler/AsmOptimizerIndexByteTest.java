import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerIndexByteTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String... body) {
        var out = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:"));
        out.addAll(List.of(body)); out.add("\tret"); return out;
    }
    public static void main(String[] args) throws Exception {
        for (String index : List.of("ix", "iy", "iz")) {
            for (String suffix : List.of("l", "h")) {
                String byteReg = index + suffix;
                require(AsmPatterns.width(byteReg) == 8, "width " + byteReg);
                require(AsmPatterns.registerBytes(byteReg).equals(Set.of(index + "0:" + (suffix.equals("h") ? 1 : 0))), "physical lane");
                require(AsmPatterns.mentions("ld a, " + byteReg, "x" + index), "wide alias");
                require(!AsmPatterns.ordinaryMemoryRegister(byteReg), "memory encoding restriction");
                require(!AsmOptimizer.isWordOrDwordReg(byteReg), "byte classification");
            }
            require(Collections.disjoint(AsmPatterns.registerBytes(index + "h"), AsmPatterns.registerBytes(index + "l")), "siblings disjoint");
            require(!AsmPatterns.deadAfter(List.of("\tld " + index + "h, a", "\tld " + index + "l, a", "\tret"), 0, index + "h"), "sibling not overwrite");
            for (String word : List.of("wa", "bc", "de", "hl")) {
                String low = word.substring(1), high = word.substring(0, 1);
                var read = fixture("\tld " + word + ", " + index, "\tld (04000h), " + low,
                    "\tld " + high + ", 0", "\tret");
                require(AsmPatterns.narrowRegisterCopiesWithDeadUpperHalves(read).equals(read), "avoid larger low read");
                var write = fixture("\tld " + index + ", " + word, "\tld " + index + "h, 0", "\tret");
                require(AsmPatterns.narrowRegisterCopiesWithDeadUpperHalves(write).equals(write), "avoid larger low write");
                var live = fixture("\tld " + word + ", " + index, "\tld (04000h), " + word);
                require(AsmPatterns.narrowRegisterCopiesWithDeadUpperHalves(live).equals(live), "high remains live");
                var extraction = fixture("\tld " + word + ", " + index, "\tsrl 8, " + word,
                    "\tld (04000h), " + low, "\tld " + high + ", 0", "\tcp wa, 0");
                require(AsmPatterns.foldIndexByteExtraction(extraction).contains("\tld " + low + ", " + index + "h"), "high extraction");
                require(AsmPatterns.foldIndexByteExtraction(AsmPatterns.foldIndexByteExtraction(extraction)).equals(AsmPatterns.foldIndexByteExtraction(extraction)), "idempotence");
                for (String hazard : List.of("\tpush sr", "\tadc wa, 0", "\tcall _opaque", "\tunknown", "\tjr Z, .Lforeign")) {
                    var blocked = new ArrayList<>(extraction); blocked.add(4, hazard);
                    require(AsmPatterns.foldIndexByteExtraction(blocked).equals(blocked), "flags/barrier " + hazard);
                }
                var liveHigh = new ArrayList<>(extraction); liveHigh.set(4, "\tld (04000h), " + word);
                require(AsmPatterns.foldIndexByteExtraction(liveHigh).equals(liveHigh), "live extraction high");
                var label = new ArrayList<>(extraction); label.add(3, ".Lentry:");
                require(AsmPatterns.foldIndexByteExtraction(label).equals(label), "entry label");
                var noAbi = new ArrayList<>(extraction); noAbi.remove(0);
                require(AsmPatterns.foldIndexByteExtraction(noAbi).equals(noAbi), "ABI");
                var comments = new ArrayList<>(extraction); comments.set(3, comments.get(3) + " ; shift comment");
                require(String.join("\n", AsmPatterns.foldIndexByteExtraction(comments)).contains("; shift comment"), "comments preserved");
                require(AsmOptimizer.runPasses(extraction, false).contains("\tld " + low + ", " + index + "h"), "pipeline");
                var masked = new ArrayList<>(extraction); masked.set(3, "\tand " + word + ", 255");
                require(AsmPatterns.foldIndexByteExtraction(masked).contains("\tld " + low + ", " + index + "l"), "low extraction");
                require(!AsmOptimizer.runPasses(masked, false).contains("\tld " + low + ", " + index + "l"), "pipeline prefers compact word after dead mask removal");
                var liveMasked = new ArrayList<>(masked); liveMasked.set(4, "\tld (04000h), " + word);
                require(AsmPatterns.foldIndexByteExtraction(liveMasked).equals(liveMasked), "normalization preserved when high live");
            }
            var memory = fixture("\tld a, " + index + "l", "\tld (xsp+4), a", "\tld a, 0");
            require(AsmPatterns.foldRegisterCopyToStackStores(memory).equals(memory), "no illegal memory source");
            var aliases = fixture("\tld a, " + index + "l", "\tld " + index + ", wa", "\tld " + index + "l, a");
            require(AsmPatterns.eliminateAvailableRegisterCopies(aliases).equals(aliases), "word clobbers byte copy");
        }
        var twoIndex = fixture("\tld ix, iy", "\tld ixh, 0");
        require(AsmPatterns.narrowRegisterCopiesWithDeadUpperHalves(twoIndex).equals(twoIndex), "no index-index byte LD");
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerIndexByteTest: PASS (" + checks + " checks)");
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
        Path dir = Files.createTempDirectory("index-byte-"); int executions = 0; long savedCycles = 0; int savedBytes = 0;
        for (String index : List.of("ix", "iy", "iz")) for (String word : List.of("wa", "bc", "de", "hl"))
            for (int kind = 2; kind < 4; kind++) {
                String low = word.substring(1), high = word.substring(0, 1);
                var input = fixture("\tld " + word + ", " + index, kind == 2 ? "\tsrl 8, " + word : "\tand " + word + ", 255", "\tld (04000h), " + low, "\tld " + high + ", 0", "\tcp wa, 0");
                var output = AsmPatterns.foldIndexByteExtraction(input);
                require(!input.equals(output), "assembled rule applied");
                byte[][] binary = new byte[2][];
                for (int variant = 0; variant < 2; variant++) {
                    var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                    code.addAll(variant == 0 ? input : output); code.add("\tend"); String name = "index" + executions + variant;
                    Files.write(dir.resolve(name + ".asm"), code);
                    AsmOptimizerAddressSchedulingTest.command(dir, "asl.exe", name + ".asm");
                    AsmOptimizerAddressSchedulingTest.command(dir, "p2bin.exe", "-r", "$-$", name + ".p", name + ".bin");
                    binary[variant] = Files.readAllBytes(dir.resolve(name + ".bin"));
                }
                require(binary[1].length <= binary[0].length, "encoding no larger"); savedBytes += binary[0].length - binary[1].length;
                for (int seed : new int[]{0, 1, 255, 65535, -1, 0x12345678}) {
                    Result before = execute(binary[0], seed), after = execute(binary[1], seed);
                    require(before.state().equals(after.state()), "full register/status/live memory equivalence " + index + " " + word + " " + kind);
                    require(after.cycles() <= before.cycles(), "cycles no worse");
                    savedCycles += before.cycles() - after.cycles(); executions += 2;
                }
            }
        System.out.println("Index byte assembled: PASS (" + executions + " executions; " + savedBytes + " bytes / " + savedCycles + " modeled cycles saved; " + dir + ")");
    }
}