import java.util.*;
import java.util.regex.*;

/** Generic folding of consecutive 2-byte address-translated loads/stores
 *  ({@code adr_hl}, {@code adr_bc}, {@code adr_de}, {@code adr_iz},
 *   {@code adrs_hl}, {@code adrs_bc}, {@code adrs_de}, {@code adrs_iz})
 *  into dedicated 16-bit word helpers ({@code adr_*_w} / {@code adrs_*_w_<pair>}).
 *
 *  Uses existing external/local {@code *_w} helpers if already declared; otherwise
 *  emits self-contained bank-boundary-safe helpers (with RAM fast path and exact
 *  0x3FFF/0x7FFF/0xBFFF/0xDFFF/0xFFFF boundary handling) before {@code end} when
 *  profitable. Preserves all flags and all registers except scratch {@code xiz}. */
final class AsmOptimizerWordAddressHelpers {
    private static final String SYMBOL = "[a-z_.$][\\w.$]*";
    private static final Pattern LABEL = Pattern.compile(SYMBOL + ":");
    private static final Pattern CALL_ADR = Pattern.compile("(?:call|calr) (adrs?)_(hl|bc|de|iz)");
    private static final Pattern LD_FROM_XIZ = Pattern.compile("ld ([wabcdehl]), \\(xiz\\)");
    private static final Pattern LD_TO_XIZ = Pattern.compile("ld \\(xiz\\), ([wabcdehl])");
    private static final Pattern INC_DEC_1 = Pattern.compile("(inc|dec) (?:1|0x0*1), (hl|bc|de)");
    private static final Pattern LDA_IZ = Pattern.compile("lda x?iz, \\(?(x(?:ix|iy|hl|bc|de|wa))([+-])(0x[0-9a-f]+|\\d+)\\)?");
    private static final Pattern LD_IZ0 = Pattern.compile("ld x?iz, (x?(?:ix|iy|hl|bc|de|wa))");
    private static final Pattern CALL_KILLS_XIZ = Pattern.compile(
            "(?:call|calr) (?:adrs?_(?:hl|bc|de)(?:_w(?:_(?:wa|bc|de|hl))?)?|z_(?:ldi|ldd|ldir|lddr|cpir))");
    private static final Pattern CALL_ANY = Pattern.compile("(?:call|calr) (" + SYMBOL + ")");
    private static final Pattern UJ = Pattern.compile("(?:jr|jrl|jp) (" + SYMBOL + ")");
    private static final Pattern CJ = Pattern.compile("(?:jr|jrl|jp) [a-z]+, (" + SYMBOL + ")");
    private static final Pattern DJ = Pattern.compile("djnz [^,]+, (" + SYMBOL + ")");
    private static final Pattern LD_XIZ_DEF = Pattern.compile("(?:ld|lda) xiz, (.+)");

    private static String code(String raw) {
        return AsmOptimizerSmallAddressOps.normalizeCode(raw, true);
    }

    private static String indent(String raw) {
        return raw.substring(0, raw.length() - raw.stripLeading().length());
    }

    private static String pairOf(String lo, String hi) {
        if (lo.equals("e") && hi.equals("d")) return "de";
        if (lo.equals("c") && hi.equals("b")) return "bc";
        if (lo.equals("l") && hi.equals("h")) return "hl";
        if (lo.equals("a") && hi.equals("w")) return "wa";
        return null;
    }

    private static String loByte(String pair) {
        return switch (pair) {
            case "de" -> "e"; case "bc" -> "c"; case "hl" -> "l"; case "wa" -> "a";
            default -> null;
        };
    }

    private static String hiByte(String pair) {
        return switch (pair) {
            case "de" -> "d"; case "bc" -> "b"; case "hl" -> "h"; case "wa" -> "w";
            default -> null;
        };
    }

    private static int nextInBlock(List<String> lines, Map<String, String> verbatim, int from) {
        int j = from;
        while (j < lines.size()) {
            String raw = lines.get(j);
            if (raw == AsmOptimizerSmallAddressOps.DELETED) { j++; continue; }
            if (verbatim.containsKey(raw)) return -1;
            String c = code(raw);
            if (c.isEmpty()) { j++; continue; }
            if (LABEL.matcher(c).matches()) return -1;
            return j;
        }
        return -1;
    }

    private record IzSetup(String baseX, long disp) {}

    private static IzSetup parseIzSetup(String c) {
        Matcher m = LDA_IZ.matcher(c);
        if (m.matches()) {
            var v = AsmOptimizer.parseAsmImmediate(m.group(3));
            if (v.isEmpty()) return null;
            long d = m.group(2).equals("-") ? -v.getAsLong() : v.getAsLong();
            if (d < -128 || d > 127) return null;
            return new IzSetup(m.group(1), d);
        }
        Matcher m0 = LD_IZ0.matcher(c);
        if (m0.matches()) {
            String r = m0.group(1);
            return new IzSetup(r.startsWith("x") ? r : "x" + r, 0);
        }
        return null;
    }

    private static String formatIzSetup(String baseX, long disp) {
        if (disp == 0) return "ld xiz, " + baseX;
        return "lda xiz, " + baseX + (disp > 0 ? "+" + disp : disp);
    }

    /** True when {@code xiz} is never read before being overwritten on reachable paths from {@code startIdx}.
     *  Unlike generic {@code regDead}, also recognizes {@code adr_hl/bc/de} and {@code adrs_hl/bc/de}
     *  (which overwrite {@code xiz} without reading it) and checks local callees. */
    private static boolean xizDeadAfter(List<String> lines, Map<String, String> verbatim,
            AsmOptimizerSmallAddressOps.FlagContext ctx, int startIdx, boolean isZ80Runtime) {
        Set<String> xizBytes = AsmPatterns.registerBytes("xiz");
        if (AsmOptimizerAutoIncrement.regDead(ctx, startIdx, xizBytes)) return true;
        ArrayDeque<Integer> work = new ArrayDeque<>();
        Set<Integer> seen = new HashSet<>();
        work.add(startIdx);
        while (!work.isEmpty()) {
            int i = work.removeFirst();
            if (i >= lines.size() || seen.size() > 512) return false;
            if (!seen.add(i)) continue;
            String raw = lines.get(i);
            if (raw == AsmOptimizerSmallAddressOps.DELETED) { work.add(i + 1); continue; }
            String c = code(verbatim.getOrDefault(raw, raw));
            if (c.isEmpty() || LABEL.matcher(c).matches()) { work.add(i + 1); continue; }
            if (CALL_KILLS_XIZ.matcher(c).matches()) continue;
            if (c.equals("ret") || c.equals("reti") || c.matches("ret [a-z]+")) {
                // In Z80 translated runtime modules (gg_basis1/blind present), xiz is strictly a scratch
                // address-translation register (Z80 has no IX/IY/HL/DE/BC/AF mapping to xiz).
                if (!isZ80Runtime) return false;
                if (c.length() > 3) work.add(i + 1);
                continue;
            }
            Matcher cm = CALL_ANY.matcher(c);
            if (cm.matches()) {
                String target = cm.group(1);
                if (target.equals("adr_iz") || target.equals("adrs_iz") || target.startsWith("adr_iz_w") || target.startsWith("adrs_iz_w")) {
                    return false; // reads iz!
                }
                if (isZ80Runtime) continue;
                return false;
            }
            Matcher ldDef = LD_XIZ_DEF.matcher(c);
            if (ldDef.matches()) {
                if (AsmOptimizerPeepholes.mentionsOverlap(ldDef.group(1), xizBytes)) return false;
                continue;
            }
            if (c.equals("pop xiz")) continue;
            Matcher uj = UJ.matcher(c);
            if (uj.matches()) {
                String t = uj.group(1);
                if (!AsmPatterns.registerBytes(t).isEmpty()) {
                    if (AsmOptimizerPeepholes.mentionsOverlap(t, xizBytes)) return false;
                    if (!isZ80Runtime) return false;
                    continue;
                }
                Integer dest = ctx.labels.get(t);
                if (dest != null && !ctx.duplicates.contains(t)) { work.add(dest); continue; }
                if (isZ80Runtime && !t.equals("adr_iz") && !t.equals("adrs_iz")) continue;
                return false;
            }
            Matcher cj = CJ.matcher(c);
            if (cj.matches()) {
                Integer dest = ctx.labels.get(cj.group(1));
                if (dest != null && !ctx.duplicates.contains(cj.group(1))) {
                    work.add(dest); work.add(i + 1); continue;
                }
                if (isZ80Runtime) { work.add(i + 1); continue; }
                return false;
            }
            Matcher dj = DJ.matcher(c);
            if (dj.matches()) {
                if (AsmOptimizerPeepholes.mentionsOverlap(c.substring(5, c.indexOf(',')), xizBytes)) return false;
                Integer dest = ctx.labels.get(dj.group(1));
                if (dest != null && !ctx.duplicates.contains(dj.group(1))) {
                    work.add(dest); work.add(i + 1); continue;
                }
                return false;
            }
            if (AsmOptimizerPeepholes.mentionsOverlap(c, xizBytes)) return false;
            work.add(i + 1);
        }
        return true;
    }

    private record Site(int startIdx, int endIdx, String helperName, List<String> replacement, boolean isLoad, String storePair) {}

    /** Fold consecutive 2-byte {@code adr_*}/{@code adrs_*} loads/stores into 16-bit {@code *_w} helper calls. */
    static List<String> fold(List<String> lines, Map<String, String> verbatim) {
        Map<String, Long> equs = AsmOptimizerSmallAddressOps.EQU_VALUES.get();
        boolean isZ80Runtime = equs.containsKey("gg_basis1") && equs.containsKey("blind");

        // Discover symbols already defined locally or declared via extern/equ in this module or includes.
        Set<String> existingSyms = new HashSet<>(equs.keySet());
        Set<String> incRefs = AsmOptimizerSmallAddressOps.INCLUDED_REFS.get();
        if (incRefs != null) existingSyms.addAll(incRefs);
        for (String raw : lines) {
            String resolved = verbatim.getOrDefault(raw, raw);
            String c = code(resolved);
            if (LABEL.matcher(c).matches()) {
                existingSyms.add(c.substring(0, c.length() - 1));
            } else if (c.startsWith("extern ")) {
                for (String tok : c.replaceFirst("^extern (?:large )?", "").split(",")) {
                    String s = tok.strip();
                    if (!s.isEmpty()) existingSyms.add(s);
                }
            }
        }

        // Only run on Z80 bank-mapped runtimes or modules that already declare *_w helpers.
        boolean hasDeclaredW = existingSyms.stream().anyMatch(s -> s.matches("adrs?_(?:hl|bc|de|iz)_w(?:_(?:wa|bc|de|hl))?"));
        if (!isZ80Runtime && !hasDeclaredW) return lines;

        AsmOptimizerSmallAddressOps.FlagContext ctx = new AsmOptimizerSmallAddressOps.FlagContext(lines, verbatim);
        List<Site> candidates = new ArrayList<>();

        for (int i = 0; i < lines.size(); i++) {
            String raw0 = lines.get(i);
            if (verbatim.containsKey(raw0)) continue;
            String c0 = code(raw0);
            if (c0.isEmpty() || LABEL.matcher(c0).matches()) continue;

            // Pattern 1: indexed `adr_iz` / `adrs_iz` consecutive (xB+d) and (xB+d±1)
            IzSetup s1 = parseIzSetup(c0);
            if (s1 != null) {
                int i1 = nextInBlock(lines, verbatim, i + 1);
                if (i1 < 0) continue;
                Matcher m1 = CALL_ADR.matcher(code(lines.get(i1)));
                if (!m1.matches() || !m1.group(2).equals("iz")) continue;
                String kind = m1.group(1); // "adr" or "adrs"
                int i2 = nextInBlock(lines, verbatim, i1 + 1);
                if (i2 < 0) continue;
                int i3 = nextInBlock(lines, verbatim, i2 + 1);
                if (i3 < 0) continue;
                IzSetup s2 = parseIzSetup(code(lines.get(i3)));
                if (s2 == null || !s2.baseX.equals(s1.baseX)) continue;
                long diff = s2.disp - s1.disp;
                if (diff != 1 && diff != -1) continue;
                int i4 = nextInBlock(lines, verbatim, i3 + 1);
                if (i4 < 0) continue;
                Matcher m4 = CALL_ADR.matcher(code(lines.get(i4)));
                if (!m4.matches() || !m4.group(1).equals(kind) || !m4.group(2).equals("iz")) continue;
                int i5 = nextInBlock(lines, verbatim, i4 + 1);
                if (i5 < 0) continue;

                String ind = indent(raw0);
                long loDisp = Math.min(s1.disp, s2.disp);
                if (kind.equals("adr")) {
                    Matcher l1 = LD_FROM_XIZ.matcher(code(lines.get(i2)));
                    Matcher l2 = LD_FROM_XIZ.matcher(code(lines.get(i5)));
                    if (!l1.matches() || !l2.matches()) continue;
                    String r1 = l1.group(1), r2 = l2.group(1);
                    String pair = diff == 1 ? pairOf(r1, r2) : pairOf(r2, r1);
                    if (pair == null) continue;
                    if (!xizDeadAfter(lines, verbatim, ctx, i5 + 1, isZ80Runtime)) continue;
                    List<String> repl = List.of(
                            ind + formatIzSetup(s1.baseX, loDisp),
                            ind + "call adr_iz_w",
                            ind + "ld " + pair + ", iz");
                    candidates.add(new Site(i, i5, "adr_iz_w", repl, true, null));
                    i = i5;
                    continue;
                } else {
                    Matcher st1 = LD_TO_XIZ.matcher(code(lines.get(i2)));
                    Matcher st2 = LD_TO_XIZ.matcher(code(lines.get(i5)));
                    if (!st1.matches() || !st2.matches()) continue;
                    String r1 = st1.group(1), r2 = st2.group(1);
                    String pair = diff == 1 ? pairOf(r1, r2) : pairOf(r2, r1);
                    if (pair == null) continue;
                    if (!xizDeadAfter(lines, verbatim, ctx, i5 + 1, isZ80Runtime)) continue;
                    String helper = "adrs_iz_w_" + pair;
                    List<String> repl = List.of(
                            ind + formatIzSetup(s1.baseX, loDisp),
                            ind + "call " + helper);
                    candidates.add(new Site(i, i5, helper, repl, false, pair));
                    i = i5;
                    continue;
                }
            }

            // Pattern 2: direct `adr_<reg>` / `adrs_<reg>` (`reg` in hl, bc, de) + inc/dec 1, reg
            Matcher m0 = CALL_ADR.matcher(c0);
            if (!m0.matches() || m0.group(2).equals("iz")) continue;
            String kind = m0.group(1), ptr = m0.group(2);
            int i1 = nextInBlock(lines, verbatim, i + 1);
            if (i1 < 0) continue;
            int i2 = nextInBlock(lines, verbatim, i1 + 1);
            if (i2 < 0) continue;
            Matcher step1 = INC_DEC_1.matcher(code(lines.get(i2)));
            if (!step1.matches() || !step1.group(2).equals(ptr)) continue;
            String stepOp = step1.group(1); // "inc" or "dec"
            int i3 = nextInBlock(lines, verbatim, i2 + 1);
            if (i3 < 0) continue;
            Matcher m3 = CALL_ADR.matcher(code(lines.get(i3)));
            if (!m3.matches() || !m3.group(1).equals(kind) || !m3.group(2).equals(ptr)) continue;
            int i4 = nextInBlock(lines, verbatim, i3 + 1);
            if (i4 < 0) continue;

            String ind = indent(raw0);
            if (kind.equals("adr")) {
                Matcher l1 = LD_FROM_XIZ.matcher(code(lines.get(i1)));
                Matcher l2 = LD_FROM_XIZ.matcher(code(lines.get(i4)));
                if (!l1.matches() || !l2.matches()) continue;
                String r1 = l1.group(1), r2 = l2.group(1);
                // Special case: self-load into `ptr` via `a`:
                //   call adr_hl; ld a,(xiz); inc 1,hl; call adr_hl; ld h,(xiz); ld l,a
                if (stepOp.equals("inc") && r1.equals("a") && r2.equals(hiByte(ptr))) {
                    int i5 = nextInBlock(lines, verbatim, i4 + 1);
                    if (i5 >= 0 && code(lines.get(i5)).equals("ld " + loByte(ptr) + ", a")) {
                        if (xizDeadAfter(lines, verbatim, ctx, i5 + 1, isZ80Runtime)) {
                            boolean aDead = AsmOptimizerAutoIncrement.regDead(ctx, i5 + 1, AsmPatterns.registerBytes("a"));
                            String helper = "adr_" + ptr + "_w";
                            List<String> repl = aDead
                                    ? List.of(ind + "call " + helper, ind + "ld " + ptr + ", iz")
                                    : List.of(ind + "call " + helper, ind + "ld " + ptr + ", iz", ind + "ld a, " + loByte(ptr));
                            candidates.add(new Site(i, i5, helper, repl, true, null));
                            i = i5;
                            continue;
                        }
                    }
                }
                String pair = stepOp.equals("inc") ? pairOf(r1, r2) : pairOf(r2, r1);
                if (pair == null || pair.equals(ptr)) continue;
                int endIdx = i4;
                boolean hasTrailing = false;
                int i5 = nextInBlock(lines, verbatim, i4 + 1);
                if (i5 >= 0) {
                    Matcher step2 = INC_DEC_1.matcher(code(lines.get(i5)));
                    if (step2.matches() && step2.group(1).equals(stepOp) && step2.group(2).equals(ptr)) {
                        hasTrailing = true;
                        endIdx = i5;
                    }
                }
                if (!xizDeadAfter(lines, verbatim, ctx, endIdx + 1, isZ80Runtime)) continue;
                String helper = "adr_" + ptr + "_w";
                List<String> repl = new ArrayList<>(4);
                if (stepOp.equals("inc")) {
                    repl.add(ind + "call " + helper);
                    repl.add(ind + "ld " + pair + ", iz");
                    repl.add(ind + "inc " + (hasTrailing ? 2 : 1) + ", " + ptr);
                } else {
                    repl.add(ind + "dec 1, " + ptr);
                    repl.add(ind + "call " + helper);
                    repl.add(ind + "ld " + pair + ", iz");
                    if (hasTrailing) repl.add(ind + "dec 1, " + ptr);
                }
                candidates.add(new Site(i, endIdx, helper, repl, true, null));
                i = endIdx;
            } else {
                Matcher st1 = LD_TO_XIZ.matcher(code(lines.get(i1)));
                Matcher st2 = LD_TO_XIZ.matcher(code(lines.get(i4)));
                if (!st1.matches() || !st2.matches()) continue;
                String r1 = st1.group(1), r2 = st2.group(1);
                String pair = stepOp.equals("inc") ? pairOf(r1, r2) : pairOf(r2, r1);
                if (pair == null || pair.equals(ptr)) continue;
                int endIdx = i4;
                boolean hasTrailing = false;
                int i5 = nextInBlock(lines, verbatim, i4 + 1);
                if (i5 >= 0) {
                    Matcher step2 = INC_DEC_1.matcher(code(lines.get(i5)));
                    if (step2.matches() && step2.group(1).equals(stepOp) && step2.group(2).equals(ptr)) {
                        hasTrailing = true;
                        endIdx = i5;
                    }
                }
                if (!xizDeadAfter(lines, verbatim, ctx, endIdx + 1, isZ80Runtime)) continue;
                String helper = "adrs_" + ptr + "_w_" + pair;
                List<String> repl = new ArrayList<>(3);
                if (stepOp.equals("inc")) {
                    repl.add(ind + "call " + helper);
                    repl.add(ind + "inc " + (hasTrailing ? 2 : 1) + ", " + ptr);
                } else {
                    repl.add(ind + "dec 1, " + ptr);
                    repl.add(ind + "call " + helper);
                    if (hasTrailing) repl.add(ind + "dec 1, " + ptr);
                }
                candidates.add(new Site(i, endIdx, helper, repl, false, pair));
                i = endIdx;
            }
        }

        if (candidates.isEmpty()) return lines;

        // Profitability gate: always allow helpers already declared/defined externally;
        // otherwise require >= 3 load sites to emit `adr_iz_w` (and >= 3 store sites per pair for `adrs_iz_w_<pair>`).
        int newLoadSites = 0;
        Map<String, Integer> newStoreByPair = new HashMap<>();
        for (Site s : candidates) {
            if (existingSyms.contains(s.helperName)) continue;
            if (s.isLoad) newLoadSites++;
            else newStoreByPair.merge(s.storePair, 1, Integer::sum);
        }
        boolean emitLoads = newLoadSites >= 3 && isZ80Runtime && existingSyms.contains("adr_iz");
        Set<String> emitStorePairs = new LinkedHashSet<>();
        if (isZ80Runtime) {
            for (var e : newStoreByPair.entrySet()) {
                if (e.getValue() >= 3) emitStorePairs.add(e.getKey());
            }
        }

        List<Site> active = new ArrayList<>();
        Set<String> usedHelpers = new LinkedHashSet<>();
        for (Site s : candidates) {
            boolean ok = existingSyms.contains(s.helperName)
                    || (s.isLoad && emitLoads)
                    || (!s.isLoad && emitStorePairs.contains(s.storePair));
            if (ok) {
                active.add(s);
                usedHelpers.add(s.helperName);
            }
        }
        if (active.isEmpty()) return lines;

        // Apply replacements from back to front so earlier indices stay exact.
        List<String> out = new ArrayList<>(lines);
        for (int s = active.size() - 1; s >= 0; s--) {
            Site site = active.get(s);
            List<String> repl = new ArrayList<>(site.replacement);
            // Preserve any comments that sat on replaced lines.
            for (int k = site.startIdx; k <= site.endIdx; k++) {
                String raw = out.get(k);
                int cm = raw.indexOf(';');
                if (cm >= 0) repl.add(indent(raw) + raw.substring(cm));
            }
            out.subList(site.startIdx, site.endIdx + 1).clear();
            out.addAll(site.startIdx, repl);
        }

        // Emit any needed local helper routines right before `end` (inside the active code section).
        List<String> helpers = new ArrayList<>();
        boolean needAdrIzW = false;
        Set<String> needAdrShims = new LinkedHashSet<>();
        Set<String> needAdrsIzPairs = new LinkedHashSet<>();
        Set<String> needAdrsShims = new LinkedHashSet<>();
        for (String h : usedHelpers) {
            if (existingSyms.contains(h)) continue;
            if (h.equals("adr_iz_w")) {
                needAdrIzW = true;
            } else if (h.matches("adr_(?:hl|bc|de)_w")) {
                needAdrShims.add(h);
                if (!existingSyms.contains("adr_iz_w")) needAdrIzW = true;
            } else if (h.startsWith("adrs_iz_w_")) {
                needAdrsIzPairs.add(h.substring("adrs_iz_w_".length()));
            } else if (h.matches("adrs_(?:hl|bc|de)_w_(?:wa|bc|de|hl)")) {
                needAdrsShims.add(h);
                String pair = h.substring(h.lastIndexOf('_') + 1);
                if (!existingSyms.contains("adrs_iz_w_" + pair)) needAdrsIzPairs.add(pair);
            }
        }

        List<String> adrShimList = new ArrayList<>(needAdrShims);
        for (int idx = 0; idx < adrShimList.size(); idx++) {
            String shim = adrShimList.get(idx);
            String ptr = shim.substring(4, 6);
            helpers.add(shim + ":");
            helpers.add("\tld xiz, x" + ptr);
            // Last shim falls straight through into adr_iz_w when adr_iz_w follows immediately (saves 12 cyc!).
            if (!(needAdrIzW && idx == adrShimList.size() - 1)) helpers.add("\tjr adr_iz_w");
        }
        if (needAdrIzW) {
            helpers.addAll(emitAdrIzW());
        }
        for (String pair : needAdrsIzPairs) {
            List<String> pairShims = new ArrayList<>();
            for (String shim : needAdrsShims) {
                if (shim.endsWith("_" + pair)) pairShims.add(shim);
            }
            for (int idx = 0; idx < pairShims.size(); idx++) {
                String shim = pairShims.get(idx);
                String ptr = shim.substring(5, 7);
                helpers.add(shim + ":");
                helpers.add("\tld xiz, x" + ptr);
                if (idx < pairShims.size() - 1) helpers.add("\tjr adrs_iz_w_" + pair);
            }
            helpers.addAll(emitAdrsIzW(pair));
        }
        // Emit any adrs shims whose target adrs_iz_w_<pair> already existed externally.
        for (String shim : needAdrsShims) {
            String pair = shim.substring(shim.lastIndexOf('_') + 1);
            if (!needAdrsIzPairs.contains(pair)) {
                String ptr = shim.substring(5, 7);
                helpers.add(shim + ":");
                helpers.add("\tld xiz, x" + ptr);
                helpers.add("\tjr adrs_iz_w_" + pair);
            }
        }

        if (!helpers.isEmpty()) {
            int insertAt = out.size();
            for (int k = out.size() - 1; k >= 0; k--) {
                String c = code(verbatim.getOrDefault(out.get(k), out.get(k)));
                if (c.equals("end")) { insertAt = k; break; }
            }
            out.addAll(insertAt, helpers);
        }
        return out;
    }

    private static List<String> emitAdrIzW() {
        return List.of(
                "adr_iz_w:",
                "\tpush sr",
                "\tcp izl, 0xFF",
                "\tjr z, adr_iz_w_ff",
                "\tcp izh, 0xC0",
                "\tjr c, adr_iz_w_rom",
                "\textz xiz",
                "\tand izh, 0x5F",
                "\tpop sr",
                "\tld iz, (xiz)",
                "\tret",
                "adr_iz_w_rom:",
                "\tpop sr",
                "\tcall adr_iz",
                "\tld iz, (xiz)",
                "\tret",
                "adr_iz_w_ff:",
                "\tcp izh, 0xC0",
                "\tjr c, adr_iz_w_rff",
                "\tcp izh, 0xDF",
                "\tjr z, adr_iz_w_dfff",
                "\tcp izh, 0xFF",
                "\tjr z, adr_iz_w_slow",
                "\textz xiz",
                "\tand izh, 0x5F",
                "\tpop sr",
                "\tld iz, (xiz)",
                "\tret",
                "adr_iz_w_rff:",
                "\tcp izh, 0x3F",
                "\tjr z, adr_iz_w_slow",
                "\tcp izh, 0x7F",
                "\tjr z, adr_iz_w_slow",
                "\tcp izh, 0xBF",
                "\tjr z, adr_iz_w_slow",
                "\tpop sr",
                "\tcall adr_iz",
                "\tld iz, (xiz)",
                "\tret",
                "adr_iz_w_dfff:",
                "\tpop sr",
                "\tpush wa",
                "\tld a, (0x5FFF)",
                "\tld w, (0x4000)",
                "\tld iz, wa",
                "\tpop wa",
                "\tret",
                "adr_iz_w_slow:",
                "\tpop sr",
                "\tpush wa",
                "\tpush iz",
                "\tcall adr_iz",
                "\tld a, (xiz)",
                "\tpop iz",
                "\tinc 1, iz",
                "\tcall adr_iz",
                "\tld w, (xiz)",
                "\tld iz, wa",
                "\tpop wa",
                "\tret");
    }

    private static List<String> emitAdrsIzW(String pair) {
        String lo = loByte(pair), hi = hiByte(pair);
        String p = "adrs_iz_w_" + pair;
        return List.of(
                p + ":",
                "\tpush sr",
                "\tcp izh, 0xC0",
                "\tjr c, " + p + "_r",
                "\tcp izl, 0xFF",
                "\tjr z, " + p + "_ff",
                "\textz xiz",
                "\tand izh, 0x5F",
                "\tpop sr",
                "\tld (xiz), " + pair,
                "\tret",
                p + "_ff:",
                "\tcp izh, 0xDF",
                "\tjr z, " + p + "_d",
                "\tcp izh, 0xFF",
                "\tjr z, " + p + "_f",
                "\textz xiz",
                "\tand izh, 0x5F",
                "\tpop sr",
                "\tld (xiz), " + pair,
                "\tret",
                p + "_d:",
                "\tld (0x5FFF), " + lo,
                "\tld (0x4000), " + hi,
                "\tpop sr",
                "\tret",
                p + "_f:",
                "\tld (0x5FFF), " + lo,
                "\tpop sr",
                "\tret",
                p + "_r:",
                "\tcp iz, 0xBFFF",
                "\tjr nz, " + p + "_x",
                "\tld (0x4000), " + hi,
                p + "_x:",
                "\tpop sr",
                "\tret");
    }
}
