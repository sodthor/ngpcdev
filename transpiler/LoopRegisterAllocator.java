import java.util.*;
import java.util.regex.*;

/**
 * Experimental closed-loop backend. XWA is scratch with guarded forwarding; XHL is
 * allocatable and borrowed (saved/restored) only for memory stores.
 */
final class LoopRegisterAllocator {
    /**
     * Thrown when auto self-selection declines a function because its region is
     * accepted but not profitable enough. Distinct from the plain
     * IllegalArgumentException raised for unsupported regions so the caller can
     * treat both as a graceful decline while keeping real errors separable.
     */
    static final class Unprofitable extends RuntimeException {
        Unprofitable(String message) { super(message); }
    }

    private static final Pattern NAME = Pattern.compile("%[\\w.]+");
    static final String CONTEXT_END = "\t; experimental loop restore";
    private static final String[] PRIMARY = {"xde", "xbc", "xhl", "xix", "xiy", "xiz"};
    private static final String[] BANK = BankRegisterConfig.extend(List.of("xde2", "xbc1", "xhl1", "xwa1", "xbc2", "xhl2", "xwa2", "xde1")).toArray(String[]::new);
    private static final List<String> SAVED = BankRegisterConfig.extend(List.of(
        "xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz",
        "xbc1", "xde1", "xhl1", "xwa1", "xbc2", "xde2", "xhl2", "xwa2"));
    private static final Pattern REGISTER_TAIL = Pattern.compile(
        "\\t(?:add|sub|and|or|xor) x(?:wa|bc|de|hl|ix|iy|iz), "
        + "(?:x(?:wa|bc|de|hl|ix|iy|iz)(?:[123])?|[0-9]+|0[0-9a-f]+h)");

    static void mergeCommonTails(List<String> lines) {
        for (int index = lines.size() - 5; index >= 0; index--) {
            String operation = lines.get(index);
            String branch = lines.get(index + 1);
            if (REGISTER_TAIL.matcher(operation).matches() && branch.startsWith("\tjrl ")
                    && lines.get(index + 2).startsWith(".L") && lines.get(index + 2).endsWith(":")
                    && operation.equals(lines.get(index + 3))
                    && lines.get(index + 4).equals(branch.substring(5) + ":")) {
                lines.remove(index);
                lines.remove(index);
            }
        }
    }

    static void eliminateRegisterRoundTrips(List<String> lines) {
        Pattern copy = Pattern.compile("\\tld (x(?:wa|bc|de|hl)(?:[123])?|x(?:ix|iy|iz)), "
            + "(x(?:wa|bc|de|hl)(?:[123])?|x(?:ix|iy|iz))");
        for (int index = lines.size() - 2; index >= 0; index--) {
            Matcher first = copy.matcher(lines.get(index));
            if (first.matches() && lines.get(index + 1).equals(
                    "\tld " + first.group(2) + ", " + first.group(1)))
                lines.remove(index + 1);
        }
    }

    /** Trim only an allocator-owned context with an exact mirrored prologue.
     * Body slots keep their addresses; only the unused frame tail is reclaimed.
     * Enclosing-frame input loads are shifted by both frame and save shrinkage.
     */
    static void compactLoopContext(List<String> lines, int frameSize) {
        List<String> saved = new ArrayList<>();
        int first = 0;
        while (first < lines.size() && lines.get(first).startsWith("\tpush ")) {
            String reg = lines.get(first++).substring(6);
            if (!SAVED.contains(reg) || saved.contains(reg)) return;
            saved.add(reg);
        }
        if (first >= lines.size() || !lines.get(first).equals("\tadd xsp, -" + frameSize + "\t; experimental loop frame")) return;
        int end = lines.size() - saved.size() - 1;
        if (end <= first || !lines.get(end).equals("\tadd xsp, " + frameSize)) return;
        for (int i = 0; i < saved.size(); i++)
            if (!lines.get(end + 1 + i).equals("\tpop " + saved.get(saved.size() - 1 - i))) return;
        Pattern slot = Pattern.compile("\\(xsp\\+(\\d+)\\)");
        int usedEnd = 0;
        List<String> body = new ArrayList<>(lines.subList(first + 1, end));
        for (String line : body) {
            String code = line.split(";", 2)[0].strip();
            if (code.isEmpty() || code.endsWith(":")) continue;
            if (code.matches(".*\\b(?:sr|rfp|f)\\b.*")) return;
            if (!code.matches("(?:ld|lda|add|sub|and|or|xor|sla|srl|sra|bit|cp|extz|exts|scc|inc|dec) .+")
                    && !code.matches("jrl (?:\\w+, )?\\.[\\w.$]+")) return;
            if (slot.matcher(code).replaceAll("").matches(".*\\b(?:xsp|sp|qsp)\\b.*")) return;
            Matcher refs = slot.matcher(code);
            while (refs.find()) {
                int offset = Integer.parseInt(refs.group(1));
                if (!code.startsWith("ld ")) return;
                if (offset < frameSize) {
                    if (offset + 4 > frameSize) return;
                    usedEnd = Math.max(usedEnd, offset + 4);
                } else if (offset < frameSize + 4 * saved.size()) return;
            }
        }
        List<String> retained = new ArrayList<>();
        for (String reg : saved) {
            Pattern mentions = aliases(reg);
            if (reg.matches("x(?:wa|bc|de|hl)[123]")) {
                String pair = reg.substring(1, 3), bank = reg.substring(3);
                mentions = Pattern.compile("\\b(?:" + reg + "|[rq]" + pair + bank
                    + "|[rq][" + pair + "]" + bank + ")\\b");
            }
            Pattern finalMentions = mentions;
            if (body.stream().anyMatch(l -> finalMentions.matcher(l.split(";", 2)[0]).find())) retained.add(reg);
        }
        int newFrame = (usedEnd + 3) & ~3;
        int shrink = frameSize - newFrame + 4 * (saved.size() - retained.size());
        List<String> result = new ArrayList<>();
        for (String reg : retained) result.add("\tpush " + reg);
        result.add(newFrame == 0 ? "\t; experimental loop frame: 0 bytes"
            : "\tadd xsp, -" + newFrame + "\t; experimental loop frame");
        for (String line : body) {
            Matcher refs = slot.matcher(line);
            StringBuilder patched = new StringBuilder();
            while (refs.find()) {
                int offset = Integer.parseInt(refs.group(1));
                refs.appendReplacement(patched, "(xsp+" + (offset >= frameSize ? offset - shrink : offset) + ")");
            }
            refs.appendTail(patched);
            result.add(patched.toString());
        }
        if (newFrame != 0) result.add("\tadd xsp, " + newFrame);
        for (int i = retained.size() - 1; i >= 0; i--) result.add("\tpop " + retained.get(i));
        lines.clear();
        lines.addAll(result);
    }

    private static Pattern aliases(String register) {
        String names = switch (register) {
            case "xwa" -> "xwa|wa|qwa|w|a";
            case "xbc" -> "xbc|bc|qbc|b|c";
            case "xde" -> "xde|de|qde|d|e";
            case "xhl" -> "xhl|hl|qhl|h|l";
            default -> register + "|" + register.substring(1) + "|q" + register.substring(1);
        };
        return Pattern.compile("\\b(?:" + names + ")\\b");
    }

    private static boolean knownScratchInstruction(String line) {
        return line.isEmpty() || line.startsWith(";") || line.endsWith(":")
            || line.matches("(?:ld|add|sub|and|or|xor|sla|srl|sra|bit|cp|extz|exts|scc|inc|dec|push|pop) .+")
            || line.startsWith("jrl ");
    }

    private static boolean[] registerLive(List<String> lines, List<int[]> successors, String register) {
        Pattern references = aliases(register);
        int[] live = new int[lines.size() + 1];
        live[lines.size()] = -1;
        Pattern assignment = Pattern.compile("(?:ld|pop) (\\w+)(?:, (.*))?");
        boolean changed;
        do {
            changed = false;
            for (int index = lines.size() - 1; index >= 0; index--) {
                String line = lines.get(index).strip();
                int killed = 0, read = 0;
                String operands = line;
                Matcher write = assignment.matcher(line);
                if (write.matches()) {
                    if (references.matcher(write.group(1)).matches()) killed = aliasMask(write.group(1), register);
                    operands = write.group(2) == null ? "" : write.group(2);
                }
                if (!knownScratchInstruction(line)) read = -1;
                else if (!line.endsWith(":") && !line.startsWith("jrl ")) {
                    Matcher mentioned = references.matcher(operands);
                    while (mentioned.find()) read |= aliasMask(mentioned.group(), register);
                }
                int value = 0;
                for (int successor : successors.get(index)) value |= live[successor];
                value = read | (value & ~killed);
                if (value != live[index]) {
                    live[index] = value;
                    changed = true;
                }
            }
        } while (changed);
        boolean[] result = new boolean[live.length];
        for (int i = 0; i < live.length; i++) result[i] = live[i] != 0;
        return result;
    }

    private static int aliasMask(String alias, String register) {
        if (alias.equals(register)) return -1;
        if (alias.equals(register.substring(1))) return 0xffff;
        if (alias.equals("q" + register.substring(1))) return 0xffff0000;
        return Set.of("w", "b", "d", "h").contains(alias) ? 0xff00 : 0xff;
    }

    static void forwardScratchValues(List<String> lines) {
        for (int copy = lines.size() - 1; copy >= 0; copy--) {
            Matcher candidate = Pattern.compile("\\tld (x(?:bc|de|hl|ix|iy|iz)), xwa").matcher(lines.get(copy));
            if (!candidate.matches()) continue;
            String register = candidate.group(1);
            Pattern references = aliases(register), scratchReferences = aliases("xwa");
            Map<String, Integer> labels = new HashMap<>();
            for (int index = 0; index < lines.size(); index++) {
                String line = lines.get(index).strip();
                if (line.endsWith(":")) labels.put(line.substring(0, line.length() - 1), index);
            }
            List<int[]> successors = new ArrayList<>();
            boolean resolved = true;
            for (int index = 0; index < lines.size(); index++) {
                String line = lines.get(index).strip();
                if (line.startsWith("jrl ")) {
                    String branch = line.substring(4);
                    int comma = branch.indexOf(',');
                    String target = comma < 0 ? branch : branch.substring(comma + 1).strip();
                    Integer destination = labels.get(target);
                    if (destination == null) { resolved = false; break; }
                    successors.add(comma < 0 ? new int[] {destination} : new int[] {destination, index + 1});
                } else {
                    successors.add(new int[] {index + 1});
                }
            }
            if (!resolved) continue;
            boolean[] live = registerLive(lines, successors, register);
            boolean[] scratchLive = registerLive(lines, successors, "xwa");
            Set<Integer> region = new LinkedHashSet<>();
            Deque<Integer> pending = new ArrayDeque<>();
            pending.add(copy + 1);
            boolean safe = true;
            while (!pending.isEmpty() && safe) {
                int index = pending.removeFirst();
                if (!live[index]) {
                    if (scratchLive[index]) safe = false;
                    continue;
                }
                if (index == lines.size() || index == copy) { safe = false; break; }
                if (!region.add(index)) continue;
                String line = lines.get(index).strip();
                if (!knownScratchInstruction(line) || scratchReferences.matcher(line).find()) {
                    safe = false;
                    break;
                }
                if (references.matcher(line).find() && !line.endsWith(":")
                        && (line.contains("(") || line.startsWith("push ") || line.startsWith("pop "))) {
                    safe = false;
                    break;
                }
                for (int successor : successors.get(index)) pending.add(successor);
            }
            if (!safe || region.isEmpty()) continue;
            for (int index = 0; index < lines.size() && safe; index++) {
                if (index == copy || region.contains(index)) continue;
                for (int successor : successors.get(index))
                    if (region.contains(successor)) { safe = false; break; }
            }
            if (!safe) continue;
            for (int index : region) {
                String line = lines.get(index);
                if (line.strip().endsWith(":") || line.strip().startsWith("jrl ")) continue;
                Matcher operands = references.matcher(line);
                StringBuilder replacement = new StringBuilder();
                while (operands.find()) {
                    String alias = operands.group();
                    String scratch = alias.equals(register) ? "xwa"
                        : alias.equals("q" + register.substring(1)) ? "qwa"
                        : alias.equals(register.substring(1)) ? "wa"
                        : Set.of("b", "d", "h").contains(alias) ? "w" : "a";
                    operands.appendReplacement(replacement, scratch);
                }
                operands.appendTail(replacement);
                lines.set(index, replacement.toString());
            }
            lines.remove(copy);
        }
    }

    private static List<int[]> successors(List<String> lines) {
        Map<String, Integer> labels = new HashMap<>();
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index).strip();
            if (line.endsWith(":")) labels.put(line.substring(0, line.length() - 1), index);
        }
        List<int[]> successors = new ArrayList<>();
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index).strip();
            if (!line.startsWith("jrl ")) {
                successors.add(new int[] {index + 1});
                continue;
            }
            String branch = line.substring(4);
            int comma = branch.indexOf(',');
            Integer destination = labels.get(comma < 0 ? branch : branch.substring(comma + 1).strip());
            if (destination == null) return null;
            successors.add(comma < 0 ? new int[] {destination} : new int[] {destination, index + 1});
        }
        return successors;
    }

    /** Flags are overwritten before any read on the straight-line path from index. */
    private static boolean flagsDeadFrom(List<String> lines, int index) {
        List<int[]> successors = successors(lines);
        if (successors == null) return false;
        Set<Integer> visited = new HashSet<>();
        while (index < lines.size() && visited.add(index)) {
            String line = lines.get(index).strip();
            if (line.matches("(?:cp|add|sub|and|or|xor) .+")) return true;
            if (line.startsWith("jrl ") && line.contains(",")) return false;
            if (!line.endsWith(":") && !line.startsWith("jrl ")
                    && !line.matches("(?:ld|lda|push|pop|extz|exts) .+")) return false;
            index = successors.get(index)[0];
        }
        return false;
    }

    /**
     * A zero-extended byte routed by a low bit test is ORed into an accumulator.
     * Skip the XWA clear: the low path ORs only the byte lane; the high path
     * clears W itself, and SLA 16 leaves A zero for the shared byte OR.
     */
    static void narrowByteAccumulatorOr(List<String> lines) {
        Pattern load = Pattern.compile("\\tld a, (\\([^)]*\\))");
        Pattern test = Pattern.compile("\\tbit ([0-7]), wa");
        Pattern sub = Pattern.compile("\\tsub wa, ([0-9]+|0[0-9a-f]+h)");
        Pattern or = Pattern.compile("\\tor x(bc|de|hl), xwa");
        // Prove every site on the original code: a rewritten site's SLA 16 reads only discarded lanes.
        List<int[]> successors = successors(lines);
        if (successors == null) return;
        boolean[] scratchLive = registerLive(lines, successors, "xwa");
        List<Integer> sites = new ArrayList<>();
        for (int i = lines.size() - 9; i >= 0; i--) {
            if (!lines.get(i).equals("\tld xwa, 0")) continue;
            Matcher memory = load.matcher(lines.get(i + 1)), bit = test.matcher(lines.get(i + 2));
            Matcher adjust = sub.matcher(lines.get(i + 5)), merge = or.matcher(lines.get(i + 8));
            if (!memory.matches() || aliases("xwa").matcher(memory.group(1)).find() || !bit.matches()
                    || !lines.get(i + 3).startsWith("\tjrl Z, ") || !lines.get(i + 4).endsWith(":")
                    || !adjust.matches() || !lines.get(i + 6).equals("\tsla 16, xwa")
                    || !merge.matches()) continue;
            String low = lines.get(i + 3).substring(8), high = lines.get(i + 4).substring(0, lines.get(i + 4).length() - 1);
            if (!lines.get(i + 7).equals(low + ":")) continue;
            long references = lines.stream().filter(l -> l.startsWith("\tjrl ")
                && (l.endsWith(" " + low) || l.endsWith(" " + high))).count();
            if (references != 1 || scratchLive[i + 9] || !flagsDeadFrom(lines, i + 9)) continue;
            sites.add(i);
        }
        for (int i : sites) {
            Matcher bit = test.matcher(lines.get(i + 2)), merge = or.matcher(lines.get(i + 8));
            bit.matches();
            merge.matches();
            String lane = merge.group(1).substring(1);
            List<String> rewritten = List.of(lines.get(i + 1), "\tbit " + bit.group(1) + ", a",
                lines.get(i + 3), lines.get(i + 4), "\tld w, 0", lines.get(i + 5), lines.get(i + 6),
                lines.get(i + 8), lines.get(i + 7), "\tor " + lane + ", a");
            lines.subList(i, i + 9).clear();
            lines.addAll(i, rewritten);
        }
    }

    /**
     * cp; jrl cc,E; jrl X; E: copies; jrl H; X:  ->  copies; cp; jrl cc,H; X:
     * The compare overwrites the copies' flags; their primary destinations must
     * be unread by the compare and dead on the exit path.
     */
    static void hoistLatchEdgeCopies(List<String> lines) {
        Pattern copy = Pattern.compile("\\t(?:add|sub|ld) (x(?:bc|de|hl|ix|iy|iz)), (?:[0-9]+|0[0-9a-f]+h|x(?:bc|de|hl|ix|iy|iz))");
        for (int i = lines.size() - 5; i >= 1; i--) {
            String compare = lines.get(i - 1);
            if (!compare.startsWith("\tcp ") || !lines.get(i).matches("\\tjrl \\w+, \\S+")
                    || !lines.get(i + 1).matches("\\tjrl \\S+")) continue;
            String edge = lines.get(i).substring(lines.get(i).indexOf(", ") + 2);
            String exit = lines.get(i + 1).substring(5);
            if (!lines.get(i + 2).equals(edge + ":")) continue;
            int k = i + 3;
            List<String> destinations = new ArrayList<>();
            while (k < lines.size()) {
                Matcher m = copy.matcher(lines.get(k));
                if (!m.matches()) break;
                destinations.add(m.group(1));
                k++;
            }
            if (destinations.isEmpty() || k + 1 >= lines.size() || !lines.get(k).matches("\\tjrl \\S+")
                    || !lines.get(k + 1).equals(exit + ":")) continue;
            long references = lines.stream().filter(l -> l.startsWith("\tjrl ") && l.endsWith(" " + edge)).count();
            List<int[]> successors = successors(lines);
            if (references != 1 || successors == null) continue;
            boolean safe = true;
            for (String destination : destinations)
                safe &= !aliases(destination).matcher(compare.substring(4)).find()
                    && !registerLive(lines, successors, destination)[k + 1];
            if (!safe) continue;
            List<String> moved = new ArrayList<>(lines.subList(i + 3, k));
            String branch = lines.get(i).substring(0, lines.get(i).indexOf(", ") + 2) + lines.get(k).substring(5);
            lines.subList(i, k + 1).clear();
            lines.add(i, branch);
            lines.addAll(i - 1, moved);
        }
    }

    record Incoming(String value, String predecessor) {}
    record Instruction(String name, String op, String type, List<String> operands,
                       List<Incoming> incoming, List<String> successors) {
        Set<String> uses() {
            Set<String> result = new LinkedHashSet<>();
            for (String operand : operands) if (operand.startsWith("%")) result.add(operand);
            return result;
        }
    }
    record Block(String label, List<Instruction> instructions) {}
    interface InputLoader { void load(String value, String type, int stackAdjustment); }

    private static Instruction parse(String raw) {
        String s = Ir2Tlcs900.FuncTranslator.stripMeta(raw.strip());
        String value = "(%[\\w.]+|-?\\d+|true|false|inttoptr \\(i32 -?\\d+ to ptr\\))";
        Matcher m = Pattern.compile("(%[\\w.]+) = phi (i1|i8|i16|i32|ptr) (.+)").matcher(s);
        if (m.matches()) {
            List<Incoming> incoming = new ArrayList<>();
            for (String pair : Ir2Tlcs900.FuncTranslator.extractPhiPairs(m.group(3))) {
                Matcher p = Pattern.compile("\\s*" + value + ",\\s*%([\\w.]+)\\s*").matcher(pair);
                if (!p.matches()) throw new IllegalArgumentException("unsupported phi: " + s);
                incoming.add(new Incoming(p.group(1), p.group(2)));
            }
            return new Instruction(m.group(1), "phi", m.group(2), List.of(), incoming, List.of());
        }
        m = Pattern.compile("(%[\\w.]+) = (add|sub|and|or|xor|shl|lshr|ashr) (i1|i8|i16|i32) "
            + value + ",\\s*" + value).matcher(s);
        if (m.matches()) return new Instruction(m.group(1), m.group(2), m.group(3),
            List.of(m.group(4), m.group(5)), List.of(), List.of());
        m = Pattern.compile("(%[\\w.]+) = (trunc|zext|sext) (i1|i8|i16|i32) " + value
            + " to (i1|i8|i16|i32)").matcher(s);
        if (m.matches()) return new Instruction(m.group(1), m.group(2), m.group(5),
            List.of(m.group(4), m.group(3)), List.of(), List.of());
        m = Pattern.compile("(%[\\w.]+) = getelementptr (?:inbounds )?(?:nuw )?(i8|i16|i32), ptr " + value
            + ", i32 " + value + "(?:, align \\d+)?").matcher(s);
        if (m.matches()) return new Instruction(m.group(1), "gep", "ptr",
            List.of(m.group(3), m.group(4), m.group(2)), List.of(), List.of());
        // Global-base GEP: `getelementptr <T>, ptr @sym, i32 <index>`. The base is a
        // global symbol address (materialized with `lda <reg>, _sym`), not an SSA
        // value with a register/stack home. The base operand keeps its `@` prefix so
        // emit()'s gep case lowers it via lda instead of operand().
        m = Pattern.compile("(%[\\w.]+) = getelementptr (?:inbounds )?(?:nuw )?(i8|i16|i32), ptr "
            + "(@[\\w.]+), i32 " + value + "(?:, align \\d+)?").matcher(s);
        if (m.matches()) return new Instruction(m.group(1), "gep", "ptr",
            List.of(m.group(3), m.group(4), m.group(2)), List.of(), List.of());
        // load (possibly volatile) from a %reg/inttoptr/constant address, or directly
        // from a global symbol (@sym). Each admitted load is emitted in place;
        // optimizer compatibility is checked by assembled execution regressions.
        m = Pattern.compile("(%[\\w.]+) = load (?:volatile )?(i8|i16|i32), ptr "
            + "(@[\\w.]+|%[\\w.]+|-?\\d+|inttoptr \\(i32 -?\\d+ to ptr\\))(?:, align \\d+)?").matcher(s);
        if (m.matches()) return new Instruction(m.group(1), "load", m.group(2),
            List.of(m.group(3)), List.of(), List.of());
        m = Pattern.compile("store (i8|i16|i32) " + value + ", ptr " + value
            + "(?:, align \\d+)?").matcher(s);
        if (m.matches()) return new Instruction(null, "store", m.group(1),
            List.of(m.group(2), m.group(3)), List.of(), List.of());
        m = Pattern.compile("(%[\\w.]+) = icmp (?:samesign )?(eq|ne|ult|uge|ugt|ule)"
            + " (i1|i8|i16|i32) " + value + ",\\s*" + value).matcher(s);
        if (m.matches()) return new Instruction(m.group(1), "cmp:" + m.group(2), "i1",
            List.of(m.group(4), m.group(5), m.group(3)), List.of(), List.of());
        m = Pattern.compile("br i1 " + value + ", label %([\\w.]+), label %([\\w.]+)").matcher(s);
        if (m.matches()) return new Instruction(null, "branch", null,
            List.of(m.group(1)), List.of(), List.of(m.group(2), m.group(3)));
        m = Pattern.compile("br label %([\\w.]+)").matcher(s);
        if (m.matches()) return new Instruction(null, "branch", null,
            List.of(), List.of(), List.of(m.group(1)));
        throw new IllegalArgumentException("unsupported loop instruction: " + s);
    }

    static Plan plan(List<Ir2Tlcs900.FuncTranslator.BasicBlock> source) {
        if (source.isEmpty()) throw new IllegalArgumentException("function has no blocks");
        Map<String, Ir2Tlcs900.FuncTranslator.BasicBlock> byLabel = new LinkedHashMap<>();
        Map<String, Set<String>> predecessors = new LinkedHashMap<>();
        for (var block : source) {
            byLabel.put(block.label(), block);
            predecessors.put(block.label(), new LinkedHashSet<>());
        }
        for (var block : source)
            for (String successor : Ir2Tlcs900.FuncTranslator.successorsOf(block)) {
                if (!predecessors.containsKey(successor))
                    throw new IllegalArgumentException("unknown block " + successor);
                predecessors.get(successor).add(block.label());
            }
        Map<String, Set<String>> dominators = new LinkedHashMap<>();
        String entry = source.get(0).label();
        for (String label : byLabel.keySet())
            dominators.put(label, new LinkedHashSet<>(label.equals(entry) ? Set.of(entry) : byLabel.keySet()));
        boolean changed;
        do {
            changed = false;
            for (String label : byLabel.keySet()) {
                if (label.equals(entry)) continue;
                Set<String> dom = new LinkedHashSet<>(byLabel.keySet());
                if (predecessors.get(label).isEmpty()) dom.clear();
                for (String pred : predecessors.get(label)) dom.retainAll(dominators.get(pred));
                dom.add(label);
                if (!dom.equals(dominators.get(label))) {
                    dominators.put(label, dom);
                    changed = true;
                }
            }
        } while (changed);
        List<Set<String>> candidates = new ArrayList<>();
        List<String> headers = new ArrayList<>();
        for (var latch : source)
            for (String header : Ir2Tlcs900.FuncTranslator.successorsOf(latch)) {
                if (!dominators.get(latch.label()).contains(header)) continue;
                Set<String> loop = new LinkedHashSet<>();
                loop.add(header);
                Deque<String> pending = new ArrayDeque<>();
                if (!header.equals(latch.label())) pending.add(latch.label());
                while (!pending.isEmpty()) {
                    String label = pending.removeFirst();
                    if (loop.add(label)) pending.addAll(predecessors.get(label));
                }
                candidates.add(loop);
                headers.add(header);
            }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) order.add(i);
        order.sort(Comparator.comparingInt(i -> candidates.get(i).size()));
        List<String> rejected = new ArrayList<>();
        for (int index : order) {
            String header = headers.get(index);
            Set<String> loop = candidates.get(index);
            try {
                if (header.equals(entry)) throw new IllegalArgumentException("function-entry loop");
                Set<String> exits = new LinkedHashSet<>();
                for (String label : loop) {
                    if (!dominators.get(label).contains(header))
                        throw new IllegalArgumentException("non-dominated loop block");
                    if (!label.equals(header) && !loop.containsAll(predecessors.get(label)))
                        throw new IllegalArgumentException("extra loop entry");
                    for (String successor : Ir2Tlcs900.FuncTranslator.successorsOf(byLabel.get(label)))
                        if (!loop.contains(successor)) exits.add(successor);
                }
                if (exits.size() != 1) throw new IllegalArgumentException("requires one exit");
                String exit = exits.iterator().next();
                for (String instr : byLabel.get(exit).instrs())
                    if (instr.matches("%[^=]+=\\s*phi\\b.*"))
                        throw new IllegalArgumentException("exit phi needs an output bridge");
                List<Block> blocks = new ArrayList<>();
                Set<String> definitions = new LinkedHashSet<>();
                for (var block : source) {
                    if (!loop.contains(block.label())) continue;
                    List<Instruction> instructions = new ArrayList<>();
                    for (String instr : block.instrs()) {
                        Instruction parsed = parse(instr);
                        if (parsed.name != null) definitions.add(parsed.name);
                        instructions.add(parsed);
                    }
                    blocks.add(new Block(block.label(), instructions));
                }
                for (var block : source) {
                    if (loop.contains(block.label())) continue;
                    for (String instr : block.instrs()) {
                        String rhs = instr.contains("=") ? instr.substring(instr.indexOf('=') + 1) : instr;
                        Matcher use = NAME.matcher(rhs);
                        while (use.find())
                            if (definitions.contains(use.group()))
                                throw new IllegalArgumentException("loop result escapes: " + use.group());
                    }
                }
                return new Plan(blocks, header, exit, source);
            } catch (IllegalArgumentException unsupported) {
                rejected.add(header + ": " + unsupported.getMessage());
            }
        }
        throw new IllegalArgumentException("no supported closed loop (" + String.join("; ", rejected) + ")");
    }

    static final class Plan {
        final List<Block> blocks;
        final String header, exit;
        final Set<String> labels = new LinkedHashSet<>();
        final Map<String, String> types = new LinkedHashMap<>();
        final Set<String> inputs = new LinkedHashSet<>();
        /** Header phi -> its value from the single outside predecessor. */
        final Map<String, String> entryValues = new LinkedHashMap<>();
        String entryPredecessor;
        private boolean entryValuesSubstituted;
        final Map<String, Set<String>> interference = new LinkedHashMap<>();
        final Map<String, String> parent = new LinkedHashMap<>();
        final Map<String, String> homes = new LinkedHashMap<>();
        final Map<String, Integer> slots = new LinkedHashMap<>();
        final Map<String, Integer> writes = new LinkedHashMap<>();
        final Map<String, Integer> uses = new LinkedHashMap<>();
        record PhiEdge(String phi, String predecessor) {}
        record Address(String base, int offset) {}
        final Map<PhiEdge, Integer> phiOffsets = new LinkedHashMap<>();
        final Map<String, Set<String>> dominators = new LinkedHashMap<>();
        final Map<String, Set<String>> predecessors = new LinkedHashMap<>();
        int scratch, copies, frameSize;
        final int maxPhiCopies;
        int edgeNumber;

        Plan(List<Block> blocks, String header, String exit,
             List<Ir2Tlcs900.FuncTranslator.BasicBlock> source) {
            this.header = header;
            this.exit = exit;
            // Extend the base's SSA lifetime BEFORE interference/coalescing. Deferring
            // a GEP after allocation would allow its base register to be reused early.
            this.blocks = blocks = deferAddresses(blocks);
            Set<String> local = new LinkedHashSet<>();
            for (Block block : blocks) {
                labels.add(block.label);
                for (Instruction instr : block.instructions)
                    if (instr.name != null) {
                        local.add(instr.name);
                        types.put(instr.name, instr.type);
                    }
            }
            Map<String, String> outsideTypes = new LinkedHashMap<>();
            for (var block : source) {
                if (labels.contains(block.label())) continue;
                for (String raw : block.instrs()) {
                    Matcher m = Pattern.compile("(%[\\w.]+) = .+").matcher(raw);
                    if (!m.matches()) continue;
                    try {
                        Instruction instr = parse(raw);
                        outsideTypes.put(instr.name, instr.type);
                    } catch (IllegalArgumentException unsupported) {
                        Matcher type = Pattern.compile("%[\\w.]+ = (?:load |phi |add |sub |sdiv |udiv |"
                            + "mul |and |or |xor |shl |lshr |ashr )(i1|i8|i16|i32|ptr)\\b.*").matcher(raw);
                        if (type.matches()) outsideTypes.put(m.group(1), type.group(1));
                        if (raw.matches("%[\\w.]+ = (?:inttoptr|getelementptr)\\b.*"))
                            outsideTypes.put(m.group(1), "ptr");
                    }
                }
            }
            for (Block block : blocks)
                for (Instruction instr : block.instructions) {
                    if (instr.op.equals("phi")) {
                        Set<String> incomingLabels = new LinkedHashSet<>();
                        for (Incoming incoming : instr.incoming) {
                            if (!incomingLabels.add(incoming.predecessor))
                                throw new IllegalArgumentException("duplicate phi predecessor");
                            if (!labels.contains(incoming.predecessor)) {
                                if (!block.label.equals(header))
                                    throw new IllegalArgumentException("non-header incoming phi");
                                inputs.add(instr.name);
                                entryValues.put(instr.name, incoming.value);
                                if (entryPredecessor == null) entryPredecessor = incoming.predecessor;
                                else if (!entryPredecessor.equals(incoming.predecessor)) entryPredecessor = "";
                            } else if (incoming.value.startsWith("%") && !local.contains(incoming.value)) {
                                String type = outsideTypes.get(incoming.value);
                                if (!instr.type.equals(type))
                                    throw new IllegalArgumentException("unknown phi input type " + incoming.value);
                                types.put(incoming.value, type);
                                inputs.add(incoming.value);
                            }
                        }
                    }
                    for (String operand : instr.uses())
                        if (!local.contains(operand)) {
                            String type = outsideTypes.get(operand);
                            if (type == null) throw new IllegalArgumentException("unknown input type " + operand);
                            types.put(operand, type);
                            inputs.add(operand);
                        }
                    if (Set.of("shl", "lshr", "ashr").contains(instr.op)) {
                        OptionalLong amount = Ir2Tlcs900.parseImmediate(instr.operands.get(1));
                        if (amount.isEmpty() || amount.getAsLong() < 0
                                || amount.getAsLong() >= bits(instr.type))
                            throw new IllegalArgumentException("requires a constant in-range shift");
                    }
                }
            for (String value : types.keySet()) {
                interference.put(value, new LinkedHashSet<>());
                parent.put(value, value);
                writes.put(value, 0);
                uses.put(value, 0);
            }
            buildDominators();
            buildInterference();
            for (Block block : blocks)
                for (Instruction instr : block.instructions) {
                    if (instr.op.equals("phi"))
                        for (Incoming incoming : instr.incoming)
                            if (labels.contains(incoming.predecessor)) merge(instr.name, incoming.value);
                }
            for (Block block : blocks)
                for (Instruction instr : block.instructions) {
                    if (Set.of("zext", "trunc").contains(instr.op))
                        merge(instr.name, instr.operands.get(0));
                    if (instr.op.equals("gep")) {
                        merge(instr.name, instr.operands.get(0));
                        merge(instr.name, instr.operands.get(1));
                    }
                    if (Set.of("add", "sub", "and", "or", "xor", "shl", "lshr", "ashr").contains(instr.op)) {
                        merge(instr.name, instr.operands.get(0));
                        if (Set.of("add", "and", "or", "xor").contains(instr.op))
                            merge(instr.name, instr.operands.get(1));
                    }
                }
            allocate();
            int maxCopies = blocks.stream().mapToInt(b -> (int) b.instructions.stream()
                .filter(i -> i.op.equals("phi")).count()).max().orElse(0);
            maxPhiCopies = maxCopies;
            layoutFrame(Set.of());
        }

        private List<Block> deferAddresses(List<Block> original) {
            Map<String, Address> addresses = new LinkedHashMap<>();
            for (Block block : original) for (Instruction instr : block.instructions) {
                if (!instr.op.equals("gep") || !instr.operands.get(0).startsWith("%")) continue;
                OptionalLong index = Ir2Tlcs900.parseImmediate(instr.operands.get(1));
                if (index.isEmpty()) continue;
                int offset = (int) (index.getAsLong() * (bits(instr.operands.get(2)) / 8));
                if (offset < Short.MIN_VALUE || offset > Short.MAX_VALUE) continue;
                boolean safe = true;
                for (Block consumerBlock : original) for (Instruction consumer : consumerBlock.instructions) {
                    for (int i = 0; i < consumer.operands.size(); i++) {
                        if (!consumer.operands.get(i).equals(instr.name)) continue;
                        if (!(consumer.op.equals("load") && i == 0
                                || consumer.op.equals("store") && i == 1)) safe = false;
                    }
                    for (Incoming incoming : consumer.incoming) {
                        if (!incoming.value.equals(instr.name)) continue;
                        if (!consumer.op.equals("phi") || !consumer.type.equals("ptr")
                                || !consumerBlock.label.equals(header)
                                || !consumer.name.equals(instr.operands.get(0))) safe = false;
                    }
                }
                if (safe) addresses.put(instr.name, new Address(instr.operands.get(0), offset));
            }
            List<Block> result = new ArrayList<>();
            for (Block block : original) {
                List<Instruction> rewritten = new ArrayList<>();
                for (Instruction instr : block.instructions) {
                    if (addresses.containsKey(instr.name)) continue;
                    if (instr.op.equals("phi")) {
                        List<Incoming> incoming = new ArrayList<>();
                        for (Incoming edge : instr.incoming) {
                            Address address = addresses.get(edge.value);
                            if (address == null) incoming.add(edge);
                            else {
                                incoming.add(new Incoming(address.base, edge.predecessor));
                                phiOffsets.put(new PhiEdge(instr.name, edge.predecessor), address.offset);
                            }
                        }
                        instr = new Instruction(instr.name, instr.op, instr.type,
                            instr.operands, incoming, instr.successors);
                    } else if (instr.op.equals("load") || instr.op.equals("store")) {
                        int index = instr.op.equals("load") ? 0 : 1;
                        Address address = addresses.get(instr.operands.get(index));
                        if (address != null) {
                            List<String> operands = new ArrayList<>(instr.operands);
                            operands.set(index, address.base);
                            operands.add(Integer.toString(address.offset));
                            instr = new Instruction(instr.name, instr.op + ":offset", instr.type,
                                operands, instr.incoming, instr.successors);
                        }
                    }
                    rewritten.add(instr);
                }
                result.add(new Block(block.label, rewritten));
            }
            return result;
        }

        private void buildDominators() {
            for (Block block : blocks) {
                predecessors.put(block.label, new LinkedHashSet<>());
                dominators.put(block.label, new LinkedHashSet<>(block.label.equals(header) ? Set.of(header) : labels));
            }
            for (Block block : blocks) for (String next : block.instructions.get(block.instructions.size() - 1).successors)
                if (labels.contains(next)) predecessors.get(next).add(block.label);
            boolean changed;
            do {
                changed = false;
                for (Block block : blocks) {
                    if (block.label.equals(header)) continue;
                    Set<String> dom = new LinkedHashSet<>(labels);
                    if (predecessors.get(block.label).isEmpty()) dom.clear();
                    for (String pred : predecessors.get(block.label)) dom.retainAll(dominators.get(pred));
                    dom.add(block.label);
                    if (!dom.equals(dominators.get(block.label))) {
                        dominators.put(block.label, dom);
                        changed = true;
                    }
                }
            } while (changed);
        }

        private Instruction definition(String value) {
            for (Block block : blocks) for (Instruction instr : block.instructions)
                if (value.equals(instr.name)) return instr;
            return null;
        }

        // A single-entry in-bounds successor must dominate the use. An OR below
        // an unsigned bound proves that each operand separately is below it.
        private long unsignedBound(String value, String at) {
            long bound = 1L << 32;
            for (Block block : blocks) {
                Instruction br = block.instructions.get(block.instructions.size() - 1);
                if (!br.op.equals("branch") || br.successors.size() != 2) continue;
                Instruction cmp = definition(br.operands.get(0));
                if (cmp == null || !Set.of("cmp:ult", "cmp:uge").contains(cmp.op)
                        || !cmp.operands.get(2).equals("i32")) continue;
                Instruction or = definition(cmp.operands.get(0));
                OptionalLong limit = Ir2Tlcs900.parseImmediate(cmp.operands.get(1));
                if (or == null || !or.op.equals("or") || !or.type.equals("i32")
                        || !or.operands.contains(value) || limit.isEmpty()) continue;
                long upper = limit.getAsLong() & 0xffffffffL;
                String inside = br.successors.get(cmp.op.equals("cmp:ult") ? 0 : 1);
                if (upper != 0 && labels.contains(inside) && !inside.equals(header)
                        && predecessors.get(inside).equals(Set.of(block.label))
                        && dominators.get(at).contains(inside)) bound = Math.min(bound, upper);
            }
            return bound;
        }

        /**
         * Pack stack slots and size the frame. Every spilled value needs a slot;
         * so does every input, except those listed in {@code directInputs}, which the
         * entry bridge delivers straight into a register home and never stages through
         * the stack. The XHL store-borrow slot ({@code scratch}) and the phi parallel-copy
         * area ({@code copies}) follow the packed slots.
         */
        private void layoutFrame(Set<String> directInputs) {
            slots.clear();
            int offset = 0;
            for (String value : types.keySet())
                if ((inputs.contains(value) && !directInputs.contains(value))
                        || homes.get(value) == null) {
                    slots.put(value, offset);
                    offset += 4;
                }
            scratch = offset;
            copies = offset + 4;
            frameSize = copies + maxPhiCopies * 4;
        }

        private void reclaimDirectInputSlots(Set<String> directInputs) {
            layoutFrame(directInputs);
        }

        /** The bridge reads header phi entry values directly; the caller must have
         * dropped the predecessor's copies into these phis. */
        boolean substituteEntryValues() {
            if (entryPredecessor == null || entryPredecessor.isEmpty()) return false;
            for (String value : entryValues.values())
                if (!value.startsWith("%") && Ir2Tlcs900.parseImmediate(value).isEmpty()) return false;
            entryValuesSubstituted = true;
            return true;
        }

        /**
         * A cheap profitability estimate for self-selection. The allocator pays a fixed
         * per-call cost (context save/restore of the used registers, twice, plus input
         * staging and the frame adjust) and earns back register residency for values the
         * default backend would otherwise spill to and reload from the stack on every
         * iteration. The score is (earned register-resident work) minus (fixed overhead),
         * so it is positive only when the loop body has enough reusable register work to
         * amortize the entry/exit cost.
         *
         * This deliberately does not use a trip count (not known statically). It is a
         * structural proxy: body instruction count and the number of values that got a
         * register home stand in for per-iteration register traffic, which is exactly
         * what distinguishes a deep pressured loop (MODE7 `update`) from a short loader.
         * Auto mode uses this heuristic with its admission threshold. It is not a
         * measured cost comparison or a guarantee that an accepted loop is faster.
         */
        int profitability() {
            int bodyInstructions = 0;
            for (Block block : blocks)
                for (Instruction i : block.instructions)
                    if (!i.op.equals("phi")) bodyInstructions++;
            long registerHomes = homes.values().stream().filter(h -> h != null).distinct().count();
            long registerResident = types.keySet().stream()
                .filter(v -> homes.get(v) != null && !inputs.contains(v)).count();
            long spilled = types.keySet().stream().filter(v -> homes.get(v) == null).count();
            // Fixed cost: each saved register is a push and a pop (2), plus the staging
            // and frame adjust roughly track the register-home count.
            int fixedCost = 2 * (int) (registerHomes + 2) + (int) registerHomes;
            // Earned: register-resident body work reused across iterations, minus the
            // residual stack traffic for values that still had to spill.
            int earned = bodyInstructions + 4 * (int) registerResident - 3 * (int) spilled;
            return earned - fixedCost;
        }

        /**
         * Shift a caller-argument stack reference after the frame shrank. Frame slots
         * live at offsets below the provisional frame size and keep their packed
         * values; any {@code (xsp+K)} with {@code K >= provisionalFrame} addresses a
         * saved register or caller argument sitting above the frame, so it moves down
         * by {@code shrink}. Lines without such a reference are returned unchanged.
         */
        private static String shiftCallerArg(String line, int provisionalFrame, int shrink) {
            Matcher m = Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(line);
            StringBuilder out = new StringBuilder();
            while (m.find()) {
                int k = Integer.parseInt(m.group(1));
                m.appendReplacement(out, "(xsp+" + (k >= provisionalFrame ? k - shrink : k) + ")");
            }
            m.appendTail(out);
            return out.toString();
        }

        private void connect(String a, String b) {
            if (!a.equals(b)) {
                interference.get(a).add(b);
                interference.get(b).add(a);
            }
        }
        private void clique(Set<String> values) {
            for (String a : values) for (String b : values) connect(a, b);
        }
        private void buildInterference() {
            Map<String, Set<String>> in = new LinkedHashMap<>(), out = new LinkedHashMap<>();
            Map<String, Block> byLabel = new LinkedHashMap<>();
            for (Block block : blocks) {
                in.put(block.label, new LinkedHashSet<>());
                out.put(block.label, new LinkedHashSet<>());
                byLabel.put(block.label, block);
            }
            boolean changed;
            do {
                changed = false;
                for (int bi = blocks.size() - 1; bi >= 0; bi--) {
                    Block block = blocks.get(bi);
                    Set<String> liveOut = new LinkedHashSet<>();
                    Instruction terminator = block.instructions.get(block.instructions.size() - 1);
                    for (String successor : terminator.successors) {
                        if (!labels.contains(successor)) continue;
                        Set<String> edge = new LinkedHashSet<>(in.get(successor));
                        for (Instruction phi : byLabel.get(successor).instructions) {
                            if (!phi.op.equals("phi")) continue;
                            edge.remove(phi.name);
                            for (Incoming incoming : phi.incoming)
                                if (incoming.predecessor.equals(block.label) && incoming.value.startsWith("%"))
                                    edge.add(incoming.value);
                        }
                        liveOut.addAll(edge);
                    }
                    Set<String> live = new LinkedHashSet<>(liveOut);
                    for (int ii = block.instructions.size() - 1; ii >= 0; ii--) {
                        Instruction instr = block.instructions.get(ii);
                        if (instr.name != null) live.remove(instr.name);
                        live.addAll(instr.uses());
                    }
                    if (!liveOut.equals(out.get(block.label)) || !live.equals(in.get(block.label))) {
                        out.put(block.label, liveOut);
                        in.put(block.label, live);
                        changed = true;
                    }
                }
            } while (changed);
            for (Block block : blocks) {
                Set<String> live = new LinkedHashSet<>(out.get(block.label));
                clique(live);
                for (int ii = block.instructions.size() - 1; ii >= 0; ii--) {
                    Instruction instr = block.instructions.get(ii);
                    if (instr.name != null) {
                        for (String other : live) connect(instr.name, other);
                        live.remove(instr.name);
                        if (!Set.of("phi", "trunc", "zext").contains(instr.op))
                            writes.merge(instr.name, 1, Integer::sum);
                        else if (instr.op.equals("phi") && instr.incoming.stream().anyMatch(edge ->
                                phiOffsets.getOrDefault(new PhiEdge(instr.name, edge.predecessor), 0) != 0))
                            writes.merge(instr.name, 1, Integer::sum);
                    }
                    live.addAll(instr.uses());
                    for (String use : instr.uses()) uses.merge(use, 1, Integer::sum);
                    // A banked memory base needs materialization at each access.
                    // Prefer primary homes for addresses whose arithmetic we sank;
                    // narrow counters can use direct low-word bank operations.
                    if (Set.of("load:offset", "store:offset").contains(instr.op)) {
                        String address = instr.operands.get(instr.op.equals("load:offset") ? 0 : 1);
                        if (types.containsKey(address)) uses.merge(address, 3, Integer::sum);
                    }
                    for (Incoming incoming : instr.incoming)
                        if (labels.contains(incoming.predecessor) && incoming.value.startsWith("%"))
                            uses.merge(incoming.value, 1, Integer::sum);
                    clique(live);
                }
            }
            clique(inputs);
        }
        private String root(String value) {
            String next = parent.get(value);
            if (next == null) return value;
            if (!next.equals(value)) parent.put(value, root(next));
            return parent.get(value);
        }
        private void merge(String a, String b) {
            if (!types.containsKey(b)) return;
            String ra = root(a), rb = root(b);
            if (ra.equals(rb)) return;
            for (String value : types.keySet())
                if (root(value).equals(ra))
                    for (String neighbor : interference.get(value))
                        if (root(neighbor).equals(rb)) return;
            parent.put(rb, ra);
        }
        private void allocate() {
            Map<String, List<String>> groups = new LinkedHashMap<>();
            for (String value : types.keySet())
                groups.computeIfAbsent(root(value), key -> new ArrayList<>()).add(value);
            List<String> order = new ArrayList<>(groups.keySet());
            order.sort(Comparator.comparingInt((String group) -> groups.get(group).stream()
                .mapToInt(v -> uses.get(v) + 4 * writes.get(v)).sum()).reversed());
            Map<String, String> colors = new LinkedHashMap<>();
            for (String group : order) {
                Set<String> forbidden = new LinkedHashSet<>();
                for (String value : groups.get(group))
                    for (String neighbor : interference.get(value)) {
                        String color = colors.get(root(neighbor));
                        if (color != null) forbidden.add(color);
                    }
                boolean written = groups.get(group).stream().anyMatch(v -> writes.get(v) != 0);
                List<String> choices = new ArrayList<>();
                choices.addAll(Arrays.asList(written ? PRIMARY : BANK));
                choices.addAll(Arrays.asList(written ? BANK : PRIMARY));
                for (String choice : choices)
                    if (!forbidden.contains(choice)) {
                        colors.put(group, choice);
                        break;
                    }
                for (String value : groups.get(group)) homes.put(value, colors.get(group));
            }
        }

        /**
         * The registers this region actually modifies and therefore must preserve.
         * Every written value has an allocated home (PRIMARY/BANK); spilled values
         * (home == null) live on the stack and need no register save. XWA is the
         * allocator scratch (clobbered by load/store/compare/binary) and XHL is the
         * borrow target for the memory-store path, so both are always included.
         * Iterated in SAVED's canonical order so push/pop stay exact mirrors.
         */
        List<String> savedRegisters() {
            Set<String> used = new LinkedHashSet<>();
            used.add("xwa");
            used.add("xhl");
            for (String home : homes.values())
                if (home != null) used.add(home);
            List<String> result = new ArrayList<>();
            for (String reg : SAVED) if (used.contains(reg)) result.add(reg);
            return result;
        }

        void emit(List<String> output, String prefix, InputLoader loader) {
            int start = output.size();
            List<String> saved = savedRegisters();
            // Generate each input's load exactly once: the loader caches WA residency
            // and is not safe to invoke twice per input. Loads use a provisional arg
            // offset (original frame + saves); if reclaiming input slots later shrinks
            // the frame, caller-argument offsets in these loads are patched in place
            // rather than regenerated.
            int provisionalFrame = frameSize;
            int argBase = provisionalFrame + 4 * saved.size();
            Map<String, List<String>> inputLoads = new LinkedHashMap<>();
            Map<String, String> directSources = new LinkedHashMap<>();
            for (String input : inputs) {
                int loadStart = output.size();
                String source = entryValuesSubstituted ? entryValues.getOrDefault(input, input) : input;
                OptionalLong constant = source.equals(input) ? OptionalLong.empty() : Ir2Tlcs900.parseImmediate(source);
                if (constant.isPresent()) {
                    output.add("\tld xwa, " + Ir2Tlcs900.fmtImm(constant.getAsLong()
                        & (bits(types.get(input)) == 32 ? 0xffffffffL : (1L << bits(types.get(input))) - 1)));
                } else {
                    loader.load(source, types.get(input), argBase);
                    canonical(output, "xwa", types.get(input));
                }
                List<String> load = new ArrayList<>(output.subList(loadStart, output.size()));
                output.subList(loadStart, output.size()).clear();
                inputLoads.put(input, load);
                if (homes.get(input) != null && (bits(types.get(input)) == 32 || constant.isPresent())
                        && load.size() == 1
                        && load.get(0).startsWith("\tld xwa, ")) {
                    String direct = load.get(0).substring(9);
                    if (direct.matches("x(?:bc|de|hl)(?:[123])?|xwa[123]|x(?:ix|iy|iz)|\\(xsp\\+\\d+\\)|[0-9]+|0[0-9a-f]+h"))
                        directSources.put(input, direct);
                }
            }
            // A direct source stays direct only if it is not part of a swap cycle;
            // cyclic members fall back to staging through a slot. Replay the acyclic
            // scheduler to find the inputs that never touch the stack.
            Set<String> directAcyclic = new LinkedHashSet<>();
            List<String> pendingProbe = new ArrayList<>(directSources.keySet());
            while (!pendingProbe.isEmpty()) {
                String ready = null;
                for (String input : pendingProbe) {
                    String dest = homes.get(input);
                    boolean needed = false;
                    for (String other : pendingProbe)
                        if (!other.equals(input) && dest.equals(directSources.get(other))) needed = true;
                    if (!needed) { ready = input; break; }
                }
                if (ready == null) break;
                directAcyclic.add(ready);
                pendingProbe.remove(ready);
            }
            // Reclaim the slots of acyclic direct inputs and repack the frame. If the
            // frame shrank, patch caller-argument offsets (>= provisional frame) in the
            // already-generated loads so they still address the arguments correctly.
            reclaimDirectInputSlots(directAcyclic);
            int shrink = provisionalFrame - frameSize;
            if (shrink != 0)
                for (List<String> load : inputLoads.values())
                    for (int i = 0; i < load.size(); i++)
                        load.set(i, shiftCallerArg(load.get(i), provisionalFrame, shrink));
            for (String reg : saved) output.add("\tpush " + reg);
            output.add("\tadd xsp, -" + frameSize + "\t; experimental loop frame");
            List<String> staged = new ArrayList<>();
            for (String input : inputs) {
                if (directSources.containsKey(input)) continue;
                output.addAll(inputLoads.get(input));
                output.add("\tld " + slot(input) + ", xwa");
                staged.add(input);
            }
            List<String> pendingInputs = new ArrayList<>(directSources.keySet());
            while (!pendingInputs.isEmpty()) {
                String ready = null;
                for (String input : pendingInputs) {
                    String dest = homes.get(input);
                    boolean needed = false;
                    for (String other : pendingInputs)
                        if (!other.equals(input) && dest.equals(directSources.get(other))) needed = true;
                    if (!needed) { ready = input; break; }
                }
                if (ready == null) break;
                if (!homes.get(ready).equals(directSources.get(ready))) {
                    // A single register-to-register move can target the home directly,
                    // skipping the XWA hop, but only when at least one side is in the
                    // current (primary) register set: TLCS-900 cannot `ld` straight
                    // between two alternate-bank registers, and `ld <reg>, (xsp+disp)`
                    // is not a valid mode for an arbitrary 32-bit destination. Use the
                    // patched load's source so compacted caller offsets are respected.
                    List<String> load = inputLoads.get(ready);
                    String home = homes.get(ready);
                    String src = load.size() == 1 && load.get(0).startsWith("\tld xwa, ")
                        ? load.get(0).substring(9) : null;
                    boolean regMove = src != null && src.matches("x(?:wa|bc|de|hl|ix|iy|iz)(?:[123])?");
                    boolean primary = Arrays.asList(PRIMARY).contains(home)
                        || (regMove && Arrays.asList(PRIMARY).contains(src));
                    if (src != null && (src.matches("[0-9]+|0[0-9a-f]+h")
                            || src.matches("\\(xsp\\+\\d+\\)") && Arrays.asList(PRIMARY).contains(home))) {
                        output.add("\tld " + home + ", " + src);
                    } else if (regMove && primary) {
                        output.add("\tld " + home + ", " + src);
                    } else {
                        output.addAll(load);
                        output.add("\tld " + home + ", xwa");
                    }
                }
                pendingInputs.remove(ready);
            }
            for (String input : pendingInputs) {
                output.addAll(inputLoads.get(input));
                output.add("\tld " + slot(input) + ", xwa");
                staged.add(input);
            }
            for (String input : staged)
                if (homes.get(input) != null) {
                    output.add("\tld xwa, " + slot(input));
                    output.add("\tld " + homes.get(input) + ", xwa");
                }
            output.add("\tjrl " + prefix + header);
            for (Block block : blocks) {
                output.add(prefix + block.label + ":");
                for (int ii = 0; ii < block.instructions.size(); ii++) {
                    Instruction instr = block.instructions.get(ii);
                    if (instr.op.equals("phi")) continue;
                    if (instr.op.equals("or") && instr.type.equals("i32") && uses.get(instr.name) == 1
                            && ii + 2 < block.instructions.size()) {
                        Instruction cmp = block.instructions.get(ii + 1), br = block.instructions.get(ii + 2);
                        OptionalLong limit = cmp.operands.size() < 2 ? OptionalLong.empty()
                            : Ir2Tlcs900.parseImmediate(cmp.operands.get(1));
                        String left = homes.get(instr.operands.get(0)), right = homes.get(instr.operands.get(1));
                        if (Set.of("cmp:ult", "cmp:uge").contains(cmp.op)
                                && cmp.operands.get(0).equals(instr.name) && cmp.operands.get(2).equals("i32")
                                && uses.get(cmp.name) == 1 && br.op.equals("branch")
                                && br.operands.equals(List.of(cmp.name)) && limit.isPresent()
                                && (limit.getAsLong() & 0xffff) == 0 && (limit.getAsLong() & 0xffffffffL) != 0
                                && Set.of("xbc", "xde", "xhl").contains(left == null ? "" : left)
                                && Set.of("xbc", "xde", "xhl").contains(right == null ? "" : right)) {
                            String dest = target(instr.name).substring(1);
                            output.add("\tld " + dest + ", q" + left.substring(1));
                            output.add("\tor " + dest + ", q" + right.substring(1));
                            output.add("\tcp " + dest + ", " + Ir2Tlcs900.fmtImm((limit.getAsLong() & 0xffffffffL) >>> 16));
                            branch(output, prefix, block.label, br, condition(cmp.op.substring(4)));
                            ii += 2;
                            continue;
                        }
                    }
                    if (instr.op.equals("shl") && instr.type.equals("i32") && uses.get(instr.name) == 1
                            && ii + 1 < block.instructions.size()) {
                        Instruction next = block.instructions.get(ii + 1);
                        OptionalLong mask = next.operands.size() < 2 ? OptionalLong.empty()
                            : Ir2Tlcs900.parseImmediate(next.operands.get(1));
                        int shift = Integer.parseInt(instr.operands.get(1));
                        if (next.op.equals("and") && next.type.equals("i32")
                                && next.operands.get(0).equals(instr.name) && mask.isPresent() && shift > 0) {
                            long value = mask.getAsLong() & 0xffffffffL, unshifted = value >>> shift;
                            int drop = Long.numberOfTrailingZeros(unshifted);
                            int width = 64 - Long.numberOfLeadingZeros(unshifted);
                            if (drop > 0 && drop <= 16 && drop + shift <= 16 && width + shift <= 32
                                    && value == (unshifted << shift)
                                    && unshifted == ((1L << width) - (1L << drop))
                                    && unsignedBound(instr.operands.get(0), block.label) <= (1L << width)) {
                                String dest = target(next.name);
                                load(output, dest, instr.operands.get(0));
                                output.add("\tsrl " + drop + ", " + dest);
                                output.add("\tsla " + (drop + shift) + ", " + dest);
                                store(output, next.name, dest);
                                ii++;
                                continue;
                            }
                        }
                    }
                    if (instr.op.equals("shl") && instr.type.equals("i32")
                            && instr.operands.get(1).equals("16") && uses.get(instr.name) == 1
                            && ii + 1 < block.instructions.size()) {
                        Instruction next = block.instructions.get(ii + 1);
                        if (next.op.equals("add") && next.type.equals("i32")
                                && next.operands.contains(instr.name)) {
                            String other = next.operands.get(next.operands.get(0).equals(instr.name) ? 1 : 0);
                            OptionalLong constant = Ir2Tlcs900.parseImmediate(other);
                            if (constant.isPresent() && (constant.getAsLong() & 0xffff) == 0) {
                                String dest = target(next.name);
                                load(output, dest, instr.operands.get(0));
                                int adjustment = (short) (constant.getAsLong() >>> 16);
                                if (adjustment != 0)
                                    output.add("\t" + (adjustment < 0 ? "sub " : "add ")
                                        + dest.substring(1) + ", " + Ir2Tlcs900.fmtImm(Math.abs(adjustment)));
                                output.add("\tsla 16, " + dest);
                                store(output, next.name, dest);
                                ii++;
                                continue;
                            }
                        }
                    }
                    if (instr.op.equals("and") && ii + 2 < block.instructions.size()) {
                        Instruction cmp = block.instructions.get(ii + 1);
                        Instruction br = block.instructions.get(ii + 2);
                        OptionalLong mask = Ir2Tlcs900.parseImmediate(instr.operands.get(1));
                        if (mask.isPresent() && mask.getAsLong() > 0 && mask.getAsLong() <= 0x8000
                                && mask.getAsLong() < (1L << bits(instr.type))
                                && Long.bitCount(mask.getAsLong()) == 1 && uses.get(instr.name) == 1
                                && Set.of("cmp:eq", "cmp:ne").contains(cmp.op)
                                && cmp.operands.get(0).equals(instr.name) && cmp.operands.get(1).equals("0")
                                && uses.get(cmp.name) == 1 && br.op.equals("branch")
                                && br.operands.equals(List.of(cmp.name))) {
                            String source = homes.get(instr.operands.get(0));
                            if (Arrays.asList(PRIMARY).contains(source)) {
                                source = source.substring(1);
                            } else {
                                load(output, "xwa", instr.operands.get(0));
                                source = "wa";
                            }
                            output.add("\tbit " + Long.numberOfTrailingZeros(mask.getAsLong()) + ", " + source);
                            branch(output, prefix, block.label, br, cmp.op.equals("cmp:eq") ? "Z" : "NZ");
                            ii += 2;
                            continue;
                        }
                    }
                    if (instr.op.equals("trunc") && uses.get(instr.name) == 1
                            && ii + 1 < block.instructions.size()) {
                        Instruction next = block.instructions.get(ii + 1);
                        if (Set.of("store", "store:offset").contains(next.op) && next.operands.get(0).equals(instr.name)) {
                            List<String> operands = new ArrayList<>(next.operands);
                            operands.set(0, instr.operands.get(0));
                            instruction(output, prefix, block.label,
                                new Instruction(null, next.op, next.type, operands, List.of(), List.of()));
                            ii++;
                            continue;
                        }
                    }
                    if (instr.op.equals("gep") && ii + 2 < block.instructions.size()
                            && indexedByteLoad(output, block.label, instr,
                                block.instructions.get(ii + 1), block.instructions.get(ii + 2))) {
                        ii += 2;
                        continue;
                    }
                    if (instr.op.startsWith("cmp:") && ii + 1 < block.instructions.size()) {
                        Instruction next = block.instructions.get(ii + 1);
                        if (next.op.equals("branch") && next.operands.equals(List.of(instr.name))
                                && uses.get(instr.name) == 1) {
                            compare(output, instr, ii > 0 && wordScratchResult(block.instructions.get(ii - 1), instr.operands.get(0)));
                            branch(output, prefix, block.label, next, condition(instr.op.substring(4)));
                            ii++;
                            continue;
                        }
                    }
                    instruction(output, prefix, block.label, instr);
                }
            }
            output.add(prefix + "exit:");
            output.add("\tadd xsp, " + frameSize);
            for (int i = saved.size() - 1; i >= 0; i--) output.add("\tpop " + saved.get(i));
            for (int i = output.size() - 2; i >= start; i--)
                if (output.get(i).startsWith("\tjrl ")
                        && output.get(i + 1).equals(output.get(i).substring(5) + ":"))
                    output.remove(i);
            mergeCommonTails(output.subList(start, output.size()));
            forwardScratchValues(output.subList(start, output.size()));
            eliminateRegisterRoundTrips(output.subList(start, output.size()));
            narrowByteAccumulatorOr(output.subList(start, output.size()));
            hoistLatchEdgeCopies(output.subList(start, output.size()));
            compactLoopContext(output.subList(start, output.size()), frameSize);
            output.add(CONTEXT_END);
        }
        /**
         * load i8 (gep (gep base, a), b) where one index is a bounded LSHR below 0x8000:
         * fold base into the other (single-use) index and use (r32+r16) addressing.
         * The bound makes signed and unsigned 16-bit index extension agree.
         */
        private boolean indexedByteLoad(List<String> out, String block, Instruction first,
                                        Instruction second, Instruction load) {
            if (!first.operands.get(2).equals("i8") || !second.op.equals("gep")
                    || !second.operands.get(2).equals("i8") || !second.operands.get(0).equals(first.name)
                    || !load.op.equals("load") || !load.type.equals("i8")
                    || !load.operands.get(0).equals(second.name)
                    || uses.get(first.name) != 1 || uses.get(second.name) != 1) return false;
            String base = first.operands.get(0);
            if (!types.containsKey(base)) return false;
            for (int smallIndex = 0; smallIndex < 2; smallIndex++) {
                String small = smallIndex == 0 ? first.operands.get(1) : second.operands.get(1);
                String big = smallIndex == 0 ? second.operands.get(1) : first.operands.get(1);
                if (!types.containsKey(small) || !types.containsKey(big) || uses.get(big) != 1
                        || small.equals(big) || big.equals(base) || small.equals(base)) continue;
                String smallHome = homes.get(small), bigHome = homes.get(big);
                if (!Arrays.asList(PRIMARY).contains(smallHome) || !Arrays.asList(PRIMARY).contains(bigHome)
                        || smallHome.equals(bigHome) || bigHome.equals(homes.get(base))) continue;
                Instruction shift = definition(small);
                if (shift == null || !shift.op.equals("lshr") || !shift.type.equals("i32")) continue;
                long bound = unsignedBound(shift.operands.get(0), block);
                if (bound > (1L << 32) - 1 || ((bound - 1) >>> Integer.parseInt(shift.operands.get(1))) >= 0x8000)
                    continue;
                out.add("\tadd " + bigHome + ", " + operand(base));
                out.add("\tld xwa, 0");
                out.add("\tld a, (" + bigHome + "+" + smallHome.substring(1) + ")");
                store(out, load.name, "xwa");
                return true;
            }
            return false;
        }
        private String slot(String value) { return "(xsp+" + slots.get(value) + ")"; }
        private String operand(String value) {
            if (types.containsKey(value)) return homes.get(value) == null ? slot(value) : homes.get(value);
            if (value.equals("true")) return "1";
            if (value.equals("false")) return "0";
            Matcher pointer = Pattern.compile("inttoptr \\(i32 (-?\\d+) to ptr\\)").matcher(value);
            if (pointer.matches()) value = pointer.group(1);
            return Ir2Tlcs900.fmtImm(Long.parseLong(value) & 0xFFFFFFFFL);
        }
        private void load(List<String> out, String reg, String value) {
            // A global symbol address is materialized with lda (it is not an inline
            // operand); everything else resolves through operand().
            if (value.startsWith("@")) {
                out.add("\tlda " + reg + ", _" + value.substring(1));
                return;
            }
            String source = operand(value);
            if (!reg.equals(source)) out.add("\tld " + reg + ", " + source);
        }
        private void store(List<String> out, String name, String reg) {
            String dest = homes.get(name);
            if (dest == null) dest = slot(name);
            if (!dest.equals(reg)) out.add("\tld " + dest + ", " + reg);
        }
        private String target(String name) {
            String home = homes.get(name);
            return Arrays.asList(PRIMARY).contains(home) ? home : "xwa";
        }
        private static void canonical(List<String> out, String reg, String type) {
            int bits = bits(type);
            if (bits < 32) out.add("\tand " + reg + ", " + Ir2Tlcs900.fmtImm((1L << bits) - 1));
        }
        private boolean shiftedValueFits(String value, String type) {
            for (Block block : blocks)
                for (Instruction instruction : block.instructions)
                    if (value.equals(instruction.name) && instruction.op.equals("lshr")) {
                        int amount = Integer.parseInt(instruction.operands.get(1));
                        return bits(instruction.type) - amount <= bits(type);
                    }
            return false;
        }
        private String wordOperand(String value) {
            if (types.containsKey(value)) {
                String home = homes.get(value);
                return home == null ? slot(value) : Arrays.asList(PRIMARY).contains(home)
                    ? home.substring(1) : "r" + home.substring(1);
            }
            return Ir2Tlcs900.fmtImm(Ir2Tlcs900.parseImmediate(value).orElseThrow() & 0xffff);
        }
        private boolean wordCoalesced(Instruction instr) {
            return instr.type != null && instr.type.equals("i16")
                && Set.of("add", "sub", "and", "or", "xor").contains(instr.op)
                && homes.get(instr.name) != null && "i16".equals(types.get(instr.operands.get(0)))
                && homes.get(instr.name).equals(homes.get(instr.operands.get(0)));
        }
        private boolean wordScratchResult(Instruction instr, String value) {
            return value.equals(instr.name) && wordCoalesced(instr) && target(instr.name).equals("xwa")
                && !bankStep(instr);
        }
        /** A banked word counter stepped by 1..8 is updated in place, without WA. */
        private boolean bankStep(Instruction instr) {
            if (!wordCoalesced(instr) || !Set.of("add", "sub").contains(instr.op)
                    || !Arrays.asList(BANK).contains(homes.get(instr.name))) return false;
            OptionalLong constant = Ir2Tlcs900.parseImmediate(instr.operands.get(1));
            return constant.isPresent() && constant.getAsLong() >= 1 && constant.getAsLong() <= 8;
        }
        private void compare(List<String> out, Instruction instr) { compare(out, instr, false); }
        private void compare(List<String> out, Instruction instr, boolean scratchAvailable) {
            if (instr.operands.get(2).equals("i16")) {
                String home = homes.get(instr.operands.get(0));
                if (Arrays.asList(BANK).contains(home) && types.containsKey(instr.operands.get(0))
                        && Ir2Tlcs900.parseImmediate(instr.operands.get(1)).isPresent()) {
                    out.add("\tcp r" + home.substring(1) + ", " + wordOperand(instr.operands.get(1)));
                    return;
                }
                String lhs = Arrays.asList(PRIMARY).contains(home) ? home.substring(1) : "wa";
                if (!Arrays.asList(PRIMARY).contains(home) && !scratchAvailable)
                    out.add("\tld wa, " + wordOperand(instr.operands.get(0)));
                out.add("\tcp " + lhs + ", " + wordOperand(instr.operands.get(1)));
                return;
            }
            String lhs = homes.get(instr.operands.get(0));
            if (!Arrays.asList(PRIMARY).contains(lhs)) {
                load(out, "xwa", instr.operands.get(0));
                lhs = "xwa";
            }
            String type = instr.operands.get(2);
            if (!types.containsKey(instr.operands.get(0))) canonical(out, lhs, type);
            String rhs = instr.operands.get(1);
            OptionalLong immediate = Ir2Tlcs900.parseImmediate(rhs);
            String source = operand(rhs);
            if (immediate.isPresent())
                source = Ir2Tlcs900.fmtImm(immediate.getAsLong() & ((1L << bits(type)) - 1));
            out.add("\tcp " + lhs + ", " + source);
        }
        private static String condition(String pred) {
            return switch (pred) {
                case "eq" -> "Z"; case "ne" -> "NZ"; case "ult" -> "C";
                case "uge" -> "NC"; case "ugt" -> "UGT"; case "ule" -> "ULE";
                default -> throw new IllegalArgumentException("unsupported predicate " + pred);
            };
        }
        private void binary(List<String> out, String name, String type, String op, String lhs, String rhs) {
            Instruction instr = new Instruction(name, op, type, List.of(lhs, rhs), List.of(), List.of());
            if (wordCoalesced(instr)) {
                String home = homes.get(name), dest = target(name).substring(1);
                OptionalLong constant = Ir2Tlcs900.parseImmediate(rhs);
                if (bankStep(instr)) {
                    out.add("\t" + (op.equals("add") ? "inc" : "dec") + " " + constant.getAsLong() + ", r" + home.substring(1));
                    return;
                }
                if (dest.equals("wa")) out.add("\tld wa, " + wordOperand(lhs));
                // INC/DEC word forms are safe here: LLVM does not expose CPU flags.
                if (Set.of("add", "sub").contains(op) && constant.isPresent()
                        && constant.getAsLong() >= 1 && constant.getAsLong() <= 8)
                    out.add("\t" + (op.equals("add") ? "inc" : "dec") + " " + constant.getAsLong() + ", " + dest);
                else out.add("\t" + op + " " + dest + ", " + wordOperand(rhs));
                if (dest.equals("wa")) out.add("\tld r" + home.substring(1) + ", wa");
                return;
            }
            String dest = target(name);
            if (dest.equals(operand(rhs)) && !dest.equals(operand(lhs))) {
                if (op.equals("sub")) {
                    dest = "xwa";
                } else {
                    String swap = lhs;
                    lhs = rhs;
                    rhs = swap;
                }
            }
            load(out, dest, lhs);
            out.add("\t" + op + " " + dest + ", " + operand(rhs));
            canonical(out, dest, type);
            store(out, name, dest);
        }
        private void instruction(List<String> out, String prefix, String block, Instruction i) {
            List<String> a = i.operands;
            switch (i.op) {
                case "add", "sub", "and", "or", "xor" ->
                    binary(out, i.name, i.type, i.op, a.get(0), a.get(1));
                case "shl", "lshr", "ashr" -> {
                    String dest = target(i.name);
                    if (i.op.equals("ashr") && bits(i.type) < 32) dest = "xwa";
                    load(out, dest, a.get(0));
                    if (i.op.equals("ashr") && bits(i.type) < 32) signExtend(out, i.type);
                    int amount = Integer.parseInt(a.get(1));
                    String op = switch (i.op) { case "shl" -> "sla"; case "lshr" -> "srl"; default -> "sra"; };
                    while (amount > 0) {
                        int part = Math.min(16, amount);
                        out.add("\t" + op + " " + part + ", " + dest);
                        amount -= part;
                    }
                    canonical(out, dest, i.type);
                    store(out, i.name, dest);
                }
                case "trunc", "zext", "sext" -> {
                    if (i.op.equals("zext") && homes.get(i.name) != null
                            && homes.get(i.name).equals(homes.get(a.get(0)))) break;
                    String dest = i.op.equals("sext") ? "xwa" : target(i.name);
                    load(out, dest, a.get(0));
                    if (!types.containsKey(a.get(0))) canonical(out, dest, a.get(1));
                    if (i.op.equals("sext")) signExtend(out, a.get(1));
                    if (!i.op.equals("trunc") || !shiftedValueFits(a.get(0), i.type))
                        canonical(out, dest, i.type);
                    store(out, i.name, dest);
                }
                case "gep" -> {
                    int size = bits(a.get(2)) / 8;
                    String base = a.get(0);
                    boolean globalBase = base.startsWith("@");
                    if (size == 1 && !globalBase) {
                        binary(out, i.name, "ptr", "add", base, a.get(1));
                        break;
                    }
                    String dest = target(i.name);
                    OptionalLong index = Ir2Tlcs900.parseImmediate(a.get(1));
                    if (globalBase) {
                        // Materialize the global symbol address, then add index*stride.
                        // For a variable index, compute scaled index in a scratch that is
                        // NOT dest (dest may be xwa when the result has no PRIMARY home),
                        // then lda the base into dest and add the scratch.
                        String sym = "_" + base.substring(1);
                        if (index.isPresent()) {
                            out.add("\tlda " + dest + ", " + sym);
                            long off = index.getAsLong() * size & 0xFFFFFFFFL;
                            if (off != 0) out.add("\tadd " + dest + ", " + Ir2Tlcs900.fmtImm(off));
                        } else {
                            boolean borrowXhl = dest.equals("xwa");
                            String indexRegister = borrowXhl ? "xhl" : "xwa";
                            if (borrowXhl) out.add("\tld (xsp+" + scratch + "), xhl");
                            load(out, indexRegister, a.get(1));
                            if (size != 1) out.add("\tsla " + (size == 2 ? 1 : 2) + ", " + indexRegister);
                            out.add("\tlda " + dest + ", " + sym);
                            out.add("\tadd " + dest + ", " + indexRegister);
                            if (borrowXhl) out.add("\tld xhl, (xsp+" + scratch + ")");
                        }
                        store(out, i.name, dest);
                        break;
                    }
                    if (index.isPresent()) {
                        load(out, dest, base);
                        out.add("\tadd " + dest + ", " + Ir2Tlcs900.fmtImm(index.getAsLong() * size & 0xFFFFFFFFL));
                    } else {
                        if (dest.equals(operand(base)) && !dest.equals(operand(a.get(1)))) {
                            load(out, "xwa", a.get(1));
                            if (size != 1) out.add("\tsla " + (size == 2 ? 1 : 2) + ", xwa");
                            out.add("\tadd " + dest + ", xwa");
                        } else {
                            load(out, dest, a.get(1));
                            if (size != 1) out.add("\tsla " + (size == 2 ? 1 : 2) + ", " + dest);
                            out.add("\tadd " + dest + ", " + operand(base));
                        }
                    }
                    store(out, i.name, dest);
                }
                case "load", "load:offset" -> {
                    int offset = i.op.equals("load:offset") ? Integer.parseInt(a.get(1)) : 0;
                    String address = homes.get(a.get(0));
                    if (bits(i.type) == 8 && Arrays.asList(PRIMARY).contains(address)) {
                        out.add("\tld xwa, 0");
                        out.add("\tld a, " + memoryAddress(address, offset));
                        store(out, i.name, "xwa");
                        break;
                    }
                    load(out, "xwa", a.get(0));
                    String dest = bits(i.type) == 8 ? "a" : bits(i.type) == 16 ? "wa" : "xwa";
                    out.add("\tld " + dest + ", " + memoryAddress("xwa", offset));
                    if (bits(i.type) == 8) out.add("\textz wa");
                    if (bits(i.type) < 32) out.add("\textz xwa");
                    store(out, i.name, "xwa");
                }
                case "store", "store:offset" -> {
                    int offset = i.op.equals("store:offset") ? Integer.parseInt(a.get(2)) : 0;
                    String value = homes.get(a.get(0));
                    String address = homes.get(a.get(1));
                    if (Arrays.asList(PRIMARY).contains(value)
                            && (bits(i.type) != 8 || Set.of("xbc", "xde", "xhl").contains(value))) {
                        if (!Arrays.asList(PRIMARY).contains(address)) {
                            load(out, "xwa", a.get(1));
                            address = "xwa";
                        }
                        String source = bits(i.type) == 32 ? value : bits(i.type) == 16
                            ? value.substring(1) : value.equals("xbc") ? "c" : value.equals("xde") ? "e" : "l";
                        out.add("\tld " + memoryAddress(address, offset) + ", " + source);
                        break;
                    }
                    load(out, "xwa", a.get(1));
                    out.add("\tld (xsp+" + scratch + "), xhl");
                    load(out, "xhl", a.get(0));
                    String source = bits(i.type) == 8 ? "l" : bits(i.type) == 16 ? "hl" : "xhl";
                    out.add("\tld " + memoryAddress("xwa", offset) + ", " + source);
                    out.add("\tld xhl, (xsp+" + scratch + ")");
                }
                case "branch" -> branch(out, prefix, block, i, null);
                default -> {
                    if (!i.op.startsWith("cmp:")) throw new IllegalStateException("unlowered " + i.op);
                    compare(out, i);
                    out.add("\tscc " + condition(i.op.substring(4)) + ", a");
                    out.add("\textz wa");
                    out.add("\textz xwa");
                    store(out, i.name, "xwa");
                }
            }
        }
        private static String memoryAddress(String register, int offset) {
            return "(" + register + (offset == 0 ? "" : offset > 0 ? "+" + offset : Integer.toString(offset)) + ")";
        }
        private static void signExtend(List<String> out, String type) {
            if (type.equals("i1")) {
                out.add("\txor xwa, 0ffffffffh");
                out.add("\tadd xwa, 1");
            } else {
                if (type.equals("i8")) out.add("\texts wa");
                if (!type.equals("i32")) out.add("\texts xwa");
            }
        }
        private void branch(List<String> out, String prefix, String block, Instruction i, String cc) {
            if (i.successors.size() == 1) {
                edge(out, prefix, block, i.successors.get(0));
            } else {
                if (cc == null) {
                    load(out, "xwa", i.operands.get(0));
                    out.add("\tor xwa, xwa");
                    cc = "NZ";
                }
                if (copiesFor(block, i.successors.get(0)).isEmpty()) {
                    out.add("\tjrl " + cc + ", " + prefix
                        + (labels.contains(i.successors.get(0)) ? i.successors.get(0) : "exit"));
                    edge(out, prefix, block, i.successors.get(1));
                    return;
                }
                String edge = prefix + "edge_" + edgeNumber++;
                out.add("\tjrl " + cc + ", " + edge);
                edge(out, prefix, block, i.successors.get(1));
                out.add(edge + ":");
                edge(out, prefix, block, i.successors.get(0));
            }
        }
        private void edge(List<String> out, String prefix, String from, String to) {
            List<Instruction> phis = copiesFor(from, to);
            List<Instruction> remaining = new ArrayList<>(phis);
            while (!remaining.isEmpty()) {
                Instruction ready = null;
                for (Instruction phi : remaining) {
                    String dest = location(phi.name);
                    boolean needed = false;
                    for (Instruction other : remaining)
                        if (other != phi && dest.equals(location(incoming(other, from)))) needed = true;
                    if (!needed) { ready = phi; break; }
                }
                if (ready == null) break;
                String value = incoming(ready, from);
                String dest = target(ready.name);
                load(out, dest, value);
                int offset = phiOffsets.getOrDefault(new PhiEdge(ready.name, from), 0);
                if (offset != 0) out.add("\tadd " + dest + ", " + Ir2Tlcs900.fmtImm(offset & 0xffffffffL));
                if (!types.containsKey(value)) canonical(out, dest, ready.type);
                store(out, ready.name, dest);
                remaining.remove(ready);
            }
            List<Instruction> pending = new ArrayList<>();
            for (Instruction phi : remaining) {
                String value = incoming(phi, from);
                load(out, "xwa", value);
                int offset = phiOffsets.getOrDefault(new PhiEdge(phi.name, from), 0);
                if (offset != 0) out.add("\tadd xwa, " + Ir2Tlcs900.fmtImm(offset & 0xffffffffL));
                if (!types.containsKey(value)) canonical(out, "xwa", phi.type);
                out.add("\tld (xsp+" + (copies + pending.size() * 4) + "), xwa");
                pending.add(phi);
            }
            for (int index = 0; index < pending.size(); index++) {
                out.add("\tld xwa, (xsp+" + (copies + index * 4) + ")");
                store(out, pending.get(index).name, "xwa");
            }
            out.add("\tjrl " + prefix + (labels.contains(to) ? to : "exit"));
        }
        private String incoming(Instruction phi, String from) {
            return phi.incoming.stream().filter(p -> p.predecessor.equals(from))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("missing phi edge from " + from)).value;
        }
        private String location(String value) {
            if (!types.containsKey(value)) return value;
            return homes.get(value) == null ? slot(value) : homes.get(value);
        }
        private List<Instruction> copiesFor(String from, String to) {
            return blocks.stream().filter(b -> b.label.equals(to))
                .flatMap(b -> b.instructions.stream()).filter(i -> i.op.equals("phi"))
                .filter(i -> phiOffsets.getOrDefault(new PhiEdge(i.name, from), 0) != 0
                    || !location(i.name).equals(location(incoming(i, from)))).toList();
        }
    }
    private static int bits(String type) { return type.equals("ptr") ? 32 : Integer.parseInt(type.substring(1)); }
}
