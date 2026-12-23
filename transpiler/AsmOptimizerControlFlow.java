import java.util.*;
import java.util.regex.*;

/** Conservative control-flow cleanup shared by the LLVM and cc900 pipelines. */
final class AsmOptimizerControlFlow {
    private static final String SYMBOL = "[A-Za-z_.$][\\w.$]*";
    private static final Pattern LABEL = Pattern.compile(SYMBOL + ":");
    private static final Pattern CALL = Pattern.compile("call (" + SYMBOL + ")");
    // Deliberately omit conditional control flow, bank switches and opaque ops.
    private static final Set<String> ORDINARY = Set.of("ld", "lda", "ldb", "ldw",
            "add", "sub", "and", "or", "xor", "cp", "inc", "dec", "extz", "exts",
            "sla", "sll", "sra", "srl", "bit", "set", "res", "neg", "cpl", "ex",
            "mul", "muls", "div", "divs", "nop", "push", "pushw", "pop", "scc",
            "adc", "sbc", "rl", "rr", "rlc", "rrc", "call", "calr", "jr", "jrl", "jp", "ret", "reti",
            "cpb", "cpw", "addb", "addw", "subb", "subw", "andb", "andw", "orb", "orw", "xorb", "xorw",
            "incb", "incw", "decb", "decw", "ldir", "ldirw", "lddr", "lddrw");

    private static String code(String line) {
        return AsmPatterns.stripComment(line).replaceAll("\\s+", " ").replaceAll("\\s*,\\s*", ", ");
    }
    private static String op(String core) { return core.split(" ", 2)[0]; }
    private static String commentOnly(String raw) {
        int c = raw.indexOf(';');
        return c < 0 ? null : raw.substring(0, raw.length() - raw.stripLeading().length()) + raw.substring(c);
    }

    /** Only known straight-line leaf callees without stack/control-state access
     * are proved safe. No external helper ABI is guessed from its name. */
    private static boolean safeLeaf(List<String> lines, String target) {
        int start = -1;
        for (int i = 0; i < lines.size(); i++) if (code(lines.get(i)).equals(target + ":")) {
            if (start >= 0) return false;
            start = i;
        }
        if (start < 0) return false;
        for (int i = start + 1; i < lines.size(); i++) {
            String core = code(lines.get(i));
            if (core.isEmpty()) continue;
            if (core.equals("ret")) return true;
            String mnemonic = op(core);
            if (!ORDINARY.contains(mnemonic) || mnemonic.matches("push|pushw|pop|call|calr|jr|jrl|jp|reti")
                    || Pattern.compile("\\b(?:xsp|sp|sr|f|pc)\\b").matcher(core).find()
                    || Pattern.compile("\\b(?:[rq]?x?(?:wa|bc|de|hl)[0-3])\\b").matcher(core).find()) return false;
        }
        return false;
    }

    static List<String> foldTailCalls(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            Matcher call = CALL.matcher(code(out.get(i)));
            if (!call.matches()) continue;
            int ret = i + 1;
            while (ret < out.size() && code(out.get(ret)).isEmpty()) ret++;
            if (ret == out.size() || !code(out.get(ret)).equals("ret") || !safeLeaf(out, call.group(1))) continue;
            String raw = out.get(i);
            int c = raw.indexOf(';');
            out.set(i, raw.substring(0, raw.length() - raw.stripLeading().length())
                    + "jp " + call.group(1) + (c < 0 ? "" : " " + raw.substring(c)));
            String comment = commentOnly(out.get(ret));
            if (comment == null) out.remove(ret); else out.set(ret, comment);
        }
        return out;
    }

    static List<String> removeDeadInstructions(List<String> lines) {
        List<String> out = new ArrayList<>();
        boolean dead = false;
        for (String raw : lines) {
            String core = code(raw);
            if (core.isEmpty()) { out.add(raw); continue; }
            // Every label is an entry barrier: exports, computed targets and
            // references in separately assembled files may be invisible here.
            if (LABEL.matcher(core).matches() || !ORDINARY.contains(op(core))) {
                dead = false; out.add(raw); continue;
            }
            if (dead) {
                String comment = commentOnly(raw);
                if (comment != null) out.add(comment);
                continue;
            }
            out.add(raw);
            dead = core.equals("ret") || core.equals("reti") || core.matches("(?:jp|jr|jrl) " + SYMBOL);
        }
        return out;
    }
}
