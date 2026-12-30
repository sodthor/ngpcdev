import java.util.*;
import java.util.regex.*;

/**
 * CFG- and callee-aware register save sizing, complementary 8-bit pairing, and
 * even-stack-alignment grouping for matched {@code push}/{@code pop} blocks.
 *
 * Rules (TLCS-900H / NGPC 16-bit RAM bus):
 *  1. Narrow 32-bit saves ({@code xwa..xiz}, {@code xwa1..xhl3}) to 16-bit
 *     ({@code wa..iz}, {@code rwa1..rhl3}) whenever upper-word bytes are never
 *     modified inside the matched region (or any direct local callee it calls).
 *  2. Merge complementary 8-bit register saves in the same block ({@code w/a},
 *     {@code b/c}, {@code d/e}, {@code h/l}) into a single 16-bit {@code push}/{@code pop}.
 *  3. Replace 8-bit GP saves ({@code w,a,b,c,d,e,h,l}) with their faster/smaller
 *     16-bit pair ({@code wa,bc,de,hl}) whenever the sibling byte is proven
 *     unmodified in the body or dead after every {@code pop} (keeping one 8-bit
 *     partner — preferably {@code a} — if {@code push f} is in the same block so
 *     stack alignment stays even).
 *  4. For any remaining 1-byte saves that cannot be widened (sibling byte modified
 *     and live after {@code pop}, or {@code f}), group pairs adjacently before
 *     16/32-bit pushes (e.g. {@code push b; push xix; push a} → {@code push b; push a; push xix},
 *     mirrored in every matching {@code pop} block), and place any remaining lone
 *     8-bit save innermost so outer 16/32-bit pushes stay even-aligned.
 */
final class AsmOptimizerRegisterSaves {
    private AsmOptimizerRegisterSaves() {}

    private static final Pattern PUSH_REG = Pattern.compile("push (x(?:wa|bc|de|hl|ix|iy|iz)|x(?:wa|bc|de|hl)[0-3]|r(?:wa|bc|de|hl)[0-3]|wa|bc|de|hl|ix|iy|iz|[wabcdehl]|sr|f)");
    private static final Pattern POP_REG  = Pattern.compile("pop (x(?:wa|bc|de|hl|ix|iy|iz)|x(?:wa|bc|de|hl)[0-3]|r(?:wa|bc|de|hl)[0-3]|wa|bc|de|hl|ix|iy|iz|[wabcdehl]|sr|f)");
    private static final Pattern AUTO_UPDATE = Pattern.compile("\\(\\s*(?:-\\s*(x[a-z0-9]+)|(x[a-z0-9]+)\\s*\\+)\\s*\\)");
    private static final Pattern BANK_EXPLICIT = Pattern.compile("\\b(?:[xrq](?:wa|bc|de|hl|[wabcdehl])[0-3])\\b");
    private static final Pattern SP_TOKEN = Pattern.compile("\\b(?:xsp|sp)\\b");
    private static final Pattern SAFE_VERBATIM = Pattern.compile(
            "^(?:rcf|scf|ccf|zcf|di|ei(?:\\s+\\S+)?|(?:ldcf|andcf|orcf|xorcf)\\s+.+|stcf\\s+[^,]+,\\s*\\([^()]+\\))$");
    private static final Pattern LABEL_DEF = Pattern.compile("^[a-z_.$][\\w.$]*:$");
    private static final Pattern JUMP_OP = Pattern.compile("(?:jr|jrl|jp) (?:[a-z]+, )?([a-z_.$][\\w.$]*)");
    private static final Pattern DJNZ_OP = Pattern.compile("djnz (?:[^,]+, )?([a-z_.$][\\w.$]*)");
    private static final Pattern CALL_OP = Pattern.compile("(?:call|calr) ([a-z_.$][\\w.$]*)");
    private static final Set<String> ALL_BYTES;
    static {
        Set<String> all = new HashSet<>();
        for (String r : List.of("xwa","xbc","xde","xhl","xix","xiy","xiz",
                "xwa1","xbc1","xde1","xhl1","xwa2","xbc2","xde2","xhl2","xwa3","xbc3","xde3","xhl3"))
            all.addAll(AsmPatterns.registerBytes(r));
        ALL_BYTES = Set.copyOf(all);
    }

    private static String code(String raw) {
        return AsmPatterns.stripComment(raw).toLowerCase(Locale.ROOT)
            .replaceAll("\\s+", " ").replaceAll("\\s*,\\s*", ", ");
    }

    private static int stackSize(String reg) {
        if (reg.equals("sr")) return 2;
        if (reg.equals("f")) return 1;
        return AsmPatterns.registerBytes(reg).size();
    }

    private static String wordOf32(String reg) {
        if (reg.matches("x(?:wa|bc|de|hl|ix|iy|iz)")) return reg.substring(1);
        if (reg.matches("x(?:wa|bc|de|hl)[1-3]")) return "r" + reg.substring(1);
        if (reg.matches("x(?:wa|bc|de|hl)0")) return reg.substring(1, 3);
        return null;
    }

    private static boolean isGpByte(String reg) {
        return reg.length() == 1 && "wabcdehl".indexOf(reg.charAt(0)) >= 0;
    }

    private static String pairOfByte(String reg) {
        return switch (reg) {
            case "w", "a" -> "wa";
            case "b", "c" -> "bc";
            case "d", "e" -> "de";
            case "h", "l" -> "hl";
            default -> null;
        };
    }

    private static String siblingByte(String reg) {
        return switch (reg) {
            case "w" -> "a"; case "a" -> "w";
            case "b" -> "c"; case "c" -> "b";
            case "d" -> "e"; case "e" -> "d";
            case "h" -> "l"; case "l" -> "h";
            default -> null;
        };
    }

    static List<String> foldBankZero(List<String> lines) {
        return fold(lines, Map.of(), true);
    }

    static List<String> foldRuntime(List<String> lines) {
        return fold(lines, Map.of(), false);
    }

    static List<String> fold(List<String> lines, Map<String, String> verbatim, boolean requireBankZero) {
        if (requireBankZero && !lines.contains(AsmPatterns.BANK_ZERO_ABI)) return new ArrayList<>(lines);
        List<String> out = new ArrayList<>(lines);
        for (int pass = 0; pass < 64; pass++) {
            boolean structural = foldOnce(out, verbatim, requireBankZero);
            if (!structural) break;
        }
        return out;
    }

    private record Region(int[] pushIdx, List<String> pushed, List<int[]> popRuns,
                          Set<Integer> bodyLines, boolean hasCallOrWideStack) {}

    private static final class ModuleInfo {
        final List<String> lines;
        final Map<String, String> verbatim;
        final boolean requireBankZero;
        final Map<String, Integer> labels = new HashMap<>();
        final Set<String> duplicates = new HashSet<>();
        final Map<String, Set<Integer>> labelRefs = new HashMap<>();
        final Map<String, Set<String>> calleeWritten = new HashMap<>();

        ModuleInfo(List<String> lines, Map<String, String> verbatim, boolean requireBankZero) {
            this.lines = lines;
            this.verbatim = verbatim;
            this.requireBankZero = requireBankZero;
            for (int i = 0; i < lines.size(); i++) {
                String c = code(verbatim.getOrDefault(lines.get(i), lines.get(i)));
                if (LABEL_DEF.matcher(c).matches()) {
                    String name = c.substring(0, c.length() - 1);
                    if (labels.put(name, i) != null) duplicates.add(name);
                    continue;
                }
                Matcher jm = JUMP_OP.matcher(c);
                if (jm.matches()) { labelRefs.computeIfAbsent(jm.group(1), k -> new HashSet<>()).add(i); continue; }
                Matcher dm = DJNZ_OP.matcher(c);
                if (dm.matches()) { labelRefs.computeIfAbsent(dm.group(1), k -> new HashSet<>()).add(i); continue; }
                Matcher cm = CALL_OP.matcher(c);
                if (cm.matches()) { labelRefs.computeIfAbsent(cm.group(1), k -> new HashSet<>()).add(i); }
            }
        }

        String rawAt(int i) {
            return verbatim.getOrDefault(lines.get(i), lines.get(i));
        }

        String codeAt(int i) {
            return code(rawAt(i));
        }

        boolean isUnsafeVerbatim(int i) {
            if (!verbatim.containsKey(lines.get(i))) return false;
            String c = code(verbatim.get(lines.get(i)));
            if (c.isEmpty()) return false;
            if (!SAFE_VERBATIM.matcher(c).matches()) return true;
            return AUTO_UPDATE.matcher(c).find() || SP_TOKEN.matcher(c).find();
        }

        Integer uniqueLabel(String name) {
            return duplicates.contains(name) ? null : labels.get(name);
        }

        /** Try matching a mirrored pop sequence for {@code pushed} starting at {@code start}. */
        int[] matchPopRun(int start, List<String> pushed) {
            int k = pushed.size();
            int[] idx = new int[k];
            int pos = start;
            for (int p = 0; p < k; p++) {
                while (pos < lines.size()) {
                    if (isUnsafeVerbatim(pos)) return null;
                    String c = codeAt(pos);
                    if (c.isEmpty()) { pos++; continue; }
                    if (p > 0 && LABEL_DEF.matcher(c).matches()) return null; // no label mid-pop-run
                    break;
                }
                if (pos >= lines.size()) return null;
                String want = "pop " + pushed.get(k - 1 - p);
                if (!codeAt(pos).equals(want)) return null;
                idx[p] = pos++;
            }
            return idx;
        }

        /** Find matched region for a contiguous push run {@code pushIdx[0..k-1]}. */
        Region findRegion(int[] pushIdx, List<String> pushed) {
            int k = pushed.size();
            // Reject duplicate or overlapping registers in the same push block.
            Set<String> seenBytes = new HashSet<>();
            boolean hasSr = false, hasF = false;
            for (String r : pushed) {
                if (r.equals("sr")) { if (hasSr) return null; hasSr = true; continue; }
                if (r.equals("f"))  { if (hasF)  return null; hasF  = true; continue; }
                Set<String> rb = AsmPatterns.registerBytes(r);
                if (rb.isEmpty()) return null;
                for (String b : rb) if (!seenBytes.add(b)) return null;
            }
            int bodyStart = pushIdx[k - 1] + 1;
            Map<Integer, Integer> depthAt = new HashMap<>();
            ArrayDeque<Integer> work = new ArrayDeque<>();
            Set<Integer> bodyLines = new HashSet<>();
            List<int[]> popRuns = new ArrayList<>();
            Set<Integer> popStarts = new HashSet<>();
            boolean hasCallOrWideStack = false;
            depthAt.put(bodyStart, 0);
            work.add(bodyStart);
            while (!work.isEmpty()) {
                int i = work.removeFirst();
                int d = depthAt.get(i);
                if (i >= lines.size() || bodyLines.size() > 500) return null;
                if (d == 0) {
                    int[] matched = matchPopRun(i, pushed);
                    if (matched != null) {
                        if (popStarts.add(matched[0])) popRuns.add(matched);
                        continue;
                    }
                }
                bodyLines.add(i);
                if (isUnsafeVerbatim(i)) return null;
                String c = codeAt(i);
                if (c.isEmpty() || LABEL_DEF.matcher(c).matches()) {
                    if (!enqueue(work, depthAt, i + 1, d)) return null;
                    continue;
                }
                if (c.equals("ret") || c.equals("reti") || c.startsWith("retd") || c.equals("end") || c.startsWith("swi")) {
                    return null; // exited without matching our pop block
                }
                Matcher cm = CALL_OP.matcher(c);
                if (cm.matches()) {
                    if (!AsmPatterns.registerBytes(cm.group(1)).isEmpty()) return null;
                    hasCallOrWideStack = true;
                    if (!enqueue(work, depthAt, i + 1, d)) return null;
                    continue;
                }
                if (c.startsWith("push ") || c.startsWith("pushw ")) {
                    int sz = pushPopDelta(c);
                    if (sz <= 0) return null;
                    if (sz >= 2) hasCallOrWideStack = true;
                    if (!enqueue(work, depthAt, i + 1, d + sz)) return null;
                    continue;
                }
                if (c.startsWith("pop ")) {
                    int sz = pushPopDelta(c);
                    if (sz <= 0 || d - sz < 0) return null;
                    if (sz >= 2) hasCallOrWideStack = true;
                    if (!enqueue(work, depthAt, i + 1, d - sz)) return null;
                    continue;
                }
                if (SP_TOKEN.matcher(c).find()) return null; // stack-relative addressing depends on save layout
                Matcher jm = JUMP_OP.matcher(c);
                if (jm.matches()) {
                    Integer dest = uniqueLabel(jm.group(1));
                    if (dest == null) return null;
                    if (!enqueue(work, depthAt, dest, d)) return null;
                    if (c.contains(",") && !enqueue(work, depthAt, i + 1, d)) return null;
                    continue;
                }
                Matcher dm = DJNZ_OP.matcher(c);
                if (dm.matches()) {
                    Integer dest = uniqueLabel(dm.group(1));
                    if (dest == null) return null;
                    if (!enqueue(work, depthAt, dest, d) || !enqueue(work, depthAt, i + 1, d)) return null;
                    continue;
                }
                if (c.matches("(?:jr|jrl|jp|call|calr) .+")) return null; // indirect jump/call
                if (!enqueue(work, depthAt, i + 1, d)) return null;
            }
            if (popRuns.isEmpty()) return null;
            // Disjointness & external-entry check: no instruction outside bodyLines may jump into bodyLines or popRuns.
            Set<Integer> allRegionLines = new HashSet<>(bodyLines);
            for (int p : pushIdx) if (!allRegionLines.add(p)) return null;
            for (int[] pr : popRuns) for (int q : pr) if (!allRegionLines.add(q)) return null;
            for (int lineIdx : bodyLines) {
                String c = codeAt(lineIdx);
                if (!LABEL_DEF.matcher(c).matches()) continue;
                String lbl = c.substring(0, c.length() - 1);
                for (int ref : labelRefs.getOrDefault(lbl, Set.of())) {
                    if (!bodyLines.contains(ref)) return null;
                }
            }
            // Also check any label placed directly on a pop line (impossible since label is its own line,
            // so a label right before popIdx[0] is already in bodyLines if jumped to from inside,
            // or outside bodyLines if ONLY reached by fallthrough; verify line popIdx[0]-1 if it's a label).
            for (int[] pr : popRuns) {
                for (int m = pr[0] - 1; m >= 0; m--) {
                    String cm = codeAt(m);
                    if (cm.isEmpty()) continue;
                    if (LABEL_DEF.matcher(cm).matches()) {
                        String lbl = cm.substring(0, cm.length() - 1);
                        for (int ref : labelRefs.getOrDefault(lbl, Set.of())) {
                            if (!bodyLines.contains(ref)) return null;
                        }
                    }
                    break;
                }
            }
            // No code outside the region may fall through into it: e.g. a second entry point
            // `push xbc; push xde; ld e,1` directly above a label the region jumps to has its own,
            // differently sized saves, which share our pops.
            Set<Integer> pushLines = new HashSet<>();
            for (int p : pushIdx) pushLines.add(p);
            for (int lineIdx : allRegionLines) {
                if (pushLines.contains(lineIdx)) continue;   // entering through the saves is the normal path
                for (int m = lineIdx - 1; m >= 0; m--) {
                    if (allRegionLines.contains(m)) break;
                    String cm = codeAt(m);
                    if (cm.isEmpty() || LABEL_DEF.matcher(cm).matches()) continue;
                    if (!endsFallthrough(cm)) return null;
                    break;
                }
            }
            return new Region(pushIdx, pushed, popRuns, bodyLines, hasCallOrWideStack);
        }

        /** True when execution cannot continue from {@code c} to the next line. */
        private static boolean endsFallthrough(String c) {
            return c.equals("ret") || c.equals("reti") || c.startsWith("retd") || c.equals("end")
                || c.matches("(?:jr|jrl|jp) (?:t, )?[^,]+") || c.matches("(?:db|dw|dd|dl|ds)\\b.*");
        }

        private static boolean enqueue(ArrayDeque<Integer> work, Map<Integer, Integer> depthAt, int next, int d) {
            Integer prev = depthAt.get(next);
            if (prev != null) return prev == d;
            depthAt.put(next, d);
            work.add(next);
            return true;
        }

        private static int pushPopDelta(String c) {
            if (c.startsWith("pushw ")) return 2;
            Matcher pm = PUSH_REG.matcher(c);
            if (pm.matches()) return stackSize(pm.group(1));
            Matcher qm = POP_REG.matcher(c);
            if (qm.matches()) return stackSize(qm.group(1));
            // push #imm8 on TLCS-900H pushes a word (2 bytes)
            if (c.startsWith("push ") && AsmOptimizer.parseAsmImmediate(c.substring(5).strip()).isPresent()) return 2;
            return -1;
        }

        /** Compute register bytes potentially modified by executing a single instruction (excluding call recursion). */
        Set<String> insnWrittenBytes(int i, Set<String> visitingCallees) {
            if (isUnsafeVerbatim(i)) return ALL_BYTES;
            String c = codeAt(i);
            if (c.isEmpty() || LABEL_DEF.matcher(c).matches() || SAFE_VERBATIM.matcher(c).matches()) return Set.of();
            if (!requireBankZero && BANK_EXPLICIT.matcher(c).find()) return ALL_BYTES;
            if (c.matches(".*\\b(?:sr|rfp)\\b.*") && !c.equals("push sr") && !c.equals("pop sr")) return ALL_BYTES;
            if (c.equals("pop sr")) return ALL_BYTES; // restores RFP (bank) as well as flags!
            if (c.equals("push sr") || c.equals("push f") || c.equals("pop f")) return Set.of();

            Matcher cm = CALL_OP.matcher(c);
            if (cm.matches()) return calleeWrittenBytes(cm.group(1), visitingCallees);

            Set<String> out = new HashSet<>();
            // Any auto-update memory operand writes all 4 bytes of its base register.
            Matcher au = AUTO_UPDATE.matcher(c);
            while (au.find()) {
                String base = au.group(1) != null ? au.group(1) : au.group(2);
                out.addAll(AsmPatterns.registerBytes(base));
            }
            var n = AsmPatterns.parseCore(c);
            String op = n.op();
            if (op.matches("jr|jrl|jp|ret|nop|cp|cpb|cpw|bit|push|pushw")) return out;
            if (op.equals("djnz")) {
                String reg = n.right().isEmpty() ? "b" : n.left();
                Set<String> rb = AsmPatterns.registerBytes(reg);
                if (rb.isEmpty()) return ALL_BYTES;
                out.addAll(rb);
                return out;
            }
            if (op.matches("(?:ldi|ldd|ldir|lddr)[bw]?")) {
                out.addAll(AsmPatterns.registerBytes("bc"));
                if (c.contains("xix") || c.contains("xiy")) {
                    out.addAll(AsmPatterns.registerBytes("xix"));
                    out.addAll(AsmPatterns.registerBytes("xiy"));
                } else {
                    out.addAll(AsmPatterns.registerBytes("xde"));
                    out.addAll(AsmPatterns.registerBytes("xhl"));
                }
                return out;
            }
            if (op.equals("ex")) {
                if (c.contains("'") || SP_TOKEN.matcher(c).find()) return ALL_BYTES;
                if (!n.left().startsWith("(")) {
                    Set<String> rb = AsmPatterns.registerBytes(n.left());
                    if (rb.isEmpty()) return ALL_BYTES;
                    out.addAll(rb);
                }
                if (!n.right().startsWith("(")) {
                    Set<String> rb = AsmPatterns.registerBytes(n.right());
                    if (rb.isEmpty()) return ALL_BYTES;
                    out.addAll(rb);
                }
                return out;
            }
            if (op.matches("mul|muls|div|divs")) {
                String dst = n.left();
                if (isGpByte(dst)) {
                    out.addAll(AsmPatterns.registerBytes(pairOfByte(dst)));
                    return out;
                }
                for (String lane : AsmPatterns.registerBytes(dst)) {
                    String prefix = lane.substring(0, lane.indexOf(':') + 1);
                    for (int k = 0; k < 4; k++) out.add(prefix + k);
                }
                return out.isEmpty() ? ALL_BYTES : out;
            }
            if (op.matches("ld|ldb|ldw|lda|add|addb|addw|sub|subb|subw|adc|sbc|and|andb|andw|or|orb|orw|xor|xorb|xorw|neg|cpl|extz|exts|pop|ldar")) {
                String dst = n.left();
                if (dst.startsWith("(")) return out; // memory store (auto-update already recorded)
                Set<String> rb = AsmPatterns.registerBytes(dst);
                if (rb.isEmpty()) return ALL_BYTES;
                out.addAll(rb);
                return out;
            }
            if (op.matches("inc|dec|incb|decb|incw|decw|sla|sll|sra|srl|rl|rr|rlc|rrc|set|res|chg|tset|scc|ldcf|stcf|andcf|orcf|xorcf")) {
                String dst = n.right().isEmpty() ? n.left() : n.right();
                if (dst.startsWith("(")) return out;
                Set<String> rb = AsmPatterns.registerBytes(dst);
                if (rb.isEmpty()) return ALL_BYTES;
                out.addAll(rb);
                return out;
            }
            return ALL_BYTES;
        }

        /** Compute register bytes visibly modified by calling local label {@code name}. */
        Set<String> calleeWrittenBytes(String name, Set<String> visiting) {
            Set<String> cached = calleeWritten.get(name);
            if (cached != null) return cached;
            Integer entry = uniqueLabel(name);
            if (entry == null || visiting.size() >= 16 || !visiting.add(name)) return ALL_BYTES;
            try {
                int first = entry + 1;
                while (first < lines.size() && codeAt(first).isEmpty()) first++;
                if (first >= lines.size()) return ALL_BYTES;
                // Check if callee opens with a matched save/restore block whose every exit is followed by ret.
                List<String> prologueRegs = new ArrayList<>();
                List<Integer> prologueIdx = new ArrayList<>();
                int pos = first;
                while (pos < lines.size()) {
                    if (isUnsafeVerbatim(pos)) break;
                    String c = codeAt(pos);
                    if (c.isEmpty()) { pos++; continue; }
                    Matcher pm = PUSH_REG.matcher(c);
                    if (!pm.matches()) break;
                    prologueRegs.add(pm.group(1));
                    prologueIdx.add(pos++);
                }
                if (!prologueRegs.isEmpty()) {
                    int[] pIdx = prologueIdx.stream().mapToInt(Integer::intValue).toArray();
                    Region r = findRegion(pIdx, prologueRegs);
                    if (r != null) {
                        // Compute bytes written in body, subtract prologue-saved bytes, then add any tail post-pop writes.
                        Set<String> bodyMod = new HashSet<>();
                        for (int idx : r.bodyLines()) {
                            Set<String> w = insnWrittenBytes(idx, visiting);
                            if (w == ALL_BYTES) { bodyMod = ALL_BYTES; break; }
                            bodyMod.addAll(w);
                        }
                        if (bodyMod != ALL_BYTES) {
                            Set<String> savedBytes = new HashSet<>();
                            for (String reg : prologueRegs) savedBytes.addAll(AsmPatterns.registerBytes(reg));
                            Set<String> visible = new HashSet<>(bodyMod);
                            visible.removeAll(savedBytes);
                            // Verify every pop run ends cleanly in ret (or trace tail jump).
                            boolean tailOk = true;
                            for (int[] pr : r.popRuns()) {
                                int after = pr[pr.length - 1] + 1;
                                while (after < lines.size() && codeAt(after).isEmpty()) after++;
                                if (after >= lines.size()) { tailOk = false; break; }
                                String ac = codeAt(after);
                                if (ac.equals("ret")) continue;
                                Matcher jm = JUMP_OP.matcher(ac);
                                if (jm.matches() && !ac.contains(",")) {
                                    Set<String> tw = calleeWrittenBytes(jm.group(1), visiting);
                                    if (tw == ALL_BYTES) { visible = ALL_BYTES; break; }
                                    visible.addAll(tw);
                                    continue;
                                }
                                tailOk = false; break;
                            }
                            if (tailOk) {
                                Set<String> res = visible == ALL_BYTES ? ALL_BYTES : Set.copyOf(visible);
                                calleeWritten.put(name, res);
                                return res;
                            }
                        }
                    }
                }
                // Fallback: CFG scan with conditional-ret and inner matched push/pop region subtraction.
                Set<String> mod = new HashSet<>();
                ArrayDeque<Integer> work = new ArrayDeque<>();
                Set<Integer> seen = new HashSet<>();
                work.add(first);
                while (!work.isEmpty()) {
                    int i = work.removeFirst();
                    if (i >= lines.size() || seen.size() > 256) return ALL_BYTES;
                    if (!seen.add(i)) continue;
                    if (isUnsafeVerbatim(i)) return ALL_BYTES;
                    String c = codeAt(i);
                    if (c.isEmpty() || LABEL_DEF.matcher(c).matches()) { work.add(i + 1); continue; }
                    if (c.equals("ret")) continue;
                    if (c.matches("ret [a-z]+")) { work.add(i + 1); continue; }
                    if (c.equals("reti") || c.startsWith("retd") || c.equals("end") || c.startsWith("swi")) return ALL_BYTES;
                    if (PUSH_REG.matcher(c).matches()) {
                        List<String> pRegs = new ArrayList<>();
                        List<Integer> pIdxs = new ArrayList<>();
                        int ppos = i;
                        while (ppos < lines.size()) {
                            if (isUnsafeVerbatim(ppos)) break;
                            String pc = codeAt(ppos);
                            if (pc.isEmpty()) { ppos++; continue; }
                            Matcher pm = PUSH_REG.matcher(pc);
                            if (!pm.matches()) break;
                            pRegs.add(pm.group(1));
                            pIdxs.add(ppos++);
                        }
                        if (!pRegs.isEmpty()) {
                            Region inner = findRegion(pIdxs.stream().mapToInt(Integer::intValue).toArray(), pRegs);
                            if (inner != null) {
                                Set<String> innerMod = new HashSet<>();
                                for (int idx : inner.bodyLines()) {
                                    Set<String> iw = insnWrittenBytes(idx, visiting);
                                    if (iw == ALL_BYTES) { innerMod = ALL_BYTES; break; }
                                    innerMod.addAll(iw);
                                }
                                if (innerMod == ALL_BYTES) return ALL_BYTES;
                                Set<String> saved = new HashSet<>();
                                for (String reg : inner.pushed()) saved.addAll(AsmPatterns.registerBytes(reg));
                                for (String b : innerMod) if (!saved.contains(b)) mod.add(b);
                                for (int[] pr : inner.popRuns()) work.add(pr[pr.length - 1] + 1);
                                continue;
                            }
                        }
                    }
                    Set<String> w = insnWrittenBytes(i, visiting);
                    if (w == ALL_BYTES) return ALL_BYTES;
                    mod.addAll(w);
                    Matcher jm = JUMP_OP.matcher(c);
                    if (jm.matches()) {
                        Integer dest = uniqueLabel(jm.group(1));
                        if (dest == null) return ALL_BYTES;
                        work.add(dest);
                        if (c.contains(",")) work.add(i + 1);
                        continue;
                    }
                    Matcher dm = DJNZ_OP.matcher(c);
                    if (dm.matches()) {
                        Integer dest = uniqueLabel(dm.group(1));
                        if (dest == null) return ALL_BYTES;
                        work.add(dest); work.add(i + 1);
                        continue;
                    }
                    if (c.matches("(?:jr|jrl|jp|call|calr) .+")) return ALL_BYTES;
                    work.add(i + 1);
                }
                Set<String> res = Set.copyOf(mod);
                calleeWritten.put(name, res);
                return res;
            } finally {
                visiting.remove(name);
            }
        }

        /** True iff 8-bit register {@code reg8} is overwritten before any read on every path after {@code start}. */
        boolean byteDeadAfter(int start, String reg8) {
            Set<String> target = AsmPatterns.registerBytes(reg8);
            if (target.size() != 1) return false;
            String lane = target.iterator().next();
            ArrayDeque<Integer> work = new ArrayDeque<>();
            Set<Integer> seen = new HashSet<>();
            work.add(start);
            while (!work.isEmpty()) {
                int i = work.removeFirst();
                if (i >= lines.size() || seen.size() > 128) return false;
                if (!seen.add(i)) continue;
                if (isUnsafeVerbatim(i)) return false;
                String c = codeAt(i);
                if (c.isEmpty() || LABEL_DEF.matcher(c).matches() || SAFE_VERBATIM.matcher(c).matches()) {
                    work.add(i + 1); continue;
                }
                if (c.equals("ret")) return false;
                Matcher jm = JUMP_OP.matcher(c);
                if (jm.matches()) {
                    Integer dest = uniqueLabel(jm.group(1));
                    if (dest == null) return false;
                    work.add(dest);
                    if (c.contains(",")) work.add(i + 1);
                    continue;
                }
                var n = AsmPatterns.parseCore(c);
                var eff = AsmPatterns.memoryImmediateEffect(n);
                if (!AsmPatterns.dataflowInstruction(eff, c)) return false;
                if (n.op().equals("ld") && AsmPatterns.registerBytes(n.left()).contains(lane)
                        && !AsmPatterns.operandBytes(n.right()).contains(lane)) continue;
                if (n.op().equals("pop") && AsmPatterns.registerBytes(n.left()).contains(lane)) continue;
                if (n.op().equals("lda") && AsmPatterns.registerBytes(n.left()).contains(lane)
                        && !AsmPatterns.operandBytes(n.right()).contains(lane)) continue;
                if (AsmPatterns.operandBytes(c).contains(lane)) return false;
                work.add(i + 1);
            }
            return true;
        }
    }

    private record Entry(String reg, String pushComment, List<String> popComments) {}

    private static String extractComment(String raw) {
        int c = raw.indexOf(';');
        return c < 0 ? "" : raw.substring(c);
    }

    private static String indentOf(String raw) {
        return raw.substring(0, raw.length() - raw.stripLeading().length());
    }

    private static String joinComments(String a, String b) {
        if (a.isEmpty()) return b;
        if (b.isEmpty()) return a;
        return a + " " + b;
    }

    private static boolean foldOnce(List<String> out, Map<String, String> verbatim, boolean requireBankZero) {
        ModuleInfo info = new ModuleInfo(out, verbatim, requireBankZero);
        for (int i = 0; i < out.size(); i++) {
            if (info.isUnsafeVerbatim(i)) continue;
            Matcher m0 = PUSH_REG.matcher(info.codeAt(i));
            if (!m0.matches()) continue;
            // Gather maximal contiguous push run starting at i (no labels inside the run).
            List<Integer> runIdx = new ArrayList<>();
            List<String> runRegs = new ArrayList<>();
            int pos = i;
            while (pos < out.size()) {
                if (info.isUnsafeVerbatim(pos)) break;
                String c = info.codeAt(pos);
                if (c.isEmpty()) { pos++; continue; }
                Matcher pm = PUSH_REG.matcher(c);
                if (!pm.matches()) break;
                runIdx.add(pos);
                runRegs.add(pm.group(1));
                pos++;
            }
            Region region = null;
            for (int len = runRegs.size(); len >= 1; len--) {
                int[] pIdx = new int[len];
                for (int t = 0; t < len; t++) pIdx[t] = runIdx.get(t);
                region = info.findRegion(pIdx, runRegs.subList(0, len));
                if (region != null) break;
            }
            if (region == null) continue;

            // Compute bytes modified inside the matched region (including local callees).
            Set<String> mod = new HashSet<>();
            for (int lineIdx : region.bodyLines()) {
                Set<String> w = info.insnWrittenBytes(lineIdx, new HashSet<>());
                if (w == ALL_BYTES) { mod = ALL_BYTES; break; }
                mod.addAll(w);
            }

            int k = region.pushed().size();
            int nPops = region.popRuns().size();
            List<Entry> entries = new ArrayList<>(k);
            for (int t = 0; t < k; t++) {
                String orig = region.pushed().get(t);
                String target = orig;
                // Step 1: Narrow 32-bit saves to 16-bit if upper word bytes are untouched.
                String word = wordOf32(orig);
                if (word != null && mod != ALL_BYTES) {
                    Set<String> upper = new HashSet<>(AsmPatterns.registerBytes(orig));
                    upper.removeAll(AsmPatterns.registerBytes(word));
                    if (Collections.disjoint(mod, upper)) target = word;
                }
                List<String> pc = new ArrayList<>(nPops);
                for (int[] pr : region.popRuns()) pc.add(extractComment(out.get(pr[k - 1 - t])));
                entries.add(new Entry(target, extractComment(out.get(region.pushIdx()[t])), pc));
            }

            // Step 2: Merge complementary 8-bit GP pairs (w/a -> wa, b/c -> bc, d/e -> de, h/l -> hl).
            List<Entry> merged = new ArrayList<>();
            boolean[] consumed = new boolean[entries.size()];
            for (int t = 0; t < entries.size(); t++) {
                if (consumed[t]) continue;
                Entry e = entries.get(t);
                if (isGpByte(e.reg())) {
                    String sib = siblingByte(e.reg());
                    int match = -1;
                    for (int u = t + 1; u < entries.size(); u++) {
                        if (!consumed[u] && entries.get(u).reg().equals(sib)) { match = u; break; }
                    }
                    if (match >= 0) {
                        consumed[t] = consumed[match] = true;
                        Entry e2 = entries.get(match);
                        List<String> pc = new ArrayList<>(nPops);
                        for (int r = 0; r < nPops; r++) pc.add(joinComments(e.popComments().get(r), e2.popComments().get(r)));
                        merged.add(new Entry(pairOfByte(e.reg()), joinComments(e.pushComment(), e2.pushComment()), pc));
                        continue;
                    }
                }
                consumed[t] = true;
                merged.add(e);
            }

            // Step 3: Prefer faster/smaller 16-bit push/pop over 8-bit GP push/pop whenever
            // the sibling byte is proven unmodified in the body or dead after every pop
            // (preserving one 1-byte partner if `f` is also saved so stack stays even).
            boolean hasF = false;
            for (Entry e : merged) if (e.reg().equals("f")) { hasF = true; break; }
            boolean[] canWiden = new boolean[merged.size()];
            int unwidenableGpBytes = 0;
            int preferredFPartner = -1;
            for (int t = 0; t < merged.size(); t++) {
                Entry e = merged.get(t);
                if (!isGpByte(e.reg())) continue;
                String sib = siblingByte(e.reg());
                boolean sibUnmodified = mod != ALL_BYTES && Collections.disjoint(mod, AsmPatterns.registerBytes(sib));
                boolean sibDead = sibUnmodified;
                if (!sibDead) {
                    sibDead = true;
                    for (int[] pr : region.popRuns()) {
                        if (!info.byteDeadAfter(pr[pr.length - 1] + 1, sib)) { sibDead = false; break; }
                    }
                }
                canWiden[t] = sibDead;
                if (!sibDead) unwidenableGpBytes++;
                else if (e.reg().equals("a") || preferredFPartner < 0) preferredFPartner = t;
            }
            // If `f` is present and there is no odd count of unwidenable GP bytes to balance `f`,
            // keep one 1-byte GP register (preferring `a`, whose push/pop is a 1-byte opcode) paired with `f`.
            int keepForF = (hasF && (unwidenableGpBytes & 1) == 0) ? preferredFPartner : -1;

            List<Entry> widenedList = new ArrayList<>(merged.size());
            boolean widenedAny = false;
            for (int t = 0; t < merged.size(); t++) {
                Entry e = merged.get(t);
                if (canWiden[t] && t != keepForF) {
                    widenedList.add(new Entry(pairOfByte(e.reg()), e.pushComment(), e.popComments()));
                    widenedAny = true;
                } else {
                    widenedList.add(e);
                }
            }

            // Step 4: Stack alignment for any remaining 1-byte entries (unwidenable GP r8 and/or `f`).
            List<Entry> byteEntries = new ArrayList<>();
            List<Entry> wideEntries = new ArrayList<>();
            for (Entry e : widenedList) {
                if (stackSize(e.reg()) == 1) byteEntries.add(e);
                else wideEntries.add(e);
            }
            List<Entry> planned;
            if (byteEntries.isEmpty()) {
                planned = widenedList;
            } else {
                // Separate paired 1-byte entries (even count) from any remaining lone 1-byte entry.
                Entry lone = null;
                if ((byteEntries.size() & 1) == 1) {
                    lone = byteEntries.remove(byteEntries.size() - 1);
                }
                // Check if current order already keeps every wide entry at even relative offset.
                boolean alreadyAligned = true;
                int parity = 0;
                for (Entry e : widenedList) {
                    int sz = stackSize(e.reg());
                    if (sz >= 2 && (parity & 1) != 0) { alreadyAligned = false; break; }
                    parity += sz;
                }
                if (alreadyAligned) {
                    planned = widenedList;
                } else {
                    // Group paired 1-byte entries adjacent (keeping leading `sr` first if present),
                    // then wide 16/32-bit entries (all even-aligned!), then any lone 1-byte entry last.
                    planned = new ArrayList<>(byteEntries.size() + wideEntries.size() + (lone == null ? 0 : 1));
                    int wideStart = 0;
                    if (!wideEntries.isEmpty() && wideEntries.get(0).reg().equals("sr")) {
                        planned.add(wideEntries.get(0));
                        wideStart = 1;
                    }
                    planned.addAll(byteEntries);
                    for (int w = wideStart; w < wideEntries.size(); w++) planned.add(wideEntries.get(w));
                    if (lone != null) planned.add(lone);
                }
            }

            // Check whether planned differs from original pushed registers.
            List<String> plannedRegs = new ArrayList<>(planned.size());
            for (Entry e : planned) plannedRegs.add(e.reg());
            if (plannedRegs.equals(region.pushed())) {
                i = region.pushIdx()[k - 1];
                continue;
            }

            // Rewrite push run and every matching pop run (edit bottom-up by index to keep indices valid).
            record Edit(int[] oldIdx, List<String> newLines) {}
            List<Edit> edits = new ArrayList<>(1 + nPops);
            String pushIndent = indentOf(out.get(region.pushIdx()[0]));
            List<String> newPush = new ArrayList<>(planned.size());
            for (Entry e : planned) {
                newPush.add(pushIndent + "push " + e.reg() + (e.pushComment().isEmpty() ? "" : " " + e.pushComment()));
            }
            edits.add(new Edit(region.pushIdx(), newPush));
            for (int r = 0; r < nPops; r++) {
                int[] pr = region.popRuns().get(r);
                String popIndent = indentOf(out.get(pr[0]));
                List<String> newPop = new ArrayList<>(planned.size());
                for (int t = planned.size() - 1; t >= 0; t--) {
                    Entry e = planned.get(t);
                    String cmt = e.popComments().get(r);
                    newPop.add(popIndent + "pop " + e.reg() + (cmt.isEmpty() ? "" : " " + cmt));
                }
                edits.add(new Edit(pr, newPop));
            }
            boolean lineCountChanged = planned.size() != k;
            edits.sort((a, b) -> Integer.compare(b.oldIdx()[0], a.oldIdx()[0]));
            for (Edit ed : edits) {
                int[] old = ed.oldIdx();
                // Replace first newLines.size() positions in-place, remove any extra old lines (when pairs merged).
                for (int t = old.length - 1; t >= ed.newLines().size(); t--) out.remove(old[t]);
                for (int t = 0; t < ed.newLines().size(); t++) out.set(old[t], ed.newLines().get(t));
            }
            if (lineCountChanged) return true; // restart ModuleInfo after line removal
            // Same line count: indices stay valid; advance past this push run and keep scanning!
            i = region.pushIdx()[k - 1];
        }
        return false;
    }
}
