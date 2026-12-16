import java.util.*;
import java.util.regex.*;

/** Late, leaf-only word reassignment. Kept separate from generic Q-barrier analyses. */
final class AsmOptimizerQAllocation {
    private AsmOptimizerQAllocation() {}
    private static final List<String> PAIRS = List.of("bc", "de", "wa", "hl", "ix", "iy", "iz");
    private static final Pattern PATTERN_Q_REG = Pattern.compile("q(wa|bc|de|hl|ix|iy|iz)([0-3]?)");
    private static final Pattern PATTERN_WORD_NAME = Pattern.compile("(?<![\\w.$])[a-z][a-z0-9]*(?![\\w.$])");
    private static final Pattern PATTERN_PUSH_WORD = Pattern.compile("push \\w+");
    private static final Pattern PATTERN_XSP_SLOT = Pattern.compile("\\(xsp\\+(\\d+)\\)");
    private static String core(String s) { return AsmPatterns.coreLower(s); }
    private static Pattern token(String s) {
        return Pattern.compile("(?<![\\w.$])" + Pattern.quote(s) + "(?![\\w.$])", Pattern.CASE_INSENSITIVE);
    }
    // Independent alias map: extending generic registerBytes would implicitly
    // enable unrelated optimizations on Q operands, which this pass must not do.
    static Set<String> lanes(String reg) {
        if (reg.startsWith("q")) {
            Matcher q = PATTERN_Q_REG.matcher(reg);
            if (q.matches()) {
                String bank = q.group(2).isEmpty() ? "0" : q.group(2);
                return Set.of(q.group(1) + bank + ":2", q.group(1) + bank + ":3");
            }
        }
        return AsmPatterns.registerBytes(reg);
    }
    private static Set<String> touched(String s) {
        var result = new HashSet<String>();
        Matcher names = PATTERN_WORD_NAME.matcher(s);
        while (names.find()) result.addAll(lanes(names.group()));
        result.addAll(AsmPatterns.operandBytes(s)); // implicit MUL/DIV wide lanes
        return result;
    }
    static List<String> run(List<String> lines) {
        return run(lines, false, false);
    }
    /** Same allocation, but also homes whose uses include byte aliases (RA1/RW1 -> QA/QW, ...). Runs after the
     *  late scratch-register promotions so it only takes homes that nothing cheaper (W, H, ...) could claim. */
    static List<String> runLanes(List<String> lines) {
        return run(lines, false, true);
    }
    static List<String> allocateOrdinary(List<String> lines) {
        return run(lines, true, false);
    }
    private static List<String> run(List<String> lines, boolean ordinary, boolean allowBytes) {
        var out = new ArrayList<>(lines);
        if (!lines.contains(AsmPatterns.BANK_ZERO_ABI)) return out;
        Map<String, Integer> totalTokenLines = null;
        Set<String> tokenScratch = new HashSet<>();
        for (int start = out.size() - 1; start >= 0; start--) {
            if (!AsmPatterns.isGlobalLabelRaw(out.get(start))) continue;
            int end = start + 1;
            while (end < out.size() && !AsmPatterns.isGlobalLabelRaw(out.get(end))
                    && !out.get(end).startsWith(AsmOptimizer.PROTECTED_END) && !core(out.get(end)).equals("end")) end++;
            List<Integer> positions = new ArrayList<>(); List<String> code = new ArrayList<>();
            for (int i = start + 1; i < end; i++) {
                String c = core(out.get(i));
                if (!c.isEmpty()) { positions.add(i); code.add(c); }
            }
            int saves = 0;
            while (saves < code.size() && PATTERN_PUSH_WORD.matcher(code.get(saves)).matches()) saves++;
            int last = code.size() - 1, restore = last - saves;
            if (saves == 0 || restore <= saves || !code.get(last).equals("ret")) continue;
            boolean safe = true;
            for (int i = 0; i < saves; i++) safe &= code.get(last - 1 - i).equals("pop " + code.get(i).substring(5));
            int frame = 0, body = saves, bodyEnd = restore;
            var allocation = AsmPatterns.parse(code.get(body));
            if (allocation.op().equals("add") && allocation.left().equals("xsp") && allocation.right().matches("-\\d+")) {
                frame = Integer.parseInt(allocation.right().substring(1)); body++;
            } else if (allocation.op().equals("dec") && allocation.right().equals("xsp") && allocation.left().matches("[1-8]")) {
                frame = Integer.parseInt(allocation.left()); body++;
            }
            if (frame > 0) {
                bodyEnd--; String release = code.get(bodyEnd);
                safe &= release.equals("add xsp, " + frame) || frame <= 8 && release.equals("inc " + frame + ", xsp");
            }
            Set<String> labels = new HashSet<>();
            for (int i = body; i < bodyEnd; i++) if (code.get(i).endsWith(":")) safe &= labels.add(code.get(i).substring(0, code.get(i).length() - 1));
            if (safe && !labels.isEmpty()) {
                if (totalTokenLines == null) totalTokenLines = AsmPatterns.countIdentLines(out, true);
                Map<String, Integer> localTokenLines = new HashMap<>();
                for (String s : code) AsmPatterns.addIdentTokensOnLine(s, true, localTokenLines, 1, tokenScratch);
                for (String label : labels) {
                    if (AsmPatterns.isAllIdentChars(label)) {
                        if (localTokenLines.getOrDefault(label, 0) != totalTokenLines.getOrDefault(label, 0)) { safe = false; break; }
                    } else {
                        Pattern ref = token(label);
                        long local = code.stream().filter(s -> ref.matcher(s).find()).count();
                        long total = out.stream().filter(s -> ref.matcher(core(s)).find()).count();
                        if (local != total) { safe = false; break; }
                    }
                }
            }
            int savedBytes = 0;
            Set<String> savedLanes = new HashSet<>();
            for (int i = 0; i < saves; i++) {
                Set<String> saved = lanes(code.get(i).substring(5));
                safe &= !saved.isEmpty() && Collections.disjoint(savedLanes, saved);
                savedLanes.addAll(saved); savedBytes += saved.size();
            }
            for (int i = body; i < bodyEnd && safe; i++) {
                String s = code.get(i); var n = AsmPatterns.parse(s);
                if (s.endsWith(":")) continue;
                if (n.op().matches("jr|jrl|jp")) { safe &= labels.contains(n.right().isEmpty() ? n.left() : n.right()); continue; }
                // No calls, bank/status effects, nested stack contexts or opaque
                // encodings. Full-width ordinary effects still enter alias proof.
                boolean known = AsmPatterns.dataflowInstruction(n, s);
                // Already-selected Q word copies may coexist with ordinary
                // reassignment; keep this exception local to the new pass.
                if (ordinary && n.op().equals("ld")
                        && (n.left().matches("q(?:wa|bc|de|hl|ix|iy|iz)") && AsmPatterns.width(n.right()) == 16
                            || n.right().matches("q(?:wa|bc|de|hl|ix|iy|iz)") && AsmPatterns.width(n.left()) == 16)) known = true;
                if (!known || n.op().matches("pushw?|pop|lda") && s.contains("xsp")
                        || n.op().matches("pushw?|pop") || n.left().equals("xsp") || n.right().equals("xsp")) { safe = false; break; }
                if (s.contains("xsp")) {
                    String without = s.replaceAll("\\(xsp\\+\\d+\\)", "");
                    if (without.contains("xsp")) { safe = false; break; }
                    Matcher refs = Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(s);
                    while (refs.find()) {
                        int offset = Integer.parseInt(refs.group(1));
                        int width = Math.max(AsmPatterns.width(n.left()), AsmPatterns.width(n.right())) / 8;
                        if (width == 0 || offset < frame && offset + width > frame
                                || offset >= frame && offset < frame + savedBytes + 4) safe = false;
                    }
                }
            }
            if (!safe) continue;
            if (ordinary) {
                allocateOrdinaryHomes(out, positions, code, saves, last, body, bodyEnd, savedLanes);
                totalTokenLines = null;
                continue;
            }
            Set<Integer> removed = new HashSet<>(); Set<String> usedQ = new HashSet<>();
            for (int bankSave = 0; bankSave < saves; bankSave++) {
                String bank = code.get(bankSave).substring(5);
                if (!bank.matches("r(?:wa|bc|de|hl)[12]")) continue;
                // The banked word and its two byte aliases (RWA1 -> RW1/RA1) form one home.
                String bankPair = bank.substring(1, 3), bankNumber = bank.substring(3);
                String highAlias = "r" + bankPair.charAt(0) + bankNumber, lowAlias = "r" + bankPair.charAt(1) + bankNumber;
                Set<String> sourceLanes = lanes(bank); boolean eligible = true, byteUse = false; int uses = 0;
                Set<String> usedNames = new LinkedHashSet<>();
                for (int i = body; i < bodyEnd; i++) {
                    String s = code.get(i); var n = AsmPatterns.parse(s);
                    if (Collections.disjoint(touched(s), sourceLanes)) continue;
                    String home = homeOperand(n, sourceLanes, bank, highAlias, lowAlias);
                    if (home == null || !legalUse(n, home, bank) || !allowBytes && !home.equals(bank)) { eligible = false; break; }
                    byteUse |= !home.equals(bank); usedNames.add(home); uses++;
                }
                if (!eligible || uses == 0) continue;
                // Each name must be written before it is read: the incoming bank value is the caller's.
                for (String name : usedNames) if (!definedBeforeReads(code, body, bodyEnd, name)) eligible = false;
                if (!eligible) continue;
                for (String pair : PAIRS) {
                    String q = "q" + pair; int lowSave = code.indexOf("push " + pair);
                    if (lowSave < 0 || lowSave >= saves || usedQ.contains(q)) continue;
                    // Q byte lanes (QA, QW, QC, ...) only exist for the general registers.
                    if (byteUse && pair.startsWith("i")) continue;
                    Set<String> upper = lanes(q); boolean free = Collections.disjoint(savedLanes, upper);
                    for (int i = body; i < bodyEnd; i++) if (!Collections.disjoint(touched(code.get(i)), upper)) { free = false; break; }
                    if (!free) continue;
                    // Four saved bytes before and after; all frame/argument
                    // offsets and flag-producing SP adjustments remain identical.
                    out.set(positions.get(lowSave), AsmPatterns.emit(out.get(positions.get(lowSave)), "push x" + pair));
                    out.set(positions.get(last - 1 - lowSave), AsmPatterns.emit(out.get(positions.get(last - 1 - lowSave)), "pop x" + pair));
                    Map<String, String> rename = new LinkedHashMap<>();
                    rename.put(bank, q);
                    if (byteUse) { rename.put(highAlias, "q" + pair.charAt(0)); rename.put(lowAlias, "q" + pair.charAt(1)); }
                    for (int i = body; i < bodyEnd; i++) {
                        int at = positions.get(i); String raw = out.get(at); int comment = raw.indexOf(';');
                        String instruction = comment < 0 ? raw : raw.substring(0, comment);
                        for (var name : rename.entrySet()) instruction = token(name.getKey()).matcher(instruction).replaceAll(name.getValue());
                        out.set(at, instruction + (comment < 0 ? "" : raw.substring(comment)));
                    }
                    removed.add(positions.get(bankSave)); removed.add(positions.get(last - 1 - bankSave)); usedQ.add(q); break;
                }
            }
            if (!removed.isEmpty()) {
                for (int i = end - 1; i > start; i--) if (removed.contains(i)) AsmPatterns.removeInstruction(out, i);
                totalTokenLines = null;
            }
        }
        return out;
    }
    private static void allocateOrdinaryHomes(List<String> out, List<Integer> positions, List<String> code,
            int saves, int last, int body, int bodyEnd, Set<String> savedLanes) {
        for (int saved = 0; saved < saves; saved++) {
            String source = code.get(saved).substring(5);
            if (!source.matches("x(?:wa|bc|de|hl)[12]|r(?:wa|bc|de|hl|[wabcdehl])[12]")) continue;
            int width = lanes(source).size();
            for (String pair : List.of("bc", "de", "ix", "iy", "iz")) {
                // Index-byte R-direct accesses have no compact advantage;
                // prefer only GP byte lanes for byte-valued homes.
                if (width == 1 && pair.startsWith("i")) continue;
                String destination = width == 4 ? "x" + pair : width == 2 ? pair : pair.substring(1);
                Set<String> destinationLanes = lanes(destination);
                if (!Collections.disjoint(destinationLanes, savedLanes)) continue;
                boolean free = true;
                for (int i = body; i < bodyEnd; i++) if (!Collections.disjoint(touched(code.get(i)), destinationLanes)) { free = false; break; }
                if (!free) continue;
                Map<String, String> names = ordinaryNames(source, destination);
                boolean legal = true; int uses = 0;
                for (int i = body; i < bodyEnd; i++) {
                    String s = code.get(i);
                    if (Collections.disjoint(touched(s), lanes(source))) continue;
                    var n = AsmPatterns.parse(s); String old = names.containsKey(n.left()) ? n.left() : n.right();
                    if (!names.containsKey(old) || !ordinaryUse(n, old, names.get(old))) { legal = false; break; }
                    // No unhandled aliases hidden inside an address or second operand.
                    String other = n.left().equals(old) ? n.right() : n.left();
                    if (!Collections.disjoint(touched(other), lanes(source))) { legal = false; break; }
                    uses++;
                }
                if (!legal || uses == 0 || !ordinaryDefined(code, body, bodyEnd, source, names)) continue;
                int push = positions.get(saved), pop = positions.get(last - 1 - saved);
                out.set(push, AsmPatterns.emit(out.get(push), "push " + destination));
                out.set(pop, AsmPatterns.emit(out.get(pop), "pop " + destination));
                code.set(saved, "push " + destination); code.set(last - 1 - saved, "pop " + destination);
                for (int i = body; i < bodyEnd; i++) {
                    int at = positions.get(i); String raw = out.get(at); int comment = raw.indexOf(';');
                    String instruction = comment < 0 ? raw : raw.substring(0, comment);
                    for (var name : names.entrySet()) instruction = token(name.getKey()).matcher(instruction).replaceAll(name.getValue());
                    out.set(at, instruction + (comment < 0 ? "" : raw.substring(comment))); code.set(i, core(out.get(at)));
                }
                savedLanes.removeAll(lanes(source)); savedLanes.addAll(destinationLanes); break;
            }
        }
    }
    private static Map<String, String> ordinaryNames(String source, String destination) {
        var names = new LinkedHashMap<String, String>(); names.put(source, destination);
        String bank = source.substring(source.length() - 1), pair = source.substring(1, source.length() - 1);
        String target = destination.startsWith("x") ? destination.substring(1) : destination;
        if (lanes(source).size() == 4) names.put("r" + pair + bank, target);
        if (lanes(source).size() >= 2 && !target.startsWith("i")) {
            names.put("r" + pair.charAt(0) + bank, target.substring(0, 1));
            names.put("r" + pair.charAt(1) + bank, target.substring(1));
        }
        return names;
    }
    private static boolean ordinaryUse(AsmPatterns.Instruction n, String old, String replacement) {
        int width = AsmPatterns.width(replacement);
        if (n.op().equals("ld")) return n.left().equals(old)
            ? AsmPatterns.width(n.right()) == width || AsmOptimizer.parseAsmImmediate(n.right()).isPresent()
            : n.right().equals(old) && AsmPatterns.width(n.left()) == width;
        if (n.op().matches("add|sub|adc|sbc|and|or|xor|cp")) return n.right().equals(old) && AsmPatterns.width(n.left()) == width;
        // Register word/dword INC/DEC preserve status. Byte forms also keep
        // their operation unchanged, so the same byte flags are produced.
        return n.op().matches("inc|dec") && n.right().equals(old) && n.left().matches("[1-8]");
    }
    private static boolean ordinaryDefined(List<String> code, int first, int end, String source, Map<String, String> names) {
        Map<String, Integer> labels = new HashMap<>();
        for (int i = first; i < end; i++) if (code.get(i).endsWith(":")) labels.put(code.get(i).replaceFirst(":$", ""), i);
        record State(int at, Set<String> defined) {}
        var work = new ArrayDeque<State>(); var seen = new HashSet<State>(); work.add(new State(first, Set.of()));
        while (!work.isEmpty()) {
            var state = work.removeFirst(); if (state.at() == end || !seen.add(state)) continue;
            if (state.at() < first || state.at() > end || seen.size() > 10000) return false;
            var n = AsmPatterns.parse(code.get(state.at())); var defined = new HashSet<>(state.defined());
            Set<String> read = new HashSet<>(touched(code.get(state.at()))); read.retainAll(lanes(source));
            if (n.op().equals("ld") && names.containsKey(n.left())) {
                read = new HashSet<>(touched(n.right())); read.retainAll(lanes(source));
                if (!defined.containsAll(read)) return false; defined.addAll(lanes(n.left()));
            } else if (!defined.containsAll(read)) return false;
            if (n.op().matches("jr|jrl|jp")) {
                Integer target = labels.get(n.right().isEmpty() ? n.left() : n.right()); if (target == null) return false;
                work.add(new State(target, Set.copyOf(defined))); if (n.right().isEmpty()) continue;
            }
            work.add(new State(state.at() + 1, Set.copyOf(defined)));
        }
        return true;
    }
    // Both banked and Q operands use R-direct forms. Do not invent memory, address,
    // two-R, multiply or arbitrary ALU-destination forms. `home` is the banked word
    // or one of its byte aliases; the other operand must be an ordinary register of
    // the same width (or an immediate for LD).
    private static boolean legalUse(AsmPatterns.Instruction n, String home, String bank) {
        int width = home.equals(bank) ? 16 : 8;
        if (n.op().equals("ld")) {
            if (n.left().equals(home)) {
                if (AsmPatterns.width(n.right()) == width) return true;
                var imm = AsmOptimizer.parseAsmImmediate(n.right());
                return imm.isPresent() && (width == 16 || imm.getAsLong() >= -128 && imm.getAsLong() <= 255);
            }
            return n.right().equals(home) && AsmPatterns.width(n.left()) == width;
        }
        if (n.op().matches("add|sub|adc|sbc|and|or|xor|cp")) return n.right().equals(home) && AsmPatterns.width(n.left()) == width;
        return n.op().matches("inc|dec") && n.right().equals(home) && n.left().matches("[1-8]");
    }
    /** The home name used as exactly one whole operand of the instruction, else null
     *  (neither operand, both operands, or the home hidden inside an address). */
    private static String homeOperand(AsmPatterns.Instruction n, Set<String> homeLanes, String... names) {
        String left = null, right = null;
        for (String name : names) { if (n.left().equals(name)) left = name; if (n.right().equals(name)) right = name; }
        if ((left == null) == (right == null)) return null;
        String other = left != null ? n.right() : n.left();
        return Collections.disjoint(touched(other), homeLanes) ? (left != null ? left : right) : null;
    }
    private static boolean definedBeforeReads(List<String> code, int first, int end, String bank) {
        Map<String, Integer> labels = new HashMap<>();
        for (int i = first; i < end; i++) if (code.get(i).endsWith(":")) labels.put(code.get(i).replaceFirst(":$", ""), i);
        record State(int at, boolean defined) {}
        Set<State> seen = new HashSet<>(); var work = new ArrayDeque<State>(); work.add(new State(first, false));
        while (!work.isEmpty()) {
            var state = work.removeFirst();
            if (state.at() == end || !seen.add(state)) continue;
            if (state.at() < first || state.at() > end) return false;
            var n = AsmPatterns.parse(code.get(state.at())); boolean defined = state.defined();
            if (token(bank).matcher(code.get(state.at())).find()) {
                if (n.op().equals("ld") && n.left().equals(bank) && !n.right().equals(bank)) defined = true;
                else if (!defined) return false;
            }
            if (n.op().matches("jr|jrl|jp")) {
                Integer target = labels.get(n.right().isEmpty() ? n.left() : n.right());
                if (target == null) return false;
                work.add(new State(target, defined)); if (n.right().isEmpty()) continue;
            }
            work.add(new State(state.at() + 1, defined));
        }
        return true;
    }
}