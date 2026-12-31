import java.util.*;
import java.util.regex.*;

/** Final ABI specialization for closed-module functions with verified argument intake. */
final class AsmOptimizerRegisterParameters {
    static final String STACK_ARGS = "; parameter-stack-abi: sizes=";
    static final String REGISTER_ARGS = "; register-parameter-abi: args=";
    private static final Pattern STACK = Pattern.compile("\\(xsp(?:\\+(\\d+))?\\)");
    private static final List<String> LANES = List.of(
        "xwa", "xhl", "wa", "qwa", "hl", "qhl", "a", "w", "qa", "qw", "l", "h", "ql", "qh");
    private static final Set<String> SCRATCH = AsmPatterns.operandBytes("xwa xhl");
    private static final List<String> HOMES = List.of(
        "xbc", "xde", "bc", "qbc", "de", "qde", "c", "b", "qc", "qb", "e", "d", "qe", "qd");
    /** cc900 profile: every general bank-0 register is caller-clobbered, so XBC/XDE carry arguments too. */
    private static final List<String> CC900_LANES = concat(LANES, HOMES);
    private static final Set<String> CC900_SCRATCH = AsmPatterns.operandBytes("xwa xbc xde xhl");
    /** Aliases referenced outside the translated cc900 functions (public or used by verbatim code/data).
     *  Set by the cc900 bridge around its pass run; null disables the cc900 profile. */
    static final ThreadLocal<Set<String>> CC900_EXPORTED = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> CC900_MODE = ThreadLocal.withInitial(() -> false);
    private AsmOptimizerRegisterParameters() {}

    private static List<String> concat(List<String> a, List<String> b) {
        var all = new ArrayList<>(a); all.addAll(b); return List.copyOf(all);
    }

    private static boolean cc900() { return CC900_MODE.get(); }
    private static Set<String> scratch() { return cc900() ? CC900_SCRATCH : SCRATCH; }

    static List<String> run(List<String> lines) {
        var out = new ArrayList<>(lines);
        if (Boolean.parseBoolean(System.getProperty("ngpc.registerParameters", "true")) && lines.contains(AsmPatterns.BANK_ZERO_ABI)
                && lines.contains(AsmPatterns.PARTIAL_MODULE_MARKER) && CC900_EXPORTED.get() != null
                && lines.stream().noneMatch(l -> l.startsWith(REGISTER_ARGS))) {
            CC900_MODE.set(true);
            try { return runCc900(out, CC900_EXPORTED.get()); }
            finally { CC900_MODE.set(false); AsmPatterns.CC900_CALL_CONTEXT.remove(); }
        }
        if (!Boolean.parseBoolean(System.getProperty("ngpc.registerParameters", "true")) || !lines.contains(AsmPatterns.BANK_ZERO_ABI)
                || lines.contains(AsmPatterns.PARTIAL_MODULE_MARKER)
                || AsmPatterns.EXTERNAL_SYMBOLS.get() == null
                || lines.stream().anyMatch(l -> l.startsWith(REGISTER_ARGS))) return out;
        var fences = AsmOptimizer.protectedFunctions(lines);
        Set<Integer> canonicalLda = lines.stream().anyMatch(l -> AsmPatterns.coreLower(l).startsWith("lda xsp,"))
            ? AsmOptimizerStackAdjustments.canonicalLdaPositions(lines) : Set.of();
        AsmPatterns.DirectCallIndex callIndex = AsmPatterns.DirectCallIndex.build(out);
        Map<String, Integer> totalTokenLines = AsmPatterns.countIdentLines(out, true);
        Set<String> tokenScratch = new HashSet<>();
        Set<String> extSymbols = AsmPatterns.EXTERNAL_SYMBOLS.get();
        for (int start = 0; start < out.size(); start++) {
            boolean fenced = false;
            for (var fence : fences) if (start >= fence.start() && start < fence.end()) fenced = true;
            if (fenced) continue;
            String name = AsmPatterns.coreLower(out.get(start));
            if (!name.matches("_[\\w.$]+:")) continue;
            name = name.substring(0, name.length() - 1);
            int end = start + 1;
            while (end < out.size() && !AsmPatterns.coreLower(out.get(end)).matches("_[\\w.$]+:")
                    && !AsmPatterns.coreLower(out.get(end)).equals("end")) end++;
            int metadata = -1;
            for (int i = start + 1; i < end; i++) if (out.get(i).startsWith(STACK_ARGS)) {
                if (metadata >= 0) { metadata = -1; break; }
                metadata = i;
            }
            if (metadata < 0) continue;
            String text = out.get(metadata).substring(STACK_ARGS.length());
            if (!text.matches("[124](,[124])*")) continue;
            int[] sizes = Arrays.stream(text.split(",")).mapToInt(Integer::parseInt).toArray();
            List<Integer> sites = callIndex.directCallSitesOnly(name, start, end, extSymbols);
            if (sites == null) continue;
            if (sites.stream().anyMatch(site -> fences.stream()
                    .anyMatch(fence -> site >= fence.start() && site < fence.end()))) continue;
            List<String[]> layouts = layouts(out, start, end, sizes);
            if (layouts.isEmpty()) continue;
            Map<String, Integer> local = localLabels(out, start, end, totalTokenLines, tokenScratch);
            CalleeCfg calleeCfg = local == null ? null : buildCalleeCfg(out, start, end);
            boolean homesComputed = false;
            String[] cachedHomes = null;
            Map<Integer, Boolean> flagsKilledMemo = new HashMap<>();
            Map<String, Boolean> lanesDeadMemo = new HashMap<>();
            Map<Integer, String> bestEdits = null;
            String[] bestSlots = null;
            int bestSaved = Integer.MAX_VALUE, bestCost = Integer.MAX_VALUE;
            for (String[] slots : layouts) {
                Map<Integer, String> edits = new HashMap<>();
                int saved = 0;
                boolean extended = Arrays.stream(slots).anyMatch(slot -> !SCRATCH.containsAll(AsmPatterns.registerBytes(slot)));
                if (extended ? !rewriteCfg(out, start, end, name, sizes, slots, edits, null, local, calleeCfg)
                        : !rewriteLeaf(out, start, end, sizes, slots, edits)) {
                    if (extended) continue;
                    edits.clear();
                    if (!(sizes.length == 1 && sizes[0] == 1 && slots[0].equals("a")
                            && rewriteEntryByte(out, start, end, name, edits, local))) {
                        edits.clear();
                        if (!rewriteCfg(out, start, end, name, sizes, slots, edits, null, local, calleeCfg)) {
                            edits.clear();
                            if (!homesComputed) {
                                cachedHomes = allocateHomes(out, start, end, sizes);
                                homesComputed = true;
                            }
                            String[] homes = cachedHomes;
                            if (homes == null || !rewriteCfg(out, start, end, name, sizes, homes, edits, null, local, calleeCfg)
                                    || !captureHomes(out, start, end, sizes, slots, homes, edits)) continue;
                            saved = homeSaves(homes).stream().mapToInt(s -> Math.max(width(s) / 8, 2)).sum();
                        }
                    }
                }
                boolean safe = true;
                for (int site : sites) if (!rewriteCaller(out, site, sizes, slots, canonicalLda, edits, null, flagsKilledMemo, lanesDeadMemo)) { safe = false; break; }
                if (!safe) continue;
                int cost = 0;
                for (var edit : edits.entrySet()) {
                    int position = edit.getKey();
                    int weight = position > start && position < end ? sites.size() : 1;
                    cost += weight * (instructionCount(edit.getValue()) - instructionCount(out.get(position)));
                }
                if (saved < bestSaved || saved == bestSaved && cost < bestCost) {
                    bestEdits = edits; bestSlots = slots; bestSaved = saved; bestCost = cost;
                }
            }
            if (bestEdits == null) continue;
            bestEdits.put(metadata, REGISTER_ARGS + String.join(",", bestSlots));
            for (var e : bestEdits.entrySet()) {
                int pos = e.getKey();
                String oldLine = out.get(pos), newLine = e.getValue();
                if (oldLine.indexOf('.') >= 0) AsmPatterns.addIdentTokensOnLine(oldLine, true, totalTokenLines, -1, tokenScratch);
                out.set(pos, newLine);
                if (newLine.indexOf('.') >= 0) AsmPatterns.addIdentTokensOnLine(newLine, true, totalTokenLines, 1, tokenScratch);
            }
        }
        var flat = new ArrayList<String>();
        for (String line : out) flat.addAll(Arrays.asList(line.split("\n", -1)));
        return flat;
    }

    /** cc900 output has no parameter metadata: sizes come from the callers' cleanups and the
     *  callee's stack accesses, and every proof is rechecked against the caller-visible lanes
     *  because translated callers may rely on callee summaries instead of the cc900 ABI. */
    private static List<String> runCc900(List<String> lines, Set<String> exported) {
        var out = new ArrayList<>(lines);
        Set<String> defined = new HashSet<>();
        var functions = new ArrayList<String>();
        for (String line : out) {
            String core = AsmPatterns.coreLower(line);
            if (core.matches("_[\\w.$]+:")) {
                String name = core.substring(0, core.length() - 1);
                if (defined.add(name)) functions.add(name);
            }
        }
        Map<String, Set<String>> registerArgs = new HashMap<>();
        AsmPatterns.CC900_CALL_CONTEXT.set(new AsmPatterns.Cc900CallContext(exported, defined, registerArgs));
        AsmPatterns.DirectCallIndex callIndex = null;
        Map<String, Integer> totalTokenLines = null;
        Set<String> tokenScratch = new HashSet<>();
        for (String name : functions) {
            if (exported.contains(name)) continue;
            if (callIndex == null) {
                callIndex = AsmPatterns.DirectCallIndex.build(out);
                totalTokenLines = AsmPatterns.countIdentLines(out, true);
            }
            int start = -1;
            for (int i = 0; i < out.size() && start < 0; i++)
                if (AsmPatterns.coreLower(out.get(i)).equals(name + ":")) start = i;
            if (start < 0) continue;
            int end = start + 1;
            while (end < out.size() && !AsmPatterns.coreLower(out.get(end)).matches("_[\\w.$]+:")) end++;
            List<Integer> sites = callIndex.directCallSitesOnly(name, start, end, exported);
            if (sites == null) continue;
            int[] sizes = inferCc900Sizes(out, start, end, sites);
            if (sizes == null || Arrays.stream(sizes).sum() > 16) continue;
            List<String[]> layouts = layouts(out, start, end, sizes);
            if (layouts.isEmpty()) continue;
            Map<String, Integer> local = localLabels(out, start, end, totalTokenLines, tokenScratch);
            if (local == null) continue;
            CalleeCfg calleeCfg = buildCalleeCfg(out, start, end);
            if (calleeCfg == null) continue;
            Set<Integer> canonicalLda = sites.stream().anyMatch(site -> {
                int cleanup = nextCode(out, site + 1, 1);
                return cleanup >= 0 && instruction(out, cleanup).op().equals("lda");
            }) ? AsmOptimizerStackAdjustments.canonicalLdaPositions(out) : Set.of();
            Map<Integer, Boolean> flagsKilledMemo = new HashMap<>();
            Map<String, Boolean> lanesDeadMemo = new HashMap<>();
            record Candidate(String[] slots, Map<Integer, String> edits, Map<Integer, Set<String>> clobbers, int cost) {}
            var candidates = new ArrayList<Candidate>();
            for (String[] slots : layouts) {
                Map<Integer, String> edits = new HashMap<>();
                Set<String> returnWritten = new HashSet<>();
                if (!rewriteCfg(out, start, end, name, sizes, slots, edits, returnWritten, local, calleeCfg)) continue;
                Map<Integer, Set<String>> clobbers = new HashMap<>();
                boolean safe = true;
                for (int site : sites) if (!rewriteCaller(out, site, sizes, slots, canonicalLda, edits, clobbers, flagsKilledMemo, lanesDeadMemo)) { safe = false; break; }
                clobbers.values().forEach(touched -> touched.removeAll(returnWritten));
                clobbers.values().removeIf(Set::isEmpty);
                if (!safe) continue;
                int cost = 0;
                for (var edit : edits.entrySet()) {
                    int position = edit.getKey();
                    int weight = position > start && position < end ? sites.size() : 1;
                    cost += weight * (instructionCount(edit.getValue()) - instructionCount(out.get(position)));
                }
                candidates.add(new Candidate(slots, edits, clobbers, cost));
            }
            candidates.sort(Comparator.comparingInt(Candidate::cost));
            Map<String, Boolean> proven = new HashMap<>();
            for (var candidate : candidates) {
                boolean dead = true;
                for (var clobber : candidate.clobbers().entrySet()) {
                    String key = clobber.getKey() + ":" + new TreeSet<>(clobber.getValue());
                    Boolean result = proven.get(key);
                    if (result == null) {
                        result = AsmPatterns.lanesDeadAfterCallCc900(out, clobber.getKey(), clobber.getValue());
                        proven.put(key, result);
                    }
                    if (!result) { dead = false; break; }
                }
                if (!dead) continue;
                var edits = candidate.edits();
                edits.put(start, edits.getOrDefault(start, out.get(start)) + "\n" + REGISTER_ARGS + String.join(",", candidate.slots()));
                edits.forEach(out::set);
                var flat = new ArrayList<String>();
                for (String line : out) flat.addAll(Arrays.asList(line.split("\n", -1)));
                out.clear(); out.addAll(flat);
                callIndex = null;
                totalTokenLines = null;
                Set<String> bytes = new HashSet<>();
                for (String slot : candidate.slots()) bytes.addAll(AsmPatterns.registerBytes(slot));
                registerArgs.put(name, bytes);
                break;
            }
        }
        return out;
    }

    /** Parameter slots of a cc900 callee: the smallest caller release fixes the argument area;
     *  slots are 4 bytes where accessed as longs, else pushed words carrying one byte when only
     *  their low byte is observed. Address-taken or partially covered arguments are rejected. */
    private static int[] inferCc900Sizes(List<String> lines, int start, int end, List<Integer> sites) {
        int area = Integer.MAX_VALUE;
        for (int site : sites) {
            int cleanup = nextCode(lines, site + 1, 1);
            int released = cleanup < 0 ? 0 : stackAdjustment(instruction(lines, cleanup));
            if (released <= 0) return null;
            area = Math.min(area, released);
        }
        if (area % 2 != 0 || area > 32) return null;
        var code = new ArrayList<AsmPatterns.Instruction>();
        for (int i = start + 1; i < end; i++) {
            var n = instruction(lines, i);
            if (!n.op().isEmpty()) code.add(n);
        }
        Map<Integer, Integer> depths = stackDepths(code);
        if (depths == null || depths.size() != code.size()) return null;
        var accesses = new ArrayList<int[]>();
        for (int at = 0; at < code.size(); at++) {
            var n = code.get(at);
            String text = n.op() + " " + n.left() + " " + n.right();
            if (!text.contains("xsp") || stackAdjustment(n) != 0) continue;
            int depth = depths.get(at);
            if (n.op().equals("lda") && n.right().matches("xsp(?:\\+\\d+)?")) {
                int offset = (n.right().equals("xsp") ? 0 : Integer.parseInt(n.right().substring(4))) - depth;
                if (offset >= 0) return null;
                continue;
            }
            Matcher left = STACK.matcher(n.left()), right = STACK.matcher(n.right());
            boolean memoryLeft = left.matches();
            if (memoryLeft == right.matches()) return null;
            Matcher memory = memoryLeft ? left : right;
            int offset = (memory.group(1) == null ? 0 : Integer.parseInt(memory.group(1))) - depth;
            int bytes = accessWidth(n, memoryLeft);
            if (bytes == 0) return null;
            if (offset + bytes <= 0) continue;
            if (offset < 4 || offset + bytes > 4 + area) return null;
            accesses.add(new int[]{offset, bytes});
        }
        var sizes = new ArrayList<Integer>();
        for (int offset = 4; offset < 4 + area; ) {
            int first = offset;
            boolean isLong = offset + 4 <= 4 + area && accesses.stream().anyMatch(a -> a[0] == first && a[1] == 4);
            int slot = isLong ? 4 : 2;
            boolean bytesOnly = true;
            for (int[] a : accesses) {
                boolean inside = a[0] >= offset && a[0] + a[1] <= offset + slot;
                boolean overlaps = a[0] < offset + slot && a[0] + a[1] > offset;
                if (overlaps && !inside) return null;
                if (inside && !(a[0] == offset && a[1] == 1)) bytesOnly = false;
            }
            sizes.add(isLong ? 4 : bytesOnly ? 1 : 2);
            offset += slot;
        }
        return sizes.stream().mapToInt(Integer::intValue).toArray();
    }

    private static final Pattern BYTE_MEMORY_OPS = Pattern.compile("(?:ld|cp|inc|dec|add|sub|and|or|xor)b");
    private static final Pattern WORD_MEMORY_OPS = Pattern.compile("(?:ld|cp|inc|dec|add|sub|and|or|xor|push)w");

    private static int accessWidth(AsmPatterns.Instruction n, boolean memoryLeft) {
        if (BYTE_MEMORY_OPS.matcher(n.op()).matches()) return 1;
        if (WORD_MEMORY_OPS.matcher(n.op()).matches()) return 2;
        return width(memoryLeft ? n.right() : n.left()) / 8;
    }

    /** Callee stack depths; cc900 also adjusts XSP with `lda xsp, xsp±N`. */
    private static Map<Integer, Integer> stackDepths(List<AsmPatterns.Instruction> code) {
        if (!cc900()) return AsmPatterns.calleeStackDepths(code);
        var mapped = new ArrayList<AsmPatterns.Instruction>(code.size());
        for (var n : code) {
            int delta = n.op().equals("lda") ? stackAdjustment(n) : 0;
            mapped.add(delta != 0 ? new AsmPatterns.Instruction("add", "xsp", Integer.toString(delta)) : n);
        }
        return AsmPatterns.calleeStackDepths(mapped);
    }

    static String[] allocate(int[] sizes) {
        return allocate(sizes, LANES);
    }

    private static String[] allocate(int[] sizes, List<String> lanes) {
        return allocate(sizes, lanes, new String[sizes.length]);
    }

    private static String[] allocate(int[] sizes, List<String> lanes, String[] preferred) {
        if (Arrays.stream(sizes).sum() > (cc900() ? 16 : 8)) return null;
        String[] result = preferred.clone();
        Set<String> used = new HashSet<>();
        for (int p = 0; p < sizes.length; p++) if (result[p] != null) {
            Set<String> bytes = AsmPatterns.registerBytes(result[p]);
            if (bytes.size() != sizes[p] || !Collections.disjoint(used, bytes)) return null;
            used.addAll(bytes);
        }
        for (int size : new int[]{4, 2, 1}) for (int i = 0; i < sizes.length; i++) {
            if (sizes[i] != size || result[i] != null) continue;
            for (String lane : lanes) {
                Set<String> bytes = AsmPatterns.registerBytes(lane);
                if (bytes.size() == size && Collections.disjoint(used, bytes)) {
                    result[i] = lane; used.addAll(bytes); break;
                }
            }
            if (result[i] == null) return null;
        }
        return Arrays.asList(result).contains(null) ? null : result;
    }

    private static List<String[]> layouts(List<String> lines, int start, int end, int[] sizes) {
        var result = new ArrayList<String[]>();
        Set<List<String>> seen = new HashSet<>();
        var orders = new ArrayList<List<String>>();
        int groups = cc900() ? 16 : 8;
        for (int rotation = 0; rotation < groups; rotation++) {
            int first = rotation;
            var lanes = new ArrayList<>(cc900() ? CC900_LANES : LANES);
            lanes.sort(Comparator.comparingInt(lane -> Math.floorMod(laneOffset(lane) - first, groups)));
            orders.add(lanes);
            String[] slots = allocate(sizes, lanes);
            if (slots != null && seen.add(Arrays.asList(slots))) result.add(slots);
        }
        if (result.isEmpty()) return result;
        var code = new ArrayList<AsmPatterns.Instruction>();
        for (int i = start + 1; i < end; i++) {
            var n = instruction(lines, i);
            if (!n.op().isEmpty()) code.add(n);
        }
        Map<Integer, Integer> depths = stackDepths(code);
        if (depths == null) return result;
        var destinations = new ArrayList<List<String>>();
        for (int size : sizes) destinations.add(new ArrayList<>());
        for (int at = 0; at < code.size(); at++) {
            var n = code.get(at);
            Matcher address = STACK.matcher(n.right());
            if (!n.op().equals("ld") || !address.matches() || !depths.containsKey(at)) continue;
            int offset = (address.group(1) == null ? 0 : Integer.parseInt(address.group(1))) - depths.get(at);
            int bytes = width(n.left()) / 8, base = 4;
            for (int p = 0; p < sizes.length; p++) {
                if (bytes > 0 && offset >= base && offset + bytes <= base + sizes[p]) {
                    for (String lane : concatLanes()) if (width(lane) / 8 == sizes[p]
                            && n.left().equals(subRegister(lane, offset - base, bytes))
                            && !destinations.get(p).contains(lane)) destinations.get(p).add(lane);
                }
                base += Math.max(sizes[p], 2);
            }
        }
        guidedLayouts(sizes, destinations, orders, 0, new String[sizes.length], result, seen, new int[]{2048});
        return result;
    }

    private static void guidedLayouts(int[] sizes, List<List<String>> destinations, List<List<String>> orders,
            int param, String[] preferred, List<String[]> result, Set<List<String>> seen, int[] budget) {
        if (result.size() >= 256 || budget[0]-- <= 0) return;
        if (param == sizes.length) {
            for (var lanes : orders) {
                String[] slots = allocate(sizes, lanes, preferred);
                if (slots != null && seen.add(Arrays.asList(slots))) result.add(slots);
                if (result.size() >= 256) break;
            }
            return;
        }
        for (String destination : destinations.get(param)) {
            boolean overlap = false;
            for (int p = 0; p < param; p++) if (preferred[p] != null
                    && !Collections.disjoint(AsmPatterns.registerBytes(preferred[p]), AsmPatterns.registerBytes(destination))) overlap = true;
            if (overlap) continue;
            preferred[param] = destination;
            guidedLayouts(sizes, destinations, orders, param + 1, preferred, result, seen, budget);
        }
        preferred[param] = null;
        guidedLayouts(sizes, destinations, orders, param + 1, preferred, result, seen, budget);
    }

    private static int laneOffset(String lane) {
        Set<String> bytes = AsmPatterns.registerBytes(lane);
        int group = 4;
        if (AsmPatterns.registerBytes("xwa").containsAll(bytes)) group = 0;
        else if (cc900() && AsmPatterns.registerBytes("xbc").containsAll(bytes)) group = 8;
        else if (cc900() && AsmPatterns.registerBytes("xde").containsAll(bytes)) group = 12;
        return group + bytes.stream().mapToInt(b -> Integer.parseInt(b.substring(b.lastIndexOf(':') + 1))).min().orElseThrow();
    }

    private static int instructionCount(String text) {
        return (int) text.lines().map(AsmPatterns::coreLower).filter(core -> !core.isEmpty() && !core.endsWith(":")).count();
    }

    private static boolean rewriteLeaf(List<String> lines, int start, int end, int[] sizes,
            String[] slots, Map<Integer, String> edits) {
        int[] offsets = new int[sizes.length];
        int total = 0;
        for (int i = 0; i < sizes.length; i++) { offsets[i] = 4 + total; total += Math.max(2, sizes[i]); }
        int depth = 0;
        Set<String> killed = new HashSet<>();
        boolean returned = false;
        for (int i = start + 1; i < end; i++) {
            String core = AsmPatterns.coreLower(lines.get(i));
            AsmPatterns.Instruction n = AsmPatterns.parseCore(core);
            if (n.op().isEmpty()) continue;
            if (returned) return false;
            if (core.equals("ret")) { returned = true; if (depth != 0) return false; continue; }
            if (n.op().equals("push") || n.op().equals("pop")) {
                int width = AsmPatterns.registerBytes(n.left()).size();
                if (width == 0) return false;
                if (n.op().equals("push") && !definedScratch(n.left(), killed)) return false;
                depth += n.op().equals("push") ? Math.max(width, 2) : -Math.max(width, 2);
                if (depth < 0) return false;
                if (n.op().equals("pop")) killed.addAll(AsmPatterns.registerBytes(n.left()));
                continue;
            }
            int delta = stackAdjustment(n);
            if (delta != 0) {
                if (n.op().equals("lda")) return false;
                depth -= delta; if (depth < 0) return false; continue;
            }
            if (!AsmPatterns.dataflowInstruction(n, core)) return false;
            String reads = n.op().equals("ld") || n.op().equals("lda")
                ? n.right() + (n.left().startsWith("(") ? " " + n.left() : "") : core;
            if (!definedScratch(reads, killed)) return false;
            if (core.contains("xsp")) {
                Matcher address = STACK.matcher(n.right());
                if (!n.op().matches("ld|add|sub|adc|sbc|and|or|xor|cp")
                        || !address.matches() || width(n.left()) == 0) return false;
                int offset = (address.group(1) == null ? 0 : Integer.parseInt(address.group(1))) - depth;
                if (offset >= 0) {
                    int param = -1;
                    for (int p = 0; p < sizes.length; p++) if (offset == offsets[p]) param = p;
                    if (param < 0 || width(n.left()) / 8 != sizes[param]
                            || !Collections.disjoint(killed, AsmPatterns.registerBytes(slots[param]))
                            || !shortRegister(n.left()) && !shortRegister(slots[param])) return false;
                    edits.put(i, n.op().equals("ld") && n.left().equals(slots[param]) ? ""
                        : "\t" + n.op() + " " + n.left() + ", " + slots[param]);
                } else if (offset < -depth || offset + width(n.left()) / 8 > 0) return false;
            }
            // Overapproximate implicit/multi-operand writes; false negatives are safe.
            if (n.op().equals("ld") || n.op().equals("lda")) killed.addAll(AsmPatterns.registerBytes(n.left()));
            else if (!n.op().matches("cp|bit|nop")) killed.addAll(AsmPatterns.operandBytes(core));
        }
        return returned;
    }

    private static boolean rewriteEntryByte(List<String> lines, int start, int end,
            String name, Map<Integer, String> edits, Map<String, Integer> labels) {
        int clear = nextCode(lines, start + 1, 1), load = clear < 0 ? -1 : nextCode(lines, clear + 1, 1);
        if (clear >= end || load < 0 || load >= end
                || !instruction(lines, clear).equals(new AsmPatterns.Instruction("ld", "wa", "0"))
                || !instruction(lines, load).equals(new AsmPatterns.Instruction("ld", "a", "(xsp+4)"))) return false;
        if (labels == null) return false;
        int last = -1;
        for (int i = load + 1; i < end; i++) {
            String core = AsmPatterns.coreLower(lines.get(i));
            AsmPatterns.Instruction n = instruction(lines, i);
            if (n.op().isEmpty() || core.endsWith(":")) continue;
            last = i;
            if (core.matches(".*\\b(?:xsp|sp)\\b.*")) return false;
            if (n.op().equals("ret") && n.left().isEmpty()) continue;
            if (n.op().matches("jr|jrl|jp")) {
                String target = n.right().isEmpty() ? n.left() : n.right();
                if (labels.containsKey(target)) continue;
                if (!target.matches("_[\\w$]+") || target.equals(name)
                        || !AsmPatterns.callsUseOnlyStackArguments(lines, target, 0, new HashSet<>())) return false;
                continue;
            }
            if (!AsmPatterns.dataflowInstruction(n, core) || n.op().matches("push|pushw|pop")) return false;
        }
        if (last < 0) return false;
        for (int position : labels.values()) if (position > last) return false;
        AsmPatterns.Instruction exit = instruction(lines, last);
        if (!(exit.op().equals("ret") && exit.left().isEmpty()
                || exit.op().matches("jr|jrl|jp") && exit.right().isEmpty())) return false;
        edits.put(clear, "\tld w, 0");
        edits.put(load, "");
        return true;
    }

    private static Map<String, Integer> localLabels(List<String> lines, int start, int end) {
        return localLabels(lines, start, end, null, new HashSet<>());
    }

    private static Map<String, Integer> localLabels(List<String> lines, int start, int end,
            Map<String, Integer> totalTokenLines, Set<String> tokenScratch) {
        Map<String, Integer> labels = new HashMap<>();
        for (int i = start + 1; i < end; i++) {
            String core = AsmPatterns.coreLower(lines.get(i));
            if (!core.endsWith(":")) continue;
            String label = core.substring(0, core.length() - 1);
            if (!label.matches("\\.[\\w.$]+") || labels.put(label, i) != null) return null;
        }
        if (labels.isEmpty()) return labels;
        String fnName = AsmPatterns.coreLower(lines.get(start)).replaceFirst(":$", "");
        if (totalTokenLines != null) {
            Map<String, Integer> localTokenLines = new HashMap<>();
            for (int i = start + 1; i < end; i++) {
                String raw = lines.get(i);
                if (raw.indexOf('.') >= 0) AsmPatterns.addIdentTokensOnLine(raw, true, localTokenLines, 1, tokenScratch);
            }
            for (String label : labels.keySet()) {
                if (localTokenLines.getOrDefault(label, 0) != totalTokenLines.getOrDefault(label, 0)) return null;
                String qual = fnName + label;
                if (localTokenLines.getOrDefault(qual, 0) != totalTokenLines.getOrDefault(qual, 0)) return null;
            }
            return labels;
        }
        for (String label : labels.keySet()) {
            Pattern ref = Pattern.compile("(?<![\\w.$])(?:"
                + Pattern.quote(label) + "|" + Pattern.quote(fnName + label)
                + ")(?![\\w.$])");
            for (int i = 0; i < lines.size(); i++)
                if ((i <= start || i >= end) && ref.matcher(AsmPatterns.coreLower(lines.get(i))).find()) return null;
        }
        return labels;
    }

    private record CalleeCfg(List<AsmPatterns.Instruction> code, List<Integer> positions,
                             List<String> cores, Map<String, Integer> labels,
                             Map<Integer, Integer> depths) {}

    private static CalleeCfg buildCalleeCfg(List<String> lines, int start, int end) {
        var code = new ArrayList<AsmPatterns.Instruction>();
        var positions = new ArrayList<Integer>();
        var cores = new ArrayList<String>();
        var labels = new HashMap<String, Integer>();
        for (int i = start + 1; i < end; i++) {
            String core = AsmPatterns.coreLower(lines.get(i));
            var n = AsmPatterns.parseCore(core);
            if (n.op().isEmpty()) continue;
            if (n.op().endsWith(":")) labels.put(n.op().substring(0, n.op().length() - 1), code.size());
            positions.add(i); cores.add(core); code.add(n);
        }
        if (code.isEmpty()) return null;
        Map<Integer, Integer> depths = stackDepths(code);
        if (depths == null || depths.size() != code.size()) return null;
        return new CalleeCfg(code, positions, cores, labels, depths);
    }

    private static Set<String> writes(AsmPatterns.Instruction n) {
        if (n.op().matches("cp|bit|push|pushw|ret|nop|jr|jrl|jp") || n.op().endsWith(":")) return Set.of();
        String dst = n.op().matches("inc|dec|sla|sra|sll|srl|rl|rr|rlc|rrc|scc|set|res") ? n.right() : n.left();
        if (n.op().matches("mul|muls|div|divs")) return AsmPatterns.operandBytes(n.op() + " " + n.left());
        return AsmPatterns.registerBytes(dst);
    }

    private static String subRegister(String base, int offset, int bytes) {
        Set<String> all = AsmPatterns.registerBytes(base);
        int first = all.stream().mapToInt(b -> Integer.parseInt(b.substring(b.lastIndexOf(':') + 1))).min().orElse(-1);
        Set<String> wanted = new HashSet<>();
        for (String b : all) {
            int index = Integer.parseInt(b.substring(b.lastIndexOf(':') + 1));
            if (index >= first + offset && index < first + offset + bytes) wanted.add(b);
        }
        if (wanted.size() != bytes) return null;
        for (String lane : concatLanes()) if (AsmPatterns.registerBytes(lane).equals(wanted)) return lane;
        return null;
    }

    private static List<String> concatLanes() {
        var lanes = new ArrayList<>(LANES); lanes.addAll(HOMES); return lanes;
    }

    private static boolean shortRegister(String name) {
        var reg = Tlcs900Assembler.REGS.get(name.toUpperCase(Locale.ROOT));
        return reg != null && reg.idx >= 0;
    }

    private static int width(String name) {
        return AsmPatterns.registerBytes(name.toLowerCase(Locale.ROOT)).size() * 8;
    }

    /** Register-only effects the shared dataflow model leaves out but cc900 code uses. */
    private static boolean cc900Dataflow(AsmPatterns.Instruction n, String core) {
        if (core.contains("+)") || core.contains("(-")) return false;
        if (n.op().matches("neg|cpl")) return n.right().isEmpty() && width(n.left()) != 0;
        if (n.op().matches("(?:inc|dec)[bw]?") && n.right().startsWith("(") && !n.right().contains("xsp"))
            return AsmOptimizer.parseAsmImmediate(n.left()).isPresent();
        if (!core.contains("+:")) return false;
        String plain = core.replace("+:", "+");
        return AsmPatterns.dataflowInstruction(AsmPatterns.memoryImmediateEffect(AsmPatterns.parseCore(plain)), plain);
    }

    private static Set<String> originalReads(AsmPatterns.Instruction n) {
        if (n.op().isEmpty() || n.op().endsWith(":") || n.op().matches("ret|jr|jrl|jp|pop|scc|nop")) return Set.of();
        if (cc900() && n.op().matches("mul|muls") && width(n.left()) == 32) {
            // A long product reads only the destination's low word.
            Set<String> reads = new HashSet<>();
            for (String b : AsmPatterns.registerBytes(n.left())) if (b.endsWith(":0") || b.endsWith(":1")) reads.add(b);
            reads.addAll(AsmPatterns.operandBytes(n.right()));
            return reads;
        }
        if (n.op().equals("xor") && n.left().equals(n.right()) && width(n.left()) != 0) return Set.of();
        if (n.op().matches("extz|exts")) {
            String low = subRegister(n.left(), 0, width(n.left()) / 16);
            return low == null ? Set.of() : AsmPatterns.registerBytes(low);
        }
        String operands = n.op().matches("ld|lda") ? n.right() + (n.left().startsWith("(") ? " " + n.left() : "")
            : n.left() + " " + n.right();
        return AsmPatterns.operandBytes(operands);
    }

    private static boolean rewriteCfg(List<String> lines, int start, int end, String name,
            int[] sizes, String[] slots, Map<Integer, String> edits) {
        return rewriteCfg(lines, start, end, name, sizes, slots, edits, null);
    }

    /** {@code returnWritten}, when given, receives the lanes holding the same callee-computed
     *  value at every return in the original and rewritten bodies: callers need no proof there. */
    private static boolean rewriteCfg(List<String> lines, int start, int end, String name,
            int[] sizes, String[] slots, Map<Integer, String> edits, Set<String> returnWritten) {
        return rewriteCfg(lines, start, end, name, sizes, slots, edits, returnWritten, null);
    }

    private static boolean rewriteCfg(List<String> lines, int start, int end, String name,
            int[] sizes, String[] slots, Map<Integer, String> edits, Set<String> returnWritten,
            Map<String, Integer> local) {
        return rewriteCfg(lines, start, end, name, sizes, slots, edits, returnWritten, local, null);
    }

    private static boolean rewriteCfg(List<String> lines, int start, int end, String name,
            int[] sizes, String[] slots, Map<Integer, String> edits, Set<String> returnWritten,
            Map<String, Integer> local, CalleeCfg prebuilt) {
        if (local == null) return false;
        CalleeCfg cfg = prebuilt != null ? prebuilt : buildCalleeCfg(lines, start, end);
        if (cfg == null) return false;
        var code = cfg.code();
        var positions = cfg.positions();
        var cores = cfg.cores();
        var labels = cfg.labels();
        var depths = cfg.depths();
        int[] offsets = new int[sizes.length];
        int total = 4;
        for (int p = 0; p < sizes.length; p++) { offsets[p] = total; total += Math.max(2, sizes[p]); }
        boolean cc = cc900();
        Set<String> scratch = scratch();
        Map<Integer, Set<String>> killed = new HashMap<>();
        Map<Integer, Set<String>> defined = new HashMap<>();
        Set<String> incomingSaved = new HashSet<>();
        for (String slot : slots) incomingSaved.addAll(AsmPatterns.registerBytes(slot));
        incomingSaved.removeAll(scratch);
        killed.put(0, Set.of());
        defined.put(0, Set.of());
        Map<Integer, Set<String>> written = new HashMap<>();
        written.put(0, Set.of());
        Set<String> atReturns = null;
        var work = new ArrayDeque<Integer>(); work.add(0);
        while (!work.isEmpty()) {
            int at = work.removeFirst(); var n = code.get(at);
            String core = cores.get(at);
            Set<String> after = new HashSet<>(killed.get(at));
            boolean call = cc && (n.op().equals("call") && n.right().isEmpty() && n.left().matches("_[\\w.$]+")
                || n.op().equals("callc") && n.right().matches("_[\\w.$]+"));
            boolean conditionalReturn = cc && n.op().equals("retc");
            boolean adjustment = cc && stackAdjustment(n) != 0;
            boolean wordPush = cc && n.op().equals("pushw");
            // cc900 callees clobber every scratch lane; RETC's condition is not a register read.
            Set<String> modified = call ? scratch : conditionalReturn || adjustment ? Set.of() : writes(n);
            Set<String> known = new HashSet<>(defined.get(at));
            Set<String> reads = conditionalReturn ? new HashSet<>() : new HashSet<>(originalReads(n));
            reads.retainAll(scratch);
            if (!n.op().equals("push") && !conditionalReturn) {
                Set<String> savedReads = new HashSet<>(originalReads(n)); savedReads.retainAll(incomingSaved);
                reads.addAll(savedReads);
            }
            if (!known.containsAll(reads)) return false;
            known.addAll(modified);
            // Restoring an old saved register is not an original argument definition.
            if (n.op().equals("pop")) {
                Set<String> restored = new HashSet<>(modified); restored.retainAll(incomingSaved);
                known.removeAll(restored);
            }
            Set<String> stored = Set.of();
            if (n.op().matches("jr|jrl|jp")) {
                String target = n.right().isEmpty() ? n.left() : n.right();
                if (!labels.containsKey(target)) return false;
            } else if (n.op().equals("ret")) {
                if (!n.left().isEmpty()) return false;
            } else if (conditionalReturn) {
                if (depths.get(at) != 0) return false;
            } else if (n.op().matches("push|pop")) {
                if (AsmPatterns.registerBytes(n.left()).isEmpty()) return false;
            } else if (call || adjustment) {
                // Direct cc900 calls take stack arguments; balanced depths were checked above.
            } else if (wordPush) {
                if (!n.right().isEmpty() || n.left().startsWith("(") && !STACK.matcher(n.left()).matches()
                        && !AsmPatterns.dataflowInstruction(new AsmPatterns.Instruction("ld", "wa", n.left()), "ld wa, " + n.left())) return false;
            } else if (!n.op().endsWith(":") && !AsmPatterns.dataflowInstruction(AsmPatterns.memoryImmediateEffect(n), core)
                    && !(cc && cc900Dataflow(n, core))) return false;
            if (cc && !adjustment && core.matches(".*\\b(?:xsp|sp)\\b.*")) {
                if (n.op().equals("lda") && n.right().matches("xsp(?:\\+\\d+)?")) {
                    int offset = (n.right().equals("xsp") ? 0 : Integer.parseInt(n.right().substring(4))) - depths.get(at);
                    if (offset >= 0) return false;
                } else {
                    Matcher left = STACK.matcher(n.left()), right = STACK.matcher(n.right());
                    boolean memoryLeft = left.matches();
                    if (memoryLeft == right.matches()) return false;
                    Matcher mem = memoryLeft ? left : right;
                    int bytes = accessWidth(n, memoryLeft);
                    int offset = (mem.group(1) == null ? 0 : Integer.parseInt(mem.group(1))) - depths.get(at);
                    if (bytes == 0 || offset + bytes > 0 && offset < 4) return false;
                    if (offset >= 4) {
                        int param = -1;
                        for (int p = 0; p < sizes.length; p++)
                            if (offset >= offsets[p] && offset + bytes <= offsets[p] + sizes[p]) param = p;
                        if (param < 0) return false;
                        String source = subRegister(slots[param], offset - offsets[param], bytes);
                        if (source == null) return false;
                        Set<String> sourceBytes = AsmPatterns.registerBytes(source);
                        String operand = memoryLeft ? n.right() : n.left();
                        String edit;
                        if (!memoryLeft && n.op().matches("ld|add|sub|adc|sbc|and|or|xor|cp") && width(operand) != 0) {
                            boolean identity = n.op().equals("ld") && operand.equals(source);
                            if (!Collections.disjoint(after, sourceBytes)
                                    || !identity && !shortRegister(operand) && !shortRegister(source)) return false;
                            edit = identity ? "" : "\t" + n.op() + " " + operand + ", " + source;
                            if (identity) modified = Set.of();
                        } else if (memoryLeft && n.op().equals("ld") && width(operand) != 0) {
                            // A whole-argument store redefines the argument register.
                            if (offset != offsets[param] || bytes != sizes[param]
                                    || !operand.equals(source) && !shortRegister(operand) && !shortRegister(source)) return false;
                            edit = operand.equals(source) ? "" : "\tld " + source + ", " + operand;
                            stored = sourceBytes;
                        } else if (memoryLeft && n.op().equals("cp") && width(operand) != 0) {
                            if (!Collections.disjoint(after, sourceBytes)
                                    || !shortRegister(operand) && !shortRegister(source)) return false;
                            edit = "\tcp " + source + ", " + operand;
                        } else if (memoryLeft && n.op().matches("cp[bw]") && AsmOptimizer.parseAsmImmediate(operand).isPresent()) {
                            if (!Collections.disjoint(after, sourceBytes)) return false;
                            edit = "\tcp " + source + ", " + operand;
                        } else if (wordPush && bytes == 2) {
                            if (!Collections.disjoint(after, sourceBytes)) return false;
                            edit = "\tpush " + source;
                        } else return false;
                        edits.put(positions.get(at), edit);
                    }
                }
            } else if (core.matches(".*\\b(?:xsp|sp)\\b.*") && !adjustment) {
                var mem = STACK.matcher(n.right());
                if (!n.op().matches("ld|add|sub|adc|sbc|and|or|xor|cp") || !mem.matches()) return false;
                int bytes = width(n.left()) / 8;
                if (bytes == 0) return false;
                int offset = (mem.group(1) == null ? 0 : Integer.parseInt(mem.group(1))) - depths.get(at);
                int param = -1;
                for (int p = 0; p < sizes.length; p++)
                    if (offset >= offsets[p] && offset + bytes <= offsets[p] + sizes[p]) param = p;
                if (param < 0) return false;
                String source = subRegister(slots[param], offset - offsets[param], bytes);
                boolean identity = n.op().equals("ld") && n.left().equals(source);
                if (source == null || !Collections.disjoint(after, AsmPatterns.registerBytes(source))
                        || !identity && !shortRegister(n.left()) && !shortRegister(source)) return false;
                edits.put(positions.get(at), identity ? "" : "\t" + n.op() + " " + n.left() + ", " + source);
                if (identity) modified = Set.of();
            }
            after.addAll(modified);
            after.removeAll(stored);
            Set<String> mustWrite = new HashSet<>(written.get(at));
            if (n.op().equals("ret") || conditionalReturn) {
                if (atReturns == null) atReturns = new HashSet<>(mustWrite); else atReturns.retainAll(mustWrite);
            }
            // Nested callees see identical inputs, so lanes they pass through keep their values;
            // restores may bring back incoming lanes and argument stores redefine argument lanes.
            if (n.op().equals("pop")) mustWrite.removeAll(writes(n));
            else if (!call && !conditionalReturn && !adjustment
                    && !(core.matches(".*\\b(?:xsp|sp)\\b.*") && !STACK.matcher(n.right()).matches())) mustWrite.addAll(writes(n));
            mustWrite.removeAll(stored);
            if (n.op().equals("ret")) continue;
            var successors = new ArrayList<Integer>();
            if (n.op().matches("jr|jrl|jp")) {
                successors.add(labels.get(n.right().isEmpty() ? n.left() : n.right()));
                if (!n.right().isEmpty()) successors.add(at + 1);
            } else successors.add(at + 1);
            for (int next : successors) {
                if (next >= code.size()) return false;
                Set<String> prior = killed.get(next);
                Set<String> merged = new HashSet<>(after);
                if (prior != null) merged.addAll(prior);
                Set<String> priorKnown = defined.get(next);
                Set<String> mergedKnown = new HashSet<>(known);
                if (priorKnown != null) mergedKnown.retainAll(priorKnown);
                Set<String> priorWritten = written.get(next);
                Set<String> mergedWritten = new HashSet<>(mustWrite);
                if (priorWritten != null) mergedWritten.retainAll(priorWritten);
                if (prior == null || !prior.equals(merged) || !mergedKnown.equals(priorKnown)
                        || returnWritten != null && !mergedWritten.equals(priorWritten)) {
                    killed.put(next, merged); defined.put(next, mergedKnown); written.put(next, mergedWritten); work.add(next);
                }
            }
        }
        if (returnWritten != null && atReturns != null) returnWritten.addAll(atReturns);
        return true;
    }

    private static String[] allocateHomes(List<String> lines, int start, int end, int[] sizes) {
        Set<String> used = new HashSet<>();
        for (int i = start + 1; i < end; i++) {
            var n = instruction(lines, i);
            used.addAll(originalReads(n)); used.addAll(writes(n));
        }
        var available = new ArrayList<String>();
        for (String lane : HOMES) {
            String group = AsmPatterns.registerBytes("xbc").containsAll(AsmPatterns.registerBytes(lane)) ? "xbc" : "xde";
            if (Collections.disjoint(used, AsmPatterns.registerBytes(group))) available.add(lane);
        }
        String[] result = new String[sizes.length];
        Set<String> assigned = new HashSet<>();
        for (int size : new int[]{4, 2, 1}) for (int p = 0; p < sizes.length; p++) {
            if (sizes[p] != size) continue;
            for (String lane : available) if (width(lane) / 8 == size
                    && Collections.disjoint(assigned, AsmPatterns.registerBytes(lane))) {
                result[p] = lane; assigned.addAll(AsmPatterns.registerBytes(lane)); break;
            }
            if (result[p] == null) return null;
        }
        return result;
    }

    private static List<String> homeSaves(String[] homes) {
        Set<String> bytes = new HashSet<>();
        for (String home : homes) bytes.addAll(AsmPatterns.registerBytes(home));
        var saves = new ArrayList<String>();
        for (String pair : List.of("bc", "de")) {
            Set<String> part = new HashSet<>(bytes); part.retainAll(AsmPatterns.registerBytes("x" + pair));
            if (part.isEmpty()) continue;
            String low = pair.substring(1);
            saves.add(AsmPatterns.registerBytes(low).containsAll(part) ? low
                : AsmPatterns.registerBytes(pair).containsAll(part) ? pair : "x" + pair);
        }
        return saves;
    }

    private static boolean captureHomes(List<String> lines, int start, int end, int[] sizes,
            String[] slots, String[] homes, Map<Integer, String> edits) {
        var saves = homeSaves(homes);
        int saved = saves.stream().mapToInt(s -> Math.max(width(s) / 8, 2)).sum();
        if (saved > Arrays.stream(sizes).map(s -> Math.max(s, 2)).sum()) return false;
        var order = new ArrayList<Integer>();
        for (int p = 0; p < sizes.length; p++) order.add(p);
        order.sort(Comparator.comparingInt(p -> laneOffset(slots[p])));
        var prefix = new ArrayList<String>();
        for (String save : saves) prefix.add("\tpush " + save);
        Set<String> temporary = new HashSet<>();
        for (int p : order) {
            String source = slots[p];
            if (!shortRegister(source) && !shortRegister(homes[p])) {
                String temp = sizes[p] == 1 ? "a" : "wa";
                temporary.addAll(AsmPatterns.registerBytes(temp));
                prefix.add("\tld " + temp + ", " + source); source = temp;
            }
            prefix.add("\tld " + homes[p] + ", " + source);
        }
        int first = nextCode(lines, start + 1, 1);
        if (first < 0 || first >= end) return false;
        if (!temporary.isEmpty()) {
            Set<String> pending = new HashSet<>(temporary);
            for (int i = first; i < end; i++) {
                var n = instruction(lines, i);
                if (n.op().isEmpty()) continue;
                String reads = n.op().equals("ld") || n.op().equals("lda")
                    ? n.right() + (n.left().startsWith("(") ? " " + n.left() : "") : AsmPatterns.coreLower(lines.get(i));
                if (!Collections.disjoint(AsmPatterns.operandBytes(reads), pending)) return false;
                if (n.op().matches("ld|lda")) pending.removeAll(AsmPatterns.registerBytes(n.left()));
                if (pending.isEmpty()) break;
                if (n.op().matches("jr|jrl|jp|ret") || n.op().endsWith(":")) return false;
            }
            if (!pending.isEmpty()) return false;
        }
        edits.put(first, String.join("\n", prefix) + "\n" + edits.getOrDefault(first, lines.get(first)));
        for (int i = start + 1; i < end; i++) if (instruction(lines, i).op().equals("ret")) {
            var restore = new ArrayList<String>();
            for (int p = saves.size() - 1; p >= 0; p--) restore.add("\tpop " + saves.get(p));
            restore.add(lines.get(i)); edits.put(i, String.join("\n", restore));
        }
        return true;
    }

    private record Argument(int push, List<Integer> loads, List<Integer> preparation,
            String source, int stackBytes, Set<String> oldWrites) {}

    private static boolean rewriteCaller(List<String> lines, int site, int[] sizes,
            String[] slots, Set<Integer> canonicalLda, Map<Integer, String> edits) {
        return rewriteCaller(lines, site, sizes, slots, canonicalLda, edits, null);
    }

    private static boolean rewriteCaller(List<String> lines, int site, int[] sizes,
            String[] slots, Set<Integer> canonicalLda, Map<Integer, String> edits,
            Map<Integer, Set<String>> clobbers) {
        return rewriteCaller(lines, site, sizes, slots, canonicalLda, edits, clobbers, null, null);
    }

    /** With {@code clobbers}, lanes written or no longer written by the rewrite are recorded
     *  for a later deadness proof after the call instead of the declared-ABI check. */
    private static boolean rewriteCaller(List<String> lines, int site, int[] sizes,
            String[] slots, Set<Integer> canonicalLda, Map<Integer, String> edits,
            Map<Integer, Set<String>> clobbers,
            Map<Integer, Boolean> flagsKilledMemo, Map<String, Boolean> lanesDeadMemo) {
        Set<String> incomingSaved = new HashSet<>();
        for (String slot : slots) incomingSaved.addAll(AsmPatterns.registerBytes(slot));
        incomingSaved.removeAll(scratch());
        if (!incomingSaved.isEmpty()) {
            boolean dead;
            if (lanesDeadMemo != null) {
                String key = site + ":" + new TreeSet<>(incomingSaved);
                Boolean cached = lanesDeadMemo.get(key);
                if (cached == null) {
                    cached = AsmPatterns.lanesDeadAfterInFunction(lines, site, incomingSaved);
                    lanesDeadMemo.put(key, cached);
                }
                dead = cached;
            } else {
                dead = AsmPatterns.lanesDeadAfterInFunction(lines, site, incomingSaved);
            }
            if (!dead) return false;
        }
        int cleanup = nextCode(lines, site + 1, 1);
        int total = Arrays.stream(sizes).map(s -> Math.max(s, 2)).sum();
        if (cleanup < 0) return false;
        AsmPatterns.Instruction release = instruction(lines, cleanup);
        int released = stackAdjustment(release);
        if (released < total || release.op().equals("lda") && !canonicalLda.contains(cleanup)) return false;
        if (release.op().matches("add|sub")) {
            boolean killed;
            if (flagsKilledMemo != null) {
                Boolean cached = flagsKilledMemo.get(cleanup);
                if (cached == null) {
                    cached = AsmPatterns.saveFlagsKilledBeforeRead(lines, cleanup + 1, new HashSet<>());
                    flagsKilledMemo.put(cleanup, cached);
                }
                killed = cached;
            } else {
                killed = AsmPatterns.saveFlagsKilledBeforeRead(lines, cleanup + 1, new HashSet<>());
            }
            if (!killed) return false;
        }
        Argument[] args = new Argument[sizes.length];
        int pos = nextCode(lines, site - 1, -1);
        for (int p = 0; p < sizes.length; p++) {
            if (pos < 0 || edits.containsKey(pos)) return false;
            AsmPatterns.Instruction push = instruction(lines, pos);
            int bytes = push.op().equals("pushw") ? 2
                : push.op().equals("push") && width(push.left()) != 0 ? Math.max(width(push.left()) / 8, 2) : 0;
            if (bytes != Math.max(2, sizes[p])) return false;
            String source = originalInstruction(lines, pos).left();
            var loads = new ArrayList<Integer>();
            int previous = nextCode(lines, pos - 1, -1);
            Set<String> oldWrites = new HashSet<>();
            if (push.op().equals("push") && width(source) != 0 && previous >= 0) {
                AsmPatterns.Instruction n = instruction(lines, previous);
                if (sizes[p] == 1 && push.left().equals("wa")) {
                    if (n.op().equals("extz") && n.left().equals("wa")) {
                        loads.add(previous); oldWrites.addAll(AsmPatterns.registerBytes("w"));
                        previous = nextCode(lines, previous - 1, -1);
                        if (previous < 0) return false;
                        n = instruction(lines, previous);
                    }
                    if (n.op().equals("ld") && n.left().equals("a")) {
                        loads.add(previous); oldWrites.addAll(AsmPatterns.registerBytes("a"));
                        source = originalInstruction(lines, previous).right();
                        previous = nextCode(lines, previous - 1, -1);
                        if (previous >= 0 && instruction(lines, previous).equals(new AsmPatterns.Instruction("ld", "wa", "0"))) {
                            loads.add(previous); oldWrites.addAll(AsmPatterns.registerBytes("wa"));
                        }
                    }
                }
                if (n.op().equals("ld") && n.left().equals(source.toLowerCase(Locale.ROOT))
                        && loads.isEmpty() && scratch().containsAll(AsmPatterns.registerBytes(n.left()))) {
                    if (n.right().startsWith("(") && width(n.left()) / 8 != sizes[p]) return false;
                    loads.add(previous); source = originalInstruction(lines, previous).right();
                    oldWrites.addAll(AsmPatterns.registerBytes(n.left()));
                }
            }
            String lowerSource = source.toLowerCase(Locale.ROOT);
            if (source.startsWith("(") && !STACK.matcher(source).matches()) {
                // Plain memory reads are safe; auto-update addressing is not.
                String reg = sizes[p] == 1 ? "a" : sizes[p] == 2 ? "wa" : "xwa";
                var read = new AsmPatterns.Instruction("ld", reg, lowerSource);
                if (!AsmPatterns.dataflowInstruction(read, "ld " + reg + ", " + lowerSource)) return false;
            }
            if (width(lowerSource) != 0) {
                source = lowerSource;
                if (width(source) / 8 != sizes[p]) {
                    if (sizes[p] != 1 || width(source) != 16) return false;
                    source = switch (source) {
                        case "wa" -> "a"; case "hl" -> "l"; case "bc" -> "c"; case "de" -> "e";
                        case "qwa" -> "qa"; case "qhl" -> "ql"; case "qbc" -> "qc"; case "qde" -> "qe";
                        case "ix" -> "ixl"; case "iy" -> "iyl"; case "iz" -> "izl";
                        default -> null;
                    };
                    if (source == null) return false;
                }
            } else if (!source.startsWith("(")) {
                OptionalLong immediate = AsmOptimizer.parseAsmImmediate(source);
                if (immediate.isEmpty()) return false;
                source = Long.toString(immediate.getAsLong() & ((1L << (sizes[p] * 8)) - 1));
            }
            if (!Collections.disjoint(oldWrites, AsmPatterns.operandBytes(source.toLowerCase(Locale.ROOT)))) return false;
            int pushPosition = pos;
            int first = loads.stream().mapToInt(Integer::intValue).min().orElse(pos);
            pos = nextCode(lines, first - 1, -1);
            var preparation = new ArrayList<Integer>();
            if (p < sizes.length - 1) {
                while (pos >= 0 && !instruction(lines, pos).op().matches("push|pushw")) {
                    var n = instruction(lines, pos);
                    if (edits.containsKey(pos) || n.op().equals("pop")
                            || !AsmPatterns.dataflowInstruction(AsmPatterns.memoryImmediateEffect(n), AsmPatterns.coreLower(lines.get(pos)))) return false;
                    preparation.add(pos); pos = nextCode(lines, pos - 1, -1);
                }
                if (pos < 0) return false;
                Collections.reverse(preparation);
            }
            args[p] = new Argument(pushPosition, loads, preparation, source, bytes, oldWrites);
        }
        Set<String> changed = new HashSet<>();
        Set<String> occupied = new HashSet<>();
        Set<String> touched = new HashSet<>();
        int removed = 0;
        for (int p = args.length - 1; p >= 0; p--) {
            Argument arg = args[p];
            for (int at : arg.preparation()) {
                var n = instruction(lines, at);
                Set<String> written = writes(n);
                if (!Collections.disjoint(originalReads(n), changed) || !Collections.disjoint(written, occupied)) return false;
                var original = originalInstruction(lines, at);
                String left = rebaseStackOperand(original.left(), removed), right = rebaseStackOperand(original.right(), removed);
                if (left == null || right == null) return false;
                if (!left.equals(original.left()) || !right.equals(original.right())) {
                    if (edits.containsKey(at)) return false;
                    edits.put(at, "\t" + n.op() + " " + left + (right.isEmpty() ? "" : ", " + right));
                }
                changed.removeAll(written);
            }
            Set<String> reads = AsmPatterns.operandBytes(arg.source().toLowerCase(Locale.ROOT));
            if (!Collections.disjoint(reads, changed)) return false;
            String source = rebaseStackOperand(arg.source(), removed);
            if (source == null) return false;
            if (edits.containsKey(arg.push()) || arg.loads().stream().anyMatch(edits::containsKey)) return false;
            boolean adapter = !slots[p].equals(source) && !shortRegister(slots[p])
                && (source.startsWith("(") || width(source) != 0 && !shortRegister(source));
            String assignment;
            if (adapter) {
                String temp = null;
                List<String> temps = sizes[p] == 1 ? List.of("a", "l") : List.of("wa", "hl");
                for (String candidate : temps) if (Collections.disjoint(occupied, AsmPatterns.registerBytes(candidate))) { temp = candidate; break; }
                if (temp == null) return false;
                assignment = "\tld " + temp + ", " + source + "\n\tld " + slots[p] + ", " + temp;
                changed.addAll(AsmPatterns.registerBytes(temp));
            } else assignment = slots[p].equals(source) ? "" : "\tld " + slots[p] + ", " + source;
            if (adapter) touched.addAll(AsmPatterns.registerBytes(assignment.substring(4, assignment.indexOf(','))));
            touched.addAll(AsmPatterns.registerBytes(slots[p]));
            touched.addAll(arg.oldWrites());
            edits.put(arg.push(), assignment);
            for (int load : arg.loads()) edits.put(load, "");
            if (!slots[p].equals(source)) changed.addAll(AsmPatterns.registerBytes(slots[p]));
            occupied.addAll(AsmPatterns.registerBytes(slots[p]));
            changed.addAll(arg.oldWrites());
            removed += arg.stackBytes();
        }
        int remaining = released - total;
        if (clobbers != null) {
            int first = site;
            for (Argument arg : args) {
                first = Math.min(first, arg.push());
                for (int at : arg.loads()) first = Math.min(first, at);
                for (int at : arg.preparation()) first = Math.min(first, at);
            }
            // Verbatim cc900 blocks and other functions are never part of an argument sequence.
            for (int i = first; i <= cleanup; i++)
                if (lines.get(i).startsWith(";@cc900-block") || i != site && AsmPatterns.coreLower(lines.get(i)).matches("_[\\w.$]+:")) return false;
            clobbers.put(site, touched);
        }
        edits.put(cleanup, remaining == 0 ? "" : release.op().equals("lda") ? "\tlda xsp, xsp+" + remaining
            : release.op().matches("inc|dec") ? "\tinc " + remaining + ", xsp" : "\tadd xsp, " + remaining);
        return true;
    }

    private static String rebaseStackOperand(String operand, int removed) {
        String lower = operand.toLowerCase(Locale.ROOT);
        Matcher stack = STACK.matcher(lower);
        if (stack.matches()) {
            int offset = stack.group(1) == null ? 0 : Integer.parseInt(stack.group(1));
            return offset < removed ? null : "(xsp+" + (offset - removed) + ")";
        }
        return lower.matches(".*\\b(?:xsp|sp)\\b.*") ? null : operand;
    }

    private static AsmPatterns.Instruction instruction(List<String> lines, int i) {
        return AsmPatterns.parseCore(AsmPatterns.coreLower(lines.get(i)));
    }

    private static AsmPatterns.Instruction originalInstruction(List<String> lines, int i) {
        return AsmPatterns.parseCore(lines.get(i).split(";", 2)[0].strip().replace('\t', ' '));
    }

    private static boolean definedScratch(String operand, Set<String> defined) {
        Set<String> reads = AsmPatterns.operandBytes(operand);
        reads.retainAll(SCRATCH);
        return defined.containsAll(reads);
    }

    private static int stackAdjustment(AsmPatterns.Instruction n) {
        if (n.op().equals("lda") && n.left().equals("xsp") && n.right().matches("xsp[+-]\\d+")) {
            OptionalLong delta = AsmOptimizer.parseAsmImmediate(n.right().substring(3));
            if (delta.isPresent() && Math.abs(delta.getAsLong()) <= 32767) return (int) delta.getAsLong();
        }
        return AsmPatterns.saveStackAdjustment(n);
    }

    private static int nextCode(List<String> lines, int i, int step) {
        while (i >= 0 && i < lines.size() && instruction(lines, i).op().isEmpty()) i += step;
        return i >= 0 && i < lines.size() ? i : -1;
    }
}
