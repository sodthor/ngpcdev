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
    private final Map<String, Summary> memoLiveIn = new HashMap<>();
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
        memoPacked.clear(); memoPatterns.clear(); memoLiveIn.clear(); inProgress.clear();
        stackArgMemo.clear(); returnDeadMemo.clear(); tokenCounts = null;
    }

    /** Memo for AsmPatterns.callsUseOnlyStackArguments, keyed "callee:arguments". */
    final Map<String, Boolean> stackArgMemo = new HashMap<>();
    /** Memo for AsmPatterns.returnedBytesDeadAtCallers, keyed "fn:bytes". */
    final Map<String, Boolean> returnDeadMemo = new HashMap<>();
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
            if (core.indexOf('\t') >= 0) core = core.replace('\t', ' ').replaceAll(" {2,}", " ");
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

    /** True when known direct callee `target` never reads the entry value of any lane
     *  in `bytes` before overwriting it (ignoring mirrored prologue push / epilogue pop). */
    boolean doesNotReadEntry(String target, Set<String> bytes) {
        if (bytes.isEmpty()) return true;
        Summary s = liveInPatterns(target);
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
        int body = saves, bodyEnd = last - saves, frame = 0, extra = 0;
        int frameDelta = body < bodyEnd ? AsmPatterns.saveStackAdjustment(code.get(body)) : 0;
        if (!earlyReturn && frameDelta < 0 && bodyEnd - 1 > body) {
            int relExtra = AsmPatterns.frameReleaseExtra(code.get(bodyEnd - 1), -frameDelta);
            if (relExtra >= 0) {
                frame = -frameDelta;
                extra = relExtra;
                body++;
                bodyEnd--;
            }
        }
        var depths = (saves == 0 && frame == 0 && extra == 0)
            ? AsmPatterns.calleeStackDepths(code)
            : AsmPatterns.saveRemovalStackDepths(code, body, bodyEnd, extra);
        if (depths == null) return null;
        if (saves > 0) {
            int escaped = frame > 0
                ? AsmPatterns.escapedFrameBytes(snapshotList, f.start, code, f.pos, saves, bodyEnd, frame, depths)
                : (AsmPatterns.frameAddressUnescaped(snapshotList, f.start) ? 0 : -1);
            if (escaped < 0) return null;
            for (int i = body; i < bodyEnd; i++) {
                Integer di = depths.get(i);
                if (di == null) continue;
                var n = code.get(i);
                String core = f.cores.get(i);
                if (!core.contains("xsp") || n.op().equals("lda")
                        || (n.op().equals("ld") && !n.left().contains("xsp") && n.right().equals("xsp"))) continue;
                Matcher refs = XSP_SLOT.matcher(core);
                while (refs.find()) {
                    int off = Integer.parseInt(refs.group(1)) - di;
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
            if (!depths.containsKey(i)) continue;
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
                if (op.equals("jp") && n.right().isEmpty() && AsmPatterns.isGlobalName(n.left())
                        && saves == 0 && frame == 0) {
                    Summary tail = clobberPatterns(n.left());
                    acc = acc.union(tail == null ? ALL : tail);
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
            if (!op.equals("swi") && AsmPatterns.frameOpaqueButStackFree(n, core)) {
                touchedAll.addAll(AsmPatterns.operandBytes(core));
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

    private Summary liveInPatterns(String target) {
        if (memoLiveIn.containsKey(target)) return memoLiveIn.get(target);
        if (!AsmPatterns.isGlobalName(target) || inProgress.size() > 200 || !inProgress.add("l:" + target)) return null;
        Summary result = null;
        try { result = computeLiveIn(target); }
        finally { inProgress.remove("l:" + target); }
        memoLiveIn.put(target, result);
        return result;
    }

    private static final Map<String, Integer> LANE_BIT = new HashMap<>();
    private static final String[] BIT_LANE;
    private static final long ALL_LO = -1L;
    private static final long ALL_HI;
    static {
        List<String> all = new ArrayList<>();
        for (String r : List.of("xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz",
                "xwa0", "xbc0", "xde0", "xhl0", "xwa1", "xbc1", "xde1", "xhl1",
                "xwa2", "xbc2", "xde2", "xhl2", "xwa3", "xbc3", "xde3", "xhl3")) {
            for (String b : AsmPatterns.registerBytes(r)) {
                if (!LANE_BIT.containsKey(b)) {
                    LANE_BIT.put(b, all.size());
                    all.add(b);
                }
            }
        }
        BIT_LANE = all.toArray(new String[0]);
        ALL_HI = (BIT_LANE.length >= 64) ? ((1L << (BIT_LANE.length - 64)) - 1L) : 0L;
    }

    private static long maskLo(Set<String> bytes) {
        long m = 0L;
        for (String b : bytes) {
            Integer idx = LANE_BIT.get(b);
            if (idx != null && idx < 64) m |= (1L << idx);
        }
        return m;
    }

    private static long maskHi(Set<String> bytes) {
        long m = 0L;
        for (String b : bytes) {
            Integer idx = LANE_BIT.get(b);
            if (idx != null && idx >= 64) m |= (1L << (idx - 64));
        }
        return m;
    }

    private static long summaryLo(Summary s) {
        if (s == null) return ALL_LO;
        return s.complement() ? (ALL_LO & ~maskLo(s.set())) : maskLo(s.set());
    }

    private static long summaryHi(Summary s) {
        if (s == null) return ALL_HI;
        return s.complement() ? (ALL_HI & ~maskHi(s.set())) : maskHi(s.set());
    }

    private static Summary maskToSummary(long lo, long hi) {
        if (lo == 0L && hi == 0L) return NONE;
        if (lo == ALL_LO && hi == ALL_HI) return ALL;
        var set = new HashSet<String>();
        for (int i = 0; i < BIT_LANE.length; i++) {
            boolean bit = i < 64 ? ((lo >>> i) & 1L) != 0L : ((hi >>> (i - 64)) & 1L) != 0L;
            if (bit) set.add(BIT_LANE[i]);
        }
        return new Summary(set, false);
    }

    private Summary computeLiveIn(String target) {
        FuncInfo f = info(target);
        if (f == null || !f.bankStable || !f.labelsUnique) return null;
        var code = f.code;
        if (code.isEmpty()) return null;
        if (code.size() == 1 && code.get(0).op().equals("jp") && code.get(0).right().isEmpty()
                && AsmPatterns.isGlobalName(code.get(0).left())) {
            return liveInPatterns(code.get(0).left());
        }
        int last = code.size() - 1;
        String tailTarget = null;
        var lastInsn = code.get(last);
        if (lastInsn.op().equals("jp") && lastInsn.right().isEmpty() && AsmPatterns.isGlobalName(lastInsn.left())) {
            tailTarget = lastInsn.left();
        } else if (!lastInsn.equals(RET)) {
            return null;
        }
        boolean earlyReturn = false;
        for (int i = 0; i < last; i++) {
            if (!RET_OPS.matcher(code.get(i).op()).matches()) continue;
            if (!code.get(i).equals(RET)) return null;
            earlyReturn = true;
        }
        int saves = 0, savedBytes = 0;
        while (!earlyReturn && 2 * (saves + 1) <= last && code.get(saves).op().equals("push")) {
            String reg = code.get(saves).left();
            Set<String> lb = AsmPatterns.registerBytes(reg);
            if (lb.isEmpty() || !code.get(last - 1 - saves).equals(new AsmPatterns.Instruction("pop", reg, ""))) break;
            savedBytes += lb.size();
            saves++;
        }
        int body = saves, bodyEnd = last - saves, frame = 0, extra = 0;
        int frameDelta = body < bodyEnd ? AsmPatterns.saveStackAdjustment(code.get(body)) : 0;
        if (!earlyReturn && frameDelta < 0 && bodyEnd - 1 > body) {
            int relExtra = AsmPatterns.frameReleaseExtra(code.get(bodyEnd - 1), -frameDelta);
            if (relExtra >= 0) {
                frame = -frameDelta;
                extra = relExtra;
                body++;
                bodyEnd--;
            }
        }
        var depths = (saves == 0 && frame == 0 && extra == 0)
            ? AsmPatterns.calleeStackDepths(code)
            : AsmPatterns.saveRemovalStackDepths(code, body, bodyEnd, extra);
        if (depths == null) return null;
        if (saves > 0) {
            int escaped = frame > 0
                ? AsmPatterns.escapedFrameBytes(snapshotList, f.start, code, f.pos, saves, bodyEnd, frame, depths)
                : (AsmPatterns.frameAddressUnescaped(snapshotList, f.start) ? 0 : -1);
            if (escaped < 0) return null;
            for (int i = body; i < bodyEnd; i++) {
                Integer di = depths.get(i);
                if (di == null) continue;
                var n = code.get(i);
                String core = f.cores.get(i);
                if (!core.contains("xsp") || n.op().equals("lda")
                        || (n.op().equals("ld") && !n.left().contains("xsp") && n.right().equals("xsp"))) continue;
                Matcher refs = XSP_SLOT.matcher(core);
                while (refs.find()) {
                    int off = Integer.parseInt(refs.group(1)) - di;
                    int w = AsmPatterns.stackAccessWidth(n);
                    if (w == 0) return null;
                    if (off >= frame && off < frame + savedBytes + 4) return null;
                    if (off >= 0 && off < frame && off + w > frame) return null;
                }
            }
        }
        long exitLo = 0L, exitHi = 0L;
        if (tailTarget != null) {
            Summary t = liveInPatterns(tailTarget);
            exitLo = summaryLo(t); exitHi = summaryHi(t);
        }
        int len = bodyEnd - body;
        if (len <= 0) return maskToSummary(exitLo, exitHi);
        Map<String, Integer> lblIdx = new HashMap<>();
        for (int idx = 0; idx < len; idx++) {
            String op = code.get(body + idx).op();
            if (op.endsWith(":")) lblIdx.put(op.substring(0, op.length() - 1), idx);
        }
        int[][] succs = new int[len][];
        boolean[] fallsToExit = new boolean[len];
        long[] rLo = new long[len], rHi = new long[len];
        long[] kLo = new long[len], kHi = new long[len];
        long ldirLo = maskLo(AsmPatterns.operandBytes("bc xde xhl"));
        long ldirHi = maskHi(AsmPatterns.operandBytes("bc xde xhl"));
        for (int idx = 0; idx < len; idx++) {
            int k = body + idx;
            if (!depths.containsKey(k)) { succs[idx] = new int[0]; continue; }
            var n = code.get(k);
            String op = n.op();
            String core = f.cores.get(k);
            if (op.endsWith(":")) {
                if (idx + 1 < len) succs[idx] = new int[]{idx + 1};
                else { succs[idx] = new int[0]; fallsToExit[idx] = true; }
                continue;
            }
            if (n.equals(RET) || AsmPatterns.isUnreachableTrap(n)) {
                succs[idx] = new int[0];
                continue;
            }
            if (op.equals("djnz")) {
                Integer ti = lblIdx.get(n.right().isEmpty() ? n.left() : n.right());
                if (ti == null) return null;
                Set<String> rb = AsmPatterns.registerBytes(n.right().isEmpty() ? "b" : n.left());
                rLo[idx] = maskLo(rb); rHi[idx] = maskHi(rb);
                if (idx + 1 < len) succs[idx] = new int[]{ti, idx + 1};
                else { succs[idx] = new int[]{ti}; fallsToExit[idx] = true; }
                continue;
            }
            if (JUMP_OPS.matcher(op).matches()) {
                if (n.right().isEmpty()) {
                    Integer ti = lblIdx.get(n.left());
                    if (ti != null) { succs[idx] = new int[]{ti}; continue; }
                    if (op.equals("jp") && AsmPatterns.isGlobalName(n.left())) {
                        Summary sub = liveInPatterns(n.left());
                        rLo[idx] = summaryLo(sub); rHi[idx] = summaryHi(sub);
                        succs[idx] = new int[0];
                        continue;
                    }
                    return null;
                }
                Integer ti = lblIdx.get(n.right());
                if (ti == null) return null;
                if (idx + 1 < len) succs[idx] = new int[]{ti, idx + 1};
                else { succs[idx] = new int[]{ti}; fallsToExit[idx] = true; }
                continue;
            }
            if (idx + 1 < len) succs[idx] = new int[]{idx + 1};
            else { succs[idx] = new int[0]; fallsToExit[idx] = true; }
            if (op.equals("call") || op.equals("calr")) {
                Summary sub = liveInPatterns(n.left());
                rLo[idx] = summaryLo(sub); rHi[idx] = summaryHi(sub);
                continue;
            }
            if (core.matches("(?:ldirw?|lddrw?) \\(xde[+-]\\),\\s*\\(xhl[+-]\\)")) {
                rLo[idx] = ldirLo; rHi[idx] = ldirHi;
                continue;
            }
            var eff = AsmPatterns.memoryImmediateEffect(n);
            String eop = eff.op();
            if (!AsmPatterns.dataflowInstruction(eff, core)) {
                if (!op.equals("swi") && AsmPatterns.frameOpaqueButStackFree(n, core)) {
                    Set<String> r = AsmPatterns.operandBytes(core);
                    rLo[idx] = maskLo(r); rHi[idx] = maskHi(r);
                } else {
                    rLo[idx] = ALL_LO; rHi[idx] = ALL_HI;
                }
                continue;
            }
            if (eop.equals("ld") || eop.equals("lda") || eop.equals("pop")) {
                Set<String> r = AsmPatterns.operandBytes(eff.right());
                Set<String> lb = AsmPatterns.registerBytes(eff.left());
                long rl = maskLo(r), rh = maskHi(r);
                if (lb.isEmpty()) {
                    Set<String> lr = AsmPatterns.operandBytes(eff.left());
                    rl |= maskLo(lr); rh |= maskHi(lr);
                }
                rLo[idx] = rl; rHi[idx] = rh;
                kLo[idx] = maskLo(lb); kHi[idx] = maskHi(lb);
            } else if (eop.equals("scc") && !AsmPatterns.registerBytes(eff.right()).isEmpty()) {
                Set<String> rb = AsmPatterns.registerBytes(eff.right());
                kLo[idx] = maskLo(rb); kHi[idx] = maskHi(rb);
            } else if ((eop.equals("extz") || eop.equals("exts")) && !AsmPatterns.zeroExtensionBytes(eff.left()).isEmpty()) {
                Set<String> r = AsmPatterns.operandBytes(core);
                Set<String> cl = AsmPatterns.zeroExtensionBytes(eff.left());
                long clLo = maskLo(cl), clHi = maskHi(cl);
                rLo[idx] = maskLo(r) & ~clLo; rHi[idx] = maskHi(r) & ~clHi;
                kLo[idx] = clLo; kHi[idx] = clHi;
            } else if (eop.equals("and") && !AsmPatterns.registerBytes(eff.left()).isEmpty()
                    && AsmOptimizer.parseAsmImmediate(eff.right()).isPresent()) {
                Set<String> r = AsmPatterns.operandBytes(core);
                Set<String> cl = AsmPatterns.constantMaskClearedBytes(eff.left(), AsmOptimizer.parseAsmImmediate(eff.right()).getAsLong());
                long clLo = maskLo(cl), clHi = maskHi(cl);
                rLo[idx] = maskLo(r) & ~clLo; rHi[idx] = maskHi(r) & ~clHi;
                kLo[idx] = clLo; kHi[idx] = clHi;
            } else if (eop.equals("xor") && eff.left().equals(eff.right()) && !AsmPatterns.registerBytes(eff.left()).isEmpty()) {
                Set<String> lb = AsmPatterns.registerBytes(eff.left());
                kLo[idx] = maskLo(lb); kHi[idx] = maskHi(lb);
            } else if ((eop.equals("mul") || eop.equals("muls")) && AsmPatterns.width(eff.left()) == 32) {
                Set<String> loHalf = AsmPatterns.registerBytes(AsmPatterns.lowHalfRegister(eff.left()));
                Set<String> rr = AsmPatterns.operandBytes(eff.right());
                rLo[idx] = maskLo(loHalf) | maskLo(rr); rHi[idx] = maskHi(loHalf) | maskHi(rr);
                Set<String> lb = AsmPatterns.registerBytes(eff.left());
                kLo[idx] = maskLo(lb); kHi[idx] = maskHi(lb);
            } else {
                Set<String> r = AsmPatterns.operandBytes(core);
                rLo[idx] = maskLo(r); rHi[idx] = maskHi(r);
            }
        }
        long[] inLo = new long[len], inHi = new long[len];
        boolean changed = true;
        int iters = 0;
        while (changed && ++iters <= 64) {
            changed = false;
            for (int idx = len - 1; idx >= 0; idx--) {
                long oLo = fallsToExit[idx] ? exitLo : 0L;
                long oHi = fallsToExit[idx] ? exitHi : 0L;
                for (int s : succs[idx]) { oLo |= inLo[s]; oHi |= inHi[s]; }
                long nLo = rLo[idx] | (oLo & ~kLo[idx]);
                long nHi = rHi[idx] | (oHi & ~kHi[idx]);
                if (nLo != inLo[idx] || nHi != inHi[idx]) {
                    inLo[idx] = nLo; inHi[idx] = nHi;
                    changed = true;
                }
            }
        }
        return changed ? null : maskToSummary(inLo[0], inHi[0]);
    }

    private static Summary finish(Summary acc, Summary extra, Set<String> saved) {
        return acc.union(extra).minus(saved);
    }
}
