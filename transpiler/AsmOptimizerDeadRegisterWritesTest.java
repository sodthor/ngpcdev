import java.util.*;

public final class AsmOptimizerDeadRegisterWritesTest {
    private static List<String> run(String... lines) {
        return AsmOptimizerPeepholes.removeDeadRegisterWrites(List.of(lines), Map.of());
    }
    private static void expect(boolean ok, String what, List<String> out) {
        if (!ok) throw new AssertionError(what + ": " + out);
    }
    public static void main(String[] args) {
        // Unrolled table loop: only the final shift, whose result is overwritten, goes.
        var out = run("f:", "\tld xhl, 0x6000", "\tld wa, 2", "\tld (xhl+), wa", "\tadd wa, wa",
                "\tld (xhl), wa", "\tadd wa, wa", "\tld wa, 0", "\tcp wa, 1", "\tld (0x6100), wa", "\tret");
        expect(out.stream().filter(s -> s.equals("\tadd wa, wa")).count() == 1
                && out.indexOf("\tadd wa, wa") == out.indexOf("\tld (xhl+), wa") + 1, "unrolled tail", out);
        // Byte form, flags killed by a later ALU op.
        out = run("f:", "\tld a, 1", "\tld (xhl+), a", "\tadd a, a", "\tld a, 3", "\tadd a, 4", "\tld (0x6100), a", "\tret");
        expect(!out.contains("\tadd a, a"), "byte tail", out);
        // A dead load is removed regardless of flags.
        out = run("f:", "\tld c, 0", "\tld c, 1", "\tld (0x6100), c", "\tret");
        expect(!out.contains("\tld c, 0") && out.contains("\tld c, 1"), "overwritten load", out);
        // Flags still read: keep.
        out = run("f:", "x:", "\tadd a, a", "\tld a, 0", "\tjr c, x", "\tld (0x6100), a", "\tret");
        expect(out.contains("\tadd a, a"), "live carry", out);
        // Partial overwrite leaves the high byte live: keep.
        out = run("f:", "\tadd wa, wa", "\tld a, 0", "\tld b, w", "\tld (0x6100), b", "\tcp a, 0", "\tret");
        expect(out.contains("\tadd wa, wa"), "live high byte", out);
        // Value reaches an unknown caller through ret: keep.
        out = run("f:", "\tadd a, a", "\tcp b, 0", "\tret");
        expect(out.contains("\tadd a, a"), "live at ret", out);
        // Memory operands are never touched.
        out = run("f:", "\tld a, (xhl+)", "\tld a, (0x6000)", "\tadd a, (xde)", "\tld a, 0", "\tld (0x6100), a", "\tcp a, 0", "\tret");
        expect(out.contains("\tld a, (xhl+)") && out.contains("\tld a, (0x6000)") && out.contains("\tadd a, (xde)"), "memory operands", out);
        // A local callee reading the register keeps the write.
        out = run("f:", "\tld b, 5", "\tcalr g", "\tld b, 0", "\tld (0x6100), b", "\tret",
                "g:", "\tld (0x6200), b", "\tret");
        expect(out.contains("\tld b, 5"), "read in callee", out);
        // Word inc does not touch flags, so live flags do not block it.
        out = run("f:", "x:", "\tcp a, 3", "\tinc 1, hl", "\tld hl, 0", "\tjr z, x", "\tld (0x6100), hl", "\tret");
        expect(!out.contains("\tinc 1, hl"), "flagless word inc", out);
        // A callee reading the pushed copy through xsp keeps the computation (stack argument).
        out = run("f:", "\tld a, (0x6000)", "\tadd a, 3", "\tpush wa", "\tcalr g", "\tpop wa", "\tld wa, 0",
                "\tld (0x6100), wa", "\tcp a, 0", "\tret", "g:", "\tld b, (xsp+4)", "\tld (0x6200), b", "\tret");
        expect(out.contains("\tadd a, 3"), "stack argument read by callee", out);
        // ...while a pure save around a call that leaves the stack alone does not.
        out = run("f:", "\tld a, (0x6000)", "\tadd a, 3", "\tpush wa", "\tcalr g", "\tpop wa", "\tld wa, 0",
                "\tld (0x6100), wa", "\tcp a, 0", "\tret", "g:", "\tld b, 1", "\tld (0x6200), b", "\tret");
        expect(!out.contains("\tadd a, 3"), "saved around stack-neutral call", out);
        System.out.println("AsmOptimizerDeadRegisterWritesTest: PASS");
    }
}
