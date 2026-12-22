import java.util.*;
import java.util.regex.*;

/**
 * Promotes hot cc900 stack slots — both private non-escaped frame locals and
 * read-only incoming stack arguments — into callee-saved bank-1/bank-2 registers
 * (XWA1..XHL2 / RWA1..RHL2 / QWA1..QHL2 / RA1..QH2, pushed at entry and popped
 * before every ret) or zero-cost already-saved bank-0 QIZ.
 *
 * Only runs on cc900 partial modules (`BANK_ZERO_ABI` + `PARTIAL_MODULE_MARKER`).
 * Because Toshiba cc900, C900ML.LIB, system.lib, NGPC BIOS (which uses bank 3),
 * and cc900 interrupt handlers never touch register banks 1 or 2, borrowing a
 * bank-1/2 register with entry `push` / exit `pop` is callee-saved across all
 * external calls, recursion, and interrupts, with zero side effects on bank-0
 * registers.
 */
final class AsmOptimizerCc900StackAlloc {
    private AsmOptimizerCc900StackAlloc() {}

    private static final Pattern XSP_MEM = Pattern.compile("\\(xsp(?:\\+(\\d+))?\\)");
    private static final Pattern LDA_XSP_OFF = Pattern.compile("xsp(?:\\+(\\d+))?");
    private static final Pattern LDA_XSP_ADJ = Pattern.compile("xsp([+-])(\\d+)");
    private static final Pattern ANY_BANKED = Pattern.compile(
        "\\b(?:[xrq](?:wa|bc|de|hl)[0-3]|[rq][wabcdehl][0-3]|sr|rfp|f|ldf|incf|decf|exx)\\b");
    private static final Pattern WORD_TOK = Pattern.compile("(?<![\\w.$])[a-z][a-z0-9]*(?![\\w.$])");

    private record BankHostSpec(String x32, String lo16, String hi16,
                                String b0, String b1, String b2, String b3) {}
    private static final List<BankHostSpec> BANK_HOSTS = List.of(
        new BankHostSpec("xwa1", "rwa1", "qwa1", "ra1", "rw1", "qa1", "qw1"),
        new BankHostSpec("xbc1", "rbc1", "qbc1", "rc1", "rb1", "qc1", "qb1"),
        new BankHostSpec("xde1", "rde1", "qde1", "re1", "rd1", "qe1", "qd1"),
        new BankHostSpec("xhl1", "rhl1", "qhl1", "rl1", "rh1", "ql1", "qh1"),
        new BankHostSpec("xwa2", "rwa2", "qwa2", "ra2", "rw2", "qa2", "qw2"),
        new BankHostSpec("xbc2", "rbc2", "qbc2", "rc2", "rb2", "qc2", "qb2"),
        new BankHostSpec("xde2", "rde2", "qde2", "re2", "rd2", "qe2", "qd2"),
        new BankHostSpec("xhl2", "rhl2", "qhl2", "rl2", "rh2", "ql2", "qh2")
    );

    private record SlotAccess(int codeIdx, int slotPos, int bits, boolean memIsLeft,
                              boolean pureWrite, boolean readOnly) {}

    private static final class CandidateSlot {
        final int pos;          // signed offset relative to entrySP (< 0 local frame, >= 4 incoming arg)
        final int size;         // 1, 2, or 4 bytes
        final boolean incoming; // true iff pos >= 4 (strictly read-only)
        final List<SlotAccess> accesses = new ArrayList<>();
        int weightedCycles;     // estimated cycles saved (loop-weighted x4)
        int rawBytes;           // estimated code bytes saved
        int loopRefs;           // number of static accesses inside a loop back-edge
        CandidateSlot(int pos, int size, boolean incoming) {
            this.pos = pos;
            this.size = size;
            this.incoming = incoming;
        }
    }

    /** A 16-bit half-host packing: either 1 word slot OR 1..2 byte slots. */
    private record HalfPack(CandidateSlot word, CandidateSlot byteLo, CandidateSlot byteHi,
                            int weightedCycles, int rawBytes, int loopRefs,
                            int preloadCy, int preloadBy) {
        int netCycles() { return weightedCycles - preloadCy; }
    }

    private record Preload(int origSlotPos, int bits, String targetReg) {}

    static List<String> run(List<String> lines) {
        var out = new ArrayList<>(lines);
        if (!lines.contains(AsmPatterns.BANK_ZERO_ABI)
                || !lines.contains(AsmPatterns.PARTIAL_MODULE_MARKER)) {
            return out;
        }
        for (int start = out.size() - 1; start >= 0; start--) {
            if (!AsmPatterns.isGlobalLabelRaw(out.get(start))) continue;
            int end = start + 1;
            while (end < out.size() && !AsmPatterns.isGlobalLabelRaw(out.get(end))
                    && !out.get(end).startsWith(AsmOptimizer.PROTECTED_END)
                    && !AsmPatterns.coreLower(out.get(end)).equals("end")) {
                end++;
            }
            optimizeFunction(out, start, end);
        }
        var flat = new ArrayList<String>();
        for (String line : out) flat.addAll(Arrays.asList(line.split("\n")));
        return flat;
    }

    private static void optimizeFunction(List<String> out, int start, int end) {
        List<Integer> positions = new ArrayList<>();
        List<String> code = new ArrayList<>();
        List<AsmPatterns.Instruction> insts = new ArrayList<>();
        boolean seenBlock = false;
        for (int i = start + 1; i < end; i++) {
            String raw = out.get(i);
            if (raw.startsWith(";@cc900-block ")) { seenBlock = true; continue; }
            String c = AsmPatterns.coreLower(raw);
            if (c.isEmpty()) continue;
            // A verbatim block before or between instructions of this function means inline/section-switch code.
            // Trailing `;@cc900-block` entries (e.g. `public _nextFn` before the next global label) are fine.
            if (seenBlock) return;
            if (ANY_BANKED.matcher(c).find()) return;
            var n = AsmPatterns.parseCore(c);
            if (n.op().matches("reti|retd|retc|swi|halt|ei|di")) return;
            positions.add(i);
            code.add(c);
            insts.add(n);
        }
        if (code.isEmpty()) return;

        // Build local label table
        Map<String, Integer> labelIdx = new HashMap<>();
        for (int i = 0; i < code.size(); i++) {
            String s = code.get(i);
            if (s.endsWith(":")) {
                String lbl = s.substring(0, s.length() - 1);
                if (labelIdx.put(lbl, i) != null) return;
            }
        }

        // Exact CFG stack-depth analysis relative to entrySP (depth == entrySP - XSP)
        Map<Integer, Integer> depths = new HashMap<>();
        List<Integer> retIndices = new ArrayList<>();
        List<int[]> backEdges = new ArrayList<>();
        var work = new ArrayDeque<int[]>();
        work.add(new int[]{0, 0});
        while (!work.isEmpty()) {
            int[] st = work.removeFirst();
            int i = st[0], depth = st[1];
            if (i < 0 || i >= code.size() || depth < 0) return;
            Integer prev = depths.putIfAbsent(i, depth);
            if (prev != null) {
                if (prev != depth) return;
                continue;
            }
            String s = code.get(i);
            if (s.endsWith(":")) {
                if (i + 1 >= code.size()) return;
                work.add(new int[]{i + 1, depth});
                continue;
            }
            var n = insts.get(i);
            String op = n.op();
            if (op.equals("ret")) {
                if (depth != 0) return;
                retIndices.add(i);
                continue;
            }
            int nextDepth = depth;
            if (op.equals("push") || op.equals("pop")) {
                int w = pushPopWidth(n.left());
                if (w == 0) return;
                nextDepth += op.equals("push") ? w : -w;
                if (nextDepth < 0) return;
            } else if (op.equals("pushw")) {
                nextDepth += 2;
            } else if (n.left().equals("xsp") || n.right().equals("xsp")) {
                int adj = stackAdj(n);
                if (adj == 0) return;
                nextDepth -= adj;
                if (nextDepth < 0) return;
            }
            if (op.matches("jr|jrl|jp|djnz")) {
                String tgt = n.right().isEmpty() ? n.left() : n.right();
                Integer tIdx = labelIdx.get(tgt);
                if (tIdx == null) return;
                if (tIdx <= i) backEdges.add(new int[]{tIdx, i});
                work.add(new int[]{tIdx, nextDepth});
                if (n.right().isEmpty() && !op.equals("djnz")) continue;
            }
            if (i + 1 >= code.size()) return;
            work.add(new int[]{i + 1, nextDepth});
        }
        if (retIndices.isEmpty()) return;
        for (int i = 0; i < code.size(); i++) {
            if (!code.get(i).endsWith(":") && !depths.containsKey(i)) return;
        }
        Collections.sort(retIndices);

        // Detect entry local frame allocation at code[0]
        int frame = 0;
        if (!code.get(0).endsWith(":")) {
            int adj0 = stackAdj(insts.get(0));
            if (adj0 < 0) frame = -adj0;
        }

        // Scan every xsp reference: track escaped local bytes & collect all stack slot accesses
        int minEscapedPos = 0; // local bytes in [minEscapedPos, 0) are escaped
        List<SlotAccess> allAccesses = new ArrayList<>();
        int maxArgEnd = 4;

        for (int i = 0; i < code.size(); i++) {
            String s = code.get(i);
            if (s.endsWith(":")) continue;
            var n = insts.get(i);
            if (!s.contains("xsp")) continue;
            if (stackAdj(n) != 0) continue;
            int depth = depths.get(i);
            if (n.op().equals("lda") && !n.left().equals("xsp") && n.right().contains("xsp")) {
                Matcher lm = LDA_XSP_OFF.matcher(n.right());
                if (!lm.matches()) return;
                int off = lm.group(1) == null ? 0 : Integer.parseInt(lm.group(1));
                int escPos = off - depth;
                if (escPos >= 0) return; // takes address of return addr or incoming arg
                if (escPos < minEscapedPos) minEscapedPos = escPos;
                continue;
            }
            String stripped = XSP_MEM.matcher(s).replaceAll("");
            if (stripped.contains("xsp")) return;
            Matcher m = XSP_MEM.matcher(s);
            int matches = 0, rawOff = 0;
            while (m.find()) {
                matches++;
                rawOff = m.group(1) == null ? 0 : Integer.parseInt(m.group(1));
            }
            if (matches != 1) return;
            int slotPos = rawOff - depth;
            int w = stackAccessBytes(n);
            if (w != 1 && w != 2 && w != 4) return;
            if (frame > 0 && slotPos < -frame && slotPos + w > -frame) return;
            if (slotPos < 0 && slotPos + w > 0) return;
            if (slotPos >= 0 && slotPos < 4) return;
            if (slotPos < 4 && slotPos + w > 4) return;
            boolean memIsLeft = XSP_MEM.matcher(n.left()).matches();
            String op = n.op();
            boolean pureWrite = memIsLeft && (op.equals("ld") || op.equals("ldb") || op.equals("ldw"));
            boolean readOnly = (!memIsLeft && !op.matches("incb|decb|incw|decw|set|res|chg|tset"))
                || (memIsLeft && op.matches("cpb|cpw|pushw"));
            allAccesses.add(new SlotAccess(i, slotPos, w * 8, memIsLeft, pureWrite, readOnly));
            if (slotPos >= 4 && slotPos + w > maxArgEnd) maxArgEnd = slotPos + w;
        }
        if (allAccesses.isEmpty()) return;

        // Partition local frame slots [-frame, minEscapedPos) and read-only incoming arg slots [4, maxArgEnd)
        List<CandidateSlot> slots32 = new ArrayList<>();
        List<CandidateSlot> slots16 = new ArrayList<>();
        List<CandidateSlot> slots8 = new ArrayList<>();

        int localEnd = Math.min(0, minEscapedPos);
        if (frame > 0 && -frame < localEnd) {
            partitionSlots(allAccesses, -frame, localEnd, false, code, insts, positions, out,
                labelIdx, backEdges, slots32, slots16, slots8);
        }

        if (maxArgEnd > 4) {
            boolean deadA = regDeadAtEntry(code, insts, labelIdx, 8);
            boolean deadWA = deadA && regDeadAtEntry(code, insts, labelIdx, 16);
            boolean deadXWA = deadWA && regDeadAtEntry(code, insts, labelIdx, 32);
            List<CandidateSlot> arg32 = new ArrayList<>(), arg16 = new ArrayList<>(), arg8 = new ArrayList<>();
            partitionSlots(allAccesses, 4, maxArgEnd, true, code, insts, positions, out,
                labelIdx, backEdges, arg32, arg16, arg8);
            if (deadXWA) slots32.addAll(arg32);
            if (deadWA) slots16.addAll(arg16);
            if (deadA) slots8.addAll(arg8);
        }

        // Filter out individual slots that cannot even beat their own preload cost
        slots32.removeIf(sl -> !slotIndividuallyWorthwhile(sl));
        slots16.removeIf(sl -> !slotIndividuallyWorthwhile(sl));
        slots8.removeIf(sl -> !slotIndividuallyWorthwhile(sl));
        if (slots32.isEmpty() && slots16.isEmpty() && slots8.isEmpty()) return;

        Comparator<CandidateSlot> byGain = (a, b) -> {
            int c = Integer.compare(b.weightedCycles - preloadCycles(b), a.weightedCycles - preloadCycles(a));
            return c != 0 ? c : Integer.compare(b.accesses.size(), a.accesses.size());
        };
        slots32.sort(byGain);
        slots16.sort(byGain);
        slots8.sort(byGain);

        Map<Integer, String> lineRewrites = new HashMap<>();
        List<String> pushedBankRegs = new ArrayList<>();
        List<Preload> preloads = new ArrayList<>();
        int numRets = retIndices.size();

        // 1) Zero-cost callee-saved bank-0 QIZ (only when `push xiz` is already present and QIZ untouched)
        if (hasAlreadySavedFreeQiz(code, retIndices, frame)) {
            HalfPack best = popBestHalf(slots16, slots8);
            if (best != null && isProfitable(best.weightedCycles(), best.rawBytes(), best.loopRefs(),
                    best.preloadCy(), best.preloadBy())) {
                commitHalf(best, "qiz", "qizh", "qizl", insts, positions, out, lineRewrites, preloads);
            } else if (best != null) {
                restoreHalf(best, slots16, slots8);
            }
        }

        // 2) Callee-saved bank-1/2 hosts (8 full 32-bit registers: XWA1..XHL2).
        // Each host can either:
        //   - hold one 32-bit slot (including reused sub-words/sub-bytes via R/Q lanes) with `push XxxN`,
        //   - pack TWO 16-bit halves (2 words, 1 word + 2 bytes, or up to 4 bytes!) into ONE `push XxxN`
        //     (6 bytes, 62 cy — half the code size of two 16-bit pushes!), or
        //   - hold ONE 16-bit half (1 word or 1..2 bytes) with `push RxxN` (6 bytes, 50 cy).
        int saveBytes = 3 * (1 + numRets);
        int saveCycles16 = 50;
        int saveCycles32 = 62;
        int i32 = 0;

        for (BankHostSpec bh : BANK_HOSTS) {
            CandidateSlot s32 = i32 < slots32.size() ? slots32.get(i32) : null;
            boolean ok32 = s32 != null && isProfitable(s32.weightedCycles, s32.rawBytes, s32.loopRefs,
                saveCycles32 + preloadCycles(s32), saveBytes + preloadBytes(s32));
            int net32 = ok32 ? (s32.weightedCycles - saveCycles32 - preloadCycles(s32)) : Integer.MIN_VALUE;

            // Tentatively form up to 2 half-packs from remaining slots16 / slots8
            HalfPack h1 = popBestHalf(slots16, slots8);
            HalfPack h2 = h1 != null ? popBestHalf(slots16, slots8) : null;

            boolean okDual = false;
            int netDual = Integer.MIN_VALUE;
            if (h1 != null && h2 != null) {
                int cy = h1.weightedCycles() + h2.weightedCycles();
                int by = h1.rawBytes() + h2.rawBytes();
                int lr = h1.loopRefs() + h2.loopRefs();
                int oCy = saveCycles32 + h1.preloadCy() + h2.preloadCy();
                int oBy = saveBytes + h1.preloadBy() + h2.preloadBy();
                if (isProfitable(cy, by, lr, oCy, oBy)) {
                    okDual = true;
                    netDual = cy - oCy;
                }
            }
            boolean okSingle = false;
            int netSingle = Integer.MIN_VALUE;
            if (h1 != null) {
                int oCy = saveCycles16 + h1.preloadCy();
                int oBy = saveBytes + h1.preloadBy();
                if (isProfitable(h1.weightedCycles(), h1.rawBytes(), h1.loopRefs(), oCy, oBy)) {
                    okSingle = true;
                    netSingle = h1.weightedCycles() - oCy;
                }
            }

            if (!ok32 && !okDual && !okSingle) {
                if (h2 != null) restoreHalf(h2, slots16, slots8);
                if (h1 != null) restoreHalf(h1, slots16, slots8);
                break;
            }

            if (ok32 && net32 >= netDual && net32 >= netSingle) {
                if (h2 != null) restoreHalf(h2, slots16, slots8);
                if (h1 != null) restoreHalf(h1, slots16, slots8);
                commitLongSlot(s32, bh, insts, positions, out, lineRewrites, preloads);
                pushedBankRegs.add(bh.x32());
                i32++;
            } else if (okDual && netDual >= netSingle) {
                commitHalf(h1, bh.lo16(), bh.b1(), bh.b0(), insts, positions, out, lineRewrites, preloads);
                commitHalf(h2, bh.hi16(), bh.b3(), bh.b2(), insts, positions, out, lineRewrites, preloads);
                pushedBankRegs.add(bh.x32());
            } else {
                if (h2 != null) restoreHalf(h2, slots16, slots8);
                commitHalf(h1, bh.lo16(), bh.b1(), bh.b0(), insts, positions, out, lineRewrites, preloads);
                pushedBankRegs.add(bh.lo16());
            }
        }

        if (lineRewrites.isEmpty()) return;

        int addedPushBytes = 0;
        for (String r : pushedBankRegs) addedPushBytes += r.startsWith("x") ? 4 : 2;

        if (addedPushBytes != 0) {
            for (SlotAccess a : allAccesses) {
                if (lineRewrites.containsKey(a.codeIdx())) continue;
                if (a.slotPos() >= 4) {
                    int shifted = a.slotPos() + depths.get(a.codeIdx()) + addedPushBytes;
                    if (shifted < 0 || shifted > 32767) return;
                }
            }
            for (Preload p : preloads) {
                int entryOff = p.origSlotPos() + addedPushBytes;
                if (entryOff < 0 || entryOff > 32767) return;
            }
        }

        // Apply body rewrites and incoming-argument offset shifts
        for (int i = 0; i < code.size(); i++) {
            int at = positions.get(i);
            String raw = out.get(at);
            if (lineRewrites.containsKey(i)) {
                out.set(at, AsmPatterns.emit(raw, lineRewrites.get(i)));
            } else if (addedPushBytes != 0 && code.get(i).contains("(xsp")) {
                int depth = depths.get(i);
                int comment = raw.indexOf(';');
                String insn = comment < 0 ? raw : raw.substring(0, comment);
                Matcher m = XSP_MEM.matcher(insn);
                StringBuffer sb = new StringBuffer();
                boolean changed = false;
                while (m.find()) {
                    int rawOff = m.group(1) == null ? 0 : Integer.parseInt(m.group(1));
                    if (rawOff - depth >= 4) {
                        m.appendReplacement(sb, "(xsp+" + (rawOff + addedPushBytes) + ")");
                        changed = true;
                    } else {
                        m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                    }
                }
                if (changed) {
                    m.appendTail(sb);
                    out.set(at, sb.toString() + (comment < 0 ? "" : raw.substring(comment)));
                }
            }
        }

        // Insert pops right before every `ret` (reverse order so earlier positions stay valid)
        if (!pushedBankRegs.isEmpty()) {
            for (int r = retIndices.size() - 1; r >= 0; r--) {
                int retAt = positions.get(retIndices.get(r));
                List<String> pops = new ArrayList<>(pushedBankRegs.size());
                for (int k = pushedBankRegs.size() - 1; k >= 0; k--) {
                    pops.add("\tpop " + pushedBankRegs.get(k));
                }
                out.addAll(retAt, pops);
            }
        }

        // Insert entry pushes + incoming-arg preloads right before the first instruction of the function
        if (!pushedBankRegs.isEmpty() || !preloads.isEmpty()) {
            int entryAt = positions.get(0);
            List<String> prologue = new ArrayList<>();
            for (String r : pushedBankRegs) {
                prologue.add("\tpush " + r);
            }
            for (Preload p : preloads) {
                String scratch = p.bits() == 32 ? "xwa" : (p.bits() == 16 ? "wa" : "a");
                int entryOff = p.origSlotPos() + addedPushBytes;
                prologue.add("\tld " + scratch + ", (xsp+" + entryOff + ")");
                prologue.add("\tld " + p.targetReg() + ", " + scratch);
            }
            out.addAll(entryAt, prologue);
        }
    }

    private static HalfPack popBestHalf(List<CandidateSlot> slots16, List<CandidateSlot> slots8) {
        CandidateSlot w = slots16.isEmpty() ? null : slots16.get(0);
        CandidateSlot b0 = slots8.isEmpty() ? null : slots8.get(0);
        CandidateSlot b1 = slots8.size() >= 2 ? slots8.get(1) : null;
        if (w == null && b0 == null) return null;

        int netW = w == null ? Integer.MIN_VALUE : (w.weightedCycles - preloadCycles(w));
        int netB = Integer.MIN_VALUE;
        if (b0 != null) {
            netB = b0.weightedCycles - preloadCycles(b0);
            if (b1 != null) netB += b1.weightedCycles - preloadCycles(b1);
        }
        if (w != null && (b0 == null || netW >= netB)) {
            slots16.remove(0);
            return new HalfPack(w, null, null, w.weightedCycles, w.rawBytes, w.loopRefs,
                preloadCycles(w), preloadBytes(w));
        }
        slots8.remove(0);
        if (b1 != null) {
            slots8.remove(0);
            return new HalfPack(null, b0, b1,
                b0.weightedCycles + b1.weightedCycles,
                b0.rawBytes + b1.rawBytes,
                b0.loopRefs + b1.loopRefs,
                preloadCycles(b0) + preloadCycles(b1),
                preloadBytes(b0) + preloadBytes(b1));
        }
        return new HalfPack(null, b0, null, b0.weightedCycles, b0.rawBytes, b0.loopRefs,
            preloadCycles(b0), preloadBytes(b0));
    }

    private static void restoreHalf(HalfPack hp, List<CandidateSlot> slots16, List<CandidateSlot> slots8) {
        if (hp.word() != null) slots16.add(0, hp.word());
        if (hp.byteHi() != null) slots8.add(0, hp.byteHi());
        if (hp.byteLo() != null) slots8.add(0, hp.byteLo());
    }

    private static void commitHalf(HalfPack hp, String w16, String hi8, String lo8,
                                   List<AsmPatterns.Instruction> insts, List<Integer> positions,
                                   List<String> out, Map<Integer, String> rewrites,
                                   List<Preload> preloads) {
        if (hp.word() != null) {
            commitWordSlot(hp.word(), w16, hi8, lo8, insts, positions, out, rewrites, preloads);
        } else {
            commitByteSlot(hp.byteLo(), lo8, insts, positions, out, rewrites, preloads);
            if (hp.byteHi() != null) {
                commitByteSlot(hp.byteHi(), hi8, insts, positions, out, rewrites, preloads);
            }
        }
    }

    private static void partitionSlots(List<SlotAccess> allAccesses, int rangeStart, int rangeEnd,
                                       boolean incoming, List<String> code,
                                       List<AsmPatterns.Instruction> insts, List<Integer> positions,
                                       List<String> out, Map<String, Integer> labelIdx,
                                       List<int[]> backEdges,
                                       List<CandidateSlot> slots32, List<CandidateSlot> slots16,
                                       List<CandidateSlot> slots8) {
        int len = rangeEnd - rangeStart;
        boolean[] forbidden = new boolean[len];
        boolean[] longAt = new boolean[len];
        boolean[] wordAt = new boolean[len];
        List<SlotAccess> inRange = new ArrayList<>();
        for (SlotAccess a : allAccesses) {
            int w = a.bits() / 8;
            if (a.slotPos() + w <= rangeStart || a.slotPos() >= rangeEnd) continue;
            if (a.slotPos() < rangeStart || a.slotPos() + w > rangeEnd) {
                int lo = Math.max(rangeStart, a.slotPos());
                int hi = Math.min(rangeEnd, a.slotPos() + w);
                for (int p = lo; p < hi; p++) forbidden[p - rangeStart] = true;
                continue;
            }
            inRange.add(a);
            if (w == 4) longAt[a.slotPos() - rangeStart] = true;
            else if (w == 2) wordAt[a.slotPos() - rangeStart] = true;
        }
        // Mark genuinely misaligned overlapping multi-byte slots as forbidden.
        // Note: a 16-bit word at k+2 inside a 32-bit slot at k is ALIGNED (maps cleanly to qwa/qbc/qde/qhl!).
        for (int k = 0; k < len; k++) {
            if (longAt[k]) {
                for (int d = 1; d < 4 && k + d < len; d++) {
                    if (longAt[k + d] || (wordAt[k + d] && d != 2)) {
                        int span = Math.min(len, k + d + (longAt[k + d] ? 4 : 2));
                        for (int b = k; b < span; b++) forbidden[b] = true;
                    }
                }
            } else if (wordAt[k]) {
                if (k + 1 < len && (wordAt[k + 1] || longAt[k + 1])) {
                    int span = Math.min(len, k + 1 + (longAt[k + 1] ? 4 : 2));
                    for (int b = k; b < span; b++) forbidden[b] = true;
                }
            }
        }
        for (int k = 0; k < len; ) {
            if (forbidden[k]) { k++; continue; }
            int pos = rangeStart + k;
            if (longAt[k]) {
                if (k + 3 < len && !forbidden[k + 1] && !forbidden[k + 2] && !forbidden[k + 3]) {
                    CandidateSlot sl = new CandidateSlot(pos, 4, incoming);
                    boolean badSub = false;
                    for (SlotAccess a : inRange) {
                        int aw = a.bits() / 8;
                        if (a.slotPos() >= pos && a.slotPos() + aw <= pos + 4) {
                            int rel = a.slotPos() - pos;
                            if ((aw == 4 && rel == 0)
                                    || (aw == 2 && (rel == 0 || rel == 2))
                                    || (aw == 1 && rel >= 0 && rel <= 3)) {
                                sl.accesses.add(a);
                            } else {
                                badSub = true;
                            }
                        }
                    }
                    if (!badSub && checkSlotEligible(sl, code, insts, positions, out, labelIdx, backEdges)) {
                        slots32.add(sl);
                    }
                }
                k += 4;
            } else if (wordAt[k]) {
                if (k + 1 < len && !forbidden[k + 1]) {
                    CandidateSlot sl = new CandidateSlot(pos, 2, incoming);
                    for (SlotAccess a : inRange) {
                        int aw = a.bits() / 8;
                        if (a.slotPos() >= pos && a.slotPos() + aw <= pos + 2) sl.accesses.add(a);
                    }
                    if (checkSlotEligible(sl, code, insts, positions, out, labelIdx, backEdges)) {
                        slots16.add(sl);
                    }
                }
                k += 2;
            } else {
                CandidateSlot sl = new CandidateSlot(pos, 1, incoming);
                for (SlotAccess a : inRange) {
                    if (a.slotPos() == pos && a.bits() == 8) sl.accesses.add(a);
                }
                if (!sl.accesses.isEmpty()
                        && checkSlotEligible(sl, code, insts, positions, out, labelIdx, backEdges)) {
                    slots8.add(sl);
                }
                k++;
            }
        }
    }

    private static boolean checkSlotEligible(CandidateSlot sl, List<String> code,
                                             List<AsmPatterns.Instruction> insts,
                                             List<Integer> positions, List<String> out,
                                             Map<String, Integer> labelIdx, List<int[]> backEdges) {
        if (sl.accesses.isEmpty()) return false;
        boolean hasPureWrite = false;
        boolean hasRegisterRmw = false;
        int weightedCycles = 0;
        int rawBytes = 0;
        int loopRefs = 0;
        for (SlotAccess a : sl.accesses) {
            if (sl.incoming && !a.readOnly()) return false;
            hasPureWrite |= a.pureWrite();
            var n = insts.get(a.codeIdx());
            if ((n.op().equals("incw") || n.op().equals("decw"))
                    && !flagsDeadAfter(code, insts, a.codeIdx(), labelIdx)) {
                return false;
            }
            String dummy = a.bits() == 32 ? "xwa1" : (a.bits() == 16 ? "rwa1" : "ra1");
            if (rewriteSlotAccess(n, out.get(positions.get(a.codeIdx())), dummy, a.bits(), a.memIsLeft(), out, positions.get(a.codeIdx())) == null) {
                return false;
            }
            boolean inLoop = false;
            for (int[] be : backEdges) {
                if (a.codeIdx() >= be[0] && a.codeIdx() <= be[1]) { inLoop = true; break; }
            }
            if (inLoop) loopRefs++;
            boolean rmw = a.memIsLeft() && n.op().matches("add|sub|and|or|xor");
            hasRegisterRmw |= rmw;
            // RMW uses legal current-bank ALU + copies, not an unencodable bank destination.
            weightedCycles += (rmw ? 0 : estimatedSavedCycles(n, a.bits())) * (inLoop ? 4 : 1);
            rawBytes += rmw ? -5 : estimatedSavedBytes(n, a.bits());
        }
        if (!sl.incoming) {
            if (!hasPureWrite) return false;
            if (!slotDefinedBeforeReads(insts, labelIdx, sl)) return false;
        }
        // Do not use the legacy hot-loop size-growth allowance for newly expanded
        // RMW accesses. Copies and every return's restore must pay for themselves.
        int returns = 0;
        for (var n : insts) if (n.op().equals("ret")) returns++;
        if (hasRegisterRmw && rawBytes < 3 * (1 + returns)) return false;
        sl.weightedCycles = weightedCycles;
        sl.rawBytes = rawBytes;
        sl.loopRefs = loopRefs;
        return true;
    }

    private static int estimatedSavedCycles(AsmPatterns.Instruction n, int bits) {
        if (bits == 32) return 20;
        String op = n.op();
        if (op.equals("incb") || op.equals("decb") || op.equals("incw") || op.equals("decw")) return 16;
        if (op.matches("ldb|cpb|addb|subb|andb|orb|xorb")) return 14;
        return 12;
    }

    private static int estimatedSavedBytes(AsmPatterns.Instruction n, int bits) {
        String op = n.op();
        if (op.equals("ldb") || op.equals("ldw")) return 2;
        if (op.matches("cpb|cpw")) {
            var imm = AsmOptimizer.parseAsmImmediate(n.right());
            return (imm.isPresent() && imm.getAsLong() >= 0 && imm.getAsLong() <= 7) ? 2 : 1;
        }
        return 1;
    }

    private static int preloadCycles(CandidateSlot sl) {
        if (!sl.incoming) return 0;
        return sl.size == 4 ? 54 : 46;
    }

    private static int preloadBytes(CandidateSlot sl) {
        return sl.incoming ? 7 : 0;
    }

    private static boolean slotIndividuallyWorthwhile(CandidateSlot sl) {
        if (!sl.incoming) return sl.weightedCycles >= 24;
        return sl.weightedCycles > preloadCycles(sl) + 24
            && (sl.rawBytes >= preloadBytes(sl) || sl.loopRefs >= 3);
    }

    private static boolean isProfitable(int weightedCycles, int rawBytes, int loopRefs,
                                        int overheadCycles, int overheadBytes) {
        if (loopRefs == 0) {
            // Without a loop, accesses may sit on mutually-exclusive branches; require a clear margin.
            return rawBytes >= overheadBytes + 4 && weightedCycles >= overheadCycles * 2;
        }
        if (weightedCycles < overheadCycles + 36) return false;
        // Prefer strictly size-neutral or shrinking promotions; allow tiny size growth only for hot loop slots.
        return rawBytes >= overheadBytes || (loopRefs >= 4 && weightedCycles >= overheadCycles * 3);
    }

    private static void commitByteSlot(CandidateSlot sl, String reg8, List<AsmPatterns.Instruction> insts,
                                       List<Integer> positions, List<String> out,
                                       Map<Integer, String> rewrites, List<Preload> preloads) {
        for (SlotAccess a : sl.accesses) {
            rewrites.put(a.codeIdx(),
                rewriteSlotAccess(insts.get(a.codeIdx()), out.get(positions.get(a.codeIdx())), reg8, 8, a.memIsLeft(), out, positions.get(a.codeIdx())));
        }
        if (sl.incoming) preloads.add(new Preload(sl.pos, 8, reg8));
    }

    private static void commitWordSlot(CandidateSlot sl, String reg16, String hi8, String lo8,
                                       List<AsmPatterns.Instruction> insts, List<Integer> positions,
                                       List<String> out, Map<Integer, String> rewrites,
                                       List<Preload> preloads) {
        for (SlotAccess a : sl.accesses) {
            String target = a.bits() == 16 ? reg16 : (a.slotPos() == sl.pos ? lo8 : hi8);
            rewrites.put(a.codeIdx(),
                rewriteSlotAccess(insts.get(a.codeIdx()), out.get(positions.get(a.codeIdx())),
                    target, a.bits(), a.memIsLeft(), out, positions.get(a.codeIdx())));
        }
        if (sl.incoming) preloads.add(new Preload(sl.pos, 16, reg16));
    }

    private static void commitLongSlot(CandidateSlot sl, BankHostSpec bh,
                                       List<AsmPatterns.Instruction> insts, List<Integer> positions,
                                       List<String> out, Map<Integer, String> rewrites,
                                       List<Preload> preloads) {
        for (SlotAccess a : sl.accesses) {
            int rel = a.slotPos() - sl.pos;
            String target;
            if (a.bits() == 32) {
                target = bh.x32();
            } else if (a.bits() == 16) {
                target = rel == 0 ? bh.lo16() : bh.hi16();
            } else {
                target = switch (rel) {
                    case 0 -> bh.b0();
                    case 1 -> bh.b1();
                    case 2 -> bh.b2();
                    default -> bh.b3();
                };
            }
            rewrites.put(a.codeIdx(),
                rewriteSlotAccess(insts.get(a.codeIdx()), out.get(positions.get(a.codeIdx())),
                    target, a.bits(), a.memIsLeft(), out, positions.get(a.codeIdx())));
        }
        if (sl.incoming) preloads.add(new Preload(sl.pos, 32, bh.x32()));
    }

    private static boolean hasAlreadySavedFreeQiz(List<String> code, List<Integer> retIndices, int frame) {
        int xizPushIdx = frame > 0 ? 1 : 0;
        if (xizPushIdx >= code.size() || !code.get(xizPushIdx).equals("push xiz")) return false;
        int popOff = frame > 0 ? 2 : 1;
        for (int r : retIndices) {
            if (r - popOff <= xizPushIdx || !code.get(r - popOff).equals("pop xiz")) return false;
        }
        int pushCount = 0;
        Set<String> qizLanes = Set.of("iz0:2", "iz0:3");
        for (String s : code) {
            if (s.endsWith(":")) continue;
            if (s.equals("push xiz")) { pushCount++; continue; }
            if (s.equals("pop xiz")) continue;
            if (!Collections.disjoint(touched(s), qizLanes)) return false;
        }
        return pushCount == 1;
    }

    private static Set<String> touched(String core) {
        Set<String> res = new HashSet<>();
        Matcher m = WORD_TOK.matcher(core);
        while (m.find()) res.addAll(AsmPatterns.registerBytes(m.group()));
        res.addAll(AsmPatterns.operandBytes(core));
        return res;
    }

    private static int pushPopWidth(String reg) {
        return switch (reg) {
            case "xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz" -> 4;
            case "wa", "bc", "de", "hl", "ix", "iy", "iz",
                 "qwa", "qbc", "qde", "qhl", "qix", "qiy", "qiz" -> 2;
            default -> 0;
        };
    }

    private static int stackAdj(AsmPatterns.Instruction n) {
        if (n.op().equals("lda") && n.left().equals("xsp")) {
            Matcher m = LDA_XSP_ADJ.matcher(n.right());
            if (m.matches()) {
                long v = Long.parseLong(m.group(2));
                if (v > 0 && v <= 32767) return m.group(1).equals("-") ? -(int)v : (int)v;
            }
            return 0;
        }
        return AsmPatterns.saveStackAdjustment(n);
    }

    private static int stackAccessBytes(AsmPatterns.Instruction n) {
        int w = AsmPatterns.stackAccessWidth(n);
        if (w > 0) return w;
        return Math.max(AsmPatterns.registerBytes(n.left()).size(), AsmPatterns.registerBytes(n.right()).size());
    }

    private static boolean isShortReg(String reg, int bits) {
        if (bits == 8) return reg.length() == 1 && "wabcdehl".indexOf(reg.charAt(0)) >= 0;
        if (bits == 16) return reg.equals("wa") || reg.equals("bc") || reg.equals("de")
                || reg.equals("hl") || reg.equals("ix") || reg.equals("iy") || reg.equals("iz");
        if (bits == 32) return reg.equals("xwa") || reg.equals("xbc") || reg.equals("xde")
                || reg.equals("xhl") || reg.equals("xix") || reg.equals("xiy") || reg.equals("xiz");
        return false;
    }

    private static boolean immFits(long val, int bits) {
        return bits == 8 ? val >= -128 && val <= 255 : val >= -32768 && val <= 65535;
    }

    private static String rawRightOperand(String raw) {
        String c = AsmPatterns.stripComment(raw);
        int comma = c.indexOf(',');
        return comma < 0 ? "" : c.substring(comma + 1).strip();
    }

    private static String rewriteSlotAccess(AsmPatterns.Instruction n, String rawLine,
                                            String targetReg, int bits, boolean memIsLeft,
                                            List<String> out, int at) {
        String op = n.op();
        if (op.equals("ld")) {
            if (!memIsLeft) return isShortReg(n.left(), bits) ? "ld " + n.left() + ", " + targetReg : null;
            return isShortReg(n.right(), bits) ? "ld " + targetReg + ", " + n.right() : null;
        }
        if ((op.equals("ldb") && bits == 8 || op.equals("ldw") && bits == 16) && memIsLeft) {
            var imm = AsmOptimizer.parseAsmImmediate(n.right());
            return imm.isPresent() && immFits(imm.getAsLong(), bits)
                ? "ld " + targetReg + ", " + rawRightOperand(rawLine) : null;
        }
        if (memIsLeft && op.matches("add|sub|and|or|xor") && isShortReg(n.right(), bits)) {
            String source = n.right();
            if (!op.equals("sub") && AsmPatterns.lanesDeadAfterInFunction(out, at, AsmPatterns.registerBytes(source)))
                return op + " " + source + ", " + targetReg + "\n\tld " + targetReg + ", " + source;
            List<String> scratch = bits == 32 ? List.of("xwa", "xbc", "xde", "xhl", "xix", "xiy", "xiz")
                : bits == 16 ? List.of("wa", "bc", "de", "hl", "ix", "iy", "iz") : List.of("a", "c", "e", "l", "w", "b", "d", "h");
            for (String reg : scratch)
                if (Collections.disjoint(AsmPatterns.registerBytes(reg), AsmPatterns.registerBytes(source))
                        && AsmPatterns.lanesDeadAfterInFunction(out, at, AsmPatterns.registerBytes(reg)))
                    return "ld " + reg + ", " + targetReg + "\n\t" + op + " " + reg + ", " + source
                        + "\n\tld " + targetReg + ", " + reg;
            return null;
        }
        if (op.matches("add|sub|adc|sbc|and|or|xor|cp") && !memIsLeft) {
            return isShortReg(n.left(), bits) ? op + " " + n.left() + ", " + targetReg : null;
        }
        if (memIsLeft && ((bits == 8 && op.matches("cpb|addb|subb|andb|orb|xorb"))
                || (bits == 16 && op.matches("cpw|addw|subw|andw|orw|xorw")))) {
            var imm = AsmOptimizer.parseAsmImmediate(n.right());
            if (imm.isEmpty() || !immFits(imm.getAsLong(), bits)) return null;
            return op.substring(0, op.length() - 1) + " " + targetReg + ", " + rawRightOperand(rawLine);
        }
        if (!memIsLeft && bits == 8 && (op.equals("incb") || op.equals("decb")) && n.left().matches("[1-8]")) {
            return (op.equals("incb") ? "inc " : "dec ") + n.left() + ", " + targetReg;
        }
        if (!memIsLeft && bits == 16 && (op.equals("incw") || op.equals("decw")) && n.left().matches("[1-8]")) {
            return (op.equals("incw") ? "inc " : "dec ") + n.left() + ", " + targetReg;
        }
        if (!memIsLeft && bits == 8 && op.matches("bit|set|res")) {
            var bit = AsmOptimizer.parseAsmImmediate(n.left());
            return bit.isPresent() && bit.getAsLong() >= 0 && bit.getAsLong() <= 7
                ? op + " " + n.left() + ", " + targetReg : null;
        }
        if (memIsLeft && bits == 16 && op.equals("pushw")) {
            return "push " + targetReg;
        }
        return null;
    }

    /** Per-byte CFG proof that every byte of a local stack slot is written before any read. */
    private static boolean slotDefinedBeforeReads(List<AsmPatterns.Instruction> insts,
                                                  Map<String, Integer> labels, CandidateSlot slot) {
        Map<Integer, SlotAccess> byIdx = new HashMap<>();
        for (SlotAccess a : slot.accesses) byIdx.put(a.codeIdx(), a);
        record State(int at, int mask) {}
        var seen = new HashSet<State>();
        var work = new ArrayDeque<State>();
        work.add(new State(0, 0));
        while (!work.isEmpty()) {
            var st = work.removeFirst();
            if (st.at() < 0 || st.at() >= insts.size() || !seen.add(st)) continue;
            if (seen.size() > 60000) return false;
            int mask = st.mask();
            SlotAccess acc = byIdx.get(st.at());
            if (acc != null) {
                int rel = acc.slotPos() - slot.pos;
                int bytes = acc.bits() / 8;
                int accMask = ((1 << bytes) - 1) << rel;
                if (acc.pureWrite()) mask |= accMask;
                else if ((mask & accMask) != accMask) return false;
            }
            var n = insts.get(st.at());
            if (n.op().equals("ret")) continue;
            if (n.op().matches("jr|jrl|jp|djnz")) {
                Integer target = labels.get(n.right().isEmpty() ? n.left() : n.right());
                if (target == null) return false;
                work.add(new State(target, mask));
                if (n.right().isEmpty() && !n.op().equals("djnz")) continue;
            }
            if (st.at() + 1 < insts.size()) work.add(new State(st.at() + 1, mask));
        }
        return true;
    }

    /** Conservative local CFG proof that all condition flags are dead immediately after instruction `fromIdx`. */
    private static boolean flagsDeadAfter(List<String> code, List<AsmPatterns.Instruction> insts,
                                          int fromIdx, Map<String, Integer> labels) {
        var seen = new HashSet<Integer>();
        var work = new ArrayDeque<Integer>();
        if (fromIdx + 1 >= code.size()) return false;
        work.add(fromIdx + 1);
        while (!work.isEmpty()) {
            int i = work.removeFirst();
            if (i < 0 || i >= code.size() || !seen.add(i)) continue;
            if (seen.size() > 4096) return false;
            String s = code.get(i);
            if (s.endsWith(":")) { work.add(i + 1); continue; }
            var n = insts.get(i);
            String op = n.op();
            if (op.equals("ret") || op.equals("callc") || op.equals("callh") || op.equals("scc")
                    || op.equals("adc") || op.equals("sbc") || op.equals("rlc") || op.equals("rrc")) {
                return false;
            }
            if (op.equals("call") || op.equals("calr")) continue;
            if (op.matches("jr|jrl|jp")) {
                if (!n.right().isEmpty()) return false;
                Integer t = labels.get(n.left());
                if (t == null) return false;
                work.add(t);
                continue;
            }
            if (op.matches("cp|cpb|cpw|add|sub|and|or|xor|addb|subb|andb|orb|xorb|addw|subw|andw|orw|xorw|incb|decb|incw|decw|neg")) {
                continue;
            }
            if (op.matches("ld|ldb|ldw|lda|push|pushw|pop|extz|exts|set|res")) {
                work.add(i + 1);
                continue;
            }
            if ((op.equals("inc") || op.equals("dec")) && AsmPatterns.registerBytes(n.right()).size() >= 2) {
                work.add(i + 1);
                continue;
            }
            return false;
        }
        return true;
    }

    /** Conservative proof that scratch `a` (8), `wa` (16), or `xwa` (32) is dead at function entry. */
    private static boolean regDeadAtEntry(List<String> code, List<AsmPatterns.Instruction> insts,
                                          Map<String, Integer> labels, int bits) {
        int fullMask = bits == 32 ? 0xF : (bits == 16 ? 0x3 : 0x1);
        record State(int at, int liveMask) {}
        var seen = new HashSet<State>();
        var work = new ArrayDeque<State>();
        work.add(new State(0, fullMask));
        while (!work.isEmpty()) {
            var st = work.removeFirst();
            if (st.at() < 0 || st.at() >= code.size() || !seen.add(st)) continue;
            if (seen.size() > 16000) return false;
            int mask = st.liveMask();
            String s = code.get(st.at());
            if (s.endsWith(":")) { work.add(new State(st.at() + 1, mask)); continue; }
            var n = insts.get(st.at());
            String op = n.op();
            if (op.equals("ret") || op.equals("call") || op.equals("calr")) continue;
            if (op.equals("callh") || op.equals("callc")) return false;
            int allWa = waMask(touched(s));
            if ((allWa & mask) != 0) {
                if ((op.equals("ld") || op.equals("lda")) && waMask(AsmPatterns.registerBytes(n.left())) != 0
                        && !n.left().startsWith("(")) {
                    int rhsWa = waMask(touched(n.right()));
                    if ((rhsWa & mask) != 0) return false;
                    mask &= ~waMask(AsmPatterns.registerBytes(n.left()));
                    if (mask == 0) continue;
                } else {
                    return false;
                }
            }
            if (op.matches("jr|jrl|jp|djnz")) {
                Integer t = labels.get(n.right().isEmpty() ? n.left() : n.right());
                if (t == null) return false;
                work.add(new State(t, mask));
                if (n.right().isEmpty() && !op.equals("djnz")) continue;
            }
            work.add(new State(st.at() + 1, mask));
        }
        return true;
    }

    private static int waMask(Set<String> lanes) {
        int m = 0;
        if (lanes.contains("wa0:0")) m |= 1;
        if (lanes.contains("wa0:1")) m |= 2;
        if (lanes.contains("wa0:2")) m |= 4;
        if (lanes.contains("wa0:3")) m |= 8;
        return m;
    }
}
