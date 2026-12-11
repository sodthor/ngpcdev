import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerStep2Test {
    public static void main(String[] args) throws Exception {
        boolean assemble = Arrays.asList(args).contains("--assemble");

        // 1. CFG dead private stack-store elimination (including reused compacted slots & ldirw).
        var deadStack = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tpush xbc", "\tadd xsp, -16",
            "\tld (xsp+4), xhl",              // DEAD: overwritten on fallthrough & dead at release on branch
            "\tld a, 1", "\tcp a, 0", "\tjr Z, .Lexit",
            "\tld (xsp+4), a",                // LIVE: read at cpb (xsp+4), 0
            "\tcpb (xsp+4), 0", "\tjr Z, .Lexit",
            "\tld (xsp+8), xwa",              // DEAD: dead at release after ldirw
            "\tld xde, 04000h", "\tld xhl, 04100h", "\tld bc, 1", "\tldirw (xde+), (xhl+)",
            ".Lexit:", "\tadd xsp, 16", "\tpop xbc", "\tret");
        var optStack = AsmPatterns.eliminateDeadPrivateStackStores(deadStack);
        if (optStack.contains("\tld (xsp+4), xhl") || optStack.contains("\tld (xsp+8), xwa"))
            throw new AssertionError("failed to drop dead private stack stores: " + optStack);
        if (!optStack.contains("\tld (xsp+4), a"))
            throw new AssertionError("dropped live private stack store: " + optStack);
        if (!AsmPatterns.eliminateDeadPrivateStackStores(optStack).equals(optStack))
            throw new AssertionError("dead stack store idempotence");

        // Negative controls for dead stack stores: partial byte read, opaque call, escaped frame.
        var partialRead = new ArrayList<>(deadStack);
        partialRead.add(6, "\tld b, (xsp+6)"); // reads byte 6 inside [4..7]
        if (!AsmPatterns.eliminateDeadPrivateStackStores(partialRead).contains("\tld (xsp+4), xhl"))
            throw new AssertionError("dropped store with partial byte read");
        var opaqueCall = new ArrayList<>(deadStack);
        opaqueCall.add(6, "\tcall _unknown");
        if (!AsmPatterns.eliminateDeadPrivateStackStores(opaqueCall).contains("\tld (xsp+4), xhl"))
            throw new AssertionError("dropped store across opaque call");
        var escapedFrame = new ArrayList<>(deadStack);
        escapedFrame.add(5, "\tlda xbc, (xsp+0)");
        if (!AsmPatterns.eliminateDeadPrivateStackStores(escapedFrame).equals(escapedFrame))
            throw new AssertionError("modified escaped frame");

        if (assemble) {
            var optDead = AsmPatterns.eliminateDeadPrivateStackStores(deadStack);
            var beforeM = new ArrayList<>(deadStack);
            var afterM = new ArrayList<>(optDead);
            for (var prog : List.of(beforeM, afterM)) {
                prog.add(prog.size() - 3, "\tld xhl, 0");
                prog.add(prog.size() - 3, "\tld (xsp+4), xhl");
                prog.add(prog.size() - 3, "\tld (xsp+8), xhl");
            }
            verifyEquivalent("dead-stack", beforeM, afterM, true);
        }

        // 2. Diamond-branch common address hoisting.
        var diamond = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld xwa, 0", "\tld a, c", "\tand a, 3",
            "\tld xwa1, xwa", "\tcp xwa, xhl1", "\tjr UGE, .Ljoin",
            "\tld xwa, xwa1", "\tsla 4, xwa", "\tlda xhl, _table", "\tadd xhl, xwa",
            "\tld xwa, xhl", "\tld xhl, xde", "\tpush xde", "\tpush bc",
            "\tld xde, xwa", "\tld bc, 2", "\tldirw (xde+), (xhl+)", "\tpop bc", "\tpop xde",
            ".Ljoin:",
            "\tld xwa, xwa1", "\tsla 4, xwa", "\tlda xhl, _table", "\tadd xhl, xwa",
            "\tld xbc, xhl", "\tld xwa, 0", "\tld xhl, 0", "\txor a, a", "\tret",
            "_table equ 04000h");
        var optDiamond = AsmOptimizerAddressReuse.hoistCommonBranchAddress(diamond);
        if (!optDiamond.contains("\tlda xbc, _table") || !optDiamond.contains("\tadd xbc, xhl")
                || !optDiamond.contains("\tld xhl, xbc"))
            throw new AssertionError("diamond hoist failed: " + optDiamond);
        if (!AsmOptimizerAddressReuse.hoistCommonBranchAddress(optDiamond).equals(optDiamond))
            throw new AssertionError("diamond idempotence");

        // Negative controls: extra branch to .Ljoin, fallthrough clobbers upper xbc, live flags.
        var extraJoin = new ArrayList<>(diamond);
        extraJoin.add(3, "\tjr Z, .Ljoin");
        if (AsmOptimizerAddressReuse.hoistCommonBranchAddress(extraJoin).contains("\tlda xbc, _table"))
            throw new AssertionError("hoisted with multiple join predecessors");
        var clobberUpper = new ArrayList<>(diamond);
        clobberUpper.add(16, "\tld xbc, 0");
        if (AsmOptimizerAddressReuse.hoistCommonBranchAddress(clobberUpper).contains("\tlda xbc, _table"))
            throw new AssertionError("hoisted when fallthrough clobbers upper xbc");

        if (assemble) {
            var machineDiamond = new ArrayList<>(diamond);
            machineDiamond.add(2, "\tld xde, 04200h");
            machineDiamond.add(3, "\tld xhl1, 2");
            // Normalize stack scratch under xsp after push/pop xde/bc.
            machineDiamond.add(machineDiamond.size() - 2, "\tld xwa, 0");
            machineDiamond.add(machineDiamond.size() - 2, "\tld (xsp-4), xwa");
            machineDiamond.add(machineDiamond.size() - 2, "\tld (xsp-8), xwa");
            var optMachineDiamond = AsmPatterns.eliminateDeadRegisterCopies(
                AsmOptimizerAddressReuse.hoistCommonBranchAddress(machineDiamond));
            verifyEquivalent("diamond-hoist", machineDiamond, optMachineDiamond, true);
        }

        // 3. Early-exit prologue shrink-wrapping (Shape B & Shape A).
        var shapeB = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tpush bc", "\tpush xde", "\tpush rwa1", "\tadd xsp, -12",
            "\tld a, (_flag)", "\tld ra1, a", "\tor a, a", "\tjr NZ, .Lmain",
            "\tldb (xsp+4), 0", "\tjrl .Lexit",
            ".Lmain:", "\tld a, ra1", "\tinc 1, a", "\tld (xsp+4), a", "\txor a, a",
            ".Lexit:", "\tld a, (xsp+4)", "\tld (_out), a",
            "\tadd xsp, 12", "\tpop rwa1", "\tpop xde", "\tpop bc", "\tret",
            "_flag equ 04000h", "_out equ 04002h");
        var optB = AsmOptimizer.shrinkWrapEarlyExits(shapeB);
        if (!optB.contains("\tldb (_out), 0") || optB.indexOf("\tld a, (_flag)") > optB.indexOf("\tpush bc"))
            throw new AssertionError("shrink-wrap shapeB failed: " + optB);
        if (!AsmOptimizer.shrinkWrapEarlyExits(optB).equals(optB))
            throw new AssertionError("shapeB idempotence");

        var shapeA = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tpush bc", "\tpush xde", "\tadd xsp, -8",
            "\tcpb (_flag), 0", "\tjr Z, .Lexit",
            "\tldb (_out), 5", "\txor a, a",
            ".Lexit:", "\tadd xsp, 8", "\tpop xde", "\tpop bc", "\tret",
            "_flag equ 04000h", "_out equ 04002h");
        var optA = AsmOptimizer.shrinkWrapEarlyExits(shapeA);
        if (optA.indexOf("\tcpb (_flag), 0") > optA.indexOf("\tpush bc"))
            throw new AssertionError("shrink-wrap shapeA failed: " + optA);
        if (!AsmOptimizer.shrinkWrapEarlyExits(optA).equals(optA))
            throw new AssertionError("shapeA idempotence");

        // Negative controls: no VOID_SCRATCH_ABI, unsaved R_copy, live flags in .Lmain.
        var noAbi = new ArrayList<>(shapeB); noAbi.remove(2);
        if (!AsmOptimizer.shrinkWrapEarlyExits(noAbi).equals(noAbi))
            throw new AssertionError("shrink-wrapped without VOID_SCRATCH_ABI");
        var unsavedCopy = new ArrayList<>(shapeB);
        unsavedCopy.remove("\tpush rwa1"); unsavedCopy.remove("\tpop rwa1");
        if (!AsmOptimizer.shrinkWrapEarlyExits(unsavedCopy).equals(unsavedCopy))
            throw new AssertionError("shrink-wrapped with unsaved R_copy");
        var liveMainFlags = new ArrayList<>(shapeB);
        liveMainFlags.add(14, "\tadc a, 0");
        if (!AsmOptimizer.shrinkWrapEarlyExits(liveMainFlags).equals(liveMainFlags))
            throw new AssertionError("shrink-wrapped with live flags in main");

        var shapeBStack = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:", AsmPatterns.VOID_SCRATCH_ABI,
            "\tpush bc", "\tpush iy", "\tpush rwa1", "\tadd xsp, -16",
            "\tld a, (_flag)", "\tld (xsp+10), a", "\tor a, a", "\tjr NZ, .Lmain",
            "\tld iy, 0", "\tjrl .Lexit",
            ".Lmain:", "\tld a, (xsp+10)", "\tinc 1, a", "\textz wa", "\tld iy, wa", "\txor a, a",
            ".Lexit:", "\tld wa, iy", "\tld (_out), a",
            "\tadd xsp, 16", "\tpop rwa1", "\tpop iy", "\tpop bc", "\tret",
            "_flag equ 04000h", "_out equ 04002h");
        var optBStack = AsmOptimizer.shrinkWrapEarlyExits(shapeBStack);
        if (!optBStack.contains("\tldb (_out), 0")
                || optBStack.indexOf("\tld a, (_flag)") < 0
                || optBStack.indexOf("\tld a, (_flag)") > optBStack.indexOf("\tpush bc"))
            throw new AssertionError("shrink-wrap shapeBStack failed: " + optBStack);
        if (!AsmOptimizer.shrinkWrapEarlyExits(optBStack).equals(optBStack))
            throw new AssertionError("shapeBStack idempotence");
        var outOfFrameCopy = new ArrayList<>(shapeBStack);
        outOfFrameCopy.set(outOfFrameCopy.indexOf("\tld (xsp+10), a"), "\tld (xsp+16), a");
        if (!AsmOptimizer.shrinkWrapEarlyExits(outOfFrameCopy).equals(outOfFrameCopy))
            throw new AssertionError("shrink-wrapped out-of-frame stack copy");
        var unsavedRegInit = new ArrayList<>(shapeBStack);
        unsavedRegInit.remove("\tpush iy"); unsavedRegInit.remove("\tpop iy");
        if (!AsmOptimizer.shrinkWrapEarlyExits(unsavedRegInit).equals(unsavedRegInit))
            throw new AssertionError("shrink-wrapped unsaved reg init");
        var wideRegInit = new ArrayList<>(shapeBStack);
        wideRegInit.set(wideRegInit.indexOf("\tld iy, 0"), "\tld iy, 256");
        if (!AsmOptimizer.shrinkWrapEarlyExits(wideRegInit).equals(wideRegInit))
            throw new AssertionError("shrink-wrapped non-byte reg init");
        var symInc = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tlda xhl, _player", "\tinc 2, xhl", "\tld a, (xhl+0)", "\tlda xhl, _other", "\tret");
        var optSymInc = AsmPatterns.foldSingleUseSymbolOffsets(symInc);
        if (!optSymInc.contains("\tld a, (_player+2)"))
            throw new AssertionError("foldSingleUseSymbolOffsets inc failed: " + optSymInc);
        var symIncLive = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tlda xhl, _player", "\tinc 2, xhl", "\tld a, (xhl+0)", "\tld (04000h), xhl", "\tret");
        var optSymIncLive = AsmPatterns.foldSingleUseSymbolOffsets(symIncLive);
        if (!optSymIncLive.contains("\tlda xhl, _player+2") || !optSymIncLive.contains("\tld a, (xhl+0)"))
            throw new AssertionError("foldSingleUseSymbolOffsets live ptr failed: " + optSymIncLive);
        var bitChain = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld a, re2", "\tand a, 4", "\tjr Z, .L1", "\tld a, 1", "\txor a, a", "\tret",
            ".L1:", "\tld a, re2", "\tand a, 8", "\tjr Z, .L2", "\tld a, 2", "\txor a, a", "\tret",
            ".L2:", "\tld a, 0", "\txor a, a", "\tret");
        var optBitChain = AsmPatterns.selectTier2Instructions(bitChain);
        if (!optBitChain.contains("\tbit 2, re2") || !optBitChain.contains("\tbit 3, re2"))
            throw new AssertionError("selectTier2Instructions bit chain failed: " + optBitChain);
        var bitLiveA = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld a, re2", "\tand a, 4", "\tjr Z, .L1", "\tld (_out), a", "\txor a, a", "\tret",
            ".L1:", "\txor a, a", "\tret");
        if (!AsmPatterns.selectTier2Instructions(bitLiveA).equals(bitLiveA))
            throw new AssertionError("selectTier2Instructions folded with live a");

        if (assemble) {
            verifyShrinkWrap("shapeB", shapeB, optB);
            verifyShrinkWrap("shapeBStack", shapeBStack, optBStack);
            verifyShrinkWrap("shapeA", shapeA, optA);
        }

        System.out.println("AsmOptimizerStep2Test: PASS");
    }

    private static void verifyShrinkWrap(String name, List<String> beforeFn, List<String> afterFn) throws Exception {
        for (int flag : new int[]{0, 1, 7, 255}) {
            var wrapBefore = wrapVoidCall(beforeFn, flag);
            var wrapAfter = wrapVoidCall(afterFn, flag);
            Path dir = Files.createTempDirectory("sw-" + name + "-" + flag + "-");
            byte[] a = AsmOptimizerOldIndexTest.assemble(dir, "before", wrapBefore);
            byte[] b = AsmOptimizerOldIndexTest.assemble(dir, "after", wrapAfter);
            var ra = AsmOptimizerAddressSchedulingTest.execute(a, flag, 0);
            var rb = AsmOptimizerAddressSchedulingTest.execute(b, flag, 0);
            if (!ra.state().equals(rb.state()))
                throw new AssertionError(name + " state mismatch for flag=" + flag);
            if (flag == 0 && rb.cycles() >= ra.cycles())
                throw new AssertionError(name + " early exit not faster: " + ra.cycles() + " -> " + rb.cycles());
        }
    }

    private static List<String> wrapVoidCall(List<String> fn, int flag) {
        var out = new ArrayList<String>();
        out.add(AsmPatterns.BANK_ZERO_ABI);
        out.add("_entry:");
        out.add("\tldb (_flag), " + flag);
        out.add("\tldb (_out), 055h");
        out.add("\tcall _probe");
        out.add("\tld a, (_out)");
        out.add("\tld b, a");
        out.add("\tld xwa, 0");
        out.add("\tld xhl, 0");
        out.add("\txor a, a");
        // Zero dead stack region below xsp used by callee frame/saves.
        for (int off = 4; off <= 28; off += 4) out.add("\tld (xsp-" + off + "), xwa");
        out.add("\tret");
        for (String line : fn) if (!line.equals(AsmPatterns.BANK_ZERO_ABI)) out.add(line);
        return out;
    }

    private static void verifyEquivalent(String name, List<String> beforeLines, List<String> afterLines, boolean faster) throws Exception {
        Path dir = Files.createTempDirectory("step2-" + name + "-");
        byte[] beforeCode = AsmOptimizerOldIndexTest.assemble(dir, "before", beforeLines);
        byte[] afterCode = AsmOptimizerOldIndexTest.assemble(dir, "after", afterLines);
        for (int value : new int[]{0, 1, 2, 3, 7, 127, 255}) {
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
