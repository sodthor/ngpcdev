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
                names.putIfAbsent(lower, name);
            }
        }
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
            else if (lower.matches("[a-z_.$][\\w.$]*:")) lines.add(lower + (c < 0 ? "" : " " + line.substring(c)));
            else if (OPS.contains(op)) {
                String normalized = lower.replaceAll("\\s+", " ").replaceAll("\\s*,\\s*", ", ");
                normalized = normalized.replaceAll("\\(\\s+", "(").replaceAll("\\s+\\)", ")");
                lines.add("\t" + normalized + (c < 0 ? "" : " " + line.substring(c)));
            } else {
                String marker = "runtime_verbatim_" + serial++;
                verbatim.put(marker, line); lines.add(marker);
            }
        }
        int before = lines.size();
        RESTRICTED.set(true);
        try {
        lines = AsmOptimizerBlockCopy.fold(lines);
        lines = AsmOptimizerControlFlow.foldTailCalls(lines);
        lines = AsmOptimizerControlFlow.removeDeadInstructions(lines);
        lines = AsmOptimizer.foldCorpusIndexedLoads(lines);
        lines = AsmOptimizer.foldCorpusRegisterSwaps(lines);
        lines = AsmOptimizer.foldMappedCopyDestination(lines);
        lines = AsmOptimizer.foldAdjustedWordPush(lines);
        lines = AsmOptimizerUpperWord.foldRangeMasks(lines);
        lines = AsmOptimizer.narrowHighByteLogicalImmediate(lines);
        lines = AsmOptimizerUpperWord.select(lines);
        lines = AsmPatterns.narrowRuntimeRegisterSaves(lines);
        lines = AsmOptimizerJumpThreading.fold(lines);
        lines = AsmPatterns.foldAutoUpdateMemory(lines);
        lines = AsmOptimizerCountedLoops.fold(lines);
        } finally { RESTRICTED.remove(); }
        List<String> restored = new ArrayList<>();
        for (String line : lines) {
            if (verbatim.containsKey(line)) { restored.add(verbatim.remove(line)); continue; }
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
