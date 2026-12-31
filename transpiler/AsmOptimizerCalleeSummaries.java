import java.util.*;
import java.util.regex.*;

/** Memoized whole-module callee "clobber" summaries.
 *
 *  Both callee-preservation proofs used by the optimizer ask the same question
 *  for a known direct callee: which register lanes can differ on return? The old
 *  per-query implementations rescanned and reparsed the entire module for every
 *  call instruction, which dominated Xenon's optimization time. This class builds
 *  a function index once per distinct module content, caches each parsed function
 *  body (validated by exact line identity/equality), and memoizes one summary per
 *  callee. A query `bytes` is preserved iff it does not intersect the summary.
 *
 *  Summaries are exact for acyclic call graphs. Recursive cycles cut the cycle
 *  edge conservatively (the nested callee is treated as clobbering everything). */
final class AsmOptimizerCalleeSummaries {
    /** clobbered = complement ? ALL - set : set */
    record Summary(Set<String> set, boolean complement) {
        boolean hits(Set<String> bytes) {
            return complement ? !set.containsAll(bytes) : !Collections.disjoint(set, bytes);
        }
        Summary union(Summary o) {
            if (!complement && !o.complement) {
                var u = new HashSet<>(set); u.addAll(o.set); return new Summary(u, false);
            }
            if (complement && o.complement) {
                var i = new HashSet<>(set); i.retainAll(o.set); return new Summary(i, true);
            }
            Summary c = complement ? this : o, f = complement ? o : this;
            var d = new HashSet<>(c.set); d.removeAll(f.set); return new Summary(d, true);
        }
        Summary minus(Set<String> saved) {
            if (saved.isEmpty()) return this;
            if (complement) { var u = new HashSet<>(set); u.addAll(saved); return new Summary(u, true); }
            var d = new HashSet<>(set); d.removeAll(saved); return new Summary(d, false);
        }
    }
    private static final Summary ALL = new Summary(Set.of(), true);
    private static final Summary NONE = new Summary(Set.of(), false);

    private static final class FuncInfo {
        int start, end;
        String[] refs;
        List<Integer> pos = new ArrayList<>();
        List<AsmPatterns.Instruction> code = new ArrayList<>();
        List<String> cores = new ArrayList<>();
        Set<String> labels = new HashSet<>();
        boolean labelsUnique = true, bankStable = true;
    }

    private static final Pattern XSP_SLOT = Pattern.compile("\\(xsp\\+(\\d+)\\)");
    private static final Pattern NAME_TOKEN = Pattern.compile("(?<![\\w.$])[a-z][a-z0-9]*(?![\\w.$])");
    private static final Pattern Q_ALIAS = Pattern.compile("\\bq(wa|bc|de|hl)\\b");
    private static final Pattern ADD_SUB_XSP = Pattern.compile("(?:add|sub) xsp, -?\\d+");
    private static final Pattern INC_DEC_XSP = Pattern.compile("(?:inc|dec) [1-8], xsp");
    private static final Pattern ADDB_SUBB_IMM = Pattern.compile("(?:addb|subb) \\([^)]*\\), (?:[0-9]+|0[0-9a-f]+h)");
    private static final Pattern RET_OPS = Pattern.compile("ret|reti|retd");
    private static final Pattern JUMP_OPS = Pattern.compile("jr|jrl|jp");
    private static final AsmPatterns.Instruction RET = new AsmPatterns.Instruction("ret", "", "");

    private static final ThreadLocal<AsmOptimizerCalleeSummaries> CURRENT = new ThreadLocal<>();

    private List<String> source;
    private long stamp = Long.MIN_VALUE;
    private String[] snapshot = new String[0];
    private List<String> snapshotList = List.of();
    private final Map<String, Integer> starts = new HashMap<>();
    private final Set<String> duplicates = new HashSet<>();
    private final Map<String, FuncInfo> infos = new HashMap<>();
    private final Map<String, Summary> memoPacked = new HashMap<>();
    private final Map<String, Summary> memoPatterns = new HashMap<>();
    private final Set<String> inProgress = new HashSet<>();

    static AsmOptimizerCalleeSummaries of(List<String> lines) {
        AsmOptimizerCalleeSummaries cur = CURRENT.get();
        if (cur == null) { cur = new AsmOptimizerCalleeSummaries(); CURRENT.set(cur); }
        cur.sync(lines);
        return cur;
    }

    private void sync(List<String> lines) {
        AsmPatterns.TrackedLines tracked = lines instanceof AsmPatterns.TrackedLines t ? t : null;
        if (source == lines && tracked != null && tracked.mutationStamp() == stamp
                && snapshot.length == lines.size()) return;
        long newStamp = tracked != null ? tracked.mutationStamp() : Long.MIN_VALUE;
        if (snapshot.length == lines.size()) {
            // Same length: find differing lines. If none touch a global label or END
            // (old or new), the function index stays valid and only memos reset.
            boolean structural = false, changed = false;
            for (int i = 0; i < snapshot.length; i++) {
                String a = snapshot[i], b = lines.get(i);
                if (a == b || a.equals(b)) continue;
                changed = true;
                if (AsmPatterns.isGlobalLabelRaw(a) || AsmPatterns.isGlobalLabelRaw(b) || isEndLine(a) || isEndLine(b)
                        || a.indexOf('\n') >= 0 || b.indexOf('\n') >= 0) { structural = true; break; }
            }
            if (!changed) { source = lines; stamp = newStamp; return; }
            if (!structural) {
                for (int i = 0; i < snapshot.length; i++) snapshot[i] = lines.get(i);
                source = lines; stamp = newStamp;
                clearMemos();
                return;
            }
        }
        source = lines;
        stamp = newStamp;
        snapshot = lines.toArray(new String[0]);
        snapshotList = Arrays.asList(snapshot);
        clearMemos();
        starts.clear(); duplicates.clear();
        for (int i = 0; i < snapshot.length; i++) {
            if (!AsmPatterns.isGlobalLabelRaw(snapshot[i])) continue;
            String core = AsmPatterns.coreLower(snapshot[i]);
            String name = core.substring(0, core.length() - 1);
            if (starts.putIfAbsent(name, i) != null) duplicates.add(name);
        }
    }

    private void clearMemos() {
        memoPacked.clear(); memoPatterns.clear(); inProgress.clear();
        stackArgMemo.clear(); tokenCounts = null;
    }

    /** Memo for AsmPatterns.callsUseOnlyStackArguments, keyed "callee:arguments". */
    final Map<String, Boolean> stackArgMemo = new HashMap<>();
    private Map<String, Integer> tokenCounts;

    /** Number of module lines (comments stripped, case-insensitive) containing identifier `tokLower`. */
    int tokenLineCount(String tokLower) {
        if (tokenCounts == null) tokenCounts = AsmPatterns.countIdentLines(snapshotList, true);
        return tokenCounts.getOrDefault(tokLower, 0);
    }

    /** Symbol definitions (`name equ value`) emitted between or after functions; not code. */
    private static final java.util.regex.Pattern EQU_DIRECTIVE =
        java.util.regex.Pattern.compile("[\\w.$]+\\s+(?:equ|eval)\\s+.+");

    private static boolean isEndLine(String raw) {
        int i = 0, n = raw.length();
        while (i < n && Character.isWhitespace(raw.charAt(i))) i++;
        if (i >= n || (raw.charAt(i) != 'e' && raw.charAt(i) != 'E')) return false;
        return AsmPatterns.coreLower(raw).equals("end");
    }

    private FuncInfo info(String name) {
        if (duplicates.contains(name)) return null;
        Integer s = starts.get(name);
        if (s == null) return null;
        int end = s + 1;
        while (end < snapshot.length && !AsmPatterns.isGlobalLabelRaw(snapshot[end]) && !isEndLine(snapshot[end])) end++;
        FuncInfo f = infos.get(name);
        if (f != null && f.start == s && f.end == end) {
            boolean ok = true;
            for (int i = 0; i < f.refs.length; i++) {
                String a = f.refs[i], b = snapshot[s + i];
                if (a != b && !a.equals(b)) { ok = false; break; }
            }
            if (ok) return f;
        }
        f = new FuncInfo();
        f.start = s; f.end = end;
        f.refs = Arrays.copyOfRange(snapshot, s, end);
        for (int i = s + 1; i < end; i++) {
            if (snapshot[i].startsWith(AsmOptimizer.PROTECTED_END)) break;
            String core = AsmPatterns.coreLower(snapshot[i]);
            if (core.isEmpty() || EQU_DIRECTIVE.matcher(core).matches()) continue;
            f.pos.add(i); f.cores.add(core);
            f.code.add(AsmPatterns.parseCore(core));
            if (AsmPatterns.hasUnstableBankOp(core)) f.bankStable = false;
            if (core.endsWith(":") && !f.labels.add(core.substring(0, core.length() - 1))) f.labelsUnique = false;
        }
        infos.put(name, f);
        return f;
    }

    /** Equivalent of the former AsmOptimizerBytePacking.preserves(). */
    boolean preservesPacked(String target, Set<String> bytes) {
        Summary s = clobberPacked(target);
        return s != null && !s.hits(bytes);
    }

    /** Equivalent of the former AsmPatterns.calleePreservesBytes(). */
    boolean preservesPatterns(String target, Set<String> bytes) {
        if (bytes.isEmpty()) return true;
        Summary s = clobberPatterns(target);
        return s != null && !s.hits(bytes);
    }

    private static Set<String> touchedPacked(String raw) {
        var touched = new HashSet<>(AsmPatterns.operandBytes(raw));
        Matcher names = NAME_TOKEN.matcher(raw);
        while (names.find()) touched.addAll(AsmOptimizerQAllocation.lanes(names.group()));
        return touched;
    }

    private Summary clobberPacked(String target) {
        if (memoPacked.containsKey(target)) return memoPacked.get(target);
        if (!AsmPatterns.isGlobalName(target) || inProgress.size() > 200 || !inProgress.add("p:" + target)) return null;
        Summary result = null;
        try { result = computePacked(target); }
        finally { inProgress.remove("p:" + target); }
        memoPacked.put(target, result);
        return result;
    }

    private Summary computePacked(String target) {
        FuncInfo f = info(target);
        if (f == null) return null;
        var code = f.code;
        int last = code.size() - 1, saves = 0;
        if (last < 0 || !code.get(last).op().equals("ret")) return null;
        while (saves < last && code.get(saves).op().equals("push")
                && !AsmOptimizerQAllocation.lanes(code.get(saves).left()).isEmpty()) saves++;
        if (last - saves < saves) return null;
        var saved = new HashSet<String>();
        int saveSize = 0;
        for (int k = 0; k < saves; k++) {
            if (!code.get(last - 1 - k).equals(new AsmPatterns.Instruction("pop", code.get(k).left(), ""))) return null;
            var lanes = AsmOptimizerQAllocation.lanes(code.get(k).left());
            saved.addAll(lanes); saveSize += lanes.size();
        }
        var depths = AsmPatterns.saveRemovalStackDepths(code, saves, last - saves);
        if (depths == null) return null;
        Summary acc = NONE;
        var touchedAll = new HashSet<String>();
        for (int k = saves; k < last - saves; k++) {
            String raw = f.cores.get(k);
            var n = code.get(k);
            if (n.op().endsWith(":")) continue;
            if (n.op().equals("call")) {
                Summary nested = clobberPacked(n.left());
                if (nested == null) return null;
                acc = acc.union(nested);
                continue;
            }
            if (n.op().equals("djnz")) { touchedAll.addAll(touchedPacked(raw)); continue; }
            if (JUMP_OPS.matcher(n.op()).matches()) continue;
            if (!AsmPatterns.dataflowInstruction(n, Q_ALIAS.matcher(raw).replaceAll("x$1"))) return null;
            if (raw.contains("xsp") && !ADD_SUB_XSP.matcher(raw).matches() && !INC_DEC_XSP.matcher(raw).matches()) {
                if (n.op().equals("lda") || raw.replaceAll("\\(xsp\\+\\d+\\)", "").contains("xsp")) return null;
                Matcher refs = XSP_SLOT.matcher(raw);
                while (refs.find()) {
                    Integer depth = depths.get(k);
                    if (depth == null) return null;
                    int at = Integer.parseInt(refs.group(1)) - depth;
                    int width = Math.max(AsmOptimizerQAllocation.lanes(n.left()).size(),
                        AsmOptimizerQAllocation.lanes(n.right()).size());
                    if (width == 0 || at < saveSize + 4 && at + width > 0) return null;
                }
            }
            touchedAll.addAll(touchedPacked(raw));
        }
        return acc.union(new Summary(touchedAll, false)).minus(saved);
    }

    private Summary clobberPatterns(String target) {
        if (memoPatterns.containsKey(target)) return memoPatterns.get(target);
        if (!AsmPatterns.isGlobalName(target) || inProgress.size() > 200 || !inProgress.add("b:" + target)) return null;
        Summary result = null;
        try { result = computePatterns(target); }
        finally { inProgress.remove("b:" + target); }
        memoPatterns.put(target, result);
        return result;
    }

    private Summary computePatterns(String target) {
        FuncInfo f = info(target);
        if (f == null || !f.bankStable || !f.labelsUnique) return null;
        var code = f.code;
        if (code.isEmpty()) return null;
        if (code.size() == 1 && code.get(0).op().equals("jp") && code.get(0).right().isEmpty()
                && AsmPatterns.isGlobalName(code.get(0).left())) {
            return clobberPatterns(code.get(0).left());
        }
        int last = code.size() - 1;
        String tailTarget = null;
        var lastInsn = code.get(last);
        if (lastInsn.op().equals("jp") && lastInsn.right().isEmpty() && AsmPatterns.isGlobalName(lastInsn.left())) {
            tailTarget = lastInsn.left();
        } else if (!lastInsn.equals(RET)) {
            return null;
        }
        // Early plain RETs are exact exits only when nothing is restored on the
        // way out; every PUSH/POP then counts as a touch, as does every other write.
        boolean earlyReturn = false;
        for (int i = 0; i < last; i++) {
            if (!RET_OPS.matcher(code.get(i).op()).matches()) continue;
            if (!code.get(i).equals(new AsmPatterns.Instruction("ret", "", ""))) return null;
            earlyReturn = true;
        }
        int saves = 0, savedBytes = 0;
        Set<String> savedLanes = new HashSet<>();
        while (!earlyReturn && 2 * (saves + 1) <= last && code.get(saves).op().equals("push")) {
            String reg = code.get(saves).left();
            Set<String> lb = AsmPatterns.registerBytes(reg);
            if (lb.isEmpty() || !code.get(last - 1 - saves).equals(new AsmPatterns.Instruction("pop", reg, ""))) break;
            savedLanes.addAll(lb);
            savedBytes += lb.size();
            saves++;
        }
        int body = saves, bodyEnd = last - saves, frame = 0;
        int frameDelta = body < bodyEnd ? AsmPatterns.saveStackAdjustment(code.get(body)) : 0;
        if (!earlyReturn && frameDelta < 0 && bodyEnd - 1 > body && AsmPatterns.saveStackAdjustment(code.get(bodyEnd - 1)) == -frameDelta) {
            frame = -frameDelta;
            body++;
            bodyEnd--;
        }
        var depths = AsmPatterns.saveRemovalStackDepths(code, body, bodyEnd);
        if (depths == null || depths.size() != bodyEnd - body) return null;
        if (saves > 0) {
            int escaped = frame > 0
                ? AsmPatterns.escapedFrameBytes(snapshotList, f.start, code, f.pos, saves, bodyEnd, frame, depths)
                : (AsmPatterns.frameAddressUnescaped(snapshotList, f.start) ? 0 : -1);
            if (escaped < 0) return null;
            for (int i = body; i < bodyEnd; i++) {
                var n = code.get(i);
                String core = f.cores.get(i);
                if (!core.contains("xsp") || n.op().equals("lda")) continue;
                Matcher refs = XSP_SLOT.matcher(core);
                while (refs.find()) {
                    int off = Integer.parseInt(refs.group(1)) - depths.get(i);
                    int w = AsmPatterns.stackAccessWidth(n);
                    if (w == 0) return null;
                    if (off >= frame && off < frame + savedBytes + 4) return null;
                    if (off >= 0 && off < frame && off + w > frame) return null;
                }
            }
        }
        Summary acc = NONE;
        var touchedAll = new HashSet<String>();
        for (int i = body; i < bodyEnd; i++) {
            var n = code.get(i);
            String op = n.op();
            if (op.endsWith(":") || n.equals(RET)) continue;
            if (op.equals("call") || op.equals("calr")) {
                Summary nested = clobberPatterns(n.left());
                acc = acc.union(nested == null ? ALL : nested);
                continue;
            }
            if (op.equals("djnz")) {
                // Local back/forward branch that also decrements its register (B when omitted).
                if (!f.labels.contains(n.right().isEmpty() ? n.left() : n.right())) return finish(acc, ALL, savedLanes);
                touchedAll.addAll(AsmPatterns.registerBytes(n.right().isEmpty() ? "b" : n.left()));
                continue;
            }
            if (JUMP_OPS.matcher(op).matches()) {
                if (op.equals("jp") && n.right().isEmpty() && n.left().equals("0ffffh")) {
                    // Non-returning LLVM unreachable trap cannot clobber caller-live lanes on return.
                    continue;
                }
                if (!f.labels.contains(n.right().isEmpty() ? n.left() : n.right())) return finish(acc, ALL, savedLanes);
                continue;
            }
            String core = f.cores.get(i);
            if (core.matches("(?:ldirw?|lddrw?) \\(xde[+-]\\),\\s*\\(xhl[+-]\\)")) {
                touchedAll.addAll(AsmPatterns.registerBytes("bc"));
                touchedAll.addAll(AsmPatterns.registerBytes("xde"));
                touchedAll.addAll(AsmPatterns.registerBytes("xhl"));
                continue;
            }
            var eff = AsmPatterns.memoryImmediateEffect(n);
            if (!AsmPatterns.dataflowInstruction(eff, core)
                    && !AsmOptimizerQAllocation.isExtraSafeDataflow(n, core)) return finish(acc, ALL, savedLanes);
            touchedAll.addAll(AsmPatterns.operandBytes(core));
        }
        Summary res = finish(acc, new Summary(touchedAll, false), savedLanes);
        if (tailTarget != null) {
            Summary tail = clobberPatterns(tailTarget);
            return tail == null ? null : res.union(tail);
        }
        return res;
    }

    private static Summary finish(Summary acc, Summary extra, Set<String> saved) {
        return acc.union(extra).minus(saved);
    }
}
