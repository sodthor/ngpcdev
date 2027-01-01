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

        // 7. Stack-depth passes: colorPrivateFrameSlots, narrowShrinkWrappedSaves,
        //    foldEpilogueTailCalls, ISR reti liveness, hoistLoopTableAddresses clobber guard.
        testStackDepthPasses(dir);

        System.out.println("AsmOptimizerBankStackAllocTest: PASS (" + checks + " checks, assembled executions verified)");
    }

    private static void testStackDepthPasses(Path dir) throws Exception {
        // 7a. colorPrivateFrameSlots merges non-overlapping sequential slots and preserves interfering ones.
        var colorDisjoint = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_probe:", "\tcall _work", "\tcp wa, 0", "\tret",
            "_work:",
            "\tlda xsp, xsp-8\t; frame: 8 bytes",
            "\tld (xsp+0), xwa", "\tld xhl, (xsp+0)", "\tadd xhl, 1",
            "\tld (xsp+4), xhl", "\tld xwa, (xsp+4)",
            "\tlda xsp, xsp+8", "\tret"
        );
        var colorOut = AsmPatterns.colorPrivateFrameSlots(colorDisjoint);
        require(colorOut.stream().anyMatch(l -> l.contains("lda xsp, xsp-4")),
            "colorPrivateFrameSlots merges disjoint 4B slots 8 -> 4:\n" + String.join("\n", colorOut));
        verifyAssembled(dir, "color_disjoint", colorDisjoint, colorOut, false);

        var colorInterf = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_probe:", "\tcall _work", "\tcp wa, 0", "\tret",
            "_work:",
            "\tlda xsp, xsp-8\t; frame: 8 bytes",
            "\tld (xsp+0), xwa", "\tld (xsp+4), xhl",
            "\tld xwa, (xsp+0)", "\tadd xwa, (xsp+4)",
            "\tlda xsp, xsp+8", "\tret"
        );
        require(AsmPatterns.colorPrivateFrameSlots(colorInterf).equals(colorInterf),
            "colorPrivateFrameSlots keeps interfering 4B slots distinct");

        // 7b. narrowShrinkWrappedSaves narrows unused upper 16 bits and rebases (xsp+N) above the save.
        var swIn = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_probe:", "\tpushw 01234h", "\tcall _sw", "\tinc 2, xsp", "\tret",
            "_sw:",
            "\tcp wa, 0", "\tjr Z, .Lexit",
            "\tpush xbc2",
            "\tld hl, (xsp+8)", "\tld rbc2, hl", "\tadd wa, rbc2",
            "\tpop xbc2",
            ".Lexit:", "\tret"
        );
        var swOut = AsmPatterns.narrowShrinkWrappedSaves(swIn);
        require(swOut.contains("\tpush rbc2") && swOut.contains("\tpop rbc2") && swOut.contains("\tld hl, (xsp+6)"),
            "narrowShrinkWrappedSaves narrows xbc2 -> rbc2 and rebases arg:\n" + String.join("\n", swOut));
        verifyAssembled(dir, "narrow_sw", swIn, swOut, false);

        // 7c. foldEpilogueTailCalls: 0-arg epilogue tail call + 1-byte forwarding wrapper.
        var tcIn = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_probe:", "\tcall _wrap", "\tret",
            "_wrap:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tpush xbc", "\tlda xsp, xsp-4\t; frame: 4 bytes",
            "\tld bc, wa", "\tld (xsp+0), bc", "\tld wa, (xsp+0)",
            "\tcall _leaf",
            "\tlda xsp, xsp+4", "\tpop xbc", "\tret",
            "_leaf:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tadd wa, 7", "\tret"
        );
        var tcOut = AsmOptimizerControlFlow.foldEpilogueTailCalls(tcIn);
        require(tcOut.contains("\tjp _leaf") && !tcOut.contains("\tcall _leaf"),
            "foldEpilogueTailCalls folds 0-arg epilogue call:\n" + String.join("\n", tcOut));
        verifyAssembled(dir, "epilogue_tc", tcIn, tcOut, false);

        var fwdIn = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_probe:", "\tpushw 5", "\tcall _fwd", "\tinc 2, xsp", "\tld (04000h), a", "\tld xwa, 0", "\tret",
            "_fwd:", AsmPatterns.VOID_SCRATCH_ABI, "; parameter-stack-abi: sizes=1",
            "\tld wa, 0", "\tld a, (xsp+4)", "\tpush wa", "\tcall _tgt", "\tinc 2, xsp", "\tret",
            "_tgt:", AsmPatterns.VOID_SCRATCH_ABI, "; parameter-stack-abi: sizes=1",
            "\tld a, (xsp+4)", "\tadd a, 3", "\tret"
        );
        var fwdOut = AsmOptimizerControlFlow.foldEpilogueTailCalls(fwdIn);
        require(fwdOut.contains("\tjp _tgt") && !fwdOut.contains("\tcall _tgt"),
            "foldEpilogueTailCalls collapses 1-byte forwarding wrapper:\n" + String.join("\n", fwdOut));
        verifyAssembled(dir, "fwd_tc", fwdIn, fwdOut, false);

        // 7d. ISR reti liveness guard: caller-dead save removal MUST NOT drop saves
        //     from an ISR callee for registers the ISR itself does not save/restore.
        var prevExt = AsmPatterns.EXTERNAL_SYMBOLS.get();
        try {
            AsmPatterns.EXTERNAL_SYMBOLS.set(new HashSet<>());
            var isrIn = List.of(
                AsmPatterns.BANK_ZERO_ABI,
                "_isr:",
                "\tpush xwa", "\tpush xbc",
                "\tcall _isr_helper",
                "\tpop xbc", "\tpop xwa", "\treti",
                "_isr_helper:", AsmPatterns.VOID_SCRATCH_ABI,
                "\tpush xbc", "\tpush xiz",
                "\tld xbc, 1", "\tld xiz, 2",
                "\tpop xiz", "\tpop xbc", "\tret"
            );
            var isrOut = AsmPatterns.removeCallerDeadRegisterSaves(isrIn);
            require(!isrOut.contains("\tpush xbc\n\tpush xiz") && isrOut.stream().filter(l -> l.equals("\tpush xbc")).count() == 1,
                "ISR callee drops duplicate xbc save already saved by ISR");
            require(isrOut.contains("\tpush xiz") && isrOut.contains("\tpop xiz"),
                "ISR callee MUST preserve xiz (live-out at reti!):\n" + String.join("\n", isrOut));
        } finally {
            AsmPatterns.EXTERNAL_SYMBOLS.set(prevExt);
        }

        // 7e. hoistLoopTableAddresses MUST NOT hoist into a bank reg clobbered by a callee.
        var hoistIn = List.of(
            AsmPatterns.BANK_ZERO_ABI,
            "_clobber:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tld xhl1, 0", "\tret",
            "_loopfn:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tpush xbc",
            "\tld bc, 20",
            ".Lloop:",
            "\tlda xhl, _tbl",
            "\tld a, (xhl+0)",
            "\tcall _clobber",
            "\tdjnz bc, .Lloop",
            "\tpop xbc", "\tret"
        );
        var hoistOut = AsmOptimizerLoopInvariants.fold(hoistIn);
        require(!hoistOut.contains("\tpush xhl1"),
            "hoistLoopTableAddresses must skip xhl1 clobbered by _clobber:\n" + String.join("\n", hoistOut));
    }
}
