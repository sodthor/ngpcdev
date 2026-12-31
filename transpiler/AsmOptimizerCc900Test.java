import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Tests for the cc900 dialect bridge (AsmOptimizerCc900).
 *
 *   java AsmOptimizerCc900Test                           fixtures only
 *   java AsmOptimizerCc900Test --dump in.asm base opt    write the translated input without passes and the
 *                                                        result of the default passes, for `diff base opt`
 */
public final class AsmOptimizerCc900Test {
    private static final String HEAD =
        "\tmodule m_c\n" +
        "f_code section code large align=1,1\n" +
        "\tpublic _f\n";

    private static List<String> asm(String body) {
        return new ArrayList<>(Arrays.asList((HEAD + body).split("\n")));
    }

    private static List<String> run(List<String> in, Set<String> passes) {
        return AsmOptimizerCc900.transform(in, passes, false).lines();
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static String join(List<String> l) { return String.join("\n", l); }

    public static void main(String[] args) throws Exception {
        if (args.length == 4 && args[0].equals("--dump")) { dump(args[1], args[2], args[3]); return; }

        // 1. Identity: untouched code keeps encoding-relevant spelling (sll stays sll, sla stays sla).
        String body =
            "_f:\n" +
            "\tld\tA,(XSP+0x4)\n" +
            "\tcp\tA,0x2\n" +
            "\tj\teq,L8\n" +
            "\tsll\t0x2,WA\n" +
            "\tsla\t0x2,BC\n" +
            "\tlda\tXBC,XBC+0x800\n" +
            "\tcal\t_Other\n" +
            "L8:  ;1 \n" +
            "\tret\tne\n" +
            "\tret\n";
        String out = join(run(asm(body), Set.of()));
        check(out.contains("\tsll\t2,WA"), "sll preserved: " + out);
        check(out.contains("\tsla\t2,BC"), "sla preserved: " + out);
        check(out.contains("\tcal\t_Other"), "case-sensitive symbol preserved: " + out);
        check(out.contains("\tj\tz,L8"), "conditional jump: " + out);
        check(out.contains("\tret\tnz"), "conditional return (ne is spelled nz, same encoding): " + out);
        check(out.contains("\tlda\tXBC,XBC+2048"), "lda expression: " + out);

        // 2. foldByteLoadsToHighLanes: stack byte and register byte sources are folded.
        String fold =
            "_f:\n" +
            "\tld\tA,(XSP+0x24)\n" +
            "\textz\tWA\n" +
            "\tsll\t0x8,WA\n" +
            "\tor\tWA,BC\n" +
            "\tld\t(XIY),WA\n" +
            "\tret\n";
        out = join(run(asm(fold), AsmOptimizerCc900.DEFAULT_PASSES));
        check(out.contains("\tld\tW,(XSP+36)\n\tld\tA,0\n\tor\tWA,BC"), "high-lane fold: " + out);
        check(!out.contains("sll") && !out.contains("extz"), "shift removed: " + out);

        // 3. The same fold applies inside a function using q-lane registers (second step) ...
        String qfold =
            "_f:\n" +
            "\tld\tQA,A\n" +
            "\tld\tA,H\n" +
            "\textz\tWA\n" +
            "\tsll\t0x8,WA\n" +
            "\tor\tWA,DE\n" +
            "\tld\tE,QA\n" +
            "\tret\n";
        out = join(run(asm(qfold), AsmOptimizerCc900.DEFAULT_PASSES));
        check(out.contains("\tld\tW,H\n\tld\tA,0\n\tor\tWA,DE"), "fold next to q-lanes: " + out);
        check(out.contains("\tld\tQA,A") && out.contains("\tld\tE,QA"), "q-lane accesses kept: " + out);
        //    ... but a q-lane source or flags still live afterwards block it.
        String qsrc = qfold.replace("\tld\tA,H\n", "\tld\tA,QE\n");
        check(join(run(asm(qsrc), AsmOptimizerCc900.DEFAULT_PASSES)).contains("sll"), "q-lane source must not fold");
        String liveFlags = fold.replace("\tor\tWA,BC\n", "\tld\tBC,WA\n\tj\teq,L9\nL9:\n");
        check(join(run(asm(liveFlags), AsmOptimizerCc900.DEFAULT_PASSES)).contains("sll"), "live flags must not fold");

        // 4. Functions the translator does not model are kept verbatim, byte for byte, in order.
        String verbatim =
            "_f:\n" +
            "\tld\tA,0x1\n" +
            "\tret\n" +
            "\tpublic _g\n" +
            "_g:\n" +
            " ldf 3\n" +
            " ld rw3,5\n" +
            "\tret\n" +
            "\tpublic _h\n" +
            "_h:\n" +
            "f_const section romdata large align=2,2\n" +
            "S1:\n" +
            "\tdb 1,2,3\n" +
            "f_code section code large align=1,1\n" +
            "\tld\tIX,S1\n" +
            "\treti\n";
        var in = asm(verbatim);
        var res = AsmOptimizerCc900.transform(in, AsmOptimizerCc900.DEFAULT_PASSES, false);
        check(res.opaque().containsKey("_g") && res.opaque().containsKey("_h"), "opaque functions: " + res.opaque());
        List<String> tail = in.subList(in.indexOf("\tpublic _g"), in.size());
        check(res.lines().subList(res.lines().indexOf("\tpublic _g"), res.lines().size()).equals(tail), "verbatim tail");

        // 5. Passes without a soundness argument for cc900 are refused.
        try {
            run(asm(body), Set.of("shortenLocalCalls"));
            check(false, "shortenLocalCalls must be rejected");
        } catch (IllegalArgumentException expected) { }
        try {
            run(asm(body), Set.of("noSuchPass"));
            check(false, "unknown pass must be rejected");
        } catch (IllegalArgumentException expected) { }

        // 6. Output is stable: a second run changes nothing.
        String once = join(run(asm(fold), AsmOptimizerCc900.DEFAULT_PASSES));
        check(once.equals(join(run(Arrays.asList(once.split("\n")), AsmOptimizerCc900.DEFAULT_PASSES))), "idempotent");

        // 7. Additional default passes: redundant reload, direct load copy, push imm, computed copy, add->dec, merge imm.
        String extra =
            "_f:\n" +
            "\tlda\tXWA,_Other\n" +
            "\tld\t(0x6fb8),XWA\n" +
            "\tlda\tXWA,_Other\n" +
            "\tld\t(0x6fbc),XWA\n" +
            "\tld\tA,(XSP+0x8)\n" +
            "\tld\tC,A\n" +
            "\textz\tBC\n" +
            "\tld\tA,(XSP+0xa)\n" +
            "\tadd\tA,0xff\n" +
            "\tcp\tA,0x0\n" +
            "\tld\tWA,0x9b\n" +
            "\tpush\tWA\n" +
            "\tcal\t_Other\n" +
            "\tinc\t0x2,XSP\n" +
            "\tadd\tXWA,0x10\n" +
            "\tadd\tXWA,0xa000\n" +
            "\tadd\tXWA,XBC\n" +
            "\tret\n";
        String exOut = join(run(asm(extra), AsmOptimizerCc900.DEFAULT_PASSES));
        check(exOut.indexOf("\tlda\tXWA,_Other") == exOut.lastIndexOf("\tlda\tXWA,_Other"), "redundant reload dropped: " + exOut);
        check(exOut.contains("\tld\tC,(XSP+8)"), "direct load copy folded: " + exOut);
        check(exOut.contains("\tdec\t1,A"), "add 255 -> dec 1: " + exOut);
        check(exOut.contains("\tpushw\t155"), "push imm folded: " + exOut);
        check(exOut.contains("\tadd\tXWA,40976"), "consecutive imm adds merged: " + exOut);

        // 8. Safety: conditional calls (cal cc,target), runtime helpers (cal C9H_*), QIZH aliasing, and sized auto-inc (XHL+:2).
        String safety =
            "_f:\n" +
            "\tcp\tA,0x0\n" +
            "\tcal\teq,_Other\n" +
            "\tcal\tc,_Other\n" +
            "\tld\tWA,0x5\n" +
            "\tpush\tWA\n" +
            "\tcal\tC9H_mullu\n" +
            "\tld\tXIZ,0x123456\n" +
            "\tld\tQIZH,A\n" +
            "\tld\t(0x5000),XIZ\n" +
            "\tld\tXIZ,0x123456\n" +
            "\tld\tXHL,0x4000\n" +
            "\tld\t(XHL+:2),WA\n" +
            "\tld\tXHL,0x4000\n" +
            "\tret\n";
        String safeOut = join(run(asm(safety), AsmOptimizerCc900.DEFAULT_PASSES));
        check(safeOut.contains("\tcal\tz,_Other") && safeOut.contains("\tcal\tc,_Other"), "conditional call preserved: " + safeOut);
        check(safeOut.contains("\tld\tWA,5\n\tpush\tWA\n\tcal\tC9H_mullu"), "WA kept before register-arg helper: " + safeOut);
        check(safeOut.indexOf("\tld\tXIZ,1193046") != safeOut.lastIndexOf("\tld\tXIZ,1193046"), "QIZH invalidates XIZ reload: " + safeOut);
        check(safeOut.indexOf("\tld\tXHL,16384") != safeOut.lastIndexOf("\tld\tXHL,16384"), "(XHL+:2) invalidates XHL reload: " + safeOut);

        // 9. Newly enabled bank-0 passes on cc900: Q-lane forwarding, known-zero-ext removal,
        //    stack-store forwarding, dead-copy forwarding, memory RMW, and jump-to-bare-ret.
        String bank0New =
            "_f:\n" +
            "\tld\tA,(XSP+0x12)\n" +
            "\tld\tQIZH,A\n" +
            "\tcp\tQIZH,0x0\n" +
            "\tj\teq,L31\n" +
            "\textz\tWA\n" +
            "\tld\tA,(XSP+0x10)\n" +
            "\textz\tWA\n" +
            "\tld\t(XSP+0x8),WA\n" +
            "\tpush\tWA\n" +
            "\tld\tDE,(_map_y)\n" +
            "\tld\tA,E\n" +
            "\tld\t(XSP+0x6),A\n" +
            "\tld\tA,0x0\n" +
            "\tld\tBC,(_moving)\n" +
            "\tinc\t1,BC\n" +
            "\tld\t(_moving),BC\n" +
            "\tld\tBC,0x0\n" +
            "\tcp\tBC,0x0\n" +
            "\tj\tL31\n" +
            "L31:\n" +
            "\tret\n";
        String b0Out = join(run(asm(bank0New), AsmOptimizerCc900.DEFAULT_PASSES));
        check(b0Out.contains("\tcp\tA,0"), "QIZH forwarded to ordinary A in cp: " + b0Out);
        check(b0Out.indexOf("\textz\tWA") == b0Out.lastIndexOf("\textz\tWA"), "redundant extz WA dropped: " + b0Out);
        check(b0Out.contains("\tld\t(XSP+6),E"), "dead copy forwarded into store: " + b0Out);
        check(b0Out.contains("\tincw\t1,(_moving)"), "memory ALU RMW folded: " + b0Out);
        check(b0Out.indexOf("\tret") != b0Out.lastIndexOf("\tret"), "jump to bare ret folded: " + b0Out);
        // Safety: partial-module guard prevents closed-world return-lane elimination on public cc900 functions.
        String partialGuard =
            "_callee:\n" +
            "\tld\tXHL,0x1\n" +
            "\tret\n" +
            "_only_local_caller:\n" +
            "\tcal\t_callee\n" +
            "\tld\tXHL,0x0\n" +
            "\tret\n";
        String pgOut = join(run(asm(partialGuard), AsmOptimizerCc900.DEFAULT_PASSES));
        check(pgOut.contains("\tld\tXHL,1"), "partial-module guard preserves upper lanes at ret: " + pgOut);

        // 10. promoteCc900StackSlots: zero-cost already-saved QIZ, local 8/16/32-bit stack-slot
        //     promotion & 4-byte packing into XWA1, read-only incoming-arg preloading & remaining
        //     arg shift, escaped-frame (`lda XWA, XSP+N`) protection, and live-flag `incw` guard.
        String stackPromo =
            "_hotloop:\n" +
            "\tlda\tXSP,XSP-0x10\n" +
            "\tpush\tXIZ\n" +
            "\tld\tQIZL,0x0\n" +
            "\tldb\t(XSP+0x4),0x0\n" +
            "\tldb\t(XSP+0x5),0x1\n" +
            "\tldw\t(XSP+0x6),0x100\n" +
            "\tlda\tXWA,XSP+0xc\n" +
            "\tldb\t(XWA),0x7\n" +
            "\tldb\t(XSP+0xc),0x2\n" +
            "L1:\n" +
            "\tld\tA,(XSP+0x4)\n" +
            "\tadd\tA,(XSP+0x5)\n" +
            "\tadd\tA,QIZL\n" +
            "\textz\tWA\n" +
            "\tadd\tWA,(XSP+0x6)\n" +
            "\tpush\tWA\n" +
            "\tcal\t_Other\n" +
            "\tinc\t0x2,XSP\n" +
            "\tld\tXWA,(XSP+0x18)\n" +
            "\tld\tBC,(XWA)\n" +
            "\tld\tXWA,(XSP+0x18)\n" +
            "\tadd\tBC,(XWA)\n" +
            "\tld\tXWA,(XSP+0x18)\n" +
            "\tadd\tBC,(XWA)\n" +
            "\tld\tXWA,(XSP+0x18)\n" +
            "\tadd\tBC,(XWA)\n" +
            "\tld\tXWA,(XSP+0x18)\n" +
            "\tadd\tBC,(XWA)\n" +
            "\tadd\tBC,(XSP+0x1c)\n" +
            "\tld\t(XWA),BC\n" +
            "\tincb\t0x1,(XSP+0x4)\n" +
            "\tincb\t0x1,(XSP+0x5)\n" +
            "\tincw\t0x1,(XSP+0x6)\n" +
            "\tcpb\t(XSP+0x4),0x10\n" +
            "\tj\tult,L1\n" +
            "\tld\tL,(XSP+0xc)\n" +
            "\tpop\tXIZ\n" +
            "\tlda\tXSP,XSP+0x10\n" +
            "\tret\n";
        String spOut = join(run(asm(stackPromo), Set.of("promoteCc900StackSlots")));
        check(spOut.contains("\tpush\tXWA1"), "packs local slots into XWA1: " + spOut);
        check(spOut.contains("\tpop\tXWA1"), "restores XWA1 before ret: " + spOut);
        check(spOut.contains("\tinc\t1,RA1") || spOut.contains("\tinc\t1,QA1"), "8-bit local counter promoted: " + spOut);
        check(spOut.contains("\tinc\t1,RWA1") || spOut.contains("\tinc\t1,QWA1"), "16-bit local counter promoted (flags dead): " + spOut);
        check(spOut.contains("\tpush\tXBC1") && spOut.contains("\tld\tXBC1,XWA"), "read-only 32-bit incoming arg preloaded into XBC1: " + spOut);
        check(spOut.contains("\tldb\t(XSP+12),2") && spOut.contains("\tld\tL,(XSP+12)"), "escaped local slot untouched: " + spOut);
        check(spOut.contains("\tlda\tXWA,XSP+12"), "local lda displacement unchanged: " + spOut);
        // Incoming arg at +0x1c (28) must be shifted by pushed bank bytes (+8 -> 36)!
        check(spOut.contains("(XSP+36)") && !spOut.contains("(XSP+28)"), "non-promoted incoming arg shifted by +8: " + spOut);
        // Zero-cost already-saved QIZ host when QIZ is untouched in body.
        String freeQiz =
            "_free_qiz:\n" +
            "\tdec\t4,XSP\n" +
            "\tpush\tXIZ\n" +
            "\tldb\t(XSP+0x4),0x0\n" +
            "L1:\n" +
            "\tld\tA,(XSP+0x4)\n" +
            "\tincb\t0x1,(XSP+0x4)\n" +
            "\tcpb\t(XSP+0x4),0x8\n" +
            "\tj\tult,L1\n" +
            "\tpop\tXIZ\n" +
            "\tinc\t4,XSP\n" +
            "\tret\n";
        String qzOut = join(run(asm(freeQiz), Set.of("promoteCc900StackSlots")));
        check(qzOut.contains("\tinc\t1,QIZL") && !qzOut.contains("RWA1"), "uses zero-cost already-saved QIZL: " + qzOut);
        // Safety: incw whose flags ARE read by a following conditional branch must NOT be promoted to inc r16.
        String incwFlags =
            "_incw_flag_live:\n" +
            "\tdec\t4,XSP\n" +
            "\tldw\t(XSP+0x0),0x0\n" +
            "L1:\n" +
            "\tld\tWA,(XSP+0x0)\n" +
            "\tadd\tWA,(XSP+0x0)\n" +
            "\tincw\t0x1,(XSP+0x0)\n" +
            "\tj\tne,L1\n" +
            "\tinc\t4,XSP\n" +
            "\tret\n";
        String ifOut = join(run(asm(incwFlags), Set.of("promoteCc900StackSlots")));
        check(ifOut.contains("\tincw\t1,(XSP+0)") || ifOut.contains("\tincw\t1,(XSP)"), "live-flag incw not promoted: " + ifOut);

        // Register parameters: a static callee seen only through direct calls takes its byte argument in a lane.
        String regCaller =
            "_f:\n" +
            "\tld\tA,0x5\n" +
            "\textz\tWA\n" +
            "\tpush\tWA\n" +
            "\tcal\t_g\n" +
            "\tinc\t0x2,XSP\n" +
            "\tld\tA,0x7\n" +
            "\textz\tWA\n" +
            "\tpush\tWA\n" +
            "\tcal\t_g\n" +
            "\tinc\t0x2,XSP\n" +
            "\tret\n";
        String regCallee =
            "_g:\n" +
            "\tld\tA,(XSP+0x4)\n" +
            "\tld\t(_v),A\n" +
            "\tret\n";
        Set<String> regPass = Set.of("passRegisterParameters");
        String rpOut = join(run(asm(regCaller + regCallee), regPass));
        check(rpOut.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS), "static callee converted: " + rpOut);
        check(!rpOut.contains("XSP+") && !rpOut.contains("push"), "stack argument traffic removed: " + rpOut);
        check(rpOut.equals(join(run(Arrays.asList(rpOut.split("\n")), regPass))), "register parameters idempotent");
        String exported = join(run(asm(regCaller + "\tpublic _g\n" + regCallee), regPass));
        check(!exported.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS) && exported.contains("(XSP+4)"),
            "public callee keeps the stack ABI: " + exported);
        String nested = join(run(asm(regCaller + regCallee.replace("\tld\tA,(XSP+0x4)\n", "\tcal\t_h\n\tld\tA,(XSP+0x4)\n")), regPass));
        check(!nested.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS), "argument read after a call stays on the stack: " + nested);
        String referenced = join(run(asm(regCaller + regCallee + "f_data section data large align=1,1\n\tdl\t_g\n"), regPass));
        check(!referenced.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS), "address-taken callee keeps the stack ABI: " + referenced);
        String live = join(run(asm(regCaller.replace("\tinc\t0x2,XSP\n\tret\n", "\tinc\t0x2,XSP\n\tld\t(_w),XWA\n\tld\t(_x),XBC\n"
            + "\tld\t(_y),XDE\n\tld\t(_z),XHL\n\tret\n") + regCallee), regPass));
        check(!live.contains(AsmOptimizerRegisterParameters.REGISTER_ARGS), "no lane is dead after the last call: " + live);

        // Small static functions: a branching single-site callee is copied in place, its stack
        // argument read below the vanished return address and every ret routed to one exit label.
        String inlCaller =
            "_f:\n" +
            "\tld\tWA,(_a)\n" +
            "\tpush\tWA\n" +
            "\tcal\t_k\n" +
            "\tinc\t0x2,XSP\n" +
            "\tld\t(_r),L\n" +
            "\tret\n";
        String inlCallee =
            "_k:\n" +
            "\tld\tL,0x0\n" +
            "\tld\tWA,(XSP+0x4)\n" +
            "\tcp\tWA,0x3\n" +
            "\tret\tz\n" +
            "\tj\tult,L1\n" +
            "\tld\tL,0x2\n" +
            "\tret\n" +
            "L1:\n" +
            "\tld\tL,0x1\n" +
            "\tret\n";
        Set<String> inlPass = Set.of("inlineSmallFunctions[cc900]");
        String inlOut = join(run(asm(inlCaller + inlCallee), inlPass));
        check(!inlOut.contains("_k:") && !inlOut.contains("cal") && inlOut.contains("\tld\tWA,(XSP"), "static callee inlined: " + inlOut);
        check(inlOut.matches("(?s).*\tj\tz,(LB_\\w+)\n.*\n\\1:\n\tinc\t2,XSP\n.*"), "ret z jumps to the copy's exit: " + inlOut);
        check(!inlOut.contains("\tret\n\tinc") && inlOut.indexOf("\tret") == inlOut.lastIndexOf("\tret"), "only the caller returns: " + inlOut);
        String inlPublic = join(run(asm(inlCaller + "\tpublic _k\n" + inlCallee), inlPass));
        check(inlPublic.contains("_k:") && inlPublic.contains("cal"), "public callee not inlined: " + inlPublic);
        String inlRet = join(run(asm(inlCaller + inlCallee.replace("(XSP+0x4)", "(XSP+0x2)")), inlPass));
        check(inlRet.contains("_k:"), "callee reading its return address not inlined: " + inlRet);

        System.out.println("AsmOptimizerCc900Test: PASS");
    }

    private static void dump(String path, String baseOut, String optOut) throws Exception {
        String text = new String(Files.readAllBytes(Path.of(path)), StandardCharsets.ISO_8859_1);
        String eol = text.contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = new ArrayList<>(Arrays.asList(text.split("\r?\n")));
        var base = AsmOptimizerCc900.transformOnce(lines, Set.of(), true, false).lines();
        var opt = AsmOptimizerCc900.transform(lines, AsmOptimizerCc900.DEFAULT_PASSES, false).lines();
        // Re-translate the baseline once more so both sides carry the same normalization.
        base = AsmOptimizerCc900.transformOnce(base, Set.of(), true, false).lines();
        Files.write(Path.of(baseOut), (String.join(eol, base) + eol).getBytes(StandardCharsets.ISO_8859_1));
        Files.write(Path.of(optOut), (String.join(eol, opt) + eol).getBytes(StandardCharsets.ISO_8859_1));
    }
}
