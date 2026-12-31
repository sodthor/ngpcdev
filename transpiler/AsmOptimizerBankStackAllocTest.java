import java.nio.file.*;
import java.util.*;

/** Focused unit + assembled differential execution tests for AsmOptimizerQAllocation.promoteBankStackSlots
 *  and tail-jump / unreachable callee summaries. */
public final class AsmOptimizerBankStackAllocTest {
    private static int checks = 0;
    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        checks++;
    }

    private static List<String> lines(String... s) {
        return new ArrayList<>(List.of(s));
    }

    /** Tier 0a (spare byte in already-pushed rbc1) + Tier 1 (grow rbc1 -> xbc1 for qbc1 word slot). */
    private static List<String> bankGrowAndSpareByteFixture() {
        return lines(
            AsmPatterns.BANK_ZERO_ABI,
            "_probe:",
            "\tpush rbc1",
            "\tadd xsp, -8\t; frame: 8 bytes",
            "\tld rc1, a",
            "\tld (xsp+0), a",
            "\tld (xsp+2), wa",
            "\tld l, 4",
            ".Lloop:",
            "\tadd a, (xsp+0)",
            "\tld (xsp+0), a",
            "\tadd wa, (xsp+2)",
            "\tld (xsp+2), wa",
            "\tdec 1, l",
            "\tjr NZ, .Lloop",
            "\tld wa, (xsp+2)",
            "\tadd a, (xsp+0)",
            "\tadd a, rc1",
            "\tld hl, wa",
            "\tadd xsp, 8",
            "\tpop rbc1",
            "\tret"
        );
    }

    /** Tier 2 (unused bank-0 ordinary) & Tier 3 (unused bank-1/2) for 32-bit local + incoming read-only arg. */
    private static List<String> longAndIncomingArgFixture() {
        return lines(
            AsmPatterns.BANK_ZERO_ABI,
            "_probe:",
            "\tpush xbc",
            "\tpush xde",
            "\tpush xix",
            "\tpush xiy",
            "\tpush xiz",
            "\tadd xsp, -8\t; frame: 8 bytes",
            "\tld xbc, 1",
            "\tld xde, 2",
            "\tld xix, 3",
            "\tld xiy, 4",
            "\tld xiz, 5",
            "\tld xwa, (xsp+32)",
            "\tld (xsp+0), xwa",
            "\tld l, 4",
            ".Lloop:",
            "\tld xwa, (xsp+0)",
            "\tadd xwa, (xsp+32)",
            "\tadd xwa, xbc",
            "\tld (xsp+0), xwa",
            "\tadd xwa, (xsp+32)",
            "\tadd xwa, (xsp+0)",
            "\tadd xwa, (xsp+32)",
            "\tadd xwa, (xsp+32)",
            "\tadd xwa, (xsp+32)",
            "\tld (xsp+0), xwa",
            "\tdec 1, l",
            "\tjr NZ, .Lloop",
            "\tld xhl, (xsp+0)",
            "\tadd xhl, xde",
            "\tadd xhl, xix",
            "\tadd xhl, xiy",
            "\tadd xhl, xiz",
            "\tadd xsp, 8",
            "\tpop xiz",
            "\tpop xiy",
            "\tpop xix",
            "\tpop xde",
            "\tpop xbc",
            "\tret"
        );
    }

    /** Partial-escape frame [0..4) escaped, [4..8) private -> promoted + compacted. */
    private static List<String> partialEscapeFixture() {
        return lines(
            AsmPatterns.BANK_ZERO_ABI,
            "_caller:",
            "\tcall _probe",
            "\tadd hl, 1",
            "\tret",
            "_probe:",
            "\tpush rde1",
            "\tadd xsp, -8\t; frame: 8 bytes, escaped: 4",
            "\tld re1, a",
            "\tlda xhl, xsp+0",
            "\tld (xhl+0), wa",
            "\tld (xsp+4), wa",
            "\tld l, 3",
            ".Lloop:",
            "\tadd wa, (xsp+4)",
            "\tld (xsp+4), wa",
            "\tdec 1, l",
            "\tjr NZ, .Lloop",
            "\tld hl, (xsp+0)",
            "\tadd hl, (xsp+4)",
            "\tadd l, re1",
            "\tadd xsp, 8",
            "\tpop rde1",
            "\tret"
        );
    }

    /** Caller invoking a tail-jumping callee and a callee with unreachable `jp 0ffffh`. */
    private static List<String> tailJumpAndUnreachableCalleeFixture() {
        return lines(
            AsmPatterns.BANK_ZERO_ABI,
            "_leaf:",
            "\tadd a, 1",
            "\tret",
            "_tail_callee:",
            "\tcall _leaf",
            "\tjp _leaf",
            "_trap_callee:",
            "\tcp a, 0ffh",
            "\tjr Z, .Ltrap",
            "\tadd a, 2",
            "\tret",
            ".Ltrap:",
            "\tjp 0ffffh",
            "\tret",
            "_probe:",
            "\tpush rbc1",
            "\tadd xsp, -4\t; frame: 4 bytes",
            "\tld rc1, a",
            "\tld (xsp+0), wa",
            "\tld (xsp+2), a",
            "\tld l, 3",
            ".Lloop:",
            "\tcall _tail_callee",
            "\tcall _trap_callee",
            "\tadd wa, (xsp+0)",
            "\tld (xsp+0), wa",
            "\tadd a, (xsp+2)",
            "\tld (xsp+2), a",
            "\tdec 1, l",
            "\tjr NZ, .Lloop",
            "\tld hl, (xsp+0)",
            "\tadd l, (xsp+2)",
            "\tadd l, rc1",
            "\tadd xsp, 4",
            "\tpop rbc1",
            "\tret"
        );
    }

    /** Safety: read-before-write local slot must NOT be promoted. */
    private static List<String> readBeforeWriteFixture() {
        return lines(
            AsmPatterns.BANK_ZERO_ABI,
            "_probe:",
            "\tpush rbc1",
            "\tadd xsp, -4\t; frame: 4 bytes",
            "\tld rc1, a",
            "\tcp a, 0",
            "\tjr Z, .Lread",
            "\tld (xsp+0), wa",
            ".Lread:",
            "\tld wa, (xsp+0)",
            "\tadd wa, (xsp+0)",
            "\tld (xsp+0), wa",
            "\tld hl, (xsp+0)",
            "\tadd xsp, 4",
            "\tpop rbc1",
            "\tret"
        );
    }

    /** Safety: written incoming argument must NOT be preloaded/promoted. */
    private static List<String> mutatedArgFixture() {
        return lines(
            AsmPatterns.BANK_ZERO_ABI,
            "_probe:",
            "\tpush rbc1",
            "\tld rc1, a",
            "\tld (xsp+6), wa",
            "\tld wa, (xsp+6)",
            "\tadd wa, (xsp+6)",
            "\tadd wa, (xsp+6)",
            "\tadd wa, (xsp+6)",
            "\tld hl, wa",
            "\tpop rbc1",
            "\tret"
        );
    }

    /** Safety: cc900 partial module must be left unchanged by promoteBankStackSlots. */
    private static List<String> partialModuleFixture() {
        var f = bankGrowAndSpareByteFixture();
        f.add(1, AsmPatterns.PARTIAL_MODULE_MARKER);
        return f;
    }

    /** Safety: protected (fenced) function must be left unchanged by promoteBankStackSlots. */
    private static List<String> protectedFixture() {
        var f = bankGrowAndSpareByteFixture();
        f.add(1, AsmOptimizer.PROTECTED_BEGIN + "_probe");
        f.add(AsmOptimizer.PROTECTED_END + "_probe");
        return f;
    }

    private static void verifyAssembled(Path dir, String name, List<String> before, List<String> after, boolean withStackArg) throws Exception {
        byte[][] bin = new byte[2][];
        for (int v = 0; v < 2; v++) {
            var code = new ArrayList<String>();
            code.add("\tcpu 93C141");
            code.add("\tmaxmode on");
            code.add("\torg 0200000h");
            if (withStackArg) {
                code.add("\tpush xwa");
                code.add("\tcall _probe");
                code.add("\tinc 4, xsp");
                code.add("\tret");
            } else {
                code.add("\tcall _probe");
                code.add("\tret");
            }
            code.addAll(v == 0 ? before : after);
            code.add("\tend");
            String fn = name + "_" + v;
            Files.write(dir.resolve(fn + ".asm"), code);
            Tlcs900Assembler.assembleBin(dir, fn);
            bin[v] = Files.readAllBytes(dir.resolve(fn + ".bin"));
        }
        for (int seed = 0; seed < 64; seed++) {
            var r0 = AsmOptimizerQAllocationTest.execute(bin[0], seed);
            var r1 = AsmOptimizerQAllocationTest.execute(bin[1], seed);
            require(r0.state().equals(r1.state()), name + " state mismatch seed=" + seed);
            require(r1.cycles() < r0.cycles(), name + " expected cycle win: " + r1.cycles() + " vs " + r0.cycles());
        }
    }

    public static void main(String[] args) throws Exception {
        // 1. Tier 0a spare byte (rb1) + Tier 1 grow push rbc1 -> push xbc1 (qbc1)
        var f1 = bankGrowAndSpareByteFixture();
        var o1 = AsmOptimizerQAllocation.promoteBankStackSlots(f1);
        require(o1.contains("\tpush xbc1") && o1.contains("\tpop xbc1"), "grow rbc1 -> xbc1:\n" + String.join("\n", o1));
        require(o1.stream().anyMatch(l -> l.contains("rb1")), "spare byte rb1 used");
        require(o1.stream().anyMatch(l -> l.contains("qbc1")), "upper word qbc1 used");
        require(o1.stream().noneMatch(l -> l.contains("(xsp+")), "all local stack accesses eliminated");
        require(AsmOptimizerQAllocation.promoteBankStackSlots(o1).equals(o1), "idempotent f1");

        // 2. Tier 3 32-bit local + incoming read-only 32-bit arg
        var f2 = longAndIncomingArgFixture();
        var o2 = AsmOptimizerQAllocation.promoteBankStackSlots(f2);
        require(o2.contains("\tpush xwa1") && o2.contains("\tpop xwa1"), "unused bank xwa1 allocated");
        require(o2.stream().anyMatch(l -> l.contains("xbc1")), "second bank xbc1 allocated for arg");
        require(AsmOptimizerQAllocation.promoteBankStackSlots(o2).equals(o2), "idempotent f2");

        // 3. Partial-escape frame promotion + compaction
        var f3 = partialEscapeFixture();
        var o3 = AsmPatterns.compactPrivateLeafFrames(AsmOptimizerQAllocation.promoteBankStackSlots(f3));
        require(o3.stream().anyMatch(l -> l.contains("qde1")), "partial-escape private slot promoted to qde1");
        require(o3.stream().anyMatch(l -> l.contains("add xsp, -4\t; frame: 4 bytes, escaped: 4")), "partial-escape frame compacted 8 -> 4");

        // 4. Tail-jump and unreachable callees preserve bank-1/2 lanes
        var f4 = tailJumpAndUnreachableCalleeFixture();
        var o4 = AsmOptimizerQAllocation.promoteBankStackSlots(f4);
        require(o4.contains("\tpush xbc1"), "tail-jump & unreachable callees allow qbc1");
        require(o4.stream().anyMatch(l -> l.contains("rb1")), "tail-jump & unreachable callees allow rb1");
        require(AsmOptimizerQAllocation.promoteBankStackSlots(o4).equals(o4), "idempotent f4");

        // 5. Safety rejections
        var f5 = readBeforeWriteFixture();
        require(AsmOptimizerQAllocation.promoteBankStackSlots(f5).equals(f5), "read-before-write rejected");
        var f6 = mutatedArgFixture();
        require(AsmOptimizerQAllocation.promoteBankStackSlots(f6).equals(f6), "mutated incoming arg rejected");
        var f7 = partialModuleFixture();
        require(AsmOptimizerQAllocation.promoteBankStackSlots(f7).equals(f7), "cc900 partial module skipped");
        var f8 = protectedFixture();
        require(AsmOptimizerQAllocation.promoteBankStackSlots(f8).equals(f8), "protected function skipped");

        // 6. Assembled differential execution (registers, banks 0..3, flags, stack, cycles)
        Path dir = Files.createTempDirectory("bank-stack-alloc-");
        verifyAssembled(dir, "grow_spare", f1, o1, false);
        verifyAssembled(dir, "long_arg", f2, o2, true);
        verifyAssembled(dir, "partial_esc", f3, o3, false);
        verifyAssembled(dir, "tail_trap", f4, o4, false);

        System.out.println("AsmOptimizerBankStackAllocTest: PASS (" + checks + " checks, 512 assembled executions)");
    }
}
