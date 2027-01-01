import java.util.*;
import java.util.regex.*;

/** Register-role patterns for ordinary TLCS-900 registers (never SP or RFP). */
final class AsmPatterns {
    static final String BANK_ZERO_ABI = "; register-bank-abi: current=0";
    // NGPC's standard C-call stack is in RAM. Explicit SP writes override this
    // entry contract in the compact-stack selector's range analysis.
    static final String STACK_POINTER_ABI = "; stack-pointer-abi: entry=16384..28672";
    static final String VOID_SCRATCH_ABI = "; function-abi: return=void clobbers=xwa,xhl";
    static final String BYTE_RETURN_ABI  = "; function-abi: return=i8 clobbers=xwa,xhl";
    static final String WORD_RETURN_ABI  = "; function-abi: return=i16 clobbers=xwa,xhl";
    static final String LONG_RETURN_ABI  = "; function-abi: return=i32 clobbers=xwa,xhl";
    private AsmPatterns() {}
    record Instruction(String op, String left, String right) {}

    /** Effects of the ordinary memory forms selected below, not block transfers.
     * Register lanes include the implicit full-width address update. */
    record AutoUpdateEffects(String base, int memoryBytes, int delta, boolean pre,
            boolean memoryRead, boolean memoryWrite, Set<String> reads, Set<String> writes) {}
    private static final Pattern UPDATE_ADDRESS = Pattern.compile(
        "\\(\\s*(?:(x(?:wa|bc|de|hl|ix|iy|iz))\\s*\\+|-\\s*(x(?:wa|bc|de|hl|ix|iy|iz)))\\s*\\)");
    private static final Pattern PLAIN_UPDATE_ADDRESS = Pattern.compile(
        "\\(\\s*(x(?:wa|bc|de|hl|ix|iy|iz))\\s*(?:\\+\\s*0)?\\s*\\)");

    private static Instruction updateInstruction(String raw) {
        return parseCore(coreLower(raw).replace('\t', ' '));
    }

    private static int updateMemoryWidth(Instruction n, boolean store) {
        if (store) {
            if (n.op().equals("ld")) return width(n.right()) / 8;
            if (AsmOptimizer.parseAsmImmediate(n.right()).isPresent()) {
                if (n.op().equals("ldb")) return 1;
                if (n.op().equals("ldw")) return 2;
            }
            return 0;
        }
        return Set.of("ld", "add", "sub", "adc", "sbc", "and", "or", "xor", "cp")
            .contains(n.op()) ? width(n.left()) / 8 : 0;
    }

    static AutoUpdateEffects autoUpdateEffects(String raw) {
        if (!hasAutoUpdateParen(coreLower(raw))) return null;
        Instruction n = updateInstruction(raw);
        boolean store = n.left().startsWith("(");
        Matcher m = UPDATE_ADDRESS.matcher(store ? n.left() : n.right());
        int size = updateMemoryWidth(n, store);
        if (size == 0 || !m.matches()) return null;
        boolean pre = m.group(2) != null;
        String base = pre ? m.group(2) : m.group(1);
        Set<String> reads = new HashSet<>(registerBytes(base));
        Set<String> writes = new HashSet<>(registerBytes(base));
        if (store) reads.addAll(registerBytes(n.right()));
        else {
            if (!n.op().equals("ld")) reads.addAll(registerBytes(n.left()));
            if (!n.op().equals("cp")) writes.addAll(registerBytes(n.left()));
        }
        return new AutoUpdateEffects(base, size, pre ? -size : size, pre,
            !store, store, Set.copyOf(reads), Set.copyOf(writes));
    }

    /** Late selection: updates are flag-neutral dword INC/DEC only. Do not
     * admit auto-update to legacy dataflow passes which infer explicit writes.
     * Across a small straight-line gap the pointer (including every alias)
     * must be completely untouched; labels/calls/opaque operations stop us. */
    static List<String> foldAutoUpdateMemory(List<String> lines) {
        if (!Boolean.parseBoolean(System.getProperty("ngpc.autoUpdateMemory", "true"))) return lines;
        int maxGap = Math.max(0, Math.min(256, Integer.getInteger("ngpc.autoUpdateMaxGap", 32)));
        List<String> out = new ArrayList<>(lines);
        boolean protectedFn = false;
        for (int i = 0; i < out.size(); i++) {
            String raw = out.get(i);
            if (raw.startsWith(AsmOptimizer.PROTECTED_BEGIN)) { protectedFn = true; continue; }
            if (raw.startsWith(AsmOptimizer.PROTECTED_END)) { protectedFn = false; continue; }
            if (protectedFn) continue;
            Instruction first = updateInstruction(raw);
            boolean pre = first.op().equals("dec") && width(first.right()) == 32;
            String base;
            int size;
            if (pre) {
                base = first.right();
                long step = AsmOptimizer.parseAsmImmediate(first.left()).orElse(-1);
                if (step != 1 && step != 2 && step != 4) continue;
                size = (int) step;
            } else {
                boolean store = first.left().startsWith("(");
                Matcher address = PLAIN_UPDATE_ADDRESS.matcher(store ? first.left() : first.right());
                size = updateMemoryWidth(first, store);
                if (size == 0 || !address.matches()) continue;
                base = address.group(1);
                if (!Collections.disjoint(registerBytes(base), operandBytes(store ? first.right() : first.left()))) continue;
            }
            int gap = 0;
            for (int j = i + 1; j < out.size(); j++) {
                String core = coreLower(out.get(j));
                if (core.isEmpty()) {
                    if (out.get(j).startsWith(AsmOptimizer.PROTECTED_BEGIN)
                            || out.get(j).startsWith(AsmOptimizer.PROTECTED_END)) break;
                    continue;
                }
                Instruction next = updateInstruction(out.get(j));
                if (pre) {
                    boolean store = next.left().startsWith("(");
                    Matcher address = PLAIN_UPDATE_ADDRESS.matcher(store ? next.left() : next.right());
                    if (address.matches() && address.group(1).equals(base)
                            && updateMemoryWidth(next, store) == size
                            && Collections.disjoint(registerBytes(base), operandBytes(store ? next.right() : next.left()))) {
                        String rewritten = Pattern.compile(PLAIN_UPDATE_ADDRESS.pattern(), Pattern.CASE_INSENSITIVE)
                            .matcher(stripComment(out.get(j))).replaceFirst("(-" + base + ")");
                        out.set(j, emit(out.get(j), rewritten));
                        int before = out.size();
                        removeInstruction(out, i);
                        if (out.size() < before) i--;
                        break;
                    }
                } else if (next.op().equals("inc") && next.right().equals(base)
                        && AsmOptimizer.parseAsmImmediate(next.left()).orElse(-1) == size) {
                    String rewritten = Pattern.compile(PLAIN_UPDATE_ADDRESS.pattern(), Pattern.CASE_INSENSITIVE)
                        .matcher(stripComment(raw)).replaceFirst("(" + base + "+)");
                    out.set(i, emit(raw, rewritten));
                    removeInstruction(out, j);
                    break;
                }
                if (!dataflowInstruction(next, core) || next.op().matches("pushw?|pop")
                        // Explicit-bank aliases are not safe when the caller's
                        // current bank is unknown. Keep all special-register
                        // gaps conservative, even when they look unrelated.
                        || PATTERN_DEAD_AFTER_SPECIAL.matcher(core).find()
                         || !Collections.disjoint(registerBytes(base), operandBytes(core))) break;
                if (++gap > maxGap) break;
            }
        }
        return out;
    }

    private static final Pattern PATTERN_DEAD_AFTER_SPECIAL = Pattern.compile(
        "\\b(?:sr|rfp|f|[rq](?:wa|bc|de|hl|ix|iy|iz|sp|i[xyz][hl]|[wabcdehl])[0-9]*|x(?:wa|bc|de|hl)[0-3])\\b");
    private static final Pattern PATTERN_SR_RFP_F = Pattern.compile("\\b(?:sr|rfp|f)\\b");
    private static final Pattern PATTERN_SR_RFP_F_SP = Pattern.compile("\\b(?:sr|f|rfp|sp|qsp)\\b");
    private static final Pattern PATTERN_BANK_SWITCH_OP = Pattern.compile("(?:incf|decf|ldf|ex|exx)\\b");
    private static final Pattern PATTERN_SPECIAL_RQ = Pattern.compile(
        "\\b[rq](?:wa|bc|de|hl|ix|iy|iz|sp|i[xyz][hl]|[wabcdehl])[0-9]*\\b");
    private static final Pattern PATTERN_AUTO_POST = Pattern.compile("\\([^)]*(?:[+-]{2}|[+-]\\s*\\)|[+-]:|:[+-])");
    private static final Pattern PATTERN_AUTO_PRE = Pattern.compile("\\(\\s*[+-]");
    private static final Pattern PATTERN_MUL_DIV_PREFIX = Pattern.compile("(?:mul|muls|div|divs)\\s+.*");
    private static final Pattern PATTERN_LDIR_LDDR = Pattern.compile("(?:ldirw?|lddrw?) \\(xde[+-]\\),\\s*\\(xhl[+-]\\)");
    private static final Pattern PATTERN_XSP_SLOT = Pattern.compile("\\(xsp\\+\\d+\\)");
    private static final Pattern PATTERN_CALLEE_XSP_READ = Pattern.compile("(?:ld|add|sub|and|or|xor|cp) [^,]+, \\(xsp\\+\\d+\\)");
    private static final Pattern PATTERN_CALLEE_XSP_WRITE = Pattern.compile("(?:ld[bw]?|add[bw]?|sub[bw]?|cp[bw]?) \\(xsp\\+\\d+\\), .+");
    private static final Pattern PATTERN_EQU = Pattern.compile("[\\w.$]+\\s+equ\\s+.+");
    private static final Set<String> DATAFLOW_OPS = Set.of(
        "ld", "lda", "pop", "push", "pushw", "add", "sub", "adc", "sbc", "and", "or", "xor", "cp",
        "inc", "dec", "sla", "sra", "srl", "extz", "exts", "mul", "muls", "div", "divs", "bit", "scc", "nop");
    private static final Set<String> DEAD_AFTER_OPS = Set.of(
        "ld", "lda", "push", "pushw", "pop", "add", "sub", "adc", "sbc", "and", "or", "xor", "cp",
        "sla", "sra", "srl", "extz", "exts", "bit", "inc", "dec", "scc", "nop");
    private static final Map<String, Set<String>> ALIAS_MAP;
    private static final Map<String, Pattern> MENTIONS_PATTERNS;
    private static final Map<String, Set<String>> REGISTER_BYTES_MAP;
    private static final Map<String, Set<String>> ZERO_EXT_BYTES_MAP;
    private static final Set<String> CLOBBERED_XWA_XHL;
    private static final Set<String> DEAD_ON_BYTE_RETURN;
    private static final Set<String> DEAD_ON_WORD_RETURN;
    private static final Set<String> DEAD_ON_LONG_RETURN;
    private static final Set<String> LDIR_USED_BYTES;

    static {
        Map<String, Set<String>> aliasMap = new HashMap<>();
        Map<String, Pattern> mentionsMap = new HashMap<>();
        for (String group : List.of("xwa wa w a", "xbc bc b c", "xde de d e",
                "xhl hl h l", "xix ix ixh ixl", "xiy iy iyh iyl", "xiz iz izh izl")) {
            String[] parts = group.split(" ");
            Set<String> names = Set.of(parts);
            Pattern pat = Pattern.compile("(?<![\\w.$])(?:" + String.join("|", parts) + ")(?![\\w.$])");
            for (String n : parts) {
                aliasMap.put(n, names);
                mentionsMap.put(n, pat);
            }
        }
        ALIAS_MAP = Map.copyOf(aliasMap);
        MENTIONS_PATTERNS = Map.copyOf(mentionsMap);

        Map<String, Set<String>> regBytes = new HashMap<>();
        String[] pairs = {"wa", "bc", "de", "hl"};
        String[] idxPairs = {"ix", "iy", "iz"};
        String[] singleBytes = {"w", "a", "b", "c", "d", "e", "h", "l"};
        List<String> allRegs = new ArrayList<>();
        for (String p : pairs) {
            allRegs.add("x" + p); allRegs.add(p); allRegs.add("q" + p);
            for (int b = 0; b <= 3; b++) {
                allRegs.add("x" + p + b);
                allRegs.add("r" + p + b);
                allRegs.add("q" + p + b);
            }
        }
        for (String p : idxPairs) {
            allRegs.add("x" + p); allRegs.add(p); allRegs.add("q" + p);
            allRegs.add(p + "h"); allRegs.add(p + "l");
            allRegs.add("q" + p + "h"); allRegs.add("q" + p + "l");
        }
        for (String s : singleBytes) {
            allRegs.add(s);
            // Upper-half byte lanes of the GP registers (QA, QW, QC, ...): physical bytes 2 and 3.
            allRegs.add("q" + s);
            for (int b = 0; b <= 3; b++) {
                allRegs.add("r" + s + b);
                allRegs.add("q" + s + b);
            }
        }
        for (String r : allRegs) {
            regBytes.put(r, Set.copyOf(computeRegisterBytes(r)));
        }
        REGISTER_BYTES_MAP = Map.copyOf(regBytes);

        Map<String, Set<String>> zextMap = new HashMap<>();
        for (var entry : REGISTER_BYTES_MAP.entrySet()) {
            Set<String> bytes = entry.getValue();
            if (bytes.size() == 2 || bytes.size() == 4) {
                int first = bytes.stream().mapToInt(lane -> Integer.parseInt(lane.substring(lane.indexOf(':') + 1))).min().orElse(0);
                int half = first + bytes.size() / 2;
                Set<String> cleared = new HashSet<>();
                for (String lane : bytes) if (Integer.parseInt(lane.substring(lane.indexOf(':') + 1)) >= half) cleared.add(lane);
                zextMap.put(entry.getKey(), Set.copyOf(cleared));
            }
        }
        ZERO_EXT_BYTES_MAP = Map.copyOf(zextMap);

        Set<String> clob = new HashSet<>(REGISTER_BYTES_MAP.get("xwa"));
        clob.addAll(REGISTER_BYTES_MAP.get("xhl"));
        CLOBBERED_XWA_XHL = Set.copyOf(clob);

        Set<String> deadByte = new HashSet<>(clob);
        deadByte.removeAll(REGISTER_BYTES_MAP.get("l"));
        DEAD_ON_BYTE_RETURN = Set.copyOf(deadByte);

        Set<String> deadWord = new HashSet<>(clob);
        deadWord.removeAll(REGISTER_BYTES_MAP.get("hl"));
        DEAD_ON_WORD_RETURN = Set.copyOf(deadWord);

        DEAD_ON_LONG_RETURN = Set.copyOf(REGISTER_BYTES_MAP.get("xwa"));

        Set<String> ldir = new HashSet<>(REGISTER_BYTES_MAP.get("bc"));
        ldir.addAll(REGISTER_BYTES_MAP.get("xde"));
        ldir.addAll(REGISTER_BYTES_MAP.get("xhl"));
        LDIR_USED_BYTES = Set.copyOf(ldir);
    }

    private static Set<String> computeRegisterBytes(String name) {
        String group;
        int bank = 0, first = 0, count;
        Matcher explicit = Pattern.compile("(x|r|q)(wa|bc|de|hl|[wabcdehl])([0-3])").matcher(name);
        String base = name;
        if (explicit.matches()) {
            String kind = explicit.group(1);
            base = explicit.group(2);
            bank = Integer.parseInt(explicit.group(3));
            if (kind.equals("x")) {
                if (base.length() != 2) return Set.of();
                count = 4;
            } else if (kind.equals("q")) {
                if (base.length() == 2) {
                    first = 2;
                    count = 2;
                } else {
                    first = (base.equals("a") || base.equals("c") || base.equals("e") || base.equals("l")) ? 2 : 3;
                    count = 1;
                }
            } else {
                count = base.length();
            }
        } else if (name.matches("q(?:wa|bc|de|hl|ix|iy|iz)")) {
            base = name.substring(1);
            first = 2;
            count = 2;
        } else if (name.matches("q[wabcdehl]")) {
            // QW/QA, QB/QC, QD/QE, QH/QL: the two bytes of the upper word, high byte first by name.
            base = name.substring(1);
            first = (base.equals("a") || base.equals("c") || base.equals("e") || base.equals("l")) ? 2 : 3;
            count = 1;
        } else if (name.matches("qi[xyz][hl]")) {
            // QIXH/QIXL, QIYH/QIYL, QIZH/QIZL: upper-half byte lanes of the index registers.
            base = name.substring(1, 3);
            first = name.endsWith("h") ? 3 : 2;
            count = 1;
        } else {
            count = width(name) / 8;
            if (count == 0) return Set.of();
            if (base.startsWith("x")) base = base.substring(1);
            if (base.matches("i[xyz][hl]")) {
                first = base.endsWith("h") ? 1 : 0;
                base = base.substring(0, 2);
            }
        }
        group = switch (base) {
            case "a", "w", "wa" -> "wa";
            case "b", "c", "bc" -> "bc";
            case "d", "e", "de" -> "de";
            case "h", "l", "hl" -> "hl";
            default -> base;
        };
        if (!name.matches("q[wabcdehl][0-3]?") && (base.equals("w") || base.equals("b") || base.equals("d") || base.equals("h"))) first = 1;
        Set<String> bytes = new HashSet<>();
        for (int i = first; i < first + count; i++) bytes.add(group + bank + ":" + i);
        return bytes;
    }

    private static final Instruction EMPTY_INST = new Instruction("", "", "");
    private static final Pattern PATTERN_FLAGS_SR_F_RFP_AF = Pattern.compile("\\b(?:sr|f|rfp|af)\\b");
    private static final Set<String> FLAG_KILL_OPS = Set.of(
        "cp", "cpb", "cpw", "add", "addb", "addw", "sub", "subb", "subw", "and", "or", "xor");
    private static final Set<String> FLAG_NEUTRAL_OPS = Set.of(
        "ld", "ldb", "ldw", "lda", "extz", "exts", "inc", "dec", "sla", "sra", "srl",
        "push", "pushw", "pop", "ldir", "ldirw", "lddr", "lddrw", "nop", "mul", "muls");
    private static final Set<String> UNREAD_STORE_ALLOWED_OPS = Set.of(
        "ld", "lda", "add", "sub", "and", "or", "xor", "adc", "sbc", "cp", "inc", "dec",
        "extz", "exts", "sla", "sra", "srl", "bit", "scc", "jr", "jrl", "jp", "nop");
    private static final Pattern PATTERN_UNREAD_STORE_BAD_XSP = Pattern.compile("\\b(?:xsp|sp|[rq]sp[0-9]*|sr|rfp)\\b");
    private static final Pattern PATTERN_COND_JR = Pattern.compile("(?:jr|jrl) \\w+,\\s*\\.[\\w.$]+");
    private static final Pattern PATTERN_REPEATED_ZERO_COND = Pattern.compile("^(?:z|nz|eq|ne|c|nc|s|ns|v|nv|lt|le|gt|ge|ult|ule|ugt|uge)$");
    private static final Set<String> REPEATED_ZERO_COND_SET = Set.of(
        "z", "nz", "eq", "ne", "c", "nc", "s", "ns", "v", "nv", "lt", "le", "gt", "ge", "ult", "ule", "ugt", "uge");
    private static final Set<String> REPEATED_ZERO_ALLOWED_OPS = Set.of(
        "ld", "lda", "add", "sub", "adc", "sbc", "and", "or", "xor", "cp", "inc", "dec",
        "sla", "sra", "srl", "extz", "exts", "scc", "bit", "push", "pushw", "pop", "nop");
    private static final Pattern PATTERN_PAREN_SIGN = Pattern.compile("\\([^)]*(?:[+-]\\)|[+-]:|:[+-])");

    static boolean isIdentChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
            || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '$';
    }

    static String stripComment(String raw) {
        int semi = raw.indexOf(';');
        int end = semi < 0 ? raw.length() : semi;
        int start = 0;
        while (start < end && Character.isWhitespace(raw.charAt(start))) start++;
        while (end > start && Character.isWhitespace(raw.charAt(end - 1))) end--;
        return start == end ? "" : raw.substring(start, end);
    }

    static String coreLower(String raw) {
        int semi = raw.indexOf(';');
        int end = semi < 0 ? raw.length() : semi;
        int start = 0;
        while (start < end && Character.isWhitespace(raw.charAt(start))) start++;
        while (end > start && Character.isWhitespace(raw.charAt(end - 1))) end--;
        if (start == end) return "";
        boolean needsLower = false;
        for (int i = start; i < end; i++) {
            char c = raw.charAt(i);
            if ((c >= 'A' && c <= 'Z') || c >= 128) { needsLower = true; break; }
        }
        String sub = (start == 0 && end == raw.length()) ? raw : raw.substring(start, end);
        return needsLower ? sub.toLowerCase(Locale.ROOT) : sub;
    }

    static boolean isGlobalLabel(String core) {
        int len = core.length();
        if (len < 3 || core.charAt(0) != '_' || core.charAt(len - 1) != ':') return false;
        for (int i = 1; i < len - 1; i++) if (!isIdentChar(core.charAt(i))) return false;
        return true;
    }

    static boolean isGlobalLabelRaw(String raw) {
        int semi = raw.indexOf(';');
        int end = semi < 0 ? raw.length() : semi;
        int start = 0;
        while (start < end && Character.isWhitespace(raw.charAt(start))) start++;
        if (start >= end || raw.charAt(start) != '_') return false;
        while (end > start && Character.isWhitespace(raw.charAt(end - 1))) end--;
        if (end - start < 3 || raw.charAt(end - 1) != ':') return false;
        for (int i = start + 1; i < end - 1; i++) if (!isIdentChar(raw.charAt(i))) return false;
        return true;
    }

    static boolean isGlobalName(String name) {
        int len = name.length();
        if (len < 2 || name.charAt(0) != '_') return false;
        for (int i = 1; i < len; i++) if (!isIdentChar(name.charAt(i))) return false;
        return true;
    }

    private static boolean isWordChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
    }

    private static boolean hasSpecialToken(String s, boolean includeSpQsp) {
        int len = s.length();
        int i = 0;
        while (i < len) {
            if (!isWordChar(s.charAt(i))) { i++; continue; }
            int start = i;
            i++;
            while (i < len && isWordChar(s.charAt(i))) i++;
            int tokLen = i - start;
            if (tokLen == 1) {
                if (s.charAt(start) == 'f') return true;
            } else if (tokLen == 2) {
                char c0 = s.charAt(start), c1 = s.charAt(start + 1);
                if (c0 == 's' && (c1 == 'r' || (includeSpQsp && c1 == 'p'))) return true;
            } else if (tokLen == 3) {
                char c0 = s.charAt(start), c1 = s.charAt(start + 1), c2 = s.charAt(start + 2);
                if ((c0 == 'r' && c1 == 'f' && c2 == 'p') || (includeSpQsp && c0 == 'q' && c1 == 's' && c2 == 'p')) return true;
            }
        }
        return false;
    }

    private static boolean isAsciiSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == '\u000B';
    }

    private static boolean hasAutoUpdateParen(String s) {
        int len = s.length();
        for (int i = 0; i < len; i++) {
            if (s.charAt(i) != '(') continue;
            int j = i + 1;
            while (j < len && isAsciiSpace(s.charAt(j))) j++;
            if (j < len && (s.charAt(j) == '+' || s.charAt(j) == '-')) return true;
            for (int k = i + 1; k < len; k++) {
                char c = s.charAt(k);
                if (c == ')') break;
                if (c == ':') return true;
                if (c == '+' || c == '-') {
                    if (k + 1 < len && (s.charAt(k + 1) == '+' || s.charAt(k + 1) == '-')) return true;
                    int m = k + 1;
                    while (m < len && isAsciiSpace(s.charAt(m))) m++;
                    if (m < len && s.charAt(m) == ')') return true;
                }
            }
        }
        return false;
    }

    static boolean hasUnstableBankOp(String core) {
        if (core.isEmpty()) return false;
        if ((core.indexOf('f') >= 0 || core.indexOf('s') >= 0) && hasSpecialToken(core, false)) return true;
        char c0 = core.charAt(0);
        if (c0 == 'i' || c0 == 'd' || c0 == 'l' || c0 == 'e') {
            int len = core.length();
            if ((core.startsWith("incf") && (len == 4 || !isWordChar(core.charAt(4))))
                    || (core.startsWith("decf") && (len == 4 || !isWordChar(core.charAt(4))))
                    || (core.startsWith("ldf") && (len == 3 || !isWordChar(core.charAt(3))))
                    || (core.startsWith("exx") && (len == 3 || !isWordChar(core.charAt(3))))
                    || (core.startsWith("ex") && (len == 2 || !isWordChar(core.charAt(2))))) return true;
        }
        return false;
    }

    static boolean isAllIdentChars(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) if (!isIdentChar(s.charAt(i))) return false;
        return true;
    }

    static void addIdentTokensOnLine(String raw, boolean ignoreCase, Map<String, Integer> counts, int delta, Set<String> scratch) {
        scratch.clear();
        int semi = raw.indexOf(';');
        int len = semi < 0 ? raw.length() : semi;
        int i = 0;
        while (i < len) {
            if (!isIdentChar(raw.charAt(i))) { i++; continue; }
            int start = i;
            i++;
            while (i < len && isIdentChar(raw.charAt(i))) i++;
            String tok = raw.substring(start, i);
            if (ignoreCase) tok = tok.toLowerCase(Locale.ROOT);
            if (scratch.add(tok)) {
                int updated = counts.getOrDefault(tok, 0) + delta;
                if (updated == 0) counts.remove(tok);
                else counts.put(tok, updated);
            }
        }
    }

    static Map<String, Integer> countIdentLines(List<String> lines, boolean ignoreCase) {
        Map<String, Integer> counts = new HashMap<>(Math.max(64, lines.size() / 4));
        Set<String> seen = new HashSet<>();
        for (String line : lines) addIdentTokensOnLine(line, ignoreCase, counts, 1, seen);
        return counts;
    }

    private static final ThreadLocal<Boolean> IN_PLACE_TRACKED = ThreadLocal.withInitial(() -> false);

    static TrackedLines workingCopy(List<String> lines) {
        if (IN_PLACE_TRACKED.get() && lines instanceof TrackedLines tl) return tl;
        return new TrackedLines(lines);
    }

    static Instruction parsedAt(List<String> lines, int i) {
        return lines instanceof TrackedLines tl ? tl.parsedAt(i) : parse(lines.get(i));
    }

    /** Analysis-only view of a line: inline asm separates mnemonic and operands with
     *  a tab, which the regular parser leaves opaque. Never use the result to rewrite. */
    static String analysisCore(String raw) {
        String core = coreLower(raw);
        return core.indexOf('\t') < 0 ? core : core.replace('\t', ' ').replaceAll(" {2,}", " ");
    }

    static Instruction analysisParsedAt(List<String> lines, int i) {
        Instruction n = parsedAt(lines, i);
        return n.op().indexOf('\t') < 0 ? n : parseCore(analysisCore(lines.get(i)));
    }

    static final class TrackedLines extends ArrayList<String> {
        private ModuleCache cache;
        private int setCount;
        private Instruction[] lineParsed;
        private int lineParsedStamp;
        TrackedLines(Collection<String> src) { super(src); }
        long mutationStamp() {
            return (((long) modCount) << 32) | (setCount & 0xffffffffL);
        }
        Instruction parsedAt(int i) {
            if (lineParsed == null || lineParsedStamp != modCount || lineParsed.length < size()) {
                lineParsed = new Instruction[size()];
                lineParsedStamp = modCount;
            }
            Instruction inst = lineParsed[i];
            if (inst == null) {
                inst = AsmPatterns.parse(get(i));
                lineParsed[i] = inst;
            }
            return inst;
        }
        @Override public String set(int index, String element) {
            String old = get(index);
            if (old.equals(element)) return old;
            setCount++;
            super.set(index, element);
            if (lineParsed != null && lineParsedStamp == modCount && index < lineParsed.length) {
                lineParsed[index] = null;
            }
            if (cache != null) {
                if (cache.structStamp != modCount || old.indexOf(':') >= 0 || element.indexOf(':') >= 0) cache = null;
                else cache.onLineModified(index, old, element);
            }
            return old;
        }
        @Override public String remove(int index) {
            int oldSize = size();
            boolean shiftParsed = lineParsed != null && lineParsedStamp == modCount && oldSize <= lineParsed.length;
            if (cache != null && cache.structStamp == modCount) {
                String old = get(index);
                String removed = super.remove(index);
                if (shiftParsed) {
                    int tail = oldSize - index - 1;
                    if (tail > 0) System.arraycopy(lineParsed, index + 1, lineParsed, index, tail);
                    lineParsed[oldSize - 1] = null;
                    lineParsedStamp = modCount;
                } else {
                    lineParsed = null;
                }
                if (old.indexOf(':') >= 0) cache = null;
                else cache.onLineRemoved(index, old, modCount);
                return removed;
            }
            cache = null;
            String removed = super.remove(index);
            if (shiftParsed) {
                int tail = oldSize - index - 1;
                if (tail > 0) System.arraycopy(lineParsed, index + 1, lineParsed, index, tail);
                lineParsed[oldSize - 1] = null;
                lineParsedStamp = modCount;
            } else {
                lineParsed = null;
            }
            return removed;
        }
        @Override public void replaceAll(java.util.function.UnaryOperator<String> operator) {
            super.replaceAll(operator);
            setCount++;
            cache = null;
            lineParsed = null;
        }
        @Override public void sort(Comparator<? super String> c) {
            super.sort(c);
            setCount++;
            cache = null;
            lineParsed = null;
        }
        ModuleCache cache() {
            if (cache == null || cache.structStamp != modCount) {
                cache = new ModuleCache(this, modCount);
            }
            return cache;
        }
    }

    static final class FuncMeta {
        final int start;
        int end;
        boolean bankStable;
        final boolean labelsOk;
        final Map<String, Integer> labels;
        String[] cores;
        Instruction[] parsed;
        Boolean frameUnescaped;
        Set<String> declaredDeadReturnBytes;
        Boolean calleeSingleRetBalanced;
        Boolean calleeKillStructureOk;
        boolean fixedFrameComputed;
        int fixedFrameSize = -1;
        int fixedFramePos = -1;
        int fixedFrameInvalidAt = -1;
        FuncMeta(int start, int end, boolean bankStable, boolean labelsOk, Map<String, Integer> labels, String[] cores) {
            this.start = start;
            this.end = end;
            this.bankStable = bankStable;
            this.labelsOk = labelsOk;
            this.labels = labels;
            this.cores = cores;
            this.parsed = new Instruction[cores.length];
        }
        String core(TrackedLines lines, int lineNo) {
            int off = lineNo - start;
            String c = cores[off];
            if (c == null) {
                c = coreLower(lines.get(lineNo));
                cores[off] = c;
            }
            return c;
        }
        Instruction parsed(TrackedLines lines, int lineNo) {
            int off = lineNo - start;
            Instruction inst = parsed[off];
            if (inst == null) {
                inst = parseCore(core(lines, lineNo));
                parsed[off] = inst;
            }
            return inst;
        }
    }

    static final class ModuleCache {
        final TrackedLines lines;
        int structStamp;
        final int[] funcStarts;
        final int funcCount;
        final FuncMeta[] funcMetas;
        Map<String, Integer> calleeFuncIndex;
        Map<String, List<Integer>> underscoreRefs;

        ModuleCache(TrackedLines lines, int structStamp) {
            this.lines = lines;
            this.structStamp = structStamp;
            int n = lines.size();
            int[] starts = new int[Math.max(16, n / 64)];
            int count = 0;
            for (int i = 0; i < n; i++) {
                if (isGlobalLabelRaw(lines.get(i))) {
                    if (count == starts.length) starts = Arrays.copyOf(starts, starts.length * 2);
                    starts[count++] = i;
                }
            }
            this.funcStarts = starts;
            this.funcCount = count;
            this.funcMetas = new FuncMeta[count];
        }

        void onLineModified(int index, String oldLine, String newLine) {
            int fi = funcIndexOf(index);
            if (fi >= 0) {
                FuncMeta m = funcMetas[fi];
                if (m != null) {
                    int off = index - m.start;
                    if (off > 0 && off < m.end - m.start) {
                        String newCore = coreLower(newLine);
                        m.cores[off] = newCore;
                        m.parsed[off] = null;
                        if (!m.bankStable || hasUnstableBankOp(newCore)) {
                            funcMetas[fi] = null;
                        } else {
                            m.frameUnescaped = null;
                            m.declaredDeadReturnBytes = null;
                            m.calleeSingleRetBalanced = null;
                            m.calleeKillStructureOk = null;
                            m.fixedFrameComputed = false;
                        }
                    } else {
                        funcMetas[fi] = null;
                    }
                }
            }
            if (underscoreRefs != null && (oldLine.indexOf('_') >= 0 || newLine.indexOf('_') >= 0)) {
                underscoreRefs = null;
            }
        }

        void onLineRemoved(int index, String oldLine, int newModCount) {
            this.structStamp = newModCount;
            int fi = funcIndexOf(index);
            int shiftFrom = fi < 0 ? 0 : fi + 1;
            for (int k = shiftFrom; k < funcCount; k++) {
                funcStarts[k]--;
                funcMetas[k] = null;
            }
            if (fi >= 0) {
                FuncMeta m = funcMetas[fi];
                if (m != null) {
                    int off = index - m.start;
                    int len = m.end - m.start;
                    if (off > 0 && off < len && m.bankStable) {
                        int tail = len - off - 1;
                        if (tail > 0) {
                            System.arraycopy(m.cores, off + 1, m.cores, off, tail);
                            System.arraycopy(m.parsed, off + 1, m.parsed, off, tail);
                        }
                        m.cores[len - 1] = null;
                        m.parsed[len - 1] = null;
                        m.end--;
                        for (var entry : m.labels.entrySet()) {
                            if (entry.getValue() > index) entry.setValue(entry.getValue() - 1);
                        }
                        if (m.frameUnescaped != null && !m.frameUnescaped) m.frameUnescaped = null;
                        m.declaredDeadReturnBytes = null;
                        m.calleeSingleRetBalanced = null;
                        m.calleeKillStructureOk = null;
                        m.fixedFrameComputed = false;
                    } else {
                        funcMetas[fi] = null;
                    }
                }
            }
            if (underscoreRefs != null) underscoreRefs = null;
        }

        String core(int i) {
            int fi = funcIndexOf(i);
            if (fi >= 0 && funcMetas[fi] != null) return funcMetas[fi].core(lines, i);
            return coreLower(lines.get(i));
        }

        Instruction parsed(int i) {
            int fi = funcIndexOf(i);
            if (fi >= 0 && funcMetas[fi] != null) return funcMetas[fi].parsed(lines, i);
            return parsedAt(lines, i);
        }

        int funcIndexOf(int line) {
            if (funcCount == 0) return -1;
            int idx = Arrays.binarySearch(funcStarts, 0, funcCount, line);
            if (idx >= 0) return idx;
            return (-idx - 1) - 1;
        }

        int funcEnd(int fi) {
            return fi + 1 < funcCount ? funcStarts[fi + 1] : lines.size();
        }

        FuncMeta meta(int fi) {
            FuncMeta m = funcMetas[fi];
            if (m != null) return m;
            int start = funcStarts[fi], end = funcEnd(fi);
            int len = end - start;
            String[] cores = new String[len];
            cores[0] = coreLower(lines.get(start));
            boolean stable = true, labelsOk = true;
            Map<String, Integer> labels = new HashMap<>();
            for (int i = start + 1; i < end; i++) {
                String c = coreLower(lines.get(i));
                cores[i - start] = c;
                if (hasUnstableBankOp(c)) stable = false;
                if (c.endsWith(":")) {
                    if (labels.put(c.substring(0, c.length() - 1), i) != null) labelsOk = false;
                }
            }
            m = new FuncMeta(start, end, stable, labelsOk, labels, cores);
            funcMetas[fi] = m;
            return m;
        }

        int findCalleeFuncIndex(String targetLower) {
            if (calleeFuncIndex == null) {
                Map<String, Integer> map = new HashMap<>(funcCount * 2 + 1);
                for (int fi = 0; fi < funcCount; fi++) {
                    String c = coreLower(lines.get(funcStarts[fi]));
                    String name = c.substring(0, c.length() - 1);
                    if (map.putIfAbsent(name, fi) != null) map.put(name, -1);
                }
                calleeFuncIndex = map;
            }
            return calleeFuncIndex.getOrDefault(targetLower, -1);
        }

        List<Integer> refsToGlobal(String nameLower) {
            if (underscoreRefs == null) {
                Map<String, List<Integer>> refs = new HashMap<>(funcCount * 2 + 1);
                Set<String> seen = new HashSet<>();
                for (int i = 0; i < lines.size(); i++) {
                    String raw = lines.get(i);
                    if (raw.indexOf('_') < 0) continue;
                    int semi = raw.indexOf(';');
                    int len = semi < 0 ? raw.length() : semi;
                    seen.clear();
                    int p = 0;
                    while (p < len) {
                        if (!isIdentChar(raw.charAt(p))) { p++; continue; }
                        int s = p;
                        p++;
                        while (p < len && isIdentChar(raw.charAt(p))) p++;
                        if (raw.charAt(s) == '_') {
                            String tok = raw.substring(s, p).toLowerCase(Locale.ROOT);
                            if (seen.add(tok)) refs.computeIfAbsent(tok, k -> new ArrayList<>()).add(i);
                        }
                    }
                }
                underscoreRefs = refs;
            }
            return underscoreRefs.getOrDefault(nameLower, List.of());
        }
    }

    static Instruction parseCore(String core) {
        int len = core.length();
        if (len == 0) return EMPTY_INST;
        int space = core.indexOf(' ');
        if (space < 0) return new Instruction(core, "", "");
        String op = core.substring(0, space);
        int os = space + 1;
        while (os < len && Character.isWhitespace(core.charAt(os))) os++;
        int comma = core.indexOf(',', os);
        if (comma < 0) {
            return new Instruction(op, os == len ? "" : core.substring(os, len), "");
        }
        int le = comma;
        while (le > os && Character.isWhitespace(core.charAt(le - 1))) le--;
        int rs = comma + 1;
        while (rs < len && Character.isWhitespace(core.charAt(rs))) rs++;
        return new Instruction(op,
            os == le ? "" : core.substring(os, le),
            rs == len ? "" : core.substring(rs, len));
    }

    static Instruction parse(String raw) {
        String core = coreLower(raw);
        return core.isEmpty() ? EMPTY_INST : parseCore(core);
    }

    private static final Pattern STANDARD_REG = Pattern.compile("x?(?:wa|bc|de|hl|ix|iy|iz|sp)|[wabcdehl]");
    private static final Pattern ANY_GP_REG = Pattern.compile(
        "[xq]?(?:wa|bc|de|hl|ix|iy|iz)|q?[wabcdehl]|q?i[xyz][hl]|[xrq](?:wa|bc|de|hl)[0-3]|[rq][wabcdehl][0-3]");
    private static final Set<String> TWO_OPERAND_REG_OPS = Set.of("ld", "add", "adc", "sub", "sbc", "and", "or", "xor", "cp");

    /** True for a register/memory form with no TLCS-900 encoding: the opcode's own register field
     *  only names current-bank standard registers, and an extended register (ixh..izl, q-lanes,
     *  banked) can only come in through the register prefix. So with a register or memory source
     *  the destination must be standard (except {@code ld R, r} with a standard source), and a
     *  memory destination cannot take an extended source. Checked against Toshiba ASM900. */
    static boolean unencodableRegisterForm(String raw) {
        Instruction ins = parse(raw);
        if (ins == null || !TWO_OPERAND_REG_OPS.contains(ins.op()) || ins.left() == null || ins.right() == null) return false;
        String l = ins.left(), r = ins.right();
        boolean lExt = ANY_GP_REG.matcher(l).matches() && !STANDARD_REG.matcher(l).matches();
        boolean rExt = ANY_GP_REG.matcher(r).matches() && !STANDARD_REG.matcher(r).matches();
        boolean rReg = ANY_GP_REG.matcher(r).matches() || STANDARD_REG.matcher(r).matches();
        if (lExt) {
            if (r.startsWith("(")) return true;
            if (rReg) return !(ins.op().equals("ld") && STANDARD_REG.matcher(r).matches());
            return false;
        }
        return l.startsWith("(") && rExt;
    }

    static int width(String reg) {
        return switch (reg) {
            case "xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz" -> 32;
            case "wa", "bc", "de", "hl", "ix", "iy", "iz" -> 16;
            case "w", "a", "b", "c", "d", "e", "h", "l",
                 "ixh", "ixl", "iyh", "iyl", "izh", "izl" -> 8;
            default -> 0;
        };
    }

    static Set<String> aliases(String reg) {
        return ALIAS_MAP.getOrDefault(reg, Set.of(reg));
    }

    static boolean mentions(String operand, String reg) {
        Pattern p = MENTIONS_PATTERNS.get(reg);
        if (p != null) return p.matcher(operand).find();
        return Pattern.compile("(?<![\\w.$])" + Pattern.quote(reg) + "(?![\\w.$])").matcher(operand).find();
    }

    static boolean disjoint(String a, String b) {
        return width(a) != 0 && width(a) == width(b) && !aliases(a).contains(b);
    }

    // A full overwrite must precede every use. Unknown instructions, absolute
    // bank aliases, status changes and control flow are conservative barriers.
    static boolean deadAfter(List<String> lines, int last, String reg) {
        for (int i = last + 1; i < lines.size(); i++) {
            String core = coreLower(lines.get(i));
            Instruction n = parseCore(core);
            if (n.op().isEmpty()) continue;
            if (PATTERN_DEAD_AFTER_SPECIAL.matcher(core).find()) return false;
            if ((n.op().equals("ld") || n.op().equals("lda") || n.op().equals("pop"))
                    && width(reg) != 0 && registerBytes(n.left()).containsAll(registerBytes(reg)))
                return !mentions(n.right(), reg);
            if (mentions(core, reg)) return false;
            if (!DEAD_AFTER_OPS.contains(n.op())) return false;
        }
        return false;
    }
    static String emit(String original, String core) {
        int comment = original.indexOf(';');
        String indent = original.substring(0, original.length() - original.stripLeading().length());
        return indent + core + (comment < 0 ? "" : " " + original.substring(comment));
    }
    static void removeInstruction(List<String> lines, int index) {
        int comment = lines.get(index).indexOf(';');
        if (comment < 0) lines.remove(index);
        else lines.set(index, "\t" + lines.get(index).substring(comment));
    }
    static boolean stackMemory(String operand) {
        int len = operand.length();
        if (len < 7 || !operand.startsWith("(xsp+") || operand.charAt(len - 1) != ')') return false;
        int val = 0;
        for (int i = 5; i < len - 1; i++) {
            char c = operand.charAt(i);
            if (c < '0' || c > '9') return false;
            val = val * 10 + (c - '0');
            if (val > 32767) return false;
        }
        return true;
    }
    private static boolean isIndexByteReg(String reg) {
        return reg.length() == 3 && reg.charAt(0) == 'i'
            && (reg.charAt(1) == 'x' || reg.charAt(1) == 'y' || reg.charAt(1) == 'z')
            && (reg.charAt(2) == 'h' || reg.charAt(2) == 'l');
    }
    private static boolean isGpByteReg(String reg) {
        if (reg.length() != 1) return false;
        char c = reg.charAt(0);
        return c == 'w' || c == 'a' || c == 'b' || c == 'c' || c == 'd' || c == 'e' || c == 'h' || c == 'l';
    }
    // Memory forms use compact ordinary registers, not register-file byte IDs.
    static boolean ordinaryMemoryRegister(String reg) {
        return width(reg) != 0 && !isIndexByteReg(reg);
    }
    private static boolean legalNarrowCopy(String destination, String source) {
        return !(isIndexByteReg(destination) && !isGpByteReg(source))
            && !(isIndexByteReg(source) && !isGpByteReg(destination));
    }
    /** LD T,R; OP T,(stack); LD R,T, optionally with LD R,(stack). */
    static List<String> foldAluRoundtrip(List<String> lines, boolean reload) {
        List<String> out = workingCopy(lines);
        int size = reload ? 4 : 3;
        for (int i = 0; i + size <= out.size(); i++) {
            Instruction save = parsedAt(out, i);
            String temp = save.left(), result = save.right();
            if (!save.op().equals("ld") || !disjoint(temp, result) || width(temp) < 16) continue;
            Instruction load = reload ? parsedAt(out, i + 1) : null;
            Instruction alu = parsedAt(out, i + size - 2), copy = parsedAt(out, i + size - 1);
            String memory = reload ? load.right() : alu.right();
            if (!stackMemory(memory) || !alu.op().matches("add|adc|sub|sbc|and|or|xor")
                    || !alu.left().equals(temp) || !copy.op().equals("ld")
                    || !copy.left().equals(result) || !copy.right().equals(temp)
                    || reload && (!load.op().equals("ld") || !load.left().equals(result) || !alu.right().equals(result))
                    || !deadAfter(out, i + size - 1, temp)) continue;
            out.set(i, emit(out.get(i), alu.op() + " " + result + ", " + memory));
            for (int j = i + size - 1; j > i; j--) removeInstruction(out, j);
        }
        return out;
    }
    /** The spill remains observable; only the commutative reload/ALU is folded. */
    static List<String> foldSpillAlu(List<String> lines) {
        List<String> out = workingCopy(lines);
        for (int i = 0; i + 2 < out.size(); i++) {
            Instruction store = parsedAt(out, i), load = parsedAt(out, i + 1), alu = parsedAt(out, i + 2);
            String reg = store.right();
            if (!store.op().equals("ld") || width(reg) < 16 || !stackMemory(store.left())
                    || !load.op().equals("ld") || !load.left().equals(reg) || !stackMemory(load.right())
                    || !alu.op().matches("add|and|or|xor") || !alu.left().equals(reg) || !alu.right().equals(store.left())) continue;
            int a = Integer.parseInt(store.left().substring(5, store.left().length() - 1));
            int b = Integer.parseInt(load.right().substring(5, load.right().length() - 1));
            if (Math.abs(a - b) < width(reg) / 8) continue;
            out.set(i + 1, emit(out.get(i + 1), alu.op() + " " + reg + ", " + load.right()));
            removeInstruction(out, i + 2);
        }
        return out;
    }

    /** Save R; AND R,one-bit; branch; restore R on both successors -> BIT.
     * No assumptions about a tile byte, bit 2, coordinate math or labels.
     * Keep the save, since it may have unrelated readers after the diamond.
     */
    static List<String> foldRestoredSingleBitTests(List<String> lines) {
        List<String> out = workingCopy(lines);
        for (int i = 0; i + 3 < out.size(); i++) {
            Instruction save = parsedAt(out, i), test = parsedAt(out, i + 1), branch = parsedAt(out, i + 2);
            String reg = test.left(), home = save.left();
            OptionalLong mask = AsmOptimizer.parseAsmImmediate(test.right());
            if (!save.op().equals("ld") || !save.right().equals(reg) || width(reg) == 0
                    || !(stackMemory(home) || disjoint(home, reg)) || !test.op().equals("and")
                    || mask.isEmpty() || mask.getAsLong() <= 0 || mask.getAsLong() > 128
                    || Long.bitCount(mask.getAsLong()) != 1
                    || !branch.op().matches("jr|jrl|jp") || !branch.left().matches("z|nz")) continue;
            String byteReg = switch (reg) {
                case "xwa", "wa", "a" -> "a";
                case "xbc", "bc", "c" -> "c";
                case "xde", "de", "e" -> "e";
                case "xhl", "hl", "l" -> "l";
                case "w", "b", "d", "h" -> reg;
                default -> "";
            };
            if (byteReg.isEmpty()) continue; // Index registers have no byte BIT form.
            int target = -1;
            for (int j = 0; j < out.size(); j++) {
                if (out.get(j).split(";", 2)[0].strip().equalsIgnoreCase(branch.right() + ":")) {
                    if (target >= 0) { target = -1; break; }
                    target = j;
                }
            }
            if (target <= i + 3 || target + 1 >= out.size()) continue;
            // The fallthrough arm must not execute the taken-arm restore after
            // modifying R. Require an actual diamond, not two adjacent arms.
            int terminator = target - 1;
            while (terminator > i + 3 && parsedAt(out, terminator).op().isEmpty()) terminator--;
            Instruction skip = parsedAt(out, terminator);
            if (!skip.op().matches("jr|jrl|jp") || !skip.right().isEmpty()
                    || skip.left().equals(branch.right())) continue;
            boolean mergeAfterTarget = false;
            for (int j = target + 2; j < out.size(); j++)
                if (out.get(j).split(";", 2)[0].strip().equalsIgnoreCase(skip.left() + ":")) mergeAfterTarget = true;
            if (!mergeAfterTarget) continue;
            Instruction fall = parsedAt(out, i + 3), taken = parsedAt(out, target + 1);
            if (!fall.equals(new Instruction("ld", reg, home)) || !taken.equals(fall)) continue;
            // The taken entry must be private to this test, not a shared block.
            Pattern reference = Pattern.compile("(?<![\\w.$])" + Pattern.quote(branch.right()) + "(?![\\w.$])", Pattern.CASE_INSENSITIVE);
            int refs = 0;
            for (String raw : out) {
                Matcher m = reference.matcher(raw.split(";", 2)[0]);
                while (m.find()) refs++;
            }
            if (refs != 2 || !AsmOptimizer.flagsDeadOnBranchSuccessors(out, i + 2, branch.right())) continue;
            out.set(i + 1, emit(out.get(i + 1), "bit " + Long.numberOfTrailingZeros(mask.getAsLong()) + ", " + byteReg));
            removeInstruction(out, target + 1);
            removeInstruction(out, i + 3);
        }
        return out;
    }

    static List<String> eliminateRedundantLoads(List<String> lines) {
        Map<String, String> known = new HashMap<>();
        List<String> out = new ArrayList<>(lines.size());
        for (String raw : lines) {
            String core = stripComment(raw);
            if (core.isEmpty()) { out.add(raw); continue; }
            String lower = coreLower(raw);
            Instruction n = parseCore(lower);
            String op = n.op();
            AutoUpdateEffects update = lower.indexOf('(') >= 0 && hasAutoUpdateParen(lower)
                ? autoUpdateEffects(raw) : null;
            if (update != null) {
                // This pass now models implicit pointer writes. Other dataflow
                // consumers still reject auto-update until similarly converted.
                known.entrySet().removeIf(e -> !Collections.disjoint(registerBytes(e.getKey()), update.writes())
                    || e.getValue().startsWith("reg:") && !Collections.disjoint(
                        registerBytes(e.getValue().substring(4)), update.writes()));
                out.add(raw); continue;
            }
            // A conditional jump does not modify registers on fallthrough.
            // Its destination label still clears all facts when encountered.
            if ((op.equals("jr") || op.equals("jrl") || op.equals("jp")) && REPEATED_ZERO_COND_SET.contains(n.left())) {
                out.add(raw); continue;
            }
            if (!REPEATED_ZERO_ALLOWED_OPS.contains(op)
                    || PATTERN_DEAD_AFTER_SPECIAL.matcher(lower).find()
                    || (lower.indexOf('(') >= 0 && (lower.indexOf('+') >= 0 || lower.indexOf('-') >= 0)
                        && PATTERN_PAREN_SIGN.matcher(lower).find())) {
                known.clear(); out.add(raw); continue;
            }
            String destination = (op.equals("inc") || op.equals("dec") || op.equals("sla") || op.equals("srl") || op.equals("sra") || op.equals("scc"))
                ? n.right() : n.left();
            String value = null;
            if ((op.equals("ld") || op.equals("lda")) && width(destination) != 0 && n.right().indexOf('(') < 0) {
                String originalSource = core.substring(core.indexOf(',') + 1).strip();
                if (AsmOptimizer.parseAsmImmediate(n.right()).isPresent()
                        || (originalSource.length() >= 2
                            && (originalSource.charAt(0) == '_' || originalSource.charAt(0) == '.' || originalSource.charAt(0) == '$')
                            && isAllIdentChars(originalSource)))
                    value = op + ":" + originalSource;
                else if (op.equals("ld") && disjoint(destination, n.right())) value = "reg:" + n.right();
            }
            if (value != null && (value.equals(known.get(destination))
                    || value.startsWith("reg:") && ("reg:" + destination).equals(known.get(n.right())))) {
                int c = raw.indexOf(';');
                if (c >= 0) out.add("\t" + raw.substring(c));
                continue;
            }
            if (!(op.equals("cp") || op.equals("bit") || op.equals("push") || op.equals("pushw") || op.equals("nop"))
                    && !((op.equals("or") || op.equals("and")) && n.left().equals(n.right()) && width(n.left()) != 0)) {
                Set<String> written = aliases(destination);
                known.entrySet().removeIf(e -> written.contains(e.getKey())
                    || e.getValue().startsWith("reg:") && written.contains(e.getValue().substring(4)));
            }
            if (value != null) known.put(destination, value);
            out.add(raw);
        }
        return out;
    }

    /** Repeated private-frame reads while both the cell and destination lanes
     * remain unchanged. No availability crosses calls, labels or SP changes. */
    static List<String> eliminateAvailableStackReloads(List<String> lines) {
        var out=workingCopy(lines);var drop=new HashSet<Integer>();
        if(!lines.contains(BANK_ZERO_ABI)
                ||!Boolean.parseBoolean(System.getProperty("ngpc.availableStackReloads","true")))return out;
        for(int start=0;start<lines.size();start++) {
            if(!parsedAt(lines, start).op().matches("_[\\w.$]+:"))continue;
            int end=start+1;
            while(end<lines.size()&&!parsedAt(lines, end).op().matches("_[\\w.$]+:")
                    &&!parsedAt(lines, end).op().equals("end")&&!lines.get(end).startsWith(AsmOptimizer.PROTECTED_END))end++;
            if(lines.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))continue;
            var c=AsmOptimizerBytePacking.contextWithPrivateStart(lines,start,end);if(c==null)continue;
            boolean stable=true;
            for(int k=c.body();k<c.end();k++) {
                String core=lines.get(c.positions().get(k)).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                if(core.matches(".*\\b(?:sr|rfp|f)\\b.*")||core.matches("(?:incf|decf|ldf|ex|exx)\\b.*"))stable=false;
            }
            if(!stable)continue;
            for(int k=c.body();k<c.end();k++) {
                Instruction seed=c.code().get(k);Set<String> lanes=registerBytes(seed.left());
                if(!seed.op().equals("ld")||lanes.isEmpty()||!stackMemory(seed.right()))continue;
                int offset=Integer.parseInt(seed.right().substring(5,seed.right().length()-1));
                int normal=offset-c.depths().get(k);
                if(normal<c.privateStart()||normal+lanes.size()>c.frame())continue;
                for(int j=k+1;j<c.end();j++) {
                    int at=c.positions().get(j);Instruction n=c.code().get(j);
                    String core=lines.get(at).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                    if(!dataflowInstruction(n,core)||n.op().matches("pushw?|pop|mul|muls|div|divs")
                            ||n.left().equals("xsp")||n.right().equals("xsp"))break;
                    if(n.equals(seed)){drop.add(at);continue;}
                    // Unknown indirect writes might alias the cell. Reads can
                    // remain, but they must not overwrite the available lanes.
                    if(n.left().startsWith("(")&&!n.op().matches("cp|bit")) {
                        if(!n.op().equals("ld")||!stackMemory(n.left()))break;
                        int pos=Integer.parseInt(n.left().substring(5,n.left().length()-1));
                        int width=registerBytes(n.right()).size();
                        if(width==0||pos<offset+lanes.size()&&pos+width>offset)break;
                    }
                    if(n.op().matches("cp|bit|nop"))continue;
                    String dest=n.op().matches("inc|dec|sla|srl|sra|scc")?n.right():n.left();
                    if(!dest.startsWith("(")&&!Collections.disjoint(operandBytes(dest),lanes))break;
                }
            }
        }
        for(int at=out.size()-1;at>=0;at--)if(drop.contains(at))removeInstruction(out,at);
        return out;
    }

    /** A private-frame store followed by a straight-line reload into a register
     * that is neither read nor written in between: copy the stored register
     * into the reload destination at the store and drop the reload. */
    static List<String> forwardStackStoresToFreeRegisters(List<String> lines) {
        if(!lines.contains(BANK_ZERO_ABI)
                ||!Boolean.parseBoolean(System.getProperty("ngpc.forwardStackStores","true")))return workingCopy(lines);
        var out=workingCopy(lines);
        for(int start=0;start<out.size();start++) {
            if(!parsedAt(out, start).op().matches("_[\\w.$]+:"))continue;
            for(int round=0;round<1000;round++) {
                int[] edit=findStackStoreForward(out,start);
                if(edit==null)break;
                if(edit[0]<0){removeInstruction(out,edit[1]);continue;}
                String src=parsedAt(out,edit[0]).right(),dst=parsedAt(out,edit[1]).left();
                removeInstruction(out,edit[1]);
                out.add(edit[0]+1,"\tld "+dst+", "+src);
            }
        }
        return out;
    }
    /** A symbolic global or a constant address outside work RAM cannot be a
     * private stack cell. */
    static boolean nonFrameAbsolute(String operand) {
        if (operand.matches("\\(_[\\w.$]+(?:[+-]\\d+)?\\)")) return true;
        var imm = AsmOptimizer.parseAsmImmediate(operand.substring(1, operand.length() - 1));
        if (!operand.matches("\\([0-9][0-9a-f]*h?\\)") || imm.isEmpty()) return false;
        long a = imm.getAsLong();
        return a < 0x4000 || a >= 0x7000;
    }
    private static int[] findStackStoreForward(List<String> lines,int start) {
        {
            int end=start+1;
            while(end<lines.size()&&!parsedAt(lines, end).op().matches("_[\\w.$]+:")
                    &&!parsedAt(lines, end).op().equals("end")&&!lines.get(end).startsWith(AsmOptimizer.PROTECTED_END))end++;
            if(lines.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))return null;
            var c=AsmOptimizerBytePacking.contextWithPrivateStart(lines,start,end);if(c==null)return null;
            boolean stable=true;
            for(int k=c.body();k<c.end();k++) {
                String core=lines.get(c.positions().get(k)).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                if(core.matches(".*\\b(?:sr|rfp|f)\\b.*")||core.matches("(?:incf|decf|ldf|ex|exx)\\b.*"))stable=false;
            }
            if(!stable)return null;
            for(int k=c.body();k<c.end();k++) {
                Instruction seed=c.code().get(k);Set<String> lanes=registerBytes(seed.right());
                if(!seed.op().equals("ld")||lanes.isEmpty()||width(seed.right())==0||!stackMemory(seed.left()))continue;
                int offset=Integer.parseInt(seed.left().substring(5,seed.left().length()-1));
                int normal=offset-c.depths().get(k);
                if(normal<c.privateStart()||normal+lanes.size()>c.frame())continue;
                var touched=new HashSet<String>();var written=new HashSet<String>();boolean branched=false;
                for(int j=k+1;j<c.end();j++) {
                    Instruction n=c.code().get(j);
                    String core=lines.get(c.positions().get(j)).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                    if(n.op().matches("jr|jrl|jp")&&!n.right().isEmpty()&&!n.left().startsWith("(")){branched=true;continue;}
                    if(!dataflowInstruction(n,core)||n.op().matches("pushw?|pop|mul|muls|div|divs")
                            ||n.left().equals("xsp")||n.right().equals("xsp"))break;
                    if(n.op().equals("ld")&&n.right().equals(seed.left())&&width(n.left())==width(seed.right())
                            &&!n.left().matches("i[xyz][hl]")) {
                        Set<String> target=registerBytes(n.left());
                        if(n.left().equals(seed.right())&&Collections.disjoint(target,written))
                            return new int[]{-1,c.positions().get(j)};
                        if(!branched&&Collections.disjoint(target,lanes)&&Collections.disjoint(target,touched))
                            return new int[]{c.positions().get(k),c.positions().get(j)};
                    }
                    if(!n.op().matches("cp|bit|nop")) {
                        String dest=n.op().matches("inc|dec|sla|srl|sra|scc")?n.right():n.left();
                        if(!dest.startsWith("("))written.addAll(operandBytes(dest));
                    }
                    if(n.op().matches("inc|dec|sla|srl|sra|scc")&&n.right().startsWith("("))break;
                    if(n.left().startsWith("(")&&!n.op().matches("cp|bit")) {
                        if(!n.op().equals("ld"))break;
                        if(!stackMemory(n.left())) {
                            if(nonFrameAbsolute(n.left())){touched.addAll(operandBytes(core));continue;}
                            break;
                        }
                        int pos=Integer.parseInt(n.left().substring(5,n.left().length()-1));
                        int w=registerBytes(n.right()).size();
                        if(w==0||pos<offset+lanes.size()&&pos+w>offset)break;
                    }
                    touched.addAll(operandBytes(core));
                }
            }
        }
        return null;
    }

    /** LD WA,S1 ; LD H,A ; LD WA,S2 ; LD W,H -> select the two bytes
     * directly (H dead). Only private-frame reads are narrowed. */
    static List<String> foldPackedByteLaneLoads(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)
                || !Boolean.parseBoolean(System.getProperty("ngpc.packedByteLaneLoads", "true"))) return out;
        for (int i = 0; i < out.size(); i++) {
            var first = parsedAt(out, i);
            if (!first.op().equals("ld") || !first.left().equals("wa")) continue;
            int p1 = nextNonBlankInBlock(out, i), p2 = p1 < 0 ? -1 : nextNonBlankInBlock(out, p1);
            int p3 = p2 < 0 ? -1 : nextNonBlankInBlock(out, p2);
            if (p3 < 0) continue;
            var save = parsedAt(out, p1); var second = parsedAt(out, p2); var join = parsedAt(out, p3);
            if (!save.equals(new Instruction("ld", "h", "a")) || !join.equals(new Instruction("ld", "w", "h"))
                    || !second.op().equals("ld")) continue;
            String low;
            if (second.left().equals("wa") && stackMemory(second.right())) low = second.right();
            else if (second.left().equals("a") && (stackMemory(second.right()) || width(second.right()) == 8
                    && !second.right().matches("[wah]|i[xyz][hl]"))) low = second.right();
            else continue;
            if (!lanesDeadAfterInFunction(out, p3, registerBytes("h"))) continue;
            String firstRaw = rawOperand(out.get(i), 1), lowRaw = rawOperand(out.get(p2), 1);
            if (stackMemory(first.right())) {
                out.set(i, emit(out.get(i), "ld w, " + firstRaw));
                out.set(p1, emit(out.get(p1), "ld a, " + lowRaw));
                removeInstruction(out, p3);
                removeInstruction(out, p2);
            } else {
                out.set(p1, emit(out.get(p1), "ld w, a"));
                out.set(p2, emit(out.get(p2), "ld a, " + lowRaw));
                removeInstruction(out, p3);
            }
        }
        return out;
    }

    /** Drop a repeated register copy LD D,S while neither D nor S lanes were
     * written since the first copy (straight line; conditional exits allowed). */
    static List<String> eliminateRepeatedRegisterCopies(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)
                || !Boolean.parseBoolean(System.getProperty("ngpc.repeatedRegisterCopies", "true"))) return out;
        for (int i = 0; i < out.size(); i++) {
            var copy = parsedAt(out, i);
            if (!copy.op().equals("ld")) continue;
            var d = registerBytes(copy.left()); var s = registerBytes(copy.right());
            if (d.isEmpty() || s.isEmpty() || d.size() != s.size() || !Collections.disjoint(d, s)) continue;
            var both = new HashSet<>(d); both.addAll(s);
            for (int j = i + 1; j < out.size(); j++) {
                String core = coreLower(out.get(j));
                if (core.isEmpty()) continue;
                var n = parseCore(core);
                if (n.op().matches("jr|jrl|jp") && !n.right().isEmpty() && !n.left().startsWith("(")) continue;
                if (!dataflowInstruction(n, core) || n.op().matches("pop|mul|muls|div|divs")) break;
                if (n.equals(copy)) { removeInstruction(out, j); j--; continue; }
                if (n.op().matches("cp|bit|nop|push|pushw")) continue;
                String dest = n.op().matches("inc|dec|sla|srl|sra|scc") ? n.right() : n.left();
                if (dest.startsWith("(")) continue;
                if (!Collections.disjoint(operandBytes(dest), both)) break;
            }
        }
        return out;
    }

    /** ADD/INC/DEC xP ; access (xP+k) with xP dead -> access (xP+d+k). */
    static List<String> foldImmediateAddIntoDisplacement(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)
                || !Boolean.parseBoolean(System.getProperty("ngpc.displacementFolding", "true"))) return out;
        Pattern mem = Pattern.compile("\\((x(?:wa|bc|de|hl|ix|iy|iz))(?:([+-])(\\d+))?\\)");
        // 1) Fold constant-base + reg + constant-offset:
        //    ld R32, IMM1 ; add R32, R32_other ; add/sub/inc/dec R32, IMM2
        //    -> ld R32, (IMM1 + delta) ; add R32, R32_other (when flags are dead after #3).
        for (int i = 0; i < out.size(); i++) {
            var base = parsedAt(out, i);
            if (!base.op().equals("ld") || !base.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)")) continue;
            var imm1 = AsmOptimizer.parseAsmImmediate(base.right());
            if (imm1.isEmpty()) continue;
            int i2 = nextNonBlankInBlock(out, i);
            if (i2 < 0) continue;
            var addReg = parsedAt(out, i2);
            String p = base.left();
            if (!addReg.op().equals("add") || !addReg.left().equals(p)
                    || !addReg.right().matches("x(?:wa|bc|de|hl|ix|iy|iz)") || addReg.right().equals(p)) continue;
            int i3 = nextNonBlankInBlock(out, i2);
            if (i3 < 0) continue;
            var adj = parsedAt(out, i3);
            long delta;
            if (adj.op().matches("add|sub") && adj.left().equals(p)) {
                var imm2 = AsmOptimizer.parseAsmImmediate(adj.right());
                if (imm2.isEmpty()) continue;
                delta = imm2.getAsLong();
                if (delta >= 0x80000000L) delta -= 0x100000000L;
                if (adj.op().equals("sub")) delta = -delta;
            } else if (adj.op().matches("inc|dec") && adj.right().equals(p) && adj.left().matches("[1-8]")) {
                delta = Long.parseLong(adj.left()) * (adj.op().equals("inc") ? 1 : -1);
            } else continue;
            if (!(flagsDeadAlongSuccessors(out, i3) || neutralTailFlagsDeadAtCallers(out, i3))) continue;
            long combined = (imm1.getAsLong() + delta) & 0xFFFFFFFFL;
            String hex = Long.toHexString(combined);
            String fmt = combined < 10 ? Long.toString(combined) : (hex.charAt(0) >= 'a' ? "0" + hex + "h" : hex + "h");
            out.set(i, emit(out.get(i), "ld " + p + ", " + fmt));
            removeInstruction(out, i3);
        }
        for (int i = 0; i < out.size(); i++) {
            var adj = parsedAt(out, i);
            String p; long delta; boolean flagNeutral;
            if (adj.op().equals("add") && adj.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)")) {
                var imm = AsmOptimizer.parseAsmImmediate(adj.right());
                if (imm.isEmpty()) continue;
                p = adj.left(); delta = imm.getAsLong();
                if (delta >= 0x80000000L) delta -= 0x100000000L;
                flagNeutral = false;
            } else if (adj.op().matches("inc|dec") && adj.right().matches("x(?:wa|bc|de|hl|ix|iy|iz)") && adj.left().matches("[1-8]")) {
                p = adj.right(); delta = Long.parseLong(adj.left()) * (adj.op().equals("inc") ? 1 : -1);
                flagNeutral = true;
            } else continue;
            if (!flagNeutral && !(flagsDeadAlongSuccessors(out, i) || neutralTailFlagsDeadAtCallers(out, i))) continue;
            var lanes = registerBytes(p);
            var memUses = new ArrayList<int[]>(); // {lineIdx, start, end, newDisp}
            boolean deadAfter = false;
            boolean ok = true;
            int j = nextNonBlankInBlock(out, i);
            for (int step = 0; j >= 0 && step < 16; step++) {
                String core = coreLower(out.get(j));
                var use = parseCore(core);
                var eff = memoryImmediateEffect(use);
                if (use.op().endsWith(":") || !dataflowInstruction(eff, core)
                        || use.op().matches("pushw?|pop|mul|muls|div|divs")
                        || use.left().equals("xsp") || use.right().equals("xsp")) break;
                if (Collections.disjoint(operandBytes(core), lanes)) {
                    if (!flagNeutral && use.op().matches("adc|sbc")) { ok = false; break; }
                    j = nextNonBlankInBlock(out, j);
                    continue;
                }
                // Complete overwrite of p without reading p: all prior memUses are dead after!
                if (use.op().matches("ld|lda") && use.left().equals(p)
                        && Collections.disjoint(operandBytes(use.right()), lanes)) {
                    deadAfter = true;
                    break;
                }
                Matcher m = mem.matcher(core);
                if (!m.find() || !m.group(1).equals(p)) { ok = false; break; }
                int s = m.start(), e = m.end();
                String sign = m.group(2), digits = m.group(3);
                if (m.find()) { ok = false; break; }
                String rest = core.substring(0, s) + core.substring(e);
                boolean overwrites = use.op().equals("ld") && use.left().equals(p);
                if (!overwrites && !Collections.disjoint(operandBytes(rest.substring(rest.indexOf(' ') + 1)), lanes)) {
                    ok = false; break;
                }
                long k = digits == null ? 0 : Long.parseLong(digits) * (sign.equals("-") ? -1 : 1);
                long d = k + delta;
                if (d < -32768 || d > 32767) { ok = false; break; }
                memUses.add(new int[]{j, s, e, (int) d});
                if (overwrites) { deadAfter = true; break; }
                if (lanesDeadAfterInFunction(out, j, lanes, new HashSet<>())) { deadAfter = true; break; }
                j = nextNonBlankInBlock(out, j);
            }
            if (!ok || memUses.isEmpty()) continue;
            if (!deadAfter && !lanesDeadAfterInFunction(out, memUses.get(memUses.size() - 1)[0], lanes, new HashSet<>())) continue;
            // Avoid bloating multiple uses into 16-bit displacements.
            if (memUses.size() > 1) {
                boolean allShort = true;
                for (int[] u : memUses) if (u[3] < -128 || u[3] > 127) { allShort = false; break; }
                if (!allShort) continue;
            }
            for (int[] u : memUses) {
                String core = coreLower(out.get(u[0]));
                int d = u[3];
                String operand = "(" + p + (d == 0 ? "+0" : d > 0 ? "+" + d : "-" + (-d)) + ")";
                out.set(u[0], emit(out.get(u[0]), core.substring(0, u[1]) + operand + core.substring(u[2])));
            }
            removeInstruction(out, i);
        }
        return out;
    }

    /** Final-only pointer availability after derived-pointer/allocation cleanup.
     * Earlier balanced calls are permitted by the frame context, but this local
     * window never crosses a call, branch, label, SP change or pointer write. */
    static List<String> eliminateLatePointerReloads(List<String> lines) {
        var out=workingCopy(lines);var drop=new HashSet<Integer>();
        if(!lines.contains(BANK_ZERO_ABI)
                ||!Boolean.parseBoolean(System.getProperty("ngpc.availablePointerReloads","true")))return out;
        for(int start=0;start<lines.size();start++) {
            if(!parsedAt(lines, start).op().matches("_[\\w.$]+:"))continue;
            int end=start+1;
            while(end<lines.size()&&!parsedAt(lines, end).op().matches("_[\\w.$]+:")
                    &&!parsedAt(lines, end).op().equals("end")&&!lines.get(end).startsWith(AsmOptimizer.PROTECTED_END))end++;
            if(lines.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))continue;
            var c=AsmOptimizerBytePacking.context(lines,start,end);if(c==null)continue;
            boolean stable=true;
            for(int k=c.body();k<c.end();k++) {
                String raw=lines.get(c.positions().get(k)).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                if(raw.matches(".*\\b(?:sr|rfp|f)\\b.*")||raw.matches("(?:incf|decf|ldf|ex|exx)\\b.*"))stable=false;
            }
            if(!stable)continue;
            for(int k=c.body();k<c.end();k++) {
                var seed=c.code().get(k);String pointer=stackMemory(seed.left())?seed.right():seed.left();
                String cell=stackMemory(seed.left())?seed.left():seed.right();
                if(!seed.op().equals("ld")||!pointer.matches("x(?:wa|bc|de|hl|ix|iy|iz)")
                        ||!stackMemory(cell))continue;
                int offset=Integer.parseInt(cell.substring(5,cell.length()-1)),depth=c.depths().get(k);
                if(offset-depth<0||offset-depth+4>c.frame())continue;
                Set<String> lanes=registerBytes(pointer);Set<Integer> bytes=Set.of(offset,offset+1,offset+2,offset+3);
                for(int j=k+1;j<c.end()&&j<k+48;j++) {
                    var n=c.code().get(j);int at=c.positions().get(j);
                    String raw=lines.get(at).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                    if(c.depths().get(j)!=depth||!dataflowInstruction(n,raw)
                            ||n.op().matches("pushw?|pop|mul|muls|div|divs")||n.left().equals("xsp")||n.right().equals("xsp"))break;
                    if(n.equals(new Instruction("ld",pointer,cell))){drop.add(at);continue;}
                    Set<Integer> access=stackAccessBytes(n);
                    if(access==null||stackMemory(n.left())&&!Collections.disjoint(access,bytes))break;
                    if(n.op().matches("cp|bit|nop"))continue;
                    Set<String> written=n.op().equals("ld")&&n.left().startsWith("(")?Set.of():
                        operandBytes(n.op().matches("inc|dec|sla|sra|srl|scc")?n.right():n.left());
                    if(!Collections.disjoint(written,lanes))break;
                }
            }
        }
        for(int at=out.size()-1;at>=0;at--)if(drop.contains(at))removeInstruction(out,at);
        return out;
    }

    static List<String> foldSingleUseSymbolOffsets(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        // Capture the original operand: parse() normalizes case, but symbols are case-sensitive.
        Pattern symbolicBase = Pattern.compile("(?i:lda\\s+x(?:wa|bc|de|hl|ix|iy|iz))\\s*,\\s*(_[\\w.$]+?)(?:\\+(\\d+))?");
        Pattern label = Pattern.compile("^[.\\w$]+:.*$");
        boolean protectedFunction = false;
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_BEGIN)) protectedFunction = true;
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_END)) protectedFunction = false;
            if (protectedFunction) continue;
            Matcher symbol = symbolicBase.matcher(out.get(i).split(";", 2)[0].strip());
            if (!symbol.matches()) continue;
            String pointer = parsedAt(out, i).left();
            long base = symbol.group(2) == null ? 0
                : AsmOptimizer.parseAsmImmediate(symbol.group(2)).orElse(-1);
            if (base < 0 || base > 0xffffff) continue;
            int at = i + 1;
            while (at < out.size() && parsedAt(out, at).op().isEmpty()) at++;
            if (at >= out.size()) continue;
            Instruction use = parsedAt(out, at);
            if (use.op().equals("inc") && use.right().equals(pointer) && use.left().matches("[1-8]")) {
                long delta = Long.parseLong(use.left());
                if (base + delta > 0xffffff) continue;
                out.set(i, emit(out.get(i), "lda " + pointer + ", " + symbol.group(1) + "+" + (base + delta)));
                out.set(at, emit(out.get(at), "; folded symbolic base offset"));
                i--;
                continue;
            }
            if (use.op().equals("add") && use.left().equals(pointer)) {
                var immediate = AsmOptimizer.parseAsmImmediate(use.right());
                if (immediate.isPresent()) {
                    if (immediate.getAsLong() < 0 || immediate.getAsLong() > 65535
                            || base + immediate.getAsLong() > 0xffffff
                            || !flagsDeadAlongSuccessors(out, at)) continue;
                    out.set(i, emit(out.get(i), "lda " + pointer + ", " + symbol.group(1) + "+" + (base + immediate.getAsLong())));
                    out.set(at, emit(out.get(at), "; folded symbolic base offset"));
                    i--;
                    continue;
                }
                // Associative constant offset across register add:
                // `lda xhl, _sym[+base] ; add xhl, xwa ; inc/dec k, xhl` (or `add xhl, imm`)
                // -> `lda xhl, _sym+(base+delta) ; add xhl, xwa` when flags are dead.
                if (width(use.right()) == 32 && !use.right().equals(pointer)) {
                    int at2 = at + 1;
                    while (at2 < out.size() && parsedAt(out, at2).op().isEmpty()) at2++;
                    if (at2 < out.size()) {
                        Instruction use2 = parsedAt(out, at2);
                        long delta = 0;
                        boolean matched = false;
                        if ((use2.op().equals("inc") || use2.op().equals("dec"))
                                && use2.right().equals(pointer) && use2.left().matches("[1-8]")
                                && flagsDeadAlongSuccessors(out, at)) {
                            delta = Long.parseLong(use2.left()) * (use2.op().equals("inc") ? 1 : -1);
                            matched = true;
                        } else if (use2.op().equals("add") && use2.left().equals(pointer)) {
                            var imm2 = AsmOptimizer.parseAsmImmediate(use2.right());
                            if (imm2.isPresent() && imm2.getAsLong() >= 0 && imm2.getAsLong() <= 65535
                                    && flagsDeadAlongSuccessors(out, at2)) {
                                delta = imm2.getAsLong();
                                matched = true;
                            }
                        }
                        if (matched && base + delta >= 0 && base + delta <= 0xffffff) {
                            long nb = base + delta;
                            out.set(i, emit(out.get(i), "lda " + pointer + ", " + symbol.group(1) + (nb == 0 ? "" : "+" + nb)));
                            out.set(at2, emit(out.get(at2), "; folded symbolic base offset across add"));
                            i--;
                            continue;
                        }
                    }
                }
                continue;
            }
            if (!use.op().equals("ld")) continue;
            Pattern address = Pattern.compile("\\(" + pointer + "(?:\\+(\\d+))?\\)");
            Matcher relative = address.matcher(use.left());
            boolean store = relative.matches();
            if (!store) {
                relative = address.matcher(use.right());
                if (!relative.matches()) continue;
            }
            String data = store ? use.right() : use.left();
            if (!ordinaryMemoryRegister(data) || mentions(data, pointer)
                    || !lanesDeadAfterInFunction(out, at, registerBytes(pointer), new HashSet<>())) continue;
            long displacement = relative.group(1) == null ? 0
                : AsmOptimizer.parseAsmImmediate(relative.group(1)).orElse(-1);
            if (displacement < 0 || displacement + base > 0xffffff) continue;
            displacement += base;
            String memory = "(" + symbol.group(1) + (displacement == 0 ? "" : "+" + displacement) + ")";
            out.set(at, emit(out.get(at), store ? "ld " + memory + ", " + data : "ld " + data + ", " + memory));
            out.set(i, emit(out.get(i), "; folded symbolic base load/store"));
        }
        return out;
    }

    static List<String> foldImmediateMemoryStores(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Pattern memoryStore = Pattern.compile("(?i:ld)\\s+(\\([^()]+\\))\\s*,\\s*\\w+");
        boolean protectedFunction = false;
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_BEGIN)) protectedFunction = true;
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_END)) protectedFunction = false;
            if (protectedFunction) continue;
            Instruction load = parsedAt(out, i);
            Set<String> loaded = registerBytes(load.left());
            var immediate = AsmOptimizer.parseAsmImmediate(load.right());
            if (!load.op().equals("ld") || loaded.isEmpty() || immediate.isEmpty()) continue;
            int at = i + 1;
            while (at < out.size() && parsedAt(out, at).op().isEmpty()) at++;
            if (at >= out.size()) continue;
            Instruction store = parsedAt(out, at);
            Set<String> stored = registerBytes(store.right());
            Matcher memory = memoryStore.matcher(out.get(at).split(";", 2)[0].strip());
            if (!memory.matches() || stored.isEmpty() || stored.size() > 2 || !loaded.containsAll(stored)
                    || !dataflowInstruction(store, out.get(at).split(";", 2)[0].strip().toLowerCase(Locale.ROOT))
                    || !Collections.disjoint(loaded, operandBytes(store.left()))
                    || !lanesDeadAfterInFunction(out, at, loaded)) continue;
            int loadFirst = loaded.stream().mapToInt(s -> Integer.parseInt(s.substring(s.indexOf(':') + 1))).min().orElseThrow();
            int storeFirst = stored.stream().mapToInt(s -> Integer.parseInt(s.substring(s.indexOf(':') + 1))).min().orElseThrow();
            long value = (immediate.getAsLong() >>> (8 * (storeFirst - loadFirst))) & (stored.size() == 1 ? 255 : 65535);
            String literal = value == immediate.getAsLong() ? load.right() : Long.toString(value);
            out.set(at, emit(out.get(at), (stored.size() == 1 ? "ldb " : "ldw ") + memory.group(1) + ", " + literal));
            out.set(i, emit(out.get(i), "; folded immediate memory store"));
        }
        return out;
    }

    /** Keep a symbolic base for a bounded run of stores. Only flag-neutral
     * INCs are removed; a changed final pointer must be proven dead. */
    /** Forward only adjacent, equal-width stack accesses; retain the original store. */
    static List<String> foldAdjacentStackReloads(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 2; i >= 0; i--) {
            Instruction store = parsedAt(out, i), load = parsedAt(out, i + 1);
            if (!store.op().equals("ld") || !stackMemory(store.left())
                    || !load.op().equals("ld") || !load.right().equals(store.left())
                    || width(store.right()) == 0 || width(store.right()) != width(load.left())
                    || registerBytes(store.right()).isEmpty() || registerBytes(load.left()).isEmpty()) continue;
            if (load.left().equals(store.right())) removeInstruction(out, i + 1);
            else out.set(i + 1, emit(out.get(i + 1), "ld " + load.left() + ", " + store.right()));
        }
        return out;
    }

    /** Preserve access width/order and remove only a proven-dead address temporary. */
    static List<String> foldAbsolutePointerStores(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 2; i >= 0; i--) {
            Instruction seed = parsedAt(out, i), store = parsedAt(out, i + 1);
            var address = AsmOptimizer.parseAsmImmediate(seed.right());
            if (!seed.op().equals("ld") || !seed.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)")
                    || address.isEmpty() || address.getAsLong() < 0 || address.getAsLong() > 65535
                    || !store.op().equals("ld") || width(store.right()) == 0
                    || mentions(store.right(), seed.left())
                    || !(store.left().equals("(" + seed.left() + ")")
                        || store.left().equals("(" + seed.left() + "+0)"))
                    || !lanesDeadAfterInFunction(out, i + 1, registerBytes(seed.left()))) continue;
            out.set(i + 1, emit(out.get(i + 1), "ld (" + seed.right() + "), " + store.right()));
            removeInstruction(out, i);
        }
        return out;
    }

    /** Remove normalizations only when changed lanes and every affected flag are dead. */
    static List<String> eliminateDeadByteMasks(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 1; i >= 0; i--) {
            Instruction mask = parsedAt(out, i);
            var value = AsmOptimizer.parseAsmImmediate(mask.right());
            if (!mask.op().equals("and") || !mask.left().matches("wa|bc|de|hl") || value.isEmpty()) continue;
            boolean lowUnchanged = value.getAsLong() == 255;
            if (value.getAsLong() == 1 && i > 0) {
                Instruction previous = parsedAt(out, i - 1);
                lowUnchanged = previous.op().equals("scc") && previous.right().equals(lowByte(mask.left()));
            }
            if (!lowUnchanged || !lanesDeadAfterInFunction(out, i,
                    registerBytes(mask.left().substring(0, 1)))
                    || !AsmOptimizer.flagsDeadAfterInstruction(out, i)) continue;
            removeInstruction(out, i);
        }
        return out;
    }

    /** Late width/bit selection. No memory access is widened or reordered. */
    static List<String> selectTier2Instructions(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        boolean protectedFn = false;
        for (int i = out.size() - 1; i >= 0; i--) {
            String raw = out.get(i);
            if (raw.startsWith(AsmOptimizer.PROTECTED_END)) protectedFn = true;
            if (raw.startsWith(AsmOptimizer.PROTECTED_BEGIN)) { protectedFn = false; continue; }
            Instruction n = parsedAt(out, i);
            String reg = n.left();
            var imm = AsmOptimizer.parseAsmImmediate(n.right());
            if (n.op().equals("and") && imm.isPresent()
                    && (flagsDeadAlongSuccessors(out, i) || (!protectedFn && saveFlagsKilledBeforeReadFull(out, i + 1)))) {
                long mask = imm.getAsLong();
                if (mask == 255 && reg.matches("wa|bc|de|hl|ix|iy|iz")) {
                    out.set(i, emit(out.get(i), "extz " + reg));
                    continue;
                }
                if (mask == 65535 && reg.matches("x(?:wa|bc|de|hl|ix|iy|iz)")) {
                    out.set(i, emit(out.get(i), "extz " + reg));
                    continue;
                }
            }
            if (n.op().matches("or|xor") && reg.matches("x?(?:wa|bc|de|hl)")
                    && imm.isPresent() && imm.getAsLong() >= 0 && imm.getAsLong() <= 255
                    && flagsDeadAlongSuccessors(out, i)) {
                String word = reg.startsWith("x") ? reg.substring(1) : reg;
                out.set(i, emit(out.get(i), n.op() + " " + lowByte(word) + ", " + n.right()));
            }
            if (n.op().equals("and") && reg.equals("a")
                    && imm.isPresent() && imm.getAsLong() > 0 && imm.getAsLong() <= 128
                    && Long.bitCount(imm.getAsLong()) == 1) {
                int prev = i - 1;
                while (prev >= 0 && parsedAt(out, prev).op().isEmpty()) prev--;
                int next = i + 1;
                while (next < out.size() && parsedAt(out, next).op().isEmpty()) next++;
                if (prev >= 0 && next < out.size()) {
                    Instruction load = parsedAt(out, prev);
                    Instruction branch = parsedAt(out, next);
                    if (load.op().equals("ld") && load.left().equals("a")
                            && registerBytes(load.right()).size() == 1 && !load.right().equals("a")
                            && !isIndexByteReg(load.right())
                            && branch.op().matches("jr|jrl|jp") && branch.left().matches("z|nz|Z|NZ")
                            && AsmOptimizer.flagsDeadOnBranchSuccessors(out, next, branch.right())
                            && lanesDeadAfterInFunction(out, next, registerBytes("a"))) {
                        out.set(i, emit(out.get(i), "bit " + Long.numberOfTrailingZeros(imm.getAsLong())
                            + ", " + load.right()));
                        removeInstruction(out, prev);
                        i = prev;
                        continue;
                    }
                }
            }
            // Destructive AND -> non-destructive BIT only when the AND result is dead.
            if (n.op().equals("and") && reg.matches("x?(?:wa|bc|de|hl)")
                    && imm.isPresent() && imm.getAsLong() > 0 && imm.getAsLong() <= 128
                    && Long.bitCount(imm.getAsLong()) == 1 && i + 1 < out.size()) {
                Instruction branch = parsedAt(out, i + 1);
                if (branch.op().matches("jr|jrl|jp") && branch.left().matches("z|nz|Z|NZ")
                        && AsmOptimizer.flagsDeadOnBranchSuccessors(out, i + 1, branch.right())
                        && lanesDeadAfterInFunction(out, i + 1, registerBytes(reg))) {
                    String word = reg.startsWith("x") ? reg.substring(1) : reg;
                    out.set(i, emit(out.get(i), "bit " + Long.numberOfTrailingZeros(imm.getAsLong())
                        + ", " + lowByte(word)));
                }
            }
        }
        for (int i = out.size() - 2; i >= 0; i--) {
            Instruction shift = parsedAt(out, i), alu = parsedAt(out, i + 1);
            String temp = shift.right();
            long count = AsmOptimizer.parseAsmImmediate(shift.left()).orElse(-1);
            // Half-width sign/zero extension via shift pair:
            //   sla 16, xR ; sra/srl 16, xR -> exts/extz xR
            //   sla 8, R   ; sra/srl 8, R   -> exts/extz R
            if (shift.op().matches("sla|sll") && alu.op().matches("sra|srl")
                    && alu.right().equals(temp)
                    && AsmOptimizer.parseAsmImmediate(alu.left()).orElse(-1) == count
                    && ((count == 16 && temp.matches("x(?:wa|bc|de|hl|ix|iy|iz)"))
                        || (count == 8 && temp.matches("wa|bc|de|hl|ix|iy|iz")))
                    && flagsDeadAlongSuccessors(out, i + 1)) {
                out.set(i, emit(out.get(i), (alu.op().equals("sra") ? "exts " : "extz ") + temp));
                removeInstruction(out, i + 1);
                continue;
            }
            // (v >>> k) << k clears exactly the low k bits (all widths).
            if (shift.op().equals("srl") && alu.op().matches("sla|sll")
                    && alu.right().equals(temp) && width(temp) > 0 && width(temp) <= 16 && count >= 1 && count <= 16
                    && AsmOptimizer.parseAsmImmediate(alu.left()).orElse(-1) == count
                    && flagsDeadAlongSuccessors(out, i + 1)) {
                long mask = ((1L << width(temp)) - 1) & ~((1L << count) - 1);
                out.set(i, emit(out.get(i), "and " + temp + ", " + Ir2Tlcs900.fmtImm(mask)));
                removeInstruction(out, i + 1);
                continue;
            }
        }
        // A zero-extended byte shifted by <=8 fits a word. Upper lanes must be dead.
        for (int i = out.size() - 3; i >= 0; i--) {
            Instruction byteExtend = parsedAt(out, i), wordExtend = parsedAt(out, i + 1), shift = parsedAt(out, i + 2);
            String word = byteExtend.left();
            long count = AsmOptimizer.parseAsmImmediate(shift.left()).orElse(-1);
            if (!byteExtend.op().equals("extz") || !word.matches("wa|bc|de|hl")
                    || !wordExtend.equals(new Instruction("extz", "x" + word, ""))
                    || !shift.op().matches("sla|sll") || !shift.right().equals("x" + word)
                    || count < 1 || count > 8 || !flagsDeadAlongSuccessors(out, i + 2)) continue;
            var upper = new HashSet<>(registerBytes("x" + word));
            upper.removeAll(registerBytes(word));
            if (!lanesDeadAfterInFunction(out, i + 2, upper)) continue;
            out.set(i + 2, emit(out.get(i + 2), shift.op() + " " + shift.left() + ", " + word));
            removeInstruction(out, i + 1);
        }
        // Byte right shifts after explicit high-byte clear; preserve upper dword lanes.
        for (int i = out.size() - 3; i >= 0; i--) {
            Instruction clear = parsedAt(out, i), load = parsedAt(out, i + 1), shift = parsedAt(out, i + 2);
            String word = shift.right();
            long count = AsmOptimizer.parseAsmImmediate(shift.left()).orElse(-1);
            if (!word.matches("wa|bc|de|hl") || !shift.op().equals("srl") || count < 1 || count > 7
                    || !load.op().equals("ld") || !load.left().equals(lowByte(word))
                    || !clear.op().equals("xor") || !clear.left().equals(word.substring(0, 1))
                    || !clear.right().equals(clear.left()) || mentions(load.right(), clear.left())
                    || !flagsDeadAlongSuccessors(out, i + 2)
                    || !lanesDeadAfterInFunction(out, i + 2, registerBytes(clear.left()))) continue;
            out.set(i + 2, emit(out.get(i + 2), "srl " + shift.left() + ", " + lowByte(word)));
            removeInstruction(out, i);
        }
        return out;
    }

    static List<String> foldSymbolBaseStores(List<String> lines) {
        var out=workingCopy(lines);
        if(!lines.contains(BANK_ZERO_ABI)
                ||!Boolean.parseBoolean(System.getProperty("ngpc.symbolBaseStores","true")))return out;
        for(int i=out.size()-1;i>=0;i--) {
            Instruction seed=parsedAt(out, i);String pointer=seed.left(),symbol=seed.right();
            if(!seed.op().equals("lda")||!pointer.matches("x(?:wa|bc|de|hl|ix|iy|iz)")
                    ||!symbol.matches("_[\\w.$]+"))continue;
            // LDA is flag-neutral and performs no memory access. Hoist it over
            // the immediately preceding store to the same symbol, but never
            // when its destination supplies any of the stored value's lanes.
            int previous=i-1;
            while(previous>=0&&parsedAt(out, previous).op().isEmpty())previous--;
            if(previous>=0) {
                Instruction store=parsedAt(out, previous);
                if(store.op().equals("ld")&&store.left().equals("("+symbol+")")
                        &&width(store.right())>0&&!mentions(store.right(),pointer)) {
                    String original=out.get(previous);
                    out.set(previous,out.get(i));
                    out.set(i,emit(original,"ld ("+pointer+"+0), "+store.right()));
                }
            }
            int offset=0,last=i;boolean changedPointer=false;
            var changes=new HashMap<Integer,String>();var removed=new HashSet<Integer>();
            for(int j=i+1;j<out.size()&&j<i+32;j++) {
                Instruction n=parsedAt(out, j);if(n.op().isEmpty())continue;
                if(n.equals(seed)) { offset=0;changedPointer=true;removed.add(j);last=j;continue; }
                if(n.op().equals("inc")&&n.right().equals(pointer)&&n.left().matches("[1-8]")) {
                    offset+=Integer.parseInt(n.left());changedPointer=true;removed.add(j);last=j;continue;
                }
                // Never touch read-only/volatile semantics: preserve each store
                // as one LD of exactly the original width and in original order.
                if(!n.op().equals("ld")||width(n.right())==0||mentions(n.right(),pointer))break;
                var relative=Pattern.compile("\\("+Pattern.quote(pointer)+"(?:\\+(\\d+))?\\)").matcher(n.left());
                if(relative.matches()) {
                    int displacement=offset+(relative.group(1)==null?0:Integer.parseInt(relative.group(1)));
                    if(displacement>127)break;
                    changes.put(j,"ld ("+pointer+"+"+displacement+"), "+n.right());last=j;continue;
                }
                if(n.left().equals("("+symbol+")")) {
                    changes.put(j,"ld ("+pointer+"+0), "+n.right());last=j;continue;
                }
                break;
            }
            if(changes.isEmpty()||changedPointer&&!lanesDeadAfterInFunction(out,last,registerBytes(pointer)))continue;
            for(var e:changes.entrySet())out.set(e.getKey(),emit(out.get(e.getKey()),e.getValue()));
            for(int at:removed)out.set(at,"\t; folded symbolic base update");
        }
        return out;
    }

    static List<String> foldPushImmediates(List<String> lines) {
        List<String> out = workingCopy(lines);
        for (int i = 0; i + 1 < out.size(); i++) {
            Instruction load = parsedAt(out, i), push = parsedAt(out, i + 1);
            OptionalLong immediate = AsmOptimizer.parseAsmImmediate(load.right());
            if (!load.op().equals("ld") || width(load.left()) != 16 || immediate.isEmpty()
                    || immediate.getAsLong() < 0 || immediate.getAsLong() > 65535
                    || !push.equals(new Instruction("push", load.left(), ""))) continue;
            // The emitted ABI explicitly treats WA as scratch at a call; this
            // exception must not be applied to arbitrary callee-save registers.
            int next = i + 2;
            while (next < out.size() && parsedAt(out, next).op().isEmpty()) next++;
            boolean abiScratch = load.left().equals("wa") && next < out.size()
                && parsedAt(out, next).op().matches("call|calr");
            if (!abiScratch && !deadAfter(out, i + 1, load.left())) continue;
            out.set(i + 1, emit(out.get(i + 1), "pushw " + load.right()));
            removeInstruction(out, i);
            i--;
        }
        return out;
    }

    static List<String> foldPushRegistersAndStack(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i + 1 < out.size(); i++) {
            Instruction load = parsedAt(out, i), push = parsedAt(out, i + 1);
            if (!load.op().equals("ld") || !push.equals(new Instruction("push", load.left(), ""))) continue;
            String dst = load.left(), src = load.right();
            String replacement = null;
            int srcBytes = registerBytes(src).size();
            if (dst.equals("wa") && srcBytes == 2 && !src.equals("wa")) {
                replacement = "push " + src;
            } else if (dst.equals("xwa") && srcBytes == 4 && !src.equals("xwa") && !src.equals("xsp")) {
                replacement = "push " + src;
            } else if (dst.equals("wa") && stackMemory(src)) {
                replacement = "pushw " + src;
            }
            if (replacement == null) continue;
            boolean dead = false;
            if (dst.equals("wa") || dst.equals("xwa")) {
                int next = i + 2;
                while (next < out.size()) {
                    Instruction n = parsedAt(out, next);
                    if (n.op().isEmpty()) { next++; continue; }
                    if (n.op().equals("call") || n.op().equals("calr")) { dead = true; break; }
                    if (n.op().equals("ld") && registerBytes(n.left()).containsAll(registerBytes(dst)) && !mentions(n.right(), dst)) { dead = true; break; }
                    if ((n.op().equals("push") || n.op().equals("pushw")) && !mentions(n.left(), dst)) { next++; continue; }
                    break;
                }
            }
            if (!dead) dead = deadAfter(out, i + 1, dst) || lanesDeadAfterInFunction(out, i + 1, registerBytes(dst));
            if (!dead) continue;
            out.set(i + 1, emit(out.get(i + 1), replacement));
            removeInstruction(out, i);
            i--;
        }
        return out;
    }

    static List<String> foldCommutativeAluIntoReg(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i + 1 < out.size(); i++) {
            Instruction a = parsedAt(out, i);
            if (a.op().isEmpty()) continue;
            // Form 1 (3->1) and Form 3 (3->2): ld wa, <mem> ; <comm-alu> wa, R ; ld R|<dstMem>, wa
            if (a.op().equals("ld") && a.left().equals("wa") && a.right().startsWith("(") && a.right().endsWith(")")) {
                int j = i + 1;
                while (j < out.size() && parsedAt(out, j).op().isEmpty()) j++;
                if (j >= out.size()) continue;
                Instruction b = parsedAt(out, j);
                if ((b.op().equals("add") || b.op().equals("and") || b.op().equals("or") || b.op().equals("xor"))
                        && b.left().equals("wa") && width(b.right()) == 16 && !b.right().equals("wa")) {
                    String reg = b.right();
                    int k = j + 1;
                    while (k < out.size() && parsedAt(out, k).op().isEmpty()) k++;
                    if (k < out.size()) {
                        Instruction c = parsedAt(out, k);
                        if (c.op().equals("ld") && c.left().equals(reg) && c.right().equals("wa")
                                && lanesDeadAfterInFunction(out, k, registerBytes("wa"))) {
                            String rawMem = out.get(i).split(";", 2)[0];
                            rawMem = rawMem.substring(rawMem.indexOf(',') + 1).strip();
                            out.set(k, emit(out.get(k), b.op() + " " + reg + ", " + rawMem));
                            removeInstruction(out, j);
                            removeInstruction(out, i);
                            i--;
                            continue;
                        }
                        if (c.op().equals("ld") && c.left().startsWith("(") && c.left().endsWith(")")
                                && c.right().equals("wa") && !mentions(c.left(), reg)
                                && lanesDeadAfterInFunction(out, k, registerBytes("wa"))
                                && lanesDeadAfterInFunction(out, k, registerBytes(reg))) {
                            String rawMem = out.get(i).split(";", 2)[0];
                            rawMem = rawMem.substring(rawMem.indexOf(',') + 1).strip();
                            String rawDst = out.get(k).split(";", 2)[0].strip();
                            rawDst = rawDst.substring(rawDst.indexOf(' ') + 1, rawDst.indexOf(',')).strip();
                            out.set(j, emit(out.get(j), b.op() + " " + reg + ", " + rawMem));
                            out.set(k, emit(out.get(k), "ld " + rawDst + ", " + reg));
                            removeInstruction(out, i);
                            i--;
                            continue;
                        }
                    }
                }
            }
            // Form 2 (2->1): <comm-alu> wa/xwa, R ; ld R, wa/xwa  ->  <comm-alu> R, wa/xwa
            if ((a.op().equals("add") || a.op().equals("and") || a.op().equals("or") || a.op().equals("xor"))
                    && (a.left().equals("wa") || a.left().equals("xwa"))) {
                String acc = a.left(), reg = a.right();
                int w = width(acc);
                if (width(reg) == w && !reg.equals(acc)) {
                    int j = i + 1;
                    while (j < out.size() && parsedAt(out, j).op().isEmpty()) j++;
                    if (j < out.size()) {
                        Instruction b = parsedAt(out, j);
                        if (b.op().equals("ld") && b.left().equals(reg) && b.right().equals(acc)
                                && lanesDeadAfterInFunction(out, j, registerBytes(acc))) {
                            out.set(j, emit(out.get(j), a.op() + " " + reg + ", " + acc));
                            removeInstruction(out, i);
                            i--;
                        }
                    }
                }
            }
        }
        return out;
    }

    static List<String> eliminateByteMasksBeforeExtend(List<String> lines) {
        List<String> out = new ArrayList<>();
        Pattern label = Pattern.compile("^[.\\w].*:.*$");
        for (int i = 0; i < lines.size(); i++) {
            Instruction mask = parsedAt(lines, i);
            OptionalLong value = AsmOptimizer.parseAsmImmediate(mask.right());
            if (i + 1 < lines.size() && mask.op().equals("and") && mask.left().matches("wa|bc|de|hl")
                    && value.isPresent() && value.getAsLong() == 255
                    && parsedAt(lines, i + 1).equals(new Instruction("extz", mask.left(), ""))) {
                int last = i + 1;
                if (i + 2 < lines.size() && parsedAt(lines, i + 2).equals(new Instruction("extz", "x" + mask.left(), ""))) last++;
                if (AsmOptimizer.flagsAreDeadAfterLine(lines, last, label)) {
                    int c = lines.get(i).indexOf(';');
                    if (c >= 0) out.add("\t" + lines.get(i).substring(c));
                    continue;
                }
            }
            out.add(lines.get(i));
        }
        return out;
    }

    /** Earlier byte-normalization masks die at the next normalization if only
     * the low byte is touched meanwhile. Keep any mask whose flags are read;
     * EXTZ itself does not overwrite flags. No game or fixed register names.
     */
    static List<String> simplifyByteMaskChains(List<String> lines) {
        List<String> out = workingCopy(lines);
        for (int i = 0; i < out.size(); i++) {
            Instruction first = parsedAt(out, i);
            OptionalLong value = AsmOptimizer.parseAsmImmediate(first.right());
            String word = first.left();
            if (!first.op().equals("and") || !word.matches("wa|bc|de|hl")
                    || value.isEmpty() || value.getAsLong() != 255) continue;
            String low = lowByte(word);
            boolean flagsOverwritten = false;
            for (int j = i + 1; j < out.size(); j++) {
                Instruction next = parsedAt(out, j);
                if (next.op().isEmpty()) continue;
                OptionalLong immediate = AsmOptimizer.parseAsmImmediate(next.right());
                boolean laterMask = next.op().equals("and")
                    && (next.left().equals(word) || next.left().equals("x" + word))
                    && immediate.isPresent() && immediate.getAsLong() >= 0 && immediate.getAsLong() <= 255;
                boolean extend = next.equals(new Instruction("extz", word, ""));
                if (laterMask || extend) {
                    if (laterMask || flagsOverwritten) {
                        removeInstruction(out, i);
                        i--;
                    }
                    break;
                }
                // Logical byte operations neither read nor write the high byte,
                // and completely overwrite the earlier logical mask's flags.
                if (next.op().matches("and|or|xor") && next.left().equals(low)
                        && immediate.isPresent() && immediate.getAsLong() >= 0 && immediate.getAsLong() <= 255) {
                    flagsOverwritten = true;
                    continue;
                }
                if (next.op().equals("nop")) continue;
                if (next.op().equals("ld") && next.left().equals(low)
                        && (immediate.isPresent() || width(next.right()) == 8)
                        && !next.right().equals(word.substring(0, 1))) continue;
                // Reads of the word/high byte, addresses through its wide alias,
                // flag consumers, labels, calls and unknown operations all stop.
                break;
            }
        }
        // AND word,low8 already clears the high byte. EXTZ word is now a no-op
        // irrespective of flag liveness: keep the AND and its exact flags.
        for (int i = 0; i < out.size(); i++) {
            Instruction mask = parsedAt(out, i);
            OptionalLong value = AsmOptimizer.parseAsmImmediate(mask.right());
            if (!mask.op().equals("and") || !mask.left().matches("wa|bc|de|hl")
                    || value.isEmpty() || value.getAsLong() < 0 || value.getAsLong() > 255) continue;
            int j = i + 1;
            while (j < out.size() && parsedAt(out, j).op().isEmpty()) j++;
            if (j < out.size() && parsedAt(out, j).equals(new Instruction("extz", mask.left(), ""))) removeInstruction(out, j);
        }
        return out;
    }

    private static String lowByte(String word) {
        return switch (word) { case "wa" -> "a"; case "bc" -> "c"; case "de" -> "e"; default -> "l"; };
    }

    /** ((value & before) >>> count) & after ==
     *  (value >>> count) & ((before >>> count) & after).
     * The final AND retains exactly the original result and logical flags.
     * Only adjacent instructions qualify: the intermediate value/flags cannot
     * be observed, and SRL never consumes the incoming carry. */
    static List<String> foldMasksThroughLogicalShifts(List<String> lines) {
        List<String> out = workingCopy(lines);
        for (int i = out.size() - 3; i >= 0; i--) {
            Instruction before = parsedAt(out, i), shift = parsedAt(out, i + 1);
            Instruction after = parsedAt(out, i + 2);
            int bits = width(before.left());
            OptionalLong first = AsmOptimizer.parseAsmImmediate(before.right());
            OptionalLong last = AsmOptimizer.parseAsmImmediate(after.right());
            OptionalLong count = AsmOptimizer.parseAsmImmediate(shift.left());
            if (!before.op().equals("and") || bits == 0 || !shift.op().equals("srl")
                    || !shift.right().equals(before.left()) || !after.op().equals("and")
                    || !after.left().equals(before.left()) || first.isEmpty() || last.isEmpty()
                    || count.isEmpty() || count.getAsLong() < 1 || count.getAsLong() > 16) continue;
            long mask = (1L << bits) - 1;
            long combined = ((first.getAsLong() & mask) >>> (int) count.getAsLong())
                & last.getAsLong() & mask;
            out.set(i + 2, emit(out.get(i + 2), "and " + after.left() + ", " + Ir2Tlcs900.fmtImm(combined)));
            removeInstruction(out, i);
        }
        return out;
    }

    /** (x >>> right) << left, truncated to register width, is equivalent to
     * (x & mask) << (left-right) when left > right. The mask clears both
     * discarded low bits and high bits shifted beyond the register width.
     * No input range assumption is required; flags must be overwritten.
     * Experimental only: MODE7 benchmarks showed a slowdown with the 32-bit
     * immediate mask, so this rewrite is NOT in the production pass list. */
    static List<String> experimentalFoldLogicalRightLeftShifts(List<String> lines) {
        List<String> out = workingCopy(lines);
        for (int i = 0; i + 1 < out.size(); i++) {
            Instruction right = parsedAt(out, i), left = parsedAt(out, i + 1);
            int bits = width(right.right());
            OptionalLong r = AsmOptimizer.parseAsmImmediate(right.left());
            OptionalLong l = AsmOptimizer.parseAsmImmediate(left.left());
            if (!right.op().equals("srl") || !left.op().equals("sla")
                    || bits == 0 || !left.right().equals(right.right())
                    || r.isEmpty() || l.isEmpty() || r.getAsLong() < 1
                    || l.getAsLong() > 16 || l.getAsLong() >= bits
                    || l.getAsLong() <= r.getAsLong()
                    || !flagsOverwrittenImmediately(out, i + 1)) continue;
            int delta = (int) (l.getAsLong() - r.getAsLong());
            long mask = (((1L << bits) - 1) >>> delta) & (-1L << (int) r.getAsLong());
            out.set(i, emit(out.get(i), "and " + right.right() + ", " + Ir2Tlcs900.fmtImm(mask)));
            out.set(i + 1, emit(out.get(i + 1), "sla " + delta + ", " + right.right()));
        }
        return out;
    }

    private static boolean flagsOverwrittenImmediately(List<String> lines, int last) {
        for (int i = last + 1; i < lines.size(); i++) {
            Instruction n = parsedAt(lines, i);
            if (n.op().isEmpty()) continue;
            // Do not traverse labels, calls or status/bank changes. An adjacent
            // ordinary ALU operation overwrites all flags changed by the pair.
            return n.op().matches("add|sub|cp|and|or|xor") && width(n.left()) != 0
                && (width(n.right()) == width(n.left())
                    || AsmOptimizer.parseAsmImmediate(n.right()).isPresent()
                    || !registerBytes(n.right()).isEmpty())
                && !n.right().matches(".*\\b(?:sr|f|rfp)\\b.*");
        }
        return false;
    }

    /** Shift a proven zero-extended byte in its low lane. Keep the high-byte
     * clear and the load unchanged, including any address dependence; discard the
     * redundant final mask only when its flags are subsequently overwritten. */
    static List<String> narrowZeroExtendedByteShifts(List<String> lines) {
        List<String> out = workingCopy(lines);
        for (int i = out.size() - 4; i >= 0; i--) {
            Instruction clear = parsedAt(out, i), load = parsedAt(out, i + 1);
            Instruction shift = parsedAt(out, i + 2), mask = parsedAt(out, i + 3);
            String word = clear.left();
            boolean zero = clear.op().equals("ld") && word.matches("wa|bc|de|hl")
                && AsmOptimizer.parseAsmImmediate(clear.right()).orElse(-1) == 0;
            if (!zero && clear.op().equals("xor") && clear.left().equals(clear.right())
                    && clear.left().matches("w|b|d|h")) {
                word = switch (clear.left()) { case "w" -> "wa"; case "b" -> "bc"; case "d" -> "de"; default -> "hl"; };
                zero = true;
            }
            OptionalLong count = AsmOptimizer.parseAsmImmediate(shift.left());
            if (!zero || !load.op().equals("ld") || !load.left().equals(lowByte(word))
                    || !shift.op().equals("srl") || !shift.right().equals(word)
                    || count.isEmpty() || count.getAsLong() < 1 || count.getAsLong() > 8
                    || !mask.op().equals("and") || !mask.left().equals(word)
                    || AsmOptimizer.parseAsmImmediate(mask.right()).orElse(-1) != 255
                    || !byteShiftMaskFlagsDead(out, i + 3)) continue;
            out.set(i + 2, emit(out.get(i + 2), "srl " + count.getAsLong() + ", " + lowByte(word)));
            removeInstruction(out, i + 3);
        }
        return out;
    }

    /** Select a high-byte load for (zext byte) << 8. Read the source at
     * exactly the original position and keep the upper dword unchanged.
     * Start with ordinary disjoint byte registers, byte immediates and
     * fixed stack operands: no pointer/MMIO access or register-bank assumptions.
     * LD does not reproduce shift flags, so require a later flag overwrite.
     */
    static List<String> foldByteLoadsToHighLanes(List<String> lines) {
        List<String> out = workingCopy(lines);
        Pattern label = Pattern.compile("^[.\\w].*:.*$");
        for (int i = out.size() - 3; i >= 0; i--) {
            Instruction load = parsedAt(out, i), extend = parsedAt(out, i + 1), shift = parsedAt(out, i + 2);
            String word = extend.left();
            if (!word.matches("wa|bc|de|hl") || !load.op().equals("ld")
                    || !load.left().equals(lowByte(word)) || !extend.op().equals("extz")
                    || !extend.right().isEmpty() || !shift.op().equals("sla") || !shift.right().equals(word)
                    || AsmOptimizer.parseAsmImmediate(shift.left()).orElse(-1) != 8) continue;
            String source = load.right();
            OptionalLong immediate = AsmOptimizer.parseAsmImmediate(source);
            boolean safeSource = stackMemory(source)
                || (width(source) == 8 && !aliases(word).contains(source))
                || (immediate.isPresent() && immediate.getAsLong() >= 0 && immediate.getAsLong() <= 255);
            if (!safeSource || !AsmOptimizer.flagsAreDeadAfterLine(out, i + 2, label)) continue;
            out.set(i, emit(out.get(i), "ld " + word.substring(0, 1) + ", " + source));
            out.set(i + 1, emit(out.get(i + 1), "ld " + lowByte(word) + ", 0"));
            removeInstruction(out, i + 2);
        }
        // Little-endian 16-bit stack read shifted left by 8 discards the high byte:
        // LD pair, (xsp+N) ; SLA 8, pair -> LD high, (xsp+N) ; LD low, 0.
        for (int i = out.size() - 2; i >= 0; i--) {
            Instruction load = parsedAt(out, i), shift = parsedAt(out, i + 1);
            String word = load.left();
            if (!word.matches("wa|bc|de|hl") || !load.op().equals("ld")
                    || !stackMemory(load.right())
                    || !shift.op().equals("sla") || !shift.right().equals(word)
                    || AsmOptimizer.parseAsmImmediate(shift.left()).orElse(-1) != 8) continue;
            if (!AsmOptimizer.flagsAreDeadAfterLine(out, i + 1, label)) continue;
            out.set(i, emit(out.get(i), "ld " + word.substring(0, 1) + ", " + load.right()));
            out.set(i + 1, emit(out.get(i + 1), "ld " + lowByte(word) + ", 0"));
        }
        return out;
    }

    /** LD high,byte; LD low,0; OR pair,word -> LD pair,word; OR high,byte.
     * Direct stack reads only; retain all word bits and require dead flags. */
    static List<String> foldHighByteWordOr(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 3; i >= 0; i--) {
            Instruction high = parsedAt(out, i), zero = parsedAt(out, i + 1), combine = parsedAt(out, i + 2);
            String pair = combine.left();
            if (!pair.matches("wa|bc|de|hl") || !combine.op().equals("or")
                    || !high.op().equals("ld") || !high.left().equals(pair.substring(0, 1))
                    || !zero.equals(new Instruction("ld", pair.substring(1), "0"))
                    || !stackMemory(high.right()) || !stackMemory(combine.right())
                    || !(flagsDeadAlongSuccessors(out, i + 2)
                        || neutralTailFlagsDeadAtCallers(out, i + 2))) continue;
            String targetPair = pair;
            int copyIdx = nextNonBlankInBlock(out, i + 2);
            if (copyIdx >= 0) {
                Instruction copy = parsedAt(out, copyIdx);
                if (copy.op().equals("ld") && copy.right().equals(pair)
                        && copy.left().matches("wa|bc|de|hl") && !copy.left().equals(pair)
                        && lanesDeadAfterInFunction(out, copyIdx, registerBytes(pair))) {
                    targetPair = copy.left();
                    removeInstruction(out, copyIdx);
                }
            }
            out.set(i, emit(out.get(i), "ld " + targetPair + ", " + combine.right()));
            out.set(i + 2, emit(out.get(i + 2), "or " + targetPair.substring(0, 1) + ", " + high.right()));
            removeInstruction(out, i + 1);
        }
        return out;
    }

    /** A local flag proof may end at a flag-neutral leaf return. Only explicit
     * direct callers which kill those flags allow a word-to-byte OR rewrite.
     * Do not infer a flags convention from a void return or skip partial writers. */
    private static boolean neutralTailFlagsDeadAtCallers(List<String> lines, int last) {
        int start = last;
        while (start >= 0 && !parsedAt(lines, start).op().matches("_[\\w.$]+:")) start--;
        if (start < 0) return false;
        for (int i=last+1;i<lines.size();i++) {
            String core = lines.get(i).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
            Instruction n = parsedAt(lines, i);
            if (core.isEmpty() || (core.startsWith(".") && core.endsWith(":"))) continue;
            if (n.equals(new Instruction("ret", "", "")))
                return returnFlagsDeadAtCallers(lines,parsedAt(lines, start).op().replaceFirst(":$",""),true);
            if (!dataflowInstruction(n,core) || !n.op().matches("ld|pop|nop")) return false;
        }
        return false;
    }

    /** Retain the high byte across a low-byte load instead of clearing it
     * and OR-reloading a private spill. Keep the spill store unchanged: its
     * value may have other readers. Only the redundant private read disappears.
     */
    static List<String> foldPackedByteStackOr(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        boolean improved = Boolean.parseBoolean(System.getProperty("ngpc.packedByteCleanup", "true"));
        Pattern label = Pattern.compile("^[.\\w].*:.*$");
        for (int i = out.size() - 7; i >= 0; i--) {
            Instruction high = parsedAt(out, i), zero = parsedAt(out, i + 1), store = parsedAt(out, i + 2);
            Instruction low = parsedAt(out, i + 3), extend = parsedAt(out, i + 4), combine = parsedAt(out, i + 5);
            String word = store.right();
            if (!word.matches("wa|bc|de|hl") || !high.op().equals("ld") || !high.left().equals(word.substring(0, 1))
                    || !zero.equals(new Instruction("ld", lowByte(word), "0"))
                    || !store.op().equals("ld") || !stackMemory(store.left())
                    || !low.op().equals("ld") || !low.left().equals(lowByte(word))
                    || !(stackMemory(low.right()) || (width(low.right()) == 8 && !aliases(word).contains(low.right()))
                        || (AsmOptimizer.parseAsmImmediate(low.right()).orElse(-1) >= 0
                            && AsmOptimizer.parseAsmImmediate(low.right()).orElse(-1) <= 255))
                    || !extend.equals(new Instruction("extz", word, ""))
                    || !combine.equals(new Instruction("or", word, store.left()))
                    || !privateFixedFrameCell(out, i, store.left(), 2)
                    || !(improved ? flagsDeadAlongSuccessors(out, i + 5)
                        : AsmOptimizer.flagsAreDeadAfterLine(out, i + 5, label))) continue;
            removeInstruction(out, i + 5);
            removeInstruction(out, i + 4);
        }
        return out;
    }

    private static boolean isPushPopCallSwi(String op) {
        return op.equals("push") || op.equals("pushw") || op.equals("pop")
            || op.equals("call") || op.equals("calr") || op.equals("swi");
    }

    private static boolean privateFixedFrameCell(List<String> lines, int position, String cell, int bytes) {
        if (!frameAddressUnescaped(lines, position)) return false;
        int offset = Integer.parseInt(cell.substring(5, cell.length() - 1));
        if (lines instanceof TrackedLines tl) {
            ModuleCache cache = tl.cache();
            int fi = cache.funcIndexOf(position);
            if (fi < 0) return false;
            FuncMeta meta = cache.meta(fi);
            if (!meta.fixedFrameComputed) {
                int frame = -1, framePos = -1, invalidAt = meta.end;
                for (int j = meta.start + 1; j < meta.end; j++) {
                    Instruction n = meta.parsed(tl, j);
                    if (n.op().equals("add") && n.left().equals("xsp")) {
                        long amount = AsmOptimizer.parseAsmImmediate(n.right()).orElse(0);
                        if (frame >= 0 || amount >= 0 || amount < -32767) { invalidAt = j; break; }
                        frame = (int)-amount;
                        framePos = j;
                    } else if (isPushPopCallSwi(n.op()) && frame >= 0) { invalidAt = j; break; }
                    else if (n.left().equals("xsp") || n.right().equals("xsp")) { invalidAt = j; break; }
                }
                meta.fixedFrameSize = frame;
                meta.fixedFramePos = framePos;
                meta.fixedFrameInvalidAt = invalidAt;
                meta.fixedFrameComputed = true;
            }
            return meta.fixedFramePos >= 0 && position > meta.fixedFramePos
                && position <= meta.fixedFrameInvalidAt
                && meta.fixedFrameSize >= bytes && offset <= meta.fixedFrameSize - bytes;
        }
        int start = position;
        while (start >= 0 && !isGlobalLabelRaw(lines.get(start))) start--;
        if (start < 0) return false;
        int frame = -1;
        for (int j = start + 1; j < position; j++) {
            Instruction n = parsedAt(lines, j);
            if (n.op().equals("add") && n.left().equals("xsp")) {
                long amount = AsmOptimizer.parseAsmImmediate(n.right()).orElse(0);
                if (frame >= 0 || amount >= 0 || amount < -32767) return false;
                frame = (int)-amount;
            } else if (isPushPopCallSwi(n.op()) && frame >= 0) return false;
            else if (n.left().equals("xsp") || n.right().equals("xsp")) return false;
        }
        return frame >= bytes && offset <= frame - bytes;
    }

    private static boolean byteShiftMaskFlagsDead(List<String> lines, int last) {
        if (flagsDeadAlongSuccessors(lines, last)) return true;
        // Argument marshalling does not read flags. Keep this extension local
        // to the byte-shift proof; PUSH/POP SR, bank changes and calls block it.
        for (int i = last + 1; i < lines.size(); i++) {
            String core = coreLower(lines.get(i));
            Instruction n = parseCore(core);
            if ((core.indexOf('f') >= 0 || core.indexOf('s') >= 0) && PATTERN_SR_RFP_F.matcher(core).find()) return false;
            if (n.op().isEmpty() || n.op().equals("ld") || n.op().equals("lda") || n.op().equals("extz") || n.op().equals("nop")) continue;
            if ((n.op().equals("push") || n.op().equals("pop")) && !registerBytes(n.left()).isEmpty()) continue;
            if (n.op().equals("pushw") && AsmOptimizer.parseAsmImmediate(n.left()).isPresent()) continue;
            return flagsDeadAlongSuccessors(lines, i - 1);
        }
        return false;
    }

    // Generated-code ABI: ordinary GP registers use current bank 0. Explicit
    // banks remain separate, but their byte/word/wide spellings overlap.
    // This model must not be used across RFP/status changes or opaque calls.
    static Set<String> registerBytes(String name) {
        return REGISTER_BYTES_MAP.getOrDefault(name, Set.of());
    }

    static Set<String> operandBytes(String operand) {
        Set<String> bytes = null;
        int len = operand.length();
        int i = 0;
        while (i < len) {
            if (!isIdentChar(operand.charAt(i))) { i++; continue; }
            int start = i;
            boolean lowerAlnum = operand.charAt(i) >= 'a' && operand.charAt(i) <= 'z';
            i++;
            while (i < len && isIdentChar(operand.charAt(i))) {
                char c = operand.charAt(i);
                if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'))) lowerAlnum = false;
                i++;
            }
            int tokLen = i - start;
            if (lowerAlnum && tokLen <= 4) {
                Set<String> rb = REGISTER_BYTES_MAP.get(operand.substring(start, i));
                if (rb != null) {
                    if (bytes == null) bytes = new HashSet<>(rb);
                    else bytes.addAll(rb);
                }
            }
        }
        // Byte/word multiply and divide forms can access a wider implicit
        // dividend/result than the destination spelling. Overapproximate.
        if ((operand.startsWith("mul") || operand.startsWith("div"))
                && PATTERN_MUL_DIV_PREFIX.matcher(operand).matches()) {
            if (bytes == null) bytes = new HashSet<>();
            for (String lane : registerBytes(parseCore(operand).left())) {
                String prefix = lane.substring(0, lane.indexOf(':') + 1);
                for (int k = 0; k < 4; k++) bytes.add(prefix + k);
            }
        }
        return bytes == null ? new HashSet<>() : bytes;
    }

    static Instruction memoryImmediateEffect(Instruction n) {
        String op = n.op();
        boolean sizedMemOp = switch (op) {
            case "ldb", "ldw", "addb", "addw", "subb", "subw",
                 "andb", "andw", "orb", "orw", "xorb", "xorw", "cpb", "cpw" -> true;
            default -> false;
        };
        if (sizedMemOp) {
            String left = n.left();
            int len = left.length();
            if (len >= 3 && left.charAt(0) == '(' && left.charAt(len - 1) == ')'
                    && left.indexOf('(', 1) < 0 && left.indexOf(')', 1) == len - 1
                    && AsmOptimizer.parseAsmImmediate(n.right()).isPresent()) {
                return new Instruction(op.substring(0, op.length() - 1), left, n.right());
            }
        }
        return n;
    }

    static boolean dataflowInstruction(Instruction n, String core) {
        if (!DATAFLOW_OPS.contains(n.op())) return false;
        if (core.indexOf('r') >= 0 || core.indexOf('q') >= 0) {
            Matcher special = PATTERN_SPECIAL_RQ.matcher(core);
            while (special.find()) if (registerBytes(special.group()).isEmpty()) return false;
        }
        if ((core.indexOf('s') >= 0 || core.indexOf('f') >= 0 || core.indexOf('p') >= 0)
                && hasSpecialToken(core, true)) return false;
        if (core.indexOf('(') >= 0 && (core.indexOf('+') >= 0 || core.indexOf('-') >= 0)
                && hasAutoUpdateParen(core)) return false;
        return true;
    }

    /** Eliminate inverse/repeated copies while both registers remain available.
     * Keep the save unless the separate CFG liveness proof declares it dead. */
    /** Forward a caller-saved pointer register (xhl/xwa) into memory-base uses
     *  of a callee-saved copy (ld P, S) across straight-line / conditional-fallthrough
     *  code while both remain unmodified. When all uses of P disappear, dead-copy
     *  and unused-save cleanup remove both `ld P, S` and `push P`/`pop P`. */
    static List<String> forwardAvailablePointerCopy(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Set<Integer> unsafe = new HashSet<>();
        int begin = 0;
        boolean stable = true, fenced = false;
        for (int k = 0; k <= out.size(); k++) {
            String raw = k == out.size() ? "" : out.get(k);
            String core = k == out.size() ? "" : coreLower(raw);
            if (raw.startsWith(AsmOptimizer.PROTECTED_BEGIN)) fenced = true;
            if (k == out.size() || isGlobalLabel(core)) {
                if (!stable || fenced) for (int j = begin; j < k; j++) unsafe.add(j);
                begin = k;
                stable = true;
                fenced = false;
            }
            if (hasUnstableBankOp(core)) stable = false;
            if (raw.startsWith(AsmOptimizer.PROTECTED_END)) fenced = true;
        }
        for (int i = 0; i < out.size(); i++) {
            if (unsafe.contains(i)) continue;
            Instruction save = parsedAt(out, i);
            String dst = save.left(), src = save.right();
            if (!save.op().equals("ld") || !src.matches("x(?:wa|hl)")
                    || !dst.matches("x(?:bc|de|ix|iy|iz)")) continue;
            Set<String> srcLanes = registerBytes(src), dstLanes = registerBytes(dst);
            Pattern baseMem = Pattern.compile("\\(" + dst + "((?:[+-]\\d+)?)\\)", Pattern.CASE_INSENSITIVE);
            for (int j = i + 1; j < out.size(); j++) {
                String rawCore = out.get(j).split(";", 2)[0].strip();
                if (rawCore.isEmpty()) continue;
                String core = rawCore.toLowerCase(Locale.ROOT);
                Instruction n = parseCore(core);
                String op = n.op();
                if ((op.equals("jr") || op.equals("jrl")) && PATTERN_COND_JR.matcher(core).matches()) continue;
                Instruction eff = memoryImmediateEffect(n);
                if (!dataflowInstruction(eff, core) || eff.op().matches("mul|muls|div|divs")) break;
                Matcher m = baseMem.matcher(rawCore);
                if (m.find() && !eff.op().equals("lda")) {
                    String replaced = m.replaceAll("(" + src + "$1)");
                    out.set(j, emit(out.get(j), replaced));
                    core = replaced.toLowerCase(Locale.ROOT);
                    n = parseCore(core);
                    eff = memoryImmediateEffect(n);
                }
                Set<String> touched = simpleWrittenBytes(eff, core);
                if (!Collections.disjoint(touched, srcLanes) || !Collections.disjoint(touched, dstLanes)) break;
            }
        }
        return out;
    }

    static List<String> eliminateAvailableRegisterCopies(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Set<Integer> unsafe = new HashSet<>();
        Set<Integer> redundant = new HashSet<>();
        int begin = 0;
        boolean stable = true;
        for (int k = 0; k <= out.size(); k++) {
            String core = k == out.size() ? "" : coreLower(out.get(k));
            if (k == out.size() || isGlobalLabel(core)) {
                if (!stable) for (int j = begin; j < k; j++) unsafe.add(j);
                begin = k;
                stable = true;
            }
            if (hasUnstableBankOp(core)) stable = false;
        }
        for (int i = 0; i < out.size(); i++) {
            if (unsafe.contains(i)) continue;
            Instruction save = parsedAt(out, i);
            Set<String> source = registerBytes(save.right()), temporary = registerBytes(save.left());
            if (save.op().equals("ld") && !source.isEmpty() && source.equals(temporary) && save.left().equals(save.right())) {
                int comment = out.get(i).indexOf(';');
                out.set(i, comment < 0 ? "" : "\t" + out.get(i).substring(comment));
                if (comment < 0) redundant.add(i);
                continue;
            }
            if (!save.op().equals("ld") || source.isEmpty() || source.size() != temporary.size()
                    || !Collections.disjoint(source, temporary)) continue;
            for (int j = i + 1; j < out.size(); j++) {
                String core = coreLower(out.get(j));
                if (core.isEmpty()) continue;
                Instruction n = parseCore(core);
                // A conditional direct branch changes neither register. Continue
                // only on its textual fallthrough; labels still block alternate
                // entries. Never propagate through an unconditional transfer.
                String op = n.op();
                if ((op.equals("jr") || op.equals("jrl")) && PATTERN_COND_JR.matcher(core).matches()) continue;
                Instruction eff = memoryImmediateEffect(n);
                if (!dataflowInstruction(eff, core)) break;
                if (op.equals("ld") && (registerBytes(n.left()).equals(source)
                        && registerBytes(n.right()).equals(temporary)
                        || registerBytes(n.left()).equals(temporary)
                        && registerBytes(n.right()).equals(source))) {
                    // Keep indices stable until every function's bank-state
                    // classification has been consumed.
                    int comment = out.get(j).indexOf(';');
                    out.set(j, comment < 0 ? "" : "\t" + out.get(j).substring(comment));
                    if (comment < 0) redundant.add(j);
                    continue;
                }
                Set<String> touched = simpleWrittenBytes(eff, core);
                if (!Collections.disjoint(touched, source) || !Collections.disjoint(touched, temporary)) break;
            }
        }
        for (int j = out.size() - 1; j >= 0; j--) if (redundant.contains(j)) out.remove(j);
        return out;
    }

    /** Route a constant directly to a byte/word/full explicit bank destination.
     * Mixed-width copies truncate the constant, but removing the producer needs
     * a proof for ALL its lanes, including the uncopied high byte/word.
     */
    static List<String> foldImmediateBankCopies(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i + 1 < out.size(); i++) {
            Instruction load = parsedAt(out, i);
            int bits = width(load.left());
            var immediate = AsmOptimizer.parseAsmImmediate(load.right());
            if (!load.op().equals("ld") || bits == 0 || immediate.isEmpty()) continue;
            long value = immediate.getAsLong(), mask = (1L << bits) - 1;
            if (value < -(1L << (bits - 1)) || value > mask) continue;
            int j = i + 1;
            while (j < out.size() && out.get(j).split(";", 2)[0].isBlank()) j++;
            if (j >= out.size()) continue;
            Instruction copy = parsedAt(out, j);
            String destination = copy.left();
            if (!copy.op().equals("ld") || !destination.matches("(?:x(?:wa|bc|de|hl)|r(?:wa|bc|de|hl|[wabcdehl]))[0-3]")) continue;
            Set<String> source = registerBytes(copy.right()), producer = registerBytes(load.left());
            int bytes = registerBytes(destination).size();
            if (bytes == 0 || source.size() != bytes || !producer.containsAll(source)
                    || !Collections.disjoint(registerBytes(destination), producer)
                    || !lanesDeadAfterInFunction(out, j, producer)) continue;
            // Source can be a high-byte alias (e.g. W), not necessarily A.
            int first = source.stream().mapToInt(s -> Integer.parseInt(s.substring(s.indexOf(':') + 1))).min().orElseThrow();
            int producerFirst = producer.stream().mapToInt(s -> Integer.parseInt(s.substring(s.indexOf(':') + 1))).min().orElseThrow();
            long selected = ((value & mask) >>> (8 * (first - producerFirst))) & ((1L << (8 * bytes)) - 1);
            out.set(i, emit(out.get(i), "ld " + destination + ", 0" + Long.toHexString(selected) + "h"));
            removeInstruction(out, j);
        }
        return out;
    }

    private static int ldImmBytes(String reg, long val) {
        int bytes = registerBytes(reg).size();
        if (bytes == 0) return Integer.MAX_VALUE;
        boolean ord = ordinaryMemoryRegister(reg);
        if (val >= 0 && val <= 7) return ord ? 2 : 3;
        return ord
            ? (bytes == 1 ? 2 : bytes == 2 ? 3 : 5)
            : (bytes == 1 ? 4 : bytes == 2 ? 5 : 7);
    }

    private static int ldRegBytes(String dst, String src) {
        int db = registerBytes(dst).size();
        if (db == 0 || db != registerBytes(src).size()) return Integer.MAX_VALUE;
        return (ordinaryMemoryRegister(dst) && ordinaryMemoryRegister(src)) ? 2 : 3;
    }

    private static List<String> sortedLanes(Set<String> lanes) {
        List<String> list = new ArrayList<>(lanes);
        list.sort(Comparator.comparingInt(s -> Integer.parseInt(s.substring(s.indexOf(':') + 1))));
        return list;
    }

    private static Map<String, Integer> computeKnownOutputValues(Instruction n, List<String> lanes, Map<String, Integer> known) {
        Map<String, Integer> values = new HashMap<>();
        OptionalLong immediate = AsmOptimizer.parseAsmImmediate(n.right());
        if (n.op().equals("ld") && immediate.isPresent()) {
            long imm = immediate.getAsLong();
            for (int b = 0; b < lanes.size(); b++) values.put(lanes.get(b), (int) (imm >>> (8 * b)) & 255);
        } else if (n.op().equals("ld") && registerBytes(n.right()).size() == lanes.size()) {
            List<String> srcLanes = sortedLanes(registerBytes(n.right()));
            for (int b = 0; b < lanes.size(); b++) {
                Integer v = known.get(srcLanes.get(b));
                if (v != null) values.put(lanes.get(b), v);
            }
        } else if (n.op().equals("xor") && n.left().equals(n.right())) {
            for (String lane : lanes) values.put(lane, 0);
        } else if (n.op().equals("and") && immediate.isPresent()) {
            long imm = immediate.getAsLong();
            for (int b = 0; b < lanes.size(); b++) {
                int mask = (int) (imm >>> (8 * b)) & 255;
                if (mask == 0) values.put(lanes.get(b), 0);
                else if (known.containsKey(lanes.get(b))) values.put(lanes.get(b), known.get(lanes.get(b)) & mask);
            }
        } else if (n.op().equals("or") && immediate.isPresent()) {
            long imm = immediate.getAsLong();
            for (int b = 0; b < lanes.size(); b++) {
                int mask = (int) (imm >>> (8 * b)) & 255;
                if (mask == 255) values.put(lanes.get(b), 255);
                else if (known.containsKey(lanes.get(b))) values.put(lanes.get(b), known.get(lanes.get(b)) | mask);
            }
        } else if (n.op().equals("extz")) {
            for (int b = 0; b < lanes.size(); b++) {
                if (b >= lanes.size() / 2) values.put(lanes.get(b), 0);
                else if (known.containsKey(lanes.get(b))) values.put(lanes.get(b), known.get(lanes.get(b)));
            }
        }
        return values;
    }

    private static Set<Integer> bankUnsafeLines(List<String> lines) {
        Set<Integer> unsafe = new HashSet<>();
        int begin = 0;
        boolean stable = true;
        for (int k = 0; k <= lines.size(); k++) {
            String core = k == lines.size() ? "" : coreLower(lines.get(k));
            if (k == lines.size() || isGlobalLabel(core)) {
                if (!stable) for (int j = begin; j < k; j++) unsafe.add(j);
                begin = k;
                stable = true;
            }
            if (hasUnstableBankOp(core)) stable = false;
        }
        return unsafe;
    }

    private static void invalidateProducersReadBy(Map<String, Integer> immProdLine, Set<String> readLanes) {
        if (immProdLine.isEmpty() || readLanes.isEmpty()) return;
        Set<Integer> deadProds = null;
        for (String lane : readLanes) {
            Integer p = immProdLine.get(lane);
            if (p != null) {
                if (deadProds == null) deadProds = new HashSet<>();
                deadProds.add(p);
            }
        }
        if (deadProds != null) immProdLine.values().removeAll(deadProds);
    }

    /** Replace register-to-register `ld dst, src` with `ld dst, imm` when `src` holds a
     * known byte-level constant and the immediate encoding is no larger than the copy
     * (e.g. 0..7 for any register including Q/bank lanes, 0..255 for ordinary byte regs),
     * or when a larger immediate lets its single-use `ld prod, imm` producer be deleted
     * with strictly fewer bytes. Subsequent dead-copy cleanup removes freed producers. */
    static List<String> foldKnownConstantRegisterCopies(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Set<Integer> unsafe = bankUnsafeLines(out);
        Set<Integer> drop = new HashSet<>();
        Map<String, Integer> known = new HashMap<>();
        Map<String, Integer> immProdLine = new HashMap<>();
        for (int i = 0; i < out.size(); i++) {
            if (unsafe.contains(i)) { known.clear(); immProdLine.clear(); continue; }
            String core = coreLower(out.get(i));
            if (core.isEmpty()) continue;
            Instruction n = parseCore(core);
            String op = n.op();
            if ((op.equals("jr") || op.equals("jrl")) && PATTERN_COND_JR.matcher(core).matches()) {
                // Keep known constants along fallthrough, but never delete an earlier
                // producer whose value may be live along the taken edge.
                immProdLine.clear();
                continue;
            }
            Instruction eff = memoryImmediateEffect(n);
            if (!dataflowInstruction(eff, core) || eff.op().matches("mul|muls|div|divs")) {
                known.clear();
                immProdLine.clear();
                continue;
            }
            Set<String> written = simpleWrittenBytes(eff, core);
            if (written.isEmpty()) {
                invalidateProducersReadBy(immProdLine, operandBytes(core));
                continue;
            }
            List<String> lanes = sortedLanes(written);
            Map<String, Integer> values = computeKnownOutputValues(eff, lanes, known);
            boolean rewrittenToImm = false;
            if (n.op().equals("ld") && registerBytes(n.left()).size() == lanes.size()
                    && registerBytes(n.right()).size() == lanes.size()
                    && values.size() == lanes.size()) {
                String dst = n.left(), src = n.right();
                long val = 0;
                for (int b = 0; b < lanes.size(); b++) val |= ((long) values.get(lanes.get(b))) << (8 * b);
                int copyBytes = ldRegBytes(dst, src);
                int immBytes = ldImmBytes(dst, val);
                if (immBytes <= copyBytes) {
                    out.set(i, emit(out.get(i), "ld " + dst + ", " + Ir2Tlcs900.fmtImm(val)));
                    rewrittenToImm = true;
                } else {
                    // Rule 2b: larger immediate is still smaller overall if it retires its sole producer.
                    Set<String> srcLanes = registerBytes(src);
                    Integer prodIdx = null;
                    boolean singleProd = true;
                    for (String sl : srcLanes) {
                        Integer p = immProdLine.get(sl);
                        if (p == null || (prodIdx != null && !prodIdx.equals(p))) { singleProd = false; break; }
                        prodIdx = p;
                    }
                    if (singleProd && prodIdx != null && !drop.contains(prodIdx)) {
                        Instruction prod = parsedAt(out, prodIdx);
                        OptionalLong prodImm = AsmOptimizer.parseAsmImmediate(prod.right());
                        Set<String> prodLanes = registerBytes(prod.left());
                        if (prod.op().equals("ld") && prodImm.isPresent() && !prodLanes.isEmpty()
                                && Collections.disjoint(prodLanes, written)) {
                            long prodMask = (prodLanes.size() >= 8) ? -1L : ((1L << (8 * prodLanes.size())) - 1L);
                            int prodBytes = ldImmBytes(prod.left(), prodImm.getAsLong() & prodMask);
                            if (immBytes < prodBytes + copyBytes
                                    && lanesDeadAfterInFunction(out, i, prodLanes)) {
                                out.set(i, emit(out.get(i), "ld " + dst + ", " + Ir2Tlcs900.fmtImm(val)));
                                int comment = out.get(prodIdx).indexOf(';');
                                out.set(prodIdx, comment < 0 ? "" : "\t" + out.get(prodIdx).substring(comment));
                                if (comment < 0) drop.add(prodIdx);
                                Integer deadProd = prodIdx;
                                immProdLine.values().removeIf(v -> v.equals(deadProd));
                                rewrittenToImm = true;
                            }
                        }
                    }
                }
            }
            if (!rewrittenToImm) {
                // Invalidate any producer whose bytes are read by this instruction.
                Set<String> reads = (eff.op().equals("ld") || eff.op().equals("lda") || eff.op().equals("pop"))
                    ? operandBytes(eff.right())
                    : operandBytes(core);
                invalidateProducersReadBy(immProdLine, reads);
            }
            // Any partial or full overwrite kills prior producers of those lanes.
            invalidateProducersReadBy(immProdLine, written);
            for (String lane : written) known.remove(lane);
            known.putAll(values);
            if (rewrittenToImm || (n.op().equals("ld") && AsmOptimizer.parseAsmImmediate(n.right()).isPresent()
                    && registerBytes(n.left()).size() == lanes.size())) {
                for (String lane : lanes) immProdLine.put(lane, i);
            }
        }
        for (int j = out.size() - 1; j >= 0; j--) if (drop.contains(j)) out.remove(j);
        return out;
    }

    private record BytePairWord(String lo, String hi, String word, boolean ordinaryWord, String loLane, String hiLane) {}

    private static final List<BytePairWord> BYTE_PAIR_WORDS;
    private static final Map<String, BytePairWord> BYTE_TO_PAIR;
    private static final Map<String, Boolean> BYTE_IS_HIGH;
    static {
        List<String[]> specs = new ArrayList<>(List.of(
            new String[]{"a", "w", "wa", "1"},
            new String[]{"c", "b", "bc", "1"},
            new String[]{"e", "d", "de", "1"},
            new String[]{"l", "h", "hl", "1"},
            new String[]{"ixl", "ixh", "ix", "1"},
            new String[]{"iyl", "iyh", "iy", "1"},
            new String[]{"izl", "izh", "iz", "1"},
            new String[]{"qa", "qw", "qwa", "0"},
            new String[]{"qc", "qb", "qbc", "0"},
            new String[]{"qe", "qd", "qde", "0"},
            new String[]{"ql", "qh", "qhl", "0"},
            new String[]{"qixl", "qixh", "qix", "0"},
            new String[]{"qiyl", "qiyh", "qiy", "0"},
            new String[]{"qizl", "qizh", "qiz", "0"}
        ));
        for (int bank = 0; bank <= 3; bank++) {
            for (String[] p : new String[][]{{"a","w","wa"},{"c","b","bc"},{"e","d","de"},{"l","h","hl"}}) {
                specs.add(new String[]{"r" + p[0] + bank, "r" + p[1] + bank, "r" + p[2] + bank, "0"});
                specs.add(new String[]{"q" + p[0] + bank, "q" + p[1] + bank, "q" + p[2] + bank, "0"});
            }
        }
        List<BytePairWord> list = new ArrayList<>();
        Map<String, BytePairWord> toPair = new HashMap<>();
        Map<String, Boolean> isHi = new HashMap<>();
        for (String[] s : specs) {
            String loLane = registerBytes(s[0]).iterator().next();
            String hiLane = registerBytes(s[1]).iterator().next();
            BytePairWord bp = new BytePairWord(s[0], s[1], s[2], "1".equals(s[3]), loLane, hiLane);
            list.add(bp);
            toPair.put(s[0], bp);
            toPair.put(s[1], bp);
            isHi.put(s[0], false);
            isHi.put(s[1], true);
        }
        BYTE_PAIR_WORDS = List.copyOf(list);
        BYTE_TO_PAIR = Map.copyOf(toPair);
        BYTE_IS_HIGH = Map.copyOf(isHi);
    }

    /** Coalesce pairs of 8-bit loads targeting the low and high halves of the same
     * 16-bit register (ordinary, Q-word, or banked) into a single 16-bit `ld W, imm16`
     * or `ld W, S` when strictly smaller and semantically identical. */
    static List<String> coalesceBytePairLoads(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Set<Integer> unsafe = bankUnsafeLines(out);
        Set<Integer> drop = new HashSet<>();
        record PendingByteLoad(int line, String dst, String srcReg, int knownVal, int bytes) {}
        Map<String, Integer> known = new HashMap<>();
        Map<String, PendingByteLoad> pending = new HashMap<>();
        for (int i = 0; i < out.size(); i++) {
            if (unsafe.contains(i)) { known.clear(); pending.clear(); continue; }
            String core = coreLower(out.get(i));
            if (core.isEmpty()) continue;
            Instruction n = parseCore(core);
            String op = n.op();
            if ((op.equals("jr") || op.equals("jrl")) && PATTERN_COND_JR.matcher(core).matches()) {
                // Never move a byte load across a conditional branch; keep known constants on fallthrough.
                pending.clear();
                continue;
            }
            Instruction eff = memoryImmediateEffect(n);
            if (!dataflowInstruction(eff, core) || eff.op().matches("mul|muls|div|divs")) {
                known.clear();
                pending.clear();
                continue;
            }
            Set<String> written = simpleWrittenBytes(eff, core);
            if (written.isEmpty()) continue;

            // Check if this is an 8-bit load into one half of a 16-bit byte-pair word.
            BytePairWord pair = n.op().equals("ld") ? BYTE_TO_PAIR.get(n.left()) : null;
            if (pair != null) {
                String dst = n.left();
                OptionalLong imm = AsmOptimizer.parseAsmImmediate(n.right());
                String srcReg = imm.isEmpty() && registerBytes(n.right()).size() == 1 ? n.right() : null;
                if (imm.isPresent() || srcReg != null) {
                    int knownVal = imm.isPresent()
                        ? (int) (imm.getAsLong() & 0xFF)
                        : known.getOrDefault(registerBytes(srcReg).iterator().next(), -1);
                    int curBytes = imm.isPresent() ? ldImmBytes(dst, knownVal) : ldRegBytes(dst, srcReg);
                    boolean curIsHi = BYTE_IS_HIGH.get(dst);
                    String other = curIsHi ? pair.lo() : pair.hi();
                    PendingByteLoad p = pending.get(other);
                    if (p != null && !drop.contains(p.line())) {
                        Set<String> pLanes = registerBytes(p.dst());
                        Set<String> iLanes = registerBytes(dst);
                        boolean pTouched = false, pWritten = false, iTouched = false, iWritten = false;
                        Set<String> writtenBetween = new HashSet<>();
                        for (int k = p.line() + 1; k < i; k++) {
                            if (drop.contains(k)) continue;
                            String kc = coreLower(out.get(k));
                            if (kc.isEmpty()) continue;
                            Instruction kn = memoryImmediateEffect(parseCore(kc));
                            Set<String> kw = simpleWrittenBytes(kn, kc);
                            Set<String> ka = operandBytes(kc);
                            if (!Collections.disjoint(ka, pLanes)) pTouched = true;
                            if (!Collections.disjoint(kw, pLanes)) pWritten = true;
                            if (!Collections.disjoint(ka, iLanes)) iTouched = true;
                            if (!Collections.disjoint(kw, iLanes)) iWritten = true;
                            writtenBetween.addAll(kw);
                        }
                        boolean canAtI = !pTouched && !iWritten;
                        boolean canAtP = !iTouched && !pWritten;
                        if (canAtI || canAtP) {
                            int loVal = curIsHi ? p.knownVal() : knownVal;
                            int hiVal = curIsHi ? knownVal : p.knownVal();
                            String loReg = curIsHi ? p.srcReg() : srcReg;
                            String hiReg = curIsHi ? srcReg : p.srcReg();
                            int origBytes = p.bytes() + curBytes;

                            String candA = null;
                            int bytesA = Integer.MAX_VALUE;
                            if (loVal >= 0 && hiVal >= 0) {
                                int val16 = (hiVal << 8) | loVal;
                                bytesA = ldImmBytes(pair.word(), val16);
                                if (bytesA < origBytes) candA = "ld " + pair.word() + ", " + Ir2Tlcs900.fmtImm(val16);
                            }

                            BytePairWord candBSrc = null;
                            int bytesB = Integer.MAX_VALUE;
                            Set<String> wLanes = registerBytes(pair.word());
                            for (BytePairWord s : BYTE_PAIR_WORDS) {
                                if (!pair.ordinaryWord() && !s.ordinaryWord()) continue;
                                Set<String> sLanes = registerBytes(s.word());
                                if (!Collections.disjoint(wLanes, sLanes)) continue;
                                if (!Collections.disjoint(writtenBetween, sLanes)) continue;
                                boolean loMatch = s.lo().equals(loReg)
                                    || (loVal >= 0 && Integer.valueOf(loVal).equals(known.get(s.loLane())));
                                boolean hiMatch = s.hi().equals(hiReg)
                                    || (hiVal >= 0 && Integer.valueOf(hiVal).equals(known.get(s.hiLane())));
                                if (!loMatch || !hiMatch) continue;
                                int b = ldRegBytes(pair.word(), s.word());
                                if (b < origBytes && b < bytesB) {
                                    bytesB = b;
                                    candBSrc = s;
                                }
                            }

                            String chosen = null;
                            if (candA != null && (candBSrc == null || bytesA <= bytesB
                                    || lanesDeadAfterInFunction(out, i, registerBytes(candBSrc.word())))) {
                                chosen = candA;
                            } else if (candBSrc != null) {
                                chosen = "ld " + pair.word() + ", " + candBSrc.word();
                            }

                            if (chosen != null) {
                                if (canAtI) {
                                    int comment = out.get(p.line()).indexOf(';');
                                    out.set(p.line(), comment < 0 ? "" : "\t" + out.get(p.line()).substring(comment));
                                    if (comment < 0) drop.add(p.line());
                                    out.set(i, emit(out.get(i), chosen));
                                } else {
                                    out.set(p.line(), emit(out.get(p.line()), chosen));
                                    int comment = out.get(i).indexOf(';');
                                    out.set(i, comment < 0 ? "" : "\t" + out.get(i).substring(comment));
                                    if (comment < 0) drop.add(i);
                                }
                                pending.remove(pair.lo());
                                pending.remove(pair.hi());
                                if (loVal >= 0) known.put(pair.loLane(), loVal); else known.remove(pair.loLane());
                                if (hiVal >= 0) known.put(pair.hiLane(), hiVal); else known.remove(pair.hiLane());
                                continue;
                            }
                        }
                    }
                    // Not merged: record pending load and update known state.
                    pending.put(dst, new PendingByteLoad(i, dst, srcReg, knownVal, curBytes));
                    String dstLane = registerBytes(dst).iterator().next();
                    if (knownVal >= 0) known.put(dstLane, knownVal); else known.remove(dstLane);
                    continue;
                }
            }

            // Non-pair-load register write: update known state and retire overwritten pending loads.
            List<String> lanes = sortedLanes(written);
            Map<String, Integer> values = computeKnownOutputValues(eff, lanes, known);
            for (String lane : written) known.remove(lane);
            known.putAll(values);
            pending.entrySet().removeIf(e -> !Collections.disjoint(registerBytes(e.getKey()), written));
        }
        for (int j = out.size() - 1; j >= 0; j--) if (drop.contains(j)) out.remove(j);
        return out;
    }

    /** Prefer an available ordinary register over an explicit bank or Q-lane source in
     * LD, ALU, CP, and PUSH (8/16/32-bit). Keep the bank/Q save; it may remain live across
     * later ordinary-register writes. Run after allocation so new copies cannot reintroduce
     * extended bank/Q reads.
     */
    static List<String> forwardOrdinaryBankCopySources(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        // The current-bank spelling must remain bank zero for the whole function,
        // including loops which could execute a bank switch before this copy.
        Set<Integer> unsafe = new HashSet<>();
        int begin = 0;
        boolean stable = true;
        for (int k = 0; k <= out.size(); k++) {
            String core = k == out.size() ? "" : coreLower(out.get(k));
            if (k == out.size() || isGlobalLabel(core)) {
                if (!stable) for (int j = begin; j < k; j++) unsafe.add(j);
                begin = k;
                stable = true;
            }
            if (hasUnstableBankOp(core)) stable = false;
        }
        for (int i = 0; i < out.size(); i++) {
            if (unsafe.contains(i)) continue;
            Instruction save = parsedAt(out, i);
            if (!save.op().equals("ld")) continue;
            String lhs = save.left(), rhs = save.right();
            boolean lhsOrd = ordinaryMemoryRegister(lhs) && !lhs.equals("xsp") && !lhs.equals("sp");
            boolean rhsOrd = ordinaryMemoryRegister(rhs) && !rhs.equals("xsp") && !rhs.equals("sp");
            boolean lhsExt = !lhsOrd && !isIndexByteReg(lhs) && !lhs.equals("xsp") && !lhs.equals("sp") && !registerBytes(lhs).isEmpty();
            boolean rhsExt = !rhsOrd && !isIndexByteReg(rhs) && !rhs.equals("xsp") && !rhs.equals("sp") && !registerBytes(rhs).isEmpty();
            String ordinary, banked;
            if (lhsExt && rhsOrd) { banked = lhs; ordinary = rhs; }
            else if (lhsOrd && rhsExt) { ordinary = lhs; banked = rhs; }
            else continue;
            Set<String> sourceBytes = registerBytes(ordinary), bankBytes = registerBytes(banked);
            if (sourceBytes.size() != bankBytes.size() || !Collections.disjoint(sourceBytes, bankBytes)) continue;
            int bytes = sourceBytes.size();
            for (int j = i + 1; j < out.size(); j++) {
                String core = coreLower(out.get(j));
                if (core.isEmpty()) continue;
                Instruction n = parseCore(core);
                String op = n.op();
                if ((op.equals("jr") || op.equals("jrl")) && PATTERN_COND_JR.matcher(core).matches()) continue;
                if (!dataflowInstruction(memoryImmediateEffect(n), core)) break; // labels/calls/unknowns/auto-update
                if ((op.equals("ld") || op.equals("cp") || op.equals("add") || op.equals("sub")
                        || op.equals("adc") || op.equals("sbc") || op.equals("and") || op.equals("or") || op.equals("xor"))
                        && n.right().equals(banked)
                        && ordinaryMemoryRegister(n.left()) && !n.left().equals("xsp") && !n.left().equals("sp")
                        && registerBytes(n.left()).size() == bytes) {
                    out.set(j, emit(out.get(j), op + " " + n.left() + ", " + ordinary));
                } else if (op.equals("cp") && n.left().equals(banked)
                        && AsmOptimizer.parseAsmImmediate(n.right()).isPresent()) {
                    out.set(j, emit(out.get(j), "cp " + ordinary + ", " + rawOperand(out.get(j), 1)));
                } else if (op.equals("push") && n.left().equals(banked) && bytes >= 2) {
                    out.set(j, emit(out.get(j), "push " + ordinary));
                }
                if (op.equals("cp") || op.equals("bit") || op.equals("push") || op.equals("pushw") || op.equals("nop")) continue;
                Set<String> written;
                if (op.equals("ld") || op.equals("lda") || op.equals("pop")
                        || op.equals("add") || op.equals("sub") || op.equals("adc") || op.equals("sbc")
                        || op.equals("and") || op.equals("or") || op.equals("xor")) {
                    written = n.left().startsWith("(") ? Set.of() : registerBytes(n.left());
                } else if (op.equals("inc") || op.equals("dec") || op.equals("sla") || op.equals("srl") || op.equals("sra") || op.equals("scc")) {
                    written = n.right().startsWith("(") ? Set.of() : registerBytes(n.right());
                } else {
                    written = operandBytes(core);
                }
                if (!Collections.disjoint(written, sourceBytes) || !Collections.disjoint(written, bankBytes)) break;
            }
        }
        return out;
    }

    /** A removed LD must have every written byte overwritten before any read
     * on every CFG path. No ABI live-out assumption: RET/calls remain barriers. */
    static List<String> eliminateDeadRegisterCopies(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int end = out.size(), start = end - 1; start >= 0; start--) {
            if (!isGlobalLabelRaw(out.get(start))) continue;
            Map<String, Integer> labels = new HashMap<>();
            boolean safe = true;
            for (int i = start + 1; i < end; i++) {
                String s = coreLower(out.get(i));
                // Without a stable register bank, even a later restore may not
                // overwrite the same physical bytes as the removed store.
                if (hasUnstableBankOp(s)) safe = false;
                if (s.endsWith(":")) if (labels.put(s.substring(0, s.length() - 1), i) != null) safe = false;
            }
            if (safe) {
                Set<Integer> drop = new HashSet<>();
                for (int i = start + 1; i < end; i++) {
                    Instruction n = parsedAt(out, i);
                    if (!n.op().equals("ld")) continue;
                    Set<String> written = registerBytes(n.left());
                    if (written.isEmpty()) continue;
                    String rhs = n.right();
                    boolean pureSource = !registerBytes(rhs).isEmpty()
                        || AsmOptimizer.parseAsmImmediate(rhs).isPresent()
                        || (rhs.length() >= 2 && (rhs.charAt(0) == '_' || rhs.charAt(0) == '.' || rhs.charAt(0) == '$') && isAllIdentChars(rhs));
                    // Compiler stack reads are ordinary RAM, not MMIO. A
                    // read whose result dies before use may be dropped even
                    // when address materialization separates the overwrites.
                    // Never extend this to arbitrary pointer/global reads:
                    // they may have observable device/volatile side effects.
                    boolean stackSource = !pureSource && stackMemory(rhs);
                    if ((pureSource || stackSource)
                            && registerCopyDead(out, i + 1, end, written, labels)) drop.add(i);
                }
                for (int i = end - 1; i > start; i--) if (drop.contains(i)) removeInstruction(out, i);
            }
            end = start;
        }
        return out;
    }

    private static boolean registerCopyDead(List<String> lines, int first, int end,
            Set<String> bytes, Map<String, Integer> labels) {
        return registerCopyDead(lines, first, end, bytes, labels, null);
    }

    private static boolean registerCopyDead(List<String> lines, int first, int end,
            Set<String> bytes, Map<String, Integer> labels, Set<String> returnProof) {
        return registerCopyDead(lines, first, end, bytes, labels, returnProof, new HashSet<>());
    }

    private static boolean registerCopyDead(List<String> lines, int first, int end,
            Set<String> bytes, Map<String, Integer> labels, Set<String> returnProof, Set<String> callProof) {
        TrackedLines tl = lines instanceof TrackedLines t ? t : null;
        FuncMeta meta = null;
        if (tl != null) {
            ModuleCache cache = tl.cache();
            int fi = cache.funcIndexOf(first > 0 ? first - 1 : first);
            if (fi >= 0) {
                FuncMeta m = cache.meta(fi);
                if (first >= m.start && end <= m.end) meta = m;
            }
        }
        record State(int line, Set<String> pending) {}
        ArrayDeque<State> work = new ArrayDeque<>();
        Set<State> seen = new HashSet<>();
        work.add(new State(first, Set.copyOf(bytes)));
        while (!work.isEmpty()) {
            State state = work.removeFirst();
            if (!seen.add(state)) continue;
            int lineNo = state.line();
            if (lineNo >= end || seen.size() > 10000) return false;
            String core = meta != null ? meta.core(tl, lineNo) : coreLower(lines.get(lineNo));
            Instruction n = meta != null ? meta.parsed(tl, lineNo) : parseCore(core);
            if (core.isEmpty() || core.endsWith(":")) {
                work.add(new State(lineNo + 1, state.pending())); continue;
            }
            if (n.op().indexOf('\t') >= 0) {
                // Inline asm separates mnemonic and operands with a tab; analyse it
                // as the equivalent spaced form (the line itself is never rewritten).
                core = core.replace('\t', ' ').replaceAll(" {2,}", " ");
                n = parseCore(core);
            }
            String op = n.op();
            if (op.equals("jr") || op.equals("jrl") || op.equals("jp")) {
                if (isUnreachableTrap(n)) continue;
                String target = n.right().isEmpty() ? n.left() : n.right();
                Integer destination = labels.get(target);
                if (destination == null) return false;
                work.add(new State(destination, state.pending()));
                if (!n.right().isEmpty()) work.add(new State(lineNo + 1, state.pending()));
                continue;
            }
            if (op.equals("djnz")) {
                // Decrements its counter (B when omitted), so it reads those lanes; then branches or falls through.
                Integer destination = labels.get(n.right().isEmpty() ? n.left() : n.right());
                if (destination == null) return false;
                if (!Collections.disjoint(registerBytes(n.right().isEmpty() ? "b" : n.left()), state.pending())) return false;
                work.add(new State(destination, state.pending()));
                work.add(new State(lineNo + 1, state.pending()));
                continue;
            }
            if (op.equals("call") || op.equals("calr")) {
                Cc900CallContext cc900 = CC900_CALL_CONTEXT.get();
                if (cc900 != null) {
                    Set<String> arguments = cc900.registerArgs().get(n.left());
                    if (arguments != null && !Collections.disjoint(arguments, state.pending())) return false;
                }
                if (calleePreservesBytes(lines, n.left(), state.pending(), new HashSet<>())
                        || calleeLeavesBytesUntouched(lines, n.left(), state.pending(), new HashSet<>())) {
                    work.add(new State(lineNo + 1, state.pending())); continue;
                }
                if (calleeKillsBytesBeforeRead(lines, n.left(), state.pending(), callProof)) continue;
                if (!isPartialModule(lines) && cc900 == null
                        && AsmOptimizerCalleeSummaries.of(lines).doesNotReadEntry(n.left(), state.pending())) {
                    work.add(new State(lineNo + 1, state.pending())); continue;
                }
                // Functions outside the translated set follow the cc900 ABI: they take stack
                // arguments and clobber every scratch lane.
                if (cc900 != null && op.equals("call") && isGlobalName(n.left()) && n.right().isEmpty()
                        && !cc900.defined().contains(n.left()) && Cc900Lanes.SCRATCH.containsAll(state.pending())) continue;
                // Translated cc900 functions read no scratch inputs besides converted register arguments
                // (checked above); whatever they leave in the lanes is followed after the call.
                if (cc900 != null && op.equals("call") && isGlobalName(n.left()) && n.right().isEmpty()
                        && Cc900Lanes.SCRATCH.containsAll(state.pending())) {
                    work.add(new State(lineNo + 1, state.pending())); continue;
                }
            }
            if (op.equals("callc") && CC900_CALL_CONTEXT.get() != null && isGlobalName(n.right())
                    && Cc900Lanes.SCRATCH.containsAll(state.pending())) {
                Set<String> arguments = CC900_CALL_CONTEXT.get().registerArgs().get(n.right());
                if (arguments != null && !Collections.disjoint(arguments, state.pending())) return false;
                work.add(new State(lineNo + 1, state.pending())); continue;
            }
            if (CC900_CALL_CONTEXT.get() != null && cc900RegisterOnlyEffect(n, core)) {
                if (!Collections.disjoint(operandBytes(core), state.pending())) return false;
                work.add(new State(lineNo + 1, state.pending())); continue;
            }
            if (op.equals("retc") && returnProof != null && CC900_CALL_CONTEXT.get() != null) {
                if (!returnedBytesDeadAtCallers(lines, lineNo, state.pending(), returnProof)) return false;
                work.add(new State(lineNo + 1, state.pending()));
                continue;
            }
            if (op.equals("ret") && n.left().isEmpty()) {
                if (returnLanesDeadByDeclaredAbi(lines, lineNo, state.pending())) continue;
                if (returnProof != null) {
                    if (!returnedBytesDeadAtCallers(lines, lineNo, state.pending(), returnProof)) return false;
                    continue;
                }
            }
            // Sized memory/immediate operations read addresses without writing registers.
            // Standard block transfers read/update BC and both full pointers.
            // Other lanes (including absolute-bank byte homes) are untouched.
            // Keep this explicit rather than admitting auto-update operands to
            // the general dataflow recognizer.
            if ((op.equals("ldir") || op.equals("ldirw") || op.equals("lddr") || op.equals("lddrw"))
                    && PATTERN_LDIR_LDDR.matcher(core).matches()) {
                if (!Collections.disjoint(LDIR_USED_BYTES, state.pending())) return false;
                work.add(new State(lineNo + 1, state.pending()));
                continue;
            }
            if (op.equals("reti")) return false;
            Instruction rawN = n;
            n = memoryImmediateEffect(n);
            op = n.op();
            if (!dataflowInstruction(n, core)) {
                if (!rawN.op().equals("swi") && frameOpaqueButStackFree(rawN, core)) {
                    if (!Collections.disjoint(operandBytes(core), state.pending())) return false;
                    work.add(new State(lineNo + 1, state.pending()));
                    continue;
                }
                return false;
            }
            Set<String> pending = new HashSet<>(state.pending());
            if (op.equals("ld") || op.equals("lda") || op.equals("pop")) {
                Set<String> reads = operandBytes(n.right());
                Set<String> leftBytes = registerBytes(n.left());
                if (leftBytes.isEmpty()) reads.addAll(operandBytes(n.left()));
                if (!Collections.disjoint(reads, pending)) return false;
                pending.removeAll(leftBytes);
            } else if (op.equals("scc") && !registerBytes(n.right()).isEmpty()) {
                // SCC cc, dst writes 0 or 1 to dst from flags without reading dst.
                pending.removeAll(registerBytes(n.right()));
            } else if ((op.equals("extz") || op.equals("exts")) && !zeroExtensionBytes(n.left()).isEmpty()) {
                Set<String> reads = operandBytes(core);
                Set<String> cleared = zeroExtensionBytes(n.left());
                reads.removeAll(cleared);
                if (!Collections.disjoint(reads, pending)) return false;
                pending.removeAll(cleared);
            } else if (op.equals("and") && !registerBytes(n.left()).isEmpty()
                    && AsmOptimizer.parseAsmImmediate(n.right()).isPresent()) {
                Set<String> reads = operandBytes(core);
                Set<String> cleared = constantMaskClearedBytes(n.left(), AsmOptimizer.parseAsmImmediate(n.right()).getAsLong());
                reads.removeAll(cleared);
                if (!Collections.disjoint(reads, pending)) return false;
                pending.removeAll(cleared);
            } else if (op.equals("xor") && n.left().equals(n.right()) && !registerBytes(n.left()).isEmpty()) {
                // XOR R,R produces zero and fixed logical flags without
                // observing the previous register value.
                pending.removeAll(registerBytes(n.left()));
            } else if ((op.equals("mul") || op.equals("muls")) && width(n.left()) == 32) {
                // A long product reads only the destination's low word.
                Set<String> reads = new HashSet<>(registerBytes(lowHalfRegister(n.left())));
                reads.addAll(operandBytes(n.right()));
                if (!Collections.disjoint(reads, pending)) return false;
                pending.removeAll(registerBytes(n.left()));
            } else if (!Collections.disjoint(operandBytes(core), pending)) return false;
            if (!pending.isEmpty()) work.add(new State(lineNo + 1, Set.copyOf(pending)));
        }
        return true;
    }

    /** A known callee may kill all pending input bytes before reading them.
     * Nested kill proofs reject cycles and require balanced, stable-bank bodies. */
    private static boolean calleeKillsBytesBeforeRead(List<String> lines, String target, Set<String> bytes,
            Set<String> proving) {
        if (!isGlobalName(target) || proving.size() >= 32 || !proving.add(target)) return false;
        try {
            TrackedLines tl = lines instanceof TrackedLines t ? t : null;
            if (tl != null) {
                ModuleCache cache = tl.cache();
                int fi = cache.findCalleeFuncIndex(target);
                if (fi < 0) return false;
                FuncMeta meta = cache.meta(fi);
                if (meta.calleeKillStructureOk == null) {
                    boolean ok = meta.bankStable && meta.labelsOk;
                    if (ok) {
                        List<Instruction> code = new ArrayList<>();
                        for (int i = meta.start + 1; i < meta.end; i++) {
                            String core = meta.core(tl, i);
                            if (core.equals("end") || (core.contains("equ") && PATTERN_EQU.matcher(core).matches())) continue;
                            Instruction n = meta.parsed(tl, i);
                            if (!n.op().isEmpty()) code.add(n);
                            if (core.contains("xsp") && !(saveStackAdjustment(n) != 0
                                    || PATTERN_CALLEE_XSP_READ.matcher(core).matches()
                                    || PATTERN_CALLEE_XSP_WRITE.matcher(core).matches()
                                    || (n.op().equals("lda") && !n.left().equals("xsp") && n.right().matches("xsp\\+\\d+")))) { ok = false; break; }
                        }
                        if (ok && (code.isEmpty() || !code.get(code.size() - 1).op().equals("ret")
                                || code.subList(0, code.size() - 1).stream().anyMatch(n -> n.op().equals("ret"))
                                || saveRemovalStackDepths(code, 0, code.size() - 1) == null)) ok = false;
                    }
                    meta.calleeKillStructureOk = ok;
                }
                if (!meta.calleeKillStructureOk) return false;
                return registerCopyDead(lines, meta.start + 1, meta.end, bytes, meta.labels, null, proving);
            }
            int start = -1, end = lines.size();
            String labelTok = target + ":";
            for (int i = 0; i < lines.size(); i++) {
                String core = coreLower(lines.get(i));
                if (core.equals(labelTok)) { if (start >= 0) return false; start = i; }
                else if (start >= 0 && isGlobalLabel(core)) { end = i; break; }
            }
            if (start < 0) return false;
            List<Instruction> code = new ArrayList<>();
            Map<String, Integer> labels = new HashMap<>();
            for (int i = start + 1; i < end; i++) {
                String core = coreLower(lines.get(i));
                Instruction n = parseCore(core);
                if (core.equals("end") || (core.contains("equ") && PATTERN_EQU.matcher(core).matches())) continue;
                if (!n.op().isEmpty()) code.add(n);
                if (hasUnstableBankOp(core)) return false;
                if (core.endsWith(":")) if (labels.put(core.substring(0, core.length() - 1), i) != null) return false;
                if (core.contains("xsp") && !(saveStackAdjustment(n) != 0
                        || PATTERN_CALLEE_XSP_READ.matcher(core).matches()
                        || PATTERN_CALLEE_XSP_WRITE.matcher(core).matches()
                        || (n.op().equals("lda") && !n.left().equals("xsp") && n.right().matches("xsp\\+\\d+")))) return false;
            }
            if (code.isEmpty() || !code.get(code.size() - 1).op().equals("ret")
                    || code.subList(0, code.size() - 1).stream().anyMatch(n -> n.op().equals("ret"))
                    || saveRemovalStackDepths(code, 0, code.size() - 1) == null) return false;
            return registerCopyDead(lines, start + 1, end, bytes, labels, null, proving);
        } finally {
            proving.remove(target);
        }
    }

    /** Strict whole-module call summary: no reads OR writes of these lanes,
     * no bank switches, opaque calls, traps or escaping stack addresses. */
    static boolean calleeLeavesBytesUntouched(List<String> lines, String target,
            Set<String> bytes, Set<String> visiting) {
        if (!isGlobalName(target) || !visiting.add(target)) return false;
        TrackedLines tl = lines instanceof TrackedLines t ? t : null;
        int start = -1, end = lines.size();
        FuncMeta meta = null;
        Set<String> labels;
        if (tl != null) {
            ModuleCache cache = tl.cache();
            int fi = cache.findCalleeFuncIndex(target);
            if (fi < 0) return false;
            meta = cache.meta(fi);
            start = meta.start;
            end = meta.end;
            if (meta.calleeSingleRetBalanced == null) {
                List<Instruction> calleeCode = new ArrayList<>();
                for (int i = start + 1; i < end; i++) {
                    Instruction n = meta.parsed(tl, i);
                    if (!n.op().isEmpty()) calleeCode.add(n);
                }
                meta.calleeSingleRetBalanced = !calleeCode.isEmpty()
                    && calleeCode.get(calleeCode.size() - 1).op().equals("ret")
                    && calleeCode.subList(0, calleeCode.size() - 1).stream().noneMatch(n -> n.op().equals("ret"))
                    && saveRemovalStackDepths(calleeCode, 0, calleeCode.size() - 1) != null;
            }
            if (!meta.calleeSingleRetBalanced) return false;
            labels = meta.labels.keySet();
        } else {
            String labelTok = target + ":";
            for (int i = 0; i < lines.size(); i++) {
                String core = coreLower(lines.get(i));
                if (core.equals(labelTok)) {
                    if (start >= 0) return false;
                    start = i;
                } else if (start >= 0 && isGlobalLabel(core)) { end = i; break; }
            }
            if (start < 0) return false;
            List<Instruction> calleeCode = new ArrayList<>();
            labels = new HashSet<>();
            for (int i = start + 1; i < end; i++) {
                String core = coreLower(lines.get(i));
                Instruction n = parseCore(core);
                if (!n.op().isEmpty()) calleeCode.add(n);
                if (core.endsWith(":")) labels.add(core.substring(0, core.length() - 1));
            }
            if (calleeCode.isEmpty() || !calleeCode.get(calleeCode.size() - 1).op().equals("ret")
                    || calleeCode.subList(0, calleeCode.size() - 1).stream().anyMatch(n -> n.op().equals("ret"))
                    || saveRemovalStackDepths(calleeCode, 0, calleeCode.size() - 1) == null) return false;
        }
        boolean returned = false;
        for (int i = start + 1; i < end; i++) {
            String core = meta != null ? meta.core(tl, i) : coreLower(lines.get(i));
            if (core.isEmpty() || core.endsWith(":")) continue;
            if (core.equals("ret")) { returned = true; continue; }
            Instruction n = meta != null ? meta.parsed(tl, i) : parseCore(core);
            String op = n.op();
            if (op.equals("call") || op.equals("calr")) {
                if (!calleeLeavesBytesUntouched(lines, n.left(), bytes, visiting)) return false;
                continue;
            }
            if (op.equals("jr") || op.equals("jrl") || op.equals("jp")) {
                if (!labels.contains(n.right().isEmpty() ? n.left() : n.right())) return false;
                continue;
            }
            Instruction eff = memoryImmediateEffect(n);
            if (!dataflowInstruction(eff, core) || !Collections.disjoint(operandBytes(core), bytes)
                    || core.contains("xsp") && !(core.startsWith("add xsp, ") && AsmOptimizer.parseAsmImmediate(n.right()).isPresent()
                        || !op.equals("lda") && !PATTERN_XSP_SLOT.matcher(core).replaceAll("").contains("xsp"))) return false;
        }
        visiting.remove(target);
        return returned;
    }

    /** Whole-module callee preservation proof: true when known direct
     *  callee `target` returns with every lane in `bytes` holding its entry value
     *  (saved/restored by mirrored push/pop pairs or never touched). Backed by
     *  memoized per-callee summaries; `visiting` is accepted for compatibility. */
    static boolean calleePreservesBytes(List<String> lines, String target,
            Set<String> bytes, Set<String> visiting) {
        if (bytes.isEmpty()) return true;
        return AsmOptimizerCalleeSummaries.of(lines).preservesPatterns(target, bytes);
    }

    /** Identifiers referenced by files `include`d by the module (null = unknown, which
     *  disables whole-module address-not-taken proofs such as caller-dead save removal). */
    static final java.util.concurrent.atomic.AtomicReference<Set<String>> EXTERNAL_SYMBOLS =
        new java.util.concurrent.atomic.AtomicReference<>(null);

    /** Remove mirrored saves for physically unused registers. Rebase only
     * incoming argument references; frame-local offsets remain unchanged. */
    static List<String> removeUnusedRegisterSaves(List<String> lines) {
        return removeUnusedRegisterSaves(lines, null, false);
    }

    /** Interprocedural save elimination: a mirrored callee save of register R in F is
     *  also removable when every reference to F in the module (and in its included
     *  files) is a direct `call/calr F` outside F, and R's lanes are dead after every
     *  such call site in its caller. F then clobbers R; its `function-abi` clobber list
     *  is extended accordingly. Disabled unless the include set is known. */
    static List<String> removeCallerDeadRegisterSaves(List<String> lines) {
        if (EXTERNAL_SYMBOLS.get() == null
                || !Boolean.parseBoolean(System.getProperty("ngpc.callerDeadSaves", "true"))) return workingCopy(lines);
        return removeUnusedRegisterSaves(lines, null, true);
    }

    /** Single-pass whole-module index for {@link #directCallSitesOnly}. */
    static final class DirectCallIndex {
        private final Map<String, Integer> defPos = new HashMap<>();
        private final Map<String, List<Integer>> callSites = new HashMap<>();
        private final Set<String> nonDirect = new HashSet<>();

        private DirectCallIndex() {}

        static DirectCallIndex build(List<String> lines) {
            DirectCallIndex idx = new DirectCallIndex();
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < lines.size(); i++) {
                String raw = lines.get(i);
                if (raw.indexOf('_') < 0) continue;
                String core = coreLower(raw);
                int len = core.length();
                if (len == 0) continue;
                seen.clear();
                Instruction parsed = null;
                for (int p = 0; p < len; ) {
                    if (!isIdentChar(core.charAt(p))) { p++; continue; }
                    int s = p++;
                    while (p < len && isIdentChar(core.charAt(p))) p++;
                    boolean hasUnder = false;
                    for (int k = s; k < p; k++) if (core.charAt(k) == '_') { hasUnder = true; break; }
                    if (!hasUnder) continue;
                    String tok = core.substring(s, p);
                    if (!seen.add(tok)) continue;
                    if (s == 0 && p == len - 1 && core.charAt(len - 1) == ':') {
                        if (idx.defPos.putIfAbsent(tok, i) != null) idx.nonDirect.add(tok);
                        continue;
                    }
                    if (parsed == null) parsed = parseCore(core);
                    if ((parsed.op().equals("call") || parsed.op().equals("calr"))
                            && parsed.left().equals(tok) && parsed.right().isEmpty()) {
                        idx.callSites.computeIfAbsent(tok, k -> new ArrayList<>()).add(i);
                    } else {
                        idx.nonDirect.add(tok);
                    }
                }
            }
            return idx;
        }

        List<Integer> directCallSitesOnly(String name, int fnStart, int fnEnd, Set<String> ext) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (ext == null || ext.contains(lower) || nonDirect.contains(lower)) return null;
            Integer def = defPos.get(lower);
            if (def != null && def != fnStart) return null;
            List<Integer> sites = callSites.get(lower);
            if (sites == null || sites.isEmpty()) return null;
            for (int s : sites) if (s > fnStart && s < fnEnd) return null;
            return sites;
        }
    }

    /** Direct call sites of global `name`, or null if any other reference exists
     *  (address taken, tail jump, data, include file) or a call is inside the function itself. */
    static List<Integer> directCallSitesOnly(List<String> lines, String name, int fnStart, int fnEnd) {
        return directCallSitesOnly(lines, name, fnStart, fnEnd, EXTERNAL_SYMBOLS.get());
    }

    /** As above with an explicit set of symbols referenced outside {@code lines} (null = unknown). */
    static List<Integer> directCallSitesOnly(List<String> lines, String name, int fnStart, int fnEnd, Set<String> ext) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (ext == null || ext.contains(lower)) return null;
        List<Integer> sites = new ArrayList<>();
        String label = lower + ":";
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            if (raw.indexOf('_') < 0) continue;
            String core = coreLower(raw);
            if (!core.contains(lower)) continue;
            if (core.equals(label)) { if (i != fnStart) return null; continue; }
            boolean mentions = false;
            int p = core.indexOf(lower);
            while (p >= 0) {
                boolean leftOk = p == 0 || !isIdentChar(core.charAt(p - 1));
                int q = p + lower.length();
                boolean rightOk = q >= core.length() || !isIdentChar(core.charAt(q));
                if (leftOk && rightOk) { mentions = true; break; }
                p = core.indexOf(lower, p + 1);
            }
            if (!mentions) continue;
            Instruction n = parseCore(core);
            if (!(n.op().equals("call") || n.op().equals("calr")) || !n.left().equals(lower) || !n.right().isEmpty()) return null;
            if (i > fnStart && i < fnEnd) return null;
            sites.add(i);
        }
        return sites.isEmpty() ? null : sites;
    }

    /** Local assembler label token -> (enclosing global-label scope start -> true if the
     *  scope defines the label, false if it only references it). A reference in another
     *  global function that defines its own copy of the label belongs to that function's
     *  local scope and cannot enter this function. Built once per pass. */
    private static Map<String, Map<Integer, Boolean>> buildLocalLabelScopes(List<String> lines) {
        Map<String, Map<Integer, Boolean>> scopes = new HashMap<>();
        int scope = 0;
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            if (isGlobalLabelRaw(raw)) scope = i;
            int dot = raw.indexOf('.');
            if (dot < 0) continue;
            int semi = raw.indexOf(';');
            if (semi >= 0 && dot > semi) continue;
            String core = coreLower(raw);
            int n = core.length();
            for (int p = 0; p < n; ) {
                if (!isIdentChar(core.charAt(p))) { p++; continue; }
                int s = p++;
                while (p < n && isIdentChar(core.charAt(p))) p++;
                if (core.charAt(s) != '.') continue;
                boolean def = s == 0 && p == n - 1 && core.charAt(n - 1) == ':';
                scopes.computeIfAbsent(core.substring(s, p), k -> new HashMap<>()).merge(scope, def, Boolean::logicalOr);
            }
        }
        return scopes;
    }

    /** True if local label `label` is referenced from a scope other than `funcStart`'s
     *  that does not define its own copy. */
    private static boolean hasUnscopedExternalLocalLabelRef(Map<String, Map<Integer, Boolean>> scopes,
            int funcStart, String label) {
        Map<Integer, Boolean> m = scopes.get(label.toLowerCase(Locale.ROOT));
        if (m == null) return false;
        for (var e : m.entrySet()) if (e.getKey() != funcStart && !e.getValue()) return true;
        return false;
    }

    private static List<String> removeUnusedRegisterSaves(List<String> lines, Set<String> functions) {
        return removeUnusedRegisterSaves(lines, functions, false);
    }

    private static List<String> removeUnusedRegisterSaves(List<String> lines, Set<String> functions, boolean callerDead) {
        List<String> out = callerDead ? new TrackedLines(lines) : workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Map<String, Integer> totalTokenLines = null;
        Map<String, Map<Integer, Boolean>> localScopes = null;
        DirectCallIndex callIndex = null;
        Set<String> tokenScratch = new HashSet<>();
        for (int end = out.size(), start = end - 1; start >= 0; start--) {
            if (!isGlobalLabelRaw(out.get(start))) continue;
            if (functions != null && !functions.contains(parsedAt(out, start).op())) { end = start; continue; }
            List<Integer> callSites = null;
            String callerDeadFn = null;
            if (callerDead) {
                if (callIndex == null) callIndex = DirectCallIndex.build(out);
                String fname = coreLower(out.get(start));
                callerDeadFn = fname.substring(0, fname.length() - 1);
                callSites = callIndex.directCallSitesOnly(callerDeadFn, start, end, EXTERNAL_SYMBOLS.get());
                if (callSites == null) { end = start; continue; }
            }
            List<Integer> positions = new ArrayList<>();
            List<Instruction> code = new ArrayList<>();
            for (int i = start + 1; i < end; i++) {
                // A named allocation fence or END terminates this function even
                // when there is no following global label in the module.
                if (out.get(i).startsWith(AsmOptimizer.PROTECTED_END)) break;
                Instruction n = parsedAt(out, i);
                if (n.op().equals("end")) break;
                if (!n.op().isEmpty()) { positions.add(i); code.add(n); }
            }
            int count = 0, savedBytes = 0;
            while (count < code.size() && code.get(count).op().equals("push")
                    && !registerBytes(code.get(count).left()).isEmpty()) {
                savedBytes += registerBytes(code.get(count).left()).size(); count++;
            }
            int last = code.size() - 1, popStart = last - count;
            if (count == 0 || last < count || !code.get(last).op().equals("ret")) { end = start; continue; }
            boolean safe = true;
            for (int i = 0; i < count; i++)
                safe &= code.get(last - 1 - i).equals(new Instruction("pop", code.get(i).left(), ""));
            int frame = 0, extra = 0, body = count, bodyEnd = popStart;
            int frameDelta = body < bodyEnd ? saveStackAdjustment(code.get(body)) : 0;
            if (frameDelta < 0) {
                frame = -frameDelta; body++;
                bodyEnd--;
                extra = bodyEnd >= body ? frameReleaseExtra(code.get(bodyEnd), frame) : -1;
                safe &= extra >= 0;
            }
            // A jump/address reference from outside the body must not enter
            // halfway through a relocated stack context (including the pops).
            if (safe) {
                List<String> bodyLabels = null;
                for (int i = count; i < code.size(); i++) {
                    if (code.get(i).op().endsWith(":")) {
                        if (bodyLabels == null) bodyLabels = new ArrayList<>();
                        bodyLabels.add(code.get(i).op().substring(0, code.get(i).op().length() - 1));
                    }
                }
                if (bodyLabels != null) {
                    if (totalTokenLines == null) totalTokenLines = countIdentLines(out, true);
                    Map<String, Integer> localTokenLines = new HashMap<>();
                    for (int p : positions) addIdentTokensOnLine(out.get(p), true, localTokenLines, 1, tokenScratch);
                    for (String label : bodyLabels) {
                        boolean hasOther;
                        if (isAllIdentChars(label)) {
                            int local = localTokenLines.getOrDefault(label, 0);
                            int total = totalTokenLines.getOrDefault(label, 0);
                            hasOther = local != total;
                        } else {
                            Pattern ref = Pattern.compile("(?<![\\w.$])" + Pattern.quote(label) + "(?![\\w.$])", Pattern.CASE_INSENSITIVE);
                            long local = positions.stream().filter(p -> ref.matcher(stripComment(out.get(p))).find()).count();
                            long total = out.stream().filter(l -> ref.matcher(stripComment(l)).find()).count();
                            hasOther = local != total;
                        }
                        if (hasOther && (!label.startsWith(".")
                                || hasUnscopedExternalLocalLabelRef(
                                    localScopes != null ? localScopes : (localScopes = buildLocalLabelScopes(out)), start, label))) {
                            safe = false; break;
                        }
                    }
                }
            }
            if (!safe) { end = start; continue; }
            Set<Integer> removed = new HashSet<>();
            Map<Integer, String> narrowed = new HashMap<>();
            List<String> callerDeadRegs = new ArrayList<>();
            int removedBytes = 0;
            for (int saved = 0; saved < count; saved++) {
                Set<String> bytes = registerBytes(code.get(saved).left());
                boolean unused = savedBytesUnused(out, positions, code, body, bodyEnd, bytes);
                if (!unused && callerDead
                        && AsmOptimizerCalleeSummaries.of(out).doesNotReadEntry(callerDeadFn, bytes)) {
                    boolean deadEverywhere = true;
                    boolean allowRetProof = callSites.size() <= 24;
                    for (int site : callSites) {
                        if (!lanesDeadAfterInFunction(out, site, bytes, allowRetProof ? new HashSet<>() : null)) { deadEverywhere = false; break; }
                    }
                    unused = deadEverywhere;
                    if (unused) callerDeadRegs.add(code.get(saved).left());
                }
                if (unused) {
                    removed.add(positions.get(saved)); removed.add(positions.get(last - 1 - saved));
                    removedBytes += bytes.size();
                } else if (bytes.size() == 4) {
                    String wide = code.get(saved).left();
                    String narrow = wide.matches("x(?:wa|bc|de|hl)[0-3]") ? "r" + wide.substring(1) : wide.substring(1);
                    Set<String> low = registerBytes(narrow), upper = new HashSet<>(bytes);
                    upper.removeAll(low);
                    boolean upperUnused = low.size() == 2 && savedBytesUnused(out, positions, code, body, bodyEnd, upper);
                    if (!upperUnused && callerDead && low.size() == 2
                            && AsmOptimizerCalleeSummaries.of(out).doesNotReadEntry(callerDeadFn, upper)) {
                        boolean deadEverywhere = true;
                        boolean allowRetProof = callSites.size() <= 24;
                        for (int site : callSites) {
                            if (!lanesDeadAfterInFunction(out, site, upper, allowRetProof ? new HashSet<>() : null)) { deadEverywhere = false; break; }
                        }
                        if (deadEverywhere) {
                            upperUnused = true;
                            callerDeadRegs.add(wide);
                        }
                    }
                    if (upperUnused) {
                        int push = positions.get(saved), pop = positions.get(last - 1 - saved);
                        narrowed.put(push, emit(out.get(push), "push " + narrow));
                        narrowed.put(pop, emit(out.get(pop), "pop " + narrow));
                        removedBytes += 2;
                    }
                }
            }
            if (removedBytes > 0) {
                Map<Integer, Integer> depth = saveRemovalStackDepths(code, body, bodyEnd, extra);
                Map<Integer, String> rewritten = new HashMap<>(narrowed);
                if (depth == null) safe = false;
                if (frame > 0 && code.get(count).op().equals("add")) {
                    safe &= flagsDeadAlongSuccessors(out, positions.get(count))
                        || (callerDead ? saveFlagsKilledBeforeReadFull(out, positions.get(count) + 1)
                            : saveFlagsKilledBeforeRead(out, positions.get(count) + 1, new HashSet<>()));
                }
                if (frame > 0 && code.get(popStart - 1).op().equals("add")) {
                    safe &= returnFlagsDeadAtCallers(out, out.get(start).split(";", 2)[0].strip().replaceFirst(":$", ""), true, callerDead);
                }
                int escaped = safe && frame > 0
                    ? escapedFrameBytes(out, start, code, positions, count, popStart - 1, frame, depth)
                    : -1;
                if (safe) for (int i = body; i < bodyEnd; i++) {
                    Instruction n = code.get(i);
                    String raw = out.get(positions.get(i)), core = raw.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                    if (!depth.containsKey(i)) continue;
                    if (n.op().equals("lda") && core.contains("xsp")) {
                        if (n.left().equals("xsp") && saveStackAdjustment(n) != 0) continue;
                        if (escaped <= 0) { safe = false; break; }
                        // escapedFrameBytes already proved 0 <= offset - depth < escaped <= frame,
                        // strictly below saved registers [frame .. frame + savedBytes) and unchanged by save removal.
                        continue;
                    }
                    if (n.op().equals("ld") && !n.left().contains("xsp") && n.right().equals("xsp")) {
                        if (escaped <= 0) { safe = false; break; }
                        continue;
                    }
                    String withoutMemory = core.replaceAll("\\(xsp\\+\\d+\\)", "");
                    if (withoutMemory.contains("xsp") && saveStackAdjustment(n) == 0) { safe = false; break; }
                    if (core.matches("add xsp, -?\\d+") && !flagsDeadAlongSuccessors(out, positions.get(i))
                            && !(callerDead ? saveFlagsKilledBeforeReadFull(out, positions.get(i) + 1)
                                : saveFlagsKilledBeforeRead(out, positions.get(i) + 1, new HashSet<>()))) { safe = false; break; }
                    Matcher offsets = Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(raw);
                    StringBuffer result = new StringBuffer();
                    while (offsets.find()) {
                        int offset = Integer.parseInt(offsets.group(1)), normalized = offset - depth.get(i);
                        if (normalized >= frame && normalized < frame + savedBytes + 4) { safe = false; break; }
                        if (normalized < frame && normalized >= 0) {
                            // A local access must not straddle the frame/saves boundary.
                            int width = stackAccessWidth(n);
                            if (width == 0 || normalized + width > frame) { safe = false; break; }
                        }
                        int changed = normalized >= frame + savedBytes + 4 ? offset - removedBytes : offset;
                        if (changed < 0 || changed > 32767) { safe = false; break; }
                        offsets.appendReplacement(result, Matcher.quoteReplacement("(xsp+" + changed + ")"));
                    }
                    offsets.appendTail(result);
                    rewritten.put(positions.get(i), result.toString());
                }
                if (safe) {
                    for (var entry : rewritten.entrySet()) {
                        if (totalTokenLines != null) {
                            addIdentTokensOnLine(out.get(entry.getKey()), true, totalTokenLines, -1, tokenScratch);
                            addIdentTokensOnLine(entry.getValue(), true, totalTokenLines, 1, tokenScratch);
                        }
                        out.set(entry.getKey(), entry.getValue());
                    }
                    for (int i = end - 1; i > start; i--) if (removed.contains(i)) {
                        if (totalTokenLines != null) {
                            addIdentTokensOnLine(out.get(i), true, totalTokenLines, -1, tokenScratch);
                        }
                        removeInstruction(out, i);
                    }
                    if (!removed.isEmpty()) callIndex = null;
                    if (!callerDeadRegs.isEmpty()) {
                        for (int i = start + 1; i < Math.min(out.size(), start + 3); i++) {
                            String raw = out.get(i);
                            int c = raw.indexOf("clobbers=");
                            if (!raw.stripLeading().startsWith("; function-abi:") || c < 0) continue;
                            int e = c + 9;
                            while (e < raw.length() && !Character.isWhitespace(raw.charAt(e))) e++;
                            List<String> regs = new ArrayList<>(List.of(raw.substring(c + 9, e).split(",")));
                            for (String r : callerDeadRegs) if (!regs.contains(r)) regs.add(r);
                            out.set(i, raw.substring(0, c + 9) + String.join(",", regs) + raw.substring(e));
                            break;
                        }
                    }
                }
            }
            end = start;
        }
        return out;
    }

    /** Consume an unmodified index before its destructive scaled-address use.
     * Only immediate arithmetic and two disjoint private frame stores move;
     * no memory reads, labels, status/bank operations or arbitrary scheduling.
     * The changed accumulator, removed save and outgoing flags must be dead. */
    static List<String> scheduleIndependentAddressComputations(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 8; i >= 0; i--) {
            List<Instruction> n = new ArrayList<>();
            for (int j = 0; j < 8; j++) n.add(parsedAt(out, i + j));
            String temp = n.get(0).left(), index = n.get(0).right(), dest = n.get(5).left();
            if (!n.get(0).op().equals("ld") || width(index) != 32
                    || !disjoint(temp, index) || !disjoint(dest, index) || !disjoint(dest, temp)
                    || !n.get(1).op().matches("sla|sll|srl|sra") || !n.get(1).right().equals(index)
                    || AsmOptimizer.parseAsmImmediate(n.get(1).left()).orElse(-1) < 1
                    || AsmOptimizer.parseAsmImmediate(n.get(1).left()).orElse(-1) > 16
                    || !n.get(2).op().equals("add") || !n.get(2).left().equals(index)
                    || AsmOptimizer.parseAsmImmediate(n.get(2).right()).isEmpty()
                    || !n.get(3).op().equals("ld") || !n.get(3).right().equals(index)
                    || !stackMemory(n.get(3).left())
                    || !n.get(4).equals(new Instruction("ld", index, temp))
                    || !n.get(5).op().equals("ld") || AsmOptimizer.parseAsmImmediate(n.get(5).right()).isEmpty()
                    || !n.get(6).equals(new Instruction("add", dest, index))
                    || !n.get(7).op().equals("ld") || !n.get(7).right().equals(dest)
                    || !stackMemory(n.get(7).left())) continue;
            String first = n.get(3).left(), second = n.get(7).left();
            int a = Integer.parseInt(first.substring(5, first.length() - 1));
            int b = Integer.parseInt(second.substring(5, second.length() - 1));
            if (Math.abs(a - b) < 4 || !privateFixedFrameCell(out, i, first, 4)
                    || !privateFixedFrameCell(out, i, second, 4)
                    || !lanesDeadAfterInFunction(out, i + 7, registerBytes(temp))
                    || !lanesDeadAfterInFunction(out, i + 7, registerBytes(index))
                    || !flagsDeadAlongSuccessors(out, i + 7)) continue;
            List<String> replacement = new ArrayList<>();
            // Keep comments attached to their instructions (including removed copies).
            for (int j : new int[]{0, 5, 6, 7, 1, 2, 3, 4}) {
                String raw = out.get(i + j);
                if (j == 0 || j == 4) {
                    int comment = raw.indexOf(';');
                    if (comment >= 0) replacement.add("\t" + raw.substring(comment));
                } else replacement.add(raw);
            }
            out.subList(i, i + 8).clear();
            out.addAll(i, replacement);
        }
        return out;
    }

    // Restrict spill elimination to fixed private cells whose only accesses
    // are the specified full-width LDs. Partial/overlapping accesses count too.
    private static boolean exclusivePointerCell(List<String> lines, int position, String cell, Set<Integer> allowed) {
        if (!stackMemory(cell) || !privateFixedFrameCell(lines, position, cell, 4)) return false;
        int offset = Integer.parseInt(cell.substring(5, cell.length() - 1));
        int start = position;
        while (start >= 0 && !lines.get(start).split(";", 2)[0].strip().matches("_[\\w.$]+:")) start--;
        boolean allocated = false, released = false;
        long frame = 0;
        for (int j = start + 1; j < lines.size(); j++) {
            String core = lines.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (core.matches("_[\\w.$]+:")) break;
            Instruction n = parsedAt(lines, j);
            if (core.matches(".*\\b(?:sr|rfp|f)\\b.*") || n.op().matches("incf|decf|ldf|ex|exx")) return false;
            if (n.left().equals("xsp") && n.op().equals("add")) {
                long amount = AsmOptimizer.parseAsmImmediate(n.right()).orElse(0);
                if (!allocated && amount < 0) { allocated = true; frame = -amount; }
                else if (allocated && !released && amount == frame) released = true;
                else return false;
            } else if (allocated && !released && (n.op().matches("pushw?|pop|call|calr|swi")
                    || n.left().equals("xsp") || n.right().equals("xsp"))) return false;
            for (String operand : List.of(n.left(), n.right())) {
                if (!stackMemory(operand)) continue;
                if (!allocated || released) return false;
                int at = Integer.parseInt(operand.substring(5, operand.length() - 1));
                int bytes = n.op().equals("ld") ? width(operand.equals(n.left()) ? n.right() : n.left()) / 8
                    : n.op().matches("add|sub|adc|sbc|and|or|xor|cp") && operand.equals(n.right()) ? width(n.left()) / 8 : 0;
                if (bytes == 0) return false;
                if (at < offset + 4 && offset < at + bytes
                        && (!allowed.contains(j) || at != offset || bytes != 4)) return false;
            }
        }
        return true;
    }

    private static boolean pointerGapSafe(List<String> lines, int first, int end, String pointer) {
        for (int j = first; j < end; j++) {
            String core = lines.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (core.isEmpty()) continue;
            Instruction n = parsedAt(lines, j);
            if (!dataflowInstruction(n, core) || n.op().matches("pushw?|pop")
                    || !Collections.disjoint(operandBytes(core), registerBytes(pointer))
                    || mentions(core, "xsp") && !core.contains("(xsp+")) return false;
        }
        return true;
    }

    /** Keep an ordinary pointer available across repeated private-cell loads.
     * The cell remains in place; other independent lifetimes are unaffected. */
    static List<String> eliminateAvailablePointerReloads(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)
                || !Boolean.parseBoolean(System.getProperty("ngpc.availablePointerReloads", "true"))) return out;
        for (int i = out.size() - 1; i >= 0; i--) {
            Instruction seed = parsedAt(out, i);
            if (!seed.op().equals("ld")) continue;
            String pointer = stackMemory(seed.left()) ? seed.right() : seed.left();
            String cell = stackMemory(seed.left()) ? seed.left() : seed.right();
            if (!pointer.matches("x(?:wa|bc|de|hl|ix|iy|iz)") || !stackMemory(cell)
                    || !privateFixedFrameCell(out, i, cell, 4)) continue;
            int offset = Integer.parseInt(cell.substring(5, cell.length() - 1));
            Set<Integer> cellBytes = Set.of(offset,offset+1,offset+2,offset+3);
            // A later status change invalidates ordinary/absolute bank identities
            // for the whole function, not merely this bounded window.
            boolean stable = true;
            int begin = i;
            while (begin >= 0 && !parsedAt(out, begin).op().matches("_[\\w.$]+:")) begin--;
            for (int k = begin + 1; k < out.size(); k++) {
                String core = out.get(k).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                if (core.matches("_[\\w.$]+:")) break;
                if (core.matches(".*\\b(?:sr|rfp|f)\\b.*") || core.matches("(?:incf|decf|ldf|ex|exx)\\b.*")) stable = false;
            }
            if (!stable) continue;
            Set<String> lanes = registerBytes(pointer);
            for (int j = i + 1; j < out.size() && j <= i + 48; j++) {
                String core = out.get(j).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                if (core.isEmpty()) continue;
                Instruction n = parsedAt(out, j);
                if (!dataflowInstruction(n,core) || n.op().matches("pushw?|pop|mul|muls|div|divs")
                        || n.left().equals("xsp") || n.right().equals("xsp")) break;
                if (n.equals(new Instruction("ld",pointer,cell))) {
                    boolean comment = out.get(j).contains(";");
                    removeInstruction(out,j);
                    // A retained comment occupies the same index; a removed
                    // instruction shifts the next one into it.
                    if (!comment) j--;
                    continue;
                }
                Set<Integer> access = stackAccessBytes(n);
                if (access == null) break;
                if (stackMemory(n.left()) && !Collections.disjoint(access,cellBytes)) break;
                Set<String> written;
                if (n.op().matches("cp|bit|nop")) continue;
                if (n.op().equals("ld") && n.left().startsWith("(")) written = Set.of();
                else if (n.op().equals("ld") || n.op().equals("lda")) written = operandBytes(n.left());
                // Count/condition-first instructions write their second operand.
                // Missing this invalidated the pointer proof after address shifts
                // and could remove a reload needed by backward tile scrolling.
                else if (n.op().matches("inc|dec|sla|sra|srl|scc")) written = operandBytes(n.right());
                else written = operandBytes(n.left());
                if (!Collections.disjoint(written,lanes)) break;
            }
        }
        return out;
    }

    /** A reused cell is removable only for this store's lifetime. Keep the
     * whole-frame stack/bank restrictions, then prove no overlapping accesses
     * before the consumer and a kill on every successor after it. */
    private static boolean deadDerivedPointerLifetime(List<String> lines, int store, int load, String cell) {
        if (!Boolean.parseBoolean(System.getProperty("ngpc.derivedPointerLifetimes", "true"))
                || !privateFixedFrameCell(lines, store, cell, 4)) return false;
        int offset = Integer.parseInt(cell.substring(5, cell.length() - 1));
        int begin = store;
        while (begin >= 0 && !lines.get(begin).split(";", 2)[0].strip().matches("_[\\w.$]+:")) begin--;
        int end = begin + 1, release = -1;
        long frame = 0;
        boolean allocated = false;
        int temporaryDepth = 0;
        Map<String, Integer> labels = new HashMap<>();
        for (; end < lines.size(); end++) {
            String core = lines.get(end).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (core.matches("_[\\w.$]+:")) break;
            Instruction n = parsedAt(lines, end);
            if (core.endsWith(":")) {
                if (labels.put(core.substring(0, core.length() - 1), end) != null) return false;
            }
            if (core.matches(".*\\b(?:sr|rfp|f)\\b.*") || n.op().matches("incf|decf|ldf|ex|exx")) return false;
            // Permit unrelated straight-line balanced register saves, but do
            // not interpret frame offsets or CFG edges at displaced XSP.
            if (allocated && release < 0 && n.op().matches("push|pop") && width(n.left()) > 0) {
                if (end >= store && end <= load) return false;
                temporaryDepth += (n.op().equals("push") ? 1 : -1) * width(n.left()) / 8;
                if (temporaryDepth < 0) return false;
                continue;
            }
            if (temporaryDepth != 0 && (core.endsWith(":") || core.contains("xsp")
                    || n.op().matches("jr|jrl|jp|call|calr|ret|swi"))) return false;
            if (n.op().equals("add") && n.left().equals("xsp")) {
                long amount = AsmOptimizer.parseAsmImmediate(n.right()).orElse(0);
                if (!allocated && amount < 0) { allocated = true; frame = -amount; }
                else if (allocated && release < 0 && amount == frame) release = end;
                else return false;
            } else if (allocated && release < 0 && (n.op().matches("pushw?|pop|call|calr|swi")
                    || n.left().equals("xsp") || n.right().equals("xsp"))) return false;
        }
        if (release <= load || frame < offset + 4 || temporaryDepth != 0) return false;
        for (int j = store + 1; j < load; j++) {
            String core = lines.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (core.isEmpty()) continue;
            Instruction n = parsedAt(lines, j);
            Set<Integer> access = stackAccessBytes(n);
            if (!dataflowInstruction(n, core) || access == null || !Collections.disjoint(
                    access, Set.of(offset, offset + 1, offset + 2, offset + 3))) return false;
        }
        return privateBytesKilled(lines, load + 1, release, labels,
            Set.of(offset, offset + 1, offset + 2, offset + 3), new HashSet<>());
    }

    /** Null means an unsupported-width stack access, not an empty access. */
    private static Set<Integer> stackAccessBytes(Instruction n) {
        Set<Integer> bytes = new HashSet<>();
        for (String operand : List.of(n.left(), n.right())) {
            if (!stackMemory(operand)) continue;
            int at = Integer.parseInt(operand.substring(5, operand.length() - 1));
            int size = n.op().equals("ld") ? width(operand.equals(n.left()) ? n.right() : n.left()) / 8
                : n.op().matches("add|sub|adc|sbc|and|or|xor|cp") && operand.equals(n.right()) ? width(n.left()) / 8 : 0;
            if (size == 0) return null;
            for (int b = at; b < at + size; b++) bytes.add(b);
        }
        return bytes;
    }

    private static boolean privateBytesKilled(List<String> lines, int position, int release,
            Map<String, Integer> labels, Set<Integer> pending, Set<Integer> path) {
        Set<Integer> remaining = new HashSet<>(pending);
        Set<Integer> seen = new HashSet<>(path);
        for (int j = position; j <= release; j++) {
            if (remaining.isEmpty() || j == release) return true;
            if (!seen.add(j)) return false; // A cycle without a kill is not dead.
            String core = lines.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            Instruction n = parsedAt(lines, j);
            if (core.isEmpty() || core.startsWith(".") && core.endsWith(":")) continue;
            if (n.op().matches("jr|jrl|jp")) {
                Integer target = labels.get(n.right().isEmpty() ? n.left() : n.right());
                if (target == null || target > release) return false;
                if (!privateBytesKilled(lines, target, release, labels, remaining, seen)) return false;
                if (n.right().isEmpty()) return true;
                continue;
            }
            if (!dataflowInstruction(n, core) || n.op().matches("pushw?|pop")) return false;
            Set<Integer> access = stackAccessBytes(n);
            if (access == null) return false;
            if (n.op().equals("ld") && stackMemory(n.left()) && width(n.right()) > 0)
                remaining.removeAll(access);
            else if (!Collections.disjoint(access, remaining)) return false;
        }
        return false;
    }

    /** Keep a spilled pointer in its consumer register across an untouched gap.
     * Both removed accesses must be the only uses of a private four-byte cell. */
    static List<String> forwardPrivatePointerSpills(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 1; i >= 0; i--) {
            Instruction store = parsedAt(out, i);
            if (!store.op().equals("ld") || !stackMemory(store.left()) || width(store.right()) != 32) continue;
            for (int j = i + 1; j < out.size() && j <= i + 16; j++) {
                Instruction load = parsedAt(out, j);
                if (load.op().equals("ld") && load.right().equals(store.left())
                        && disjoint(load.left(), store.right()) && width(load.left()) == 32
                        && pointerGapSafe(out, i + 1, j, load.left())
                        && exclusivePointerCell(out, i, store.left(), Set.of(i, j))) {
                    out.set(i, emit(out.get(i), "ld " + load.left() + ", " + store.right()));
                    removeInstruction(out, j);
                    break;
                }
                String core = out.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (!core.isEmpty() && (!dataflowInstruction(load, core) || load.op().matches("pushw?|pop")
                        || load.left().equals("xsp"))) break;
            }
        }
        return out;
    }

    /** LD P,base; INC K,P; spill P; LD P,base; ...; reload P; LD (P),V
     * becomes LD P,base; ...; LD (P+K),V. Preserve the effective memory
     * access and require changed pointer bytes and increment flags dead. */
    static List<String> foldPrivateDerivedPointers(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 4; i >= 0; i--) {
            Instruction base = parsedAt(out, i), inc = parsedAt(out, i + 1);
            Instruction spill = parsedAt(out, i + 2), reset = parsedAt(out, i + 3);
            String pointer = base.left();
            long offset = AsmOptimizer.parseAsmImmediate(inc.left()).orElse(-1);
            if (!base.op().equals("ld") || width(pointer) != 32 || !stackMemory(base.right())
                    || !inc.op().equals("inc") || !inc.right().equals(pointer) || offset < 1 || offset > 8
                    || !spill.op().equals("ld") || !spill.right().equals(pointer) || !stackMemory(spill.left())
                    || !reset.equals(base) || !flagsDeadAlongSuccessors(out, i + 1)) continue;
            // Removing the spill/reset must not change the base loaded by the
            // reset. Partially overlapping four-byte cells are unsafe too.
            int baseOffset = Integer.parseInt(base.right().substring(5, base.right().length() - 1));
            int spillOffset = Integer.parseInt(spill.left().substring(5, spill.left().length() - 1));
            if (Math.abs(baseOffset - spillOffset) < 4) continue;
            for (int j = i + 4; j + 1 < out.size() && j <= i + 20; j++) {
                Instruction reload = parsedAt(out, j), use = parsedAt(out, j + 1);
                if (reload.equals(new Instruction("ld", pointer, spill.left()))
                        && use.op().equals("ld") && (use.left().equals("(" + pointer + ")")
                            || use.left().equals("(" + pointer + "+0)"))
                        && width(use.right()) > 0 && !mentions(use.right(), pointer)
                        && (exclusivePointerCell(out, i + 2, spill.left(), Set.of(i + 2, j))
                            || deadDerivedPointerLifetime(out, i + 2, j, spill.left()))) {
                    boolean dead = lanesDeadAfterInFunction(out, j + 1, registerBytes(pointer));
                    if (!dead && !Boolean.parseBoolean(System.getProperty("ngpc.liveDerivedPointers", "false"))) break;
                    if (dead) {
                        out.set(j + 1, emit(out.get(j + 1), "ld (" + pointer + "+" + offset + "), " + use.right()));
                        removeInstruction(out, j);
                    } else {
                        // Wide INC is flag-neutral. Retain the original final
                        // pointer value, but only after the displaced store.
                        out.set(j, emit(out.get(j), "ld (" + pointer + "+" + offset + "), " + use.right()));
                        out.set(j + 1, emit(out.get(j + 1), "inc " + offset + ", " + pointer));
                    }
                    for (int k : new int[]{i + 3, i + 2, i + 1}) removeInstruction(out, k);
                    break;
                }
                // Stores through the unchanged base are allowed; they do not
                // modify P. All other mentions of P conservatively stop us.
                String core = out.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                boolean baseStore = reload.op().equals("ld") && (reload.left().equals("(" + pointer + ")")
                        || reload.left().equals("(" + pointer + "+0)")) && width(reload.right()) > 0
                        && !mentions(reload.right(), pointer);
                if (!baseStore && !pointerGapSafe(out, j, j + 1, pointer)) break;
            }
        }
        return out;
    }

    /** Move a private frame slot into a register the function already saves but no
     *  longer mentions. The slot must be accessed only by exact-width plain register
     *  loads/stores, the frame address must not escape, and every callee must
     *  preserve the register. Accesses become register copies (LD keeps flags);
     *  compactPrivateLeafFrames then shrinks or removes the frame. */
    static List<String> promoteFrameSlotsToSavedRegisters(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int start = out.size() - 1; start >= 0; start--) {
            if (!isGlobalLabelRaw(out.get(start))) continue;
            int end = start + 1;
            while (end < out.size() && !isGlobalLabelRaw(out.get(end))) end++;
            if (protectedFunction(out, start, end) || !frameAddressUnescaped(out, start)) continue;
            List<Integer> positions = new ArrayList<>();
            List<Instruction> code = new ArrayList<>();
            boolean stable = true;
            for (int j = start + 1; j < end; j++) {
                String core = coreLower(out.get(j));
                if (core.isEmpty() || EQU_LINE.matcher(core).matches()) continue;
                if (hasUnstableBankOp(core)) stable = false;
                positions.add(j); code.add(analysisParsedAt(out, j));
            }
            if (!stable) continue;
            int allocation = 0;
            List<String> saved = new ArrayList<>();
            while (allocation < code.size() && code.get(allocation).op().equals("push")
                    && !registerBytes(code.get(allocation).left()).isEmpty())
                saved.add(code.get(allocation++).left());
            if (allocation >= code.size()) continue;
            int frame = parseFrameAlloc(code.get(allocation));
            int last = code.size() - 1;
            if (frame <= 0 || !isFrameReturn(code.get(last))) continue;
            int release = last - 1 - saved.size();
            if (release <= allocation) continue;
            boolean mirrored = true;
            for (int k = 0; k < saved.size(); k++)
                if (!code.get(last - 1 - k).equals(new Instruction("pop", saved.get(k), ""))) mirrored = false;
            int extra = frameReleaseExtra(code.get(release), frame);
            if (!mirrored || extra < 0) continue;
            Map<Integer, Integer> depth = saveRemovalStackDepths(code, allocation + 1, release, extra);
            if (depth == null) continue;
            // Frame accesses: {normalized offset, width, plain-register-ld ? 1 : 0, code index}.
            List<int[]> accesses = new ArrayList<>();
            Set<String> mentioned = new HashSet<>();
            List<String> callees = new ArrayList<>();
            boolean safe = true;
            for (int k = allocation + 1; k < release && safe; k++) {
                Instruction n = code.get(k);
                String core = analysisCore(out.get(positions.get(k)));
                if (core.endsWith(":") || n.op().matches("jr|jrl|jp|djnz")) {
                    if (n.op().equals("djnz")) mentioned.addAll(registerBytes(n.right().isEmpty() ? "b" : n.left()));
                    continue;
                }
                Integer d = depth.get(k);
                if (d == null) { safe = false; break; }
                if (n.op().matches("call|calr")) {
                    boolean noReturn = continuesIntoSelfLoop(code, k) && d == 0;
                    if (!noReturn && !callsUseOnlyStackArguments(out, n.left(), d, new HashSet<>())) safe = false;
                    if (!noReturn) callees.add(n.left());
                    continue;
                }
                if (n.op().matches("ret|reti") || (n.op().equals("lda") && core.contains("xsp"))) { safe = false; break; }
                if (!frameOpaqueButStackFree(n, core) && !dataflowInstruction(memoryImmediateEffect(n), core)) { safe = false; break; }
                if (STACK_REGISTER_TOKEN.matcher(core.replaceAll("\\(xsp\\+\\d+\\)", "")).find()
                        && saveStackAdjustment(n) == 0) { safe = false; break; }
                if (n.op().matches("ldirw?|lddrw?")) mentioned.addAll(LDIR_USED_BYTES);
                mentioned.addAll(operandBytes(core));
                for (int side = 0; side < 2; side++) {
                    String operand = side == 0 ? n.left() : n.right();
                    if (!stackMemory(operand)) continue;
                    int offset = Integer.parseInt(operand.substring(5, operand.length() - 1)) - d;
                    int bytes = Math.max(1, stackAccessWidth(n));
                    if (offset + bytes <= 0 || offset >= frame) continue;
                    String other = side == 0 ? n.right() : n.left();
                    boolean plain = n.op().equals("ld") && bytes >= 2 && offset >= 0 && offset + bytes <= frame
                        && registerBytes(other).size() == bytes && ordinaryMemoryRegister(other) && !other.matches("x?sp");
                    boolean aluRead = side == 1 && n.op().matches("add|adc|sub|sbc|and|or|xor|cp")
                        && bytes >= 2 && offset >= 0 && offset + bytes <= frame
                        && registerBytes(other).size() == bytes && ordinaryMemoryRegister(other) && !other.matches("x?sp");
                    accesses.add(new int[]{offset, bytes, plain ? 1 : aluRead ? 2 : 0, k});
                }
            }
            if (!safe) continue;
            Set<String> taken = new HashSet<>(mentioned);
            Set<Integer> done = new HashSet<>();
            for (int[] seed : accesses) {
                int offset = seed[0], bytes = seed[1];
                if (seed[2] != 1 || !done.add(offset)) continue;
                List<Integer> uses = new ArrayList<>();
                boolean exclusive = true;
                for (int[] a : accesses) {
                    if (a[0] + a[1] <= offset || a[0] >= offset + bytes) continue;
                    if (a[2] == 0 || a[0] != offset || a[1] != bytes) { exclusive = false; break; }
                    uses.add(a[3]);
                }
                if (!exclusive) continue;
                String promoted = null;
                for (String reg : saved) {
                    String candidate = bytes == 4 ? (width(reg) == 32 ? reg : null)
                        : width(reg) == 32 ? reg.substring(1) : width(reg) == 16 ? reg : null;
                    if (candidate == null || !ordinaryMemoryRegister(candidate)
                            || !Collections.disjoint(registerBytes(reg), taken)) continue;
                    boolean preserved = true;
                    for (String callee : callees)
                        if (!calleePreservesBytes(out, callee, registerBytes(reg), new HashSet<>())) { preserved = false; break; }
                    if (preserved) { promoted = candidate; taken.addAll(registerBytes(reg)); break; }
                }
                // A frame that is exactly this slot can become a push/pop of a free register.
                if (promoted == null && frame == 4 && extra == 0 && offset == 0 && bytes == 4) {
                    for (String reg : List.of("xde", "xbc", "xiy", "xix")) {
                        if (!Collections.disjoint(registerBytes(reg), taken)) continue;
                        boolean preserved = true;
                        for (String callee : callees)
                            if (!calleePreservesBytes(out, callee, registerBytes(reg), new HashSet<>())) { preserved = false; break; }
                        if (!preserved) continue;
                        promoted = reg;
                        taken.addAll(registerBytes(reg));
                        int a = positions.get(allocation), r = positions.get(release);
                        out.set(a, emit(out.get(a), "push " + reg));
                        out.set(r, emit(out.get(r), "pop " + reg));
                        break;
                    }
                }
                if (promoted == null) continue;
                for (int k : uses) {
                    Instruction n = code.get(k);
                    int line = positions.get(k);
                    String rewritten = stackMemory(n.left())
                        ? "ld " + promoted + ", " + rawOperand(out.get(line), 1)
                        : n.op() + " " + rawOperand(out.get(line), 0) + ", " + promoted;
                    out.set(line, emit(out.get(line), rewritten));
                }
            }
        }
        return out;
    }

    /** A begin marker just before the label, or any marker inside the body. The previous
     *  function's end marker right above the label does not fence this one. */
    private static boolean protectedFunction(List<String> out, int start, int end) {
        for (int j = Math.max(0, start - 3); j < start; j++)
            if (out.get(j).startsWith(AsmOptimizer.PROTECTED_BEGIN)) return true;
        for (int j = start; j < end; j++)
            if (out.get(j).startsWith(AsmOptimizer.PROTECTED_BEGIN) || out.get(j).startsWith(AsmOptimizer.PROTECTED_END)) return true;
        return false;
    }

    private static final Pattern EQU_LINE = Pattern.compile("[\\w.$]+\\s+(?:equ|eval)\\s+.+");

    /** The call at code[k] returns into `L: jr L`: nothing after it reads registers or the frame. */
    private static boolean continuesIntoSelfLoop(List<Instruction> code, int k) {
        if (k + 2 >= code.size()) return false;
        String label = code.get(k + 1).op();
        Instruction jump = code.get(k + 2);
        return label.endsWith(":") && jump.op().matches("jr|jrl|jp") && jump.right().isEmpty()
            && jump.left().equals(label.substring(0, label.length() - 1));
    }

    /** Repack remaining live byte ranges of fixed, nonescaping leaf frames.
     * Keep overlapping accesses together and preserve each range's mod-4
     * alignment. Incoming arguments move by the frame shrink; saved registers
     * and the return address are never treated as local cells. */
    /** Final instruction of a frame-owning function: `ret`, or `reti` for an interrupt
     *  handler (its pushes/pops mirror like a function's; SR is restored by reti). */
    static boolean isFrameReturn(Instruction n) {
        return n.left().isEmpty() && n.right().isEmpty() && (n.op().equals("ret") || n.op().equals("reti"));
    }

    static List<String> compactPrivateLeafFrames(List<String> lines) {
        return compactPrivateFrames(lines, false);
    }

    /** CFG liveness-based coloring + compaction of private stack slots in [escaped..frame).
     *  Non-interfering private slots (e.g. PHI/spill slots from disjoint loops) share offsets. */
    static List<String> colorPrivateFrameSlots(List<String> lines) {
        return compactPrivateFrames(lines, true);
    }

    private static List<String> compactPrivateFrames(List<String> lines, boolean colorLiveRanges) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int start = out.size() - 1; start >= 0; start--) {
            String name = out.get(start).split(";", 2)[0].strip();
            if (!name.matches("_[\\w.$]+:")) continue;
            int end = start + 1;
            while (end < out.size() && !out.get(end).split(";", 2)[0].strip().matches("_[\\w.$]+:")) end++;
            List<Integer> positions = new ArrayList<>();
            List<Instruction> code = new ArrayList<>();
            for (int j = start + 1; j < end; j++) if (!parsedAt(out, j).op().isEmpty()) {
                positions.add(j); code.add(analysisParsedAt(out, j));
            }
            int allocation = 0, saved = 0;
            while (allocation < code.size() && code.get(allocation).op().equals("push")) {
                int bytes = registerBytes(code.get(allocation).left()).size();
                if (bytes == 0) break;
                saved += bytes == 1 ? 2 : bytes; allocation++;
            }
            if (allocation >= code.size()) continue;
            int frame = parseFrameAlloc(code.get(allocation));
            if (frame <= 0) continue;
            int release = code.size() - 1;
            if (!isFrameReturn(code.get(release))) continue;
            release--;
            int restores = 0;
            while (release >= 0 && code.get(release).op().equals("pop")) {
                int index = restores++;
                if (index >= allocation || !code.get(release).left().equals(code.get(index).left())) break;
                release--;
            }
            if (restores != allocation || release <= allocation) continue;
            int extra = frameReleaseExtra(code.get(release), frame);
            if (extra < 0) continue;
            Map<Integer, Integer> depth = saveRemovalStackDepths(code, allocation + 1, release, extra);
            if (depth == null) continue;
            int escaped = escapedFrameBytes(out, start, code, positions, allocation, release, frame, depth);
            if (escaped < 0 || escaped >= frame) continue;
            boolean safe = true;
            List<int[]> ranges = new ArrayList<>();
            Map<Integer, int[]> accesses = new HashMap<>();
            // Per-instruction metadata for live-range coloring: k -> {norm, bytes, isPlainStore}
            Map<Integer, int[]> privAccessAtK = colorLiveRanges ? new HashMap<>() : null;
            for (int k = allocation + 1; k < release && safe; k++) {
                Instruction n = code.get(k);
                String core = analysisCore(out.get(positions.get(k)));
                if (core.endsWith(":")) continue;
                Integer d = depth.get(k);
                if (d == null) { safe = false; break; }
                if (n.op().equals("call") || n.op().equals("calr")) {
                    if (!(continuesIntoSelfLoop(code, k) && d == 0)
                            && !callsUseOnlyStackArguments(out, n.left(), d, new HashSet<>())) { safe = false; break; }
                    continue;
                }
                Instruction eff = memoryImmediateEffect(n);
                if (frameOpaqueButStackFree(n, core)) continue;
                if (n.op().equals("lda") && core.contains("xsp")) {
                    if (n.left().equals("xsp") && saveStackAdjustment(n) != 0) continue;
                    // Already verified by escapedFrameBytes to address strictly inside [0, escaped),
                    // which remains pinned at its original offsets.
                    if (escaped == 0) { safe = false; break; }
                    continue;
                }
                if (n.op().equals("ld") && !n.left().contains("xsp") && n.right().equals("xsp")) {
                    if (escaped == 0) { safe = false; break; }
                    continue;
                }
                if (core.matches("add xsp, -?\\d+") && !flagsDeadAlongSuccessors(out, positions.get(k))
                        && !saveFlagsKilledBeforeReadFull(out, positions.get(k) + 1)) {
                    safe = false; break;
                }
                if ((!dataflowInstruction(eff, core) && !AsmOptimizerQAllocation.isExtraSafeDataflow(n, core)
                        && !n.op().matches("jr|jrl|jp|djnz"))
                        || n.op().matches("ret|reti")) { safe = false; break; }
                String withoutMem = core.replaceAll("\\(xsp\\+\\d+\\)", "");
                if (withoutMem.contains("xsp") && saveStackAdjustment(n) == 0) { safe = false; break; }
                for (String operand : List.of(n.left(), n.right())) if (stackMemory(operand)) {
                    int bytes = stackAccessWidth(n);
                    int offset = Integer.parseInt(operand.substring(5, operand.length() - 1));
                    int normalized = offset - d;
                    if (bytes == 0 || offset > 32767 - bytes) { safe = false; break; }
                    if (normalized < 0) {
                        if (normalized + bytes > 0) { safe = false; break; }
                    } else if (normalized < escaped) {
                        if (normalized + bytes > escaped) { safe = false; break; }
                        // Inside pinned [0, escaped): offset does not move.
                    } else if (normalized < frame) {
                        if (normalized + bytes > frame) { safe = false; break; }
                        ranges.add(new int[]{normalized, normalized + bytes});
                        accesses.put(positions.get(k), new int[]{offset, normalized, d});
                        if (privAccessAtK != null) {
                            boolean plainStore = n.op().matches("ld[bw]?") && operand.equals(n.left()) && !n.right().contains("xsp");
                            privAccessAtK.put(k, new int[]{normalized, bytes, plainStore ? 1 : 0});
                        }
                    } else if (normalized < frame + saved + 4) {
                        safe = false; break;
                    } else {
                        accesses.put(positions.get(k), new int[]{offset, normalized, d});
                    }
                }
            }
            if (!safe) continue;
            boolean allocIsAdd = code.get(allocation).op().equals("add");
            boolean allocIsLda = code.get(allocation).op().equals("lda");
            boolean relIsAdd = code.get(release).op().equals("add");
            boolean relIsLda = code.get(release).op().equals("lda");
            if (allocIsAdd && !flagsDeadAlongSuccessors(out, positions.get(allocation))
                    && !saveFlagsKilledBeforeReadFull(out, positions.get(allocation) + 1)) continue;
            if (relIsAdd && !code.get(code.size() - 1).op().equals("reti")
                    && !returnFlagsDeadAtCallers(out, name.substring(0, name.length() - 1), true, true)) continue;
            ranges.sort(Comparator.comparingInt(a -> a[0]));
            List<int[]> groups = new ArrayList<>();
            for (int[] range : ranges) {
                if (!groups.isEmpty() && (colorLiveRanges ? range[0] < groups.get(groups.size() - 1)[1]
                        : range[0] <= groups.get(groups.size() - 1)[1]))
                    groups.get(groups.size() - 1)[1] = Math.max(range[1], groups.get(groups.size() - 1)[1]);
                else groups.add(range.clone());
            }
            Map<Integer, Integer> relocated = new HashMap<>();
            int newFrame;
            if (colorLiveRanges && groups.size() >= 2) {
                int ng = groups.size();
                int[] byteToGroup = new int[frame];
                Arrays.fill(byteToGroup, -1);
                for (int g = 0; g < ng; g++) {
                    for (int b = groups.get(g)[0]; b < groups.get(g)[1]; b++) byteToGroup[b] = g;
                }
                int bodyFirst = allocation + 1, bodyLen = release - bodyFirst;
                Map<String, Integer> labels = new HashMap<>();
                for (int k = bodyFirst; k < release; k++) {
                    String op = code.get(k).op();
                    if (op.endsWith(":")) labels.put(op.substring(0, op.length() - 1), k - bodyFirst);
                }
                int[][] succs = new int[bodyLen][];
                int[] useG = new int[bodyLen], defG = new int[bodyLen], killG = new int[bodyLen];
                Arrays.fill(useG, -1); Arrays.fill(defG, -1); Arrays.fill(killG, -1);
                int[] readCount = new int[ng];
                boolean cfgOk = true;
                for (int idx = 0; idx < bodyLen; idx++) {
                    int k = bodyFirst + idx;
                    Instruction n = code.get(k);
                    int[] pa = privAccessAtK.get(k);
                    if (pa != null) {
                        int g = byteToGroup[pa[0]];
                        int[] grp = groups.get(g);
                        boolean fullOverwrite = pa[2] == 1 && pa[0] == grp[0] && pa[1] == grp[1] - grp[0];
                        if (fullOverwrite) {
                            defG[idx] = g;
                            killG[idx] = g;
                        } else {
                            useG[idx] = g;
                            readCount[g]++;
                            // Partial store or RMW also defines g.
                            if (pa[2] == 1 || (stackMemory(n.left()) && !n.op().matches("cp[bw]?|bit|tset"))) {
                                defG[idx] = g;
                            }
                        }
                    }
                    if (isUnreachableTrap(n)) {
                        succs[idx] = new int[0];
                    } else if (n.op().matches("jr|jrl|jp|djnz")) {
                        String tgt = n.right().isEmpty() ? n.left() : n.right();
                        Integer ti = labels.get(tgt);
                        if (ti == null) { cfgOk = false; break; }
                        if (n.right().isEmpty() && !n.op().equals("djnz")) succs[idx] = new int[]{ti};
                        else succs[idx] = idx + 1 < bodyLen ? new int[]{ti, idx + 1} : new int[]{ti};
                    } else {
                        succs[idx] = idx + 1 < bodyLen ? new int[]{idx + 1} : new int[0];
                    }
                }
                if (!cfgOk) continue;
                BitSet[] liveIn = new BitSet[bodyLen];
                BitSet[] liveOut = new BitSet[bodyLen];
                for (int idx = 0; idx < bodyLen; idx++) { liveIn[idx] = new BitSet(ng); liveOut[idx] = new BitSet(ng); }
                BitSet scratch = new BitSet(ng);
                boolean changed = true;
                while (changed) {
                    changed = false;
                    for (int idx = bodyLen - 1; idx >= 0; idx--) {
                        BitSet lo = liveOut[idx];
                        lo.clear();
                        for (int s : succs[idx]) lo.or(liveIn[s]);
                        scratch.clear();
                        scratch.or(lo);
                        if (killG[idx] >= 0) scratch.clear(killG[idx]);
                        if (useG[idx] >= 0) scratch.set(useG[idx]);
                        if (!scratch.equals(liveIn[idx])) {
                            liveIn[idx].clear();
                            liveIn[idx].or(scratch);
                            changed = true;
                        }
                    }
                }
                BitSet[] interf = new BitSet[ng];
                for (int g = 0; g < ng; g++) interf[g] = new BitSet(ng);
                for (int idx = 0; idx < bodyLen; idx++) {
                    BitSet li = liveIn[idx];
                    for (int a = li.nextSetBit(0); a >= 0; a = li.nextSetBit(a + 1)) {
                        interf[a].or(li);
                    }
                    BitSet lo = liveOut[idx];
                    for (int a = lo.nextSetBit(0); a >= 0; a = lo.nextSetBit(a + 1)) {
                        interf[a].or(lo);
                    }
                    if (defG[idx] >= 0) {
                        int d = defG[idx];
                        interf[d].or(lo);
                        for (int a = lo.nextSetBit(0); a >= 0; a = lo.nextSetBit(a + 1)) interf[a].set(d);
                    }
                }
                // Conservative guard for groups live at entry (uninitialized read) or unread writes.
                for (int g = 0; g < ng; g++) {
                    if (liveIn[0].get(g) || readCount[g] == 0) {
                        interf[g].set(0, ng);
                        for (int h = 0; h < ng; h++) interf[h].set(g);
                    }
                    interf[g].clear(g);
                }
                // Order groups: descending size, then original offset.
                Integer[] order = new Integer[ng];
                for (int g = 0; g < ng; g++) order[g] = g;
                Arrays.sort(order, (a, b) -> {
                    int la = groups.get(a)[1] - groups.get(a)[0];
                    int lb = groups.get(b)[1] - groups.get(b)[0];
                    return la != lb ? Integer.compare(lb, la) : Integer.compare(groups.get(a)[0], groups.get(b)[0]);
                });
                int[] placedOff = new int[ng];
                Arrays.fill(placedOff, -1);
                int maxEnd = escaped;
                for (int g : order) {
                    int len = groups.get(g)[1] - groups.get(g)[0];
                    int align = len >= 2 ? 2 : 1;
                    int at = align == 2 ? ((escaped + 1) & ~1) : escaped;
                    while (true) {
                        boolean clash = false;
                        for (int h = interf[g].nextSetBit(0); h >= 0; h = interf[g].nextSetBit(h + 1)) {
                            if (placedOff[h] < 0) continue;
                            int hEnd = placedOff[h] + (groups.get(h)[1] - groups.get(h)[0]);
                            if (at < hEnd && at + len > placedOff[h]) {
                                clash = true;
                                at = align == 2 ? ((hEnd + 1) & ~1) : hEnd;
                                break;
                            }
                        }
                        if (!clash) break;
                    }
                    placedOff[g] = at;
                    if (at + len > maxEnd) maxEnd = at + len;
                }
                newFrame = (maxEnd + 1) & ~1;
                if (newFrame >= frame) continue;
                for (int g = 0; g < ng; g++) {
                    int[] grp = groups.get(g);
                    for (int old = grp[0]; old < grp[1]; old++) relocated.put(old, placedOff[g] + old - grp[0]);
                }
            } else {
                int used = escaped;
                for (int[] group : groups) {
                    int len = group[1] - group[0];
                    int at = len >= 4 ? used + Math.floorMod(group[0] - used, 4)
                        : len >= 2 ? ((used + 1) & ~1) : used;
                    used = at + len;
                }
                newFrame = (used + 1) & ~1;
                if (newFrame >= frame) continue;
                used = escaped;
                for (int[] group : groups) {
                    int len = group[1] - group[0];
                    int at = len >= 4 ? used + Math.floorMod(group[0] - used, 4)
                        : len >= 2 ? ((used + 1) & ~1) : used;
                    for (int old = group[0]; old < group[1]; old++) relocated.put(old, at + old - group[0]);
                    used = at + len;
                }
            }
            boolean offsetsOk = true;
            for (var entry : accesses.entrySet()) {
                int old = entry.getValue()[0], norm = entry.getValue()[1], d = entry.getValue()[2];
                int changed = norm < frame ? relocated.get(norm) + d : old - (frame - newFrame);
                if (changed < 0 || changed > 32767) { offsetsOk = false; break; }
            }
            if (!offsetsOk) continue;
            for (var entry : accesses.entrySet()) {
                int old = entry.getValue()[0], norm = entry.getValue()[1], d = entry.getValue()[2];
                int changed = norm < frame ? relocated.get(norm) + d : old - (frame - newFrame);
                out.set(entry.getKey(), out.get(entry.getKey()).replace("(xsp+" + old + ")", "(xsp+" + changed + ")"));
            }
            if (newFrame == 0) {
                if (extra > 0) out.set(positions.get(release), emit(out.get(positions.get(release)),
                        relIsLda ? "lda xsp, xsp+" + extra : stackReleaseInstruction(extra)));
                else removeInstruction(out, positions.get(release));
                removeInstruction(out, positions.get(allocation));
            } else {
                String frameTag = escaped > 0
                    ? "\t; frame: " + newFrame + " bytes, escaped: " + escaped
                    : "\t; frame: " + newFrame + " bytes";
                if (allocIsLda)
                    out.set(positions.get(allocation), "\tlda xsp, xsp-" + newFrame + frameTag);
                else if (!allocIsAdd && newFrame <= 8)
                    out.set(positions.get(allocation), "\tdec " + newFrame + ", xsp" + frameTag);
                else
                    out.set(positions.get(allocation), "\tadd xsp, -" + newFrame + frameTag);
                if (relIsLda)
                    out.set(positions.get(release), emit(out.get(positions.get(release)), "lda xsp, xsp+" + (newFrame + extra)));
                else if (!relIsAdd && newFrame + extra <= 8)
                    out.set(positions.get(release), emit(out.get(positions.get(release)), "inc " + (newFrame + extra) + ", xsp"));
                else
                    out.set(positions.get(release), emit(out.get(positions.get(release)), "add xsp, " + (newFrame + extra)));
            }
        }
        return out;
    }

    /** Replace an exclusive four-byte leaf pointer frame with a callee save.
     * Retarget the immediate-base/add definition and the final indirect store
     * directly, rather than introducing pointer copies. Equal stack footprint
     * leaves incoming offsets unchanged. Only profitable copy-free shapes. */
    static List<String> promotePrivateLeafPointerFrame(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int start = out.size() - 1; start >= 0; start--) {
            String function = out.get(start).split(";", 2)[0].strip();
            if (!function.matches("_[\\w.$]+:")) continue;
            int end = start + 1;
            while (end < out.size() && !out.get(end).split(";", 2)[0].strip().matches("_[\\w.$]+:")) end++;
            List<Integer> p = new ArrayList<>();
            for (int j = start + 1; j < end; j++) if (!parsedAt(out, j).op().isEmpty()) p.add(j);
            if (p.size() < 8 || !parsedAt(out, p.get(0)).equals(new Instruction("add", "xsp", "-4"))
                    || !parsedAt(out, p.get(p.size() - 2)).equals(new Instruction("add", "xsp", "4"))
                    || !parsedAt(out, p.get(p.size() - 1)).equals(new Instruction("ret", "", ""))
                    || !frameAddressUnescaped(out, start)
                    || !flagsDeadAlongSuccessors(out, p.get(0))
                    || !returnFlagsDeadAtCallers(out, function.substring(0, function.length() - 1))) continue;
            boolean safe = true;
            for (int j = Math.max(0, start - 3); j < end; j++)
                if (out.get(j).startsWith(AsmOptimizer.PROTECTED_BEGIN) || out.get(j).startsWith(AsmOptimizer.PROTECTED_END)) safe = false;
            for (int k = 1; k < p.size() - 2; k++) {
                Instruction n = parsedAt(out, p.get(k));
                String core = out.get(p.get(k)).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (!dataflowInstruction(n, core) || n.op().matches("pushw?|pop|lda") || n.left().equals("xsp")
                        || n.right().equals("xsp")) safe = false;
            }
            if (!safe) continue;
            String promoted = null;
            for (String candidate : List.of("xde", "xbc", "xix", "xiy", "xiz")) {
                boolean unused = true;
                for (int j : p) if (!Collections.disjoint(operandBytes(out.get(j).split(";", 2)[0].toLowerCase(Locale.ROOT)), registerBytes(candidate))) unused = false;
                if (unused) { promoted = candidate; break; }
            }
            if (promoted == null) continue;
            for (int k = 3; k + 3 < p.size(); k++) {
                Instruction spill = parsedAt(out, p.get(k)), add = parsedAt(out, p.get(k - 1)), base = parsedAt(out, p.get(k - 2));
                String pointer = spill.right();
                if (!spill.equals(new Instruction("ld", "(xsp+0)", pointer)) || width(pointer) != 32
                        || !disjoint(promoted, pointer) || !base.op().equals("ld") || !base.left().equals(pointer)
                        || AsmOptimizer.parseAsmImmediate(base.right()).isEmpty()
                        || !add.op().equals("add") || !add.left().equals(pointer) || width(add.right()) != 32
                        || !disjoint(pointer, add.right()) || !deadAfter(out, p.get(k), pointer)) continue;
                for (int use = k + 1; use + 1 < p.size() - 2; use++) {
                    Instruction reload = parsedAt(out, p.get(use));
                    if (!reload.equals(new Instruction("ld", pointer, "(xsp+0)"))) continue;
                    int store = use + 1;
                    while (store < p.size() - 2 && pointerGapSafe(out, p.get(store), p.get(store) + 1, pointer)) store++;
                    if (store >= p.size() - 2) break;
                    Instruction write = parsedAt(out, p.get(store));
                    if (!write.op().equals("ld") || !(write.left().equals("(" + pointer + ")") || write.left().equals("(" + pointer + "+0)"))
                            || width(write.right()) == 0 || mentions(write.right(), pointer)
                            || !lanesDeadAfterInFunction(out, p.get(store), registerBytes(pointer))
                            || !exclusivePointerCell(out, p.get(k), "(xsp+0)", Set.of(p.get(k), p.get(use)))) break;
                    out.set(p.get(k - 2), emit(out.get(p.get(k - 2)), "ld " + promoted + ", " + base.right()));
                    out.set(p.get(k - 1), emit(out.get(p.get(k - 1)), "add " + promoted + ", " + add.right()));
                    out.set(p.get(store), emit(out.get(p.get(store)), "ld (" + promoted + "+0), " + write.right()));
                    out.set(p.get(0), "\tpush " + promoted + "\t; promoted private pointer");
                    out.set(p.get(p.size() - 2), "\tpop " + promoted + "\t; restore callee register");
                    removeInstruction(out, p.get(use));
                    removeInstruction(out, p.get(k));
                    break;
                }
                break;
            }
        }
        return out;
    }

    /** Rebuild a single-use page+byte pointer at its store instead of keeping
     * a callee-saved pointer live. Only unescaped incoming stack bytes may be
     * reread, and all memory operations retain their original order/width. */
    static List<String> rematerializeByteIndexedPointers(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Set<String> changedFunctions = new HashSet<>();
        for (int start = out.size() - 1; start >= 0; start--) {
            if (!parsedAt(out, start).op().matches("_[\\w.$]+:")) continue;
            int end = start + 1;
            while (end < out.size() && !parsedAt(out, end).op().matches("_[\\w.$]+:")
                    && !parsedAt(out, end).op().equals("end")
                    && !out.get(end).startsWith(AsmOptimizer.PROTECTED_END)) end++;
            if (out.subList(Math.max(0, start - 3), end).stream().anyMatch(
                    s -> s.startsWith(AsmOptimizer.PROTECTED_BEGIN))
                    || !frameAddressUnescaped(out, start)) continue;
            List<Integer> positions = new ArrayList<>();
            List<Instruction> code = new ArrayList<>();
            boolean stable = true;
            for (int j = start + 1; j < end; j++) if (!parsedAt(out, j).op().isEmpty()) {
                Instruction n = parsedAt(out, j);
                String core = out.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (!n.op().matches("ret|jr|jrl|jp|call") && !n.op().endsWith(":")
                        && !dataflowInstruction(memoryImmediateEffect(n), core)) stable = false;
                positions.add(j); code.add(n);
            }
            if (!stable) continue;
            int saves = 0, savedBytes = 0;
            while (saves < code.size() && code.get(saves).op().equals("push")
                    && !registerBytes(code.get(saves).left()).isEmpty()) {
                savedBytes += registerBytes(code.get(saves).left()).size(); saves++;
            }
            int bodyEnd = code.size() - saves - 1;
            if (saves == 0 || bodyEnd <= saves || !code.get(code.size() - 1).equals(new Instruction("ret", "", ""))) continue;
            for (int j = 0; j < saves; j++)
                stable &= code.get(code.size() - 2 - j).equals(new Instruction("pop", code.get(j).left(), ""));
            for (int j = saves; j < bodyEnd && stable; j++) {
                Instruction n = code.get(j);
                String core = out.get(positions.get(j)).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (!dataflowInstruction(n, core) || n.op().matches("pushw?|pop")
                        || n.left().equals("xsp") || n.right().equals("xsp") || stackMemory(n.left())) stable = false;
                if (stackMemory(n.right())) {
                    int offset = Integer.parseInt(n.right().substring(5, n.right().length() - 1));
                    if (offset < savedBytes + 4) stable = false;
                }
            }
            if (!stable) continue;
            Map<Integer, Integer> depths = saveRemovalStackDepths(code, 0, code.size());
            if (depths == null) continue;
            for (int k = 0; k + 3 < code.size(); k++) {
                Instruction zero = code.get(k), index = code.get(k + 1);
                Instruction base = code.get(k + 2), add = code.get(k + 3);
                String accumulator = zero.left(), pointer = base.left();
                OptionalLong page = AsmOptimizer.parseAsmImmediate(base.right());
                if (!zero.op().equals("ld") || AsmOptimizer.parseAsmImmediate(zero.right()).orElse(-1) != 0
                        || !accumulator.matches("x(?:wa|bc|de|hl)")
                        || !index.equals(new Instruction("ld", lowByte(accumulator.substring(1)), index.right()))
                        || !stackMemory(index.right()) || !base.op().equals("ld") || width(pointer) != 32
                        || !disjoint(pointer, accumulator) || page.isEmpty()
                        || page.getAsLong() < 0 || page.getAsLong() > 0xffffffL || (page.getAsLong() & 255) != 0
                        || !add.equals(new Instruction("add", pointer, accumulator))
                        || !flagsDeadAlongSuccessors(out, positions.get(k + 3))) continue;
                if (code.subList(0, saves).stream().noneMatch(n -> n.left().equals(pointer))) continue;
                Integer depth = depths.get(k + 1);
                int offset = Integer.parseInt(index.right().substring(5, index.right().length() - 1));
                if (depth == null || offset < depth + 4) continue;
                for (int j = k + 4; j < code.size() && j < k + 64; j++) {
                    int at = positions.get(j);
                    Instruction n = code.get(j);
                    String core = out.get(at).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                    Instruction effect = memoryImmediateEffect(n);
                    if (!dataflowInstruction(effect, core) || n.op().matches("pushw?|pop|mul|muls|div|divs")
                            || n.left().equals("xsp") || n.right().equals("xsp")) break;
                    if (Collections.disjoint(operandBytes(core), registerBytes(pointer))) continue;
                    if (!n.op().equals("ld") || !n.left().matches("\\(" + pointer + "(?:\\+0)?\\)")
                            || registerBytes(n.right()).isEmpty()
                            || !Collections.disjoint(registerBytes(n.right()), registerBytes(pointer))
                            || !lanesDeadAfterInFunction(out, at, registerBytes(pointer))) break;
                    boolean exclusive = true;
                    for (int other = saves; other < bodyEnd; other++)
                        if (other != k + 2 && other != k + 3 && other != j
                                && !Collections.disjoint(operandBytes(out.get(positions.get(other)).split(";", 2)[0]
                                    .toLowerCase(Locale.ROOT)), registerBytes(pointer))) exclusive = false;
                    if (!exclusive) break;
                    for (String scratch : List.of("xhl", "xwa")) {
                        if (!Collections.disjoint(registerBytes(scratch), registerBytes(pointer))
                                || !Collections.disjoint(registerBytes(scratch), registerBytes(n.right()))
                                || !lanesDeadAfterInFunction(out, at, registerBytes(scratch))) continue;
                        String low = lowByte(scratch.substring(1));
                        out.set(at, "\tld " + scratch + ", " + base.right()
                            + "\n\tld " + low + ", " + index.right()
                            + "\n" + emit(out.get(at), "ld (" + scratch + "+0), " + n.right()));
                        out.set(positions.get(k + 2), emit(out.get(positions.get(k + 2)), "; rematerialized byte-indexed pointer"));
                        out.set(positions.get(k + 3), emit(out.get(positions.get(k + 3)), "; removed pointer lifetime"));
                        changedFunctions.add(parsedAt(out, start).op());
                        break;
                    }
                    break;
                }
            }
        }
        List<String> flattened = new ArrayList<>();
        for (String raw : out) flattened.addAll(Arrays.asList(raw.split("\\n", -1)));
        return changedFunctions.isEmpty() ? flattened : removeUnusedRegisterSaves(flattened, changedFunctions);
    }

    /** Remove a bounded internal save whose restored value is immediately killed.
     * No memory/stack effects or alternate entry/exit inside the window. The
     * discarded push writes only below SP, never live caller/local memory. */
    static List<String> eliminateDeadInternalSaves(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 1; i >= 0; i--) {
            Instruction save = parsedAt(out, i);
            if (!save.op().equals("push") || width(save.left()) < 16) continue;
            int restore = -1, instructions = 0;
            for (int j = i + 1; j < out.size() && j <= i + 32; j++) {
                Instruction n = parsedAt(out, j);
                if (n.op().isEmpty()) continue;
                if (++instructions > 16) break;
                if (n.equals(new Instruction("pop", save.left(), ""))) { restore = j; break; }
                String core = out.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (core.contains("(") || core.contains(")")
                        || core.matches(".*\\b(?:xsp|sp|sr|rfp|f)\\b.*")
                        || !dataflowInstruction(n, core)
                        || !n.op().matches("ld|add|sub|adc|sbc|and|or|xor|cp|inc|dec|sla|sra|srl|extz|exts|bit|nop")) break;
            }
            if (restore < 0) continue;
            int next = restore + 1;
            while (next < out.size() && parsedAt(out, next).op().isEmpty()) next++;
            if (next >= out.size()) continue;
            Instruction overwrite = parsedAt(out, next);
            String core = out.get(next).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (!overwrite.op().matches("ld|lda") || core.contains("(") || core.contains(")")
                    || !dataflowInstruction(overwrite, core)
                    || !registerBytes(overwrite.left()).containsAll(registerBytes(save.left()))
                    || !Collections.disjoint(operandBytes(overwrite.right()), registerBytes(save.left()))) continue;
            removeInstruction(out, restore);
            removeInstruction(out, i);
        }
        return out;
    }

    /** LD Xtemp,Xsource; SRL 16,Xtemp -> LD temp,Qsource.
     * The low word is identical; omitted upper-word zeroing needs a lane proof.
     * Run late because legacy dataflow conservatively treats Q names as barriers. */
    static List<String> selectHighWordCopies(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 2; i >= 0; i--) {
            Instruction copy = parsedAt(out, i), shift = parsedAt(out, i + 1);
            String temp = copy.left(), source = copy.right();
            if (!copy.op().equals("ld") || !temp.matches("x(?:wa|bc|de|hl|ix|iy|iz)")
                    || !source.matches("x(?:wa|bc|de|hl)") || temp.equals(source)
                    || !shift.op().equals("srl") || !shift.right().equals(temp)
                    || AsmOptimizer.parseAsmImmediate(shift.left()).orElse(-1) != 16
                    || !flagsDeadAlongSuccessors(out, i + 1)) continue;
            Set<String> upper = new HashSet<>(registerBytes(temp));
            upper.removeAll(registerBytes(temp.substring(1)));
            if (!lanesDeadAfterInFunction(out, i + 1, upper)) continue;
            out.set(i, emit(out.get(i), "ld " + temp.substring(1) + ", q" + source.substring(1)));
            removeInstruction(out, i + 1);
        }
        return out;
    }

    /** Select smaller masks without changing any physical data lane. Only
     * ordinary encodable aliases are selected; banked/Q/SP names are left
     * alone. Narrow AND and flag-neutral EXTZ both need dead outgoing flags. */
    static List<String> selectFlagDeadMasks(List<String> lines) {
        List<String> out = workingCopy(lines);
        for (int i = 0; i < out.size(); i++) {
            Instruction n = parsedAt(out, i);
            if (!n.op().equals("and") || !n.left().matches("x?(?:wa|bc|de|hl|ix|iy|iz)")) continue;
            OptionalLong immediate = AsmOptimizer.parseAsmImmediate(n.right());
            if (immediate.isEmpty() || !flagsDeadAlongSuccessors(out, i)) continue;
            String destination = n.left();
            int bits = width(destination);
            long mask = immediate.getAsLong();
            // Reject out-of-width literals rather than guessing assembler truncation.
            if (mask < 0 || mask > ((1L << bits) - 1)) continue;
            boolean changed = false;
            if (bits == 32) {
                if (mask == 65535) {
                    out.set(i, emit(out.get(i), "extz " + destination));
                    continue;
                }
                if ((mask >>> 16) == 65535 && (mask & 65535) != 65535) {
                    destination = destination.substring(1);
                    mask &= 65535;
                    changed = true;
                }
            }
            if (destination.matches("wa|bc|de|hl") && (mask >>> 8) == 255 && (mask & 255) != 255) {
                destination = destination.substring(1);
                mask &= 255;
                changed = true;
            } else if (destination.matches("wa|bc|de|hl") && (mask & 255) == 255 && (mask >>> 8) != 0 && (mask >>> 8) != 255) {
                // Low byte kept intact: AND rr,0xHHff -> AND r_high,0xHH (one byte shorter).
                destination = destination.substring(0, 1);
                mask >>>= 8;
                changed = true;
            }
            if (changed) out.set(i, emit(out.get(i), "and " + destination + ", " + Ir2Tlcs900.fmtImm(mask)));
        }
        // Includes AND Xrr,ffff00ff -> AND rr,00ff -> EXTZ rr.
        return selectFlagDeadByteExtensions(out);
    }

    /** Final selection after mask/value cleanup: EXTZ word keeps its low byte,
     * clears exactly its high byte, and leaves the upper dword untouched.
     * Unlike AND it preserves flags, so require a complete outgoing flag kill. */
    static List<String> selectFlagDeadByteExtensions(List<String> lines) {
        List<String> out = workingCopy(lines);
        for (int i = 0; i < out.size(); i++) {
            Instruction n = parsedAt(out, i);
            if (n.op().equals("and") && n.left().matches("wa|bc|de|hl|ix|iy|iz")
                    && AsmOptimizer.parseAsmImmediate(n.right()).orElse(-1) == 255
                    && flagsDeadAlongSuccessors(out, i))
                out.set(i, emit(out.get(i), "extz " + n.left()));
        }
        return out;
    }

    private static final Pattern ORDINARY_REG = Pattern.compile("[wabcdehl]|wa|bc|de|hl|ix|iy|iz|x(?:wa|bc|de|hl|ix|iy|iz)");
    private static final Set<String> IN_PLACE_OPS = Set.of("add", "sub", "adc", "sbc", "and", "or", "xor",
        "inc", "dec", "sla", "sra", "srl", "sll", "rlc", "rrc", "rl", "rr", "extz", "exts", "cpl", "neg");

    /** Sub-register of {@code s} playing the role {@code part} plays in {@code t}, or null. */
    private static String samePart(String t, String part, String s) {
        if (part.equals(t)) return s;
        String tw = width(t) == 32 ? t.substring(1) : t, sw = width(s) == 32 ? s.substring(1) : s;
        if (part.equals(tw) && width(t) == 32) return sw;
        if (!tw.matches("wa|bc|de|hl") || !sw.matches("wa|bc|de|hl")) return null;
        if (part.equals(tw.substring(1))) return sw.substring(1);
        if (part.equals(tw.substring(0, 1))) return sw.substring(0, 1);
        return null;
    }

    private static Map<String, Integer> functionLabels(List<String> lines, int start, int end) {
        Map<String, Integer> labels = new HashMap<>();
        for (int j = start + 1; j < end; j++) {
            String s = coreLower(lines.get(j));
            if (s.endsWith(":")) labels.put(s.substring(0, s.length() - 1), j);
        }
        return labels;
    }

    static final String POINTER_SUM_MARKER = "; gep";

    /** LDA yields a 24-bit effective address, so it may replace ADD only when the
     *  sum is consumed purely as a memory base (also 24-bit) until overwritten or dead. */
    private static boolean usedOnlyAsAddress(List<String> lines, int from, int end, String reg, Map<String, Integer> labels) {
        Set<String> bytes = registerBytes(reg);
        Pattern base = Pattern.compile("\\(" + Pattern.quote(reg) + "(?:[+-][^)]*)?\\)");
        for (int k = from; k < end; k++) {
            String core = coreLower(lines.get(k));
            if (core.isEmpty()) continue;
            Instruction n = parsedAt(lines, k);
            if (core.endsWith(":") || n.op().matches("jr|jrl|jp|call|calr|ret|reti|djnz|halt|swi"))
                return registerCopyDead(lines, k, end, bytes, labels);
            if (core.contains("(" + reg + "+)") || core.contains("(-" + reg + ")")) return false;
            String stripped = base.matcher(core).replaceAll("(m)");
            boolean mentioned = !Collections.disjoint(operandBytes(stripped), bytes);
            if (n.op().matches("ld|lda|pop") && n.left().equals(reg)
                    && Collections.disjoint(operandBytes(base.matcher(n.right()).replaceAll("(m)")), bytes)) return true;
            if (mentioned) return false;
        }
        return false;
    }

    private static int nextInstruction(List<String> lines, int from, int end) {
        for (int j = from; j < end; j++) if (!coreLower(lines.get(j)).isEmpty()) return j;
        return -1;
    }

    static List<String> expandCc900IndexedLda(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(PARTIAL_MODULE_MARKER) || !lines.contains(BANK_ZERO_ABI)) return out;
        var ranges = AsmOptimizerIndexRanges.signedIndices(lines);
        Pattern address = Pattern.compile("\\(?((?:x)(?:wa|bc|de|hl|ix|iy|iz))\\+((?:wa|bc|de|hl|ix|iy|iz))\\)?");
        for (int i = out.size()-1; i >= 0; i--) {
            Instruction n = parsedAt(out, i);
            if (!n.op().equals("lda") || !n.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)")) continue;
            var match = address.matcher(n.right());
            if (!match.matches()) continue;
            String base = match.group(1), index = "x" + match.group(2), dest = n.left();
            if (!Collections.disjoint(registerBytes(dest), registerBytes(index))) continue;
            boolean signed = ranges.get(i).contains(index);
            int start = functionStart(out, i), end = functionEnd(out, i);
            if (!signed || start < 0 || !flagsDeadAlongSuccessors(out, i)
                    || !usedOnlyAsAddress(out, i+1, end, dest, functionLabels(out, start, end))) continue;
            out.set(i, emit(out.get(i), "add " + dest + ", " + index));
            if (!dest.equals(base)) out.add(i, "\tld " + dest + ", " + base);
        }
        return out;
    }

    /** Reuse a sibling pointer on a straight-line fallthrough, including conditional exits. */
    static List<String> foldCc900SiblingAddresses(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(PARTIAL_MODULE_MARKER) || !lines.contains(BANK_ZERO_ABI)) return out;
        Pattern address = Pattern.compile("\\(?((?:x)(?:wa|bc|de|hl|ix|iy|iz))([+-]\\d+)?\\)?");
        for (int i=out.size()-1;i>=0;i--) {
            Instruction seed=parsedAt(out,i);var first=address.matcher(seed.right());
            if(!seed.op().equals("lda") || !seed.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)") || !first.matches())continue;
            String base=seed.left(),origin=first.group(1);
            if(base.equals(origin))continue;
            long offset=first.group(2)==null?0:Long.parseLong(first.group(2));
            var preserved=new HashSet<>(registerBytes(base));preserved.addAll(registerBytes(origin));
            for(int j=i+1;j<out.size() && j<i+32;j++) {
                String c=coreLower(out.get(j));Instruction n=parsedAt(out,j);
                if(c.isEmpty())continue;
                if(c.endsWith(":") || out.get(j).startsWith(";@") || hasUnstableBankOp(c))break;
                var sibling=address.matcher(n.right());
                if(n.op().equals("lda") && sibling.matches() && sibling.group(1).equals(origin)
                        && n.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)")
                        && Collections.disjoint(registerBytes(n.left()),preserved)) {
                    int use=nextNonBlankInBlock(out,j);if(use<0)break;
                    Instruction memory=parsedAt(out,use);String temp=n.left();
                    Pattern operand=Pattern.compile("\\("+Pattern.quote(temp)+"([+-]\\d+)?\\)");
                    var left=operand.matcher(memory.left());var right=operand.matcher(memory.right());
                    boolean onLeft=left.matches(),onRight=right.matches();
                    if(onLeft==onRight || !memory.op().matches("ld|ldb|ldw|cp|cpb|cpw|incb|decb|incw|decw|inc|dec")
                            || !Collections.disjoint(operandBytes(onLeft?memory.right():memory.left()),registerBytes(temp))
                            || !lanesDeadAfterInFunction(out,use,registerBytes(temp)))break;
                    long nextOffset=sibling.group(2)==null?0:Long.parseLong(sibling.group(2));
                    String displacement=(onLeft?left:right).group(1);
                    long delta=nextOffset-offset+(displacement==null?0:Long.parseLong(displacement));
                    if(delta < -128 || delta > 127)break;
                    String replacement="("+base+(delta==0?"":delta>0?"+"+delta:Long.toString(delta))+")";
                    out.set(use,emit(out.get(use),memory.op()+" "+(onLeft?replacement:memory.left())+", "+(onRight?replacement:memory.right())));
                    removeInstruction(out,j);break;
                }
                if(n.op().matches("jr|jrl|jp") && !n.right().isEmpty())continue;
                if(hasAutoUpdateParen(c))break;
                if(n.op().matches("cpb|cpw"))continue;
                if(!dataflowInstruction(n,c) || n.op().matches("pushw?|pop|mul|muls|div|divs|call|callc|callh|calr|ret|djnz"))break;
                if(autoUpdateEffects(out.get(j))!=null)break;
                String dest=n.op().matches("inc|dec|incb|decb|incw|decw|sla|sra|srl|sll|scc")?n.right():n.left();
                if(!n.op().matches("cp|cpb|cpw|bit") && !Collections.disjoint(registerBytes(dest),preserved))break;
            }
        }
        return out;
    }

    /** Two register-home rewrites the code generator never selects:
     *  {@code ld T,S / op T',x / ld S,T} -> {@code op S',x} when T dies (work on the home register), and
     *  {@code ld X,Y / add X,K} -> {@code lda X,(Y+K)} when the flags die (8 bytes -> 3 or 4). */
    static List<String> foldRegisterHomeArithmetic(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int end = out.size(), start = end - 1; start >= 0; start--) {
            if (!isGlobalLabelRaw(out.get(start))) continue;
            Map<String, Integer> labels = new HashMap<>();
            boolean safe = true;
            for (int j = Math.max(0, start - 3); j < end; j++) {
                String s = coreLower(out.get(j));
                if (out.get(j).startsWith(AsmOptimizer.PROTECTED_BEGIN) || out.get(j).startsWith(AsmOptimizer.PROTECTED_END)) safe = false;
                if (j <= start) continue;
                if (hasUnstableBankOp(s)) safe = false;
                if (s.endsWith(":") && labels.put(s.substring(0, s.length() - 1), j) != null) safe = false;
            }
            for (int i = start + 1; safe && i < end; i++) {
                Instruction copy = parsedAt(out, i);
                if (!copy.op().equals("ld") || !ORDINARY_REG.matcher(copy.left()).matches()
                        || !ORDINARY_REG.matcher(copy.right()).matches() || width(copy.left()) != width(copy.right())
                        || !Collections.disjoint(registerBytes(copy.left()), registerBytes(copy.right()))) continue;
                String t = copy.left(), s = copy.right();
                int i2 = nextInstruction(out, i + 1, end);
                if (i2 < 0) continue;
                Instruction op = parsedAt(out, i2);
                if (width(t) == 32 && op.op().equals("add") && op.left().equals(t) && !s.equals("xsp")) {
                    OptionalLong k = AsmOptimizer.parseAsmImmediate(op.right());
                    if (k.isPresent() && flagsDeadAlongSuccessors(out, i2)
                            && (out.get(i2).contains(POINTER_SUM_MARKER) || usedOnlyAsAddress(out, i2 + 1, end, t, labels))) {
                        long d = k.getAsLong();
                        if (d >= 0x1_0000_0000L - 32768 && d < 0x1_0000_0000L) d -= 0x1_0000_0000L;
                        if (d != 0 && d >= -32768 && d <= 32767) {
                            out.set(i, emit(out.get(i), "lda " + t + ", (" + s + (d < 0 ? "-" + (-d) : "+" + d) + ")"));
                            int size = out.size();
                            removeInstruction(out, i2);
                            end -= size - out.size();
                            labels = functionLabels(out, start, end);
                            continue;
                        }
                    }
                }
                if (!IN_PLACE_OPS.contains(op.op())) continue;
                String part = op.op().matches("inc|dec|sla|sra|srl|sll|rlc|rrc|rl|rr") && !op.right().isEmpty()
                    ? op.right() : op.left();
                String other = part.equals(op.left()) ? op.right() : op.left();
                if (!registerBytes(t).containsAll(registerBytes(part)) || registerBytes(part).isEmpty()) continue;
                if (!other.isEmpty() && AsmOptimizer.parseAsmImmediate(other).isEmpty()
                        && !(ORDINARY_REG.matcher(other).matches()
                            && Collections.disjoint(registerBytes(other), registerBytes(t))
                            && Collections.disjoint(registerBytes(other), registerBytes(s)))) continue;
                String mapped = samePart(t, part, s);
                if (mapped == null) continue;
                int i3 = nextInstruction(out, i2 + 1, end);
                if (i3 < 0 || !parsedAt(out, i3).equals(new Instruction("ld", s, t))) continue;
                if (!registerCopyDead(out, i3 + 1, end, registerBytes(t), labels)) continue;
                String rewritten = part.equals(op.left())
                    ? op.op() + " " + mapped + (op.right().isEmpty() ? "" : ", " + op.right())
                    : op.op() + " " + op.left() + ", " + mapped;
                out.set(i, emit(out.get(i), rewritten));
                int size = out.size();
                removeInstruction(out, i3);
                removeInstruction(out, i2);
                end -= size - out.size();
                labels = functionLabels(out, start, end);
            }
            end = start;
        }
        return out;
    }

    /** Straight-line byte constants, never memory-load caching. Narrow LDs
     * only when retained lanes already match; invariant masks/zero XORs need dead flags. */
    static List<String> eliminateKnownRegisterAssignments(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Map<String, Integer> known = new HashMap<>();
        for (int i = 0; i < out.size(); i++) {
            Instruction n = parsedAt(out, i);
            String core = out.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (core.isEmpty()) continue;
            Instruction eff = memoryImmediateEffect(n);
            if (!dataflowInstruction(eff, core) || n.op().matches("mul|muls|div|divs")) { known.clear(); continue; }
            if (n.op().matches("cp|cpb|cpw|bit|pushw?|nop")) continue;
            String destination = n.op().matches("inc|dec|sla|sra|srl|scc") ? n.right() : n.left();
            Set<String> written = registerBytes(destination);
            if (written.isEmpty()) continue; // plain memory stores do not change registers
            List<String> lanes = new ArrayList<>(written);
            lanes.sort(Comparator.comparingInt(s -> Integer.parseInt(s.substring(s.indexOf(':') + 1))));
            Map<String, Integer> values = new HashMap<>();
            OptionalLong immediate = AsmOptimizer.parseAsmImmediate(n.right());
            if (n.op().equals("ld") && immediate.isPresent()) {
                for (int b = 0; b < lanes.size(); b++) values.put(lanes.get(b), (int)(immediate.getAsLong() >>> (8 * b)) & 255);
            } else if (n.op().equals("ld") && registerBytes(n.right()).size() == lanes.size()) {
                List<String> source = new ArrayList<>(registerBytes(n.right()));
                source.sort(Comparator.comparingInt(s -> Integer.parseInt(s.substring(s.indexOf(':') + 1))));
                for (int b = 0; b < lanes.size(); b++) if (known.containsKey(source.get(b))) values.put(lanes.get(b), known.get(source.get(b)));
            } else if (n.op().equals("xor") && n.left().equals(n.right())) {
                for (String lane : lanes) values.put(lane, 0);
            } else if (n.op().equals("and") && immediate.isPresent()) {
                for (int b = 0; b < lanes.size(); b++) {
                    int mask = (int)(immediate.getAsLong() >>> (8 * b)) & 255;
                    if (mask == 0) values.put(lanes.get(b), 0);
                    else if (known.containsKey(lanes.get(b))) values.put(lanes.get(b), known.get(lanes.get(b)) & mask);
                }
            } else if (n.op().equals("extz")) {
                for (int b = 0; b < lanes.size(); b++) {
                    if (b >= lanes.size() / 2) values.put(lanes.get(b), 0);
                    else if (known.containsKey(lanes.get(b))) values.put(lanes.get(b), known.get(lanes.get(b)));
                }
            }
            if (n.op().equals("ld") && immediate.isPresent()) {
                Set<String> changed = new HashSet<>(written);
                changed.removeIf(lane -> values.get(lane).equals(known.get(lane)));
                if (changed.isEmpty() || lanesDeadAfterInFunction(out, i, changed)) {
                    int size = out.size();
                    removeInstruction(out, i);
                    if (out.size() < size) i--;
                    // The actual instruction was removed, so retain actual facts.
                    continue;
                }
                // Ordinary full-immediate word LD is three bytes; byte LD two.
                // Quick constants 0..7 already have equally compact encodings.
                // Do not generalize to index/banked bytes (extended encoding).
                if (n.left().matches("wa|bc|de|hl")) {
                    int byteIndex = values.get(lanes.get(1)).equals(known.get(lanes.get(1))) ? 0
                        : values.get(lanes.get(0)).equals(known.get(lanes.get(0))) ? 1 : -1;
                    if (byteIndex >= 0) {
                        String byteReg = byteIndex == 0 ? lowByte(n.left()) : n.left().substring(0, 1);
                        out.set(i, emit(out.get(i), "ld " + byteReg + ", " + values.get(lanes.get(byteIndex))));
                    }
                }
            }
            if (n.op().equals("xor") && n.left().equals(n.right())
                    && lanes.stream().allMatch(lane -> Integer.valueOf(0).equals(known.get(lane)))
                    && flagsDeadAlongSuccessors(out, i)) {
                int size = out.size();
                removeInstruction(out, i);
                if (out.size() < size) i--;
                continue;
            }
            if (n.op().equals("and") && immediate.isPresent()) {
                boolean invariant = true;
                for (int b = 0; b < lanes.size(); b++) {
                    int mask = (int)(immediate.getAsLong() >>> (8 * b)) & 255;
                    if (mask != 255 && (!known.containsKey(lanes.get(b))
                            || (known.get(lanes.get(b)) & mask) != known.get(lanes.get(b)))) invariant = false;
                }
                if (invariant && flagsDeadAlongSuccessors(out, i)) {
                    int size = out.size();
                    removeInstruction(out, i);
                    if (out.size() < size) i--;
                    continue;
                }
            }
            if (n.op().equals("extz") && lanes.size() >= 2) {
                boolean upperAlreadyZero = true;
                for (int b = lanes.size() / 2; b < lanes.size(); b++) {
                    if (!Integer.valueOf(0).equals(known.get(lanes.get(b)))) { upperAlreadyZero = false; break; }
                }
                if (upperAlreadyZero) {
                    int size = out.size();
                    removeInstruction(out, i);
                    if (out.size() < size) i--;
                    continue;
                }
            }
            for (String lane : written) known.remove(lane);
            known.putAll(values);
        }
        return out;
    }

    private static List<String> cleanupOneIteration(List<String> current, boolean includeModulePasses) {
        List<String> next = scheduleIndependentAddressComputations(current);
        // Stack-byte copies can temporarily occupy pointer lanes (H/L).
        // Retarget them before derived-pointer liveness sees those aliases.
        next = foldSeparatedStackByteCopies(next);
        next = foldPrivateDerivedPointers(next);
        next = eliminateAvailablePointerReloads(next);
        next = forwardPrivatePointerSpills(next);
        next = eliminateUnreadPrivateStores(next);
        next = foldHighByteWordOr(next);
        if (Boolean.parseBoolean(System.getProperty("ngpc.packedByteCleanup", "true")))
            next = foldPackedByteStackOr(next);
        next = foldOperandRegisterShuffles(next);
        next = foldCommutativeStackOperands(next);
        next = foldCounterCopyBackedges(next);
        next = foldOldIndexCopyBackedges(next);
        next = foldDeadStackRoundtrips(next);
        next = foldRegisterCopyToStackStores(next);
        next = forwardAvailablePointerCopy(next);
        next = eliminateAvailableRegisterCopies(next);
        next = eliminateRepeatedRegisterMasks(next);
        next = eliminateDeadZeroExtensions(next);
        next = foldMaskedByteComparisons(next);
        next = eliminateDeadRegisterMasks(next);
        // Prefer removing a redundant normalization to replacing its
        // already sufficient compact word load with an extended byte LD.
        next = foldIndexByteExtraction(next);
        next = eliminateDeadRegisterZeroes(next);
        next = narrowRegisterCopiesWithDeadUpperHalves(next);
        next = eliminateDeadRegisterCopies(next);
        next = eliminateKnownRegisterAssignments(next);
        next = eliminateDeadInternalSaves(next);
        if (includeModulePasses) {
            next = removeUnusedRegisterSaves(next);
            next = compactPrivateLeafFrames(next);
            next = promotePrivateLeafPointerFrame(next);
        }
        return next;
    }

    static List<String> cleanupRegisterValuesAndSaves(List<String> lines) {
        TrackedLines current = new TrackedLines(lines);
        boolean prevInPlace = IN_PLACE_TRACKED.get();
        IN_PLACE_TRACKED.set(true);
        try {
            while (true) {
                long stamp = current.mutationStamp();
                List<String> next = cleanupOneIteration(current, true);
                if (next == current) {
                    if (current.mutationStamp() == stamp) return current;
                } else {
                    if (next.equals(current)) return next;
                    current = next instanceof TrackedLines tl ? tl : new TrackedLines(next);
                }
            }
        } finally {
            IN_PLACE_TRACKED.set(prevInPlace);
        }
    }

    /** LD T,(stack); independent register LDs; LD D,T -> LD D,(stack).
     * Keep the read at its original position. Restrict the gap to register LDs
     * (including fixed stack reads)
     * so no memory write/read ordering, stack depth or control flow can change. */
    static List<String> foldSeparatedStackByteCopies(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i=0;i<out.size();i++) {
            Instruction load = parsedAt(out, i);
            String temp = load.left();
            if (!load.op().equals("ld") || !temp.matches("[wabcdehl]")
                    || !stackMemory(load.right())) continue;
            for (int j=i+1;j<out.size() && j<=i+8;j++) {
                String core = out.get(j).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                if (core.isEmpty()) continue;
                Instruction copy = parsedAt(out, j);
                String dest = copy.left();
                if (copy.op().equals("ld") && copy.right().equals(temp)
                        && dest.matches("[wabcdehl]") && !dest.equals(temp)) {
                    boolean untouched = true;
                    for (int k=i+1;k<j;k++) {
                        String gap = out.get(k).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                        if (!Collections.disjoint(operandBytes(gap),registerBytes(dest))) untouched=false;
                    }
                    if (untouched && lanesDeadAfterInFunction(out,j,registerBytes(temp))) {
                        out.set(i,emit(out.get(i),"ld "+dest+", "+load.right()));
                        removeInstruction(out,j);
                    }
                    break;
                }
                if (!copy.op().equals("ld") || !ordinaryMemoryRegister(copy.left())
                        || !ordinaryMemoryRegister(copy.right()) && !stackMemory(copy.right())
                            && AsmOptimizer.parseAsmImmediate(copy.right()).isEmpty()
                        || !Collections.disjoint(operandBytes(core),registerBytes(temp))) break;
            }
        }
        return out;
    }

    /** LD T,R; LD R,S; OP T,R; LD R,T -> OP R,S.
     * Then route a saved accumulator's word operand directly to its consumer:
     * LD B,R; LD r16,M; EXTZ R; LD T,R; LD R,B -> LD t16,M.
     * Retain all memory reads and ALU flags; remove only proven-dead lanes. */
    static List<String> foldOperandRegisterShuffles(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        // LD s16,M; EXTZ S; LD (stack),S; LD D,S ->
        // LD d16,M; EXTZ D; LD (stack),D, if S's value is dead afterward.
        for (int i = 0; i + 3 < out.size(); i++) {
            Instruction load = parsedAt(out, i), extend = parsedAt(out, i + 1);
            Instruction store = parsedAt(out, i + 2), copy = parsedAt(out, i + 3);
            String source = extend.left(), destination = copy.left();
            if (!extend.op().equals("extz") || !extend.right().isEmpty() || width(source) != 32
                    || !disjoint(source, destination) || !load.op().equals("ld")
                    || !load.left().equals(source.substring(1)) || !load.right().startsWith("(")
                    || !dataflowInstruction(load, out.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT))
                    || !store.equals(new Instruction("ld", store.left(), source)) || !stackMemory(store.left())
                    || !copy.equals(new Instruction("ld", destination, source))
                    || !lanesDeadAfterInFunction(out, i + 3, registerBytes(source))) continue;
            String originalLoad = out.get(i).split(";", 2)[0];
            String memory = originalLoad.substring(originalLoad.indexOf(',') + 1).strip();
            out.set(i, emit(out.get(i), "ld " + destination.substring(1) + ", " + memory));
            out.set(i + 1, emit(out.get(i + 1), "extz " + destination));
            out.set(i + 2, emit(out.get(i + 2), "ld " + store.left() + ", " + destination));
            removeInstruction(out, i + 3);
        }
        for (int i = 0; i + 3 < out.size(); i++) {
            Instruction save = parsedAt(out, i), load = parsedAt(out, i + 1);
            Instruction alu = parsedAt(out, i + 2), copy = parsedAt(out, i + 3);
            String result = save.right(), temp = save.left(), source = load.right();
            if (!save.op().equals("ld") || width(result) != 32 || !disjoint(result, temp)
                    || !load.equals(new Instruction("ld", result, source)) || width(source) != 32
                    || source.equals(temp) || !alu.op().matches("add|sub|adc|sbc|and|or|xor")
                    || !alu.left().equals(temp) || !alu.right().equals(result)
                    || !copy.equals(new Instruction("ld", result, temp))) continue;
            if (!lanesDeadAfterInFunction(out, i + 3, registerBytes(temp))) continue;
            out.set(i, emit(out.get(i), alu.op() + " " + result + ", " + source));
            for (int j = i + 3; j > i; j--) removeInstruction(out, j);
        }
        for (int i = 0; i + 4 < out.size(); i++) {
            Instruction save = parsedAt(out, i), load = parsedAt(out, i + 1), extend = parsedAt(out, i + 2);
            Instruction copy = parsedAt(out, i + 3), reload = parsedAt(out, i + 4);
            String result = save.right(), home = save.left(), temp = copy.left();
            if (!save.op().equals("ld") || width(result) != 32 || registerBytes(home).size() != 4
                    || !Collections.disjoint(registerBytes(result), registerBytes(home))
                    || !disjoint(result, temp) || !Collections.disjoint(registerBytes(temp), registerBytes(home))
                    || !load.op().equals("ld") || !load.left().equals(result.substring(1))
                    || !load.right().startsWith("(") || !dataflowInstruction(load, out.get(i + 1).split(";", 2)[0].strip().toLowerCase(Locale.ROOT))
                    || !Collections.disjoint(operandBytes(load.right()), registerBytes(home))
                    || !extend.equals(new Instruction("extz", result, ""))
                    || !copy.right().equals(result) || !copy.op().equals("ld")
                    || !reload.equals(new Instruction("ld", result, home))) continue;
            Set<String> upper = new HashSet<>(registerBytes(temp));
            upper.removeAll(registerBytes(temp.substring(1)));
            if (!lanesDeadAfterInFunction(out, i + 4, registerBytes(home))
                    || !lanesDeadAfterInFunction(out, i + 4, upper)) continue;
            String originalLoad = out.get(i + 1).split(";", 2)[0];
            String memory = originalLoad.substring(originalLoad.indexOf(',') + 1).strip();
            out.set(i, emit(out.get(i), "ld " + temp.substring(1) + ", " + memory));
            for (int j = i + 4; j > i; j--) removeInstruction(out, j);
        }
        return out;
    }

    static boolean lanesDeadAfterInFunction(List<String> lines, int last, Set<String> bytes) {
        return lanesDeadAfterInFunction(lines, last, bytes, null);
    }

    private static boolean lanesDeadAfterInFunction(List<String> lines, int last, Set<String> bytes, Set<String> returnProof) {
        if (lines instanceof TrackedLines tl) {
            ModuleCache cache = tl.cache();
            int fi = cache.funcIndexOf(last);
            if (fi < 0) return false;
            FuncMeta meta = cache.meta(fi);
            if (!meta.bankStable || !meta.labelsOk) return false;
            return registerCopyDead(lines, last + 1, meta.end, bytes, meta.labels, returnProof);
        }
        int first = last;
        while (first >= 0 && !isGlobalLabelRaw(lines.get(first))) first--;
        if (first < 0) return false;
        int end = last + 1;
        while (end < lines.size() && !isGlobalLabelRaw(lines.get(end))) end++;
        Map<String, Integer> labels = new HashMap<>();
        for (int i = first + 1; i < end; i++) {
            String core = coreLower(lines.get(i));
            if (hasUnstableBankOp(core)) return false;
            if (core.endsWith(":")) if (labels.put(core.substring(0, core.length() - 1), i) != null) return false;
        }
        return registerCopyDead(lines, last + 1, end, bytes, labels, returnProof);
    }

    /** cc900 code forms outside the shared dataflow recognizer whose register effects are just
     *  their operand registers: NEG/CPL of a register and immediate INC/DEC of plain memory. */
    private static boolean cc900RegisterOnlyEffect(Instruction n, String core) {
        if (core.contains("+)") || core.contains("(-")) return false;
        if (n.op().matches("neg|cpl")) return n.right().isEmpty() && !registerBytes(n.left()).isEmpty();
        return n.op().matches("(?:inc|dec)[bw]?") && n.right().startsWith("(")
            && AsmOptimizer.parseAsmImmediate(n.left()).isPresent();
    }

    static final String PARTIAL_MODULE_MARKER = "; cc900-partial-module";
    private static boolean isPartialModule(List<String> lines) {
        return lines.contains(PARTIAL_MODULE_MARKER);
    }

    /** Caller-visible cc900 facts for the register-parameter pass only: symbols referenced
     *  outside the translated functions, translated global labels, and the argument lanes
     *  of functions already converted. Absent for every other pass. */
    record Cc900CallContext(Set<String> exported, Set<String> defined, Map<String, Set<String>> registerArgs) {}
    static final ThreadLocal<Cc900CallContext> CC900_CALL_CONTEXT = new ThreadLocal<>();
    private static final class Cc900Lanes {
        static final Set<String> SCRATCH = operandBytes("xwa xbc xde xhl");
        static final Set<String> RETURN = registerBytes("xhl");
    }

    /** cc900 register-parameter proof: {@code bytes} are dead after the call at {@code site},
     *  following returns into visible callers and the cc900 ABI at external ones. */
    static boolean lanesDeadAfterCallCc900(List<String> lines, int site, Set<String> bytes) {
        if (CC900_CALL_CONTEXT.get() == null) return false;
        return lanesDeadAfterInFunction(lines, site, bytes, new HashSet<>());
    }

    /** No assumed void/word-return ABI: prove the affected return lanes dead
     * at every direct caller. Address-taking, missing callers and recursive
     * return proofs are conservative barriers. */
    private static boolean returnedBytesDeadAtCallers(List<String> lines, int ret, Set<String> bytes, Set<String> proving) {
        Cc900CallContext cc900 = CC900_CALL_CONTEXT.get();
        if (isPartialModule(lines) && cc900 == null) return false;
        if (proving.size() >= 8) { proving.add("__cycle__"); return false; }
        if (lines instanceof TrackedLines tl) {
            ModuleCache cache = tl.cache();
            int fi = cache.funcIndexOf(ret);
            if (fi < 0) return false;
            int start = cache.funcStarts[fi];
            String startCore = cache.core(start);
            String nameLower = startCore.substring(0, startCore.length() - 1);
            if (cc900 == null && EXTERNAL_SYMBOLS.get() != null && EXTERNAL_SYMBOLS.get().contains(nameLower)) return false;
            boolean external = cc900 != null && cc900.exported().contains(nameLower);
            // Unseen cc900 callers rely only on the ABI: XWA/XBC/XDE are clobbered, XHL may be the result.
            if (external && !(Cc900Lanes.SCRATCH.containsAll(bytes) && Collections.disjoint(bytes, Cc900Lanes.RETURN))) return false;
            String memoKey = null;
            AsmOptimizerCalleeSummaries sums = null;
            if (cc900 == null) {
                sums = AsmOptimizerCalleeSummaries.of(lines);
                memoKey = nameLower + ":" + bytes;
                Boolean cached = sums.returnDeadMemo.get(memoKey);
                if (cached != null) return cached;
            }
            var refs = cache.refsToGlobal(nameLower);
            if (refs.size() > 25) return false;
            if (!proving.add(nameLower)) { proving.add("__cycle__"); return false; }
            boolean hadCycle = proving.contains("__cycle__");
            boolean called = false;
            boolean ok = true;
            for (int i : refs) {
                if (i == start) continue;
                Instruction call = cache.parsed(i);
                if (!call.op().matches("call|calr") || !call.left().equals(nameLower)
                        || !lanesDeadAfterInFunction(lines, i, bytes, proving)) { ok = false; break; }
                called = true;
            }
            proving.remove(nameLower);
            boolean res = ok && (called || external);
            if (memoKey != null && (res || !proving.contains("__cycle__"))) sums.returnDeadMemo.put(memoKey, res);
            if (!hadCycle && res) proving.remove("__cycle__");
            return res;
        }
        int start = ret;
        while (start >= 0 && !isGlobalLabelRaw(lines.get(start))) start--;
        if (start < 0) return false;
        String startCore = coreLower(lines.get(start));
        String nameLower = startCore.substring(0, startCore.length() - 1);
        if (cc900 == null && EXTERNAL_SYMBOLS.get() != null && EXTERNAL_SYMBOLS.get().contains(nameLower)) return false;
        boolean external = cc900 != null && cc900.exported().contains(nameLower);
        if (external && !(Cc900Lanes.SCRATCH.containsAll(bytes) && Collections.disjoint(bytes, Cc900Lanes.RETURN))) return false;
        if (!proving.add(nameLower)) return false;
        Pattern reference = Pattern.compile("(?<![\\w.$])" + Pattern.quote(nameLower) + "(?![\\w.$])", Pattern.CASE_INSENSITIVE);
        boolean called = false;
        for (int i = 0; i < lines.size(); i++) {
            if (i == start) continue;
            String core = stripComment(lines.get(i));
            if (core.indexOf('_') < 0 || !reference.matcher(core).find()) continue;
            Instruction call = parsedAt(lines, i);
            if (!call.op().matches("call|calr") || !call.left().equals(nameLower)
                    || !lanesDeadAfterInFunction(lines, i, bytes, proving)) return false;
            called = true;
        }
        proving.remove(nameLower);
        return called || external;
    }

    private static Set<String> deadReturnBytesForAbiLine(String raw) {
        if (raw.equals(VOID_SCRATCH_ABI)) return CLOBBERED_XWA_XHL;
        if (raw.equals(BYTE_RETURN_ABI))  return DEAD_ON_BYTE_RETURN;
        if (raw.equals(WORD_RETURN_ABI))  return DEAD_ON_WORD_RETURN;
        if (raw.equals(LONG_RETURN_ABI))  return DEAD_ON_LONG_RETURN;
        return null;
    }

    /** Explicit translator metadata, not a guessed ABI. Only current-bank
     * caller-clobbered WA/HL lanes not carrying the return value are dead;
     * flags and preserved registers are deliberately excluded. Metadata must
     * occur at the function entry. */
    private static boolean returnLanesDeadByDeclaredAbi(List<String> lines, int ret, Set<String> bytes) {
        if (!CLOBBERED_XWA_XHL.containsAll(bytes)) return false;
        if (lines instanceof TrackedLines tl) {
            ModuleCache cache = tl.cache();
            int fi = cache.funcIndexOf(ret);
            if (fi < 0) return false;
            FuncMeta meta = cache.meta(fi);
            if (meta.declaredDeadReturnBytes == null) {
                Set<String> declared = Set.of();
                for (int i = meta.start + 1; i < lines.size(); i++) {
                    String raw = lines.get(i).strip();
                    Set<String> d = deadReturnBytesForAbiLine(raw);
                    if (d != null) declared = d;
                    if (!cache.core(i).isEmpty()) break;
                }
                meta.declaredDeadReturnBytes = declared;
            }
            return meta.declaredDeadReturnBytes.containsAll(bytes);
        }
        int start = ret;
        while (start >= 0 && !isGlobalLabelRaw(lines.get(start))) start--;
        if (start < 0) return false;
        Set<String> declared = Set.of();
        for (int i = start + 1; i < lines.size(); i++) {
            String raw = lines.get(i).strip();
            Set<String> d = deadReturnBytesForAbiLine(raw);
            if (d != null) declared = d;
            if (!stripComment(raw).isEmpty()) break;
        }
        return declared.containsAll(bytes);
    }

    static Set<String> zeroExtensionBytes(String register) {
        return ZERO_EXT_BYTES_MAP.getOrDefault(register, Set.of());
    }

    /** AND does not observe an input byte whose entire mask byte is zero.
     * Its output value and flags therefore do not depend on those lanes. */
    static Set<String> constantMaskClearedBytes(String register, long mask) {
        Set<String> bytes = registerBytes(register), cleared = new HashSet<>();
        int first = bytes.stream().mapToInt(lane -> Integer.parseInt(lane.substring(lane.indexOf(':') + 1))).min().orElse(0);
        for (String lane : bytes) {
            int index = Integer.parseInt(lane.substring(lane.indexOf(':') + 1)) - first;
            if (((mask >>> (8 * index)) & 0xffL) == 0) cleared.add(lane);
        }
        return cleared;
    }

    /** Identical ANDs separated only by flag-neutral transfers with no write
     * to the masked register repeat both the value and the logical flags.
     * Preserve the first AND; stop at aliases, flag writers and CFG boundaries. */
    static List<String> eliminateRepeatedRegisterMasks(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i < out.size(); i++) {
            Instruction first = parsedAt(out, i);
            OptionalLong mask = AsmOptimizer.parseAsmImmediate(first.right());
            Set<String> lanes = registerBytes(first.left());
            if (!first.op().equals("and") || lanes.isEmpty() || mask.isEmpty()) continue;
            for (int j = i + 1; j < out.size(); j++) {
                Instruction n = parsedAt(out, j);
                String core = out.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (core.isEmpty()) continue;
                if (n.op().equals("and") && n.left().equals(first.left())
                        && AsmOptimizer.parseAsmImmediate(n.right()).equals(mask)) {
                    int before = out.size();
                    removeInstruction(out, j);
                    if (out.size() < before) j--;
                    continue;
                }
                if (!n.op().matches("ld|lda|nop") || !dataflowInstruction(n, core)
                        || !Collections.disjoint(registerBytes(n.left()), lanes)) break;
            }
        }
        return out;
    }

    /** A mask need not execute if all bytes it can change are dead, and its
     * flags are overwritten before observation. Bytes masked with FF are
     * unchanged and may remain live (e.g. A in AND WA,0FFh). */
    static List<String> eliminateDeadRegisterMasks(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 1; i >= 0; i--) {
            Instruction n = parsedAt(out, i);
            OptionalLong mask = AsmOptimizer.parseAsmImmediate(n.right());
            Set<String> changed = new HashSet<>(registerBytes(n.left()));
            if (!n.op().equals("and") || mask.isEmpty() || changed.isEmpty()) continue;
            // Complemented zero bytes identify original FF bytes: those
            // input lanes are preserved exactly by the mask.
            changed.removeAll(constantMaskClearedBytes(n.left(), ~mask.getAsLong()));
            if (flagsDeadAlongSuccessors(out, i) && (changed.isEmpty()
                    || lanesDeadAfterInFunction(out, i, changed))) removeInstruction(out, i);
        }
        return out;
    }

    private static String registerLowByte(String register) {
        return switch (register) {
            case "wa", "xwa" -> "a";
            case "bc", "xbc" -> "c";
            case "de", "xde" -> "e";
            case "hl", "xhl" -> "l";
            case "rwa0", "xwa0" -> "ra0";
            case "rwa1", "xwa1" -> "ra1";
            case "rwa2", "xwa2" -> "ra2";
            case "rwa3", "xwa3" -> "ra3";
            case "rbc0", "xbc0" -> "rc0";
            case "rbc1", "xbc1" -> "rc1";
            case "rbc2", "xbc2" -> "rc2";
            case "rbc3", "xbc3" -> "rc3";
            case "rde0", "xde0" -> "re0";
            case "rde1", "xde1" -> "re1";
            case "rde2", "xde2" -> "re2";
            case "rde3", "xde3" -> "re3";
            case "rhl0", "xhl0" -> "rl0";
            case "rhl1", "xhl1" -> "rl1";
            case "rhl2", "xhl2" -> "rl2";
            case "rhl3", "xhl3" -> "rl3";
            default -> "";
        };
    }

    /** Narrow normalized low-byte compares only when sign/overflow and other
     * non-equivalent flags are dead. Logical-result CP zero needs only Z. */
    static List<String> foldMaskedByteComparisons(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i < out.size(); i++) {
            Instruction mask = parsedAt(out, i);
            OptionalLong value = AsmOptimizer.parseAsmImmediate(mask.right());
            String low = registerLowByte(mask.left());
            if (!mask.op().equals("and") || low.isEmpty() || value.isEmpty()
                    || value.getAsLong() < 0 || value.getAsLong() > 255) continue;
            int j = i + 1;
            while (j < out.size() && out.get(j).split(";", 2)[0].isBlank()) j++;
            if (j >= out.size()) continue;
            Instruction compare = parsedAt(out, j);
            OptionalLong immediate = AsmOptimizer.parseAsmImmediate(compare.right());
            if (!compare.op().equals("cp") || !compare.left().equals(mask.left()) || immediate.isEmpty()
                    || immediate.getAsLong() < 0 || immediate.getAsLong() > 255
                    || !onlySelectedFlagsObservedAfter(out, j, Set.of("z", "nz", "eq", "ne", "c", "nc", "ult", "uge", "ule", "ugt"))) continue;
            String original = out.get(j).split(";", 2)[0];
            out.set(j, emit(out.get(j), "cp " + low + ", " + original.substring(original.indexOf(',') + 1).strip()));
        }
        for (int i = out.size() - 1; i >= 0; i--) {
            Instruction compare = parsedAt(out, i);
            OptionalLong value = AsmOptimizer.parseAsmImmediate(compare.right());
            if (!compare.op().equals("cp") || registerBytes(compare.left()).isEmpty() || value.isEmpty()
                    || value.getAsLong() != 0 || !onlySelectedFlagsObservedAfter(out, i, Set.of("z", "nz", "eq", "ne"))) continue;
            Set<String> lanes = registerBytes(compare.left());
            for (int j = i - 1; j >= 0; j--) {
                String core = out.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                Instruction producer = parsedAt(out, j);
                if (core.isEmpty()) continue;
                OptionalLong producerMask = AsmOptimizer.parseAsmImmediate(producer.right());
                boolean narrowMaskedResult = producer.op().equals("and") && producerMask.isPresent()
                    // Leave a pure wide byte-normalization mask's CP in
                    // place until dead-mask cleanup can expose a preceding
                    // byte logical producer, rather than pinning that mask
                    // solely as a Z-flag producer.
                    && producerMask.getAsLong() >= 0 && producerMask.getAsLong() < 255
                    && registerLowByte(producer.left()).equals(compare.left());
                if (producer.op().matches("and|or|xor") && (producer.left().equals(compare.left()) || narrowMaskedResult)) {
                    removeInstruction(out, i); break;
                }
                if (!producer.op().matches("ld|lda|nop") || !dataflowInstruction(producer, core)
                        || !Collections.disjoint(registerBytes(producer.left()), lanes)) break;
            }
        }
        return out;
    }

    /** Follow local successors until a complete flag overwrite. Only the
     * listed conditions may observe the old flags; opaque effects/returns
     * and cycles are rejected instead of assuming flags dead at the ABI. */
    private static boolean onlySelectedFlagsObservedAfter(List<String> lines, int last, Set<String> conditions) {
        int start = last;
        while (start >= 0 && !lines.get(start).split(";", 2)[0].strip().matches("_[\\w.$]+:")) start--;
        if (start < 0) return false;
        int end = last + 1;
        while (end < lines.size() && !lines.get(end).split(";", 2)[0].strip().matches("_[\\w.$]+:")) end++;
        Map<String, Integer> labels = new HashMap<>();
        for (int i = start + 1; i < end; i++) {
            String core = lines.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (core.endsWith(":")) if (labels.put(core.substring(0, core.length() - 1), i) != null) return false;
        }
        return selectedFlagsPath(lines, last + 1, end, labels, conditions, new HashSet<>(), new HashSet<>());
    }

    private static boolean selectedFlagsPath(List<String> lines, int first, int end, Map<String, Integer> labels,
            Set<String> conditions, Set<Integer> visiting, Set<Integer> proven) {
        if (first >= end || visiting.size() > 1000 || !visiting.add(first)) return false;
        if (proven.contains(first)) { visiting.remove(first); return true; }
        String core = lines.get(first).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        Instruction n = parsedAt(lines, first);
        boolean safe;
        if (core.isEmpty() || core.endsWith(":")) safe = selectedFlagsPath(lines, first + 1, end, labels, conditions, visiting, proven);
        else if (n.op().matches("cp|add|sub|and|or|xor") && dataflowInstruction(n, core)) safe = true;
        else if (n.op().equals("scc") && conditions.contains(n.left()) && dataflowInstruction(n, core)
                && !registerBytes(n.right()).isEmpty())
            safe = selectedFlagsPath(lines, first + 1, end, labels, conditions, visiting, proven);
        else if (n.op().matches("jr|jrl|jp")) {
            String target = n.right().isEmpty() ? n.left() : n.right();
            safe = labels.containsKey(target) && (n.right().isEmpty() || conditions.contains(n.left()))
                && selectedFlagsPath(lines, labels.get(target), end, labels, conditions, visiting, proven)
                && (n.right().isEmpty() || selectedFlagsPath(lines, first + 1, end, labels, conditions, visiting, proven));
        } else safe = n.op().matches("ld|lda|extz|nop") && dataflowInstruction(n, core)
            && selectedFlagsPath(lines, first + 1, end, labels, conditions, visiting, proven);
        visiting.remove(first);
        if (safe) proven.add(first);
        return safe;
    }

    /** Shift the original register when a narrowing copy-back observes only
     * its low half. The temporary and the source's changed upper half must
     * both be dead, including at every direct caller of a narrow return. */
    static List<String> foldNarrowingShiftCopies(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        boolean protectedFunction = false;
        for (int i = 0; i + 2 < out.size(); i++) {
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_BEGIN)) protectedFunction = true;
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_END)) protectedFunction = false;
            if (protectedFunction) continue;
            Instruction copy = parsedAt(out, i), shift = parsedAt(out, i + 1), result = parsedAt(out, i + 2);
            String temp = copy.left(), source = copy.right();
            if (!copy.op().equals("ld") || !disjoint(temp, source) || width(temp) < 16
                    || !shift.op().matches("srl|sra|sla") || !shift.right().equals(temp)
                    || AsmOptimizer.parseAsmImmediate(shift.left()).orElse(0) < 1
                    || AsmOptimizer.parseAsmImmediate(shift.left()).orElse(0) > 16
                    || !result.equals(new Instruction("ld", lowHalfRegister(source), lowHalfRegister(temp)))
                    || !legalNarrowCopy(result.left(), result.right())) continue;
            Set<String> changed = new HashSet<>(registerBytes(temp));
            Set<String> upper = new HashSet<>(registerBytes(source));
            upper.removeAll(registerBytes(result.left()));
            changed.addAll(upper);
            if (!lanesDeadAfterInFunction(out, i + 2, changed, new HashSet<>())) continue;
            out.set(i + 1, emit(out.get(i + 1), shift.op() + " " + shift.left() + ", " + source));
            removeInstruction(out, i + 2);
            removeInstruction(out, i);
            i--;
        }
        return out;
    }

    /** Bypass a dead ordinary temporary in a full-register copy chain
     * (LD T,S / LD D,T). LD is flag-neutral and one side may be a bank register. */
    static List<String> foldCopyThroughDeadTemporary(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        boolean protectedFunction = false;
        String full = "x(?:wa|bc|de|hl|ix|iy|iz)", bank = "x(?:wa|bc|de|hl)[1-3]";
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_BEGIN)) protectedFunction = true;
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_END)) protectedFunction = false;
            if (protectedFunction) continue;
            Instruction first = parsedAt(out, i);
            if (!first.op().equals("ld") || !first.left().matches("x(?:wa|bc|de|hl)")
                    || !(first.right().matches(full) || first.right().matches(bank))) continue;
            int j = i + 1;
            while (j < out.size() && out.get(j).split(";", 2)[0].isBlank()) j++;
            if (j >= out.size()) continue;
            Instruction second = parsedAt(out, j);
            String temp = first.left(), source = first.right(), destination = second.left();
            if (!second.op().equals("ld") || !second.right().equals(temp)
                    || !(destination.matches(full) || destination.matches(bank))
                    || destination.equals(source) || destination.equals(temp)
                    || source.matches(bank) && destination.matches(bank)
                    || !Collections.disjoint(registerBytes(destination), registerBytes(temp))
                    || registerBytes(destination).isEmpty()) continue;
            if (!lanesDeadAfterInFunction(out, j, registerBytes(temp), new HashSet<>())) continue;
            out.set(i, emit(out.get(i), "ld " + destination + ", " + source));
            removeInstruction(out, j);
        }
        return out;
    }

    /** Bypass an ordinary byte temporary when its value is dead on every successor.
     * Only one endpoint may be an absolute bank register (encodable register LD). */
    static List<String> foldByteCopyThroughDeadTemporary(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        String ordinary = "[wabcdehl]", bank = "r[wabcdehl][1-3]";
        for (int i = 0; i < out.size(); i++) {
            Instruction first = parsedAt(out, i);
            if (!first.op().equals("ld") || !first.left().matches(ordinary)
                    || !(first.right().matches(ordinary) || first.right().matches(bank))) continue;
            int j = i + 1;
            while (j < out.size() && out.get(j).split(";", 2)[0].isBlank()) j++;
            if (j >= out.size()) continue;
            Instruction second = parsedAt(out, j);
            String temp = first.left(), source = first.right(), destination = second.left();
            if (!second.op().equals("ld") || !second.right().equals(temp)
                    || !(destination.matches(ordinary) || destination.matches(bank))
                    || destination.equals(source) || destination.equals(temp)
                    || source.matches(bank) && destination.matches(bank)
                    || registerBytes(source).size() != 1 || registerBytes(destination).size() != 1
                    || !Collections.disjoint(registerBytes(destination), registerBytes(temp))
                    || !lanesDeadAfterInFunction(out, j, registerBytes(temp))) continue;
            out.set(i, emit(out.get(i), "ld " + destination + ", " + source));
            removeInstruction(out, j);
        }
        return out;
    }

    /** Narrow a local save only when its upper word is untouched and changing
     * stack depth cannot affect any instruction in the window. */
    static List<String> narrowLocalRegisterSaves(List<String> lines) {
        return narrowLocalRegisterSaves(lines, true);
    }

    /** Same local proof without assuming a compiler register-bank ABI. Explicit
     * bank aliases and bank/status changes are barriers in this mode. */
    static List<String> narrowRuntimeRegisterSaves(List<String> lines) {
        return narrowLocalRegisterSaves(lines, false);
    }

    private static List<String> narrowLocalRegisterSaves(List<String> lines, boolean requireBankZero) {
        var out = workingCopy(lines);
        if (requireBankZero && !lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i < out.size(); i++) {
            Instruction save = parsedAt(out, i);
            if (!save.op().equals("push") || !save.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)")) continue;
            String full = save.left(), word = full.substring(1);
            var upper = new HashSet<>(registerBytes(full)); upper.removeAll(registerBytes(word));
            for (int j = i + 1; j < out.size() && j <= i + 64; j++) {
                String core = out.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (core.isEmpty()) continue;
                Instruction n = parse(core);
                if (n.equals(new Instruction("pop", full, ""))) {
                    out.set(i, emit(out.get(i), "push " + word));
                    out.set(j, emit(out.get(j), "pop " + word));
                    break;
                }
                if (core.matches(".*\\b(?:xsp|sp|sr|rfp|f)\\b.*")
                        || !requireBankZero && core.matches(".*\\b(?:[rqx]?(?:wa|bc|de|hl)|[rq]?[wabcdehl])[0-3]\\b.*")
                        || !Collections.disjoint(operandBytes(core), upper)) break;
                // Block transfers implicitly update full pointers and only word BC.
                if (n.op().matches("ldirw?|lddrw?")) {
                    if (!full.equals("xbc") || !core.matches("(?:ldirw?|lddrw?) \\(xde[+-]\\),\\s*\\(xhl[+-]\\)")) break;
                    continue;
                }
                if (!dataflowInstruction(n, core)
                        || !n.op().matches("ld|lda|add|sub|adc|sbc|and|or|xor|cp|inc|dec|sla|sra|srl|extz|exts|bit|scc|nop")) break;
            }
        }
        return out;
    }

    /** Narrow balanced 4-byte shrink-wrapped `push xR`/`pop xR` saves to 2-byte `push rR`/`pop rR`
     *  when the upper 16 bits are unused across the function and stack offsets above the save
     *  can be rebased by -2 along the verified CFG. */
    static List<String> narrowShrinkWrappedSaves(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI) || isPartialModule(lines)) return out;
        for (int end = out.size(), start = end - 1; start >= 0; start--) {
            if (!isGlobalLabelRaw(out.get(start))) continue;
            if (protectedFunction(out, start, end) || !frameAddressUnescaped(out, start)) { end = start; continue; }
            List<Integer> positions = new ArrayList<>();
            List<Instruction> code = new ArrayList<>();
            for (int j = start + 1; j < end; j++) {
                String raw = out.get(j);
                if (raw.startsWith(AsmOptimizer.PROTECTED_END) || coreLower(raw).equals("end")) break;
                Instruction inst = parsedAt(out, j);
                if (!inst.op().isEmpty()) { positions.add(j); code.add(inst); }
            }
            if (code.size() < 4) { end = start; continue; }
            Set<String> cands = new LinkedHashSet<>();
            for (int k = 0; k < code.size(); k++) {
                Instruction n = code.get(k);
                if (n.op().equals("push") && n.left().matches("x(?:bc|de|ix|iy|iz)|x(?:wa|bc|de|hl)[12]"))
                    cands.add(n.left());
            }
            if (cands.isEmpty()) { end = start; continue; }
            Map<Integer, Integer> depths = calleeStackDepths(code);
            if (depths == null) { end = start; continue; }
            Map<String, Integer> labels = new HashMap<>();
            boolean lblOk = true;
            for (int k = 0; k < code.size(); k++) if (code.get(k).op().endsWith(":")) {
                if (labels.put(code.get(k).op().substring(0, code.get(k).op().length() - 1), k) != null) { lblOk = false; break; }
            }
            if (!lblOk) { end = start; continue; }
            var sums = AsmOptimizerCalleeSummaries.of(out);
            for (String xreg : cands) {
                String narrow = xreg.matches("x(?:wa|bc|de|hl)[12]") ? "r" + xreg.substring(1) : xreg.substring(1);
                Set<String> low = registerBytes(narrow);
                if (low.size() != 2) continue;
                Set<String> upper = new HashSet<>(registerBytes(xreg));
                upper.removeAll(low);
                // Verify upper 16 bits are never touched anywhere outside push/pop xreg.
                boolean upperFree = true;
                boolean hasPush = false, hasPop = false;
                for (int k = 0; k < code.size() && upperFree; k++) {
                    if (!depths.containsKey(k)) continue;
                    Instruction n = code.get(k);
                    String op = n.op();
                    if (op.endsWith(":") || n.equals(new Instruction("ret", "", "")) || isUnreachableTrap(n)) continue;
                    if (op.equals("push") && n.left().equals(xreg)) { hasPush = true; continue; }
                    if (op.equals("pop") && n.left().equals(xreg)) { hasPop = true; continue; }
                    if (op.equals("call") || op.equals("calr")) {
                        if (!sums.preservesPatterns(n.left(), upper)) upperFree = false;
                        continue;
                    }
                    if (op.equals("jp") && n.right().isEmpty() && isGlobalName(n.left())) {
                        if (!sums.preservesPatterns(n.left(), upper)) upperFree = false;
                        continue;
                    }
                    if (op.matches("jr|jrl|jp|djnz")) {
                        if (op.equals("djnz") && !Collections.disjoint(registerBytes(n.right().isEmpty() ? "b" : n.left()), upper)) upperFree = false;
                        continue;
                    }
                    String core = coreLower(out.get(positions.get(k)));
                    if (!op.equals("swi") && frameOpaqueButStackFree(n, core)) {
                        if (!Collections.disjoint(operandBytes(core), upper)) upperFree = false;
                        continue;
                    }
                    Instruction eff = memoryImmediateEffect(n);
                    if (!dataflowInstruction(eff, core) && !AsmOptimizerQAllocation.isExtraSafeDataflow(n, core)) { upperFree = false; continue; }
                    if (!Collections.disjoint(operandBytes(core), upper)) upperFree = false;
                }
                if (!upperFree || !hasPush || !hasPop) continue;
                // Track push depth of xreg across CFG (must be 0 or 1 at every point, 0 at exits).
                int[] state = new int[code.size()]; // -1 unvisited, 0 not pushed, >0 = pushBaseDepth + 1
                Arrays.fill(state, -1);
                ArrayDeque<int[]> work = new ArrayDeque<>();
                work.add(new int[]{0, 0});
                boolean cfgOk = true;
                while (!work.isEmpty() && cfgOk) {
                    int[] cur = work.removeFirst();
                    int k = cur[0], st = cur[1];
                    if (k < 0 || k >= code.size()) { cfgOk = false; break; }
                    if (state[k] != -1) { if (state[k] != st) cfgOk = false; continue; }
                    state[k] = st;
                    Instruction n = code.get(k);
                    int nextSt = st;
                    if (n.op().equals("push") && n.left().equals(xreg)) {
                        if (st != 0) { cfgOk = false; break; }
                        nextSt = depths.get(k) + 4 + 1; // depth right after push xreg, +1 sentinel
                    } else if (n.op().equals("pop") && n.left().equals(xreg)) {
                        if (st == 0 || depths.get(k) != st - 1) { cfgOk = false; break; }
                        nextSt = 0;
                    }
                    if (isUnreachableTrap(n)) continue;
                    if (n.op().equals("ret") && n.left().isEmpty()) { if (nextSt != 0) cfgOk = false; continue; }
                    if (n.op().matches("jr|jrl|jp|djnz")) {
                        String tgt = n.right().isEmpty() ? n.left() : n.right();
                        if (n.op().equals("jp") && n.right().isEmpty() && isGlobalName(tgt)) {
                            if (nextSt != 0) cfgOk = false;
                            continue;
                        }
                        Integer ti = labels.get(tgt);
                        if (ti == null) { cfgOk = false; break; }
                        work.add(new int[]{ti, nextSt});
                        if (n.right().isEmpty() && !n.op().equals("djnz")) continue;
                    }
                    work.add(new int[]{k + 1, nextSt});
                }
                if (!cfgOk) continue;
                // Check & prepare (xsp+off) rebases where xreg is pushed.
                Map<Integer, String> rewrites = new HashMap<>();
                boolean memOk = true;
                for (int k = 0; k < code.size() && memOk; k++) {
                    if (state[k] <= 0) continue;
                    Instruction n = code.get(k);
                    if (n.op().equals("pop") && n.left().equals(xreg)) continue;
                    String raw = out.get(positions.get(k));
                    String core = coreLower(raw);
                    if (core.matches("add xsp, -?\\d+")) { memOk = false; break; }
                    if (!core.contains("(xsp+")) continue;
                    int below = depths.get(k) - (state[k] - 1);
                    if (below < 0) { memOk = false; break; }
                    Matcher m = PATTERN_XSP_SLOT.matcher(raw);
                    StringBuffer sb = new StringBuffer();
                    boolean touched = false;
                    while (m.find()) {
                        String tok = m.group();
                        int off = Integer.parseInt(tok.substring(5, tok.length() - 1));
                        int w = stackAccessWidth(n);
                        if (w == 0) { memOk = false; break; }
                        if (off < below) {
                            if (off + w > below) { memOk = false; break; }
                            m.appendReplacement(sb, Matcher.quoteReplacement(tok));
                        } else if (off < below + 4) {
                            memOk = false; break;
                        } else {
                            int noff = off - 2;
                            if (noff < 0 || noff > 32767) { memOk = false; break; }
                            m.appendReplacement(sb, Matcher.quoteReplacement("(xsp+" + noff + ")"));
                            touched = true;
                        }
                    }
                    m.appendTail(sb);
                    if (touched) rewrites.put(k, sb.toString());
                }
                if (!memOk) continue;
                // Apply narrowing + rebases and update code/depths for subsequent candidates in same function.
                for (int k = 0; k < code.size(); k++) {
                    Instruction n = code.get(k);
                    if (n.op().equals("push") && n.left().equals(xreg)) {
                        String nl = emit(out.get(positions.get(k)), "push " + narrow);
                        out.set(positions.get(k), nl);
                        code.set(k, new Instruction("push", narrow, ""));
                    } else if (n.op().equals("pop") && n.left().equals(xreg)) {
                        String nl = emit(out.get(positions.get(k)), "pop " + narrow);
                        out.set(positions.get(k), nl);
                        code.set(k, new Instruction("pop", narrow, ""));
                    } else if (rewrites.containsKey(k)) {
                        String nl = rewrites.get(k);
                        out.set(positions.get(k), nl);
                        code.set(k, parsedAt(out, positions.get(k)));
                    }
                }
                depths = calleeStackDepths(code);
                if (depths == null) break;
                sums = AsmOptimizerCalleeSummaries.of(out);
            }
            end = start;
        }
        return out;
    }
    static List<String> mergeSeparatedStackAdjustments(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        boolean protectedFunction = false;
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_BEGIN)) protectedFunction = true;
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_END)) protectedFunction = false;
            if (protectedFunction) continue;
            Instruction first = parsedAt(out, i);
            if (!first.op().matches("inc|dec") || !first.right().equals("xsp") || !first.left().matches("[1-8]")) continue;
            for (int j = i + 1; j < out.size() && j <= i + 12; j++) {
                Instruction n = parsedAt(out, j);
                String core = out.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (core.isEmpty()) continue;
                if (n.op().matches("add|sub") && n.left().equals("xsp")) {
                    OptionalLong amount = AsmOptimizer.parseAsmImmediate(n.right());
                    if (amount.isEmpty() || amount.getAsLong() < -32767 || amount.getAsLong() > 32767) break;
                    long total = (n.op().equals("sub") ? -amount.getAsLong() : amount.getAsLong())
                        + Integer.parseInt(first.left()) * (first.op().equals("dec") ? -1 : 1);
                    if (total == 0 || Math.abs(total) > 32767 || !flagsDeadAfterNeutralEpilogue(out, j)) break;
                    out.set(j, emit(out.get(j), "add xsp, " + total));
                    removeInstruction(out, i);
                    i--;
                    break;
                }
                if (!dataflowInstruction(n, core) || !n.op().matches("ld|extz|srl|sra|sla|nop")
                        || core.contains("(") || core.matches(".*\\bxsp\\b.*")) break;
            }
        }
        return out;
    }

    private static boolean flagsDeadAfterNeutralEpilogue(List<String> lines, int last) {
        if (flagsDeadAlongSuccessors(lines, last)) return true;
        for (int j = last + 1; j < lines.size(); j++) {
            Instruction n = parsedAt(lines, j);
            String core = lines.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (core.isEmpty()) continue;
            if (n.equals(new Instruction("ret", "", ""))) {
                int start = last;
                while (start >= 0 && !parsedAt(lines, start).op().matches("_[\\w.$]+:")) start--;
                return start >= 0 && returnFlagsDeadAtCallers(lines,
                    parsedAt(lines, start).op().replaceFirst(":$", ""), true);
            }
            if (!dataflowInstruction(n, core) || !n.op().matches("ld|pop|nop")) return false;
        }
        return false;
    }

    /** Bypass a byte accumulator with explicit caller liveness proofs. No
     * guessed narrow-return ABI: every changed scratch lane and XOR status
     * must be dead locally or at all direct callers. */
    static List<String> foldByteReturnCopies(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 2; i >= 0; i--) {
            Instruction first = parsedAt(out, i), second = parsedAt(out, i + 1);
            String temp = first.left(), source = first.right(), dest = second.left();
            if (!first.op().equals("ld") || !second.equals(new Instruction("ld", dest, temp))
                    || !temp.matches("[wabcdehl]") || !source.matches("[wabcdehl]") || !dest.matches("[wabcdehl]")
                    || temp.equals(source) || temp.equals(dest) || source.equals(dest)
                    || !lanesDeadAfterInFunction(out, i + 1, registerBytes(temp), new HashSet<>())) continue;
            out.set(i + 1, emit(out.get(i + 1), "ld " + dest + ", " + source));
            removeInstruction(out, i);
        }
        for (int i = out.size() - 1; i >= 0; i--) {
            Instruction n = parsedAt(out, i);
            if (!n.op().equals("xor") || !n.left().equals(n.right()) || !n.left().matches("[wabcdehl]")
                    || !lanesDeadAfterInFunction(out, i, registerBytes(n.left()), new HashSet<>())) continue;
            if (flagsDeadAfterNeutralEpilogue(out, i)) removeInstruction(out, i);
        }
        return out;
    }

    /** Coalesce `ld D,S` with every reaching `ld S,x` (rewritten to `ld D,x`).
     * Each definition must reach the copy only through straight-line code and
     * unconditional jumps that neither read nor write D or S, so D's old value
     * is dead on that path; S must be dead after the copy. Typical case: a
     * merged result built in a saved register and copied into the return
     * register, whose save then becomes removable. */
    static List<String> coalesceCopiesWithReachingLoads(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        String ordinary = "[wabcdehl]|wa|bc|de|hl";
        Map<String, Integer> tokenLines = null;
        boolean fenced = false;
        int fnStart = -1;
        for (int c = 0; c < out.size(); c++) {
            String raw = out.get(c);
            if (raw.startsWith(AsmOptimizer.PROTECTED_BEGIN)) { fenced = true; continue; }
            if (raw.startsWith(AsmOptimizer.PROTECTED_END)) { fenced = false; fnStart = -1; continue; }
            if (isGlobalLabelRaw(raw)) { fnStart = c; continue; }
            if (fenced || fnStart < 0) continue;
            Instruction copy = parsedAt(out, c);
            String d = copy.left(), s = copy.right();
            // The source may be any 16-bit register whose loads have an ordinary-register form:
            // index and Q-bank temporaries are typical phi/spill homes.
            if (!copy.op().equals("ld") || !d.matches(ordinary)
                    || !(s.matches(ordinary) || s.matches("i[xyz]|q(?:wa|bc|de|hl|i[xyz])"))
                    || registerBytes(d).isEmpty() || registerBytes(d).size() != registerBytes(s).size()
                    || !Collections.disjoint(registerBytes(d), registerBytes(s))) continue;
            int fnEnd = c + 1;
            while (fnEnd < out.size() && !isGlobalLabelRaw(out.get(fnEnd))
                    && !out.get(fnEnd).startsWith(AsmOptimizer.PROTECTED_BEGIN)
                    && !out.get(fnEnd).startsWith(AsmOptimizer.PROTECTED_END)) fnEnd++;
            if (tokenLines == null) tokenLines = countIdentLines(out, true);
            List<Integer> defs = reachingCopyLoads(out, fnStart, fnEnd, c, d, s, tokenLines);
            if (defs == null || !lanesDeadAfterInFunction(out, c, registerBytes(s))) continue;
            // Apply bottom-up: a definition that becomes `ld D,D` is deleted.
            List<Integer> edits = new ArrayList<>(defs);
            edits.add(c);
            edits.sort(Collections.reverseOrder());
            for (int at : edits) {
                String operand = rawOperand(out.get(at), 1);
                if (at == c || operand.equalsIgnoreCase(d)) removeInstruction(out, at);
                else out.set(at, emit(out.get(at), "ld " + d + ", " + operand));
            }
            c = Math.max(fnStart, edits.get(edits.size() - 1) - 1);
        }
        return out;
    }

    /** Lines of `ld S,x` that are the only reaching definitions of S at `copy`,
     * or null when any path is not provably straight-line and D/S-free. */
    private static List<Integer> reachingCopyLoads(List<String> lines, int fnStart, int fnEnd, int copy,
            String d, String s, Map<String, Integer> tokenLines) {
        Set<String> touched = new HashSet<>(registerBytes(d));
        touched.addAll(registerBytes(s));
        Map<String, List<Integer>> jumps = new HashMap<>();
        for (int i = fnStart + 1; i < fnEnd; i++) {
            Instruction n = parsedAt(lines, i);
            if (!n.op().matches("jr|jrl|jp|djnz")) continue;
            String target = n.right().isEmpty() ? n.left() : n.right();
            jumps.computeIfAbsent(target, k -> new ArrayList<>()).add(i);
        }
        List<Integer> defs = new ArrayList<>();
        Set<Integer> visited = new HashSet<>();
        ArrayDeque<Integer> work = new ArrayDeque<>();
        work.add(copy);
        while (!work.isEmpty()) {
            int point = work.pop();
            List<Integer> preds = new ArrayList<>();
            int i = point - 1;
            for (; i > fnStart; i--) {
                String core = coreLower(lines.get(i));
                if (core.isEmpty()) continue;
                if (core.endsWith(":")) {
                    String label = core.substring(0, core.length() - 1);
                    List<Integer> from = jumps.getOrDefault(label, List.of());
                    // Every other mention (data, address, foreign jump) is an unknown predecessor.
                    if (tokenLines.getOrDefault(label, 0) != from.size() + 1) return null;
                    preds.addAll(from);
                    continue;
                }
                Instruction n = parsedAt(lines, i);
                boolean noFallThrough = n.op().matches("ret|reti|retd")
                    || (n.op().matches("jr|jrl|jp") && n.right().isEmpty());
                if (!noFallThrough) preds.add(i);
                break;
            }
            if (i <= fnStart) return null;
            for (int p : preds) {
                if (!visited.add(p)) return null;
                Instruction n = parsedAt(lines, p);
                String core = coreLower(lines.get(p));
                if (n.op().matches("jr|jrl|jp")) {
                    if (!n.right().isEmpty() || n.left().startsWith("(")) return null;
                    work.add(p);
                } else if (n.op().equals("ld") && n.left().equals(s) && dataflowInstruction(n, core)) {
                    defs.add(p);
                } else if (!dataflowInstruction(n, core) || !Collections.disjoint(operandBytes(core), touched)) {
                    return null;
                } else {
                    work.add(p);
                }
            }
        }
        return defs.isEmpty() ? null : defs;
    }

    /** Replace direct calls of a leaf `F: ld R,src ; ret` with the load itself
     * when src is an immediate or an absolute address. The load is flag-neutral
     * and stack-independent, so only the return-address traffic disappears.
     * F is deleted once nothing else (module or includes) references it. */
    static List<String> inlineSingleLoadLeaves(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        record Leaf(int start, int end, String body) {}
        Map<String, Leaf> leaves = new HashMap<>();
        boolean fenced = false;
        for (int start = 0; start < out.size(); start++) {
            String raw = out.get(start);
            if (raw.startsWith(AsmOptimizer.PROTECTED_BEGIN)) fenced = true;
            if (raw.startsWith(AsmOptimizer.PROTECTED_END)) fenced = false;
            if (fenced || !isGlobalLabelRaw(raw)) continue;
            List<Integer> code = new ArrayList<>();
            int end = start + 1;
            boolean ok = true;
            for (; end < out.size() && !isGlobalLabelRaw(out.get(end)); end++) {
                if (out.get(end).startsWith(AsmOptimizer.PROTECTED_BEGIN)
                        || out.get(end).startsWith(AsmOptimizer.PROTECTED_END)) break;
                String core = coreLower(out.get(end));
                if (core.isEmpty()) continue;
                if (core.equals("end")) break;
                code.add(end);
                if (code.size() > 2) { ok = false; break; }
            }
            if (!ok || code.size() != 2 || !parsedAt(out, code.get(1)).equals(new Instruction("ret", "", ""))) continue;
            Instruction load = parsedAt(out, code.get(0));
            String core = coreLower(out.get(code.get(0)));
            String src = load.right();
            boolean absolute = src.matches("\\(_?[\\w.$]+(?:[+-][\\w.$]+)*\\)") && operandBytes(src).isEmpty()
                && !src.contains("sp");
            if (!load.op().equals("ld") || !ordinaryMemoryRegister(load.left()) || !dataflowInstruction(load, core)
                    || !(absolute || AsmOptimizer.parseAsmImmediate(src).isPresent())) continue;
            String name = coreLower(raw);
            leaves.put(name.substring(0, name.length() - 1),
                new Leaf(start, code.get(1), stripComment(out.get(code.get(0)))));
        }
        if (leaves.isEmpty()) return out;
        Set<String> inlined = new HashSet<>();
        for (int i = 0; i < out.size(); i++) {
            Instruction call = parsedAt(out, i);
            if (!call.op().matches("call|calr") || !call.right().isEmpty()) continue;
            Leaf leaf = leaves.get(call.left());
            if (leaf == null || (i > leaf.start() && i <= leaf.end())) continue;
            out.set(i, emit(out.get(i), leaf.body()));
            inlined.add(call.left());
        }
        Set<String> external = EXTERNAL_SYMBOLS.get();
        if (inlined.isEmpty() || external == null) return out;
        Map<String, Integer> tokenLines = countIdentLines(out, true);
        List<Leaf> dead = new ArrayList<>();
        for (String name : inlined)
            if (!external.contains(name) && tokenLines.getOrDefault(name, 0) == 1) dead.add(leaves.get(name));
        dead.sort((a, b) -> Integer.compare(b.start(), a.start()));
        for (Leaf leaf : dead) out.subList(leaf.start(), leaf.end() + 1).clear();
        return out;
    }

    static List<String> eliminateDeadRegisterZeroes(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 1; i >= 0; i--) {
            Instruction n = parsedAt(out, i);
            Set<String> lanes = registerBytes(n.left());
            if (n.op().equals("xor") && n.left().equals(n.right()) && !lanes.isEmpty()
                    && lanesDeadAfterInFunction(out, i, lanes) && flagsDeadAlongSuccessors(out, i)) removeInstruction(out, i);
        }
        return out;
    }

    /** Read an index byte directly instead of copying and shifting/masking a word.
     * Preserve the index, the temporary's live lanes, and all observed flags. */
    static List<String> foldIndexByteExtraction(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 2; i >= 0; i--) {
            Instruction copy = parsedAt(out, i), shift = parsedAt(out, i + 1);
            String word = copy.left();
            boolean high = shift.op().equals("srl") && shift.right().equals(word)
                && AsmOptimizer.parseAsmImmediate(shift.left()).orElse(-1) == 8;
            boolean low = shift.op().equals("and") && shift.left().equals(word)
                && AsmOptimizer.parseAsmImmediate(shift.right()).orElse(-1) == 255;
            if (!copy.op().equals("ld") || !word.matches("wa|bc|de|hl")
                    || !copy.right().matches("i[xyz]") || !(high || low)
                    || !flagsDeadAlongSuccessors(out, i + 1)
                    || !lanesDeadAfterInFunction(out, i + 1, registerBytes(word.substring(0, 1)))) continue;
            out.set(i, emit(out.get(i), "ld " + lowByte(word) + ", " + copy.right() + (high ? "h" : "l")));
            removeInstruction(out, i + 1);
        }
        return out;
    }

    static String lowHalfRegister(String register) {
        return switch (register) {
            case "xwa0" -> "rwa0"; case "xwa1" -> "rwa1"; case "xwa2" -> "rwa2"; case "xwa3" -> "rwa3";
            case "xbc0" -> "rbc0"; case "xbc1" -> "rbc1"; case "xbc2" -> "rbc2"; case "xbc3" -> "rbc3";
            case "xde0" -> "rde0"; case "xde1" -> "rde1"; case "xde2" -> "rde2"; case "xde3" -> "rde3";
            case "xhl0" -> "rhl0"; case "xhl1" -> "rhl1"; case "xhl2" -> "rhl2"; case "xhl3" -> "rhl3";
            case "xwa" -> "wa"; case "xbc" -> "bc"; case "xde" -> "de"; case "xhl" -> "hl";
            case "xix" -> "ix"; case "xiy" -> "iy"; case "xiz" -> "iz";
            default -> registerLowByte(register);
        };
    }

    /** A wide register copy need only copy its low half when the destination's
     * upper lanes are dead, including proven dead lanes at every direct caller.
     * This can expose an earlier wide save as dead after a partial overwrite. */
    static List<String> narrowRegisterCopiesWithDeadUpperHalves(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i < out.size(); i++) {
            Instruction n = parsedAt(out, i);
            Set<String> destination = registerBytes(n.left()), source = registerBytes(n.right());
            String lowDestination = lowHalfRegister(n.left()), lowSource = lowHalfRegister(n.right());
            if (!n.op().equals("ld") || destination.size() < 2 || destination.size() != source.size()
                    || !Collections.disjoint(destination, source) || lowDestination.isEmpty() || lowSource.isEmpty()
                    || !legalNarrowCopy(lowDestination, lowSource)) continue;
            Set<String> upper = new HashSet<>(destination);
            upper.removeAll(registerBytes(lowDestination));
            if (upper.size() != destination.size() / 2 || registerBytes(lowSource).size() != source.size() / 2) continue;
            if (lanesDeadAfterInFunction(out, i, upper, new HashSet<>()))
                out.set(i, emit(out.get(i), "ld " + lowDestination + ", " + lowSource));
        }
        return out;
    }

    /** Keep a spilled value in its source or eventual destination. Restrict the proof to
     * a straight-line window ending in a complete overwrite of the stack slot.
     * Unknown memory, overlapping accesses, SP changes and escaped frame
     * addresses are barriers. Non-frame accesses cannot alias a proven
     * private frame cell; their order and widths are unchanged. */
    static List<String> foldDeadStackRoundtrips(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        boolean protectedFunction = false;
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_BEGIN)) protectedFunction = true;
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_END)) protectedFunction = false;
            if (protectedFunction) continue;
            Instruction store = parsedAt(out, i);
            if (!store.op().equals("ld") || !stackMemory(store.left()) || !ordinaryMemoryRegister(store.right())
                    || !frameAddressUnescaped(out, i)) continue;
            int offset = Integer.parseInt(store.left().substring(5, store.left().length() - 1));
            int size = width(store.right()) / 8, reload = -1;
            boolean privateCell = privateFixedFrameCell(out, i, store.left(), size);
            String destination = "";
            boolean overwritten = false;
            for (int j = i + 1; j < out.size(); j++) {
                Instruction n = parsedAt(out, j);
                String core = out.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (core.isEmpty()) continue;
                Instruction effect = memoryImmediateEffect(n);
                if (!dataflowInstruction(effect, core) || n.op().matches("pushw?|pop")
                        || n.left().equals("xsp")) break;
                boolean stop = false;
                for (String operand : List.of(n.left(), n.right())) {
                    if (!operand.contains("(")) continue;
                    if (!stackMemory(operand)) {
                        if (privateCell && effect.op().equals("ld") && !operand.contains("xsp"))
                            continue;
                        stop = true; break;
                    }
                    if (!effect.op().equals("ld")) { stop = true; break; }
                    int at = Integer.parseInt(operand.substring(5, operand.length() - 1));
                    int accessSize = n.op().equals("ldb") ? 1 : n.op().equals("ldw") ? 2
                        : width(operand.equals(n.left()) ? n.right() : n.left()) / 8;
                    if (accessSize == 0) { stop = true; break; }
                    if (at >= offset + size || at + accessSize <= offset) continue;
                    if (reload < 0 && operand.equals(n.right()) && at == offset && accessSize == size
                            && disjoint(n.left(), store.right())) {
                        reload = j; destination = n.left();
                    } else if (reload >= 0 && operand.equals(n.left()) && at <= offset && at + accessSize >= offset + size) {
                        overwritten = true;
                    } else stop = true;
                }
                if (stop || overwritten) break;
            }
            if (!overwritten || reload < 0) continue;
            Set<String> lanes = registerBytes(destination);
            Set<String> source = registerBytes(store.right());
            boolean untouched = true, sourceUntouched = true;
            for (int j = i + 1; j < reload; j++) {
                String core = out.get(j).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                Set<String> used = operandBytes(core);
                if (!Collections.disjoint(used, lanes)) untouched = false;
                if (!Collections.disjoint(used, source)) sourceUntouched = false;
            }
            if (!legalNarrowCopy(destination, store.right())) continue;
            if (untouched) {
                out.set(i, emit(out.get(i), "ld " + destination + ", " + store.right()));
                removeInstruction(out, reload);
            } else if (sourceUntouched) {
                out.set(reload, emit(out.get(reload), "ld " + destination + ", " + store.right()));
                removeInstruction(out, i);
            }
        }
        return out;
    }

    /** LD T,S; LD (stack),T -> LD (stack),S when the copied T lanes are
     * dead on every successor. The store keeps its width and address, and
     * both instructions are flag-neutral. Explicit-bank sources require the
     * ordinary-register bridge and must not be routed directly to memory. */
    static List<String> foldRegisterCopyToStackStores(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i + 1 < out.size(); i++) {
            Instruction copy = parsedAt(out, i), store = parsedAt(out, i + 1);
            Set<String> temp = registerBytes(copy.left()), source = registerBytes(copy.right());
            if (!copy.op().equals("ld") || temp.isEmpty() || temp.size() != source.size()
                    // Memory stores use the ordinary-register encoding, not
                    // the extended register IDs used by banked LD R,R.
                    || !ordinaryMemoryRegister(copy.right())
                    || !Collections.disjoint(temp, source) || !store.op().equals("ld")
                    || !store.right().equals(copy.left())
                    || !store.left().startsWith("(") || !store.left().endsWith(")")
                    || store.left().matches("\\([+-].*|.*[+-]\\)")
                    || !Collections.disjoint(operandBytes(store.left()), temp)
                    || !lanesDeadAfterInFunction(out, i + 1, temp)) continue;
            String rawStore = out.get(i + 1).split(";", 2)[0].strip();
            int spIdx = rawStore.indexOf(' '), commaIdx = rawStore.indexOf(',');
            String origDest = (spIdx > 0 && commaIdx > spIdx) ? rawStore.substring(spIdx + 1, commaIdx).trim() : store.left();
            out.set(i, emit(out.get(i), "ld " + origDest + ", " + copy.right()));
            removeInstruction(out, i + 1);
        }
        return out;
    }

    /** LD T,R; LD R,(stack); OP R,T -> OP R,(stack) for commutative
     * operations (and/or/xor/add/adc: every flag is symmetric in the operands). Preserve the stack read's width and logical flags;
     * require all copied T lanes dead after the operation. */
    static List<String> foldCommutativeStackOperands(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i + 2 < out.size(); i++) {
            Instruction save = parsedAt(out, i), load = parsedAt(out, i + 1), op = parsedAt(out, i + 2);
            Set<String> temp = registerBytes(save.left()), result = registerBytes(save.right());
            if (!save.op().equals("ld") || temp.isEmpty() || temp.size() != result.size()
                    || !ordinaryMemoryRegister(save.right())
                    || !Collections.disjoint(temp, result) || !load.op().equals("ld")
                    || !load.left().equals(save.right()) || !stackMemory(load.right())
                    || !op.op().matches("and|or|xor|add|adc") || !op.left().equals(save.right()) || !op.right().equals(save.left())
                    || !lanesDeadAfterInFunction(out, i + 2, temp)) continue;
            out.set(i, emit(out.get(i), op.op() + " " + save.right() + ", " + load.right()));
            removeInstruction(out, i + 2);
            removeInstruction(out, i + 1);
        }
        return out;
    }

    private static boolean isSignedIntLiteral(String s) {
        int len = s.length();
        if (len == 0) return false;
        int i = s.charAt(0) == '-' ? 1 : 0;
        if (i == len) return false;
        for (; i < len; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static boolean isOneToEight(String s) {
        return s.length() == 1 && s.charAt(0) >= '1' && s.charAt(0) <= '8';
    }

    /** Return the exclusive end byte offset of the escaped-alloca prefix `[0..E)`
     *  within `[0..frame)`, so `[E..frame)` is guaranteed private and non-escaping:
     *  returns `0` when the entire frame is unescaped, `E` (`0 < E <= frame`) when
     *  the frame header declares `; frame: N bytes, escaped: E` and every `xsp`
     *  address escape is `lda r, xsp+K` pointing strictly inside `[0..E)`, or `-1`
     *  conservatively when privacy cannot be proved. */
    static int escapedFrameBytes(List<String> lines, int start, List<Instruction> code,
            List<Integer> positions, int frameIdx, int release, int frame, Map<Integer, Integer> depths) {
        if (frameAddressUnescaped(lines, start)) return 0;
        String hdr = lines.get(positions.get(frameIdx));
        Matcher mh = Pattern.compile(";\\s*frame:\\s*(\\d+)\\s+bytes,\\s*escaped:\\s*(\\d+)").matcher(hdr);
        if (!mh.find()) return -1;
        int hdrFrame = Integer.parseInt(mh.group(1));
        int escaped = Integer.parseInt(mh.group(2));
        if (hdrFrame != frame || escaped <= 0 || escaped > frame) return -1;
        for (int k = frameIdx + 1; k < release; k++) {
            String core = coreLower(lines.get(positions.get(k)));
            if (!core.contains("xsp")) continue;
            Instruction n = memoryImmediateEffect(code.get(k));
            if (n.op().equals("add") && n.left().equals("xsp") && isSignedIntLiteral(n.right())) continue;
            if (n.op().equals("lda") && n.left().equals("xsp") && n.right().matches("xsp[+-]\\d+")) continue;
            if ((n.op().equals("inc") || n.op().equals("dec")) && n.right().equals("xsp") && isOneToEight(n.left())) continue;
            if ((dataflowInstruction(n, core) || AsmOptimizerQAllocation.isExtraSafeDataflow(code.get(k), core))
                    && !n.op().equals("lda")
                    && ((stackMemory(n.left()) && !n.right().contains("xsp"))
                        || (stackMemory(n.right()) && !n.left().contains("xsp")))) continue;
            if (n.op().equals("lda") && !n.left().contains("xsp")) {
                Integer depth = depths.get(k);
                if (depth == null) return -1;
                int rawOff = -1;
                if (n.right().equals("xsp")) rawOff = 0;
                else if (n.right().matches("xsp\\+\\d+")) rawOff = Integer.parseInt(n.right().substring(4));
                int normOff = rawOff - depth;
                if (rawOff >= 0 && normOff >= 0 && normOff < escaped) continue;
            }
            if (n.op().equals("ld") && !n.left().contains("xsp") && n.right().equals("xsp")) {
                Integer depth = depths.get(k);
                if (depth == null) return -1;
                int normOff = -depth;
                if (normOff >= 0 && normOff < escaped) continue;
            }
            return -1;
        }
        return escaped;
    }

    static boolean frameAddressUnescaped(List<String> lines, int position) {
        if (lines instanceof TrackedLines tl) {
            ModuleCache cache = tl.cache();
            int fi = cache.funcIndexOf(position);
            if (fi < 0) return false;
            FuncMeta meta = cache.meta(fi);
            if (meta.frameUnescaped != null) return meta.frameUnescaped;
            boolean ok = true;
            for (int i = meta.start + 1; i < meta.end; i++) {
                String core = meta.core(tl, i);
                if (!core.contains("xsp")) continue;
                Instruction raw = meta.parsed(tl, i);
                if (raw.op().indexOf('\t') >= 0) {
                    core = core.replace('\t', ' ').replaceAll(" {2,}", " ");
                    raw = parseCore(core);
                }
                Instruction n = memoryImmediateEffect(raw);
                if (n.op().equals("add") && n.left().equals("xsp") && isSignedIntLiteral(n.right())) continue;
                if (n.op().equals("lda") && n.left().equals("xsp") && n.right().matches("xsp[+-]\\d+")) continue;
                if ((n.op().equals("inc") || n.op().equals("dec")) && n.right().equals("xsp") && isOneToEight(n.left())) continue;
                if ((dataflowInstruction(n, core) || AsmOptimizerQAllocation.isExtraSafeDataflow(raw, core))
                        && !n.op().equals("lda") && ((stackMemory(n.left()) && !n.right().contains("xsp"))
                        || (stackMemory(n.right()) && !n.left().contains("xsp")))) continue;
                ok = false;
                break;
            }
            meta.frameUnescaped = ok;
            return ok;
        }
        int start = position;
        while (start >= 0 && !isGlobalLabelRaw(lines.get(start))) start--;
        if (start < 0) return false;
        for (int i = start + 1; i < lines.size(); i++) {
            String core = coreLower(lines.get(i));
            if (isGlobalLabel(core)) break;
            if (!core.contains("xsp")) continue;
            if (core.indexOf('\t') >= 0) core = core.replace('\t', ' ').replaceAll(" {2,}", " ");
            Instruction raw = parseCore(core);
            Instruction n = memoryImmediateEffect(raw);
            if (n.op().equals("add") && n.left().equals("xsp") && isSignedIntLiteral(n.right())) continue;
            if (n.op().equals("lda") && n.left().equals("xsp") && n.right().matches("xsp[+-]\\d+")) continue;
            if ((n.op().equals("inc") || n.op().equals("dec")) && n.right().equals("xsp") && isOneToEight(n.left())) continue;
            if ((dataflowInstruction(n, core) || AsmOptimizerQAllocation.isExtraSafeDataflow(raw, core))
                    && !n.op().equals("lda") && ((stackMemory(n.left()) && !n.right().contains("xsp"))
                    || (stackMemory(n.right()) && !n.left().contains("xsp")))) continue;
            return false;
        }
        return true;
    }

    /** EXTZ is flag-neutral. Only its cleared high half needs to be dead;
     * low-half compares/loads/multipliers do not observe that write. */
    static List<String> eliminateDeadZeroExtensions(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 1; i >= 0; i--) {
            Instruction n = parsedAt(out, i);
            Set<String> cleared = zeroExtensionBytes(n.left());
            if ((n.op().equals("extz") || n.op().equals("exts")) && n.right().isEmpty() && !cleared.isEmpty()
                    && lanesDeadAfterInFunction(out, i, cleared, new HashSet<>())) removeInstruction(out, i);
        }
        return out;
    }

    /** Forward a dead ordinary register copy `ld tmp, src` into following uses
     * (indexed memory `(base+tmp)` -> `(base+src)`, ALU/CP/LD/PUSH operands),
     * deleting `ld tmp, src` once all remaining lanes of `tmp` are dead. */
    static List<String> foldDeadRegisterCopyIntoUses(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int end = out.size(), start = end - 1; start >= 0; start--) {
            if (!isGlobalLabelRaw(out.get(start))) continue;
            boolean protectedFn = false;
            for (int k = Math.max(0, start - 2); k < end; k++)
                if (out.get(k).startsWith(AsmOptimizer.PROTECTED_BEGIN)) { protectedFn = true; break; }
            if (protectedFn) { end = start; continue; }
            Map<String, Integer> labels = new HashMap<>();
            boolean safe = true;
            for (int k = start + 1; k < end; k++) {
                String c = coreLower(out.get(k));
                if (hasUnstableBankOp(c)) { safe = false; break; }
                if (c.endsWith(":")) if (labels.put(c.substring(0, c.length() - 1), k) != null) { safe = false; break; }
            }
            if (safe) {
                for (int i = start + 1; i < end; i++) {
                    Instruction seed = parsedAt(out, i);
                    if (!seed.op().equals("ld")) continue;
                    String tmp = seed.left(), src = seed.right();
                    if (!ordinaryMemoryRegister(tmp) || !ordinaryMemoryRegister(src)
                            || tmp.equals("xsp") || tmp.equals("sp") || src.equals("xsp") || src.equals("sp")
                            || width(tmp) != width(src) || !disjoint(tmp, src)) continue;
                    Set<String> tmpLanes = registerBytes(tmp), srcLanes = registerBytes(src);
                    Set<String> pending = new HashSet<>(tmpLanes);
                    Map<Integer, String> rewrites = new LinkedHashMap<>();
                    boolean committed = false;
                    int steps = 0;
                    for (int j = i + 1; j < end && steps < 20; j++) {
                        String core = coreLower(out.get(j));
                        if (core.isEmpty()) continue;
                        if (core.endsWith(":")) break;
                        steps++;
                        Instruction n = parseCore(core);
                        String op = n.op();
                        if ((op.equals("jr") || op.equals("jrl")) && PATTERN_COND_JR.matcher(core).matches()) {
                            Integer targetLine = labels.get(n.right());
                            if (targetLine == null || !lanesDeadAfterInFunction(out, targetLine, pending)) break;
                            continue;
                        }
                        if (!dataflowInstruction(memoryImmediateEffect(n), core) || op.equals("mul") || op.equals("muls")
                                || op.equals("div") || op.equals("divs")) break;
                        Set<String> written = simpleWrittenBytes(memoryImmediateEffect(n), core);
                        boolean touchesTmp = !Collections.disjoint(operandBytes(core), tmpLanes);
                        if (!touchesTmp) {
                            if (!Collections.disjoint(written, srcLanes)) break;
                            continue;
                        }
                        // Pure overwrite of tmp (does not read tmp): e.g. `ld wa, iy` or `lda xwa, ...`.
                        boolean pureOverwrite = (op.equals("ld") || op.equals("lda") || op.equals("pop"))
                            && !n.left().startsWith("(")
                            && Collections.disjoint(operandBytes(n.right()), tmpLanes);
                        if (pureOverwrite) {
                            pending.removeAll(written);
                            if (!rewrites.isEmpty() && (pending.isEmpty() || lanesDeadAfterInFunction(out, j, pending))) {
                                for (var e : rewrites.entrySet()) out.set(e.getKey(), emit(out.get(e.getKey()), e.getValue()));
                                int szBefore = out.size();
                                removeInstruction(out, i);
                                if (out.size() < szBefore) {
                                    for (var le : labels.entrySet()) if (le.getValue() > i) le.setValue(le.getValue() - 1);
                                    end--; i--;
                                }
                                committed = true;
                                break;
                            }
                            if (!Collections.disjoint(written, srcLanes)) break;
                            continue;
                        }
                        // Otherwise n reads tmp: require full tmp still valid and a sound substitution.
                        if (!pending.equals(tmpLanes)) break;
                        String rewritten = substituteCopyUse(out.get(j), n, tmp, src, tmpLanes);
                        if (rewritten == null) break;
                        rewrites.put(j, rewritten);
                        pending.removeAll(written);
                        if (pending.isEmpty() || lanesDeadAfterInFunction(out, j, pending)) {
                            for (var e : rewrites.entrySet()) out.set(e.getKey(), emit(out.get(e.getKey()), e.getValue()));
                            int szBefore = out.size();
                            removeInstruction(out, i);
                            if (out.size() < szBefore) {
                                for (var le : labels.entrySet()) if (le.getValue() > i) le.setValue(le.getValue() - 1);
                                end--; i--;
                            }
                            committed = true;
                            break;
                        }
                        if (!Collections.disjoint(written, srcLanes)) break;
                    }
                    if (committed) continue;
                }
            }
            end = start;
        }
        return out;
    }

    private static Set<String> simpleWrittenBytes(Instruction n, String core) {
        String op = n.op();
        if (op.equals("cp") || op.equals("bit") || op.equals("push") || op.equals("pushw") || op.equals("nop")) return Set.of();
        if (op.equals("ld") || op.equals("lda") || op.equals("pop")
                || op.equals("add") || op.equals("sub") || op.equals("adc") || op.equals("sbc")
                || op.equals("and") || op.equals("or") || op.equals("xor")) {
            return n.left().startsWith("(") ? Set.of() : registerBytes(n.left());
        }
        if (op.equals("inc") || op.equals("dec") || op.equals("sla") || op.equals("srl") || op.equals("sra")
                || op.equals("sll") || op.equals("rl") || op.equals("rr") || op.equals("rlc") || op.equals("rrc")
                || op.equals("scc") || op.equals("set") || op.equals("res") || op.equals("chg")) {
            return n.right().startsWith("(") ? Set.of() : registerBytes(n.right());
        }
        if (op.equals("extz") || op.equals("exts") || op.equals("neg") || op.equals("cpl")) {
            return registerBytes(n.left());
        }
        return operandBytes(core);
    }

    private static String substituteCopyUse(String rawLine, Instruction n, String tmp, String src, Set<String> tmpLanes) {
        String op = n.op();
        // Form 1: 16-bit indexed memory operand `(xbase+tmp)` -> `(xbase+src)`.
        if (width(tmp) == 16) {
            Set<String> srcLanes = registerBytes(src);
            String baseR = indexedMemBase(n.right(), tmp);
            if (baseR != null && Collections.disjoint(registerBytes(baseR), srcLanes)) {
                if (op.equals("ld") && !n.left().startsWith("(") && !registerBytes(n.left()).isEmpty()) {
                    return op + " " + rawOperand(rawLine, 0) + ", (" + baseR + "+" + src + ")";
                }
                if ((op.equals("cp") || op.equals("add") || op.equals("sub") || op.equals("adc") || op.equals("sbc")
                        || op.equals("and") || op.equals("or") || op.equals("xor")
                        || op.equals("bit") || op.equals("set") || op.equals("res") || op.equals("chg")
                        || op.equals("incb") || op.equals("decb") || op.equals("incw") || op.equals("decw"))
                        && Collections.disjoint(operandBytes(n.left()), tmpLanes)) {
                    return op + " " + rawOperand(rawLine, 0) + ", (" + baseR + "+" + src + ")";
                }
                return null;
            }
            String baseL = indexedMemBase(n.left(), tmp);
            if (baseL != null && Collections.disjoint(registerBytes(baseL), srcLanes)
                    && (op.equals("ld") || op.equals("ldb") || op.equals("ldw")
                        || op.equals("cp") || op.equals("cpb") || op.equals("cpw")
                        || op.equals("add") || op.equals("sub") || op.equals("and") || op.equals("or") || op.equals("xor")
                        || op.equals("addb") || op.equals("subb") || op.equals("andb") || op.equals("orb") || op.equals("xorb")
                        || op.equals("addw") || op.equals("subw") || op.equals("andw") || op.equals("orw") || op.equals("xorw"))
                    && Collections.disjoint(operandBytes(n.right()), tmpLanes)) {
                return op + " (" + baseL + "+" + src + "), " + rawOperand(rawLine, 1);
            }
        }
        // Form 2: Direct register operand.
        if ((op.equals("add") || op.equals("sub") || op.equals("adc") || op.equals("sbc")
                || op.equals("and") || op.equals("or") || op.equals("xor") || op.equals("cp") || op.equals("ld"))
                && n.right().equals(tmp)) {
            if (op.equals("ld")) {
                if (n.left().equals(src)) return null; // avoid `ld src, src`
                if (n.left().startsWith("(") && !Collections.disjoint(operandBytes(n.left()), tmpLanes)) return null;
                if (!n.left().startsWith("(") && registerBytes(n.left()).isEmpty()) return null;
            } else if (!Collections.disjoint(operandBytes(n.left()), tmpLanes)) {
                return null;
            }
            return op + " " + rawOperand(rawLine, 0) + ", " + src;
        }
        if (op.equals("cp") && n.left().equals(tmp) && Collections.disjoint(operandBytes(n.right()), tmpLanes)) {
            return "cp " + src + ", " + rawOperand(rawLine, 1);
        }
        if (op.equals("push") && width(tmp) >= 16 && n.left().equals(tmp)) {
            return "push " + src;
        }
        // Form 3: 32-bit register-indirect base `(tmp)` / `(tmp+d)` / `(tmp-d)` -> same with src.
        if (width(tmp) == 32 && width(src) == 32 && !src.equals("xsp")
                && op.matches("ld|ldb|ldw|cp|cpb|cpw|add|adc|sub|sbc|and|or|xor|addb|addw|subb|subw|andb|andw|orb|orw|xorb|xorw")) {
            Pattern base = Pattern.compile("^\\(" + tmp + "([+-](?:0[0-9a-f]*h|[0-9]+))?\\)$");
            Matcher ml = base.matcher(n.left()), mr = base.matcher(n.right());
            if (mr.matches() && Collections.disjoint(operandBytes(n.left()), tmpLanes)
                    && (!op.equals("ld") || !registerBytes(n.left()).isEmpty())) {
                String d = mr.group(1) == null ? "" : rawOperand(rawLine, 1).substring(1 + tmp.length(), rawOperand(rawLine, 1).length() - 1);
                return op + " " + rawOperand(rawLine, 0) + ", (" + src + d + ")";
            }
            if (ml.matches() && Collections.disjoint(operandBytes(n.right()), tmpLanes)) {
                String d = ml.group(1) == null ? "" : rawOperand(rawLine, 0).substring(1 + tmp.length(), rawOperand(rawLine, 0).length() - 1);
                return op + " (" + src + d + "), " + rawOperand(rawLine, 1);
            }
        }
        return null;
    }

    private static String indexedMemBase(String mem, String idx) {
        String suffix = "+" + idx + ")";
        if (!mem.startsWith("(") || !mem.endsWith(suffix)) return null;
        String base = mem.substring(1, mem.length() - suffix.length());
        return base.matches("x(?:wa|bc|de|hl|ix|iy|iz)") ? base : null;
    }

    // Tracked 16-bit (bits 0..25: high byte == 0) and 32-bit (bits 26..44: upper 16 bits == 0) registers
    // for CFG known-zero-extension elimination.
    private static final String[] ZEXT_REGS = {
        "wa", "bc", "de", "hl", "ix", "iy", "iz",
        "qwa", "qbc", "qde", "qhl", "qix", "qiy", "qiz",
        "rwa1", "rbc1", "rde1", "rhl1", "rwa2", "rbc2", "rde2", "rhl2", "rwa3", "rbc3", "rde3", "rhl3",
        "xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz",
        "xwa1", "xbc1", "xde1", "xhl1", "xwa2", "xbc2", "xde2", "xhl2", "xwa3", "xbc3", "xde3", "xhl3"
    };
    private static final int ZEXT_32_START = 26;
    private static final Map<String, Integer> ZEXT_BIT = new HashMap<>();
    private static final List<Set<String>> ZEXT_UPPER_BYTES = new ArrayList<>();
    private static final Map<String, Long> ZEXT_BYTE_KILL = new HashMap<>();
    private static final Map<String, Integer> ZEXT_HIGH_BYTE_TO_16 = new HashMap<>();
    static {
        for (int b = 0; b < ZEXT_REGS.length; b++) {
            String r = ZEXT_REGS[b];
            ZEXT_BIT.put(r, b);
            List<String> sorted = new ArrayList<>(registerBytes(r));
            sorted.sort(Comparator.comparingInt(s -> Integer.parseInt(s.substring(s.indexOf(':') + 1))));
            Set<String> upper = b < ZEXT_32_START
                ? Set.of(sorted.get(1))
                : Set.of(sorted.get(2), sorted.get(3));
            ZEXT_UPPER_BYTES.add(upper);
            long mask = 1L << b;
            for (String ub : upper) ZEXT_BYTE_KILL.merge(ub, mask, (x, y) -> x | y);
        }
        String[][] hiPairs = {
            {"w","wa"}, {"b","bc"}, {"d","de"}, {"h","hl"},
            {"qw","qwa"}, {"qb","qbc"}, {"qd","qde"}, {"qh","qhl"},
            {"qixh","qix"}, {"qiyh","qiy"}, {"qizh","qiz"},
            {"rw1","rwa1"}, {"rb1","rbc1"}, {"rd1","rde1"}, {"rh1","rhl1"},
            {"rw2","rwa2"}, {"rb2","rbc2"}, {"rd2","rde2"}, {"rh2","rhl2"},
            {"rw3","rwa3"}, {"rb3","rbc3"}, {"rd3","rde3"}, {"rh3","rhl3"}
        };
        for (String[] p : hiPairs) ZEXT_HIGH_BYTE_TO_16.put(p[0], ZEXT_BIT.get(p[1]));
    }

    private static long zextKillMask(Set<String> writtenBytes) {
        long m = 0L;
        for (String b : writtenBytes) m |= ZEXT_BYTE_KILL.getOrDefault(b, 0L);
        return m;
    }

    private static String zextLow16Of32(String r32) {
        if (r32.length() == 3) return r32.substring(1); // xwa -> wa
        return "r" + r32.substring(1);                   // xwa1 -> rwa1
    }

    /** CFG forward dataflow proving high byte (16-bit) or upper word (32-bit) is
     * already zero on all paths, removing redundant `extz` instructions (which are
     * flag-neutral). Run whole-module before `foldPushRegistersAndStack` so
     * `ld wa, ix ; extz wa ; push wa` collapses to `push ix`. */
    static List<String> eliminateKnownZeroExtensions(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        var summaries = AsmOptimizerCalleeSummaries.of(out);
        for (int end = out.size(), start = end - 1; start >= 0; start--) {
            if (!isGlobalLabelRaw(out.get(start))) continue;
            boolean protectedFn = false;
            for (int k = Math.max(0, start - 2); k < end; k++)
                if (out.get(k).startsWith(AsmOptimizer.PROTECTED_BEGIN)) { protectedFn = true; break; }
            if (protectedFn) { end = start; continue; }
            int len = end - start - 1;
            if (len <= 0) { end = start; continue; }
            String[] cores = new String[len];
            Instruction[] insns = new Instruction[len];
            Map<String, Integer> labels = new HashMap<>();
            boolean safe = true;
            for (int k = 0; k < len; k++) {
                String c = coreLower(out.get(start + 1 + k));
                cores[k] = c;
                insns[k] = parseCore(c);
                if (hasUnstableBankOp(c)) { safe = false; break; }
                if (c.endsWith(":")) if (labels.put(c.substring(0, c.length() - 1), k) != null) { safe = false; break; }
            }
            if (!safe) { end = start; continue; }
            long[] in = new long[len];
            Arrays.fill(in, -1L);
            boolean[] queued = new boolean[len];
            ArrayDeque<Integer> work = new ArrayDeque<>();
            in[0] = 0L;
            queued[0] = true;
            work.add(0);
            int iters = 0;
            while (!work.isEmpty() && iters < len * 32 + 256) {
                iters++;
                int k = work.removeFirst();
                queued[k] = false;
                long s = in[k];
                String c = cores[k];
                Instruction n = insns[k];
                String op = n.op();
                if (c.isEmpty() || c.endsWith(":")) {
                    zextPropagate(k + 1, s, len, in, queued, work);
                    continue;
                }
                if (op.equals("ret") || op.equals("reti") || op.equals("retd")) continue;
                if (op.equals("jr") || op.equals("jrl") || op.equals("jp")) {
                    String target = n.right().isEmpty() ? n.left() : n.right();
                    Integer dst = labels.get(target);
                    if (dst != null) zextPropagate(dst, s, len, in, queued, work);
                    if (!n.right().isEmpty()) zextPropagate(k + 1, s, len, in, queued, work);
                    continue;
                }
                if (op.equals("djnz")) {
                    String reg = n.right().isEmpty() ? "b" : n.left();
                    String target = n.right().isEmpty() ? n.left() : n.right();
                    long ns = s & ~zextKillMask(registerBytes(reg));
                    Integer dst = labels.get(target);
                    if (dst != null) zextPropagate(dst, ns, len, in, queued, work);
                    zextPropagate(k + 1, ns, len, in, queued, work);
                    continue;
                }
                long ns;
                if (op.equals("call") || op.equals("calr")) {
                    ns = 0L;
                    long rem = s;
                    while (rem != 0L) {
                        int b = Long.numberOfTrailingZeros(rem);
                        rem &= rem - 1L;
                        if (summaries.preservesPatterns(n.left(), ZEXT_UPPER_BYTES.get(b))) ns |= (1L << b);
                    }
                } else {
                    ns = zextTransfer(s, n, c);
                }
                zextPropagate(k + 1, ns, len, in, queued, work);
            }
            if (!work.isEmpty()) { end = start; continue; }
            for (int k = len - 1; k >= 0; k--) {
                Instruction n = insns[k];
                if (!n.op().equals("extz") || !n.right().isEmpty() || in[k] == -1L) continue;
                Integer bit = ZEXT_BIT.get(n.left());
                if (bit != null && (in[k] & (1L << bit)) != 0L) {
                    removeInstruction(out, start + 1 + k);
                    end--;
                }
            }
            end = start;
        }
        return out;
    }

    private static void zextPropagate(int target, long val, int len, long[] in, boolean[] queued, ArrayDeque<Integer> work) {
        if (target < 0 || target >= len) return;
        long next = in[target] == -1L ? val : (in[target] & val);
        if (next != in[target]) {
            in[target] = next;
            if (!queued[target]) { queued[target] = true; work.add(target); }
        }
    }

    private static long zextTransfer(long s, Instruction raw, String core) {
        Instruction n = memoryImmediateEffect(raw);
        String op = n.op();
        if (op.equals("cp") || op.equals("bit") || op.equals("push") || op.equals("pushw") || op.equals("nop")) return s;
        if (!dataflowInstruction(n, core) && !AsmOptimizerQAllocation.isExtraSafeDataflow(raw, core)) return 0L;
        if (op.equals("mul") || op.equals("muls") || op.equals("div") || op.equals("divs")) return 0L;
        if (op.equals("extz") && n.right().isEmpty()) {
            Integer bit = ZEXT_BIT.get(n.left());
            if (bit == null) return 0L;
            return s | (1L << bit);
        }
        if (op.equals("ld")) {
            String dst = n.left(), src = n.right();
            if (dst.startsWith("(")) return s; // memory store: registers unchanged
            long gained = 0L;
            Integer dBit = ZEXT_BIT.get(dst);
            Integer dHi16 = ZEXT_HIGH_BYTE_TO_16.get(dst);
            var imm = AsmOptimizer.parseAsmImmediate(src);
            if (imm.isPresent()) {
                long v = imm.getAsLong();
                if (dBit != null) {
                    if (dBit < ZEXT_32_START) {
                        if (v >= 0 && v <= 255) gained |= (1L << dBit);
                    } else {
                        if (v >= 0 && v <= 65535) gained |= (1L << dBit);
                        if (v >= 0 && v <= 255) {
                            Integer lo = ZEXT_BIT.get(zextLow16Of32(dst));
                            if (lo != null) gained |= (1L << lo);
                        }
                    }
                } else if (dHi16 != null && v == 0) {
                    gained |= (1L << dHi16);
                }
            } else {
                Integer sBit = ZEXT_BIT.get(src);
                Integer sHi16 = ZEXT_HIGH_BYTE_TO_16.get(src);
                if (dBit != null && sBit != null) {
                    if (dBit < ZEXT_32_START && sBit < ZEXT_32_START) {
                        if ((s & (1L << sBit)) != 0L) gained |= (1L << dBit);
                    } else if (dBit >= ZEXT_32_START && sBit >= ZEXT_32_START) {
                        if ((s & (1L << sBit)) != 0L) gained |= (1L << dBit);
                        Integer sLo = ZEXT_BIT.get(zextLow16Of32(src));
                        Integer dLo = ZEXT_BIT.get(zextLow16Of32(dst));
                        if (sLo != null && dLo != null && (s & (1L << sLo)) != 0L) gained |= (1L << dLo);
                    }
                } else if (dHi16 != null && sHi16 != null && (s & (1L << sHi16)) != 0L) {
                    gained |= (1L << dHi16);
                }
            }
            return (s & ~zextKillMask(registerBytes(dst))) | gained;
        }
        if (op.equals("xor") && n.left().equals(n.right()) && !n.left().startsWith("(")) {
            String dst = n.left();
            long gained = 0L;
            Integer dBit = ZEXT_BIT.get(dst);
            Integer dHi16 = ZEXT_HIGH_BYTE_TO_16.get(dst);
            if (dBit != null) {
                gained |= (1L << dBit);
                if (dBit >= ZEXT_32_START) {
                    Integer lo = ZEXT_BIT.get(zextLow16Of32(dst));
                    if (lo != null) gained |= (1L << lo);
                }
            } else if (dHi16 != null) {
                gained |= (1L << dHi16);
            }
            return (s & ~zextKillMask(registerBytes(dst))) | gained;
        }
        if (op.equals("and") && !n.left().startsWith("(")) {
            String dst = n.left();
            long ns = s & ~zextKillMask(registerBytes(dst));
            var imm = AsmOptimizer.parseAsmImmediate(n.right());
            Integer dBit = ZEXT_BIT.get(dst);
            if (imm.isPresent() && dBit != null) {
                long m = imm.getAsLong();
                if (dBit < ZEXT_32_START) {
                    if ((m & 0xff00L) == 0L) ns |= (1L << dBit);
                } else {
                    if ((m & 0xffff0000L) == 0L) ns |= (1L << dBit);
                    if ((m & 0xffffff00L) == 0L) {
                        Integer lo = ZEXT_BIT.get(zextLow16Of32(dst));
                        if (lo != null) ns |= (1L << lo);
                    }
                }
            }
            return ns;
        }
        if (op.equals("srl") && !n.right().startsWith("(")) {
            String dst = n.right();
            long ns = s & ~zextKillMask(registerBytes(dst));
            var imm = AsmOptimizer.parseAsmImmediate(n.left());
            Integer dBit = ZEXT_BIT.get(dst);
            if (imm.isPresent() && dBit != null) {
                long k = imm.getAsLong();
                if (dBit < ZEXT_32_START && k >= 8) ns |= (1L << dBit);
                else if (dBit >= ZEXT_32_START) {
                    if (k >= 16) ns |= (1L << dBit);
                    if (k >= 24) {
                        Integer lo = ZEXT_BIT.get(zextLow16Of32(dst));
                        if (lo != null) ns |= (1L << lo);
                    }
                }
            }
            return ns;
        }
        Set<String> written = simpleWrittenBytes(n, core);
        return s & ~zextKillMask(written);
    }

    /** Narrow `ld xr32, imm` (0..65535) to `ld r16, imm` when the upper 16 bits
     * (`q<pair>`) are dead after the load. Saves 2 B / 6 cy and frees `q<pair>`
     * for Q-lane allocation. `ld` is flag-neutral. */
    static List<String> narrowDeadUpperImmediateLoads(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        boolean protectedFn = false;
        for (int i = out.size() - 1; i >= 0; i--) {
            String raw = out.get(i);
            if (raw.startsWith(AsmOptimizer.PROTECTED_END)) protectedFn = true;
            if (raw.startsWith(AsmOptimizer.PROTECTED_BEGIN)) { protectedFn = false; continue; }
            if (protectedFn) continue;
            Instruction n = parsedAt(out, i);
            if (!n.op().equals("ld") || !n.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)")) continue;
            var imm = AsmOptimizer.parseAsmImmediate(n.right());
            if (imm.isEmpty() || imm.getAsLong() < 0 || imm.getAsLong() > 65535) continue;
            String r16 = n.left().substring(1);
            Set<String> upper = new HashSet<>(registerBytes(n.left()));
            upper.removeAll(registerBytes(r16));
            if (!lanesDeadAfterInFunction(out, i, upper, new HashSet<>())) continue;
            out.set(i, emit(raw, "ld " + r16 + ", " + rawOperand(raw, 1)));
        }
        return out;
    }

    /** Eliminate a private return-value spill slot `(xsp+N)` that is only stored
     * immediately before jumping/falling into `.Lret: ld l|hl|xhl, (xsp+N) ; [epilogue] ; ret`.
     * Supports both leaf and non-leaf functions with zero or more saved registers, and
     * drops the entire frame (rebasing incoming stack args) when no other frame slot remains. */
    static List<String> eliminateReturnSlotSpill(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Pattern xspRef = Pattern.compile("\\(xsp\\+(\\d+)\\)");
        for (int end = out.size(), start = end - 1; start >= 0; start--) {
            if (!isGlobalLabelRaw(out.get(start))) continue;
            boolean protectedFn = false;
            for (int k = Math.max(0, start - 2); k < end; k++)
                if (out.get(k).startsWith(AsmOptimizer.PROTECTED_BEGIN)) { protectedFn = true; break; }
            if (protectedFn) { end = start; continue; }
            List<Integer> positions = new ArrayList<>();
            List<Instruction> code = new ArrayList<>();
            boolean bankOk = true;
            for (int k = start + 1; k < end; k++) {
                String c = coreLower(out.get(k));
                if (hasUnstableBankOp(c)) { bankOk = false; break; }
                if (!c.isEmpty()) { positions.add(k); code.add(parseCore(c)); }
            }
            if (!bankOk || code.size() < 5) { end = start; continue; }
            int last = code.size() - 1;
            if (!code.get(last).equals(new Instruction("ret", "", ""))) { end = start; continue; }
            int saves = 0, savedBytes = 0;
            while (2 * (saves + 1) < last && code.get(saves).op().equals("push")
                    && !registerBytes(code.get(saves).left()).isEmpty()
                    && code.get(last - 1 - saves).equals(new Instruction("pop", code.get(saves).left(), ""))) {
                savedBytes += registerBytes(code.get(saves).left()).size();
                saves++;
            }
            int release = last - saves - 1;
            if (release - saves < 4) { end = start; continue; }
            int allocDelta = saveStackAdjustment(code.get(saves));
            int relDelta = saveStackAdjustment(code.get(release));
            if (allocDelta >= 0 || relDelta != -allocDelta) { end = start; continue; }
            int frame = -allocDelta;
            int body = saves + 1;
            var depths = saveRemovalStackDepths(code, body, release);
            if (depths == null || depths.size() != release - body) { end = start; continue; }
            int privateStart = escapedFrameBytes(out, start, code, positions, saves, release, frame, depths);
            if (privateStart < 0) { end = start; continue; }
            // Verify no access touches saved-register/return-address region [frame .. frame+savedBytes+4).
            boolean regionOk = true;
            for (int k = body; k < release && regionOk; k++) {
                String c = coreLower(out.get(positions.get(k)));
                if (!c.contains("xsp") || code.get(k).op().equals("lda")) continue;
                Matcher refs = xspRef.matcher(c);
                while (refs.find()) {
                    int off = Integer.parseInt(refs.group(1)) - depths.get(k);
                    int w = stackAccessWidth(code.get(k));
                    if (w == 0 || (off < frame + savedBytes + 4 && off + w > frame)) { regionOk = false; break; }
                }
            }
            if (!regionOk) { end = start; continue; }
            int loadIdx = release - 1;
            int lblIdx = loadIdx - 1;
            Instruction retLoad = code.get(loadIdx);
            Instruction lblInsn = code.get(lblIdx);
            String retReg = retLoad.left();
            int retBytes = retReg.equals("l") ? 1 : retReg.equals("hl") ? 2 : retReg.equals("xhl") ? 4 : 0;
            if (retBytes > 0 && retLoad.op().equals("ld") && stackMemory(retLoad.right())
                    && depths.get(loadIdx) == 0
                    && lblInsn.op().startsWith(".") && lblInsn.op().endsWith(":") && lblInsn.left().isEmpty()) {
                int slotOff = Integer.parseInt(retLoad.right().substring(5, retLoad.right().length() - 1));
                Set<String> retLanes = registerBytes(retReg);
                boolean epilogueSafe = slotOff >= privateStart && slotOff + retBytes <= frame;
                for (int k = release + 1; epilogueSafe && k < last; k++) {
                    Instruction ek = code.get(k);
                    if (ek.op().equals("pop") && !Collections.disjoint(registerBytes(ek.left()), retLanes)) epilogueSafe = false;
                }
                if (epilogueSafe) {
                    String retLabel = lblInsn.op().substring(0, lblInsn.op().length() - 1);
                    Set<Integer> slotByteSet = new HashSet<>();
                    for (int b = 0; b < retBytes; b++) slotByteSet.add(slotOff + b);
                    Map<Integer, String> storeVals = new LinkedHashMap<>();
                    boolean ok = true;
                    boolean otherFrameUse = privateStart > 0;
                    for (int j = body; j < lblIdx && ok; j++) {
                        Instruction n = code.get(j);
                        if (n.op().endsWith(":") || n.op().equals("call") || n.op().equals("calr")
                                || n.op().equals("jr") || n.op().equals("jrl") || n.op().equals("jp")
                                || n.op().equals("djnz") || n.op().equals("nop")) continue;
                        int d = depths.get(j);
                        String jCore = coreLower(out.get(positions.get(j)));
                        boolean hitsSlot = false;
                        if (jCore.contains("(xsp+")) {
                            int w = stackAccessWidth(n);
                            if (w == 0) { ok = false; break; }
                            Matcher mr = xspRef.matcher(jCore);
                            while (mr.find()) {
                                int baseOff = Integer.parseInt(mr.group(1)) - d;
                                for (int b = baseOff; b < baseOff + w; b++) {
                                    if (slotByteSet.contains(b)) hitsSlot = true;
                                    else if (b >= 0 && b < frame) otherFrameUse = true;
                                }
                            }
                        } else if (jCore.contains("xsp")) {
                            if (saveStackAdjustment(n) == 0) { ok = false; break; }
                        }
                        if (!hitsSlot) continue;
                        boolean exactStore = d == 0 && stackMemory(n.left())
                            && Integer.parseInt(n.left().substring(5, n.left().length() - 1)) == slotOff
                            && ((retBytes == 1 && n.op().equals("ldb") && AsmOptimizer.parseAsmImmediate(n.right()).isPresent())
                                || (retBytes == 2 && n.op().equals("ldw") && AsmOptimizer.parseAsmImmediate(n.right()).isPresent())
                                || (n.op().equals("ld") && registerBytes(n.right()).size() == retBytes));
                        if (!exactStore) { ok = false; break; }
                        boolean leadsToRet = (j + 1 == lblIdx);
                        if (!leadsToRet && j + 1 < lblIdx) {
                            Instruction next = code.get(j + 1);
                            leadsToRet = next.op().matches("jr|jrl|jp") && next.right().isEmpty() && next.left().equals(retLabel);
                        }
                        if (!leadsToRet) { ok = false; break; }
                        storeVals.put(j, rawOperand(out.get(positions.get(j)), 1));
                    }
                    if (ok && !storeVals.isEmpty()) {
                        for (int j = body; j < lblIdx && ok; j++) {
                            Instruction n = code.get(j);
                            if (n.op().matches("jr|jrl|jp|djnz")) {
                                String tgt = n.right().isEmpty() ? n.left() : n.right();
                                if (tgt.equals(retLabel)) {
                                    if (n.op().equals("djnz") || !n.right().isEmpty() || !storeVals.containsKey(j - 1)) ok = false;
                                }
                            }
                        }
                        if (ok && lblIdx > body) {
                            Instruction prev = code.get(lblIdx - 1);
                            boolean fallsThrough = !(prev.op().matches("jr|jrl|jp") && prev.right().isEmpty()) && !prev.op().equals("ret");
                            if (fallsThrough && !storeVals.containsKey(lblIdx - 1)) ok = false;
                        }
                    } else {
                        ok = false;
                    }
                    if (ok) {
                        boolean dropEmptyFrame = !otherFrameUse
                            && (code.get(saves).op().equals("dec")
                                || flagsDeadAlongSuccessors(out, positions.get(saves))
                                || saveFlagsKilledBeforeReadFull(out, positions.get(saves) + 1))
                            && (code.get(release).op().equals("inc")
                                || flagsDeadAlongSuccessors(out, positions.get(release))
                                || saveFlagsKilledBeforeReadFull(out, positions.get(release) + 1));
                        List<Integer> removals = new ArrayList<>();
                        removals.add(positions.get(loadIdx));
                        if (dropEmptyFrame) {
                            removals.add(positions.get(saves));
                            removals.add(positions.get(release));
                            // Shift incoming stack argument references down by `frame`.
                            for (int j = body; j < lblIdx; j++) {
                                if (storeVals.containsKey(j)) continue;
                                int pos = positions.get(j);
                                String rawLine = out.get(pos);
                                String rawCode = stripComment(rawLine);
                                Matcher m = xspRef.matcher(rawCode.toLowerCase(Locale.ROOT));
                                if (!m.find()) continue;
                                int d = depths.get(j);
                                StringBuilder sb = new StringBuilder();
                                int prevEnd = 0;
                                boolean changed = false;
                                m.reset();
                                while (m.find()) {
                                    int off = Integer.parseInt(m.group(1));
                                    if (off - d >= frame + savedBytes + 4) {
                                        sb.append(rawCode, prevEnd, m.start());
                                        sb.append("(xsp+").append(off - frame).append(")");
                                        prevEnd = m.end();
                                        changed = true;
                                    }
                                }
                                if (changed) {
                                    sb.append(rawCode, prevEnd, rawCode.length());
                                    out.set(pos, emit(rawLine, sb.toString()));
                                }
                            }
                        }
                        for (var e : storeVals.entrySet()) {
                            int pos = positions.get(e.getKey());
                            String rawVal = e.getValue();
                            if (rawVal.equalsIgnoreCase(retReg)) {
                                removals.add(pos);
                            } else {
                                out.set(pos, emit(out.get(pos), "ld " + retReg + ", " + rawVal));
                            }
                        }
                        removals.sort(Comparator.reverseOrder());
                        for (int pos : removals) {
                            int sz = out.size();
                            removeInstruction(out, pos);
                            if (out.size() < sz) end--;
                        }
                    }
                }
            }
            end = start;
        }
        return out;
    }

    /** Replace unconditional `jr|jrl|jp .Lret` with `ret` when `.Lret:` is immediately
     * followed by a bare `ret`, and drop `.Lret:` if no other reference remains. */
    static List<String> foldJumpToBareRet(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int end = out.size(), start = end - 1; start >= 0; start--) {
            if (!isGlobalLabelRaw(out.get(start))) continue;
            boolean protectedFn = false;
            for (int k = Math.max(0, start - 2); k < end; k++)
                if (out.get(k).startsWith(AsmOptimizer.PROTECTED_BEGIN)) { protectedFn = true; break; }
            if (protectedFn) { end = start; continue; }
            Set<String> bareRetLabels = new HashSet<>();
            for (int k = start + 1; k < end; k++) {
                String c = coreLower(out.get(k));
                if (!c.startsWith(".") || !c.endsWith(":")) continue;
                int next = k + 1;
                while (next < end && coreLower(out.get(next)).isEmpty()) next++;
                if (next < end && coreLower(out.get(next)).equals("ret")) {
                    bareRetLabels.add(c.substring(0, c.length() - 1));
                }
            }
            if (!bareRetLabels.isEmpty()) {
                boolean changed = false;
                for (int k = start + 1; k < end; k++) {
                    Instruction n = parsedAt(out, k);
                    if ((n.op().equals("jr") || n.op().equals("jrl") || n.op().equals("jp"))
                            && n.right().isEmpty() && bareRetLabels.contains(n.left())) {
                        out.set(k, emit(out.get(k), "ret"));
                        changed = true;
                    }
                }
                if (changed) {
                    Set<String> stillReferenced = new HashSet<>();
                    for (int k = start + 1; k < end; k++) {
                        String c = coreLower(out.get(k));
                        if (c.isEmpty() || c.endsWith(":")) continue;
                        for (String lbl : bareRetLabels) if (mentions(c, lbl)) stillReferenced.add(lbl);
                    }
                    for (int k = end - 1; k > start; k--) {
                        String c = coreLower(out.get(k));
                        if (c.startsWith(".") && c.endsWith(":")) {
                            String lbl = c.substring(0, c.length() - 1);
                            if (bareRetLabels.contains(lbl) && !stillReferenced.contains(lbl)) {
                                int sz = out.size();
                                removeInstruction(out, k);
                                if (out.size() < sz) end--;
                            }
                        }
                    }
                }
            }
            end = start;
        }
        return out;
    }

    /** Move a speculative counter update off a scratch register and collapse
     * the exit-test/copy-back/jump into an inverted conditional backedge.
     * The counter's old exit value AND the scratch result must be dead. */
    static List<String> foldCounterCopyBackedges(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Map<String, String> inverse = Map.of("c", "nc", "nc", "c", "z", "nz", "nz", "z",
            "eq", "ne", "ne", "eq", "lt", "ge", "ge", "lt", "le", "gt", "gt", "le");
        for (int i = 0; i < out.size(); i++) {
            Instruction save = parsedAt(out, i);
            String temp = save.left(), counter = save.right();
            if (!save.op().equals("ld") || width(counter) < 16 || !disjoint(temp, counter)) continue;
            List<Integer> p = new ArrayList<>(7);
            p.add(i);
            for (int j = i + 1; j < out.size() && p.size() < 7; j++) if (!parsedAt(out, j).op().isEmpty()) p.add(j);
            if (p.size() < 7) continue;
            Instruction update = parsedAt(out, p.get(1)), compare = parsedAt(out, p.get(2));
            Instruction branch = parsedAt(out, p.get(3)), copy = parsedAt(out, p.get(4)), jump = parsedAt(out, p.get(5)), exit = parsedAt(out, p.get(6));
            if (!(update.op().equals("inc") || update.op().equals("dec")) || !update.right().equals(temp)
                    || !isOneToEight(update.left()) || !compare.op().equals("cp") || !compare.left().equals(temp)
                    || AsmOptimizer.parseAsmImmediate(compare.right()).isEmpty()
                    || !(branch.op().equals("jr") || branch.op().equals("jrl")) || !inverse.containsKey(branch.left())
                    || !copy.equals(new Instruction("ld", counter, temp)) || !(jump.op().equals("jr") || jump.op().equals("jrl"))
                    || !jump.right().isEmpty() || !jump.left().startsWith(".")
                    || !exit.op().equals(branch.right() + ":") || !exit.left().isEmpty()) continue;
            int exitLine = p.get(6);
            if (!lanesDeadAfterInFunction(out, exitLine - 1, registerBytes(counter))
                    || !lanesDeadAfterInFunction(out, exitLine - 1, registerBytes(temp))
                    || !lanesDeadAfterInFunction(out, p.get(4), registerBytes(temp))) continue;
            // Both conditional and unconditional long forms have the same
            // displacement range. Never shorten a long jump without assembly.
            String cc = inverse.get(branch.left()).toUpperCase(Locale.ROOT);
            String compareCore = out.get(p.get(2)).split(";", 2)[0];
            String immediate = compareCore.substring(compareCore.indexOf(',') + 1).strip();
            String originalJump = out.get(p.get(5)).split(";", 2)[0].strip();
            String loopLabel = originalJump.replaceFirst("^\\S+\\s+", "");
            out.set(p.get(0), emit(out.get(p.get(0)), update.op() + " " + update.left() + ", " + counter));
            out.set(p.get(1), emit(out.get(p.get(1)), "cp " + counter + ", " + immediate));
            out.set(p.get(2), emit(out.get(p.get(2)), jump.op() + " " + cc + ", " + loopLabel));
            for (int j = 5; j >= 3; j--) removeInstruction(out, p.get(j));
        }
        return out;
    }

    /** Forward a wide speculative update through a bank home into the resident
     * counter. Keep the original comparison and branch (including their flags).
     * The resident counter's changed exit value and removed home must be dead. */
    static List<String> foldRegisterBoundCounterCopies(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i < out.size(); i++) {
            var seed = parsedAt(out, i);
            String scratch = seed.left(), counter = seed.right();
            if (!seed.op().equals("ld") || width(scratch) != 32
                    || width(counter) != 32 || counter.equals("xwa") || !disjoint(scratch, counter)) continue;
            var p = new ArrayList<Integer>(28);
            p.add(i);
            for (int j = i + 1; j < out.size() && p.size() < 28; j++) if (!parsedAt(out, j).op().isEmpty()) p.add(j);
            if (p.size() < 8) continue;
            var update = parsedAt(out, p.get(1)); var save = parsedAt(out, p.get(2));
            String home = save.left();
            if (!(update.op().equals("inc") || update.op().equals("dec")) || !isOneToEight(update.left()) || !update.right().equals(scratch)
                    || !save.op().equals("ld") || !save.right().equals(scratch) || registerBytes(home).size() != 4
                    || !Collections.disjoint(registerBytes(home), registerBytes(counter))
                    || !Collections.disjoint(registerBytes(home), registerBytes(scratch))) continue;
            int compare = -1, branch = -1, copyback = -1;
            boolean safe = true;
            var rewritten = new HashMap<Integer,String>();
            for (int k = 3; k < p.size(); k++) {
                var n = parsedAt(out, p.get(k));
                if (n.equals(new Instruction("ld", counter, scratch))) { copyback = k; break; }
                if (n.op().matches("jr|jrl")) {
                    if (compare != k - 1 || branch >= 0 || n.right().isEmpty()) { safe = false; break; }
                    branch = k; continue;
                }
                if (n.op().equals("cp") && n.left().equals(scratch) && width(n.right()) == 32) compare = k;
                if (!dataflowInstruction(n, out.get(p.get(k)).split(";",2)[0].strip().toLowerCase(Locale.ROOT))
                        || n.op().matches("pushw?|pop|mul|muls|div|divs")
                        || !Collections.disjoint(operandBytes(n.op()+" "+n.left()+", "+n.right()), registerBytes(counter))) { safe = false; break; }
                if (!Collections.disjoint(operandBytes(n.op()+" "+n.left()+", "+n.right()), registerBytes(home))) {
                    if (!n.equals(new Instruction("ld", scratch, home))) { safe = false; break; }
                    rewritten.put(p.get(k), emit(out.get(p.get(k)), "ld "+scratch+", "+counter));
                }
            }
            if (!safe || copyback < 0 || branch < 0 || copyback == 0
                    || !parsedAt(out, p.get(copyback-1)).equals(new Instruction("ld", scratch, home))) continue;
            String target = parsedAt(out, p.get(branch)).right();
            int exit = -1;
            for (int j = p.get(branch)+1; j < out.size(); j++) {
                if (parsedAt(out, j).op().equals(target+":")) { exit = j; break; }
                if (parsedAt(out, j).op().matches("_[\\w.$]+:")) break;
            }
            if (exit < 0 || !lanesDeadAfterInFunction(out, exit, registerBytes(counter))
                    || !lanesDeadAfterInFunction(out, p.get(copyback), registerBytes(home))
                    || !lanesDeadAfterInFunction(out, exit, registerBytes(home))) continue;
            out.set(p.get(0), emit(out.get(p.get(0)), update.op()+" "+update.left()+", "+counter));
            out.set(p.get(1), emit(out.get(p.get(1)), "ld "+scratch+", "+counter));
            out.set(p.get(2), emit(out.get(p.get(2)), "; removed counter bank home"));
            rewritten.forEach(out::set);
            out.set(p.get(copyback), emit(out.get(p.get(copyback)), "; removed counter copyback"));
        }
        return out;
    }

    /** Extract original-case operand (0=left, 1=right) to keep symbol/label casing clean. */
    private static String rawOperand(String line, int index) {
        String core = line.split(";", 2)[0].strip();
        int space = core.indexOf(' ');
        if (space < 0) return "";
        String operands = core.substring(space + 1).strip();
        int comma = operands.indexOf(',');
        if (index == 0) return comma < 0 ? operands : operands.substring(0, comma).strip();
        return comma < 0 ? "" : operands.substring(comma + 1).strip();
    }

    private static boolean directMemoryOperand(String operand) {
        return operand.matches("\\([^()]+\\)")
            && !operand.matches(".*(?:[+-]{2}|[+-]\\s*\\)|\\(\\s*[+-]).*")
            && !operand.matches(".*\\b(?:sr|f|rfp|sp|qsp)\\b.*");
    }

    /** Upper-half lanes of GP and index registers: QA/QW/../QIZL (8 bits) and QWA..QIZ (16 bits). */
    private static boolean upperLaneRegisterOfWidth(String reg, int bits) {
        return switch (bits) {
            case 8 -> reg.matches("q(?:[wabcdehl]|i[xyz][hl])");
            case 16 -> reg.matches("q(?:wa|bc|de|hl|ix|iy|iz)");
            default -> false;
        };
    }

    private static boolean bankRegisterOfWidth(String reg, int bits) {
        return switch (bits) {
            case 8 -> reg.matches("[rq][wabcdehl][1-3]");
            case 16 -> reg.matches("[rq](?:wa|bc|de|hl)[1-3]");
            case 32 -> reg.matches("x(?:wa|bc|de|hl)[1-3]");
            default -> false;
        };
    }

    private static String swapCompareCondition(String cc) {
        return switch (cc.toLowerCase(Locale.ROOT)) {
            case "z" -> "Z";
            case "nz" -> "NZ";
            case "c", "ult" -> "UGT";
            case "nc", "uge" -> "ULE";
            case "ule" -> "UGE";
            case "ugt" -> "C";
            case "lt" -> "GT";
            case "ge" -> "LE";
            case "le" -> "GE";
            case "gt" -> "LT";
            default -> null;
        };
    }

    private static int nextNonBlankInBlock(List<String> lines, int after) {
        for (int j = after + 1; j < lines.size(); j++) {
            String core = lines.get(j).split(";", 2)[0].strip();
            if (core.isEmpty()) continue;
            if (core.endsWith(":")) return -1;
            return j;
        }
        return -1;
    }

    private static int functionStart(List<String> lines, int at) {
        int start = at;
        while (start >= 0 && !lines.get(start).split(";", 2)[0].strip().matches("_[\\w.$]+:")) start--;
        return start;
    }

    private static int functionEnd(List<String> lines, int at) {
        int end = at + 1;
        while (end < lines.size() && !lines.get(end).split(";", 2)[0].strip().matches("_[\\w.$]+:")) end++;
        return end;
    }

    /** Fold dead temporary copies around 16/32-bit counter INC/DEC:
     * 1) Direct in-place: LD XWA,R ; INC/DEC N,XWA ; LD R,XWA [; CP XWA,IMM] -> INC/DEC N,R [; CP R,IMM]
     * 2) Post-compare backedge: LD XWA,R ; INC/DEC N,XWA ; LD T,XWA ; CP R,RHS ; JR cc,exit ; LD XWA,T ; LD R,XWA ; JR loop
     *    -> CP R,RHS ; JR cc,exit ; INC/DEC N,R ; JR loop
     * 3) In-place loop counter update when old R is dead after LD T,XWA:
     *    replaces T with R in a single-block compare/backedge window and drops the T->R reload/copy. */
    static List<String> foldInPlaceCounterIncrements(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        // Pass A: Delayed post-compare backedge (Shape 2).
        for (int i = 0; i < out.size(); i++) {
            int p0 = i;
            Instruction n0 = parsedAt(out, p0);
            if (!n0.op().equals("ld") || !n0.left().equals("xwa")
                    || registerBytes(n0.right()).size() != 4
                    || !(ordinaryMemoryRegister(n0.right()) || bankRegisterOfWidth(n0.right(), 32))
                    || !Collections.disjoint(registerBytes(n0.right()), registerBytes("xwa"))) continue;
            int p1 = nextNonBlankInBlock(out, p0);
            int p2 = p1 < 0 ? -1 : nextNonBlankInBlock(out, p1);
            int p3 = p2 < 0 ? -1 : nextNonBlankInBlock(out, p2);
            int p4 = p3 < 0 ? -1 : nextNonBlankInBlock(out, p3);
            int p5 = p4 < 0 ? -1 : nextNonBlankInBlock(out, p4);
            int p6 = p5 < 0 ? -1 : nextNonBlankInBlock(out, p5);
            int p7 = p6 < 0 ? -1 : nextNonBlankInBlock(out, p6);
            if (p7 < 0) continue;
            Instruction n1 = parsedAt(out, p1), n2 = parsedAt(out, p2), n3 = parsedAt(out, p3);
            Instruction n4 = parsedAt(out, p4), n5 = parsedAt(out, p5), n6 = parsedAt(out, p6), n7 = parsedAt(out, p7);
            String r = n0.right(), t = n2.left();
            if (!n1.op().matches("inc|dec") || !n1.left().matches("[1-8]") || !n1.right().equals("xwa")
                    || !n2.op().equals("ld") || !n2.right().equals("xwa")
                    || registerBytes(t).size() != 4
                    || !Collections.disjoint(registerBytes(t), registerBytes("xwa"))
                    || !Collections.disjoint(registerBytes(t), registerBytes(r))
                    || !n3.op().equals("cp") || !n3.left().equals(r)
                    || !Collections.disjoint(operandBytes(n3.right()), registerBytes("xwa"))
                    || !Collections.disjoint(operandBytes(n3.right()), registerBytes(t))
                    || !n4.op().matches("jr|jrl") || n4.right().isEmpty()
                    || !n5.equals(new Instruction("ld", "xwa", t))
                    || !n6.equals(new Instruction("ld", r, "xwa"))
                    || !n7.op().matches("jr|jrl") || !n7.right().isEmpty()) continue;
            // Prove T and XWA are dead after the branch target and after the backedge copy.
            if (!lanesDeadAfterInFunction(out, p6, registerBytes(t))
                    || !lanesDeadAfterInFunction(out, p6, registerBytes("xwa"))) continue;
            int first = functionStart(out, p0), end = functionEnd(out, p7);
            if (first < 0) continue;
            int exitLabelLine = findLabelInRange(out, first, end, n4.right());
            if (exitLabelLine < 0
                    || !lanesDeadAfterInFunction(out, exitLabelLine, registerBytes(t))
                    || !lanesDeadAfterInFunction(out, exitLabelLine, registerBytes("xwa"))) continue;
            out.set(p0, emit(out.get(p0), "; folded post-compare counter load"));
            out.set(p1, emit(out.get(p1), "; folded post-compare counter inc"));
            out.set(p2, emit(out.get(p2), "; folded post-compare counter save"));
            out.set(p5, emit(out.get(p5), n1.op() + " " + n1.left() + ", " + r));
            out.set(p6, emit(out.get(p6), "; folded post-compare counter reload"));
        }

        // Pass B: Direct in-place increment (Shape 1, 8/16/32-bit).
        for (int i = 0; i < out.size(); i++) {
            Instruction n0 = parsedAt(out, i);
            if (!n0.op().equals("ld") || !n0.left().matches("x?wa|a")) continue;
            int bits = width(n0.left());
            String acc = n0.left(), r = n0.right();
            if (!(ordinaryMemoryRegister(r) && width(r) == bits || bankRegisterOfWidth(r, bits) || upperLaneRegisterOfWidth(r, bits))
                    || !Collections.disjoint(registerBytes(r), registerBytes(acc))) continue;
            int p1 = nextNonBlankInBlock(out, i);
            int p2 = p1 < 0 ? -1 : nextNonBlankInBlock(out, p1);
            if (p2 < 0) continue;
            Instruction n1 = parsedAt(out, p1), n2 = parsedAt(out, p2);
            if (!n1.op().matches("inc|dec") || !n1.left().matches("[1-8]") || !n1.right().equals(acc)
                    || !n2.equals(new Instruction("ld", r, acc))) continue;
            if (lanesDeadAfterInFunction(out, p2, registerBytes(acc))) {
                out.set(i, emit(out.get(i), n1.op() + " " + n1.left() + ", " + r));
                out.set(p1, emit(out.get(p1), "; folded in-place increment"));
                out.set(p2, emit(out.get(p2), "; folded in-place increment"));
                continue;
            }
            int p3 = nextNonBlankInBlock(out, p2);
            if (p3 < 0) continue;
            Instruction n3 = parsedAt(out, p3);
            if (n3.op().equals("cp") && n3.left().equals(acc)
                    && (AsmOptimizer.parseAsmImmediate(n3.right()).isPresent()
                        || ordinaryMemoryRegister(r) && stackMemory(n3.right()))
                    && lanesDeadAfterInFunction(out, p3, registerBytes(acc))) {
                out.set(i, emit(out.get(i), n1.op() + " " + n1.left() + ", " + r));
                out.set(p1, emit(out.get(p1), "; folded in-place increment"));
                out.set(p2, emit(out.get(p2), "; folded in-place increment"));
                out.set(p3, emit(out.get(p3), "cp " + r + ", " + rawOperand(out.get(p3), 1)));
                continue;
            }
            // Forward trailing store `ld (mem), acc` -> `ld (mem), r` when r is ordinary,
            // allowing `ld acc, r ; inc/dec k, acc ; ld r, acc` to fold in place.
            if (ordinaryMemoryRegister(r)) {
                Set<String> accLanes = registerBytes(acc), rLanes = registerBytes(r);
                int q = p3;
                for (int step = 0; q >= 0 && step < 4; step++, q = nextNonBlankInBlock(out, q)) {
                    String qCore = coreLower(out.get(q));
                    Instruction nq = parseCore(qCore);
                    if (!dataflowInstruction(nq, qCore)) break;
                    if (nq.op().equals("ld") && nq.left().startsWith("(") && nq.right().equals(acc)
                            && Collections.disjoint(operandBytes(nq.left()), accLanes)
                            && Collections.disjoint(operandBytes(nq.left()), rLanes)
                            && lanesDeadAfterInFunction(out, q, accLanes)) {
                        out.set(i, emit(out.get(i), n1.op() + " " + n1.left() + ", " + r));
                        out.set(p1, emit(out.get(p1), "; folded in-place increment"));
                        out.set(p2, emit(out.get(p2), "; folded in-place increment"));
                        out.set(q, emit(out.get(q), "ld " + rawOperand(out.get(q), 0) + ", " + r));
                        break;
                    }
                    if (!Collections.disjoint(operandBytes(qCore), accLanes)
                            || !Collections.disjoint(operandBytes(qCore), rLanes)) break;
                }
            }
        }

        // Pass C: In-place loop counter update eliminating temporary T when old R is dead (Shape 3).
        for (int i = 0; i < out.size(); i++) {
            Instruction n0 = parsedAt(out, i);
            if (!n0.op().equals("ld") || !n0.left().equals("xwa")) continue;
            String r = n0.right();
            if (!(ordinaryMemoryRegister(r) && width(r) == 32 || bankRegisterOfWidth(r, 32))
                    || !Collections.disjoint(registerBytes(r), registerBytes("xwa"))) continue;
            int p1 = nextNonBlankInBlock(out, i);
            int p2 = p1 < 0 ? -1 : nextNonBlankInBlock(out, p1);
            if (p2 < 0) continue;
            Instruction n1 = parsedAt(out, p1), n2 = parsedAt(out, p2);
            String t = n2.left();
            if (!n1.op().matches("inc|dec") || !n1.left().matches("[1-8]") || !n1.right().equals("xwa")
                    || !n2.op().equals("ld") || !n2.right().equals("xwa")
                    || !(ordinaryMemoryRegister(t) && width(t) == 32 || bankRegisterOfWidth(t, 32))
                    || !Collections.disjoint(registerBytes(t), registerBytes("xwa"))
                    || !Collections.disjoint(registerBytes(t), registerBytes(r))) continue;
            if (!lanesDeadAfterInFunction(out, p2, registerBytes(r))) continue;
            int scanStart = p2 + 1;
            var rewrites = new ArrayList<int[]>(); // [lineIdx, kind: 0=cp_right, 1=del_copy1, 2=del_copy2, 3=cp_left]
            if (!lanesDeadAfterInFunction(out, p2, registerBytes("xwa"))) {
                int p3 = nextNonBlankInBlock(out, p2);
                if (p3 < 0) continue;
                Instruction n3 = parsedAt(out, p3);
                boolean cpOk = n3.op().equals("cp") && n3.left().equals("xwa")
                    && (AsmOptimizer.parseAsmImmediate(n3.right()).isPresent()
                        || ordinaryMemoryRegister(r) && stackMemory(n3.right())
                        || ordinaryMemoryRegister(r) && registerBytes(n3.right()).size() == 4
                            && Collections.disjoint(operandBytes(n3.right()), registerBytes("xwa"))
                            && Collections.disjoint(operandBytes(n3.right()), registerBytes(r))
                            && Collections.disjoint(operandBytes(n3.right()), registerBytes(t)));
                if (!cpOk || !lanesDeadAfterInFunction(out, p3, registerBytes("xwa"))) continue;
                rewrites.add(new int[]{p3, 3});
                scanStart = p3 + 1;
            }
            // Scan straight-line window (allowing conditional exit branches where T is dead) until T->R copy.
            int first = functionStart(out, i), end = functionEnd(out, p2);
            if (first < 0) continue;
            Set<String> rLanes = registerBytes(r), tLanes = registerBytes(t);
            boolean ok = false;
            for (int k = scanStart; k < end && k <= p2 + 24; k++) {
                String raw = out.get(k).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (raw.isEmpty()) continue;
                if (raw.endsWith(":")) break;
                Instruction nk = parsedAt(out, k);
                if (nk.op().matches("jr|jrl")) {
                    if (nk.right().isEmpty()) break; // unconditional jump without finding T->R copy
                    int targetLine = findLabelInRange(out, first, end, nk.right());
                    if (targetLine < 0 || !lanesDeadAfterInFunction(out, targetLine, tLanes)) break;
                    continue;
                }
                if (nk.op().equals("cp") && nk.right().equals(t) && ordinaryMemoryRegister(nk.left()) && width(nk.left()) == 32) {
                    rewrites.add(new int[]{k, 0});
                    continue;
                }
                if (nk.equals(new Instruction("ld", r, t))) {
                    if (lanesDeadAfterInFunction(out, k, tLanes)) {
                        rewrites.add(new int[]{k, 1});
                        ok = true;
                    }
                    break;
                }
                if (nk.equals(new Instruction("ld", "xwa", t))) {
                    int kNext = nextNonBlankInBlock(out, k);
                    if (kNext > 0 && parsedAt(out, kNext).equals(new Instruction("ld", r, "xwa"))
                            && lanesDeadAfterInFunction(out, kNext, tLanes)
                            && lanesDeadAfterInFunction(out, kNext, registerBytes("xwa"))) {
                        rewrites.add(new int[]{k, 1});
                        rewrites.add(new int[]{kNext, 2});
                        ok = true;
                    }
                    break;
                }
                if (!Collections.disjoint(operandBytes(raw), rLanes)
                        || !Collections.disjoint(operandBytes(raw), tLanes)) break;
                if (nk.op().matches("call|calr|jp|ret|reti|swi")) break;
            }
            if (!ok) continue;
            out.set(i, emit(out.get(i), n1.op() + " " + n1.left() + ", " + r));
            out.set(p1, emit(out.get(p1), "; folded in-place loop counter"));
            out.set(p2, emit(out.get(p2), "; folded in-place loop counter"));
            for (int[] rw : rewrites) {
                if (rw[1] == 0) {
                    Instruction nk = parsedAt(out, rw[0]);
                    out.set(rw[0], emit(out.get(rw[0]), "cp " + nk.left() + ", " + r));
                } else if (rw[1] == 3) {
                    out.set(rw[0], emit(out.get(rw[0]), "cp " + r + ", " + rawOperand(out.get(rw[0]), 1)));
                } else {
                    out.set(rw[0], emit(out.get(rw[0]), "; removed loop counter copy"));
                }
            }
        }
        return out;
    }

    private static int findLabelInRange(List<String> lines, int start, int end, String label) {
        String needle = label.toLowerCase(Locale.ROOT) + ":";
        for (int k = start; k < end; k++) {
            if (lines.get(k).split(";", 2)[0].strip().toLowerCase(Locale.ROOT).equals(needle)) return k;
        }
        return -1;
    }

    /** Strength-reduce a single-entry counted strided zero-store loop whose entry index
     * is proven in 0..65535 (via extz wa ; extz xwa) into a direct pointer-stepping loop. */
    /** Size-oriented re-rolling of uninterrupted VRAM initialization stores.
     * Keeps every write's width, value and address order; no widened accesses.
     * Scratch lanes/flags must die. This is a size/speed tradeoff for long runs.
     */
    static List<String> rerollVramInitializationStores(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        String all = String.join("\n", lines).toLowerCase(Locale.ROOT);
        int serial = 0;
        for (int i = 0; i < out.size(); i++) {
            Instruction seed = parsedAt(out, i);
            if (!seed.op().equals("ld")
                    || !seed.right().matches("a|wa") || !seed.left().matches("\\(0[0-9a-f]+h\\)")) continue;
            long base = AsmOptimizer.parseAsmImmediate(seed.left().substring(1, seed.left().length() - 1)).orElse(-1);
            if (base < 0x8800 || base >= 0xc000) continue;
            int end = i + 1, stride = 0;
            long previous = base;
            for (; end < out.size(); end++) {
                Instruction n = parsedAt(out, end);
                if (!n.op().equals("ld") || !n.right().equals(seed.right())
                        || !n.left().matches("\\(0[0-9a-f]+h\\)")) break;
                long address = AsmOptimizer.parseAsmImmediate(n.left().substring(1, n.left().length() - 1)).orElse(-1);
                long delta = address - previous;
                if (address >= 0xc000 || delta < width(seed.right()) / 8 || delta > 8
                        || stride != 0 && delta != stride) break;
                stride = (int) delta;
                previous = address;
            }
            int count = end - i;
            if (count < 16 || !flagsDeadAlongSuccessors(out, end - 1)
                    || !lanesDeadAfterInFunction(out, end - 1, registerBytes("xhl"))
                    || !lanesDeadAfterInFunction(out, end - 1, registerBytes("bc"))) {
                i = end - 1;
                continue;
            }
            String label;
            do { label = ".Lreroll_vram_" + serial++; } while (all.contains(label.toLowerCase(Locale.ROOT)));
            int accessBytes = width(seed.right()) / 8;
            var replacement = new ArrayList<String>();
            replacement.add(emit(out.get(i), "ld xhl, " + Ir2Tlcs900.fmtImm(base)));
            replacement.add("\tld bc, " + count);
            replacement.add(label + ":");
            if (stride == accessBytes) {
                replacement.add("\tld (xhl+), " + seed.right());
            } else {
                replacement.add("\tld (xhl+0), " + seed.right());
                replacement.add("\tinc " + stride + ", xhl");
            }
            replacement.add("\tdjnz bc, " + label);
            out.subList(i, end).clear();
            out.addAll(i, replacement);
            i += replacement.size() - 1;
        }
        return out;
    }

    /** Hoist a single-entry affine loop address into an unused, dead pointer register.
     * Counter/termination remain unchanged; no alias or range assumption is needed.
     * Initial version accepts straight-line bodies with one conditional exit.
     */
    static List<String> strengthReduceAffineLoopAddresses(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int label = out.size() - 1; label >= 0; label--) {
            String core = out.get(label).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (!core.matches("\\.[\\w.$]+:")) continue;
            String target = core.substring(0, core.length() - 1);
            var positions = new ArrayList<Integer>();
            for (int k = label + 1; k < out.size() && k < label + 80; k++) {
                Instruction n = parsedAt(out, k);
                if (n.op().isEmpty()) continue;
                if (n.op().endsWith(":")) break;
                positions.add(k);
                if (n.op().matches("jr|jrl") && n.left().equals(target) && n.right().isEmpty()) break;
            }
            if (positions.size() < 9) continue;
            int last = positions.get(positions.size()-1);
            Instruction back = parsedAt(out, last);
            if (!back.op().matches("jr|jrl") || !back.left().equals(target) || !back.right().isEmpty()) continue;
            Instruction load = parsedAt(out, positions.get(0)), shift = parsedAt(out, positions.get(1));
            Instruction base = parsedAt(out, positions.get(2)), add = parsedAt(out, positions.get(3));
            String index = load.right();
            if (!load.op().equals("ld") || !load.left().equals("xwa") || registerBytes(index).size()!=4
                    || !Collections.disjoint(registerBytes(index), registerBytes("xwa"))
                    || !Collections.disjoint(registerBytes(index), registerBytes("xhl"))) continue;
            long scale = AsmOptimizer.parseAsmImmediate(shift.left()).orElse(-1);
            int addressLength=4;
            int factor=scale>=1 && scale<=4?1<<(int)scale:0;
            if(shift.equals(new Instruction("ld","xhl","xwa")) && positions.size()>=11) {
                Instruction candShift=parsedAt(out, positions.get(2));
                Instruction combine=parsedAt(out, positions.get(3));
                long candScale=AsmOptimizer.parseAsmImmediate(candShift.left()).orElse(-1);
                if(combine.op().matches("add|sub") && combine.left().equals("xwa") && combine.right().equals("xhl")
                        && candShift.op().equals("sla") && candShift.right().equals("xwa")
                        && candScale>=1 && candScale<=4) {
                    shift=candShift; scale=candScale;
                    factor=(1<<(int)scale)+(combine.op().equals("add")?1:-1);
                    addressLength=6;
                    base=parsedAt(out, positions.get(4));add=parsedAt(out, positions.get(5));
                }
            }
            if (!shift.op().equals("sla") || !shift.right().equals("xwa") || scale<1 || scale>4
                    || !base.op().matches("ld|lda") || !base.left().equals("xhl")
                    || !(base.right().matches("_[\\w.$]+") || AsmOptimizer.parseAsmImmediate(base.right()).isPresent())
                    || !add.equals(new Instruction("add", "xhl", "xwa"))) continue;
            int references = 0;
            int definitions = 0;
            Pattern targetToken=Pattern.compile("(?<![\\w.$])"+Pattern.quote(target)+"(?![\\w.$])");
            for (String raw : out) {
                String text=coreLower(raw);
                if(text.equals(target+":")){definitions++;continue;}
                if(text.contains(target) && targetToken.matcher(text).find())references++;
            }
            if (references != 1 || definitions != 1) continue;
            int exit = -1, update = -1, step = 0;
            boolean valid = true;
            for (int p=addressLength;p<positions.size()-1;p++) {
                int at=positions.get(p); Instruction n=parsedAt(out, at);
                if (n.op().matches("jr|jrl")) {
                    if (exit!=-1 || n.right().isEmpty()) {valid=false;break;}
                    exit=at;
                    continue;
                }
                String raw=out.get(at).split(";",2)[0].strip().toLowerCase(Locale.ROOT);
                if (!dataflowInstruction(n,raw)
                        || !n.op().matches("ld[bw]?|lda|extz|exts|cp[bw]?|inc|dec|add|sub|and|or|xor|sla|srl|sra|sll|scc|bit|nop")
                        || n.left().equals("xsp") || n.right().equals("xsp")
                        || raw.matches(".*\\b(?:sr|f|rfp|xsp)\\b.*") && !raw.contains("(xsp+")) {valid=false;break;}
                if (n.op().equals("inc") && n.left().matches("[1-8]") && n.right().equals(index)) {
                    if(update!=-1){valid=false;break;} update=at;step=Integer.parseInt(n.left());
                } else if (n.op().equals("inc") && n.left().matches("[1-8]") && n.right().equals("xwa")
                        && p>0 && parsedAt(out, positions.get(p-1)).equals(new Instruction("ld","xwa",index))) {
                    if(update!=-1){valid=false;break;} update=at;step=Integer.parseInt(n.left());
                }
            }
            if (!valid || exit<0 || update<0 || update>exit) continue;
            int up=positions.indexOf(update), ex=positions.indexOf(exit);
            if(ex!=up+2)continue;
            Instruction compare=parsedAt(out, positions.get(up+1));
            Instruction incrementOp=parsedAt(out, update);
            String counter=incrementOp.right();
            if(!compare.op().equals("cp") || !compare.left().equals(counter)
                    || AsmOptimizer.parseAsmImmediate(compare.right()).isEmpty())continue;
            if(counter.equals(index)) {
                if(ex!=positions.size()-2)continue;
            } else {
                if(ex!=positions.size()-3
                        || !parsedAt(out, positions.get(ex+1)).equals(new Instruction("ld",index,"xwa")))continue;
            }
            // Prove the sole counter write is the recognized increment or its copy-back.
            int writes=0;
            for (int p=addressLength;p<positions.size()-1;p++) {
                Instruction n=parsedAt(out, positions.get(p));
                String dest=n.op().matches("inc|dec|sla|srl|sra|sll|scc")?n.right():n.left();
                if (n.op().matches("cp|bit|jr|jrl") || dest.startsWith("(")) continue;
                if (!Collections.disjoint(operandBytes(dest),registerBytes(index))) {
                    if (positions.get(p)==update || n.equals(new Instruction("ld",index,"xwa"))) writes++;
                    else valid=false;
                }
            }
            if(!valid || writes!=1 || !lanesDeadAfterInFunction(out,positions.get(addressLength-1),registerBytes("xwa"))
                    || !flagsDeadAlongSuccessors(out,positions.get(addressLength-1))) continue;
            String pointer=null;
            for(String candidate:List.of("xix","xiy","xiz","xbc","xde")) {
                var lanes=registerBytes(candidate); boolean used=false;
                for(int at:positions) {
                    Instruction n=parsedAt(out, at);
                    if(!Collections.disjoint(operandBytes(n.left()),lanes)
                            || !Collections.disjoint(operandBytes(n.right()),lanes)) {used=true;break;}
                }
                if(!used && lanesDeadAfterInFunction(out,label,lanes)){pointer=candidate;break;}
            }
            if(pointer==null)continue;
            int stride=step*factor;
            // Increment only on the backedge, after the original counter copy-back.
            String increment=stride<=8?"inc "+stride+", "+pointer:"add "+pointer+", "+stride;
            var init=new ArrayList<String>();
            for(int p=0;p<addressLength;p++)init.add(out.get(positions.get(p)));
            init.add("\tld "+pointer+", xhl");
            out.add(last,"\t"+increment);
            for(int p=addressLength-1;p>=0;p--)out.set(positions.get(p),p==addressLength-1?
                emit(out.get(positions.get(p)),"ld xhl, "+pointer):"\t; hoisted affine loop address");
            out.addAll(label,init);
        }
        return out;
    }

    /** Strength-reduce constant-count contiguous array fill loops (e.g.
     *  `ld xwa, idx ; [sla 1|2, xwa ;] lda xhl, _sym ; add xhl, xwa ; [ld val, src ;] ld (xhl+0), val ; inc 1, idx ; cp idx, end ; jr NZ, .L`)
     *  into pointer-stepping loops with hoisted fill value and 4x unrolling for
     *  long byte/word fills (count >= 16). Eliminates the loop counter register
     *  entirely when dead after the loop. */
    static List<String> strengthReduceContiguousFillLoops(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int start = out.size() - 1; start >= 0; start--) {
            if (!parsedAt(out, start).op().matches("_[\\w.$]+:")) continue;
            int end = start + 1;
            while (end < out.size() && !parsedAt(out, end).op().matches("_[\\w.$]+:")
                    && !parsedAt(out, end).op().equals("end")) end++;
            if (out.subList(Math.max(0, start - 3), end).stream()
                    .anyMatch(s -> s.startsWith(AsmOptimizer.PROTECTED_BEGIN) || s.startsWith(AsmOptimizer.PROTECTED_END)))
                continue;
            boolean stable = true;
            for (int k = start + 1; k < end; k++)
                if (hasUnstableBankOp(coreLower(out.get(k)))) { stable = false; break; }
            if (!stable) continue;

            // Map local label -> line index, and count all branch references to each label.
            var branchRefs = new HashMap<String, List<Integer>>();
            for (int k = start + 1; k < end; k++) {
                Instruction n = parsedAt(out, k);
                if (n.op().matches("jr|jrl|jp")) {
                    String tgt = n.right().isEmpty() ? n.left() : n.right();
                    branchRefs.computeIfAbsent(tgt, ignored -> new ArrayList<>()).add(k);
                }
            }

            // Compute exact stack depths across function body to prove matching SP at preheader & loop.
            var fnPositions = new ArrayList<Integer>();
            var fnCode = new ArrayList<Instruction>();
            var lineToCodeIdx = new HashMap<Integer, Integer>();
            for (int k = start + 1; k < end; k++) {
                Instruction n = parsedAt(out, k);
                if (!n.op().isEmpty()) {
                    lineToCodeIdx.put(k, fnCode.size());
                    fnPositions.add(k);
                    fnCode.add(n);
                }
            }
            var fnDepths = fnCode.size() >= 2 ? saveRemovalStackDepths(fnCode, 0, fnCode.size() - 1) : null;

            for (int lblIdx = start + 1; lblIdx < end; lblIdx++) {
                String lblCore = coreLower(out.get(lblIdx));
                if (!lblCore.startsWith(".") || !lblCore.endsWith(":")) continue;
                String loopLbl = lblCore.substring(0, lblCore.length() - 1);

                // Collect loop body instructions (up to 12) until next label or backedge.
                var body = new ArrayList<Integer>();
                for (int k = lblIdx + 1; k < end && body.size() < 12; k++) {
                    Instruction n = parsedAt(out, k);
                    if (n.op().isEmpty()) continue;
                    if (n.op().endsWith(":")) break;
                    body.add(k);
                    if (n.op().matches("jr|jrl") && ((n.right().isEmpty() && n.left().equals(loopLbl))
                            || (!n.right().isEmpty() && n.right().equals(loopLbl)))) break;
                }
                if (body.size() < 7) continue;

                // Parse address computation: ld xwa, idxReg ; [sla 1|2, xwa ;] lda/ld xhl, base ; add xhl, xwa
                int pos = 0;
                Instruction mLoadIdx = parsedAt(out, body.get(pos++));
                if (!mLoadIdx.op().equals("ld") || !mLoadIdx.left().equals("xwa")) continue;
                String idxReg = mLoadIdx.right();
                if (registerBytes(idxReg).size() != 4
                        || !Collections.disjoint(registerBytes(idxReg), registerBytes("xwa"))
                        || !Collections.disjoint(registerBytes(idxReg), registerBytes("xhl"))) continue;

                int shift = 0;
                Instruction mNext = parsedAt(out, body.get(pos));
                if (mNext.op().equals("sla") && mNext.right().equals("xwa") && mNext.left().matches("[12]")) {
                    shift = Integer.parseInt(mNext.left());
                    pos++;
                }
                if (pos + 5 >= body.size()) continue;
                int baseLine = body.get(pos++);
                Instruction mBase = parsedAt(out, baseLine);
                Instruction mAdd = parsedAt(out, body.get(pos++));
                if (!mBase.left().equals("xhl") || !mAdd.equals(new Instruction("add", "xhl", "xwa"))) continue;
                boolean symBase = mBase.op().equals("lda") && mBase.right().matches("_[\\w.$]+");
                OptionalLong immBaseOpt = mBase.op().equals("ld") ? AsmOptimizer.parseAsmImmediate(mBase.right()) : OptionalLong.empty();
                if (!symBase && immBaseOpt.isEmpty()) continue;

                int elemBytes = 1 << shift;
                String valReg = elemBytes == 1 ? "a" : elemBytes == 2 ? "wa" : "xwa";

                // Parse store: either `ldb/ldw (xhl+0), imm` OR `ld valReg, fillSrc ; ld (xhl+0), valReg`
                String rawFillSrc = null;
                boolean stackFill = false;
                Instruction mSt0 = parsedAt(out, body.get(pos));
                if (mSt0.op().equals("ldb") && elemBytes == 1 && mSt0.left().equals("(xhl+0)")
                        && AsmOptimizer.parseAsmImmediate(mSt0.right()).isPresent()) {
                    rawFillSrc = rawOperand(out.get(body.get(pos)), 1);
                    pos++;
                } else if (mSt0.op().equals("ldw") && elemBytes == 2 && mSt0.left().equals("(xhl+0)")
                        && AsmOptimizer.parseAsmImmediate(mSt0.right()).isPresent()) {
                    rawFillSrc = rawOperand(out.get(body.get(pos)), 1);
                    pos++;
                } else if (mSt0.op().equals("ld") && mSt0.left().equals(valReg) && pos + 1 < body.size()) {
                    Instruction mSt1 = parsedAt(out, body.get(pos + 1));
                    if (!mSt1.op().equals("ld") || !mSt1.left().equals("(xhl+0)") || !mSt1.right().equals(valReg)) continue;
                    String src = mSt0.right();
                    if (stackMemory(src)) {
                        if (!symBase) continue; // only hoist stack slot when target is a named global (disjoint from stack)
                        stackFill = true;
                        rawFillSrc = rawOperand(out.get(body.get(pos)), 1);
                    } else if (AsmOptimizer.parseAsmImmediate(src).isPresent()) {
                        rawFillSrc = rawOperand(out.get(body.get(pos)), 1);
                    } else if ((ordinaryMemoryRegister(src) && width(src) == elemBytes * 8)
                            || bankRegisterOfWidth(src, elemBytes * 8)) {
                        Set<String> srcLanes = registerBytes(src);
                        if (!Collections.disjoint(srcLanes, registerBytes("xwa"))
                                || !Collections.disjoint(srcLanes, registerBytes("xhl"))
                                || !Collections.disjoint(srcLanes, registerBytes(idxReg))) continue;
                        rawFillSrc = rawOperand(out.get(body.get(pos)), 1);
                    } else continue;
                    pos += 2;
                } else continue;

                // Parse counter increment, compare, and backedge.
                if (pos + 2 >= body.size()) continue;
                Instruction mInc = parsedAt(out, body.get(pos++));
                Instruction mCmp = parsedAt(out, body.get(pos++));
                if (!mInc.equals(new Instruction("inc", "1", idxReg))) continue;
                if (!mCmp.op().equals("cp") || !mCmp.left().equals(idxReg)) continue;
                var endOpt = AsmOptimizer.parseAsmImmediate(mCmp.right());
                if (endOpt.isEmpty()) continue;

                int backLine = body.get(body.size() - 1);
                boolean rotated;
                int exitCheckLine;
                if (pos == body.size() - 1) {
                    Instruction mBr = parsedAt(out, body.get(pos));
                    if (!mBr.op().matches("jr|jrl") || !mBr.left().equals("nz") || !mBr.right().equals(loopLbl)) continue;
                    rotated = true;
                    exitCheckLine = body.get(pos);
                } else if (pos == body.size() - 2) {
                    Instruction mExit = parsedAt(out, body.get(pos));
                    Instruction mBack = parsedAt(out, body.get(pos + 1));
                    if (!mExit.op().matches("jr|jrl") || !mExit.left().equals("z") || mExit.right().isEmpty()
                            || !mBack.op().matches("jr|jrl") || !mBack.left().equals(loopLbl) || !mBack.right().isEmpty()) continue;
                    rotated = false;
                    exitCheckLine = findLabelInRange(out, start, end, mExit.right());
                    if (exitCheckLine < 0) continue;
                } else continue;

                // Locate the unique preheader `ld idxReg, startImm` initializing this loop.
                List<Integer> refs = branchRefs.getOrDefault(loopLbl, List.of());
                int initLine = -1;
                int preheaderJumpLine = -1;
                if (refs.size() == 1 && refs.get(0) == backLine) {
                    // Fallthrough entry from immediately preceding instruction.
                    int prev = prevNonBlankInRange(out, start + 1, lblIdx);
                    if (prev > start) initLine = prev;
                } else if (refs.size() == 2 && refs.contains(backLine)) {
                    // Single jump preheader entry; ensure no fallthrough into lblIdx.
                    int prevBeforeLbl = prevNonBlankInRange(out, start + 1, lblIdx);
                    if (prevBeforeLbl <= start) continue;
                    Instruction pbl = parsedAt(out, prevBeforeLbl);
                    boolean fallsThrough = !((pbl.op().matches("jr|jrl|jp") && pbl.right().isEmpty()) || pbl.op().equals("ret"));
                    if (fallsThrough) continue;
                    int otherRef = refs.get(0) == backLine ? refs.get(1) : refs.get(0);
                    Instruction preJump = parsedAt(out, otherRef);
                    if (!preJump.op().matches("jr|jrl|jp") || !preJump.right().isEmpty() || !preJump.left().equals(loopLbl)) continue;
                    preheaderJumpLine = otherRef;
                    int prev = prevNonBlankInRange(out, start + 1, otherRef);
                    if (prev > start) initLine = prev;
                } else continue;
                if (initLine < 0) continue;

                Instruction mInit = parsedAt(out, initLine);
                if (!mInit.op().equals("ld") || !mInit.left().equals(idxReg)) continue;
                var startOpt = AsmOptimizer.parseAsmImmediate(mInit.right());
                if (startOpt.isEmpty()) continue;

                long startVal = startOpt.getAsLong(), endVal = endOpt.getAsLong();
                long count = endVal - startVal;
                if (startVal < 0 || count < 2 || count > 4096 || (endVal << shift) > 0xFFFFL) continue;

                // Verify matching stack depth at initLine and lblIdx if hoisting a stack load.
                if (stackFill) {
                    if (fnDepths == null) continue;
                    Integer dInit = lineToCodeIdx.containsKey(initLine) ? fnDepths.get(lineToCodeIdx.get(initLine)) : null;
                    Integer dLoop = lineToCodeIdx.containsKey(body.get(0)) ? fnDepths.get(lineToCodeIdx.get(body.get(0))) : null;
                    if (dInit == null || !dInit.equals(dLoop)) continue;
                }

                // Prove idxReg, xwa, xhl, and flags are dead after loop exit.
                var deadAtExit = new HashSet<String>(registerBytes(idxReg));
                deadAtExit.addAll(registerBytes("xwa"));
                deadAtExit.addAll(registerBytes("xhl"));
                if (!lanesDeadAfterInFunction(out, exitCheckLine, deadAtExit, new HashSet<>())) continue;
                if (!(flagsDeadAlongSuccessors(out, exitCheckLine) || neutralTailFlagsDeadAtCallers(out, exitCheckLine))) continue;

                long startByteOff = startVal * elemBytes;
                long endByteOff = endVal * elemBytes;
                String rawBase = rawOperand(out.get(baseLine), 1);
                String startAddrExpr, endAddrExpr;
                if (symBase) {
                    startAddrExpr = startByteOff == 0 ? rawBase : rawBase + "+" + startByteOff;
                    endAddrExpr = rawBase + "+" + endByteOff;
                } else {
                    long b = immBaseOpt.getAsLong();
                    if (b + endByteOff > 0xFFFFFFL) continue;
                    startAddrExpr = String.format("0%xh", b + startByteOff);
                    endAddrExpr = String.format("0%xh", b + endByteOff);
                }

                int unroll = (count >= 16 && elemBytes <= 2) ? 4 : 1;
                int rem = (int) (count % unroll);

                // Build preheader setup: load start pointer into xhl, load invariant fill into valReg,
                // and emit any remainder stores before entering the unrolled loop.
                var pre = new ArrayList<String>();
                pre.add(emit(out.get(initLine), (symBase ? "lda xhl, " : "ld xhl, ") + startAddrExpr));
                pre.add(emit(out.get(initLine), "ld " + valReg + ", " + rawFillSrc));
                if (rem > 0) {
                    for (int r = 0; r < rem; r++) {
                        pre.add(emit(out.get(initLine), "ld (xhl+" + (r * elemBytes) + "), " + valReg));
                    }
                    pre.add(emit(out.get(initLine), "inc " + (rem * elemBytes) + ", xhl"));
                }
                out.set(initLine, String.join("\n", pre));

                // Replace loop body with pointer-stepping stores + inc + cp xhl, endAddr + backedge.
                var newBody = new ArrayList<String>();
                for (int u = 0; u < unroll; u++) {
                    newBody.add(emit(out.get(body.get(0)), "ld (xhl+" + (u * elemBytes) + "), " + valReg));
                }
                newBody.add(emit(out.get(body.get(0)), "inc " + (unroll * elemBytes) + ", xhl"));
                newBody.add(emit(out.get(body.get(0)), "cp xhl, " + endAddrExpr));
                if (rotated) {
                    newBody.add(out.get(backLine));
                } else {
                    newBody.add(out.get(body.get(body.size() - 2)));
                    newBody.add(out.get(backLine));
                }
                out.set(body.get(0), String.join("\n", newBody));
                for (int bi = 1; bi < body.size(); bi++) {
                    out.set(body.get(bi), "\t; strength-reduced contiguous fill loop");
                }
                lblIdx = backLine;
            }
        }
        var flat = new ArrayList<String>(out.size());
        for (String line : out) {
            if (line.indexOf('\n') >= 0) Collections.addAll(flat, line.split("\n"));
            else flat.add(line);
        }
        return flat;
    }

    private static int prevNonBlankInRange(List<String> lines, int minInclusive, int beforeIdx) {
        for (int i = beforeIdx - 1; i >= minInclusive; i--) {
            String c = coreLower(lines.get(i));
            if (c.isEmpty()) continue;
            if (c.endsWith(":")) return -1;
            return i;
        }
        return -1;
    }

    static List<String> strengthReduceStridedZeroLoops(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int start = out.size() - 1; start >= 0; start--) {
            if (!parsedAt(out, start).op().matches("_[\\w.$]+:")) continue;
            int end = start + 1;
            while (end < out.size() && !parsedAt(out, end).op().matches("_[\\w.$]+:")
                    && !parsedAt(out, end).op().equals("end")) end++;
            var branchCounts = new HashMap<String, Integer>();
            for (int k = start + 1; k < end; k++) {
                Instruction n = parsedAt(out, k);
                if (n.op().matches("jr|jrl|jp")) {
                    String tgt = n.right().isEmpty() ? n.left() : n.right();
                    branchCounts.merge(tgt, 1, Integer::sum);
                }
            }
            for (int i = start + 1; i + 11 < end; i++) {
                if (!parsedAt(out, i).equals(new Instruction("extz", "wa", ""))) continue;
                int pExtX = nextNonBlankInBlock(out, i);
                int pInit = pExtX < 0 ? -1 : nextNonBlankInBlock(out, pExtX);
                if (pInit < 0) continue;
                if (!parsedAt(out, pExtX).equals(new Instruction("extz", "xwa", ""))) continue;
                Instruction init = parsedAt(out, pInit);
                String idxReg = init.left();
                if (!init.op().equals("ld") || !init.right().equals("xwa")
                        || !(ordinaryMemoryRegister(idxReg) && width(idxReg) == 32 || bankRegisterOfWidth(idxReg, 32))
                        || !Collections.disjoint(registerBytes(idxReg), registerBytes("xwa"))
                        || !Collections.disjoint(registerBytes(idxReg), registerBytes("xhl"))) continue;
                // Find loop label immediately following pInit (skipping blank/comment lines).
                int lblIdx = pInit + 1;
                while (lblIdx < end && out.get(lblIdx).split(";", 2)[0].isBlank()) lblIdx++;
                if (lblIdx >= end) continue;
                String lblCore = out.get(lblIdx).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (!lblCore.startsWith(".") || !lblCore.endsWith(":")) continue;
                String loopLbl = lblCore.substring(0, lblCore.length() - 1);
                if (branchCounts.getOrDefault(loopLbl, 0) != 1) continue;
                int b0 = nextNonBlankInBlock(out, lblIdx);
                int b1 = b0 < 0 ? -1 : nextNonBlankInBlock(out, b0);
                int b2 = b1 < 0 ? -1 : nextNonBlankInBlock(out, b1);
                int b3 = b2 < 0 ? -1 : nextNonBlankInBlock(out, b2);
                int b4 = b3 < 0 ? -1 : nextNonBlankInBlock(out, b3);
                int b5 = b4 < 0 ? -1 : nextNonBlankInBlock(out, b4);
                int b6 = b5 < 0 ? -1 : nextNonBlankInBlock(out, b5);
                int b7 = b6 < 0 ? -1 : nextNonBlankInBlock(out, b6);
                int b8 = b7 < 0 ? -1 : nextNonBlankInBlock(out, b7);
                if (b8 < 0) continue;
                Instruction m0 = parsedAt(out, b0), m1 = parsedAt(out, b1), m2 = parsedAt(out, b2);
                Instruction m3 = parsedAt(out, b3), m4 = parsedAt(out, b4), m5 = parsedAt(out, b5);
                Instruction m6 = parsedAt(out, b6), m7 = parsedAt(out, b7), m8 = parsedAt(out, b8);
                if (!m0.equals(new Instruction("ld", "xwa", idxReg))
                        || !m1.op().equals("sla") || !m1.right().equals("xwa") || !m1.left().matches("[1-4]")
                        || !m2.op().equals("ld") || !m2.left().equals("xhl")
                        || !m3.equals(new Instruction("add", "xhl", "xwa"))
                        || !m4.op().matches("ld[bw]") || !m4.left().equals("(xhl+0)") || !m4.right().equals("0")
                        || !m5.op().equals("cp") || !m5.left().equals(idxReg)
                        || !m6.op().matches("jr|jrl") || !m6.left().matches("nc|uge") || m6.right().isEmpty()
                        || !m7.op().equals("inc") || !m7.right().equals(idxReg) || !m7.left().matches("[1-8]")
                        || !m8.op().matches("jr|jrl") || !m8.left().equals(loopLbl) || !m8.right().isEmpty()) continue;
                var baseOpt = AsmOptimizer.parseAsmImmediate(m2.right());
                var limOpt = AsmOptimizer.parseAsmImmediate(m5.right());
                if (baseOpt.isEmpty() || limOpt.isEmpty()) continue;
                int shift = Integer.parseInt(m1.left());
                int step = Integer.parseInt(m7.left());
                int ptrStep = step << shift;
                long base = baseOpt.getAsLong(), limit = limOpt.getAsLong();
                long ptrLimit = base + (limit << shift);
                if (ptrStep < 1 || ptrStep > 8 || base < 0 || limit < 0 || limit > 65535
                        || base + (65535L << shift) > 0xFFFFFFL || ptrLimit > 0xFFFFFFL) continue;
                int exitLine = findLabelInRange(out, start, end, m6.right());
                if (exitLine < 0) continue;
                var deadAtExit = new HashSet<String>(registerBytes(idxReg));
                deadAtExit.addAll(registerBytes("xwa"));
                deadAtExit.addAll(registerBytes("xhl"));
                if (!lanesDeadAfterInFunction(out, exitLine, deadAtExit)
                        || !AsmOptimizer.flagsDeadAfterInstruction(out.subList(start, end), exitLine - start)) continue;
                boolean isWord = m4.op().equals("ldw");
                String zeroReg = isWord ? "wa" : "a";
                String hexLimit = String.format("0%xh", ptrLimit);
                String rawBase = rawOperand(out.get(b2), 1);
                String preheader = emit(out.get(pInit), "sla " + shift + ", xwa") + "\n"
                    + emit(out.get(pInit), "ld xhl, " + rawBase) + "\n"
                    + emit(out.get(pInit), "add xhl, xwa") + "\n"
                    + emit(out.get(pInit), "ld " + zeroReg + ", 0");
                out.set(pInit, preheader);
                out.set(b0, emit(out.get(b0), "; strength-reduced loop address"));
                out.set(b1, emit(out.get(b1), "; strength-reduced loop address"));
                out.set(b2, emit(out.get(b2), "; strength-reduced loop address"));
                out.set(b3, emit(out.get(b3), "; strength-reduced loop address"));
                out.set(b4, emit(out.get(b4), "ld (xhl+0), " + zeroReg));
                out.set(b5, emit(out.get(b5), "cp xhl, " + hexLimit));
                out.set(b7, emit(out.get(b7), "inc " + ptrStep + ", xhl"));
                i = b8;
            }
        }
        var flat = new ArrayList<String>();
        for (String s : out) flat.addAll(Arrays.asList(s.split("\n", -1)));
        return flat;
    }

    /** Fold dead compare copies; reverse shuffled equality operands only when
     * both register results and all non-equality flags are dead on both edges. */
    static List<String> foldCompareRegisterCopies(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        boolean protectedFunction = false;
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_BEGIN)) protectedFunction = true;
            if (out.get(i).startsWith(AsmOptimizer.PROTECTED_END)) protectedFunction = false;
            if (protectedFunction) continue;
            Instruction save = parsedAt(out, i);
            if (!save.op().equals("ld") || !disjoint(save.left(), save.right())) continue;
            var positions = new ArrayList<Integer>();
            for (int at = i; at < out.size() && positions.size() < 4; at++)
                if (!parsedAt(out, at).op().isEmpty()) positions.add(at);
            if (positions.size() != 4) continue;
            Instruction load = parsedAt(out, positions.get(1));
            Instruction compare = parsedAt(out, positions.get(2));
            Instruction branch = parsedAt(out, positions.get(3));
            String left = save.right(), temporary = save.left(), source = load.right();
            Set<String> changed = new HashSet<>(registerBytes(left));
            changed.addAll(registerBytes(temporary));
            if (!load.op().equals("ld") || !load.left().equals(left)
                    || registerBytes(source).size() != registerBytes(left).size()
                    || !Collections.disjoint(changed, registerBytes(source))
                    || !compare.equals(new Instruction("cp", left, temporary))
                    || !branch.op().matches("jr|jrl|jp") || !branch.left().matches("z|nz")
                    || branch.right().isEmpty()
                    || !lanesDeadAfterInFunction(out, positions.get(2), changed)
                    || unencodableRegisterForm("\tld " + temporary + ", " + source)) continue;
            int first = i;
            while (first >= 0 && !out.get(first).split(";", 2)[0].strip().matches("_[\\w.$]+:")) first--;
            if (first < 0) continue;
            int end = positions.get(3) + 1;
            while (end < out.size() && !out.get(end).split(";", 2)[0].strip().matches("_[\\w.$]+:")) end++;
            if (!AsmOptimizer.flagsDeadOnBranchSuccessors(out.subList(first, end),
                    positions.get(3) - first, branch.right())) continue;
            out.set(i, emit(out.get(i), "ld " + temporary + ", " + source));
            out.set(positions.get(1), emit(out.get(positions.get(1)), "; removed equality comparison shuffle"));
        }
        for (int i = out.size() - 1; i >= 0; i--) {
            var load = parsedAt(out, i);
            int j = i + 1;
            while (j < out.size() && parsedAt(out, j).op().isEmpty()) j++;
            if (j == out.size()) continue;
            var compare = parsedAt(out, j);
            var lanes = registerBytes(load.left());
            if (!load.op().equals("ld") || lanes.isEmpty()
                    || width(load.right()) == 0
                    || registerBytes(load.right()).size() != lanes.size()
                    || !Collections.disjoint(lanes, registerBytes(load.right()))
                    || !compare.op().equals("cp") || !compare.left().equals(load.left())
                    || !Collections.disjoint(lanes, operandBytes(compare.right()))
                    || !lanesDeadAfterInFunction(out, j, lanes)
                    || unencodableRegisterForm("\tcp " + load.right() + ", " + compare.right())) continue;
            out.set(j, emit(out.get(j), "cp " + load.right() + ", " + compare.right()));
            out.set(i, emit(out.get(i), "; removed comparison register copy"));
        }
        return out;
    }

    /** Fold direct right-operand compare copies (LD T,S ; CP D,T -> CP D,S) and
     * swapped-operand compares across all condition codes (LD T,L ; LD L,S ; CP L,T ;
     * JR/JRL/JP/SCC cc -> CP L,S ; reversed cc) when L, T and post-consumer flags are dead. */
    static List<String> foldDirectAndSwappedCompares(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        // 1) Swapped-operand compares with condition reversal.
        for (int i = 0; i < out.size(); i++) {
            Instruction save = parsedAt(out, i);
            if (!save.op().equals("ld") || !disjoint(save.left(), save.right())
                    || !ordinaryMemoryRegister(save.right())) continue;
            int p1 = nextNonBlankInBlock(out, i);
            int p2 = p1 < 0 ? -1 : nextNonBlankInBlock(out, p1);
            int p3 = p2 < 0 ? -1 : nextNonBlankInBlock(out, p2);
            if (p3 < 0) continue;
            Instruction load = parsedAt(out, p1);
            Instruction compare = parsedAt(out, p2);
            Instruction consumer = parsedAt(out, p3);
            String left = save.right(), temporary = save.left(), source = load.right();
            int bits = width(left);
            boolean validDirectSource = (ordinaryMemoryRegister(source) && width(source) == bits)
                || bankRegisterOfWidth(source, bits)
                || upperLaneRegisterOfWidth(source, bits)
                || directMemoryOperand(source);
            if (!load.op().equals("ld") || !load.left().equals(left) || !validDirectSource
                    || !Collections.disjoint(operandBytes(source), registerBytes(temporary))
                    || !compare.equals(new Instruction("cp", left, temporary))) continue;
            Set<String> changed = new HashSet<>(registerBytes(left));
            changed.addAll(registerBytes(temporary));
            if (!lanesDeadAfterInFunction(out, p2, changed)) continue;
            String swapped = swapCompareCondition(consumer.left());
            boolean isBranch = swapped != null && consumer.op().matches("jr|jrl|jp") && !consumer.right().isEmpty();
            boolean isScc = swapped != null && consumer.op().equals("scc") && !consumer.right().isEmpty();
            int first = functionStart(out, i), end = functionEnd(out, p3);
            boolean flagsDead = false;
            if ((isBranch || isScc) && first >= 0) {
                flagsDead = isBranch
                    ? AsmOptimizer.flagsDeadOnBranchSuccessors(out.subList(first, end), p3 - first, consumer.right())
                    : AsmOptimizer.flagsDeadAfterInstruction(out.subList(first, end), p3 - first);
            }
            String rawSrc = rawOperand(out.get(p1), 1);
            if ((isBranch || isScc) && flagsDead) {
                String rawDst = rawOperand(out.get(p3), 1);
                out.set(p2, emit(out.get(p2), "cp " + left + ", " + rawSrc));
                out.set(p3, emit(out.get(p3), consumer.op() + " " + swapped + ", " + rawDst));
                out.set(p1, emit(out.get(p1), "; removed comparison shuffle load"));
                out.set(i, emit(out.get(i), "; removed comparison shuffle save"));
            } else if (ordinaryMemoryRegister(temporary)) {
                // Flag-exact fallback: `ld tmp, left ; ld left, src ; cp left, tmp` -> `ld tmp, src ; cp tmp, left`.
                out.set(p1, emit(out.get(p1), "ld " + temporary + ", " + rawSrc));
                out.set(p2, emit(out.get(p2), "cp " + temporary + ", " + left));
                out.set(i, emit(out.get(i), "; removed comparison shuffle save"));
            }
        }
        // 2) Dead right-operand copy into CP: LD T,S ; CP D,T -> CP D,S (exact flags).
        for (int i = out.size() - 1; i >= 0; i--) {
            var load = parsedAt(out, i);
            int j = nextNonBlankInBlock(out, i);
            if (j < 0) continue;
            var compare = parsedAt(out, j);
            var lanes = registerBytes(load.left());
            int bits = width(compare.left());
            boolean validSource = (ordinaryMemoryRegister(load.right()) && width(load.right()) == bits)
                || bankRegisterOfWidth(load.right(), bits)
                || upperLaneRegisterOfWidth(load.right(), bits)
                || directMemoryOperand(load.right());
            if (!load.op().equals("ld") || lanes.isEmpty() || !ordinaryMemoryRegister(compare.left())
                    || width(load.left()) != bits || !validSource
                    || !compare.op().equals("cp") || !compare.right().equals(load.left())
                    || !Collections.disjoint(lanes, registerBytes(compare.left()))
                    || !lanesDeadAfterInFunction(out, j, lanes)) continue;
            out.set(j, emit(out.get(j), "cp " + compare.left() + ", " + rawOperand(out.get(i), 1)));
            removeInstruction(out, i);
        }
        // 3) Separated right-operand copy: LD T,S ; <no T use, no S write> ; CP D,T -> CP D,S.
        boolean separated = Boolean.parseBoolean(System.getProperty("ngpc.separatedCompareOperands", "true"));
        for (int j = separated ? out.size() - 1 : -1; j >= 0; j--) {
            var compare = parsedAt(out, j);
            if (!compare.op().equals("cp") || !ordinaryMemoryRegister(compare.left())
                    || width(compare.right()) == 0 || compare.right().matches("i[xyz][hl]")) continue;
            var lanes = registerBytes(compare.right());
            if (!Collections.disjoint(lanes, registerBytes(compare.left()))) continue;
            int bits = width(compare.left());
            int k = j - 1, between = 0;
            boolean blocked = false;
            var crossed = new ArrayList<Instruction>();
            for (; k >= 0; k--) {
                String core = coreLower(out.get(k));
                if (core.isEmpty()) continue;
                var n = parseCore(core);
                if (n.op().equals("ld") && n.left().equals(compare.right())) break;
                if (!dataflowInstruction(n, core) || n.op().matches("pushw?|pop|mul|muls|div|divs")
                        || !Collections.disjoint(operandBytes(core), lanes) || ++between > 4) { blocked = true; break; }
                crossed.add(n);
            }
            if (blocked || k < 0 || between == 0) continue;
            var load = parsedAt(out, k);
            String source = load.right();
            boolean memory = stackMemory(source);
            boolean validSource = (ordinaryMemoryRegister(source) && width(source) == bits)
                || bankRegisterOfWidth(source, bits) || memory;
            if (!validSource || !lanesDeadAfterInFunction(out, j, lanes)) continue;
            var sourceBytes = operandBytes(source);
            for (var n : crossed) {
                String dest = n.op().matches("inc|dec|sla|srl|sra|scc") ? n.right() : n.left();
                if (dest.startsWith("(") && !n.op().matches("cp|bit")) { blocked = true; break; }
                if (n.left().equals("xsp") || n.right().equals("xsp")) { blocked = true; break; }
                if (!n.op().matches("cp|bit|nop") && !Collections.disjoint(operandBytes(dest), sourceBytes)) { blocked = true; break; }
            }
            if (blocked) continue;
            out.set(j, emit(out.get(j), "cp " + compare.left() + ", " + rawOperand(out.get(k), 1)));
            removeInstruction(out, k);
        }
        // 4) Loaded left operand: LD L,M ; CP L,T ; JR cc -> CP T,M ; JR reversed(cc).
        for (int i = 0; separated && i < out.size(); i++) {
            var load = parsedAt(out, i);
            if (!load.op().equals("ld") || !ordinaryMemoryRegister(load.left()) || !stackMemory(load.right())) continue;
            int p2 = nextNonBlankInBlock(out, i);
            int p3 = p2 < 0 ? -1 : nextNonBlankInBlock(out, p2);
            if (p3 < 0) continue;
            var compare = parsedAt(out, p2);
            var consumer = parsedAt(out, p3);
            String left = load.left(), right = compare.right();
            if (!compare.op().equals("cp") || !compare.left().equals(left)
                    || !ordinaryMemoryRegister(right) || width(right) != width(left)
                    || !Collections.disjoint(registerBytes(left), registerBytes(right))) continue;
            String swapped = swapCompareCondition(consumer.left());
            if (swapped == null || !consumer.op().matches("jr|jrl|jp") || consumer.right().isEmpty()) continue;
            if (!lanesDeadAfterInFunction(out, p2, registerBytes(left))) continue;
            int first = functionStart(out, i), end = functionEnd(out, p3);
            if (first < 0 || !AsmOptimizer.flagsDeadOnBranchSuccessors(out.subList(first, end), p3 - first, consumer.right())) continue;
            String rawDst = rawOperand(out.get(p3), 1);
            out.set(p2, emit(out.get(p2), "cp " + right + ", " + rawOperand(out.get(i), 1)));
            out.set(p3, emit(out.get(p3), consumer.op() + " " + swapped + ", " + rawDst));
            removeInstruction(out, i);
        }
        return out;
    }

    /** Fold a dead byte/word/long load from memory or bank register directly into
     * an immediate CP (exact flags) or a Z/NZ-tested OR R,R (flags dead after consumer). */
    /** Forward an ordinary bank-0 register still holding the value just stored to
     *  (or loaded from) a stack slot `(xsp+N)` directly into following `cpb`/`cpw`,
     *  ALU `op r2, (xsp+N)`, or reload `ld r2, (xsp+N)` instructions while both the
     *  register and stack bytes remain unmodified. Preserves exact flags and values. */
    static List<String> forwardAvailableStackStores(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        var drop = new HashSet<Integer>();
        for (int start = 0; start < out.size(); start++) {
            if (!parsedAt(out, start).op().matches("_[\\w.$]+:")) continue;
            int end = start + 1;
            while (end < out.size() && !parsedAt(out, end).op().matches("_[\\w.$]+:")
                    && !parsedAt(out, end).op().equals("end")) end++;
            if (out.subList(Math.max(0, start - 3), end).stream()
                    .anyMatch(s -> s.startsWith(AsmOptimizer.PROTECTED_BEGIN) || s.startsWith(AsmOptimizer.PROTECTED_END)))
                continue;
            boolean stable = true;
            Map<String, Integer> labelLine = new HashMap<>();
            Set<String> dupLabels = new HashSet<>();
            Map<String, Integer> jumpCount = new HashMap<>();
            Map<String, Boolean> hasFallthrough = new HashMap<>();
            Instruction prevNonEmpty = EMPTY_INST;
            for (int k = start + 1; k < end; k++) {
                String c = coreLower(out.get(k));
                if (hasUnstableBankOp(c)) { stable = false; break; }
                if (c.isEmpty()) continue;
                Instruction nk = parseCore(c);
                if (c.endsWith(":")) {
                    String lbl = c.substring(0, c.length() - 1);
                    if (labelLine.put(lbl, k) != null) dupLabels.add(lbl);
                    boolean ft = !(prevNonEmpty.op().matches("jr|jrl|jp") && prevNonEmpty.right().isEmpty())
                        && !prevNonEmpty.op().matches("ret|reti|retd");
                    hasFallthrough.put(lbl, ft);
                } else if (nk.op().matches("jr|jrl|jp|djnz")) {
                    String tgt = nk.right().isEmpty() ? nk.left() : nk.right();
                    jumpCount.merge(tgt, 1, Integer::sum);
                }
                prevNonEmpty = nk;
            }
            if (!stable) continue;

            for (int i = start + 1; i < end; i++) {
                if (drop.contains(i)) continue;
                Instruction seed = parsedAt(out, i);
                if (!seed.op().equals("ld")) continue;
                String mem, reg;
                if (stackMemory(seed.left()) && ordinaryMemoryRegister(seed.right())) {
                    mem = seed.left(); reg = seed.right();
                } else if (stackMemory(seed.right()) && ordinaryMemoryRegister(seed.left())) {
                    mem = seed.right(); reg = seed.left();
                } else continue;
                int regBits = width(reg);
                if (regBits == 0) continue;
                int regBytes = regBits / 8;
                int off = Integer.parseInt(mem.substring(5, mem.length() - 1));
                Set<String> regLanes = registerBytes(reg);

                ArrayDeque<Integer> work = new ArrayDeque<>();
                Set<Integer> visited = new HashSet<>();
                work.add(i + 1);
                while (!work.isEmpty()) {
                  for (int j = work.removeFirst(); j < end; j++) {
                    if (!visited.add(j)) break;
                    if (drop.contains(j)) continue;
                    String core = coreLower(out.get(j));
                    if (core.isEmpty()) continue;
                    Instruction n = parseCore(core);
                    String op = n.op();
                    if ((op.equals("jr") || op.equals("jrl")) && PATTERN_COND_JR.matcher(core).matches()) {
                        String tgt = n.right();
                        Integer tLine = labelLine.get(tgt);
                        if (tLine != null && !dupLabels.contains(tgt)
                                && jumpCount.getOrDefault(tgt, 0) == 1 && !hasFallthrough.getOrDefault(tgt, true)) {
                            work.add(tLine + 1);
                        }
                        continue;
                    }
                    if ((op.equals("jr") || op.equals("jrl")) && n.right().isEmpty()) {
                        String tgt = n.left();
                        Integer tLine = labelLine.get(tgt);
                        if (tLine != null && !dupLabels.contains(tgt)
                                && jumpCount.getOrDefault(tgt, 0) == 1 && !hasFallthrough.getOrDefault(tgt, true)) {
                            work.add(tLine + 1);
                        }
                        break;
                    }
                    // 1) cpb/cpw (xsp+N), imm -> cp reg, imm
                    if (((regBits == 8 && op.equals("cpb")) || (regBits == 16 && op.equals("cpw")))
                            && n.left().equals(mem) && AsmOptimizer.parseAsmImmediate(n.right()).isPresent()) {
                        out.set(j, emit(out.get(j), "cp " + reg + ", " + rawOperand(out.get(j), 1)));
                        continue;
                    }
                    if (!dataflowInstruction(memoryImmediateEffect(n), core)
                            || op.matches("pushw?|pop|mul|muls|div|divs")
                            || n.left().equals("xsp") || n.right().equals("xsp")) break;
                    // 2) ALU / CP r2, (xsp+N) -> op r2, reg
                    if (op.matches("cp|add|sub|and|or|xor") && n.right().equals(mem)
                            && ordinaryMemoryRegister(n.left()) && width(n.left()) == regBits) {
                        out.set(j, emit(out.get(j), op + " " + n.left() + ", " + reg));
                        if (!op.equals("cp") && !Collections.disjoint(operandBytes(n.left()), regLanes)) break;
                        continue;
                    }
                    // 3) Reload ld r2, (xsp+N) -> remove if r2==reg, else ld r2, reg
                    if (op.equals("ld") && n.right().equals(mem)
                            && ordinaryMemoryRegister(n.left()) && width(n.left()) == regBits) {
                        if (n.left().equals(reg)) {
                            drop.add(j);
                            continue;
                        }
                        out.set(j, emit(out.get(j), "ld " + n.left() + ", " + reg));
                        if (!Collections.disjoint(operandBytes(n.left()), regLanes)) break;
                        continue;
                    }

                    // Alias/clobber barriers
                    if (op.matches("cp|cpb|cpw|bit|nop")) continue;
                    if (op.matches("or|and") && n.left().equals(n.right())) continue;
                    if (op.matches("inc|dec|sla|srl|sra|scc")) {
                        if (n.right().startsWith("(")) break;
                        if (!Collections.disjoint(operandBytes(n.right()), regLanes)) break;
                        continue;
                    }
                    if (n.left().startsWith("(")) {
                        if (!op.matches("ld|ldb|ldw")) break;
                        if (stackMemory(n.left())) {
                            int pos = Integer.parseInt(n.left().substring(5, n.left().length() - 1));
                            int w = stackAccessWidth(n);
                            if (w == 0 || (pos < off + regBytes && pos + w > off)) break;
                        } else if (!nonFrameAbsolute(n.left())) {
                            break;
                        }
                        continue;
                    }
                    if (!Collections.disjoint(operandBytes(n.left()), regLanes)) break;
                  }
                }
            }
            // Second pass: hoist `cpb/cpw (xsp+N), imm` across 1..4 strictly flag-neutral
            // instructions (`ld`/`lda`/`extz`/`exts`/`nop`) that overwrite `reg` right after
            // `ld (xsp+N), reg`, rewriting it to `cp reg, imm` immediately after the store.
            // Because the intervening instructions neither read nor modify flags, flags at
            // `j+1` are bit-identical, and `eliminateDeadPrivateStackStores` can then drop
            // the stack store altogether when `(xsp+N)` has no other reads.
            for (int i = end - 1; i > start; i--) {
                if (drop.contains(i)) continue;
                Instruction seed = parsedAt(out, i);
                if (!seed.op().equals("ld") || !stackMemory(seed.left()) || !ordinaryMemoryRegister(seed.right())) continue;
                String mem = seed.left(), reg = seed.right();
                int regBits = width(reg);
                if (regBits != 8 && regBits != 16) continue;
                int regBytes = regBits / 8;
                int off = Integer.parseInt(mem.substring(5, mem.length() - 1));
                int cpIdx = -1;
                int neutralCount = 0;
                for (int j = i + 1; j < end && neutralCount < 5; j++) {
                    if (drop.contains(j)) continue;
                    String core = coreLower(out.get(j));
                    if (core.isEmpty()) continue;
                    Instruction n = parseCore(core);
                    String op = n.op();
                    if (((regBits == 8 && op.equals("cpb")) || (regBits == 16 && op.equals("cpw")))
                            && n.left().equals(mem) && AsmOptimizer.parseAsmImmediate(n.right()).isPresent()) {
                        cpIdx = j;
                        break;
                    }
                    if (!op.matches("ld|lda|extz|exts|nop")
                            || !dataflowInstruction(n, core)
                            || n.left().equals("xsp") || n.right().equals("xsp")) break;
                    if (n.left().startsWith("(")) {
                        if (stackMemory(n.left())) {
                            int pos = Integer.parseInt(n.left().substring(5, n.left().length() - 1));
                            int w = stackAccessWidth(n);
                            if (w == 0 || (pos < off + regBytes && pos + w > off)) break;
                        } else if (!nonFrameAbsolute(n.left())) {
                            break;
                        }
                    }
                    neutralCount++;
                }
                if (cpIdx > i && neutralCount > 0) {
                    String cpLine = emit(out.get(cpIdx), "cp " + reg + ", " + rawOperand(out.get(cpIdx), 1));
                    // Shift lines (i+1 .. cpIdx-1) down by 1 and place `cp reg, imm` at i+1.
                    // Because we iterate `i` downward and `drop` only holds indices > i in pass 1,
                    // update any drop indices inside (i+1 .. cpIdx-1) if needed.
                    final int fi = i, fcp = cpIdx;
                    if (drop.stream().noneMatch(d -> d > fi && d <= fcp)) {
                        for (int k = cpIdx; k > i + 1; k--) out.set(k, out.get(k - 1));
                        out.set(i + 1, cpLine);
                    }
                }
            }
        }
        for (int at = out.size() - 1; at >= 0; at--) if (drop.contains(at)) removeInstruction(out, at);
        return out;
    }

    static List<String> foldLoadIntoImmediateCompare(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = out.size() - 1; i >= 0; i--) {
            Instruction load = parsedAt(out, i);
            if (!load.op().equals("ld")) continue;
            String reg = load.left(), src = load.right();
            int bits = reg.equals("a") ? 8 : reg.equals("wa") ? 16 : reg.equals("xwa") ? 32 : 0;
            if (bits == 0) continue;
            boolean memSrc = bits <= 16 && directMemoryOperand(src);
            // Q lanes are extended-register operands exactly like banked homes: CP R,# applies to both.
            boolean bankSrc = bankRegisterOfWidth(src, bits) || upperLaneRegisterOfWidth(src, bits);
            if (!memSrc && !bankSrc) continue;
            int j = nextNonBlankInBlock(out, i);
            if (j < 0) continue;
            Instruction test = parsedAt(out, j);
            if (test.op().equals("cp") && test.left().equals(reg)) {
                var immOpt = AsmOptimizer.parseAsmImmediate(test.right());
                if (immOpt.isEmpty()) continue;
                long imm = immOpt.getAsLong();
                if (bits == 8 && (imm < -128 || imm > 255)) continue;
                if (bits == 16 && (imm < -32768 || imm > 65535)) continue;
                if (!lanesDeadAfterInFunction(out, j, registerBytes(reg))) continue;
                String rawSrc = rawOperand(out.get(i), 1);
                String op = memSrc ? (bits == 8 ? "cpb" : "cpw") : "cp";
                out.set(j, emit(out.get(j), op + " " + rawSrc + ", " + rawOperand(out.get(j), 1)));
                removeInstruction(out, i);
            } else if (test.op().equals("or") && test.left().equals(reg) && test.right().equals(reg)) {
                int k = nextNonBlankInBlock(out, j);
                if (k < 0) continue;
                Instruction consumer = parsedAt(out, k);
                boolean isBranch = (consumer.op().equals("jr") || consumer.op().equals("jrl") || consumer.op().equals("jp"))
                    && (consumer.left().equals("z") || consumer.left().equals("nz")) && !consumer.right().isEmpty();
                boolean isScc = consumer.op().equals("scc")
                    && (consumer.left().equals("z") || consumer.left().equals("nz")) && !consumer.right().isEmpty();
                if (!isBranch && !isScc) continue;
                if (!lanesDeadAfterInFunction(out, j, registerBytes(reg))) continue;
                int first = functionStart(out, i), end = functionEnd(out, k);
                if (first < 0) continue;
                boolean flagsDead = isBranch
                    ? AsmOptimizer.flagsDeadOnBranchSuccessors(out.subList(first, end), k - first, consumer.right())
                    : AsmOptimizer.flagsDeadAfterInstruction(out.subList(first, end), k - first);
                if (!flagsDead) continue;
                String rawSrc = rawOperand(out.get(i), 1);
                String op = memSrc ? (bits == 8 ? "cpb" : "cpw") : "cp";
                out.set(j, emit(out.get(j), op + " " + rawSrc + ", 0"));
                removeInstruction(out, i);
            }
        }
        return out;
    }

    /** Compare the old index before the flag-neutral wide increment. Unlike
     * adjusting the bound, this preserves the last iteration even at wrap. */
    static List<String> foldOldIndexCopyBackedges(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)
                || !Boolean.parseBoolean(System.getProperty("ngpc.oldIndexBackedges", "false"))) return out;
        Map<String, String> inverse = Map.of("c", "NC", "nc", "C", "z", "NZ", "nz", "Z");
        for (int i = out.size() - 1; i >= 0; i--) {
            List<Integer> p = new ArrayList<>();
            for (int j = i; j < out.size() && p.size() < 10; j++)
                if (!parsedAt(out, j).op().isEmpty()) p.add(j);
            if (p.size() != 10) continue;
            List<Instruction> n = p.stream().map(j -> parsedAt(out, j)).toList();
            String scratch = n.get(0).left(), counter = n.get(0).right(), temp = n.get(2).left();
            if (!n.get(0).op().equals("ld") || width(scratch) != 32
                    || registerBytes(counter).size() != 4 || registerBytes(temp).size() != 4
                    || !Collections.disjoint(registerBytes(scratch), registerBytes(counter))
                    || !Collections.disjoint(registerBytes(scratch), registerBytes(temp))
                    || !Collections.disjoint(registerBytes(counter), registerBytes(temp))
                    || !n.get(1).op().matches("inc|dec") || !n.get(1).right().equals(scratch)
                    || !n.get(1).left().matches("[1-8]")
                    || !n.get(2).equals(new Instruction("ld", temp, scratch))
                    || !n.get(3).equals(n.get(0)) || !n.get(4).op().equals("cp")
                    || !n.get(4).left().equals(scratch)
                    || AsmOptimizer.parseAsmImmediate(n.get(4).right()).isEmpty()
                    || !n.get(5).op().matches("jr|jrl") || !inverse.containsKey(n.get(5).left())
                    || !n.get(6).equals(new Instruction("ld", scratch, temp))
                    || !n.get(7).equals(new Instruction("ld", counter, scratch))
                    || !n.get(8).op().matches("jr|jrl") || !n.get(8).right().isEmpty()
                    || !n.get(8).left().startsWith(".")
                    || !n.get(9).op().equals(n.get(5).right() + ":")) continue;
            int exit = p.get(9);
            if (!lanesDeadAfterInFunction(out, exit - 1, registerBytes(counter))
                    || !lanesDeadAfterInFunction(out, exit - 1, registerBytes(scratch))
                    || !lanesDeadAfterInFunction(out, exit - 1, registerBytes(temp))
                    || !lanesDeadAfterInFunction(out, p.get(7), registerBytes(temp))) continue;
            out.set(p.get(1), emit(out.get(p.get(1)), "cp " + scratch + ", " + n.get(4).right()));
            out.set(p.get(2), emit(out.get(p.get(2)), n.get(1).op() + " " + n.get(1).left() + ", " + scratch));
            out.set(p.get(3), emit(out.get(p.get(3)), "ld " + counter + ", " + scratch));
            String originalTarget = out.get(p.get(8)).split(";", 2)[0].strip().replaceFirst("^\\S+\\s+", "");
            out.set(p.get(4), emit(out.get(p.get(4)), n.get(8).op() + " "
                + inverse.get(n.get(5).left()) + ", " + originalTarget));
            for (int k = 8; k >= 5; k--) removeInstruction(out, p.get(k));
        }
        return out;
    }

    private static boolean savedBytesUnused(List<String> lines, List<Integer> positions,
            List<Instruction> code, int first, int end, Set<String> bytes) {
        for (int i = first; i < end; i++) {
            Instruction n = code.get(i);
            String core = lines.get(positions.get(i)).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (n.op().endsWith(":")) continue;
            if (n.op().equals("call") || n.op().equals("calr")) {
                if (!calleePreservesBytes(lines, n.left(), bytes, new HashSet<>())) return false;
            } else if (!n.op().matches("jr|jrl|jp")
                    && (!dataflowInstruction(memoryImmediateEffect(n), core) || !Collections.disjoint(operandBytes(core), bytes))) return false;
        }
        return true;
    }

    private static final int FL_C = 1, FL_N = 2, FL_V = 4, FL_H = 8, FL_Z = 16, FL_S = 32, FL_ALL = 63;

    private static int condFlagReads(String cc) {
        return switch (cc) {
            case "z", "nz", "eq", "ne" -> FL_Z;
            case "c", "nc", "ult", "uge" -> FL_C;
            case "m", "mi", "p", "pl" -> FL_S;
            case "ov", "nov", "pe", "po" -> FL_V;
            case "ule", "ugt" -> FL_C | FL_Z;
            case "lt", "ge" -> FL_S | FL_V;
            case "le", "gt" -> FL_S | FL_V | FL_Z;
            case "t", "f" -> 0;
            default -> FL_ALL;
        };
    }

    private static boolean returnFlagsDeadAtCallers(List<String> lines, String function) {
        return returnFlagsDeadAtCallers(lines, function, false);
    }

    static boolean returnFlagsDeadAtCallers(List<String> lines, String function, boolean followCalls) {
        return returnFlagsDeadAtCallers(lines, function, followCalls, false, new HashSet<>(), FL_ALL);
    }

    static boolean returnFlagsDeadAtCallers(List<String> lines, String function, boolean followCalls, boolean allowImmShifts) {
        return returnFlagsDeadAtCallers(lines, function, followCalls, allowImmShifts, new HashSet<>(), FL_ALL);
    }

    private static boolean returnFlagsDeadAtCallers(List<String> lines, String function,
            boolean followCalls, boolean allowImmShifts, Set<String> visitingCallers, int liveMask) {
        if (isPartialModule(lines)) return false;
        String funcLower = function.toLowerCase(Locale.ROOT);
        if (visitingCallers.size() >= 8 || !visitingCallers.add(funcLower)) return false;
        try {
            String funcLabel = funcLower + ":";
            if (lines instanceof TrackedLines tl && isGlobalName(funcLower)) {
                ModuleCache cache = tl.cache();
                boolean called = false;
                for (int i : cache.refsToGlobal(funcLower)) {
                    String core = coreLower(lines.get(i));
                    if (core.equals(funcLabel)) continue;
                    Instruction n = parseCore(core);
                    if (n.op().matches("jp|jr|jrl") && n.right().isEmpty() && n.left().equals(funcLower)) {
                        int fi = cache.funcIndexOf(i);
                        if (fi < 0) return false;
                        String enc = coreLower(lines.get(cache.funcStarts[fi]));
                        if (!enc.endsWith(":") || !returnFlagsDeadAtCallers(lines, enc.substring(0, enc.length() - 1), followCalls, allowImmShifts, visitingCallers, liveMask))
                            return false;
                        called = true;
                        continue;
                    }
                    if (!(n.op().equals("call") || n.op().equals("calr")) || !n.left().equals(funcLower)
                            || !(flagsDeadAlongSuccessors(lines, i)
                                || followCalls && flagsSurviving(lines, i + 1, liveMask, new HashSet<>(), visitingCallers, allowImmShifts) == 0)) return false;
                    called = true;
                }
                return called;
            }
            Pattern reference = Pattern.compile("(?<![\\w.$])" + Pattern.quote(function) + "(?![\\w.$])", Pattern.CASE_INSENSITIVE);
            boolean called = false;
            for (int i = 0; i < lines.size(); i++) {
                String core = coreLower(lines.get(i));
                if (!core.contains(funcLower) || core.equals(funcLabel) || !reference.matcher(core).find()) continue;
                Instruction n = parseCore(core);
                if (n.op().matches("jp|jr|jrl") && n.right().isEmpty() && n.left().equals(funcLower)) {
                    int fStart = i;
                    while (fStart >= 0 && !isGlobalLabelRaw(lines.get(fStart))) fStart--;
                    if (fStart < 0) return false;
                    String enc = coreLower(lines.get(fStart));
                    if (!enc.endsWith(":") || !returnFlagsDeadAtCallers(lines, enc.substring(0, enc.length() - 1), followCalls, allowImmShifts, visitingCallers, liveMask))
                        return false;
                    called = true;
                    continue;
                }
                if (!(n.op().equals("call") || n.op().equals("calr")) || !n.left().equals(funcLower)
                        || !(flagsDeadAlongSuccessors(lines, i)
                            || followCalls && flagsSurviving(lines, i + 1, liveMask, new HashSet<>(), visitingCallers, allowImmShifts) == 0)) return false;
                called = true;
            }
            return called;
        } finally {
            visitingCallers.remove(funcLower);
        }
    }

    /** Save-removal-only status proof. A known direct callee must overwrite
     * incoming arithmetic flags before any read, on every traversed path.
     * Unknown/recursive calls, status/bank operations, alternate entries and
     * unresolved branches are not summaries. */
    static boolean saveFlagsKilledBeforeRead(List<String> lines, int first, Set<String> visiting) {
        return flagsSurviving(lines, first, FL_ALL, visiting, null, false) == 0;
    }

    /** Whole-module flag-kill proof following both direct callees and direct callers on RET. */
    static boolean saveFlagsKilledBeforeReadFull(List<String> lines, int first) {
        return flagsSurviving(lines, first, FL_ALL, new HashSet<>(), new HashSet<>(), true) == 0;
    }

    /**
     * Exact 6-bit per-flag CFG liveness analysis starting at {@code first} with {@code liveInit}.
     * Returns {@code -1} if any live flag may be read (or an unknown/unresolvable op is hit),
     * {@code 0} if all live flags are killed before any read on every path, or the bitmask of
     * incoming flags that may survive to {@code ret} when summarizing a callee ({@code visitingCallers == null}).
     */
    private static int flagsSurviving(List<String> lines, int first, int liveInit,
            Set<String> visiting, Set<String> visitingCallers, boolean allowImmShifts) {
        if (liveInit == 0) return 0;
        int begin = first - 1;
        while (begin >= 0 && !parsedAt(lines, begin).op().matches("_[\\w.$]+:")) begin--;
        if (begin < 0) return -1;
        int end = begin + 1;
        while (end < lines.size() && !parsedAt(lines, end).op().matches("_[\\w.$]+:")
                && !lines.get(end).startsWith(AsmOptimizer.PROTECTED_END)
                && !parsedAt(lines, end).op().equals("end")) end++;
        Map<String, Integer> labels = new HashMap<>();
        for (int i = begin + 1; i < end; i++) if (parsedAt(lines, i).op().endsWith(":"))
            if (labels.put(parsedAt(lines, i).op().replaceFirst(":$", ""), i) != null) return -1;
        String enclosing = parsedAt(lines, begin).op().replaceFirst(":$", "");
        ArrayDeque<int[]> work = new ArrayDeque<>();
        Set<Integer> seen = new HashSet<>();
        work.add(new int[]{first, liveInit});
        int survivedAtRet = 0;
        while (!work.isEmpty()) {
            int[] state = work.removeFirst();
            int i = state[0], live = state[1];
            if (live == 0) continue;
            if (i >= end || seen.size() > 2000) return -1;
            if (!seen.add((i << 6) | live)) continue;
            String core = lines.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            Instruction n = parsedAt(lines, i);
            if (n.op().indexOf('\t') >= 0) {
                core = core.replace('\t', ' ').replaceAll(" {2,}", " ");
                n = parseCore(core);
            }
            if (core.isEmpty() || (core.endsWith(":") && !isGlobalLabelRaw(lines.get(i)))) {
                work.add(new int[]{i + 1, live});
                continue;
            }
            if (n.op().equals("reti") || isUnreachableTrap(n)) continue;
            if (n.op().equals("ldc") && !core.contains("sr")) {
                work.add(new int[]{i + 1, live});
                continue;
            }
            if ((n.op().equals("call") || n.op().equals("calr")) && n.right().isEmpty()) {
                String target = n.left();
                if (!target.matches("_[\\w.$]+") || visiting.size() >= 32 || !visiting.add(target)) return -1;
                int entry = -1;
                if (lines instanceof TrackedLines tl) {
                    int cfi = tl.cache().findCalleeFuncIndex(target);
                    if (cfi >= 0) entry = tl.cache().funcStarts[cfi];
                } else {
                    for (int j = 0; j < lines.size(); j++) if (parsedAt(lines, j).op().equals(target + ":")) {
                        if (entry >= 0) { entry = -1; break; }
                        entry = j;
                    }
                }
                int rem = entry >= 0 ? flagsSurviving(lines, entry + 1, live, visiting, null, allowImmShifts) : -1;
                visiting.remove(target);
                if (rem < 0) return -1;
                if (rem > 0) {
                    if (!allowImmShifts) return -1;
                    work.add(new int[]{i + 1, rem});
                }
                continue;
            }
            if (n.op().matches("jr|jrl|jp")) {
                if (n.right().isEmpty()) {
                    Integer target = labels.get(n.left());
                    if (target != null) {
                        work.add(new int[]{target, live});
                        continue;
                    }
                    if (n.op().equals("jp") && isGlobalName(n.left())) {
                        String tail = n.left();
                        if (visiting.size() >= 32 || !visiting.add(tail)) return -1;
                        int entry = -1;
                        if (lines instanceof TrackedLines tl) {
                            int cfi = tl.cache().findCalleeFuncIndex(tail);
                            if (cfi >= 0) entry = tl.cache().funcStarts[cfi];
                        } else {
                            for (int j = 0; j < lines.size(); j++) if (parsedAt(lines, j).op().equals(tail + ":")) {
                                if (entry >= 0) { entry = -1; break; }
                                entry = j;
                            }
                        }
                        int rem = entry >= 0 ? flagsSurviving(lines, entry + 1, live, visiting, null, allowImmShifts) : -1;
                        visiting.remove(tail);
                        if (rem < 0) return -1;
                        if (rem > 0) {
                            if (visitingCallers == null) survivedAtRet |= rem;
                            else if (!visiting.isEmpty() || !isGlobalName(enclosing)
                                    || !returnFlagsDeadAtCallers(lines, enclosing, true, allowImmShifts, visitingCallers, rem)) return -1;
                        }
                        continue;
                    }
                    return -1;
                }
                if (!allowImmShifts || (live & condFlagReads(n.left())) != 0) return -1;
                Integer target = labels.get(n.right());
                if (target == null) return -1;
                work.add(new int[]{target, live});
                work.add(new int[]{i + 1, live});
                continue;
            }
            if (n.op().equals("djnz")) {
                if (!allowImmShifts) return -1;
                String tgt = n.right().isEmpty() ? n.left() : n.right();
                Integer target = labels.get(tgt);
                if (target == null) return -1;
                work.add(new int[]{target, live});
                work.add(new int[]{i + 1, live});
                continue;
            }
            if (n.op().equals("ret")) {
                if (!n.left().isEmpty()) {
                    if (!allowImmShifts || (live & condFlagReads(n.left())) != 0) return -1;
                    work.add(new int[]{i + 1, live});
                }
                if (visitingCallers == null) {
                    survivedAtRet |= live;
                    continue;
                }
                if (!visiting.isEmpty() || !isGlobalName(enclosing)
                        || !returnFlagsDeadAtCallers(lines, enclosing, true, allowImmShifts, visitingCallers, live)) return -1;
                continue;
            }
            if (allowImmShifts && (n.op().equals("rcf") || n.op().equals("scf"))) {
                work.add(new int[]{i + 1, live & ~(FL_C | FL_H | FL_N)});
                continue;
            }
            if (allowImmShifts && n.op().matches("(?:ldi|ldir|ldd|lddr)[bw]?")) {
                if ((core.indexOf('s') >= 0 || core.indexOf('f') >= 0) && hasSpecialToken(core, true)) return -1;
                work.add(new int[]{i + 1, live & ~(FL_V | FL_H | FL_N)});
                continue;
            }
            if (allowImmShifts && n.op().matches("inc[bw]|dec[bw]") && n.left().matches("[1-8]")
                    && !STACK_REGISTER_TOKEN.matcher(core).find()) {
                int nextLive = live & FL_C;
                if (nextLive != 0) work.add(new int[]{i + 1, nextLive});
                continue;
            }
            if (allowImmShifts && n.op().matches("div|divs") && !registerBytes(n.left()).isEmpty()
                    && !STACK_REGISTER_TOKEN.matcher(core).find()) {
                int nextLive = live & ~FL_V;
                if (nextLive != 0) work.add(new int[]{i + 1, nextLive});
                continue;
            }
            Instruction eff = memoryImmediateEffect(n);
            if (!dataflowInstruction(eff, core)) return -1;
            if (allowImmShifts && n.op().equals("bit")) {
                work.add(new int[]{i + 1, live & ~(FL_Z | FL_H | FL_N)});
                continue;
            }
            if (eff.op().matches("cp|add|sub|and|or|xor") && (width(eff.left()) >= 8 || !eff.op().equals(n.op()))
                    || n.op().matches("add|sub") && n.left().equals("xsp") && saveStackAdjustment(n) != 0) {
                continue; // all 6 flags overwritten
            }
            if (allowImmShifts && n.op().matches("sla|sll|sra|srl") && !registerBytes(n.right()).isEmpty()
                    && AsmOptimizer.parseAsmImmediate(n.left()).stream().anyMatch(v -> v >= 1 && v <= 16)) {
                int w = width(n.right());
                int killed = (w == 8 || w == 16) ? FL_ALL : (FL_S | FL_Z | FL_H | FL_N | FL_C);
                int nextLive = live & ~killed;
                if (nextLive != 0) work.add(new int[]{i + 1, nextLive});
                continue;
            }
            if (n.op().matches("inc|dec") && n.left().matches("[1-8]")
                    && (!registerBytes(n.right()).isEmpty() || n.right().equals("xsp"))) {
                int nextLive = width(n.right()) == 8 ? (live & FL_C) : live;
                if (nextLive != 0) work.add(new int[]{i + 1, nextLive});
                continue;
            }
            if (allowImmShifts && n.op().matches("inc[bw]|dec[bw]") && n.left().matches("[1-8]")) {
                int nextLive = live & FL_C;
                if (nextLive != 0) work.add(new int[]{i + 1, nextLive});
                continue;
            }
            if (eff.op().matches("ld|lda|extz|exts|nop")
                    || n.op().matches("mul|muls") && !registerBytes(n.left()).isEmpty()
                    || n.op().matches("push|pop") && !registerBytes(n.left()).isEmpty()
                    || n.op().equals("pushw") && AsmOptimizer.parseAsmImmediate(n.left()).isPresent()) {
                work.add(new int[]{i + 1, live});
                continue;
            }
            return -1;
        }
        return survivedAtRet;
    }

    // INC/DEC on registers are flag-neutral; unlike ADD XSP, they need no
    // dead-status proof when relocating the stack. Only legal 1..8 counts.
    /** Late SP-only encoding selection. LDA and wide INC/DEC are flag-neutral;
     * ADD/SUB may change only when their flags are proven unused. */
    static List<String> selectCompactStackAdjustments(List<String> lines) {
        return AsmOptimizerStackAdjustments.select(lines);
    }

    static String compactStackEncoding(long delta) {
        if (Math.abs(delta) <= 8) return (delta > 0 ? "inc " : "dec ") + Math.abs(delta) + ", xsp";
        return "lda xsp, xsp" + (delta > 0 ? "+" : "") + delta;
    }

    static Long compactStackDelta(Instruction n) {
        if (n.op().matches("add|sub") && n.left().equals("xsp")) {
            var immediate = AsmOptimizer.parseAsmImmediate(n.right());
            if (immediate.isEmpty()) return null;
            long value = immediate.getAsLong();
            if (value < Integer.MIN_VALUE || value > 0xffffffffL) return null;
            return (long)(int)(n.op().equals("sub") ? -value : value);
        }
        if (n.op().matches("inc|dec") && n.right().equals("xsp")) {
            long value = AsmOptimizer.parseAsmImmediate(n.left()).orElse(-1);
            return value >= 1 && value <= 8 ? (n.op().equals("dec") ? -value : value) : null;
        }
        if (n.op().equals("lda") && n.left().equals("xsp")) {
            String expression = n.right();
            if (expression.startsWith("(") && expression.endsWith(")"))
                expression = expression.substring(1, expression.length() - 1);
            if (!expression.startsWith("xsp+") && !expression.startsWith("xsp-")) return null;
            long value = AsmOptimizer.parseAsmImmediate(expression.substring(4)).orElse(-1);
            if (value < 0 || value > (expression.charAt(3) == '-' ? 32768 : 32767)) return null;
            return expression.charAt(3) == '-' ? -value : value;
        }
        return null;
    }

    static int saveStackAdjustment(Instruction n) {
        if (n.op().equals("add") && n.left().equals("xsp") && n.right().matches("-?\\d+")) {
            OptionalLong amount = AsmOptimizer.parseAsmImmediate(n.right());
            if (amount.isPresent() && Math.abs(amount.getAsLong()) <= 32767) return (int)amount.getAsLong();
        }
        if (n.op().equals("lda") && n.left().equals("xsp") && n.right().matches("xsp[+-]\\d+")) {
            long amount = Long.parseLong(n.right().substring(3));
            if (Math.abs(amount) <= 32767) return (int) amount;
        }
        if (n.op().matches("inc|dec") && n.right().equals("xsp") && n.left().matches("[1-8]"))
            return Integer.parseInt(n.left()) * (n.op().equals("dec") ? -1 : 1);
        return 0;
    }

    static Map<Integer, Integer> saveRemovalStackDepths(List<Instruction> code, int first, int end) {
        return saveRemovalStackDepths(code, first, end, 0);
    }

    /** Like {@link #saveRemovalStackDepths(List, int, int)} but the instruction at {@code end}
     *  may still have {@code endDepth} outstanding pushed bytes (call arguments whose cleanup
     *  was merged into the frame release). */
    static Map<Integer, Integer> saveRemovalStackDepths(List<Instruction> code, int first, int end, int endDepth) {
        Map<String, Integer> labels = new HashMap<>();
        for (int i = first; i < end; i++) if (code.get(i).op().endsWith(":"))
            if (labels.put(code.get(i).op().replaceFirst(":$", ""), i) != null) return null;
        ArrayDeque<int[]> work = new ArrayDeque<>();
        Map<Integer, Integer> depths = new HashMap<>();
        work.add(new int[]{first, 0});
        while (!work.isEmpty()) {
            int[] state = work.removeFirst();
            int i = state[0], depth = state[1];
            if (i == end) { if (depth != endDepth) return null; continue; }
            if (i < first || i > end || depth < 0) return null;
            Integer previous = depths.putIfAbsent(i, depth);
            if (previous != null) { if (previous != depth) return null; continue; }
            Instruction n = code.get(i);
            if (n.op().equals("push") || n.op().equals("pop")) {
                int width = registerBytes(n.left()).size();
                if (width == 0) return null;
                depth += n.op().equals("push") ? width : -width;
            } else if (n.op().equals("pushw")) depth += 2;
            else if (n.op().equals("pushb")) depth += 1;
            else if (n.op().equals("ld") && !n.left().equals("xsp") && n.right().equals("xsp")) {
                // `ld reg, xsp` (compact form of `lda reg, xsp`) reads xsp without modifying it.
            } else if (n.left().equals("xsp") || n.right().equals("xsp")) {
                int adjustment = saveStackAdjustment(n);
                if (adjustment == 0) return null;
                depth -= adjustment;
            }
            if (isUnreachableTrap(n)) continue;
            if (n.op().matches("jr|jrl|jp|djnz")) {
                Integer target = labels.get(n.right().isEmpty() ? n.left() : n.right());
                if (target == null) return null;
                work.add(new int[]{target, depth});
                // DJNZ always falls through; only an unconditional jump does not.
                if (n.right().isEmpty() && !n.op().equals("djnz")) continue;
            }
            work.add(new int[]{i + 1, depth});
        }
        return depths;
    }

    static List<String> eliminateRepeatedByteZeroes(List<String> lines) {
        List<String> src = lines instanceof TrackedLines ? lines : workingCopy(lines);
        List<String> out = new ArrayList<>(src.size());
        Set<String> zero = new HashSet<>();
        Pattern label = Pattern.compile("^[.\\w].*:.*$");
        for (int i = 0; i < src.size(); i++) {
            String raw = src.get(i), core = coreLower(raw);
            if (core.isEmpty()) { out.add(raw); continue; }
            Instruction n = parseCore(core);
            String op = n.op();
            if ((op.equals("jr") || op.equals("jrl") || op.equals("jp")) && REPEATED_ZERO_COND_SET.contains(n.left())) {
                out.add(raw); continue;
            }
            if (!REPEATED_ZERO_ALLOWED_OPS.contains(op)
                    || PATTERN_DEAD_AFTER_SPECIAL.matcher(core).find()
                    || (core.indexOf('(') >= 0 && (core.indexOf('+') >= 0 || core.indexOf('-') >= 0)
                        && PATTERN_PAREN_SIGN.matcher(core).find())) {
                zero.clear(); out.add(raw); continue;
            }
            boolean clearsByte = op.equals("xor") && n.left().equals(n.right()) && width(n.left()) == 8;
            OptionalLong immediate = AsmOptimizer.parseAsmImmediate(n.right());
            if (op.equals("and") && (n.left().equals("wa") || n.left().equals("bc") || n.left().equals("de") || n.left().equals("hl"))
                    && immediate.isPresent() && immediate.getAsLong() == 255
                    && zero.contains(n.left().substring(0, 1)) && flagsDeadAlongSuccessors(src, i)) {
                int c = raw.indexOf(';');
                if (c >= 0) out.add("\t" + raw.substring(c));
                continue;
            }
            if (clearsByte && zero.contains(n.left()) && AsmOptimizer.flagsAreDeadAfterLine(src, i, label)) {
                int c = raw.indexOf(';');
                if (c >= 0) out.add("\t" + raw.substring(c));
                continue;
            }
            String destination = (op.equals("inc") || op.equals("dec") || op.equals("sla") || op.equals("sra") || op.equals("srl") || op.equals("scc"))
                ? n.right() : n.left();
            // A low-byte write does not invalidate its sibling high byte.
            if (!(op.equals("cp") || op.equals("bit") || op.equals("push") || op.equals("pushw") || op.equals("nop"))) {
                if (width(destination) == 8) zero.remove(destination);
                else zero.removeAll(aliases(destination));
            }
            if (clearsByte) zero.add(n.left());
            // AND word/wide,low8 proves the high byte is zero, regardless
            // of the previous value. Retain the AND and its exact flags.
            if (op.equals("and")) {
                String pair = n.left().startsWith("x") ? n.left().substring(1) : n.left();
                if ((pair.equals("wa") || pair.equals("bc") || pair.equals("de") || pair.equals("hl"))
                        && immediate.isPresent() && immediate.getAsLong() >= 0 && immediate.getAsLong() <= 255)
                    zero.add(pair.substring(0, 1));
            }
            out.add(raw);
        }
        return out;
    }

    /** Prove a complete flag overwrite on every local successor; unknown
     * instructions, calls, status accesses and cycles are conservative barriers. */
    static boolean flagsDeadAlongSuccessors(List<String> lines, int last) {
        return flagsDeadAlongSuccessors(lines, last, new HashSet<>());
    }

    private static boolean flagsDeadAlongSuccessors(List<String> lines, int last, Set<String> visitingCallees) {
        // Local labels may be reused by different assembler functions. Their
        // ambiguity outside this function must not poison a local proof, nor
        // may a jump accidentally resolve into another function's label.
        TrackedLines tl = lines instanceof TrackedLines t ? t : null;
        int end;
        Map<String, Integer> labels;
        FuncMeta meta = null;
        String funcLabelName = null;
        int funcLabelLine = -1;
        if (tl != null) {
            ModuleCache cache = tl.cache();
            int fi = cache.funcIndexOf(last);
            if (fi >= 0) {
                meta = cache.meta(fi);
                if (!meta.labelsOk) return false;
                String startCore = meta.core(tl, meta.start);
                funcLabelName = startCore.substring(0, startCore.length() - 1);
                funcLabelLine = meta.start;
                if (meta.labels.containsKey(funcLabelName)) return false;
                labels = meta.labels;
                end = meta.end;
            } else {
                end = cache.funcCount > 0 ? cache.funcStarts[0] : lines.size();
                labels = new HashMap<>();
                for (int i = 0; i < end; i++) {
                    String core = coreLower(lines.get(i));
                    if (core.endsWith(":")) {
                        if (labels.put(core.substring(0, core.length() - 1), i) != null) return false;
                    }
                }
            }
        } else {
            int begin = last;
            while (begin >= 0 && !isGlobalLabelRaw(lines.get(begin))) begin--;
            begin = Math.max(0, begin);
            end = last + 1;
            while (end < lines.size() && !isGlobalLabelRaw(lines.get(end))) end++;
            labels = new HashMap<>();
            for (int i = begin; i < end; i++) {
                String core = coreLower(lines.get(i));
                if (core.endsWith(":")) {
                    String name = core.substring(0, core.length() - 1);
                    if (labels.put(name, i) != null) return false;
                }
            }
        }
        Set<Integer> seen = new HashSet<>();
        int i = last + 1;
        // Only unconditional jumps are traversed: a conditional jump reads flags.
        while (i < end && seen.add(i)) {
            String core = meta != null ? meta.core(tl, i) : coreLower(lines.get(i));
            if (core.isEmpty() || (core.endsWith(":") && !isGlobalLabelRaw(lines.get(i)))) { i++; continue; }
            if ((core.indexOf('f') >= 0 || core.indexOf('s') >= 0) && PATTERN_FLAGS_SR_F_RFP_AF.matcher(core).find()) return false;
            Instruction n = meta != null ? meta.parsed(tl, i) : parseCore(core);
            if (n.op().indexOf('\t') >= 0) n = parseCore(analysisCore(lines.get(i)));
            String op = n.op();
            if (FLAG_KILL_OPS.contains(op)) return true;
            if (FLAG_NEUTRAL_OPS.contains(op)) { i++; continue; }
            if ((op.equals("jr") || op.equals("jrl") || op.equals("jp")) && n.right().isEmpty()) {
                Integer target = labels.get(n.left());
                if (target == null && funcLabelName != null && funcLabelName.equals(n.left())) target = funcLabelLine;
                if (target != null) { i = target; continue; }
            }
            if ((op.equals("call") || op.equals("calr")) && isGlobalName(n.left())
                    && visitingCallees.size() < 4 && visitingCallees.add(n.left())) {
                int calleeStart = -1;
                if (tl != null) {
                    int cfi = tl.cache().findCalleeFuncIndex(n.left());
                    if (cfi >= 0) calleeStart = tl.cache().funcStarts[cfi];
                } else {
                    String want = n.left() + ":";
                    for (int ci = 0; ci < lines.size(); ci++) {
                        if (coreLower(lines.get(ci)).equals(want)) {
                            if (calleeStart >= 0) { calleeStart = -1; break; }
                            calleeStart = ci;
                        }
                    }
                }
                boolean killed = calleeStart >= 0 && saveFlagsKilledBeforeRead(lines, calleeStart + 1, visitingCallees);
                visitingCallees.remove(n.left());
                if (killed) return true;
            }
            return false;
        }
        return false;
    }

    static List<String> eliminateZeroBeforeByteExtend(List<String> lines) {
        List<String> out = workingCopy(lines);
        for (int i = 0; i + 2 < out.size(); i++) {
            Instruction zero = parsedAt(out, i), load = parsedAt(out, i + 1), extend = parsedAt(out, i + 2);
            String low = switch (zero.left()) { case "wa" -> "a"; case "bc" -> "c"; case "de" -> "e"; case "hl" -> "l"; default -> ""; };
            if (low.isEmpty() || !zero.op().equals("ld") || !zero.right().equals("0")
                    || !load.op().equals("ld") || !load.left().equals(low) || mentions(load.right(), zero.left())
                    || !extend.equals(new Instruction("extz", zero.left(), ""))) continue;
            removeInstruction(out, i);
        }
        return out;
    }

    /** Fold `ld r1, src ; ld r2, r1` -> `ld r2, src` when both are same-width
     *  ordinary bank-0 registers, `src` does not mention `r2`, and `r1` is dead
     *  after the copy (e.g. `ld a, (xhl+12) ; ld w, a` -> `ld w, (xhl+12)`). */
    static List<String> foldDeadLoadRegisterCopy(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        boolean protectedFn = false;
        for (int i = 0; i < out.size(); i++) {
            String line = out.get(i);
            if (line.startsWith(AsmOptimizer.PROTECTED_BEGIN)) { protectedFn = true; continue; }
            if (line.startsWith(AsmOptimizer.PROTECTED_END)) { protectedFn = false; continue; }
            if (protectedFn) continue;
            Instruction load = parsedAt(out, i);
            if (!load.op().equals("ld")) continue;
            String r1 = load.left(), src = load.right();
            if (!ordinaryMemoryRegister(r1)) continue;
            int w1 = width(r1);
            if (w1 == 0) continue;
            boolean validSrc = directMemoryOperand(src) || stackMemory(src)
                || AsmOptimizer.parseAsmImmediate(src).isPresent()
                || (ordinaryMemoryRegister(src) && width(src) == w1);
            if (!validSrc) continue;
            int j = nextNonBlankInBlock(out, i);
            if (j < 0) continue;
            Instruction copy = parsedAt(out, j);
            if (!copy.op().equals("ld") || !copy.right().equals(r1)) continue;
            String r2 = copy.left();
            if (!ordinaryMemoryRegister(r2) || width(r2) != w1 || r2.equals(r1)) continue;
            Set<String> r1Lanes = registerBytes(r1);
            Set<String> r2Lanes = registerBytes(r2);
            if (!Collections.disjoint(r1Lanes, r2Lanes)) continue;
            // Non-auto-update memory loads (e.g. `ld l, (xhl+wa)`) compute their effective
            // address and read memory before writing `r2`, so `r2` overlapping base/index is safe.
            if (!src.startsWith("(") && !Collections.disjoint(operandBytes(src), r2Lanes)) continue;
            if (!lanesDeadAfterInFunction(out, j, r1Lanes, new HashSet<>())) continue;
            out.set(i, emit(out.get(i), "ld " + r2 + ", " + rawOperand(out.get(i), 1)));
            removeInstruction(out, j);
        }
        return out;
    }

    /** Fold `ld R, <mem> ; [ld DST, <safeSrc> ;] <alu> DST, R` ->
     *  `[ld DST, <safeSrc> ;] <alu> DST, <mem>` for 8/16-bit ordinary bank-0
     *  registers when `R` is dead after `<alu>` (e.g. `ld l, (xhl+0) ; ld a, (xsp+76) ; add a, l`
     *  -> `ld a, (xsp+76) ; add a, (xhl+0)`). Preserves exact value and flags and
     *  never reorders two potentially-MMIO reads. */
    static List<String> foldIndirectAluOperand(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Pattern ptrOrSymMem = Pattern.compile(
            "\\((?:x(?:wa|bc|de|hl|ix|iy|iz)(?:[+-]\\d+)?|_[\\w.$]+(?:[+-]\\d+)?)\\)");
        boolean protectedFn = false;
        for (int i = 0; i < out.size(); i++) {
            String line = out.get(i);
            if (line.startsWith(AsmOptimizer.PROTECTED_BEGIN)) { protectedFn = true; continue; }
            if (line.startsWith(AsmOptimizer.PROTECTED_END)) { protectedFn = false; continue; }
            if (protectedFn) continue;
            Instruction load = parsedAt(out, i);
            if (!load.op().equals("ld")) continue;
            String r = load.left(), mem = load.right();
            int bits = r.matches("[wabcdehl]") ? 8 : r.matches("wa|bc|de|hl") ? 16 : 0;
            if (bits == 0 || !ptrOrSymMem.matcher(mem).matches()) continue;
            Set<String> rLanes = registerBytes(r);
            Set<String> memLanes = operandBytes(mem);

            int j = nextNonBlankInBlock(out, i);
            if (j < 0) continue;
            Instruction next = parsedAt(out, j);
            int aluIdx = -1;
            Instruction alu = null;
            if (next.op().matches("add|sub|and|or|xor|cp") && next.right().equals(r)
                    && next.left().matches(bits == 8 ? "[wabcdehl]" : "wa|bc|de|hl")
                    && Collections.disjoint(registerBytes(next.left()), rLanes)) {
                aluIdx = j;
                alu = next;
            } else if (next.op().equals("ld")
                    && next.left().matches(bits == 8 ? "[wabcdehl]" : "wa|bc|de|hl")) {
                String dst = next.left(), src = next.right();
                Set<String> dstLanes = registerBytes(dst);
                boolean safeSrc = stackMemory(src)
                    || AsmOptimizer.parseAsmImmediate(src).isPresent()
                    || ordinaryMemoryRegister(src)
                    || bankRegisterOfWidth(src, bits)
                    || src.matches("\\(_[\\w.$]+(?:[+-]\\d+)?\\)");
                if (safeSrc && Collections.disjoint(dstLanes, rLanes)
                        && Collections.disjoint(dstLanes, memLanes)
                        && Collections.disjoint(operandBytes(src), rLanes)) {
                    int k = nextNonBlankInBlock(out, j);
                    if (k >= 0) {
                        Instruction cand = parsedAt(out, k);
                        if (cand.op().matches("add|sub|and|or|xor|cp")
                                && cand.left().equals(dst) && cand.right().equals(r)) {
                            aluIdx = k;
                            alu = cand;
                        }
                    }
                }
            } else if (next.op().matches("sla|sll|srl|sra") && next.left().matches("\\d+")
                    && next.right().matches(bits == 8 ? "[wabcdehl]" : "wa|bc|de|hl")
                    && Collections.disjoint(registerBytes(next.right()), rLanes)
                    && Collections.disjoint(registerBytes(next.right()), memLanes)) {
                // A register shift between the load and its ALU use touches neither the loaded register nor memory.
                int k = nextNonBlankInBlock(out, j);
                if (k >= 0) {
                    Instruction cand = parsedAt(out, k);
                    if (cand.op().matches("add|sub|and|or|xor|cp")
                            && cand.left().equals(next.right()) && cand.right().equals(r)) {
                        aluIdx = k;
                        alu = cand;
                    }
                }
            }
            if (aluIdx < 0) continue;
            if (!lanesDeadAfterInFunction(out, aluIdx, rLanes, new HashSet<>())) continue;
            out.set(aluIdx, emit(out.get(aluIdx), alu.op() + " " + alu.left() + ", " + rawOperand(out.get(i), 1)));
            removeInstruction(out, i);
            i--;
        }
        return out;
    }

    /** Fold `exts wa ; cp wa, imm ; jr/jrl signedCC, L` (with signed16(imm) in
     *  [-128, 127], `w` dead after compare, and flags dead after the branch)
     *  into an 8-bit `bit 7, a` (for `< 0` / `<= -1` / `>= 0` / `> -1`) or
     *  `cp a, imm8`, eliminating `exts wa`. */
    static List<String> foldSignedByteExtendCompare(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        boolean protectedFn = false;
        for (int i = 0; i < out.size(); i++) {
            String line = out.get(i);
            if (line.startsWith(AsmOptimizer.PROTECTED_BEGIN)) { protectedFn = true; continue; }
            if (line.startsWith(AsmOptimizer.PROTECTED_END)) { protectedFn = false; continue; }
            if (protectedFn) continue;
            Instruction ext = parsedAt(out, i);
            if (!ext.equals(new Instruction("exts", "wa", ""))) continue;
            int j = nextNonBlankInBlock(out, i);
            int k = j < 0 ? -1 : nextNonBlankInBlock(out, j);
            if (k < 0) continue;
            Instruction cmp = parsedAt(out, j), br = parsedAt(out, k);
            if (!cmp.op().equals("cp") || !cmp.left().equals("wa")) continue;
            var immOpt = AsmOptimizer.parseAsmImmediate(cmp.right());
            if (immOpt.isEmpty()) continue;
            short s16 = (short) immOpt.getAsLong();
            if (s16 < -128 || s16 > 127) continue;
            String cc = br.left();
            if (!br.op().matches("jr|jrl") || br.right().isEmpty()
                    || !cc.matches("lt|le|gt|ge|z|nz|eq|ne")) continue;
            if (!lanesDeadAfterInFunction(out, j, registerBytes("w"), new HashSet<>())) continue;
            int first = functionStart(out, i), end = functionEnd(out, k);
            if (first < 0 || !AsmOptimizer.flagsDeadOnBranchSuccessors(out.subList(first, end), k - first, br.right())) continue;
            String rawTgt = rawOperand(out.get(k), 1);
            if ((s16 == -1 && cc.equals("le")) || (s16 == 0 && cc.equals("lt"))) {
                out.set(j, emit(out.get(j), "bit 7, a"));
                out.set(k, emit(out.get(k), br.op() + " NZ, " + rawTgt));
            } else if ((s16 == -1 && cc.equals("gt")) || (s16 == 0 && cc.equals("ge"))) {
                out.set(j, emit(out.get(j), "bit 7, a"));
                out.set(k, emit(out.get(k), br.op() + " Z, " + rawTgt));
            } else {
                int u8 = s16 & 0xFF;
                String fmt = u8 < 10 ? Integer.toString(u8) : String.format("0%xh", u8);
                out.set(j, emit(out.get(j), "cp a, " + fmt));
            }
            removeInstruction(out, i);
            i--;
        }
        return out;
    }

    static List<String> foldReloadAlu(List<String> lines) {
        List<String> out = workingCopy(lines);
        for (int i = 0; i + 1 < out.size(); i++) {
            Instruction load = parsedAt(out, i), alu = parsedAt(out, i + 1);
            String temp = load.left();
            if (!load.op().equals("ld") || width(temp) < 16 || !stackMemory(load.right())
                    || !alu.op().matches("add|adc|sub|sbc|and|or|xor") || !alu.right().equals(temp)
                    || !disjoint(temp, alu.left()) || !deadAfter(out, i + 1, temp)) continue;
            out.set(i + 1, emit(out.get(i + 1), alu.op() + " " + alu.left() + ", " + load.right()));
            removeInstruction(out, i);
            i--;
        }
        return out;
    }

    static List<String> foldImmediateAluStore(List<String> lines) {
        List<String> out = workingCopy(lines);
        for (int i = 0; i + 2 < out.size(); i++) {
            Instruction load = parsedAt(out, i), add = parsedAt(out, i + 1), store = parsedAt(out, i + 2);
            String temp = load.left(), source = add.right();
            if (!load.op().equals("ld") || AsmOptimizer.parseAsmImmediate(load.right()).isEmpty()
                    || !add.op().equals("add") || !add.left().equals(temp) || !disjoint(temp, source)
                    || width(temp) < 16 || !store.op().equals("ld") || !store.right().equals(temp)
                    || !stackMemory(store.left()) || !deadAfter(out, i + 2, temp)
                    || !deadAfter(out, i + 2, source)) continue;
            out.set(i, emit(out.get(i), "add " + source + ", " + load.right()));
            out.set(i + 2, emit(out.get(i + 2), "ld " + store.left() + ", " + source));
            removeInstruction(out, i + 1);
        }
        return out;
    }

    /** Byte counter RMW on a direct symbol. Preserve the operation family when
     * flags are live; ADD/SUB may use shorter INC/DEC only with dead flags.
     * No register-dependent addresses, MMIO literals or intervening code. */
    static List<String> foldByteMemoryCounters(List<String> lines) {
        List<String> out = workingCopy(lines);
        for (int i = out.size() - 3; i >= 0; i--) {
            Instruction load = parsedAt(out, i), operation = parsedAt(out, i + 1);
            Instruction store = parsedAt(out, i + 2);
            boolean arithmetic = operation.op().matches("add|sub");
            OptionalLong count = AsmOptimizer.parseAsmImmediate(arithmetic ? operation.right() : operation.left());
            if (!load.op().equals("ld") || width(load.left()) != 8
                    || !load.right().matches("\\(_[\\w.$]+\\)")
                    || !operation.op().matches("inc|dec|add|sub")
                    || !(arithmetic ? operation.left() : operation.right()).equals(load.left())
                    || count.isEmpty() || count.getAsLong() < 1 || count.getAsLong() > (arithmetic ? 255 : 8)
                    || !store.equals(new Instruction("ld", load.right(), load.left()))
                    || !deadAfter(out, i + 2, load.left())) continue;
            boolean flagsDead = counterFlagsDeadLocally(out, i + 2);
            // Byte register and memory INC/DEC have matching flag effects.
            // ADD/SUB also match their memory forms, but switching families
            // changes carry, so only do that when flags are dead.
            String op = operation.op();
            if (arithmetic && count.getAsLong() <= 8 && flagsDead)
                op = op.equals("add") ? "inc" : "dec";
            String raw = out.get(i).split(";", 2)[0];
            String address = raw.substring(raw.indexOf(',') + 1).trim(); // preserve symbol case
            String operands = op.matches("inc|dec") ? count.getAsLong() + ", " + address
                : address + ", " + Ir2Tlcs900.fmtImm(count.getAsLong());
            out.set(i, emit(out.get(i), op + "b " + operands));
            removeInstruction(out, i + 2);
            removeInstruction(out, i + 1);
        }
        return out;
    }

    private static boolean counterFlagsDeadLocally(List<String> lines, int last) {
        for (int i = last + 1; i < lines.size(); i++) {
            Instruction n = parsedAt(lines, i);
            if (n.op().isEmpty()) continue;
            String core = lines.get(i).split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if (core.matches(".*\\b(?:sr|f|rfp)\\b.*")) return false;
            if (n.op().matches("ld|lda|extz|nop")) continue;
            return n.op().matches("cp|add|sub|and|or|xor") && width(n.left()) != 0;
        }
        return false;
    }

    /** Remove entirely unread private frames across verified leaf calls. The
     * callee may access only its own stack and the arguments actually pushed
     * at that call site, never the caller's locals/saves. */
    static List<String> eliminateCallPrivateStores(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Map<String, Integer> totalTokenLines = null;
        Set<String> tokenScratch = new HashSet<>();
        for (int start = out.size() - 1; start >= 0; start--) {
            if (!isGlobalLabelRaw(out.get(start))) continue;
            int end = start + 1;
            while (end < out.size() && !isGlobalLabelRaw(out.get(end))
                    && !out.get(end).startsWith(AsmOptimizer.PROTECTED_END) && !parsedAt(out, end).op().equals("end")) end++;
            if (!frameAddressUnescaped(out, start)) continue;
            var positions = new ArrayList<Integer>(); var code = new ArrayList<Instruction>();
            for (int i = start + 1; i < end; i++) {
                Instruction parsed = parsedAt(out, i);
                if (!parsed.op().isEmpty()) { positions.add(i); code.add(parsed); }
            }
            int saves = 0, savedBytes = 0;
            while (saves < code.size() && code.get(saves).op().equals("push")) {
                int width = registerBytes(code.get(saves).left()).size(); if (width == 0) break;
                savedBytes += width; saves++;
            }
            if (saves >= code.size()) continue;
            int frame = -saveStackAdjustment(code.get(saves)), release = code.size() - saves - 2;
            if (frame <= 0 || release <= saves || !code.get(code.size() - 1).equals(new Instruction("ret", "", ""))
                    || saveStackAdjustment(code.get(release)) != frame) continue;
            boolean safe = true;
            for (int i = 0; i < saves; i++) safe &= code.get(code.size() - 2 - i).equals(new Instruction("pop", code.get(i).left(), ""));
            Map<Integer, Integer> depths = saveRemovalStackDepths(code, saves + 1, release);
            if (!safe || depths == null || depths.size() != release - saves - 1) continue;
            Map<String, Integer> localTokenLines = null;
            Set<Integer> stores = new HashSet<>(); Map<Integer, String> patched = new HashMap<>();
            for (int i = saves + 1; i < release && safe; i++) {
                Instruction n = code.get(i); String raw = out.get(positions.get(i)), core = coreLower(raw);
                if (n.op().endsWith(":")) {
                    String label = n.op().substring(0, n.op().length() - 1);
                    if (isAllIdentChars(label)) {
                        if (totalTokenLines == null) totalTokenLines = countIdentLines(out, true);
                        if (localTokenLines == null) {
                            localTokenLines = new HashMap<>();
                            for (int p : positions) addIdentTokensOnLine(out.get(p), true, localTokenLines, 1, tokenScratch);
                        }
                        safe &= localTokenLines.getOrDefault(label, 0).equals(totalTokenLines.getOrDefault(label, 0));
                    } else {
                        Pattern ref = Pattern.compile("(?<![\\w.$])" + Pattern.quote(label) + "(?![\\w.$])", Pattern.CASE_INSENSITIVE);
                        safe &= out.stream().filter(l -> ref.matcher(stripComment(l)).find()).count()
                            == positions.stream().filter(p -> ref.matcher(stripComment(out.get(p))).find()).count();
                    }
                    continue;
                }
                if (n.op().equals("call")) { safe &= leafUsesOnlyArguments(out, n.left(), depths.get(i)); continue; }
                if (n.op().equals("jr") || n.op().equals("jrl") || n.op().equals("jp")) continue;
                if (!dataflowInstruction(n, core)) { safe = false; break; }
                if (n.op().equals("add") && n.left().equals("xsp") && !saveFlagsKilledBeforeRead(out, positions.get(i) + 1, new HashSet<>())) { safe = false; break; }
                if (!core.contains("xsp")) {
                    patched.put(positions.get(i), raw);
                    continue;
                }
                Matcher refs = Pattern.compile("\\(xsp\\+(\\d+)\\)", Pattern.CASE_INSENSITIVE)
                    .matcher(stripComment(raw)); StringBuffer changed = new StringBuffer();
                while (refs.find()) {
                    int offset = Integer.parseInt(refs.group(1)), normalized = offset - depths.get(i);
                    int width = n.op().equals("ld") ? registerBytes(n.left().startsWith("(") ? n.right() : n.left()).size()
                        : n.right().contains("xsp") ? registerBytes(n.left()).size() : 0;
                    if (width == 0 || normalized < 0 && (normalized < -depths.get(i) || normalized + width > 0)
                            || normalized >= 0 && normalized < frame && normalized + width > frame
                            || normalized >= frame && normalized < frame + savedBytes + 4) { safe = false; break; }
                    if (normalized >= 0 && normalized < frame) {
                        if (!n.op().equals("ld") || !stackMemory(n.left()) || n.right().contains("xsp")) { safe = false; break; }
                        stores.add(positions.get(i));
                    }
                    int adjusted = normalized >= frame + savedBytes + 4 ? offset - frame : offset;
                    if (adjusted < 0 || adjusted > 32767) { safe = false; break; }
                    refs.appendReplacement(changed, "(xsp+" + adjusted + ")");
                }
                refs.appendTail(changed);
                patched.put(positions.get(i), emit(raw, changed.toString()));
            }
            if (!safe || code.get(saves).op().equals("add") && !saveFlagsKilledBeforeRead(out, positions.get(saves) + 1, new HashSet<>())
                    || code.get(release).op().equals("add") && !returnFlagsDeadAtCallers(out, parsedAt(out, start).op().replaceFirst(":$", ""), true)) continue;
            for (var entry : patched.entrySet()) {
                if (totalTokenLines != null) {
                    addIdentTokensOnLine(out.get(entry.getKey()), true, totalTokenLines, -1, tokenScratch);
                    addIdentTokensOnLine(entry.getValue(), true, totalTokenLines, 1, tokenScratch);
                }
                out.set(entry.getKey(), entry.getValue());
            }
            stores.add(positions.get(saves)); stores.add(positions.get(release));
            for (int i = end - 1; i > start; i--) if (stores.contains(i)) {
                if (totalTokenLines != null) addIdentTokensOnLine(out.get(i), true, totalTokenLines, -1, tokenScratch);
                removeInstruction(out, i);
            }
        }
        return out;
    }

    private static boolean leafUsesOnlyArguments(List<String> lines, String target, int arguments) {
        if (!target.matches("_[\\w.$]+") || arguments < 0) return false;
        int start = -1, end = lines.size();
        for (int i = 0; i < lines.size(); i++) {
            String core = lines.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (core.equals(target + ":")) { if (start >= 0) return false; start = i; }
            else if (start >= 0 && (core.matches("_[\\w.$]+:") || core.equals("end") || lines.get(i).startsWith(AsmOptimizer.PROTECTED_END))) { end = i; break; }
        }
        if (start < 0 || !frameAddressUnescaped(lines, start)) return false;
        var code = new ArrayList<Instruction>();
        var positions = new ArrayList<Integer>();
        for (int i = start + 1; i < end; i++) if (!parsedAt(lines, i).op().isEmpty()) { code.add(parsedAt(lines, i)); positions.add(i); }
        if (code.isEmpty() || !code.get(code.size() - 1).equals(new Instruction("ret", "", ""))) return false;
        var depth = saveRemovalStackDepths(code, 0, code.size() - 1);
        if (depth == null || depth.size() != code.size() - 1) return false;
        for (int i = 0; i < code.size() - 1; i++) {
            Instruction n = code.get(i); String core = n.op() + " " + n.left() + (n.right().isEmpty() ? "" : ", " + n.right());
            if (n.op().endsWith(":")) continue;
            if (!dataflowInstruction(n, core)) return false; // no nested calls or branches
            if (n.op().equals("add") && n.left().equals("xsp")
                    && !(saveFlagsKilledBeforeRead(lines, positions.get(i) + 1, new HashSet<>())
                        || returnFlagsDeadAtCallers(lines, target, true) && i == code.size() - 2)) return false;
            for (String operand : List.of(n.left(), n.right())) if (stackMemory(operand)) {
                int offset = Integer.parseInt(operand.substring(5, operand.length() - 1)) - depth.get(i);
                int width = registerBytes(operand.equals(n.left()) ? n.right() : n.left()).size();
                if (width == 0 || offset < 0 && (offset < -depth.get(i) || offset + width > 0)
                        || offset >= 0 && offset < 4 || offset + width > 4 + arguments) return false;
            }
        }
        return true;
    }

    static int stackAccessWidth(Instruction n) {
        if (n.op().matches("(?:ld|cp|add|sub|and|or|xor|inc|dec|push)b")) return 1;
        if (n.op().matches("(?:ld|cp|add|sub|and|or|xor|inc|dec|push)w")) return 2;
        if (n.op().matches("bit|res|set|chg|tset") && n.right().startsWith("(")) return 1;
        return Math.max(registerBytes(n.left()).size(), registerBytes(n.right()).size());
    }

    private static final Pattern CALL_OPS = Pattern.compile("call|calr");
    private static final Pattern JUMP_OPS = Pattern.compile("jr|jrl|jp");
    private static final Pattern LDIR_OPS = Pattern.compile("ldirw?|lddrw?");
    private static final Pattern LDIR_FORM = Pattern.compile("(?:ldirw?|lddrw?) \\((?:xde|xix)[+-]\\),\\s*\\((?:xhl|xiy)[+-]\\)");
    private static final Pattern ROT_OPS = Pattern.compile("rl|rr|rlc|rrc");

    /** Known callees access only their own stack and actual outgoing arguments.
     * Preservation of registers is irrelevant to this stack non-observation proof.
     * Memoized per (callee, arguments) for the current module content; a result obtained
     * under a recursion guard is only cached when it is definitive (top-level or true). */
    static boolean callsUseOnlyStackArguments(List<String> lines, String target,
            int arguments, Set<String> visiting) {
        boolean top = visiting.isEmpty();
        var sums = AsmOptimizerCalleeSummaries.of(lines);
        String key = target + ":" + arguments;
        Boolean memo = sums.stackArgMemo.get(key);
        if (memo != null) return memo;
        boolean result = callsUseOnlyStackArgumentsUncached(lines, target, arguments, visiting);
        if (top || result) sums.stackArgMemo.put(key, result);
        return result;
    }

    private static boolean callsUseOnlyStackArgumentsUncached(List<String> lines, String target,
            int arguments, Set<String> visiting) {
        if (!isGlobalName(target) || arguments < 0 || !visiting.add(target)
                || visiting.size() > 32) return false;
        int start = -1, end = lines.size();
        if (lines instanceof TrackedLines tl) {
            ModuleCache cache = tl.cache();
            int fi = cache.findCalleeFuncIndex(target);
            if (fi < 0) return false;
            start = cache.funcStarts[fi];
            end = cache.funcEnd(fi);
            for (int i = start + 1; i < end; i++) {
                if (coreLower(lines.get(i)).equals("end")) { end = i; break; }
            }
        } else {
            String targetLabel = target + ":";
            for (int i = 0; i < lines.size(); i++) {
                String core = coreLower(lines.get(i));
                if (core.equals(targetLabel)) { if (start >= 0) return false; start = i; }
                else if (start >= 0 && (isGlobalLabel(core) || core.equals("end"))) { end = i; break; }
            }
        }
        if (start < 0) return false;
        var positions = new ArrayList<Integer>();
        var code = new ArrayList<Instruction>();
        for (int i = start + 1; i < end; i++) {
            Instruction inst = parsedAt(lines, i);
            if (inst.op().indexOf('\t') >= 0) {
                inst = parseCore(coreLower(lines.get(i)).replace('\t', ' ').replaceAll(" {2,}", " "));
            }
            if (!inst.op().isEmpty()) { positions.add(i); code.add(inst); }
        }
        if (code.isEmpty()) return false;
        if (code.size() == 1 && code.get(0).op().equals("jp") && code.get(0).right().isEmpty()
                && isGlobalName(code.get(0).left())) {
            return callsUseOnlyStackArguments(lines, code.get(0).left(), arguments, new HashSet<>(visiting));
        }
        var depths = calleeStackDepths(code);
        if (depths == null) return false;
        if (!frameAddressUnescaped(lines, start)) {
            // Allow callees whose ONLY xsp address escapes are `lda r, xsp+K` pointing
            // strictly inside their own local escaped-alloca prefix `[0..E)` — such
            // pointers cannot reference the caller's stack frame.
            int saves = 0;
            while (saves < code.size() && code.get(saves).op().equals("push")
                    && registerBytes(code.get(saves).left()).size() >= 2) saves++;
            int last = code.size() - 1, release = last - saves - 1;
            int frame = release > saves ? parseFrameAlloc(code.get(saves)) : -1;
            int extra = frame <= 0 ? -1 : frameReleaseExtra(code.get(release), frame);
            if (extra < 0) return false;
            var bodyDepths = saveRemovalStackDepths(code, saves + 1, release, extra);
            if (bodyDepths == null || bodyDepths.size() != release - saves - 1) return false;
            if (escapedFrameBytes(lines, start, code, positions, saves, release, frame, bodyDepths) < 0) return false;
        }
        for (int i = 0; i < code.size(); i++) {
            Integer depthAt = depths.get(i);
            if (depthAt == null) continue;
            var n = code.get(i);
            if (n.op().endsWith(":") || (n.op().equals("ret") && n.left().isEmpty())) continue;
            if (CALL_OPS.matcher(n.op()).matches()) {
                if (!callsUseOnlyStackArguments(lines, n.left(), depthAt, new HashSet<>(visiting))) return false;
                continue;
            }
            if (n.op().equals("jp") && n.right().isEmpty() && isGlobalName(n.left())) {
                if (depthAt != 0 || !callsUseOnlyStackArguments(lines, n.left(), arguments, new HashSet<>(visiting))) return false;
                continue;
            }
            if (JUMP_OPS.matcher(n.op()).matches() || n.op().equals("djnz")) continue; // depth analysis resolves every edge
            String core = n.op() + " " + n.left() + (n.right().isEmpty() ? "" : ", " + n.right());
            if (LDIR_OPS.matcher(n.op()).matches() && LDIR_FORM.matcher(core).matches()) continue;
            if (ROT_OPS.matcher(n.op()).matches() && !n.right().startsWith("(") && !n.left().contains("xsp") && !n.right().contains("xsp")) continue;
            if (frameOpaqueButStackFree(n, core)) continue;
            Instruction eff = memoryImmediateEffect(n);
            if (!dataflowInstruction(eff, core) && !AsmOptimizerQAllocation.isExtraSafeDataflow(n, core)) return false;
            for (String operand : List.of(n.left(), n.right())) if (stackMemory(operand)) {
                int offset = Integer.parseInt(operand.substring(5, operand.length() - 1)) - depthAt;
                int bytes = stackAccessWidth(n);
                if (bytes == 0 || offset < 0 && (offset < -depthAt || offset + bytes > 0)
                        || offset >= 0 && offset < 4 || offset + bytes > 4 + arguments) return false;
            }
        }
        return true;
    }

    /** `jp 0ffffh` is the lowering of LLVM `unreachable`; 0FFFFh is never executable
     *  code on the NGPC, so the path ends there without touching the stack. */
    static boolean isUnreachableTrap(Instruction n) {
        return n.op().equals("jp") && n.right().isEmpty() && n.left().equalsIgnoreCase("0ffffh");
    }

    /** Stack-depth map for a callee that may have multiple balanced `ret` exits. */
    static Map<Integer, Integer> calleeStackDepths(List<Instruction> code) {
        Map<String, Integer> labels = new HashMap<>();
        for (int i = 0; i < code.size(); i++) if (code.get(i).op().endsWith(":"))
            if (labels.put(code.get(i).op().replaceFirst(":$", ""), i) != null) return null;
        ArrayDeque<int[]> work = new ArrayDeque<>();
        Map<Integer, Integer> depths = new HashMap<>();
        work.add(new int[]{0, 0});
        while (!work.isEmpty()) {
            int[] state = work.removeFirst();
            int i = state[0], depth = state[1];
            if (i < 0 || i >= code.size() || depth < 0) return null;
            Integer prev = depths.putIfAbsent(i, depth);
            if (prev != null) { if (prev != depth) return null; continue; }
            Instruction n = code.get(i);
            if (n.op().equals("ret") && n.left().isEmpty()) {
                if (depth != 0) return null;
                continue;
            }
            if (n.op().equals("reti") || n.op().equals("retd")) return null;
            if (isUnreachableTrap(n)) continue;
            if (n.op().equals("push") || n.op().equals("pop")) {
                int w = registerBytes(n.left()).size();
                if (w == 0) return null;
                depth += n.op().equals("push") ? Math.max(w, 2) : -Math.max(w, 2);
            } else if (n.op().equals("pushw")) depth += 2;
            else if (n.op().equals("pushb")) depth += 1;
            else if (n.op().equals("ld") && !n.left().equals("xsp") && n.right().equals("xsp")) {
                // `ld reg, xsp` reads xsp without modifying it.
            } else if (n.left().equals("xsp") || n.right().equals("xsp")) {
                int adj = saveStackAdjustment(n);
                if (adj == 0) return null;
                depth -= adj;
            }
            if (n.op().matches("jr|jrl|jp|djnz")) {
                String tgt = n.right().isEmpty() ? n.left() : n.right();
                if (n.op().equals("jp") && n.right().isEmpty() && isGlobalName(tgt)) {
                    if (depth != 0) return null;
                    continue;
                }
                Integer target = labels.get(tgt);
                if (target == null) return null;
                work.add(new int[]{target, depth});
                if (n.right().isEmpty() && !n.op().equals("djnz")) continue;
            }
            work.add(new int[]{i + 1, depth});
        }
        return depths.isEmpty() ? null : depths;
    }

    /** CFG byte-level dead private stack-store elimination. Unlike whole-function
     * unread-slot checks, this removes dead stores into compacted slots reused later,
     * and treats unverified calls conservatively as read barriers on reachable paths. */
    private static int parseFrameAlloc(Instruction n) {
        if (n.op().equals("add") && n.left().equals("xsp") && n.right().matches("-\\d+")) {
            long v = -Long.parseLong(n.right());
            return v > 0 && v <= 32767 ? (int) v : 0;
        }
        if (n.op().equals("lda") && n.left().equals("xsp") && n.right().matches("xsp-\\d+")) {
            long v = Long.parseLong(n.right().substring(4));
            return v > 0 && v <= 32767 ? (int) v : 0;
        }
        if (n.op().equals("dec") && n.right().equals("xsp") && n.left().matches("[1-8]"))
            return Integer.parseInt(n.left());
        return 0;
    }

    private static final Pattern STACK_FREE_OPAQUE_OPS = Pattern.compile(
        "(?:inc|dec)[bw]|ldirw?|lddrw?|ldiw?|lddw?|ldc|bit|set|res|chg|tset|mul|muls|div|divs|cpl|neg|daa|scc|exts|extz|nop|ei|di|halt|swi|rlc|rrc|rl|rr|sla|sra|sll|srl");
    private static final Pattern STACK_REGISTER_TOKEN = Pattern.compile("(?<![\\w.$])(?:x?sp|[rq]sp\\d*)(?![\\w.$])");

    /** Instructions outside the dataflow recogniser that neither name the stack pointer
     *  nor move it. With an unescaped frame they cannot reach private frame slots. */
    static boolean frameOpaqueButStackFree(Instruction n, String core) {
        if (STACK_REGISTER_TOKEN.matcher(core).find()) return false;
        if (STACK_FREE_OPAQUE_OPS.matcher(n.op()).matches()) return true;
        // Auto-increment/decrement loads/stores through non-stack pointer registers: ld (xhl+), wa / ld (-xhl), wa
        if (n.op().matches("ld[bw]?") && (core.contains("+)") || core.contains("(-"))) return true;
        return false;
    }

    private static boolean isFrameRelease(Instruction n, int frame) {
        return n.equals(new Instruction("add", "xsp", Integer.toString(frame)))
            || n.equals(new Instruction("lda", "xsp", "xsp+" + frame))
            || (frame >= 1 && frame <= 8 && n.equals(new Instruction("inc", Integer.toString(frame), "xsp")));
    }

    /** Bytes released beyond {@code frame} by a merged frame/call-argument release
     *  (`add xsp,N`, `lda xsp,xsp+N`, or `inc N,xsp` with N >= frame), or -1 when {@code n} is no such release. */
    static int frameReleaseExtra(Instruction n, int frame) {
        String amount = n.op().equals("add") && n.left().equals("xsp") ? n.right()
            : n.op().equals("lda") && n.left().equals("xsp") && n.right().matches("xsp\\+\\d+") ? n.right().substring(4)
            : n.op().equals("inc") && n.right().equals("xsp") ? n.left() : null;
        if (amount == null || !amount.matches("\\d+")) return -1;
        long v = Long.parseLong(amount);
        return v >= frame && v <= 32767 ? (int) (v - frame) : -1;
    }

    private static String stackReleaseInstruction(int bytes) {
        return bytes <= 8 ? "inc " + bytes + ", xsp" : "add xsp, " + bytes;
    }

    /** Narrow 16-bit stack loads `ld wa|bc|de|hl, (xsp+N)` to 8-bit `ld a|c|e|l, (xsp+N)`
     *  when the high byte is dead on all outgoing paths. Stack memory is normal RAM and
     *  TLCS-900 is little-endian, so dropping the unused high-byte read is exact and
     *  unlocks byte store-forwarding and dead-stack-store elimination on adjacent bytes. */
    static List<String> narrowDeadHighByteStackLoads(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i < out.size(); i++) {
            Instruction n = parsedAt(out, i);
            if (!n.op().equals("ld") || !stackMemory(n.right())) continue;
            String reg = n.left();
            if (!reg.matches("wa|bc|de|hl")) continue;
            String high = reg.substring(0, 1);
            if (!lanesDeadAfterInFunction(out, i, registerBytes(high))) continue;
            out.set(i, emit(out.get(i), "ld " + lowByte(reg) + ", " + n.right()));
        }
        return out;
    }

    /** Eliminate redundant unsigned-add wraparound compares:
     *    ld saved, acc ; add acc, rhs ; [0..3 flag-neutral ld(s)] ; cp acc, saved ; jr|jrl|jp C|NC|ULT|UGE, tgt
     *  Because `add acc, rhs` already sets Carry C=1 iff `(acc_old + rhs) >= 2^W` iff `acc_new < acc_old`,
     *  the `cp acc, saved` produces the exact same Carry flag; when non-C flags are dead after the branch,
     *  `cp acc, saved` (and dead `ld saved, acc`) can be removed. */
    static List<String> eliminateUnsignedAddOverflowCompare(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i < out.size(); i++) {
            Instruction copy = parsedAt(out, i);
            if (!copy.op().equals("ld")) continue;
            String saved = copy.left(), acc = copy.right();
            int w = width(acc);
            if (w == 0 || width(saved) != w || saved.equals(acc)) continue;
            if (!acc.matches("[wabcdehl]|wa|bc|de|hl|xwa|xbc|xde|xhl")) continue;
            Set<String> accLanes = registerBytes(acc), savedLanes = registerBytes(saved);
            if (accLanes.isEmpty() || savedLanes.isEmpty() || !Collections.disjoint(accLanes, savedLanes)) continue;
            int addIdx = nextNonBlankInBlock(out, i);
            if (addIdx < 0) continue;
            Instruction add = parsedAt(out, addIdx);
            String addCore = coreLower(out.get(addIdx));
            if (!add.op().equals("add") || !add.left().equals(acc) || !dataflowInstruction(add, addCore)) continue;
            // Scan 0..3 flag-neutral ld instructions between add and cp.
            int cmpIdx = -1;
            int cur = addIdx;
            for (int step = 0; step <= 3; step++) {
                cur = nextNonBlankInBlock(out, cur);
                if (cur < 0) break;
                Instruction m = parsedAt(out, cur);
                if (m.op().equals("cp") && m.left().equals(acc) && m.right().equals(saved)) {
                    cmpIdx = cur;
                    break;
                }
                if (!m.op().equals("ld")) break;
                Set<String> dstLanes = registerBytes(m.left());
                if (!Collections.disjoint(dstLanes, accLanes) || !Collections.disjoint(dstLanes, savedLanes)) break;
            }
            if (cmpIdx < 0) continue;
            int brIdx = nextNonBlankInBlock(out, cmpIdx);
            if (brIdx < 0) continue;
            Instruction br = parsedAt(out, brIdx);
            if (!br.op().matches("jr|jrl|jp") || !br.left().matches("c|nc|ult|uge") || br.right().isEmpty()) continue;
            // Verify flags are dead on BOTH the fallthrough and the taken target of the branch.
            int fnStart = brIdx;
            while (fnStart >= 0 && !isGlobalLabelRaw(out.get(fnStart))) fnStart--;
            int fnEnd = brIdx + 1;
            while (fnEnd < out.size() && !isGlobalLabelRaw(out.get(fnEnd))) fnEnd++;
            int targetLine = -1;
            String targetLbl = br.right() + ":";
            for (int k = fnStart + 1; k < fnEnd; k++) {
                if (coreLower(out.get(k)).equals(targetLbl)) {
                    if (targetLine >= 0) { targetLine = -1; break; }
                    targetLine = k;
                }
            }
            if (targetLine < 0 || !flagsDeadAlongSuccessors(out, brIdx) || !flagsDeadAlongSuccessors(out, targetLine)) continue;
            removeInstruction(out, cmpIdx);
            if (lanesDeadAfterInFunction(out, i, savedLanes)) removeInstruction(out, i);
        }
        return out;
    }

    /** 1) Fold commutative `ld w, a; ld a, r; <op> a, w` (r in [bcdehl], w dead) -> `<op> a, r`.
     *  2) Retarget a short straight-line callee-saved/bank byte temporary `ld R, src` ... uses of R
     *     to caller-saved `w` when `w` is untouched across the window and both `w` and `R` are dead
     *     after the last use, allowing `removeUnusedRegisterSaves` to drop `push`/`pop`. */
    static List<String> promoteShortByteTempToW(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Set<String> wLane = registerBytes("w");
        // 1) Commutative byte ALU through dead w temporary: ld w, a ; ld a, r ; op a, w -> op a, r
        for (int i = 0; i < out.size(); i++) {
            Instruction s1 = parsedAt(out, i);
            if (!s1.equals(new Instruction("ld", "w", "a"))) continue;
            int i2 = nextNonBlankInBlock(out, i);
            if (i2 < 0) continue;
            Instruction s2 = parsedAt(out, i2);
            if (!s2.op().equals("ld") || !s2.left().equals("a") || !s2.right().matches("[bcdehl]")) continue;
            int i3 = nextNonBlankInBlock(out, i2);
            if (i3 < 0) continue;
            Instruction s3 = parsedAt(out, i3);
            if (!s3.op().matches("add|and|or|xor") || !s3.left().equals("a") || !s3.right().equals("w")) continue;
            if (!lanesDeadAfterInFunction(out, i3, wLane)) continue;
            out.set(i3, emit(out.get(i3), s3.op() + " a, " + s2.right()));
            removeInstruction(out, i2);
            removeInstruction(out, i);
        }
        // 2) Retarget short-lived callee-saved / bank byte temp R -> w.
        for (int start = out.size() - 1; start >= 0; start--) {
            if (!parsedAt(out, start).op().matches("_[\\w.$]+:")) continue;
            int end = start + 1;
            while (end < out.size() && !parsedAt(out, end).op().matches("_[\\w.$]+:")
                    && !parsedAt(out, end).op().equals("end")) end++;
            if (out.subList(Math.max(0, start - 3), end).stream()
                    .anyMatch(s -> s.startsWith(AsmOptimizer.PROTECTED_BEGIN) || s.startsWith(AsmOptimizer.PROTECTED_END)))
                continue;
            boolean stable = true;
            var funcLabels = new HashMap<String, Integer>();
            for (int k = start + 1; k < end; k++) {
                String kc = coreLower(out.get(k));
                if (hasUnstableBankOp(kc)) { stable = false; break; }
                if (kc.endsWith(":") && funcLabels.put(kc.substring(0, kc.length() - 1), k) != null) {
                    stable = false; break;
                }
            }
            if (!stable) continue;
            for (int i = start + 1; i < end; i++) {
                String defCore = coreLower(out.get(i));
                if (defCore.isEmpty()) continue;
                Instruction def = parseCore(defCore);
                String r = def.left(), src = def.right();
                if (!def.op().equals("ld")
                        || !(r.matches("[bcde]") || r.matches("r[wabcdehl][1-3]"))
                        || !dataflowInstruction(def, defCore)) continue;
                boolean validSrc = src.matches("[abcdehl]")
                    || src.matches("r[wabcdehl][1-3]")
                    || AsmOptimizer.parseAsmImmediate(src).stream().anyMatch(v -> v >= -128 && v <= 255)
                    || (src.startsWith("(") && src.endsWith(")"));
                if (!validSrc) continue;
                Set<String> rLane = registerBytes(r);
                Set<String> srcBytes = operandBytes(src);
                if (rLane.size() != 1 || !Collections.disjoint(rLane, srcBytes)) continue;
                for (String cand : new String[]{"w", "h", "l"}) {
                    Set<String> candLane = registerBytes(cand);
                    if (!Collections.disjoint(candLane, srcBytes)) continue;
                    var uses = new ArrayList<Integer>();
                    boolean aborted = false;
                    for (int j = i + 1; j < end; j++) {
                        String core = coreLower(out.get(j));
                        if (core.isEmpty()) continue;
                        Instruction n = parseCore(core);
                        if (n.op().endsWith(":")) break;
                        if (n.op().matches("jr|jrl|jp") && !n.right().isEmpty()) {
                            Integer tgtLine = funcLabels.get(n.right());
                            if (tgtLine != null
                                    && lanesDeadAfterInFunction(out, tgtLine, rLane)
                                    && lanesDeadAfterInFunction(out, tgtLine, candLane)) {
                                continue;
                            }
                            break;
                        }
                        Instruction eff = memoryImmediateEffect(n);
                        if (n.op().matches("jr|jrl|jp|djnz|call|calr|ret|reti")
                                || !dataflowInstruction(eff, core)
                                || n.op().matches("pushw?|pop|mul|muls|div|divs")
                                || !Collections.disjoint(operandBytes(core), candLane)) break;
                        Set<String> used = operandBytes(core);
                        if (Collections.disjoint(used, rLane)) continue;
                        // Pure read of R as RHS of byte LD/ALU into [abcdehl], RHS of byte memory store,
                        // LHS of byte compare, or RHS of BIT.
                        if (n.right().equals(r) && !n.left().equals(r)
                                && ((n.op().equals("ld") || n.op().matches("add|sub|and|or|xor|cp"))
                                        && n.left().matches("[abcdehl]")
                                    || n.op().equals("ld") && n.left().startsWith("(") && n.left().endsWith(")")
                                        && Collections.disjoint(operandBytes(n.left()), rLane)
                                    || n.op().equals("bit"))) {
                            uses.add(j);
                            continue;
                        }
                        if (n.op().equals("cp") && n.left().equals(r)
                                && (n.right().matches("[abcdehl]")
                                    || AsmOptimizer.parseAsmImmediate(n.right()).stream().anyMatch(v -> v >= -128 && v <= 255))) {
                            uses.add(j);
                            continue;
                        }
                        // Full overwrite of R ends its live range cleanly.
                        if (n.op().equals("ld") && n.left().equals(r) && Collections.disjoint(operandBytes(n.right()), rLane)) break;
                        aborted = true;
                        break;
                    }
                    if (aborted || uses.isEmpty()) continue;
                    int lastUse = uses.get(uses.size() - 1);
                    if (!lanesDeadAfterInFunction(out, lastUse, candLane)) continue;
                    if (!lanesDeadAfterInFunction(out, lastUse, rLane)) continue;
                    out.set(i, emit(out.get(i), "ld " + cand + ", " + rawOperand(out.get(i), 1)));
                    for (int u : uses) {
                        Instruction un = parsedAt(out, u);
                        if (un.right().equals(r)) {
                            out.set(u, emit(out.get(u), un.op() + " " + rawOperand(out.get(u), 0) + ", " + cand));
                        } else {
                            out.set(u, emit(out.get(u), un.op() + " " + cand + ", " + rawOperand(out.get(u), 1)));
                        }
                    }
                    break;
                }
            }
        }
        return out;
    }

    /** Promote a short-lived private byte stack spill `ld (xsp+N), r` ... `<op> d, (xsp+N)`
     *  to the caller-saved byte register `w` when `w` is untouched across the straight-line
     *  window and dead after the last use, and the stack byte is dead after the last use. */
    static List<String> promotePrivateByteSpillsToW(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)
                || !Boolean.parseBoolean(System.getProperty("ngpc.forwardStackStores", "true"))) return out;
        Pattern slotRef = Pattern.compile("\\(xsp\\+(\\d+)\\)");
        Set<String> wLane = registerBytes("w");
        for (int start = out.size() - 1; start >= 0; start--) {
            if (!parsedAt(out, start).op().matches("_[\\w.$]+:")) continue;
            int end = start + 1;
            while (end < out.size() && !parsedAt(out, end).op().matches("_[\\w.$]+:")
                    && !parsedAt(out, end).op().equals("end")) end++;
            if (out.subList(Math.max(0, start - 3), end).stream()
                    .anyMatch(s -> s.startsWith(AsmOptimizer.PROTECTED_BEGIN) || s.startsWith(AsmOptimizer.PROTECTED_END)))
                continue;
            for (int round = 0; round < 64; round++) {
                var positions = new ArrayList<Integer>();
                var code = new ArrayList<Instruction>();
                for (int i = start + 1; i < end; i++) {
                    String c = out.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                    if (c.isEmpty() || c.matches("[\\w.$]+\\s+(?:equ|eval)\\s+.+")) continue;
                    positions.add(i); code.add(parsedAt(out, i));
                }
                int saves = 0;
                while (saves < code.size() && code.get(saves).op().equals("push")
                        && registerBytes(code.get(saves).left()).size() >= 2) saves++;
                int last = code.size() - 1, release = last - saves - 1;
                if (release <= saves || !code.get(last).equals(new Instruction("ret", "", ""))) break;
                boolean mirrored = true;
                for (int k = 0; k < saves; k++)
                    if (!code.get(last - 1 - k).equals(new Instruction("pop", code.get(k).left(), ""))) mirrored = false;
                if (!mirrored) break;
                int frame = parseFrameAlloc(code.get(saves));
                if (frame <= 0 || !isFrameRelease(code.get(release), frame)) break;
                var depths = saveRemovalStackDepths(code, saves + 1, release);
                if (depths == null || depths.size() != release - saves - 1) break;
                int escaped = escapedFrameBytes(out, start, code, positions, saves, release, frame, depths);
                if (escaped < 0) break;
                int savedBytes = 0;
                for (int k = 0; k < saves; k++) savedBytes += registerBytes(code.get(k).left()).size();
                var labels = new HashMap<String, Integer>();
                boolean valid = true;
                for (int k = saves + 1; k < release; k++) {
                    Instruction n = code.get(k);
                    String raw = out.get(positions.get(k)).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                    if (raw.matches(".*\\b(?:sr|rfp|f)\\b.*") || raw.matches("(?:incf|decf|ldf|ex|exx)\\b.*")) {
                        valid = false; break;
                    }
                    if (n.op().endsWith(":")) {
                        if (labels.put(n.op().substring(0, n.op().length() - 1), k) != null) { valid = false; break; }
                        continue;
                    }
                    Matcher refs = slotRef.matcher(raw);
                    while (refs.find()) {
                        int off = Integer.parseInt(refs.group(1)) - depths.get(k);
                        int w = stackAccessWidth(n);
                        if (w == 0 || (off < frame + savedBytes + 4 && off + w > frame)) { valid = false; break; }
                    }
                    if (!valid) break;
                }
                if (!valid) break;
                var callCache = new HashMap<String, Boolean>();
                boolean changed = false;
                for (int k = saves + 1; k < release && !changed; k++) {
                    Instruction seed = code.get(k);
                    if (!seed.op().equals("ld") || !stackMemory(seed.left())
                            || !seed.right().matches("[abcdehl]")) continue;
                    int off = Integer.parseInt(seed.left().substring(5, seed.left().length() - 1));
                    int normal = off - depths.get(k);
                    if (normal < escaped || normal >= frame) continue;
                    var uses = new ArrayList<Integer>();
                    for (int j = k + 1; j < release; j++) {
                        Instruction n = code.get(j);
                        String raw = out.get(positions.get(j)).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                        if (n.op().endsWith(":") || n.op().matches("jr|jrl|jp|djnz|call|calr")
                                || !dataflowInstruction(n, raw)
                                || n.op().matches("pushw?|pop|mul|muls|div|divs")
                                || n.left().equals("xsp") || n.right().equals("xsp")
                                || !Collections.disjoint(operandBytes(raw), wLane)) break;
                        boolean matchedUse = false;
                        if (n.right().equals(seed.left())
                                && (n.op().equals("ld") || n.op().matches("add|sub|and|or|xor|cp"))
                                && n.left().matches("[abcdehl]")) {
                            uses.add(j);
                            matchedUse = true;
                        }
                        if (!matchedUse) {
                            boolean overlaps = false, pureOverwrite = false;
                            Matcher refs = slotRef.matcher(raw);
                            while (refs.find()) {
                                int m = Integer.parseInt(refs.group(1));
                                int w = stackAccessWidth(n);
                                if (w == 0 || (m < off + 1 && m + w > off)) {
                                    overlaps = true;
                                    if (n.op().equals("ld") && stackMemory(n.left()) && m == off && w == 1 && !n.right().equals(seed.left()))
                                        pureOverwrite = true;
                                }
                            }
                            if (overlaps) {
                                if (!pureOverwrite) uses.clear();
                                break;
                            }
                        }
                        if (n.op().matches("inc|dec|sla|srl|sra|scc") && n.right().startsWith("(")) break;
                        if (n.left().startsWith("(") && !n.op().matches("cp|bit")) {
                            if (!n.op().equals("ld")) break;
                            if (!stackMemory(n.left()) && !nonFrameAbsolute(n.left())) break;
                        }
                    }
                    if (uses.isEmpty()) continue;
                    int lastUse = uses.get(uses.size() - 1);
                    if (!lanesDeadAfterInFunction(out, positions.get(lastUse), wLane)) continue;
                    if (!privateStackBytesDead(out, code, positions, labels, depths, escaped, frame, release,
                            lastUse + 1, Set.of(normal), callCache)) continue;
                    out.set(positions.get(k), emit(out.get(positions.get(k)), "ld w, " + seed.right()));
                    for (int u : uses) {
                        Instruction un = code.get(u);
                        out.set(positions.get(u), emit(out.get(positions.get(u)), un.op() + " " + un.left() + ", w"));
                    }
                    changed = true;
                }
                if (!changed) break;
            }
        }
        return out;
    }

    static List<String> eliminateDeadPrivateStackStores(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Pattern slotRef = Pattern.compile("\\(xsp\\+(\\d+)\\)");
        for (int start = out.size() - 1; start >= 0; start--) {
            if (!parsedAt(out, start).op().matches("_[\\w.$]+:")) continue;
            int end = start + 1;
            while (end < out.size() && !parsedAt(out, end).op().matches("_[\\w.$]+:")
                    && !parsedAt(out, end).op().equals("end")) end++;
            var positions = new ArrayList<Integer>();
            var code = new ArrayList<Instruction>();
            for (int i = start + 1; i < end; i++) {
                String c = out.get(i).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (c.isEmpty() || c.matches("[\\w.$]+\\s+(?:equ|eval)\\s+.+")) continue;
                positions.add(i); code.add(parsedAt(out, i));
            }
            int saves = 0;
            while (saves < code.size() && code.get(saves).op().equals("push")
                    && registerBytes(code.get(saves).left()).size() >= 2) saves++;
            int last = code.size() - 1, release = last - saves - 1;
            if (release <= saves || !isFrameReturn(code.get(last))) continue;
            boolean mirrored = true;
            for (int k = 0; k < saves; k++)
                if (!code.get(last - 1 - k).equals(new Instruction("pop", code.get(k).left(), ""))) mirrored = false;
            if (!mirrored) continue;
            int frame = parseFrameAlloc(code.get(saves));
            int extra = frame <= 0 ? -1 : frameReleaseExtra(code.get(release), frame);
            if (extra < 0) continue;
            var depths = saveRemovalStackDepths(code, saves + 1, release, extra);
            if (depths == null || depths.size() != release - saves - 1) continue;
            int escaped = escapedFrameBytes(out, start, code, positions, saves, release, frame, depths);
            if (escaped < 0) continue;
            int savedBytes = 0;
            for (int k = 0; k < saves; k++) savedBytes += registerBytes(code.get(k).left()).size();
            var labels = new HashMap<String, Integer>();
            boolean validFrame = true;
            for (int k = saves + 1; k < release; k++) {
                Instruction n = code.get(k);
                String raw = out.get(positions.get(k)).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (n.op().endsWith(":")) {
                    if (labels.put(n.op().substring(0, n.op().length() - 1), k) != null) { validFrame = false; break; }
                    continue;
                }
                Matcher refs = slotRef.matcher(raw);
                while (refs.find()) {
                    int off = Integer.parseInt(refs.group(1)) - depths.get(k);
                    int w = stackAccessWidth(n);
                    if (w == 0 || (off < frame + savedBytes + 4 && off + w > frame)) { validFrame = false; break; }
                }
                if (!validFrame) break;
            }
            if (!validFrame) continue;
            var callCache = new HashMap<String, Boolean>();
            int bodyStart = saves + 1;
            int nInst = release - bodyStart;
            int nPriv = frame - escaped;
            if (nInst <= 0 || nPriv <= 0) continue;
            int[][] succs = new int[nInst][];
            BitSet[] gen = new BitSet[nInst];
            BitSet[] kill = new BitSet[nInst];
            boolean[] isPureStore = new boolean[nInst];
            int[] storeLo = new int[nInst];
            int[] storeHi = new int[nInst];
            for (int u = 0; u < nInst; u++) {
                int k = bodyStart + u;
                Instruction n = code.get(k);
                String op = n.op();
                if (op.endsWith(":")) {
                    succs[u] = new int[]{u + 1};
                    continue;
                }
                if (isUnreachableTrap(n)) { succs[u] = new int[0]; continue; }
                if (op.matches("jr|jrl|jp")) {
                    Integer target = labels.get(n.right().isEmpty() ? n.left() : n.right());
                    if (target == null || target < bodyStart || target > release) {
                        BitSet all = new BitSet(nPriv); all.set(0, nPriv);
                        gen[u] = all;
                        succs[u] = n.right().isEmpty() ? new int[0] : new int[]{u + 1};
                    } else {
                        int tu = target - bodyStart;
                        succs[u] = n.right().isEmpty() ? new int[]{tu} : new int[]{tu, u + 1};
                    }
                    continue;
                }
                succs[u] = new int[]{u + 1};
                if (op.matches("call|calr")) {
                    int args = depths.get(k);
                    String key = n.left() + ":" + args;
                    boolean safeCall = callCache.computeIfAbsent(key,
                        ignored -> callsUseOnlyStackArguments(out, n.left(), args, new HashSet<>()));
                    if (!safeCall) { BitSet all = new BitSet(nPriv); all.set(0, nPriv); gen[u] = all; }
                    continue;
                }
                String raw = coreLower(out.get(positions.get(k)));
                if (LDIR_OPS.matcher(op).matches() && LDIR_FORM.matcher(raw).matches()) continue;
                if (ROT_OPS.matcher(op).matches() && !n.right().startsWith("(") && !n.left().contains("xsp") && !n.right().contains("xsp")) continue;
                Instruction eff = memoryImmediateEffect(n);
                if (frameOpaqueButStackFree(n, raw)) continue;
                if (!dataflowInstruction(eff, raw) && !AsmOptimizerQAllocation.isExtraSafeDataflow(n, raw)) {
                    BitSet all = new BitSet(nPriv); all.set(0, nPriv); gen[u] = all;
                    continue;
                }
                if (!raw.contains("(xsp+")) continue;
                boolean pureStore = op.matches("ld|ldb|ldw") && stackMemory(n.left()) && !n.right().contains("xsp");
                Matcher refs = slotRef.matcher(raw);
                while (refs.find()) {
                    int off = Integer.parseInt(refs.group(1)) - depths.get(k);
                    int w = stackAccessWidth(n);
                    if (w == 0) {
                        BitSet all = new BitSet(nPriv); all.set(0, nPriv); gen[u] = all;
                        isPureStore[u] = false;
                        break;
                    }
                    if (off < frame && off + w > escaped) {
                        int lo = Math.max(escaped, off) - escaped;
                        int hi = Math.min(frame, off + w) - escaped;
                        if (pureStore && off >= escaped && off + w <= frame) {
                            if (kill[u] == null) kill[u] = new BitSet(nPriv);
                            kill[u].set(lo, hi);
                            isPureStore[u] = true;
                            storeLo[u] = lo;
                            storeHi[u] = hi;
                        } else {
                            if (gen[u] == null) gen[u] = new BitSet(nPriv);
                            gen[u].set(lo, hi);
                        }
                    }
                }
            }
            BitSet[] liveIn = new BitSet[nInst + 1];
            for (int u = 0; u <= nInst; u++) liveIn[u] = new BitSet(nPriv);
            BitSet tmp = new BitSet(nPriv);
            boolean changed = true;
            while (changed) {
                changed = false;
                for (int u = nInst - 1; u >= 0; u--) {
                    tmp.clear();
                    for (int s : succs[u]) tmp.or(liveIn[s]);
                    if (kill[u] != null) tmp.andNot(kill[u]);
                    if (gen[u] != null) tmp.or(gen[u]);
                    if (!tmp.equals(liveIn[u])) {
                        liveIn[u].clear();
                        liveIn[u].or(tmp);
                        changed = true;
                    }
                }
            }
            var drop = new ArrayList<Integer>();
            for (int u = 0; u < nInst; u++) {
                if (!isPureStore[u]) continue;
                tmp.clear();
                for (int s : succs[u]) tmp.or(liveIn[s]);
                int nextBit = tmp.nextSetBit(storeLo[u]);
                if (nextBit < 0 || nextBit >= storeHi[u]) drop.add(positions.get(bodyStart + u));
            }
            for (int idx = drop.size() - 1; idx >= 0; idx--) removeInstruction(out, drop.get(idx));
        }
        return out;
    }

    /** Fold 3-instruction in-place memory ALU read-modify-writes into a single TLCS-900/H
     *  memory-destination instruction:
     *    ld T, <mem> ; <op> T, <src> ; ld <mem>, T  ->  <op> <mem>, <src>   (reg RHS, 8/16/32-bit)
     *                                               or  <op>b|w <mem>, imm  (imm RHS, 8/16-bit)
     *    ld T, <mem> ; inc|dec N, T  ; ld <mem>, T  ->  inc|dec b|w N, <mem> (8/16-bit)
     *  Requires T dead after the store and <mem> non-MMIO (symbol, stack, or pointer indirect).
     *  Memory-destination ALU and INC/DEC preserve exact flag semantics of the register forms. */
    static List<String> foldMemoryAluRmw(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Pattern safeMem = Pattern.compile(
            "\\((?:_[\\w.$]+(?:[+-]\\d+)?|x(?:wa|bc|de|hl|ix|iy|iz|sp)(?:[+-]\\d+|\\+wa)?)\\)");
        for (int i = 0; i < out.size(); i++) {
            Instruction load = parsedAt(out, i);
            if (!load.op().equals("ld")) continue;
            String tmp = load.left(), mem = load.right();
            int bits = tmp.matches("[wabcdehl]") ? 8
                : tmp.matches("wa|bc|de|hl|ix|iy|iz") ? 16
                : tmp.matches("x(?:wa|bc|de|hl|ix|iy|iz)") ? 32 : 0;
            if (bits == 0 || !safeMem.matcher(mem).matches()) continue;
            Set<String> tmpLanes = registerBytes(tmp);
            if (!Collections.disjoint(tmpLanes, operandBytes(mem))) continue;
            int j = nextNonBlankInBlock(out, i);
            if (j < 0) continue;
            int k = nextNonBlankInBlock(out, j);
            if (k < 0) continue;
            Instruction op = parsedAt(out, j);
            Instruction store = parsedAt(out, k);
            if (!store.equals(new Instruction("ld", mem, tmp))) continue;
            if (!lanesDeadAfterInFunction(out, k, tmpLanes)) continue;
            String rawMem = rawOperand(out.get(i), 1);
            String replacement = null;
            if (op.op().matches("add|sub|and|or|xor") && op.left().equals(tmp)) {
                String src = op.right();
                OptionalLong imm = AsmOptimizer.parseAsmImmediate(src);
                if (imm.isPresent() && bits <= 16) {
                    long v = imm.getAsLong();
                    boolean inRange = bits == 8 ? (v >= -128 && v <= 255) : (v >= -32768 && v <= 65535);
                    if (inRange) {
                        if (op.op().matches("add|sub") && v >= 1 && v <= 8 && flagsDeadAlongSuccessors(out, k)) {
                            replacement = (op.op().equals("add") ? "inc" : "dec") + (bits == 8 ? "b " : "w ")
                                + v + ", " + rawMem;
                        } else {
                            replacement = op.op() + (bits == 8 ? "b " : "w ") + rawMem + ", " + rawOperand(out.get(j), 1);
                        }
                    }
                } else if (width(src) == bits && Collections.disjoint(tmpLanes, registerBytes(src))
                        && (bits == 8 ? src.matches("[wabcdehl]")
                            : bits == 16 ? src.matches("wa|bc|de|hl|ix|iy|iz")
                            : src.matches("x(?:wa|bc|de|hl|ix|iy|iz)"))) {
                    replacement = op.op() + " " + rawMem + ", " + src;
                }
            } else if (op.op().matches("inc|dec") && op.right().equals(tmp)
                    && op.left().matches("[1-8]") && bits <= 16) {
                replacement = op.op() + (bits == 8 ? "b " : "w ") + op.left() + ", " + rawMem;
            }
            if (replacement == null) continue;
            out.set(i, emit(out.get(i), replacement));
            removeInstruction(out, k);
            removeInstruction(out, j);
        }
        return out;
    }

    /** True when the instruction after {@code at} is a Z/NZ conditional jump and no other flag
     *  is read on either the fall-through or the taken path. */
    private static boolean onlyZeroFlagConsumed(List<String> lines, int at) {
        int j = nextNonBlankInBlock(lines, at);
        if (j < 0) return false;
        Instruction jump = parsedAt(lines, j);
        if (!jump.op().matches("jr|jrl|jp") || !jump.left().matches("z|nz") || jump.right().isEmpty()) return false;
        int start = functionStart(lines, at), end = functionEnd(lines, at), target = -1;
        if (start < 0) return false;
        for (int k = start + 1; k < end; k++) {
            if (coreLower(lines.get(k)).equals(jump.right() + ":")) {
                if (target >= 0) return false;
                target = k;
            }
        }
        return target >= 0 && flagsDeadAlongSuccessors(lines, j) && flagsDeadAlongSuccessors(lines, target);
    }

    /** LD T,(mem) ; INC|DEC N,T ; LD (mem),T ; OR T,T|AND T,T|CP T,0 ; J Z|NZ
     *    ->  INCB|DECB N,(mem) ; J Z|NZ   (T byte/word register, dead after the test)
     *  Memory INC/DEC sets Z from the stored result, which is what the test recomputes. */
    static List<String> foldMemoryIncDecZeroTest(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Pattern safeMem = Pattern.compile(
            "\\((?:_[\\w.$]+(?:[+-]\\d+)?|x(?:wa|bc|de|hl|ix|iy|iz)(?:[+-]\\d+)?)\\)");
        for (int i = out.size() - 1; i >= 0; i--) {
            Instruction load = parsedAt(out, i);
            if (!load.op().equals("ld")) continue;
            String tmp = load.left(), mem = load.right();
            boolean isByte = tmp.matches("[wabcdehl]");
            if (!isByte && !tmp.matches("wa|bc|de|hl")) continue;
            if (!safeMem.matcher(mem).matches()) continue;
            Set<String> lanes = registerBytes(tmp);
            if (!Collections.disjoint(lanes, operandBytes(mem))) continue;
            int j = nextNonBlankInBlock(out, i), k = j < 0 ? -1 : nextNonBlankInBlock(out, j);
            int t = k < 0 ? -1 : nextNonBlankInBlock(out, k);
            if (t < 0) continue;
            Instruction op = parsedAt(out, j), store = parsedAt(out, k), test = parsedAt(out, t);
            if (!op.op().matches("inc|dec") || !op.right().equals(tmp) || !op.left().matches("[1-8]")) continue;
            if (!store.equals(new Instruction("ld", mem, tmp))) continue;
            boolean isTest = (test.op().matches("or|and") && test.left().equals(tmp) && test.right().equals(tmp))
                || (test.op().equals("cp") && test.left().equals(tmp)
                    && AsmOptimizer.parseAsmImmediate(test.right()).orElse(-1) == 0);
            if (!isTest || !lanesDeadAfterInFunction(out, t, lanes) || !onlyZeroFlagConsumed(out, t)) continue;
            out.set(i, emit(out.get(i), op.op() + (isByte ? "b " : "w ") + op.left() + ", " + rawOperand(out.get(i), 1)));
            removeInstruction(out, t);
            removeInstruction(out, k);
            removeInstruction(out, j);
        }
        return out;
    }

    /** CP R,0FFh ; J Z|NZ  ->  INC 1,R ; J Z|NZ   (R a dead byte register, only Z consumed).
     *  R+1 is zero exactly when R == 0FFh; INC r is one byte shorter than CP r,#. */
    static List<String> foldCompareAllOnesToInc(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i < out.size(); i++) {
            Instruction cp = parsedAt(out, i);
            if (!cp.op().equals("cp") || !cp.left().matches("[wabcdehl]")) continue;
            OptionalLong imm = AsmOptimizer.parseAsmImmediate(cp.right());
            if (imm.isEmpty() || (imm.getAsLong() & 0xff) != 0xff || imm.getAsLong() < -1 || imm.getAsLong() > 255) continue;
            if (!lanesDeadAfterInFunction(out, i, registerBytes(cp.left())) || !onlyZeroFlagConsumed(out, i)) continue;
            out.set(i, emit(out.get(i), "inc 1, " + rawOperand(out.get(i), 0)));
        }
        return out;
    }

    /** Remove `or R,R` / `and R,R` / `cp R,0` whose flags are already present: a forward
     *  must-dataflow over the function tracks which test results the flags currently hold
     *  (and register copies, so `ld a,b; or a,a` matches an earlier test of b). Only
     *  flag-preserving moves, pushes and jumps keep facts; everything else kills them.
     *  A copy feeding a removed test is deleted when its destination becomes dead. */
    static List<String> eliminateIncDecZeroComparisons(List<String> lines) {
        var out = workingCopy(lines);
        for (int i = out.size() - 1; i >= 0; i--) {
            Instruction update = parsedAt(out, i);
            if (!update.op().matches("inc|dec|incb|decb")) continue;
            long count = AsmOptimizer.parseAsmImmediate(update.left()).orElse(-1);
            if (count < 1 || count > 8) continue;
            String operand = update.right();
            boolean memory = operand.startsWith("(") && operand.endsWith(")");
            // Unsuffixed memory INC/DEC defaults to byte; wide registers do not set Z.
            if (!memory && width(operand) != 8) continue;
            // Auto-update addressing changes the address between the two accesses.
            if (memory && (operand.contains("++") || operand.contains("--")
                    || operand.matches(".*[+-]\\).*") || operand.matches("\\([+-].*"))) continue;
            int testAt = nextNonBlankInBlock(out, i);
            if (testAt < 0) continue;
            Instruction test = parsedAt(out, testAt);
            if (!(test.op().equals("cp") || memory && test.op().equals("cpb"))
                    || !test.left().equals(operand)
                    || AsmOptimizer.parseAsmImmediate(test.right()).orElse(-1) != 0
                    || !onlyZeroFlagConsumed(out, testAt)) continue;
            removeInstruction(out, testAt);
        }
        return out;
    }

    static List<String> eliminateRedundantZeroTests(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        List<int[]> removals = new ArrayList<>();
        boolean fenced = false;
        for (int start = 0; start < out.size(); start++) {
            String raw = out.get(start);
            if (raw.startsWith(AsmOptimizer.PROTECTED_BEGIN)) { fenced = true; continue; }
            if (raw.startsWith(AsmOptimizer.PROTECTED_END)) { fenced = false; continue; }
            if (fenced || !isGlobalLabelRaw(raw)) continue;
            int end = start + 1;
            while (end < out.size() && !isGlobalLabelRaw(out.get(end))
                    && !out.get(end).startsWith(AsmOptimizer.PROTECTED_BEGIN)
                    && !out.get(end).startsWith(AsmOptimizer.PROTECTED_END)) end++;
            redundantZeroTestsIn(out, start, end, countIdentLines(out.subList(start, end), true), removals);
            start = end - 1;
        }
        // Each removed test leaves machine state unchanged, so all proofs stay valid together.
        removals.sort((x, y) -> Integer.compare(y[0], x[0]));
        for (int[] r : removals) {
            removeInstruction(out, r[0]);
            if (r[1] < 0) continue;
            Instruction copy = parsedAt(out, r[1]);
            if (copy.op().equals("ld") && lanesDeadAfterInFunction(out, r[1], registerBytes(copy.left())))
                removeInstruction(out, r[1]);
        }
        return out;
    }

    private static String zeroTestKind(Instruction n) {
        if (registerBytes(n.left()).isEmpty()) return null;
        if (n.op().matches("or|and") && n.left().equals(n.right())) return n.op();
        if (n.op().equals("cp") && AsmOptimizer.parseAsmImmediate(n.right()).orElse(-1) == 0) return "cp0";
        return null;
    }

    private static void redundantZeroTestsIn(List<String> lines, int start, int end,
            Map<String, Integer> tokenLines, List<int[]> removals) {
        List<Integer> code = new ArrayList<>();
        Map<String, Integer> labelAt = new HashMap<>();
        for (int i = start + 1; i < end; i++) {
            String core = coreLower(lines.get(i));
            if (core.isEmpty()) continue;
            if (core.endsWith(":")) {
                if (labelAt.put(core.substring(0, core.length() - 1), code.size()) != null) return;
                continue;
            }
            code.add(i);
        }
        int n = code.size();
        if (n == 0) return;
        List<List<Integer>> succs = new ArrayList<>();
        Map<String, Integer> jumpsTo = new HashMap<>();
        for (int k = 0; k < n; k++) {
            Instruction in = parsedAt(lines, code.get(k));
            List<Integer> s = new ArrayList<>();
            String op = in.op();
            if (op.matches("jr|jrl|jp|djnz")) {
                String target = in.right().isEmpty() ? in.left() : in.right();
                if (target.startsWith("(")) return;
                Integer t = labelAt.get(target);
                if (t != null && t < n) { s.add(t); jumpsTo.merge(target, 1, Integer::sum); }
                else if (t != null) jumpsTo.merge(target, 1, Integer::sum);
                if (!in.right().isEmpty() && k + 1 < n) s.add(k + 1);
            } else if (!op.matches("ret|reti|retd|halt") && k + 1 < n) {
                s.add(k + 1);
            }
            succs.add(s);
        }
        // Labels reachable from outside the function's own jumps act as entries.
        boolean[] entry = new boolean[n + 1];
        entry[0] = true;
        for (var e : labelAt.entrySet())
            if (e.getValue() < n && tokenLines.getOrDefault(e.getKey(), 0) != jumpsTo.getOrDefault(e.getKey(), 0) + 1) entry[e.getValue()] = true;
        List<Set<String>> in = new ArrayList<>();
        for (int k = 0; k < n; k++) in.add(entry[k] ? new HashSet<>() : null);
        Set<String>[] outFacts = new Set[n];
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int k = 0; k < n; k++) {
                if (in.get(k) == null) continue;
                Set<String> f = zeroTestTransfer(lines, code.get(k), in.get(k));
                if (f.equals(outFacts[k])) continue;
                outFacts[k] = f;
                for (int s : succs.get(k)) {
                    Set<String> cur = in.get(s);
                    if (cur == null) { in.set(s, new HashSet<>(f)); changed = true; }
                    else if (cur.retainAll(f)) changed = true;
                }
            }
        }
        for (int k = 0; k < n; k++) {
            Set<String> f = in.get(k);
            if (f == null) continue;
            Instruction t = parsedAt(lines, code.get(k));
            String kind = zeroTestKind(t);
            if (kind == null || !f.contains(kind + ":" + t.left())) continue;
            int copy = -1;
            if (k > 0 && !labelBetween(lines, code.get(k - 1), code.get(k))) {
                Instruction prev = parsedAt(lines, code.get(k - 1));
                if (prev.op().equals("ld") && prev.left().equals(t.left()) && !registerBytes(prev.right()).isEmpty())
                    copy = code.get(k - 1);
            }
            removals.add(new int[] {code.get(k), copy});
        }
    }

    private static boolean labelBetween(List<String> lines, int from, int to) {
        for (int i = from + 1; i < to; i++) if (coreLower(lines.get(i)).endsWith(":")) return true;
        return false;
    }

    private static Set<String> zeroTestTransfer(List<String> lines, int at, Set<String> facts) {
        Instruction n = parsedAt(lines, at);
        String core = coreLower(lines.get(at));
        String kind = zeroTestKind(n);
        if (kind != null) {
            Set<String> f = new HashSet<>();
            f.add(kind + ":" + n.left());
            for (String fact : facts) {
                if (!fact.startsWith("eq:")) continue;
                f.add(fact);
                String[] p = fact.split(":");
                if (p[1].equals(n.left())) f.add(kind + ":" + p[2]);
            }
            return f;
        }
        String op = n.op();
        if (core.matches(".*\\((?:-[^)]*|[^)]*[+-])\\).*")) return new HashSet<>();
        if (op.matches("jr|jrl|jp|djnz|push|pushw|nop") || op.matches("ldb|ldw") && n.left().startsWith("(")) {
            if (op.equals("djnz")) return killFacts(facts, registerBytes(n.right().isEmpty() ? "b" : n.left()));
            return facts;
        }
        if (!op.matches("ld|lda|extz|exts|pop")) return new HashSet<>();
        if (n.left().startsWith("(")) return facts;
        Set<String> written = registerBytes(n.left());
        if (written.isEmpty()) return new HashSet<>();
        Set<String> f = killFacts(facts, written);
        if (op.equals("ld") && !registerBytes(n.right()).isEmpty()
                && registerBytes(n.right()).size() == written.size() && Collections.disjoint(written, registerBytes(n.right()))) {
            f.add("eq:" + n.left() + ":" + n.right());
            for (String fact : facts) {
                String[] p = fact.split(":");
                if (p.length == 2 && p[1].equals(n.right())) f.add(p[0] + ":" + n.left());
            }
        }
        return f;
    }

    private static Set<String> killFacts(Set<String> facts, Set<String> written) {
        Set<String> f = new HashSet<>();
        for (String fact : facts) {
            String[] p = fact.split(":");
            boolean hit = false;
            for (int i = 1; i < p.length; i++) if (!Collections.disjoint(registerBytes(p[i]), written)) hit = true;
            if (!hit) f.add(fact);
        }
        return f;
    }

    /** Cross-jump duplicate return tails: a label-headed block that is only entered by
     *  jumps, ends in `ret` and equals the last instructions of another return path is
     *  deleted and its jumps retargeted to that tail (labelled if needed). */
    static List<String> mergeDuplicateReturnTails(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        boolean again = true;
        int fresh = 0;
        while (again) {
            again = false;
            boolean fenced = false;
            int fnStart = -1;
            for (int l = 0; l < out.size() && !again; l++) {
                String raw = out.get(l);
                if (raw.startsWith(AsmOptimizer.PROTECTED_BEGIN)) { fenced = true; continue; }
                if (raw.startsWith(AsmOptimizer.PROTECTED_END)) { fenced = false; fnStart = -1; continue; }
                if (isGlobalLabelRaw(raw)) { fnStart = l; continue; }
                String core = coreLower(raw);
                if (fenced || fnStart < 0 || !core.startsWith(".") || !core.endsWith(":")) continue;
                String label = core.substring(0, core.length() - 1);
                int prev = l - 1;
                while (prev > fnStart && coreLower(out.get(prev)).isEmpty()) prev--;
                if (prev <= fnStart) continue;
                Instruction p = parsedAt(out, prev);
                if (coreLower(out.get(prev)).endsWith(":")
                        || !(p.op().matches("ret|reti|retd") || p.op().matches("jr|jrl|jp") && p.right().isEmpty())) continue;
                List<Integer> body = new ArrayList<>();
                int k = l + 1;
                for (; k < out.size() && !isGlobalLabelRaw(out.get(k)); k++) {
                    String c = coreLower(out.get(k));
                    if (c.isEmpty()) continue;
                    if (c.endsWith(":")) break;
                    body.add(k);
                    if (c.equals("ret") || parsedAt(out, k).op().matches("reti|retd|jr|jrl|jp") && parsedAt(out, k).right().isEmpty()) break;
                }
                if (body.size() < 2 || !coreLower(out.get(body.get(body.size() - 1))).equals("ret")) continue;
                int fnEnd = k;
                while (fnEnd < out.size() && !isGlobalLabelRaw(out.get(fnEnd))
                        && !out.get(fnEnd).startsWith(AsmOptimizer.PROTECTED_BEGIN)) fnEnd++;
                List<Integer> jumps = new ArrayList<>();
                boolean onlyJumps = true;
                for (int j = fnStart + 1; j < fnEnd; j++) {
                    Instruction n = parsedAt(out, j);
                    if (!n.op().matches("jr|jrl|jp|djnz")) continue;
                    String target = n.right().isEmpty() ? n.left() : n.right();
                    if (!target.equals(label)) continue;
                    if (n.op().equals("djnz")) onlyJumps = false;
                    jumps.add(j);
                }
                // Local labels are scoped to their function, so count references there.
                if (!onlyJumps || jumps.isEmpty()
                        || countIdentLines(out.subList(fnStart, fnEnd), true).getOrDefault(label, 0) != jumps.size() + 1) continue;
                int match = findReturnTail(out, fnStart, fnEnd, body, l);
                if (match < 0) continue;
                String target = labelBefore(out, match, fnStart);
                if (target == null) {
                    target = ".Ltail_" + label.substring(1).replaceAll("[^\\w]", "_") + "_" + (fresh++);
                    out.add(match, target + ":");
                    final int ins = match;
                    jumps.replaceAll(j -> j >= ins ? j + 1 : j);
                    if (l >= match) { l++; for (int b = 0; b < body.size(); b++) body.set(b, body.get(b) + 1); }
                }
                for (int j : jumps) {
                    Instruction n = parsedAt(out, j);
                    String op = n.op().equals("jr") ? "jrl" : n.op();
                    out.set(j, emit(out.get(j), op + " " + (n.right().isEmpty() ? target : rawOperand(out.get(j), 0) + ", " + target)));
                }
                for (int b = body.size() - 1; b >= 0; b--) out.remove((int) body.get(b));
                out.remove(l);
                again = true;
            }
        }
        return out;
    }

    /** Start line of a `ret`-ending instruction sequence outside [label..body] equal to body, or -1. */
    private static int findReturnTail(List<String> lines, int fnStart, int fnEnd, List<Integer> body, int labelLine) {
        int last = body.get(body.size() - 1);
        for (int r = fnStart + 1; r < fnEnd; r++) {
            if (r >= labelLine && r <= last) continue;
            if (!coreLower(lines.get(r)).equals("ret")) continue;
            int at = r, b = body.size() - 1;
            boolean ok = true;
            while (b >= 0) {
                String c = coreLower(lines.get(at));
                if (c.isEmpty()) { at--; if (at <= fnStart) { ok = false; break; } continue; }
                if (c.endsWith(":") || !c.equals(coreLower(lines.get(body.get(b))))
                        || at >= labelLine && at <= last) { ok = false; break; }
                b--;
                if (b >= 0) { at--; if (at <= fnStart) { ok = false; break; } }
            }
            if (ok) return at;
        }
        return -1;
    }

    private static String labelBefore(List<String> lines, int at, int fnStart) {
        for (int i = at - 1; i > fnStart; i--) {
            String c = coreLower(lines.get(i));
            if (c.isEmpty()) continue;
            if (c.startsWith(".") && c.endsWith(":")) return rawCoreLabel(lines.get(i));
            return null;
        }
        return null;
    }

    private static String rawCoreLabel(String raw) {
        String c = raw.split(";", 2)[0].strip();
        return c.substring(0, c.length() - 1);
    }

    /** Re-emit a straight run of constant stores through one base register `(xR+K)`
     *  grouped by value: each distinct register value is loaded once, equal adjacent
     *  byte pairs become word stores, and singletons use immediate stores. The run may
     *  contain only immediate register loads and stores of known constants; the result
     *  is emitted only when smaller, and final register values are preserved where live. */
    static List<String> regroupConstantStores(List<String> lines) {
        List<String> out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Pattern mem = Pattern.compile("\\((x(?:bc|de|hl|ix|iy|iz))(?:[+-]\\d+)?\\)");
        String[][] pairs = {{"w", "a"}, {"b", "c"}, {"d", "e"}, {"h", "l"}};
        boolean fenced = false;
        int fnStart = -1;
        for (int i = 0; i < out.size(); i++) {
            String raw = out.get(i);
            if (raw.startsWith(AsmOptimizer.PROTECTED_BEGIN)) { fenced = true; continue; }
            if (raw.startsWith(AsmOptimizer.PROTECTED_END)) { fenced = false; fnStart = -1; continue; }
            if (isGlobalLabelRaw(raw)) { fnStart = i; continue; }
            if (fenced || fnStart < 0 || !mem.matcher(parsedAt(out, i).left()).matches()) continue;
            // Grow a run from this store while every store's value is a known constant.
            Map<String, Integer> lanes = lanesKnownBefore(out, fnStart, i);
            String base = null;
            int runEnd = -1, stores = 0;
            for (int j = i; j < out.size(); j++) {
                String core = coreLower(out.get(j));
                if (core.isEmpty()) continue;
                Instruction n = parsedAt(out, j);
                Matcher m = mem.matcher(n.left());
                if (m.matches() && (base == null || base.equals(m.group(1)))) {
                    boolean known = n.op().matches("ldb|ldw") && AsmOptimizer.parseAsmImmediate(n.right()).isPresent()
                        || n.op().equals("ld") && n.right().matches("[wabcdehl]|wa|bc|de|hl")
                            && lanesOf(n.right()).stream().allMatch(lanes::containsKey);
                    if (!known) break;
                    base = m.group(1);
                    stores++;
                    runEnd = j;
                    continue;
                }
                if (n.op().equals("ld") && n.left().matches("[wabcdehl]|wa|bc|de|hl")
                        && AsmOptimizer.parseAsmImmediate(n.right()).isPresent()
                        && (base == null || Collections.disjoint(registerBytes(n.left()), registerBytes(base)))) {
                    long v = AsmOptimizer.parseAsmImmediate(n.right()).getAsLong();
                    List<String> ls = lanesOf(n.left());
                    if (ls.size() == 2) { lanes.put(ls.get(0), (int) (v >> 8) & 0xff); lanes.put(ls.get(1), (int) v & 0xff); }
                    else lanes.put(ls.get(0), (int) v & 0xff);
                    continue;
                }
                break;
            }
            if (stores < 3) continue;
            int delta = regroupRun(out, fnStart, i, runEnd, base, pairs);
            i = delta == Integer.MIN_VALUE ? runEnd : runEnd + delta;
        }
        return out;
    }
    private static List<String> lanesOf(String reg) {
        return switch (reg) {
            case "wa" -> List.of("w", "a");
            case "bc" -> List.of("b", "c");
            case "de" -> List.of("d", "e");
            case "hl" -> List.of("h", "l");
            default -> List.of(reg);
        };
    }

    /** Returns the line-count change, or Integer.MIN_VALUE when the run is left alone. */
    private static int regroupRun(List<String> out, int fnStart, int runStart, int runEnd, String base, String[][] pairs) {
        // Constant base addresses may be device registers: keep their access order.
        int fnEnd = runEnd + 1;
        while (fnEnd < out.size() && !isGlobalLabelRaw(out.get(fnEnd))) fnEnd++;
        for (int j = fnStart + 1; j < fnEnd; j++) {
            Instruction n = parsedAt(out, j);
            if (n.op().matches("ld|lda") && !Collections.disjoint(registerBytes(n.left()), registerBytes(base))
                    && AsmOptimizer.parseAsmImmediate(n.right()).isPresent()) return Integer.MIN_VALUE;
        }
        // Replay the run on lane values (start: unknown) and memory bytes.
        Map<String, Integer> lanes = new HashMap<>();
        Set<String> written = new LinkedHashSet<>();
        TreeMap<Integer, Integer> memory = new TreeMap<>();
        Set<Integer> wordOrigin = new HashSet<>();
        int origBytes = 0, origCount = 0;
        Pattern memPat = Pattern.compile("\\((x(?:bc|de|hl|ix|iy|iz))(?:([+-])(\\d+))?\\)");
        // Lanes known before the run (needed by its stores) are reconstructed by scanning back.
        Map<String, Integer> before = lanesKnownBefore(out, fnStart, runStart);
        lanes.putAll(before);
        for (int j = runStart; j <= runEnd; j++) {
            if (coreLower(out.get(j)).isEmpty()) continue;
            Instruction n = parsedAt(out, j);
            origCount++;
            Matcher m = memPat.matcher(n.left());
            if (m.matches()) {
                int k = m.group(3) == null ? 0 : Integer.parseInt(m.group(3)) * (m.group(2).equals("-") ? -1 : 1);
                List<Integer> bytes = new ArrayList<>();
                if (n.op().matches("ldb|ldw")) {
                    long v = AsmOptimizer.parseAsmImmediate(n.right()).getAsLong();
                    bytes.add((int) v & 0xff);
                    if (n.op().equals("ldw")) bytes.add((int) (v >> 8) & 0xff);
                    origBytes += n.op().equals("ldw") ? 5 : 4;
                } else {
                    List<String> ls = lanesOf(n.right());
                    for (int b = ls.size() - 1; b >= 0; b--) {
                        Integer v = lanes.get(ls.get(b));
                        if (v == null) return Integer.MIN_VALUE;
                        bytes.add(v);
                    }
                    origBytes += 3;
                }
                if (bytes.size() == 2) wordOrigin.add(k);
                for (int b = 0; b < bytes.size(); b++) memory.put(k + b, bytes.get(b));
            } else {
                long v = AsmOptimizer.parseAsmImmediate(n.right()).getAsLong();
                List<String> ls = lanesOf(n.left());
                if (ls.size() == 2) { lanes.put(ls.get(0), (int) (v >> 8) & 0xff); lanes.put(ls.get(1), (int) v & 0xff); origBytes += 3; }
                else { lanes.put(ls.get(0), (int) v & 0xff); origBytes += 2; }
                written.addAll(ls);
            }
        }
        if (memory.size() < 3) return Integer.MIN_VALUE;
        // Working pair: the first pair the run writes; it must not overlap the base.
        String[] pair = null;
        for (String w : written) for (String[] p : pairs) if (pair == null && (p[0].equals(w) || p[1].equals(w))) pair = p;
        if (pair == null) return Integer.MIN_VALUE;
        String pairName = pair[0] + pair[1];
        if (!Collections.disjoint(registerBytes(pairName), registerBytes(base))) return Integer.MIN_VALUE;
        // Words: even offsets whose two bytes are equal, or that were stored as a word.
        TreeMap<Integer, Integer> words = new TreeMap<>();
        TreeMap<Integer, Integer> bytes = new TreeMap<>(memory);
        for (int k : new ArrayList<>(memory.keySet())) {
            if (Math.floorMod(k, 2) != 0 || !bytes.containsKey(k) || !bytes.containsKey(k + 1)) continue;
            int lo = bytes.get(k), hi = bytes.get(k + 1);
            if (lo != hi && !wordOrigin.contains(k)) continue;
            words.put(k, lo | hi << 8);
            bytes.remove(k);
            bytes.remove(k + 1);
        }
        Integer finalHi = lanes.get(pair[0]), finalLo = lanes.get(pair[1]);
        LinkedHashMap<Integer, List<Integer>> wordGroups = new LinkedHashMap<>();
        for (var e : words.entrySet()) wordGroups.computeIfAbsent(e.getValue(), v -> new ArrayList<>()).add(e.getKey());
        List<Integer> wordOrder = new ArrayList<>(wordGroups.keySet());
        Integer finalWord = finalHi != null && finalLo != null ? (finalHi << 8 | finalLo) : null;
        wordOrder.sort(Comparator.comparing(v -> v.equals(finalWord) ? 1 : 0));
        List<String> emitted = new ArrayList<>();
        int newBytes = 0;
        Integer curHi = before.get(pair[0]), curLo = before.get(pair[1]);
        boolean hiWritten = false, loWritten = false;
        for (int v : wordOrder) {
            List<Integer> ks = wordGroups.get(v);
            List<Integer> loBytes = new ArrayList<>(), hiBytes = new ArrayList<>();
            for (var e : bytes.entrySet()) {
                if (e.getValue() == (v & 0xff)) loBytes.add(e.getKey());
                else if (e.getValue() == (v >> 8 & 0xff)) hiBytes.add(e.getKey());
            }
            if (ks.size() + loBytes.size() + hiBytes.size() < 2) {
                emitted.add("ldw " + memOperand(base, ks.get(0)) + ", " + hexImm(v, 4));
                newBytes += 5;
                continue;
            }
            emitted.add("ld " + pairName + ", " + hexImm(v, 4));
            newBytes += 3;
            curHi = v >> 8 & 0xff; curLo = v & 0xff; hiWritten = loWritten = true;
            for (int k : ks) { emitted.add("ld " + memOperand(base, k) + ", " + pairName); newBytes += 3; }
            for (int k : loBytes) { emitted.add("ld " + memOperand(base, k) + ", " + pair[1]); newBytes += 3; bytes.remove(k); }
            for (int k : hiBytes) { emitted.add("ld " + memOperand(base, k) + ", " + pair[0]); newBytes += 3; bytes.remove(k); }
        }
        LinkedHashMap<Integer, List<Integer>> byteGroups = new LinkedHashMap<>();
        for (var e : bytes.entrySet()) byteGroups.computeIfAbsent(e.getValue(), v -> new ArrayList<>()).add(e.getKey());
        List<Integer> byteOrder = new ArrayList<>(byteGroups.keySet());
        final Integer fLo = finalLo;
        byteOrder.sort(Comparator.comparing(v -> v.equals(fLo) ? 1 : 0));
        for (int v : byteOrder) {
            List<Integer> ks = byteGroups.get(v);
            boolean inReg = curLo != null && curLo == v;
            if (!inReg && ks.size() < 2) {
                emitted.add("ldb " + memOperand(base, ks.get(0)) + ", " + hexImm(v, 2));
                newBytes += 4;
                continue;
            }
            if (!inReg) { emitted.add("ld " + pair[1] + ", " + hexImm(v, 2)); newBytes += 2; curLo = v; loWritten = true; }
            for (int k : ks) { emitted.add("ld " + memOperand(base, k) + ", " + pair[1]); newBytes += 3; }
        }
        // Final register state: every lane the original or new code wrote must match where live.
        Map<String, Integer> newFinal = new HashMap<>(before);
        if (hiWritten) newFinal.put(pair[0], curHi);
        if (loWritten) newFinal.put(pair[1], curLo);
        Set<String> touched = new LinkedHashSet<>(written);
        if (hiWritten) touched.add(pair[0]);
        if (loWritten) touched.add(pair[1]);
        List<String> restore = new ArrayList<>();
        for (String lane : touched) {
            Integer want = written.contains(lane) ? lanes.get(lane) : before.get(lane);
            Integer have = (lane.equals(pair[0]) && hiWritten) || (lane.equals(pair[1]) && loWritten) ? newFinal.get(lane) : before.get(lane);
            boolean laneWrittenNew = (lane.equals(pair[0]) && hiWritten) || (lane.equals(pair[1]) && loWritten);
            if (!laneWrittenNew && written.contains(lane) || laneWrittenNew && !Objects.equals(want, have)) {
                if (lanesDeadAfterInFunction(out, runEnd, registerBytes(lane))) continue;
                if (want == null) return Integer.MIN_VALUE;
                restore.add("ld " + lane + ", " + hexImm(want, 2));
                newBytes += 2;
            }
        }
        emitted.addAll(restore);
        if (newBytes > origBytes || newBytes == origBytes && emitted.size() >= origCount) return Integer.MIN_VALUE;
        int removed = runEnd - runStart + 1;
        for (int j = runEnd; j >= runStart; j--) out.remove(j);
        for (int e = emitted.size() - 1; e >= 0; e--) out.add(runStart, "\t" + emitted.get(e));
        return emitted.size() - removed;
    }

    /** Constant byte lanes established by `ld R,imm` in the same block before `at`,
     *  invalidated by any other write to them. */
    private static Map<String, Integer> lanesKnownBefore(List<String> lines, int fnStart, int at) {
        int blockStart = at - 1;
        while (blockStart > fnStart && !coreLower(lines.get(blockStart)).endsWith(":")) blockStart--;
        Map<String, Integer> known = new HashMap<>();
        for (int j = blockStart + 1; j < at; j++) {
            String core = coreLower(lines.get(j));
            if (core.isEmpty()) continue;
            Instruction n = parsedAt(lines, j);
            if (n.op().matches("call|calr|swi|ldir|ldirw|lddr|lddrw|ex|halt")
                    || core.matches(".*\\((?:-[^)]*|[^)]*[+-])\\).*") && !n.left().startsWith("(")) { known.clear(); continue; }
            if (n.left().startsWith("(") && n.op().matches("ld|ldb|ldw") || n.op().matches("push|pushw|cp|cpb|cpw|nop|jr|jrl|jp")) continue;
            Set<String> w = n.op().matches("ld|lda|extz|exts|pop") ? registerBytes(n.left()) : null;
            if (w == null || w.isEmpty()) { known.clear(); continue; }
            known.keySet().removeIf(k -> !Collections.disjoint(registerBytes(k), w));
            if (n.op().equals("ld") && n.left().matches("[wabcdehl]|wa|bc|de|hl") && AsmOptimizer.parseAsmImmediate(n.right()).isPresent()) {
                long v = AsmOptimizer.parseAsmImmediate(n.right()).getAsLong();
                List<String> ls = lanesOf(n.left());
                if (ls.size() == 2) { known.put(ls.get(0), (int) (v >> 8) & 0xff); known.put(ls.get(1), (int) v & 0xff); }
                else known.put(ls.get(0), (int) v & 0xff);
            }
        }
        return known;
    }

    private static String memOperand(String base, int k) {
        return "(" + base + (k < 0 ? "-" + (-k) : "+" + k) + ")";
    }

    private static String hexImm(int v, int digits) {
        v &= digits == 2 ? 0xff : 0xffff;
        if (v < 10) return Integer.toString(v);
        String h = Integer.toHexString(v);
        return Character.isDigit(h.charAt(0)) ? h + "h" : "0" + h + "h";
    }

    /** LD R,(mem) ; PUSH R  ->  PUSHW (mem)   (R 16-bit and dead afterwards)
     *  A pushed word argument that lives in memory needs no register: one instruction and one byte fewer,
     *  15 modeled cycles. SP-relative sources are excluded (the address would be computed against a
     *  moving SP), as are 32-bit values (two PUSHW cost more than LD + PUSH). Flags are untouched. */
    static List<String> foldPushMemory(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Pattern source = Pattern.compile(
            "\\((?:_[\\w.$]+(?:[+-]\\d+)?|0[0-9a-f]+h|x(?:wa|bc|de|hl|ix|iy|iz)(?:[+-]\\d+)?)\\)");
        for (int i = out.size() - 2; i >= 0; i--) {
            Instruction load = parsedAt(out, i);
            if (!load.op().equals("ld") || !load.left().matches("wa|bc|de|hl|ix|iy|iz")
                    || !source.matcher(load.right()).matches()) continue;
            int j = nextNonBlankInBlock(out, i);
            if (j < 0) continue;
            Instruction push = parsedAt(out, j);
            if (!push.op().equals("push") || !push.left().equals(load.left()) || !push.right().isEmpty()) continue;
            if (!lanesDeadAfterInFunction(out, j, registerBytes(load.left()))) continue;
            out.set(j, emit(out.get(j), "pushw " + rawOperand(out.get(i), 1)));
            removeInstruction(out, i);
        }
        return out;
    }

    /** LD T,(mem) ; OR|AND T,<single-bit mask> ; LD (mem),T  ->  SET|RES n,(mem)   (T a byte register)
     *  Covers absolute and hardware-register addresses that foldMemoryAluRmw leaves alone: the
     *  read-modify-write touches the byte exactly once for reading and once for writing in both forms.
     *  Requires T dead afterwards and the flags (which OR/AND set and SET/RES leave alone) dead on every
     *  successor. 11 bytes / 85 cycles become 4 bytes / 36 cycles. */
    static List<String> foldSingleBitMemory(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        Pattern memory = Pattern.compile(
            "\\((?:_[\\w.$]+(?:[+-]\\d+)?|0[0-9a-f]+h|x(?:wa|bc|de|hl|ix|iy|iz)(?:[+-]\\d+)?|xsp\\+\\d+)\\)");
        for (int i = 0; i < out.size(); i++) {
            Instruction load = parsedAt(out, i);
            if (!load.op().equals("ld") || !load.left().matches("[wabcdehl]") || !memory.matcher(load.right()).matches()) continue;
            String tmp = load.left(), mem = load.right();
            if (!Collections.disjoint(registerBytes(tmp), operandBytes(mem))) continue;
            int j = nextNonBlankInBlock(out, i);
            int k = j < 0 ? -1 : nextNonBlankInBlock(out, j);
            if (k < 0) continue;
            Instruction alu = parsedAt(out, j), store = parsedAt(out, k);
            if (!alu.op().matches("or|and") || !alu.left().equals(tmp) || !store.equals(new Instruction("ld", mem, tmp))) continue;
            OptionalLong imm = AsmOptimizer.parseAsmImmediate(alu.right());
            if (imm.isEmpty() || imm.getAsLong() < -128 || imm.getAsLong() > 255) continue;
            int mask = (int) imm.getAsLong() & 0xff;
            int bits = alu.op().equals("or") ? mask : ~mask & 0xff;
            if (Integer.bitCount(bits) != 1) continue;
            if (!lanesDeadAfterInFunction(out, k, registerBytes(tmp)) || !flagsDeadAlongSuccessors(out, k)) continue;
            String replacement = (alu.op().equals("or") ? "set " : "res ") + Integer.numberOfTrailingZeros(bits)
                + ", " + rawOperand(out.get(i), 1);
            out.set(i, emit(out.get(i), replacement));
            removeInstruction(out, k);
            removeInstruction(out, j);
        }
        return out;
    }

    /** SUB r,1 ; JR NZ,L  ->  DJNZ r,L   (r a byte or word register, L an earlier label in the function)
     *  DJNZ decrements by the register size, branches on a non-zero result and leaves the flags alone,
     *  so the flags must be dead on both successors. Its displacement is one signed byte: the distance
     *  is bounded from above with the conservative instruction sizes and the loop is rejected if any
     *  instruction between the label and the branch has no known bound. */
    static List<String> foldCountedLoops(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int i = 0; i < out.size(); i++) {
            Instruction sub = parsedAt(out, i);
            if (!sub.op().equals("sub") || !sub.left().matches("[wabcdehl]|wa|bc|de|hl") || !sub.right().equals("1")) continue;
            int j = nextNonBlankInBlock(out, i);
            if (j < 0) continue;
            Instruction branch = parsedAt(out, j);
            if (!branch.op().matches("jr|jrl|jp") || !branch.left().equals("nz") || branch.right().isEmpty()) continue;
            String label = rawOperand(out.get(j), 1);
            int first = functionStart(out, i);
            if (first < 0) continue;
            int target = -1;
            for (int t = i - 1; t > first; t--) {
                String core = out.get(t).split(";", 2)[0].strip();
                if (core.equals(label + ":")) { target = t; break; }
            }
            if (target < 0) continue;
            int bound = 3;
            boolean sized = true;
            for (int t = target; t < i && sized; t++) {
                int bytes = AsmOptimizer.conservativeInstructionBytes(out.get(t));
                if (bytes < 0) sized = false; else bound += bytes;
            }
            if (!sized || bound > 120) continue;
            int end = functionEnd(out, j);
            if (!AsmOptimizer.flagsDeadOnBranchSuccessors(out.subList(first, end), j - first, branch.right())) continue;
            out.set(i, emit(out.get(i), "djnz " + sub.left() + ", " + label));
            removeInstruction(out, j);
        }
        return out;
    }

    private static boolean privateStackBytesDead(List<String> lines, List<Instruction> code, List<Integer> positions,
            Map<String, Integer> labels, Map<Integer, Integer> depths, int escaped, int frame, int release,
            int startIdx, Set<Integer> bytes, Map<String, Boolean> callCache) {
        Pattern slotRef = Pattern.compile("\\(xsp\\+(\\d+)\\)");
        record State(int idx, Set<Integer> pending) {}
        var work = new ArrayDeque<State>();
        var seen = new HashSet<State>();
        work.add(new State(startIdx, Set.copyOf(bytes)));
        while (!work.isEmpty()) {
            State st = work.removeFirst();
            if (!seen.add(st)) continue;
            if (seen.size() > 8000) return false;
            int k = st.idx();
            if (k == release) continue; // private frame deallocated: all private bytes dead
            if (k < 0 || k > release) return false;
            Instruction n = code.get(k);
            if (n.op().endsWith(":")) { work.add(new State(k + 1, st.pending())); continue; }
            if (n.op().matches("jr|jrl|jp")) {
                Integer target = labels.get(n.right().isEmpty() ? n.left() : n.right());
                if (target == null) return false;
                work.add(new State(target, st.pending()));
                if (!n.right().isEmpty()) work.add(new State(k + 1, st.pending()));
                continue;
            }
            if (n.op().matches("call|calr")) {
                int args = depths.get(k);
                String key = n.left() + ":" + args;
                boolean safeCall = callCache.computeIfAbsent(key,
                    ignored -> callsUseOnlyStackArguments(lines, n.left(), args, new HashSet<>()));
                if (!safeCall) return false;
                work.add(new State(k + 1, st.pending()));
                continue;
            }
            String raw = lines.get(positions.get(k)).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            if (n.op().matches("ldirw?|lddrw?") && raw.matches("(?:ldirw?|lddrw?) \\(xde[+-]\\),\\s*\\(xhl[+-]\\)")) {
                work.add(new State(k + 1, st.pending()));
                continue;
            }
            if (n.op().matches("rl|rr|rlc|rrc") && !n.right().startsWith("(") && !n.left().contains("xsp") && !n.right().contains("xsp")) {
                work.add(new State(k + 1, st.pending()));
                continue;
            }
            Instruction eff = memoryImmediateEffect(n);
            if (!dataflowInstruction(eff, raw)) return false;
            var pending = new HashSet<>(st.pending());
            boolean pureStore = n.op().matches("ld|ldb|ldw") && stackMemory(n.left());
            Matcher refs = slotRef.matcher(raw);
            while (refs.find()) {
                int off = Integer.parseInt(refs.group(1)) - depths.get(k);
                int w = stackAccessWidth(n);
                if (w == 0) return false;
                if (off + w <= escaped || off >= frame) continue;
                if (off < escaped || off + w > frame) return false;
                if (pureStore) {
                    for (int b = off; b < off + w; b++) pending.remove(b);
                } else {
                    for (int b = off; b < off + w; b++) if (pending.contains(b)) return false;
                }
            }
            if (!pending.isEmpty()) work.add(new State(k + 1, Set.copyOf(pending)));
        }
        return true;
    }

    /** Remove individual unread private stores without changing the frame or flags. */
    static List<String> eliminateUnreadCallFrameStores(List<String> lines) {
        var out = workingCopy(lines);
        if (!lines.contains(BANK_ZERO_ABI)) return out;
        for (int start = lines.size() - 1; start >= 0; start--) {
            if (!parsedAt(lines, start).op().matches("_[\\w.$]+:")) continue;
            int end = start + 1;
            while (end < lines.size() && !parsedAt(lines, end).op().matches("_[\\w.$]+:")
                    && !parsedAt(lines, end).op().equals("end")) end++;
            if (lines.subList(Math.max(0, start - 2), end).stream().anyMatch(s -> s.startsWith(AsmOptimizer.PROTECTED_BEGIN))) continue;
            var c = AsmOptimizerBytePacking.contextWithPrivateStart(lines, start, end);
            if (c == null) continue;
            boolean safe = true;
            var reads = new ArrayList<int[]>(); var stores = new HashMap<Integer, int[]>();
            for (int k = c.body(); k < c.end() && safe; k++) {
                var n = c.code().get(k); String raw = lines.get(c.positions().get(k)).split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (n.op().endsWith(":")) continue;
                if (n.op().matches("call|calr")) {
                    safe = callsUseOnlyStackArguments(lines, n.left(), c.depths().get(k), new HashSet<>()); continue;
                }
                if (n.op().matches("jr|jrl|jp")) continue;
                if (n.op().matches("rl|rr|rlc|rrc") && !n.right().startsWith("(") && !n.left().contains("xsp") && !n.right().contains("xsp")) continue;
                if (!dataflowInstruction(memoryImmediateEffect(n), raw)) { safe = false; break; }
                Matcher refs = Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(raw);
                while (refs.find()) {
                    int offset = Integer.parseInt(refs.group(1)) - c.depths().get(k);
                    int bytes = stackAccessWidth(n);
                    if (bytes == 0) { safe = false; break; }
                    if (offset < c.frame() && offset + bytes > c.privateStart()
                            && (offset < c.privateStart() || offset + bytes > c.frame())) { safe = false; break; }
                    if (offset < c.privateStart() || offset >= c.frame()) continue;
                    if (n.op().matches("ld|ldb|ldw") && stackMemory(n.left())) stores.put(c.positions().get(k), new int[]{offset, bytes});
                    else reads.add(new int[]{offset, bytes});
                }
            }
            if (safe) for (var entry : stores.entrySet()) {
                int[] cell = entry.getValue();
                if (reads.stream().noneMatch(r -> cell[0] < r[0] + r[1] && r[0] < cell[0] + cell[1]))
                    out.set(entry.getKey(), emit(out.get(entry.getKey()), "; removed unread call-frame store"));
            }
        }
        return out;
    }

    /** Whole-function private-frame analysis, not 'unread before next label'. */
    static List<String> eliminateUnreadPrivateStores(List<String> lines) {
        List<String> out = workingCopy(lines);
        Set<Integer> drop = new HashSet<>();
        Pattern slot = Pattern.compile("\\(xsp\\+(\\d+)\\)");
        for (int first = 0; first < lines.size(); first++) {
            if (!isGlobalLabelRaw(lines.get(first))) continue;
            int end = first + 1;
            while (end < lines.size() && !isGlobalLabelRaw(lines.get(end))) end++;
            int allocation = -1, bytes = 0, release = -1;
            boolean safe = true;
            Set<String> labels = new HashSet<>();
            for (int i = first + 1; i < end; i++) {
                String core = coreLower(lines.get(i));
                if (core.isEmpty()) continue;
                if (core.endsWith(":")) { labels.add(core.substring(0, core.length() - 1)); continue; }
                Instruction n = parseCore(core);
                String op = n.op();
                if (op.equals("add") && n.left().equals("xsp")) {
                    OptionalLong size = AsmOptimizer.parseAsmImmediate(n.right());
                    if (size.isEmpty()) { safe = false; break; }
                    if (size.getAsLong() < 0 && allocation < 0 && -size.getAsLong() <= 32767) {
                        allocation = i; bytes = (int) -size.getAsLong();
                    } else if (size.getAsLong() == bytes && allocation >= 0 && release < 0) release = i;
                    else safe = false;
                    continue;
                }
                if (op.equals("end") && release >= 0) { end = i; break; }
                if (allocation < 0 && op.equals("push") && width(n.left()) > 0) continue;
                if (release >= 0 && (op.equals("pop") || op.equals("ret"))) continue;
                if (!UNREAD_STORE_ALLOWED_OPS.contains(op)) safe = false;
                boolean hasXsp = core.contains("xsp");
                if (op.equals("lda") && hasXsp && slot.matcher(core).find()) safe = false;
                if (safe && (hasXsp || core.indexOf('s') >= 0 || core.indexOf('r') >= 0)) {
                    String stripped = hasXsp ? slot.matcher(core).replaceAll("") : core;
                    if (PATTERN_UNREAD_STORE_BAD_XSP.matcher(stripped).find()) safe = false;
                }
                if (release >= 0 && hasXsp && slot.matcher(core).find()) safe = false;
            }
            if (!safe || allocation < 0 || release < 0) { first = end - 1; continue; }
            List<int[]> reads = new ArrayList<>();
            Map<Integer, int[]> stores = new HashMap<>();
            for (int i = allocation + 1; i < release; i++) {
                String core = coreLower(lines.get(i));
                if (core.isEmpty()) continue;
                Instruction n = parseCore(core);
                String op = n.op();
                if (op.equals("jr") || op.equals("jrl") || op.equals("jp")) {
                    String target = n.right().isEmpty() ? n.left() : n.right();
                    if (!labels.contains(target)) safe = false;
                }
                if (op.equals("ld") && stackMemory(n.left()) && width(n.right()) > 0) {
                    int offset = Integer.parseInt(n.left().substring(5, n.left().length() - 1));
                    stores.put(i, new int[]{offset, width(n.right()) / 8});
                } else if (core.contains("(xsp+")) {
                    Matcher m = slot.matcher(core);
                    while (m.find()) reads.add(new int[]{Integer.parseInt(m.group(1)), 4});
                }
            }
            if (safe) for (var entry : stores.entrySet()) {
                int offset = entry.getValue()[0], size = entry.getValue()[1];
                if (offset < 0 || offset + size > bytes) continue;
                if (reads.stream().noneMatch(r -> offset < r[0] + r[1] && r[0] < offset + size)) drop.add(entry.getKey());
            }
            first = end - 1;
        }
        for (int i = out.size() - 1; i >= 0; i--) if (drop.contains(i)) removeInstruction(out, i);
        return out;
    }
}
