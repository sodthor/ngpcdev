import java.util.*;
import java.util.regex.*;

/** Conservative control-flow cleanup shared by the LLVM and cc900 pipelines. */
final class AsmOptimizerControlFlow {
    private static final String SYMBOL = "[A-Za-z_.$][\\w.$]*";
    private static final Pattern LABEL = Pattern.compile(SYMBOL + ":");
    private static final Pattern CALL = Pattern.compile("(call|calr|callh) ([^,;]+)");
    // Deliberately omit conditional control flow, bank switches and opaque ops.
    private static final Set<String> ORDINARY = Set.of("ld", "lda", "ldb", "ldw",
            "add", "sub", "and", "or", "xor", "cp", "inc", "dec", "extz", "exts",
            "sla", "sll", "sra", "srl", "bit", "set", "res", "neg", "cpl", "ex",
            "mul", "muls", "div", "divs", "nop", "push", "pushw", "pop", "scc",
            "adc", "sbc", "rl", "rr", "rlc", "rrc", "call", "calr", "jr", "jrl", "jp", "ret", "reti",
            "cpb", "cpw", "addb", "addw", "subb", "subw", "andb", "andw", "orb", "orw", "xorb", "xorw",
            "incb", "incw", "decb", "decw", "ldir", "ldirw", "lddr", "lddrw");

    private static String code(String line) {
        return AsmPatterns.stripComment(line).replaceAll("\\s+", " ").replaceAll("\\s*,\\s*", ", ");
    }
    private static String op(String core) { return core.split(" ", 2)[0]; }
    private static String commentOnly(String raw) {
        int c = raw.indexOf(';');
        return c < 0 ? null : raw.substring(0, raw.length() - raw.stripLeading().length()) + raw.substring(c);
    }

    /** Only known straight-line leaf callees without stack/control-state access
     * are proved safe. No external helper ABI is guessed from its name. */
    private static boolean safeLeaf(List<String> lines, String target) {
        int start = -1;
        for (int i = 0; i < lines.size(); i++) if (code(lines.get(i)).equals(target + ":")) {
            if (start >= 0) return false;
            start = i;
        }
        if (start < 0) return false;
        for (int i = start + 1; i < lines.size(); i++) {
            String core = code(lines.get(i));
            if (core.isEmpty()) continue;
            if (core.equals("ret")) return true;
            String mnemonic = op(core);
            if (!ORDINARY.contains(mnemonic) || mnemonic.matches("push|pushw|pop|call|calr|jr|jrl|jp|reti")
                    || Pattern.compile("\\b(?:xsp|sp|sr|f|pc)\\b").matcher(core).find()
                    || Pattern.compile("\\b(?:[rq]?x?(?:wa|bc|de|hl)[0-3])\\b").matcher(core).find()) return false;
        }
        return false;
    }

    /** True iff a local callee {@code target} visibly consumes or inspects its own return address
     *  on the stack (e.g. cooperative coroutine yields like {@code pop xiz; ...; ret}, {@code ex (xsp), hl}
     *  at stack depth 0, or {@code retd}). Tail-folding a call to such a callee would corrupt the stack! */
    private static boolean calleeConsumesReturnAddress(List<String> lines, Map<String, Integer> labels,
                                                       Set<String> duplicates, String target) {
        Integer start = labels.get(target);
        if (start == null || duplicates.contains(target)) return false;
        ArrayDeque<int[]> work = new ArrayDeque<>();
        Set<Long> seen = new HashSet<>();
        work.add(new int[]{start + 1, 0});
        while (!work.isEmpty()) {
            int[] st = work.removeFirst();
            int i = st[0], depth = st[1];
            if (i >= lines.size() || seen.size() > 600) return false;
            if (!seen.add((((long) i) << 5) | depth)) continue;
            String raw = lines.get(i);
            if (raw.startsWith(";@cc900-block")) continue;
            String c = code(raw);
            if (c.isEmpty() || LABEL.matcher(c).matches()) { work.add(new int[]{i + 1, depth}); continue; }
            String cl = c.toLowerCase(Locale.ROOT);
            if (cl.startsWith("retd ")) return true;
            if (cl.equals("ret") || cl.equals("reti")) continue;
            if (depth == 0 && (cl.contains("(xsp") || cl.contains("(sp") || cl.matches("(?:inc|dec|add|sub|lda) .*\\bx?sp\\b.*"))) {
                return true;
            }
            if (cl.startsWith("push ") || cl.startsWith("pushw ")) {
                if (depth < 16) work.add(new int[]{i + 1, depth + 1});
                continue;
            }
            if (cl.startsWith("pop ")) {
                if (depth == 0) return true; // pops caller's return address!
                work.add(new int[]{i + 1, depth - 1});
                continue;
            }
            Matcher uj = UNCOND_BRANCH.matcher(c);
            if (uj.matches()) {
                String dst = uj.group(2);
                if (AsmPatterns.registerBytes(dst.toLowerCase(Locale.ROOT)).isEmpty()) {
                    Integer di = labels.get(dst);
                    if (di != null && !duplicates.contains(dst)) work.add(new int[]{di, depth});
                }
                continue;
            }
            Matcher cj = COND_BRANCH.matcher(c);
            if (cj.matches()) {
                String dst = cj.group(3);
                Integer di = labels.get(dst);
                if (di != null && !duplicates.contains(dst)) work.add(new int[]{di, depth});
                work.add(new int[]{i + 1, depth});
                continue;
            }
            if (cl.startsWith("djnz ")) {
                int comma = c.indexOf(',');
                if (comma > 0) {
                    String dst = c.substring(comma + 1).strip();
                    Integer di = labels.get(dst);
                    if (di != null && !duplicates.contains(dst)) work.add(new int[]{di, depth});
                }
                work.add(new int[]{i + 1, depth});
                continue;
            }
            work.add(new int[]{i + 1, depth});
        }
        return false;
    }

    static List<String> foldTailCalls(List<String> lines) { return foldTailCalls(lines, false); }

    static List<String> foldTailCalls(List<String> lines, boolean allowLabeledRet) {
        List<String> out = new ArrayList<>(lines);
        // Default policy assumes an ordinary tail-call ABI, while still refusing to tail-fold
        // into local callees that visibly pop or inspect their own return address on the stack.
        // Strict mode retains the previous local-leaf proof requirement.
        boolean strict = Boolean.getBoolean("ngpc.strictTailCalls");
        Map<String, Integer> labels = null;
        Set<String> duplicates = null;
        Map<String, Boolean> consumesRetCache = null;
        for (int i = 0; i < out.size(); i++) {
            Matcher call = CALL.matcher(code(out.get(i)));
            if (!call.matches()) continue;
            int ret = i + 1;
            boolean crossedLabel = false;
            while (ret < out.size()) {
                String c = code(out.get(ret));
                if (c.isEmpty()) { ret++; continue; }
                if (allowLabeledRet && LABEL.matcher(c).matches()) { crossedLabel = true; ret++; continue; }
                break;
            }
            if (ret == out.size() || !code(out.get(ret)).equals("ret")
                    || strict && !safeLeaf(out, call.group(2))) continue;
            if (!strict) {
                String tgt = call.group(2);
                if (labels == null) {
                    labels = new HashMap<>();
                    duplicates = new HashSet<>();
                    consumesRetCache = new HashMap<>();
                    for (int k = 0; k < out.size(); k++) {
                        String ck = code(out.get(k));
                        if (LABEL.matcher(ck).matches()) {
                            String name = ck.substring(0, ck.length() - 1);
                            if (labels.put(name, k) != null) duplicates.add(name);
                        }
                    }
                }
                final Map<String, Integer> lblMap = labels;
                final Set<String> dupSet = duplicates;
                if (consumesRetCache.computeIfAbsent(tgt,
                        t -> calleeConsumesReturnAddress(out, lblMap, dupSet, t))) continue;
            }
            String raw = out.get(i);
            int c = raw.indexOf(';');
            out.set(i, raw.substring(0, raw.length() - raw.stripLeading().length())
                    + (call.group(1).equals("calr") ? "jrl " : "jp ") + call.group(2)
                    + (c < 0 ? "" : " " + raw.substring(c)));
            if (!crossedLabel) {
                String comment = commentOnly(out.get(ret));
                if (comment == null) { out.remove(ret); labels = null; } else out.set(ret, comment);
            }
        }
        return out;
    }

    /** Fold 0-stack-arg tail calls immediately preceding a flag-free mirrored epilogue
     *  (`[frame release]; pop r1..rK; ret` -> `[frame release]; pop r1..rK; jp _callee`),
     *  plus 1-byte forwarding tail-call wrappers (`_w -> jp _target`). Reduces peak stack
     *  depth by freeing the caller's frame and saves before entering the callee. */
    static List<String> foldEpilogueTailCalls(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        if (Boolean.getBoolean("ngpc.strictTailCalls")
                || !lines.contains(AsmPatterns.BANK_ZERO_ABI)
                || lines.contains(AsmPatterns.PARTIAL_MODULE_MARKER)) return out;
        Map<String, Integer> globalStarts = null;
        Set<String> duplicates = null;
        Map<String, Boolean> consumesRetCache = new HashMap<>();
        Set<String> scratchBytes = AsmPatterns.operandBytes("xwa xhl");
        for (int end = out.size(), start = end - 1; start >= 0; start--) {
            if (!AsmPatterns.isGlobalLabelRaw(out.get(start))) continue;
            if (globalStarts == null) {
                globalStarts = new HashMap<>();
                duplicates = new HashSet<>();
                for (int k = 0; k < out.size(); k++) {
                    String ck = code(out.get(k));
                    if (LABEL.matcher(ck).matches()) {
                        String nm = ck.substring(0, ck.length() - 1);
                        if (globalStarts.put(nm, k) != null) duplicates.add(nm);
                    }
                }
            }
            String fnName = AsmPatterns.coreLower(out.get(start));
            fnName = fnName.substring(0, fnName.length() - 1);
            boolean fenced = false;
            for (int j = Math.max(0, start - 3); j < end && !fenced; j++)
                fenced = out.get(j).startsWith(AsmOptimizer.PROTECTED_BEGIN)
                    || (j > start && out.get(j).startsWith(AsmOptimizer.PROTECTED_END));
            if (fenced) { end = start; continue; }
            List<Integer> positions = new ArrayList<>();
            List<AsmPatterns.Instruction> codeList = new ArrayList<>();
            String stackAbi = null;
            for (int j = start + 1; j < end; j++) {
                String raw = out.get(j);
                if (raw.startsWith(AsmOptimizerRegisterParameters.STACK_ARGS)) stackAbi = raw.strip();
                if (AsmPatterns.coreLower(raw).equals("end")) break;
                AsmPatterns.Instruction inst = AsmPatterns.parsedAt(out, j);
                if (!inst.op().isEmpty()) { positions.add(j); codeList.add(inst); }
            }
            if (codeList.isEmpty()) { end = start; continue; }

            // Case B: 1-byte forwarding wrapper:
            //   ld wa, 0 (or xor w, w); ld a, (xsp+4); push wa; call _target; inc 2, xsp (or add xsp, 2); ret
            if (stackAbi != null && stackAbi.equals(AsmOptimizerRegisterParameters.STACK_ARGS + "1")
                    && codeList.size() == 6
                    && ((codeList.get(0).op().equals("ld") && codeList.get(0).left().equals("wa") && codeList.get(0).right().equals("0"))
                        || (codeList.get(0).op().equals("xor") && codeList.get(0).left().equals("w") && codeList.get(0).right().equals("w")))
                    && codeList.get(1).equals(new AsmPatterns.Instruction("ld", "a", "(xsp+4)"))
                    && codeList.get(2).equals(new AsmPatterns.Instruction("push", "wa", ""))
                    && (codeList.get(3).op().equals("call") || codeList.get(3).op().equals("calr"))
                    && codeList.get(3).right().isEmpty()
                    && AsmPatterns.saveStackAdjustment(codeList.get(4)) == 2
                    && codeList.get(5).equals(new AsmPatterns.Instruction("ret", "", ""))) {
                String tgtLower = codeList.get(3).left();
                String tgtOrig = out.get(positions.get(3)).split(";", 2)[0].strip().split("\\s+")[1];
                Integer tStart = globalStarts.get(tgtOrig);
                final Map<String, Integer> gs = globalStarts;
                final Set<String> dups = duplicates;
                final List<String> curOut = out;
                if (tStart != null && !dups.contains(tgtOrig) && !tgtLower.equals(fnName)
                        && (!consumesRetCache.computeIfAbsent(tgtOrig, t -> calleeConsumesReturnAddress(curOut, gs, dups, t))
                            || AsmPatterns.callsUseOnlyStackArguments(curOut, tgtLower, 2, new HashSet<>()))) {
                    boolean tgtSizes1 = false;
                    for (int t = tStart + 1; t < Math.min(out.size(), tStart + 5); t++) {
                        String tl = out.get(t).strip();
                        if (tl.equals(AsmOptimizerRegisterParameters.STACK_ARGS + "1")) { tgtSizes1 = true; break; }
                        if (!tl.isEmpty() && !tl.startsWith(";")) break;
                    }
                    if (tgtSizes1) {
                        out.set(positions.get(0), "\tjp " + tgtOrig);
                        for (int r = 5; r >= 1; r--) out.remove((int) positions.get(r));
                        globalStarts = null;
                        end = start;
                        continue;
                    }
                }
            }

            // Case A: 0-stack-arg call directly before a flag-free mirrored epilogue.
            int count = 0;
            while (count < codeList.size() && codeList.get(count).op().equals("push")
                    && !AsmPatterns.registerBytes(codeList.get(count).left()).isEmpty()) count++;
            int last = codeList.size() - 1;
            if (last < count || !codeList.get(last).equals(new AsmPatterns.Instruction("ret", "", ""))) { end = start; continue; }
            boolean mirrored = true;
            Set<String> poppedBytes = new HashSet<>();
            for (int k = 0; k < count; k++) {
                String reg = codeList.get(k).left();
                if (!codeList.get(last - 1 - k).equals(new AsmPatterns.Instruction("pop", reg, ""))) { mirrored = false; break; }
                poppedBytes.addAll(AsmPatterns.registerBytes(reg));
            }
            if (!mirrored || !Collections.disjoint(poppedBytes, scratchBytes)) { end = start; continue; }
            int body = count, bodyEnd = last - count, frame = 0;
            int frameDelta = body < bodyEnd ? AsmPatterns.saveStackAdjustment(codeList.get(body)) : 0;
            if (frameDelta < 0 && bodyEnd - 1 > body
                    && AsmPatterns.saveStackAdjustment(codeList.get(bodyEnd - 1)) == -frameDelta
                    && !codeList.get(bodyEnd - 1).op().equals("add")) {
                frame = -frameDelta;
                body++;
                bodyEnd--;
            }
            if (count == 0 && frame == 0) { end = start; continue; }
            if (frame > 0 && !AsmPatterns.frameAddressUnescaped(out, start)) { end = start; continue; }
            Map<Integer, Integer> depths = AsmPatterns.saveRemovalStackDepths(codeList, body, bodyEnd);
            if (depths == null) { end = start; continue; }

            Set<String> epilogueLabels = new HashSet<>();
            int epilLabelStart = bodyEnd;
            while (epilLabelStart > body && codeList.get(epilLabelStart - 1).op().endsWith(":")) {
                epilLabelStart--;
                String op = codeList.get(epilLabelStart).op();
                epilogueLabels.add(op.substring(0, op.length() - 1));
            }
            List<String> epilogueLines = new ArrayList<>();
            for (int e = bodyEnd; e < last; e++) {
                epilogueLines.add("\t" + out.get(positions.get(e)).split(";", 2)[0].strip());
            }

            var sums = AsmOptimizerCalleeSummaries.of(out);
            final Map<String, Integer> gs = globalStarts;
            final Set<String> dups = duplicates;
            final List<String> curOut = out;
            boolean modified = false;
            for (int k = bodyEnd - 1; k >= body; k--) {
                var n = codeList.get(k);
                if (!(n.op().equals("call") || n.op().equals("calr")) || !n.right().isEmpty()) continue;
                Integer d = depths.get(k);
                if (d == null || d != 0) continue;
                boolean straightFallthrough = (k == epilLabelStart - 1) && (epilLabelStart == bodyEnd);
                boolean labeledFallthrough = (k == epilLabelStart - 1) && (epilLabelStart < bodyEnd);
                int jumpToRemove = -1;
                if (!straightFallthrough && !labeledFallthrough) {
                    int nx = k + 1;
                    if (nx < bodyEnd && codeList.get(nx).op().matches("jr|jrl|jp")
                            && codeList.get(nx).right().isEmpty()
                            && epilogueLabels.contains(codeList.get(nx).left())) {
                        jumpToRemove = nx;
                    } else {
                        continue;
                    }
                }
                if (!straightFallthrough && epilogueLines.size() > 4) continue;
                String tgtLower = n.left();
                if (!AsmPatterns.isGlobalName(tgtLower) || tgtLower.equals(fnName)) continue;
                String tgtOrig = out.get(positions.get(k)).split(";", 2)[0].strip().split("\\s+")[1];
                if (!gs.containsKey(tgtOrig) || dups.contains(tgtOrig)) continue;
                if (consumesRetCache.computeIfAbsent(tgtOrig, t -> calleeConsumesReturnAddress(curOut, gs, dups, t))
                        && !AsmPatterns.callsUseOnlyStackArguments(curOut, tgtLower, 0, new HashSet<>())) continue;
                if (!poppedBytes.isEmpty() && (!sums.preservesPatterns(tgtLower, poppedBytes)
                        || !sums.doesNotReadEntry(tgtLower, poppedBytes))) continue;

                if (straightFallthrough && !modified) {
                    out.remove((int) positions.get(last));
                    for (int e = last - 1; e >= bodyEnd; e--) out.remove((int) positions.get(e));
                    List<String> repl = new ArrayList<>(epilogueLines);
                    repl.add("\tjp " + tgtOrig);
                    out.set(positions.get(k), String.join("\n", repl));
                    modified = true;
                } else {
                    if (jumpToRemove >= 0) out.remove((int) positions.get(jumpToRemove));
                    List<String> repl = new ArrayList<>(epilogueLines);
                    repl.add("\tjp " + tgtOrig);
                    out.set(positions.get(k), String.join("\n", repl));
                    modified = true;
                }
            }
            if (modified) {
                var flat = new ArrayList<String>(out.size() + 8);
                for (String l : out) {
                    if (l.indexOf('\n') >= 0) flat.addAll(Arrays.asList(l.split("\n", -1)));
                    else flat.add(l);
                }
                out = flat;
                globalStarts = null;
            }
            end = start;
        }
        return out;
    }

    private static final String INVERTIBLE_COND = "z|nz|c|nc|eq|ne|lt|le|gt|ge|ult|ule|ugt|uge|ov|nov|mi|pl|p|m|pe|po";
    private static final Pattern COND_BRANCH = Pattern.compile("(jr|jrl|jp) (" + INVERTIBLE_COND + "), (" + SYMBOL + ")");
    private static final Pattern UNCOND_BRANCH = Pattern.compile("(jr|jrl|jp) (" + SYMBOL + ")");
    private static final Pattern UNCOND_JP = Pattern.compile("jp " + SYMBOL);

    private static String invertCond(String cc) {
        return switch (cc) {
            case "z" -> "nz"; case "nz" -> "z";
            case "eq" -> "ne"; case "ne" -> "eq";
            case "c" -> "nc"; case "nc" -> "c";
            case "ult" -> "uge"; case "uge" -> "ult";
            case "ule" -> "ugt"; case "ugt" -> "ule";
            case "lt" -> "ge"; case "ge" -> "lt";
            case "le" -> "gt"; case "gt" -> "le";
            case "ov" -> "nov"; case "nov" -> "ov";
            case "pe" -> "po"; case "po" -> "pe";
            case "mi" -> "pl"; case "pl" -> "mi";
            case "m" -> "p"; case "p" -> "m";
            default -> null;
        };
    }

    private static boolean inUnlabeledJpTable(List<String> lines, int index) {
        String c = code(lines.get(index));
        if (!UNCOND_JP.matcher(c).matches()) return false;
        for (int k = index - 1; k >= 0; k--) {
            String p = code(lines.get(k));
            if (p.isEmpty()) continue;
            if (UNCOND_JP.matcher(p).matches()) return true;
            break;
        }
        for (int k = index + 1; k < lines.size(); k++) {
            String n = code(lines.get(k));
            if (n.isEmpty()) continue;
            if (UNCOND_JP.matcher(n).matches()) return true;
            break;
        }
        return false;
    }

    /** Replace branches to a bare {@code ret} label with {@code ret} (or {@code ret cc}
     *  when {@code allowConditionalRet} is enabled). Never deletes labels. */
    static List<String> foldBranchesToRet(List<String> lines, boolean allowConditionalRet) {
        Map<String, Integer> labels = new HashMap<>();
        Set<String> duplicates = new HashSet<>();
        for (int i = 0; i < lines.size(); i++) {
            String c = code(lines.get(i));
            if (LABEL.matcher(c).matches()) {
                String name = c.substring(0, c.length() - 1);
                if (labels.put(name, i) != null) duplicates.add(name);
            }
        }
        Set<String> bareRet = new HashSet<>();
        for (var e : labels.entrySet()) {
            if (duplicates.contains(e.getKey())) continue;
            int j = e.getValue() + 1;
            while (j < lines.size() && (code(lines.get(j)).isEmpty() || LABEL.matcher(code(lines.get(j))).matches())) j++;
            if (j < lines.size() && code(lines.get(j)).equals("ret")) bareRet.add(e.getKey());
        }
        if (bareRet.isEmpty()) return new ArrayList<>(lines);
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            String raw = out.get(i), c = code(raw);
            Matcher u = UNCOND_BRANCH.matcher(c);
            if (u.matches()) {
                String target = u.group(2);
                if (bareRet.contains(target) && AsmPatterns.registerBytes(target).isEmpty() && !inUnlabeledJpTable(out, i)) {
                    int cm = raw.indexOf(';');
                    String indent = raw.substring(0, raw.length() - raw.stripLeading().length());
                    out.set(i, indent + "ret" + (cm < 0 ? "" : " " + raw.substring(cm)));
                }
                continue;
            }
            if (allowConditionalRet) {
                Matcher cond = COND_BRANCH.matcher(c);
                if (cond.matches() && bareRet.contains(cond.group(3))) {
                    int cm = raw.indexOf(';');
                    String indent = raw.substring(0, raw.length() - raw.stripLeading().length());
                    out.set(i, indent + "ret " + cond.group(2) + (cm < 0 ? "" : " " + raw.substring(cm)));
                }
            }
        }
        return out;
    }

    /** Invert {@code jr/jrl/jp cc, L1; op2 L2; L1:} to {@code op2 !cc, L2; L1:},
     *  preserving {@code op2}'s width (never widening JR/JRL) and keeping {@code L1:}. */
    static List<String> invertBranchOverJump(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            Matcher b1 = COND_BRANCH.matcher(code(out.get(i)));
            if (!b1.matches()) continue;
            int j = i + 1;
            while (j < out.size() && code(out.get(j)).isEmpty()) j++;
            if (j >= out.size()) continue;
            Matcher b2 = UNCOND_BRANCH.matcher(code(out.get(j)));
            if (!b2.matches()) continue;
            String target2 = b2.group(2);
            if (!AsmPatterns.registerBytes(target2).isEmpty()) continue;
            String skipLabel = b1.group(3);
            boolean matchedSkip = false;
            for (int k = j + 1; k < out.size(); k++) {
                String ck = code(out.get(k));
                if (ck.isEmpty()) continue;
                if (LABEL.matcher(ck).matches()) {
                    if (ck.substring(0, ck.length() - 1).equals(skipLabel)) { matchedSkip = true; break; }
                    continue;
                }
                break;
            }
            if (!matchedSkip) continue;
            String inv = invertCond(b1.group(2));
            if (inv == null) continue;
            String raw1 = out.get(i), raw2 = out.get(j);
            String indent = raw1.substring(0, raw1.length() - raw1.stripLeading().length());
            int cm1 = raw1.indexOf(';'), cm2 = raw2.indexOf(';');
            String comment = cm1 >= 0 ? " " + raw1.substring(cm1) : (cm2 >= 0 ? " " + raw2.substring(cm2) : "");
            out.set(i, indent + b2.group(1) + " " + inv + ", " + target2 + comment);
            String extraComment = (cm1 >= 0 && cm2 >= 0) ? commentOnly(raw2) : null;
            if (extraComment == null) out.remove(j); else out.set(j, extraComment);
        }
        return out;
    }

    private static final Pattern FALLTHROUGH_BRANCH = Pattern.compile(
            "(?:jr|jrl|jp) (?:(?:z|nz|c|nc|eq|ne|lt|le|gt|ge|ult|ule|ugt|uge|ov|nov|mi|pl|p|m|pe|po|t), )?(" + SYMBOL + ")");

    static List<String> removeDeadInstructions(List<String> lines) {
        List<String> out = new ArrayList<>();
        boolean dead = false;
        for (String raw : lines) {
            String core = code(raw);
            if (core.isEmpty()) { out.add(raw); continue; }
            // Every label is an entry barrier: exports, computed targets and
            // references in separately assembled files may be invisible here.
            if (LABEL.matcher(core).matches() || !ORDINARY.contains(op(core))) {
                dead = false; out.add(raw); continue;
            }
            if (dead) {
                String comment = commentOnly(raw);
                if (comment != null) out.add(comment);
                continue;
            }
            out.add(raw);
            dead = core.equals("ret") || core.equals("reti")
                    || core.matches("(?:jp|jr|jrl) " + SYMBOL)
                    || core.matches("jp \\(x(?:wa|bc|de|hl|ix|iy|iz)\\)");
        }
        return out;
    }

    /** Eliminate conditional or unconditional branches whose target label is
     *  immediately next (separated only by comments, blanks, or adjacent labels). */
    static List<String> removeFallthroughBranches(List<String> lines) {
        List<String> out = new ArrayList<>(lines.size());
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            String core = code(raw);
            Matcher branch = FALLTHROUGH_BRANCH.matcher(core);
            if (branch.matches()) {
                String target = branch.group(1);
                if (AsmPatterns.registerBytes(target).isEmpty()) {
                    boolean fallsThrough = false;
                    for (int j = i + 1; j < lines.size(); j++) {
                        String next = code(lines.get(j));
                        if (next.isEmpty()) continue;
                        if (LABEL.matcher(next).matches()) {
                            if (next.substring(0, next.length() - 1).equals(target)) {
                                fallsThrough = true;
                                break;
                            }
                            continue;
                        }
                        break;
                    }
                    if (fallsThrough) {
                        String comment = commentOnly(raw);
                        if (comment != null) out.add(comment);
                        continue;
                    }
                }
            }
            out.add(raw);
        }
        return out;
    }
}
