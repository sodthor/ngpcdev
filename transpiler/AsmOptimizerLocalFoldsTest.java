import java.nio.file.*;
import java.util.*;
import java.util.function.UnaryOperator;

/** Store forwarding, separated/loaded compare operands, packed byte lanes,
 * displacement folding and loop back-edge rotation: shape checks with hazards,
 * then machine execution of every rewrite against its input. */
public final class AsmOptimizerLocalFoldsTest {
    private static int checks;
    private static void require(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }
    private static List<String> fn(String... body) {
        var lines = new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_o4 equ 04004h", "_o5 equ 04005h", "_o6 equ 04006h",
            "_o8 equ 04008h", "_probe:", "\tpush bc", "\tpush xde", "\tadd xsp, -12"));
        lines.addAll(Arrays.asList(body));
        lines.addAll(List.of("\tld xhl, 0", "\tld xde, 0", "\txor a, a", "\tadd xsp, 12", "\tpop xde", "\tpop bc", "\tret"));
        return lines;
    }
    private static void same(String name, UnaryOperator<List<String>> pass, List<String> input) {
        require(pass.apply(input).equals(input), name + " must not change:\n" + String.join("\n", pass.apply(input)));
    }
    private static final List<String[]> machine = new ArrayList<>();
    private static void record(String name, List<String> before, List<String> after) {
        machine.add(new String[]{name, String.join("\n", before), String.join("\n", after)});
    }
    public static void main(String[] args) throws Exception {
        storeForwarding();
        compares();
        packedLanes();
        displacements();
        rotation();
        if (args.length == 0 || args[0].equals("--assemble")) assembled();
        System.out.println("AsmOptimizerLocalFoldsTest: PASS (" + checks + " checks)");
    }
    private static void storeForwarding() {
        UnaryOperator<List<String>> pass = AsmPatterns::forwardStackStoresToFreeRegisters;
        var base = fn("\tld wa, bc", "\tld (xsp+2), wa", "\tadd wa, 3", "\tld (_o4), wa",
            "\tld bc, (xsp+2)", "\tld (_o6), bc");
        var out = pass.apply(base);
        require(out.contains("\tld bc, wa") && !out.contains("\tld bc, (xsp+2)"), "forward to free register: " + out);
        require(out.indexOf("\tld bc, wa") == out.indexOf("\tld (xsp+2), wa") + 1, "copy at the store");
        require(pass.apply(out).equals(out), "idempotent");
        record("forward-free", base, out);
        var same = fn("\tld wa, bc", "\tld (xsp+2), wa", "\tcp wa, 5", "\tjr Z, .Lskip",
            "\tld wa, (xsp+2)", "\tadd wa, 1", ".Lskip:", "\tld (_o4), wa");
        var sameOut = pass.apply(same);
        require(Collections.frequency(sameOut, "\tld wa, (xsp+2)") == 0, "same-register reload across conditional branch");
        record("forward-same", same, sameOut);
        for (String hazard : List.of("\tld c, 1", "\tld (xhl+0), a", "\tld (xsp+3), a", "\tcall _opaque", "\tpush wa", ".Lmid:", "\tld xsp, xhl")) {
            var blocked = new ArrayList<>(base); blocked.add(blocked.indexOf("\tld bc, (xsp+2)"), hazard);
            same("forward hazard " + hazard, pass, blocked);
        }
        var branched = new ArrayList<>(base); branched.add(branched.indexOf("\tld bc, (xsp+2)"), "\tjr Z, .Lout");
        branched.add(branched.indexOf("\tld xhl, 0"), ".Lout:");
        same("different register across branch", pass, branched);
        var escaped = new ArrayList<>(base); escaped.add(escaped.indexOf("\tadd xsp, -12") + 1, "\tlda xhl, (xsp+2)");
        same("escaped frame", pass, escaped);
    }
    private static void compares() {
        UnaryOperator<List<String>> pass = AsmPatterns::foldDirectAndSwappedCompares;
        String[] seed = {"\tld wa, bc", "\tsrl 3, wa", "\tld (xsp+2), wa", "\tld wa, bc", "\tand wa, 0f0h", "\tld (xsp+6), wa"};
        var separated = fn(concat(seed, "\tld hl, (xsp+2)", "\tld wa, (xsp+6)", "\tcp wa, hl",
            "\tjr ULE, .Lno", "\tld (_o4), wa", ".Lno:", "\tld hl, 0"));
        var sepOut = pass.apply(separated);
        require(sepOut.contains("\tcp wa, (xsp+2)") && !sepOut.contains("\tld hl, (xsp+2)"), "separated right operand: " + sepOut);
        record("cmp-separated", separated, sepOut);
        var liveHl = new ArrayList<>(separated); liveHl.set(liveHl.indexOf("\tld hl, 0"), "\tld (_o6), hl");
        same("live right operand", pass, liveHl);
        var written = new ArrayList<>(separated); written.add(written.indexOf("\tld wa, (xsp+6)"), "\tld (xsp+2), bc");
        require(!pass.apply(written).contains("\tcp wa, (xsp+2)"), "right source rewritten");
        var loaded = fn(concat(seed, "\tld hl, bc", "\tsrl 2, hl", "\tld wa, (xsp+6)", "\tcp wa, hl", "\tjr ULE, .Lno",
            "\tld (_o4), hl", ".Lno:", "\tld wa, 0"));
        var loadOut = pass.apply(loaded);
        require(loadOut.contains("\tcp hl, (xsp+6)") && loadOut.contains("\tjr UGE, .Lno"), "loaded left operand: " + loadOut);
        record("cmp-loaded", loaded, loadOut);
        var liveWa = new ArrayList<>(loaded); liveWa.set(liveWa.indexOf("\tld (_o4), hl"), "\tld (_o4), wa");
        require(!pass.apply(liveWa).contains("\tcp hl, (xsp+6)"), "live loaded left");
        var flagUse = new ArrayList<>(loaded); flagUse.add(flagUse.indexOf(".Lno:") + 1, "\tscc C, a");
        flagUse.add(flagUse.indexOf("\tscc C, a") + 1, "\tld (_o8), a");
        require(!pass.apply(flagUse).contains("\tcp hl, (xsp+6)"), "flags observed after branch");
    }
    private static String[] concat(String[] head, String... tail) {
        var all = new ArrayList<>(Arrays.asList(head)); all.addAll(Arrays.asList(tail));
        return all.toArray(new String[0]);
    }
    private static void packedLanes() {
        UnaryOperator<List<String>> pass = AsmPatterns::foldPackedByteLaneLoads;
        var stack = fn("\tld wa, bc", "\tld (xsp+2), wa", "\tld wa, de", "\tadd wa, 0123h", "\tld (xsp+6), wa",
            "\tld wa, (xsp+2)", "\tld h, a", "\tld wa, (xsp+6)", "\tld w, h", "\tld (_o4), wa");
        var stackOut = pass.apply(stack);
        require(stackOut.contains("\tld w, (xsp+2)") && stackOut.contains("\tld a, (xsp+6)") && !stackOut.contains("\tld w, h"),
            "stack lanes: " + stackOut);
        record("pack-stack", stack, stackOut);
        var reg = fn("\tld wa, de", "\tld (xsp+6), wa", "\tld wa, bc", "\tld h, a", "\tld wa, (xsp+6)", "\tld w, h", "\tld (_o4), wa");
        var regOut = pass.apply(reg);
        require(regOut.contains("\tld w, a") && regOut.contains("\tld a, (xsp+6)"), "register high lane: " + regOut);
        record("pack-reg", reg, regOut);
        var liveH = new ArrayList<>(stack); liveH.add(liveH.indexOf("\tld (_o4), wa") + 1, "\tld (_o6), h");
        same("live H", pass, liveH);
        var mmio = new ArrayList<>(stack); mmio.set(mmio.indexOf("\tld wa, (xsp+6)"), "\tld wa, (08000h)");
        same("MMIO word read keeps its width", pass, mmio);
    }
    private static void displacements() {
        UnaryOperator<List<String>> pass = AsmPatterns::foldImmediateAddIntoDisplacement;
        var add = fn("\tld xhl, 04010h", "\tadd xhl, 2", "\tld a, (xhl+1)", "\tld (_o4), a");
        var addOut = pass.apply(add);
        require(addOut.contains("\tld a, (xhl+3)") && !addOut.contains("\tadd xhl, 2"), "add folded: " + addOut);
        record("disp-add", add, addOut);
        var inc = fn("\tld xhl, 04010h", "\tinc 3, xhl", "\tld xhl, (xhl)", "\tld (_o4), xhl");
        var incOut = pass.apply(inc);
        require(incOut.contains("\tld xhl, (xhl+3)"), "overwriting load folded: " + incOut);
        record("disp-inc", inc, incOut);
        var dec = fn("\tld xix, 04010h", "\tdec 4, xix", "\tld (xix+6), bc", "\tld xix, 0");
        var decOut = pass.apply(dec);
        require(decOut.contains("\tld (xix+2), bc"), "dec folded into store: " + decOut);
        record("disp-dec", dec, decOut);
        var live = new ArrayList<>(add); live.add(live.indexOf("\tld (_o4), a") + 1, "\tld (_o8), xhl");
        same("pointer live after access", pass, live);
        var flags = fn("\tld xhl, 04010h", "\tadd xhl, 2", "\tld a, (xhl)", "\tscc C, b", "\tld (_o4), a", "\tld (_o5), b");
        same("add flags observed", pass, flags);
        var twoUses = fn("\tld xhl, 04010h", "\tinc 1, xhl", "\tld hl, (xhl)", "\tld (_o4), hl");
        same("partial overwrite reads pointer", pass, twoUses);
    }
    private static void rotation() {
        UnaryOperator<List<String>> pass = AsmOptimizer::rotateLoopBackedges;
        var loop = fn("\tld b, 0", "\tld c, 5", ".Lhead:", "\tinc 1, b", "\tcp b, c", "\tjr NC, .Lexit", "\tjr .Lhead",
            "\tld b, 99", ".Lexit:", "\tld (_o4), b");
        var out = pass.apply(loop);
        require(out.contains("\tjrl c, .Lhead") && out.contains("\tjrl .Lexit"), "back edge rotated: " + out);
        record("rotate", loop, out);
        var forward = fn("\tld b, 0", "\tcp b, 1", "\tjr NC, .Lexit", "\tjr .Lnext", "\tld b, 9", ".Lnext:", "\tld b, 3", ".Lexit:", "\tld (_o4), b");
        same("forward unconditional jump", pass, forward);
        var fallthrough = fn(".Lhead:", "\tinc 1, b", "\tcp b, 5", "\tjr NC, .Lexit", "\tjr .Lhead", ".Lexit:", "\tld (_o4), b");
        same("exit already falls through", pass, fallthrough);
    }
    private static void assembled() throws Exception {
        Path dir = Files.createTempDirectory("local-folds-");
        int executions = 0;
        for (String[] m : machine) {
            var before = new ArrayList<>(List.of(m[1].split("\n")));
            var after = new ArrayList<>(List.of(m[2].split("\n")));
            before.removeIf(s -> s.startsWith(";")); after.removeIf(s -> s.startsWith(";"));
            byte[] a = AsmOptimizerOldIndexTest.assemble(dir, m[0] + "-before", before);
            byte[] b = AsmOptimizerOldIndexTest.assemble(dir, m[0] + "-after", after);
            for (int value : new int[]{0, 1, 2, 5, 0x7f, 0x80, 0xff, 0x1234, 0xfffe, 0x7fffffff, -1})
                for (int flags : new int[]{0, 1, 0x40, 0xff}) {
                    var x = AsmOptimizerAddressSchedulingTest.execute(a, value, flags);
                    var y = AsmOptimizerAddressSchedulingTest.execute(b, value, flags);
                    require(x.state().equals(y.state()), m[0] + " state mismatch value=" + value + " flags=" + flags);
                    require(y.cycles() <= x.cycles(), m[0] + " slower: " + x.cycles() + " -> " + y.cycles());
                    executions += 2;
                }
        }
        System.out.println("AsmOptimizerLocalFoldsTest machine: " + executions + " executions");
    }
}
