import java.util.*;
import java.util.regex.*;

/** Edge-aware interference for immutable SSA PHI spill slots. Mutable allocas
 * and ordinary compacted bins are not candidates for this bounded extension. */
final class PhiSpillCoalescer {
    private static final Pattern DEF = Pattern.compile("^%([\\w.]+)\\s*=\\s*(.*)");
    private static final Pattern REF = Pattern.compile("%([\\w.]+)");
    private static final Pattern PHI = Pattern.compile("^%([\\w.]+)\\s*=\\s*phi\\s+\\S+\\s+(.*)");
    record Edge(String from, String to) {}
    record Copy(String destination, String source) {}
    static Map<String, Set<String>> interference(List<Ir2Tlcs900.FuncTranslator.BasicBlock> blocks,
                                                Set<String> candidates) {
        return interference(blocks, candidates, Map.of());
    }
    static Map<String, Set<String>> interference(List<Ir2Tlcs900.FuncTranslator.BasicBlock> blocks,
                                                Set<String> candidates,
                                                Map<String, String> refAliases) {
        Map<String, Set<String>> graph = new LinkedHashMap<>(), use = new LinkedHashMap<>(), def = new LinkedHashMap<>();
        Map<String, Set<String>> in = new LinkedHashMap<>(), out = new LinkedHashMap<>();
        Map<String, Set<String>> phiDefs = new LinkedHashMap<>();
        Map<Edge, List<Copy>> edges = new LinkedHashMap<>();
        for (String name : candidates) graph.put(name, new LinkedHashSet<>());
        for (var block : blocks) {
            Set<String> u = new LinkedHashSet<>(), d = new LinkedHashSet<>(), phis = new LinkedHashSet<>();
            for (String raw : block.instrs()) {
                String line = raw.strip(); Matcher p = PHI.matcher(line), m = DEF.matcher(line);
                if (p.matches()) {
                    String destination = p.group(1);
                    if (candidates.contains(destination)) { d.add(destination); phis.add(destination); }
                    for (String pair : Ir2Tlcs900.FuncTranslator.extractPhiPairs(p.group(2))) {
                        int comma = Ir2Tlcs900.FuncTranslator.lastTopLevelComma(pair);
                        if (comma < 0) throw new IllegalArgumentException("malformed PHI edge");
                        String value = pair.substring(0, comma).strip();
                        String pred = pair.substring(comma + 1).strip().replaceFirst("^%", "");
                        edges.computeIfAbsent(new Edge(pred, block.label()), k -> new ArrayList<>())
                            .add(new Copy(destination, value.startsWith("%") ? value.substring(1) : null));
                    }
                    continue;
                }
                String rhs = m.matches() ? m.group(2) : line;
                for (String name : references(rhs, candidates, refAliases)) if (!d.contains(name)) u.add(name);
                if (m.matches() && candidates.contains(m.group(1))) d.add(m.group(1));
            }
            use.put(block.label(), u); def.put(block.label(), d); phiDefs.put(block.label(), phis);
            in.put(block.label(), new LinkedHashSet<>()); out.put(block.label(), new LinkedHashSet<>());
        }
        boolean changed;
        do {
            changed = false;
            for (int bi = blocks.size() - 1; bi >= 0; bi--) {
                var block = blocks.get(bi); Set<String> liveOut = new LinkedHashSet<>();
                for (String successor : Ir2Tlcs900.FuncTranslator.successorsOf(block)) {
                    if (!in.containsKey(successor)) throw new IllegalArgumentException("unresolved CFG successor");
                    Set<String> edge = new LinkedHashSet<>(in.get(successor));
                    edge.removeAll(phiDefs.get(successor));
                    for (Copy c : edges.getOrDefault(new Edge(block.label(), successor), List.of()))
                        if (c.source() != null && candidates.contains(c.source())) edge.add(c.source());
                    liveOut.addAll(edge);
                }
                Set<String> liveIn = new LinkedHashSet<>(liveOut); liveIn.removeAll(def.get(block.label())); liveIn.addAll(use.get(block.label()));
                if (!liveIn.equals(in.get(block.label())) || !liveOut.equals(out.get(block.label()))) {
                    in.put(block.label(), liveIn); out.put(block.label(), liveOut); changed = true;
                }
            }
        } while (changed);
        for (var block : blocks) {
            Set<String> live = new LinkedHashSet<>(out.get(block.label())); clique(graph, live);
            for (int ii = block.instrs().size() - 1; ii >= 0; ii--) {
                String line = block.instrs().get(ii).strip();
                if (PHI.matcher(line).matches()) continue;
                Matcher m = DEF.matcher(line); String rhs = line;
                if (m.matches()) {
                    String destination = m.group(1); rhs = m.group(2);
                    if (candidates.contains(destination)) {
                        for (String other : live) connect(graph, destination, other);
                        live.remove(destination);
                    }
                }
                live.addAll(references(rhs, candidates, refAliases)); clique(graph, live);
            }
            // PHI destinations are assigned simultaneously, including dead ones:
            // an emitted dead copy must not overwrite another destination's value.
            Set<String> destinations = phiDefs.get(block.label()); clique(graph, destinations);
            for (String destination : destinations) for (String other : live) connect(graph, destination, other);
        }
        for (var entry : edges.entrySet()) {
            Set<String> sources = new LinkedHashSet<>();
            for (Copy c : entry.getValue()) if (c.source() != null && candidates.contains(c.source())) sources.add(c.source());
            clique(graph, sources);
        }
        return graph;
    }
    private static Set<String> references(String line, Set<String> candidates, Map<String, String> refAliases) {
        Set<String> result = new LinkedHashSet<>(); Matcher m = REF.matcher(line.split(";", 2)[0]);
        while (m.find()) {
            String cur = m.group(1);
            for (int hops = 0; cur != null && hops < 8; hops++) {
                if (candidates.contains(cur)) result.add(cur);
                cur = refAliases.get(cur);
            }
        }
        return result;
    }
    private static void clique(Map<String, Set<String>> graph, Set<String> names) {
        for (String a : names) for (String b : names) connect(graph, a, b);
    }
    private static void connect(Map<String, Set<String>> graph, String a, String b) {
        if (!a.equals(b) && graph.containsKey(a) && graph.containsKey(b)) { graph.get(a).add(b); graph.get(b).add(a); }
    }
    static boolean run(Ir2Tlcs900.FuncTranslator ft) {
        var blocks = ft.parseBody();
        if (ft.isInterrupt || ft.isRawAsm || ft.experimentalRegisterAllocation
                || !Boolean.parseBoolean(System.getProperty("ngpc.coalescePhiSpills", "true"))
                // Both conditional branches and switches select their edge
                // before parallel copies; inline assembly remains a barrier.
                || blocks.stream().flatMap(b -> b.instrs().stream()).anyMatch(s -> s.contains("asm "))
                || blocks.stream().flatMap(b -> b.instrs().stream()).noneMatch(s -> s.contains("call "))) return false;
        Set<String> candidates = new LinkedHashSet<>(ft.phiParticipantNames());
        candidates.removeAll(ft.allocaSlots); candidates.removeAll(ft.originalAllocaNames);
        candidates.removeIf(n -> !ft.slots.containsKey(n));
        if (candidates.size() < 2) return false;
        Map<String, Set<String>> graph;
        try { graph = interference(blocks, candidates, ft.deferredRefAliases(false)); }
        catch (IllegalArgumentException ex) { return false; }
        List<List<String>> groups = new ArrayList<>();
        for (String name : candidates) {
            List<String> chosen = null;
            for (List<String> group : groups) {
                if (ft.slots.get(name)[1] != ft.slots.get(group.get(0))[1]) continue;
                if (group.stream().noneMatch(graph.get(name)::contains)) { chosen = group; break; }
            }
            if (chosen == null) { chosen = new ArrayList<>(); groups.add(chosen); }
            chosen.add(name);
        }
        int saved = 0;
        for (List<String> group : groups) saved += (group.size() - 1) * ft.slots.get(group.get(0))[1];
        // A dedicated cycle slot costs four bytes and must not alias emitter scratch.
        if (saved <= 4) return false;
        Map<Integer, Integer> redirects = new HashMap<>();
        for (List<String> group : groups) {
            int target = ft.slots.get(group.get(0))[0];
            for (String name : group) redirects.put(ft.slots.get(name)[0], target);
        }
        Map<Integer, Integer> sizes = new TreeMap<>();
        for (int[] slot : ft.slots.values()) sizes.merge(redirects.getOrDefault(slot[0], slot[0]), slot[1], Math::max);
        Map<Integer, Integer> offsets = new HashMap<>(); int frame = 0;
        for (var entry : sizes.entrySet()) { offsets.put(entry.getKey(), frame); frame += (entry.getValue() + 1) & ~1; }
        for (var entry : ft.slots.entrySet()) {
            int[] slot = entry.getValue(); slot[0] = offsets.get(redirects.getOrDefault(slot[0], slot[0]));
        }
        ft.slots.put("__phi_coalesced_cycle", new int[]{frame, 4}); ft.frameSize = frame + 4;
        return true;
    }
}