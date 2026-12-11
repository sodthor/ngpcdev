import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerStep3Test {
    public static void main(String[] args) throws Exception {
        boolean assemble = Arrays.asList(args).contains("--assemble");

        // 1. Direct in-place bank increment + immediate compare (Shape 1).
        var directInc = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld xwa, xbc1", "\tinc 1, xwa", "\tld xbc1, xwa", "\tcp xwa, 040h",
            "\tjr Z, .Lexit", "\tld xwa, 1", "\tret",
            ".Lexit:", "\tld xwa, 2", "\tret");
        var optDirect = AsmPatterns.foldInPlaceCounterIncrements(directInc);
        if (!optDirect.contains("\tinc 1, xbc1") || !optDirect.contains("\tcp xbc1, 040h"))
            throw new AssertionError("direct inc failed: " + optDirect);
        if (!AsmPatterns.foldInPlaceCounterIncrements(optDirect).equals(optDirect))
            throw new AssertionError("direct inc idempotence");
        if (assemble) verifyEquivalent("direct-inc", directInc, optDirect, true);

        // Negative control: xwa live after cp.
        var liveXwa = new ArrayList<>(directInc); liveXwa.set(6, "\tld xde, xwa");
        if (AsmPatterns.foldInPlaceCounterIncrements(liveXwa).contains("\tinc 1, xbc1"))
            throw new AssertionError("folded with live xwa");

        // 2. Post-compare backedge (Shape 2) + Strided zero-store strength reduction.
        var stridedLoop = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tpush xhl1", "\tpush xbc1", "\tadd xsp, -4",
            "\tand a, 3", "\tsla 1, wa", "\textz wa", "\textz xwa", "\tld xhl1, xwa",
            ".Lloop:",
            "\tld xwa, xhl1", "\tsla 1, xwa", "\tld xhl, 04000h", "\tadd xhl, xwa", "\tldw (xhl+0), 0",
            "\tld xwa, xhl1", "\tinc 2, xwa", "\tld xbc1, xwa",
            "\tcp xhl1, 08h", "\tjr NC, .Lexit",
            "\tld xwa, xbc1", "\tld xhl1, xwa", "\tjr .Lloop",
            ".Lexit:", "\tld xwa, 0", "\tld xhl, 0", "\tadd xsp, 4", "\tpop xbc1", "\tpop xhl1", "\tret");
        var afterInc = AsmPatterns.foldInPlaceCounterIncrements(stridedLoop);
        if (!afterInc.contains("\tinc 2, xhl1") || afterInc.contains("\tld xbc1, xwa"))
            throw new AssertionError("shape2 backedge failed: " + afterInc);
        var afterStrength = AsmPatterns.strengthReduceStridedZeroLoops(afterInc);
        if (!afterStrength.contains("\tcp xhl, 04010h") || !afterStrength.contains("\tinc 4, xhl")
                || !afterStrength.contains("\tld (xhl+0), wa"))
            throw new AssertionError("strength reduction failed: " + afterStrength);
        if (!AsmPatterns.strengthReduceStridedZeroLoops(afterStrength).equals(afterStrength))
            throw new AssertionError("strength reduction idempotence");

        // Negative controls: extra branch to .Lloop, live xhl1 at exit, live flags at exit.
        var extraEntry = new ArrayList<>(afterInc); extraEntry.add(5, "\tjr Z, .Lloop");
        if (AsmPatterns.strengthReduceStridedZeroLoops(extraEntry).contains("\tinc 4, xhl"))
            throw new AssertionError("strength-reduced multi-entry loop");
        var liveIdx = new ArrayList<>(afterInc); liveIdx.add(liveIdx.size() - 5, "\tld xde, xhl1");
        if (AsmPatterns.strengthReduceStridedZeroLoops(liveIdx).contains("\tinc 4, xhl"))
            throw new AssertionError("strength-reduced with live index at exit");

        if (assemble) {
            verifyEquivalent("shape2-backedge", stridedLoop, afterInc, true);
            verifyEquivalent("strength-reduce", stridedLoop, afterStrength, true);
        }

        // 3. In-place loop counter update eliminating temporary T (Shape 3).
        var loopCounter = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tpush xhl1", "\tpush xwa2",
            "\tld xhl1, 0",
            ".Lloop:",
            "\tld xwa, xhl1", "\tinc 1, xwa", "\tld xwa2, xwa",
            "\tld a, 3", "\textz wa", "\textz xwa", "\tcp xwa, xwa2",
            "\tjr ULE, .Lexit",
            "\tld xwa, xwa2", "\tld xhl1, xwa", "\tjr .Lloop",
            ".Lexit:", "\tld xwa, 0", "\tpop xwa2", "\tpop xhl1", "\tret");
        var optCounter = AsmPatterns.foldInPlaceCounterIncrements(loopCounter);
        if (!optCounter.contains("\tinc 1, xhl1") || !optCounter.contains("\tcp xwa, xhl1")
                || optCounter.contains("\tld xwa2, xwa"))
            throw new AssertionError("shape3 counter failed: " + optCounter);
        if (!AsmPatterns.foldInPlaceCounterIncrements(optCounter).equals(optCounter))
            throw new AssertionError("shape3 idempotence");

        // Negative control: xwa2 live at .Lexit.
        var liveTempExit = new ArrayList<>(loopCounter);
        liveTempExit.add(liveTempExit.size() - 3, "\tld xde, xwa2");
        if (AsmPatterns.foldInPlaceCounterIncrements(liveTempExit).contains("\tinc 1, xhl1"))
            throw new AssertionError("folded shape3 with live temp at exit");

        if (assemble) verifyEquivalent("shape3-counter", loopCounter, optCounter, true);

        // 4. In-place loop counter with stack-operand bound (cp xwa, (xsp+N) -> cp xix, (xsp+N)).
        var stackBound = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tpush xix", "\tpush xbc1", "\tadd xsp, -8",
            "\tld xwa, 4", "\tld (xsp+4), xwa",
            "\tld xix, 0",
            ".Lloop:",
            "\tld xwa, xix", "\tinc 1, xwa", "\tld xbc1, xwa",
            "\tcp xwa, (xsp+4)", "\tjr NC, .Lexit",
            "\tld xix, xbc1", "\tjr .Lloop",
            ".Lexit:", "\tld xwa, 0", "\tadd xsp, 8", "\tpop xbc1", "\tpop xix", "\tret");
        var optStack = AsmPatterns.foldInPlaceCounterIncrements(stackBound);
        if (!optStack.contains("\tinc 1, xix") || !optStack.contains("\tcp xix, (xsp+4)")
                || optStack.contains("\tld xbc1, xwa"))
            throw new AssertionError("stack-bound counter failed: " + optStack);
        if (!AsmPatterns.foldInPlaceCounterIncrements(optStack).equals(optStack))
            throw new AssertionError("stack-bound idempotence");
        if (assemble) verifyEquivalent("stack-bound-counter", stackBound, optStack, true);

        System.out.println("AsmOptimizerStep3Test: PASS");
    }

    private static void verifyEquivalent(String name, List<String> beforeLines, List<String> afterLines, boolean faster) throws Exception {
        Path dir = Files.createTempDirectory("step3-" + name + "-");
        byte[] beforeCode = AsmOptimizerOldIndexTest.assemble(dir, "before", beforeLines);
        byte[] afterCode = AsmOptimizerOldIndexTest.assemble(dir, "after", afterLines);
        for (int value : new int[]{0, 1, 2, 7, 8, 9, 63, 64, 127, 255}) {
            for (int flags : new int[]{0, 1, 16, 31}) {
                var a = AsmOptimizerAddressSchedulingTest.execute(beforeCode, value, flags);
                var b = AsmOptimizerAddressSchedulingTest.execute(afterCode, value, flags);
                if (!a.state().equals(b.state()))
                    throw new AssertionError(name + " state mismatch for val=" + value + " flags=" + flags);
                if (faster && b.cycles() >= a.cycles())
                    throw new AssertionError(name + " not faster: before=" + a.cycles() + " after=" + b.cycles());
            }
        }
    }
}
