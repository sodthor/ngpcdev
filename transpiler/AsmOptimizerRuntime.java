import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/** Restricted asm900 adapter for hand-written runtimes, not a compiler ABI claim. */
final class AsmOptimizerRuntime {
    static final ThreadLocal<Boolean> RESTRICTED = ThreadLocal.withInitial(() -> false);
    private static final Set<String> OPS = Set.of("ld", "lda", "ldb", "ldw", "push", "pushw", "pop",
            "add", "sub", "and", "or", "xor", "cp", "inc", "dec", "extz", "exts", "sla", "sll",
            "sra", "srl", "bit", "set", "res", "neg", "cpl", "ex", "mul", "muls", "div", "divs",
            "nop", "scc", "adc", "sbc", "rl", "rr", "rlc", "rrc", "call", "calr", "jr", "jrl", "jp", "ret",
            "ldi", "ldd", "ldir", "lddr", "ldiw", "lddw", "ldirw", "lddrw", "djnz", "incb", "decb", "reti",
            "cpb", "cpw", "addb", "addw", "subb", "subw", "andb", "andw", "orb", "orw", "xorb", "xorw",
            "incw", "decw");
    private static final Pattern TOKEN = Pattern.compile("(?<![\\w])(?:[A-Za-z_.$][\\w.$]*)");
    private static final Pattern NUMBER = Pattern.compile("(?<![\\w.$])(?:0x[0-9a-fA-F]+|[0-9][0-9a-fA-F]*[hH]|[0-9]+)(?![\\w.$])");

    private static String formatOperands(String code) {
        if (code.strip().endsWith(":")) return code;
        Matcher numbers = NUMBER.matcher(code); StringBuilder result = new StringBuilder();
        while (numbers.find()) {
            String token = numbers.group();
            long value = token.startsWith("0x") ? Long.parseLong(token.substring(2),16)
                    : token.endsWith("h") || token.endsWith("H") ? Long.parseLong(token.substring(0,token.length()-1),16)
                    : Long.parseLong(token);
            numbers.appendReplacement(result, value > 9 ? "0x" + Long.toHexString(value).toUpperCase(Locale.ROOT)
                    : Long.toString(value));
        }
        numbers.appendTail(result); return result.toString();
    }

    /** Instruction columns use tabs; commas have no surrounding whitespace.
     * Leave data/directives and quoted literals untouched. */
    static String formatOutputLine(String line) {
        int comment=-1;char quote=0;
        for(int i=0;i<line.length();i++) {
            char ch=line.charAt(i);
            if(quote!=0){if(ch==quote)quote=0;}
            else if(ch=='"'||ch=='\'')quote=ch;
            else if(ch==';'){comment=i;break;}
        }
        String core=(comment<0?line:line.substring(0,comment)).strip();
        if(comment>=0&&core.matches("[A-Za-z_.$][\\w.$]*:"))return core+"\t\t"+line.substring(comment);
        Matcher instruction=Pattern.compile("^(?:([A-Za-z_.$][\\w.$]*:)\\s*)?([A-Za-z][\\w]*)(?:\\s+(.+))?$").matcher(core);
        if(!instruction.matches()||!OPS.contains(instruction.group(2).toLowerCase(Locale.ROOT)))return line;
        String args=instruction.group(3), operands="";
        if(args!=null) {
            StringBuilder out=new StringBuilder();quote=0;
            for(int i=0;i<args.length();i++) {
                char ch=args.charAt(i);
                if(quote!=0){out.append(ch);if(ch==quote)quote=0;continue;}
                if(ch=='"'||ch=='\''){quote=ch;out.append(ch);continue;}
                if(ch==',') {
                    while(!out.isEmpty()&&Character.isWhitespace(out.charAt(out.length()-1)))out.setLength(out.length()-1);
                    out.append(',');while(i+1<args.length()&&Character.isWhitespace(args.charAt(i+1)))i++;
                } else out.append(ch);
            }
            operands="\t"+out.toString().strip();
        }
        return (instruction.group(1)==null?"\t":instruction.group(1)+"\t")+instruction.group(2)+operands
                +(comment<0?"":"\t"+line.substring(comment));
    }

    private static final Pattern LABEL_ONLY = Pattern.compile("[a-z_.$][\\w.$]*:");
    private static final Pattern INC_DIRECTIVE = Pattern.compile("^\\s*\\$?include\\s+[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);

    private static String stripCommentAndQuotes(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        char quote = 0;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (quote != 0) {
                if (ch == quote) { quote = 0; sb.append(' '); }
            } else if (ch == '"' || ch == '\'') {
                quote = ch; sb.append(' ');
            } else if (ch == ';') {
                break;
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static void collectFileTokens(Path path, Path exclude, Set<String> refs, Set<Path> visited) throws java.io.IOException {
        Path abs = path.toAbsolutePath().normalize();
        if (abs.equals(exclude) || !Files.isRegularFile(abs) || !visited.add(abs)) return;
        for (String raw : Files.readAllLines(abs, StandardCharsets.ISO_8859_1)) {
            Matcher im = INC_DIRECTIVE.matcher(raw);
            if (im.find()) {
                collectFileTokens(abs.getParent().resolve(im.group(1)), exclude, refs, visited);
                continue;
            }
            String clean = stripCommentAndQuotes(raw).strip();
            if (clean.isEmpty()) continue;
            String low = clean.toLowerCase(Locale.ROOT);
            if (LABEL_ONLY.matcher(low).matches() || low.matches("module\\s+.*")) continue;
            Matcher tm = TOKEN.matcher(low);
            while (tm.find()) refs.add(tm.group());
        }
    }

    /** Collect lowercased tokens referenced by sibling files in {@code input}'s directory that
     *  {@code $INCLUDE} {@code input.getFileName()}. Returns {@code null} if no sibling includes it. */
    static Set<String> includerReferences(Path input) throws java.io.IOException {
        Path abs = input.toAbsolutePath().normalize();
        Path dir = abs.getParent();
        if (dir == null || !Files.isDirectory(dir)) return null;
        String myName = abs.getFileName().toString().toLowerCase(Locale.ROOT);
        Set<String> refs = null;
        try (var stream = Files.list(dir)) {
            for (Path sib : stream.toList()) {
                if (!Files.isRegularFile(sib)) continue;
                Path sibAbs = sib.toAbsolutePath().normalize();
                if (sibAbs.equals(abs)) continue;
                String fn = sib.getFileName().toString().toLowerCase(Locale.ROOT);
                if (!(fn.endsWith(".asm") || fn.endsWith(".inc")) || fn.endsWith(".cc900opt.asm")) continue;
                boolean includesMe = false;
                for (String l : Files.readAllLines(sibAbs, StandardCharsets.ISO_8859_1)) {
                    Matcher im = INC_DIRECTIVE.matcher(l);
                    if (im.find() && Path.of(im.group(1)).getFileName().toString().toLowerCase(Locale.ROOT).equals(myName)) {
                        includesMe = true;
                        break;
                    }
                }
                if (!includesMe) continue;
                if (refs == null) refs = new HashSet<>();
                collectFileTokens(sibAbs, abs, refs, new HashSet<>());
            }
        }
        return refs;
    }

    /** Remove unused private (non-{@code public}) label lines along with their associated trailing comments.
     *  Preserves any label referenced by branches, calls, loads, data directives, {@code equ} expressions,
     *  resolved {@code $INCLUDE}d files, or sibling files that {@code $INCLUDE} this file. */
    static List<String> removeUnusedPrivateLabels(List<String> lines, Map<String,String> verbatim,
            Map<String,String> names, Map<String,String> caseAliases,
            Set<String> includedRefs, Set<String> includerRefs) {
        if (includedRefs == null) return lines; // unresolved $INCLUDE may reference private labels
        boolean hasModule = false;
        Set<String> publicSymbols = new HashSet<>();
        Set<String> referenced = new HashSet<>();
        Map<String,Integer> defCount = new HashMap<>();
        for (String line : lines) {
            if (verbatim.containsKey(line)) {
                String raw = verbatim.get(line);
                if (INC_DIRECTIVE.matcher(raw).find()) continue;
                String clean = stripCommentAndQuotes(raw).strip();
                if (clean.isEmpty()) continue;
                String low = clean.toLowerCase(Locale.ROOT);
                if (low.matches("module\\s+.*")) { hasModule = true; continue; }
                if (low.matches("public\\s+.*")) {
                    for (String sym : low.replaceFirst("^public\\s+", "").split(",")) {
                        String s = sym.strip();
                        if (!s.isEmpty()) publicSymbols.add(s);
                    }
                    continue;
                }
                // Strip leading verbatim label definition (e.g. `foo: db 1`) so self-label doesn't count as ref.
                int colon = clean.indexOf(':');
                String scan = (colon > 0 && LABEL_ONLY.matcher(low.substring(0, colon + 1)).matches())
                        ? clean.substring(colon + 1) : clean;
                Matcher tm = TOKEN.matcher(scan);
                while (tm.find()) {
                    String tok = tm.group();
                    String aliased = caseAliases.getOrDefault(tok, tok).toLowerCase(Locale.ROOT);
                    referenced.add(aliased);
                }
                continue;
            }
            String clean = stripCommentAndQuotes(line).strip();
            if (clean.isEmpty()) continue;
            String low = clean.toLowerCase(Locale.ROOT);
            if (LABEL_ONLY.matcher(low).matches()) {
                String lbl = low.substring(0, low.length() - 1);
                defCount.merge(lbl, 1, Integer::sum);
                continue;
            }
            Matcher tm = TOKEN.matcher(low);
            while (tm.find()) referenced.add(tm.group());
        }
        if (!hasModule && publicSymbols.isEmpty() && includerRefs == null) return lines;
        List<String> out = new ArrayList<>(lines.size());
        for (String line : lines) {
            if (!verbatim.containsKey(line)) {
                String clean = stripCommentAndQuotes(line).strip();
                if (!clean.isEmpty()) {
                    String low = clean.toLowerCase(Locale.ROOT);
                    if (LABEL_ONLY.matcher(low).matches()) {
                        String lbl = low.substring(0, low.length() - 1);
                        String origLower = names.getOrDefault(lbl, lbl).toLowerCase(Locale.ROOT);
                        boolean keep = publicSymbols.contains(lbl)
                                || referenced.contains(lbl)
                                || defCount.getOrDefault(lbl, 0) > 1
                                || includedRefs.contains(lbl) || includedRefs.contains(origLower)
                                || (includerRefs != null && (includerRefs.contains(lbl) || includerRefs.contains(origLower)));
                        if (!keep) continue; // drop unused private label and its associated comment
                    }
                }
            }
            out.add(line);
        }
        return out;
    }

    private static final Pattern PLAIN_SYMBOL = Pattern.compile("[a-z_][\\w]*");

    /** Narrow zero-low immediates; an EQU operand gets a derived {@code <SYM>_HIGH equ <SYM>>>16}
     *  (or {@code _HIGHBYTE}, {@code >>8}) defined after the symbol or the include providing it. */
    private static List<String> narrowZeroLowImmediates(List<String> lines, Map<String,String> verbatim,
            Map<String,String> verbatimRaw, Map<String,String> names,
            Set<String> includedRefs, Set<String> includerRefs) {
        Map<String,String[]> created = new LinkedHashMap<>();
        List<String> out = AsmOptimizerPeepholes.narrowZeroLowImmediates(lines, verbatim, (expr, shift) -> {
            if (!PLAIN_SYMBOL.matcher(expr).matches() || expr.startsWith("__asm900_case_")) return null;
            String original = names.getOrDefault(expr, expr);
            String suffix = shift == 16 ? "_HIGH" : "_HIGHBYTE";
            String lower = expr + suffix.toLowerCase(Locale.ROOT);
            if (created.containsKey(lower)) return lower;
            if (names.containsKey(lower) || (includedRefs != null && includedRefs.contains(lower))
                    || (includerRefs != null && includerRefs.contains(lower))) return null;
            names.put(lower, original + suffix);
            created.put(lower, new String[]{expr, original, suffix, Integer.toString(shift)});
            return lower;
        });
        int serial = 0;
        for (var e : created.entrySet()) {
            String expr = e.getValue()[0], original = e.getValue()[1];
            String text = original + e.getValue()[2] + "\t\tequ\t" + original + ">>" + e.getValue()[3];
            Pattern def = Pattern.compile("^\\s*" + Pattern.quote(expr) + "\\s+equ\\b.*", Pattern.CASE_INSENSITIVE);
            Pattern use = Pattern.compile("(?<![\\w.$])" + Pattern.quote(e.getKey()) + "(?![\\w.$])");
            int at = -1, firstUse = -1;
            for (int i = 0; i < out.size(); i++) {
                String raw = out.get(i);
                String view = verbatimRaw.get(raw);
                if (view != null && def.matcher(view).matches()) { at = i + 1; break; }
                if (firstUse < 0 && view == null && use.matcher(raw.split(";", 2)[0]).find()) firstUse = i;
            }
            if (at < 0) {
                if (firstUse < 0) throw new IllegalStateException("no use of " + e.getKey());
                at = firstUse;
                for (int i = firstUse - 1; i >= 0; i--) {
                    String view = verbatimRaw.get(out.get(i));
                    if (view != null && INC_DIRECTIVE.matcher(view).find()) { at = i + 1; break; }
                }
            }
            String marker = "runtime_verbatim_equ_" + serial++;
            verbatimRaw.put(marker, text);
            verbatim.put(marker, text);
            out.add(at, marker);
        }
        return out;
    }

    static void run(String input, String output, boolean verbose, boolean dryRun) throws java.io.IOException {
        byte[] raw = Files.readAllBytes(Path.of(input));
        String text = new String(raw, StandardCharsets.ISO_8859_1);
        String eol = text.contains("\r\n") ? "\r\n" : "\n";
        List<String> original = new ArrayList<>(Arrays.asList(text.split("\\r?\\n", -1)));
        if (!original.isEmpty() && original.getLast().isEmpty()) original.removeLast();
        Map<String,String> names = new HashMap<>();
        Map<String,String> caseAliases = new HashMap<>();
        Pattern definition = Pattern.compile("^\\s*([A-Za-z_.$][\\w.$]*)(?::|\\s+equ\\b)", Pattern.CASE_INSENSITIVE);
        for (String line : original) {
            Matcher m = definition.matcher(line);
            if (m.find()) {
                String name = m.group(1), previous = names.putIfAbsent(name.toLowerCase(Locale.ROOT), name);
                if (previous != null && !previous.equals(name)) {
                    for(String symbol:List.of(previous,name))if(!caseAliases.containsKey(symbol)) {
                        int index=caseAliases.size();String alias;
                        do {alias="__asm900_case_"+index++;}while(text.contains(alias)||names.containsKey(alias));
                        caseAliases.put(symbol,alias);names.put(alias,symbol);
                    }
                }
            }
        }
        // Preserve case-sensitive references from includes and other modules too.
        for (String line : original) {
            String core = line.split(";", 2)[0];
            if (core.indexOf('"') >= 0 || core.indexOf('\'') >= 0) continue;
            Matcher t = TOKEN.matcher(core);
            while (t.find()) {
                String name = t.group(), lower = name.toLowerCase(Locale.ROOT);
                if (OPS.contains(lower) || lower.matches("(?:x|q|r)?(?:wa|bc|de|hl|ix|iy|iz|sp)(?:[0-3]|h|l)?")
                        || lower.matches("(?:q|r)?[wabcdehl][0-3]?|sr|f|z|nz|c|nc|eq|ne|t|lt|le|gt|ge|ult|ule|ugt|uge|ov|nov|mi|pl")) continue;
                String previous=names.putIfAbsent(lower, name);
                if(previous!=null&&!previous.equals(name)) {
                    // ASM900 symbols are case-sensitive even when their definitions
                    // live in an include or another module. Protect references too.
                    for(String symbol:List.of(previous,name))if(!caseAliases.containsKey(symbol)) {
                        int index=caseAliases.size();String alias;
                        do {alias="__asm900_case_"+index++;}while(text.contains(alias)||names.containsKey(alias));
                        caseAliases.put(symbol,alias);names.put(alias,symbol);
                    }
                }
            }
        }
        Map<String,String> verbatimRaw = new HashMap<>();
        Map<String,String> verbatim = new HashMap<>();
        List<String> lines = new ArrayList<>();
        int serial = 0;
        List<String> expanded = new ArrayList<>();
        Pattern inline = Pattern.compile("^(\\s*[A-Za-z_.$][\\w.$]*:)(.+)$");
        for(String line:original) {
            Matcher label=inline.matcher(line);
            if(label.matches() && OPS.contains(label.group(2).strip().toLowerCase(Locale.ROOT).split("\\s+",2)[0])) {
                expanded.add(label.group(1)); expanded.add("\t"+label.group(2).strip());
            } else expanded.add(line);
        }
        for (String line : expanded) {
            int c = line.indexOf(';');
            String core = (c < 0 ? line : line.substring(0, c)).strip();
            Matcher caseTokens=TOKEN.matcher(core);StringBuilder aliased=new StringBuilder();
            while(caseTokens.find())caseTokens.appendReplacement(aliased,
                    Matcher.quoteReplacement(caseAliases.getOrDefault(caseTokens.group(),caseTokens.group())));
            caseTokens.appendTail(aliased);
            String lower = aliased.toString().toLowerCase(Locale.ROOT);
            String op = lower.split("\\s+", 2)[0];
            if (core.isEmpty()) lines.add(line);
            else if (lower.matches("[a-z_.$][\\w.$]*:")) lines.add(lower + (c < 0 ? "" : "\t\t" + line.substring(c)));
            else if (OPS.contains(op)) {
                String normalized = lower.replaceAll("\\s+", " ").replaceAll("\\s*,\\s*", ", ");
                normalized = normalized.replaceAll("\\(\\s+", "(").replaceAll("\\s+\\)", ")");
                lines.add("\t" + normalized + (c < 0 ? "" : " " + line.substring(c)));
            } else {
                String marker = "runtime_verbatim_" + serial++;
                verbatimRaw.put(marker, line);
                // Keep aliased tokens in the analysis view of non-quoted directives (`public`/`dw`/`dd`)
                // so case-colliding exported or address-taken labels retain full protection.
                boolean hasQuotes = core.indexOf('"') >= 0 || core.indexOf('\'') >= 0;
                verbatim.put(marker, hasQuotes ? line : (aliased.toString() + (c < 0 ? "" : " " + line.substring(c))));
                lines.add(marker);
            }
        }
        int before = lines.size();
        RESTRICTED.set(true);
        Path inputPath = Path.of(input);
        Set<String> includedRefs = AsmOptimizerSmallAddressOps.includedReferences(inputPath);
        Set<String> includerRefs = includerReferences(inputPath);
        Set<String> liveRefs = includedRefs;
        if (includedRefs != null && includerRefs != null) {
            // Labels used by a file that $INCLUDEs this one may be called from there.
            liveRefs = new HashSet<>(includedRefs);
            liveRefs.addAll(includerRefs);
        }
        AsmOptimizerSmallAddressOps.EXTERNAL.set(AsmOptimizerSmallAddressOps.externalSummaries(inputPath));
        AsmOptimizerSmallAddressOps.INCLUDED_REFS.set(liveRefs);
        AsmOptimizerSmallAddressOps.EQU_VALUES.set(AsmOptimizerSmallAddressOps.equValues(inputPath, caseAliases));
        try {
        lines = AsmOptimizer.keepEncodable("removeUnusedPrivateLabels", lines, removeUnusedPrivateLabels(lines, verbatim, names, caseAliases, includedRefs, includerRefs));
        lines = AsmOptimizer.keepEncodable("AsmOptimizerBlockCopy.fold", lines, AsmOptimizerBlockCopy.fold(lines));
        lines = AsmOptimizer.keepEncodable("foldBranchesToRet", lines, AsmOptimizerControlFlow.foldBranchesToRet(lines, true));
        lines = AsmOptimizer.keepEncodable("foldTailCalls", lines, AsmOptimizerControlFlow.foldTailCalls(lines, true));
        lines = AsmOptimizer.keepEncodable("removeDeadInstructions", lines, AsmOptimizerControlFlow.removeDeadInstructions(lines));
        lines = AsmOptimizer.keepEncodable("foldCorpusIndexedLoads", lines, AsmOptimizer.foldCorpusIndexedLoads(lines));
        lines = AsmOptimizer.keepEncodable("foldCorpusRegisterSwaps", lines, AsmOptimizer.foldCorpusRegisterSwaps(lines));
        lines = AsmOptimizer.keepEncodable("foldMappedCopyDestination", lines, AsmOptimizer.foldMappedCopyDestination(lines));
        lines = AsmOptimizer.keepEncodable("foldAdjustedWordPush", lines, AsmOptimizer.foldAdjustedWordPush(lines));
        lines = AsmOptimizer.keepEncodable("foldRangeMasks", lines, AsmOptimizerUpperWord.foldRangeMasks(lines));
        lines = AsmOptimizer.keepEncodable("narrowHighByteLogicalImmediate", lines, AsmOptimizer.narrowHighByteLogicalImmediate(lines));
        lines = AsmOptimizer.keepEncodable("select", lines, AsmOptimizerUpperWord.select(lines));
        lines = AsmOptimizer.keepEncodable("narrowZeroLowImmediates", lines, narrowZeroLowImmediates(lines, verbatim, verbatimRaw, names, includedRefs, includerRefs));
        lines = AsmOptimizer.keepEncodable("narrowRuntimeRegisterSaves", lines, AsmPatterns.narrowRuntimeRegisterSaves(lines));
        lines = AsmOptimizer.keepEncodable("AsmOptimizerRegisterSaves.fold", lines, AsmOptimizerRegisterSaves.fold(lines, verbatim, false));
        lines = AsmOptimizer.keepEncodable("AsmOptimizerPeepholes.fold", lines, AsmOptimizerPeepholes.fold(lines, verbatim));
        List<String> beforeThreading=lines;
        lines = AsmOptimizer.keepEncodable("AsmOptimizerJumpThreading.fold", lines, AsmOptimizerJumpThreading.fold(lines, verbatim));
        if(verbose) {
            int threaded=0;for(int i=0;i<lines.size();i++)if(!lines.get(i).equals(beforeThreading.get(i)))threaded++;
            System.err.printf("[AsmOptimizer] threadConditionalJumpTrampolines: %d branches; classes=%s%n",
                    threaded,AsmOptimizer.class.getProtectionDomain().getCodeSource().getLocation());
        }
        lines = AsmOptimizer.keepEncodable("foldBranchesToRet", lines, AsmOptimizerControlFlow.foldBranchesToRet(lines, true));
        lines = AsmOptimizer.keepEncodable("invertBranchOverJump", lines, AsmOptimizerControlFlow.invertBranchOverJump(lines));
        lines = AsmOptimizer.keepEncodable("removeFallthroughBranches", lines, AsmOptimizerControlFlow.removeFallthroughBranches(lines));
        lines = AsmOptimizer.keepEncodable("foldTailCalls", lines, AsmOptimizerControlFlow.foldTailCalls(lines, true));
        lines = AsmOptimizer.keepEncodable("removeUnusedPrivateLabels", lines, removeUnusedPrivateLabels(lines, verbatim, names, caseAliases, includedRefs, includerRefs));
        lines = AsmOptimizer.keepEncodable("AsmOptimizerJumpThreading.fold", lines, AsmOptimizerJumpThreading.fold(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("removeDeadInstructions", lines, AsmOptimizerControlFlow.removeDeadInstructions(lines));
        lines = AsmOptimizer.keepEncodable("removeUnusedPrivateLabels", lines, removeUnusedPrivateLabels(lines, verbatim, names, caseAliases, includedRefs, includerRefs));
        lines = AsmOptimizer.keepEncodable("removeDeadCarryOps", lines, AsmOptimizerPeepholes.removeDeadCarryOps(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("mergeAdjacentShifts", lines, AsmOptimizerPeepholes.mergeAdjacentShifts(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("AsmOptimizerSmallAddressOps.fold", lines, AsmOptimizerSmallAddressOps.fold(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("mergeAdjacentIncDec", lines, AsmOptimizerPeepholes.mergeAdjacentIncDec(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("narrowDeadUpperWordMasks", lines, AsmOptimizerPeepholes.narrowDeadUpperWordMasks(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("foldCancelingPtrDeltaMem", lines, AsmOptimizerPeepholes.foldCancelingPtrDeltaMem(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("foldAutoUpdateMemory", lines, AsmPatterns.foldAutoUpdateMemory(lines));
        lines = AsmOptimizer.keepEncodable("AsmOptimizerAutoIncrement.fold", lines, AsmOptimizerAutoIncrement.fold(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("AsmOptimizerCountedLoops.fold", lines, AsmOptimizerCountedLoops.fold(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("unrollSmallLoops", lines, AsmOptimizerCountedLoops.unrollSmallLoops(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("hoistImmediateFills", lines, AsmOptimizerAutoIncrement.hoistImmediateFills(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("removeDeadPostIncrements", lines, AsmOptimizerAutoIncrement.removeDeadPostIncrements(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("removeDeadRegisterWrites", lines, AsmOptimizerPeepholes.removeDeadRegisterWrites(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("splitLoad32Imm16", lines, AsmOptimizerPeepholes.splitLoad32Imm16(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("AsmOptimizerWordAddressHelpers.fold", lines, AsmOptimizerWordAddressHelpers.fold(lines, verbatim));
        lines = AsmOptimizer.keepEncodable("AsmOptimizerRelativeTransfers.fold", lines, AsmOptimizerRelativeTransfers.fold(lines, verbatim));
        } finally { RESTRICTED.remove(); AsmOptimizerSmallAddressOps.EXTERNAL.remove(); AsmOptimizerSmallAddressOps.INCLUDED_REFS.remove(); AsmOptimizerSmallAddressOps.EQU_VALUES.remove(); }
        List<String> restored = new ArrayList<>();
        for (String line : lines) {
            if (verbatim.containsKey(line)) { verbatim.remove(line); restored.add(verbatimRaw.remove(line)); continue; }
            int c = line.indexOf(';');
            String core = c < 0 ? line : line.substring(0,c);
            Matcher tokens = TOKEN.matcher(core); StringBuilder result = new StringBuilder();
            while (tokens.find()) tokens.appendReplacement(result, Matcher.quoteReplacement(names.getOrDefault(tokens.group(), tokens.group())));
            tokens.appendTail(result);
            restored.add(formatOutputLine(formatOperands(result.toString()) + (c < 0 ? "" : line.substring(c))));
        }
        if (!verbatim.isEmpty()) throw new IllegalStateException("lost verbatim runtime blocks");
        if (verbose) System.err.printf("[AsmOptimizer] asm900-runtime: %d -> %d lines; restricted passes only%n",before,restored.size());
        if (!dryRun) Files.writeString(Path.of(output),String.join(eol,restored)+eol,StandardCharsets.ISO_8859_1);
    }
}
