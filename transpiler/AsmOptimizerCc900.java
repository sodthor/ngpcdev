import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * Bridge between Toshiba cc900 output (asm900 syntax) and the optimizer's own dialect
 * (the asl-style text produced by Ir2Tlcs900), so that the generic AsmOptimizer passes
 * can be applied to a cc900 module before it is assembled by asm900.
 *
 * Pipeline: cc900 -S  ->  AsmOptimizer --dialect cc900  ->  asm900  ->  .rel
 *
 * Only compiler-generated functions made of a small, verified instruction subset are
 * translated. Everything else (data sections, directives, inline-assembly functions,
 * functions using q-lane or banked registers, interrupt handlers, ...) is kept
 * verbatim, represented in the optimizer input by one `;@cc900-block N` comment per
 * contiguous run, and must come back unchanged and in the same order.
 *
 * Differences handled by the translation:
 *   cal X           -> call x
 *   j cc,L / j L    -> jr cc,.Lbb_l123 / jr .Lbb_l123   (eq/ne spelled z/nz)
 *   ret cc          -> retc cc        (opaque op: a conditional return falls through)
 *   sll             -> sla
 *   0x1f / 1fh      -> decimal
 *   symbols         -> lower-case aliases (reversible; asm900 symbols are case sensitive)
 *   local labels Ln -> .Lbb_ln
 */
final class AsmOptimizerCc900 {
    private AsmOptimizerCc900() {}

    /** Passes applied when --passes is not given. Every pass here was reviewed against cc900 output
     *  across all cc900 projects in the repository (docs/CC900_OPTIMIZATION.md). */
    static final Set<String> DEFAULT_PASSES = new LinkedHashSet<>(List.of(
        "eliminateRedundantRegReload",
        "foldPushImmediate",
        "foldDirectLoadCopies",
        "foldComputedRegisterCopies",
        "foldByteLoadsToHighLanes",
        "mergeConsecutiveImmediateOps",
        "foldAddSubToIncDec[cfg]",
        "narrowDeadUpperImmediateLoads",
        "forwardAvailableStackStores[late]",
        "foldDeadLoadRegisterCopy[pre-q]",
        "eliminateDeadPrivateStackStores[late]",
        "promoteCc900StackSlots",
        "forwardOrdinaryBankCopySources[late]",
        "eliminateAvailableRegisterCopies[late]",
        "foldDeadRegisterCopyIntoUses",
        "foldJumpToBareRet",
        "foldMemoryAluRmw",
        "selectTier2Instructions",
        "eliminateKnownZeroExtensions",
        "foldPushRegistersAndStack",
        "foldPushMemory",
        "cleanupRegisterValuesAndSaves",
        "selectFlagDeadMasks",
        "foldCommutativeAluIntoReg",
        "foldLoadIntoImmediateCompare",
        "narrowDeadHighByteStackLoads",
        "eliminateDeadZeroExtensions[late]",
        "forwardAvailablePointerCopy[late]",
        "foldIndirectAluOperand",
        "eliminateKnownRegisterAssignments[late]",
        "eliminateRedundantZeroTests",
        "eliminateIncDecZeroComparisons",
        "foldAutoUpdateMemory",
        "foldCorpusIndexedLoads",
        "foldSafeTailCalls",
        "removeDeadInstructions",
        "narrowHighByteLogicalImmediate",
        "foldRangeProvenRamMasks",
        "selectUpperWordImmediates",
        "foldMappedCopyDestination",
        "foldAdjustedWordPush",
        "foldBlockCopySetup",
        "mergeAdjacentShifts",
        "mergeAdjacentIncDec",
        "foldCountedLoops",
        "unrollSmallLoops",
        "hoistImmediateFills",
        "removeDeadPostIncrements",
        "threadConditionalJumpTrampolines",
        "foldSmallAddressArithmetic",
        "relaxLocalTransfers",
        "narrowLocalRegisterSaves",
        "narrowLocalRegisterSaves[final]",
        "optimizeRegisterSaves",
        "foldCorpusRegisterSwaps",
        "threadCc900FlagEdges",
        "reuseCc900IndexedAddresses",
        "strengthReduceCc900IndexedLoops",
        // 2026-12-30 one-stage survey of every non-default pass (instruction deltas over all
        // retained cc900 modules), adopted after Toshiba-assembled builds and verified benches.
        "foldPeepholes",
        "coalesceBytePairLoads",
        "eliminateDeadRegisterCopies[post-q]",
        "coalesceCopiesWithReachingLoads",
        "eliminateDeadZeroExtensions[post-tier2]",
        "foldCompareRegisterCopies[final]",
        "foldCancelingPtrDeltaMem",
        "foldRegisterHomeArithmetic",
        "foldMemoryIncDecZeroTest",
        "removeFallthroughBranches",
        "invertBranchOverJump",
        "foldImmediateMemoryStores[final]",
        "removeDeadRegisterWrites",
        "narrowZeroLowImmediates",
        "hoistLoopTableAddresses",
        // Static functions only; runs in the final stage, which sees every translatable caller.
        "passRegisterParameters",
        "inlineSmallFunctions[cc900]"));

    /** Passes whose analyses are conservative over unmodelled ops (ldirw/set/res/neg/...) and Q-lane
     *  registers (including QIXH..QIZL). They may run on every translatable cc900 function. */
    static final Set<String> FOREIGN_SAFE_PASSES = foreignSafePasses();
    private static Set<String> foreignSafePasses() {
        var passes = new LinkedHashSet<>(DEFAULT_PASSES);
        passes.add("expandCc900IndexedLda");
        passes.add("foldCc900SiblingAddresses");
        return Set.copyOf(passes);
    }

    /** Keep the historical alias rejected for compatibility; use relaxLocalTransfers,
     * which explicitly treats hidden verbatim functions as layout barriers. */
    static final Set<String> REJECTED_PASSES = Set.of("shortenLocalCalls");

    private static final String BLOCK_MARK = ";@cc900-block ";

    private static final Set<String> SUPPORTED_OPS = Set.of(
        "ld", "lda", "ldb", "ldw", "push", "pushw", "pop",
        "add", "addw", "sub", "subw", "and", "or", "xor",
        "cp", "cpb", "cpw", "inc", "incb", "incw", "dec", "decb", "decw",
        "extz", "exts", "sla", "sll", "sra", "srl", "bit", "mul", "muls", "div", "scc",
        "cal", "j", "ret");

    /** Extra forms accepted for FOREIGN_SAFE_PASSES only. */
    private static final Set<String> FOREIGN_OPS = Set.of(
        "ldirw", "ldiw", "ldib", "set", "res", "neg", "cpl", "divs",
        "addb", "subb", "andb", "andw", "orb", "orw", "xorb", "xorw", "sraw");

    private static final Set<String> CONDITIONS = Set.of(
        "lt", "le", "ult", "ule", "ov", "pe", "m", "mi", "z", "eq", "c", "t", "ge", "gt",
        "uge", "ugt", "nov", "po", "p", "pl", "nz", "ne", "nc", "f");

    private static final Pattern MODELLED_REG = Pattern.compile(
        "(?:x?(?:wa|bc|de|hl|ix|iy|iz|sp)|[wabcdehl]|i[xyz][hl])");
    private static final Pattern ANY_REG = Pattern.compile(
        "(?:[xq]?(?:wa|bc|de|hl|ix|iy|iz|sp)|[wabcdehl]|q[wabcdehl]|q?i[xyz][hl]"
        + "|[xrq](?:wa|bc|de|hl)[0-3]|[rq][wabcdehl][0-3]|sr|f|rfp)");
    /** Registers that never become acceptable: banked copies and status registers. */
    private static final Pattern BANKED_REG = Pattern.compile("(?:[xrq](?:wa|bc|de|hl)[0-3]|[rq][wabcdehl][0-3]|sr|f|rfp)");
    private static final Pattern TOKEN = Pattern.compile(
        "\\s+|0[xX][0-9a-fA-F]+|[0-9][0-9a-fA-F]*[hH](?![\\w?.$])|[0-9]+|[A-Za-z_?.$][\\w?.$]*|\"[^\"]*\"|'[^']*'|>>|<<|.");
    private static final Pattern LABEL_LINE = Pattern.compile("^([A-Za-z_?.$][\\w?.$]*):\\s*(?:;.*)?$");
    private static final Pattern INSN_LINE = Pattern.compile("^(\\s+)([A-Za-z][\\w]*)(?:\\s+([^;]*?))?\\s*(?:;.*)?$");
    private static final Pattern SECTION_LINE = Pattern.compile("^\\S+\\s+section\\s+(\\w+)");
    private static final Pattern LOCAL_LABEL = Pattern.compile("L(\\d+)");

    record Result(List<String> lines, int translatedFunctions, Map<String, String> opaque, int removed) {}

    /** Reversible symbol mapping between asm900 names and optimizer-dialect names. */
    private static final class Names {
        final Map<String, String> toAlias = new HashMap<>();
        final Map<String, String> fromAlias = new HashMap<>();

        String alias(String name) {
            String a = toAlias.get(name);
            if (a != null) return a;
            Matcher m = LOCAL_LABEL.matcher(name);
            String base = m.matches() ? ".Lbb_l" + m.group(1)
                : (name.startsWith("_") ? name : "_" + name).toLowerCase(Locale.ROOT);
            String cand = base;
            for (int n = 2; fromAlias.containsKey(key(cand)); n++) cand = base + "_" + n;
            toAlias.put(name, cand);
            fromAlias.put(key(cand), name);
            return cand;
        }

        /** The optimizer lower-cases most text it re-emits, so aliases are matched case-insensitively. */
        private static String key(String alias) { return alias.toLowerCase(Locale.ROOT); }

        /** Name for an optimizer-dialect symbol; labels invented by passes get a fresh `LB_` name. */
        String original(String alias) {
            String o = fromAlias.get(key(alias));
            if (o != null) return o;
            if (!key(alias).startsWith(".lbb_"))
                throw new IllegalStateException("optimizer produced unknown symbol: " + alias);
            String base = "LB_" + alias.substring(5).replaceAll("[^\\w]", "_");
            String cand = base;
            for (int n = 2; toAlias.containsKey(cand); n++) cand = base + "_" + n;
            toAlias.put(cand, alias);
            fromAlias.put(key(alias), cand);
            return cand;
        }
    }

    // ---------------------------------------------------------------- translation

    private enum Kind { BLOCK, LABEL, INSN }
    private record Line(Kind kind, String raw) {}

    private static final class Function {
        final List<Line> lines = new ArrayList<>();
        String name;
        String opaqueReason;
    }

    /** Two steps: all selected passes over the modelled functions, then the foreign-safe subset
     *  of them over every function the translator can express (including q-lane / block-move ones).
     *  When every selected pass is already foreign-safe, a single pass suffices. */
    static Result transform(List<String> asm, Set<String> passes, boolean verbose) {
        for (String p : passes)
            if (REJECTED_PASSES.contains(p))
                throw new IllegalArgumentException("pass not supported for cc900 input: " + p);
        // Converted functions take arguments in registers that legacy passes do not model.
        if (asm.stream().anyMatch(l -> l.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS)))
            return new Result(new ArrayList<>(asm), 0, Map.of(), 0);
        if (passes.isEmpty()) return transformOnce(asm, passes, false, verbose);
        if (FOREIGN_SAFE_PASSES.containsAll(passes)) return transformOnce(asm, passes, true, verbose);
        Set<String> firstPasses = new LinkedHashSet<>(passes);
        firstPasses.remove("promoteCc900StackSlots");
        firstPasses.remove("passRegisterParameters");
        firstPasses.remove("inlineSmallFunctions[cc900]");
        Result first = transformOnce(asm, firstPasses, false, verbose);
        Set<String> foreign = new LinkedHashSet<>(passes);
        foreign.retainAll(FOREIGN_SAFE_PASSES);
        if (foreign.isEmpty()) return first;
        Result second = transformOnce(first.lines(), foreign, true, verbose);
        return new Result(second.lines(), second.translatedFunctions(), second.opaque(),
            first.removed() + second.removed());
    }

    static Result transformOnce(List<String> asm, Set<String> passes, boolean foreign, boolean verbose) {
        List<Line> classified = classify(asm);
        List<Function> functions = split(classified);
        Names names = new Names();
        Map<String, String> opaque = new LinkedHashMap<>();
        List<List<String>> blocks = new ArrayList<>();
        List<String> optimizerInput = new ArrayList<>();
        List<String> pendingBlock = new ArrayList<>();
        int translated = 0;

        for (Function f : functions) {
            if (f.opaqueReason == null) f.opaqueReason = checkSupported(f, foreign);
            if (f.opaqueReason != null) {
                if (f.name != null) opaque.put(f.name, f.opaqueReason);
                for (Line l : f.lines) pendingBlock.add(l.raw());
                continue;
            }
            for (Line l : f.lines) {
                if (l.kind() == Kind.BLOCK) { pendingBlock.add(l.raw()); continue; }
                if (!pendingBlock.isEmpty()) optimizerInput.add(flush(blocks, pendingBlock));
                optimizerInput.add(l.kind() == Kind.LABEL ? normalizeLabel(l.raw(), names) : normalizeInsn(l.raw(), names));
            }
            if (f.name != null) translated++;
        }
        if (!pendingBlock.isEmpty()) optimizerInput.add(flush(blocks, pendingBlock));

        List<String> optimized = optimizerInput;
        if (!passes.isEmpty()) {
            // Every translated cc900 function was checked by checkSupported() to be free of
            // banked registers and bank-switch ops, so current-bank-0 dataflow applies; the
            // partial-module marker disables closed-world caller proofs across translation units.
            List<String> marked = new ArrayList<>(optimizerInput.size() + 2);
            marked.add(AsmPatterns.BANK_ZERO_ABI);
            marked.add(AsmPatterns.PARTIAL_MODULE_MARKER);
            marked.addAll(optimizerInput);
            AsmPatterns.EXTERNAL_SYMBOLS.set(null);
            AsmOptimizerRegisterParameters.CC900_EXPORTED.set(exportedAliases(blocks, names));
            try {
                optimized = AsmOptimizer.runPasses(marked, verbose, passes);
            } finally {
                AsmOptimizerRegisterParameters.CC900_EXPORTED.remove();
            }
            optimized.remove(AsmPatterns.BANK_ZERO_ABI);
            optimized.remove(AsmPatterns.PARTIAL_MODULE_MARKER);
        }
        verifyBlocks(optimized, blocks.size());

        List<String> out = new ArrayList<>(optimized.size());
        for (String line : optimized) {
            if (line.startsWith(BLOCK_MARK)) {
                out.addAll(blocks.get(Integer.parseInt(line.substring(BLOCK_MARK.length()).trim())));
            } else if (line.startsWith(AsmOptimizerRegisterParameters.REGISTER_ARGS)) {
                out.add(line);
            } else if (!line.isBlank()) {
                String text = denormalize(line, names);
                if (text != null) out.add(text);
            }
        }
        verifyLabels(out);
        return new Result(out, translated, opaque, optimizerInput.size() - optimized.size());
    }

    private static String flush(List<List<String>> blocks, List<String> pending) {
        blocks.add(new ArrayList<>(pending));
        pending.clear();
        return BLOCK_MARK + (blocks.size() - 1);
    }

    /** Aliases of translated symbols that verbatim text mentions: public declarations,
     *  untranslated functions and data tables. Such symbols may have unseen references. */
    private static Set<String> exportedAliases(List<List<String>> blocks, Names names) {
        Set<String> exported = new HashSet<>();
        for (List<String> block : blocks) for (String raw : block) {
            Matcher t = TOKEN.matcher(raw);
            while (t.find()) {
                String alias = names.toAlias.get(t.group());
                if (alias != null) exported.add(alias.toLowerCase(Locale.ROOT));
            }
        }
        return exported;
    }

    private static List<Line> classify(List<String> asm) {
        List<Line> out = new ArrayList<>(asm.size());
        boolean code = false;
        for (String raw : asm) {
            Matcher sec = SECTION_LINE.matcher(raw);
            if (sec.find()) { code = sec.group(1).equals("code"); out.add(new Line(Kind.BLOCK, raw)); continue; }
            if (!code || raw.isBlank() || raw.stripLeading().startsWith(";")) { out.add(new Line(Kind.BLOCK, raw)); continue; }
            if (LABEL_LINE.matcher(raw).matches()) { out.add(new Line(Kind.LABEL, raw)); continue; }
            Matcher in = INSN_LINE.matcher(raw);
            if (in.matches() && isInstruction(in.group(2))) out.add(new Line(Kind.INSN, raw));
            else out.add(new Line(Kind.BLOCK, raw));
        }
        return out;
    }

    private static final Set<String> DIRECTIVES = Set.of(
        "public", "extern", "global", "align", "module", "end", "db", "dw", "dl", "dd", "dfb", "dsb", "dsw",
        "equ", "section", "org", "include", "cpu", "maxmode");

    private static boolean isInstruction(String word) {
        return !DIRECTIVES.contains(word.toLowerCase(Locale.ROOT)) && !word.startsWith("$");
    }

    /** Splits the stream at global (`_name:`) labels; lines before the first one form an unnamed function. */
    private static List<Function> split(List<Line> lines) {
        List<Function> out = new ArrayList<>();
        Function cur = new Function();
        out.add(cur);
        for (Line l : lines) {
            if (l.kind() == Kind.LABEL && l.raw().startsWith("_")) {
                cur = new Function();
                cur.name = l.raw().substring(0, l.raw().indexOf(':'));
                out.add(cur);
            }
            cur.lines.add(l);
        }
        return out;
    }

    /** Returns null when every instruction of the function is in the verified subset, else the reason.
     *  With {@code foreign}, q-lane registers and block-move/bit/neg forms are accepted too. */
    private static String checkSupported(Function f, boolean foreign) {
        Set<String> defined = new HashSet<>(), referenced = new HashSet<>();
        for (Line l : f.lines) {
            if (l.kind() == Kind.LABEL) { defined.add(l.raw().substring(0, l.raw().indexOf(':'))); continue; }
            if (l.kind() != Kind.INSN) continue;
            Matcher m = INSN_LINE.matcher(l.raw());
            if (!m.matches()) return "unparsable line: " + l.raw().strip();
            if (!m.group(1).equals("\t")) return "inline assembly";
            String op = m.group(2).toLowerCase(Locale.ROOT);
            if (!m.group(2).equals(op)) return "inline assembly";
            if (!SUPPORTED_OPS.contains(op) && !(foreign && FOREIGN_OPS.contains(op)))
                return "unsupported instruction '" + op + "'";
            String operands = m.group(3) == null ? "" : m.group(3);
            if (operands.indexOf('\'') >= 0 || operands.indexOf('"') >= 0) return "character/string operand";
            List<String> ops = splitOperands(operands);
            int ccIndex = conditionIndex(op, ops);
            for (int i = 0; i < ops.size(); i++) {
                if (i == ccIndex) continue;
                Matcher tk = TOKEN.matcher(ops.get(i));
                while (tk.find()) {
                    String s = tk.group();
                    if (!Character.isLetter(s.charAt(0)) && s.charAt(0) != '_') continue;
                    String lower = s.toLowerCase(Locale.ROOT);
                    if (!ANY_REG.matcher(lower).matches()) continue;
                    boolean accepted = foreign ? !BANKED_REG.matcher(lower).matches() : MODELLED_REG.matcher(lower).matches();
                    if (!accepted) return "uses register " + lower;
                }
            }
            if (op.equals("j")) {
                String target = ops.isEmpty() ? "" : ops.get(ops.size() - 1);
                if (LOCAL_LABEL.matcher(target).matches()) referenced.add(target);
                else if (!(ops.size() == 1 && target.matches("_[A-Za-z_][\\w.$]*")))
                    return "jump to non-local-label '" + target + "'";
            }
            if (op.equals("cal") && ops.size() == 2 && !CONDITIONS.contains(ops.get(0).toLowerCase(Locale.ROOT)))
                return "unknown call condition";
            if (op.equals("ret") && ops.size() == 1 && !CONDITIONS.contains(ops.get(0).toLowerCase(Locale.ROOT)))
                return "unknown return condition";
        }
        if (!referenced.isEmpty() && !defined.containsAll(referenced)) return "jumps outside the function";
        return null;
    }

    /** Index of the condition-code operand for the ops that have one, else -1. */
    private static int conditionIndex(String op, List<String> ops) {
        return switch (op) {
            case "j", "cal" -> ops.size() == 2 ? 0 : -1;
            case "ret" -> ops.size() == 1 ? 0 : -1;
            case "scc" -> 0;
            default -> -1;
        };
    }

    static List<String> splitOperands(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        int depth = 0, start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (c == ',' && depth == 0) { out.add(text.substring(start, i).strip()); start = i + 1; }
        }
        out.add(text.substring(start).strip());
        return out;
    }

    private static String normalizeLabel(String raw, Names names) {
        String name = raw.substring(0, raw.indexOf(':'));
        return names.alias(name) + ":";
    }

    private static String normalizeInsn(String raw, Names names) {
        Matcher m = INSN_LINE.matcher(raw);
        if (!m.matches()) throw new IllegalStateException(raw);
        String op = m.group(2).toLowerCase(Locale.ROOT);
        List<String> ops = splitOperands(m.group(3));
        int ccIndex = conditionIndex(op, ops);
        String marker = "";
        List<String> out = new ArrayList<>();
        for (int i = 0; i < ops.size(); i++) {
            out.add(i == ccIndex ? normalizeCondition(ops.get(i)) : normalizeExpression(ops.get(i), names));
        }
        switch (op) {
            case "cal" -> {
                if (ops.size() == 2) op = "callc";
                else if (!ops.isEmpty() && !ops.get(0).startsWith("_")) op = "callh";
                else op = "call";
            }
            case "sll" -> { op = "sla"; marker = SLL_MARK; }
            // JP is already a terminal branch in shared CFG walkers. Unknown external
            // targets deliberately make liveness/stack proofs fail conservatively.
            case "j" -> op = ops.size() == 1 && ops.get(0).startsWith("_") ? "jp" : "jr";
            case "ret" -> { if (!ops.isEmpty()) op = "retc"; }
            default -> { }
        }
        return "\t" + op + (out.isEmpty() ? "" : " " + String.join(", ", out)) + marker;
    }

    /** `sll` and `sla` have identical left-shift results but different opcodes (and V/P flag semantics).
     *  The optimizer only knows `sla`; the marker restores `sll` for instructions it leaves in place. */
    private static final String SLL_MARK = " ; sll";

    private static String normalizeCondition(String cc) {
        String lower = cc.toLowerCase(Locale.ROOT);
        return switch (lower) { case "eq" -> "z"; case "ne" -> "nz"; default -> lower; };
    }

    private static String normalizeExpression(String text, Names names) {
        StringBuilder sb = new StringBuilder();
        Matcher t = TOKEN.matcher(text);
        while (t.find()) {
            String s = t.group();
            if (s.isBlank()) continue;
            char c0 = s.charAt(0);
            if (Character.isDigit(c0)) sb.append(parseNumber(s));
            else if (Character.isLetter(c0) || c0 == '_' || c0 == '.' || c0 == '$' || c0 == '?') {
                String lower = s.toLowerCase(Locale.ROOT);
                sb.append(ANY_REG.matcher(lower).matches() ? lower : names.alias(s));
            } else sb.append(s);
        }
        return sb.toString();
    }

    private static long parseNumber(String s) {
        if (s.startsWith("0x") || s.startsWith("0X")) return Long.parseLong(s.substring(2), 16);
        if (s.endsWith("h") || s.endsWith("H")) return Long.parseLong(s.substring(0, s.length() - 1), 16);
        return Long.parseLong(s);
    }

    // ------------------------------------------------------------ denormalization

    private static String denormalize(String line, Names names) {
        String core = AsmPatterns.stripComment(line);
        if (core.isEmpty()) return null;
        if (core.endsWith(":")) return names.original(core.substring(0, core.length() - 1)) + ":";
        int space = core.indexOf(' ');
        String op = (space < 0 ? core : core.substring(0, space)).toLowerCase(Locale.ROOT);
        List<String> ops = splitOperands(space < 0 ? "" : core.substring(space + 1));
        int ccIndex;
        switch (op) {
            case "call", "callh" -> { op = "cal"; ccIndex = -1; }
            case "callc" -> { op = "cal"; ccIndex = 0; }
            case "jr", "jrl", "jp" -> { ccIndex = ops.size() == 2 ? 0 : -1; op = "j"; }
            case "retc" -> { op = "ret"; ccIndex = 0; }
            case "scc" -> ccIndex = 0;
            default -> ccIndex = -1;
        }
        if (op.equals("sla") && line.contains(SLL_MARK)) op = "sll";
        List<String> out = new ArrayList<>();
        for (int i = 0; i < ops.size(); i++)
            out.add(i == ccIndex ? ops.get(i).toLowerCase(Locale.ROOT) : denormalizeExpression(ops.get(i), names));
        return "\t" + op + (out.isEmpty() ? "" : "\t" + String.join(",", out));
    }

    private static String denormalizeExpression(String text, Names names) {
        StringBuilder sb = new StringBuilder();
        Matcher t = TOKEN.matcher(text);
        while (t.find()) {
            String s = t.group();
            if (s.isBlank()) continue;
            char c0 = s.charAt(0);
            if (Character.isDigit(c0)) sb.append(parseNumber(s));
            else if (Character.isLetter(c0) || c0 == '_' || c0 == '.' || c0 == '$' || c0 == '?') {
                String lower = s.toLowerCase(Locale.ROOT);
                sb.append(ANY_REG.matcher(lower).matches() ? lower.toUpperCase(Locale.ROOT) : names.original(lower));
            } else sb.append(s);
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- verification

    private static void verifyBlocks(List<String> optimized, int blockCount) {
        int expect = 0;
        for (String line : optimized) {
            if (!line.startsWith(BLOCK_MARK)) continue;
            int id = Integer.parseInt(line.substring(BLOCK_MARK.length()).trim());
            if (id != expect++) throw new IllegalStateException("verbatim block " + id + " out of order");
        }
        if (expect != blockCount)
            throw new IllegalStateException("verbatim blocks lost: " + expect + " of " + blockCount);
    }

    /** Every label operand of a jump must be defined in the output. */
    private static void verifyLabels(List<String> out) {
        Set<String> defined = new HashSet<>(), jumped = new HashSet<>();
        for (String l : out) {
            Matcher lm = LABEL_LINE.matcher(l);
            if (lm.matches()) { defined.add(lm.group(1)); continue; }
            Matcher in = INSN_LINE.matcher(l);
            if (in.matches() && in.group(2).equals("j") && in.group(3) != null) {
                List<String> ops = splitOperands(in.group(3));
                jumped.add(ops.get(ops.size() - 1));
            }
        }
        jumped.removeIf(t -> !LOCAL_LABEL.matcher(t).matches() && !t.startsWith("LB_"));
        jumped.removeAll(defined);
        if (!jumped.isEmpty()) throw new IllegalStateException("undefined jump targets: " + jumped);
    }

    // ------------------------------------------------------------------------ CLI

    static void run(String inputPath, String outputPath, String passList, boolean verbose,
                     boolean dryRun, String preOptOutput) throws IOException {
        Set<String> passes;
        if (passList == null) passes = new LinkedHashSet<>(DEFAULT_PASSES);
        else if (passList.equals("none")) passes = Set.of();
        else passes = new LinkedHashSet<>(Arrays.asList(passList.split(",")));

        byte[] raw = Files.readAllBytes(Path.of(inputPath));
        String text = new String(raw, StandardCharsets.ISO_8859_1);
        String eol = text.contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = new ArrayList<>(Arrays.asList(text.split("\r?\n", -1)));
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);

        if (preOptOutput != null && !dryRun) Files.write(Path.of(preOptOutput), raw);
        Result r;
        try {
            r = transform(lines, passes, verbose);
        } catch (RuntimeException e) {
            System.err.println("[AsmOptimizer] cc900: refusing to write " + outputPath + ": " + e);
            System.exit(2);
            return;
        }
        if (verbose) {
            System.err.printf("[AsmOptimizer] cc900: %d functions translated, %d kept verbatim%n",
                    r.translatedFunctions(), r.opaque().size());
            r.opaque().forEach((n, why) -> System.err.printf("[AsmOptimizer] cc900:   verbatim %s (%s)%n", n, why));
        }
        if (!dryRun) {
            Files.write(Path.of(outputPath),
                (String.join(eol, r.lines()) + eol).getBytes(StandardCharsets.ISO_8859_1));
        }
    }
}
