import java.nio.file.*;
import java.util.*;

/** Tests for {@link AsmOptimizerRegisterSaves}: CFG/callee-aware narrowing, 8-bit pairing, and stack alignment. */
public final class AsmOptimizerRegisterSavesTest {
    private static int checks;
    private static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        // 0. Two entry points share one body and its pops (shinobi2 sp_verdr / sp_verdr_bg): the second
        //    entry falls through into the first one's body, so neither save block may be narrowed.
        var shared = List.of("a_entry:", "\tpush xbc", "\tpush xde", "\tld e, 0", "\tjr body",
            "b_entry:", "\tpush xbc", "\tpush xde", "\tld e, 1",
            "body:", "\tld d, 2", "\tld (0x6000), de", "\tpop xde", "\tpop xbc", "\tret");
        var sharedOut = AsmOptimizerRegisterSaves.foldRuntime(shared);
        check(sharedOut.equals(shared), "shared pops across a fall-through entry: " + sharedOut);
        // 1. When sibling bytes (c, w) are modified & live (cannot widen), group 2 8-bit saves
        //    around a 32-bit save to keep stack even-aligned.
        var grouped = List.of("fn:", "\tpush b", "\tpush xix", "\tpush a",
            "\tld b, 1", "\tld c, 3", "\tld a, 2", "\tld w, 4", "\tld xix, 04000h", "\tcall helper",
            "\tpop a", "\tpop xix", "\tpop b", "\tld d, c", "\tld e, w", "\tret",
            "helper:", "\tret");
        var groupedOut = AsmOptimizerRegisterSaves.foldRuntime(grouped);
        check(groupedOut.subList(1, 4).equals(List.of("\tpush b", "\tpush a", "\tpush xix")), "group 8-bit pushes: " + groupedOut);
        check(groupedOut.subList(10, 13).equals(List.of("\tpop xix", "\tpop a", "\tpop b")), "mirror 8-bit pops: " + groupedOut);
        check(AsmOptimizerRegisterSaves.foldRuntime(groupedOut).equals(groupedOut), "idempotence grouped");

        // 1b. When sibling bytes (c, w) ARE unmodified, replace 8-bit pushes with faster/smaller 16-bit!
        var widenBoth = List.of("fn:", "\tpush b", "\tpush xix", "\tpush a",
            "\tld b, 1", "\tld a, 2", "\tld xix, 04000h",
            "\tpop a", "\tpop xix", "\tpop b", "\tret");
        var widenBothOut = AsmOptimizerRegisterSaves.foldRuntime(widenBoth);
        check(widenBothOut.subList(1, 4).equals(List.of("\tpush bc", "\tpush xix", "\tpush wa"))
                && widenBothOut.subList(7, 10).equals(List.of("\tpop wa", "\tpop xix", "\tpop bc")),
            "widen safe 8-bit saves to 16-bit: " + widenBothOut);
        check(AsmOptimizerRegisterSaves.foldRuntime(widenBothOut).equals(widenBothOut), "idempotence widenBoth");

        // 2. Complementary 8-bit pairs merge into 16-bit push/pop (even when separated by push xix).
        for (String[] pair : new String[][]{{"b","c","bc"}, {"c","b","bc"}, {"w","a","wa"}, {"d","e","de"}, {"h","l","hl"}}) {
            var comp = List.of("fn:", "\tpush " + pair[0], "\tpush xix", "\tpush " + pair[1],
                "\tld " + pair[0] + ", 1", "\tld " + pair[1] + ", 2", "\tld xix, 04000h",
                "\tpop " + pair[1], "\tpop xix", "\tpop " + pair[0], "\tret");
            var compOut = AsmOptimizerRegisterSaves.foldRuntime(comp);
            check(compOut.subList(1, 3).equals(List.of("\tpush " + pair[2], "\tpush xix")),
                "merge " + pair[0] + "/" + pair[1] + " push: " + compOut);
            check(compOut.subList(6, 8).equals(List.of("\tpop xix", "\tpop " + pair[2])),
                "merge " + pair[0] + "/" + pair[1] + " pop: " + compOut);
            check(AsmOptimizerRegisterSaves.foldRuntime(compOut).equals(compOut), "idempotence merge " + pair[2]);
        }

        // 3. Single 8-bit push/pop with NO call: widen to faster/smaller 16-bit when sibling byte is unmodified!
        var loneNoCallSafe = List.of("fn:", "\tpush b", "\tld b, 5", "\tld (04000h), b", "\tpop b", "\tret");
        var lncsOut = AsmOptimizerRegisterSaves.foldRuntime(loneNoCallSafe);
        check(lncsOut.get(1).equals("\tpush bc") && lncsOut.get(4).equals("\tpop bc"),
            "widen safe 8-bit push/pop even without call: " + lncsOut);

        // 3b. Single 8-bit push/pop when sibling byte IS modified & live: keep 8-bit!
        var loneNoCallLiveSib = List.of("fn:", "\tpush b", "\tld b, 5", "\tld c, 9", "\tpop b", "\tld a, c", "\tret");
        check(AsmOptimizerRegisterSaves.foldRuntime(loneNoCallLiveSib).equals(loneNoCallLiveSib),
            "keep 8-bit push/pop when sibling c is modified and live: " + AsmOptimizerRegisterSaves.foldRuntime(loneNoCallLiveSib));

        // 3c. Unwidenable lone 8-bit push before 32-bit push: align 32-bit push, keep 8-bit push!
        var loneBeforeWideNoCall = List.of("fn:", "\tpush b", "\tpush xix", "\tld b, 5", "\tld c, 9", "\tld xix, 04000h",
            "\tld (xix), b", "\tpop xix", "\tpop b", "\tld a, c", "\tret");
        var lbwOut = AsmOptimizerRegisterSaves.foldRuntime(loneBeforeWideNoCall);
        check(lbwOut.subList(1, 3).equals(List.of("\tpush xix", "\tpush b"))
                && lbwOut.subList(7, 9).equals(List.of("\tpop b", "\tpop xix")),
            "align xix and keep unwidenable lone 8-bit: " + lbwOut);
        check(AsmOptimizerRegisterSaves.foldRuntime(lbwOut).equals(lbwOut), "idempotence lbw");

        // 4. Lone 8-bit push WITH call in between: widen to 16-bit when sibling byte is unmodified.
        var loneWithCall = List.of("fn:", "\tpush b", "\tld b, 5", "\tcall pres_c", "\tpop b", "\tret",
            "pres_c:", "\tpush bc", "\tld bc, 9", "\tpop bc", "\tret");
        var lwcOut = AsmOptimizerRegisterSaves.foldRuntime(loneWithCall);
        check(lwcOut.contains("\tpush bc") && lwcOut.contains("\tpop bc") && !lwcOut.contains("\tpush b"),
            "widen lone 8-bit across call: " + lwcOut);

        // 4b. Lone 8-bit push WITH call that modifies sibling byte `c` (and `c` is live after pop): MUST NOT widen!
        var loneModSib = List.of("fn:", "\tpush b", "\tcall writes_c", "\tpop b", "\tld a, c", "\tret",
            "writes_c:", "\tld c, 7", "\tret");
        check(AsmOptimizerRegisterSaves.foldRuntime(loneModSib).equals(loneModSib),
            "must not clobber live sibling byte c: " + AsmOptimizerRegisterSaves.foldRuntime(loneModSib));

        // 4c. Same, but sibling `c` is dead after `pop b`: safe to widen to `push bc` / `pop bc`!
        var loneDeadSib = List.of("fn:", "\tpush b", "\tcall writes_c", "\tpop b", "\tld c, 0", "\tret",
            "writes_c:", "\tld c, 7", "\tret");
        var ldsOut = AsmOptimizerRegisterSaves.foldRuntime(loneDeadSib);
        check(ldsOut.get(1).equals("\tpush bc") && ldsOut.get(3).equals("\tpop bc"),
            "widen when sibling dead after pop: " + ldsOut);

        // 5. CFG + callee-aware narrowing of 32-bit `push xbc` -> `push bc` (vdp_vram_schreib shape).
        var cfgNarrow = List.of(
            "vdp:", "\tpush xbc", "\tpush xhl", "\tld c, w", "\tld hl, (04000h)", "\textz xhl",
            "\tcp hl, 03800h", "\tjr nc, alt", "\tcalr callee_preserves_xbc", "\tjr done",
            "alt:", "\tld b, 1",
            "done:", "\tpop xhl", "\tpop xbc", "\tret",
            "callee_preserves_xbc:", "\tpush xbc", "\tld xbc, 0123456h", "\tpop xbc", "\tret");
        var cfgOut = AsmOptimizerRegisterSaves.foldRuntime(cfgNarrow);
        check(cfgOut.get(1).equals("\tpush bc") && cfgOut.get(2).equals("\tpush xhl")
                && cfgOut.get(13).equals("\tpop xhl") && cfgOut.get(14).equals("\tpop bc"),
            "CFG+callee narrow xbc->bc, keep xhl: " + cfgOut);
        check(AsmOptimizerRegisterSaves.foldRuntime(cfgOut).equals(cfgOut), "idempotence cfg");

        // 6. Callee that DOES modify upper word of xbc blocks narrowing!
        var cfgClobber = new ArrayList<>(cfgNarrow);
        cfgClobber.set(16, "\tld xbc, 0123456h");
        cfgClobber.set(17, "\tret");
        cfgClobber.remove(15); // remove push xbc in callee
        cfgClobber.remove(16); // remove pop xbc in callee
        // Rebuild cleanly:
        var cfgClobber2 = List.of(
            "vdp:", "\tpush xbc", "\tld c, w", "\tcalr clob", "\tpop xbc", "\tret",
            "clob:", "\tld xbc, 0123456h", "\tret");
        check(AsmOptimizerRegisterSaves.foldRuntime(cfgClobber2).equals(cfgClobber2),
            "callee modifying xbc must block narrowing: " + AsmOptimizerRegisterSaves.foldRuntime(cfgClobber2));

        // 7. External entry into body must block narrowing/reordering!
        var extEntry = List.of("ext:", "\tjr mid",
            "fn:", "\tpush xbc", "mid:", "\tld bc, 1", "\tpop xbc", "\tret");
        check(AsmOptimizerRegisterSaves.foldRuntime(extEntry).equals(extEntry), "external entry blocks");

        // 8. xsp reference in body must block resizing!
        var spRef = List.of("fn:", "\tpush xbc", "\tld bc, (xsp+8)", "\tpop xbc", "\tret");
        check(AsmOptimizerRegisterSaves.foldRuntime(spRef).equals(spRef), "xsp reference blocks");

        // 9. Z80 `push a; push f ... pop f; pop a` stays intact (keeps even SP!),
        //    while an extra safe `push b` alongside `push a; push f` widens to `push bc`!
        var pushAf = List.of("fn:", "\tpush a", "\tpush f", "\tld a, 1", "\tcall helper", "\tpop f", "\tpop a", "\tret",
            "helper:", "\tret");
        check(AsmOptimizerRegisterSaves.foldRuntime(pushAf).equals(pushAf),
            "push a; push f stays intact: " + AsmOptimizerRegisterSaves.foldRuntime(pushAf));
        var pushBaf = List.of("fn:", "\tpush b", "\tpush a", "\tpush f", "\tld b, 1", "\tld a, 2",
            "\tpop f", "\tpop a", "\tpop b", "\tret");
        var pushBafOut = AsmOptimizerRegisterSaves.foldRuntime(pushBaf);
        check(pushBafOut.subList(1, 4).equals(List.of("\tpush bc", "\tpush a", "\tpush f"))
                && pushBafOut.subList(6, 9).equals(List.of("\tpop f", "\tpop a", "\tpop bc")),
            "widen b to bc while keeping a+f paired: " + pushBafOut);

        // 10. `push sr; push xbc ... pop xbc; pop sr` narrows xbc -> bc while preserving sr!
        var withSr = List.of("fn:", "\tpush sr", "\tpush xbc", "\tld b, 1", "\tld c, 2", "\tpop xbc", "\tpop sr", "\tret");
        var withSrOut = AsmOptimizerRegisterSaves.foldRuntime(withSr);
        check(withSrOut.get(1).equals("\tpush sr") && withSrOut.get(2).equals("\tpush bc")
                && withSrOut.get(5).equals("\tpop bc") && withSrOut.get(6).equals("\tpop sr"),
            "with sr: " + withSrOut);

        // 11. Nested push/pop blocks both optimize!
        var nested = List.of("fn:", "\tpush xbc", "\tpush xde", "\tld de, 3", "\tpop xde",
            "\tld bc, 4", "\tpop xbc", "\tret");
        var nestedOut = AsmOptimizerRegisterSaves.foldRuntime(nested);
        check(nestedOut.equals(List.of("fn:", "\tpush bc", "\tpush de", "\tld de, 3", "\tpop de",
                "\tld bc, 4", "\tpop bc", "\tret")),
            "nested blocks: " + nestedOut);

        // 11b. Verbatim carry-bit memory ops (`stcf`/`ldcf`/`rcf`/`scf`) do not write GP registers
        Map<String, String> verbMap = Map.of(
            "runtime_verbatim_0", "\trcf",
            "runtime_verbatim_1", "\tstcf a, (xix+c)",
            "runtime_verbatim_2", "\tstcf a, (xix+)");
        var stcfCase = List.of("fk_zch_frei:", "\tpush xbc", "\tpush xix", "\tld c, a", "\tsrl 3, c",
            "\tand a, 7", "\tld xix, 0x6000", "runtime_verbatim_0", "runtime_verbatim_1",
            "\tpop xix", "\tpop xbc", "\tret");
        var stcfOut = AsmOptimizerRegisterSaves.fold(stcfCase, verbMap, false);
        check(stcfOut.contains("\tpush bc") && stcfOut.contains("\tpop bc") && stcfOut.contains("\tpush xix"),
            "stcf memory op allows push xbc -> push bc: " + stcfOut);
        var stcfAuto = List.of("bad:", "\tpush xbc", "\tpush xix", "runtime_verbatim_2", "\tpop xix", "\tpop xbc", "\tret");
        check(AsmOptimizerRegisterSaves.fold(stcfAuto, verbMap, false).equals(stcfAuto),
            "auto-increment stcf remains conservative");
        // 11c. Callee with early `ret z` guard + inner push/pop save block preserves all registers (`fk_pal_zurueck` shape)
        var guardCallee = List.of(
            "osc_satz:", "\tpush b", "\tld b, 15",
            "osc_l:", "\tbit 7, (xwa+7)", "\tjr z, osc_n", "\tcalr helper",
            "osc_n:", "\tdjnz b, osc_l", "\tpop b", "\tret",
            "helper:", "\tbit 7, (xwa)", "\tret z", "\tpush xbc", "\tld bc, 0", "\tpop xbc", "\tret");
        var guardOut = AsmOptimizerRegisterSaves.foldRuntime(guardCallee);
        check(guardOut.contains("\tpush bc") && guardOut.contains("\tpop bc"),
            "guarded register-preserving callee widens push b -> push bc: " + guardOut);

        // 12. Differential simulator check (--assemble) on 32->16 CFG narrowing!
        if (Arrays.asList(args).contains("--assemble")) {
            var simCase = List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
                "\tpush xbc", "\tpush xde", "\tld c, a", "\tcp c, 10", "\tjr c, .Llo",
                "\tld b, 2", "\tjr .Lend", ".Llo:", "\tld de, 01234h",
                ".Lend:", "\tpop xde", "\tpop xbc", "\tldw (xsp-8), 0", "\tldw (xsp-6), 0", "\tldw (xsp-4), 0", "\tldw (xsp-2), 0", "\tret");
            var simOpt = AsmOptimizerRegisterSaves.foldBankZero(simCase);
            check(simOpt.contains("\tpush bc") && simOpt.contains("\tpush de"), "simCase narrowed: " + simOpt);
            Path dir = Files.createTempDirectory("reg-saves-");
            byte[] before = AsmOptimizerOldIndexTest.assemble(dir, "before", simCase);
            byte[] after  = AsmOptimizerOldIndexTest.assemble(dir, "after",  simOpt);
            for (int v : new int[]{0, 5, 10, 200}) for (int fl = 0; fl < 32; fl++) {
                var r0 = AsmOptimizerAddressSchedulingTest.execute(before, v, fl);
                var r1 = AsmOptimizerAddressSchedulingTest.execute(after,  v, fl);
                check(r0.state().equals(r1.state()), "state mismatch v=" + v + " fl=" + fl);
                check(r1.cycles() < r0.cycles(), "cycles did not improve");
            }
        }
        System.out.println("AsmOptimizerRegisterSavesTest: PASS (" + checks + " checks)");
    }
}
