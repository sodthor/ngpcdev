import java.util.*;

/** Machine-level cc900 transforms. No inferred aliases or undefined-overflow assumptions. */
final class AsmOptimizerCc900Passes {
    private AsmOptimizerCc900Passes() {}
    private static boolean enabled(List<String> l) {
        return l.contains(AsmPatterns.PARTIAL_MODULE_MARKER) && l.contains(AsmPatterns.BANK_ZERO_ABI);
    }
    private static String core(String s) { return AsmPatterns.coreLower(s); }
    private static AsmPatterns.Instruction at(List<String> l,int i) { return AsmPatterns.parseCore(core(l.get(i))); }
    private static final Map<String,String> INVERSE = Map.ofEntries(
        Map.entry("z","nz"),Map.entry("nz","z"),Map.entry("ge","lt"),Map.entry("lt","ge"),
        Map.entry("gt","le"),Map.entry("le","gt"),Map.entry("uge","ult"),Map.entry("ult","uge"),
        Map.entry("ugt","ule"),Map.entry("ule","ugt"),Map.entry("c","nc"),Map.entry("nc","c"));
    static List<String> threadFlags(List<String> lines) {
        var out=new ArrayList<>(lines); if(!enabled(lines))return out;
        for(int start=0;start<out.size();start++) {
            if(!AsmPatterns.isGlobalLabelRaw(out.get(start)))continue;
            int end=start+1;while(end<out.size()&&!AsmPatterns.isGlobalLabelRaw(out.get(end)))end++;
            Map<String,Integer> labels=new HashMap<>();
            for(int k=start+1;k<end;k++)if(core(out.get(k)).endsWith(":"))labels.put(core(out.get(k)).replaceFirst(":$",""),k);
            for(int k=start+1;k<end;k++) {
                var b=at(out,k);if(!b.op().equals("jr")||!INVERSE.containsKey(b.left()))continue;
                Integer dest=labels.get(b.right());if(dest==null)continue;
                int next=dest+1;
                while(next<end&&!out.get(next).startsWith(";@cc900-block")
                    &&(core(out.get(next)).isEmpty()||core(out.get(next)).endsWith(":")))next++;
                if(next>=end)continue;
                var test=at(out,next);if(!test.op().equals("jr")||!labels.containsKey(test.right()))continue;
                if(test.left().equals(b.left())&&!test.right().equals(b.right()))
                    out.set(k,AsmPatterns.emit(out.get(k),"jr "+b.left()+", "+test.right()));
                else if(test.left().equals(INVERSE.get(b.left()))) {
                    // Thread only this edge, not the other predecessors of the target.
                    String fresh=".Lbb_cc900_thread_"+k;
                    while(labels.containsKey(fresh.toLowerCase(Locale.ROOT)))fresh+="_";
                    out.add(next+1,fresh+":");end++;
                    out.set(k+(k>next?1:0),AsmPatterns.emit(out.get(k+(k>next?1:0)),"jr "+b.left()+", "+fresh));
                    labels.clear();for(int j=start+1;j<end;j++)if(core(out.get(j)).endsWith(":"))labels.put(core(out.get(j)).replaceFirst(":$",""),j);
                }
            }
            start=end-1;
        }
        return out;
    }
    private record Address(String index,String temp,String pointer,String symbol,int scale,List<String> code) {}
    private static String wordOf(String reg) {
        return switch(reg) {
            case "a","w","wa" -> "wa"; case "b","c","bc" -> "bc";
            case "d","e","de" -> "de"; case "h","l","hl" -> "hl";
            case "ixl","ixh","ix" -> "ix"; case "iyl","iyh","iy" -> "iy";
            case "izl","izh","iz" -> "iz"; default -> null;
        };
    }
    private static Address address(List<String> l,int i) {
        if(i+4>=l.size())return null;
        var a=at(l,i);var b=at(l,i+1);var c=at(l,i+2);var d=at(l,i+3);var e=at(l,i+4);
        String word=wordOf(a.left());if(word==null)return null;
        int inputWidth=AsmPatterns.registerBytes(a.left()).size();String wide="x"+word;
        if(inputWidth==1&&!a.left().matches("a|c|e|l|i[xyz]l"))return null;
        if(!a.op().equals("ld")||(inputWidth!=1&&inputWidth!=2)||AsmPatterns.registerBytes(a.right()).size()!=inputWidth
            ||!b.equals(new AsmPatterns.Instruction("extz",inputWidth==1?word:wide,""))
            ||!d.op().equals("lda")||!d.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)")||!d.right().matches("_[\\w.$]+(?:\\+\\d+)?")
            ||!e.equals(new AsmPatterns.Instruction("lda",d.left(),d.left()+"+"+word)))return null;
        long scale;
        if(c.op().equals("muls")&&c.left().equals(wide))scale=AsmOptimizer.parseAsmImmediate(c.right()).orElse(-1);
        else if(c.op().equals("sla")&&(c.right().equals(word)||c.right().equals(wide))) {
            long shift=AsmOptimizer.parseAsmImmediate(c.left()).orElse(-1);scale=shift>=1&&shift<=14?1L<<shift:-1;
        } else return null;
        if(scale<1||scale>32767)return null;
        if(!Collections.disjoint(AsmPatterns.registerBytes(a.right()),AsmPatterns.registerBytes(wide))
            ||!Collections.disjoint(AsmPatterns.registerBytes(a.right()),AsmPatterns.registerBytes(d.left()))
            ||!Collections.disjoint(AsmPatterns.registerBytes(wide),AsmPatterns.registerBytes(d.left())))return null;
        return new Address(a.right(),wide,d.left(),d.right(),(int)scale,
            l.subList(i,i+5).stream().map(AsmOptimizerCc900Passes::core).toList());
    }
    static List<String> reuseAddresses(List<String> lines) {
        var out=new ArrayList<>(lines);if(!enabled(lines))return out;
        out=hoistSymbolBases(out);
        for(int i=0;i<out.size();i++) {
            Address seed=address(out,i);if(seed==null)continue;
            Set<String> preserved=new HashSet<>(AsmPatterns.registerBytes(seed.index()));preserved.addAll(AsmPatterns.registerBytes(seed.pointer()));
            for(int j=i+5;j<out.size();j++) {
                Address again=address(out,j);
                if(seed.equals(again)&&AsmPatterns.lanesDeadAfterInFunction(out,j+4,AsmPatterns.registerBytes(seed.temp()))
                    &&AsmPatterns.flagsDeadAlongSuccessors(out,j+4)) {
                    for(int k=j;k<j+5;k++)out.set(k,"\t; retained cc900 indexed address");j+=4;continue;
                }
                var n=at(out,j);String s=core(out.get(j));
                if(out.get(j).startsWith(";@cc900-block"))break;
                if(s.isEmpty())continue;
                if(!AsmPatterns.dataflowInstruction(n,s)||n.op().matches("pushw?|pop|mul|muls|div|divs"))break;
                String dest=n.op().matches("inc|dec|sla|sra|srl|scc")?n.right():n.left();
                if(!n.op().matches("cp|bit")&&!Collections.disjoint(AsmPatterns.registerBytes(dest),preserved))break;
            }
        }
        return out;
    }
    /** Hoist a flag-neutral symbolic base already invariant in a single-entry
     * loop. No extra register, save, memory-load speculation or range assumption. */
    private static ArrayList<String> hoistSymbolBases(ArrayList<String> input) {
        var out=new ArrayList<>(input);
        record JumpSite(int[] position,String target) {}
        var sites=new ArrayList<JumpSite>();var referencesTo=new HashMap<String,Integer>();
        for(int k=0;k<out.size();k++) {
            var n=at(out,k);if(!n.op().matches("jr|jrl|jp"))continue;
            String target=n.right().isEmpty()?n.left():n.right();
            sites.add(new JumpSite(new int[]{k},target));referencesTo.merge(target,1,Integer::sum);
        }
        for(int which=sites.size()-1;which>=0;which--) {
            int back=sites.get(which).position()[0];
            var branch=at(out,back);if(!branch.op().matches("jr|jrl")||branch.right().isEmpty())continue;
            int label=-1;for(int k=back-1;k>=0;k--) {
                if(AsmPatterns.isGlobalLabelRaw(out.get(k)))break;
                if(core(out.get(k)).equals(branch.right()+":")){label=k;break;}
            }
            if(label<0)continue;
            int references=referencesTo.getOrDefault(branch.right(),0);boolean alternate=false;
            Map<String,Integer> labels=new HashMap<>();
            for(int k=label;k<=back;k++)if(core(out.get(k)).endsWith(":"))labels.put(core(out.get(k)).replaceFirst(":$",""),k);
            for(var site:sites) {
                int k=site.position()[0];Integer dest=labels.get(site.target());
                if(dest!=null&&dest>label&&(k<label||k>back))alternate=true;
            }
            if(references!=1||alternate)continue;
            for(int candidate=label+1;candidate<back;candidate++) {
                var base=at(out,candidate);
                if(!base.op().equals("lda")||!base.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)")||!base.right().matches("_[\\w.$]+(?:\\+\\d+)?"))continue;
                var lanes=AsmPatterns.registerBytes(base.left());boolean safe=true;
                for(int k=label+1;k<back;k++) {
                    String s=core(out.get(k));var n=at(out,k);
                    if(out.get(k).startsWith(";@cc900-block")){safe=false;break;}
                    if(s.isEmpty()||s.endsWith(":"))continue;
                    if(k<candidate&&(n.op().matches("jr|jrl|jp")||!Collections.disjoint(AsmPatterns.operandBytes(s),lanes))){safe=false;break;}
                    if(n.equals(base))continue;
                    if(n.op().matches("jr|jrl"))continue;
                    if(!AsmPatterns.dataflowInstruction(n,s)||n.op().matches("pushw?|pop|mul|muls|div|divs")){safe=false;break;}
                    String dest=n.op().matches("inc|dec|sla|sra|srl|scc")?n.right():n.left();
                    if(!n.op().matches("cp|bit")&&!Collections.disjoint(AsmPatterns.registerBytes(dest),lanes)){safe=false;break;}
                }
                if(!safe)continue;
                for(int k=label+1;k<back;k++)if(at(out,k).equals(base))out.set(k,"\t; hoisted cc900 symbolic base");
                out.add(label,"\tlda "+base.left()+", "+base.right());
                for(var site:sites)if(site.position()[0]>=label)site.position()[0]++;
                break;
            }
        }
        return out;
    }
    static List<String> reduceLoops(List<String> lines) {
        var out=new ArrayList<>(lines);if(!enabled(lines))return out;
        for(int label=out.size()-1;label>=1;label--) {
            String target=core(out.get(label));if(!target.startsWith(".lbb_")||!target.endsWith(":"))continue;
            target=target.substring(0,target.length()-1);Address a=address(out,label+1);if(a==null)continue;
            if(!at(out,label-1).equals(new AsmPatterns.Instruction("ld",a.index(),"0")))continue;
            int end=label+6;while(end<out.size()&&end<label+60&&!core(out.get(end)).endsWith(":")&&!at(out,end).op().matches("jr|jrl|jp|call|callh|callc|ret"))end++;
            if(end<3||end>=out.size())continue;
            var back=at(out,end);var compare=at(out,end-1);var inc=at(out,end-2);
            long bound=AsmOptimizer.parseAsmImmediate(compare.right()).orElse(-1);
            if(!back.equals(new AsmPatterns.Instruction("jr","ult",target))||!compare.op().equals("cp")||!compare.left().equals(a.index())
                ||!inc.equals(new AsmPatterns.Instruction("inc","1",a.index()))||bound<1||bound>255||bound*a.scale()>32767)continue;
            int refs=0;for(String s:out){var n=AsmPatterns.parseCore(core(s));if(n.op().matches("jr|jrl|jp")&&(n.left().equals(target)||n.right().equals(target)))refs++;}if(refs!=1)continue;
            boolean safe=true;Set<String> ix=AsmPatterns.registerBytes(a.index());
            for(int k=label+6;k<end-2;k++) {
                var n=at(out,k);String s=core(out.get(k));String dest=n.op().matches("inc|dec|sla|sra|srl|scc")?n.right():n.left();
                if(!AsmPatterns.dataflowInstruction(n,s)||n.op().matches("pushw?|pop|mul|muls|div|divs")||(!n.op().matches("cp|bit")&&!Collections.disjoint(AsmPatterns.registerBytes(dest),ix)))safe=false;
            }
            if(!safe||!AsmPatterns.flagsDeadAlongSuccessors(out,label+5)||!AsmPatterns.lanesDeadAfterInFunction(out,label+5,AsmPatterns.registerBytes(a.temp())))continue;
            String host=null;
            for(String r:List.of("xix","xiy","xiz","xbc","xde","xhl")) {
                var lanes=AsmPatterns.registerBytes(r);boolean used=false;
                for(int k=label+1;k<=end;k++)if(!Collections.disjoint(AsmPatterns.operandBytes(core(out.get(k))),lanes))used=true;
                if(!used&&AsmPatterns.lanesDeadAfterInFunction(out,label,lanes)){host=r;break;}
            }
            if(host==null)continue;
            // Increment after CP with flag-neutral LDA: the original backedge flags survive.
            out.add(end,"\tlda "+host+", "+host+"+"+a.scale());
            for(int k=label+1;k<=label+5;k++)out.set(k,k==label+5?"\tld "+a.pointer()+", "+host:"\t; strength-reduced cc900 address");
            out.add(label,"\tlda "+host+", "+a.symbol());
        }
        return out;
    }
}
