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
