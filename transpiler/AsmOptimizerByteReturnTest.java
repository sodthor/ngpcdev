import java.nio.file.*;
import java.util.*;

public final class AsmOptimizerByteReturnTest {
    private static int checks;
    private static void require(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }

    private static void frameSlotPromotionAndMaskChecks() {
        // A 4-byte frame that is only one plain register slot becomes push/pop of a free register.
        var frame = List.of(AsmPatterns.BANK_ZERO_ABI, "_slot:", "\tdec 4, xsp", "\tld xwa, (_seed)",
            "\tld (xsp+0), xwa", "\tld xwa, 100", "\tpush xwa", "\tld xwa, (xsp+4)", "\tld (_out), xwa",
            "\tinc 4, xsp", "\tinc 4, xsp", "\tret");
        var promoted = AsmPatterns.promoteFrameSlotsToSavedRegisters(frame);
        require(promoted.contains("\tpush xde") && promoted.contains("\tpop xde")
            && promoted.contains("\tld xde, xwa") && promoted.contains("\tld xwa, xde")
            && promoted.stream().noneMatch(s -> s.contains("(xsp+")), "frame slot promoted: " + promoted);
        // A byte read inside the slot keeps it in memory.
        var partial = new java.util.ArrayList<>(frame); partial.add(8, "\tld b, (xsp+5)");
        require(AsmPatterns.promoteFrameSlotsToSavedRegisters(partial).equals(partial), "partial slot access kept");
        // A register the body uses cannot host the slot.
        var busy = new java.util.ArrayList<>(frame);
        for (String reg : List.of("xde", "xbc", "xiy", "xix")) busy.add(3, "\tld " + reg + ", 0");
        require(AsmPatterns.promoteFrameSlotsToSavedRegisters(busy).equals(busy), "no free register");

        // Interrupt handler (reti) after a fenced function: the slot read by an ALU op moves into a
        // saved register; a no-return call (self loop after it) does not block the promotion.
        var isr = List.of(AsmPatterns.BANK_ZERO_ABI, AsmOptimizer.PROTECTED_END + " prev", "", "_isr:",
            "\tpush xwa", "\tpush xhl", "\tdec 4, xsp", "\tld a, (06f85h)", "\tor a, a", "\tjr Z, .Lok",
            "\tcalr _halt", ".Lspin:", "\tjr .Lspin", ".Lok:", "\tld wa, (_teta)", "\tld (xsp+0), wa",
            "\tld wa, (_x)", "\tadd wa, (xsp+0)", "\tld (_out), wa", "\tadd xsp, 4", "\tpop xhl", "\tpop xwa", "\treti",
            "_halt:", "\tld xix, (_vec)", "\tcall xix", "\tret");
        var isrOut = AsmPatterns.compactPrivateLeafFrames(AsmPatterns.promoteFrameSlotsToSavedRegisters(isr));
        require(isrOut.contains("\tld hl, wa") && isrOut.contains("\tadd wa, hl")
            && isrOut.stream().noneMatch(s -> s.contains("xsp")), "interrupt frame slot promoted: " + isrOut);

        // Dead store before a call whose callee has an `unreachable` trap (jp 0ffffh), an index-register
        // ldir and a frame release merged with its own call-argument cleanup.
        var callee = new java.util.ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\tpush xbc", "\tdec 4, xsp",
            "\tld (xsp+0), a", "\tpushw 1", "\tcalr _cal", "\tinc 2, xsp", "\tinc 4, xsp", "\tpop xbc", "\tret",
            "_cal:", "\tpush xix", "\tpush xiy", "\tadd xsp, -4\t; frame: 4 bytes, escaped: 4", "\tcpb (xsp+16), 0",
            "\tjr NZ, .Lgo", "\tjp 0ffffh", ".Lgo:", "\tlda xiy, xsp+0", "\tld xix, _buf", "\tld bc, 4",
            "\tldir (xix+), (xiy+)", "\tpushw 0", "\tcalr _leaf2", "\tadd xsp, 6", "\tpop xiy", "\tpop xix", "\tret",
            "_leaf2:", "\tret"));
        require(!AsmPatterns.eliminateDeadPrivateStackStores(callee).contains("\tld (xsp+0), a"), "dead store before proven call");
        callee.set(15, "\tcpb (xsp+20), 0");
        require(AsmPatterns.eliminateDeadPrivateStackStores(callee).contains("\tld (xsp+0), a"), "callee reading caller frame keeps store");

        var mask = List.of(AsmPatterns.BANK_ZERO_ABI, "_mask:", "\tand bc, 0fffh", "\tld (_out), bc", "\tcp a, 1", "\tret");
        require(AsmPatterns.selectFlagDeadMasks(mask).contains("\tand b, 0fh"), "high-byte mask narrowed");

        // Operate on the home register instead of copy / op / copy back.
        var home = List.of(AsmPatterns.BANK_ZERO_ABI, "_home:", "\tld wa, bc", "\tand w, 0fh", "\tld bc, wa",
            "\tld xwa, 0", "\tld (_out), bc", "\tret");
        var inPlace = AsmPatterns.foldRegisterHomeArithmetic(home);
        require(inPlace.contains("\tand b, 0fh") && inPlace.size() == home.size() - 2, "in-place op: " + inPlace);
        var live = new java.util.ArrayList<>(home); live.set(5, "\tld (_t), wa");
        require(AsmPatterns.foldRegisterHomeArithmetic(live).equals(live), "copy still read");

        // ld + add -> lda only when the 24-bit sum is provably an address.
        var gep = List.of(AsmPatterns.BANK_ZERO_ABI, "_gep:", "\tld xhl, xbc", "\tadd xhl, 38 " + AsmPatterns.POINTER_SUM_MARKER,
            "\tpush xhl", "\tcp a, 1", "\tret");
        require(AsmPatterns.foldRegisterHomeArithmetic(gep).stream().anyMatch(s -> s.startsWith("\tlda xhl, (xbc+38)")), "gep lda");
        var plain = new java.util.ArrayList<>(gep); plain.set(3, "\tadd xhl, 38");
        require(AsmPatterns.foldRegisterHomeArithmetic(plain).equals(plain), "integer sum stays add");
        var based = new java.util.ArrayList<>(plain); based.set(4, "\tld a, (xhl+2)"); based.add(5, "\tld xhl, 0");
        require(AsmPatterns.foldRegisterHomeArithmetic(based).contains("\tlda xhl, (xbc+38)"), "address-only use lda");
        var flags = new java.util.ArrayList<>(gep); flags.set(5, "\tjr C, _gep");
        require(AsmPatterns.foldRegisterHomeArithmetic(flags).equals(flags), "carry read keeps add");
    }
    private static List<String> fixture(String source, String temp, String dest, String zero) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\tcall _leaf",
            "\tld (04000h), " + dest, "\tld " + temp + ", 0", "\tld " + zero + ", 0", "\tcp " + dest + ", 0", "\tret",
            "_leaf:", "\tpush xix", "\txor " + zero + ", " + zero,
            "\tld " + temp + ", " + source, "\tld " + dest + ", " + temp, "\tpop xix", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        frameSlotPromotionAndMaskChecks();
        for (String[] roles : List.of(new String[]{"b", "a", "l", "w"}, new String[]{"c", "e", "h", "d"},
                new String[]{"d", "l", "a", "h"})) {
            var input = fixture(roles[0], roles[1], roles[2], roles[3]); var output = AsmPatterns.foldByteReturnCopies(input);
            require(output.contains("\tld " + roles[2] + ", " + roles[0]), "direct byte copy");
            require(output.size() == input.size() - 2, "copy and zero removed");
            require(AsmPatterns.foldByteReturnCopies(output).equals(output), "idempotence");
            for (String hazard : List.of("\tld (04004h), " + roles[1], "\tadc wa, 0", "\tpush sr", "\tcall _opaque")) {
                var blocked = new ArrayList<>(input); blocked.add(3, hazard);
                var changed = AsmPatterns.foldByteReturnCopies(blocked);
                if (hazard.contains(roles[1]) && hazard.startsWith("\tld")) require(changed.contains("\tld " + roles[1] + ", " + roles[0]), "live intermediate");
                else require(changed.contains("\txor " + roles[3] + ", " + roles[3]), "live/opaque flags");
            }
            var liveZero = new ArrayList<>(input); liveZero.add(3, "\tld (04004h), " + roles[3]);
            require(AsmPatterns.foldByteReturnCopies(liveZero).contains("\txor " + roles[3] + ", " + roles[3]), "live zero lane");
            var escape = new ArrayList<>(input); escape.add("\tdd _leaf");
            require(AsmPatterns.foldByteReturnCopies(escape).equals(escape), "address taken");
            var entry = new ArrayList<>(input); entry.add(12, ".Lentry:");
            require(!AsmPatterns.foldByteReturnCopies(entry).contains("\tld " + roles[2] + ", " + roles[0]), "alternate entry between copies");
        }
        var noCaller = new ArrayList<>(fixture("b", "a", "l", "w").subList(8, 15)); noCaller.add(0, AsmPatterns.BANK_ZERO_ABI);
        require(AsmPatterns.foldByteReturnCopies(noCaller).equals(noCaller), "no caller ABI guessed");
        shiftAndStackChecks(Arrays.asList(args).contains("--assemble"));
        copyThroughTemporaryChecks();
        reachingLoadCoalescingChecks();
        singleLoadLeafInliningChecks();
        zeroTestFoldChecks();
        lateCleanupChecks();
        if (Arrays.asList(args).contains("--assemble")) {
            assembled();
            assembledCopyThroughTemporary();
        }
        System.out.println("AsmOptimizerByteReturnTest: PASS (" + checks + " checks)");
    }
    private static void reachingLoadCoalescingChecks() {
        List<String> base = List.of(AsmPatterns.BANK_ZERO_ABI, "_f:", AsmPatterns.BYTE_RETURN_ABI, "\tpush de",
            "\tcp a, 3", "\tjr C, .Lz", "\tld e, (04000h)", "\tjr .Lj", ".Lz:", "\tld e, 0", ".Lj:",
            "\tld l, e", "\tpop de", "\tret");
        var out = AsmPatterns.coalesceCopiesWithReachingLoads(base);
        require(out.contains("\tld l, (04000h)") && out.contains("\tld l, 0") && !out.contains("\tld l, e"),
            "reaching loads write the copy destination");
        require(AsmPatterns.coalesceCopiesWithReachingLoads(out).equals(out), "coalescing fixed point");
        var saves = AsmPatterns.removeUnusedRegisterSaves(out);
        require(!saves.contains("\tpush de") && !saves.contains("\tpop de"), "freed save removed");
        for (int[] at : new int[][]{{7, 0}, {12, 1}}) {
            var blocked = new ArrayList<>(base);
            blocked.add(at[0], at[1] == 0 ? "\tld (04004h), l" : "\tld (04004h), e");
            require(AsmPatterns.coalesceCopiesWithReachingLoads(blocked).equals(blocked),
                at[1] == 0 ? "destination read before copy" : "source live after copy");
        }
        var conditional = new ArrayList<>(base); conditional.set(7, "\tjr nz, .Lj");
        require(AsmPatterns.coalesceCopiesWithReachingLoads(conditional).equals(conditional), "branching definition path");
        var undefined = new ArrayList<>(base); undefined.set(5, "\tjr C, .Lj");
        require(AsmPatterns.coalesceCopiesWithReachingLoads(undefined).equals(undefined), "path without definition");
        var escaped = new ArrayList<>(base); escaped.add("\tdd .Lj");
        require(AsmPatterns.coalesceCopiesWithReachingLoads(escaped).equals(escaped), "label referenced outside jumps");
        var self = new ArrayList<>(base); self.set(6, "\tld e, l");
        out = AsmPatterns.coalesceCopiesWithReachingLoads(self);
        require(!out.contains("\tld l, l") && !out.contains("\tld e, l") && out.contains("\tld l, 0"), "self copy deleted");
        List<String> early = List.of(AsmPatterns.BANK_ZERO_ABI, "_g:", "\tcp a, 3", "\tjr C, .Le", "\tld l, 1", "\tret",
            ".Le:", "\tpush bc", "\tld c, 2", "\tld l, c", "\tpop bc", "\tret");
        require(AsmPatterns.calleePreservesBytes(early, "_g", AsmPatterns.registerBytes("ix"), new HashSet<>()),
            "early-return leaf preserves untouched lanes");
        require(!AsmPatterns.calleePreservesBytes(early, "_g", AsmPatterns.registerBytes("c"), new HashSet<>()),
            "early-return leaf push/pop counts as a touch");
        var conditionalRet = new ArrayList<>(early); conditionalRet.set(5, "\tret nz");
        require(!AsmPatterns.calleePreservesBytes(conditionalRet, "_g", AsmPatterns.registerBytes("ix"), new HashSet<>()),
            "conditional return not summarized");
    }
    private static void lateCleanupChecks() {
        // Redundant zero test across a join: b unchanged, flags untouched by loads/stores.
        List<String> fps = List.of(AsmPatterns.BANK_ZERO_ABI, "_f:", "\tld a, b", "\tor a, a", "\tjr Z, .L1",
            "\tld wa, 2", "\tjr .L2", ".L1:", "\tld wa, 3", ".L2:", "\tld (_x), a", "\tld a, b", "\tor a, a",
            "\tjr Z, .L3", "\tld wa, 4", ".L3:", "\tld wa, 5", "\tcp l, 0", "\tret");
        var out = AsmPatterns.eliminateRedundantZeroTests(fps);
        require(out.stream().filter(l -> l.equals("\tor a, a")).count() == 1 && out.stream().filter(l -> l.equals("\tld a, b")).count() == 1,
            "second test and its copy removed");
        var changed = new ArrayList<>(fps); changed.set(10, "\tld b, (_x)");
        require(AsmPatterns.eliminateRedundantZeroTests(changed).equals(changed), "b rewritten keeps test");
        var flags = new ArrayList<>(fps); flags.set(10, "\tadd a, 1");
        require(AsmPatterns.eliminateRedundantZeroTests(flags).equals(flags), "flag write keeps test");
        var external = new ArrayList<>(fps); external.add("\tdd .L2");
        require(AsmPatterns.eliminateRedundantZeroTests(external).equals(external), "unknown entry keeps test");

        // Duplicate return tail: the jump-only block is deleted and its jump retargeted.
        List<String> tails = List.of(AsmPatterns.BANK_ZERO_ABI, "_g:", "\tpush ix", "\tcp a, 0", "\tjr NZ, .Le",
            "\tpush xbc", "\tpop xbc", "\tinc 4, xsp", "\tpop ix", "\tret", ".Le:", "\tinc 4, xsp", "\tpop ix", "\tret");
        out = AsmPatterns.mergeDuplicateReturnTails(tails);
        require(out.size() == tails.size() - 3 && out.get(4).equals("\tjrl NZ, .Ltail_le_0")
            && out.get(7).equals(".Ltail_le_0:"), "return tail merged: " + out);
        var fall = new ArrayList<>(tails); fall.set(9, "\tnop");
        require(AsmPatterns.mergeDuplicateReturnTails(fall).equals(fall), "fall-through block kept");

        // Constant stores through one base are grouped by value.
        List<String> stores = List.of(AsmPatterns.BANK_ZERO_ABI, "_h:", "\tldb (xbc+55), 0", "\tld wa, 0ffffh",
            "\tld (xbc+60), wa", "\tld (xbc+56), a", "\tld wa, 0", "\tld (xbc+57), a", "\tld a, 255", "\tld (xbc+38), a",
            "\tld a, 0", "\tld (xbc+46), wa", "\tld a, 255", "\tld (xbc+39), a", "\tld a, 0", "\tld (xbc+48), wa", "\tret");
        out = AsmPatterns.regroupConstantStores(stores);
        require(out.equals(List.of(AsmPatterns.BANK_ZERO_ABI, "_h:", "\tld wa, 0ffffh", "\tld (xbc+38), wa",
            "\tld (xbc+60), wa", "\tld (xbc+56), a", "\tld wa, 0", "\tld (xbc+46), wa", "\tld (xbc+48), wa",
            "\tld (xbc+55), a", "\tld (xbc+57), a", "\tret")), "constant stores regrouped: " + out);
        var device = new ArrayList<>(stores); device.add(2, "\tld xbc, 08c00h");
        require(AsmPatterns.regroupConstantStores(device).equals(device), "constant base keeps store order");
        var live = new ArrayList<>(stores); live.set(16, "\tld (_z), w"); live.add("\tret");
        out = AsmPatterns.regroupConstantStores(live);
        String lastLoad = out.stream().filter(l -> l.startsWith("\tld wa, ") || l.startsWith("\tld w, ")).reduce((x, y) -> y).orElse("");
        require(!out.equals(live) && lastLoad.equals("\tld wa, 0"), "live final register value kept: " + out);
    }

    private static void zeroTestFoldChecks() {
        List<String> dec = List.of(AsmPatterns.BANK_ZERO_ABI, "_f:", AsmPatterns.BYTE_RETURN_ABI, "\tld a, (xde+49)", "\tdec 1, a", "\tld (xde+49), a",
            "\tor a, a", "\tjr Z, .L1", "\tcp l, 1", "\tret", ".L1:", "\tcp l, 2", "\tret");
        var out = AsmPatterns.foldMemoryIncDecZeroTest(dec);
        require(out.contains("\tdecb 1, (xde+49)") && !out.contains("\tor a, a"), "memory dec + zero test folded");
        var live = new ArrayList<>(dec); live.set(11, "\tld (04000h), a");
        require(AsmPatterns.foldMemoryIncDecZeroTest(live).equals(live), "live register keeps test");
        var carry = new ArrayList<>(dec); carry.set(7, "\tjr C, .L1");
        require(AsmPatterns.foldMemoryIncDecZeroTest(carry).equals(carry), "carry consumer keeps test");

        List<String> cp = List.of(AsmPatterns.BANK_ZERO_ABI, "_g:", AsmPatterns.BYTE_RETURN_ABI, "\tld a, (_x)", "\tcp a, 0ffh", "\tjr Z, .L1",
            "\tcp l, 1", "\tret", ".L1:", "\tcp l, 2", "\tret");
        require(AsmPatterns.foldCompareAllOnesToInc(cp).contains("\tinc 1, a"), "cp 0ffh -> inc");
        var cpLive = new ArrayList<>(cp); cpLive.set(9, "\tinc 1, a");
        require(AsmPatterns.foldCompareAllOnesToInc(cpLive).equals(cpLive), "live register keeps cp");
        var cpFlag = new ArrayList<>(cp); cpFlag.set(9, "\tadc a, 2");
        require(AsmPatterns.foldCompareAllOnesToInc(cpFlag).equals(cpFlag), "carry read at target keeps cp");

        List<String> add = List.of(AsmPatterns.BANK_ZERO_ABI, "_h:", "\tld w, a", "\tld a, (xsp+64)", "\tadd a, w",
            "\tld (xsp+68), a", "\tld w, 0", "\tret");
        require(AsmPatterns.foldCommutativeStackOperands(add).contains("\tadd a, (xsp+64)"), "commutative add folded");
        var sub = new ArrayList<>(add); sub.set(4, "\tsub a, w");
        require(AsmPatterns.foldCommutativeStackOperands(sub).equals(sub), "sub not commuted");
    }

    private static void singleLoadLeafInliningChecks() {
        List<String> base = List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\tcall _leaf", "\tld (04000h), l", "\tret",
            "", "_leaf:", AsmPatterns.BYTE_RETURN_ABI, "\tld l, (_g_x+1)", "\tret");
        var previous = AsmPatterns.EXTERNAL_SYMBOLS.get();
        try {
            AsmPatterns.EXTERNAL_SYMBOLS.set(Set.of());
            var out = AsmPatterns.inlineSingleLoadLeaves(base);
            require(out.get(2).equals("\tld l, (_g_x+1)") && out.stream().noneMatch(l -> l.contains("_leaf")),
                "call inlined and dead leaf deleted");
            var escaped = new ArrayList<>(base); escaped.add(5, "\tdd _leaf");
            out = AsmPatterns.inlineSingleLoadLeaves(escaped);
            require(out.get(2).equals("\tld l, (_g_x+1)") && out.contains("_leaf:"), "address-taken leaf kept");
            AsmPatterns.EXTERNAL_SYMBOLS.set(Set.of("_leaf"));
            require(AsmPatterns.inlineSingleLoadLeaves(base).contains("_leaf:"), "included reference keeps leaf");
            AsmPatterns.EXTERNAL_SYMBOLS.set(null);
            require(AsmPatterns.inlineSingleLoadLeaves(base).contains("_leaf:"), "unknown includes keep leaf");
            AsmPatterns.EXTERNAL_SYMBOLS.set(Set.of());
            for (String body : List.of("\tld l, (xsp+4)", "\tld l, (xhl+1)", "\tinc 1, (_g_x)")) {
                var other = new ArrayList<>(base); other.set(8, body);
                require(AsmPatterns.inlineSingleLoadLeaves(other).equals(other), "not inlined: " + body);
            }
            var longer = new ArrayList<>(base); longer.add(9, "\tld a, l");
            require(AsmPatterns.inlineSingleLoadLeaves(longer).equals(longer), "multi-instruction leaf kept");
        } finally {
            AsmPatterns.EXTERNAL_SYMBOLS.set(previous);
        }
    }
    private static void copyThroughTemporaryChecks() {
        List<String> base = List.of(AsmPatterns.BANK_ZERO_ABI, "_f:", "\tld xwa, xhl", "\tld xde2, xwa",
            "\tld xwa, 0", "\tld (04000h), xwa", "\tret");
        var folded = AsmPatterns.foldCopyThroughDeadTemporary(base);
        require(folded.contains("\tld xde2, xhl") && !folded.contains("\tld xwa, xhl"), "copy bypasses dead temporary");
        require(AsmPatterns.foldCopyThroughDeadTemporary(folded).equals(folded), "copy bypass fixed point");
        var reverse = new ArrayList<>(base); reverse.set(2, "\tld xwa, xbc2"); reverse.set(3, "\tld xhl, xwa");
        require(AsmPatterns.foldCopyThroughDeadTemporary(reverse).contains("\tld xhl, xbc2"), "bank source bypass");
        var bothBanked = new ArrayList<>(base); bothBanked.set(2, "\tld xwa, xbc1");
        require(AsmPatterns.foldCopyThroughDeadTemporary(bothBanked).equals(bothBanked), "no bank-to-bank copy");
        for (String live : List.of("\tld (04004h), xwa", "\tld (04004h), wa", "\tld (04004h), qwa", "\tcall _opaque")) {
            var blocked = new ArrayList<>(base); blocked.add(4, live);
            require(AsmPatterns.foldCopyThroughDeadTemporary(blocked).equals(blocked), "live temporary " + live);
        }
        var overwritten = new ArrayList<>(base); overwritten.set(3, "\tld xhl, xwa");
        require(AsmPatterns.foldCopyThroughDeadTemporary(overwritten).equals(overwritten), "same-register copy rejected");
        var partial = new ArrayList<>(base);
        partial.set(4, "\tld wa, 0");
        partial.add(5, "\tld (04004h), qwa");
        require(AsmPatterns.foldCopyThroughDeadTemporary(partial).equals(partial), "low overwrite retains live upper word");
        partial.set(5, "\textz xwa");
        require(AsmPatterns.foldCopyThroughDeadTemporary(partial).contains("\tld xde2, xhl"),
            "partial overwrite followed by upper-word clear");
        for (String hazard : List.of("\tincf", "\tld sr, 0")) {
            var bankSwitch = new ArrayList<>(base); bankSwitch.add(2, hazard);
            require(AsmPatterns.foldCopyThroughDeadTemporary(bankSwitch).equals(bankSwitch), "bank state barrier " + hazard);
        }
        var unmarked = new ArrayList<>(base); unmarked.remove(0);
        require(AsmPatterns.foldCopyThroughDeadTemporary(unmarked).equals(unmarked), "copy bypass ABI required");
        var entry = new ArrayList<>(base); entry.add(3, ".Lentry:");
        require(AsmPatterns.foldCopyThroughDeadTemporary(entry).equals(entry), "no alternate entry between copies");
        var protectedInput = new ArrayList<>(base);
        protectedInput.add(2, AsmOptimizer.PROTECTED_BEGIN + "f"); protectedInput.add(AsmOptimizer.PROTECTED_END);
        require(AsmPatterns.foldCopyThroughDeadTemporary(protectedInput).equals(protectedInput), "protected copy bypass");
    }

    private static void assembledCopyThroughTemporary() throws Exception {
        Path dir = Files.createTempDirectory("copy-through-temporary-");
        int executions = 0;
        for (String[] roles : List.of(new String[]{"xhl", "xde2"}, new String[]{"xiy", "xbc1"},
                new String[]{"xbc2", "xhl"}, new String[]{"xbc", "xde"})) {
            var input = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
                "\tld xwa, " + roles[0], "\tld " + roles[1] + ", xwa",
                "\tld wa, 01234h", "\textz wa", "\tsla 4, wa",
                "\tld (04000h), a", "\textz xwa", "\tld xwa, " + roles[1],
                "\tld (04004h), xwa", "\tret"));
            byte[][] binary = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? input : AsmPatterns.foldCopyThroughDeadTemporary(input)); code.add("\tend");
                String name = roles[0] + roles[1] + v; Files.write(dir.resolve(name + ".asm"), code);
                Tlcs900Assembler.assembleBin(dir, name);
                binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[1].length < binary[0].length, "smaller direct copy " + Arrays.toString(roles));
            for (int seed = 0; seed < 256; seed++) {
                var before = AsmOptimizerQAllocationTest.execute(binary[0], seed);
                var after = AsmOptimizerQAllocationTest.execute(binary[1], seed);
                require(before.state().equals(after.state()), "copy bypass full register/RAM/flags state");
                require(after.cycles() < before.cycles(), "copy bypass modeled speedup");
                executions += 2;
            }
        }
        System.out.println("Copy through temporary: PASS (" + executions + " assembled executions; " + dir + ")");
    }

    private static List<String> shiftFixture(String source, String temp, String op, int count) {
        String lowSource = source.substring(1), lowTemp = temp.substring(1);
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\tcall _leaf",
            "\tld (04000h), " + lowSource, "\tld " + source + ", 0", "\tld " + temp + ", 0",
            "\tcp wa, 0", "\tret", "_leaf:", "\tld " + temp + ", " + source,
            "\t" + op + " " + count + ", " + temp, "\tld " + lowSource + ", " + lowTemp, "\tret"));
    }

    private static List<String> stackFixture() {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_caller:", "\tcall _leaf", "\tcp wa, 0", "\tret",
            "_leaf:", "\tadd xsp, -20", "\tinc 8, xsp", "\tsrl 15, xhl", "\tadd xsp, 12 ; free frame", "\tret"));
    }

    private static void shiftAndStackChecks(boolean assemble) throws Exception {
        List<List<String>> fixtures = new ArrayList<>();
        for (String[] roles : List.of(new String[]{"xhl", "xwa", "srl", "15"},
                new String[]{"xbc", "xde", "sra", "7"}, new String[]{"wa", "de", "sla", "1"},
                new String[]{"hl", "bc", "srl", "8"}, new String[]{"xix", "xiy", "srl", "16"})) {
            var input = shiftFixture(roles[0], roles[1], roles[2], Integer.parseInt(roles[3]));
            var output = AsmPatterns.foldNarrowingShiftCopies(input);
            require(output.contains("\t" + roles[2] + " " + roles[3] + ", " + roles[0])
                && !output.contains("\tld " + roles[1] + ", " + roles[0]), "retarget narrowing shift " + roles[0]);
            require(AsmPatterns.foldNarrowingShiftCopies(output).equals(output), "narrowing shift fixed point");
            fixtures.add(input);
            for (String live : List.of(roles[0], roles[1])) {
                var blocked = new ArrayList<>(input);
                blocked.add(3, "\tld (04004h), " + live);
                require(AsmPatterns.foldNarrowingShiftCopies(blocked).equals(blocked), "live changed return lanes " + live);
            }
        }
        var shift = fixtures.get(0);
        var escaped = new ArrayList<>(shift); escaped.add("\tdd _leaf");
        require(AsmPatterns.foldNarrowingShiftCopies(escaped).equals(escaped), "address-taken shift return");
        var unmarked = new ArrayList<>(shift); unmarked.remove(0);
        require(AsmPatterns.foldNarrowingShiftCopies(unmarked).equals(unmarked), "shift return ABI required");
        var protectedInput = new ArrayList<>(shift);
        protectedInput.add(8, AsmOptimizer.PROTECTED_BEGIN + "leaf"); protectedInput.add(AsmOptimizer.PROTECTED_END);
        require(AsmPatterns.foldNarrowingShiftCopies(protectedInput).equals(protectedInput), "protected narrowing shift");
        var alternate = new ArrayList<>(shift); alternate.add(10, ".Lentry:");
        require(AsmPatterns.foldNarrowingShiftCopies(alternate).equals(alternate), "no alternate shift entry");
        for (int count : List.of(0, 17)) {
            var invalid = shiftFixture("xhl", "xwa", "srl", count);
            require(AsmPatterns.foldNarrowingShiftCopies(invalid).equals(invalid), "unsupported shift count " + count);
        }
        for (String alias : List.of("qwa", "qhl")) {
            var liveUpper = new ArrayList<>(shift); liveUpper.add(3, "\tld (04004h), " + alias);
            require(AsmPatterns.foldNarrowingShiftCopies(liveUpper).equals(liveUpper), "live upper-word alias " + alias);
            liveUpper.add(3, "\textz " + alias);
            require(AsmPatterns.foldNarrowingShiftCopies(liveUpper).equals(liveUpper), "upper-word EXTZ retains its low byte " + alias);
        }
        var nested = new ArrayList<>(shift);
        nested.add(4, "\tcall _leaf");
        nested.addAll(nested.indexOf("_leaf:") + 1,
            List.of("\tld xwa, 012345678h", "\tpushw 1", "\tcall _wrapper", "\tinc 2, xsp"));
        nested.addAll(List.of("_wrapper:", "\tcall _multiply", "\tret",
            "_multiply:", "\tld hl, qwa", "\tmul xhl, bc", "\tret", "_constant equ 8"));
        require(AsmPatterns.foldNarrowingShiftCopies(nested).contains("\tsrl 15, xhl"), "nested upper-word product kills");
        fixtures.add(nested);
        for (String barrier : List.of("\tld hl, qhl", "\tcall _wrapper", "\tcall _opaque")) {
            var blocked = new ArrayList<>(nested); blocked.set(blocked.indexOf("\tld hl, qwa"), barrier);
            require(AsmPatterns.foldNarrowingShiftCopies(blocked).equals(blocked), "nested kill barrier " + barrier);
        }
        var stack = stackFixture();
        var merged = AsmPatterns.mergeSeparatedStackAdjustments(stack);
        require(merged.contains("\tadd xsp, 20 ; free frame") && !merged.contains("\tinc 8, xsp"), "merge reported stack adjustments");
        require(AsmPatterns.mergeSeparatedStackAdjustments(merged).equals(merged), "stack merge fixed point");
        var decrement = stackFixture();
        decrement.set(7, "\tdec 4, xsp"); decrement.set(9, "\tsub xsp, -24");
        require(AsmPatterns.mergeSeparatedStackAdjustments(decrement).contains("\tadd xsp, 20"), "signed DEC/SUB stack merge");
        fixtures.add(decrement);
        for (String hazard : List.of("\tld a, (xsp+4)", "\tld (04000h), a", "\tld xwa, xsp",
                "\tpush wa", "\tpop wa", ".Lentry:", "\tcall _opaque", "\tadc wa, 0",
                "\tscc Z, a", "\tld sr, 0", "\tsrl 1, xsp", "\tunknown")) {
            var blocked = new ArrayList<>(stack); blocked.add(8, hazard);
            require(AsmPatterns.mergeSeparatedStackAdjustments(blocked).equals(blocked), "stack merge barrier " + hazard);
        }
        var liveFlags = new ArrayList<>(stack); liveFlags.set(3, "\tadc wa, 0");
        require(AsmPatterns.mergeSeparatedStackAdjustments(liveFlags).equals(liveFlags), "stack merge preserves live return flags");
        var localFlags = new ArrayList<>(stack); localFlags.add(10, "\tadc wa, 0");
        require(AsmPatterns.mergeSeparatedStackAdjustments(localFlags).equals(localFlags), "stack merge preserves local flags");
        var stackUnmarked = new ArrayList<>(stack); stackUnmarked.remove(0);
        require(AsmPatterns.mergeSeparatedStackAdjustments(stackUnmarked).equals(stackUnmarked), "stack merge ABI required");
        var stackProtected = new ArrayList<>(stack);
        stackProtected.add(5, AsmOptimizer.PROTECTED_BEGIN + "leaf"); stackProtected.add(AsmOptimizer.PROTECTED_END);
        require(AsmPatterns.mergeSeparatedStackAdjustments(stackProtected).equals(stackProtected), "protected stack cleanup");
        var unknownReturn = new ArrayList<>(stack); unknownReturn.add("\tdd _leaf");
        require(AsmPatterns.mergeSeparatedStackAdjustments(unknownReturn).equals(unknownReturn), "address-taken stack return");
        if (assemble) {
            Path dir = Files.createTempDirectory("narrow-shift-stack-");
            fixtures.add(stack);
            int executions = 0;
            for (int f = 0; f < fixtures.size(); f++) {
                var before = fixtures.get(f);
                var after = AsmPatterns.mergeSeparatedStackAdjustments(AsmPatterns.foldNarrowingShiftCopies(before));
                byte[] a = AsmOptimizerOldIndexTest.assemble(dir, "before" + f, before);
                byte[] b = AsmOptimizerOldIndexTest.assemble(dir, "after" + f, after);
                require(b.length < a.length, "smaller shift/epilogue encoding");
                for (int seed = 0; seed < 256; seed++) {
                    var x = AsmOptimizerQAllocationTest.execute(a, seed);
                    var y = AsmOptimizerQAllocationTest.execute(b, seed);
                    require(x.state().equals(y.state()), "shift/epilogue full caller state " + f + "/" + seed);
                    require(y.cycles() < x.cycles(), "shift/epilogue modeled cycles improve");
                    executions += 2;
                }
            }
            System.out.println("Narrow shifts/stack merging: PASS (" + executions + " assembled executions; " + dir + ")");
        }
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("byte-return-"); int executions = 0;
        for (String[] roles : List.of(new String[]{"b", "a", "l", "w"}, new String[]{"c", "e", "h", "d"}, new String[]{"d", "l", "a", "h"})) {
            byte[][] binary = new byte[2][];
            for (int v = 0; v < 2; v++) {
                var body = fixture(roles[0], roles[1], roles[2], roles[3]);
                var code = new ArrayList<>(List.of("\tcpu 93C141", "\tmaxmode on", "\torg 0200000h"));
                code.addAll(v == 0 ? body : AsmPatterns.foldByteReturnCopies(body)); code.add("\tend");
                String name = roles[0] + v; Files.write(dir.resolve(name + ".asm"), code);
                Tlcs900Assembler.assembleBin(dir, name);
                binary[v] = Files.readAllBytes(dir.resolve(name + ".bin"));
            }
            require(binary[1].length < binary[0].length, "smaller encoding");
            for (int seed = 0; seed < 256; seed++) {
                var before = AsmOptimizerQAllocationTest.execute(binary[0], seed); var after = AsmOptimizerQAllocationTest.execute(binary[1], seed);
                require(before.state().equals(after.state()), "full caller-live state including flags");
                require(after.cycles() < before.cycles(), "faster modeled execution"); executions += 2;
            }
        }
        System.out.println("Byte return assembled: PASS (" + executions + " executions; " + dir + ")");
    }
}