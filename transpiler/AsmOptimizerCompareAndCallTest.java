import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerCompareAndCallTest {
    public static void main(String[] args) throws Exception {
        boolean assemble = Arrays.asList(args).contains("--assemble");

        // 1. Swapped-operand compares across all condition codes (bank reg + stack mem).
        var swapCases = List.of(
            new String[]{"Z", "Z"}, new String[]{"NZ", "NZ"},
            new String[]{"C", "UGT"}, new String[]{"ULT", "UGT"},
            new String[]{"NC", "ULE"}, new String[]{"UGE", "ULE"},
            new String[]{"ULE", "UGE"}, new String[]{"UGT", "C"},
            new String[]{"LT", "GT"}, new String[]{"GE", "LE"},
            new String[]{"LE", "GE"}, new String[]{"GT", "LT"}
        );
        for (String[] pair : swapCases) {
            var bankSwap = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
                "\tld xhl, xwa", "\tld xwa, xwa2", "\tcp xwa, xhl",
                "\tjr " + pair[0] + ", .Ltaken",
                "\tld xwa, 1", "\tld xhl, 0", "\txor a, a", "\tret",
                ".Ltaken:", "\tld xwa, 2", "\tld xhl, 0", "\txor a, a", "\tret");
            var opt = AsmPatterns.foldDirectAndSwappedCompares(bankSwap);
            if (!opt.contains("\tcp xwa, xwa2") || !opt.contains("\tjr " + pair[1] + ", .Ltaken"))
                throw new AssertionError("swap failed for " + pair[0] + ": " + opt);
            if (!AsmPatterns.foldDirectAndSwappedCompares(opt).equals(opt))
                throw new AssertionError("swap idempotence " + pair[0]);
            if (assemble) verifyEquivalent("swap-bank-" + pair[0], bankSwap, opt, true);

            var memSwap = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
                "\tld hl, wa", "\tld wa, (xsp+4)", "\tcp wa, hl",
                "\tjr " + pair[0] + ", .Ltaken",
                "\tld wa, 1", "\tld hl, 0", "\txor a, a", "\tret",
                ".Ltaken:", "\tld wa, 2", "\tld hl, 0", "\txor a, a", "\tret");
            var optMem = AsmPatterns.foldDirectAndSwappedCompares(memSwap);
            if (!optMem.contains("\tcp wa, (xsp+4)") || !optMem.contains("\tjr " + pair[1] + ", .Ltaken"))
                throw new AssertionError("mem swap failed for " + pair[0] + ": " + optMem);
            if (assemble) verifyEquivalent("swap-mem-" + pair[0], memSwap, optMem, true);
        }

        // Negative controls for swapped compares: live xwa, live xhl, live flags, intervening label.
        var baseSwap = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld xhl, xwa", "\tld xwa, xwa2", "\tcp xwa, xhl", "\tjr NC, .Ltaken",
            "\tld xwa, 1", "\tld xhl, 0", "\txor a, a", "\tret",
            ".Ltaken:", "\tld xwa, 2", "\tld xhl, 0", "\txor a, a", "\tret");
        var liveLeft = new ArrayList<>(baseSwap); liveLeft.set(6, "\tld xbc, xwa");
        if (AsmPatterns.foldDirectAndSwappedCompares(liveLeft).contains("\tcp xwa, xwa2"))
            throw new AssertionError("folded with live left");
        var liveTemp = new ArrayList<>(baseSwap); liveTemp.set(7, "\tld xbc, xhl");
        if (AsmPatterns.foldDirectAndSwappedCompares(liveTemp).contains("\tcp xwa, xwa2"))
            throw new AssertionError("folded with live temp");
        var liveFlags = new ArrayList<>(baseSwap); liveFlags.set(8, "\tadc a, 0");
        if (AsmPatterns.foldDirectAndSwappedCompares(liveFlags).contains("\tcp xwa, xwa2"))
            throw new AssertionError("folded with live flags");
        // Shift by constant 1..16 overwrites all flags without reading them.
        var shiftKill = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld xhl, xwa", "\tld xwa, xwa2", "\tcp xwa, xhl", "\tjr NC, .Ltaken",
            "\tld xwa, 1", "\tld xhl, 0", "\tsla 4, xwa", "\tret",
            ".Ltaken:", "\tld xwa, 2", "\tld xhl, 0", "\tsla 4, xwa", "\tret");
        var optShift = AsmPatterns.foldDirectAndSwappedCompares(shiftKill);
        if (!optShift.contains("\tcp xwa, xwa2") || !optShift.contains("\tjr ULE, .Ltaken"))
            throw new AssertionError("shift flag kill failed: " + optShift);
        if (assemble) verifyEquivalent("swap-shift-kill", shiftKill, optShift, true);
        var withLabel = new ArrayList<>(baseSwap); withLabel.add(3, ".Lmid:");
        if (AsmPatterns.foldDirectAndSwappedCompares(withLabel).contains("\tcp xwa, xwa2"))
            throw new AssertionError("folded across label");

        // 2. Direct right-operand bank copy into CP (exact flags).
        var rightBank = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld hl, rde1", "\tcp wa, hl", "\tjr NZ, .Ltaken",
            "\tld hl, 1", "\tret", ".Ltaken:", "\tld hl, 2", "\tret");
        var optRight = AsmPatterns.foldDirectAndSwappedCompares(rightBank);
        if (!optRight.contains("\tcp wa, rde1")) throw new AssertionError("right bank cp: " + optRight);
        if (assemble) verifyEquivalent("right-bank-cp", rightBank, optRight, true);
        var liveRightTemp = new ArrayList<>(rightBank); liveRightTemp.set(5, "\tld bc, hl");
        if (AsmPatterns.foldDirectAndSwappedCompares(liveRightTemp).contains("\tcp wa, rde1"))
            throw new AssertionError("folded live right temp");

        // 3. Direct immediate compare: memory (byte/word) + bank register + OR zero test.
        var memByteCp = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld a, (xsp+4)", "\tcp a, 1", "\tscc Z, a", "\tret");
        var optMemByte = AsmPatterns.foldLoadIntoImmediateCompare(memByteCp);
        if (!optMemByte.contains("\tcpb (xsp+4), 1")) throw new AssertionError("cpb: " + optMemByte);
        if (assemble) verifyEquivalent("cpb-mem", memByteCp, optMemByte, true);

        var memWordCp = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld wa, (xsp+4)", "\tcp wa, 014h", "\tjr C, .Ltaken",
            "\tld wa, 1", "\tret", ".Ltaken:", "\tld wa, 2", "\tret");
        var optMemWord = AsmPatterns.foldLoadIntoImmediateCompare(memWordCp);
        if (!optMemWord.contains("\tcpw (xsp+4), 014h")) throw new AssertionError("cpw: " + optMemWord);
        if (assemble) verifyEquivalent("cpw-mem", memWordCp, optMemWord, true);

        var bankOrZero = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld a, rc1", "\tor a, a", "\tjr Z, .Ltaken",
            "\tld a, 1", "\txor a, a", "\tret",
            ".Ltaken:", "\tld a, 2", "\txor a, a", "\tret");
        var optBankOr = AsmPatterns.foldLoadIntoImmediateCompare(bankOrZero);
        if (!optBankOr.contains("\tcp rc1, 0")) throw new AssertionError("bank cp 0: " + optBankOr);
        if (assemble) verifyEquivalent("bank-cp-0", bankOrZero, optBankOr, true);

        var memOrZero = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld a, (xsp+4)", "\tor a, a", "\tjr NZ, .Ltaken",
            "\tld a, 1", "\txor a, a", "\tret",
            ".Ltaken:", "\tld a, 2", "\txor a, a", "\tret");
        var optMemOr = AsmPatterns.foldLoadIntoImmediateCompare(memOrZero);
        if (!optMemOr.contains("\tcpb (xsp+4), 0")) throw new AssertionError("mem cp 0: " + optMemOr);
        if (assemble) verifyEquivalent("mem-cp-0", memOrZero, optMemOr, true);

        // Negative controls for immediate compare: live reg, live flags on OR->CP.
        var liveRegCp = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld a, (xsp+4)", "\tcp a, 1", "\tld b, a", "\tret");
        if (!AsmPatterns.foldLoadIntoImmediateCompare(liveRegCp).equals(liveRegCp))
            throw new AssertionError("folded live reg into cpb");
        var liveFlagsOr = new ArrayList<>(memOrZero); liveFlagsOr.set(6, "\tadc a, 0");
        if (AsmPatterns.foldLoadIntoImmediateCompare(liveFlagsOr).contains("\tcpb (xsp+4), 0"))
            throw new AssertionError("folded OR->CP with live flags");

        // 4. Local CALL -> CALR shortening + negative controls.
        var localCall = List.of("_probe:", "\tcall _callee", "\tret", "_callee:", "\tld a, 7", "\tret");
        var shortCall = AsmOptimizer.shortenLocalCalls(localCall);
        if (!shortCall.contains("\tcalr _callee")) throw new AssertionError("calr: " + shortCall);
        if (!AsmOptimizer.shortenLocalCalls(shortCall).equals(shortCall)) throw new AssertionError("calr idempotence");
        var extCall = List.of("_probe:", "\tcall _external", "\tret");
        if (!AsmOptimizer.shortenLocalCalls(extCall).equals(extCall)) throw new AssertionError("external calr");
        var includeBetween = List.of("_probe:", "\tcall _callee", "\tret", "\tinclude \"other.inc\"", "_callee:", "\tret");
        if (!AsmOptimizer.shortenLocalCalls(includeBetween).equals(includeBetween)) throw new AssertionError("include barrier");
        if (assemble) {
            var machineCall = List.of("_probe:", "\tcall _callee", "\tld xhl, 0", "\tld (xsp-4), xhl", "\tret",
                "_callee:", "\tld a, 7", "\tret");
            verifyEquivalent("calr", machineCall, AsmOptimizer.shortenLocalCalls(machineCall), true);
        }

        System.out.println("AsmOptimizerCompareAndCallTest: PASS");
    }

    private static void verifyEquivalent(String name, List<String> beforeLines, List<String> afterLines, boolean faster) throws Exception {
        Path dir = Files.createTempDirectory("cmp-call-" + name + "-");
        byte[] beforeCode = AsmOptimizerOldIndexTest.assemble(dir, "before", beforeLines);
        byte[] afterCode = AsmOptimizerOldIndexTest.assemble(dir, "after", afterLines);
        int[] values = {0, 1, 2, 7, 20, 127, 128, 255, 0x7fff, 0x8000, 0xffff, -1};
        for (int value : values) {
            for (int flags : new int[]{0, 1, 4, 8, 16, 31}) {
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
