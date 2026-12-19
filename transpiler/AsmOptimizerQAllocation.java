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
    /** Late Q-word and Q-byte-lane allocation for both leaf and non-leaf functions:
     *  Phase 1 promotes hot private stack spill slots (xsp+N) into free Q words / Q byte lanes
     *  (packing pairs of 1-byte slots into high/low Q bytes, and mapping 2-byte/mixed slots to Q word + bytes).
     *  Phase 2 reassigns remaining banked homes (rwa1..rhl2 and byte aliases) to any still-free Q hosts.
     *  Runs after scratch-register promotions (W/H) so it never steals a home a cheaper scratch reg could take. */
    static List<String> runLanes(List<String> lines) {
        return runEnhancedQLanes(lines);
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

    // ------------------------------------------------------------------ enhanced late Q-lane allocator

    private enum HostKind { CALLER_FREE, ALREADY_X, GROW_PUSH }

    private record QHost(String pair, String word, String hi, String lo, HostKind kind, int saveIndex) {}

    private record SlotAccess(int codeIdx, int normOff, int bits, boolean memIsLeft, boolean pureWrite) {}

    private static final class StackSlot {
        final int offset;
        final int size; // 1 or 2
        final List<SlotAccess> accesses = new ArrayList<>();
        int weightedScore;
        StackSlot(int offset, int size) { this.offset = offset; this.size = size; }
    }

    private static boolean isShortReg(String reg, int bits) {
        if (bits == 8) return reg.length() == 1 && "wabcdehl".indexOf(reg.charAt(0)) >= 0;
        if (bits == 16) return reg.equals("wa") || reg.equals("bc") || reg.equals("de")
                || reg.equals("hl") || reg.equals("ix") || reg.equals("iy") || reg.equals("iz");
        return false;
    }

    private static String qHighByte(String pair) {
        return pair.startsWith("i") ? "q" + pair + "h" : "q" + pair.charAt(0);
    }

    private static String qLowByte(String pair) {
        return pair.startsWith("i") ? "q" + pair + "l" : "q" + pair.charAt(1);
    }

    private static String rawRightOperand(String raw) {
        String c = AsmPatterns.stripComment(raw);
        int comma = c.indexOf(',');
        return comma < 0 ? "" : c.substring(comma + 1).strip();
    }

    private static boolean immFits(long val, int bits) {
        return bits == 8 ? val >= -128 && val <= 255 : val >= -32768 && val <= 65535;
    }

    /** Rewrite one instruction accessing a private stack slot to use a Q word/byte register, or null if illegal. */
    private static String rewriteSlotAccess(AsmPatterns.Instruction n, String rawLine, String targetReg,
                                            int bits, boolean memIsLeft) {
        String op = n.op();
        if (op.equals("ld")) {
            if (!memIsLeft) return isShortReg(n.left(), bits) ? "ld " + n.left() + ", " + targetReg : null;
            return isShortReg(n.right(), bits) ? "ld " + targetReg + ", " + n.right() : null;
        }
        if ((op.equals("ldb") && bits == 8 || op.equals("ldw") && bits == 16) && memIsLeft) {
            var imm = AsmOptimizer.parseAsmImmediate(n.right());
            return imm.isPresent() && immFits(imm.getAsLong(), bits)
                ? "ld " + targetReg + ", " + rawRightOperand(rawLine) : null;
        }
        if (op.matches("add|sub|adc|sbc|and|or|xor|cp") && !memIsLeft) {
            return isShortReg(n.left(), bits) ? op + " " + n.left() + ", " + targetReg : null;
        }
        if (memIsLeft && ((bits == 8 && op.matches("cpb|addb|subb|andb|orb|xorb"))
                || (bits == 16 && op.matches("cpw|addw|subw|andw|orw|xorw")))) {
            var imm = AsmOptimizer.parseAsmImmediate(n.right());
            if (imm.isEmpty() || !immFits(imm.getAsLong(), bits)) return null;
            return op.substring(0, op.length() - 1) + " " + targetReg + ", " + rawRightOperand(rawLine);
        }
        // Only 8-bit incb/decb preserve exact flag semantics when turned into inc/dec r8.
        // 16-bit incw/decw (mem) sets flags, whereas 16-bit inc/dec r16 leaves flags unchanged.
        if (!memIsLeft && bits == 8 && (op.equals("incb") || op.equals("decb")) && n.left().matches("[1-8]")) {
            return (op.equals("incb") ? "inc " : "dec ") + n.left() + ", " + targetReg;
        }
        if (!memIsLeft && bits == 8 && op.matches("bit|set|res")) {
            var bit = AsmOptimizer.parseAsmImmediate(n.left());
            return bit.isPresent() && bit.getAsLong() >= 0 && bit.getAsLong() <= 7
                ? op + " " + n.left() + ", " + targetReg : null;
        }
        if (memIsLeft && bits == 16 && op.equals("pushw")) {
            return "push " + targetReg;
        }
        return null;
    }

    /** Enhanced legalUse for banked homes moving to Q word/byte lanes (includes cp/alu home, imm and bit/set/res). */
    private static boolean legalEnhancedBankUse(AsmPatterns.Instruction n, String home, String bank) {
        int bits = home.equals(bank) ? 16 : 8;
        String op = n.op();
        if (op.equals("ld")) {
            if (n.left().equals(home)) {
                if (isShortReg(n.right(), bits)) return true;
                var imm = AsmOptimizer.parseAsmImmediate(n.right());
                return imm.isPresent() && immFits(imm.getAsLong(), bits);
            }
            return n.right().equals(home) && isShortReg(n.left(), bits);
        }
        if (op.matches("add|sub|adc|sbc|and|or|xor|cp")) {
            if (n.right().equals(home) && isShortReg(n.left(), bits)) return true;
            if (n.left().equals(home)) {
                var imm = AsmOptimizer.parseAsmImmediate(n.right());
                return imm.isPresent() && immFits(imm.getAsLong(), bits);
            }
            return false;
        }
        if (op.matches("inc|dec")) return n.right().equals(home) && n.left().matches("[1-8]");
        if (bits == 8 && op.matches("bit|set|res")) {
            var bit = AsmOptimizer.parseAsmImmediate(n.left());
            return n.right().equals(home) && bit.isPresent() && bit.getAsLong() >= 0 && bit.getAsLong() <= 7;
        }
        return false;
    }

    /** Per-byte CFG proof that every byte of a private stack slot is written before any read. */
    private static boolean slotDefinedBeforeReads(List<AsmPatterns.Instruction> codeInsts, int first, int end,
                                                  Map<String, Integer> labels, StackSlot slot) {
        Map<Integer, SlotAccess> byIdx = new HashMap<>();
        for (SlotAccess a : slot.accesses) byIdx.put(a.codeIdx(), a);
        record State(int at, int mask) {}
        var seen = new HashSet<State>();
        var work = new ArrayDeque<State>();
        work.add(new State(first, 0));
        while (!work.isEmpty()) {
            var st = work.removeFirst();
            if (st.at() == end || !seen.add(st)) continue;
            if (st.at() < first || st.at() > end || seen.size() > 40000) return false;
            int mask = st.mask();
            SlotAccess acc = byIdx.get(st.at());
            if (acc != null) {
                int bitsMask = acc.bits() == 16 ? 3 : (acc.normOff() == slot.offset ? 1 : 2);
                if (acc.pureWrite()) mask |= bitsMask;
                else if ((mask & bitsMask) != bitsMask) return false;
            }
            var n = codeInsts.get(st.at());
            if (n.op().matches("jr|jrl|jp")) {
                Integer target = labels.get(n.right().isEmpty() ? n.left() : n.right());
                if (target == null) return false;
                work.add(new State(target, mask));
                if (n.right().isEmpty()) continue;
            }
            work.add(new State(st.at() + 1, mask));
        }
        return true;
    }

    /** Per-lane CFG proof that every byte lane of a banked word home is written before any read. */
    private static boolean bankDefinedBeforeReads(List<String> code, List<AsmPatterns.Instruction> codeInsts,
                                                  int first, int end, Map<String, Integer> labels,
                                                  Set<String> srcLanes, Set<String> names) {
        record State(int at, Set<String> def) {}
        var seen = new HashSet<State>();
        var work = new ArrayDeque<State>();
        work.add(new State(first, Set.of()));
        while (!work.isEmpty()) {
            var st = work.removeFirst();
            if (st.at() == end || !seen.add(st)) continue;
            if (st.at() < first || st.at() > end || seen.size() > 40000) return false;
            var n = codeInsts.get(st.at());
            var def = new HashSet<>(st.def());
            String line = code.get(st.at());
            Set<String> read = new HashSet<>(touched(line));
            read.retainAll(srcLanes);
            if (!read.isEmpty()) {
                if (n.op().equals("ld") && names.contains(n.left())) {
                    read = new HashSet<>(touched(n.right()));
                    read.retainAll(srcLanes);
                    if (!def.containsAll(read)) return false;
                    def.addAll(lanes(n.left()));
                } else if (!def.containsAll(read)) {
                    return false;
                }
            }
            if (n.op().matches("jr|jrl|jp")) {
                Integer target = labels.get(n.right().isEmpty() ? n.left() : n.right());
                if (target == null) return false;
                work.add(new State(target, Set.copyOf(def)));
                if (n.right().isEmpty()) continue;
            }
            work.add(new State(st.at() + 1, Set.copyOf(def)));
        }
        return true;
    }

    private static List<String> runEnhancedQLanes(List<String> lines) {
        var out = new ArrayList<>(lines);
        if (!lines.contains(AsmPatterns.BANK_ZERO_ABI)) return out;
        Map<String, Integer> totalTokenLines = null;
        Set<String> tokenScratch = new HashSet<>();

        for (int start = out.size() - 1; start >= 0; start--) {
            if (!AsmPatterns.isGlobalLabelRaw(out.get(start))) continue;
            int end = start + 1;
            while (end < out.size() && !AsmPatterns.isGlobalLabelRaw(out.get(end))
                    && !out.get(end).startsWith(AsmOptimizer.PROTECTED_END)
                    && !core(out.get(end)).equals("end")) end++;

            String abiLine = "";
            List<Integer> positions = new ArrayList<>();
            List<String> code = new ArrayList<>();
            List<AsmPatterns.Instruction> codeInsts = new ArrayList<>();
            for (int i = start + 1; i < end; i++) {
                String raw = out.get(i);
                String trim = raw.trim();
                if (trim.startsWith("; function-abi:")) abiLine = trim;
                String c = core(raw);
                if (!c.isEmpty()) {
                    positions.add(i);
                    code.add(c);
                    codeInsts.add(AsmPatterns.parseCore(c));
                }
            }
            int saves = 0;
            while (saves < code.size() && PATTERN_PUSH_WORD.matcher(code.get(saves)).matches()) saves++;
            int last = code.size() - 1, restore = last - saves;
            if (last < 0 || restore <= saves || !code.get(last).equals("ret")) continue;
            boolean safe = true;
            for (int i = 0; i < saves; i++)
                safe &= code.get(last - 1 - i).equals("pop " + code.get(i).substring(5));
            if (!safe) continue;

            int frame = 0, body = saves, bodyEnd = restore;
            var alloc = codeInsts.get(body);
            if (alloc.op().equals("add") && alloc.left().equals("xsp") && alloc.right().matches("-\\d+")) {
                frame = Integer.parseInt(alloc.right().substring(1)); body++;
            } else if (alloc.op().equals("dec") && alloc.right().equals("xsp") && alloc.left().matches("[1-8]")) {
                frame = Integer.parseInt(alloc.left()); body++;
            }
            if (frame > 0) {
                bodyEnd--;
                if (bodyEnd <= body) continue;
                String release = code.get(bodyEnd);
                safe &= release.equals("add xsp, " + frame)
                        || (frame <= 8 && release.equals("inc " + frame + ", xsp"));
            }
            if (!safe) continue;

            Map<String, Integer> labelIdx = new HashMap<>();
            for (int i = body; i < bodyEnd; i++) {
                if (code.get(i).endsWith(":")) {
                    String lbl = code.get(i).substring(0, code.get(i).length() - 1);
                    if (labelIdx.put(lbl, i) != null) { safe = false; break; }
                }
            }
            if (!safe) continue;
            String fnName = core(out.get(start)).replaceFirst(":$", "");
            if (!labelIdx.isEmpty()) {
                if (totalTokenLines == null) totalTokenLines = AsmPatterns.countIdentLines(out, true);
                Map<String, Integer> localTokenLines = new HashMap<>();
                for (String s : code) AsmPatterns.addIdentTokensOnLine(s, true, localTokenLines, 1, tokenScratch);
                for (String label : labelIdx.keySet()) {
                    if (label.startsWith(".")) {
                        // Dot-prefixed labels are scoped to the enclosing global label by Tlcs900Assembler;
                        // only a qualified `fnName.label` reference could reach them from outside.
                        if (totalTokenLines.containsKey(fnName + label)) { safe = false; break; }
                        continue;
                    }
                    if (AsmPatterns.isAllIdentChars(label)) {
                        if (localTokenLines.getOrDefault(label, 0) != totalTokenLines.getOrDefault(label, 0)) {
                            safe = false; break;
                        }
                    } else {
                        Pattern ref = token(label);
                        long local = code.stream().filter(s -> ref.matcher(s).find()).count();
                        long total = out.stream().filter(s -> ref.matcher(core(s)).find()).count();
                        if (local != total) { safe = false; break; }
                    }
                }
            }
            if (!safe) continue;

            int savedBytes = 0;
            Set<String> savedLanes = new HashSet<>();
            for (int i = 0; i < saves; i++) {
                Set<String> sv = lanes(code.get(i).substring(5));
                if (sv.isEmpty() || !Collections.disjoint(savedLanes, sv)) { safe = false; break; }
                savedLanes.addAll(sv);
                savedBytes += sv.size();
            }
            if (!safe) continue;

            Map<Integer, Integer> depths = AsmPatterns.saveRemovalStackDepths(codeInsts, body, bodyEnd);
            if (depths == null || depths.size() != bodyEnd - body) continue;

            Set<String> callees = new LinkedHashSet<>();
            Set<String> bodyTouched = new HashSet<>();
            boolean hasBadXsp = false;
            List<int[]> backEdges = new ArrayList<>();

            for (int i = body; i < bodyEnd && safe; i++) {
                String s = code.get(i);
                var n = codeInsts.get(i);
                if (s.endsWith(":")) continue;
                if (n.op().matches("jr|jrl|jp")) {
                    String tgt = n.right().isEmpty() ? n.left() : n.right();
                    Integer tIdx = labelIdx.get(tgt);
                    if (tIdx == null) { safe = false; break; }
                    if (tIdx <= i) backEdges.add(new int[]{tIdx, i});
                    continue;
                }
                if (n.op().equals("call") || n.op().equals("calr")) {
                    if (!AsmPatterns.isGlobalName(n.left())) { safe = false; break; }
                    callees.add(n.left());
                    continue;
                }
                if (n.op().matches("ret|reti|retd")) { safe = false; break; }
                if (s.matches("(?:ldirw?|lddrw?) \\(xde[+-]\\),\\s*\\(xhl[+-]\\)")) {
                    bodyTouched.addAll(lanes("bc"));
                    bodyTouched.addAll(lanes("xde"));
                    bodyTouched.addAll(lanes("xhl"));
                    continue;
                }
                var eff = AsmPatterns.memoryImmediateEffect(n);
                boolean knownOp = AsmPatterns.dataflowInstruction(eff, s)
                    || isExtraSafeDataflow(n, s);
                if (!knownOp) { safe = false; break; }
                bodyTouched.addAll(touched(s));
                if (s.contains("xsp") && AsmPatterns.saveStackAdjustment(n) == 0) {
                    if (n.op().equals("lda")) {
                        // Allowed only if escapedFrameBytes later proves it stays below `frame`.
                        continue;
                    }
                    String without = PATTERN_XSP_SLOT.matcher(s).replaceAll("");
                    if (without.contains("xsp")) { hasBadXsp = true; safe = false; break; }
                    Matcher refs = PATTERN_XSP_SLOT.matcher(s);
                    int count = 0;
                    while (refs.find()) {
                        count++;
                        int norm = Integer.parseInt(refs.group(1)) - depths.get(i);
                        int w = AsmPatterns.stackAccessWidth(n);
                        if (w == 0 || (norm < frame && norm + w > frame)
                                || (norm >= frame && norm < frame + savedBytes + 4)) {
                            hasBadXsp = true; safe = false; break;
                        }
                    }
                    if (count > 1) { hasBadXsp = true; safe = false; break; }
                }
            }
            if (!safe || hasBadXsp) continue;

            // Discover all free Q-word hosts in cost order: CALLER_FREE (leaf only), ALREADY_X, GROW_PUSH.
            boolean isLeaf = callees.isEmpty();
            boolean hasScratchAbi = abiLine.contains("clobbers=xwa,xhl");
            boolean returnsI32 = abiLine.contains("return=i32");
            List<QHost> hosts = new ArrayList<>();
            for (HostKind wantKind : List.of(HostKind.CALLER_FREE, HostKind.ALREADY_X, HostKind.GROW_PUSH)) {
                for (String pair : PAIRS) {
                    String q = "q" + pair;
                    Set<String> upper = lanes(q);
                    if (!Collections.disjoint(bodyTouched, upper)) continue;
                    if (wantKind == HostKind.CALLER_FREE) {
                        if (!isLeaf || !hasScratchAbi) continue;
                        if (!(pair.equals("wa") || (pair.equals("hl") && !returnsI32))) continue;
                        if (!Collections.disjoint(savedLanes, upper)) continue;
                        hosts.add(new QHost(pair, q, qHighByte(pair), qLowByte(pair), HostKind.CALLER_FREE, -1));
                    } else if (wantKind == HostKind.ALREADY_X) {
                        int idx = code.subList(0, saves).indexOf("push x" + pair);
                        if (idx < 0) continue;
                        if (!allCalleesPreserve(out, callees, upper)) continue;
                        hosts.add(new QHost(pair, q, qHighByte(pair), qLowByte(pair), HostKind.ALREADY_X, idx));
                    } else {
                        int idx = code.subList(0, saves).indexOf("push " + pair);
                        if (idx < 0 || !Collections.disjoint(savedLanes, upper)) continue;
                        if (!allCalleesPreserve(out, callees, upper)) continue;
                        hosts.add(new QHost(pair, q, qHighByte(pair), qLowByte(pair), HostKind.GROW_PUSH, idx));
                    }
                }
            }
            if (hosts.isEmpty()) continue;

            // Track planned transformations before mutating `out`
            Map<Integer, String> lineRewrites = new HashMap<>(); // codeIdx -> new core instruction
            Set<Integer> grownSaves = new HashSet<>();           // saveIndex (push pair -> push xpair)
            Set<Integer> removedBankSaves = new HashSet<>();     // saveIndex (push rwa1 -> deleted)
            List<QHost> remainingHosts = new ArrayList<>(hosts);

            // ---- Phase 1: Promote hot private stack spill slots (xsp+N) to free Q words / Q byte lanes ----
            int escaped = frame > 0
                ? AsmPatterns.escapedFrameBytes(out, start, codeInsts, positions, saves, bodyEnd, frame, depths)
                : -1;
            if (frame > 0 && escaped >= 0 && escaped < frame) {
                // Collect every frame access [norm, norm+w) inside [0, frame)
                boolean[] byteForbidden = new boolean[frame];
                boolean[] wordAt = new boolean[frame];
                List<SlotAccess> allFrameAccesses = new ArrayList<>();
                for (int i = body; i < bodyEnd; i++) {
                    String s = code.get(i);
                    var n = codeInsts.get(i);
                    if (!s.contains("(xsp+") || n.op().equals("lda")) continue;
                    Matcher m = PATTERN_XSP_SLOT.matcher(s);
                    if (!m.find()) continue;
                    int rawOff = Integer.parseInt(m.group(1));
                    int norm = rawOff - depths.get(i);
                    if (norm < 0 || norm >= frame) continue;
                    int w = AsmPatterns.stackAccessWidth(n);
                    if (w <= 0 || norm + w > frame) {
                        for (int b = Math.max(0, norm); b < Math.min(frame, norm + Math.max(1, w)); b++)
                            byteForbidden[b] = true;
                        continue;
                    }
                    if (w > 2) {
                        for (int b = norm; b < norm + w; b++) byteForbidden[b] = true;
                        continue;
                    }
                    if (w == 2) wordAt[norm] = true;
                    boolean memIsLeft = AsmPatterns.stackMemory(n.left());
                    boolean pureWrite = memIsLeft && (n.op().equals("ld") || n.op().equals("ldb") || n.op().equals("ldw"));
                    allFrameAccesses.add(new SlotAccess(i, norm, w * 8, memIsLeft, pureWrite));
                }
                // Detect overlapping misaligned word accesses (e.g. word at k and word at k+1)
                for (int k = 0; k + 1 < frame; k++) {
                    if (wordAt[k] && wordAt[k + 1]) {
                        byteForbidden[k] = true;
                        byteForbidden[k + 1] = true;
                        if (k + 2 < frame) byteForbidden[k + 2] = true;
                    }
                }
                // Partition [escaped, frame) into disjoint 1-byte and 2-byte candidate slots
                List<StackSlot> byteSlots = new ArrayList<>();
                List<StackSlot> wordSlots = new ArrayList<>();
                for (int off = escaped; off < frame; ) {
                    if (byteForbidden[off]) { off++; continue; }
                    if (wordAt[off]) {
                        if (off + 1 < frame && !byteForbidden[off + 1]) {
                            StackSlot sl = new StackSlot(off, 2);
                            for (SlotAccess a : allFrameAccesses)
                                if (a.normOff() >= off && a.normOff() < off + 2) sl.accesses.add(a);
                            if (eligibleStackSlot(sl, codeInsts, positions, out, body, bodyEnd, labelIdx, backEdges))
                                wordSlots.add(sl);
                        }
                        off += 2;
                    } else {
                        StackSlot sl = new StackSlot(off, 1);
                        for (SlotAccess a : allFrameAccesses)
                            if (a.normOff() == off) sl.accesses.add(a);
                        if (!sl.accesses.isEmpty()
                                && eligibleStackSlot(sl, codeInsts, positions, out, body, bodyEnd, labelIdx, backEdges))
                            byteSlots.add(sl);
                        off++;
                    }
                }
                byteSlots.sort((a, b) -> Integer.compare(b.weightedScore, a.weightedScore));
                wordSlots.sort((a, b) -> Integer.compare(b.weightedScore, a.weightedScore));

                // Greedily assign free Q hosts to the highest-scoring word slot OR pair of byte slots
                int bIdx = 0, wIdx = 0;
                List<QHost> unusedAfterSlots = new ArrayList<>();
                for (QHost host : remainingHosts) {
                    int bytePairScore = 0, bytePairRefs = 0;
                    if (bIdx < byteSlots.size()) {
                        bytePairScore += byteSlots.get(bIdx).weightedScore;
                        bytePairRefs += byteSlots.get(bIdx).accesses.size();
                        if (bIdx + 1 < byteSlots.size()) {
                            bytePairScore += byteSlots.get(bIdx + 1).weightedScore;
                            bytePairRefs += byteSlots.get(bIdx + 1).accesses.size();
                        }
                    }
                    int wordScore = wIdx < wordSlots.size() ? wordSlots.get(wIdx).weightedScore : 0;
                    int wordRefs = wIdx < wordSlots.size() ? wordSlots.get(wIdx).accesses.size() : 0;
                    if (bytePairScore == 0 && wordScore == 0) { unusedAfterSlots.add(host); continue; }

                    boolean pickBytes = bytePairScore >= wordScore;
                    int bestScore = pickBytes ? bytePairScore : wordScore;
                    int bestRefs = pickBytes ? bytePairRefs : wordRefs;
                    boolean profitable = host.kind() != HostKind.GROW_PUSH
                        ? bestRefs >= 1
                        : (bestRefs >= 2 || bestScore >= 4);
                    if (!profitable) { unusedAfterSlots.add(host); continue; }

                    if (pickBytes) {
                        assignByteSlot(byteSlots.get(bIdx++), host.lo(), codeInsts, positions, out, lineRewrites);
                        if (bIdx < byteSlots.size())
                            assignByteSlot(byteSlots.get(bIdx++), host.hi(), codeInsts, positions, out, lineRewrites);
                    } else {
                        assignWordSlot(wordSlots.get(wIdx++), host, codeInsts, positions, out, lineRewrites);
                    }
                    if (host.kind() == HostKind.GROW_PUSH) grownSaves.add(host.saveIndex());
                }
                remainingHosts = unusedAfterSlots;
            }

            // ---- Phase 2: Reassign remaining banked homes (rwa1..rhl2 + byte aliases) to remaining free Q hosts ----
            Map<String, String> bankRenames = new LinkedHashMap<>();
            if (!remainingHosts.isEmpty()) {
                for (int bankSave = 0; bankSave < saves && !remainingHosts.isEmpty(); bankSave++) {
                    String bank = code.get(bankSave).substring(5);
                    if (!bank.matches("r(?:wa|bc|de|hl)[12]")) continue;
                    String bankPair = bank.substring(1, 3), bankNumber = bank.substring(3);
                    String highAlias = "r" + bankPair.charAt(0) + bankNumber;
                    String lowAlias = "r" + bankPair.charAt(1) + bankNumber;
                    Set<String> srcLanes = lanes(bank);
                    Set<String> names = Set.of(bank, highAlias, lowAlias);
                    boolean eligible = true, byteUse = false;
                    int uses = 0;
                    for (int i = body; i < bodyEnd; i++) {
                        String s = lineRewrites.getOrDefault(i, code.get(i));
                        if (Collections.disjoint(touched(s), srcLanes)) continue;
                        var n = AsmPatterns.parseCore(s);
                        String home = homeOperand(n, srcLanes, bank, highAlias, lowAlias);
                        if (home == null || !legalEnhancedBankUse(n, home, bank)) { eligible = false; break; }
                        byteUse |= !home.equals(bank);
                        uses++;
                    }
                    if (!eligible || uses == 0) continue;
                    if (!bankDefinedBeforeReads(code, codeInsts, body, bodyEnd, labelIdx, srcLanes, names)) continue;

                    QHost host = remainingHosts.remove(0);
                    bankRenames.put(bank, host.word());
                    if (byteUse) {
                        bankRenames.put(highAlias, host.hi());
                        bankRenames.put(lowAlias, host.lo());
                    }
                    if (host.kind() == HostKind.GROW_PUSH) grownSaves.add(host.saveIndex());
                    removedBankSaves.add(bankSave);
                }
            }

            if (lineRewrites.isEmpty() && bankRenames.isEmpty()) continue;

            // Verify incoming stack argument offsets remain in range if savedBytes changes
            int savedDelta = 2 * grownSaves.size() - 2 * removedBankSaves.size();
            if (savedDelta != 0) {
                boolean offsetsOk = true;
                for (int i = body; i < bodyEnd && offsetsOk; i++) {
                    if (lineRewrites.containsKey(i)) continue;
                    String s = code.get(i);
                    if (!s.contains("(xsp+")) continue;
                    Matcher m = PATTERN_XSP_SLOT.matcher(s);
                    while (m.find()) {
                        int rawOff = Integer.parseInt(m.group(1));
                        int norm = rawOff - depths.get(i);
                        if (norm >= frame + savedBytes + 4) {
                            int shifted = rawOff + savedDelta;
                            if (shifted < 0 || shifted > 32767) { offsetsOk = false; break; }
                        }
                    }
                }
                if (!offsetsOk) continue;
            }

            // Commit prologue / epilogue save changes
            for (int lowSave : grownSaves) {
                String pair = code.get(lowSave).substring(5);
                out.set(positions.get(lowSave), AsmPatterns.emit(out.get(positions.get(lowSave)), "push x" + pair));
                out.set(positions.get(last - 1 - lowSave), AsmPatterns.emit(out.get(positions.get(last - 1 - lowSave)), "pop x" + pair));
            }
            // Commit stack-slot rewrites, incoming-arg offset shifts, and banked-home renames in body
            for (int i = body; i < bodyEnd; i++) {
                int at = positions.get(i);
                String raw = out.get(at);
                if (lineRewrites.containsKey(i)) {
                    raw = AsmPatterns.emit(raw, lineRewrites.get(i));
                } else if (savedDelta != 0 && code.get(i).contains("(xsp+")) {
                    int comment = raw.indexOf(';');
                    String insn = comment < 0 ? raw : raw.substring(0, comment);
                    Matcher m = PATTERN_XSP_SLOT.matcher(insn);
                    StringBuffer sb = new StringBuffer();
                    boolean changed = false;
                    while (m.find()) {
                        int rawOff = Integer.parseInt(m.group(1));
                        int norm = rawOff - depths.get(i);
                        if (norm >= frame + savedBytes + 4) {
                            m.appendReplacement(sb, "(xsp+" + (rawOff + savedDelta) + ")");
                            changed = true;
                        } else {
                            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                        }
                    }
                    if (changed) {
                        m.appendTail(sb);
                        raw = sb.toString() + (comment < 0 ? "" : raw.substring(comment));
                    }
                }
                if (!bankRenames.isEmpty()) {
                    int comment = raw.indexOf(';');
                    String insn = comment < 0 ? raw : raw.substring(0, comment);
                    for (var e : bankRenames.entrySet())
                        insn = token(e.getKey()).matcher(insn).replaceAll(e.getValue());
                    raw = insn + (comment < 0 ? "" : raw.substring(comment));
                }
                out.set(at, raw);
            }
            // Remove eliminated banked saves from prologue/epilogue in descending line order
            if (!removedBankSaves.isEmpty()) {
                Set<Integer> removeLines = new HashSet<>();
                for (int bs : removedBankSaves) {
                    removeLines.add(positions.get(bs));
                    removeLines.add(positions.get(last - 1 - bs));
                }
                for (int i = end - 1; i > start; i--)
                    if (removeLines.contains(i)) AsmPatterns.removeInstruction(out, i);
            }
            totalTokenLines = null;
        }
        return out;
    }

    static boolean isExtraSafeDataflow(AsmPatterns.Instruction n, String core) {
        if (!n.op().matches("neg|cpl|rl|rr|rlc|rrc|incb|decb|incw|decw|set|res|chg")) return false;
        if (core.matches(".*\\b(?:sr|rfp|f|sp|qsp)\\b.*")) return false;
        if (core.indexOf('(') >= 0 && core.matches(".*\\([^)]*(?:[+-]{2}|[+-]\\s*\\)|[+-]:|:[+-]|\\(\\s*[+-]).*")) return false;
        return true;
    }

    private static boolean allCalleesPreserve(List<String> lines, Set<String> callees, Set<String> upper) {
        for (String callee : callees) {
            if (!AsmPatterns.calleePreservesBytes(lines, callee, upper, new HashSet<>())) return false;
        }
        return true;
    }

    private static boolean eligibleStackSlot(StackSlot sl, List<AsmPatterns.Instruction> codeInsts,
                                             List<Integer> positions, List<String> out,
                                             int body, int bodyEnd, Map<String, Integer> labelIdx,
                                             List<int[]> backEdges) {
        if (sl.accesses.isEmpty()) return false;
        boolean hasWrite = false;
        for (SlotAccess a : sl.accesses) {
            hasWrite |= a.pureWrite();
            String dummyTarget = a.bits() == 16 ? "qbc" : "qc";
            if (rewriteSlotAccess(codeInsts.get(a.codeIdx()), out.get(positions.get(a.codeIdx())),
                    dummyTarget, a.bits(), a.memIsLeft()) == null) return false;
        }
        if (!hasWrite) return false;
        if (!slotDefinedBeforeReads(codeInsts, body, bodyEnd, labelIdx, sl)) return false;
        int score = 0;
        for (SlotAccess a : sl.accesses) {
            int w = 1;
            for (int[] be : backEdges) if (a.codeIdx() >= be[0] && a.codeIdx() <= be[1]) { w = 4; break; }
            score += w;
        }
        sl.weightedScore = score;
        return true;
    }

    private static void assignByteSlot(StackSlot sl, String qByte, List<AsmPatterns.Instruction> codeInsts,
                                       List<Integer> positions, List<String> out, Map<Integer, String> rewrites) {
        for (SlotAccess a : sl.accesses) {
            String rw = rewriteSlotAccess(codeInsts.get(a.codeIdx()), out.get(positions.get(a.codeIdx())),
                qByte, 8, a.memIsLeft());
            rewrites.put(a.codeIdx(), rw);
        }
    }

    private static void assignWordSlot(StackSlot sl, QHost host, List<AsmPatterns.Instruction> codeInsts,
                                       List<Integer> positions, List<String> out, Map<Integer, String> rewrites) {
        for (SlotAccess a : sl.accesses) {
            String target = a.bits() == 16 ? host.word()
                : (a.normOff() == sl.offset ? host.lo() : host.hi());
            String rw = rewriteSlotAccess(codeInsts.get(a.codeIdx()), out.get(positions.get(a.codeIdx())),
                target, a.bits(), a.memIsLeft());
            rewrites.put(a.codeIdx(), rw);
        }
    }
}