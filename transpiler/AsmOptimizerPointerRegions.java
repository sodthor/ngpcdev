import java.util.*;
import java.util.regex.*;

/** Local pointer caching independent of byte-home packing. No fact crosses a
 * control-flow/stack boundary; borrowed register values are restored locally. */
final class AsmOptimizerPointerRegions {
    private AsmOptimizerPointerRegions() {}
    private static String core(String raw) { return raw.split(";",2)[0].strip().toLowerCase(Locale.ROOT); }
    private static String rebase(String raw,int delta) {
        Matcher m=Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(core(raw));var result=new StringBuffer();
        while(m.find())m.appendReplacement(result,"(xsp+"+(Integer.parseInt(m.group(1))+delta)+")");
        m.appendTail(result);return AsmPatterns.emit(raw,result.toString());
    }
    static List<String> run(List<String> lines) {
        var out=new ArrayList<>(lines);
        if(!lines.contains(AsmPatterns.BANK_ZERO_ABI)
                ||!Boolean.parseBoolean(System.getProperty("ngpc.pointerRegions","true")))return out;
        for(int start=out.size()-1;start>=0;start--) {
            if(!core(out.get(start)).matches("_[\\w.$]+:"))continue;
            int end=start+1;
            while(end<out.size()&&!core(out.get(end)).matches("_[\\w.$]+:")
                    &&!core(out.get(end)).equals("end")&&!out.get(end).startsWith(AsmOptimizer.PROTECTED_END))end++;
            if(out.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))continue;
            var c=AsmOptimizerBytePacking.context(out,start,end);if(c==null)continue;
            // Reject status/bank ambiguity anywhere in the function, including
            // code beyond an otherwise valid local candidate.
            boolean stable=true;
            for(int k=c.body();k<c.end();k++) {
                String raw=core(out.get(c.positions().get(k)));var n=AsmPatterns.parse(raw);
                if(!n.op().endsWith(":")&&!n.op().matches("jr|jrl|jp|call")
                        &&!AsmPatterns.dataflowInstruction(n,raw)
                        &&!raw.matches("(?:addb|subb) \\([^)]*\\), (?:[0-9]+|0[0-9a-f]+h)"))stable=false;
            }
            if(!stable)continue;
            for(int k=c.body();k<c.end();k++) {
                int first=c.positions().get(k);var seed=AsmPatterns.parse(out.get(first));
                if(!seed.op().equals("ld")||!AsmPatterns.stackMemory(seed.right())
                        ||!seed.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)"))continue;
                int offset=Integer.parseInt(seed.right().substring(5,seed.right().length()-1));
                int depth=c.depths().get(k),cell=offset-depth;
                if(cell<0||cell+4>c.frame())continue;
                String scratch=null;List<Integer> uses=List.of();boolean save=true;
                // First rank candidates needing no save, then live borrowed ones.
                for(boolean borrow:List.of(false,true)) {
                    for(String candidate:List.of("xde","xbc","xix","xiy","xiz")) {
                        if(candidate.equals(seed.left()))continue;
                        var found=new ArrayList<Integer>();
                        for(int j=k+1;j<c.end();j++) {
                            int at=c.positions().get(j);String raw=core(out.get(at));var n=AsmPatterns.parse(raw);
                            if(!AsmPatterns.dataflowInstruction(n,raw)||n.op().matches("pushw?|pop|mul|muls|div|divs")
                                    ||n.left().equals("xsp")||n.right().equals("xsp")
                                    ||!Collections.disjoint(AsmPatterns.operandBytes(raw),AsmPatterns.registerBytes(candidate)))break;
                            Matcher refs=Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(raw);boolean overlap=false;
                            while(refs.find()) {
                                int pos=Integer.parseInt(refs.group(1));
                                int width=Math.max(AsmPatterns.registerBytes(n.left()).size(),AsmPatterns.registerBytes(n.right()).size());
                                if(width==0||pos<offset+4&&pos+width>offset)overlap=true;
                            }
                            if(overlap) {
                                if(!n.equals(seed))break;
                                found.add(at);
                            }
                        }
                        if(found.size()<(borrow?5:2))continue;
                        int last=found.get(found.size()-1);
                        if(!borrow&&!AsmPatterns.lanesDeadAfterInFunction(out,last,AsmPatterns.registerBytes(candidate)))continue;
                        // Existing deadness proof includes the ABI exit and all
                        // successors; "unused here" alone never means disposable.
                        if(scratch==null||found.size()>uses.size()) { scratch=candidate;uses=found;save=borrow; }
                    }
                    if(scratch!=null)break;
                }
                if(scratch==null)continue;
                int last=uses.get(uses.size()-1);
                if(save)for(int j=k+1;j<c.end()&&c.positions().get(j)<=last;j++) {
                    int at=c.positions().get(j);out.set(at,rebase(out.get(at),4));
                }
                // Seed load remains at the original SP; the local save follows it.
                out.set(first,out.get(first)+(save?"\n\tpush "+scratch+"\t; borrowed region pointer save":"")
                    +"\n\tld "+scratch+", "+seed.left());
                for(int at:uses)out.set(at,AsmPatterns.emit(out.get(at),"ld "+seed.left()+", "+scratch));
                if(save)out.set(last,out.get(last)+"\n\tpop "+scratch+"\t; borrowed region pointer restore");
                while(k+1<c.end()&&c.positions().get(k+1)<=last)k++;
            }
        }
        var flattened=new ArrayList<String>();for(String raw:out)flattened.addAll(Arrays.asList(raw.split("\\n",-1)));
        // These existing proofs remove only genuinely unread private cells and
        // compact only supported frames; never reclaim a partially cached slot.
        return compactFrames(AsmPatterns.eliminateUnreadPrivateStores(foldDerivedTemporaries(flattened)));
    }
    static final boolean LATE_DERIVED=Boolean.parseBoolean(System.getProperty("ngpc.lateDerivedTemporaries","true"));
    /** Late rerun after store forwarding; bank-register bases are admitted. */
    static List<String> foldDerivedTemporariesLate(List<String> lines) {
        return LATE_DERIVED?foldDerivedTemporaries(lines):new ArrayList<>(lines);
    }
    /** Sink a flag-neutral base+INC definition into its sole reload. Preserve
     * the exact final consumer register, memory operations and access order. */
    static List<String> foldDerivedTemporaries(List<String> lines) {
        var out=new ArrayList<>(foldBranchDerivedReloads(foldStackBaseDerivedReloads(lines)));
        for(int start=out.size()-1;start>=0;start--) {
            if(!core(out.get(start)).matches("_[\\w.$]+:"))continue;
            int end=start+1;
            while(end<out.size()&&!core(out.get(end)).matches("_[\\w.$]+:")
                    &&!core(out.get(end)).equals("end")&&!out.get(end).startsWith(AsmOptimizer.PROTECTED_END))end++;
            if(out.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))continue;
            var c=AsmOptimizerBytePacking.context(out,start,end);if(c==null)continue;
            var labels=new HashMap<String,Integer>();
            for(int k=c.body();k<c.end();k++)if(c.code().get(k).op().endsWith(":"))labels.put(c.code().get(k).op(),k);
            for(int k=c.body();k+4<c.end();k++) {
                int first=c.positions().get(k);var base=c.code().get(k);
                var inc=c.code().get(k+1);
                var spill=c.code().get(k+2);
                var reset=c.code().get(k+3);
                String pointer=base.left(),reg=base.right();
                if(!base.op().equals("ld")||!pointer.matches("x(?:wa|bc|de|hl|ix|iy|iz)")
                        ||!reg.matches(LATE_DERIVED?"x(?:bc|de|ix|iy|iz)|x(?:wa|bc|de|hl)[1-3]":"x(?:bc|de|ix|iy|iz)")||pointer.equals(reg)
                        ||!inc.op().equals("inc")||!inc.right().equals(pointer)||!inc.left().matches("[1-8]")
                        ||!spill.op().equals("ld")||!spill.right().equals(pointer)||!AsmPatterns.stackMemory(spill.left())
                        ||!reset.op().equals("ld")||!reset.left().equals(pointer)
                        ||!Collections.disjoint(AsmPatterns.operandBytes(reset.right()),AsmPatterns.registerBytes(pointer)))continue;
                int offset=Integer.parseInt(spill.left().substring(5,spill.left().length()-1));
                int normal=offset-c.depths().get(k+2);
                if(normal<0||normal+4>c.frame())continue;
                for(int j=k+3;j<c.end()&&j<k+24;j++) {
                    int at=c.positions().get(j);String raw=core(out.get(at));var n=c.code().get(j);
                    if(n.equals(new AsmPatterns.Instruction("ld",pointer,spill.left()))) {
                        if(!cellKilled(out,c,labels,j+1,normal,new HashSet<>()))break;
                        out.set(at,AsmPatterns.emit(out.get(at),"ld "+pointer+", "+reg)
                            +"\n\tinc "+inc.left()+", "+pointer);
                        for(int t=k;t<=k+2;t++)out.set(c.positions().get(t),"\t; removed derived pointer temporary");
                        break;
                    }
                    if(!AsmPatterns.dataflowInstruction(n,raw)||n.op().matches("pushw?|pop|mul|muls|div|divs")
                            ||n.left().equals("xsp")||n.right().equals("xsp")
                            ||!Collections.disjoint(AsmPatterns.operandBytes(raw),AsmPatterns.registerBytes(reg)))break;
                    Matcher refs=Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(raw);boolean overlap=false;
                    while(refs.find()) {
                        int pos=Integer.parseInt(refs.group(1));
                        int width=Math.max(AsmPatterns.registerBytes(n.left()).size(),AsmPatterns.registerBytes(n.right()).size());
                        if(width==0||pos<offset+4&&pos+width>offset)overlap=true;
                    }
                    if(overlap)break;
                }
            }
        }
        var flat=new ArrayList<String>();for(String raw:out)flat.addAll(Arrays.asList(raw.split("\\n",-1)));
        return flat;
    }
    /** Forward a private base-slot plus constant into immediate memory users of
     * a derived slot. Do not move reads or cross control-flow/stack boundaries. */
    static List<String> foldStackBaseDerivedReloads(List<String> lines) {
        var out=new ArrayList<>(lines);
        if(!lines.contains(AsmPatterns.BANK_ZERO_ABI))return out;
        for(int start=out.size()-1;start>=0;start--) {
            if(!core(out.get(start)).matches("_[\\w.$]+:"))continue;
            int end=start+1;
            while(end<out.size()&&!core(out.get(end)).matches("_[\\w.$]+:")
                    &&!core(out.get(end)).equals("end")&&!out.get(end).startsWith(AsmOptimizer.PROTECTED_END))end++;
            if(out.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))continue;
            var c=AsmOptimizerBytePacking.context(out,start,end);if(c==null)continue;
            var labels=new HashMap<String,Integer>();
            for(int k=c.body();k<c.end();k++)if(c.code().get(k).op().endsWith(":"))labels.put(c.code().get(k).op(),k);
            for(int k=c.body();k+3<c.end();k++) {
                var base=AsmPatterns.parse(out.get(c.positions().get(k)));
                var inc=AsmPatterns.parse(out.get(c.positions().get(k+1)));
                var spill=AsmPatterns.parse(out.get(c.positions().get(k+2)));
                String pointer=base.left();
                if(!base.op().equals("ld")||!pointer.matches("x(?:wa|bc|de|hl|ix|iy|iz)")
                        ||!AsmPatterns.stackMemory(base.right())||!inc.op().equals("inc")
                        ||!inc.right().equals(pointer)||!inc.left().matches("[1-8]")
                        ||!spill.op().equals("ld")||!spill.right().equals(pointer)||!AsmPatterns.stackMemory(spill.left()))continue;
                int depth=c.depths().get(k),source=Integer.parseInt(base.right().substring(5,base.right().length()-1))-depth;
                int cell=Integer.parseInt(spill.left().substring(5,spill.left().length()-1))-depth;
                if(source<0||cell<0||source+4>c.frame()||cell+4>c.frame()||Math.abs(source-cell)<4)continue;
                var edits=new HashMap<Integer,String>();boolean complete=false;
                for(int j=k+3;j<c.end()&&j<k+64;j++) {
                    int at=c.positions().get(j);String raw=core(out.get(at));var n=AsmPatterns.parse(raw);
                    if(c.depths().get(j)!=depth||!AsmPatterns.dataflowInstruction(n,raw)
                            ||n.op().matches("pushw?|pop|mul|muls|div|divs")||n.left().equals("xsp")||n.right().equals("xsp")) {
                        // Prove only the tail, not every suffix of the region.
                        complete=cellKilled(out,c,labels,j,cell,new HashSet<>());break;
                    }
                    if(n.equals(new AsmPatterns.Instruction("ld",pointer,spill.left()))&&j+1<c.end()) {
                        int use=c.positions().get(j+1);var access=AsmPatterns.parse(out.get(use));
                        String mem="("+pointer+"+0)";
                        if(!access.op().equals("ld")||!(access.left().equals(mem)^access.right().equals(mem)))break;
                        String other=access.left().equals(mem)?access.right():access.left();
                        if(AsmPatterns.registerBytes(other).isEmpty()
                                ||!Collections.disjoint(AsmPatterns.registerBytes(other),AsmPatterns.registerBytes(pointer)))break;
                        // Leaving the base instead of base+offset is safe only
                        // when all pointer lanes are killed before observation.
                        if(!AsmPatterns.lanesDeadAfterInFunction(out,use,AsmPatterns.registerBytes(pointer)))break;
                        String relative="("+pointer+"+"+inc.left()+")";
                        edits.put(at,AsmPatterns.emit(out.get(at),"ld "+pointer+", "+base.right()));
                        edits.put(use,AsmPatterns.emit(out.get(use),"ld "+(access.left().equals(mem)?relative:access.left())+", "+(access.right().equals(mem)?relative:access.right())));
                        j++;continue;
                    }
                    Matcher refs=Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(raw);boolean unsafe=false;
                    while(refs.find()) {
                        int pos=Integer.parseInt(refs.group(1))-depth;
                        int width=Math.max(AsmPatterns.registerBytes(n.left()).size(),AsmPatterns.registerBytes(n.right()).size());
                        if(width==0||pos<cell+4&&pos+width>cell
                                ||n.left().startsWith("(xsp+")&&pos<source+4&&pos+width>source)unsafe=true;
                    }
                    if(unsafe) {
                        complete=cellKilled(out,c,labels,j,cell,new HashSet<>());break;
                    }
                    if(j+1==c.end())complete=true;
                }
                if(complete&&!edits.isEmpty()) {
                    edits.forEach(out::set);
                    int at=c.positions().get(k+2);
                    out.set(at,AsmPatterns.emit(out.get(at),"; removed derived stack pointer"));
                    // The initial consumer may use the base directly too.
                    // Keep INC unless the exact memory consumer is followed by
                    // a kill of every pointer lane; H/L aliases are not kills.
                    int use=c.positions().get(k+3);
                    var access=AsmPatterns.parse(out.get(use));
                    String mem="("+pointer+"+0)";
                    if(access.op().equals("ld")&&(access.left().equals(mem)^access.right().equals(mem))) {
                        String other=access.left().equals(mem)?access.right():access.left();
                        if(!AsmPatterns.registerBytes(other).isEmpty()
                                &&Collections.disjoint(AsmPatterns.registerBytes(other),AsmPatterns.registerBytes(pointer))
                                &&AsmPatterns.lanesDeadAfterInFunction(out,use,AsmPatterns.registerBytes(pointer))) {
                            String relative="("+pointer+"+"+inc.left()+")";
                            out.set(use,AsmPatterns.emit(out.get(use),"ld "+(access.left().equals(mem)?relative:access.left())
                                +", "+(access.right().equals(mem)?relative:access.right())));
                            int increment=c.positions().get(k+1);
                            out.set(increment,AsmPatterns.emit(out.get(increment),"; removed initial derived pointer increment"));
                        }
                    }
                }
            }
        }
        return out;
    }
    /** Bounded branch-aware forwarding. Every path must kill the derived cell;
     * calls, cycles and alternate entries reject rather than assuming stability. */
    static List<String> foldBranchDerivedReloads(List<String> lines) {
        var out=new ArrayList<>(lines);
        if(!lines.contains(AsmPatterns.BANK_ZERO_ABI))return out;
        for(int start=lines.size()-1;start>=0;start--) {
            if(!core(lines.get(start)).matches("_[\\w.$]+:"))continue;
            int end=start+1;
            while(end<lines.size()&&!core(lines.get(end)).matches("_[\\w.$]+:")
                    &&!core(lines.get(end)).equals("end")&&!lines.get(end).startsWith(AsmOptimizer.PROTECTED_END))end++;
            if(lines.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))continue;
            var c=AsmOptimizerBytePacking.context(lines,start,end);if(c==null)continue;
            var labels=new HashMap<String,Integer>();
            for(int k=c.body();k<c.end();k++)if(c.code().get(k).op().endsWith(":"))labels.put(c.code().get(k).op(),k);
            for(int k=c.body();k+3<c.end();k++) {
                var base=c.code().get(k);var inc=c.code().get(k+1);var spill=c.code().get(k+2);
                String pointer=base.left();int depth=c.depths().get(k);
                if(!base.op().equals("ld")||!pointer.matches("x(?:wa|bc|de|hl|ix|iy|iz)")
                        ||!AsmPatterns.stackMemory(base.right())||!inc.op().equals("inc")
                        ||!inc.right().equals(pointer)||!inc.left().matches("[1-8]")
                        ||!spill.equals(new AsmPatterns.Instruction("ld",spill.left(),pointer))
                        ||!AsmPatterns.stackMemory(spill.left()))continue;
                int source=Integer.parseInt(base.right().substring(5,base.right().length()-1))-depth;
                int cell=Integer.parseInt(spill.left().substring(5,spill.left().length()-1))-depth;
                if(source<0||cell<0||source+4>c.frame()||cell+4>c.frame()||Math.abs(source-cell)<4)continue;
                var edits=new HashMap<Integer,String>();var visited=new HashSet<Integer>();
                if(!branchDerivedPath(lines,c,labels,k+3,source,cell,Integer.parseInt(inc.left()),
                        edits,visited,new HashSet<>(),new int[]{2000})||edits.isEmpty())continue;
                // No branch from outside the proven region may enter it with a
                // different base-slot value or bypass the original definition.
                boolean safe=true;
                for(int j=c.body();j<c.end();j++) {
                    var n=c.code().get(j);
                    if(n.op().matches("jr|jrl|jp")) {
                        Integer target=labels.get((n.right().isEmpty()?n.left():n.right())+":");
                        if(target!=null&&visited.contains(target)&&!visited.contains(j))safe=false;
                    }
                }
                for(int j=0;j<lines.size()&&safe;j++)if(j<start||j>=end) {
                    var n=AsmPatterns.parse(lines.get(j));
                    if(n.op().matches("jr|jrl|jp")) {
                        Integer target=labels.get((n.right().isEmpty()?n.left():n.right())+":");
                        if(target!=null&&visited.contains(target))safe=false;
                    }
                }
                if(!safe)continue;
                edits.forEach(out::set);
                out.set(c.positions().get(k+2),AsmPatterns.emit(lines.get(c.positions().get(k+2)),"; removed branch-derived pointer spill"));
                // Keep the initial INC: its pointer may be observed by an initial
                // access or on a branch that never reloads the derived cell.
            }
        }
        return out;
    }

    private static boolean branchDerivedPath(List<String> lines,AsmOptimizerBytePacking.Context c,
            Map<String,Integer> labels,int k,int source,int cell,int delta,Map<Integer,String> edits,
            Set<Integer> visited,Set<Integer> path,int[] budget) {
        if(--budget[0]<0||k<c.body()||k>c.end()||!path.add(k))return false;
        if(k==c.end())return true;
        visited.add(k);var n=c.code().get(k);int at=c.positions().get(k),depth=c.depths().get(k);
        String raw=core(lines.get(at));
        if(n.op().endsWith(":"))return branchDerivedPath(lines,c,labels,k+1,source,cell,delta,edits,visited,path,budget);
        if(n.op().matches("jr|jrl|jp")) {
            Integer target=labels.get((n.right().isEmpty()?n.left():n.right())+":");
            return target!=null&&branchDerivedPath(lines,c,labels,target,source,cell,delta,edits,visited,new HashSet<>(path),budget)
                &&(n.right().isEmpty()||branchDerivedPath(lines,c,labels,k+1,source,cell,delta,edits,visited,path,budget));
        }
        if(!AsmPatterns.dataflowInstruction(n,raw)||n.op().matches("pushw?|pop|mul|muls|div|divs")
                ||n.left().equals("xsp")||n.right().equals("xsp"))return false;
        if(n.op().equals("ld")&&AsmPatterns.stackMemory(n.right())
                &&Integer.parseInt(n.right().substring(5,n.right().length()-1))-depth==cell
                &&n.left().matches("x(?:wa|bc|de|hl|ix|iy|iz)")&&k+1<c.end()) {
            var access=c.code().get(k+1);String mem="("+n.left()+"+0)";
            if(!access.op().equals("ld")||!(access.left().equals(mem)^access.right().equals(mem)))return false;
            String other=access.left().equals(mem)?access.right():access.left();
            if(AsmPatterns.registerBytes(other).isEmpty()||!Collections.disjoint(AsmPatterns.registerBytes(other),AsmPatterns.registerBytes(n.left()))
                    ||!AsmPatterns.lanesDeadAfterInFunction(lines,c.positions().get(k+1),AsmPatterns.registerBytes(n.left())))return false;
            edits.put(at,AsmPatterns.emit(lines.get(at),"ld "+n.left()+", (xsp+"+(source+depth)+")"));
            String relative="("+n.left()+"+"+delta+")";
            edits.put(c.positions().get(k+1),AsmPatterns.emit(lines.get(c.positions().get(k+1)),
                "ld "+(access.left().equals(mem)?relative:access.left())+", "+(access.right().equals(mem)?relative:access.right())));
            visited.add(k+1);
            // A consumer store could itself overwrite the private base slot.
            // Do not forward any later consumer through that store: require
            // the derived cell to be killed without further observation.
            if(access.left().equals(mem))return cellKilled(lines,c,labels,k+2,cell,new HashSet<>());
            return branchDerivedPath(lines,c,labels,k+2,source,cell,delta,edits,visited,path,budget);
        }
        Matcher refs=Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(raw);
        if(n.left().startsWith("(")&&!AsmPatterns.stackMemory(n.left())&&!n.op().matches("cp|bit"))return false;
        while(refs.find()) {
            int offset=Integer.parseInt(refs.group(1))-depth;
            int width=Math.max(AsmPatterns.registerBytes(n.left()).size(),AsmPatterns.registerBytes(n.right()).size());
            if(width==0)return false;
            if(offset<cell+4&&offset+width>cell)
                return n.op().equals("ld")&&AsmPatterns.stackMemory(n.left())&&offset<=cell&&offset+width>=cell+4;
            if(AsmPatterns.stackMemory(n.left())&&offset<source+4&&offset+width>source)return false;
        }
        return branchDerivedPath(lines,c,labels,k+1,source,cell,delta,edits,visited,path,budget);
    }

    private static boolean cellKilled(List<String> out,AsmOptimizerBytePacking.Context c,
            Map<String,Integer> labels,int k,int cell,Set<Integer> path) {
        return cellKilled(out,c,labels,k,cell,path,new int[]{2000});
    }
    private static boolean cellKilled(List<String> out,AsmOptimizerBytePacking.Context c,
            Map<String,Integer> labels,int k,int cell,Set<Integer> path,int[] budget) {
        if(--budget[0]<0)return false;
        if(k==c.end())return true;
        if(k<c.body()||k>c.end()||!path.add(k))return false;
        String raw=core(out.get(c.positions().get(k)));var n=AsmPatterns.parse(raw);
        if(n.op().endsWith(":")||n.op().isEmpty())return cellKilled(out,c,labels,k+1,cell,path,budget);
        if(n.op().matches("jr|jrl|jp")) {
            Integer target=labels.get((n.right().isEmpty()?n.left():n.right())+":");
            if(target==null||!cellKilled(out,c,labels,target,cell,new HashSet<>(path),budget))return false;
            return n.right().isEmpty()||cellKilled(out,c,labels,k+1,cell,path,budget);
        }
        if(!AsmPatterns.dataflowInstruction(n,raw)||n.op().matches("mul|muls|div|divs"))return false;
        Matcher refs=Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(raw);
        while(refs.find()) {
            int pos=Integer.parseInt(refs.group(1))-c.depths().get(k);
            int width=Math.max(AsmPatterns.registerBytes(n.left()).size(),AsmPatterns.registerBytes(n.right()).size());
            if(width==0)return false;
            if(pos<cell+4&&pos+width>cell) {
                return n.op().equals("ld")&&AsmPatterns.stackMemory(n.left())&&pos<=cell&&pos+width>=cell+4;
            }
        }
        return cellKilled(out,c,labels,k+1,cell,path,budget);
    }
    /** Depth-aware compaction after local allocation. Nested save/argument cells
     * are not frame cells; preserve their offsets and all surviving alignment. */
    private static List<String> compactFrames(List<String> lines) {
        var out=new ArrayList<>(lines);
        for(int start=out.size()-1;start>=0;start--) {
            if(!core(out.get(start)).matches("_[\\w.$]+:"))continue;
            int end=start+1;
            while(end<out.size()&&!core(out.get(end)).matches("_[\\w.$]+:")
                    &&!core(out.get(end)).equals("end")&&!out.get(end).startsWith(AsmOptimizer.PROTECTED_END))end++;
            if(out.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))continue;
            var c=AsmOptimizerBytePacking.context(out,start,end);
            if(c==null||!AsmOptimizerBytePacking.canRemovePackedSave(out,c,start))continue;
            var ranges=new ArrayList<int[]>();boolean safe=true;
            for(int k=c.body();k<c.end();k++) {
                String raw=core(out.get(c.positions().get(k)));var n=AsmPatterns.parse(raw);
                if(n.op().equals("call")) {
                    if(!AsmOptimizerBytePacking.preserves(out,n.left(),Set.of(),new HashSet<>()))safe=false;
                    continue;
                }
                if(n.op().endsWith(":")||n.op().matches("jr|jrl|jp"))continue;
                if(!AsmPatterns.dataflowInstruction(n,raw)
                        &&!raw.matches("(?:addb|subb) \\([^)]*\\), (?:[0-9]+|0[0-9a-f]+h)")){safe=false;break;}
                Matcher refs=Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(raw);
                while(refs.find()) {
                    int offset=Integer.parseInt(refs.group(1))-c.depths().get(k);
                    int width=Math.max(AsmPatterns.registerBytes(n.left()).size(),AsmPatterns.registerBytes(n.right()).size());
                    if(width==0){safe=false;break;}
                    if(offset>=0&&offset<c.frame())ranges.add(new int[]{offset,offset+width});
                }
            }
            if(!safe)continue;
            ranges.sort(Comparator.comparingInt(a->a[0]));var groups=new ArrayList<int[]>();
            for(int[] range:ranges) {
                if(!groups.isEmpty()&&range[0]<=groups.get(groups.size()-1)[1])
                    groups.get(groups.size()-1)[1]=Math.max(range[1],groups.get(groups.size()-1)[1]);
                else groups.add(range.clone());
            }
            var relocated=new HashMap<Integer,Integer>();int used=0;
            for(int[] group:groups) {
                int at=used+Math.floorMod(group[0]-used,4);
                for(int old=group[0];old<group[1];old++)relocated.put(old,at+old-group[0]);
                used=at+group[1]-group[0];
            }
            int frame=(used+1)&~1;
            // Keep a recognizable allocation pair for subsequent passes.
            if(frame==0||frame>=c.frame())continue;
            for(int k=c.body();k<c.end();k++) {
                int at=c.positions().get(k),depth=c.depths().get(k);String raw=out.get(at);
                Matcher refs=Pattern.compile("\\(xsp\\+(\\d+)\\)").matcher(core(raw));var result=new StringBuffer();
                while(refs.find()) {
                    int offset=Integer.parseInt(refs.group(1)),normal=offset-depth;
                    int changed=normal<0?offset:normal<c.frame()?relocated.get(normal)+depth:offset-(c.frame()-frame);
                    refs.appendReplacement(result,"(xsp+"+changed+")");
                }
                refs.appendTail(result);
                if(!result.toString().equals(core(raw)))out.set(at,AsmPatterns.emit(raw,result.toString()));
            }
            int allocation=c.positions().get(c.saves()),release=c.positions().get(c.end());
            out.set(allocation,"\tadd xsp, -"+frame+"\t; compacted private frame");
            out.set(release,AsmPatterns.emit(out.get(release),"add xsp, "+frame));
        }
        return out;
    }
}