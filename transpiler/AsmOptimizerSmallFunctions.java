import java.util.*;
import java.util.regex.*;

/** Late, size-bounded inlining of closed-module straight-line functions. */
final class AsmOptimizerSmallFunctions {
    private static final Pattern STACK = Pattern.compile("\\(xsp(?:\\+(\\d+))?\\)");
    private static final Pattern SP = Pattern.compile("(?<![\\w.$])(?:x?sp|qsp|q(?:sp[hl])|rsp[0-3])(?![\\w.$])");
    private static final Pattern LOCAL = Pattern.compile("\\.[\\w.$]+");
    private static final Pattern LOCAL_LABEL = Pattern.compile("(\\.[\\w.$]+):");
    private static final String BLOCK_MARK = ";@cc900-block ";
    private static final String EXIT = ".lbb_inl_exit";
    private AsmOptimizerSmallFunctions() {}

    static List<String> run(List<String> lines) {
        if (!Boolean.parseBoolean(System.getProperty("ngpc.inlineSmallFunctions", "true"))
                || !lines.contains(AsmPatterns.BANK_ZERO_ABI)
                || lines.contains(AsmPatterns.PARTIAL_MODULE_MARKER)
                || AsmPatterns.EXTERNAL_SYMBOLS.get() == null
                || lines.stream().anyMatch(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS)))
            return new ArrayList<>(lines);
        return inline(lines, AsmPatterns.EXTERNAL_SYMBOLS.get(), false);
    }

    /** cc900 translation units: every translated function follows the Toshiba ABI, so no
     *  function-abi markers are needed. Only static functions that no verbatim text mentions are
     *  candidates. Runs after register parameters, whose converted callees have no stack arguments;
     *  bodies reading stack arguments are rejected by {@link #rebase}. */
    static List<String> runCc900(List<String> lines) {
        Set<String> exported = AsmOptimizerRegisterParameters.CC900_EXPORTED.get();
        if (exported == null || !Boolean.parseBoolean(System.getProperty("ngpc.inlineSmallFunctions", "true"))
                || !lines.contains(AsmPatterns.BANK_ZERO_ABI)) return new ArrayList<>(lines);
        return inline(lines, exported, true);
    }

    private static List<String> inline(List<String> lines, Set<String> external, boolean cc900) {
        var out = new ArrayList<>(lines);
        int[] serial = {0};
        boolean changed;
        do {
            changed = false;
            var fences = AsmOptimizer.protectedFunctions(out);
            Map<String, Integer> starts = new HashMap<>();
            Map<String, Boolean> frameProofs = new HashMap<>();
            for (int i = 0; i < out.size(); i++) if (AsmPatterns.isGlobalLabelRaw(out.get(i))) {
                String name = AsmPatterns.coreLower(out.get(i)).replaceFirst(":$", "");
                if (starts.putIfAbsent(name, i) != null) starts.put(name, -1);
            }
            AsmPatterns.DirectCallIndex callIndex = AsmPatterns.DirectCallIndex.build(out);
            Map<String, Integer> totalTokenLines = null;
            Set<String> tokenScratch = new HashSet<>();
            Set<Integer> canonical = null;
            for (int start = 0; start < out.size(); start++) {
                if (!AsmPatterns.isGlobalLabelRaw(out.get(start)) || fenced(fences, start)) continue;
                int end = start + 1;
                while (end < out.size() && !AsmPatterns.isGlobalLabelRaw(out.get(end))
                        && !out.get(end).startsWith(AsmOptimizer.PROTECTED_BEGIN)
                        && !out.get(end).startsWith(AsmOptimizer.PROTECTED_END)
                        && !AsmPatterns.coreLower(out.get(end)).equals("end")) end++;
                if (!cc900 && !hasAbi(out, start, end)) continue;
                if (!cc900) {
                    int codeLines = 0;
                    boolean rejected = false;
                    for (int i = start + 1; i < end; i++) {
                        String c = AsmPatterns.coreLower(out.get(i));
                        if (c.isEmpty()) continue;
                        if (c.endsWith(":") || ++codeLines > 17) { rejected = true; break; }
                    }
                    if (rejected) continue;
                }
                String name = AsmPatterns.coreLower(out.get(start)).replaceFirst(":$", "");
                List<Integer> sites = callIndex.directCallSitesOnly(name, start, end, external);
                if (sites == null || sites.size() > 3 || sites.stream().anyMatch(s -> fenced(fences, s))) continue;
                boolean callers = true;
                for (int site : sites) {
                    int caller = site;
                    while (caller >= 0 && !AsmPatterns.isGlobalLabelRaw(out.get(caller))) caller--;
                    if (caller < 0 || !cc900 && !hasAbi(out, caller, site)) { callers = false; break; }
                }
                if (!callers) continue;
                boolean hasLda = false;
                for (int i = start + 1; i < end; i++) {
                    String c = AsmPatterns.coreLower(out.get(i));
                    if (c.startsWith("lda ") && c.contains("xsp")) { hasLda = true; break; }
                }
                if (hasLda && canonical == null) canonical = AsmOptimizerStackAdjustments.canonicalLdaPositions(out);
                List<String> body = body(out, start, end, canonical == null ? Set.of() : canonical, starts, frameProofs, cc900);
                if (body == null) continue;
                if (body.stream().anyMatch(l -> l.endsWith(":") && !l.equals(EXIT + ":"))) {
                    if (totalTokenLines == null) totalTokenLines = AsmPatterns.countIdentLines(out, true);
                    if (!labelsPrivate(out, start, end, body, totalTokenLines, tokenScratch)) continue;
                }
                int bytes = 0;
                for (String line : body) {
                    int size = AsmOptimizerRelativeTransfers.instructionBytes(line);
                    if (size < 0) { bytes = 97; break; }
                    bytes += size;
                }
                // CALL can later shorten to three bytes; body sizes are upper bounds.
                if (bytes > 96 || (sites.size() - 1) * bytes > sites.size() * 3 + 1) continue;
                var trial = new ArrayList<String>();
                var clonedLda = new ArrayList<Integer>();
                Set<Integer> calls = new HashSet<>(sites);
                for (int i = 0; i < out.size(); i++) {
                    // cc900 verbatim-block placeholders (comments, directives) stay in place.
                    if (i >= start && i < end && !(cc900 && out.get(i).startsWith(BLOCK_MARK))) continue;
                    if (!calls.contains(i)) { trial.add(out.get(i)); continue; }
                    for (String line : relabel(body, out, trial, serial)) {
                        if (AsmPatterns.parseCore(AsmPatterns.coreLower(line)).op().equals("lda")
                                && SP.matcher(AsmPatterns.coreLower(line)).find()) clonedLda.add(trial.size());
                        trial.add(line);
                    }
                }
                if (!clonedLda.isEmpty()
                        && !AsmOptimizerStackAdjustments.canonicalLdaPositions(trial).containsAll(clonedLda)) continue;
                out = trial;
                changed = true;
                break;
            }
        } while (changed);
        return out;
    }

    private static boolean fenced(List<AsmOptimizer.ProtectedFunction> fences, int at) {
        return fences.stream().anyMatch(f -> at >= f.start() && at < f.end());
    }

    private static boolean hasAbi(List<String> lines, int start, int end) {
        for (int i = start + 1; i < end; i++) {
            if (lines.get(i).startsWith("; function-abi: return=")) return true;
            if (!AsmPatterns.coreLower(lines.get(i)).isEmpty()) return false;
        }
        return false;
    }

    /** cc900 bodies may branch between their own local labels at stack depth zero: every
     *  {@code ret} becomes a jump to {@link #EXIT}, placed after the copy. */
    private static List<String> body(List<String> lines, int start, int end, Set<Integer> canonical,
            Map<String, Integer> starts, Map<String, Boolean> frameProofs, boolean cc900) {
        // cc900 reads its stack arguments in place; without the return address the caller
        // frame starts four bytes lower, so every offset past it maps exactly.
        int arguments = cc900 ? 252 : 0, depth = 0, instructions = 0;
        boolean returned = false, metadata = false;
        Set<Integer> initialized = new HashSet<>();
        Set<String> defined = new HashSet<>(), targets = new HashSet<>();
        var body = new ArrayList<String>();
        for (int i = start + 1; i < end; i++) {
            String raw = lines.get(i);
            if (raw.startsWith(AsmOptimizerRegisterParameters.STACK_ARGS)) {
                if (metadata) return null;
                metadata = true;
                String sizes = raw.substring(AsmOptimizerRegisterParameters.STACK_ARGS.length());
                if (!sizes.matches("[124](,[124])*")) return null;
                for (String size : sizes.split(",")) arguments += Math.max(2, Integer.parseInt(size));
            }
            String core = AsmPatterns.coreLower(raw);
            var n = AsmPatterns.parseCore(core);
            if (core.isEmpty()) continue;
            if (core.matches(".*(?<![\\w.$])\\$.*")) return null;
            if (cc900) {
                Matcher label = LOCAL_LABEL.matcher(core);
                if (label.matches()) {
                    if (depth != 0 || !defined.add(label.group(1))) return null;
                    body.add(label.group(1) + ":");
                    returned = false;
                    continue;
                }
                if (n.op().matches("retc?") && n.right().isEmpty() && n.op().equals("ret") == n.left().isEmpty()) {
                    if (depth != 0) return null;
                    body.add("\tjr " + (n.left().isEmpty() ? "" : n.left() + ",") + EXIT);
                    returned = n.left().isEmpty();
                    continue;
                }
                if (n.op().matches("jr|jrl|jp")) {
                    String target = n.right().isEmpty() ? n.left() : n.right();
                    if (depth != 0 || !LOCAL.matcher(target).matches()) return null;
                    targets.add(target);
                    body.add("\t" + n.op() + " " + (n.right().isEmpty() ? "" : n.left() + ",") + target);
                    returned = false;
                    continue;
                }
            }
            if (returned || n.op().endsWith(":")) return null;
            if (n.equals(new AsmPatterns.Instruction("ret", "", ""))) {
                if (depth != 0) return null;
                returned = true;
                continue;
            }
            if (instructions++ >= 16) return null;
            Long delta = AsmPatterns.compactStackDelta(n);
            if (delta != null) {
                if (!n.op().matches("inc|dec|lda") || n.op().equals("lda") && !canonical.contains(i)) return null;
                int next = depth - delta.intValue();
                if (next < 0 || next > 256) return null;
                initialized.removeIf(b -> b < -next);
                depth = next;
                body.add("\t" + AsmPatterns.stripComment(raw));
                continue;
            }
            if (n.op().matches("call|calr")) {
                if (!n.right().isEmpty() || !AsmPatterns.isGlobalName(n.left())
                        || !initialized(initialized, -depth, depth)
                        || !nestedFramesUnescaped(lines, n.left(), starts, frameProofs, new HashSet<>())
                        || !AsmPatterns.callsUseOnlyStackArguments(lines, n.left(), depth, new HashSet<>())) return null;
                body.add("\t" + AsmPatterns.stripComment(raw));
                continue;
            }
            boolean push = n.op().matches("push|pushw"), pop = n.op().equals("pop");
            int payload = AsmPatterns.registerBytes(n.left()).size();
            if (push || pop) {
                if (!n.op().equals("pushw") && (payload == 0 || SP.matcher(n.left()).find())) return null;
            } else if (!AsmPatterns.dataflowInstruction(AsmPatterns.memoryImmediateEffect(n), core)) return null;
            var original = AsmPatterns.parseCore(AsmPatterns.stripComment(raw).replaceAll("\\s+", " ").strip());
            String left = rebase(original.left(), n, depth, arguments, initialized, false);
            String right = rebase(original.right(), n, depth, arguments, initialized, true);
            if (left == null || right == null) return null;
            body.add("\t" + n.op() + " " + left + (right.isEmpty() ? "" : ", " + right));
            if (push) {
                int size = n.op().equals("pushw") ? 2 : Math.max(payload, 2);
                depth += size;
                for (int b = 0; b < (n.op().equals("pushw") ? 2 : payload); b++) initialized.add(-depth + b);
            } else if (pop) {
                if (depth < Math.max(payload, 2) || !initialized(initialized, -depth, payload)) return null;
                depth -= Math.max(payload, 2);
                int remaining = depth;
                initialized.removeIf(b -> b < -remaining);
            }
        }
        if (!returned || !defined.containsAll(targets)) return null;
        if (cc900) {
            if (body.get(body.size() - 1).equals("\tjr " + EXIT)) body.remove(body.size() - 1);
            if (body.stream().anyMatch(l -> l.endsWith(EXIT))) body.add(EXIT + ":");
        }
        return body;
    }

    /** Local labels of a body must not be referenced outside the callee. */
    private static boolean labelsPrivate(List<String> lines, int start, int end, List<String> body,
            Map<String, Integer> totalTokenLines, Set<String> tokenScratch) {
        Map<String, Integer> localTokenLines = new HashMap<>();
        for (int i = start + 1; i < end; i++) {
            String raw = lines.get(i);
            if (raw.indexOf('.') >= 0) AsmPatterns.addIdentTokensOnLine(raw, true, localTokenLines, 1, tokenScratch);
        }
        for (String line : body) {
            if (!line.endsWith(":") || line.equals(EXIT + ":")) continue;
            String lbl = line.substring(0, line.length() - 1).toLowerCase(Locale.ROOT);
            if (localTokenLines.getOrDefault(lbl, 0) != totalTokenLines.getOrDefault(lbl, 0)) return false;
        }
        return true;
    }

    /** Fresh local labels for one copy of a body. */
    private static List<String> relabel(List<String> body, List<String> lines, List<String> emitted, int[] serial) {
        Map<String, String> fresh = new HashMap<>();
        for (String line : body) if (line.endsWith(":")) {
            String label = line.substring(0, line.length() - 1);
            String name;
            do name = ".lbb_inl" + ++serial[0];
            while (mentions(lines, name) || mentions(emitted, name));
            fresh.put(label, name);
        }
        if (fresh.isEmpty()) return body;
        var copy = new ArrayList<String>(body.size());
        for (String line : body) {
            String text = line;
            for (var e : fresh.entrySet())
                text = text.replaceAll("(?<![\\w.$])" + Pattern.quote(e.getKey()) + "(?![\\w.$])",
                    Matcher.quoteReplacement(e.getValue()));
            copy.add(text);
        }
        return copy;
    }

    private static boolean mentions(List<String> lines, String label) {
        for (String line : lines) if (line.toLowerCase(Locale.ROOT).contains(label)) return true;
        return false;
    }

    private static String rebase(String operand, AsmPatterns.Instruction n, int depth, int arguments,
            Set<Integer> initialized, boolean right) {
        String lower = operand.toLowerCase(Locale.ROOT);
        if (!SP.matcher(lower).find()) return operand;
        Matcher stack = STACK.matcher(lower);
        if (!stack.matches()) return null;
        int offset;
        try { offset = Integer.parseInt(stack.group(1) == null ? "0" : stack.group(1)); }
        catch (NumberFormatException e) { return null; }
        int size = accessWidth(n), relative = offset - depth;
        if (size == 0) return null;
        if (relative >= 4 && (long)relative + size <= 4L + arguments) return "(xsp+" + (offset - 4) + ")";
        if (relative >= 0 || relative < -depth || relative + size > 0) return null;
        boolean store = !right && n.op().matches("ld|ldb|ldw");
        if (!store && !initialized(initialized, relative, size)) return null;
        if (store) for (int b = relative; b < relative + size; b++) initialized.add(b);
        return operand;
    }

    private static int accessWidth(AsmPatterns.Instruction n) {
        if (n.op().equals("pushw") || n.op().endsWith("w")) return 2;
        if (n.op().endsWith("b")) return 1;
        int size = AsmPatterns.registerBytes(n.left()).size();
        return size != 0 ? size : AsmPatterns.registerBytes(n.right()).size();
    }

    private static boolean nestedFramesUnescaped(List<String> lines, String target, Map<String, Integer> starts,
            Map<String, Boolean> proofs, Set<String> visiting) {
        Boolean known = proofs.get(target);
        if (known != null) return known;
        if (visiting.size() >= 32 || !visiting.add(target)) return false;
        int start = starts.getOrDefault(target, -1);
        boolean safe = start >= 0 && AsmPatterns.frameAddressUnescaped(lines, start);
        for (int i = start + 1; safe && i < lines.size() && !AsmPatterns.isGlobalLabelRaw(lines.get(i)); i++) {
            var n = AsmPatterns.parseCore(AsmPatterns.coreLower(lines.get(i)));
            if (n.op().matches("add|sub") && n.left().equals("xsp")
                    && !AsmPatterns.saveFlagsKilledBeforeReadFull(lines, i + 1)) { safe = false; break; }
            if ((n.op().matches("call|calr") || n.op().equals("jp") && n.right().isEmpty())
                    && AsmPatterns.isGlobalName(n.left())
                    && !nestedFramesUnescaped(lines, n.left(), starts, proofs, new HashSet<>(visiting))) safe = false;
        }
        proofs.put(target, safe);
        return safe;
    }

    private static boolean initialized(Set<Integer> initialized, int start, int size) {
        for (int b = start; b < start + size; b++) if (!initialized.contains(b)) return false;
        return true;
    }
}
