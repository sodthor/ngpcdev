import java.nio.file.*;
import java.util.*;
import sim.*;

/** Regression tests for available-copy propagation across sized memory-immediate ops,
 *  known-constant register-copy folding, and 16-bit byte-pair load coalescing. */
public class AsmOptimizerConstantAndPairLoadsTest {
    private static List<String> fn(String... body) {
        List<String> lines = new ArrayList<>();
        lines.add(AsmPatterns.BANK_ZERO_ABI);
        lines.add("_f:");
        lines.add("; function-abi: return=byte clobbers=xwa,xhl");
        lines.addAll(Arrays.asList(body));
        return lines;
    }

    private static String join(List<String> lines) {
        return String.join("\n", lines);
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void checkPipeline(List<String> input, List<String> expectedSubseq, List<String> forbidden, String label) {
        List<String> out = AsmPatterns.eliminateAvailableRegisterCopies(input);
        out = AsmPatterns.foldKnownConstantRegisterCopies(out);
        out = AsmPatterns.coalesceBytePairLoads(out);
        out = AsmPatterns.eliminateDeadRegisterCopies(out);
        String text = join(out);
        for (String want : expectedSubseq)
            require(text.contains(want), label + ": expected `" + want + "` in:\n" + text);
        for (String bad : forbidden)
            require(!text.contains(bad), label + ": unexpected `" + bad + "` in:\n" + text);
    }

    /** Assemble both before and after snippets and execute in sim.Cpu to prove identical state. */
    private static void verifyExecution(String label, List<String> bodyBefore, List<String> bodyAfter, String... liveRegs) throws Exception {
        byte[] romBefore = assembleSnippet(bodyBefore);
        byte[] romAfter = assembleSnippet(bodyAfter);
        require(romAfter.length < romBefore.length,
            label + ": expected smaller encoding (" + romBefore.length + " -> " + romAfter.length + ")");
        Registers r0 = runSnippet(romBefore);
        Registers r1 = runSnippet(romAfter);
        for (String reg : liveRegs) {
            int v0 = readReg(r0, reg), v1 = readReg(r1, reg);
            require(v0 == v1, label + ": reg " + reg + " differs: " + v0 + " vs " + v1);
        }
    }

    private static byte[] assembleSnippet(List<String> body) throws Exception {
        Path tmp = Files.createTempDirectory("opt_pair_test_");
        Path asm = tmp.resolve("t.asm");
        List<String> src = new ArrayList<>();
        src.add("\torg 0200000h");
        src.add("_t:");
        src.addAll(body);
        src.add("\thalt");
        Files.writeString(asm, String.join("\n", src) + "\n");
        Tlcs900Assembler.main(new String[]{asm.toString()});
        byte[] rom = Files.readAllBytes(tmp.resolve("t.ngp"));
        Files.walk(tmp).sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        return rom;
    }

    private static Registers runSnippet(byte[] rom) {
        Memory mem = new Memory(rom);
        Registers reg = new Registers();
        reg.setPC(0x200000);
        reg.setXSP(0x6F00);
        reg.setXWA(0x12345678);
        reg.setXBC(0xAABBCCDD);
        reg.setXDE(0x11223344);
        reg.setXHL(0x55667788);
        reg.setXIX(0x99887766);
        reg.setXIY(0x44332211);
        reg.setXIZ(0x01020304);
        Cpu cpu = new Cpu(mem, reg);
        for (int s = 0; s < 50 && !cpu.isHalted(); s++) cpu.step();
        require(cpu.isHalted(), "snippet did not halt");
        return reg;
    }

    private static int readReg(Registers r, String name) {
        return switch (name) {
            case "xwa" -> r.getXWA();
            case "xbc" -> r.getXBC();
            case "xde" -> r.getXDE();
            case "xhl" -> r.getXHL();
            case "xix" -> r.getXIX();
            case "xiy" -> r.getXIY();
            case "xiz" -> r.getXIZ();
            case "wa" -> r.getWA();
            case "bc" -> r.getBC();
            case "de" -> r.getDE();
            case "hl" -> r.getHL();
            case "b" -> r.getB();
            case "e" -> r.getE();
            case "l" -> r.getL();
            default -> throw new IllegalArgumentException(name);
        };
    }

    public static void main(String[] args) throws Exception {
        // 1. Available register copy across cpb/cpw/ldb/ldw + conditional fallthrough.
        checkPipeline(
            fn("\tld iy, wa",
               "\tcpb (_g_beam), 0ffh",
               "\tjrl NZ, .Lskip",
               "\tld wa, iy",
               "\tret",
               ".Lskip:",
               "\tld wa, iy",
               "\tret"),
            List.of("\tld iy, wa", "\tcpb (_g_beam), 0ffh", "\tjrl NZ, .Lskip", ".Lskip:\n\tld wa, iy"),
            List.of("\tjrl NZ, .Lskip\n\tld wa, iy"),
            "available copy across cpb + jrl");

        // Available copy across memory store ldb (xhl+2), 8 without clobbering xhl.
        checkPipeline(
            fn("\tld xhl1, xhl",
               "\tldb (xhl+2), 8",
               "\tld xhl, xhl1",
               "\tret"),
            List.of("\tldb (xhl+2), 8"),
            List.of("\tld xhl, xhl1"),
            "available copy across ldb store");

        // Negative: write to wa between save and reload must block elimination.
        checkPipeline(
            fn("\tld iy, wa",
               "\tcpb (_g_beam), 0ffh",
               "\tinc 1, wa",
               "\tld wa, iy",
               "\tret"),
            List.of("\tld wa, iy"),
            List.of(),
            "modified source blocks available copy");

        // 2. ld wa, 0 ; ld qc, a ; ld qb, a ; ld b, a -> ld qbc, 0 ; ld b, 0 (wa dead).
        checkPipeline(
            fn("\tld wa, 0",
               "\tld qc, a",
               "\tld qb, a",
               "\tld b, a",
               "\tld wa, (04000h)",
               "\tret"),
            List.of("\tld qbc, 0", "\tld b, 0"),
            List.of("\tld wa, 0", "\tld qc, a", "\tld qb, a", "\tld b, a"),
            "zero fanout to qbc + b (wa dead)");

        // Same when wa is still live: wa stays, qbc still folds to ld qbc, 0.
        checkPipeline(
            fn("\tld wa, 0",
               "\tld qc, a",
               "\tld qb, a",
               "\tpush wa",
               "\tcall _use",
               "\tinc 2, xsp",
               "\tret"),
            List.of("\tld wa, 0", "\tld qbc, 0"),
            List.of("\tld qc, a", "\tld qb, a"),
            "zero fanout to qbc (wa live)");

        // 3. ld qc, 1 ; ld qb, 0 -> ld qbc, 1 (both orders).
        checkPipeline(
            fn("\tld qc, 1", "\tld qb, 0", "\tret"),
            List.of("\tld qbc, 1"),
            List.of("\tld qc, 1", "\tld qb, 0"),
            "pair imm lo then hi");
        checkPipeline(
            fn("\tld qb, 0", "\tld qc, 1", "\tret"),
            List.of("\tld qbc, 1"),
            List.of("\tld qc, 1", "\tld qb, 0"),
            "pair imm hi then lo");

        // High byte nonzero: ld qc, 0 ; ld a, 1 ; ld qb, a ; ld b, a -> ld qbc, 0100h ; ld b, 1.
        checkPipeline(
            fn("\tld qc, 0", "\tld a, 1", "\tld qb, a", "\tld b, a", "\tld a, (04000h)", "\tret"),
            List.of("\tld qbc, 0100h", "\tld b, 1"),
            List.of("\tld a, 1", "\tld qc, 0", "\tld qb, a"),
            "pair imm 0100h + dead a");

        // 4. ld wa, 0 ; ld qe, a ; ld qd, a ; ld e, 2 -> ld qde, 0 ; ld e, 2.
        checkPipeline(
            fn("\tld wa, 0", "\tld qe, a", "\tld qd, a", "\tld e, 2", "\tld wa, (04000h)", "\tret"),
            List.of("\tld qde, 0", "\tld e, 2"),
            List.of("\tld wa, 0", "\tld qe, a", "\tld qd, a"),
            "qde zero + e=2");

        // 5. ld qe, 1 ; ld a, 0 ; ld qd, a ; ld e, a -> ld qde, 1 ; ld e, 0 (a dead).
        checkPipeline(
            fn("\tld qe, 1", "\tld a, 0", "\tld qd, a", "\tld e, a", "\tld a, (04000h)", "\tret"),
            List.of("\tld qde, 1", "\tld e, 0"),
            List.of("\tld a, 0", "\tld qe, 1", "\tld qd, a", "\tld e, a"),
            "qde=1 + e=0 (a dead)");

        // Same when a IS reused later: ld a, 0 stays, ld qe, 1 + ld qd, 0 still merges to ld qde, 1!
        checkPipeline(
            fn("\tld qe, 1", "\tld a, 0", "\tld qd, a", "\tld e, a", "\tld (04000h), a", "\tret"),
            List.of("\tld a, 0", "\tld qde, 1", "\tld e, 0"),
            List.of("\tld qe, 1", "\tld qd, a", "\tld e, a"),
            "qde=1 + e=0 (a live)");

        // Constant >= 8 into Q-byte pair: ld a, 9 ; ld qc, a ; ld qb, a -> ld qbc, 0909h.
        checkPipeline(
            fn("\tld a, 9", "\tld qc, a", "\tld qb, a", "\tld a, (04000h)", "\tret"),
            List.of("\tld qbc, 0909h"),
            List.of("\tld a, 9", "\tld qc, a", "\tld qb, a"),
            "pair imm 0909h from known reg");

        // Rule 2b: single-use dead producer > 7: ld a, 9 ; ld qc, a -> ld qc, 9.
        checkPipeline(
            fn("\tld a, 9", "\tld qc, a", "\tld a, (04000h)", "\tret"),
            List.of("\tld qc, 9"),
            List.of("\tld a, 9", "\tld qc, a"),
            "single-use imm > 7 into Q-byte");

        // Rule 2b negative: producer live along taken conditional edge must NOT be deleted!
        checkPipeline(
            fn("\tld a, 9", "\tcp b, 0", "\tjr Z, .Luse", "\tld qc, a", "\tret",
               ".Luse:", "\tld l, a", "\tret"),
            List.of("\tld a, 9", "\tld qc, a"),
            List.of("\tld qc, 9"),
            "imm > 7 producer live on branch target");

        // Word register pair copy: extz wa ; ld qc, a ; ld qb, 0 -> ld qbc, wa.
        checkPipeline(
            fn("\textz wa", "\tld qc, a", "\tld qb, 0", "\tret"),
            List.of("\tld qbc, wa"),
            List.of("\tld qc, a", "\tld qb, 0"),
            "zero-extended wa into qbc");

        // Merge at p when intervening instruction reads p's dest.
        checkPipeline(
            fn("\tld qc, 1", "\tcp qc, 0", "\tld qb, 0", "\tret"),
            List.of("\tld qbc, 1\n\tcp qc, 0"),
            List.of("\tld qb, 0"),
            "merge at earlier load across read of lo");

        // Negative: intervening read of full word blocks merge!
        checkPipeline(
            fn("\tld a, 1", "\tld (04000h), wa", "\tld w, 0", "\tret"),
            List.of("\tld a, 1", "\tld w, 0"),
            List.of("\tld wa, 1"),
            "word read between byte loads blocks merge");

        // Negative: intervening conditional branch blocks byte-pair merge!
        checkPipeline(
            fn("\tld qc, 1", "\tjr NZ, .Lskip", "\tld qb, 0", ".Lskip:", "\tret"),
            List.of("\tld qc, 1", "\tld qb, 0"),
            List.of("\tld qbc, 1"),
            "conditional branch blocks pair merge");

        // Negative: unencodable ld ext16, ext16 must not be emitted.
        checkPipeline(
            fn("\tld qc, qe", "\tld qb, qd", "\tret"),
            List.of("\tld qc, qe", "\tld qb, qd"),
            List.of("\tld qbc, qde"),
            "reject ext-to-ext word copy");

        // Negative: bank-unstable function untouched.
        checkPipeline(
            fn("\tldf 1", "\tld qc, 1", "\tld qb, 0", "\tret"),
            List.of("\tld qc, 1", "\tld qb, 0"),
            List.of("\tld qbc, 1"),
            "bank-unstable function skipped");

        // End-to-end assembler + simulator execution equivalence checks.
        verifyExecution("exec qbc=0 + b=0",
            List.of("\tld wa, 0", "\tld qc, a", "\tld qb, a", "\tld b, a"),
            List.of("\tld qbc, 0", "\tld b, 0"),
            "xbc", "b");
        verifyExecution("exec qbc=0100h + b=1",
            List.of("\tld qc, 0", "\tld a, 1", "\tld qb, a", "\tld b, a"),
            List.of("\tld qbc, 0100h", "\tld b, 1"),
            "xbc", "b");
        verifyExecution("exec qbc=1",
            List.of("\tld qc, 1", "\tld qb, 0"),
            List.of("\tld qbc, 1"),
            "xbc");
        verifyExecution("exec qde=1 + e=0",
            List.of("\tld qe, 1", "\tld a, 0", "\tld qd, a", "\tld e, a"),
            List.of("\tld qde, 1", "\tld e, 0"),
            "xde", "e");
        verifyExecution("exec qde=0101h + e=1",
            List.of("\tld wa, 1", "\tld qe, a", "\tld qd, a", "\tld e, a"),
            List.of("\tld qde, 0101h", "\tld e, 1"),
            "xde", "e");
        verifyExecution("exec extz wa -> qbc",
            List.of("\textz wa", "\tld qc, a", "\tld qb, 0"),
            List.of("\textz wa", "\tld qbc, wa"),
            "xbc", "wa");

        System.out.println("AsmOptimizerConstantAndPairLoadsTest: PASS");
    }
}
