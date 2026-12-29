import java.util.List;

public final class AsmOptimizerControlFlowTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        var input = List.of("_caller:", "\tcall _leaf ; call", "\tret ; return",
                "_leaf:", "\tld a, 1", "\tret");
        var out = AsmOptimizerControlFlow.foldTailCalls(input);
        check(out.contains("\tjp _leaf ; call"), "absolute tail jump");
        check(out.contains("\t; return"), "comment preserved");
        check(AsmOptimizerControlFlow.foldTailCalls(out).equals(out), "tail idempotence");
        String oldStrict=System.getProperty("ngpc.strictTailCalls");
        System.setProperty("ngpc.strictTailCalls","true");
        try { for (String body : List.of("ld a, (xsp+4)", "pop wa", "push sr", "call _external", "unknown", "jr z, _leaf")) {
            var unsafe = List.of("_caller:", "\tcall _leaf", "\tret", "_leaf:", "\t" + body, "\tret");
            check(AsmOptimizerControlFlow.foldTailCalls(unsafe).equals(unsafe), "unsafe callee " + body);
        }
        var external = List.of("\tcall hle_outi", "\tret");
        check(AsmOptimizerControlFlow.foldTailCalls(external).equals(external), "unknown helper ABI");
        } finally { if(oldStrict==null)System.clearProperty("ngpc.strictTailCalls");else System.setProperty("ngpc.strictTailCalls",oldStrict); }
        check(AsmOptimizerControlFlow.foldTailCalls(List.of("\tcall _external","\tret"))
                .equals(List.of("\tjp _external")), "default external tail call");
        check(AsmOptimizerControlFlow.foldTailCalls(List.of("\tcalr _external","\tret"))
                .equals(List.of("\tjrl _external")), "relative tail call keeps 16-bit range");
        check(AsmOptimizerControlFlow.foldTailCalls(List.of("\tcall xiz","\tret"))
                .equals(List.of("\tjp xiz")), "indirect tail call");
        var conditional=List.of("\tcall z, _leaf","\tret");
        check(AsmOptimizerControlFlow.foldTailCalls(conditional).equals(conditional), "conditional call must retain fallthrough return");
        var labeledRet = List.of("\tcall _leaf", ".Lreturn:", "\tret", "_leaf:", "\tret");
        check(AsmOptimizerControlFlow.foldTailCalls(labeledRet).equals(labeledRet), "return label");
        check(AsmOptimizerControlFlow.foldTailCalls(labeledRet, true).equals(
                List.of("\tjp _leaf", ".Lreturn:", "\tret", "_leaf:", "\tret")), "labeled tail call keeps ret");
        // Coroutine yield / return-address-popping callee MUST NOT be tail-folded (e.g. powerstrike2 Z0014F5)!
        var yieldCall = List.of("caller:", "\tcalr yield_fn", "ret_lbl:", "\tret",
                "yield_fn:", "\tpop xiz", "\tld (saved_pc), xiz", "\tret");
        check(AsmOptimizerControlFlow.foldTailCalls(yieldCall, true).equals(yieldCall),
                "callee popping return address must not be tail-folded");
        // Balanced push + ex (xsp), hl at depth 1 is NOT touching return address -> still folds!
        var balancedExSp = List.of("caller:", "\tcalr ok_fn", "\tret",
                "ok_fn:", "\tpush hl", "\tex (xsp), hl", "\tpop hl", "\tret");
        check(AsmOptimizerControlFlow.foldTailCalls(balancedExSp, true).contains("\tjrl ok_fn"),
                "balanced push + ex (xsp), hl at depth 1 still folds");
        var brRet = List.of("_f:", "\tjr z, .Lret", "\tjr .Lret", "\tjp .Lret", "\tjp .Lother", ".Lret:", "\tret");
        var brRetOut = AsmOptimizerControlFlow.foldBranchesToRet(brRet, true);
        check(brRetOut.get(1).equals("\tret z") && brRetOut.get(2).equals("\tret")
                && brRetOut.get(3).equals("\tjp .Lret"), "branch to ret + jp table guard: " + brRetOut);
        var inv = List.of("\tjr nz, .Lskip", "\tjp _far", ".Lskip:", "\tret");
        check(AsmOptimizerControlFlow.invertBranchOverJump(inv).equals(
                List.of("\tjp z, _far", ".Lskip:", "\tret")), "invert jr over jp");
        var invShort = List.of("\tjr c, .Lskip", "\tjr _near", ".Lskip:", "\tret");
        check(AsmOptimizerControlFlow.invertBranchOverJump(invShort).equals(
                List.of("\tjr nc, _near", ".Lskip:", "\tret")), "invert jr over jr");
        for (String terminal : List.of("ret", "reti", "jp _leaf", "jr .Lnext", "jrl .Lnext")) {
            var dead = List.of("\t" + terminal, "\tld a, 3 ; dead", "\tcall _other", ".Lnext:", "\tld a, 4");
            var cleaned = AsmOptimizerControlFlow.removeDeadInstructions(dead);
            check(cleaned.equals(List.of(dead.get(0), "\t; dead", ".Lnext:", "\tld a, 4")), "dead removal " + terminal);
            check(AsmOptimizerControlFlow.removeDeadInstructions(cleaned).equals(cleaned), "dead idempotence");
        }
        for (String terminal : List.of("ret z", "jr z, .Lnext", "call _leaf", "unknown")) {
            var live = List.of("\t" + terminal, "\tld a, 3");
            check(AsmOptimizerControlFlow.removeDeadInstructions(live).equals(live), "fallthrough " + terminal);
        }
        var data = List.of("\tret", "\tdb 1, 2", "\tld a, 3");
        check(AsmOptimizerControlFlow.removeDeadInstructions(data).equals(data), "data barrier");
        var interrupt = List.of("vbl_uhr:", "\treti", "\tcpb (bild_bereit), 0", "\tjr z, vbl_aus",
                "\tcpb (g_busy), 0", "\tjr nz, vbl_aus", "vbl_aus:", "\tpop xwa", "\treti");
        check(AsmOptimizerControlFlow.removeDeadInstructions(interrupt).equals(
                List.of("vbl_uhr:", "\treti", "vbl_aus:", "\tpop xwa", "\treti")), "interrupt dead sized instructions");
        var cc900 = List.of("\tmodule test", "f_code section code large align=1,1",
                "\tpublic _caller", "_caller:", "\tcal\t_leaf", "\tret",
                "_leaf:", "\tld\ta,1", "\tret");
        var bridged = AsmOptimizerCc900.transform(cc900,
                java.util.Set.of("foldSafeTailCalls", "removeDeadInstructions"), false).lines();
        check(bridged.stream().anyMatch(s -> s.contains("j\t_leaf")), "cc900 absolute jump emission");
        System.out.println("AsmOptimizerControlFlowTest: PASS");
    }
}
