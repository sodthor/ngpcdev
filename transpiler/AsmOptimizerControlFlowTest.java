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
        for (String body : List.of("ld a, (xsp+4)", "pop wa", "push sr", "call _external", "unknown", "jr z, _leaf")) {
            var unsafe = List.of("_caller:", "\tcall _leaf", "\tret", "_leaf:", "\t" + body, "\tret");
            check(AsmOptimizerControlFlow.foldTailCalls(unsafe).equals(unsafe), "unsafe callee " + body);
        }
        var external = List.of("\tcall hle_outi", "\tret");
        check(AsmOptimizerControlFlow.foldTailCalls(external).equals(external), "unknown helper ABI");
        var labeledRet = List.of("\tcall _leaf", ".Lreturn:", "\tret", "_leaf:", "\tret");
        check(AsmOptimizerControlFlow.foldTailCalls(labeledRet).equals(labeledRet), "return label");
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
