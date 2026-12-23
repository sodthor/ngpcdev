import java.util.*;
import java.util.regex.*;

/** Upper-lane instruction selection, with explicit value and flag proofs. */
final class AsmOptimizerUpperWord {
    /** Unsigned fall-through of CP r16,C000h / JR C proves bit 14 set.
     * Fold RAM mirror mapping to one high-byte mask, without crossing labels. */
    static List<String> foldRangeMasks(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i + 3 < out.size(); i++) {
            Matcher cp = Pattern.compile("cp (wa|bc|de|hl|ix|iy|iz), (\\S+)")
                    .matcher(AsmPatterns.stripComment(out.get(i)));
            if (!cp.matches() || AsmOptimizer.parseAsmImmediate(cp.group(2)).orElse(-1) != 0xc000
                    || !AsmPatterns.stripComment(out.get(i+1)).matches("(?:jr|jrl|jp) c, [a-z_.$][\\w.$]*")) continue;
            String reg = cp.group(1);
            Matcher and = Pattern.compile("and " + reg + ", (\\S+)").matcher(AsmPatterns.stripComment(out.get(i+2)));
            String last = AsmPatterns.stripComment(out.get(i+3));
            Matcher or = Pattern.compile("or " + reg + ", (\\S+)").matcher(last);
            boolean sets = last.equals("set 14, " + reg)
                    || or.matches() && AsmOptimizer.parseAsmImmediate(or.group(1)).orElse(-1) == 0x4000;
            if (!and.matches() || AsmOptimizer.parseAsmImmediate(and.group(1)).orElse(-1) != 0x1fff
                    || !sets || !flagsDiscarded(out, i+3)) continue;
            String high = switch(reg) {case "wa" -> "w"; case "bc" -> "b"; case "de" -> "d";
                case "hl" -> "h"; default -> reg + "h";};
            String raw = out.get(i+2); int c=raw.indexOf(';');
            out.set(i+2, raw.substring(0,raw.length()-raw.stripLeading().length()) + "and " + high + ", 95"
                    + (c<0?"":" "+raw.substring(c)));
            raw = out.get(i+3); c=raw.indexOf(';');
            if(c<0)out.remove(i+3);
            else out.set(i+3,raw.substring(0,raw.length()-raw.stripLeading().length())+raw.substring(c));
        }
        return out;
    }

    static boolean flagsDiscarded(List<String> lines, int at) {
        if (flagsDiscardedLocally(lines, at)) return true;
        return !AsmOptimizerRuntime.RESTRICTED.get() && AsmOptimizer.flagsDeadAfterInstruction(lines, at);
    }
    private static boolean flagsDiscardedLocally(List<String> lines, int at) {
        // A restore discards current flags, but calls/branches/status reads are barriers.
        for (int i = at + 1; i < lines.size(); i++) {
            String c = AsmPatterns.stripComment(lines.get(i));
            if (c.isEmpty()) continue;
            if (c.equals("pop sr") || c.equals("pop f")) return true;
            if (c.matches("(?:cp[bw]?|add[bw]?|sub[bw]?|and|or|xor) .+")) return true;
            // Block moves do not read incoming flags (they update H/N/V only).
            // Continue to an actual flag overwrite/restore; do not treat them
            // as full flag kills themselves.
            if (c.matches("(?:ldi|ldd|ldir|lddr)w? \\([^()]+\\), \\([^()]+\\)")) continue;
            if (!c.matches("(?:ld[bw]?|lda|extz|exts|inc|dec|pushw?|pop) .+")
                    || c.matches(".*\\b(?:sr|f|rfp|af)\\b.*")) return false;
        }
        return false;
    }

    static List<String> select(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        Pattern arithmetic = Pattern.compile("(add|sub) (x(?:wa|bc|de|hl|ix|iy|iz)), ([^,\\s]+)");
        for (int i = 0; i < out.size(); i++) {
            Matcher m = arithmetic.matcher(AsmPatterns.stripComment(out.get(i)));
            if (!m.matches() || !flagsDiscarded(out, i)) continue;
            var imm = AsmOptimizer.parseAsmImmediate(m.group(3));
            if (imm.isEmpty() || imm.getAsLong() <= 0 || imm.getAsLong() > 0xffff0000L
                    || (imm.getAsLong() & 65535) != 0) continue;
            long upper = imm.getAsLong() >>> 16;
            String q = "q" + m.group(2).substring(1), replacement = null;
            boolean zero = false;
            if (i > 0) {
                String previous = AsmPatterns.stripComment(out.get(i - 1));
                zero = previous.equals("extz " + m.group(2));
                String prefix = "ld " + m.group(2) + ", ";
                if (previous.startsWith(prefix)) {
                    var value = AsmOptimizer.parseAsmImmediate(previous.substring(prefix.length()));
                    zero |= value.isPresent() && value.getAsLong() >= 0 && value.getAsLong() <= 65535;
                }
            }
            if (m.group(1).equals("add") && zero) replacement = "ld " + q + ", " + upper;
            else if (upper <= 8) replacement = (m.group(1).equals("add") ? "inc " : "dec ") + upper + ", " + q;
            if (replacement == null) continue;
            String raw = out.get(i); int c = raw.indexOf(';');
            out.set(i, raw.substring(0, raw.length() - raw.stripLeading().length()) + replacement
                    + (c < 0 ? "" : " " + raw.substring(c)));
        }
        return out;
    }
}
