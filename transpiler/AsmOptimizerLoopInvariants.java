import java.util.*;
import java.util.regex.*;

/**
 * Loop-invariant table addresses in alternate-bank registers (LLVM pipeline).
 *
 * Inside counted loops the backend re-materializes table addresses with
 * {@code lda xR, _sym} on every iteration. When a function has spare alternate-bank
 * registers, the address is loaded once at entry ({@code ld xhl1, _sym}) and the loop
 * copies it instead ({@code ld xR, xhl1}, one byte shorter). The registers are callee-saved,
 * so the function saves them with its other registers; calls inside the loop preserve them.
 *
 * Deliberately narrow: only functions whose prologue is a push run (plus an optional local
 * frame), whose every exit is a plain {@code ret} behind the mirrored pops, and whose stack
 * references stay inside the local frame (no stack arguments), so one more save shifts nothing.
 */
final class AsmOptimizerLoopInvariants {
    private AsmOptimizerLoopInvariants() {}

    private static final Pattern GLOBAL = Pattern.compile("(_[\\w.$]+):\\s*(?:;.*)?");
    private static final Pattern LOCAL = Pattern.compile("(\\.[\\w.$]+):\\s*(?:;.*)?");
    private static final Pattern LDA_SYM = Pattern.compile("\\tlda (x(?:wa|bc|de|hl|ix|iy|iz)), (_[\\w.$]+(?:[+-]\\d+)?)\\s*");
    private static final Pattern BACK = Pattern.compile("\\t(?:jrl?|jp) (?:\\w+, )?(\\.[\\w.$]+)\\s*");
    private static final Pattern DJNZ = Pattern.compile("\\tdjnz (?:\\w+, )?(\\.[\\w.$]+)\\s*");
    private static final Pattern CP_IMM = Pattern.compile("\\tcp (?:x?\\w+), (0[0-9a-fA-F]*h|\\d+)\\s*");
    private static final Pattern XSP_REF = Pattern.compile("\\bxsp\\b(?:\\s*\\+\\s*(\\d+))?");
    private static final Pattern FRAME = Pattern.compile("\\t(?:dec (\\d+), xsp|lda xsp, xsp-(\\d+)|add xsp, -(\\d+))\\s*(?:;.*)?");
    private static final String[] BANK = {"xhl1", "xhl2", "xwa2", "xde2", "xbc2", "xwa1", "xde1", "xbc1"};
    private static final int MIN_TRIPS = Integer.getInteger("ngpc.hoistMinTrips", 8);
    /** Assumed trips of a loop without a recognizable constant bound (0 = ignore such loops). */
    private static final int UNCOUNTED_TRIPS = Integer.getInteger("ngpc.hoistUncountedTrips", 0);

    static List<String> fold(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        for (int start = 0; start < out.size(); start++) {
            if (!GLOBAL.matcher(out.get(start)).matches()) continue;
            int end = start + 1;
            while (end < out.size() && !GLOBAL.matcher(out.get(end)).matches()
                    && !out.get(end).startsWith(AsmOptimizer.PROTECTED_BEGIN)) end++;
            why = null;
            int added = foldFunction(out, start, end);
            if (DEBUG != null && out.get(start).startsWith(DEBUG)) System.err.println("[hoist] " + out.get(start) + " added=" + added + " why=" + why);
            start = end + added - 1;
        }
        return out;
    }

    private static final String DEBUG = System.getProperty("ngpc.debugHoist");
    private static String why;
    private static int bail(String reason) { why = reason; return 0; }

    private static long imm(String s) {
        return s.endsWith("h") ? Long.parseLong(s.substring(0, s.length() - 1), 16) : Long.parseLong(s);
    }

    private static Pattern mentions(String reg) {
        String pair = reg.substring(1, 3), bank = reg.substring(3);
        return Pattern.compile("\\b(?:" + reg + "|[rq]" + pair + bank + "|[rq][" + pair + "]" + bank + ")\\b");
    }

    /** Relative execution frequency of each line of loop [head, latch) per iteration: forward
     *  conditional branches split 50/50; jumps leaving the loop or going backwards drop out. */
    private static double[] frequencies(List<String> out, int head, int latch, Map<String, Integer> labels) {
        double[] f = new double[latch - head + 1];
        f[0] = 1.0;
        Pattern cond = Pattern.compile("\\t(?:jrl?|jp) \\w+, (\\.[\\w.$]+)\\s*");
        Pattern uncond = Pattern.compile("\\t(?:jrl?|jp) (\\.[\\w.$]+)\\s*");
        for (int j = head; j < latch; j++) {
            double v = f[j - head];
            if (v == 0) continue;
            String raw = out.get(j).split(";", 2)[0];
            Matcher c = cond.matcher(raw), u = uncond.matcher(raw);
            if (u.matches()) {
                Integer t = labels.get(u.group(1));
                if (t != null && t > j && t <= latch) f[t - head] += v;
            } else if (c.matches() || raw.strip().startsWith("djnz")) {
                Integer t = c.matches() ? labels.get(c.group(1)) : null;
                if (t != null && t > j && t <= latch) f[t - head] += v / 2;
                f[j + 1 - head] += v / 2;
            } else if (!raw.strip().equals("ret")) {
                f[j + 1 - head] += v;
            }
        }
        return f;
    }

    /** Stack depth below the saved registers for every instruction of the body (several passes, so
     *  blocks entered only by a later backward branch are resolved). Records, in {@code upperRefs},
     *  each instruction addressing the save area or above. Returns a bail-out reason or null. */
    private static String trackStack(List<String> out, int from, int end, List<String> saved,
                                     Map<String, Integer> labels, List<int[]> upperRefs) {
        Pattern cjump = Pattern.compile("(?:jrl?|jp|djnz) (?:\\w+, )(\\.[\\w.$]+)");
        Pattern ujump = Pattern.compile("(?:jrl?|jp) (\\.[\\w.$]+)");
        Pattern incdec = Pattern.compile("(inc|dec) (\\d+), xsp");
        Pattern ldaAdd = Pattern.compile("(?:lda xsp, xsp|add xsp, )([+-]?)(\\d+)");
        Map<String, Integer> labelDepth = new HashMap<>();
        for (int pass = 0; pass < 4; pass++) {
            boolean unresolved = false, last = pass == 3;
            labels.clear();
            upperRefs.clear();
            Integer depth = 0;
            for (int k = from; k < end; k++) {
                String raw = out.get(k);
                String code = raw.split(";", 2)[0].stripTrailing();
                if (code.isBlank()) continue;
                Matcher lm = LOCAL.matcher(raw);
                if (lm.matches()) {
                    labels.put(lm.group(1), k);
                    Integer rec = labelDepth.get(lm.group(1));
                    if (depth == null) depth = rec;
                    else if (rec != null && !rec.equals(depth)) return "depth mismatch at " + lm.group(1);
                    if (depth == null) unresolved = true;
                    else labelDepth.put(lm.group(1), depth);
                    continue;
                }
                if (depth == null) continue; // not reached yet (or dead code)
                String c = code.strip();
                if (c.startsWith("reti") || c.startsWith("retd") || c.startsWith("ret ")) return "special return";
                if (depth == 0 && c.startsWith("pop ")) {
                    // Epilogue: the mirrored pops followed by ret.
                    boolean ok = k + saved.size() < end;
                    for (int s = 0; ok && s < saved.size(); s++)
                        ok = out.get(k + s).strip().equals("pop " + saved.get(saved.size() - 1 - s));
                    if (!ok || !out.get(k + saved.size()).strip().equals("ret")) return "epilogue at " + c;
                    k += saved.size();
                    depth = null;
                    continue;
                }
                if (c.equals("ret")) {
                    if (saved.isEmpty() && depth == 0) { depth = null; continue; }
                    return "ret without epilogue";
                }
                if (c.matches("(?:jp|jrl?) (?:\\w+, )?_[\\w.$]+")) return "tail jump " + c;
                if (c.matches("(?:jp|call) \\(.*|jp x\\w+.*|ld xsp.*|ex .*xsp.*")) return "indirect " + c;
                Matcher cj = cjump.matcher(c), uj = ujump.matcher(c);
                if (cj.matches() || uj.matches()) {
                    String t = cj.matches() ? cj.group(1) : uj.group(1);
                    Integer rec = labelDepth.get(t);
                    if (rec != null && !rec.equals(depth)) return "branch depth mismatch " + c;
                    labelDepth.put(t, depth);
                    if (uj.matches()) depth = null;
                    continue;
                }
                int delta;
                Matcher st;
                if (c.matches("push x\\w+")) delta = 4;
                else if (c.matches("push (?:wa|bc|de|hl|ix|iy|iz|sr|q\\w\\w|r\\w\\w[123])|pushw .*")) delta = 2;
                else if (c.matches("pop x\\w+")) delta = -4;
                else if (c.matches("pop (?:wa|bc|de|hl|ix|iy|iz|sr|q\\w\\w|r\\w\\w[123])|popw .*")) delta = -2;
                else if (c.startsWith("push") || c.startsWith("pop")) return "push form " + c;
                else if ((st = incdec.matcher(c)).matches())
                    delta = (st.group(1).equals("dec") ? 1 : -1) * Integer.parseInt(st.group(2));
                else if ((st = ldaAdd.matcher(c)).matches())
                    delta = (st.group(1).equals("-") ? 1 : -1) * Integer.parseInt(st.group(2));
                else if (c.matches(".*\\bsp\\b.*")) return "sp use " + c;
                else delta = 0;
                boolean adjust = c.matches("(?:inc|dec) \\d+, xsp|lda xsp, xsp[+-]\\d+|add xsp, -?\\d+");
                if (!adjust && c.contains("xsp")) {
                    String rest = c.replaceAll("\\(xsp(?:\\+\\d+)?\\)", "").replaceAll("^lda \\w+, xsp(?:\\+\\d+)?$", "");
                    if (rest.contains("xsp")) return "xsp form " + c;
                    Matcher x = XSP_REF.matcher(c);
                    boolean upper = false;
                    while (x.find()) {
                        int n = x.group(1) == null ? 0 : Integer.parseInt(x.group(1));
                        if (n >= depth) upper = true;
                    }
                    if (upper) upperRefs.add(new int[]{k, depth});
                }
                depth += delta;
                if (depth < 0) return "negative depth " + c;
            }
            if (!unresolved) return null;
            if (last) return "unresolved depth";
        }
        return "unresolved depth";
    }

    /** Returns the number of lines added. */
    private static int foldFunction(List<String> out, int start, int end) {
        // Prologue: comments, then a run of pushes, then an optional local frame.
        int i = start + 1;
        while (i < end && (out.get(i).isBlank() || out.get(i).strip().startsWith(";"))) i++;
        List<String> saved = new ArrayList<>();
        int pushEnd = i;
        while (pushEnd < end && out.get(pushEnd).matches("\\tpush x(?:wa|bc|de|hl|ix|iy|iz)[123]?\\s*")) {
            saved.add(out.get(pushEnd).strip().substring(5).strip());
            pushEnd++;
        }
        if (saved.isEmpty() && !Boolean.getBoolean("ngpc.hoistLeafFunctions")) return bail("no push prologue");
        int frame = 0, bodyStart = pushEnd;
        if (pushEnd < end) {
            Matcher f = FRAME.matcher(out.get(pushEnd));
            if (f.matches()) {
                for (int g = 1; g <= 3; g++) if (f.group(g) != null) frame = Integer.parseInt(f.group(g));
                bodyStart = pushEnd + 1;
            }
        }
        // Body checks: exits are `ret` behind the mirrored pops. Track the stack depth below the
        // saved registers so references into the save area or above (return address, stack
        // arguments) can be shifted by the extra saves.
        Map<String, Integer> labels = new HashMap<>();
        List<int[]> upperRefs = new ArrayList<>(); // {line, depth}
        String reason = trackStack(out, pushEnd, end, saved, labels, upperRefs);
        if (reason != null) return bail(reason);
        // Candidate loops: backward branches to a local label, counted by an immediate compare or djnz.
        Map<String, Double> weight = new LinkedHashMap<>();
        for (int k = bodyStart; k < end; k++) {
            String raw = out.get(k);
            Matcher b = BACK.matcher(raw), d = DJNZ.matcher(raw);
            String target = b.matches() ? b.group(1) : d.matches() ? d.group(1) : null;
            if (target == null || !labels.containsKey(target) || labels.get(target) >= k) continue;
            long trips = UNCOUNTED_TRIPS;
            if (d.matches()) trips = MIN_TRIPS;
            else if (k - 1 > bodyStart) {
                Matcher cp = CP_IMM.matcher(out.get(k - 1));
                if (cp.matches() && imm(cp.group(1)) >= MIN_TRIPS) trips = imm(cp.group(1));
            }
            if (trips <= 0) continue;
            int head = labels.get(target);
            double[] freq = frequencies(out, head, k, labels);
            for (int j = head; j < k; j++) {
                Matcher m = LDA_SYM.matcher(out.get(j));
                if (m.matches()) weight.merge(m.group(2), freq[j - head] * trips, Double::sum);
            }
        }
        // Estimated executions per call (loop trips x branch-probability-weighted uses); each
        // hoisted address costs a push, a pop and a load per call, about 40 cycles, and saves
        // about 5 cycles per executed use.
        final double MIN_WEIGHT = 12.0;
        if (weight.isEmpty()) return bail("no counted loop use");
        Set<String> callees = new LinkedHashSet<>();
        boolean unknownCall = false;
        for (int k = bodyStart; k < end; k++) {
            var inst = AsmPatterns.parsedAt(out, k);
            if (inst.op().equals("call") || inst.op().equals("calr")) {
                if (inst.right().isEmpty() && AsmPatterns.isGlobalName(inst.left())) callees.add(inst.left());
                else unknownCall = true;
            }
        }
        if (unknownCall) return bail("non-direct call");
        List<String> free = new ArrayList<>();
        for (String reg : BANK) {
            Pattern p = mentions(reg);
            boolean used = false;
            for (int k = start + 1; k < end && !used; k++) used = p.matcher(out.get(k).split(";", 2)[0]).find();
            if (used) continue;
            if (!callees.isEmpty()) {
                Set<String> lanes = AsmPatterns.registerBytes(reg);
                boolean preserved = true;
                for (String callee : callees) {
                    if (!AsmPatterns.calleePreservesBytes(out, callee, lanes, new HashSet<>())) { preserved = false; break; }
                }
                if (!preserved) continue;
            }
            free.add(reg);
        }
        if (free.isEmpty()) return bail("no free bank reg");
        List<String> syms = new ArrayList<>();
        for (var e : weight.entrySet()) if (e.getValue() >= MIN_WEIGHT) syms.add(e.getKey());
        syms.sort((a, b) -> Double.compare(weight.get(b), weight.get(a)));
        Map<String, String> home = new LinkedHashMap<>();
        for (String s : syms) { if (home.size() == free.size()) break; home.put(s, free.get(home.size())); }
        if (home.isEmpty()) return bail("weights " + weight);
        // The registers hold the addresses from entry on, so every use in the body can copy them.
        int added = 0;
        for (int j = bodyStart; j < end; j++) {
            Matcher m = LDA_SYM.matcher(out.get(j));
            if (m.matches() && home.containsKey(m.group(2)))
                out.set(j, "\tld " + m.group(1) + ", " + home.get(m.group(2)));
        }
        // Saves: pushed last (just before the frame), popped first at every exit.
        List<String> regs = new ArrayList<>(new LinkedHashSet<>(home.values()));
        int shift = 4 * regs.size();
        for (int[] ref : upperRefs) {
            String raw = out.get(ref[0]);
            int cm = raw.indexOf(';');
            String head = cm < 0 ? raw : raw.substring(0, cm), tail = cm < 0 ? "" : raw.substring(cm);
            Matcher x = Pattern.compile("\\bxsp\\b(\\+(\\d+))?").matcher(head);
            StringBuilder sb = new StringBuilder();
            while (x.find()) {
                int n = x.group(2) == null ? 0 : Integer.parseInt(x.group(2));
                x.appendReplacement(sb, n >= ref[1] ? "xsp+" + (n + shift) : x.group());
            }
            x.appendTail(sb);
            out.set(ref[0], sb + tail);
        }
        for (int k = end - 1; k >= bodyStart; k--) {
            if (!out.get(k).strip().equals("ret")) continue;
            int firstPop = k - saved.size();
            for (int r = regs.size() - 1; r >= 0; r--) out.add(firstPop, "\tpop " + regs.get(r));
            added += regs.size();
        }
        List<String> setup = new ArrayList<>();
        for (int r = regs.size() - 1; r >= 0; r--) setup.add("\tpush " + regs.get(r));
        int at = pushEnd;
        out.addAll(at, setup);
        added += setup.size();
        int loadAt = bodyStart + setup.size();
        List<String> loads = new ArrayList<>();
        for (var e : home.entrySet()) loads.add("\tld " + e.getValue() + ", " + e.getKey());
        out.addAll(loadAt, loads);
        added += loads.size();
        return added;
    }
}