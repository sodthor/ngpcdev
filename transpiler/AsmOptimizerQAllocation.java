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

    // ------------------------------------------------------------------ LLVM banked/ordinary stack-slot allocator

    private record FullHostSpec(String x32, String lo16, String hi16,
                                String b0, String b1, String b2, String b3,
                                boolean ordinary) {}

    private static final List<FullHostSpec> ORD_FULL_HOSTS = List.of(
        new FullHostSpec("xbc", "bc", "qbc", "c", "b", "qc", "qb", true),
        new FullHostSpec("xde", "de", "qde", "e", "d", "qe", "qd", true),
        new FullHostSpec("xix", "ix", "qix", "ixl", "ixh", "qixl", "qixh", true),
        new FullHostSpec("xiy", "iy", "qiy", "iyl", "iyh", "qiyl", "qiyh", true),
        new FullHostSpec("xiz", "iz", "qiz", "izl", "izh", "qizl", "qizh", true)
    );

    private static final List<FullHostSpec> BANK_FULL_HOSTS = List.of(
        new FullHostSpec("xwa1", "rwa1", "qwa1", "ra1", "rw1", "qa1", "qw1", false),
        new FullHostSpec("xbc1", "rbc1", "qbc1", "rc1", "rb1", "qc1", "qb1", false),
        new FullHostSpec("xde1", "rde1", "qde1", "re1", "rd1", "qe1", "qd1", false),
        new FullHostSpec("xhl1", "rhl1", "qhl1", "rl1", "rh1", "ql1", "qh1", false),
        new FullHostSpec("xwa2", "rwa2", "qwa2", "ra2", "rw2", "qa2", "qw2", false),
        new FullHostSpec("xbc2", "rbc2", "qbc2", "rc2", "rb2", "qc2", "qb2", false),
        new FullHostSpec("xde2", "rde2", "qde2", "re2", "rd2", "qe2", "qd2", false),
        new FullHostSpec("xhl2", "rhl2", "qhl2", "rl2", "rh2", "ql2", "qh2", false)
    );

    private static final List<FullHostSpec> BANK3_FULL_HOSTS = List.of(
        new FullHostSpec("xwa3", "rwa3", "qwa3", "ra3", "rw3", "qa3", "qw3", false),
        new FullHostSpec("xbc3", "rbc3", "qbc3", "rc3", "rb3", "qc3", "qb3", false),
        new FullHostSpec("xde3", "rde3", "qde3", "re3", "rd3", "qe3", "qd3", false),
        new FullHostSpec("xhl3", "rhl3", "qhl3", "rl3", "rh3", "ql3", "qh3", false)
    );

    private static List<FullHostSpec> activeBankHosts() {
        if (!BankRegisterConfig.enabled()) return BANK_FULL_HOSTS;
        var res = new ArrayList<>(BANK_FULL_HOSTS);
        res.addAll(BANK3_FULL_HOSTS);
        return res;
    }

    private record BankSlotAccess(int codeIdx, int normOff, int bits, boolean memIsLeft,
                                  boolean pureWrite, boolean readOnly) {}

    private static final class BankCandidateSlot {
        final int offset;       // normalized offset relative to XSP at body entry (depth=0)
        final int size;         // 1, 2, or 4
        final boolean incoming; // true iff offset >= frame + savedBytes + 4 (read-only)
        final List<BankSlotAccess> accesses = new ArrayList<>();
        int weightedCycles;
        int rawBytes;
        int loopRefs;
        BankCandidateSlot(int offset, int size, boolean incoming) {
            this.offset = offset;
            this.size = size;
            this.incoming = incoming;
        }
    }

    private record BankHalfPack(BankCandidateSlot word, BankCandidateSlot byteLo, BankCandidateSlot byteHi,
                                int weightedCycles, int rawBytes, int loopRefs,
                                int preloadCy, int preloadBy) {}

    private record ArgPreload(int origNormOff, int bits, String targetReg, boolean directShort) {}

    private static boolean isShort32(String reg) {
        return reg.equals("xwa") || reg.equals("xbc") || reg.equals("xde")
            || reg.equals("xhl") || reg.equals("xix") || reg.equals("xiy") || reg.equals("xiz");
    }

    private static boolean isAnyShortReg(String reg, int bits) {
        return bits == 32 ? isShort32(reg) : isShortReg(reg, bits);
    }

    private static String rewriteBankSlotAccess(AsmPatterns.Instruction n, String rawLine,
                                                String targetReg, int bits, boolean memIsLeft) {
        String op = n.op();
        if (op.equals("ld")) {
            if (!memIsLeft) return isAnyShortReg(n.left(), bits) ? "ld " + n.left() + ", " + targetReg : null;
            return isAnyShortReg(n.right(), bits) ? "ld " + targetReg + ", " + n.right() : null;
        }
        if ((op.equals("ldb") && bits == 8 || op.equals("ldw") && bits == 16) && memIsLeft) {
            var imm = AsmOptimizer.parseAsmImmediate(n.right());
            return imm.isPresent() && immFits(imm.getAsLong(), bits)
                ? "ld " + targetReg + ", " + rawRightOperand(rawLine) : null;
        }
        if (op.matches("add|sub|adc|sbc|and|or|xor|cp") && !memIsLeft) {
            return isAnyShortReg(n.left(), bits) ? op + " " + n.left() + ", " + targetReg : null;
        }
        if (memIsLeft && ((bits == 8 && op.matches("cpb|addb|subb|andb|orb|xorb"))
                || (bits == 16 && op.matches("cpw|addw|subw|andw|orw|xorw")))) {
            var imm = AsmOptimizer.parseAsmImmediate(n.right());
            if (imm.isEmpty() || !immFits(imm.getAsLong(), bits)) return null;
            return op.substring(0, op.length() - 1) + " " + targetReg + ", " + rawRightOperand(rawLine);
        }
        if (!memIsLeft && bits == 8 && (op.equals("incb") || op.equals("decb")) && n.left().matches("[1-8]")) {
            return (op.equals("incb") ? "inc " : "dec ") + n.left() + ", " + targetReg;
        }
        if (!memIsLeft && bits == 16 && (op.equals("incw") || op.equals("decw")) && n.left().matches("[1-8]")) {
            return (op.equals("incw") ? "inc " : "dec ") + n.left() + ", " + targetReg;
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

    /** Exact O(N) forward must-be-defined proof for a 1-, 2-, or 4-byte local stack slot. */
    private static boolean bankSlotDefinedBeforeReads(List<AsmPatterns.Instruction> codeInsts,
                                                      int body, int bodyEnd,
                                                      Map<String, Integer> labels,
                                                      BankCandidateSlot slot) {
        int len = bodyEnd - body;
        int[] defIn = new int[len];
        Arrays.fill(defIn, -1);
        Map<Integer, BankSlotAccess> byIdx = new HashMap<>();
        for (BankSlotAccess a : slot.accesses) byIdx.put(a.codeIdx(), a);
        var work = new ArrayDeque<Integer>();
        defIn[0] = 0;
        work.add(body);
        while (!work.isEmpty()) {
            int i = work.removeFirst();
            if (i < body || i >= bodyEnd) continue;
            int mask = defIn[i - body];
            BankSlotAccess acc = byIdx.get(i);
            if (acc != null) {
                int rel = acc.normOff() - slot.offset;
                int bytes = acc.bits() / 8;
                int accMask = ((1 << bytes) - 1) << rel;
                if (acc.pureWrite()) {
                    mask |= accMask;
                } else if ((mask & accMask) != accMask) {
                    return false;
                }
            }
            var n = codeInsts.get(i);
            if (n.op().matches("jr|jrl|jp")) {
                Integer target = labels.get(n.right().isEmpty() ? n.left() : n.right());
                if (target == null || target < body || target >= bodyEnd) return false;
                int ti = target - body;
                if (defIn[ti] == -1) {
                    defIn[ti] = mask;
                    work.add(target);
                } else if ((defIn[ti] & mask) != defIn[ti]) {
                    defIn[ti] &= mask;
                    work.add(target);
                }
                if (n.right().isEmpty()) continue;
            }
            if (i + 1 < bodyEnd) {
                int ni = i + 1 - body;
                if (defIn[ni] == -1) {
                    defIn[ni] = mask;
                    work.add(i + 1);
                } else if ((defIn[ni] & mask) != defIn[ni]) {
                    defIn[ni] &= mask;
                    work.add(i + 1);
                }
            }
        }
        return true;
    }

    /** Conservative local CFG proof that all condition flags are dead after `fromIdx`. */
    private static boolean bankFlagsDeadAfter(List<String> code, List<AsmPatterns.Instruction> insts,
                                              int fromIdx, int body, int bodyEnd,
                                              Map<String, Integer> labels) {
        var seen = new HashSet<Integer>();
        var work = new ArrayDeque<Integer>();
        if (fromIdx + 1 >= bodyEnd) return false;
        work.add(fromIdx + 1);
        while (!work.isEmpty()) {
            int i = work.removeFirst();
            if (i < body || i >= bodyEnd || !seen.add(i)) continue;
            if (seen.size() > 4096) return false;
            String s = code.get(i);
            if (s.endsWith(":")) { work.add(i + 1); continue; }
            var n = insts.get(i);
            String op = n.op();
            if (op.equals("ret") || op.equals("callc") || op.equals("callh") || op.equals("scc")
                    || op.equals("adc") || op.equals("sbc") || op.equals("rlc") || op.equals("rrc")) {
                return false;
            }
            if (op.equals("call") || op.equals("calr")) continue;
            if (op.matches("jr|jrl|jp")) {
                if (!n.right().isEmpty()) return false;
                Integer t = labels.get(n.left());
                if (t == null) return false;
                work.add(t);
                continue;
            }
            if (op.matches("cp|cpb|cpw|add|sub|and|or|xor|addb|subb|andb|orb|xorb|addw|subw|andw|orw|xorw|incb|decb|incw|decw|neg")) {
                continue;
            }
            if (op.matches("ld|ldb|ldw|lda|push|pushw|pop|extz|exts|set|res")) {
                work.add(i + 1);
                continue;
            }
            if ((op.equals("inc") || op.equals("dec")) && AsmPatterns.registerBytes(n.right()).size() >= 2) {
                work.add(i + 1);
                continue;
            }
            return false;
        }
        return true;
    }

    /** Conservative O(N) proof that scratch `a` (8), `wa` (16), or `xwa` (32) is dead at `body`. */
    private static boolean xwaDeadAtEntry(List<String> code, List<AsmPatterns.Instruction> insts,
                                          int body, int bodyEnd, Map<String, Integer> labels, int bits) {
        int fullMask = bits == 32 ? 0xF : (bits == 16 ? 0x3 : 0x1);
        int len = bodyEnd - body;
        int[] seenMask = new int[len];
        var work = new ArrayDeque<int[]>();
        work.add(new int[]{body, fullMask});
        while (!work.isEmpty()) {
            int[] st = work.removeFirst();
            int i = st[0], live = st[1];
            if (i < body || i >= bodyEnd) continue;
            int idx = i - body;
            int added = live & ~seenMask[idx];
            if (added == 0) continue;
            seenMask[idx] |= added;
            live = added;
            String s = code.get(i);
            if (s.endsWith(":")) {
                if (i + 1 < bodyEnd) work.add(new int[]{i + 1, live});
                continue;
            }
            var n = insts.get(i);
            String op = n.op();
            if (op.equals("call") || op.equals("calr")) {
                // Scratch XWA is caller-clobbered; a call kills it without reading it.
                continue;
            }
            if (op.matches("jr|jrl|jp")) {
                Integer t = labels.get(n.right().isEmpty() ? n.left() : n.right());
                if (t == null) return false;
                work.add(new int[]{t, live});
                if (!n.right().isEmpty() && i + 1 < bodyEnd) work.add(new int[]{i + 1, live});
                continue;
            }
            int readMask = waLaneMask(n.right());
            if (!op.equals("ld") && !op.equals("lda")) readMask |= waLaneMask(n.left());
            if (op.equals("ld") && n.left().contains("(")) readMask |= waLaneMask(n.left());
            if (op.matches("mul|muls|div|divs") && waLaneMask(n.left()) != 0) readMask |= 0xF;
            if ((live & readMask) != 0) return false;
            int killMask = 0;
            if ((op.equals("ld") || op.equals("lda")) && !n.left().contains("(")) {
                killMask = waLaneMask(n.left());
            } else if (op.equals("scc")) {
                killMask = waLaneMask(n.right());
            } else if (op.equals("extz") || op.equals("exts")) {
                if (n.left().equals("wa")) killMask = 0x2;
                else if (n.left().equals("xwa")) killMask = 0xC;
            }
            int nextLive = live & ~killMask;
            if (nextLive != 0 && i + 1 < bodyEnd) work.add(new int[]{i + 1, nextLive});
        }
        return true;
    }

    private static int waLaneMask(String operand) {
        int m = 0;
        for (String b : touched(operand)) {
            if (b.equals("wa0:0")) m |= 1;
            else if (b.equals("wa0:1")) m |= 2;
            else if (b.equals("wa0:2")) m |= 4;
            else if (b.equals("wa0:3")) m |= 8;
        }
        return m;
    }

    private static int bankEstSavedCycles(AsmPatterns.Instruction n, int bits) {
        if (bits == 32) return 20;
        String op = n.op();
        if (op.equals("incb") || op.equals("decb") || op.equals("incw") || op.equals("decw")) return 16;
        if (op.matches("ldb|cpb|addb|subb|andb|orb|xorb")) return 14;
        return 12;
    }

    private static int bankEstSavedBytes(AsmPatterns.Instruction n) {
        String op = n.op();
        if (op.equals("ldb") || op.equals("ldw")) return 2;
        if (op.matches("cpb|cpw")) {
            var imm = AsmOptimizer.parseAsmImmediate(n.right());
            return (imm.isPresent() && imm.getAsLong() >= 0 && imm.getAsLong() <= 7) ? 2 : 1;
        }
        return 1;
    }

    private static int bankPreloadCy(BankCandidateSlot sl, boolean directShort) {
        if (!sl.incoming) return 0;
        if (directShort) return sl.size == 4 ? 22 : 16;
        return sl.size == 4 ? 54 : 46;
    }

    private static int bankPreloadBy(BankCandidateSlot sl, boolean directShort) {
        if (!sl.incoming) return 0;
        return directShort ? 4 : 7;
    }

    private static boolean bankSlotEligible(BankCandidateSlot sl, List<String> code,
                                            List<AsmPatterns.Instruction> codeInsts,
                                            List<Integer> positions, List<String> out,
                                            int body, int bodyEnd, Map<String, Integer> labels,
                                            List<int[]> backEdges) {
        if (sl.accesses.isEmpty()) return false;
        boolean hasWrite = false;
        int wCy = 0, rBy = 0, lRefs = 0;
        for (BankSlotAccess a : sl.accesses) {
            if (sl.incoming && !a.readOnly()) return false;
            hasWrite |= a.pureWrite();
            var n = codeInsts.get(a.codeIdx());
            if ((n.op().equals("incw") || n.op().equals("decw"))
                    && !bankFlagsDeadAfter(code, codeInsts, a.codeIdx(), body, bodyEnd, labels)) {
                return false;
            }
            String dummy = a.bits() == 32 ? "xwa1" : (a.bits() == 16 ? "qwa1" : "qa1");
            if (rewriteBankSlotAccess(n, out.get(positions.get(a.codeIdx())), dummy, a.bits(), a.memIsLeft()) == null) {
                return false;
            }
            boolean inLoop = false;
            for (int[] be : backEdges) {
                if (a.codeIdx() >= be[0] && a.codeIdx() <= be[1]) { inLoop = true; break; }
            }
            if (inLoop) lRefs++;
            wCy += bankEstSavedCycles(n, a.bits()) * (inLoop ? 4 : 1);
            rBy += bankEstSavedBytes(n);
        }
        if (!sl.incoming) {
            if (!hasWrite) return false;
            if (!bankSlotDefinedBeforeReads(codeInsts, body, bodyEnd, labels, sl)) return false;
        }
        sl.weightedCycles = wCy;
        sl.rawBytes = rBy;
        sl.loopRefs = lRefs;
        return true;
    }

    private static void partitionBankSlots(List<BankSlotAccess> allAccesses, int rangeStart, int rangeEnd,
                                           boolean incoming, List<String> code,
                                           List<AsmPatterns.Instruction> codeInsts,
                                           List<Integer> positions, List<String> out,
                                           int body, int bodyEnd, Map<String, Integer> labels,
                                           List<int[]> backEdges,
                                           List<BankCandidateSlot> slots32,
                                           List<BankCandidateSlot> slots16,
                                           List<BankCandidateSlot> slots8) {
        int len = rangeEnd - rangeStart;
        if (len <= 0) return;
        boolean[] forbidden = new boolean[len];
        boolean[] longAt = new boolean[len];
        boolean[] wordAt = new boolean[len];
        List<BankSlotAccess> inRange = new ArrayList<>();
        for (BankSlotAccess a : allAccesses) {
            int w = a.bits() / 8;
            if (a.normOff() + w <= rangeStart || a.normOff() >= rangeEnd) continue;
            if (a.normOff() < rangeStart || a.normOff() + w > rangeEnd) {
                int lo = Math.max(rangeStart, a.normOff());
                int hi = Math.min(rangeEnd, a.normOff() + w);
                for (int p = lo; p < hi; p++) forbidden[p - rangeStart] = true;
                continue;
            }
            inRange.add(a);
            if (w == 4) longAt[a.normOff() - rangeStart] = true;
            else if (w == 2) wordAt[a.normOff() - rangeStart] = true;
        }
        for (int k = 0; k < len; k++) {
            if (longAt[k]) {
                for (int d = 1; d < 4 && k + d < len; d++) {
                    if (longAt[k + d] || (wordAt[k + d] && d != 2)) {
                        int span = Math.min(len, k + d + (longAt[k + d] ? 4 : 2));
                        for (int b = k; b < span; b++) forbidden[b] = true;
                    }
                }
            } else if (wordAt[k]) {
                if (k + 1 < len && (wordAt[k + 1] || longAt[k + 1])) {
                    int span = Math.min(len, k + 1 + (longAt[k + 1] ? 4 : 2));
                    for (int b = k; b < span; b++) forbidden[b] = true;
                }
            }
        }
        for (int k = 0; k < len; ) {
            if (forbidden[k]) { k++; continue; }
            int off = rangeStart + k;
            if (longAt[k]) {
                if (k + 3 < len && !forbidden[k + 1] && !forbidden[k + 2] && !forbidden[k + 3]) {
                    BankCandidateSlot sl = new BankCandidateSlot(off, 4, incoming);
                    boolean badSub = false;
                    for (BankSlotAccess a : inRange) {
                        int aw = a.bits() / 8;
                        if (a.normOff() >= off && a.normOff() + aw <= off + 4) {
                            int rel = a.normOff() - off;
                            if ((aw == 4 && rel == 0)
                                    || (aw == 2 && (rel == 0 || rel == 2))
                                    || (aw == 1 && rel >= 0 && rel <= 3)) {
                                sl.accesses.add(a);
                            } else {
                                badSub = true;
                            }
                        }
                    }
                    if (!badSub && bankSlotEligible(sl, code, codeInsts, positions, out, body, bodyEnd, labels, backEdges)) {
                        slots32.add(sl);
                    }
                }
                k += 4;
            } else if (wordAt[k]) {
                if (k + 1 < len && !forbidden[k + 1]) {
                    BankCandidateSlot sl = new BankCandidateSlot(off, 2, incoming);
                    for (BankSlotAccess a : inRange) {
                        int aw = a.bits() / 8;
                        if (a.normOff() >= off && a.normOff() + aw <= off + 2) sl.accesses.add(a);
                    }
                    if (bankSlotEligible(sl, code, codeInsts, positions, out, body, bodyEnd, labels, backEdges)) {
                        slots16.add(sl);
                    }
                }
                k += 2;
            } else {
                BankCandidateSlot sl = new BankCandidateSlot(off, 1, incoming);
                for (BankSlotAccess a : inRange) {
                    if (a.normOff() == off && a.bits() == 8) sl.accesses.add(a);
                }
                if (!sl.accesses.isEmpty()
                        && bankSlotEligible(sl, code, codeInsts, positions, out, body, bodyEnd, labels, backEdges)) {
                    slots8.add(sl);
                }
                k++;
            }
        }
    }

    private static BankHalfPack popBestBankHalf(List<BankCandidateSlot> slots16, List<BankCandidateSlot> slots8,
                                                boolean directWord, boolean directByte) {
        BankCandidateSlot w = slots16.isEmpty() ? null : slots16.get(0);
        BankCandidateSlot b0 = slots8.isEmpty() ? null : slots8.get(0);
        BankCandidateSlot b1 = slots8.size() >= 2 ? slots8.get(1) : null;
        if (w == null && b0 == null) return null;

        int netW = w == null ? Integer.MIN_VALUE : (w.weightedCycles - bankPreloadCy(w, directWord));
        int netB = Integer.MIN_VALUE;
        if (b0 != null) {
            netB = b0.weightedCycles - bankPreloadCy(b0, directByte);
            if (b1 != null) netB += b1.weightedCycles - bankPreloadCy(b1, directByte);
        }
        if (w != null && (b0 == null || netW >= netB)) {
            slots16.remove(0);
            return new BankHalfPack(w, null, null, w.weightedCycles, w.rawBytes, w.loopRefs,
                bankPreloadCy(w, directWord), bankPreloadBy(w, directWord));
        }
        slots8.remove(0);
        if (b1 != null) {
            slots8.remove(0);
            return new BankHalfPack(null, b0, b1,
                b0.weightedCycles + b1.weightedCycles,
                b0.rawBytes + b1.rawBytes,
                b0.loopRefs + b1.loopRefs,
                bankPreloadCy(b0, directByte) + bankPreloadCy(b1, directByte),
                bankPreloadBy(b0, directByte) + bankPreloadBy(b1, directByte));
        }
        return new BankHalfPack(null, b0, null, b0.weightedCycles, b0.rawBytes, b0.loopRefs,
            bankPreloadCy(b0, directByte), bankPreloadBy(b0, directByte));
    }

    private static void restoreBankHalf(BankHalfPack hp, List<BankCandidateSlot> slots16, List<BankCandidateSlot> slots8) {
        if (hp.word() != null) slots16.add(0, hp.word());
        if (hp.byteHi() != null) slots8.add(0, hp.byteHi());
        if (hp.byteLo() != null) slots8.add(0, hp.byteLo());
    }

    private static boolean bankHostProfitable(int wCy, int rBy, int lRefs, int oCy, int oBy, boolean zeroSave) {
        if (zeroSave) {
            if (oCy == 0) return wCy >= 12;
            return wCy > oCy + 16 && (rBy >= oBy || lRefs >= 2);
        }
        if (lRefs == 0) {
            return rBy >= oBy + 2 && wCy >= Math.max(oCy * 2, oCy + 24);
        }
        if (wCy < oCy + 24) return false;
        return rBy >= oBy || (lRefs >= 3 && wCy >= oCy * 3);
    }

    private static void commitBankByte(BankCandidateSlot sl, String reg8, boolean directShort,
                                       List<AsmPatterns.Instruction> codeInsts, List<Integer> positions,
                                       List<String> out, Map<Integer, String> rewrites, List<ArgPreload> preloads) {
        for (BankSlotAccess a : sl.accesses) {
            rewrites.put(a.codeIdx(),
                rewriteBankSlotAccess(codeInsts.get(a.codeIdx()), out.get(positions.get(a.codeIdx())), reg8, 8, a.memIsLeft()));
        }
        if (sl.incoming) preloads.add(new ArgPreload(sl.offset, 8, reg8, directShort));
    }

    private static void commitBankHalf(BankHalfPack hp, String w16, String hi8, String lo8,
                                       boolean directWord, boolean directByte,
                                       List<AsmPatterns.Instruction> codeInsts, List<Integer> positions,
                                       List<String> out, Map<Integer, String> rewrites, List<ArgPreload> preloads) {
        if (hp.word() != null) {
            BankCandidateSlot sl = hp.word();
            for (BankSlotAccess a : sl.accesses) {
                String target = a.bits() == 16 ? w16 : (a.normOff() == sl.offset ? lo8 : hi8);
                rewrites.put(a.codeIdx(),
                    rewriteBankSlotAccess(codeInsts.get(a.codeIdx()), out.get(positions.get(a.codeIdx())),
                        target, a.bits(), a.memIsLeft()));
            }
            if (sl.incoming) preloads.add(new ArgPreload(sl.offset, 16, w16, directWord));
        } else {
            commitBankByte(hp.byteLo(), lo8, directByte, codeInsts, positions, out, rewrites, preloads);
            if (hp.byteHi() != null) {
                commitBankByte(hp.byteHi(), hi8, directByte, codeInsts, positions, out, rewrites, preloads);
            }
        }
    }

    private static void commitBankLong(BankCandidateSlot sl, FullHostSpec fh,
                                       List<AsmPatterns.Instruction> codeInsts, List<Integer> positions,
                                       List<String> out, Map<Integer, String> rewrites, List<ArgPreload> preloads) {
        for (BankSlotAccess a : sl.accesses) {
            int rel = a.normOff() - sl.offset;
            String target;
            if (a.bits() == 32) {
                target = fh.x32();
            } else if (a.bits() == 16) {
                target = rel == 0 ? fh.lo16() : fh.hi16();
            } else {
                target = switch (rel) {
                    case 0 -> fh.b0();
                    case 1 -> fh.b1();
                    case 2 -> fh.b2();
                    default -> fh.b3();
                };
            }
            rewrites.put(a.codeIdx(),
                rewriteBankSlotAccess(codeInsts.get(a.codeIdx()), out.get(positions.get(a.codeIdx())),
                    target, a.bits(), a.memIsLeft()));
        }
        if (sl.incoming) preloads.add(new ArgPreload(sl.offset, 32, fh.x32(), fh.ordinary()));
    }

    private static boolean isProtectedFn(List<String> out, int start, int end) {
        for (int j = Math.max(0, start - 3); j < start; j++)
            if (out.get(j).startsWith(AsmOptimizer.PROTECTED_BEGIN)) return true;
        for (int j = start; j < end; j++)
            if (out.get(j).startsWith(AsmOptimizer.PROTECTED_BEGIN) || out.get(j).startsWith(AsmOptimizer.PROTECTED_END))
                return true;
        return false;
    }

    /**
     * LLVM ad-hoc stack-slot register allocator.
     * Promotes remaining hot private local slots (1/2/4-byte) and read-only incoming
     * stack arguments into:
     *  - Tier 0: zero-cost spare byte lanes and unused Q-halves of already-saved registers
     *  - Tier 1: grown bank-1/2 saves (`push rxxN` -> `push xxxN`, unlocking `qxxN` / `q[a..w]N`)
     *  - Tier 2: completely unused bank-0 ordinary registers (`xbc..xiz`, 2B push/pop)
     *  - Tier 3: completely unused bank-1/2 registers (`xwa1..xhl2`, packing 32-bit, dual-16, or quad-8)
     */
    static List<String> promoteBankStackSlots(List<String> lines) {
        var out = new ArrayList<>(lines);
        if (!lines.contains(AsmPatterns.BANK_ZERO_ABI)
                || lines.contains(AsmPatterns.PARTIAL_MODULE_MARKER)) {
            return out;
        }
        Map<String, Integer> totalTokenLines = null;
        Set<String> tokenScratch = new HashSet<>();
        List<FullHostSpec> bankHosts = activeBankHosts();

        for (int start = out.size() - 1; start >= 0; start--) {
            if (!AsmPatterns.isGlobalLabelRaw(out.get(start))) continue;
            int end = start + 1;
            while (end < out.size() && !AsmPatterns.isGlobalLabelRaw(out.get(end))
                    && !out.get(end).startsWith(AsmOptimizer.PROTECTED_END)
                    && !core(out.get(end)).equals("end")) end++;
            if (isProtectedFn(out, start, end)) continue;

            List<Integer> positions = new ArrayList<>();
            List<String> code = new ArrayList<>();
            List<AsmPatterns.Instruction> codeInsts = new ArrayList<>();
            boolean stable = true;
            for (int i = start + 1; i < end; i++) {
                String c = core(out.get(i));
                if (c.isEmpty()) continue;
                if (AsmPatterns.hasUnstableBankOp(c)) { stable = false; break; }
                positions.add(i);
                code.add(c);
                codeInsts.add(AsmPatterns.parseCore(c));
            }
            if (!stable || code.isEmpty()) continue;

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
            if (!safe || bodyEnd <= body) continue;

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
            Map<String, Integer> saveIdxByReg = new HashMap<>();
            for (int i = 0; i < saves; i++) {
                String reg = code.get(i).substring(5);
                Set<String> sv = lanes(reg);
                if (sv.isEmpty() || !Collections.disjoint(savedLanes, sv)) { safe = false; break; }
                savedLanes.addAll(sv);
                // Byte-register push occupies 2 bytes on TLCS-900/H stack.
                savedBytes += sv.size() == 1 ? 2 : sv.size();
                saveIdxByReg.put(reg, i);
            }
            if (!safe) continue;

            Map<Integer, Integer> depths = AsmPatterns.saveRemovalStackDepths(codeInsts, body, bodyEnd);
            if (depths == null || depths.size() != bodyEnd - body) continue;

            Set<String> callees = new LinkedHashSet<>();
            Set<String> bodyTouched = new HashSet<>();
            List<int[]> backEdges = new ArrayList<>();
            List<BankSlotAccess> allAccesses = new ArrayList<>();
            int argBase = frame + savedBytes + 4;
            int maxArgEnd = argBase;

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
                if (n.op().matches("ret|reti|retd|swi|halt|ei|di")) { safe = false; break; }
                if (s.matches("(?:ldirw?|lddrw?) \\(xde[+-]\\),\\s*\\(xhl[+-]\\)")) {
                    bodyTouched.addAll(lanes("bc"));
                    bodyTouched.addAll(lanes("xde"));
                    bodyTouched.addAll(lanes("xhl"));
                    continue;
                }
                var eff = AsmPatterns.memoryImmediateEffect(n);
                boolean knownOp = AsmPatterns.dataflowInstruction(eff, s) || isExtraSafeDataflow(n, s);
                if (!knownOp) { safe = false; break; }
                bodyTouched.addAll(touched(s));

                if (s.contains("xsp") && AsmPatterns.saveStackAdjustment(n) == 0) {
                    if (n.op().equals("lda")) continue; // checked by escapedFrameBytes below
                    String without = PATTERN_XSP_SLOT.matcher(s).replaceAll("");
                    if (without.contains("xsp")) { safe = false; break; }
                    Matcher refs = PATTERN_XSP_SLOT.matcher(s);
                    int count = 0, rawOff = 0;
                    while (refs.find()) {
                        count++;
                        rawOff = Integer.parseInt(refs.group(1));
                    }
                    if (count != 1) { safe = false; break; }
                    int norm = rawOff - depths.get(i);
                    int w = AsmPatterns.stackAccessWidth(n);
                    if (w <= 0) w = Math.max(lanes(n.left()).size(), lanes(n.right()).size());
                    if (w != 1 && w != 2 && w != 4) { safe = false; break; }
                    if ((norm < frame && norm + w > frame)
                            || (norm >= frame && norm < argBase)
                            || (norm < argBase && norm + w > argBase)) {
                        safe = false; break;
                    }
                    boolean memIsLeft = AsmPatterns.stackMemory(n.left());
                    String op = n.op();
                    boolean pureWrite = memIsLeft && (op.equals("ld") || op.equals("ldb") || op.equals("ldw"));
                    boolean readOnly = (!memIsLeft && !op.matches("incb|decb|incw|decw|set|res|chg|tset"))
                        || (memIsLeft && op.matches("cpb|cpw|pushw"));
                    allAccesses.add(new BankSlotAccess(i, norm, w * 8, memIsLeft, pureWrite, readOnly));
                    if (norm >= argBase && norm + w > maxArgEnd) maxArgEnd = norm + w;
                }
            }
            if (!safe || allAccesses.isEmpty()) continue;

            int escaped = frame > 0
                ? AsmPatterns.escapedFrameBytes(out, start, codeInsts, positions, saves, bodyEnd, frame, depths)
                : (AsmPatterns.frameAddressUnescaped(out, start) ? 0 : -1);
            if (escaped < 0) continue;

            List<BankCandidateSlot> slots32 = new ArrayList<>();
            List<BankCandidateSlot> slots16 = new ArrayList<>();
            List<BankCandidateSlot> slots8 = new ArrayList<>();
            if (frame > 0 && escaped < frame) {
                partitionBankSlots(allAccesses, escaped, frame, false, code, codeInsts, positions, out,
                    body, bodyEnd, labelIdx, backEdges, slots32, slots16, slots8);
            }
            boolean deadA = false, deadWA = false, deadXWA = false;
            if (maxArgEnd > argBase) {
                deadA = xwaDeadAtEntry(code, codeInsts, body, bodyEnd, labelIdx, 8);
                deadWA = deadA && xwaDeadAtEntry(code, codeInsts, body, bodyEnd, labelIdx, 16);
                deadXWA = deadWA && xwaDeadAtEntry(code, codeInsts, body, bodyEnd, labelIdx, 32);
                List<BankCandidateSlot> arg32 = new ArrayList<>(), arg16 = new ArrayList<>(), arg8 = new ArrayList<>();
                partitionBankSlots(allAccesses, argBase, maxArgEnd, true, code, codeInsts, positions, out,
                    body, bodyEnd, labelIdx, backEdges, arg32, arg16, arg8);
                // Keep incoming args that can beat at least the cheapest (direct-short) preload cost;
                // extended-target preloads are additionally filtered by deadXWA/deadWA/deadA below.
                if (deadXWA) slots32.addAll(arg32);
                if (deadWA) slots16.addAll(arg16);
                if (deadA) slots8.addAll(arg8);
            }

            // Filter out incoming args that cannot even beat the cheapest (direct-short) preload cost
            slots32.removeIf(sl -> sl.incoming && sl.weightedCycles <= bankPreloadCy(sl, true) + 12);
            slots16.removeIf(sl -> sl.incoming && sl.weightedCycles <= bankPreloadCy(sl, true) + 12);
            slots8.removeIf(sl -> sl.incoming && sl.weightedCycles <= bankPreloadCy(sl, true) + 12);
            if (slots32.isEmpty() && slots16.isEmpty() && slots8.isEmpty()) continue;

            Comparator<BankCandidateSlot> byGain = (a, b) -> {
                int na = a.weightedCycles - bankPreloadCy(a, false);
                int nb = b.weightedCycles - bankPreloadCy(b, false);
                int c = Integer.compare(nb, na);
                return c != 0 ? c : Integer.compare(b.accesses.size(), a.accesses.size());
            };
            slots32.sort(byGain);
            slots16.sort(byGain);
            slots8.sort(byGain);

            Map<Integer, String> lineRewrites = new HashMap<>();
            Set<Integer> grownSaves = new HashSet<>();
            List<String> newPushes = new ArrayList<>();
            List<ArgPreload> preloads = new ArrayList<>();
            Set<String> claimedLanes = new HashSet<>();

            // ---- Tier 0a: Zero-cost spare single bytes inside already-saved registers ----
            if (!slots8.isEmpty()) {
                List<String> freeBytes = new ArrayList<>();
                // Prefer short ordinary bytes (b, c, d, e) first, then index bytes, then bank-1/2 bytes
                for (FullHostSpec fh : ORD_FULL_HOSTS) {
                    if (!saveIdxByReg.containsKey(fh.lo16()) && !saveIdxByReg.containsKey(fh.x32())) continue;
                    for (String bReg : List.of(fh.b1(), fh.b0())) {
                        Set<String> bl = lanes(bReg);
                        if (Collections.disjoint(bodyTouched, bl) && Collections.disjoint(claimedLanes, bl)
                                && allCalleesPreserve(out, callees, bl)) {
                            freeBytes.add(bReg);
                        }
                    }
                }
                for (FullHostSpec fh : bankHosts) {
                    if (!saveIdxByReg.containsKey(fh.lo16()) && !saveIdxByReg.containsKey(fh.x32())) continue;
                    for (String bReg : List.of(fh.b1(), fh.b0())) {
                        Set<String> bl = lanes(bReg);
                        if (Collections.disjoint(bodyTouched, bl) && Collections.disjoint(claimedLanes, bl)
                                && allCalleesPreserve(out, callees, bl)) {
                            freeBytes.add(bReg);
                        }
                    }
                }
                for (String bReg : freeBytes) {
                    if (slots8.isEmpty()) break;
                    boolean direct = isShortReg(bReg, 8);
                    BankCandidateSlot sl = slots8.get(0);
                    int pCy = bankPreloadCy(sl, direct), pBy = bankPreloadBy(sl, direct);
                    if (!bankHostProfitable(sl.weightedCycles, sl.rawBytes, sl.loopRefs, pCy, pBy, true)) continue;
                    slots8.remove(0);
                    commitBankByte(sl, bReg, direct, codeInsts, positions, out, lineRewrites, preloads);
                    claimedLanes.addAll(lanes(bReg));
                }
            }

            // ---- Tier 0b: Zero-cost ALREADY_X bank-1/2 Q-halves ----
            for (FullHostSpec fh : bankHosts) {
                if (slots16.isEmpty() && slots8.isEmpty()) break;
                if (!saveIdxByReg.containsKey(fh.x32())) continue;
                Set<String> hiLanes = lanes(fh.hi16());
                if (!Collections.disjoint(bodyTouched, hiLanes) || !Collections.disjoint(claimedLanes, hiLanes)) continue;
                if (!allCalleesPreserve(out, callees, hiLanes)) continue;
                BankHalfPack hp = popBestBankHalf(slots16, slots8, false, false);
                if (hp == null) break;
                if (bankHostProfitable(hp.weightedCycles(), hp.rawBytes(), hp.loopRefs(), hp.preloadCy(), hp.preloadBy(), true)) {
                    commitBankHalf(hp, fh.hi16(), fh.b3(), fh.b2(), false, false,
                        codeInsts, positions, out, lineRewrites, preloads);
                    claimedLanes.addAll(hiLanes);
                } else {
                    restoreBankHalf(hp, slots16, slots8);
                }
            }

            // ---- Tier 1: Grow ALREADY-SAVED 16-bit bank-1/2 (`push rxxN` -> `push xxxN`, 0 extra code bytes, +12 cy) ----
            for (FullHostSpec fh : bankHosts) {
                if (slots16.isEmpty() && slots8.isEmpty()) break;
                Integer saveIdx = saveIdxByReg.get(fh.lo16());
                if (saveIdx == null) continue;
                Set<String> hiLanes = lanes(fh.hi16());
                if (!Collections.disjoint(bodyTouched, hiLanes) || !Collections.disjoint(savedLanes, hiLanes)
                        || !Collections.disjoint(claimedLanes, hiLanes)) continue;
                if (!allCalleesPreserve(out, callees, hiLanes)) continue;
                BankHalfPack hp = popBestBankHalf(slots16, slots8, false, false);
                if (hp == null) break;
                int oCy = 12 + hp.preloadCy(), oBy = hp.preloadBy();
                // Growing push rxxN -> push xxxN adds 0 code bytes (+12 cy once in prologue/epilogue).
                // Outside loops, accesses may sit on cold branches, so require a stronger margin.
                boolean ok = hp.loopRefs() > 0
                    ? (hp.weightedCycles() >= oCy + 24 && (hp.rawBytes() >= oBy + 1 || hp.loopRefs() >= 2))
                    : (hp.weightedCycles() >= oCy + 36 && hp.rawBytes() >= oBy + 3);
                if (ok) {
                    commitBankHalf(hp, fh.hi16(), fh.b3(), fh.b2(), false, false,
                        codeInsts, positions, out, lineRewrites, preloads);
                    grownSaves.add(saveIdx);
                    claimedLanes.addAll(hiLanes);
                } else {
                    restoreBankHalf(hp, slots16, slots8);
                }
            }

            // ---- Tier 2 (unused bank-0 ordinary) + Tier 3 (unused bank-1/2) full hosts ----
            List<FullHostSpec> fullHosts = new ArrayList<>();
            fullHosts.addAll(ORD_FULL_HOSTS);
            fullHosts.addAll(bankHosts);
            int i32 = 0;
            for (FullHostSpec fh : fullHosts) {
                if (i32 >= slots32.size() && slots16.isEmpty() && slots8.isEmpty()) break;
                Set<String> fullLanes = lanes(fh.x32());
                if (!Collections.disjoint(bodyTouched, fullLanes) || !Collections.disjoint(savedLanes, fullLanes)
                        || !Collections.disjoint(claimedLanes, fullLanes)) continue;
                if (!allCalleesPreserve(out, callees, fullLanes)) continue;

                int saveBy = fh.ordinary() ? 2 : 6;
                int saveCy32 = fh.ordinary() ? 26 : 62;
                int saveCy16 = fh.ordinary() ? 22 : 50;
                boolean dirW = fh.ordinary();
                boolean dirB = fh.ordinary() && isShortReg(fh.b0(), 8);

                BankCandidateSlot s32 = i32 < slots32.size() ? slots32.get(i32) : null;
                boolean ok32 = false;
                int net32 = Integer.MIN_VALUE;
                if (s32 != null) {
                    int oCy = saveCy32 + bankPreloadCy(s32, fh.ordinary());
                    int oBy = saveBy + bankPreloadBy(s32, fh.ordinary());
                    if (bankHostProfitable(s32.weightedCycles, s32.rawBytes, s32.loopRefs, oCy, oBy, false)) {
                        ok32 = true;
                        net32 = s32.weightedCycles - oCy;
                    }
                }

                BankHalfPack h1 = popBestBankHalf(slots16, slots8, dirW, dirB);
                BankHalfPack h2 = h1 != null ? popBestBankHalf(slots16, slots8, false, false) : null;

                boolean okDual = false;
                int netDual = Integer.MIN_VALUE;
                if (h1 != null && h2 != null) {
                    int cy = h1.weightedCycles() + h2.weightedCycles();
                    int by = h1.rawBytes() + h2.rawBytes();
                    int lr = h1.loopRefs() + h2.loopRefs();
                    int oCy = saveCy32 + h1.preloadCy() + h2.preloadCy();
                    int oBy = saveBy + h1.preloadBy() + h2.preloadBy();
                    if (bankHostProfitable(cy, by, lr, oCy, oBy, false)) {
                        okDual = true;
                        netDual = cy - oCy;
                    }
                }
                boolean okSingle = false;
                int netSingle = Integer.MIN_VALUE;
                if (h1 != null) {
                    int oCy = saveCy16 + h1.preloadCy();
                    int oBy = saveBy + h1.preloadBy();
                    if (bankHostProfitable(h1.weightedCycles(), h1.rawBytes(), h1.loopRefs(), oCy, oBy, false)) {
                        okSingle = true;
                        netSingle = h1.weightedCycles() - oCy;
                    }
                }

                if (!ok32 && !okDual && !okSingle) {
                    if (h2 != null) restoreBankHalf(h2, slots16, slots8);
                    if (h1 != null) restoreBankHalf(h1, slots16, slots8);
                    continue;
                }

                if (ok32 && net32 >= netDual && net32 >= netSingle) {
                    if (h2 != null) restoreBankHalf(h2, slots16, slots8);
                    if (h1 != null) restoreBankHalf(h1, slots16, slots8);
                    commitBankLong(s32, fh, codeInsts, positions, out, lineRewrites, preloads);
                    newPushes.add(fh.x32());
                    claimedLanes.addAll(fullLanes);
                    i32++;
                } else if (okDual && netDual >= netSingle) {
                    commitBankHalf(h1, fh.lo16(), fh.b1(), fh.b0(), dirW, dirB,
                        codeInsts, positions, out, lineRewrites, preloads);
                    commitBankHalf(h2, fh.hi16(), fh.b3(), fh.b2(), false, false,
                        codeInsts, positions, out, lineRewrites, preloads);
                    newPushes.add(fh.x32());
                    claimedLanes.addAll(fullLanes);
                } else {
                    if (h2 != null) restoreBankHalf(h2, slots16, slots8);
                    commitBankHalf(h1, fh.lo16(), fh.b1(), fh.b0(), dirW, dirB,
                        codeInsts, positions, out, lineRewrites, preloads);
                    newPushes.add(fh.lo16());
                    claimedLanes.addAll(lanes(fh.lo16()));
                }
            }

            if (lineRewrites.isEmpty()) continue;

            int savedDelta = 2 * grownSaves.size();
            for (String r : newPushes) savedDelta += lanes(r).size();

            if (savedDelta != 0) {
                boolean offsetsOk = true;
                for (BankSlotAccess a : allAccesses) {
                    if (lineRewrites.containsKey(a.codeIdx())) continue;
                    if (a.normOff() >= argBase) {
                        int shifted = a.normOff() + depths.get(a.codeIdx()) + savedDelta;
                        if (shifted < 0 || shifted > 32767) { offsetsOk = false; break; }
                    }
                }
                for (ArgPreload p : preloads) {
                    int entryOff = p.origNormOff() + savedDelta;
                    if (entryOff < 0 || entryOff > 32767) { offsetsOk = false; break; }
                }
                if (!offsetsOk) continue;
            }

            // 1) Apply grown saves in-place
            for (int lowSave : grownSaves) {
                String reg = code.get(lowSave).substring(5); // rwa1 -> xwa1
                String wide = "x" + reg.substring(1);
                out.set(positions.get(lowSave), AsmPatterns.emit(out.get(positions.get(lowSave)), "push " + wide));
                out.set(positions.get(last - 1 - lowSave), AsmPatterns.emit(out.get(positions.get(last - 1 - lowSave)), "pop " + wide));
            }

            // 2) Apply body rewrites and incoming-arg offset shifts
            for (int i = body; i < bodyEnd; i++) {
                int at = positions.get(i);
                String raw = out.get(at);
                if (lineRewrites.containsKey(i)) {
                    out.set(at, AsmPatterns.emit(raw, lineRewrites.get(i)));
                } else if (savedDelta != 0 && code.get(i).contains("(xsp+")) {
                    int comment = raw.indexOf(';');
                    String insn = comment < 0 ? raw : raw.substring(0, comment);
                    Matcher m = PATTERN_XSP_SLOT.matcher(insn);
                    StringBuffer sb = new StringBuffer();
                    boolean changed = false;
                    while (m.find()) {
                        int rawOff = Integer.parseInt(m.group(1));
                        int norm = rawOff - depths.get(i);
                        if (norm >= argBase) {
                            m.appendReplacement(sb, "(xsp+" + (rawOff + savedDelta) + ")");
                            changed = true;
                        } else {
                            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                        }
                    }
                    if (changed) {
                        m.appendTail(sb);
                        out.set(at, sb.toString() + (comment < 0 ? "" : raw.substring(comment)));
                    }
                }
            }

            // 3) Insert new pops, preloads, and new pushes in descending line-index order
            if (!newPushes.isEmpty()) {
                List<String> pops = new ArrayList<>(newPushes.size());
                for (int k = newPushes.size() - 1; k >= 0; k--) {
                    pops.add("\tpop " + newPushes.get(k));
                }
                out.addAll(positions.get(last), pops);
            }
            if (!preloads.isEmpty()) {
                List<String> preloadLines = new ArrayList<>();
                for (ArgPreload p : preloads) {
                    int off = p.origNormOff() + savedDelta;
                    if (p.directShort()) {
                        preloadLines.add("\tld " + p.targetReg() + ", (xsp+" + off + ")");
                    } else {
                        String scratch = p.bits() == 32 ? "xwa" : (p.bits() == 16 ? "wa" : "a");
                        preloadLines.add("\tld " + scratch + ", (xsp+" + off + ")");
                        preloadLines.add("\tld " + p.targetReg() + ", " + scratch);
                    }
                }
                out.addAll(positions.get(body), preloadLines);
            }
            if (!newPushes.isEmpty()) {
                List<String> pushes = new ArrayList<>(newPushes.size());
                for (String r : newPushes) pushes.add("\tpush " + r);
                out.addAll(positions.get(0), pushes);
            }
            totalTokenLines = null;
        }
        return out;
    }
}