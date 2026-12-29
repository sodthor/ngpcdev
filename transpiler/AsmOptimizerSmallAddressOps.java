import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/** Flag-proven quick pointer arithmetic; no game/helper-name assumptions. */
final class AsmOptimizerSmallAddressOps {
    enum Effect { UNKNOWN, KILLS, PRESERVES }
    static final ThreadLocal<Map<String,Effect>> EXTERNAL = ThreadLocal.withInitial(Map::of);
    /** Lowercased tokens referenced inside resolved {@code $INCLUDE}d files, or {@code null}
     *  if any {@code $INCLUDE} could not be resolved on disk (conservative barrier). */
    static final ThreadLocal<Set<String>> INCLUDED_REFS = ThreadLocal.withInitial(() -> null);
    /** Resolved unambiguous numeric {@code equ} constants (keyed by normalized/aliased lowercase name)
     *  from the active file and its resolved {@code $INCLUDE}s. */
    static final ThreadLocal<Map<String,Long>> EQU_VALUES = ThreadLocal.withInitial(Map::of);
    /** Sentinel for in-place line deletion without shifting indices or rebuilding {@link FlagContext}. */
    static final String DELETED = "\0";
    static void compact(List<String> lines) {
        lines.removeIf(s -> s == DELETED);
    }
    /** Fast zero-regex equivalent of {@code AsmPatterns.stripComment(raw)[.toLowerCase()].replaceAll("\\s+"," ").replaceAll("\\s*,\\s*",", ")}. */
    static String normalizeCode(String raw, boolean lower) {
        if(raw==null||raw.isEmpty()||raw.charAt(0)=='\0')return "";
        int semi=raw.indexOf(';');
        int end=semi<0?raw.length():semi;
        int start=0;
        while(start<end&&Character.isWhitespace(raw.charAt(start)))start++;
        while(end>start&&Character.isWhitespace(raw.charAt(end-1)))end--;
        if(start==end)return "";
        StringBuilder sb=new StringBuilder(end-start+4);
        boolean prevSpace=false, afterComma=false;
        for(int i=start;i<end;i++) {
            char c=raw.charAt(i);
            if(Character.isWhitespace(c)) {
                if(!prevSpace){sb.append(' ');prevSpace=true;}
            } else if(c==',') {
                if(prevSpace&&!afterComma&&sb.length()>0&&sb.charAt(sb.length()-1)==' ')sb.setLength(sb.length()-1);
                sb.append(", ");
                prevSpace=true;afterComma=true;
            } else {
                if(lower) {
                    if(c>='A'&&c<='Z')c=(char)(c+32);
                    else if(c>=128)c=Character.toLowerCase(c);
                }
                sb.append(c);
                prevSpace=false;afterComma=false;
            }
        }
        return sb.toString();
    }
    private static String code(String raw) {
        return normalizeCode(raw,true);
    }
    private static final Pattern KILLS_OP=Pattern.compile("(?:cp[bw]?|add[bw]?|sub[bw]?|and|or|xor|neg) .+");
    private static final Pattern KILLS_SH=Pattern.compile("(?:sll|sla|srl|sra) (?:0x0*[1-9a-f]|0x10|1[0-6]|[1-9]), .+");
    private static final Pattern NEUTRAL_INC=Pattern.compile("(?:inc|dec) [^,]+, x?(?:wa|bc|de|hl|ix|iy|iz|sp)");
    private static final Pattern NEUTRAL_OP=Pattern.compile("(?:ld[bwl]?|lda|extz|exts|pushw?|pop|set|res|ex) .+");
    private static final Pattern NEUTRAL_SR=Pattern.compile(".*\\b(?:sr|f|rfp|af)\\b.*");
    private static final Pattern LABEL_LOWER=Pattern.compile("[a-z_.$][\\w.$]*:");
    private static final Pattern TOK_LOWER=Pattern.compile("[a-z_.$][\\w.$]*");
    private static final Pattern CALL_PAT=Pattern.compile("(?:call|calr) ([a-z_.$][\\w.$]*)");
    private static final Pattern BR_PAT=Pattern.compile("(?:(?:jr|jrl|jp) (?:[a-z]+, )?|djnz (?:[^,]+, )?)([a-z_.$][\\w.$]*)");
    private static final Pattern CRET_PAT=Pattern.compile("ret ([a-z]+)");
    private static final Pattern LOOP_PAT=Pattern.compile("djnz [^,]+, ([a-z_.$][\\w.$]*)");
    private static final Pattern JUMP_PAT=Pattern.compile("(?:jr|jrl|jp) ([a-z_.$][\\w.$]*)");
    private static final Pattern COND_PAT=Pattern.compile("(?:jr|jrl|jp) ([a-z]+), ([a-z_.$][\\w.$]*)");
    private static final Pattern LDI_PAT=Pattern.compile("(?:ldi|ldir|ldd|lddr)[bw]?(?: .+)?");
    private static final Pattern INC_MEM_PAT=Pattern.compile("(?:inc[bw]|dec[bw]) .+");
    private static final Pattern INC_R8_PAT=Pattern.compile("(?:inc|dec) [^,]+, [wabcdehl]");
    private static final Pattern ROT_PAT=Pattern.compile("(?:rlc|rrc) .+");
    private static final Pattern VERB_BARRIER_PAT=Pattern.compile("ret|reti|retd(?: .+)?|end|(?:.+\\s+)?section\\b.*|org\\b.*|d[bwdsl]\\b.*");
    private static final Pattern INC_DIR_PAT=Pattern.compile("\\$?include\\b.*");
    private static boolean kills(String c) {
        return KILLS_OP.matcher(c).matches() || KILLS_SH.matcher(c).matches();
    }
    private static boolean neutral(String c) {
        return c.equals("nop") || c.equals("di") || c.equals("ei") || c.startsWith("ei ")
            || NEUTRAL_INC.matcher(c).matches()
            || (NEUTRAL_OP.matcher(c).matches() && !c.contains("'") && !NEUTRAL_SR.matcher(c).matches());
    }
    static List<String> normalized(List<String> raw) {
        List<String> out=new ArrayList<>();
        for(String line:raw) {
            String c=code(line);Matcher label=Pattern.compile("^([a-z_.$][\\w.$]*:)(.*)$").matcher(c);
            if(label.matches()){out.add(label.group(1));if(!label.group(2).isBlank())out.add(label.group(2).strip());}
            else out.add(c);
        }
        return out;
    }
    /** KILLS: first observable flag use is a complete overwrite (following up to 4
     *  unconditional local call/jump hops). PRESERVES: balanced SR save/restore across
     *  all local CFG exit paths, no calls/SP/indirect-mem access, and all internal
     *  conditional branches occur after incoming flags have been overwritten. */
    static Effect effect(List<String> lines,String name) { return effect(lines,name,null,null,0,new HashSet<>()); }
    private static Effect effect(List<String> lines,String name,Map<String,Integer> knownLabels,Set<String> knownDups,int depth,Set<String> active) {
        String key=name.toLowerCase(Locale.ROOT);
        if(depth>4||!active.add(key))return Effect.UNKNOWN;
        try {
        int entry=-1;
        if(knownLabels!=null) {
            if(knownDups!=null&&knownDups.contains(key))return Effect.UNKNOWN;
            Integer pos=knownLabels.get(key);
            if(pos==null)return Effect.UNKNOWN;
            entry=pos;
        } else {
            String target=key+":";
            for(int i=0;i<lines.size();i++) {
                String raw=lines.get(i);
                if(raw.indexOf(':')>=0&&code(raw).equals(target)){if(entry>=0)return Effect.UNKNOWN;entry=i;}
            }
            if(entry<0)return Effect.UNKNOWN;
        }
        int first=entry+1;while(first<lines.size()&&code(lines.get(first)).isEmpty())first++;
        if(first==lines.size())return Effect.UNKNOWN;
        if(!code(lines.get(first)).equals("push sr")) {
            Pattern hop=Pattern.compile("(call|calr|jr|jrl|jp) ([a-z_.$][\\w.$]*)");
            for(int i=first;i<lines.size()&&i<first+128;i++) {
                String c=code(lines.get(i));if(c.isEmpty()||LABEL_LOWER.matcher(c).matches())continue;
                if(c.equals("ret"))return Effect.PRESERVES;
                if(kills(c))return Effect.KILLS;
                Matcher hm=hop.matcher(c);
                if(hm.matches()&&AsmPatterns.registerBytes(hm.group(2)).isEmpty()) {
                    Effect sub=effect(lines,hm.group(2),knownLabels,knownDups,depth+1,active);
                    if(sub==Effect.KILLS)return Effect.KILLS;
                    if(sub==Effect.PRESERVES) {
                        if(hm.group(1).startsWith("cal"))continue;
                        return Effect.PRESERVES;
                    }
                    return Effect.UNKNOWN;
                }
                if(!neutral(c))return Effect.UNKNOWN;
            }
            return Effect.UNKNOWN;
        }
        int limit=Math.min(lines.size(),first+256);
        Map<String,Integer> labels=new HashMap<>();
        for(int i=first;i<limit;i++){String c=code(lines.get(i));if(c.endsWith(":"))labels.put(c.substring(0,c.length()-1),i);}
        record CfgState(int pc,List<String> stack,boolean independent,boolean restored) {}
        ArrayDeque<CfgState> work=new ArrayDeque<>();
        Set<CfgState> seen=new HashSet<>();
        work.add(new CfgState(first+1,List.of("sr"),false,false));
        boolean sawRet=false;
        Pattern jump=Pattern.compile("(?:jr|jrl|jp) (?:(?:z|nz|c|nc|eq|ne|lt|le|gt|ge|ult|ule|ugt|uge|ov|nov|mi|pl|p|m|pe|po), )?([a-z_.$][\\w.$]*)");
        while(!work.isEmpty()) {
            CfgState st=work.removeFirst();
            if(st.pc>=limit||seen.size()>512)return Effect.UNKNOWN;
            if(!seen.add(st))continue;
            String c=code(lines.get(st.pc));
            if(c.isEmpty()||c.endsWith(":")){work.add(new CfgState(st.pc+1,st.stack,st.independent,st.restored));continue;}
            if(c.equals("ret")) {
                if(!st.restored||!st.stack.isEmpty())return Effect.UNKNOWN;
                sawRet=true;continue;
            }
            if(c.startsWith("push ")) {
                String reg=c.substring(5);
                if(st.restored||st.stack.size()>=8||!reg.matches("x?(?:wa|bc|de|hl|ix|iy|iz)|[wabcdehl]"))return Effect.UNKNOWN;
                List<String> ns=new ArrayList<>(st.stack);ns.add(reg);
                work.add(new CfgState(st.pc+1,List.copyOf(ns),st.independent,false));continue;
            }
            if(c.startsWith("pop ")) {
                String reg=c.substring(4);
                if(st.stack.isEmpty()||!st.stack.get(st.stack.size()-1).equals(reg))return Effect.UNKNOWN;
                List<String> ns=st.stack.subList(0,st.stack.size()-1);
                work.add(new CfgState(st.pc+1,List.copyOf(ns),st.independent,st.restored||reg.equals("sr")));continue;
            }
            if(c.matches(".*\\b(?:xsp|sp|sr|f|rfp|af)\\b.*"))return Effect.UNKNOWN;
            if(c.matches(".*\\(x(?:wa|bc|de|hl|ix|iy|iz)\\b.*"))return Effect.UNKNOWN;
            Matcher jm=jump.matcher(c);
            if(jm.matches()) {
                Integer dest=labels.get(jm.group(1));
                boolean cond=c.contains(",");
                if(dest==null||(cond&&(!st.independent||st.restored)))return Effect.UNKNOWN;
                work.add(new CfgState(dest,st.stack,st.independent,st.restored));
                if(cond)work.add(new CfgState(st.pc+1,st.stack,st.independent,st.restored));
                continue;
            }
            if(kills(c)) {
                if(st.restored)return Effect.UNKNOWN;
                work.add(new CfgState(st.pc+1,st.stack,true,false));continue;
            }
            if(!neutral(c))return Effect.UNKNOWN;
            work.add(new CfgState(st.pc+1,st.stack,st.independent,st.restored));
        }
        return sawRet?Effect.PRESERVES:Effect.UNKNOWN;
        } finally { active.remove(key); }
    }
    private static void collectExterns(Path path,Set<String> wanted,Set<Path> visited) throws java.io.IOException {
        Path abs=path.toAbsolutePath().normalize();
        if(!Files.isRegularFile(abs)||!visited.add(abs))return;
        Pattern inc=Pattern.compile("\\$?include\\s+[\"']([^\"']+)[\"']");
        for(String raw:Files.readAllLines(abs,StandardCharsets.ISO_8859_1)) {
            String c=code(raw);
            if(c.startsWith("extern ")) {
                for(String token:c.replaceFirst("^extern (?:large )?","").split(",\\s*"))wanted.add(token);
            } else {
                Matcher im=inc.matcher(c);
                if(im.matches()) {
                    Path child=abs.getParent().resolve(im.group(1));
                    if(Files.isRegularFile(child))collectExterns(child,wanted,visited);
                }
            }
        }
    }
    /** Scan all {@code $INCLUDE}d files of {@code input} for referenced tokens; returns {@code null}
     *  if any included file is missing on disk. */
    static Set<String> includedReferences(Path input) throws java.io.IOException {
        Set<String> refs=new HashSet<>();
        return collectIncludedRefs(input,refs,new HashSet<>(),true)?Set.copyOf(refs):null;
    }
    private static boolean collectIncludedRefs(Path path,Set<String> refs,Set<Path> visited,boolean root) throws java.io.IOException {
        Path abs=path.toAbsolutePath().normalize();
        if(!Files.isRegularFile(abs))return false;
        if(!visited.add(abs))return true;
        Pattern inc=Pattern.compile("\\$?include\\s+[\"']([^\"']+)[\"']");
        Pattern tok=Pattern.compile("[a-z_.$][\\w.$]*");
        for(String raw:Files.readAllLines(abs,StandardCharsets.ISO_8859_1)) {
            String c=code(raw);
            if(c.isEmpty())continue;
            Matcher im=inc.matcher(c);
            if(im.matches()) {
                if(!collectIncludedRefs(abs.getParent().resolve(im.group(1)),refs,visited,false))return false;
                continue;
            }
            if(!root) {
                Matcher tm=tok.matcher(c);
                while(tm.find())refs.add(tm.group());
            }
        }
        return true;
    }
    /** Collect unambiguous numeric {@code equ} values from {@code input} and its resolved {@code $INCLUDE}s,
     *  respecting {@code caseAliases} so case-distinct symbols never collide. */
    static Map<String,Long> equValues(Path input,Map<String,String> caseAliases) throws java.io.IOException {
        List<String[]> defs=new ArrayList<>();
        Set<String> ambiguous=new HashSet<>();
        collectEquDefs(input,defs,ambiguous,new HashSet<>());
        Map<String,Long> exact=new HashMap<>();
        for(int pass=0;pass<4;pass++) {
            boolean progress=false;
            for(String[] def:defs) {
                String name=def[0];
                if(ambiguous.contains(name))continue;
                var v=evalEquExpr(def[1],exact);
                if(v.isPresent()) {
                    Long prev=exact.put(name,v.getAsLong());
                    if(prev!=null&&prev!=v.getAsLong()){ambiguous.add(name);exact.remove(name);}
                    else if(prev==null)progress=true;
                }
            }
            if(!progress)break;
        }
        Map<String,Long> out=new HashMap<>();
        for(var e:exact.entrySet()) {
            if(ambiguous.contains(e.getKey()))continue;
            String key=caseAliases.getOrDefault(e.getKey(),e.getKey()).toLowerCase(Locale.ROOT);
            Long prev=out.putIfAbsent(key,e.getValue());
            if(prev!=null&&!prev.equals(e.getValue()))out.remove(key);
        }
        return Map.copyOf(out);
    }
    private static void collectEquDefs(Path path,List<String[]> defs,Set<String> ambiguous,Set<Path> visited) throws java.io.IOException {
        Path abs=path.toAbsolutePath().normalize();
        if(!Files.isRegularFile(abs)||!visited.add(abs))return;
        Pattern inc=Pattern.compile("\\$?include\\s+[\"']([^\"']+)[\"']",Pattern.CASE_INSENSITIVE);
        Pattern equ=Pattern.compile("^\\s*([A-Za-z_.$][\\w.$]*)\\s+equ\\s+(.+)$",Pattern.CASE_INSENSITIVE);
        int condDepth=0;
        for(String raw:Files.readAllLines(abs,StandardCharsets.ISO_8859_1)) {
            int cm=raw.indexOf(';');
            String head=(cm<0?raw:raw.substring(0,cm)).strip();
            if(head.isEmpty())continue;
            String low=head.toLowerCase(Locale.ROOT);
            if(low.matches("\\$?if(?:def|ndef)?\\b.*")){condDepth++;continue;}
            if(low.matches("\\$?endif\\b.*")){if(condDepth>0)condDepth--;continue;}
            Matcher im=inc.matcher(head);
            if(im.matches()){collectEquDefs(abs.getParent().resolve(im.group(1)),defs,ambiguous,visited);continue;}
            Matcher em=equ.matcher(head);
            if(em.matches()) {
                if(condDepth>0)ambiguous.add(em.group(1));
                else defs.add(new String[]{em.group(1),em.group(2).strip()});
            }
        }
    }
    private static OptionalLong evalEquExpr(String expr,Map<String,Long> env) {
        String s=expr.replaceAll("\\s+","");
        if(s.isEmpty()||!s.matches("[A-Za-z0-9_.$+*-]+"))return OptionalLong.empty();
        long sum=0; int pos=0, n=s.length();
        while(pos<n) {
            long sign=1;
            if(s.charAt(pos)=='+')pos++;
            else if(s.charAt(pos)=='-'){sign=-1;pos++;}
            if(pos>=n)return OptionalLong.empty();
            int start=pos;
            while(pos<n&&s.charAt(pos)!='+'&&s.charAt(pos)!='-')pos++;
            long prod=sign;
            for(String f:s.substring(start,pos).split("\\*",-1)) {
                if(f.isEmpty())return OptionalLong.empty();
                var imm=AsmOptimizer.parseAsmImmediate(f);
                long fv;
                if(imm.isPresent())fv=imm.getAsLong();
                else {
                    Long ev=env.get(f);
                    if(ev==null)return OptionalLong.empty();
                    fv=ev;
                }
                try { prod=Math.multiplyExact(prod,fv); } catch(ArithmeticException ex) { return OptionalLong.empty(); }
            }
            try { sum=Math.addExact(sum,prod); } catch(ArithmeticException ex) { return OptionalLong.empty(); }
        }
        return OptionalLong.of(sum);
    }
    /** Resolve a numeric literal or a linear expression over known {@link #EQU_VALUES}. */
    static OptionalLong resolveConstant(String expr) {
        var imm=AsmOptimizer.parseAsmImmediate(expr);
        if(imm.isPresent())return imm;
        Map<String,Long> env=EQU_VALUES.get();
        if(env.isEmpty())return OptionalLong.empty();
        return evalEquExpr(expr.toLowerCase(Locale.ROOT),env);
    }
    static Map<String,Effect> externalSummaries(Path input) throws java.io.IOException {
        Set<String> wanted=new HashSet<>();
        collectExterns(input,wanted,new HashSet<>());
        Map<String,Effect> found=new HashMap<>();Set<String> duplicates=new HashSet<>();
        boolean optimized=input.getFileName().toString().endsWith(".cc900opt.asm");
        try(var files=Files.list(input.toAbsolutePath().getParent())) {
            for(Path path:files.filter(p->p.toString().endsWith(".asm")&&!p.equals(input.toAbsolutePath())).toList()) {
                if(path.getFileName().toString().endsWith(".cc900opt.asm")!=optimized)continue;
                List<String> raw=Files.readAllLines(path,StandardCharsets.ISO_8859_1);Set<String> exported=new HashSet<>();
                for(String line:raw){String c=code(line);if(c.startsWith("public "))exported.addAll(Arrays.asList(c.substring(7).split(",\\s*")));}
                exported.retainAll(wanted);if(exported.isEmpty())continue;
                List<String> body=normalized(raw);
                for(String target:exported) {
                    Effect e=effect(body,target);
                    Effect prev=found.put(target,e);
                    if(prev!=null&&prev!=e)duplicates.add(target);
                }
            }
        }
        duplicates.forEach(found::remove);return Map.copyOf(found);
    }
    static final int F_C=1, F_N=2, F_V=4, F_H=8, F_Z=16, F_S=32, F_ALL=63;
    private static int condReads(String cc) {
        return switch(cc) {
            case "z","nz","eq","ne" -> F_Z;
            case "c","nc","ult","uge" -> F_C;
            case "m","mi","p","pl" -> F_S;
            case "ov","nov","pe","po" -> F_V;
            case "ule","ugt" -> F_C|F_Z;
            case "lt","ge" -> F_S|F_V;
            case "le","gt" -> F_S|F_V|F_Z;
            case "t","f" -> 0;
            default -> F_ALL;
        };
    }
    static boolean isOpaque(String raw, Map<String,String> verbatim) {
        return raw!=DELETED&&(verbatim.containsKey(raw)||raw.startsWith(";@cc900-block"));
    }

    static final class FlagContext {
        private static final Set<Integer> NO_LOCAL_CALLERS = Set.of(-1);
        final List<String> lines;
        final Map<String,String> verbatim;
        final Map<String,Integer> labels=new HashMap<>();
        final Set<String> duplicates=new HashSet<>();
        final Map<String,Effect> summaries=new HashMap<>();
        final boolean partialModule;
        private final BitSet protectedLines;
        private Set<String> publicSymbols;
        private Map<String,List<Integer>> labelRefs;
        private Set<String> nonCallReferenced;
        private boolean hasIncludes;
        private Map<Integer,Set<Integer>> callerSitesCache;
        FlagContext(List<String> lines,Map<String,String> verbatim) {
            this.lines=lines;this.verbatim=verbatim;
            boolean partial=false, inFence=false;
            BitSet prot=null;
            for(int i=0;i<lines.size();i++) {
                String raw=lines.get(i);
                if(raw==DELETED||raw.isEmpty())continue;
                if(raw.charAt(0)==';') {
                    if(raw.equals(AsmPatterns.PARTIAL_MODULE_MARKER))partial=true;
                    else if(raw.startsWith(AsmOptimizer.PROTECTED_BEGIN))inFence=true;
                    else if(raw.startsWith(AsmOptimizer.PROTECTED_END))inFence=false;
                    continue;
                }
                if(inFence) {
                    if(prot==null)prot=new BitSet(lines.size());
                    prot.set(i);
                }
                if(raw.indexOf(':')>=0) {
                    String c=code(raw);
                    if(LABEL_LOWER.matcher(c).matches()){String n=c.substring(0,c.length()-1);if(labels.put(n,i)!=null)duplicates.add(n);}
                }
            }
            this.partialModule=partial;
            this.protectedLines=prot;
        }
        void invalidateSummaries() { summaries.clear(); }
        private void ensureCallerIndex() {
            if(publicSymbols!=null)return;
            publicSymbols=new HashSet<>();
            labelRefs=new HashMap<>();
            nonCallReferenced=new HashSet<>();
            Set<String> incRefs=INCLUDED_REFS.get();
            for(int i=0;i<lines.size();i++) {
                String raw=lines.get(i);
                if(raw==DELETED||raw.isEmpty())continue;
                boolean isVerb=verbatim.containsKey(raw);
                String c=code(isVerb?verbatim.get(raw):raw);
                if(c.isEmpty())continue;
                if(isVerb&&INC_DIR_PAT.matcher(c).matches()){if(incRefs==null)hasIncludes=true;continue;}
                if(c.startsWith("public ")) {
                    for(String sym:c.substring(7).split(",\\s*"))publicSymbols.add(sym.strip());
                    continue;
                }
                if(!isVerb&&LABEL_LOWER.matcher(c).matches())continue;
                Matcher m=TOK_LOWER.matcher(c);
                while(m.find()) {
                    String name=m.group();
                    if(!labels.containsKey(name))continue;
                    if(isVerb)nonCallReferenced.add(name);
                    else labelRefs.computeIfAbsent(name,k->new ArrayList<>()).add(i);
                }
            }
            if(incRefs!=null)for(String lbl:labels.keySet())if(incRefs.contains(lbl))nonCallReferenced.add(lbl);
        }
        /** True iff {@code lowerLabel} is non-public, not referenced by verbatim/include lines,
         *  and referenced at exactly one line ({@code expectedLine}). */
        boolean hasOnlySingleRef(String lowerLabel, int expectedLine) {
            ensureCallerIndex();
            if(publicSymbols.contains(lowerLabel)||nonCallReferenced.contains(lowerLabel))return false;
            List<Integer> refs=labelRefs.get(lowerLabel);
            return refs!=null&&refs.size()==1&&refs.get(0)==expectedLine;
        }
        /** True iff internal label {@code lowerLabel} is non-public, unique, non-verbatim/include-referenced,
         *  and all references to it fall inside {@code [startIdx, endIdx]}. */
        boolean isInternalLabelOnlyWithin(String lowerLabel, int startIdx, int endIdx) {
            ensureCallerIndex();
            if(publicSymbols.contains(lowerLabel)||duplicates.contains(lowerLabel)||nonCallReferenced.contains(lowerLabel))return false;
            List<Integer> refs=labelRefs.get(lowerLabel);
            if(refs==null)return true;
            for(int r:refs)if(r<startIdx||r>endIdx)return false;
            return true;
        }
        private boolean isFallthroughBarrier(int i) {
            String raw=lines.get(i);
            if(raw==DELETED||raw.isEmpty())return false;
            if(raw.startsWith(";@cc900-block"))return true;
            if(verbatim.containsKey(raw)) {
                String c=code(verbatim.get(raw));
                return !c.isEmpty()&&VERB_BARRIER_PAT.matcher(c).matches();
            }
            String c=code(raw);
            return c.equals("ret")||c.equals("reti")||c.startsWith("retd ")||c.equals("end")
                ||JUMP_PAT.matcher(c).matches();
        }
        private boolean inProtectedFence(int line) {
            return protectedLines!=null&&protectedLines.get(line);
        }
        Set<Integer> localCallerSites(int retLine) {
            if(partialModule)return null;
            if(!AsmOptimizerRuntime.RESTRICTED.get()&&inProtectedFence(retLine))return null;
            if(callerSitesCache!=null) {
                Set<Integer> cached=callerSitesCache.get(retLine);
                if(cached!=null)return cached==NO_LOCAL_CALLERS?null:cached;
            }
            Set<Integer> computed=computeLocalCallerSites(retLine);
            if(callerSitesCache==null)callerSitesCache=new HashMap<>();
            callerSitesCache.put(retLine,computed==null?NO_LOCAL_CALLERS:computed);
            return computed;
        }
        private Set<Integer> computeLocalCallerSites(int retLine) {
            ensureCallerIndex();
            ArrayDeque<Integer> spanWork=new ArrayDeque<>();
            Set<Integer> visitedSpans=new HashSet<>();
            Set<Integer> callerSites=new LinkedHashSet<>();
            spanWork.add(retLine);
            while(!spanWork.isEmpty()) {
                int endLine=spanWork.removeFirst();
                int spanStart=endLine;
                while(spanStart>0&&!isFallthroughBarrier(spanStart-1))spanStart--;
                if(!visitedSpans.add(spanStart))continue;
                if(visitedSpans.size()>16)return null;
                for(int k=spanStart;k<=endLine;k++) {
                    String raw=lines.get(k);
                    if(raw==DELETED||raw.indexOf(':')<0||verbatim.containsKey(raw))continue;
                    String c=code(raw);
                    if(!LABEL_LOWER.matcher(c).matches())continue;
                    String lbl=c.substring(0,c.length()-1);
                    if(publicSymbols.contains(lbl)||duplicates.contains(lbl)||nonCallReferenced.contains(lbl))return null;
                    for(int ref:labelRefs.getOrDefault(lbl,List.of())) {
                        String rc=code(lines.get(ref));
                        Matcher cm=CALL_PAT.matcher(rc);
                        if(cm.matches()&&cm.group(1).equals(lbl)){callerSites.add(ref);continue;}
                        Matcher bm=BR_PAT.matcher(rc);
                        if(bm.matches()&&bm.group(1).equals(lbl)) {
                            if(ref<spanStart||ref>endLine)spanWork.add(ref);
                            continue;
                        }
                        return null; // external jump, address-taken, or non-call reference
                    }
                }
            }
            if(!callerSites.isEmpty())return callerSites;
            // In a complete self-contained module with explicit `public` exports and no `$include`,
            // an isolated non-public span preceded by a hard control barrier (not section start)
            // with zero callers is unreachable dead code -> vacuously 0 callers.
            if(!publicSymbols.isEmpty()&&!hasIncludes&&!visitedSpans.contains(0)) {
                boolean allAfterRetOrJump=true;
                for(int s:visitedSpans) {
                    if(s<=0||verbatim.containsKey(lines.get(s-1))){allAfterRetOrJump=false;break;}
                }
                if(allAfterRetOrJump)return Set.of();
            }
            return null;
        }
        private boolean retFlagsDeadAtCallers(int retLine,int live,int neutralAt,int djnzDec,int djnzTarget,int djnzFall,Set<Integer> visitingRets) {
            if(visitingRets.size()>=8||!visitingRets.add(retLine))return false;
            try {
                Set<Integer> callerSites=localCallerSites(retLine);
                if(callerSites==null)return false;
                for(int caller:callerSites) {
                    if(flagsSurvivingWork(List.of(new int[]{caller+1,live}),neutralAt,djnzDec,djnzTarget,djnzFall,visitingRets,new HashSet<>())!=0)return false;
                }
                return true;
            } finally {
                visitingRets.remove(retLine);
            }
        }
        private boolean isCarryOverwriteDiamond(int i) {
            int[] idx=new int[9];idx[0]=i;
            for(int k=1;k<9;k++) {
                int j=idx[k-1]+1;
                while(j<lines.size()&&!lines.get(j).startsWith(";@cc900-block")&&code(verbatim.getOrDefault(lines.get(j),lines.get(j))).isEmpty())j++;
                if(j>=lines.size()||lines.get(j).startsWith(";@cc900-block"))return false;
                idx[k]=j;
            }
            String c1=code(verbatim.getOrDefault(lines.get(idx[1]),lines.get(idx[1])));
            if(!kills(c1))return false;
            String c6=code(lines.get(idx[6]));
            if(!c6.endsWith(":"))return false;
            String lc=c6.substring(0,c6.length()-1);
            return code(lines.get(idx[2])).matches("(?:jr|jrl|jp) c, "+Pattern.quote(lc))
                && code(lines.get(idx[3])).equals("pop sr")
                && code(verbatim.getOrDefault(lines.get(idx[4]),lines.get(idx[4]))).equals("rcf")
                && JUMP_PAT.matcher(code(lines.get(idx[5]))).matches()
                && code(lines.get(idx[7])).equals("pop sr")
                && code(verbatim.getOrDefault(lines.get(idx[8]),lines.get(idx[8]))).equals("scf");
        }
        boolean flagsDead(int at,int initialMask) {
            return flagsSurvivingWork(List.of(new int[]{at+1,initialMask}),at,-1,-1,-1,new HashSet<>(),new HashSet<>())==0;
        }
        boolean djnzFlagsDead(int dec,int branch,int target,int initialMask) {
            return flagsSurvivingWork(List.of(new int[]{target,initialMask},new int[]{branch+1,initialMask}),
                -1,dec,target,branch+1,new HashSet<>(),new HashSet<>())==0;
        }
        /** Returns {@code 0} if all live flags are killed before any read, {@code -1} on hazard,
         *  or the surviving flag bitmask at {@code ret} when summarizing a local callee ({@code visitingRets == null}). */
        private int flagsSurvivingWork(List<int[]> seeds,int neutralAt,int djnzDec,int djnzTarget,int djnzFall,
                                       Set<Integer> visitingRets,Set<String> visitingCallees) {
            ArrayDeque<int[]> work=new ArrayDeque<>(seeds);Set<Integer> seen=new HashSet<>();
            int survivedAtRet=0;
            while(!work.isEmpty()) {
                int[] state=work.removeFirst();int i=state[0],live=state[1];
                if(live==0)continue;
                if(i>=lines.size()||seen.size()>2000)return -1;
                if(!seen.add((i<<6)|live))continue;
                if(i==neutralAt){work.add(new int[]{i+1,live});continue;} // model the flag-neutral replacement on back edges & recursive calls
                if(i==djnzDec){work.add(new int[]{djnzTarget,live});work.add(new int[]{djnzFall,live});continue;} // model prospective DJNZ
                String rawLine=lines.get(i);
                if(rawLine.startsWith(";@cc900-block"))return -1;
                String c=code(verbatim.getOrDefault(rawLine,rawLine));
                if(c.isEmpty()||c.endsWith(":")){work.add(new int[]{i+1,live});continue;}
                if(c.equals("ret")) {
                    if(visitingRets==null){survivedAtRet|=live;continue;}
                    if(!retFlagsDeadAtCallers(i,live,neutralAt,djnzDec,djnzTarget,djnzFall,visitingRets))return -1;
                    continue;
                }
                Matcher cret=CRET_PAT.matcher(c);
                if(cret.matches()) {
                    if((live&condReads(cret.group(1)))!=0)return -1;
                    if(visitingRets==null)survivedAtRet|=live;
                    else if(!retFlagsDeadAtCallers(i,live,neutralAt,djnzDec,djnzTarget,djnzFall,visitingRets))return -1;
                    work.add(new int[]{i+1,live});continue;
                }
                if(c.equals("pop sr")||c.equals("pop f")||kills(c))continue;
                if(c.equals("push sr")&&(live&~(F_C|F_H|F_N))==0&&isCarryOverwriteDiamond(i))continue;
                if(c.startsWith("bit ")){work.add(new int[]{i+1,live&~(F_Z|F_H|F_N)});continue;}
                if(LDI_PAT.matcher(c).matches()){work.add(new int[]{i+1,live&~(F_V|F_H|F_N)});continue;}
                if(c.equals("rcf")||c.equals("scf")){work.add(new int[]{i+1,live&~(F_C|F_H|F_N)});continue;}
                if(INC_MEM_PAT.matcher(c).matches()||INC_R8_PAT.matcher(c).matches()) {
                    work.add(new int[]{i+1,live&F_C});continue;
                }
                if(ROT_PAT.matcher(c).matches()){work.add(new int[]{i+1,live&F_V});continue;}
                Matcher loop=LOOP_PAT.matcher(c);
                Matcher jump=JUMP_PAT.matcher(c);
                if(loop.matches()||jump.matches()) {
                    String target=loop.matches()?loop.group(1):jump.group(1);Integer dest=labels.get(target);
                    if(dest==null||duplicates.contains(target))return -1;
                    work.add(new int[]{dest,live});if(loop.matches())work.add(new int[]{i+1,live});continue;
                }
                Matcher cond=COND_PAT.matcher(c);
                if(cond.matches()) {
                    if((live&condReads(cond.group(1)))!=0)return -1;
                    String target=cond.group(2);Integer dest=labels.get(target);
                    if(dest==null||duplicates.contains(target))return -1;
                    work.add(new int[]{dest,live});work.add(new int[]{i+1,live});continue;
                }
                Matcher call=CALL_PAT.matcher(c);
                if(call.matches()) {
                    String target=call.group(1);
                    Effect e=summaries.computeIfAbsent(target,n->labels.containsKey(n)?effect(lines,n,labels,duplicates,0,new HashSet<>()):EXTERNAL.get().getOrDefault(n,Effect.UNKNOWN));
                    if(e==Effect.KILLS)continue;
                    if(e==Effect.PRESERVES){work.add(new int[]{i+1,live});continue;}
                    Integer dest=labels.get(target);
                    if(dest!=null&&!duplicates.contains(target)&&visitingCallees.size()<4&&visitingCallees.add(target)) {
                        int rem=flagsSurvivingWork(List.of(new int[]{dest,live}),neutralAt,djnzDec,djnzTarget,djnzFall,null,visitingCallees);
                        visitingCallees.remove(target);
                        if(rem<0)return -1;
                        if(rem>0)work.add(new int[]{i+1,rem});
                        continue;
                    }
                    return -1;
                }
                if(!neutral(c))return -1;work.add(new int[]{i+1,live});
            }
            return survivedAtRet;
        }
    }
    static boolean flagsDead(List<String> lines,int at) { return flagsDead(lines,Map.of(),at,F_ALL); }
    static boolean flagsDead(List<String> lines,Map<String,String> verbatim,int at) { return flagsDead(lines,verbatim,at,F_ALL); }
    static boolean flagsDead(List<String> lines,Map<String,String> verbatim,int at,int initialMask) {
        return new FlagContext(lines,verbatim).flagsDead(at,initialMask);
    }
    private static final Pattern REG32=Pattern.compile("x(?:(?:wa|bc|de|hl)[0-3]?|ix|iy|iz)");
    private static String normReg32(String r) {
        if(r.matches("x(?:wa|bc|de|hl)0"))return r.substring(0,3);
        return REG32.matcher(r).matches()?r:null;
    }
    private static String parent32(String r) {
        String nr=normReg32(r);if(nr!=null)return nr;
        if(r.matches("q?(?:wa|w|a)"))return "xwa";
        if(r.matches("q?(?:bc|b|c)"))return "xbc";
        if(r.matches("q?(?:de|d|e)"))return "xde";
        if(r.matches("q?(?:hl|h|l)"))return "xhl";
        if(r.matches("q?ix[hl]?"))return "xix";
        if(r.matches("q?iy[hl]?"))return "xiy";
        if(r.matches("q?iz[hl]?"))return "xiz";
        Matcher bank=Pattern.compile("[xrq](wa|bc|de|hl|[wabcdehl])([0-3])").matcher(r);
        if(bank.matches()) {
            String base=bank.group(1), b=bank.group(2);
            String pair=switch(base){case "w","a","wa"->"wa";case "b","c","bc"->"bc";case "d","e","de"->"de";default->"hl";};
            return b.equals("0")?"x"+pair:"x"+pair+b;
        }
        return null;
    }
    private static boolean readsByte3(String operand,String byte3) {
        if(operand==null||operand.isEmpty())return false;
        if(operand.startsWith("(")&&operand.endsWith(")")&&operand.indexOf('(',1)<0&&operand.indexOf(')')==operand.length()-1
                &&!operand.contains("+)")&&!operand.contains("-)")&&!operand.startsWith("(-"))return false;
        return AsmPatterns.operandBytes(operand).contains(byte3);
    }
    /** True iff bits 31..24 of {@code xreg} are provably never observed along any CFG path after {@code at}. */
    static boolean highByteDead(List<String> lines,Map<String,String> verbatim,int at,String xreg) {
        String byte3=null;
        for(String b:AsmPatterns.registerBytes(xreg))if(b.endsWith(":3")){byte3=b;break;}
        if(byte3==null)return false;
        int fnStart=at;
        while(fnStart>=0&&!AsmPatterns.isGlobalLabelRaw(lines.get(fnStart)))fnStart--;
        boolean hasGlobalHeader=fnStart>=0;
        if(fnStart<0)fnStart=0;
        int fnEnd=at+1;
        while(fnEnd<lines.size()&&!AsmPatterns.isGlobalLabelRaw(lines.get(fnEnd))
                &&!lines.get(fnEnd).startsWith(AsmOptimizer.PROTECTED_END)
                &&!code(lines.get(fnEnd)).equals("end"))fnEnd++;
        boolean deadOnRet=false;
        if(hasGlobalHeader) {
            for(int k=fnStart+1;k<fnEnd;k++) {
                String t=lines.get(k).stripLeading();
                if(t.startsWith("; function-abi:")) {
                    boolean clobbered=t.contains("clobbers=")&&t.substring(t.indexOf("clobbers=")).matches(".*\\b"+xreg+"\\b.*");
                    if(clobbered) {
                        if(t.contains("return=void")||xreg.equals("xwa"))deadOnRet=true;
                        else if(xreg.equals("xhl")&&(t.contains("return=i8")||t.contains("return=i16")||t.contains("return=byte")||t.contains("return=word")))deadOnRet=true;
                    }
                    break;
                }
                if(!code(t).isEmpty())break;
            }
        }
        Map<String,Integer> labels=new HashMap<>();
        for(int k=hasGlobalHeader?fnStart+1:fnStart;k<fnEnd;k++) {
            String c=code(lines.get(k));
            if(c.endsWith(":")&&!AsmPatterns.isGlobalLabelRaw(lines.get(k))) {
                if(labels.put(c.substring(0,c.length()-1),k)!=null)return false;
            }
        }
        ArrayDeque<Integer> work=new ArrayDeque<>();Set<Integer> seen=new HashSet<>();
        work.add(at+1);
        while(!work.isEmpty()) {
            int i=work.removeFirst();
            if(i>=fnEnd||seen.size()>1000)return false;
            if(!seen.add(i))continue;
            if(i==at)continue; // back-edge to the LDA itself overwrites bits 31..24 without reading them
            if(verbatim.containsKey(lines.get(i)))return false;
            String c=code(lines.get(i));
            if(c.isEmpty()||(c.endsWith(":")&&!AsmPatterns.isGlobalLabelRaw(lines.get(i)))){work.add(i+1);continue;}
            if(c.equals("ret")){if(!deadOnRet)return false;continue;}
            var n=AsmPatterns.parseCore(c);
            if(n.op().matches("jr|jrl|jp")) {
                String tgt=n.right().isEmpty()?n.left():n.right();
                Integer dest=labels.get(tgt);if(dest==null)return false;
                work.add(dest);if(!n.right().isEmpty())work.add(i+1);continue;
            }
            if(n.op().equals("djnz")) {
                if(!n.right().isEmpty()&&readsByte3(n.left(),byte3))return false;
                Integer dest=labels.get(n.right().isEmpty()?n.left():n.right());if(dest==null)return false;
                work.add(dest);work.add(i+1);continue;
            }
            var eff=AsmPatterns.memoryImmediateEffect(n);
            if(!AsmPatterns.dataflowInstruction(eff,c))return false;
            if(n.op().equals("and")&&n.left().equals(xreg)) {
                var imm=AsmOptimizer.parseAsmImmediate(n.right());
                if(imm.isPresent()&&(imm.getAsLong()&0xff000000L)==0L)continue; // kills bits 31..24 without observing them
            }
            if(n.op().equals("lda")) {
                if(AsmPatterns.registerBytes(n.left()).contains(byte3))continue; // LDA reads only bits 23..0 & zeroes 31..24
                work.add(i+1);continue;
            }
            if(n.op().matches("extz|exts")&&n.left().equals(xreg))continue;
            if(n.op().equals("pop")&&AsmPatterns.registerBytes(n.left()).contains(byte3))continue;
            if(n.op().equals("ld")&&AsmPatterns.registerBytes(n.left()).contains(byte3)) {
                if(readsByte3(n.right(),byte3))return false;
                continue;
            }
            if(n.op().matches("mul|muls|div|divs")&&AsmPatterns.operandBytes(c).contains(byte3))return false;
            if(readsByte3(n.left(),byte3)||readsByte3(n.right(),byte3))return false;
            work.add(i+1);
        }
        return true;
    }
    /** Local basic-block unsigned interval proof that {@code (xreg + delta)} stays in {@code [0, 0x00FFFFFF]}. */
    static boolean canonical24BitResult(List<String> lines,Map<String,String> verbatim,int at,String xreg,long delta) {
        int start=at;
        for(int k=at-1;k>=Math.max(0,at-128);k--) {
            if(verbatim.containsKey(lines.get(k)))break;
            String c=code(lines.get(k));
            if(c.isEmpty())continue;
            if(c.endsWith(":"))break;
            var n=AsmPatterns.parseCore(c);
            if(n.op().matches("call|calr|jr|jrl|jp|djnz|ret|reti|retd|swi|end"))break;
            start=k;
        }
        Map<String,long[]> ranges=new HashMap<>();
        Pattern spSlot=Pattern.compile("\\(xsp\\+(\\d+)\\)");
        for(int k=start;k<at;k++) {
            String c=code(lines.get(k));if(c.isEmpty())continue;
            var n=AsmPatterns.parseCore(c);
            var eff=AsmPatterns.memoryImmediateEffect(n);
            if(!AsmPatterns.dataflowInstruction(eff,c)){ranges.clear();continue;}
            // Stack-pointer changes invalidate all tracked (xsp+off) slots.
            boolean writesSp=n.op().matches("push|pushw|pop")
                ||n.left().matches("xsp|sp")
                ||(n.op().matches("inc|dec|sla|sll|sra|srl")&&n.right().matches("xsp|sp"));
            if(writesSp)ranges.keySet().removeIf(key->key.startsWith("(xsp+"));
            // Memory stores: update exact 32-bit (xsp+off) slot or invalidate aliased slots.
            if(n.left().startsWith("(")) {
                Matcher sm=spSlot.matcher(n.left());
                if(sm.matches()) {
                    int off=Integer.parseInt(sm.group(1));
                    ranges.keySet().removeIf(key->{
                        Matcher km=spSlot.matcher(key);
                        return km.matches()&&Math.abs(Integer.parseInt(km.group(1))-off)<4;
                    });
                    String src32=n.op().equals("ld")?normReg32(n.right()):null;
                    if(src32!=null&&ranges.containsKey(src32)) {
                        long[] r=ranges.get(src32);ranges.put(n.left(),new long[]{r[0],r[1]});
                    }
                } else {
                    ranges.keySet().removeIf(key->key.startsWith("(xsp+"));
                }
                continue;
            }
            if(eff.op().matches("cp|bit|nop|push|pushw"))continue;
            String dstRaw=n.op().matches("inc|dec|sla|sll|sra|srl|scc|set|res")?n.right():n.left();
            String dst32=normReg32(dstRaw);
            if(dst32==null) {
                String p32=parent32(dstRaw);if(p32!=null)ranges.remove(p32);
                continue;
            }
            if(n.op().equals("ld")) {
                var imm=AsmOptimizer.parseAsmImmediate(n.right());
                if(imm.isPresent()) {
                    long u=imm.getAsLong()&0xffffffffL;ranges.put(dst32,new long[]{u,u});continue;
                }
                String src32=normReg32(n.right());
                if(src32!=null) {
                    long[] r=ranges.get(src32);
                    if(r!=null)ranges.put(dst32,new long[]{r[0],r[1]});else ranges.remove(dst32);
                    continue;
                }
                if(spSlot.matcher(n.right()).matches()) {
                    long[] r=ranges.get(n.right());
                    if(r!=null)ranges.put(dst32,new long[]{r[0],r[1]});else ranges.remove(dst32);
                    continue;
                }
                ranges.remove(dst32);continue;
            }
            if(n.op().equals("lda")){ranges.put(dst32,new long[]{0L,0x00ffffffL});continue;}
            if(n.op().equals("extz")){ranges.put(dst32,new long[]{0L,0xffffL});continue;}
            if(n.op().equals("and")) {
                var imm=AsmOptimizer.parseAsmImmediate(n.right());
                if(imm.isPresent()) {
                    long u=imm.getAsLong()&0xffffffffL;
                    long[] prev=ranges.get(dst32);
                    ranges.put(dst32,new long[]{0L,prev==null?u:Math.min(prev[1],u)});continue;
                }
                ranges.remove(dst32);continue;
            }
            if(n.op().equals("srl")) {
                var sh=AsmOptimizer.parseAsmImmediate(n.left());
                if(sh.isPresent()&&sh.getAsLong()>=1&&sh.getAsLong()<=16) {
                    int s=(int)sh.getAsLong();long[] prev=ranges.get(dst32);
                    ranges.put(dst32,prev==null?new long[]{0L,0xffffffffL>>>s}:new long[]{prev[0]>>>s,prev[1]>>>s});continue;
                }
                ranges.remove(dst32);continue;
            }
            if(n.op().matches("sla|sll")) {
                var sh=AsmOptimizer.parseAsmImmediate(n.left());
                long[] prev=ranges.get(dst32);
                if(prev!=null&&sh.isPresent()&&sh.getAsLong()>=1&&sh.getAsLong()<=16&&(prev[1]<<sh.getAsLong())<=0xffffffffL) {
                    int s=(int)sh.getAsLong();ranges.put(dst32,new long[]{prev[0]<<s,prev[1]<<s});continue;
                }
                ranges.remove(dst32);continue;
            }
            if(n.op().matches("inc|dec")) {
                var amt=AsmOptimizer.parseAsmImmediate(n.left());
                long[] prev=ranges.get(dst32);
                if(prev!=null&&amt.isPresent()&&amt.getAsLong()>=1&&amt.getAsLong()<=8) {
                    long d=n.op().equals("inc")?amt.getAsLong():-amt.getAsLong();
                    if(prev[0]+d>=0L&&prev[1]+d<=0xffffffffL){ranges.put(dst32,new long[]{prev[0]+d,prev[1]+d});continue;}
                }
                ranges.remove(dst32);continue;
            }
            if(n.op().matches("add|sub")) {
                long[] prev=ranges.get(dst32);
                var imm=AsmOptimizer.parseAsmImmediate(n.right());
                if(prev!=null&&imm.isPresent()) {
                    long raw=imm.getAsLong();
                    if(raw>=Integer.MIN_VALUE&&raw<=0xffffffffL) {
                        long d=n.op().equals("add")
                            ?(raw>=0&&raw<=0x7fffffffL?raw:(long)(int)raw)
                            :-(raw>=0&&raw<=0x7fffffffL?raw:(long)(int)raw);
                        if(prev[0]+d>=0L&&prev[1]+d<=0xffffffffL){ranges.put(dst32,new long[]{prev[0]+d,prev[1]+d});continue;}
                    }
                } else if(prev!=null&&n.op().equals("add")) {
                    String src32=normReg32(n.right());
                    long[] r2=src32==null?null:ranges.get(src32);
                    if(r2!=null&&prev[1]+r2[1]<=0xffffffffL){ranges.put(dst32,new long[]{prev[0]+r2[0],prev[1]+r2[1]});continue;}
                }
                ranges.remove(dst32);continue;
            }
            ranges.remove(dst32);
        }
        long[] r=ranges.get(xreg);
        return r!=null&&r[0]+delta>=0L&&r[1]+delta<=0x00ffffffL;
    }
    /** True when {@code add/sub r8, k} (1 <= k <= 8) is provably guaranteed to produce
     *  the exact same Carry flag as the incoming Carry flag (so {@code inc/dec k, r8}
     *  has 100% identical S, Z, H, V, N, C flags even when C is live). */
    static boolean carryPreservedByIncDec8(List<String> lines,Map<String,String> verbatim,int at,String r8,boolean isAdd,long k) {
        if(r8.length()!=1||k<1||k>8)return false;
        Set<String> r8Bytes=AsmPatterns.registerBytes(r8);
        if(r8Bytes.size()!=1)return false;
        if(!isAdd) {
            // `cp r8, N; jr|jrl|jp|ret c|ult; [flag-neutral not touching r8]*; sub r8, k` with N >= k:
            // on fallthrough C == 0 and unsigned r8 >= N >= k, so `sub r8, k` sets C = 0 == incoming C.
            int br=-1;
            for(int p=at-1, steps=0;p>=0&&steps<6;p--) {
                String raw=lines.get(p);
                if(raw==DELETED)continue;
                if(verbatim.containsKey(raw))return false;
                String c=code(raw);
                if(c.isEmpty())continue;
                if(LABEL_LOWER.matcher(c).matches())return false;
                if(c.matches("(?:(?:jr|jrl|jp) (?:c|ult), [a-z_.$][\\w.$]*|ret (?:c|ult))")) { br=p; break; }
                if(neutral(c)&&!AsmOptimizerPeepholes.mentionsOverlap(c,r8Bytes)){steps++;continue;}
                return false;
            }
            if(br<0)return false;
            for(int p=br-1, steps=0;p>=0&&steps<4;p--) {
                String raw=lines.get(p);
                if(raw==DELETED)continue;
                if(verbatim.containsKey(raw))return false;
                String c=code(raw);
                if(c.isEmpty())continue;
                if(LABEL_LOWER.matcher(c).matches())return false;
                Matcher cm=Pattern.compile("cp "+Pattern.quote(r8)+", (\\S+)").matcher(c);
                if(cm.matches()) {
                    var imm=AsmOptimizer.parseAsmImmediate(cm.group(1));
                    return imm.isPresent()&&imm.getAsLong()>=k&&imm.getAsLong()<=255;
                }
                if(neutral(c)&&!AsmOptimizerPeepholes.mentionsOverlap(c,r8Bytes)){steps++;continue;}
                return false;
            }
            return false;
        }
        // For `add r8, k`: forward-track known-zero bits of r8 and known C == 0 over up to 6 straight-line instructions.
        List<String> slice=new ArrayList<>(6);
        for(int p=at-1;p>=0&&slice.size()<6;p--) {
            String raw=lines.get(p);
            if(raw==DELETED)continue;
            String c=code(verbatim.getOrDefault(raw,raw));
            if(c.isEmpty())continue;
            if(LABEL_LOWER.matcher(c).matches())break;
            if(c.matches("(?:jr|jrl|jp|call|calr|callh|ret|reti|djnz|swi)\\b.*"))break;
            slice.add(c);
        }
        Collections.reverse(slice);
        int knownZero=0;
        boolean carryZero=false;
        String qr=Pattern.quote(r8);
        Pattern ldImm=Pattern.compile("ld "+qr+", (\\S+)");
        Pattern andOp=Pattern.compile("and "+qr+", (\\S+)");
        Pattern rrcOp=Pattern.compile("(rrc|srl) (\\S+), "+qr);
        for(String c:slice) {
            if(c.equals("rcf")){carryZero=true;continue;}
            Matcher lm=ldImm.matcher(c);
            if(lm.matches()) {
                var imm=AsmOptimizer.parseAsmImmediate(lm.group(1));
                knownZero=imm.isPresent()?((~(int)imm.getAsLong())&0xFF):0;
                continue;
            }
            Matcher am=andOp.matcher(c);
            if(am.matches()) {
                var imm=AsmOptimizer.parseAsmImmediate(am.group(1));
                if(imm.isPresent())knownZero|=((~(int)imm.getAsLong())&0xFF);
                carryZero=true;
                continue;
            }
            Matcher rm=rrcOp.matcher(c);
            if(rm.matches()) {
                var nVal=AsmOptimizer.parseAsmImmediate(rm.group(2));
                if(nVal.isPresent()&&nVal.getAsLong()>=1&&nVal.getAsLong()<=7) {
                    int n=(int)nVal.getAsLong();
                    carryZero=((knownZero>>>(n-1))&1)!=0;
                    knownZero=rm.group(1).equals("rrc")
                            ?(((knownZero>>>n)|(knownZero<<(8-n)))&0xFF)
                            :(((knownZero>>>n)|(0xFF<<(8-n)))&0xFF);
                    continue;
                }
            }
            if(neutral(c)&&!AsmOptimizerPeepholes.mentionsOverlap(c,r8Bytes))continue;
            knownZero=0;
            carryZero=false;
        }
        int maxVal=(~knownZero)&0xFF;
        return carryZero&&(maxVal+k<=255);
    }

    static List<String> fold(List<String> lines) { return fold(lines,Map.of()); }
    static List<String> fold(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        Pattern p=Pattern.compile("(add|sub) (x(?:wa|bc|de|hl|ix|iy|iz|sp)|wa|bc|de|hl|ix|iy|iz|[wabcdehl]), (\\S+)");
        boolean runtime=AsmOptimizerRuntime.RESTRICTED.get();
        FlagContext ctx=new FlagContext(out,verbatim);
        for(int i=0;i<out.size();i++) {
            if(verbatim.containsKey(out.get(i)))continue;
            Matcher m=p.matcher(code(out.get(i)));if(!m.matches())continue;
            String rhs=m.group(3);
            var literal=AsmOptimizer.parseAsmImmediate(rhs);
            var amount=literal.isPresent()?literal:resolveConstant(rhs);
            if(amount.isEmpty())continue;
            long v=amount.getAsLong();
            boolean isAdd=m.group(1).equals("add");
            String reg=m.group(2);
            if(reg.equals("xsp")&&!runtime)continue; // LLVM/cc900 own xsp via selectCompactStackAdjustments
            String replacement=null;
            if(literal.isPresent()&&v>=1&&v<=8) {
                int needed=reg.length()==1?F_C:F_ALL;
                boolean dead=ctx.flagsDead(i,needed)
                    ||(!runtime&&needed==F_ALL&&AsmPatterns.saveFlagsKilledBeforeReadFull(out,i+1))
                    ||(reg.length()==1&&carryPreservedByIncDec8(out,verbatim,i,reg,isAdd,v));
                if(dead)replacement=(isAdd?"inc ":"dec ")+v+", "+reg;
            } else if(reg.startsWith("x")&&((isAdd&&v>=9&&v<=32767)||(!isAdd&&v>=9&&v<=32768))) {
                boolean symOk=literal.isPresent()||(isAdd?!rhs.startsWith("-"):rhs.matches("[a-z_.$][\\w.$]*"));
                if(!symOk)continue;
                long delta=isAdd?v:-v;
                // LDA truncates bits 31..24 to 24-bit addresses: unrestricted in asm900-runtime,
                // or proven exact (24-bit canonical result or dead high byte) in LLVM/cc900.
                boolean safe24=runtime
                    ||highByteDead(out,verbatim,i,reg)
                    ||canonical24BitResult(out,verbatim,i,reg,delta);
                if(safe24&&(ctx.flagsDead(i,F_ALL)||(!runtime&&AsmPatterns.saveFlagsKilledBeforeReadFull(out,i+1)))) {
                    String rawDisp=rhs;
                    if(!literal.isPresent()) {
                        String rawLine=out.get(i);
                        int cm=rawLine.indexOf(';'), comma=rawLine.indexOf(',');
                        if(comma>=0&&(cm<0||comma<cm))rawDisp=(cm<0?rawLine.substring(comma+1):rawLine.substring(comma+1,cm)).strip();
                    }
                    String disp=literal.isPresent()?Long.toString(v):rawDisp;
                    replacement="lda "+reg+", "+reg+(isAdd?"+":"-")+disp;
                }
            }
            if(replacement==null)continue;
            String raw=out.get(i);int comment=raw.indexOf(';');
            out.set(i,raw.substring(0,raw.length()-raw.stripLeading().length())+replacement
                +(comment<0?"":" "+raw.substring(comment)));
        }
        return out;
    }
}
