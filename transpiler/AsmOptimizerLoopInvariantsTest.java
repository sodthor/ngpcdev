import java.util.*;

public final class AsmOptimizerLoopInvariantsTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        var fn = List.of(
                "_f:",
                "\tpush xbc",
                "\tpush xde",
                "\tdec 2, xsp",
                "\tld a, (xsp+10)",          // stack argument: above the saves, must shift by 4
                "\tld (xsp+0), a",           // local: unchanged
                "\tld xbc, 0",
                ".Lloop:",
                "\tlda xhl, _tab",
                "\tld a, (xhl+bc)",
                "\tpush wa",
                "\tld a, (xsp+2)",           // the local again, below the saves at depth 2
                "\tld e, (xsp+12)",          // the argument at depth 2: shifts
                "\tinc 2, xsp",
                "\tinc 1, xbc",
                "\tcp xbc, 020h",
                "\tjr NZ, .Lloop",
                "\tinc 2, xsp",
                "\tpop xde",
                "\tpop xbc",
                "\tret");
        var out = AsmOptimizerLoopInvariants.fold(fn);
        check(out.equals(List.of(
                "_f:",
                "\tpush xbc",
                "\tpush xde",
                "\tpush xhl1",
                "\tdec 2, xsp",
                "\tld xhl1, _tab",
                "\tld a, (xsp+14)",
                "\tld (xsp+0), a",
                "\tld xbc, 0",
                ".Lloop:",
                "\tld xhl, xhl1",
                "\tld a, (xhl+bc)",
                "\tpush wa",
                "\tld a, (xsp+2)",
                "\tld e, (xsp+16)",
                "\tinc 2, xsp",
                "\tinc 1, xbc",
                "\tcp xbc, 020h",
                "\tjr NZ, .Lloop",
                "\tinc 2, xsp",
                "\tpop xhl1",
                "\tpop xde",
                "\tpop xbc",
                "\tret")), "hoisted: " + String.join("\n", out));

        // Short loops (fewer than 8 trips) and tail jumps are left alone.
        var shortLoop = new ArrayList<>(fn);
        shortLoop.set(shortLoop.indexOf("\tcp xbc, 020h"), "\tcp xbc, 4");
        check(AsmOptimizerLoopInvariants.fold(shortLoop).equals(shortLoop), "short loop");
        var tail = new ArrayList<>(fn);
        tail.add(tail.lastIndexOf("\tinc 2, xsp"), "\tjr Z, _other");
        check(AsmOptimizerLoopInvariants.fold(tail).equals(tail), "tail jump");
        // A function that already uses every candidate bank register is left alone.
        var busy = new ArrayList<>(fn);
        for (String r : List.of("xhl1", "xhl2", "xwa2", "xde2", "xbc2", "xwa1", "xde1", "xbc1")) busy.add(7, "\tld xwa, " + r);
        check(AsmOptimizerLoopInvariants.fold(busy).equals(busy), "no free register");
        System.out.println("AsmOptimizerLoopInvariantsTest: PASS");
    }
}
